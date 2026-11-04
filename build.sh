#!/bin/bash
# Build manual do APK (sem Gradle). Uso: ./build.sh [install]
set -euo pipefail
cd "$(dirname "$0")"
SDK="$HOME/Library/Android/sdk"
BT="$SDK/build-tools/36.1.0"
JAR="$SDK/platforms/android-36/android.jar"
LIBS="libs/zxing-core-3.5.3.jar"
OUT=build
[ -f assets/tls.p12 ] || { echo "Falta o certificado: rode certs/gerar.sh <ip-do-projetor>"; exit 1; }
rm -rf "$OUT" && mkdir -p "$OUT"/{gen,classes,dex}

"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/base.apk" -I "$JAR" --manifest AndroidManifest.xml -A assets \
  --java "$OUT/gen" --min-sdk-version 28 --target-sdk-version 28 "$OUT/res.zip"

javac -nowarn -Xlint:none --release 8 -encoding UTF-8 -cp "$JAR:$LIBS" -d "$OUT/classes" \
  $(find src "$OUT/gen" -name '*.java') 2>&1 | grep -v -E '^(warning|Note|1 warning)' || true
[ -f "$OUT/classes/br/autoajuste/MainActivity.class" ] || { echo "falha no javac"; exit 1; }

"$BT/d8" --release --min-api 28 --lib "$JAR" --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class') "$LIBS"

cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -qj ../unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --key-pass pass:android \
  --out "$OUT/autoajuste.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify "$OUT/autoajuste.apk" && ls -la "$OUT/autoajuste.apk"

if [ "${1:-}" = "install" ]; then
  adb install -r "$OUT/autoajuste.apk"
  adb shell am start -n br.autoajuste/.MainActivity
fi
