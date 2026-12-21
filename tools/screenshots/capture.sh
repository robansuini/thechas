#!/usr/bin/env bash
# Runs inside the emulator job: loads fake storage, installs the app and takes the tour.
set -euo pipefail
cd "$(dirname "$0")"

adb wait-for-device
adb shell 'while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 2; done'

# Fake storage, written straight to the storage folder as root (adb's normal route through
# MediaStore refuses some file types in some folders), keeping file dates.
adb root >/dev/null; sleep 3; adb wait-for-device
adb push --sync "$MOCK/." /data/media/0/ >/dev/null
adb shell 'chown -R media_rw:media_rw /data/media/0 && restorecon -R /data/media/0'
adb shell du -sh /sdcard/ || true
# Apps and system data a real phone would have (space only, outside shared storage)
adb shell fallocate -l 40G /data/local/tmp/filler || true
adb shell df -h /data || true

adb install -r "$APK"
adb shell appops set --uid app.chas.cleaner MANAGE_EXTERNAL_STORAGE allow

# Density first: changing it restarts the status bar, which would drop demo mode
if [ -n "${DENSITY:-}" ]; then adb shell wm density "$DENSITY"; sleep 6; fi
adb shell wm size; adb shell wm density

# Clean status bar
adb shell settings put global sysui_demo_allowed 1
for c in "enter" "clock -e hhmm 0941" "battery -e level 100 -e plugged false" \
         "network -e wifi show -e level 4 -e mobile show -e datatype none -e level 4" \
         "notifications -e visible false"; do
  set -- $c
  cmd=$1; shift
  adb shell am broadcast -a com.android.systemui.demo -e command "$cmd" "$@" >/dev/null
done

adb shell am start -W -n app.chas.cleaner/.MainActivity
SHOTS="$OUT" python3 ui.py || { adb exec-out screencap -p > "$OUT/failed.png"; adb shell uiautomator dump /sdcard/ui.xml; adb pull /sdcard/ui.xml "$OUT/failed.xml"; exit 1; }
