// NoNetChat: borrowed synchronous JNI views, no global Java references or IO.
#include "nonet_received_aac.h"
#include <jni.h>
#include <limits.h>
#include <stdint.h>
#include <stdlib.h>

typedef struct {
  NonetReceivedAac *codec;
  // These local references exist only inside the original synchronous call.
  JNIEnv *environment;
  jobject receiver;
  jmethodID packet_method;
  bool active, failed;
} AacJni;

static AacJni *original(jlong handle) { return (AacJni *)(intptr_t)handle; }

static jmethodID method(JNIEnv *env, jobject receiver, const char *name, const char *signature) {
  jclass type = (*env)->GetObjectClass(env, receiver);
  if (!type) return NULL;
  jmethodID result = (*env)->GetMethodID(env, type, name, signature);
  (*env)->DeleteLocalRef(env, type);
  return result;
}

static bool packet(void *context, const NonetAacPacket *value) {
  AacJni *owner = context;
  JNIEnv *env = owner->environment;
  if (!env || !owner->active || owner->failed || !value || !value->bytes ||
      !value->size || value->size > INT_MAX || value->skip_start > INT_MAX ||
      value->skip_end > INT_MAX) return false;
  jobject view = (*env)->NewDirectByteBuffer(env, (void *)value->bytes, (jlong)value->size);
  if (!view) return false;
  jboolean accepted = (*env)->CallBooleanMethod(env, owner->receiver, owner->packet_method,
      view, (jlong)value->pts, (jlong)value->duration,
      (jint)value->skip_start, (jint)value->skip_end);
  bool success = !(*env)->ExceptionCheck(env) && accepted == JNI_TRUE;
  (*env)->DeleteLocalRef(env, view);
  return success;
}

JNIEXPORT jlong JNICALL
Java_com_cloudwebrtc_webrtc_record_ReceivedAacEncoder_create(
    JNIEnv *env, jclass type, jint rate, jint channels) {
  (void)env; (void)type;
  AacJni *owner = calloc(1, sizeof(*owner));
  if (!owner) return 0;
  owner->codec = nonet_received_aac_create(rate, channels, packet, owner, NULL);
  if (!owner->codec) { free(owner); return 0; }
  return (jlong)(intptr_t)owner;
}

JNIEXPORT jboolean JNICALL
Java_com_cloudwebrtc_webrtc_record_ReceivedAacEncoder_publishFormat(
    JNIEnv *env, jobject receiver, jlong handle) {
  AacJni *owner = original(handle);
  if (!owner || owner->active || owner->failed) return JNI_FALSE;
  NonetAacFormat format = nonet_received_aac_format(owner->codec);
  if (!format.configuration || !format.configuration_size ||
      format.configuration_size > INT_MAX) { owner->failed = true; return JNI_FALSE; }
  jmethodID callback = method(env, receiver, "deliverFormat", "(IIIILjava/nio/ByteBuffer;)Z");
  if (!callback) { owner->failed = true; return JNI_FALSE; }
  jobject view = (*env)->NewDirectByteBuffer(env, (void *)format.configuration,
      (jlong)format.configuration_size);
  if (!view) { owner->failed = true; return JNI_FALSE; }
  owner->active = true;
  jboolean accepted = (*env)->CallBooleanMethod(env, receiver, callback,
      (jint)format.rate, (jint)format.channels, (jint)format.frame_samples,
      (jint)format.initial_padding, view);
  bool success = !(*env)->ExceptionCheck(env) && accepted == JNI_TRUE;
  owner->active = false;
  owner->failed = !success;
  (*env)->DeleteLocalRef(env, view);
  return success ? JNI_TRUE : JNI_FALSE;
}

static bool begin(JNIEnv *env, jobject receiver, AacJni *owner) {
  if (!owner || owner->active || owner->failed) return false;
  jmethodID callback = method(env, receiver, "deliverPacket", "(Ljava/nio/ByteBuffer;JJII)Z");
  if (!callback) { owner->failed = true; return false; }
  owner->active = true;
  owner->environment = env;
  owner->receiver = receiver;
  owner->packet_method = callback;
  return true;
}

static jboolean end(AacJni *owner, bool success) {
  owner->environment = NULL;
  owner->receiver = NULL;
  owner->packet_method = NULL;
  owner->active = false;
  owner->failed = !success;
  return success ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_cloudwebrtc_webrtc_record_ReceivedAacEncoder_push(
    JNIEnv *env, jobject receiver, jlong handle, jobject pcm, jint frames, jlong presentation_us) {
  AacJni *owner = original(handle);
  if (!begin(env, receiver, owner)) return JNI_FALSE;
  NonetAacFormat format = nonet_received_aac_format(owner->codec);
  void *bytes = pcm ? (*env)->GetDirectBufferAddress(env, pcm) : NULL;
  jlong capacity = pcm ? (*env)->GetDirectBufferCapacity(env, pcm) : -1;
  bool success = bytes && frames > 0 && presentation_us >= 0 &&
      capacity == (jlong)frames * format.channels * 2;
  if (success) success = nonet_received_aac_push(owner->codec, bytes,
      (size_t)frames, presentation_us);
  return end(owner, success);
}

JNIEXPORT jboolean JNICALL
Java_com_cloudwebrtc_webrtc_record_ReceivedAacEncoder_finish(
    JNIEnv *env, jobject receiver, jlong handle) {
  AacJni *owner = original(handle);
  if (!begin(env, receiver, owner)) return JNI_FALSE;
  return end(owner, nonet_received_aac_finish(owner->codec));
}

JNIEXPORT jlong JNICALL
Java_com_cloudwebrtc_webrtc_record_ReceivedAacEncoder_inputFrames(
    JNIEnv *env, jclass type, jlong handle) {
  (void)env; (void)type;
  AacJni *owner = original(handle);
  if (!owner || owner->active) return -1;
  uint64_t frames = nonet_received_aac_input_frames(owner->codec);
  return frames <= INT64_MAX ? (jlong)frames : -1;
}

JNIEXPORT jboolean JNICALL
Java_com_cloudwebrtc_webrtc_record_ReceivedAacEncoder_destroy(
    JNIEnv *env, jclass type, jlong handle) {
  (void)env; (void)type;
  AacJni *owner = original(handle);
  if (!owner) return JNI_TRUE;
  if (owner->active || !nonet_received_aac_destroy(&owner->codec)) return JNI_FALSE;
  free(owner);
  return JNI_TRUE;
}
