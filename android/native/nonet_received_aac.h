// NoNetChat: selected received audio only. This port grants no media authority.
#ifndef NONET_RECEIVED_AAC_H
#define NONET_RECEIVED_AAC_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct NonetReceivedAac NonetReceivedAac;

typedef enum {
  NONET_AAC_OK,
  NONET_AAC_INPUT,
  NONET_AAC_ALLOCATION,
  NONET_AAC_CODEC,
  NONET_AAC_SINK
} NonetAacFailure;

typedef struct {
  const uint8_t *bytes;
  size_t size;
  // Original encoder sample-clock values, including actual priming/partial tail.
  int64_t pts, duration;
  uint32_t skip_start, skip_end;
} NonetAacPacket;

// Called synchronously on the original worker. Copy bytes before returning.
// A refused packet is terminal and is never submitted to this sink again.
typedef bool (*NonetAacSink)(void *original, const NonetAacPacket *packet);

typedef struct {
  int rate, channels, frame_samples, initial_padding;
  const uint8_t *configuration;
  size_t configuration_size;
} NonetAacFormat;

// One original worker owns every call, including finish and destroy. The caller
// supplies capture/encoded queue charges and the original source/file guards.
// This component owns no file, source, permission, device, timer or network.
NonetReceivedAac *nonet_received_aac_create(int rate, int channels,
    NonetAacSink sink, void *original, NonetAacFailure *failure);
NonetAacFormat nonet_received_aac_format(const NonetReceivedAac *owner);
bool nonet_received_aac_push(NonetReceivedAac *owner, const uint8_t *pcm,
    size_t frames, int64_t presentation_us);
bool nonet_received_aac_finish(NonetReceivedAac *owner);
NonetAacFailure nonet_received_aac_failure(const NonetReceivedAac *owner);
uint64_t nonet_received_aac_input_frames(const NonetReceivedAac *owner);
uint64_t nonet_received_aac_packets(const NonetReceivedAac *owner);
bool nonet_received_aac_ended(const NonetReceivedAac *owner);
// Reentrant destruction refuses and keeps the exact original pointer owned.
bool nonet_received_aac_destroy(NonetReceivedAac **original);

#ifdef __cplusplus
}
#endif
#endif
