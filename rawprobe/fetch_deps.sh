#!/usr/bin/env bash
# Downloads the four jars build.sh needs into dl/ (no Android SDK or Gradle required).
set -euo pipefail
cd "$(dirname "$0")"; mkdir -p dl
get() { [ -s "dl/$1" ] || curl -fL -o "dl/$1" "$2"; }
get aapt2.jar       https://dl.google.com/android/maven2/com/android/tools/build/aapt2/9.5.3-16666295/aapt2-9.5.3-16666295-linux.jar
get r8.jar          https://dl.google.com/android/maven2/com/android/tools/r8/9.6.1/r8-9.6.1.jar
get apksig.jar      https://dl.google.com/android/maven2/com/android/tools/build/apksig/9.5.3/apksig-9.5.3.jar
get android-all.jar https://repo1.maven.org/maven2/org/robolectric/android-all/15-robolectric-14663667-2/android-all-15-robolectric-14663667-2.jar
ls -la dl
