#!/usr/bin/env bash
# Fetch official Jetpack Wear OS Tiles + ProtoLayout + Watch Face Complications JARs (Zero Gradle).
set -euo pipefail
cd "$(dirname "$0")/.."

JARS_DIR="libs"
TMP_DIR=".tmp-fetch"
mkdir -p "$JARS_DIR" "$TMP_DIR"
trap 'rm -rf "$TMP_DIR"' EXIT

GOOGLE_MAVEN="https://dl.google.com/dl/android/maven2"
MAVEN_CENTRAL="https://repo1.maven.org/maven2"

fetch_artifact() {
    local repo="$1"
    local group="$2"
    local artifact="$3"
    local version="$4"
    local ext="$5"
    local out_jar="$JARS_DIR/${artifact}-${version}.jar"

    if [ -s "$out_jar" ]; then
        return 0
    fi

    local group_path="${group//./\/}"
    local url="${repo}/${group_path}/${artifact}/${version}/${artifact}-${version}.${ext}"
    local tmp_file="$TMP_DIR/${artifact}-${version}.${ext}"

    echo "  [fetch] ${group}:${artifact}:${version} (${ext})"
    curl -fsSL --retry 3 "$url" -o "$tmp_file"

    if [ "$ext" = "aar" ]; then
        unzip -p "$tmp_file" classes.jar > "$out_jar"
    else
        mv "$tmp_file" "$out_jar"
    fi

    if [ ! -s "$out_jar" ]; then
        echo "ERROR: empty jar for ${group}:${artifact}:${version}" >&2
        rm -f "$out_jar"
        exit 1
    fi
}

# Wear OS Tiles 1.3.0 + ProtoLayout 1.1.0
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.tiles"       "tiles"                   "1.3.0"  "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.tiles"       "tiles-proto"             "1.3.0"  "jar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.protolayout" "protolayout"             "1.1.0"  "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.protolayout" "protolayout-expression"  "1.1.0"  "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.protolayout" "protolayout-proto"       "1.1.0"  "jar"

# Watch Face Complications 1.1.1 (iPhone Battery & Link Status Complication on any Watch Face)
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.watchface"   "watchface-complications-data-source" "1.1.1" "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.watchface"   "watchface-complications-data"        "1.1.1" "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.wear.watchface"   "watchface-complications"             "1.1.1" "aar"

# AndroidX transitive runtime dependencies
fetch_artifact "$GOOGLE_MAVEN" "androidx.concurrent"       "concurrent-futures"      "1.1.0"  "jar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.collection"       "collection"              "1.2.0"  "jar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.annotation"       "annotation-jvm"          "1.7.1"  "jar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.annotation"       "annotation-experimental" "1.4.0"  "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.versionedparcelable" "versionedparcelable"  "1.1.1"  "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.core"             "core"                    "1.9.0"  "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.lifecycle"        "lifecycle-runtime"       "2.5.1"  "aar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.lifecycle"        "lifecycle-common"        "2.5.1"  "jar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.arch.core"        "core-common"             "2.1.0"  "jar"
fetch_artifact "$GOOGLE_MAVEN" "androidx.arch.core"        "core-runtime"            "2.1.0"  "aar"

# Maven Central transitive runtime dependencies
fetch_artifact "$MAVEN_CENTRAL" "com.google.guava"          "listenablefuture"        "1.0"    "jar"
fetch_artifact "$MAVEN_CENTRAL" "org.jetbrains.kotlin"      "kotlin-stdlib"           "1.7.10" "jar"
fetch_artifact "$MAVEN_CENTRAL" "org.jetbrains.kotlin"      "kotlin-stdlib-common"    "1.7.10" "jar"
fetch_artifact "$MAVEN_CENTRAL" "org.jetbrains.kotlinx"     "kotlinx-coroutines-core-jvm" "1.6.4" "jar"
fetch_artifact "$MAVEN_CENTRAL" "org.jetbrains.kotlinx"     "kotlinx-coroutines-android"  "1.6.4" "jar"
fetch_artifact "$MAVEN_CENTRAL" "org.jetbrains"             "annotations"             "13.0"   "jar"

echo "WEAR_LIBS_READY: $(ls -1 "$JARS_DIR"/*.jar | wc -l) jars in $JARS_DIR"
