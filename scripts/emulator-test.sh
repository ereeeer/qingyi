#!/usr/bin/env bash
# Blind-coordinate emulator test. NO uiautomator dump during the run and NO repeated
# enabled_accessibility_services writes: both kick third-party accessibility services
# and destroy the overlay (test23 post-mortem). Coordinates are precomputed for
# 1080x2400 pixel_6 from prior dumps/screenshots. Screenshots (screencap) are allowed.
set -uxo pipefail
mkdir -p test-output
APK=$(ls app/build/outputs/apk/debug/*.apk | head -1)
adb wait-for-device
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb shell settings put global hide_error_dialogs 1
adb install -r "$APK" || exit 1
shot() { adb exec-out screencap -p > "test-output/$1.png" || true; }
step() { echo "[step] $*" | tee -a test-output/steps.txt; }
tap() { adb shell input tap "$1" "$2"; }

# preset prefs: agree + logText + edge + debug auto-record A/B (record starts at +45s)
adb shell am start -n app.qingyi/.MainActivity; sleep 4
adb shell am force-stop app.qingyi; sleep 1
adb shell "run-as app.qingyi mkdir -p shared_prefs"
cat > /tmp/s.xml <<'EOF'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map><string name="engine">edge</string><boolean name="agree" value="true" /><boolean name="logText" value="true" /><int name="scale" value="100" /><int name="autoRecord" value="80" /><int name="recordDelaySec" value="65" /></map>
EOF
adb push /tmp/s.xml /sdcard/s.xml >/dev/null
adb shell "run-as app.qingyi cp /sdcard/s.xml shared_prefs/s.xml" || adb shell "cat /sdcard/s.xml | run-as app.qingyi sh -c 'cat > shared_prefs/s.xml'"


# main page blind taps (bounds from prior dump): 保存设置 540,1880 测试连接 540,2006
adb shell am start -n app.qingyi/.MainActivity; sleep 4
shot 01-launch
# dismiss possible Pixel Launcher ANR (Wait at 320,1365); harmless tap+back if absent
tap 320 1365; sleep 2; adb shell am start --activity-clear-top -n app.qingyi/.MainActivity; sleep 3; shot 01b-after-anr-dismiss
tap 540 1880; step "blind tap 保存设置"; sleep 2
tap 540 2006; step "blind tap 测试连接"; sleep 8
shot 01c-test-connection
adb shell input keyevent BACK; sleep 1
# scroll a little so 开始测试 is fully visible, then tap it
adb shell input swipe 540 1800 540 1200 400; sleep 1
shot 01d-before-start
# enable accessibility ONCE, last, then never touch it again (it gets destroyed if left idle)
adb shell settings put secure accessibility_enabled 1
adb shell settings put secure enabled_accessibility_services app.qingyi/app.qingyi.OverlayService
sleep 4
step "accessibility enabled once just before start; no uiautomator dump at all"
tap 540 2230; step "blind tap 开始测试"; sleep 4
shot 02-projection-dialog
# MediaProjection dialog: Start now at 854,1592 (emulator shows entire-screen dialog;
# single-app choice is not offered here - noted in report, debug anti-self-record only logs)
tap 854 1592; step "blind tap Start now"; sleep 4
shot 06-after-start

# rich English test page
adb shell am start -W -n app.qingyi/.TestPageActivity; sleep 3; adb shell dumpsys activity activities | grep -m1 -i "topResumedActivity\|ResumedActivity" || true
step "A phase (no recording): first screen static 5s"
sleep 5; shot 07-english-page
step "A: slow swipe + settle 3s x2"
adb shell input swipe 540 1750 540 950 1400; sleep 3; shot 08a-slow1
adb shell input swipe 540 1750 540 950 1400; sleep 3; shot 08a-slow2
step "A: fast flings x3, brake 3s"
adb shell input swipe 540 1950 540 350 180; sleep 1
adb shell input swipe 540 1950 540 350 180; sleep 1
adb shell input swipe 540 1950 540 500 220; sleep 3; shot 09a-after-fast
step "A: back to top, settle 5s (complex layout)"
adb shell input swipe 540 400 540 2000 500; sleep 2
adb shell input swipe 540 400 540 2000 500; sleep 5; shot 10a-complex-top

step "B phase (recording auto-starts ~45s into session): slow swipe + settle x2"
adb shell input swipe 540 1750 540 950 1400; sleep 3; shot 08b-slow1
adb shell input swipe 540 1600 540 1050 1200; sleep 3; shot 08b-slow-edge
step "B: fast flings x3, brake 3s"
adb shell input swipe 540 1950 540 350 180; sleep 1
adb shell input swipe 540 1950 540 350 180; sleep 1
adb shell input swipe 540 1950 540 500 220; sleep 3; shot 09b-after-fast
step "interference: notification shade"
adb shell cmd statusbar expand-notifications || adb shell input swipe 540 0 540 900 400
sleep 2; shot 11-shade
adb shell cmd statusbar collapse || adb shell input keyevent BACK
sleep 2
step "interference: search box IME"
adb shell input swipe 540 400 540 2000 400; sleep 2
adb shell input swipe 540 400 540 2000 400; sleep 2
tap 540 620; sleep 3; shot 11-ime
adb shell input keyevent BACK; sleep 2
step "interference: home and back"
adb shell input keyevent HOME; sleep 2; shot 11-home
adb shell am start -n app.qingyi/.TestPageActivity; sleep 6; shot 11-back
step "wait for debug auto stop-record + stop session (~85s)"
for i in $(seq 1 18); do adb shell "run-as app.qingyi cat files/run.log" 2>/dev/null | grep -q "会话汇总" && break; sleep 5; done
sleep 2; shot 12-after-auto-stop
adb shell ls -la /sdcard/Movies/Qingyi/ > test-output/movies.txt || true
v=$(adb shell ls -t /sdcard/Movies/Qingyi/ 2>/dev/null | tr -d '\r' | head -1); [ -n "$v" ] && adb pull "/sdcard/Movies/Qingyi/$v" test-output/qingyi-overlay.mp4 || true

step "export log blind tap 540,1754"
adb shell am start --activity-clear-top -n app.qingyi/.MainActivity; sleep 3
shot 13-main-before-export
tap 540 1754; sleep 8; shot 13-after-export
adb shell ls -lt /sdcard/Download/ > test-output/downloads.txt || true
lf=$(adb shell ls -t /sdcard/Download/qingyi-log-*.txt 2>/dev/null | tr -d '\r' | head -1)
if [ -n "$lf" ]; then adb pull "$lf" test-output/qingyi-log-export.txt || true; step "exported log pulled: $lf"; else step "MISS exported qingyi-log"; fi

adb logcat -d -t 20000 > test-output/logcat.txt || true
adb shell "run-as app.qingyi cat files/run.log" > test-output/qingyi-run.log 2>/dev/null || true
find test-output -type f -size 0 -delete
ls -la test-output/ > test-output/file-list.txt
ls -la test-output/

# Acceptance gate: fail the Action if this was a fake pass
python3 - <<'PY'
import re,sys
log=open('test-output/qingyi-run.log',encoding='utf-8',errors='ignore').read()
draws=[int(x) for x in re.findall(r'绘制 (\d+) 次',log)]
shown=len(re.findall(r'\[链路\].*上屏(?!计时)',log)) + len(re.findall(r'上屏延迟|已上屏|上屏 \d',log))
fails=len(re.findall(r'请求.*失败|翻译.*失败|败=[1-9]',log))
crash='[崩溃]' in log
content = ('故事' in log or '晨报' in log) and 'Story' in log
m = re.search(r'无障碍累计纠正=(\d+)', log)
fixed = int(m.group(1)) if m else 0
print(f"GATE draws_max={max(draws) if draws else 0} shown_hits={shown} fail_hits={fails} crash={crash} content={content} a11y_fixed={fixed}")
ok = draws and max(draws)>0 and shown>0 and fails==0 and not crash and content and fixed>0
print("GATE_OK" if ok else "GATE_FAIL")
sys.exit(0 if ok else 1)
PY
