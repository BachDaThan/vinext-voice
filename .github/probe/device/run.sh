#!/bin/bash
A=android/app/build/outputs/apk
step() { local t=$1 n=$2; shift 2; local s=$SECONDS; timeout -k 5 $t "$@"; echo "$n: exit $? after $((SECONDS - s)) s" | tee -a steps.log >&2; }
sh_() { timeout 40 adb shell "$@" 2>&1; }
note() { echo "$@" | tee -a doze.log; }
step 300 "install app" adb install -r -t $A/plain/debug/app-plain-debug.apk >> steps.log 2>&1
step 120 "install tests" adb install -r -t $A/androidTest/plain/debug/app-plain-debug-androidTest.apk >> steps.log 2>&1
step 120 "install reader" adb install -r -t android/reader/build/outputs/apk/debug/reader-debug.apk >> steps.log 2>&1
step 900 tests adb shell am instrument -w com.vinext.voice.test/androidx.test.runner.AndroidJUnitRunner > device.log 2>&1

fgs() { sh_ "dumpsys activity services com.vinext.voice" | grep -a -o "isForeground=[a-z]*[^ ]*\|types=[0-9x]*" | sort -u | tr '\n' ' '; }
state() { sh_ "dumpsys activity processes com.vinext.voice" | grep -a -m1 -o "curProcState=[0-9]*\|mCurProcState=[0-9]*"; sh_ "cat /proc/\$(pidof com.vinext.voice)/oom_score_adj"; }
lock() { sh_ "dumpsys power" | grep -a "vinext:reading" | head -2; }
mem() { sh_ "dumpsys meminfo com.vinext.voice" | grep -a -m1 "TOTAL PSS\|TOTAL:" ; }
last() { sh_ "logcat -d -s VNXR" | grep -a "$1 done" | tail -1 | sed 's/.*VNXR *: //'; }
errors() { sh_ "logcat -d -s VNXR" | grep -a -c "error"; }

sh_ "am force-stop com.vinext.voice; am force-stop probe.reader; pm grant com.vinext.voice android.permission.POST_NOTIFICATIONS"
timeout 60 adb logcat -d -v time > vnx.txt
sh_ "input keyevent 82; wm dismiss-keyguard; logcat -c"
sh_ "dumpsys deviceidle whitelist +com.vinext.voice"

note "== A: battery exemption granted; the reader plays after 30 s, then screen off + unplugged + battery saver + forced Doze"
sh_ "am start -n probe.reader/reader.Main --es run A --ei count 30 --ei wait 30 --es voice vieneu-nano:Minh\ Quân"
sleep 3; note "top: $(sh_ 'dumpsys activity activities' | grep -a -m2 'ResumedActivity' | tr '\n' ' ') $(sh_ 'dumpsys power' | grep -a -m1 mWakefulness=)"
for i in $(seq 60); do sleep 2; [ -n "$(last A)" ] && break; done
why() { sh_ 'logcat -d' | grep -a 'Background started FGS\|without a foreground' | tail -3 | cut -c1-700; }
note "why: $(why)"
note "reading: $(last A) | $(fgs) | $(state | tr '\n' ' ')"
sh_ "input keyevent KEYCODE_HOME; dumpsys battery unplug; settings put global low_power 1; input keyevent KEYCODE_SLEEP; dumpsys deviceidle enable all"
sleep 2; note "deviceidle: $(sh_ 'dumpsys deviceidle force-idle')"
for i in 1 2 3; do sleep 20; note "+$((i*20)) s: $(last A) | idle=$(sh_ 'dumpsys deviceidle get deep') saver=$(sh_ 'settings get global low_power') | $(fgs) | $(state | tr '\n' ' ')"; done
note "wake lock: $(lock)"
note "notification: $(sh_ 'dumpsys notification --noredact' | grep -a 'pkg=com.vinext.voice' | head -1 | cut -c1-200)"
for i in $(seq 90); do [ "$(last A)" = "A done 30" ] && break; sleep 3; done
note "end: $(last A), errors $(errors) | $(fgs) | $(mem)"
sleep 20; note "20 s later: $(fgs)"
sleep 16; note "36 s later: $(fgs)| $(mem) | $(state | tr '\n' ' ')"
sh_ "dumpsys deviceidle whitelist -com.vinext.voice"
sh_ "dumpsys deviceidle unforce; settings put global low_power 0; dumpsys battery reset; input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; am force-stop probe.reader; am force-stop com.vinext.voice"

note "== B: the reader starts to speak only when it is in the background"
sh_ "am start -n probe.reader/reader.Main --es run B --ei count 3 --ei wait 25"
sleep 6; sh_ "input keyevent KEYCODE_HOME"; for i in $(seq 40); do sleep 3; [ "$(last B)" = "B done 3" ] && break; done
note "$(last B), errors $(errors) | $(fgs)| $(why)"
sh_ "am force-stop probe.reader; am force-stop com.vinext.voice; dumpsys deviceidle whitelist +com.vinext.voice"
note "== C: the same with the battery exemption"
sh_ "am start -n probe.reader/reader.Main --es run C --ei count 3 --ei wait 25"
sleep 6; sh_ "input keyevent KEYCODE_HOME"; for i in $(seq 40); do sleep 3; [ -n "$(last C)" ] && break; done
note "$(last C), errors $(errors) | $(fgs)"
sh_ "am force-stop probe.reader; dumpsys deviceidle whitelist -com.vinext.voice"

note "== D: reading without a foreground service or exemption, forced Doze"
sh_ "am force-stop com.vinext.voice; am start -n probe.reader/reader.Main --es run D --ei count 15 --ei wait 20"
sleep 6; sh_ "input keyevent KEYCODE_HOME; dumpsys battery unplug; settings put global low_power 1; input keyevent KEYCODE_SLEEP"
for i in $(seq 30); do sleep 3; [ -n "$(last D)" ] && break; done
note "$(last D) | $(sh_ 'dumpsys deviceidle force-idle')"
for i in 1 2 3; do sleep 15; note "+$((i*15)) s: $(last D) | idle=$(sh_ 'dumpsys deviceidle get deep') | $(fgs) | $(state | tr '\n' ' ')| $(lock)"; done
sh_ "dumpsys deviceidle unforce; dumpsys deviceidle disable all; settings put global low_power 0; dumpsys battery reset; input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard; am force-stop probe.reader; am force-stop com.vinext.voice"

note "== scrolling another list of this Android, to compare"
sh_ "am start -a android.settings.MANAGE_ALL_APPLICATIONS_SETTINGS"; sleep 6
sh_ "dumpsys gfxinfo com.android.settings reset" >/dev/null
for i in $(seq 6); do sh_ "input swipe 500 1700 500 600 120"; sh_ "input swipe 500 600 500 1700 120"; done
note "$(sh_ 'dumpsys gfxinfo com.android.settings' | grep -a 'Total frames\|Janky frames:\|percentile' | head -6 | tr '\n' ' ')"
note "== screen"
sh_ "am start -n com.vinext.voice/.MainActivity"; sleep 8; adb exec-out screencap -p > s1.png
sh_ "input tap 270 260"; sleep 1
sh_ "uiautomator dump /sdcard/u.xml" >/dev/null
tap() { local b=$(sh_ "uiautomator dump /sdcard/u.xml >/dev/null; cat /sdcard/u.xml" | tr '>' '\n' | grep -a "$1" | head -1 | grep -o 'bounds="[^"]*"' | grep -o '[0-9]*' | tr '\n' ' '); set -- $b; [ $# = 4 ] && sh_ "input tap $((($1+$3)/2)) $((($2+$4)/2))" || note "no $1"; }
sh_ "uiautomator dump /sdcard/u.xml; cat /sdcard/u.xml" | grep -a -q "chưa được bật" && note "warning is shown"
tap 'text="Anime"'; sleep 1; tap 'text="Nữ"'; sleep 1; adb exec-out screencap -p > s2.png
sh_ "dumpsys gfxinfo com.vinext.voice reset" >/dev/null
for i in $(seq 12); do sh_ "input swipe 500 1700 500 600 120"; done
note "$(sh_ 'dumpsys gfxinfo com.vinext.voice' | grep -a 'Total frames\|Janky frames:\|percentile' | head -6 | tr '\n' ' ')"
tap 'resource-id="com.vinext.voice:id/etSearch"'; sh_ "input text ngu%sty"; sleep 2; adb exec-out screencap -p > s3.png
tap 'text="Tải về'; sleep 1; adb exec-out screencap -p > s4.png
timeout 60 adb logcat -d -v time > all.txt
note "crashes: $(grep -a -c 'FATAL EXCEPTION\|ANR in com.vinext' all.txt)"
grep -a "VNX\|VinextVoice\|AndroidRuntime\|DEBUG\|libc \|TestRunner\|System.err\|ANR in" all.txt > logcat.txt
exit 0
