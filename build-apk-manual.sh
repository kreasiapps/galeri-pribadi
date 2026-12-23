#!/usr/bin/env bash
# Build manual tanpa Gradle (aapt2 + javac + d8 + zipalign + apksigner).
# Dipakai bila daemon Gradle tidak bisa jalan (mis. socket localhost
# terblokir). Hasil setara assembleDebug: APK bertanda tangan kunci debug.
set -euo pipefail
cd "$(dirname "$0")"

TOOLCHAIN="$HOME/workspace/android-toolchain"
export JAVA_HOME="${JAVA_HOME:-$TOOLCHAIN/jdk17}"
export ANDROID_HOME="${ANDROID_HOME:-$TOOLCHAIN/sdk}"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
OUT="app/build/manual"
DEBUG_KS="${DEBUG_KEYSTORE:-$HOME/.android/debug.keystore}"

rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "== aapt2 compile =="
"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/compiled/res.zip"

echo "== aapt2 link =="
# Gradle menyuntikkan package dari namespace; aapt2 manual membutuhkannya
# di manifest, jadi buat salinan sementara (source tetap tanpa package).
sed 's|<manifest |<manifest package="com.kreasiapps.galeripribadi" |' \
  app/src/main/AndroidManifest.xml > "$OUT/AndroidManifest.xml"
"$BT/aapt2" link \
  -o "$OUT/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$OUT/AndroidManifest.xml" \
  --java "$OUT/gen" \
  -A app/src/main/assets \
  --min-sdk-version 23 \
  --target-sdk-version 34 \
  --version-code 2 \
  --version-name 1.0.1 \
  "$OUT/compiled/res.zip"

echo "== javac =="
find app/src/main/java "$OUT/gen" -name "*.java" > "$OUT/sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 17 -target 17 \
  -cp "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt"

echo "== d8 =="
find "$OUT/classes" -name "*.class" > "$OUT/classes.txt"
"$BT/d8" --release --min-api 23 --lib "$ANDROID_JAR" \
  --output "$OUT/dex" @"$OUT/classes.txt"

echo "== masukkan classes.dex =="
python3 - "$OUT/unsigned.apk" "$OUT/dex/classes.dex" <<'PY'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, "a", zipfile.ZIP_DEFLATED) as z:
    z.write(dex, "classes.dex")
PY

echo "== zipalign =="
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

if [ ! -f "$DEBUG_KS" ]; then
  echo "== buat kunci debug baru: $DEBUG_KS =="
  mkdir -p "$(dirname "$DEBUG_KS")"
  "$JAVA_HOME/bin/keytool" -genkeypair -v \
    -keystore "$DEBUG_KS" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
fi

echo "== apksigner (kunci debug) =="
"$BT/apksigner" sign \
  --ks "$DEBUG_KS" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out "$OUT/galeri-pribadi-v1.0.1.apk" "$OUT/aligned.apk"

echo "APK: $OUT/galeri-pribadi-v1.0.1.apk"
