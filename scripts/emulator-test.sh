#!/usr/bin/env bash
set -euxo pipefail
mkdir -p test-output
APK=$(ls app/build/outputs/apk/debug/*.apk | head -1)
adb wait-for-device
adb install -r "$APK"
adb shell am start -n app.qingyi/.MainActivity
sleep 5
adb exec-out screencap -p > test-output/01-launch.png
adb shell screenrecord --time-limit 12 /sdcard/qingyi-test.mp4 &
REC=$!
sleep 1
for i in 1 2 3 4; do adb shell input swipe 540 1800 540 600 350; sleep 1; done
for i in 1 2; do adb shell input swipe 540 600 540 1800 350; sleep 1; done
adb exec-out screencap -p > test-output/02-after-swipe.png
wait $REC || true
adb pull /sdcard/qingyi-test.mp4 test-output/ || true
adb logcat -d > test-output/logcat.txt || true
adb shell dumpsys activity activities > test-output/activity.txt || true
# Fail if app crashed
if grep -q "FATAL EXCEPTION" test-output/logcat.txt && grep -A5 "FATAL EXCEPTION" test-output/logcat.txt | grep -q "app.qingyi"; then echo "Qingyi crashed"; exit 1; fi
echo "AUTO_TEST_OK"
