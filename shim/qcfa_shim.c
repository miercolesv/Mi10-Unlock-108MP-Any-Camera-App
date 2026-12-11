/*
 * qcfa_shim: wrapper for the vendor camera HAL module (camera.<hw>.so).
 *
 * Links the original module (copied next to it as camera.<hw>.real.so) as a DT_NEEDED dependency,
 * so dlsym() on this module by other vendor libs (e.g. ChiEntry looked up by com.qti.chi.override.so)
 * resolves to the original. Forwards every HAL call,
 * and in get_camera_info / get_physical_camera_info adds the quad-CFA full size (taken from the
 * vendor tag org.codeaurora.qcamera3.quadra_cfa.qcfa_dimension) to the public stream
 * configuration list as YUV_420_888 and BLOB (JPEG) outputs, with matching min-frame and stall
 * durations. Cameras without that tag are passed through untouched.
 *
 * Env/props: none. Disable by disabling the Magisk module.
 */
#include <dlfcn.h>
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <pthread.h>
#include <android/log.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

#define TAG "qcfa_shim"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)


/* ---- minimal copies of the AOSP HAL ABI (hardware/hardware.h, camera_common.h) ---- */
struct hw_module_t;
struct hw_device_t;
typedef struct hw_module_methods_t {
    int (*open)(const struct hw_module_t *module, const char *id, struct hw_device_t **device);
} hw_module_methods_t;

typedef struct hw_module_t {
    uint32_t tag;
    uint16_t module_api_version;
    uint16_t hal_api_version;
    const char *id;
    const char *name;
    const char *author;
    hw_module_methods_t *methods;
    void *dso;
    uint64_t reserved[32 - 7];
} hw_module_t;

typedef struct camera_metadata camera_metadata_t;

typedef struct camera_info {
    int facing;
    int orientation;
    uint32_t device_version;
    const camera_metadata_t *static_camera_characteristics;
    int resource_cost;
    char **conflicting_devices;
    size_t conflicting_devices_length;
} camera_info_t;

typedef struct camera_module {
    hw_module_t common;
    int (*get_number_of_cameras)(void);
    int (*get_camera_info)(int camera_id, struct camera_info *info);
    int (*set_callbacks)(const void *callbacks);
    void (*get_vendor_tag_ops)(void *ops);
    int (*open_legacy)(const struct hw_module_t *module, const char *id, uint32_t halVersion, struct hw_device_t **device);
    int (*set_torch_mode)(const char *camera_id, bool enabled);
    int (*init)(void);
    int (*get_physical_camera_info)(int physical_camera_id, camera_metadata_t **static_metadata);
    int (*is_stream_combination_supported)(int camera_id, const void *streams);
    void (*notify_device_state_change)(uint64_t deviceState);
    void *reserved[2];
} camera_module_t;

typedef struct camera_metadata_entry {
    size_t index;
    uint32_t tag;
    uint8_t type;
    size_t count;
    union { uint8_t *u8; int32_t *i32; float *f; int64_t *i64; double *d; void *r; } data;
} camera_metadata_entry_t;

#define HARDWARE_MODULE_TAG 0x48574d54 /* 'HWMT' */

/* ---- camera3 device ABI (hardware/camera3.h), only what we touch ---- */
typedef struct hw_device_t {
    uint32_t tag;
    uint32_t version;
    struct hw_module_t *module;
    uint64_t reserved[12];
    int (*close)(struct hw_device_t *device);
} hw_device_t;

typedef struct camera3_stream {
    int stream_type;
    uint32_t width;
    uint32_t height;
    int format;
    uint32_t usage;
    uint32_t max_buffers;
    void *priv;
    int data_space;
} camera3_stream_t;   /* prefix only; never allocated here */

typedef struct native_handle { int version; int numFds; int numInts; int data[0]; } native_handle_t;

typedef struct camera3_stream_buffer {
    camera3_stream_t *stream;
    const native_handle_t **buffer;
    int status;
    int acquire_fence;
    int release_fence;
} camera3_stream_buffer_t;

typedef struct camera3_capture_result {
    uint32_t frame_number;
    const camera_metadata_t *result;
    uint32_t num_output_buffers;
    const camera3_stream_buffer_t *output_buffers;
    /* rest unused */
} camera3_capture_result_t;

typedef struct camera3_callback_ops {
    void (*process_capture_result)(const struct camera3_callback_ops *, const camera3_capture_result_t *);
    void (*notify)(const struct camera3_callback_ops *, const void *msg);
    int (*request_stream_buffers)(const struct camera3_callback_ops *, uint32_t, const void *, uint32_t *, void *);
    void (*return_stream_buffers)(const struct camera3_callback_ops *, uint32_t, const camera3_stream_buffer_t *const *);
} camera3_callback_ops_t;

typedef struct camera3_stream_configuration {
    uint32_t num_streams;
    camera3_stream_t **streams;
    uint32_t operation_mode;
    const camera_metadata_t *session_parameters;
} camera3_stream_configuration_t;

struct camera3_device;
typedef struct camera3_device_ops {
    int (*initialize)(const struct camera3_device *, const camera3_callback_ops_t *callback_ops);
    int (*configure_streams)(const struct camera3_device *, camera3_stream_configuration_t *stream_list);
    void *rest[16];   /* register_stream_buffers ... reserved: copied verbatim */
} camera3_device_ops_t;

typedef struct camera3_device {
    hw_device_t common;
    camera3_device_ops_t *ops;
    void *priv;
} camera3_device_t;

/* Operating mode the MIUI camera uses for 108MP; it makes the HAL run the full-resolution remosaic */
#define OPMODE_ULTRA_PIXEL 0x80F3
static camera3_device_ops_t shim_ops;
static int (*real_initialize)(const struct camera3_device *, const camera3_callback_ops_t *);
static int (*real_configure)(const struct camera3_device *, camera3_stream_configuration_t *);
static pthread_mutex_t ops_lock = PTHREAD_MUTEX_INITIALIZER;

/* ---- libcamera_metadata (resolved at runtime) ---- */
static camera_metadata_t *(*p_allocate)(size_t, size_t);
static camera_metadata_t *(*p_clone)(const camera_metadata_t *);
static void (*p_free)(camera_metadata_t *);
static int (*p_find)(camera_metadata_t *, uint32_t, camera_metadata_entry_t *);
static int (*p_update)(camera_metadata_t *, size_t, const void *, size_t, camera_metadata_entry_t *);
static int (*p_add)(camera_metadata_t *, uint32_t, const void *, size_t);
static size_t (*p_entry_count)(const camera_metadata_t *);
static size_t (*p_data_count)(const camera_metadata_t *);
static int (*p_append)(camera_metadata_t *, const camera_metadata_t *);

#define TAG_STREAM_CONFIGS 0xD000A
#define TAG_MIN_FRAME_DURATIONS 0xD000B
#define TAG_STALL_DURATIONS 0xD000C
#define TAG_PIXEL_ARRAY 0xF0006
#define TAG_JPEG_MAX_SIZE 0x70008
#define TAG_QCFA_DIMENSION 0x802C0001u /* org.codeaurora.qcamera3.quadra_cfa.qcfa_dimension on this HAL */

#define FMT_BLOB 33
#define FMT_YUV 35

static camera_module_t *real;
static camera_module_t shim_module;
static hw_module_methods_t shim_methods;
static pthread_once_t once = PTHREAD_ONCE_INIT;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
#define MAX_IDS 64
static camera_metadata_t *patched[MAX_IDS];
static camera_metadata_t *patched_phys[MAX_IDS];

static char real_path[512];

/* The original module sits next to this one: camera.X.so -> camera.X.real.so */
static void load_real(void) {
    Dl_info di;
    if (!dladdr((void *) &load_real, &di) || !di.dli_fname) { LOGE("dladdr failed"); return; }
    size_t n = strlen(di.dli_fname);
    if (n < 4 || n + 6 >= sizeof(real_path)) { LOGE("odd path %s", di.dli_fname); return; }
    memcpy(real_path, di.dli_fname, n - 3);
    strcpy(real_path + n - 3, ".real.so");
    /* Already loaded as our DT_NEEDED (so dlsym on this module also finds ChiEntry etc. in it) */
    void *h = dlopen(real_path, RTLD_NOW | RTLD_NOLOAD);
    if (!h) h = dlopen(real_path, RTLD_NOW | RTLD_LOCAL);
    if (!h) { LOGE("dlopen %s failed: %s", real_path, dlerror()); return; }
    real = (camera_module_t *) dlsym(h, "HMI");
    if (!real) { LOGE("HMI not found in %s", real_path); return; }
    void *m = dlopen("libcamera_metadata.so", RTLD_NOW);
    if (!m) { LOGE("libcamera_metadata: %s", dlerror()); return; }
    p_allocate = dlsym(m, "allocate_camera_metadata");
    p_clone = dlsym(m, "clone_camera_metadata");
    p_free = dlsym(m, "free_camera_metadata");
    p_find = dlsym(m, "find_camera_metadata_entry");
    p_update = dlsym(m, "update_camera_metadata_entry");
    p_add = dlsym(m, "add_camera_metadata_entry");
    p_entry_count = dlsym(m, "get_camera_metadata_entry_count");
    p_data_count = dlsym(m, "get_camera_metadata_data_count");
    p_append = dlsym(m, "append_camera_metadata");
    LOGI("loaded %s (module api 0x%x, %s)", real_path, real->common.module_api_version, real->common.name);
}

static bool have_size(const camera_metadata_entry_t *e, int fmt, int w, int h) {
    for (size_t i = 0; i + 3 < e->count; i += 4)
        if (e->data.i32[i] == fmt && e->data.i32[i + 1] == w && e->data.i32[i + 2] == h && e->data.i32[i + 3] == 0)
            return true;
    return false;
}

/* Replace (or add) an entry with old data + extra appended. */
static int grow_entry(camera_metadata_t *m, uint32_t tag, const void *extra, size_t extra_count, size_t elem) {
    camera_metadata_entry_t e;
    if (p_find(m, tag, &e) != 0) return p_add(m, tag, extra, extra_count);
    size_t n = e.count + extra_count;
    void *buf = malloc(n * elem);
    if (!buf) return -1;
    memcpy(buf, e.data.r, e.count * elem);
    memcpy((char *) buf + e.count * elem, extra, extra_count * elem);
    int r = p_update(m, e.index, buf, n, NULL);
    free(buf);
    return r;
}

/* Returns a patched copy, or NULL when the camera has no quad-CFA dimension (or nothing to add). */
static camera_metadata_t *patch(const camera_metadata_t *src, int id, const char *kind) {
    if (!src || !p_clone) return NULL;
    camera_metadata_t *tmp = p_clone(src);
    if (!tmp) return NULL;
    camera_metadata_entry_t q, sc;
    if (p_find(tmp, TAG_STREAM_CONFIGS, &sc) != 0) { p_free(tmp); return NULL; }
    /* Quad-CFA full size from the vendor tag; fall back to a pixel array of 8000+ px width */
    if (p_find(tmp, TAG_QCFA_DIMENSION, &q) != 0 || q.count < 2 || q.type != 1 /* TYPE_INT32 */) {
        if (p_find(tmp, TAG_PIXEL_ARRAY, &q) != 0 || q.count < 2 || q.data.i32[0] < 8000) { p_free(tmp); return NULL; }
    }
    int W = q.data.i32[0], H = q.data.i32[1];
    if (W < 4000 || H < 3000) { p_free(tmp); return NULL; }
    int sizes[2][2] = {{W, H}, {W, (W * 9 / 16) & ~1}};
    int fmts[2] = {FMT_YUV, FMT_BLOB};
    int32_t cfg[16]; int64_t dur[16], stall[16];
    size_t nc = 0, nd = 0, ns = 0;
    for (int s = 0; s < 2; s++)
        for (int f = 0; f < 2; f++) {
            if (have_size(&sc, fmts[f], sizes[s][0], sizes[s][1])) continue;
            cfg[nc++] = fmts[f]; cfg[nc++] = sizes[s][0]; cfg[nc++] = sizes[s][1]; cfg[nc++] = 0; /* OUTPUT */
            dur[nd++] = fmts[f]; dur[nd++] = sizes[s][0]; dur[nd++] = sizes[s][1]; dur[nd++] = 400000000LL;
            stall[ns++] = fmts[f]; stall[ns++] = sizes[s][0]; stall[ns++] = sizes[s][1];
            stall[ns++] = fmts[f] == FMT_BLOB ? 700000000LL : 0;
        }
    if (nc == 0) { p_free(tmp); return NULL; }
    /* Largest JPEG area listed before patching: the HAL sizes JPEG buffers relative to it */
    int64_t old_jpeg_area = 0;
    for (size_t i = 0; i + 3 < sc.count; i += 4)
        if (sc.data.i32[i] == FMT_BLOB && sc.data.i32[i + 3] == 0) {
            int64_t a = (int64_t) sc.data.i32[i + 1] * sc.data.i32[i + 2];
            if (a > old_jpeg_area) old_jpeg_area = a;
        }
    /* Room for the extra data: fresh buffer with spare capacity, then append the original. */
    size_t extra_bytes = nc * 4 + (nd + ns) * 8 + 256;
    camera_metadata_t *m = p_allocate(p_entry_count(src) + 8, p_data_count(src) + extra_bytes);
    p_free(tmp);
    if (!m || p_append(m, src) != 0) { if (m) p_free(m); LOGE("append failed for %s %d", kind, id); return NULL; }
    if (grow_entry(m, TAG_STREAM_CONFIGS, cfg, nc, 4) != 0 ||
        grow_entry(m, TAG_MIN_FRAME_DURATIONS, dur, nd, 8) != 0 ||
        grow_entry(m, TAG_STALL_DURATIONS, stall, ns, 8) != 0) {
        LOGE("update failed for %s %d", kind, id);
        p_free(m);
        return NULL;
    }
    /* Scale android.jpeg.maxSize so the framework's 108MP BLOB buffer matches what the HAL expects */
    camera_metadata_entry_t js;
    if (old_jpeg_area > 0 && p_find(m, TAG_JPEG_MAX_SIZE, &js) == 0 && js.count == 1) {
        /* Same shape as the framework's getJpegBufferSize(); matches the HAL's own 108MP size exactly */
        const int64_t kMin = 256 * 1024 + 8;
        int64_t nsz = ((int64_t) js.data.i32[0] - kMin) * W * H / old_jpeg_area + kMin - 8;
        if (nsz > js.data.i32[0] && nsz < 0x7fffffff) {
            int32_t v = (int32_t) nsz;
            LOGI("%s %d: jpeg.maxSize %d -> %d", kind, id, js.data.i32[0], v);
            p_update(m, js.index, &v, 1, NULL);
        }
    }
    LOGI("%s %d: added %zu YUV/JPEG outputs at %dx%d and %dx%d", kind, id, nc / 4, W, H, sizes[1][0], sizes[1][1]);
    return m;
}

static int shim_get_camera_info(int id, struct camera_info *info) {
    int r = real->get_camera_info(id, info);
    if (r != 0 || !info || id < 0 || id >= MAX_IDS) return r;
    pthread_mutex_lock(&lock);
    if (!patched[id]) patched[id] = patch(info->static_camera_characteristics, id, "camera");
    if (patched[id]) info->static_camera_characteristics = patched[id];
    pthread_mutex_unlock(&lock);
    return r;
}

static int shim_get_physical_camera_info(int id, camera_metadata_t **md) {
    int r = real->get_physical_camera_info(id, md);
    if (r != 0 || !md || !*md || id < 0 || id >= MAX_IDS) return r;
    pthread_mutex_lock(&lock);
    if (!patched_phys[id]) patched_phys[id] = patch(*md, id, "physical camera");
    if (patched_phys[id]) *md = patched_phys[id];
    pthread_mutex_unlock(&lock);
    return r;
}

static int shim_configure_streams(const struct camera3_device *d, camera3_stream_configuration_t *cfg) {
    if (cfg && cfg->operation_mode == 0 && cfg->streams) {
        for (uint32_t i = 0; i < cfg->num_streams; i++) {
            camera3_stream_t *st = cfg->streams[i];
            if (st && st->stream_type == 0 /* OUTPUT */ && st->width >= 12000) {
                LOGI("108MP stream %ux%u fmt 0x%x: using operating mode 0x%X", st->width, st->height, st->format, OPMODE_ULTRA_PIXEL);
                cfg->operation_mode = OPMODE_ULTRA_PIXEL;
                int r = real_configure(d, cfg);
                cfg->operation_mode = 0;
                return r;
            }
        }
    }
    return real_configure(d, cfg);
}

/* ---- JPEG blob header fix-up ----
 * The framework finds the JPEG length in a camera3_jpeg_blob {u16 id=0x00FF; u32 size} at the very
 * end of the BLOB buffer. For the added 108MP size this HAL writes it a bit earlier, so apps got the
 * whole buffer (~197 MB). If the header is not at the end, find it near the end and copy it there. */
#define BLOB_FMT 0x21
#define JPEG_BLOB_ID 0x00FF
struct dma_buf_sync { uint64_t flags; };
#define DMA_BUF_SYNC_RW 3
#define DMA_BUF_SYNC_START 0
#define DMA_BUF_SYNC_END 4
#define DMA_BUF_IOCTL_SYNC _IOW('b', 0, struct dma_buf_sync)
#define SEARCH_WINDOW (32u << 20)

static void fix_blob(const camera3_stream_buffer_t *b) {
    if (!b || !b->stream || b->stream->format != BLOB_FMT || b->status != 0 || !b->buffer || !*b->buffer) return;
    const native_handle_t *h = *b->buffer;
    if (h->numFds < 1) return;
    if (b->release_fence >= 0) {
        struct pollfd pf = { .fd = b->release_fence, .events = POLLIN };
        if (poll(&pf, 1, 3000) <= 0) { LOGE("blob fence wait failed"); return; }
    }
    int fd = h->data[0];
    off_t size = lseek(fd, 0, SEEK_END);
    if (size < (off_t) (1 << 20)) return;
    uint8_t *p = mmap(NULL, (size_t) size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) { LOGE("blob mmap failed"); return; }
    struct dma_buf_sync sy = { DMA_BUF_SYNC_START | DMA_BUF_SYNC_RW };
    ioctl(fd, DMA_BUF_IOCTL_SYNC, &sy);
    size_t n = (size_t) size, tail = n - 8;
    uint32_t jsz;
    uint16_t id;
    memcpy(&id, p + tail, 2);
    memcpy(&jsz, p + tail + 4, 4);
    if (!(id == JPEG_BLOB_ID && jsz > 0 && jsz <= tail) && p[0] == 0xFF && p[1] == 0xD8) {
        size_t lo = n > SEARCH_WINDOW ? n - SEARCH_WINDOW : 0;
        for (size_t o = tail; o-- > lo;) {
            if (p[o] != 0xFF || p[o + 1] != 0x00) continue;
            memcpy(&jsz, p + o + 4, 4);
            if (jsz < 4 || jsz > o || p[jsz - 2] != 0xFF || p[jsz - 1] != 0xD9) continue;
            uint8_t hdr[8];
            memcpy(hdr, p + o, 8);
            memcpy(p + tail, hdr, 8);
            LOGI("%ux%u JPEG: moved blob header from offset %zu to the buffer end (%zu), JPEG %u bytes",
                 b->stream->width, b->stream->height, o, tail, jsz);
            break;
        }
    }
    sy.flags = DMA_BUF_SYNC_END | DMA_BUF_SYNC_RW;
    ioctl(fd, DMA_BUF_IOCTL_SYNC, &sy);
    munmap(p, n);
}

typedef struct { camera3_callback_ops_t ops; const camera3_callback_ops_t *orig; } cb_wrap_t;

static void cb_result(const camera3_callback_ops_t *o, const camera3_capture_result_t *r) {
    const cb_wrap_t *w = (const cb_wrap_t *) o;
    if (r && r->output_buffers)
        for (uint32_t i = 0; i < r->num_output_buffers; i++) fix_blob(&r->output_buffers[i]);
    w->orig->process_capture_result(w->orig, r);
}
static void cb_notify(const camera3_callback_ops_t *o, const void *m) {
    const cb_wrap_t *w = (const cb_wrap_t *) o;
    w->orig->notify(w->orig, m);
}
static int cb_request(const camera3_callback_ops_t *o, uint32_t n, const void *req, uint32_t *nret, void *ret) {
    const cb_wrap_t *w = (const cb_wrap_t *) o;
    return w->orig->request_stream_buffers(w->orig, n, req, nret, ret);
}
static void cb_return(const camera3_callback_ops_t *o, uint32_t n, const camera3_stream_buffer_t *const *bufs) {
    const cb_wrap_t *w = (const cb_wrap_t *) o;
    w->orig->return_stream_buffers(w->orig, n, bufs);
}

static int shim_initialize(const struct camera3_device *d, const camera3_callback_ops_t *cb) {
    if (!cb) return real_initialize(d, cb);
    cb_wrap_t *w = calloc(1, sizeof(*w));   /* one per opened device; tiny, kept for its lifetime */
    if (!w) return real_initialize(d, cb);
    w->orig = cb;
    w->ops.process_capture_result = cb_result;
    w->ops.notify = cb_notify;
    w->ops.request_stream_buffers = cb->request_stream_buffers ? cb_request : NULL;
    w->ops.return_stream_buffers = cb->return_stream_buffers ? cb_return : NULL;
    return real_initialize(d, &w->ops);
}

/* Route configure_streams and initialize through us; every other device op stays the HAL's own */
static void wrap_device(struct hw_device_t *dev) {
    camera3_device_t *d = (camera3_device_t *) dev;
    if (!d || !d->ops || (d->common.version >> 8) < 0x03) { LOGE("device version 0x%x not wrapped", d ? d->common.version : 0); return; }
    pthread_mutex_lock(&ops_lock);
    if (!real_configure) {
        memcpy(&shim_ops, d->ops, sizeof(shim_ops));
        real_configure = d->ops->configure_streams;
        real_initialize = d->ops->initialize;
        shim_ops.configure_streams = shim_configure_streams;
        shim_ops.initialize = shim_initialize;
    }
    if (d->ops->configure_streams == real_configure) d->ops = &shim_ops;
    else LOGE("device has a different ops table; not wrapped");
    pthread_mutex_unlock(&ops_lock);
}

static int shim_open(const hw_module_t *module, const char *id, struct hw_device_t **dev) {
    (void) module;
    int r = real->common.methods->open(&real->common, id, dev);
    if (r == 0 && dev && *dev) wrap_device(*dev);
    return r;
}

static int shim_open_legacy(const hw_module_t *module, const char *id, uint32_t v, struct hw_device_t **dev) {
    (void) module;
    int r = real->open_legacy(&real->common, id, v, dev);
    if (r == 0 && dev && *dev) wrap_device(*dev);
    return r;
}

static void init_shim(void) {
    load_real();
    if (!real) return;
    memcpy(&shim_module, real, sizeof(shim_module));
    shim_methods.open = shim_open;
    shim_module.common.methods = &shim_methods;
    shim_module.get_camera_info = shim_get_camera_info;
    if (real->open_legacy) shim_module.open_legacy = shim_open_legacy;
    if (real->get_physical_camera_info) shim_module.get_physical_camera_info = shim_get_physical_camera_info;
}

/*
 * HMI must be a data symbol that hw_get_module() reads directly, so it is filled in by a
 * constructor that runs at dlopen time, before the loader looks at it.
 */
__attribute__((visibility("default"))) camera_module_t HMI;

__attribute__((constructor)) static void shim_ctor(void) {
    pthread_once(&once, init_shim);
    if (real) {
        memcpy(&HMI, &shim_module, sizeof(HMI));
        HMI.common.tag = HARDWARE_MODULE_TAG;
    } else {
        LOGE("real camera module not loaded; camera will be unavailable");
    }
}
