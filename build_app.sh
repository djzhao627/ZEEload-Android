#!/usr/bin/env bash
# 构建极载 ZEELoad Android App（不依赖 Gradle，直接用 Android SDK build-tools）
set -euo pipefail
cd "$(dirname "$0")"
SDK=build/sdk
BT=$SDK/bt36/android-16
AJ=$SDK/android-35/android.jar
OUT=build/out
J21="/c/Program Files/Java/jdk-21/bin"
rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"
# 把 addon 与引擎脚本打进 APK 的 assets：App 启动前会按 sha 比对同步到平板 chroot（装新 APK 即自动升级）
rm -rf build/assets
mkdir -p build/assets
cp addon/zeekr_log.py build/assets/zeekr_log.py
cp addon/capture_log.py build/assets/capture_log.py
cp bin/zeeload build/assets/zeeload.sh

"$BT/aapt2.exe" compile --dir app/res -o "$OUT/res.zip"
"$BT/aapt2.exe" link -o "$OUT/base.apk" -I "$AJ" \
    --manifest app/AndroidManifest.xml "$OUT/res.zip" --java "$OUT/gen" \
    --min-sdk-version 26 --target-sdk-version 34 --version-code 4 --version-name 1.3 --auto-add-overlay \
    -A build/assets

"$J21/javac" --release 8 -Xlint:-options -classpath "$AJ" -encoding UTF-8 -g \
    -d "$OUT/classes" app/src/com/zeeload/app/*.java "$OUT/gen/com/zeeload/app/R.java"

"$J21/java" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --min-api 26 --lib "$AJ" \
    --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

python - <<'PY'
import zipfile, shutil
shutil.copyfile('build/out/base.apk', 'build/out/unsigned.apk')
z = zipfile.ZipFile('build/out/unsigned.apk', 'a', zipfile.ZIP_DEFLATED)
z.write('build/out/dex/classes.dex', 'classes.dex')
z.close()
PY

"$BT/zipalign.exe" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
if [ ! -f build/debug.keystore ]; then
    "$J21/keytool" -genkeypair -keystore build/debug.keystore -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=ZEELoad,O=Android,C=US" >/dev/null 2>&1
fi
"$J21/java" -jar "$BT/lib/apksigner.jar" sign --ks build/debug.keystore --ks-pass pass:android \
    --key-pass pass:android --ks-key-alias androiddebugkey --out zeeload-app.apk "$OUT/aligned.apk"
"$J21/java" -jar "$BT/lib/apksigner.jar" verify zeeload-app.apk >/dev/null
echo "BUILD OK: $(ls -la zeeload-app.apk | awk '{print $5}') bytes -> zeeload-app.apk"
