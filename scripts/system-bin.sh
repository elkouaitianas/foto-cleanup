#!/usr/bin/env bash
# Move synthetic files to the bin of Android and back, answering the real system dialogs: APP_APK TEST_APK.
# Android 10 has no bin: there the test checks that nothing can be moved.
# Works only on an emulator with an empty gallery.
set -euo pipefail

app=it.rekeep.app
root="$(cd "$(dirname "$0")/.." && pwd)"
work="$(mktemp -d)"
[[ $(adb shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
api=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
# On a slow emulator another app can stop answering, and its dialog would cover ReKeep.
adb shell settings put global hide_error_dialogs 1

# Three copies of a photo, two of a video, a photo alone, and three photos that look the same without their location.
python3 "$root/scripts/synthetic_media.py" "$work" 0 2 0 1
python3 "$root/scripts/located_photos.py" "$work"
folder=/sdcard/Pictures/ReKeepFixture
# The shared storage can refuse new files for a while after the emulator says that it has started.
ready=
for attempt in {1..60}; do
  if adb shell "mkdir -p $folder && echo ready > $folder/probe.txt && rm $folder/probe.txt"; then
    ready=1
    break
  fi
  sleep 1
done
[[ -n "$ready" ]]
for copy in 1 2 3; do adb push "$work/synthetic-00000.png" "$folder/photo-$copy.png"; done
for copy in 1 2; do adb push "$work/synthetic-00000.mp4" "$folder/video-$copy.mp4"; done
adb push "$work/synthetic-00001.png" "$folder/alone.png"
for name in a1 a2 b1; do adb push "$work/$name.jpg" "$folder/located-$name.jpg"; done
adb shell sync

adb install -r "$1"
adb install -r -t "$2"
if ((api >= 33)); then
  adb shell pm grant "$app" android.permission.READ_MEDIA_IMAGES
  adb shell pm grant "$app" android.permission.READ_MEDIA_VIDEO
else
  adb shell pm grant "$app" android.permission.READ_EXTERNAL_STORAGE
fi

failed() {
  adb logcat -d | grep -E 'AndroidRuntime|MediaProvider|PermissionActivity|TestRunner|WM-WorkerWrapper' | tail -n 80 >&2 || true
  exit 1
}

run() {
  local result
  result=$(adb shell am instrument -w -r -e systemBin true -e class "$app.trash.TrashDeviceTest#$1" \
    "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r')
  printf '%s\n' "$result" | grep -v '^INSTRUMENTATION_STATUS: \(class\|current\|id\|numtests\)='
  # An assumption failure also prints OK.
  if [[ "${2:-}" == killed ]]; then
    grep -q 'Process crashed' <<< "$result" || failed
  elif ! grep -Fx 'OK (1 test)' <<< "$result" || grep -Eq 'INSTRUMENTATION_STATUS_CODE: -[34]' <<< "$result"; then
    failed
  fi
}

run registersTheFixtures
run hiddenLocationsKeepEveryCopy
run asksForTheLocation
run comparesTheLocation
if ((api <= 30)); then
  # Opening a file sometimes never ended on Android 10. The complete suite runs on other versions.
  result=$(adb shell am instrument -w -r -e class "$app.categories.DuplicateFinderTest" \
    "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r')
  printf '%s\n' "$result" | grep -v '^INSTRUMENTATION_STATUS: \(class\|current\|id\|numtests\)='
  grep -Eq '^OK \([0-9]+ tests\)$' <<< "$result" || failed
fi
if ((api < 30)); then
  run offersNothingWithoutASystemBin
  # Android 10 has its own way to hide a video that is not finished. One test is only for Android 8 and 9.
  result=$(adb shell am instrument -w -r -e class "$app.video.VideoExportDeviceTest" \
    "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r')
  printf '%s\n' "$result" | grep -v '^INSTRUMENTATION_STATUS: \(class\|current\|id\|numtests\)='
  grep -Eq '^OK \([0-9]+ tests\)$' <<< "$result" || failed
  [[ $(grep -Ec 'INSTRUMENTATION_STATUS_CODE: -[34]' <<< "$result") == 1 ]] || failed
  exit
fi
run refusingMovesNothing
run movesVerifiedFilesAndRestoresThem
run endsWhileAndroidMovesTheFile killed
run findsWhatMovedInANewProcess
run anotherCopyTakesTheLostPlace
