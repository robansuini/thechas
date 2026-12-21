#!/usr/bin/env bash
# Runs inside the emulator job: loads fake storage, installs the app and takes the tour.
set -euo pipefail
cd "$(dirname "$0")"

adb wait-for-device
adb shell 'while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 2; done'

# Fake storage (keeps file dates). WhatsApp's Android 11+ folder, or the old one if not writable.
adb push --sync "$MOCK/." /sdcard/ >/dev/null || true
if ! adb shell ls "/sdcard/Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images" >/dev/null 2>&1; then
  adb push "$MOCK/Android/media/com.whatsapp/WhatsApp" /sdcard/ >/dev/null
fi
adb shell du -sh /sdcard/ || true

adb install -r "$APK"
adb shell appops set --uid app.chas.cleaner MANAGE_EXTERNAL_STORAGE allow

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
