#include <system/camera_metadata.h>
#include <system/camera_vendor_tags.h>
#include <string.h>
#include <stdint.h>
#include <stdbool.h>
/* same ABI as in the shim */
typedef struct hw_module_methods_t { int (*open)(const void*, const char*, void**); } hw_module_methods_t;
typedef struct { uint32_t tag; uint16_t a, b; const char *id, *name, *author; hw_module_methods_t *methods; void *dso; uint64_t reserved[25]; } hw_module_t;
typedef struct { int facing, orientation; uint32_t device_version; const camera_metadata_t *st; int cost; char **cd; size_t cdl; } camera_info_t;
typedef struct {
  hw_module_t common; int (*n)(void); int (*gci)(int, camera_info_t*); void *f3, *f4;
  int (*open_legacy)(const void*, const char*, uint32_t, void**); void *f6, *f7;
  int (*gpci)(int, camera_metadata_t**); void *f9, *f10; void *res[2];
} camera_module_t;
static int vt_type(const vendor_tag_ops_t *o, uint32_t t) { (void)o; return t == 0x802C0001u ? TYPE_INT32 : -1; }
static int vt_count(const vendor_tag_ops_t *o) { (void)o; return 1; }
static void vt_all(const vendor_tag_ops_t *o, uint32_t *t) { (void)o; t[0] = 0x802C0001u; }
static const char *vt_sec(const vendor_tag_ops_t *o, uint32_t t) { (void)o; (void)t; return "org.codeaurora.qcamera3.quadra_cfa"; }
static const char *vt_name(const vendor_tag_ops_t *o, uint32_t t) { (void)o; (void)t; return "qcfa_dimension"; }
static vendor_tag_ops_t ops = { .get_tag_count = vt_count, .get_all_tags = vt_all, .get_section_name = vt_sec, .get_tag_name = vt_name, .get_tag_type = vt_type };
static camera_metadata_t *meta[2];
static int opened_with_real = 0;
extern camera_module_t HMI;
typedef struct { uint32_t tag, version; void *module; uint64_t reserved[12]; int (*close)(void*); } hwdev;
typedef struct { int type; uint32_t w, h; int fmt; } st_t;
typedef struct { uint32_t n; st_t **s; uint32_t mode; const void *sp; } cfg_t;
typedef struct { int (*init)(const void *, const void *); int (*configure)(const void *, cfg_t *); void *rest[16]; } ops_t;
typedef struct { hwdev common; ops_t *ops; void *priv; } dev_t3;
static uint32_t last_mode = 999;
static int fake_configure(const void *d, cfg_t *c) { (void)d; last_mode = c->mode; return 0; }
static const void *saved_cb;
static int fake_init(const void *d, const void *cb) { (void)d; saved_cb = cb; return 0; }
const void *test_saved_cb(void) { return saved_cb; }
static ops_t fake_ops = { fake_init, fake_configure, {0} };
static dev_t3 fake_dev = { { 0x48574454, 0x305, 0, {0}, 0 }, &fake_ops, 0 };
uint32_t test_last_mode(void) { return last_mode; }
static int my_open(const void *m, const char *id, void **d) { (void)id; opened_with_real = (m == &HMI); *d = &fake_dev; return 0; }
static hw_module_methods_t methods = { my_open };
static camera_metadata_t *build(int qcfa) {
  camera_metadata_t *m = allocate_camera_metadata(16, 4096);
  int32_t sc[] = {35,6016,4512,0, 33,6016,4512,0, 32,12032,9024,0, 34,1920,1080,0};
  int64_t md[] = {35,6016,4512,100000000, 33,6016,4512,100000000, 32,12032,9024,200000000};
  int64_t st[] = {33,6016,4512,176437248};
  int32_t pa[] = {12032, 9024}; int32_t q[] = {12032, 9024}; int32_t jm = 49207304;
  add_camera_metadata_entry(m, ANDROID_SCALER_AVAILABLE_STREAM_CONFIGURATIONS, sc, 16);
  add_camera_metadata_entry(m, ANDROID_SCALER_AVAILABLE_MIN_FRAME_DURATIONS, md, 12);
  add_camera_metadata_entry(m, ANDROID_SCALER_AVAILABLE_STALL_DURATIONS, st, 4);
  add_camera_metadata_entry(m, ANDROID_JPEG_MAX_SIZE, &jm, 1);
  if (qcfa) { if (add_camera_metadata_entry(m, 0x802C0001u, q, 2)) return NULL; }
  else { int32_t small[] = {5184, 3880}; add_camera_metadata_entry(m, ANDROID_SENSOR_INFO_PIXEL_ARRAY_SIZE, small, 2); }
  (void)pa;
  return m;
}
static int gci(int id, camera_info_t *i) {
  if (!meta[0]) { set_camera_metadata_vendor_ops(&ops); meta[0] = build(1); meta[1] = build(0); }
  memset(i, 0, sizeof *i); i->device_version = 0x305; i->st = meta[id & 1]; return 0;
}
static int nc(void) { return 2; }
int test_opened_with_real(void) { return opened_with_real; }
camera_module_t HMI = { .common = { .tag = 0x48574d54, .a = 0x205, .id = "camera", .name = "fake QCamera", .methods = &methods }, .n = nc, .gci = gci };
int ChiEntry(void){ return 4242; }
