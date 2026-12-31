#!/bin/bash
# Host only: the HMG-API mod, hmgapi/dist/numen-link-<version>.zip, from bin/ and app/Numen.apk as built
# (native/build.sh, native/rssi/build.sh, app/build.sh first).
#   HMGAPI_SRC=<HMG-API checkout> HMGAPI_KEY=<author key> hmgapi/build.sh
# Every version must be signed with the same key: HMG-API refuses an update signed with another.
set -euo pipefail
H=$(cd "$(dirname "$0")" && pwd); D=$(cd "$H/.." && pwd)
SRC=$(cd "${HMGAPI_SRC:?set HMGAPI_SRC to an HMG-API checkout, 2.0.0-beta.1 or later}" && pwd)
KEY=${HMGAPI_KEY:?set HMGAPI_KEY to the mod author key}
[ -f "$KEY" ] || { echo "no key at $KEY"; exit 1; }
KEY=$(cd "$(dirname "$KEY")" && pwd)/$(basename "$KEY")
V=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["version"])' "$H/mod.json")
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
M=$W/numen-link
mkdir -p "$M/apps" "$M/bin" "$M/svc" "$H/dist"
cp "$H/mod.json" "$D/icon.png" "$D/LICENSE" "$M/"
cp "$H/svc/numen.sh" "$M/svc/"
cp "$D/app/Numen.apk" "$M/apps/"
cp "$D/bin/numen.jar" "$D/bin/numen-rssi" "$M/bin/"
echo "$V" > "$M/bin/VERSION"
(cd "$SRC" && sh tools/check-scripts.sh "$M" && OUT=$W/out sh tools/mkmodpkg.sh "$M" "$KEY")
cp "$W/out/packages/numen-link-$V.zip" "$H/dist/"
(cd "$H/dist" && shasum -a 256 "numen-link-$V.zip" | tee SHA256SUMS)
