#!/system/bin/sh
# Numen: the head unit's side of the iPhone link (docs/protocol.md). The daemon connects out to phones on the car's Wi-Fi
# and serves numen.ctl for the Numen screen. Started by NEMESIS (service.0, mode=restart): when it exits, it's started again.
# Toolbox only: no sed, cut, head or tail. The jar is bin/numen.jar in this package's folder.
D=${0%/*}/..
mkdir -p /data/nemesis/numen
chmod 700 /data/nemesis/numen
CLASSPATH=$D/bin/numen.jar
export CLASSPATH
# the package version for hello and the setup log, from NEMESIS.data (shell builtins only)
NUMEN_VERSION=
while IFS== read -r k v; do
  [ "$k" = package-version ] && NUMEN_VERSION=$v
done < $D/NEMESIS.data
export NUMEN_VERSION
# walk-away lock reads each phone's Wi-Fi signal with this (native/rssi)
chmod 755 $D/bin/numen-rssi
NUMEN_RSSI=$D/bin/numen-rssi
export NUMEN_RSSI
exec app_process /system/bin numen.Daemon run
