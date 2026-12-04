#!/usr/bin/env bash
# Build the APK without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Requires: Android SDK build-tools 34 + platform 34, JDK 17+.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/root/android/sdk}}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
OUT="$ROOT/build/out"
APK_NAME="${APK_NAME:-OpenCodeContainer-1.7.1.apk}"

if [ ! -x "$BT/aapt2" ]; then
  echo "aapt2 not found under $BT" >&2
  exit 1
fi

rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "==> 1/6 编译资源"
"$BT/aapt2" compile --dir "$ROOT/app/src/main/res" -o "$OUT/compiled/res.zip"

echo "==> 2/6 链接资源与 assets（约 83MB，稍等）"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$PLATFORM" \
  --manifest "$ROOT/app/src/main/AndroidManifest.xml" \
  -A "$ROOT/app/src/main/assets" \
  --java "$OUT/gen" \
  --min-sdk-version 24 \
  --target-sdk-version 28 \
  --version-code 11 \
  --version-name "1.7.1" \
  -0 gz -0 so -0 tar -0 js -0 css \
  --no-compress \
  "$OUT/compiled/res.zip"

echo "==> 3/6 编译 Java"
find "$ROOT/app/src/main/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -nowarn -encoding UTF-8 -source 8 -target 8 \
  -classpath "$PLATFORM" \
  -d "$OUT/classes" @"$OUT/sources.txt"

echo "==> 4/6 dex"
"$BT/d8" --release --min-api 24 --lib "$PLATFORM" --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

echo "==> 5/6 打包 dex"
python3 - "$OUT/base.apk" "$OUT/dex/classes.dex" <<'PY'
import sys, zipfile, shutil, os
apk, dex = sys.argv[1], sys.argv[2]
tmp = apk + ".tmp"
with zipfile.ZipFile(apk, 'r') as zin, zipfile.ZipFile(tmp, 'w') as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename), compress_type=item.compress_type)
    zout.write(dex, "classes.dex", compress_type=zipfile.ZIP_DEFLATED)
shutil.move(tmp, apk)
PY

echo "==> 6/6 对齐与签名"
# keystore 必须放在 build/ 之外：build/ 每次构建都会清空，放里面会导致
# 每次签名不同，旧版本无法覆盖升级。
KS="${OC_KEYSTORE:-$ROOT/keystore/oc-release.jks}"
if [ ! -f "$KS" ]; then
  mkdir -p "$(dirname "$KS")"
  keytool -genkeypair -keystore "$KS" -alias oc -keyalg RSA -keysize 2048 \
    -validity 10950 -storepass android -keypass android \
    -dname "CN=OpenCode Container,OU=Dev,O=OC,L=NA,ST=NA,C=CN" >/dev/null 2>&1
  echo "!! 已生成新的签名密钥：$KS"
  echo "!! 请备份该文件；丢失后新版本将无法覆盖安装旧版本。"
  keytool -list -v -keystore "$KS" -storepass android 2>/dev/null | grep 'SHA1:' | head -1
fi
"$BT/zipalign" -f -p 4 "$OUT/base.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --min-sdk-version 24 --out "$ROOT/$APK_NAME" "$OUT/aligned.apk"
"$BT/apksigner" verify --min-sdk-version 24 "$ROOT/$APK_NAME"

ls -lh "$ROOT/$APK_NAME"
echo "done: $ROOT/$APK_NAME"
