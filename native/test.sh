#!/bin/bash
# Host only: compiles native/src and native/test on the desktop JVM and runs the tests, then writes docs/test-vectors.json.
set -euo pipefail
D=$(cd "$(dirname "$0")/.." && pwd)
ANDROID_JAR=${ANDROID_JAR:-$HOME/Library/Android/sdk/platforms/android-34/android.jar}
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
javac --release 7 -Xlint:-options -nowarn -cp "$ANDROID_JAR" -d "$W" "$D"/native/stubs/com/hkmc/*/*.java "$D"/native/src/numen/*.java "$D"/native/test/numen/*.java
java -cp "$W" numen.Tests
# the car's managers at a cold boot, against stand-ins that behave as the car's do before their services are up
F=$(mktemp -d)
trap 'rm -rf "$W" "$F"' EXIT
find "$D/native/test/fake" -name '*.java' > "$F/list"
javac --release 7 -Xlint:-options -nowarn -cp "$W" -d "$F" @"$F/list"
java -cp "$F:$W" numen.ManagersTests
java -cp "$W" numen.Vectors "$D/docs/test-vectors.json"
