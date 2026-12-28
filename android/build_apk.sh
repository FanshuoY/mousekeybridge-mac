#!/bin/bash
# MouseKeyBridge Air 安卓端手工构建脚本（不依赖 Gradle / sdkmanager）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
TC="$HOME/toolchain"
JDK="$TC/jdk17"
SDK="$TC/sdk"
BT="$SDK/build-tools/34.0.0"
AJ="$SDK/platforms/android-30/android.jar"
OUT="$ROOT/build"
KS="$ROOT/mkbair.keystore"
KS_PASS="mkbair123"
VERSION_CODE=40
VERSION_NAME="1.8.4"
OUT_APK="$ROOT/../MouseKeyBridge-Air-v${VERSION_NAME}.apk"

export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$PATH"

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/obj" "$OUT/dex"

echo "[1/7] aapt2 compile res"
"$BT/aapt2" compile --dir "$ROOT/res" -o "$OUT/res.zip"

echo "[2/7] aapt2 link"
"$BT/aapt2" link -o "$OUT/base.apk" \
  --manifest "$ROOT/AndroidManifest.xml" \
  -I "$AJ" \
  --java "$OUT/gen" \
  "$OUT/res.zip" \
  --min-sdk-version 21 --target-sdk-version 30 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME"

echo "[3/7] javac"
find "$ROOT/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
"$JDK/bin/javac" -source 8 -target 8 -encoding UTF-8 -nowarn \
  -bootclasspath "$AJ" -d "$OUT/obj" @"$OUT/sources.txt"

echo "[4/7] d8"
find "$OUT/obj" -name '*.class' > "$OUT/classes.txt"
"$BT/d8" --lib "$AJ" --min-api 21 --output "$OUT/dex" @"$OUT/classes.txt"

echo "[5/7] package"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q -j "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

if [ ! -f "$KS" ]; then
  echo "[6/7] generate keystore"
  "$JDK/bin/keytool" -genkeypair -keystore "$KS" -alias mkbair \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=MouseKeyBridge Air, O=Fanshuo, C=CN" >/dev/null 2>&1
else
  echo "[6/7] reuse keystore"
fi

echo "[7/7] apksigner"
"$BT/apksigner" sign --ks "$KS" --ks-key-alias mkbair \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --out "$OUT_APK" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "$OUT_APK" | head -5

ls -l "$OUT_APK"