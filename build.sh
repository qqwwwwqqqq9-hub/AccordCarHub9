#!/bin/bash
# بناء تطبيق سقطرى (نسخة release موقّعة)
cd "$(dirname "$0")" || exit 1
export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
echo "sdk.dir=$ANDROID_HOME" > local.properties
if [ ! -f app/accord-release.jks ] && [ ! -f accord-release.jks ]; then echo "تنبيه: ما لقيت accord-release.jks داخل المشروع، تأكد من مكانه حسب ملف build.gradle.kts"; fi
V=$(( $(date +%s) / 60 ))
for f in app/build.gradle.kts app/build.gradle; do
  [ -f "$f" ] && sed -i -E "s/versionCode *= *[0-9]+/versionCode = $V/" "$f" && grep -n "versionCode" "$f"
done
if [ -x ./gradlew ]; then ./gradlew assembleRelease --no-daemon; else gradle assembleRelease --no-daemon; fi
APK=$(ls app/build/outputs/apk/release/*.apk 2>/dev/null | head -1)
if [ -n "$APK" ]; then cp "$APK" ../AccordCarHub-release.apk && echo "تم: $(cd .. && pwd)/AccordCarHub-release.apk"; else echo "فشل البناء، أرسل لي آخر 30 سطر"; fi
