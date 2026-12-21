#!/bin/bash
# Builds Numen.apk with the plain SDK tools (no Gradle). Output: build/Numen.apk (the car build: API 19).
#   ./build.sh                               car build, signed with the SDK debug key (the package's release key is the
#                                            owner's; see the package's README)
#   TARGET_SDK=30 DEBUGGABLE=1 ./build.sh    the emulator copy: build/Numen-emulator.apk, debuggable. Never ship it.
#                                            numen.ctl admits the app by its uid (packages.list), so no shared uid is needed.
#   KEYSTORE=... KEYSTORE_PASS=... KEYSTORE_ALIAS=... ./build.sh    sign with your own key
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$SDK/build-tools/$(ls "$SDK/build-tools" | sort -V | tail -1)"
PLATFORM="$SDK/platforms/android-34/android.jar"
KS="${KEYSTORE:-$HOME/.android/debug.keystore}"
KS_PASS="${KEYSTORE_PASS:-android}"
KS_ALIAS="${KEYSTORE_ALIAS:-androiddebugkey}"
TARGET="${TARGET_SDK:-19}"
NAME=Numen
OUT="$NAME.apk"
if [ -n "${DEBUGGABLE:-}" ]; then OUT="$NAME-emulator.apk"; fi

mkdir -p build
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
mkdir -p "$W/res" "$W/gen" "$W/classes"
MANIFEST=src/main/AndroidManifest.xml

"$BT/aapt2" compile --dir src/main/res -o $W/res/
"$BT/aapt2" link -o $W/unsigned.apk -I "$PLATFORM" \
  --manifest "$MANIFEST" $( [ -d src/main/assets ] && echo -A src/main/assets ) \
  --min-sdk-version 19 --target-sdk-version "$TARGET" ${DEBUGGABLE:+--debug-mode} \
  --java $W/gen $W/res/*.flat

javac -source 7 -target 7 -Xlint:-options -encoding UTF-8 \
  -bootclasspath "$PLATFORM" -classpath "$PLATFORM" \
  -d $W/classes $(find src/main/java $W/gen -name '*.java')

"$BT/d8" --min-api 19 --release --lib "$PLATFORM" --output "$W" $(find $W/classes -name '*.class')

(cd "$W" && zip -q -j unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 $W/unsigned.apk $W/aligned.apk
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KS_PASS" --ks-key-alias "$KS_ALIAS" \
  --v1-signing-enabled true --v2-signing-enabled true --v4-signing-enabled false \
  --out "build/$OUT" $W/aligned.apk
"$BT/apksigner" verify "build/$OUT"
ls -l "build/$OUT"
# the shipping build (API 19, no debug flag) is what NEMESIS.data's [app.1] packages: app/Numen.apk. The emulator copy never is.
if [ -z "${DEBUGGABLE:-}" ] && [ "$TARGET" = "19" ]; then
  cp "build/$OUT" Numen.apk
  echo "copied build/$OUT to app/Numen.apk"
fi
