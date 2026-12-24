#!/bin/bash
# Every step has its own limit, so the report shows which one hangs.
A=android/app/build/outputs/apk
step() { local t=$1 n=$2; shift 2; local s=$SECONDS; timeout -k 5 $t "$@"; echo "$n: exit $? after $((SECONDS - s)) s" | tee -a steps.log >&2; }
step 20 getprop adb shell 'getprop ro.build.version.sdk; getprop ro.product.cpu.abi; df /data; cat /proc/meminfo | head -3' >> steps.log
step 300 "install app" adb install -r -t $A/plain/debug/app-plain-debug.apk >> steps.log 2>&1
step 120 "install tests" adb install -r -t $A/androidTest/plain/debug/app-plain-debug-androidTest.apk >> steps.log 2>&1
(sleep 1000; timeout 20 adb root; sleep 3; timeout 20 adb shell 'for p in $(pidof com.vinext.voice); do kill -3 $p; done; sleep 4; cat /data/anr/*' | grep -a -A60 Instr > stack.txt) &
W=$!
step 1100 tests adb shell am instrument -w com.vinext.voice.test/androidx.test.runner.AndroidJUnitRunner > device.log 2>&1
kill $W
step 60 logcat adb logcat -d -v time > all.txt
grep -a "VNX\|VinextVoice\|AndroidRuntime\|DEBUG\|libc \|TestRunner\|System.err" all.txt > logcat.txt
touch stack.txt; exit 0
