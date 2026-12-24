#!/bin/bash
A=android/app/build/outputs/apk
note() { echo "$@" | tee -a doze.log; }
sh_() { timeout 40 adb shell "$@" 2>&1; }
timeout 300 adb install -r -t $A/plain/debug/app-plain-debug.apk
timeout 120 adb install -r -t $A/androidTest/plain/debug/app-plain-debug-androidTest.apk
timeout 120 adb install -r -t android/reader/build/outputs/apk/debug/reader-debug.apk
timeout 600 adb shell am instrument -w com.vinext.voice.test/androidx.test.runner.AndroidJUnitRunner > device.log 2>&1
sh_ "input keyevent 82; wm dismiss-keyguard"
wait_() { for i in $(seq 100); do sh_ "logcat -d -s VNXR" | grep -aq "END $1" && return; sleep 3; done; note "TIMEOUT $1"; }
nice_() { P=$(sh_ "pidof com.vinext.voice" | tr -d '\r'); note "$1 nice: $(sh_ "ps -T -p $P -o NI,CMD" | grep -v 'NI' | awk '{print $1}' | sort | uniq -c | tr '\n' ';') render=$(sh_ "ps -T -p $P -o NI,CMD" | grep -a 'vinext\|onnx\|ort' | tr '\n' ' ')"; }
sh_ "dumpsys battery set temp 250"; sleep 2
sh_ "am start -n probe.reader/reader.Main --es run fx"; wait_ fx; nice_ "Turbo/mixed"
sh_ "am force-stop com.vinext.voice"
for t in 385 390 365; do
  sh_ "am force-stop probe.reader; dumpsys battery set temp $t"; sleep 2
  sh_ "am start -n probe.reader/reader.Main --es run $t"; wait_ $t; nice_ "$t"
done
sh_ "dumpsys battery reset"
timeout 60 adb logcat -d -v time > all.txt
note "crashes: $(grep -a -c 'FATAL EXCEPTION\|ANR in com.vinext' all.txt)"
grep -a "VNXR" all.txt | sed 's/.*VNXR *([ 0-9]*): //' > vnx.txt
exit 0
