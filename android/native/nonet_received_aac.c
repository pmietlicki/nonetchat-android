// AAC-LC uses the same pinned FFmpeg API as monitor_media_writer.cc.
// Deliberately uninstalled: no Android JNI, capability or application caller yet.
#include "nonet_received_aac.h"

#include <limits.h>
#include <stdlib.h>
#include <libavcodec/avcodec.h>
#include <libavutil/intreadwrite.h>
#include <libswresample/swresample.h>

struct NonetReceivedAac {
  AVCodecContext *codec;
  AVFrame *frame;
  AVPacket *packet;
  SwrContext *conversion;
  NonetAacSink sink;
  void *original;
  NonetAacFailure failure;
  uint64_t input_frames, packets;
  int used;
  int64_t frame_pts;
  bool ended, active;
};

static bool fail(NonetReceivedAac *owner, NonetAacFailure error) {
  if (owner->failure == NONET_AAC_OK) owner->failure = error;
  return false;
}

bool nonet_received_aac_destroy(NonetReceivedAac **original) {
  if (!original || !*original) return true;
  if ((*original)->active) return false;
  NonetReceivedAac *owner = *original;
  *original = NULL;
  swr_free(&owner->conversion);
  av_packet_free(&owner->packet);
  av_frame_free(&owner->frame);
  avcodec_free_context(&owner->codec);
  free(owner);
  return true;
}

NonetReceivedAac *nonet_received_aac_create(int rate, int channels,
    NonetAacSink sink, void *original, NonetAacFailure *failure) {
  if (failure) *failure = NONET_AAC_INPUT;
  // Same channel contract as RecordingCaptureBudget.audio; the codec itself
  // checks its supported rates. No resampling or inferred source is permitted.
  if (!sink || rate <= 0 || (channels != 1 && channels != 2)) return NULL;
  NonetReceivedAac *owner = calloc(1, sizeof(*owner));
  if (!owner) {
    if (failure) *failure = NONET_AAC_ALLOCATION;
    return NULL;
  }
  owner->sink = sink;
  owner->original = original;
  owner->failure = NONET_AAC_ALLOCATION;
  const AVCodec *encoder = avcodec_find_encoder_by_name("aac");
  if (!encoder || !(encoder->capabilities & AV_CODEC_CAP_SMALL_LAST_FRAME)) {
    owner->failure = NONET_AAC_CODEC;
    goto rejected;
  }
  owner->codec = avcodec_alloc_context3(encoder);
  owner->frame = av_frame_alloc();
  owner->packet = av_packet_alloc();
  if (!owner->codec || !owner->frame || !owner->packet) goto rejected;
  AVCodecContext *codec = owner->codec;
  codec->thread_count = 1;
  codec->sample_rate = rate;
  codec->sample_fmt = AV_SAMPLE_FMT_FLTP;
  // Existing Android VideoFileRenderer audio profile, not the voice-note one.
  codec->bit_rate = 64 * 1024;
  codec->profile = AV_PROFILE_AAC_LOW;
  codec->time_base = (AVRational){1, rate};
  codec->flags |= AV_CODEC_FLAG_GLOBAL_HEADER;
  av_channel_layout_default(&codec->ch_layout, channels);
  owner->failure = NONET_AAC_CODEC;
  if (avcodec_open2(codec, encoder, NULL) < 0) goto rejected;
  // AacUtil.AAC_LC_AUDIO_SAMPLE_COUNT and the existing fMP4 contract.
  if (codec->frame_size != 1024 || codec->sample_rate != rate ||
      codec->ch_layout.nb_channels != channels || codec->initial_padding < 0 ||
      !codec->extradata || codec->extradata_size <= 0) goto rejected;
  owner->frame->format = codec->sample_fmt;
  owner->frame->sample_rate = rate;
  owner->frame->nb_samples = codec->frame_size;
  owner->failure = NONET_AAC_ALLOCATION;
  if (av_channel_layout_copy(&owner->frame->ch_layout, &codec->ch_layout) < 0 ||
      av_frame_get_buffer(owner->frame, 0) < 0) goto rejected;
  owner->failure = NONET_AAC_CODEC;
  if (swr_alloc_set_opts2(&owner->conversion, &codec->ch_layout, codec->sample_fmt,
      rate, &codec->ch_layout, AV_SAMPLE_FMT_S16, rate, 0, NULL) < 0 ||
      !owner->conversion || swr_init(owner->conversion) < 0) goto rejected;
  owner->failure = NONET_AAC_OK;
  if (failure) *failure = NONET_AAC_OK;
  return owner;
rejected:
  if (failure) *failure = owner->failure;
  nonet_received_aac_destroy(&owner);
  return NULL;
}

NonetAacFormat nonet_received_aac_format(const NonetReceivedAac *owner) {
  NonetAacFormat result = {0};
  if (!owner || owner->failure != NONET_AAC_OK) return result;
  result.rate = owner->codec->sample_rate;
  result.channels = owner->codec->ch_layout.nb_channels;
  result.frame_samples = owner->codec->frame_size;
  result.initial_padding = owner->codec->initial_padding;
  result.configuration = owner->codec->extradata;
  result.configuration_size = (size_t)owner->codec->extradata_size;
  return result;
}

static bool drain(NonetReceivedAac *owner, bool ending) {
  for (;;) {
    const int status = avcodec_receive_packet(owner->codec, owner->packet);
    if (status == AVERROR(EAGAIN)) return !ending || fail(owner, NONET_AAC_CODEC);
    if (status == AVERROR_EOF) {
      if (!ending) return fail(owner, NONET_AAC_CODEC);
      owner->ended = true;
      return true;
    }
    if (status < 0) return fail(owner, NONET_AAC_CODEC);
    AVPacket *packet = owner->packet;
    NonetAacPacket output = {.bytes = packet->data, .size = (size_t)packet->size,
      .pts = packet->pts, .duration = packet->duration, .skip_start = 0, .skip_end = 0};
    size_t skip_size = 0;
    const uint8_t *skip = av_packet_get_side_data(packet, AV_PKT_DATA_SKIP_SAMPLES, &skip_size);
    bool accepted = packet->data && packet->size > 0 && packet->pts != AV_NOPTS_VALUE &&
        packet->duration > 0;
    if (skip) {
      if (skip_size != 10) accepted = false;
      else { output.skip_start = AV_RL32(skip); output.skip_end = AV_RL32(skip + 4); }
    }
    if (accepted) accepted = owner->sink(owner->original, &output);
    av_packet_unref(packet);
    if (!accepted) return fail(owner, NONET_AAC_SINK);
    // Reentrant calls can retire this operation while its original sink runs.
    // The sink's true result cannot restore that earlier native failure.
    if (owner->failure != NONET_AAC_OK) return false;
    owner->packets++;
  }
}

static bool submit(NonetReceivedAac *owner) {
  if (!owner->used) return true;
  owner->frame->nb_samples = owner->used;
  owner->frame->pts = owner->frame_pts;
  // SMALL_LAST_FRAME: submit exactly the original remainder, never extra PCM.
  if (avcodec_send_frame(owner->codec, owner->frame) < 0 || !drain(owner, false))
    return fail(owner, NONET_AAC_CODEC);
  owner->used = 0;
  owner->frame->nb_samples = owner->codec->frame_size;
  if (av_frame_make_writable(owner->frame) < 0) return fail(owner, NONET_AAC_ALLOCATION);
  return true;
}

static bool push_owned(NonetReceivedAac *owner, const uint8_t *pcm,
    size_t frames, int64_t presentation_us) {
  if (!owner || owner->ended || owner->failure != NONET_AAC_OK) return false;
  const int channels = owner->codec->ch_layout.nb_channels;
  if (!pcm || !frames || frames > SIZE_MAX / (size_t)(channels * 2) ||
      frames > UINT64_MAX - owner->input_frames || presentation_us < 0)
    return fail(owner, NONET_AAC_INPUT);
  const int64_t stamp = av_rescale_q(presentation_us, (AVRational){1, 1000000},
      owner->codec->time_base);
  if (stamp < 0 || frames > (uint64_t)(INT64_MAX - stamp)) return fail(owner, NONET_AAC_INPUT);
  size_t offset = 0;
  while (offset < frames) {
    if (!owner->used) owner->frame_pts = stamp + (int64_t)offset;
    const size_t available = (size_t)(owner->codec->frame_size - owner->used);
    const int count = (int)((frames - offset < available) ? frames - offset : available);
    uint8_t *output[2] = {NULL, NULL};
    for (int i = 0; i < channels; i++)
      output[i] = owner->frame->data[i] + (size_t)owner->used * sizeof(float);
    const uint8_t *input[] = {pcm + offset * (size_t)channels * 2};
    // Format conversion only: equal rates, no retained/resampled or invented PCM.
    if (swr_convert(owner->conversion, output, count, input, count) != count ||
        swr_get_delay(owner->conversion, owner->codec->sample_rate) != 0)
      return fail(owner, NONET_AAC_CODEC);
    owner->input_frames += (uint64_t)count;
    owner->used += count;
    offset += (size_t)count;
    if (owner->used == owner->codec->frame_size && !submit(owner)) return false;
  }
  return true;
}

static bool finish_owned(NonetReceivedAac *owner) {
  if (!owner || owner->failure != NONET_AAC_OK) return false;
  if (owner->ended) return true;
  if (!owner->input_frames) return fail(owner, NONET_AAC_INPUT);
  if (!submit(owner) || avcodec_send_frame(owner->codec, NULL) < 0)
    return fail(owner, NONET_AAC_CODEC);
  return drain(owner, true);
}

bool nonet_received_aac_push(NonetReceivedAac *owner, const uint8_t *pcm,
    size_t frames, int64_t presentation_us) {
  if (!owner) return false;
  if (owner->active) return fail(owner, NONET_AAC_INPUT);
  owner->active = true;
  const bool result = push_owned(owner, pcm, frames, presentation_us);
  owner->active = false;
  return result;
}

bool nonet_received_aac_finish(NonetReceivedAac *owner) {
  if (!owner) return false;
  if (owner->active) return fail(owner, NONET_AAC_INPUT);
  owner->active = true;
  const bool result = finish_owned(owner);
  owner->active = false;
  return result;
}

NonetAacFailure nonet_received_aac_failure(const NonetReceivedAac *owner) {
  return owner ? owner->failure : NONET_AAC_INPUT;
}
uint64_t nonet_received_aac_input_frames(const NonetReceivedAac *owner) {
  return owner ? owner->input_frames : 0;
}
uint64_t nonet_received_aac_packets(const NonetReceivedAac *owner) {
  return owner ? owner->packets : 0;
}
bool nonet_received_aac_ended(const NonetReceivedAac *owner) {
  return owner && owner->ended;
}
