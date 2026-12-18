#define _GNU_SOURCE
#include "recording_file.h"
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <unistd.h>

/* No Java-visible pointer/handle and no SDK JNI dependency. A node is indexed
 * before the descriptor loan. Uncertain closure retains its exact owner/global
 * reference until process exit. All potentially blocking IO is outside this
 * registry mutex; refcounts prevent destruction behind admitted JNI work. */
typedef struct node {
  jobject object;
  nf_file *file;
  pthread_mutex_t io_mutex;
  unsigned char *scratch;
  size_t page, users;
  int released;
  struct node *next;
} node;
static pthread_mutex_t registry_mutex = PTHREAD_MUTEX_INITIALIZER;
static node *registry;
#ifdef NONET_RECORDING_FILE_TEST
int nf_test_registry_count(void) {
  int count = 0;
  pthread_mutex_lock(&registry_mutex);
  for (node *n = registry; n; n = n->next)
    count++;
  pthread_mutex_unlock(&registry_mutex);
  return count;
}
#endif
static void error(JNIEnv *env, const char *message) {
  if ((*env)->ExceptionCheck(env))
    return;
  jclass type = (*env)->FindClass(env, "java/io/IOException");
  if (type) {
    (*env)->ThrowNew(env, type, message);
    (*env)->DeleteLocalRef(env, type);
  }
}
static long page_size(void) {
  long n = sysconf(_SC_PAGESIZE);
  return n > 0 && n <= 10 * 1024 * 1024 ? n : 0;
}
static node *find(JNIEnv *env, jobject object) {
  for (node *n = registry; n; n = n->next)
    if ((*env)->IsSameObject(env, n->object, object))
      return n;
  return NULL;
}
static node *enter(JNIEnv *env, jobject object) {
  pthread_mutex_lock(&registry_mutex);
  node *n = find(env, object);
  if (n && !n->released)
    n->users++;
  else
    n = NULL;
  pthread_mutex_unlock(&registry_mutex);
  if (!n)
    error(env, "Missing native recording owner");
  else
    pthread_mutex_lock(&n->io_mutex);
  return n;
}
static void leave(JNIEnv *env, node *n, int released) {
  pthread_mutex_unlock(&n->io_mutex);
  pthread_mutex_lock(&registry_mutex);
  if (released)
    n->released = 1;
  n->users--;
  if (n->released && !n->users) {
    node **at = &registry;
    while (*at && *at != n)
      at = &(*at)->next;
    if (*at == n)
      *at = n->next;
    /* nf_finish already returned a positive release; no IO remains here. */
    nf_destroy(n->file);
    pthread_mutex_destroy(&n->io_mutex);
    (*env)->DeleteGlobalRef(env, n->object);
    free(n->scratch);
    free(n);
  }
  pthread_mutex_unlock(&registry_mutex);
}
#define JNI_NAME(name)                                                         \
  Java_fr_pmietlicki_nonetchat_monitor_RecordingOwnedFile_##name
JNIEXPORT jint JNICALL JNI_NAME(nativePageSize)(JNIEnv *env, jclass type) {
  (void)env;
  (void)type;
  return (jint)page_size();
}
static void borrow_original(JNIEnv *env, jobject object, jstring root,
                            jstring account, jstring id, jstring binding,
                            jboolean video, jlong budget, jint borrowed,
                            int reader, jboolean voice_memo, jlong expected) {
  if (!root || !account || !id || !binding || budget <= 0 ||
      budget > 2000000000LL || borrowed < 0 ||
      (voice_memo && video) ||
      (reader && (expected <= 0 || expected > budget))) {
    error(env, "Invalid recording loan");
    return;
  }
  const char *r = (*env)->GetStringUTFChars(env, root, NULL);
  const char *a = r ? (*env)->GetStringUTFChars(env, account, NULL) : NULL;
  const char *i = a ? (*env)->GetStringUTFChars(env, id, NULL) : NULL;
  const char *b = i ? (*env)->GetStringUTFChars(env, binding, NULL) : NULL;
  node *n = NULL;
  int registered = 0, mutex_ready = 0;
  if (b) {
    n = calloc(1, sizeof(*n));
    if (n) {
      mutex_ready = pthread_mutex_init(&n->io_mutex, NULL) == 0;
      n->page = (size_t)page_size();
      n->scratch = n->page ? malloc(n->page) : NULL;
      n->object = (*env)->NewGlobalRef(env, object);
    }
    if (n && mutex_ready && n->scratch && n->object &&
        !(*env)->ExceptionCheck(env)) {
      pthread_mutex_lock(&registry_mutex);
      if (!find(env, object)) {
        n->next = registry;
        registry = n;
        nf_calls calls = {0};
        if (reader) {
          n->file = nf_new_reader(r, a, i, b, video ? 1 : 0, voice_memo ? 1 : 0,
                                  (uint64_t)budget, (uint64_t)expected, borrowed, calls);
        } else if (voice_memo) {
          n->file = nf_new_memo(r, a, i, b, (uint64_t)budget, borrowed, calls);
        } else {
          n->file = nf_new(r, a, i, b, video ? 1 : 0, (uint64_t)budget, borrowed, calls);
        }
        if (!n->file) {
          registry = n->next;
        } else {
          registered = 1;
          n = NULL;
        }
      }
      pthread_mutex_unlock(&registry_mutex);
    }
    if (n) {
      if (n->object)
        (*env)->DeleteGlobalRef(env, n->object);
      if (mutex_ready)
        pthread_mutex_destroy(&n->io_mutex);
      free(n->scratch);
      free(n);
    }
    if (!registered)
      error(env, "Cannot retain recording loan");
  }
  if (b)
    (*env)->ReleaseStringUTFChars(env, binding, b);
  if (i)
    (*env)->ReleaseStringUTFChars(env, id, i);
  if (a)
    (*env)->ReleaseStringUTFChars(env, account, a);
  if (r)
    (*env)->ReleaseStringUTFChars(env, root, r);
}
JNIEXPORT void JNICALL JNI_NAME(nativeBorrow)(JNIEnv *env, jobject object,
                                              jstring root, jstring account,
                                              jstring id, jstring binding,
                                              jboolean video, jlong budget,
                                              jint borrowed, jboolean voice_memo) {
  borrow_original(env, object, root, account, id, binding, video, budget,
                  borrowed, 0, voice_memo, 0);
}
JNIEXPORT void JNICALL JNI_NAME(nativeBorrowInput)(JNIEnv *env, jobject object,
                                                   jstring root, jstring account,
                                                   jstring id, jstring binding,
                                                   jboolean video, jlong budget,
                                                   jint borrowed, jboolean voice_memo,
                                                   jlong expected) {
  borrow_original(env, object, root, account, id, binding, video, budget,
                  borrowed, 1, voice_memo, expected);
}
JNIEXPORT jint JNICALL JNI_NAME(nativeRead)(JNIEnv *env, jobject object,
                                            jlong offset, jbyteArray bytes,
                                            jint start, jint count) {
  node *n = enter(env, object);
  if (!n)
    return -1;
  ssize_t received = -1;
  if (bytes && offset >= 0 && start >= 0 && count > 0 && (size_t)count <= n->page) {
    jsize length = (*env)->GetArrayLength(env, bytes);
    if (start <= length && count <= length - start) {
      received = nf_read(n->file, (uint64_t)offset, n->scratch, (size_t)count);
      if (received > 0)
        (*env)->SetByteArrayRegion(env, bytes, start, (jsize)received,
                                  (jbyte *)n->scratch);
    }
  }
  leave(env, n, 0);
  if (received < 0)
    error(env, "Cannot read original closed recording file");
  return (jint)received;
}
JNIEXPORT void JNICALL JNI_NAME(nativePrepare)(JNIEnv *env, jobject object,
                                               jstring path) {
  node *n = enter(env, object);
  if (!n)
    return;
  const char *p = path ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
  if (!p || !nf_prepare(n->file, p))
    error(env, "Cannot prepare original recording file");
  if (p)
    (*env)->ReleaseStringUTFChars(env, path, p);
  leave(env, n, 0);
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeValue)(JNIEnv *env, jobject object,
                                              jboolean size) {
  node *n = enter(env, object);
  if (!n)
    return -1;
  uint64_t value = 0;
  int ok = size ? nf_size(n->file, &value) : nf_position(n->file, &value);
  leave(env, n, 0);
  if (!ok)
    error(env, "Recording file identity changed");
  return ok ? (jlong)value : -1;
}
JNIEXPORT jint JNICALL JNI_NAME(nativeWrite)(JNIEnv *env, jobject object,
                                             jbyteArray bytes, jint count,
                                             jlong offset, jboolean patch) {
  node *n = enter(env, object);
  if (!n)
    return -1;
  ssize_t written = -1;
  if (bytes && count > 0 && (size_t)count <= n->page && offset >= 0 &&
      count <= (*env)->GetArrayLength(env, bytes)) {
    (*env)->GetByteArrayRegion(env, bytes, 0, count, (jbyte *)n->scratch);
    if (!(*env)->ExceptionCheck(env))
      written =
          patch ? nf_patch(n->file, (uint64_t)offset, n->scratch, (size_t)count)
                : nf_append(n->file, n->scratch, (size_t)count);
  }
  leave(env, n, 0);
  if (written < 0)
    error(env, "Cannot write original recording file");
  return (jint)written;
}
JNIEXPORT jlong JNICALL JNI_NAME(nativeFinish)(JNIEnv *env, jobject object,
                                               jboolean finalized) {
  node *n = enter(env, object);
  if (!n)
    return 0;
  nf_closed result = nf_finish(n->file, finalized ? 1 : 0);
  leave(env, n, result.released);
  return (jlong)((result.bytes << 2) | (result.valid ? 2 : 0) |
                 (result.released ? 1 : 0));
}
