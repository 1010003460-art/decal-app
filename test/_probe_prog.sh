#!/bin/bash
# Launch probe and capture loading-progress screenshots while it loads.
ADB="C:/Users/93044/AppData/Local/Android/Sdk/platform-tools/adb.exe"
ROOT="E:/Hermes win agent/xiangmu/decal-app"
cd "$ROOT" || exit 1
nm="$1"
pre="${2:-prog}"
"$ADB" shell am force-stop com.mapanpan.fuke
"$ADB" shell am force-stop com.wancai.decal
"$ADB" logcat -c
"$ADB" push "test/$nm.png" "/data/local/tmp/$nm.png" >/dev/null 2>&1
"$ADB" shell "am start -n com.wancai.decal/.MainActivity --es probe_photo /data/local/tmp/$nm.png --es probe_decal /data/local/tmp/decal.png" >/dev/null
for i in $(seq 0 17); do
  sleep 2
  "$ADB" exec-out screencap -p > "test/android_probe/${pre}_$i.png" 2>/dev/null
  lg=$("$ADB" logcat -d -s Decal | grep -E "auto plane|fold detect|depth dumped" | tail -1)
  echo "t=$(( (i + 1) * 2 ))s ${lg:0:90}"
  if "$ADB" logcat -d -s Decal | grep -q "warp lut\|warp identity"; then
    sleep 2
    "$ADB" exec-out screencap -p > "test/android_probe/${pre}_final.png" 2>/dev/null
    break
  fi
done
"$ADB" logcat -d -s Decal | grep -E "occl infer|depth infer|fold detect|auto plane|warp " | sed 's/^[0-9-]* //'
