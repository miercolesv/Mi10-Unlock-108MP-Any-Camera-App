package dev.rawprobe;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * RAW Probe: asks the camera HAL for a single RAW_SENSOR capture with a chosen
 * stream combination and saves it as DNG. Used to find which combination makes
 * the Mi 10 HAL deliver its 12032x9024 full-size RAW instead of hanging.
 */
public class MainActivity extends Activity {

    private static final String TAG = "RawProbe";
    private static final long CAPTURE_TIMEOUT_S = 60;

    // Stream combinations to try
    private static final int MODE_RAW_ONLY = 1;      // one RAW stream, nothing else, manual exposure
    private static final int MODE_RAW_PREVIEW = 2;   // RAW + small preview (TextureView)
    private static final int MODE_RAW_YUV = 3;       // RAW + small YUV stream
    private static final int MODE_BINNED_PREVIEW = 4;// control: normal 27MP RAW + preview

    // Manual exposure presets for RAW-only mode: {exposure ns, ISO}
    private static final long[][] PRESETS = {
            {2_000_000L, 50},     // bright daylight 1/500 s
            {10_000_000L, 100},   // daylight / bright indoor 1/100 s
            {33_000_000L, 400},   // indoor 1/30 s
    };
    private static final String[] PRESET_NAMES = {"Bright 1/500 ISO50", "Normal 1/100 ISO100", "Indoor 1/30 ISO400"};

    private TextView logView;
    private ScrollView logScroll;
    private TextureView texture;
    private CameraManager cameraManager;
    private HandlerThread workThread, cbThread;
    private Handler work, cb;
    private String cameraId = "0";
    private int preset = 1;
    private volatile boolean busy = false;
    private Button presetButton, camButton;
    private android.widget.EditText startHex, endHex, probeHex;
    private Button comboButton, shotButton;
    private volatile boolean shotBigOnly = false;
    private android.widget.EditText clientField, operationField;
    private Button sessButton;
    private volatile boolean useSessionParams = true;
    private android.widget.EditText extraTags;
    private volatile boolean stopScan = false;
    private volatile String deviceError = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        cameraManager = (CameraManager) getSystemService(CAMERA_SERVICE);
        workThread = new HandlerThread("probe-work");
        workThread.start();
        work = new Handler(workThread.getLooper());
        cbThread = new HandlerThread("probe-cb");
        cbThread.start();
        cb = new Handler(cbThread.getLooper());
        buildUi();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        } else {
            work.post(this::listCameras);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            work.post(this::listCameras);
        } else {
            log("Camera permission denied. Grant it in Settings > Apps > RAW Probe.");
        }
    }

    @Override
    protected void onDestroy() {
        workThread.quitSafely();
        cbThread.quitSafely();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- UI

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(8);
        root.setPadding(pad, pad, pad, pad);

        texture = new TextureView(this);
        root.addView(texture, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120)));
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        ScrollView controlsScroll = new ScrollView(this);
        controlsScroll.addView(controls);
        controlsScroll.setVisibility(android.view.View.GONE);

        LinearLayout row1 = row(controls);
        camButton = button(row1, "Camera: " + cameraId, v -> cycleCamera());
        presetButton = button(row1, PRESET_NAMES[preset], v -> {
            preset = (preset + 1) % PRESETS.length;
            presetButton.setText(PRESET_NAMES[preset]);
        });
        button(row1, "Info", v -> work.post(this::listCameras));
        button(row1, "Keys", v -> work.post(this::dumpVendorKeys));

        LinearLayout row0 = row(root);
        Button auto = button(row0, "AUTO TEST", v -> startAuto());
        auto.setAllCaps(true);
        Button toggle = button(row0, "Controls v", null);
        toggle.setOnClickListener(v -> {
            boolean show = controlsScroll.getVisibility() != android.view.View.VISIBLE;
            controlsScroll.setVisibility(show ? android.view.View.VISIBLE : android.view.View.GONE);
            toggle.setText(show ? "Controls ^" : "Controls v");
        });
        button(row0, "Copy log", v -> {
            android.content.ClipboardManager cm2 = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm2.setPrimaryClip(android.content.ClipData.newPlainText("RAW Probe log", logView.getText()));
            log("(log copied to clipboard)");
        });

        LinearLayout row2 = row(controls);
        button(row2, "1: RAW only", v -> start(MODE_RAW_ONLY));
        button(row2, "2: RAW+preview", v -> start(MODE_RAW_PREVIEW));

        LinearLayout row3 = row(controls);
        button(row3, "3: RAW+YUV", v -> start(MODE_RAW_YUV));
        button(row3, "4: 27MP control", v -> start(MODE_BINNED_PREVIEW));

        LinearLayout row4 = row(controls);
        button(row4, "Scan 8000-80FF", v -> startScan(0x8000, 0x80FF));
        button(row4, "Scan 8100-81FF", v -> startScan(0x8100, 0x81FF));

        LinearLayout row5 = row(controls);
        button(row5, "Scan 9000-90FF", v -> startScan(0x9000, 0x90FF));
        button(row5, "Scan F000-F0FF", v -> startScan(0xF000, 0xF0FF));

        LinearLayout row6 = row(controls);
        startHex = new android.widget.EditText(this);
        startHex.setHint("from hex");
        startHex.setText("8000");
        endHex = new android.widget.EditText(this);
        endHex.setHint("to hex");
        endHex.setText("80FF");
        row6.addView(startHex, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row6.addView(endHex, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        button(row6, "Scan range", v -> {
            try {
                startScan(Integer.parseInt(startHex.getText().toString().trim(), 16),
                        Integer.parseInt(endHex.getText().toString().trim(), 16));
            } catch (NumberFormatException e) {
                log("Enter hex numbers, e.g. 8000 and 80FF");
            }
        });

        LinearLayout row7 = row(controls);
        button(row7, "STOP scan", v -> { stopScan = true; log("Stopping after the current attempt..."); });
        button(row7, "Copy log", v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("RAW Probe log", logView.getText()));
            log("(log copied to clipboard)");
        });

        LinearLayout row8 = row(controls);
        probeHex = new android.widget.EditText(this);
        probeHex.setHint("mode hex");
        probeHex.setText("80F8");
        row8.addView(probeHex, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        comboButton = button(row8, "Combo 1", v -> {
            combo = combo % (COMBO_NAMES.length - 1) + 1;
            comboButton.setText("Combo " + combo);
            log("Combo " + combo + ": " + COMBO_NAMES[combo] + " (used by Probe and Scan)");
        });
        button(row8, "Probe mode", v -> startProbe());

        LinearLayout row9 = row(controls);
        shotButton = button(row9, "Shot: big + preview", v -> {
            shotBigOnly = !shotBigOnly;
            shotButton.setText(shotBigOnly ? "Shot: big only" : "Shot: big + preview");
        });

        LinearLayout row10 = row(controls);
        clientField = new android.widget.EditText(this);
        clientField.setHint("clientName");
        clientField.setText("com.android.camera");
        clientField.setTextSize(12);
        operationField = new android.widget.EditText(this);
        operationField.setHint("operation (hex, empty = off)");
        operationField.setTextSize(12);
        row10.addView(clientField, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f));
        row10.addView(operationField, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sessButton = button(row10, "Xiaomi params: ON", v -> {
            useSessionParams = !useSessionParams;
            sessButton.setText(useSessionParams ? "Xiaomi params: ON" : "Xiaomi params: OFF");
        });

        extraTags = new android.widget.EditText(this);
        extraTags.setHint("extra request tags, one per line: name=value");
        extraTags.setTextSize(11);
        extraTags.setMinLines(2);
        extraTags.setMaxLines(4);
        extraTags.setHorizontallyScrolling(false);
        controls.addView(extraTags, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout row11 = row(controls);
        button(row11, "+remosaic", v -> addTags("xiaomi.remosaic.enabled=1", "xiaomi.quadcfa.enabled=1"));
        button(row11, "+superRes", v -> addTags("xiaomi.superResolution.enabled=1"));
        button(row11, "+plain", v -> addTags("xiaomi.mfnr.enabled=0", "xiaomi.hdr.enabled=0", "xiaomi.swmf.enabled=0",
                "xiaomi.supernight.enabled=0", "xiaomi.SoftIsp.enabled=0", "com.xiaomi.algo.mfnrEnable=0"));
        button(row11, "clear", v -> extraTags.setText(""));

        root.addView(controlsScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300)));
        logView = new TextView(this);
        logView.setTextSize(12);
        logView.setTextIsSelectable(true);
        logScroll = new ScrollView(this);
        logScroll.addView(logView);
        root.addView(logScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        log("RAW Probe. Each test does one capture and gives up after " + CAPTURE_TIMEOUT_S + " s.");
        log("Mode 1 uses the exposure preset button (no auto exposure).");
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        parent.addView(r, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return r;
    }

    private Button button(LinearLayout parent, String text, android.view.View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        parent.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void cycleCamera() {
        try {
            String[] ids = cameraManager.getCameraIdList();
            int i = Arrays.asList(ids).indexOf(cameraId);
            cameraId = ids[(i + 1) % ids.length];
            camButton.setText("Camera: " + cameraId);
        } catch (CameraAccessException e) {
            log("cycleCamera: " + e);
        }
    }

    private final StringBuffer caseLog = new StringBuffer();   // app log of the current auto-test case

    private void log(String s) {
        Log.i(TAG, s);
        caseLog.append("    ").append(s.trim()).append('\n');
        runOnUiThread(() -> {
            logView.append(s + "\n");
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    // ---------------------------------------------------------------- info

    private void listCameras() {
        try {
            for (String id : cameraManager.getCameraIdList()) {
                CameraCharacteristics ch = cameraManager.getCameraCharacteristics(id);
                StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                Size[] raw = map == null ? null : map.getOutputSizes(ImageFormat.RAW_SENSOR);
                Size[] rawHi = map == null ? null : map.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                Size pix = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                Integer cfa = ch.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
                log("cam " + id + (facing != null && facing == CameraMetadata.LENS_FACING_BACK ? " back" : " front/other")
                        + " pixelArray=" + pix + " cfa=" + cfa
                        + " RAW=" + (raw == null ? "none" : Arrays.toString(raw))
                        + " RAW-highres=" + (rawHi == null || rawHi.length == 0 ? "none" : Arrays.toString(rawHi)));
            }
        } catch (Exception e) {
            log("listCameras failed: " + e);
        }
    }

    /** Lists the non-standard (vendor) request, session and characteristics keys this camera accepts. */
    private void dumpVendorKeys() {
        try {
            CameraCharacteristics ch = cameraManager.getCameraCharacteristics(cameraId);
            List<String> req = new ArrayList<>(), ses = new ArrayList<>(), res = new ArrayList<>();
            for (CaptureRequest.Key<?> k : ch.getAvailableCaptureRequestKeys())
                if (!k.getName().startsWith("android.")) req.add(k.getName());
            for (CaptureRequest.Key<?> k : ch.getAvailableSessionKeys())
                ses.add(k.getName());
            for (CaptureResult.Key<?> k : ch.getAvailableCaptureResultKeys())
                if (!k.getName().startsWith("android.")) res.add(k.getName());
            java.util.Collections.sort(req);
            java.util.Collections.sort(ses);
            java.util.Collections.sort(res);
            log("\n=== Vendor keys on camera " + cameraId + " ===");
            log("SESSION keys (" + ses.size() + "): " + ses);
            log("REQUEST keys, non-android (" + req.size() + "):");
            for (String n : req) log("  " + n);
            log("RESULT keys, non-android (" + res.size() + "):");
            for (String n : res) log("  " + n);
            log("=== end of keys (use Copy log) ===");
        } catch (Throwable t) {
            log("dumpVendorKeys failed: " + t);
        }
    }

    // ---------------------------------------------------------------- test

    private void start(int mode) {
        if (busy) {
            log("A test is still running; wait for it to finish or time out.");
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
            return;
        }
        busy = true;
        work.post(() -> {
            try {
                runTest(mode);
            } catch (Throwable t) {
                log("ERROR: " + t);
                Log.e(TAG, "test failed", t);
            } finally {
                busy = false;
            }
        });
    }

    // ---------------------------------------------------------------- vendor session-mode scan

    private void startScan(int from, int to) {
        if (busy) {
            log("A test is still running; wait or press STOP.");
            return;
        }
        if (from < 0x8000 || to < from || to - from > 0x3FF) {
            log("Range must start at 8000 or higher and cover at most 400 hex values.");
            return;
        }
        busy = true;
        stopScan = false;
        work.post(() -> {
            try {
                runScan(from, to);
            } catch (Throwable t) {
                log("SCAN ERROR: " + t);
                Log.e(TAG, "scan failed", t);
            } finally {
                busy = false;
            }
        });
    }

    // Stream combinations used by the vendor-mode probe and scan
    private static final String[] COMBO_NAMES = {"",
            "YUV small + 108MP RAW", "108MP RAW only", "YUV small + 108MP YUV",
            "YUV small + 108MP JPEG", "YUV small + 27MP RAW",
            "Screen preview + 108MP YUV", "Screen preview + 108MP JPEG",
            "MIUI layout: preview + 108MP YUV + 27MP YUV", "MIUI layout: preview + 108MP JPEG + 27MP YUV",
            "preview + 108MP RAW + largest YUV", "preview + 108MP RAW + largest JPEG", "preview + 108MP RAW"};
    private int combo = 1;

    // Generated from this phone's vendor tag list (name -> B=byte, I=int32, L=int64, F=float)
    private static final String[] TAG_TYPES = {
            "org.codeaurora.qcamera3.quadra_cfa.is_qcfa_sensor", "B",
            "org.codeaurora.qcamera3.quadra_cfa.qcfa_dimension", "I",
            "org.codeaurora.qcamera3.quadra_cfa.availableStreamConfigurations", "I",
            "org.codeaurora.qcamera3.quadra_cfa.activeArraySize", "I",
            "xiaomi.ai.misd.MiAlgoAsdVersion", "F",
            "xiaomi.capabilities.mfnr_bokeh_supported", "B",
            "xiaomi.capabilities.macro_zoom_feature", "B",
            "xiaomi.capabilities.quick_view_support", "B",
            "xiaomi.capabilities.quick_view_mask", "I",
            "xiaomi.ai.supportedMoonAutoFocus", "B",
            "xiaomi.hdr.supportedFlashHdr", "B",
            "com.xiaomi.camera.supportedfeatures.videoBeauty", "B",
            "com.xiaomi.camera.supportedfeatures.beautyMakeup", "B",
            "com.xiaomi.camera.supportedfeatures.fovcEnable", "B",
            "com.xiaomi.camera.supportedfeatures.beautyVersion", "B",
            "com.xiaomi.camera.supportedfeatures.TeleOisSupported", "B",
            "com.xiaomi.camera.supportedfeatures.superportraitSupported", "B",
            "com.xiaomi.camera.supportedfeatures.3rdLightWeightSupported", "B",
            "com.xiaomi.camera.supportedfeatures.videoBokeh", "B",
            "com.xiaomi.camera.supportedfeatures.videofilter", "B",
            "com.xiaomi.camera.supportedfeatures.videomimovie", "B",
            "com.xiaomi.camera.supportedfeatures.videologformat", "B",
            "com.xiaomi.camera.supportedfeatures.videoBokehFront", "B",
            "com.xiaomi.camera.supportedfeatures.colorRetention", "B",
            "com.xiaomi.camera.supportedfeatures.AIEnhancementVersion", "B",
            "com.xiaomi.camera.supportedfeatures.videoColorRetentionFront", "B",
            "com.xiaomi.camera.supportedfeatures.videoColorRetentionBack", "B",
            "com.xiaomi.camera.supportedfeatures.parallelCameraDevice", "B",
            "com.xiaomi.camera.supportedfeatures.isMacroMutexWithHdr", "B",
            "com.xiaomi.camera.supportedfeatures.colorenhancement", "B",
            "com.xiaomi.camera.supportedfeatures.HdrBokeh", "B",
            "com.xiaomi.camera.supportedfeatures.colorBokehVersion", "B",
            "com.xiaomi.camera.supportedfeatures.AIEnhancementVideoSupportVersion", "B",
            "com.xiaomi.camera.supportedfeatures.videobeautyscreenshot", "B",
            "com.xiaomi.camera.supportedfeatures.superVideoFilterVersion", "B",
            "com.xiaomi.camera.supereisinfo.enable", "B",
            "com.xiaomi.camera.realSquare.supported", "B",
            "com.xiaomi.videosat.supportedRange", "I",
            "xiaomi.capabilities.videoStabilization.previewSupported", "B",
            "xiaomi.capabilities.videoStabilization.60fpsSupported", "B",
            "xiaomi.capabilities.videoStabilization.quality", "I",
            "xiaomi.capabilities.videoStabilization.60fpsDynamicSupported", "B",
            "com.xiaomi.cameraid.role.cameraId", "I",
            "xiaomi.scaler.availableStreamConfigurations", "I",
            "xiaomi.scaler.availableLimitStreamConfigurations", "I",
            "xiaomi.scaler.availableSuperResolutionStreamConfigurations", "I",
            "xiaomi.scaler.availableHeicStreamConfigurations", "I",
            "com.xiaomi.camera.algoup.dualCalibrationData", "B",
            "com.xiaomi.camera.algoup.disableIPEIQ", "B",
            "xiaomi.heicstreamparam.aspectRatio", "F",
            "xiaomi.HeicSnapshot.enabled", "B",
            "com.xiaomi.gpu.enableGPURotation", "B",
            "xiaomi.cameraType.cameraType", "I",
            "xiaomi.stable.isstable", "B",
            "xiaomi.sensor.info.sensitivityRange", "I",
            "com.xiaomi.capabilities.algoSupport", "B",
            "com.xiaomi.capabilities.algoVersion", "B",
            "com.xiaomi.capabilities.algoSDKEnabled", "B",
            "com.xiaomi.capabilities.algoCameraXEnabled", "B",
            "com.xiaomi.capabilities.algoCustomHFRFpsTable", "I",
            "com.xiaomi.sessionparams.operation", "I",
            "com.xiaomi.sessionparams.clientName", "B",
            "com.xiaomi.sessionparams.cameraxConnection", "B",
            "com.xiaomi.ccm.ColorCorrection", "B",
            "com.xiaomi.node.mifilter.SupportedFeature", "I",
            "com.xiaomi.node.mifilter.CurrentMode", "B",
            "com.xiaomi.node.mifilter.ProcessedFrameNumber", "L",
            "com.xiaomi.node.mifilter.FrameDimension", "I",
            "com.xiaomi.node.misegment.SupportedFeature", "I",
            "com.xiaomi.node.misegment.CurrentMode", "B",
            "com.xiaomi.node.misegment.ProcessedFrameNumber", "L",
            "com.xiaomi.node.misegment.FrameDimension", "I",
            "com.xiaomi.node.tracker.SupportedFeature", "I",
            "com.xiaomi.node.tracker.CurrentMode", "B",
            "com.xiaomi.node.tracker.ProcessedFrameNumber", "L",
            "com.xiaomi.node.tracker.FrameDimension", "I",
            "com.qti.node.remosaic.CurrentMode", "B",
            "com.qti.node.remosaic.ProcessedFrameNumber", "L",
            "com.qti.node.remosaic.FrameDimension", "I",
            "xiaomi.eis.activeOIS", "B",
            "com.xiaomi.node.mibokeh.SupportedFeature", "I",
            "com.xiaomi.node.mibokeh.CurrentMode", "B",
            "com.xiaomi.node.mibokeh.ProcessedFrameNumber", "L",
            "com.xiaomi.node.mibokeh.FrameDimension", "I",
            "xiaomi.node.hfr.deflicker.SupportedFeature", "I",
            "xiaomi.node.hfr.deflicker.CurrentMode", "B",
            "xiaomi.node.hfr.deflicker.ProcessedFrameNumber", "L",
            "xiaomi.node.hfr.deflicker.FrameDimension", "I",
            "xiaomi.node.hfr.deflicker.enabled", "B",
            "xiaomi.smoothTransition.enabled", "B",
            "xiaomi.smoothTransition.detected", "B",
            "xiaomi.smoothTransition.fallback", "B",
            "xiaomi.smoothTransition.fastZoomIn", "B",
            "xiaomi.smoothTransition.result", "B",
            "xiaomi.smoothTransition.eisOn", "B",
            "xiaomi.smoothTransition.isVideo", "B",
            "xiaomi.smoothTransition.disablefallback", "B",
            "xiaomi.smoothTransition.fallbackRole", "B",
            "xiaomi.smoothTransition.nearRangeMode", "B",
            "xiaomi.smoothTransition.afData", "B",
            "xiaomi.smoothTransition.masterCameraId", "B",
            "xiaomi.smoothTransition.IFECropInfo", "B",
            "xiaomi.remosaic.enabled", "B",
            "xiaomi.remosaic.detected", "B",
            "xiaomi.superResolution.enabled", "B",
            "xiaomi.superResolution.cropRegion", "B",
            "xiaomi.superResolution.shift", "B",
            "xiaomi.video.recordControl", "I",
            "xiaomi.video.recordState", "I",
            "xiaomi.swmf.enabled", "B",
            "xiaomi.hht.enabled", "B",
            "xiaomi.mfnr.enabled", "B",
            "xiaomi.mfnr.anchorTimeStamp", "L",
            "xiaomi.mfnr.frameNum", "I",
            "xiaomi.quadcfa.enabled", "B",
            "xiaomi.quadcfa.supported", "B",
            "xiaomi.supernight.enabled", "B",
            "xiaomi.supernight.SnExposure", "B",
            "xiaomi.supernight.checker", "B",
            "xiaomi.SoftIsp.enabled", "B",
            "xiaomi.SoftIsp.SoftIspExposure", "B",
            "xiaomi.hdr.enabled", "B",
            "xiaomi.hdr.hdrChecker.enabled", "B",
            "xiaomi.hdr.hdrChecker", "B",
            "xiaomi.hdr.hdrChecker.status", "I",
            "xiaomi.hdr.hdrDetected", "B",
            "xiaomi.hdr.hdrDuringSnapshot", "B",
            "xiaomi.hdr.hdrMode", "B",
            "xiaomi.hdr.hdrChecker.adrc", "I",
            "xiaomi.hdr.hdrChecker.sceneType", "I",
            "xiaomi.hdr.hdr3AInfo", "B",
            "xiaomi.hdr.hdrFlash", "B",
            "xiaomi.beauty.beautyLevelApplied", "B",
            "xiaomi.beauty.algoVersion", "I",
            "xiaomi.beauty.skinColorRatio", "I",
            "xiaomi.beauty.slimFaceRatio", "I",
            "xiaomi.beauty.skinSmoothRatio", "I",
            "xiaomi.beauty.enlargeEyeRatio", "I",
            "xiaomi.beauty.noseRatio", "I",
            "xiaomi.beauty.risoriusRatio", "I",
            "xiaomi.beauty.lipsRatio", "I",
            "xiaomi.beauty.chinRatio", "I",
            "xiaomi.beauty.eyeBrowDyeRatio", "I",
            "xiaomi.beauty.pupilLineRatio", "I",
            "xiaomi.beauty.lipGlossRatio", "I",
            "xiaomi.beauty.blushRatio", "I",
            "xiaomi.beauty.hairlineRatio", "I",
            "xiaomi.beauty.eyeLightStrength", "I",
            "xiaomi.beauty.eyeLightType", "I",
            "xiaomi.beauty.headSlimRatio", "I",
            "xiaomi.beauty.bodySlimRatio", "I",
            "xiaomi.beauty.shoulderSlimRatio", "I",
            "xiaomi.beauty.legSlimRatio", "I",
            "xiaomi.beauty.buttPlumpSlimRatio", "I",
            "xiaomi.beauty.oneKeySlimRatio", "I",
            "xiaomi.beauty.bodySlimCnt", "I",
            "xiaomi.beautyRank.enabled", "B",
            "xiaomi.distortion.distortionLevelApplied", "B",
            "xiaomi.distortion.ultraWideDistortionLevel", "B",
            "xiaomi.distortion.distortioFpcData", "B",
            "xiaomi.superportrait.enabled", "B",
            "xiaomi.watermark.availableType", "B",
            "xiaomi.watermark.typeApplied", "B",
            "xiaomi.watermark.time", "B",
            "xiaomi.watermark.custom", "B",
            "xiaomi.watermark.face", "B",
            "xiaomi.watermark.debug", "B",
            "xiaomi.ai.asd.enabled", "B",
            "xiaomi.ai.asd.dirtyEnable", "B",
            "xiaomi.ai.asd.sceneDetected", "I",
            "xiaomi.ai.asd.sceneApplied", "I",
            "xiaomi.ai.asd.availableSceneMode", "B",
            "xiaomi.ai.asd.period", "I",
            "xiaomi.ai.asd.motionDetected", "I",
            "xiaomi.ai.asd.miaiHDRMetaData", "B",
            "xiaomi.ai.asd.previewenabled", "B",
            "xiaomi.ai.asd.AiMoonEffectEnabled", "B",
            "xiaomi.ai.add.enabled", "B",
            "xiaomi.ai.add.lensDirtyDetected", "I",
            "xiaomi.ai.segment.enabled", "B",
            "xiaomi.bokeh.enabled", "B",
            "xiaomi.bokeh.availablePictureSize", "B",
            "xiaomi.bokeh.fNumberApplied", "B",
            "xiaomi.bokeh.hdrEnabled", "B",
            "xiaomi.videoBokehParam.back", "I",
            "xiaomi.videoBokehParam.front", "F",
            "xiaomi.aiie.videoEnable", "I",
            "xiaomi.aiie.previewEnable", "I",
            "xiaomi.portrait.lighting", "I",
            "xiaomi.ai.fragment.enabled", "B",
            "xiaomi.depurple.enabled", "B",
            "xiaomi.previewSkip.isSkip", "B",
            "xiaomi.burst.captureHint", "I",
            "xiaomi.satcrop.info", "B",
            "xiaomi.ai.flaw.enabled", "B",
            "xiaomi.asd.enabled", "B",
            "xiaomi.ai.misd.enabled", "B",
            "xiaomi.ai.misd.ultraWideRecommended", "B",
            "xiaomi.ai.misd.motionDetected", "B",
            "xiaomi.ai.misd.hdrmotionDetected", "B",
            "xiaomi.ai.misd.SemanticScene", "B",
            "xiaomi.ai.misd.NonSemanticScene", "B",
            "xiaomi.ai.misd.StateScene", "B",
            "xiaomi.ai.misd.SuperNightExif", "B",
            "xiaomi.faceGenderAndAge.enabled", "B",
            "xiaomi.faceScore.enabled", "B",
            "xiaomi.faceAnalyzeResult.result", "B",
            "xiaomi.faceAnalyzeResult.faceNum", "I",
            "xiaomi.faceAnalyzeResult.gender", "F",
            "xiaomi.faceAnalyzeResult.age", "F",
            "xiaomi.faceAnalyzeResult.score", "F",
            "xiaomi.faceAnalyzeResult.prop", "F",
            "xiaomi.faceResult.result", "B",
            "com.xiaomi.algo.hdrMode", "B",
            "com.xiaomi.algo.beautySkinSmoothRatio", "I",
            "com.xiaomi.algo.beautySlimFaceRatio", "I",
            "com.xiaomi.algo.mibokehEnable", "B",
            "com.xiaomi.algo.nightModeEnable", "B",
            "com.xiaomi.algo.mfnrEnable", "B",
            "com.xiaomi.algo.depurpleEnable", "B",
            "com.xiaomi.customization.mfnr.frameNumber", "I",
            "xiaomi.multiframe.inputNum", "I",
            "xiaomi.sensor.vendorId", "I",
            "xiaomi.mimovie.enabled", "B",
            "xiaomi.vtcam.isVTCam", "B",
            "xiaomi.vtcam.cameraId", "I",
            "xiaomi.dualcal.enabled", "B",
            "xiaomi.dualcal.path", "B",
            "xiaomi.dualcal.needcalibration", "B",
            "xiaomi.dualcal.streamsize", "I",
            "xiaomi.dynamicEFL.primary35mmEFL", "F",
            "xiaomi.sensorSize.size", "B",
            "xiaomi.snapshotTorch.enabled", "B",
            "xiaomi.softlightMode.enabled", "B",
            "xiaomi.softlightMode.current", "I",
            "xiaomi.track.start_region", "F",
            "xiaomi.track.stop", "I",
            "xiaomi.track.bounds", "F",
            "xiaomi.track.id", "I",
            "xiaomi.track.active", "B",
            "xiaomi.track.pause", "B",
            "xiaomi.track.resume", "B",
            "xiaomi.satIsZooming.satIsZooming", "B",
            "xiaomi.sat.dbg.satDbgInfo", "B",
            "xiaomi.videohdrmode.value", "I",
            "xiaomi.imageQuality.isHighQualityPreferred", "B",
            "xiaomi.imageQuality.available", "B",
            "xiaomi.thermal.thermalLevel", "I",
            "xiaomi.thermal.AlgoDisableMask", "I",
            "xiaomi.thermal.thermalResult", "I",
            "xiaomi.dualSensorCal.isDaulSensorCal", "I",
            "xiaomi.flip.enabled", "B",
            "xiaomi.device.orientation", "I",
            "xiaomi.jpeg.orientation", "I",
            "xiaomi.snapshot.front.ScreenLighting.enabled", "B",
            "xiaomi.pro.video.log.enabled", "B",
            "xiaomi.colorenhancement.enabled", "B",
            "xiaomi.pro.video.movie.enabled", "B",
            "xiaomi.colorRetention.enable", "B",
            "xiaomi.colorRetention.value", "I",
            "xiaomi.colorRetention.frontEnable", "B",
            "xiaomi.colorRetention.frontValue", "I",
            "xiaomi.videofilter.filterApplied", "B",
            "xiaomi.memory.shrinkMode", "I",
            "xiaomi.MacroMode.enabled", "B",
            "xiaomi.flash.mode", "B",
            "xiaomi.snapshot.backwardfetchframe.enabled", "B",
            "xiaomi.debugInfo.info", "B",
            "xiaomi.debugInfo.lenstargetposition", "I",
            "xiaomi.FakeSat.ZoomRect", "I",
            "xiaomi.FakeSat.enableIPEcrop", "I",
            "xiaomi.FakeSat.SnapshotSize", "I",
            "xiaomi.FakeSat.enabled", "B",
            "xiaomi.super.night.mode", "I",
            "xiaomi.super.night.target", "I",
            "xiaomi.super.night.exposure", "L"
    };

    private void startProbe() {
        if (busy) { log("A test is still running; wait or press STOP."); return; }
        final int mode;
        try {
            mode = Integer.parseInt(probeHex.getText().toString().trim(), 16);
        } catch (NumberFormatException e) {
            log("Enter the mode as hex, e.g. 80F8");
            return;
        }
        busy = true;
        stopScan = false;
        final int c = combo;
        work.post(() -> {
            try {
                waitForCamera();
                CameraCharacteristics ch = cameraManager.getCameraCharacteristics(cameraId);
                log(String.format(Locale.US, "\n=== Probe mode 0x%04X, combo %d (%s) ===", mode, c, COMBO_NAMES[c]));
                String r = attempt(ch, mode, c, true);
                log("=== Probe result: " + r + " ===");
            } catch (Throwable t) {
                log("PROBE ERROR: " + t);
                Log.e(TAG, "probe failed", t);
            } finally {
                busy = false;
            }
        });
    }

    /** Tries every operating mode in [from, to] with the selected stream combination. */
    private void runScan(int from, int to) throws Exception {
        waitForCamera();
        CameraCharacteristics ch = cameraManager.getCameraCharacteristics(cameraId);
        final int c = combo;
        log(String.format(Locale.US, "\n=== Scan 0x%04X-0x%04X on camera %s, combo %d (%s) ===",
                from, to, cameraId, c, COMBO_NAMES[c]));
        List<String> accepted = new ArrayList<>();
        List<String> crashed = new ArrayList<>();
        int rejected = 0, errors = 0;
        long t0 = System.currentTimeMillis();
        for (int mode = from; mode <= to && !stopScan; mode++) {
            String hex = String.format(Locale.US, "0x%04X", mode);
            String r = attempt(ch, mode, c, false);
            if (r.startsWith("REJECTED")) rejected++;
            else if (r.startsWith("ACCEPTED")) accepted.add(hex + " " + r);
            else if (r.startsWith("CRASH")) crashed.add(hex);
            else if (r.startsWith("OPENFAIL")) { log(hex + ": camera did not come back - stopping scan"); break; }
            else errors++;
            if ((mode - from) % 16 == 15) log(String.format(Locale.US,
                    "...up to %s: %d accepted, %d crashed, %d rejected, %d other (%d s)",
                    hex, accepted.size(), crashed.size(), rejected, errors, (System.currentTimeMillis() - t0) / 1000));
        }
        log("=== Scan finished" + (stopScan ? " (stopped)" : "") + ": " + accepted.size() + " accepted, "
                + crashed.size() + " crashed, " + rejected + " rejected, " + errors + " other ===");
        for (String a : accepted) log("  accepted " + a);
        if (!crashed.isEmpty()) log("  crashed (HAL knows these modes): " + crashed);
    }

    /**
     * One attempt: open camera, configure the chosen streams with the given operating mode,
     * classify the answer, and on acceptance try one capture of the big stream.
     * Returns ACCEPTED..., REJECTED, CRASH..., OPENFAIL or ERROR...
     */
    private String attempt(CameraCharacteristics ch, int mode, int c, boolean verbose) throws Exception {
        String hex = String.format(Locale.US, "0x%04X", mode);
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        List<Size> rawAll = new ArrayList<>();
        Size[] rn = map.getOutputSizes(ImageFormat.RAW_SENSOR), rh = map.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR);
        if (rn != null) rawAll.addAll(Arrays.asList(rn));
        if (rh != null) rawAll.addAll(Arrays.asList(rh));
        Size[] rawSizes = rawAll.toArray(new Size[0]);
        Size full = largest(rawSizes);                       // 12032x9024 with the module active
        Size binned = largestUpTo(rawSizes, 6100, false);    // 6016x4512
        if (c >= 3 && c != 5) {
            // 108MP is not in the public YUV/JPEG lists; use the largest size seen anywhere, else the pixel array
            List<Size> any = new ArrayList<>(rawAll);
            for (int f : new int[]{ImageFormat.YUV_420_888, ImageFormat.JPEG}) {
                Size[] h = map.getHighResolutionOutputSizes(f);
                if (h != null) any.addAll(Arrays.asList(h));
            }
            full = largest(any.toArray(new Size[0]));
            if (full == null || full.getWidth() < 8000) {
                Size pa = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                full = (pa != null && pa.getWidth() >= 8000) ? pa : new Size(12032, 9024);
            }
        }
        Size binYuv = largestUpTo(allSizes(map, ImageFormat.YUV_420_888), 6100, true);   // 6016x4512 (high-res list)
        if (binYuv == null) binYuv = largestUpTo(allSizes(map, ImageFormat.YUV_420_888), 6100, false);
        if (c == 11) binYuv = largestUpTo(allSizes(map, ImageFormat.JPEG), 6100, false);
        if (c >= 10) full = largest(rawSizes);   // RAW 108MP must be in the public list (CamX module on)
        Size small = largestUpTo(map.getOutputSizes(ImageFormat.YUV_420_888), 1280, true);
        if (small == null) small = new Size(640, 480);

        int bigFormat;
        Size bigSize;
        switch (c) {
            case 3: bigFormat = ImageFormat.YUV_420_888; bigSize = full; break;
            case 4: bigFormat = ImageFormat.JPEG; bigSize = full; break;
            case 5: bigFormat = ImageFormat.RAW_SENSOR; bigSize = binned != null ? binned : full; break;
            case 6: bigFormat = ImageFormat.YUV_420_888; bigSize = full; break;
            case 7: bigFormat = ImageFormat.JPEG; bigSize = full; break;
            case 8: bigFormat = ImageFormat.YUV_420_888; bigSize = full; break;
            case 9: bigFormat = ImageFormat.JPEG; bigSize = full; break;
            case 10: case 11: case 12: bigFormat = ImageFormat.RAW_SENSOR; bigSize = full; break;
            default: bigFormat = ImageFormat.RAW_SENSOR; bigSize = full; break;
        }
        boolean withSmall = c != 2;
        boolean screenPreview = c >= 6;
        boolean withBin = c == 8 || c == 9 || c == 10 || c == 11;
        Surface previewSurface = null;
        if (screenPreview) {
            SurfaceTexture st = texture.getSurfaceTexture();
            if (st == null) { log("Preview area not ready yet; try again in a second."); return "ERROR no preview surface"; }
            Size pv = largestUpTo(map.getOutputSizes(SurfaceTexture.class), 1920, true);
            if (pv == null) pv = new Size(1440, 1080);
            st.setDefaultBufferSize(pv.getWidth(), pv.getHeight());
            previewSurface = new Surface(st);
            small = pv;
        }
        if (verbose) log("Streams: " + (withSmall ? (screenPreview ? "preview " : "YUV ") + small + " + " : "") + fmtName(bigFormat) + " " + bigSize
                + (withBin ? (c == 11 ? " + JPEG " : " + YUV ") + binYuv : ""));

        ImageReader big = ImageReader.newInstance(bigSize.getWidth(), bigSize.getHeight(), bigFormat, 1);
        ImageReader smallR = null;
        if (withSmall && !screenPreview) {
            smallR = ImageReader.newInstance(small.getWidth(), small.getHeight(), ImageFormat.YUV_420_888, 3);
            smallR.setOnImageAvailableListener(r -> { Image i = r.acquireLatestImage(); if (i != null) i.close(); }, cb);
        }
        Surface smallSurface = screenPreview ? previewSurface : (smallR == null ? null : smallR.getSurface());
        ImageReader binR = null;
        if (withBin && binYuv != null) {
            binR = ImageReader.newInstance(binYuv.getWidth(), binYuv.getHeight(), c == 11 ? ImageFormat.JPEG : ImageFormat.YUV_420_888, 2);
            binR.setOnImageAvailableListener(r -> { Image i = r.acquireLatestImage(); if (i != null) { log("  (side stream frame " + i.getWidth() + "x" + i.getHeight() + " arrived)"); i.close(); } }, cb);
        }
        final ImageReader binFinal = binR;

        stage = "opening camera";
        CameraDevice dev = openWithRetry();
        if (dev == null) {
            big.close();
            if (smallR != null) smallR.close();
            if (binR != null) binR.close();
            if (previewSurface != null) previewSurface.release();
            return "OPENFAIL";
        }

        AtomicReference<CameraCaptureSession> sessRef = new AtomicReference<>();
        StringBuffer why = new StringBuffer();
        CountDownLatch latch = new CountDownLatch(1);
        List<android.hardware.camera2.params.OutputConfiguration> outs = new ArrayList<>();
        if (smallSurface != null) outs.add(new android.hardware.camera2.params.OutputConfiguration(smallSurface));
        outs.add(new android.hardware.camera2.params.OutputConfiguration(big.getSurface()));
        if (binR != null) outs.add(new android.hardware.camera2.params.OutputConfiguration(binR.getSurface()));
        try {
            android.hardware.camera2.params.SessionConfiguration sc = new android.hardware.camera2.params.SessionConfiguration(
                    mode, outs, cb::post, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) { sessRef.set(s); latch.countDown(); }
                @Override public void onConfigureFailed(CameraCaptureSession s) { why.append("[configure failed]"); latch.countDown(); }
            });
            if (useSessionParams) {
                CaptureRequest.Builder sp = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                String r = applyXiaomi(ch, sp, false);
                sc.setSessionParameters(sp.build());
                if (verbose) log("  session parameters: " + r);
            }
            stage = "configuring session";
            dev.createCaptureSession(sc);
            if (!latch.await(10, TimeUnit.SECONDS)) why.append("[no answer in 10 s]");
        } catch (Throwable e) {
            why.append("[").append(e.getClass().getSimpleName()).append(": ").append(e.getMessage()).append("]");
        }

        String result;
        CameraCaptureSession sess = sessRef.get();
        if (sess != null) {
            log(hex + ": ACCEPTED (" + COMBO_NAMES[c] + ") - trying one capture");
            stage = "preview warm-up";
            result = "ACCEPTED " + captureBig(dev, sess, big, bigFormat, smallSurface, ch, mode, c);
        } else {
            String w = why.toString();
            if (w.contains("-32") || w.contains("Broken pipe") || w.contains("DISCONNECTED") || w.contains("disconnected")) {
                result = "CRASH " + w;
                log(hex + ": CRASH - the HAL died on this mode " + w);
            } else if (w.contains("-38") || w.contains("configure failed")) {
                result = "REJECTED";
                if (verbose) log(hex + ": rejected " + w);
            } else {
                result = "ERROR " + w;
                log(hex + ": " + w);
            }
        }
        stage = "closing camera";
        cleanup(sess, dev, big, smallR, previewSurface);
        if (binFinal != null) try { binFinal.close(); } catch (Throwable ignored) { }
        return result;
    }

    /** After a HAL crash the camera disappears for a while; wait until it is listed and readable again. */
    private void waitForCamera() throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            try {
                if (Arrays.asList(cameraManager.getCameraIdList()).contains(cameraId)) {
                    cameraManager.getCameraCharacteristics(cameraId);
                    if (i > 0) log("  camera " + cameraId + " is back after " + (i * 3) + " s");
                    return;
                }
            } catch (Throwable ignored) { }
            if (i == 0) log("  waiting for camera " + cameraId + " to come back (HAL restarting)...");
            Thread.sleep(3000);
        }
        log("  camera " + cameraId + " still missing after 60 s; try: adb shell \"su -c 'killall cameraserver'\"");
    }

    // ---------------------------------------------------------------- Xiaomi session parameters

    /** Finds a request/session key by name among the keys this camera advertises. */
    private static CaptureRequest.Key<?> findKey(CameraCharacteristics ch, String name) {
        for (CaptureRequest.Key<?> k : ch.getAvailableSessionKeys()) if (k.getName().equals(name)) return k;
        for (CaptureRequest.Key<?> k : ch.getAvailableCaptureRequestKeys()) if (k.getName().equals(name)) return k;
        return null;
    }

    /** Sets a key whose Java type we do not know by trying candidate values; returns the type that worked. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String trySet(CaptureRequest.Builder b, CaptureRequest.Key k, Object... candidates) {
        for (Object v : candidates) {
            try {
                b.set(k, v);
                return v.getClass().getSimpleName();
            } catch (Throwable ignored) { }
        }
        return null;
    }

    /** Applies clientName / operation to a request builder; logs what happened when verbose. */
    private String applyXiaomi(CameraCharacteristics ch, CaptureRequest.Builder b, boolean verbose) {
        if (!useSessionParams) return "off";
        StringBuilder out = new StringBuilder();
        String client = clientField.getText().toString().trim();
        CaptureRequest.Key<?> kc = findKey(ch, "com.xiaomi.sessionparams.clientName");
        if (kc != null && !client.isEmpty()) {
            byte[] z;
            try {
                byte[] raw = client.getBytes("UTF-8");
                z = Arrays.copyOf(raw, raw.length + 1);   // C-string with trailing 0
            } catch (java.io.UnsupportedEncodingException e) { z = new byte[0]; }
            String t = trySet(b, kc, z, client);
            out.append("clientName=").append(client).append(t == null ? " (REFUSED)" : " as " + t);
        }
        String op = autoOperation != null ? autoOperation : operationField.getText().toString().trim();
        CaptureRequest.Key<?> ko = findKey(ch, "com.xiaomi.sessionparams.operation");
        if (ko != null && !op.isEmpty()) {
            try {
                int v = (int) Long.parseLong(op.replace("0x", ""), 16);
                String t = trySet(b, ko, Integer.valueOf(v), new int[]{v}, Long.valueOf(v), new long[]{v},
                        Byte.valueOf((byte) v), new byte[]{(byte) v});
                out.append(out.length() > 0 ? ", " : "").append(String.format(Locale.US, "operation=0x%X", v))
                        .append(t == null ? " (REFUSED)" : " as " + t);
            } catch (NumberFormatException e) {
                out.append(" operation not hex");
            }
        }
        String tags = applyExtraTags(b);
        if (!tags.isEmpty()) out.append(out.length() > 0 ? "; " : "").append(tags);
        String r = out.length() == 0 ? "nothing set" : out.toString();
        if (verbose) log("  Xiaomi params: " + r);
        return r;
    }

    private void addTags(String... lines) {
        StringBuilder b = new StringBuilder(extraTags.getText().toString().trim());
        for (String l : lines) {
            String key = l.substring(0, l.indexOf('='));
            if (b.indexOf(key + "=") >= 0) continue;
            if (b.length() > 0) b.append('\n');
            b.append(l);
        }
        extraTags.setText(b.toString());
    }

    private static String tagType(String name) {
        for (int i = 0; i < TAG_TYPES.length; i += 2) if (TAG_TYPES[i].equals(name)) return TAG_TYPES[i + 1];
        return null;
    }

    /** Sets the user's extra vendor tags (name=value lines) on a request; returns a summary. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private String applyExtraTags(CaptureRequest.Builder b) {
        String text = autoTags != null ? autoTags : (extraTags == null ? "" : extraTags.getText().toString());
        StringBuilder out = new StringBuilder();
        for (String raw : text.split("\n")) {
            String l = raw.trim();
            if (l.isEmpty() || !l.contains("=")) continue;
            String name = l.substring(0, l.indexOf('=')).trim();
            String val = l.substring(l.indexOf('=') + 1).trim();
            String t = tagType(name);
            if (t == null) { out.append(" ").append(name).append("(unknown tag)"); continue; }
            try {
                long v = val.startsWith("0x") ? Long.parseLong(val.substring(2), 16) : Long.parseLong(val);
                switch (t) {
                    case "B": b.set(new CaptureRequest.Key(name, Byte.class), Byte.valueOf((byte) v)); break;
                    case "I": b.set(new CaptureRequest.Key(name, Integer.class), Integer.valueOf((int) v)); break;
                    case "L": b.set(new CaptureRequest.Key(name, Long.class), Long.valueOf(v)); break;
                    case "F": b.set(new CaptureRequest.Key(name, Float.class), Float.valueOf(v)); break;
                }
                out.append(" ").append(name).append("=").append(v);
            } catch (Throwable e) {
                out.append(" ").append(name).append("(FAILED: ").append(e.getClass().getSimpleName()).append(")");
            }
        }
        return out.length() == 0 ? "" : "tags:" + out;
    }

    // ---------------------------------------------------------------- automatic test matrix (uses root)

    private volatile String stage = "idle";
    private volatile String autoTags = null;   // when set, replaces the tag text box
    private volatile String autoOperation = null;   // when set, replaces the operation field (hex)

    /** Reads a vendor result tag by name (byte/int/boolean), or "-" if the result does not carry it. */
    private static String resultTag(CaptureResult r, String name) {
        for (CaptureResult.Key<?> k : r.getKeys()) {
            if (!k.getName().equals(name)) continue;
            Object v = r.get(k);
            if (v instanceof byte[]) return Arrays.toString((byte[]) v);
            if (v instanceof int[]) return Arrays.toString((int[]) v);
            return String.valueOf(v);
        }
        return "-";
    }
    private boolean haveRoot = false;

    /** Runs a shell command as root; returns its output (stdout+stderr), or null when su is unavailable. */
    private String su(String cmd, long timeoutMs) {
        try {
            Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
                    String l;
                    while ((l = r.readLine()) != null) synchronized (out) { out.append(l).append('\n'); }
                } catch (Throwable ignored) { }
            }, "su-reader");
            reader.start();
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) { p.destroy(); }
            reader.join(2000);
            synchronized (out) { return out.toString(); }
        } catch (Throwable t) {
            return null;
        }
    }

    private static final java.util.regex.Pattern KEEP = java.util.regex.Pattern.compile(
            "CHIUSECASE.*(ERROR|Failed|failed|graph|Graph|Usecase|usecase|snapshot|Snapshot|remosaic|Remosaic|QuadCFA|QCFA)"
                    + "|CamX.*\\[ERROR\\]\\[(HAL|CHI|CORE|SENSOR|ISP|JPEG|NODE)"
                    + "|Camera3-Device|CameraDeviceClient|Camera3-OutputUtils|F DEBUG|Abort message|backtrace|#0[0-9] pc");
    private static final java.util.regex.Pattern DROP = java.util.regex.Pattern.compile(
            "distortionLevel|CHIWATERMARK|CHISIQ|MIBOKEH|MISEGMENT|IDisplayConfig|CAECLaser|NCS|facepp|DoFlickerFFT|ois data|PDAFInit|OISEIS|in error state|~MiNodeBase");

    /** Grabs the camera-relevant part of the system log since the last clear. */
    private String grabHalLog(int maxLines) {
        String all = su("logcat -d -b main,system,crash -v time", 15000);
        if (all == null) return "(no root: HAL log unavailable)";
        StringBuilder b = new StringBuilder();
        int n = 0;
        for (String l : all.split("\n")) {
            if (KEEP.matcher(l).find() && !DROP.matcher(l).find()) {
                b.append("    ").append(l.length() > 260 ? l.substring(0, 260) : l).append('\n');
                if (++n >= maxLines) { b.append("    ...(truncated)\n"); break; }
            }
        }
        return n == 0 ? "    (no matching HAL lines)\n" : b.toString();
    }

    /** Kills cameraserver and the camera HAL so both restart clean. */
    private void recoverCamera() {
        if (!haveRoot) { log("  (no root: cannot restart the camera service)"); return; }
        su("killall cameraserver; killall android.hardware.camera.provider@2.4-service_64; "
                + "pkill -f camera.provider", 10000);
        try { Thread.sleep(4000); waitForCamera(); } catch (InterruptedException ignored) { }
    }

    private static final String TAGS_REMOSAIC = "xiaomi.remosaic.enabled=1\nxiaomi.quadcfa.enabled=1";
    private static final String TAGS_SUPERRES = "xiaomi.superResolution.enabled=1";
    private static final String TAGS_PLAIN = "xiaomi.mfnr.enabled=0\nxiaomi.hdr.enabled=0\nxiaomi.swmf.enabled=0\n"
            + "xiaomi.supernight.enabled=0\nxiaomi.SoftIsp.enabled=0\ncom.xiaomi.algo.mfnrEnable=0";
    private static final String[][] AUTO_TAGSETS = {
            {"none", ""},
            {"remosaic", TAGS_REMOSAIC},
            {"superRes", TAGS_SUPERRES},
            {"remosaic+plain", TAGS_REMOSAIC + "\n" + TAGS_PLAIN},
            {"superRes+plain", TAGS_SUPERRES + "\n" + TAGS_PLAIN},
            {"remosaic+superRes+plain", TAGS_REMOSAIC + "\n" + TAGS_SUPERRES + "\n" + TAGS_PLAIN},
            {"remosaic+mfnr", TAGS_REMOSAIC + "\nxiaomi.mfnr.enabled=1\ncom.xiaomi.algo.mfnrEnable=1"},
    };
    // From the MIUI camera: 108MP module (id 175) opens the back camera with 0x80F3 = NORMAL_ULTRA_PIXEL_PHOTOGRAPHY,
    // streams preview + YUV full size + YUV binned, shot = still template + remosaic.enabled
    private static final String[][] AUTO_TAGSETS_V2 = {
            {"remosaic", "xiaomi.remosaic.enabled=1", ""},
            {"none", "", ""},
    };
    private static final int[] AUTO_MODES = {0x0000, 0x80F3};
    private static final int[] AUTO_COMBOS = {7};

    private void startAuto() {
        if (busy) { log("A test is still running; wait or press STOP."); return; }
        busy = true;
        stopScan = false;
        new Thread(() -> {
            try {
                runAuto();
            } catch (Throwable t) {
                log("AUTO ERROR: " + t);
                Log.e(TAG, "auto failed", t);
            } finally {
                autoTags = null;
                autoOperation = null;
                busy = false;
            }
        }, "probe-auto").start();
    }

    private void runAuto() throws Exception {
        String idOut = su("id", 60000);
        haveRoot = idOut != null && idOut.contains("uid=0");
        log("\n##### AUTO TEST #####");
        log(haveRoot ? "Root OK: HAL logs and automatic recovery enabled." : "No root (grant it in Magisk for logs/recovery). Continuing without.");
        useSessionParams = true;
        waitForCamera();
        CameraCharacteristics ch = cameraManager.getCameraCharacteristics(cameraId);
        StreamConfigurationMap scm = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size bigYuv = largest(allSizes(scm, ImageFormat.YUV_420_888)), bigJpeg = largest(allSizes(scm, ImageFormat.JPEG));
        String shim = "largest public YUV " + bigYuv + ", JPEG " + bigJpeg
                + (bigYuv != null && bigYuv.getWidth() >= 12000 ? "  (HAL shim active)" : "  (HAL shim NOT active: 108MP YUV/JPEG will be shrunk to 1920x1440)");
        log(shim);

        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        Uri reportUri = insertDownload("autotest_" + stamp + ".txt", "text/plain");
        StringBuilder report = new StringBuilder();
        report.append("RAW Probe auto test ").append(stamp).append(", camera ").append(cameraId)
                .append(", clientName=").append(clientField.getText()).append(", root=").append(haveRoot).append("\n")
                .append(shim).append("\n");
        if (haveRoot) {
            String camx = su("cat /vendor/etc/camera/camxoverridesettings.txt 2>&1; ls /data/adb/modules/mi10_108mp_qcfa/disable 2>/dev/null", 10000);
            report.append("camxoverridesettings.txt now:\n").append(camx).append("\n");
            log("camx overrides: " + (camx == null ? "?" : camx.trim().replace("\n", " | ")));
            if (camx != null && camx.contains("exposeFullSizeForQCFA=TRUE"))
                log("Note: the CamX override module is ON. For this test it should be OFF (stock CamX, like MIUI).");
        }
        report.append("\n");
        List<String> summary = new ArrayList<>();
        int total = AUTO_MODES.length * AUTO_COMBOS.length * AUTO_TAGSETS_V2.length, n = 0;

        outer:
        for (int mode : AUTO_MODES) {
            for (int c : AUTO_COMBOS) {
                for (String[] ts : AUTO_TAGSETS_V2) {
                    if (stopScan) break outer;
                    n++;
                    String name = String.format(Locale.US, "[%d/%d] mode 0x%04X, combo %d (%s), tags %s",
                            n, total, mode, c, COMBO_NAMES[c], ts[0]);
                    log("\n" + name);
                    autoTags = ts[1];
                    autoOperation = "MODE".equals(ts[2]) ? Integer.toHexString(mode) : "";
                    if (haveRoot) su("logcat -c -b main,system,crash", 10000);
                    caseLog.setLength(0);

                    AtomicReference<String> res = new AtomicReference<>();
                    stage = "starting";
                    final int fm = mode, fc = c;
                    Thread t = new Thread(() -> {
                        try { res.set(attempt(ch, fm, fc, true)); }
                        catch (Throwable e) { res.set("ERROR " + e); }
                    }, "probe-case");
                    long t0 = System.currentTimeMillis();
                    t.start();
                    t.join(100_000);
                    String r;
                    if (t.isAlive()) {
                        r = "HUNG during: " + stage;
                        log("  !! " + r + " - restarting the camera service");
                    } else {
                        r = res.get();
                    }
                    long dt = (System.currentTimeMillis() - t0) / 1000;
                    String hal = haveRoot ? grabHalLog(60) : "";
                    if (t.isAlive() || (r != null && (r.startsWith("CRASH") || r.contains("frozen") || r.startsWith("OPENFAIL")))) {
                        recoverCamera();
                    }
                    String line = String.format(Locale.US, "%-62s -> %s (%d s)", name.substring(name.indexOf(']') + 2), r, dt);
                    summary.add(line);
                    log("  RESULT: " + r);
                    report.append("=== ").append(name).append("\n  RESULT: ").append(r).append(" (").append(dt).append(" s)\n")
                            .append("  App log:\n").append(caseLog)
                            .append("  HAL log:\n").append(hal).append("\n");
                    try (OutputStream os = getContentResolver().openOutputStream(reportUri, "wt")) {
                        os.write(report.toString().getBytes("UTF-8"));
                        os.write(("\n--- summary so far ---\n" + String.join("\n", summary) + "\n").getBytes("UTF-8"));
                    } catch (Throwable e) {
                        log("  (could not write report: " + e + ")");
                    }
                    if (r != null && r.startsWith("ACCEPTED") && (r.contains("YUV frame 12032x9024") || r.contains("real JPEG 12032x9024") || r.contains("RAW frame 12032x9024"))) {
                        log("  *** 108MP FRAME CAPTURED with this setting ***");
                    }
                }
            }
        }
        log("\n##### AUTO TEST SUMMARY #####");
        for (String s2 : summary) log(s2);
        log("Full report with HAL logs: Download/RawProbe/autotest_" + stamp + ".txt");
    }

    private static String fmtName(int f) {
        return f == ImageFormat.RAW_SENSOR ? "RAW" : f == ImageFormat.JPEG ? "JPEG" : f == ImageFormat.YUV_420_888 ? "YUV" : ("fmt" + f);
    }

    private CameraDevice openWithRetry() throws InterruptedException {
        // After a HAL crash the camera provider takes a while to restart: keep trying for about 45 s
        for (int attempt = 0; attempt < 15; attempt++) {
            AtomicReference<CameraDevice> devRef = new AtomicReference<>();
            CountDownLatch openLatch = new CountDownLatch(1);
            try {
                cameraManager.openCamera(cameraId, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice d) { deviceError = null; devRef.set(d); openLatch.countDown(); }
                    @Override public void onDisconnected(CameraDevice d) { deviceError = "camera disconnected"; d.close(); openLatch.countDown(); }
                    @Override public void onError(CameraDevice d, int e) { deviceError = "camera device error " + e; d.close(); openLatch.countDown(); }
                }, cb);
                openLatch.await(8, TimeUnit.SECONDS);
            } catch (Throwable e) {
                Log.w(TAG, "open failed", e);
            }
            if (devRef.get() != null) {
                if (attempt > 0) log("  camera is back after " + (attempt * 3) + " s");
                return devRef.get();
            }
            if (attempt == 0) log("  camera unavailable (HAL restarting?), waiting...");
            Thread.sleep(3000);
        }
        return null;
    }

    /** One capture of the big stream in a configured session; saves the result; returns a short summary. */
    private String captureBig(CameraDevice dev, CameraCaptureSession sess, ImageReader big, int fmt, Surface small,
                              CameraCharacteristics ch, int mode, int c) {
        AtomicReference<Image> img = new AtomicReference<>();
        AtomicReference<TotalCaptureResult> res = new AtomicReference<>();
        AtomicReference<String> fail = new AtomicReference<>();
        CountDownLatch il = new CountDownLatch(1), rl = new CountDownLatch(1);
        big.setOnImageAvailableListener(r -> {
            Image i = r.acquireNextImage();
            if (i != null && img.compareAndSet(null, i)) il.countDown(); else if (i != null) i.close();
        }, cb);
        try {
            CaptureRequest.Builder rb = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            rb.addTarget(big.getSurface());
            if (small != null) {
                CaptureRequest.Builder pb = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                pb.addTarget(small);
                pb.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
                pb.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                applyXiaomi(ch, pb, false);
                rb.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                java.util.concurrent.atomic.AtomicInteger afState = new java.util.concurrent.atomic.AtomicInteger(-1);
                AtomicReference<Float> focusDist = new AtomicReference<>();
                java.util.concurrent.atomic.AtomicInteger frames = new java.util.concurrent.atomic.AtomicInteger();
                java.util.concurrent.atomic.AtomicInteger pfail = new java.util.concurrent.atomic.AtomicInteger();
                AtomicReference<String> remo = new AtomicReference<>();
                sess.setRepeatingRequest(pb.build(), new CameraCaptureSession.CaptureCallback() {
                    @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult t) {
                        frames.incrementAndGet();
                        Integer af = t.get(CaptureResult.CONTROL_AF_STATE);
                        if (af != null) afState.set(af);
                        focusDist.set(t.get(CaptureResult.LENS_FOCUS_DISTANCE));
                        if (remo.get() == null) remo.set(resultTag(t, "xiaomi.remosaic.detected") + ", enabled=" + resultTag(t, "xiaomi.remosaic.enabled"));
                    }
                    @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure f) { pfail.incrementAndGet(); }
                }, cb);
                Thread.sleep(2500);
                // Wait up to 4 more seconds for continuous AF to settle (2 = PASSIVE_FOCUSED, 4 = FOCUSED_LOCKED)
                for (int w = 0; w < 20 && afState.get() != 2 && afState.get() != 4; w++) Thread.sleep(200);
                log("  autofocus state " + afState.get() + " (2/4 = focused), focus distance " + focusDist.get() + " diopters");
                log("  preview frames in 2.5 s: " + frames.get() + (pfail.get() > 0 ? " (" + pfail.get() + " failed)" : "")
                        + (frames.get() == 0 ? "  <- pipeline is NOT streaming" : ""));
                if (remo.get() != null) log("  preview result: remosaic.detected=" + remo.get());
                if (!shotBigOnly) rb.addTarget(small);
                else log("  shot targets the big stream only");
            } else {
                long exp = PRESETS[preset][0];
                int iso = (int) PRESETS[preset][1];
                rb.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF);
                rb.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
                rb.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp);
                rb.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
                rb.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(exp, 100_000_000L));
            }
            if (fmt == ImageFormat.JPEG) rb.set(CaptureRequest.JPEG_QUALITY, (byte) 95);
            applyXiaomi(ch, rb, true);
            long tc = System.currentTimeMillis();
            final CaptureRequest shot = rb.build();
            final CameraCaptureSession.CaptureCallback shotCb = new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest r, long ts, long fn) {
                    log("  shutter (HAL started the capture) after " + (System.currentTimeMillis() - tc) + " ms");
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult t) {
                    log("  capture metadata complete after " + (System.currentTimeMillis() - tc) + " ms; shot remosaic.detected="
                            + resultTag(t, "xiaomi.remosaic.detected") + ", ISO " + t.get(CaptureResult.SENSOR_SENSITIVITY)
                            + ", exposure " + (t.get(CaptureResult.SENSOR_EXPOSURE_TIME) == null ? "?" : (t.get(CaptureResult.SENSOR_EXPOSURE_TIME) / 1000) + " us"));
                    res.set(t); rl.countDown();
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure f) {
                    fail.set("capture failed reason=" + f.getReason()); il.countDown(); rl.countDown();
                }
                @Override public void onCaptureBufferLost(CameraCaptureSession s, CaptureRequest r, Surface t, long fn) {
                    log("  buffer LOST for " + (t == big.getSurface() ? "the big stream" : "the preview"));
                }
            };
            // Submit on a helper thread: if the HAL freezes, capture() itself can block forever
            CountDownLatch submitted = new CountDownLatch(1);
            AtomicReference<Throwable> submitErr = new AtomicReference<>();
            stage = "submitting the shot";
            Thread submitter = new Thread(() -> {
                try { sess.capture(shot, shotCb, cb); } catch (Throwable t) { submitErr.set(t); }
                submitted.countDown();
            }, "probe-submit");
            submitter.start();
            if (!submitted.await(10, TimeUnit.SECONDS)) {
                log("  capture() did not return in 10 s - the HAL is frozen on this request");
                return "HAL frozen on submit";
            }
            if (submitErr.get() != null) {
                log("  capture() threw: " + submitErr.get());
                return "submit error " + submitErr.get().getClass().getSimpleName();
            }
            log("  capture submitted (" + (System.currentTimeMillis() - tc) + " ms)");
            stage = "waiting for the frame";
            // Wait for the frame, but stop early if the camera reports a device error (rejected request)
            boolean gi = false;
            long deadline = System.currentTimeMillis() + CAPTURE_TIMEOUT_S * 1000;
            while (System.currentTimeMillis() < deadline) {
                if (il.await(500, TimeUnit.MILLISECONDS)) { gi = true; break; }
                if (deviceError != null) {
                    log("  " + deviceError + " after " + (System.currentTimeMillis() - tc) + " ms - the HAL rejected the shot");
                    return "rejected shot (" + deviceError + ")";
                }
            }
            rl.await(3, TimeUnit.SECONDS);
            long dt = System.currentTimeMillis() - tc;
            if (fail.get() != null) { log("  " + fail.get()); return fail.get(); }
            if (!gi || img.get() == null) { log("  TIMEOUT: no frame in " + CAPTURE_TIMEOUT_S + " s"); return "timeout"; }
            Image i = img.get();
            String s = fmtName(fmt) + " frame " + i.getWidth() + "x" + i.getHeight() + " in " + dt + " ms";
            log("  OK: " + s);
            stage = "saving";
            String tag = String.format(Locale.US, "x%04X_c%d", mode, c);
            if (fmt == ImageFormat.RAW_SENSOR && res.get() != null) saveDng(ch, res.get(), i, 1000 + c);
            else if (fmt == ImageFormat.JPEG) { lastJpegInfo = null; saveJpeg(i, tag); if (lastJpegInfo != null) s += " [real JPEG " + lastJpegInfo + "]"; }
            else if (fmt == ImageFormat.YUV_420_888) saveLuma(i, tag);
            i.close();
            return s;
        } catch (Throwable t) {
            log("  capture error: " + t);
            return "error " + t.getClass().getSimpleName();
        }
    }

    private volatile String lastJpegInfo = null;

    /** Width x height from the JPEG's own SOF marker (the Image object only echoes the reader's size). */
    private static String jpegSize(byte[] d) {
        int i = 2;
        while (i + 9 < d.length) {
            if ((d[i] & 0xFF) != 0xFF) { i++; continue; }
            int m = d[i + 1] & 0xFF;
            if (m == 0xD8 || m == 0x01 || (m >= 0xD0 && m <= 0xD7)) { i += 2; continue; }
            int len = ((d[i + 2] & 0xFF) << 8) | (d[i + 3] & 0xFF);
            if (m >= 0xC0 && m <= 0xCF && m != 0xC4 && m != 0xC8 && m != 0xCC) {
                int h = ((d[i + 5] & 0xFF) << 8) | (d[i + 6] & 0xFF);
                int w = ((d[i + 7] & 0xFF) << 8) | (d[i + 8] & 0xFF);
                return w + "x" + h;
            }
            i += 2 + len;
        }
        return "unknown";
    }

    private void saveJpeg(Image img, String tag) {
        String name = "RAWPROBE_" + tag + "_" + img.getWidth() + "x" + img.getHeight() + "_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
        try {
            java.nio.ByteBuffer b = img.getPlanes()[0].getBuffer();
            byte[] data = new byte[b.remaining()];
            b.get(data);
            // The BLOB buffer is sized from jpeg.maxSize; keep only the JPEG itself (up to the last EOI marker)
            int end = data.length - 1;
            while (end > 1 && !((data[end - 1] & 0xFF) == 0xFF && (data[end] & 0xFF) == 0xD9)) end--;
            if (end > 1 && end + 1 < data.length) data = Arrays.copyOf(data, end + 1);
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/RawProbe");
            Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            try (OutputStream os = getContentResolver().openOutputStream(uri)) { os.write(data); }
            log("  Saved Pictures/RawProbe/" + name + " (" + (data.length / 1024) + " KB), real JPEG size " + jpegSize(data));
            lastJpegInfo = jpegSize(data) + ", " + (data.length / 1024) + " KB";
        } catch (Throwable t) {
            log("  Saving JPEG failed: " + t);
        }
    }

    /** Saves the brightness (Y) plane of a YUV frame as an 8-bit PGM image: enough to judge real detail. */
    private void saveLuma(Image img, String tag) {
        String name = "RAWPROBE_" + tag + "_" + img.getWidth() + "x" + img.getHeight() + "_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + "_luma.pgm";
        try {
            Image.Plane p = img.getPlanes()[0];
            java.nio.ByteBuffer b = p.getBuffer();
            int w = img.getWidth(), h = img.getHeight(), rs = p.getRowStride(), ps = p.getPixelStride();
            Uri uri = insertDownload(name, "image/x-portable-graymap");
            byte[] row = new byte[w];
            try (OutputStream os = new java.io.BufferedOutputStream(getContentResolver().openOutputStream(uri), 1 << 20)) {
                os.write(("P5\n" + w + " " + h + "\n255\n").getBytes("US-ASCII"));
                for (int y = 0; y < h; y++) {
                    if (ps == 1) {
                        b.position(y * rs);
                        b.get(row, 0, w);
                    } else {
                        for (int x = 0; x < w; x++) row[x] = b.get(y * rs + x * ps);
                    }
                    os.write(row);
                }
            }
            log("  Saved Download/RawProbe/" + name);
        } catch (Throwable t) {
            log("  Saving luma image failed: " + t);
        }
    }

    /** Normal plus high-resolution output sizes for a format. */
    private static Size[] allSizes(StreamConfigurationMap map, int fmt) {
        List<Size> l = new ArrayList<>();
        Size[] a = map.getOutputSizes(fmt), b = map.getHighResolutionOutputSizes(fmt);
        if (a != null) l.addAll(Arrays.asList(a));
        if (b != null) l.addAll(Arrays.asList(b));
        return l.toArray(new Size[0]);
    }

    private static Size largest(Size[] sizes) {
        Size best = null;
        for (Size s : sizes) if (best == null || (long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) best = s;
        return best;
    }

    /** Largest size whose width is at most maxW (used to pick the binned RAW and small streams). */
    private static Size largestUpTo(Size[] sizes, int maxW, boolean fourThree) {
        Size best = null;
        for (Size s : sizes) {
            if (s.getWidth() > maxW) continue;
            if (fourThree && s.getWidth() * 3 != s.getHeight() * 4) continue;
            if (best == null || (long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) best = s;
        }
        return best;
    }

    private void runTest(int mode) throws Exception {
        String name = mode == MODE_RAW_ONLY ? "RAW only" : mode == MODE_RAW_PREVIEW ? "RAW+preview"
                : mode == MODE_RAW_YUV ? "RAW+YUV" : "27MP control";
        log("\n=== Test " + mode + " (" + name + ") on camera " + cameraId + " ===");

        CameraCharacteristics ch = cameraManager.getCameraCharacteristics(cameraId);
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        // Slow (high-resolution) modes such as 108MP are listed separately from the normal sizes
        Size[] normal = map.getOutputSizes(ImageFormat.RAW_SENSOR);
        Size[] hi = map.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR);
        List<Size> all = new ArrayList<>();
        if (normal != null) all.addAll(Arrays.asList(normal));
        if (hi != null) all.addAll(Arrays.asList(hi));
        Size[] rawSizes = all.toArray(new Size[0]);
        if (rawSizes.length == 0) {
            log("This camera offers no RAW_SENSOR sizes.");
            return;
        }
        Size rawSize = mode == MODE_BINNED_PREVIEW ? largestUpTo(rawSizes, 6100, false) : largest(rawSizes);
        if (rawSize == null) rawSize = largest(rawSizes);
        log("RAW size: " + rawSize + "  (normal: " + Arrays.toString(normal)
                + ", high-res: " + (hi == null ? "[]" : Arrays.toString(hi)) + ")");
        if (hi != null && Arrays.asList(hi).contains(rawSize)) log("(this is a high-resolution mode: expect a slow capture)");

        AtomicReference<Image> rawImage = new AtomicReference<>();
        AtomicReference<TotalCaptureResult> result = new AtomicReference<>();
        AtomicReference<String> failure = new AtomicReference<>();
        CountDownLatch imageLatch = new CountDownLatch(1);
        CountDownLatch resultLatch = new CountDownLatch(1);

        ImageReader rawReader = ImageReader.newInstance(rawSize.getWidth(), rawSize.getHeight(), ImageFormat.RAW_SENSOR, 1);
        rawReader.setOnImageAvailableListener(r -> {
            Image img = r.acquireNextImage();
            if (img != null && rawImage.compareAndSet(null, img)) imageLatch.countDown();
            else if (img != null) img.close();
        }, cb);

        ImageReader yuvReader = null;
        Surface previewSurface = null;
        List<Surface> surfaces = new ArrayList<>();
        surfaces.add(rawReader.getSurface());

        if (mode == MODE_RAW_PREVIEW || mode == MODE_BINNED_PREVIEW) {
            SurfaceTexture st = texture.getSurfaceTexture();
            if (st == null) {
                log("Preview surface not ready yet; try again in a second.");
                rawReader.close();
                return;
            }
            Size pv = largestUpTo(map.getOutputSizes(SurfaceTexture.class), 1920, true);
            if (pv == null) pv = new Size(1440, 1080);
            st.setDefaultBufferSize(pv.getWidth(), pv.getHeight());
            previewSurface = new Surface(st);
            surfaces.add(previewSurface);
            log("Preview stream: " + pv);
        } else if (mode == MODE_RAW_YUV) {
            Size ys = largestUpTo(map.getOutputSizes(ImageFormat.YUV_420_888), 1280, true);
            if (ys == null) ys = new Size(640, 480);
            yuvReader = ImageReader.newInstance(ys.getWidth(), ys.getHeight(), ImageFormat.YUV_420_888, 3);
            yuvReader.setOnImageAvailableListener(r -> {
                Image i = r.acquireLatestImage();
                if (i != null) i.close();
            }, cb);
            previewSurface = yuvReader.getSurface();
            surfaces.add(previewSurface);
            log("YUV stream: " + ys);
        }

        // ---- open camera
        AtomicReference<CameraDevice> devRef = new AtomicReference<>();
        CountDownLatch openLatch = new CountDownLatch(1);
        long t0 = System.currentTimeMillis();
        cameraManager.openCamera(cameraId, new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice d) { devRef.set(d); openLatch.countDown(); }
            @Override public void onDisconnected(CameraDevice d) { log("camera disconnected"); d.close(); openLatch.countDown(); }
            @Override public void onError(CameraDevice d, int e) { log("camera error " + e); d.close(); openLatch.countDown(); }
        }, cb);
        if (!openLatch.await(10, TimeUnit.SECONDS) || devRef.get() == null) {
            log("Could not open camera.");
            cleanup(null, null, rawReader, yuvReader, previewSurface);
            return;
        }
        CameraDevice dev = devRef.get();
        log("Camera opened (" + (System.currentTimeMillis() - t0) + " ms)");

        // ---- session
        AtomicReference<CameraCaptureSession> sessRef = new AtomicReference<>();
        CountDownLatch sessLatch = new CountDownLatch(1);
        dev.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession s) { sessRef.set(s); sessLatch.countDown(); }
            @Override public void onConfigureFailed(CameraCaptureSession s) { log("Session configuration FAILED (HAL rejected this stream combination)"); sessLatch.countDown(); }
        }, cb);
        if (!sessLatch.await(15, TimeUnit.SECONDS) || sessRef.get() == null) {
            log("No session.");
            cleanup(null, dev, rawReader, yuvReader, previewSurface);
            return;
        }
        CameraCaptureSession sess = sessRef.get();
        log("Session configured (" + (System.currentTimeMillis() - t0) + " ms)");

        // ---- warm up 3A on the small stream, if there is one
        if (previewSurface != null) {
            CaptureRequest.Builder pb = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            pb.addTarget(previewSurface);
            pb.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
            pb.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            sess.setRepeatingRequest(pb.build(), null, cb);
            log("Preview running, letting exposure settle for 2 s...");
            Thread.sleep(2000);
        }

        // ---- the actual RAW capture
        CaptureRequest.Builder rb = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
        rb.addTarget(rawReader.getSurface());
        if (previewSurface != null) rb.addTarget(previewSurface);
        if (mode == MODE_RAW_ONLY) {
            long exp = PRESETS[preset][0];
            int iso = (int) PRESETS[preset][1];
            Range<Integer> isoRange = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            if (isoRange != null) iso = isoRange.clamp(iso);
            rb.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF);
            rb.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
            rb.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp);
            rb.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
            rb.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(exp, 100_000_000L));
            rb.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            rb.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f); // infinity
            log("Manual exposure: " + (exp / 1000) + " us, ISO " + iso + ", focus at infinity");
        } else {
            rb.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
            rb.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        }

        long tc = System.currentTimeMillis();
        sess.capture(rb.build(), new CameraCaptureSession.CaptureCallback() {
            @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
                result.set(res); resultLatch.countDown();
            }
            @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure f) {
                failure.set("reason=" + f.getReason() + " imageCaptured=" + f.wasImageCaptured());
                resultLatch.countDown(); imageLatch.countDown();
            }
        }, cb);
        log("RAW capture requested...");

        boolean gotImage = imageLatch.await(CAPTURE_TIMEOUT_S, TimeUnit.SECONDS);
        boolean gotResult = resultLatch.await(3, TimeUnit.SECONDS);
        long dt = System.currentTimeMillis() - tc;

        if (failure.get() != null) {
            log("RESULT: capture FAILED after " + dt + " ms (" + failure.get() + ")");
        } else if (!gotImage) {
            log("RESULT: TIMEOUT - no RAW frame after " + CAPTURE_TIMEOUT_S + " s (this is the hang)");
        } else if (!gotResult) {
            log("RESULT: got RAW frame but no capture result; cannot write DNG");
        } else {
            Image img = rawImage.get();
            log("RESULT: OK in " + dt + " ms, frame " + img.getWidth() + "x" + img.getHeight()
                    + ", rowStride " + img.getPlanes()[0].getRowStride());
            Integer exp = null;
            Long et = result.get().get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Integer is = result.get().get(CaptureResult.SENSOR_SENSITIVITY);
            log("Captured with exposure " + (et == null ? "?" : (et / 1000) + " us") + ", ISO " + is);
            saveDng(ch, result.get(), img, mode);
        }

        Image img = rawImage.getAndSet(null);
        if (img != null) img.close();
        cleanup(sess, dev, rawReader, yuvReader, previewSurface);
        log("Done.");
    }

    private void saveDng(CameraCharacteristics ch, TotalCaptureResult res, Image img, int mode) {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String file = "RAWPROBE_m" + mode + "_" + img.getWidth() + "x" + img.getHeight() + "_" + stamp + ".dng";
        try (DngCreator dng = new DngCreator(ch, res)) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, file);
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng");
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/RawProbe");
            ContentResolver cr = getContentResolver();
            Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new IllegalStateException("MediaStore insert returned null");
            long t = System.currentTimeMillis();
            try (OutputStream os = cr.openOutputStream(uri)) {
                dng.writeImage(os, img);
            }
            log("Saved Pictures/RawProbe/" + file + " (" + (System.currentTimeMillis() - t) + " ms)");
        } catch (Throwable t) {
            log("DNG writer refused (" + t.getMessage() + "); saving raw data + metadata instead");
            Log.e(TAG, "saveDng", t);
            saveRawFallback(ch, res, img, mode, stamp);
        }
    }

    /** Writes the 16-bit RAW plane (row padding removed) and a text file with everything needed to convert it. */
    private void saveRawFallback(CameraCharacteristics ch, TotalCaptureResult res, Image img, int mode, String stamp) {
        String base = "RAWPROBE_m" + mode + "_" + img.getWidth() + "x" + img.getHeight() + "_" + stamp;
        try {
            Image.Plane p = img.getPlanes()[0];
            java.nio.ByteBuffer buf = p.getBuffer();
            int w = img.getWidth(), h = img.getHeight(), stride = p.getRowStride();
            byte[] row = new byte[w * 2];
            Uri rawUri = insertDownload(base + ".raw16", "application/octet-stream");
            long t = System.currentTimeMillis();
            try (OutputStream os = new java.io.BufferedOutputStream(getContentResolver().openOutputStream(rawUri), 1 << 20)) {
                for (int y = 0; y < h; y++) {
                    buf.position(y * stride);
                    buf.get(row, 0, w * 2);
                    os.write(row);
                }
            }
            StringBuilder m = new StringBuilder();
            m.append("width=").append(w).append("\nheight=").append(h)
                    .append("\nformat=uint16 little-endian, ").append(w).append("x").append(h).append(", no padding")
                    .append("\ncfa=").append(ch.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT))
                    .append(" (0=RGGB 1=GRBG 2=GBRG 3=BGGR)")
                    .append("\nwhiteLevel=").append(ch.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL))
                    .append("\nblackLevelPattern=").append(ch.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN))
                    .append("\ndynamicBlackLevel=").append(Arrays.toString(res.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)))
                    .append("\nneutralColorPoint=").append(Arrays.toString(res.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)))
                    .append("\ncolorTransform1=").append(ch.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1))
                    .append("\nforwardMatrix1=").append(ch.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1))
                    .append("\nexposureNs=").append(res.get(CaptureResult.SENSOR_EXPOSURE_TIME))
                    .append("\niso=").append(res.get(CaptureResult.SENSOR_SENSITIVITY))
                    .append("\npixelArray=").append(ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE))
                    .append("\npreCorrectionActiveArray=").append(ch.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE))
                    .append("\n");
            Uri metaUri = insertDownload(base + ".txt", "text/plain");
            try (OutputStream os = getContentResolver().openOutputStream(metaUri)) {
                os.write(m.toString().getBytes("UTF-8"));
            }
            log("Saved Download/RawProbe/" + base + ".raw16 + .txt (" + (System.currentTimeMillis() - t) + " ms)");
        } catch (Throwable t) {
            log("Saving raw fallback failed: " + t);
            Log.e(TAG, "saveRawFallback", t);
        }
    }

    private Uri insertDownload(String name, String mime) {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
        cv.put(MediaStore.Downloads.MIME_TYPE, mime);
        cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/RawProbe");
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) throw new IllegalStateException("MediaStore insert returned null for " + name);
        return uri;
    }

    /** Close everything; a hung HAL can block close(), so do it on a separate thread with a time limit. */
    private void cleanup(CameraCaptureSession sess, CameraDevice dev, ImageReader raw, ImageReader yuv, Surface preview) {
        CountDownLatch done = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            try { if (sess != null) sess.abortCaptures(); } catch (Throwable ignored) { }
            try { if (sess != null) sess.close(); } catch (Throwable ignored) { }
            try { if (dev != null) dev.close(); } catch (Throwable ignored) { }
            try { raw.close(); } catch (Throwable ignored) { }
            try { if (yuv != null) yuv.close(); } catch (Throwable ignored) { }
            try { if (preview != null && yuv == null) preview.release(); } catch (Throwable ignored) { }
            done.countDown();
        }, "probe-cleanup");
        t.start();
        try {
            if (!done.await(10, TimeUnit.SECONDS)) {
                log("Camera did not close within 10 s (HAL stuck). Force-stop the app; if the camera stays busy, run: adb shell \"su -c 'killall cameraserver'\"");
            }
        } catch (InterruptedException ignored) { }
    }
}
