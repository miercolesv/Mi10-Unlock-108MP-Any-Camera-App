#include <dlfcn.h>
#include <stdio.h>
#include <stdint.h>
typedef struct { uint32_t tag; uint16_t a, b; const char *id, *name, *author; struct { int (*open)(const void*, const char*, void**); } *methods; void *dso; uint64_t r[25]; } mod_t;
typedef struct { int type; uint32_t w, h; int fmt; } st_t;
typedef struct { uint32_t n; st_t **s; uint32_t mode; const void *sp; } cfg_t;
typedef struct { void *init; int (*configure)(const void *, cfg_t *); void *rest[16]; } ops_t;
typedef struct { uint32_t tag, version; void *module; uint64_t reserved[12]; int (*close)(void*); ops_t *ops; void *priv; } dev_t3;
int main(void) {
  void *h = dlopen("./camera.test.so", RTLD_NOW); mod_t *m = dlsym(h, "HMI");
  dev_t3 *d; m->methods->open(m, "0", (void**)&d);
  uint32_t (*last)(void) = dlsym(dlopen("./camera.test.real.so", RTLD_NOW|RTLD_NOLOAD), "test_last_mode");
  st_t prev = {0, 1920, 1440, 0x22}, big = {0, 12032, 9024, 0x21}, mid = {0, 6016, 4512, 0x21};
  st_t *s1[] = {&prev, &big}, *s2[] = {&prev, &mid};
  cfg_t c1 = {2, s1, 0, 0}, c2 = {2, s2, 0, 0}, c3 = {2, s1, 0x8001, 0};
  d->ops->configure(d, &c1); printf("108MP, app mode 0      -> HAL got 0x%X (caller sees 0x%X)\n", last(), c1.mode);
  d->ops->configure(d, &c2); printf("27MP,  app mode 0      -> HAL got 0x%X\n", last());
  d->ops->configure(d, &c3); printf("108MP, app mode 0x8001 -> HAL got 0x%X\n", last());
  return 0;
}
