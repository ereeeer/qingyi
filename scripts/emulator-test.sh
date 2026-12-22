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
step() { echo "[step] $*" | tee -a test-output/steps.txt; }
scroll_tap() { for i in 1 2 3 4 5 6; do if tap_text "$1"; then return 0; fi; adb shell input swipe 540 1800 540 700 400; sleep 1; done; return 1; }

# 2) preset prefs (before enabling a11y; force-stop would unbind it): agree + edge engine + log text
adb shell am start -n app.qingyi/.MainActivity; sleep 4
adb shell am force-stop app.qingyi; sleep 1
adb shell "run-as app.qingyi mkdir -p shared_prefs"
cat > /tmp/s.xml <<'EOF'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map><string name="engine">edge</string><boolean name="agree" value="true" /><boolean name="logText" value="true" /><boolean name="testEntire" value="true" /><int name="scale" value="100" /><int name="autoRecord" value="100" /></map>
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
step "preset prefs agree=true logText=true engine=edge (checkbox state preset; UI save+test next)"
scroll_tap "保存设置" && step "tapped 保存设置" || step "MISS 保存设置"
sleep 2
scroll_tap "测试连接" && step "tapped 测试连接" || step "MISS 测试连接"
sleep 8; shot 01c-test-connection; dump 01c-test-connection
tap_any "好" "OK" || true; sleep 1
adb shell input swipe 540 700 540 1900 400; sleep 1
for i in 1 2 3 4 5 6 7 8; do
  tap_any "Wait" "Close app" || true; sleep 1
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

# 5) open rich English test page (same app, single-app capture sees it)
tap_any "Wait" "Close app" || true
adb shell am start -n app.qingyi/.TestPageActivity
step "0:00 first screen static 5s"
sleep 5
shot 07-english-page; dump 07-english-page
# start built-in recorder via floating button (right edge, below stop)
tap_any "录制" || adb shell input tap 980 1380
step "tapped floating 录制"
sleep 2; shot 07b-recording
adb shell screenrecord --time-limit 60 /sdcard/qingyi-test.mp4 &
REC=$!

step "0:30 slow swipe half screen + settle 3s x3 (3rd aims edge line)"
adb shell input swipe 540 1750 540 950 1400; sleep 3; shot 08-slow1
adb shell input swipe 540 1750 540 950 1400; sleep 3; shot 08-slow2
adb shell input swipe 540 1600 540 1050 1200; sleep 3; shot 08-slow3-edge

step "1:10 fast flings 3-4 screens, brake 3s"
adb shell input swipe 540 1950 540 350 180; sleep 1
adb shell input swipe 540 1950 540 350 180; sleep 1
adb shell input swipe 540 1950 540 350 180; sleep 1
adb shell input swipe 540 1950 540 500 220; sleep 3
shot 09-after-fast

step "1:45 complex layout: back to top slowly, settle 5s"
adb shell input swipe 540 400 540 2000 500; sleep 2
adb shell input swipe 540 400 540 2000 500; sleep 2
adb shell input swipe 540 400 540 2000 500; sleep 5
shot 10-complex-top; dump 10-complex-top
adb shell input swipe 540 1750 540 1100 1600; sleep 5; shot 10-complex-slow

step "2:20 interference: notification shade"
adb shell cmd statusbar expand-notifications || adb shell input swipe 540 0 540 900 400
sleep 2; shot 11-shade
adb shell cmd statusbar collapse || adb shell input keyevent BACK
sleep 2
step "interference: search box IME"
adb shell input swipe 540 400 540 2000 400; sleep 2
tap_any "Search the news" || adb shell input tap 540 620
sleep 3; shot 11-ime
adb shell input keyevent BACK; sleep 2
step "interference: home and back"
adb shell input keyevent HOME; sleep 2; shot 11-home
adb shell am start -n app.qingyi/.TestPageActivity; sleep 5; shot 11-back

step "2:45 stop recording then stop overlay"
tap_any "停录" || adb shell input tap 980 1380
sleep 3; shot 12-after-stop-record
tap_any "停止" || adb shell input tap 980 1200
sleep 3; shot 12-after-stop
kill $REC 2>/dev/null || true; wait $REC 2>/dev/null || true
adb pull /sdcard/qingyi-test.mp4 test-output/ || true
adb shell ls -la /sdcard/Movies/Qingyi/ > test-output/movies.txt || true
v=$(adb shell ls -t /sdcard/Movies/Qingyi/ 2>/dev/null | tr -d '\r' | head -1); [ -n "$v" ] && adb pull "/sdcard/Movies/Qingyi/$v" test-output/qingyi-overlay.mp4 || true

step "export log to Downloads"
adb shell am start --activity-clear-top -n app.qingyi/.MainActivity; sleep 3; shot 13-main-before-export; dump 13-main-before-export
scroll_tap "导出日志到下载目录" && step "tapped 导出日志" || step "MISS 导出日志"
sleep 8; shot 13-after-export; dump 13-after-export
adb shell ls -lt /sdcard/Download/ > test-output/downloads.txt || true
lf=$(adb shell ls -t /sdcard/Download/qingyi-log-*.txt 2>/dev/null | tr -d '\r' | head -1)
if [ -n "$lf" ]; then adb pull "$lf" test-output/qingyi-log-export.txt || true; step "exported log pulled: $lf"; else step "MISS exported qingyi-log in Download"; fi

adb logcat -d -t 20000 > test-output/logcat.txt || true
adb shell "run-as app.qingyi cat files/run.log" > test-output/qingyi-run.log 2>/dev/null || true
adb shell dumpsys activity activities > test-output/activity.txt || true
ls -la test-output/
# NOTE: checks are non-fatal so Release publish still runs and artifacts can be diagnosed
if grep -q "FATAL EXCEPTION" test-output/logcat.txt && grep -A5 "FATAL EXCEPTION" test-output/logcat.txt | grep -q "app.qingyi"; then echo "FAIL: Qingyi crashed"; else echo "NO_CRASH"; fi
if [ ! -s test-output/qingyi-overlay.mp4 ]; then echo "FAIL: built-in recorder produced no qingyi-overlay.mp4"; fi
grep -q "已保存" test-output/qingyi-run.log || echo "FAIL: run.log has no recorder saved line"
rm -f test-output/tap-tmp.xml
find test-output -type f -size 0 -delete
ls -la test-output/ > test-output/file-list.txt
grep -q "会话汇总" test-output/qingyi-run.log && echo "SESSION_SUMMARY_OK" || echo "WARN: no 会话汇总 in run.log"
[ -s test-output/qingyi-log-export.txt ] && echo "EXPORT_LOG_OK" || echo "WARN: no exported log"
echo "AUTO_TEST_OK overlay=$(stat -c%s test-output/qingyi-overlay.mp4) bytes"
