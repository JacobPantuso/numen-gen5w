#!/bin/bash
# Builds bin/numen-rssi (static ARMv7, runs on the KitKat unit) with the Android NDK.
set -e
D=$(cd "$(dirname "$0")/../.." && pwd)
NDK=${NDK:-$(ls -d "$HOME"/Library/Android/sdk/ndk/* | sort -V | tail -1)}
CC=$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/armv7a-linux-androideabi21-clang | head -1)
"$CC" -O2 -static -s -fno-emulated-tls -o "$D/bin/numen-rssi" "$D/native/rssi/rssi.c"
echo "wrote $D/bin/numen-rssi"
