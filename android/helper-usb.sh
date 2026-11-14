#!/bin/sh
# Starts OpenGarden's helper on a phone through this computer's adb, instead of the app's own
# setup over Wireless debugging. For developers, for testing: it needs a debug build (run-as) and
# a phone that adb can see.
#
#   android/helper-usb.sh [application id] [adb serial]      (default: dev.opengarden.dev)
#
# It does what the app's launch script does (WirelessHelper.launchScript; keep the two alike):
# writes /data/local/tmp/opengarden/config.json with the app's token, package and provider
# authority, stops any earlier helper, writes the same wrapper loop (run.sh) and starts it. The
# token is read on the phone and never leaves it. Then it marks the app as set up, so the app
# connects to the helper, and restarts the app if that mark is new.
#
# The helper started this way stops at the next restart of the phone, and the app can only start
# it again by itself once it has been paired on the phone. To undo the mark:
#   adb shell run-as <application id> rm no_backup/helper/set-up
set -eu

PKG="${1:-dev.opengarden.dev}"
SERIAL="${2:-}"

case "$PKG" in
    ""|*[!A-Za-z0-9._]*) echo "not an application id: $PKG" >&2; exit 2 ;;
esac

adb_() {
    if [ -n "$SERIAL" ]; then adb -s "$SERIAL" "$@"; else adb "$@"; fi
}

if ! adb_ shell pm path "$PKG" >/dev/null 2>&1; then
    echo "$PKG is not installed on the phone (or adb can't see a phone)." >&2
    exit 1
fi

# Runs on the phone, as the shell user. Quoted here, so everything in it is for the phone's shell.
launch_script() {
    cat <<'DEVICE'
umask 077
D=/data/local/tmp/opengarden
TOKEN=$(run-as "$PKG" cat no_backup/helper/token 2>/dev/null)
case "$TOKEN" in
    *[!A-Za-z0-9+/=]*) echo NO_TOKEN; exit 1 ;;
esac
[ ${#TOKEN} -eq 44 ] || { echo NO_TOKEN; exit 1; }
mkdir -p $D && chmod 700 $D
cat > $D/config.json <<OGCFG
{"token":"$TOKEN","package":"$PKG","authority":"$PKG.clips"}
OGCFG
chmod 600 $D/config.json
TOKEN=
# Stop every earlier wrapper and helper, found by exact command line.
pkill -f '^sh /data/local/tmp/opengarden/run\.sh$' 2>/dev/null
pkill -f '^opengardend' 2>/dev/null; kill $(cat $D/pid 2>/dev/null) 2>/dev/null
rm -f $D/pid; sleep 0.4
cat > $D/run.sh <<OGRUN
D=/data/local/tmp/opengarden
exec </dev/null >/dev/null 2>&1
echo \$\$ > \$D/wrapper.pid
while true; do
  APK=\$(pm path $PKG 2>/dev/null | head -1 | cut -d: -f2)
  [ -z "\$APK" ] && exit 0
  CLASSPATH=\$APK app_process / --nice-name=opengardend dev.opengarden.helper.daemon.Main \$D
  [ \$? -eq 0 ] && exit 0
  sleep 3
done
OGRUN
chmod 700 $D/run.sh; setsid sh $D/run.sh </dev/null >/dev/null 2>&1 &
# Stay until the helper has written its pid and is running: only then has it detached.
for i in $(seq 1 40); do
    P=$(cat $D/pid 2>/dev/null)
    [ -n "$P" ] && kill -0 "$P" 2>/dev/null && { echo STARTED; exit 0; }
    sleep 0.25
done
echo TIMEOUT
DEVICE
}

LAUNCH=$(launch_script)
RESULT=$(adb_ shell "PKG=$PKG
$LAUNCH" | tr -d '\r' | tail -1) || true

case "$RESULT" in
    STARTED) echo "The helper is running (opengardend)." ;;
    NO_TOKEN)
        echo "The app has not made its token yet, or $PKG is not a debug build." >&2
        echo "Open OpenGarden once on the phone, then run this again." >&2
        exit 1 ;;
    *)
        echo "The helper did not start ($RESULT). Its log: adb shell cat /data/local/tmp/opengarden/daemon.log" >&2
        exit 1 ;;
esac

# The app only connects to its helper once it counts as set up.
if adb_ shell run-as "$PKG" test -f no_backup/helper/set-up; then
    echo "The app already counts as set up; it connects within two seconds if it is running."
else
    adb_ shell run-as "$PKG" touch no_backup/helper/set-up
    echo "Marked the app as set up; restarting it so it connects."
    adb_ shell am force-stop "$PKG"
    adb_ shell am start -n "$PKG/me.kavishdevar.librepods.presentation.activities.MainActivity" >/dev/null
    # The helper sees the app file is still there and keeps running; only the app restarted.
fi

echo "Read the phone's clipboard (types, sizes and hashes only):"
echo "  adb shell 'CLASSPATH=\$(pm path $PKG | head -1 | cut -d: -f2) app_process / dev.opengarden.helper.daemon.Tool get'"
