#define _GNU_SOURCE
#include "recording_file.h"
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

/* Context root + NoNetChatRecordings + account + UID + marker + output. */
enum {
  NF_PINS = 6,
  NF_ROOT = 0,
  NF_PARENT = 1,
  NF_ACCOUNT = 2,
  NF_UID = 3,
  NF_MARKER = 4,
  NF_OUTPUT = 5
};
typedef struct {
  int fd, directory, private_directory;
  char path[PATH_MAX];
  struct stat identity;
} nf_pin;
struct nf_file {
  pthread_mutex_t mutex;
  nf_calls calls;
  char root[PATH_MAX], account[65], id[25], binding[65], lock_path[PATH_MAX];
  char *marker;
  size_t marker_size, pins;
  nf_pin pin[NF_PINS];
  struct stat lock_identity;
  int lock_fd, video, attempted, prepared, failed, sealed, uncertain, read_only;
  uint64_t budget, bytes;
  nf_closed result;
};
static ssize_t ordinary_write(int fd, const void *p, size_t n, void *c) {
  (void)c;
  return write(fd, p, n);
}
static ssize_t ordinary_patch(int fd, const void *p, size_t n, off_t at,
                              void *c) {
  (void)c;
  return pwrite(fd, p, n, at);
}
static ssize_t ordinary_read(int fd, void *p, size_t n, off_t at, void *c) {
  (void)c;
  return pread(fd, p, n, at);
}
static int ordinary_sync(int fd, void *c) {
  (void)c;
  return fsync(fd);
}
static int ordinary_close(int fd, void *c) {
  (void)c;
  return close(fd);
}
static int ordinary_duplicate(int fd, void *c) {
  (void)c;
  return fcntl(fd, F_DUPFD_CLOEXEC, 0);
}
static int fail(nf_file *f) {
  f->failed = 1;
  return 0;
}
static int hex64(const char *p) {
  if (!p || strlen(p) != 64)
    return 0;
  for (size_t i = 0; i < 64; i++)
    if (!((p[i] >= '0' && p[i] <= '9') || (p[i] >= 'a' && p[i] <= 'f')))
      return 0;
  return 1;
}
static int uid24(const char *p) {
  if (!p || strlen(p) != 24)
    return 0;
  for (size_t i = 0; i < 24; i++)
    if (!((p[i] >= '0' && p[i] <= '9') || (p[i] >= 'a' && p[i] <= 'z') ||
          (p[i] >= 'A' && p[i] <= 'Z') || p[i] == '_' || p[i] == '-'))
      return 0;
  return 1;
}
static int local_root(const char *p) {
  if (!p || p[0] != '/' || strlen(p) >= PATH_MAX || p[1] == '\0')
    return 0;
  const char *part = p + 1;
  for (const char *at = part;; at++) {
    if (*at == '/' || *at == '\0') {
      size_t n = (size_t)(at - part);
      if (n == 0 || (n == 1 && part[0] == '.') ||
          (n == 2 && part[0] == '.' && part[1] == '.'))
        return 0;
      if (*at == '\0')
        return 1;
      part = at + 1;
    }
  }
}
static int regular(const struct stat *s) {
  return S_ISREG(s->st_mode) && s->st_uid == getuid() && s->st_nlink == 1;
}
static int same(const struct stat *a, const struct stat *b) {
  return a->st_dev == b->st_dev && a->st_ino == b->st_ino &&
         a->st_uid == b->st_uid &&
         (a->st_mode & S_IFMT) == (b->st_mode & S_IFMT);
}
static int pin_valid(const nf_pin *p, const struct stat *s) {
  if (!same(&p->identity, s))
    return 0;
  if (p->directory)
    return S_ISDIR(s->st_mode) && s->st_uid == getuid() &&
           (!p->private_directory || (s->st_mode & 0077) == 0);
  return regular(s) && (!p->private_directory || (s->st_mode & 0077) == 0);
}
static int pin_fd(nf_file *f, int fd, const char *path, int directory,
                  int private_directory) {
  if (fd < 0)
    return fail(f);
  if (f->pins == NF_PINS) {
    if (f->calls.close(fd, f->calls.context))
      f->uncertain = 1;
    return fail(f);
  }
  nf_pin *p = &f->pin[f->pins++];
  p->fd = fd;
  p->directory = directory;
  p->private_directory = private_directory;
  size_t n = strlen(path);
  if (n >= sizeof(p->path))
    return fail(f);
  memcpy(p->path, path, n + 1);
  if (fstat(fd, &p->identity) || !pin_valid(p, &p->identity) ||
      (fcntl(fd, F_GETFD) & FD_CLOEXEC) == 0)
    return fail(f);
  return 1;
}
static int join(char *out, size_t size, const char *parent, const char *leaf) {
  int n = snprintf(out, size, "%s/%s", parent, leaf);
  return n >= 0 && (size_t)n < size;
}
static int lock_intact(nf_file *f) {
  struct stat path, held;
  return f->lock_fd >= 0 && !lstat(f->lock_path, &path) &&
         !fstat(f->lock_fd, &held) && same(&path, &f->lock_identity) &&
         same(&held, &f->lock_identity) && regular(&path) && regular(&held) &&
         path.st_size == 0 && held.st_size == 0 &&
         (fcntl(f->lock_fd, F_GETFD) & FD_CLOEXEC) != 0;
}
static int pins_intact(nf_file *f) {
  if (!lock_intact(f))
    return 0;
  for (size_t i = 0; i < f->pins; i++) {
    struct stat path, held;
    nf_pin *p = &f->pin[i];
    if (p->fd < 0 || lstat(p->path, &path) || fstat(p->fd, &held) ||
        !pin_valid(p, &path) || !pin_valid(p, &held) ||
        (fcntl(p->fd, F_GETFD) & FD_CLOEXEC) == 0)
      return 0;
  }
  return 1;
}
static int marker_intact(nf_file *f) {
  if (f->pins <= NF_MARKER || !f->marker)
    return 0;
  int fd = f->pin[NF_MARKER].fd;
  struct stat info;
  if (fstat(fd, &info) || info.st_size < 0 ||
      (uint64_t)info.st_size != f->marker_size)
    return 0;
  /* Marker length comes from its exact locally computed representation. */
  char *readback = malloc(f->marker_size);
  if (!readback)
    return 0;
  size_t at = 0;
  int ok = 1;
  while (at < f->marker_size) {
    ssize_t n = pread(fd, readback + at, f->marker_size - at, (off_t)at);
    if (n < 0 && errno == EINTR)
      continue;
    if (n <= 0) {
      ok = 0;
      break;
    }
    at += (size_t)n;
  }
  if (ok)
    ok = !memcmp(readback, f->marker, f->marker_size) && !fstat(fd, &info) &&
         info.st_size >= 0 && (uint64_t)info.st_size == f->marker_size;
  free(readback);
  return ok;
}
static int output_intact(nf_file *f) {
  struct stat info;
  int fd = f->pin[NF_OUTPUT].fd;
  if (!pins_intact(f) || !marker_intact(f) || fstat(fd, &info) ||
      info.st_size < 0 || (uint64_t)info.st_size != f->bytes)
    return 0;
  off_t cursor = lseek(fd, 0, SEEK_CUR);
  return cursor >= 0 && (uint64_t)cursor == (f->read_only ? 0 : f->bytes);
}
static nf_file *new_file(const char *root, const char *account, const char *id,
                         const char *binding, int video, int voice_memo,
                         uint64_t budget, int borrowed, nf_calls calls) {
  if (!local_root(root) || !hex64(account) || !uid24(id) || !hex64(binding) ||
      (video != 0 && video != 1) || (voice_memo != 0 && voice_memo != 1) ||
      (video && voice_memo) ||
      !budget || budget > 2000000000ULL ||
      borrowed < 0)
    return NULL;
  nf_file *f = calloc(1, sizeof(*f));
  if (!f)
    return NULL;
  for (size_t i = 0; i < NF_PINS; i++) {
    f->pin[i].fd = -1;
  }
  f->lock_fd = -1;
  if (pthread_mutex_init(&f->mutex, NULL)) {
    free(f);
    return NULL;
  }
  strcpy(f->root, root);
  strcpy(f->account, account);
  strcpy(f->id, id);
  strcpy(f->binding, binding);
  f->budget = budget;
  f->video = video;
  f->calls = calls;
  if (!f->calls.read)
    f->calls.read = ordinary_read;
  if (!f->calls.write)
    f->calls.write = ordinary_write;
  if (!f->calls.patch)
    f->calls.patch = ordinary_patch;
  if (!f->calls.sync)
    f->calls.sync = ordinary_sync;
  if (!f->calls.close)
    f->calls.close = ordinary_close;
  if (!f->calls.duplicate)
    f->calls.duplicate = ordinary_duplicate;
  const char *format =
      voice_memo ? "{\"version\":3,\"account\":\"%s\",\"id\":\"%s\","
                   "\"purpose\":\"voiceMemo\",\"binding\":\"%s\"}"
                 : video ? "{\"version\":2,\"account\":\"%s\",\"id\":\"%s\",\"kind\":"
                           "\"audioVideo\",\"container\":\"mp4\",\"binding\":\"%s\"}"
                         : "{\"version\":1,\"account\":\"%s\",\"id\":\"%s\",\"binding\":\"%s\"}";
  int needed = snprintf(NULL, 0, format, account, id, binding);
  if (needed < 0) {
    f->failed = 1;
    return f;
  }
  f->marker_size = (size_t)needed;
  f->marker = malloc(f->marker_size + 1);
  if (!f->marker) {
    f->failed = 1;
    return f;
  }
  snprintf(f->marker, f->marker_size + 1, format, account, id, binding);
  /* This exact duplicate must exist before the caller yields to a worker. */
  f->lock_fd = f->calls.duplicate(borrowed, f->calls.context);
  if (f->lock_fd < 0)
    f->failed = 1;
  return f;
}
nf_file *nf_new(const char *root, const char *account, const char *id,
                const char *binding, int video, uint64_t budget, int borrowed,
                nf_calls calls) {
  return new_file(root, account, id, binding, video, 0, budget, borrowed, calls);
}
nf_file *nf_new_memo(const char *root, const char *account, const char *id,
                     const char *binding, uint64_t budget, int borrowed, nf_calls calls) {
  return new_file(root, account, id, binding, 0, 1, budget, borrowed, calls);
}
nf_file *nf_new_reader(const char *root, const char *account, const char *id,
                      const char *binding, int video, int voice_memo, uint64_t budget,
                      uint64_t expected_bytes, int borrowed, nf_calls calls) {
  if (!expected_bytes || expected_bytes > budget)
    return NULL;
  nf_file *f = new_file(root, account, id, binding, video, voice_memo, budget, borrowed, calls);
  if (f) {
    f->read_only = 1;
    f->bytes = expected_bytes;
  }
  return f;
}
int nf_prepare(nf_file *f, const char *requested) {
  if (!f) {
    return 0;
  }
  pthread_mutex_lock(&f->mutex);
  if (f->attempted || f->sealed || f->failed) {
    pthread_mutex_unlock(&f->mutex);
    return 0;
  }
  f->attempted = 1;
  char path[PATH_MAX], next[PATH_MAX],
      lock_name[sizeof(".NoNetChatRecordings_.lock") + 64];
  int ok = 0;
  int n = snprintf(lock_name, sizeof(lock_name), ".NoNetChatRecordings_%s.lock",
                   f->account);
  if (n < 0 || (size_t)n >= sizeof(lock_name) ||
      !join(f->lock_path, sizeof(f->lock_path), f->root, lock_name))
    goto done;
  if (fstat(f->lock_fd, &f->lock_identity) || !regular(&f->lock_identity) ||
      !lock_intact(f) || flock(f->lock_fd, LOCK_EX | LOCK_NB))
    goto done;
  if (!pin_fd(f, open(f->root, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC),
              f->root, 1, 0))
    goto done;
  strcpy(path, f->root);
  const char *parts[3] = {"NoNetChatRecordings", f->account, f->id};
  for (size_t i = 0; i < 3; i++) {
    if (!join(next, sizeof(next), path, parts[i]))
      goto done;
    int parent = f->pin[f->pins - 1].fd;
    if (!pin_fd(f,
                openat(parent, parts[i],
                       O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC),
                next, 1, 1) ||
        !pins_intact(f))
      goto done;
    strcpy(path, next);
  }
  if (!join(next, sizeof(next), path, ".owner"))
    goto done;
  if (!pin_fd(f,
              openat(f->pin[NF_UID].fd, ".owner",
                     O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC),
              next, 0, 0) ||
      !pins_intact(f) || !marker_intact(f))
    goto done;
  const char *name = f->video ? "video.mp4" : "audio.m4a";
  if (!join(next, sizeof(next), path, name) || !requested ||
      strcmp(next, requested) || !pins_intact(f) || !marker_intact(f))
    goto done;
  if (!pin_fd(f,
              openat(f->pin[NF_UID].fd, name,
                     (f->read_only ? O_RDONLY : O_RDWR | O_CREAT | O_EXCL) |
                         O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC,
                     0600),
              next, 0, 1) ||
      !output_intact(f))
    goto done;
  f->prepared = 1;
  ok = 1;
done:
  if (!ok) {
    fail(f);
  }
  pthread_mutex_unlock(&f->mutex);
  return ok;
}
static ssize_t io(nf_file *f, uint64_t offset, const void *data, size_t count,
                  int patch) {
  if (!f) {
    return -1;
  }
  pthread_mutex_lock(&f->mutex);
  ssize_t result = -1;
  if (!patch)
    offset = f->bytes;
  if (f->read_only || f->sealed || f->failed || !f->prepared || !data || !count ||
      offset > f->budget || count > f->budget - offset ||
      (patch && (offset > f->bytes || count > f->bytes - offset)) ||
      (!patch && offset != f->bytes) || !output_intact(f))
    goto done;
  do {
    result = patch ? f->calls.patch(f->pin[NF_OUTPUT].fd, data, count,
                                    (off_t)offset, f->calls.context)
                   : f->calls.write(f->pin[NF_OUTPUT].fd, data, count,
                                    f->calls.context);
  } while (result < 0 && errno == EINTR);
  if (result <= 0 || (size_t)result > count) {
    result = -1;
    goto done;
  }
  if (!patch)
    f->bytes += (uint64_t)result;
  if (!output_intact(f))
    result = -1;
done:
  if (result < 0)
    fail(f);
  pthread_mutex_unlock(&f->mutex);
  return result;
}
ssize_t nf_append(nf_file *f, const void *data, size_t count) {
  return io(f, 0, data, count, 0);
}
ssize_t nf_patch(nf_file *f, uint64_t at, const void *data, size_t count) {
  return io(f, at, data, count, 1);
}
ssize_t nf_read(nf_file *f, uint64_t at, void *data, size_t count) {
  if (!f)
    return -1;
  pthread_mutex_lock(&f->mutex);
  ssize_t result = -1;
  if (!f->read_only || f->sealed || f->failed || !f->prepared || !data ||
      !count || count > (size_t)SSIZE_MAX || !output_intact(f))
    goto done;
  if (at >= f->bytes) {
    result = 0;
    goto done;
  }
  if ((uint64_t)count > f->bytes - at)
    count = (size_t)(f->bytes - at);
  do {
    result = f->calls.read(f->pin[NF_OUTPUT].fd, data, count, (off_t)at,
                          f->calls.context);
  } while (result < 0 && errno == EINTR);
  if (result <= 0 || (size_t)result > count || !output_intact(f))
    result = -1;
done:
  if (result < 0)
    fail(f);
  pthread_mutex_unlock(&f->mutex);
  return result;
}
static int value(nf_file *f, uint64_t *out, int size) {
  if (!f || !out) {
    return 0;
  }
  pthread_mutex_lock(&f->mutex);
  int ok = !f->sealed && !f->failed && f->prepared && output_intact(f);
  if (ok) {
    if (size) {
      struct stat info;
      ok = !fstat(f->pin[NF_OUTPUT].fd, &info) && info.st_size >= 0;
      if (ok)
        *out = (uint64_t)info.st_size;
    } else
      *out = f->bytes;
  }
  if (!ok) {
    fail(f);
  }
  pthread_mutex_unlock(&f->mutex);
  return ok;
}
int nf_position(nf_file *f, uint64_t *out) { return value(f, out, 0); }
int nf_size(nf_file *f, uint64_t *out) { return value(f, out, 1); }
static void close_once(nf_file *f, int *fd) {
  if (*fd >= 0) {
    int original = *fd;
    *fd = -1;
    if (f->calls.close(original, f->calls.context))
      f->uncertain = 1;
  }
}
nf_closed nf_finish(nf_file *f, int finalized) {
  nf_closed absent = {0, 0, 0};
  if (!f)
    return absent;
  pthread_mutex_lock(&f->mutex);
  if (f->sealed) {
    nf_closed result = f->result;
    pthread_mutex_unlock(&f->mutex);
    return result;
  }
  f->sealed = 1;
  if (!f->prepared || !finalized || !output_intact(f))
    f->failed = 1;
  if (!f->read_only && f->pins > NF_OUTPUT && f->pin[NF_OUTPUT].fd >= 0 &&
      f->calls.sync(f->pin[NF_OUTPUT].fd, f->calls.context))
    f->failed = 1;
  for (size_t i = f->pins; i > 0; i--)
    close_once(f, &f->pin[i - 1].fd);
  if (!f->uncertain)
    close_once(f, &f->lock_fd);
  f->result.released = !f->uncertain && f->lock_fd < 0;
  f->result.valid = f->result.released && !f->failed;
  f->result.bytes = f->bytes;
  nf_closed result = f->result;
  pthread_mutex_unlock(&f->mutex);
  return result;
}
int nf_destroy(nf_file *f) {
  if (!f) {
    return 1;
  }
  if (!f->sealed) {
    nf_finish(f, 0);
  }
  if (!f->result.released) {
    return 0;
  }
  pthread_mutex_destroy(&f->mutex);
  free(f->marker);
  free(f);
  return 1;
}
