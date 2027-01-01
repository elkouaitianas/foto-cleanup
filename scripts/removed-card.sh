#!/usr/bin/env bash
# Review copies on a card that is removed and put back, on Android 9: APP_APK TEST_APK.
# Up to Android 9 every card belongs to one volume, so the app cannot name the missing one.
# Works only on an emulator with an empty gallery and an SD card.
set -euo pipefail

app=it.rekeep.app
root="$(cd "$(dirname "$0")/.." && pwd)"
work="$(mktemp -d)"
[[ $(adb shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
[[ $(adb shell getprop ro.build.version.sdk | tr -d '\r') == 28 ]]
adb root
adb wait-for-device

volume=
for attempt in {1..60}; do
  volume=$(adb shell sm list-volumes public | tr -d '\r' | grep ' mounted ' || true)
  if [[ -n "$volume" ]]; then break; fi
  sleep 1
done
echo "Card: $volume"
read -r volume_id _ card <<< "$volume"
[[ -n "$card" ]]

# Three copies of one photo, one of them on the card, and two of another, one of them on the card.
python3 "$root/scripts/synthetic_media.py" "$work" 0 2 0 0
adb shell mkdir -p /sdcard/Pictures/ReKeepFixture "/mnt/media_rw/$card/Pictures"
adb push "$work/synthetic-00000.png" /sdcard/Pictures/ReKeepFixture/a1.png
adb push "$work/synthetic-00000.png" /sdcard/Pictures/ReKeepFixture/a2.png
adb push "$work/synthetic-00001.png" /sdcard/Pictures/ReKeepFixture/b1.png
# A card has no file owners, and adb push would try to set one.
adb shell "cat /sdcard/Pictures/ReKeepFixture/a1.png > /mnt/media_rw/$card/Pictures/a3.png"
adb shell "cat /sdcard/Pictures/ReKeepFixture/b1.png > /mnt/media_rw/$card/Pictures/b2.png"

adb install -r "$1"
adb install -r -t "$2"
adb shell pm grant "$app" android.permission.READ_EXTERNAL_STORAGE
paths=/sdcard/Pictures/ReKeepFixture/a1.png,/sdcard/Pictures/ReKeepFixture/a2.png,/sdcard/Pictures/ReKeepFixture/b1.png
paths="$paths,/storage/$card/Pictures/a3.png,/storage/$card/Pictures/b2.png"
result=$(adb shell am instrument -w -e class "$app.dashboard.ScanFlowDeviceTest#explainsARemovedCard" \
  -e cardVolume "$volume_id" -e cardFixtures "$paths" "$app.test/androidx.test.runner.AndroidJUnitRunner")
printf '%s\n' "$result"
# An assumption failure also prints OK.
if ! tr -d '\r' <<< "$result" | grep -Fx 'OK (1 test)' ||
  grep -Eq 'AssumptionViolated|INSTRUMENTATION_STATUS_CODE: -[34]' <<< "$result"; then
  adb shell sm list-volumes all >&2 || true
  adb logcat -d | grep -E 'WM-WorkerWrapper|AndroidRuntime|MediaProvider|MediaScanner' | tail -n 60 >&2 || true
  exit 1
fi

# This job is the only one with Android 9.
result=$(adb shell am instrument -w -e class "$app.categories.DuplicateFinderTest" "$app.test/androidx.test.runner.AndroidJUnitRunner")
printf '%s\n' "$result"
tr -d '\r' <<< "$result" | grep -Eq '^OK \([0-9]+ tests\)$'
