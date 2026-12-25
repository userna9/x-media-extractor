#!/bin/sh
# 不用 Gradle 的轻量打包: aapt2 + javac + d8 + zipalign + apksigner
# 需要: JDK 17, Android SDK (platforms;android-34, build-tools;34.0.0), Python3+Pillow
export LANG=C.UTF-8 LC_ALL=C.UTF-8
set -e
cd "$(dirname "$0")"
VERSION="1.3.3"

# --- 定位 JDK ---
if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
elif [ -x "$HOME/workspace/tools/android-build/jdk17/bin/javac" ]; then
  export JAVA_HOME="$HOME/workspace/tools/android-build/jdk17"
  export PATH="$JAVA_HOME/bin:$PATH"
fi

# --- 定位 Android SDK ---
SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
if [ -z "$SDK" ] && [ -d "$HOME/workspace/tools/android-build/sdk" ]; then
  SDK="$HOME/workspace/tools/android-build/sdk"
fi
if [ -z "$SDK" ]; then
  echo "找不到 Android SDK，请设置 ANDROID_HOME" >&2; exit 1
fi
BT=$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
[ -f "$ANDROID_JAR" ] || ANDROID_JAR=$(ls "$SDK"/platforms/*/android.jar 2>/dev/null | sort -V | tail -1)
echo "SDK=$SDK"
echo "build-tools=$BT"

# --- 生成图标(缺失时) ---
if [ ! -f res/mipmap-xxxhdpi/ic_launcher.png ]; then
  python3 tools/generate_icons.py
fi

OUT="build"
rm -rf "$OUT" && mkdir -p "$OUT/classes" "$OUT/dex"

echo "== aapt2 compile/link =="
"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml "$OUT/res.zip" \
  --min-sdk-version 26 --target-sdk-version 34

echo "== javac =="
find src -name "*.java" > "$OUT/sources.txt"
javac -encoding UTF-8 --release 8 -classpath "$ANDROID_JAR" \
  -d "$OUT/classes" @"$OUT/sources.txt"

echo "== d8 =="
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name "*.class")

echo "== pack/sign =="
cp "$OUT/unsigned.apk" "$OUT/app.apk"
cd "$OUT/dex" && zip -q ../app.apk classes.dex && cd ../..
"$BT/zipalign" -f 4 "$OUT/app.apk" "$OUT/aligned.apk"
KEYSTORE_PASS="${KEYSTORE_PASS:-xextract123}"
KEY_PASS="${KEY_PASS:-$KEYSTORE_PASS}"
if [ ! -f release.keystore ]; then
  keytool -genkeypair -keystore release.keystore -alias xextract \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KEYSTORE_PASS" -keypass "$KEY_PASS" \
    -dname "CN=X Media Extract, O=userna9, C=CN" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks release.keystore --ks-pass "pass:$KEYSTORE_PASS" \
  --key-pass "pass:$KEY_PASS" --out "XMediaExtract-v$VERSION.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify "XMediaExtract-v$VERSION.apk" && echo "签名验证通过"
ls -lh XMediaExtract-*.apk
