#!/usr/bin/env bash
# Builds the JugglucoNG Watch Face Format package for Watch Face Push
# with aapt2 only (resource-only package, no code, no Gradle needed for
# the face itself).
#
# The face is NOT distributed as a standalone APK. On a Xiaomi Watch 5
# (Wear OS 6) a sideloaded standalone WFF package installs and can be
# selected, but then no other watch face can be selected until the
# package is uninstalled (verified on device, three times). The
# supported route is Watch Face Push: the Wear OS app bundles this
# package as assets/default_watchface.apk with a validation token in
# its manifest, and the system installs it alongside the app so it
# behaves like a Play watch face in the picker carousel.
#
# Environment:
#   APP_PACKAGE     Package name of the Wear OS app that will bundle
#                   the face (default tk.glucodata.ng). The face
#                   package becomes
#                   "$APP_PACKAGE.watchfacepush.glucose" and the preset
#                   complication providers are rewritten to that app
#                   package, so suffix builds (.debug/.dub/.dub2) get a
#                   face that matches their own providers.
#   OUTPUT_APK      Where to write the signed face APK
#                   (default watchface/build/default_watchface.apk).
#   VALIDATOR_JAR   validator-push-cli jar. When set, the built APK is
#                   validated and the validation token is written to
#                   TOKEN_OUTPUT (and echoed). A validation failure
#                   fails the build.
#   TOKEN_OUTPUT    File to write the validation token to.
#   TOKEN_XML_OUTPUT
#                   File to write the token to as the
#                   default_wf_token string resource (the Gradle
#                   build points this into the generated res dir).
#   KEYSTORE_FILE / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD
#                   Signing key for the face. The Gradle build passes
#                   the app's signing config so face updates install
#                   over the installed face. Without them a throwaway
#                   key is generated (manual test builds only; never
#                   distribute those).
set -euo pipefail

cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  echo "ANDROID_HOME is not set" >&2
  exit 1
fi

APP_PACKAGE="${APP_PACKAGE:-tk.glucodata.ng}"
FACE_PACKAGE="$APP_PACKAGE.watchfacepush.glucose"
OUTPUT_APK="${OUTPUT_APK:-$PWD/build/default_watchface.apk}"

BUILD_TOOLS="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -n 1)"
PLATFORM="$(ls -d "$SDK"/platforms/android-*/ | sort -V | tail -n 1)"
echo "build-tools: $BUILD_TOOLS"
echo "platform:    $PLATFORM"
echo "app package: $APP_PACKAGE"
echo "face package: $FACE_PACKAGE"

mkdir -p "$(dirname "$OUTPUT_APK")"
rm -f "$OUTPUT_APK"
if [ -n "${TOKEN_OUTPUT:-}" ]; then rm -f "$TOKEN_OUTPUT"; fi
if [ -n "${TOKEN_XML_OUTPUT:-}" ]; then rm -f "$TOKEN_XML_OUTPUT"; fi
# Per-invocation work dir: Gradle builds several wear variants in
# parallel, and they must not share compiled/unsigned/aligned files.
STAGE="$(mktemp -d)"
trap 'rm -rf "$STAGE"' EXIT
cp -r res "$STAGE/res"
# Preset providers name the release app package in the sources; point
# them at the app package this face is bundled with.
sed "s|primaryProvider=\"tk.glucodata.ng/|primaryProvider=\"$APP_PACKAGE/|g" \
  res/raw/watchface.xml > "$STAGE/res/raw/watchface.xml"
sed "s|package=\"tk.glucodata.ng.watchfacepush.glucose\"|package=\"$FACE_PACKAGE\"|" \
  AndroidManifest.xml > "$STAGE/AndroidManifest.xml"


"$BUILD_TOOLS/aapt2" compile --dir "$STAGE/res" -o "$STAGE/compiled.zip"

# Keep versionCode/versionName and the SDK levels in sync with
# AndroidManifest.xml; scripts/tests/test_watchface.py checks that.
"$BUILD_TOOLS/aapt2" link \
  -o "$STAGE/unsigned.apk" \
  -I "$PLATFORM/android.jar" \
  --manifest "$STAGE/AndroidManifest.xml" \
  --min-sdk-version 36 \
  --target-sdk-version 36 \
  --version-code 19 \
  --version-name 1.16 \
  "$STAGE/compiled.zip"

"$BUILD_TOOLS/zipalign" -f -p 4 "$STAGE/unsigned.apk" "$STAGE/aligned.apk"

if [ -n "${KEYSTORE_FILE:-}" ]; then
  "$BUILD_TOOLS/apksigner" sign \
    --ks "$KEYSTORE_FILE" \
    --ks-pass "pass:${KEYSTORE_PASSWORD:-}" \
    --ks-key-alias "${KEY_ALIAS:-}" \
    --key-pass "pass:${KEY_PASSWORD:-}" \
    --out "$STAGE/signed.apk" \
    "$STAGE/aligned.apk"
else
  rm -f "$STAGE/debug.keystore"
  keytool -genkeypair -v \
    -keystore "$STAGE/debug.keystore" \
    -storepass android -keypass android \
    -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=JugglucoNG Watch Face,O=JugglucoNG,C=SK" >/dev/null
  "$BUILD_TOOLS/apksigner" sign \
    --ks "$STAGE/debug.keystore" \
    --ks-pass pass:android \
    --key-pass pass:android \
    --out "$STAGE/signed.apk" \
    "$STAGE/aligned.apk"
fi

"$BUILD_TOOLS/apksigner" verify --verbose "$STAGE/signed.apk"

if [ -n "${VALIDATOR_JAR:-}" ]; then
  # Watch Face Push rejects a face without a token from the official
  # validator, and the token is bound to this exact APK and app
  # package, so it is generated here, at build time, never committed.
  set +e
  VALIDATOR_OUTPUT="$(java -jar "$VALIDATOR_JAR" \
    --apk_path="$STAGE/signed.apk" \
    --package_name="$APP_PACKAGE" 2>&1)"
  VALIDATOR_STATUS=$?
  set -e
  echo "$VALIDATOR_OUTPUT"
  if [ "$VALIDATOR_STATUS" -ne 0 ]; then
    # Surface the validator's own words as a CI annotation: the job
    # log is not always readable by whoever has to fix the face.
    ESCAPED="$(printf '%s' "$VALIDATOR_OUTPUT" | sed -e 's/%/%25/g' -e 's/\r/%0D/g' | awk '{printf "%s%%0A", $0}')"
    echo "::error title=Watch face validation failed::$ESCAPED"
    exit "$VALIDATOR_STATUS"
  fi
  # The CLI can return zero even when a check fails. Never infer a
  # validation token from arbitrary diagnostics.
  if ! TOKEN="$(printf '%s\n' "$VALIDATOR_OUTPUT" | bash validator-token.sh)"; then
    ESCAPED="$(printf '%s' "$VALIDATOR_OUTPUT" | sed -e 's/%/%25/g' -e 's/\r/%0D/g' | awk '{printf "%s%%0A", $0}')"
    echo "::error title=Watch face validation failed or produced no valid token::$ESCAPED"
    exit 1
  fi
  if [ -n "${TOKEN_OUTPUT:-}" ]; then
    mkdir -p "$(dirname "$TOKEN_OUTPUT")"
    printf '%s' "$TOKEN" > "$TOKEN_OUTPUT"
  fi
  if [ -n "${TOKEN_XML_OUTPUT:-}" ]; then
    mkdir -p "$(dirname "$TOKEN_XML_OUTPUT")"
    cat > "$TOKEN_XML_OUTPUT" <<EOF
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="default_wf_token" translatable="false">$TOKEN</string>
</resources>
EOF
  fi
  echo "validation token: $TOKEN"
fi

mv "$STAGE/signed.apk" "$OUTPUT_APK"
ls -lh "$OUTPUT_APK"
