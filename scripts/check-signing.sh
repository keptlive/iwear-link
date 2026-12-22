#!/usr/bin/env bash
# The build scripts must refuse to run without a signing key, and must sign with the key they are given.
set -uo pipefail
cd "$(dirname "$0")/.."
unset KEYSTORE KEY_PASS KEY_ALIAS UNSIGNED

fail() { echo "FAILED: $1" >&2; exit 1; }
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

for s in build-apk.sh build-aab.sh; do
    "./$s" >/dev/null 2>&1 && fail "$s ran without KEYSTORE and KEY_PASS"
    KEYSTORE="$TMP/none.keystore" "./$s" >/dev/null 2>&1 && fail "$s ran without KEY_PASS"
    KEYSTORE="$TMP/none.keystore" KEY_PASS=x "./$s" >/dev/null 2>&1 && fail "$s ran with a missing keystore"
    [ -e "$TMP/none.keystore" ] && fail "$s created a keystore"
done

export KEY_PASS KEYSTORE="$TMP/throwaway.keystore" KEY_ALIAS=throwaway STAGE_DIR="$TMP/no/stage"
KEY_PASS=$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')
keytool -genkeypair -keystore "$KEYSTORE" -storepass:env KEY_PASS -keypass:env KEY_PASS \
    -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 2 -dname "CN=throwaway" >/dev/null 2>&1 \
    || fail "keytool"
for s in build-apk.sh build-aab.sh; do
    "./$s" >"$TMP/log" 2>&1 || { tail -20 "$TMP/log" >&2; fail "$s with a key"; }
done
rm -rf build/*.apk build/*.aab
echo "SIGNING_CHECK_PASSED"
