#!/bin/bash
# Build instabox-desktop.apk without Gradle: aapt2 + javac + d8 + zipalign
# + apksigner. Needs a JDK 17 and the Android SDK (platform 34,
# build-tools 34.0.0). Point JAVA_HOME / ANDROID_HOME at them, or let the
# defaults below find a toolchain in ~/workspace/android-toolchain.
set -euo pipefail
cd "$(dirname "$0")"

JAVA_HOME="${JAVA_HOME:-$HOME/workspace/android-toolchain/jdk}"
ANDROID_HOME="${ANDROID_HOME:-$HOME/workspace/android-toolchain/sdk}"
export JAVA_HOME ANDROID_HOME
export PATH="$JAVA_HOME/bin:$PATH"

BT="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
for p in "$JAVA_HOME/bin/javac" "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$ANDROID_JAR"; do
  if [ ! -e "$p" ]; then
    echo "Missing: $p" >&2
    echo "Install a JDK 17 and Android SDK platform 34 + build-tools 34.0.0," >&2
    echo "then set JAVA_HOME / ANDROID_HOME." >&2
    exit 1
  fi
done

rm -rf build
mkdir -p build/gen build/classes build/dex

echo "== resources =="
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/app-unsigned.apk \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --java build/gen \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  -A assets \
  build/res.zip

echo "== javac =="
find src build/gen -name '*.java' > build/sources.txt
# android.jar on the classpath (not bootclasspath): javac needs
# LambdaMetafactory for lambdas, which the android.jar stubs lack.
# The code only uses APIs present on Android 8+; d8 dexes the result.
javac -encoding UTF-8 -source 17 -target 17 \
  -classpath "$ANDROID_JAR" \
  -d build/classes @build/sources.txt

echo "== d8 =="
find build/classes -name '*.class' > build/classes.txt
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output build/dex @build/classes.txt

echo "== package =="
python3 - << 'PY'
import zipfile
with zipfile.ZipFile('build/app-unsigned.apk', 'a', zipfile.ZIP_DEFLATED) as apk:
    apk.write('build/dex/classes.dex', 'classes.dex')
PY
"$BT/zipalign" -f 4 build/app-unsigned.apk build/app-aligned.apk

echo "== sign =="
# Sideload signing key. Generated once and kept out of git (see .gitignore)
# so updates install over the old version. For public distribution, use
# your own keystore and keep its password secret.
KEYSTORE="${KEYSTORE:-signing/debug.keystore}"
if [ ! -f "$KEYSTORE" ]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  keytool -genkeypair -keystore "$KEYSTORE" -alias instabox \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass instabox -keypass instabox \
    -dname "CN=InstaBox Desktop, O=hajeesam, C=ID"
fi
"$BT/apksigner" sign --ks "$KEYSTORE" \
  --ks-pass pass:instabox --key-pass pass:instabox \
  --out instabox-desktop.apk build/app-aligned.apk
"$BT/apksigner" verify --verbose instabox-desktop.apk | head -3

ls -lh instabox-desktop.apk
echo "== DONE: instabox-desktop.apk =="
