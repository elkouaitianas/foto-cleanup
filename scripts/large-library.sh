#!/usr/bin/env bash
# Measure the real scan with 30,000 synthetic items: APP_APK TEST_APK NEW_OUTPUT_FOLDER.
# Works only on an emulator with an empty gallery. Procedure and results: docs/testing/T-106.md.
set -euo pipefail

app_apk="$1"
test_apk="$2"
output="$3"
app=it.rekeep.app
photos=29400
videos=600
added=300
removed=200
root="$(cd "$(dirname "$0")/.." && pwd)"
library="$output/library/ReKeepFixture"
extra="$output/extra/ReKeepFixture"
# Photos with a lower number are no longer on the device.
first_photo=0
disturbed=

fail() {
  echo "$1" >&2
  adb logcat -b all -d > "$output/failure-events.txt" 2>/dev/null || true
  grep -E 'WM-|AndroidRuntime|ReKeep' "$output/failure-events.txt" | tail -n 80 >&2 || true
  # Why the system itself or another process ended.
  grep -E 'F DEBUG|F libc|Fatal signal|Watchdog|lowmemorykiller|lmkd|Zygote.*(exit|signal)|SYSTEM PROCESS|am_(crash|kill|proc_died|wtf)' \
    "$output/failure-events.txt" | tail -n 80 >&2 || true
  adb exec-out screencap -p > "$output/failure.png" 2>/dev/null || true
  exit 1
}

property() { adb shell getprop "$1" | tr -d '\r'; }

# Print the number of rows. A failed query or unexpected output is an error, never zero.
media_count() {
  local rows
  rows=$(adb shell content query --uri "content://media/external/$1/media" --projection _id | tr -d '\r') || return 1
  if [[ "$rows" == "No result found." ]]; then
    echo 0
  elif [[ -n "$rows" ]] && ! grep -Evq '^Row: [0-9]+ _id=[0-9]+$' <<< "$rows"; then
    wc -l <<< "$rows"
  else
    echo "Unexpected MediaStore response for $1: ${rows:0:200}" >&2
    return 1
  fi
}

# The local files are the reference: photos, videos, photo bytes, video bytes.
reference() {
  python3 - "$first_photo" "$library" "$extra" <<'PY'
import pathlib
import sys

files = [f for folder in sys.argv[2:] for f in pathlib.Path(folder).glob("synthetic-*")]
photos = [f.stat().st_size for f in files if f.suffix == ".png" and int(f.stem[-5:]) >= int(sys.argv[1])]
videos = [f.stat().st_size for f in files if f.suffix == ".mp4"]
print(len(photos), len(videos), sum(photos), sum(videos), sep=",")
PY
}

await_media() {
  local expected actual
  expected=$(reference | cut -d, -f1,2)
  for attempt in {1..120}; do
    actual="$(media_count images),$(media_count video)"
    if [[ "$actual" == "$expected" ]]; then
      echo "MediaStore reports $actual photos and videos"
      return
    fi
    sleep 5
  done
  fail "MediaStore reports $actual instead of $expected"
}

instrument() {
  local class="$1"
  shift
  adb shell am instrument -w -e class "it.rekeep.app.$class" "$@" \
    "$app.test/androidx.test.runner.AndroidJUnitRunner" | tr -d '\r'
}

# An assumption failure also prints OK. Every method called here must really run.
passed() {
  grep -Fxq 'OK (1 test)' <<< "$1" && ! grep -Eq 'AssumptionViolated|INSTRUMENTATION_STATUS_CODE: -[34]' <<< "$1"
}

grant() {
  if (( api < 33 )); then
    adb shell pm grant "$app" android.permission.READ_EXTERNAL_STORAGE
  else
    adb shell pm grant "$app" android.permission.READ_MEDIA_IMAGES
    adb shell pm grant "$app" android.permission.READ_MEDIA_VIDEO
  fi
}

fresh_app() {
  adb shell pm clear "$app" | grep -Fq Success || fail "The app data was not cleared"
  grant
}

# Restart adbd as "root" (user 0) or "unroot" (user 2000). The connection can close while it restarts.
switch_user() {
  local attempt
  for attempt in {1..10}; do
    adb "$1" || true
    adb wait-for-device
    if [[ "$(adb shell id -u | tr -d '\r')" == "$2" ]]; then return; fi
    sleep 2
  done
  fail "adb $1 did not take effect"
}

# Copy a folder into Pictures as one archive. Copying each file through shared storage took 49 minutes on API 37.
# The emulator image must allow root, which only this step uses.
copy() {
  tar -C "$(dirname "$1")" -cf "$output/$2.tar" ReKeepFixture
  adb push "$output/$2.tar" "/data/local/tmp/$2.tar" | tail -n 1
  switch_user root 0
  adb shell "cd /data/media/0/Pictures && tar -xf /data/local/tmp/$2.tar &&
    chown -R media_rw:media_rw ReKeepFixture && chmod -R u+rwX,g+rwX,o-rwx ReKeepFixture &&
    restorecon -R ReKeepFixture"
  switch_user unroot 2000
}

# Register copied files. Android 8 has no shell command that scans a folder.
register() {
  local result
  if (( api == 26 )); then
    result=$(instrument dashboard.ScanFlowDeviceTest#registersPushedFixtures -e fixtureNames "$1") || true
    passed "$result" || fail "$result"
  else
    adb shell content call --uri content://media --method scan_volume --arg external_primary
  fi
  await_media
}

run() {
  local scenario="$1" method="$2" result
  shift 2
  # adb joins its arguments again for the device shell, so names must not contain spaces.
  result=$(instrument "work.LargeLibraryDeviceTest#$method" \
    -e scenario "$scenario" -e expectedLibrary "$(reference)" "$@") || true
  sed -n 's/^REKEEP //p' <<< "$result" | tee -a "$output/results.jsonl"
  passed "$result" || fail "$scenario: $result"
  # Photos or videos changed during the scan. Repeated first scans still give the totals and times.
  if [[ "$scenario" != initial-* && "$scenario" != recovery ]] && ! grep -Eq '"changedMedia":0[,}]' <<< "$result"; then
    disturbed+=" $scenario"
  fi
}

[[ ! -e "$output" ]] || { echo "Use a new output folder" >&2; exit 1; }
[[ "$(property ro.kernel.qemu)$(property ro.boot.qemu)" == *1* ]] || { echo "This is not an emulator" >&2; exit 1; }
# Just after the start, the storage is not mounted yet and every query fails.
found=
for attempt in {1..60}; do
  if found_photos=$(media_count images 2>/dev/null) && found_videos=$(media_count video 2>/dev/null); then
    found="$found_photos,$found_videos"
    break
  fi
  sleep 2
done
[[ -n "$found" ]] || { echo "MediaStore does not answer" >&2; exit 1; }
[[ "$found" == 0,0 ]] || { echo "The gallery is not empty" >&2; exit 1; }
mkdir -p "$output"
api=$(property ro.build.version.sdk)

adb logcat -G 16M
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP
if (( api == 26 )); then
  adb shell input keyevent KEYCODE_MENU
else
  adb shell wm dismiss-keyguard
fi
adb install -r "$app_apk"
adb install -r "$test_apk"

echo "Creating $photos photos and $videos videos"
python3 "$root/scripts/synthetic_media.py" "$library" 0 "$photos" 0 "$videos"
SECONDS=0
copy "$library" library
grant
register "png:0:$photos,mp4:0:$videos"
echo "Library ready after $SECONDS s"

for round in 1 2 3; do
  fresh_app
  run "initial-$round" scansTheLibrary -e expectedProcessed $((photos + videos))
done

# Without MediaStore generations (before Android 11) every scan reads the whole library.
if (( api >= 30 )); then expected=0; else expected=$((photos + videos)); fi
run unchanged scansTheLibrary -e expectedProcessed "$expected"

python3 "$root/scripts/synthetic_media.py" "$extra" "$photos" "$added" 0 0
copy "$extra" extra
register "png:$photos:$added"
if (( api >= 30 )); then expected=$added; else expected=$((photos + added + videos)); fi
run "added-$added" scansTheLibrary -e expectedProcessed "$expected"

# Only the files created above match these names.
adb shell content delete --uri content://media/external/images/media \
  --where "\"_display_name LIKE 'synthetic-%.png' AND _display_name < 'synthetic-$(printf %05d "$removed")'\""
first_photo=$removed
await_media
# A removal leaves no trace in the changes, so all photos are read again. Videos are unchanged.
left=$((photos + added - removed))
if (( api >= 30 )); then expected=$left; else expected=$((left + videos)); fi
run "removed-$removed" scansTheLibrary -e expectedProcessed "$expected"

fresh_app
run resume resumesWithoutReadingAgain

# Files that are neither photos nor videos change all the time and must not slow the scan down.
if (( api >= 30 )); then
  fresh_app
  run other-files scansTheLibrary -e unrelatedChanges true -e expectedProcessed $((left + videos))
fi

fresh_app
result=$(instrument dashboard.ScanFlowDeviceTest#survivesRapidPauses \
  -e expectedPhotos "$left" -e expectedVideos "$videos") || true
passed "$result" || fail "rapid pauses: $result"
echo "Rapid pauses passed"

fresh_app
result=$(instrument work.LargeLibraryDeviceTest#diesDuringTheScan -e expectedLibrary "$(reference)") || true
grep -Fq 'Process crashed' <<< "$result" || fail "The process did not die: $result"
run recovery recoversAfterTheProcessDied

# The dashboard shows the recovered result in one more new process.
adb shell am start -W -n "$app/.MainActivity" > /dev/null
shown=no
for attempt in {1..20}; do
  adb shell uiautomator dump /data/local/tmp/rekeep-ui.xml > /dev/null 2>&1 || true
  screen=$(adb shell cat /data/local/tmp/rekeep-ui.xml || true)
  if grep -Fq 'Scansione completata' <<< "$screen" &&
    grep -Eq "text=\"${left:0:2}[^0-9]?${left:2} foto\"" <<< "$screen"; then
    shown=yes
    break
  fi
  sleep 1
done
[[ "$shown" == yes ]] || fail "The dashboard does not show the recovered totals"
adb exec-out screencap -p > "$output/dashboard.png"

# The same log must contain the starts of the app, so that a missing line really means no ANR.
adb logcat -b events -d > "$output/events.txt"
starts=$(grep -Ec "am_proc_start.*$app" "$output/events.txt" || true)
(( starts > 0 )) || fail "The event log does not cover the test"
if grep -E "am_anr.*$app" "$output/events.txt"; then fail "The app stopped responding"; fi
echo "No ANR across $starts process starts"

python3 - "$output" "$(property ro.build.fingerprint)" "$(adb shell cat /proc/cpuinfo | grep -c '^processor')" \
  "$(adb shell cat /proc/meminfo | awk '/MemTotal/ {print int($2 / 1024)}')" "$starts" <<'PY'
import json
import pathlib
import sys

folder, build, processors, memory, starts = sys.argv[1:]
rows = [json.loads(line) for line in (pathlib.Path(folder) / "results.jsonl").read_text().splitlines()]
columns = {
    "scenario": "Prova", "durationMs": "Durata ms", "waitedMs": "Attesa iniziale ms", "attempts": "Tentativi", "mediaStoreChanges": "Modifiche MediaStore", "changedMedia": "Media modificati", "processed": "Elementi letti", "savedBefore": "Già salvati",
    "peakPssKb": "PSS max kB", "peakJavaHeapKb": "Heap Java max kB", "mainThreadP95Ms": "Thread UI p95 ms",
    "mainThreadMaxMs": "Thread UI max ms", "frames": "Frame", "frameP95Ms": "Frame p95 ms", "frameMaxMs": "Frame max ms",
}
lines = [f"### API {rows[0]['api']}", "", f"{build}, {processors} CPU, {memory} MB. Nessun ANR in {starts} avvii.", ""]
lines += ["| " + " | ".join(columns.values()) + " |", "|" + "---|" * len(columns)]
lines += ["| " + " | ".join(str(row.get(key, "")) for key in columns) + " |" for row in rows]
text = "\n".join(lines) + "\n"
(pathlib.Path(folder) / "results.md").write_text(text)
print(text)
PY

if [[ -n "$disturbed" ]]; then
  adb logcat -d | grep -E 'MediaProvider|MediaService|ModernMediaScanner|IdleService' | tail -n 100 > "$output/media-events.txt" || true
  tail -n 40 "$output/media-events.txt"
  echo "Not valid, repeat the procedure. Photos or videos changed during:$disturbed" >&2
  exit 1
fi
