#!/bin/bash
# Run only the paired AVDs configured in the Mac lab SDK.
set -euo pipefail
cd "$(dirname "$0")"
export ANDROID_HOME="$HOME/Library/Android/ascrcpy-lab"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
out=$(mktemp -d "$HOME/Downloads/AScrcpy-live-XXXXXX")
echo "$out"
own_control= own_target= port= server= driver=
matches() { adb -s "emulator-$1" emu avd name 2>/dev/null | tr -d '\r' | head -1 | grep -qx "$2"; }
cleanup() {
  set +e
  if [[ -n "$driver" ]]; then kill "$driver"; fi
  if [[ -n "$server" ]]; then
    if matches 5554 AScrcpyLab; then adb -s emulator-5554 shell am force-stop ernest.ascrcpy; fi
    sleep 1
    kill -TERM "$server" 2>/dev/null
    wait "$server"
    grep '^{"event":"videoStats"' "$out/lab.log" > "$out/gateway.jsonl"
  fi
  if [[ -n "$port" ]] && matches 5556 LabTarget; then adb -s emulator-5556 forward --remove "tcp:$port"; fi
  if [[ -n "$own_target" ]] && matches 5556 LabTarget; then adb -s emulator-5556 emu kill; fi
  if [[ -n "$own_control" ]] && matches 5554 AScrcpyLab; then adb -s emulator-5554 emu kill; fi
}
trap cleanup EXIT
if ! matches 5554 AScrcpyLab; then
  if adb devices | grep -q '^emulator-5554'; then exit 1; fi
  "$ANDROID_HOME/start" >/dev/null 2>&1 &
  own_control=$!
fi
if adb devices | grep -q '^emulator-5556'; then echo 'Target port occupied' >&2; exit 1; fi
ANDROID_AVD_HOME="$ANDROID_HOME/avds" "$ANDROID_HOME/emulator/emulator" -avd LabTarget -port 5556 -no-window -no-snapshot -no-audio -gpu swiftshader_indirect -no-boot-anim -no-metrics >/dev/null 2>&1 &
own_target=$!
for n in 5554 5556; do
  for i in {1..90}; do
    if [[ "$(adb -s emulator-$n shell getprop sys.boot_completed 2>/dev/null)" == 1 ]]; then break; fi
    sleep 2
  done
done
matches 5554 AScrcpyLab && matches 5556 LabTarget || exit 1
port=$(adb -s emulator-5556 forward tcp:0 tcp:5555)
LAB_SCHEDULE="${LAB_SCHEDULE:-}" node local.cjs "${1:-lan}" "$port" > "$out/lab.log" 2>&1 &
server=$!
for i in {1..50}; do grep -q LAB_READY "$out/lab.log" && break; sleep .2; done
grep -q LAB_READY "$out/lab.log" && kill -0 "$server" || exit 1
mode="${LAB_MODE:-static}"
seconds="${LAB_SECONDS:-24}"
clicks="${LAB_CLICKS:-10}"
apk="${LAB_APK:-}"
case "$mode" in
  static) target_url="http://10.0.2.2:18765/target.html" ;;
  animated) target_url="http://10.0.2.2:18765/target.html?mode=animated" ;;
  *) echo "Invalid LAB_MODE: $mode (expected static or animated)" >&2; exit 1 ;;
esac
adb -s emulator-5556 shell am start -a android.intent.action.VIEW -d "$target_url"
driver_args=(--serial emulator-5554 --port 15555 --quality "${2:-data_saver}" --seconds "$seconds" --out "$out/client")
if [[ -n "$apk" ]]; then driver_args+=(--apk "$apk"); fi
python3 -B android/driver.py "${driver_args[@]}" &
driver=$!
for i in {1..150}; do
  [[ -e "$out/client/ready.json" ]] && break
  kill -0 "$driver" || exit 1
  sleep 1
done
test -e "$out/client/ready.json"
sleep 1
if [[ "$clicks" -gt 0 ]]; then
  python3 -B latency/measure.py --serial emulator-5554 --avd AScrcpyLab --count "$clicks" | tee "$out/clicks.jsonl"
fi
wait "$driver"
driver=
