#!/system/bin/sh
# Numen under HMG-API: the same daemon as the NEMESIS package's svc/numen.sh. hmgapid starts it once Android is up, starts
# it again when it exits, and gives it its own data folder (HMGAPI_DATA: the pairings and the log).
# Toolbox only: no sed, cut, head or tail.
D=$HMGAPI_MOD_DIR
CLASSPATH=$D/bin/numen.jar
export CLASSPATH
read -r NUMEN_VERSION < $D/bin/VERSION
export NUMEN_VERSION
# walk-away lock's signal tool: run from the data folder, where it can be made executable
NUMEN_RSSI=$HMGAPI_DATA/numen-rssi
cat $D/bin/numen-rssi > $NUMEN_RSSI
chmod 700 $NUMEN_RSSI
export NUMEN_RSSI
exec app_process /system/bin numen.Daemon run
