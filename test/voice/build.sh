#!/bin/sh
set -eu
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:?}/build-tools/36.0.0"
platform="$ANDROID_HOME/platforms/android-36/android.jar"
mkdir -p build/classes build/dex
javac --release 11 -classpath "$platform" -d build/classes SpeechResult.java
"$sdk/d8" --min-api 28 --lib "$platform" --output build/dex build/classes/bridge/fixture/voice/SpeechResult.class
"$sdk/aapt2" link -I "$platform" --manifest AndroidManifest.xml -o build/fixture-unsigned.apk
(cd build/dex && zip -q ../fixture-unsigned.apk classes.dex)
"$sdk/zipalign" -f 4 build/fixture-unsigned.apk build/fixture-aligned.apk
"$sdk/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --out build/fixture.apk build/fixture-aligned.apk
