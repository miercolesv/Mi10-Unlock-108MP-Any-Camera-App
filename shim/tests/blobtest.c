#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <unistd.h>
typedef struct { uint32_t tag; uint16_t a, b; const char *id, *name, *author; struct { int (*open)(const void*, const char*, void**); } *methods; void *dso; uint64_t r[25]; } mod_t;
typedef struct { int type; uint32_t w, h; int fmt; uint32_t usage, maxb; void *priv; int ds; } st_t;
typedef struct { int version, numFds, numInts, data[1]; } nh_t;
typedef struct { st_t *stream; const nh_t **buffer; int status, acq, rel; } sb_t;
typedef struct { uint32_t fn; const void *meta; uint32_t n; const sb_t *out; } res_t;
typedef struct cbo { void (*result)(const struct cbo *, const res_t *); void (*notify)(const struct cbo *, const void *); void *req, *ret; } cbo_t;
typedef struct { int (*init)(const void *, const cbo_t *); void *configure; void *rest[16]; } ops_t;
typedef struct { uint32_t tag, version; void *module; uint64_t reserved[12]; int (*close)(void*); ops_t *ops; void *priv; } dev_t3;
static const res_t *got; static const cbo_t *self;
static void my_result(const cbo_t *o, const res_t *r) { got = r; self = o; }
static void my_notify(const cbo_t *o, const void *m) { (void)o; (void)m; }
int main(void) {
  void *h = dlopen("./camera.test.so", RTLD_NOW); mod_t *m = dlsym(h, "HMI");
  dev_t3 *d; m->methods->open(m, "0", (void**)&d);
  cbo_t mine = { my_result, my_notify, 0, 0 };
  d->ops->init(d, &mine);
  const cbo_t *(*saved)(void) = dlsym(dlopen("./camera.test.real.so", RTLD_NOW|RTLD_NOLOAD), "test_saved_cb");
  const cbo_t *hal_cb = saved();
  printf("HAL got a wrapped callback: %d\n", hal_cb != &mine);
  /* buffer: 8 MB, JPEG of 1000 bytes at start, header written 786472 bytes before the end */
  size_t N = 8u << 20; int fd = memfd_create("blob", 0); ftruncate(fd, N);
  uint8_t *p = mmap(0, N, PROT_READ|PROT_WRITE, MAP_SHARED, fd, 0); memset(p, 0, N);
  p[0] = 0xFF; p[1] = 0xD8; p[998] = 0xFF; p[999] = 0xD9;
  uint16_t id = 0x00FF; uint32_t sz = 1000; size_t off = N - 786472;
  memcpy(p + off, &id, 2); memcpy(p + off + 4, &sz, 4);
  nh_t nh = {12, 1, 0, {fd}}; const nh_t *hp = &nh;
  st_t big = {0, 12032, 9024, 0x21, 0, 0, 0, 0}, small = {0, 6016, 4512, 0x21, 0, 0, 0, 0};
  sb_t sb = {&big, &hp, 0, -1, -1}; res_t r = {1, 0, 1, &sb};
  hal_cb->result(hal_cb, &r);
  uint16_t eid; uint32_t esz; memcpy(&eid, p + N - 8, 2); memcpy(&esz, p + N - 4, 4);
  printf("forwarded to the provider with its own pointer: %d; header at end now: id 0x%04x size %u\n", self == &mine, eid, esz);
  memset(p + N - 8, 0, 8); sb.stream = &small; hal_cb->result(hal_cb, &r);
  memcpy(&eid, p + N - 8, 2); printf("27MP buffer with a missing header also fixed: %d\n", eid == 0x00FF);
  return 0;
}
