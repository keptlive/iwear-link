#!/usr/bin/env bash
# Build signed standalone Wear OS APK for iWear Link Pro v2.0.0 (direct ADB sideload to Galaxy Watch / Wear OS).
set -euo pipefail
cd "$(dirname "$0")"

SDK_DIR=${ANDROID_SDK_DIR:-$HOME/android-sdk}
ANDROID_JAR=${ANDROID_JAR:-$SDK_DIR/android-35/android.jar}
AAPT_ANDROID_JAR=${AAPT_ANDROID_JAR:-$SDK_DIR/android-34/android.jar}
D8_JAR=${D8_JAR:-$SDK_DIR/android-15/lib/d8.jar}
KEYSTORE=${KEYSTORE:-$HOME/.android/iwear-link-upload.keystore}
KEY_ALIAS=${KEY_ALIAS:-iwear-upload}
KEY_PASS=${KEY_PASS:-iwearlink}

if [ ! -d "libs" ] || [ -z "$(ls -A libs/*.jar 2>/dev/null)" ]; then
    ./scripts/fetch-wear-libs.sh
fi
WEAR_JARS=(libs/*.jar)
WEAR_CP=$(IFS=:; echo "${WEAR_JARS[*]}")

B=build/apk
rm -rf "$B"
mkdir -p "$B/gen" "$B/classes" "$B/dex" "$B/res_flat"

# 1. Compile resources with aapt2
aapt2 compile --dir res -o "$B/res_flat/resources.zip"
aapt2 link \
    -o "$B/app.unsigned.apk" \
    -I "$AAPT_ANDROID_JAR" \
    --manifest AndroidManifest.xml \
    --java "$B/gen" \
    --auto-add-overlay \
    "$B/res_flat/resources.zip"

# 2. Compile Java 17 -> DEX (with Jetpack Wear Tiles + Complications libs)
javac -nowarn -Xlint:-options -source 17 -target 17 \
    -cp "$ANDROID_JAR:$WEAR_CP" -d "$B/classes" \
    $(find src "$B/gen" -name '*.java')

java -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 30 \
    --lib "$ANDROID_JAR" --output "$B/dex" \
    $(find "$B/classes" -name '*.class') \
    "${WEAR_JARS[@]}"

(cd "$B/dex" && aapt add -f ../app.unsigned.apk classes*.dex >/dev/null)
zipalign -f -p 4 "$B/app.unsigned.apk" "$B/app.aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KEY_PASS" -keypass "$KEY_PASS" \
        -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=iWear Link, O=iWear Link" >/dev/null 2>&1
    echo "Created release upload keystore at $KEYSTORE (BACK THIS FILE UP FOR GOOGLE PLAY!)"
fi

mkdir -p build
OUT="build/iwear-link-pro-2.0.0.apk"
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" --ks-pass "pass:$KEY_PASS" \
    --out "$OUT" "$B/app.aligned.apk"
apksigner verify "$OUT"
echo "BUILT_WEAR_APK: $OUT ($(stat -c %s "$OUT") bytes)"
