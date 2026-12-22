#!/usr/bin/env bash
# Build & validate signed Google Play Store Android App Bundle (.aab) for iWear Link Pro v2.1.1.
set -euo pipefail
cd "$(dirname "$0")"

SDK_DIR=${ANDROID_SDK_DIR:-$HOME/android-sdk}
ANDROID_JAR=${ANDROID_JAR:-$SDK_DIR/android-35/android.jar}
AAPT_ANDROID_JAR=${AAPT_ANDROID_JAR:-$SDK_DIR/android-34/android.jar}
D8_JAR=${D8_JAR:-$SDK_DIR/android-15/lib/d8.jar}
BUNDLETOOL_JAR=${BUNDLETOOL_JAR:-$HOME/.cache/iwear-link/bundletool-all.jar}
KEY_ALIAS=${KEY_ALIAS:-iwear-upload}

# Signing. UNSIGNED=1 builds without a key (CI, F-Droid). Otherwise KEYSTORE and KEY_PASS must be set.
UNSIGNED=${UNSIGNED:-0}
if [ "$UNSIGNED" != 1 ]; then
    : "${KEYSTORE:?set KEYSTORE to the upload keystore file, or UNSIGNED=1}"
    : "${KEY_PASS:?set KEY_PASS to the keystore password, or UNSIGNED=1}"
    [ -f "$KEYSTORE" ] || { echo "ERROR: keystore not found: $KEYSTORE" >&2; exit 1; }
    export KEY_PASS
fi

if [ ! -d "libs" ] || [ -z "$(ls -A libs/*.jar 2>/dev/null)" ]; then
    ./scripts/fetch-wear-libs.sh
fi
WEAR_JARS=(libs/*.jar)
WEAR_CP=$(IFS=:; echo "${WEAR_JARS[*]}")

if [ ! -f "$BUNDLETOOL_JAR" ]; then
    mkdir -p "$(dirname "$BUNDLETOOL_JAR")"
    echo "Downloading official Google bundletool-all-1.17.2.jar..."
    curl -fSL "https://github.com/google/bundletool/releases/download/1.17.2/bundletool-all-1.17.2.jar" \
        -o "$BUNDLETOOL_JAR"
fi

B=build/aab
rm -rf "$B"
mkdir -p "$B/gen" "$B/classes" "$B/dex" "$B/res_flat"

# 1. Compile resources & link into proto-format APK required by Android App Bundles
aapt2 compile --dir res -o "$B/res_flat/resources.zip"
aapt2 link \
    --proto-format \
    -o "$B/proto.apk" \
    -I "$AAPT_ANDROID_JAR" \
    --manifest AndroidManifest.xml \
    --java "$B/gen" \
    --auto-add-overlay \
    "$B/res_flat/resources.zip"

# 2. Compile Java 17 -> DEX
javac -nowarn -Xlint:-options -source 17 -target 17 \
    -cp "$ANDROID_JAR:$WEAR_CP" -d "$B/classes" \
    $(find src "$B/gen" -name '*.java')

java -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 30 \
    --lib "$ANDROID_JAR" --output "$B/dex" \
    $(find "$B/classes" -name '*.class') \
    "${WEAR_JARS[@]}"

# 3. Assemble base.zip module layout (manifest/AndroidManifest.xml, resources.pb, res/, dex/classes*.dex)
python3 - "$B/proto.apk" "$B/dex" "$B/base.zip" <<'PYEOF'
import glob, os, sys, zipfile
proto_apk, dex_dir, out_zip = sys.argv[1:4]
dex_files = sorted(glob.glob(os.path.join(dex_dir, "classes*.dex")))
if not dex_files:
    raise SystemExit("No DEX files produced")
with zipfile.ZipFile(proto_apk, "r") as zin, zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED) as zout:
    for info in zin.infolist():
        data = zin.read(info.filename)
        if info.filename == "AndroidManifest.xml":
            zout.writestr("manifest/AndroidManifest.xml", data)
        else:
            zout.writestr(info.filename, data)
    for dex in dex_files:
        zout.write(dex, "dex/" + os.path.basename(dex))
PYEOF

# 4. Build Android App Bundle (.aab) via Google bundletool
mkdir -p build
OUT="build/iwear-link-pro-2.1.1-release.aab"
rm -f "$OUT"
java -jar "$BUNDLETOOL_JAR" build-bundle \
    --modules="$B/base.zip" \
    --output="$OUT"

# 5. Sign .aab with Play upload keystore
if [ "$UNSIGNED" != 1 ]; then
    jarsigner -sigalg SHA256withRSA -digestalg SHA-256 \
        -keystore "$KEYSTORE" -storepass:env KEY_PASS -keypass:env KEY_PASS \
        "$OUT" "$KEY_ALIAS" >/dev/null
    jarsigner -verify "$OUT" >/dev/null
fi

# 6. Validate bundle integrity
java -jar "$BUNDLETOOL_JAR" validate --bundle="$OUT"
echo "BUILT_PLAY_AAB: $OUT ($(stat -c %s "$OUT") bytes)"
