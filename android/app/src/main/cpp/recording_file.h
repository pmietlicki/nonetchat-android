#ifndef NONET_ANDROID_RECORDING_FILE_H
#define NONET_ANDROID_RECORDING_FILE_H
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

/* Owned POSIX output only. No capture, peer path, playback or SQL authority. */
typedef struct nf_file nf_file;
typedef struct {
  ssize_t (*write)(int, const void *, size_t, void *);
  ssize_t (*patch)(int, const void *, size_t, off_t, void *);
  int (*sync)(int, void *);
  int (*close)(int, void *);
  int (*duplicate)(int, void *);
  void *context;
  ssize_t (*read)(int, void *, size_t, off_t, void *);
} nf_calls;
typedef struct {
  int released, valid;
  uint64_t bytes;
} nf_closed;

/* Owns a duplicate, never unlocks/closes the borrowed account descriptor.
 * NULL owns no resources. Every returned owner, including partial
 * initialization failures, must be drained through nf_finish. */
nf_file *nf_new(const char *trusted_root, const char *account, const char *id,
                const char *binding, int video, uint64_t budget, int borrowed,
                nf_calls calls);
nf_file *nf_new_memo(const char *trusted_root, const char *account, const char *id,
                     const char *binding, uint64_t budget, int borrowed, nf_calls calls);
/* Existing closed output only; the exact expected size comes from the local
 * inspection/catalogue, never from a peer. No read grants playback or validity. */
nf_file *nf_new_reader(const char *trusted_root, const char *account, const char *id,
                      const char *binding, int video, int voice_memo, uint64_t budget,
                      uint64_t expected_bytes, int borrowed, nf_calls calls);
ssize_t nf_read(nf_file *, uint64_t offset, void *, size_t);
int nf_prepare(nf_file *, const char *requested_path);
ssize_t nf_append(nf_file *, const void *, size_t);
ssize_t nf_patch(nf_file *, uint64_t offset, const void *, size_t);
int nf_position(nf_file *, uint64_t *);
int nf_size(nf_file *, uint64_t *);
nf_closed nf_finish(nf_file *, int container_finalized);
/* Returns 0 and retains uncertain owners; never retries a recycled integer. */
int nf_destroy(nf_file *);
#endif
