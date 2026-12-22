#!/usr/bin/env bash
# Compile the app sources and every tests/*Test.java against android.jar, then run each test's main().
set -euo pipefail
cd "$(dirname "$0")/.."

SDK_DIR=${ANDROID_SDK_DIR:-$HOME/android-sdk}
ANDROID_JAR=${ANDROID_JAR:-$SDK_DIR/android-35/android.jar}
[ -f "$ANDROID_JAR" ] || { echo "ERROR: android.jar not found: $ANDROID_JAR (set ANDROID_JAR)" >&2; exit 1; }
if [ -z "$(ls -A libs/*.jar 2>/dev/null)" ]; then
    ./scripts/fetch-wear-libs.sh
fi

OUT=build/tests
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/gen"

# The app sources need the generated R class.
aapt2 compile --dir res -o "$OUT/resources.zip"
aapt2 link -o "$OUT/res.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml \
    --java "$OUT/gen" --auto-add-overlay "$OUT/resources.zip"

CP="$ANDROID_JAR:$(printf '%s:' libs/*.jar)"
javac -nowarn -Xlint:-options -source 17 -target 17 -cp "$CP" -d "$OUT/classes" \
    $(find src tests "$OUT/gen" -name '*.java')

count=0
for f in tests/*Test.java; do
    name=$(basename "$f" .java)
    echo "== $name"
    java -ea -cp "$OUT/classes:$CP" "$name"
    count=$((count + 1))
done
echo "TESTS_PASSED: $count test files"
