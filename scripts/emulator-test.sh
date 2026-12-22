#!/usr/bin/env bash
set -uxo pipefail
mkdir -p test-output
APK=$(ls app/build/outputs/apk/debug/*.apk | head -1)
adb wait-for-device
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb install -r "$APK" || exit 1

shot() { adb exec-out screencap -p > "test-output/$1.png" || true; }
dump() { adb shell uiautomator dump /sdcard/window_dump.xml >/dev/null 2>&1; adb pull /sdcard/window_dump.xml "test-output/$1.xml" >/dev/null 2>&1 || true; }

# tap first node whose text/content-desc contains $1 (case-insensitive); return 1 if absent
tap_text() {
  dump tap-tmp
  python3 - "$1" <<'PY'
import re,sys,subprocess
want=sys.argv[1].lower()
try: xml=open('test-output/tap-tmp.xml',encoding='utf-8',errors='ignore').read()
except: sys.exit(1)
nodes=[]
for m in re.finditer(r'<node[^>]*>',xml):
    n=m.group(0)
    t=re.search(r'text="([^"]*)"',n); d=re.search(r'content-desc="([^"]*)"',n)
    label=((t.group(1) if t else '')+' '+(d.group(1) if d else '')).strip().lower()
    score=0
    if label==want: score=3
    elif want in label and 'clickable="true"' in n: score=2
    elif want in label: score=1
    if score: nodes.append((-score,n,label))
for _,n,label in sorted(nodes):
    if True:
        b=re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"',n)
        if b:
            x=(int(b.group(1))+int(b.group(3)))//2; y=(int(b.group(2))+int(b.group(4)))//2
            print(f"tap {want!r} at {x},{y} label={label!r}")
            subprocess.run(['adb','shell','input','tap',str(x),str(y)])
            sys.exit(0)
print(f"not found: {want!r}")
sys.exit(1)
PY
}
tap_any() { for t in "$@"; do if tap_text "$t"; then return 0; fi; done; return 1; }

# 2) preset prefs (before enabling a11y; force-stop would unbind it): agree + edge engine + log text
adb shell am start -n app.qingyi/.MainActivity; sleep 4
adb shell am force-stop app.qingyi; sleep 1
adb shell "run-as app.qingyi mkdir -p shared_prefs"
cat > /tmp/s.xml <<'EOF'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map><string name="engine">edge</string><boolean name="agree" value="true" /><boolean name="logText" value="true" /><boolean name="testEntire" value="true" /><int name="scale" value="100" /><int name="autoRecord" value="30" /></map>
EOF
adb push /tmp/s.xml /sdcard/s.xml >/dev/null
adb shell "run-as app.qingyi cp /sdcard/s.xml shared_prefs/s.xml" || adb shell "cat /sdcard/s.xml | run-as app.qingyi sh -c 'cat > shared_prefs/s.xml'"
adb shell settings put secure accessibility_enabled 1
adb shell settings put secure enabled_accessibility_services app.qingyi/app.qingyi.OverlayService
sleep 3
adb shell settings get secure enabled_accessibility_services > test-output/a11y-setting.txt || true
adb shell dumpsys accessibility > test-output/accessibility.txt || true

# 3) open main, tap start test (scroll until visible)
adb shell am start -n app.qingyi/.MainActivity; sleep 4
shot 01-launch; dump 01-launch
for i in 1 2 3 4 5 6; do
  adb shell input tap 540 2097; sleep 3
  dump 01b-after-tap
  if grep -qi "Start now" test-output/01b-after-tap.xml; then break; fi
  adb shell settings put secure accessibility_enabled 1
  adb shell settings put secure enabled_accessibility_services app.qingyi/app.qingyi.OverlayService
  sleep 3
done
shot 01b-after-tap
sleep 3; shot 02-projection-dialog; dump 02-projection-dialog

# 4) MediaProjection dialog: choose single app, pick qingyi, start
# spinner may say Entire screen / A single app
if tap_any "Entire screen" "整个屏幕"; then
  sleep 2; shot 03-spinner; dump 03-spinner
  tap_any "A single app" "Single app" "单个应用" || true
  sleep 2
fi
shot 04-app-picker; dump 04-app-picker
tap_any "轻译验证版" "English Test Page" "qingyi" || true
sleep 2; shot 05-after-pick; dump 05-after-pick
tap_any "Start now" "Start recording" "Start" "开始" || true
sleep 3; shot 06-after-start; dump 06-after-start
# some builds need a second confirm
tap_any "Start now" "Start recording" || true
sleep 2

# 5) open English test page (same app, so single-app capture sees it; overlay not captured)
tap_any "Wait" "Close app" || true
adb shell am start -n app.qingyi/.TestPageActivity
sleep 8
shot 07-english-page; dump 07-english-page

# 6) app built-in recorder auto-starts when >=3 translated labels (autoRecord=30s); screenrecord is secondary
sleep 4; shot 07b-recording
adb shell screenrecord --time-limit 25 /sdcard/qingyi-test.mp4 &
REC=$!
sleep 1
adb shell input swipe 540 1750 540 900 1200; sleep 2
adb shell input swipe 540 1900 540 500 250; sleep 2
adb shell input swipe 540 1900 540 400 180; sleep 3
shot 08-mid-scroll
adb shell input swipe 540 500 540 1750 300; sleep 1
adb shell input tap 540 1200; sleep 3
sleep 3
shot 09-after-scroll
wait $REC || true
adb pull /sdcard/qingyi-test.mp4 test-output/ || true
# wait for built-in recorder to auto-stop and save
for i in $(seq 1 12); do adb shell ls /sdcard/Movies/Qingyi/ 2>/dev/null | grep -q mp4 && break; sleep 3; done
sleep 2
adb shell ls -la /sdcard/Movies/Qingyi/ > test-output/movies.txt || true
for v in $(adb shell ls /sdcard/Movies/Qingyi/ 2>/dev/null | tr -d '\r'); do adb pull "/sdcard/Movies/Qingyi/$v" test-output/qingyi-overlay.mp4 || true; done

adb logcat -d > test-output/logcat.txt || true
adb shell "run-as app.qingyi cat files/run.log" > test-output/qingyi-run.log 2>/dev/null || true
adb shell dumpsys activity activities > test-output/activity.txt || true
ls -la test-output/
if grep -q "FATAL EXCEPTION" test-output/logcat.txt && grep -A5 "FATAL EXCEPTION" test-output/logcat.txt | grep -q "app.qingyi"; then echo "Qingyi crashed"; exit 1; fi
if [ ! -s test-output/qingyi-overlay.mp4 ]; then echo "FAIL: built-in recorder produced no qingyi-overlay.mp4"; exit 1; fi
grep -q "已保存" test-output/qingyi-run.log || { echo "FAIL: run.log has no recorder saved line"; exit 1; }
echo "AUTO_TEST_OK overlay=$(stat -c%s test-output/qingyi-overlay.mp4) bytes"
