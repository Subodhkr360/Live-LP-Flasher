#!/bin/bash
set -e

PROJ="$(cd "$(dirname "$0")" && pwd)"
BUILD="$PROJ/build"
SDK="${ANDROID_JAR:-/data/user/0/com.agy/files/.gemini/antigravity-app/scratch/android_sdk/android-34.jar}"
FW_RES="${FW_RES:-/system/framework/framework-res.apk}"

rm -rf "$BUILD/res_flat" "$BUILD/gen" "$BUILD/obj" "$BUILD/dex" "$BUILD/unaligned.apk" "$BUILD/aligned.apk"
mkdir -p "$BUILD/res_flat" "$BUILD/gen" "$BUILD/obj" "$BUILD/dex"

aapt2 compile --dir "$PROJ/res" -o "$BUILD/res_flat/res.zip"
aapt2 link -I "$FW_RES" \
    --manifest "$PROJ/AndroidManifest.xml" \
    --java "$BUILD/gen" \
    "$BUILD/res_flat/res.zip" \
    -o "$BUILD/unaligned.apk"

javac -source 11 -target 11 -classpath "$SDK" -d "$BUILD/obj" \
    "$PROJ/src/com/subodhkr360/liveflasher/RootFlasher.java" \
    "$PROJ/src/com/subodhkr360/liveflasher/MainActivity.java" \
    "$BUILD/gen/com/subodhkr360/liveflasher/R.java"

d8 --min-api 29 --output "$BUILD/dex" $(find "$BUILD/obj" -name "*.class")
(cd "$BUILD/dex" && zip -j "$BUILD/unaligned.apk" classes.dex)
zipalign -f 4 "$BUILD/unaligned.apk" "$BUILD/aligned.apk"

if [ ! -f "$BUILD/debug.keystore" ]; then
    keytool -genkeypair -v -keystore "$BUILD/debug.keystore" -storepass android \
        -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
        -validity 10000 -dname "CN=LiveLPFlasher,O=Android,C=US"
fi

apksigner sign --ks "$BUILD/debug.keystore" --ks-pass pass:android --key-pass pass:android \
    --out "$PROJ/LiveLPFlasher.apk" "$BUILD/aligned.apk"

ls -lh "$PROJ/LiveLPFlasher.apk"
