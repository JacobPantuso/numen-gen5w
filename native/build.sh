#!/bin/bash
# Host only: builds bin/numen.jar (classes.dex for Dalvik, API 19) from native/src. Needs a JDK, d8 and the SDK's android.jar.
# Java 7 language level: no lambdas, no try-with-resources.
set -euo pipefail
D=$(cd "$(dirname "$0")/.." && pwd)
ANDROID_JAR=${ANDROID_JAR:-$HOME/Library/Android/sdk/platforms/android-34/android.jar}
D8=${D8:-$HOME/Library/Android/sdk/build-tools/36.0.0/d8}
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
mkdir -p "$W/stubs"
javac --release 7 -Xlint:-options -nowarn -cp "$ANDROID_JAR" -d "$W/stubs" "$D"/native/stubs/com/hkmc/cluster/*.java
javac --release 7 -Xlint:-options -nowarn -cp "$ANDROID_JAR:$W/stubs" -d "$W" "$D"/native/src/numen/*.java
"$D8" --release --min-api 19 --lib "$ANDROID_JAR" --classpath "$W/stubs" --output "$W/numen.jar" "$W"/numen/*.class
cp "$W/numen.jar" "$D/bin/numen.jar"
echo "wrote $D/bin/numen.jar"
