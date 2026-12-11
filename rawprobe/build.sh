#!/usr/bin/env bash
# Builds RAW Probe without Gradle or the Android SDK installer:
#   javac (against Robolectric's android-all jar) -> d8 -> aapt2 link -> apksig sign
# Inputs in dl/: aapt2.jar (linux), r8.jar, apksig.jar, android-all.jar
set -euo pipefail
cd "$(dirname "$0")"
DL=dl; OUT=out; rm -rf "$OUT"; mkdir -p "$OUT"/{classes,dex,tools}
JOPTS="-Xlint:-options -nowarn"

# aapt2 native binary from the Maven jar
[ -x "$OUT/aapt2" ] || { unzip -o -q "$DL/aapt2.jar" aapt2 -d "$OUT"; chmod +x "$OUT/aapt2"; }

# 1. compile app
javac $JOPTS --release 8 -cp "$DL/android-all.jar" -encoding UTF-8 \
  -d "$OUT/classes" $(find src/java -name '*.java')

# 2. dex
java -cp "$DL/r8.jar" com.android.tools.r8.D8 --release --min-api 29 \
  --lib "$DL/android-all.jar" --lib "$(dirname $(dirname $(readlink -f $(which javac))))" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

# 3. manifest + resource table
"$OUT/aapt2" link --manifest src/AndroidManifest.xml -I "$DL/android-all.jar" \
  --min-sdk-version 29 --target-sdk-version 29 -o "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -X ../unsigned.apk classes.dex)

# 4. sign (key is created once and reused so updates install over the old version)
KS=keystore.p12; PW=rawprobe
[ -f "$KS" ] || keytool -genkeypair -storetype PKCS12 -keystore "$KS" -storepass "$PW" -keypass "$PW" \
  -alias rawprobe -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=RAW Probe" >/dev/null 2>&1
javac $JOPTS -cp "$DL/apksig.jar" -d "$OUT/tools" src/java-tools/SignApk.java
java -cp "$DL/apksig.jar:$OUT/tools" SignApk "$OUT/unsigned.apk" "$OUT/RawProbe.apk" "$KS" "$PW" rawprobe
ls -la "$OUT/RawProbe.apk"
