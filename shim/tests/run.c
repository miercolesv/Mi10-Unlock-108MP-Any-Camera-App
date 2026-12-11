#include <system/camera_metadata.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
typedef struct hw_module_methods_t { int (*open)(const void*, const char*, void**); } hw_module_methods_t;
typedef struct { uint32_t tag; uint16_t a, b; const char *id, *name, *author; hw_module_methods_t *methods; void *dso; uint64_t reserved[25]; } hw_module_t;
typedef struct { int facing, orientation; uint32_t device_version; const camera_metadata_t *st; int cost; char **cd; size_t cdl; } camera_info_t;
typedef struct { hw_module_t common; int (*n)(void); int (*gci)(int, camera_info_t*); } camera_module_t;
static void dump(const camera_metadata_t *m, uint32_t tag, int is64) {
  camera_metadata_ro_entry_t e;
  if (find_camera_metadata_ro_entry(m, tag, &e)) { printf("  tag %x missing\n", tag); return; }
  printf("  tag %x count %zu:", tag, e.count);
  for (size_t i = 0; i < e.count; i += 4) printf(is64 ? " [%lld %lld %lld %lld]" : " [%d %d %d %d]",
     is64 ? (long long)e.data.i64[i] : e.data.i32[i], is64 ? (long long)e.data.i64[i+1] : e.data.i32[i+1],
     is64 ? (long long)e.data.i64[i+2] : e.data.i32[i+2], is64 ? (long long)e.data.i64[i+3] : e.data.i32[i+3]);
  printf("\n");
}
int main(void) {
  void *h = dlopen("./camera.test.so", RTLD_NOW);  /* like hw_get_module: dlopen + dlsym("HMI") */
  if (!h) { printf("dlopen: %s\n", dlerror()); return 1; }
  camera_module_t *hmi = dlsym(h, "HMI");
  printf("HMI tag %x id %s name %s n=%d\n", hmi->common.tag, hmi->common.id, hmi->common.name, hmi->n());
  for (int id = 0; id < 2; id++) {
    camera_info_t ci; int r = hmi->gci(id, &ci);
    printf("camera %d r=%d validate=%d\n", id, r, validate_camera_metadata_structure(ci.st, NULL));
    dump(ci.st, ANDROID_SCALER_AVAILABLE_STREAM_CONFIGURATIONS, 0);
    dump(ci.st, ANDROID_SCALER_AVAILABLE_MIN_FRAME_DURATIONS, 1);
    dump(ci.st, ANDROID_SCALER_AVAILABLE_STALL_DURATIONS, 1);
    camera_info_t c2; hmi->gci(id, &c2); printf("  second call same pointer: %d\n", c2.st == ci.st);
  }
  void *dev; hmi->common.methods->open(&hmi->common, "0", &dev);
  void *r = dlopen("./camera.test.real.so", RTLD_NOW); int (*w)(void) = dlsym(r, "test_opened_with_real");
  printf("open forwarded with the real module pointer: %d\n", w());
  return 0;
}
