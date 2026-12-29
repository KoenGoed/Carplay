#!/usr/bin/env bash
# Start de app op een nagemaakte telefoon en maakt schermfoto's van elke toestand.
set -x
P=nl.koen.autoscherm; O=schermtest; mkdir -p $O
shot() { adb exec-out screencap -p > "$O/$1.png"; }
adb shell wm size 1080x2340; adb shell wm density 420
adb install -g app/build/outputs/apk/debug/app-debug.apk
echo '<?xml version="1.0"?><map><string name="night_mode">off</string></map>' > p.xml
adb push p.xml /data/local/tmp/p.xml
adb shell "run-as $P mkdir -p shared_prefs"
adb shell "run-as $P cp /data/local/tmp/p.xml shared_prefs/autoscherm.xml"
adb logcat -c
adb shell am start -W -n $P/.MainActivity; sleep 6; shot 1-zonder-toegang
adb shell cmd notification allow_listener $P/$P.MediaListener; sleep 3
adb shell am start -n $P/.MainActivity
for i in 1 2 3 4 5; do adb emu geo fix 4.2 51.9$i 0 8 42; sleep 2; done
shot 2-rust
adb shell "cmd notification post -t 'Flitser over 600 m' tag1 'Max 80 km/u'"; sleep 2; shot 3-flitser
adb shell wm density 480; sleep 5; shot 4-smal-scherm; adb shell wm density 420; sleep 4
tap() { adb shell uiautomator dump /sdcard/u.xml >/dev/null; adb pull /sdcard/u.xml u.xml >/dev/null
  XY=$(python3 - "$1" <<'E'
import re,sys
for n in re.findall(r'<node[^>]*>',open('u.xml').read()):
    if f'"{sys.argv[1]}"' in n:
        a=list(map(int,re.findall(r'\d+',re.search(r'bounds="([^"]*)"',n)[1]))); print((a[0]+a[2])//2,(a[1]+a[3])//2); break
E
); adb shell input tap $XY; sleep 2; }
tap Plekken; shot 5-plekken
tap Instellen; shot 6-instellen
tap Testlogboek; shot 7-testlogboek
adb shell input keyevent 4; sleep 1; adb shell input keyevent 4; sleep 2; shot 8-terug
tap "Spraakopdracht geven"; shot 9-spraak; sleep 14; shot 10-na-spraak
adb logcat -d -b crash > $O/crash.txt; adb logcat -d | grep -E "AndroidRuntime|$P" | tail -150 > $O/log.txt
adb shell dumpsys window | grep -c KEEP_SCREEN_ON > $O/scherm-aan.txt
exit 0
