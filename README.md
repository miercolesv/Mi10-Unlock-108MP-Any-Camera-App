# Mi 10: Unlock 108MP in Any Camera App

Real 12032×9024 (108 MP) photos on the **Xiaomi Mi 10 (umi)** with **LineageOS** and other custom ROMs that keep Xiaomi's camera blobs, in **any Camera2 app**: Open Camera, GCam ports, your own apps. No MIUI camera port needed. Mi 10 Pro (cmi) is accepted by the installer but untested.

![108 MP next to the same photo reduced to 27 MP and enlarged back, 250 % crop](docs/108mp-vs-27mp.png)

*A 108 MP shot taken through the normal Camera2 API in the ultra-pixel mode this module enables (left), and the same image reduced to 27 MP and scaled back up (right). 250 % crop of a carpet; both halves brightened by the same amount.*

## What it does

The Mi 10 has a 108 MP Samsung HMX quad-Bayer sensor. Xiaomi's camera driver can capture at full resolution, but on custom ROMs third-party apps only ever see 27 MP:

| Problem | Fix in this module |
|---|---|
| The driver lists 108 MP YUV/JPEG only in private Xiaomi metadata, so Android silently shrinks any 12032×9024 request to 1920×1440 | Adds 12032×9024 and 12032×6768 (16:9, 81 MP) YUV/JPEG to the **public** stream configuration list |
| The 108 MP JPEG encoder needs a larger output buffer than Android allocates from `android.jpeg.maxSize` | Sets `android.jpeg.maxSize` to the size the driver expects for 108 MP |
| In normal mode the driver upscales a binned 27 MP frame to 108 MP | Runs every session that contains a 12032-wide stream in Xiaomi's **ultra-pixel mode (`0x80F3`)**, the mode the MIUI camera uses, so the sensor is read at full resolution |
| The driver writes the JPEG length marker where Android doesn't look, so apps saved ~197 MB files | Moves the marker to the end of the buffer, so files are their real size (about 10–30 MB) |
| In low light the driver falls back to binning | Optional switch to use the full-resolution readout in any light (see below) |

All of this happens in a small wrapper around the vendor camera HAL module (`camera.qcom.so`). The original driver is not modified; disabling the module restores stock behaviour.

## Requirements

- Xiaomi Mi 10 (umi), or possibly Mi 10 Pro (cmi)
- A custom ROM using Xiaomi's vendor camera blobs (tested: LineageOS)
- Magisk (root)

## Install

1. Download `Mi10_QCFA_shim_<version>.zip` from [Releases](../../releases).
2. Magisk → Modules → Install from storage → pick the zip → reboot.
3. Open your camera app. In **Open Camera**: Settings → enable **Camera2 API** → Photo settings → Resolution → **12032 × 9024 (108 MP)** or **12032 × 6768 (81 MP)**.

A 108 MP shot takes about 2–4 s. The preview may stutter while the full-resolution frame is processed.

### Check it is active

```
adb logcat -d | grep qcfa_shim
```

After a 108 MP shot you should see `108MP stream 12032x9024 …: using operating mode 0x80F3`. A shot that used the full-resolution readout also logs `RealtimeFeatureSWRemosaic` (`adb logcat -d | grep SWRemosaic`).

## Full resolution in low light: `auto` / `always`

Xiaomi's driver decides per shot, from the light level, whether to read the sensor at full resolution or bin 4 pixels into 1:

- **`auto`** (default): Xiaomi's own thresholds. Full resolution in good light; in the dark it bins, with correct colours.
- **`always`**: full resolution in any light. Dark photos get a **purple/magenta tint** (the driver's full-resolution tuning isn't calibrated for high gain), and they are noisier.

```
adb shell "su -c 'sh /data/adb/modules/mi10_qcfa_shim/fullres.sh always'"
adb shell "su -c 'sh /data/adb/modules/mi10_qcfa_shim/fullres.sh auto'"
adb shell "su -c 'sh /data/adb/modules/mi10_qcfa_shim/fullres.sh'"        # show current setting
```

Close the camera app before switching. The script restarts the camera service, and the setting is kept across reboots. Internally it sets the Qualcomm properties `persist.vendor.camera.quadCFA.{userDefined,aecGain,luxIndex,adrcGain,shortGain}`.

In dim light, a full-resolution readout doesn't add real detail: each of the four small pixels gets a quarter of the light, and noise reduction removes the difference. Real 108 MP detail needs good light.

## Uninstall

Disable or remove the module in Magisk and reboot. Nothing outside the module is changed.

## How it works

The module installs a shim as `/vendor/lib64/hw/camera.qcom.so` (overlay) and keeps the original as `camera.qcom.real.so`, which the shim loads as a `DT_NEEDED` dependency. That way `com.qti.chi.override.so`'s lookup of `ChiEntry` through `camera.qcom.so` still resolves into the original driver. The shim exports its own `HMI` (camera module), which forwards every call. It changes four things:

1. **`get_camera_info` / `get_physical_camera_info`**: clones the static metadata of cameras whose `org.codeaurora.qcamera3.quadra_cfa.qcfa_dimension` is set. It appends YUV_420_888 and BLOB outputs at the full quad-CFA size (plus 16:9) with min-frame and stall durations, and scales `android.jpeg.maxSize`.
2. **`configure_streams`**: if the app uses operating mode 0 and a stream is 12000+ px wide, the driver receives `0x80F3` (`SESSION_OPERATION_MODE_NORMAL_ULTRA_PIXEL_PHOTOGRAPHY`, taken from Xiaomi's camera app).
3. **`process_capture_result`**: for BLOB buffers, if the `camera3_jpeg_blob` header isn't at the end of the buffer, it finds it nearby and copies it there.
4. Everything else (requests, flush, vendor tags, torch, …) goes straight to the original driver.

The findings behind it, briefly:
- 108 MP YUV/JPEG is only accepted by the driver when Android passes the exact size through, which requires the size to be in the public list.
- Full-size RAW (12032×9024 `RAW_SENSOR`) has no matching CHI usecase in this driver (`Failed to match usecase`), so RAW stays at 27 MP.
- The threshold properties above were found as strings in `com.qti.chi.override.so` (`IsQuadCFANeed`).

## Repository layout

| Path | What |
|---|---|
| `shim/qcfa_shim.c` | The HAL wrapper (C, no AOSP headers needed) |
| `shim/build.sh` | Builds `qcfa_shim.so` with the Android NDK |
| `shim/tests/` | Host tests against AOSP `libcamera_metadata` and a fake vendor module (`test.sh`) |
| `module/` | Magisk module (installer, `fullres.sh` switch, boot scripts) |
| `build.sh` | Builds the module zip: `ANDROID_NDK_HOME=… ./build.sh` (add `rawprobe` to also build the app) |
| `rawprobe/` | **RAW Probe**, a test app that tries stream sizes, operating modes and vendor tags automatically and writes a report with HAL logs (built without Gradle: `fetch_deps.sh` + `build.sh`) |
| `tools/camera_caps.py` | Summarises `dumpsys media.camera`: largest sizes per stream list, vendor keys |
| `tools/raw16_convert.py` | Turns a RAW Probe `.raw16` + `.txt` into DNG + preview JPEG |
| `tools/jpeg_trim.py` | Cuts a padded camera JPEG (e.g. 197 MB) down to the real image |
| `tools/miuicam_keymap.py` | Maps the decompiled MIUI camera's obfuscated metadata keys to vendor tag names |
| `tools/compare_camera_vendor.sh`, `tools/pb_scan.py` | OTA vendor extraction/diff and a schema-less protobuf scanner (used for the Pixel 8 investigation) |
| `extras/camx-override-module/` | Earlier approach: CamX overrides (`exposeFullSizeForQCFA`); exposes 108 MP RAW only, superseded by the shim |
| `extras/pixel8-50mp-probe/` | Experimental probe for the Pixel 8's 50 MP mode (needs root; untested) |

## Other phones

Only the Mi 10 (umi) on LineageOS has been tested. Other 108 MP Xiaomis with a **Qualcomm** chip and Xiaomi's camera blobs may work with small changes, for example the Mi 10 Pro, Mi Note 10 / CC9 Pro, Mi 10T Pro, Redmi Note 10 Pro and Mi 11. The HAL module name, the JPEG buffer size and the operating mode may differ. MediaTek devices use a different camera stack and won't work.

If you try it on another device, please open an issue with:

```
adb shell getprop ro.product.device
adb shell "su -c 'ls /vendor/lib64/hw/ | grep -i camera'"
adb logcat -d | grep -E "qcfa_shim|SWRemosaic|CamX|CHIUSECASE" > log.txt
```
