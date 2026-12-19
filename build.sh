#!/usr/bin/env bash
# Build the debug APK with the workspace-local toolchain.
#
# On a normal machine with internet access, the standard Gradle build
# works:  gradle :app:assembleDebug
# This machine's Java cannot traverse the egress proxy, so the default
# path below builds with the Android SDK command-line tools directly
# (aapt2 -> javac -> d8 -> zipalign -> apksigner), fully offline except
# for the one-time libxposed AAR download via curl.
set -euo pipefail
cd "$(dirname "$0")"
TOOLCHAIN="$(cd ../toolchain && pwd)"
SDK="$TOOLCHAIN/android-sdk"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
export JAVA_HOME="$TOOLCHAIN/jdk"
export PATH="$JAVA_HOME/bin:$PATH"
WORK=build/manual
rm -rf "$WORK"
mkdir -p "$WORK/classes" "$WORK/dex"

# 1. Unit tests first; a logic regression must fail the build.
bash tools/run-tests.sh

# 2. libxposed API (compileOnly): fetch AAR once, extract classes.jar.
if [ ! -f "$TOOLCHAIN/libxposed-classes.jar" ]; then
  curl -fsSL -o "$TOOLCHAIN/libxposed-api.aar" \
    https://repo.maven.apache.org/maven2/io/github/libxposed/api/102.0.0/api-102.0.0.aar
  python3 - "$TOOLCHAIN" <<'PY'
import sys, zipfile
tc = sys.argv[1]
with zipfile.ZipFile(tc + "/libxposed-api.aar") as z:
    open(tc + "/libxposed-classes.jar", "wb").write(z.read("classes.jar"))
PY
fi

# 3. Resources + manifest.
"$BT/aapt2" compile --dir app/src/main/res -o "$WORK/res.zip"
# aapt2 wants a package attribute; AGP injects it from the namespace,
# so add it to a build-time copy and keep the source manifest clean.
sed 's|<manifest |<manifest package="io.github.heisenbergserein.xiaoaiinline" |' \
  app/src/main/AndroidManifest.xml > "$WORK/AndroidManifest.xml"
"$BT/aapt2" link -o "$WORK/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest "$WORK/AndroidManifest.xml" \
  --min-sdk-version 29 --target-sdk-version 34 \
  --version-code 7 --version-name 0.7.0 \
  "$WORK/res.zip"

# 4. Compile Java (libxposed is compileOnly, not packaged).
"$JAVA_HOME/bin/javac" -encoding UTF-8 -cp "$ANDROID_JAR:$TOOLCHAIN/libxposed-classes.jar" \
  -d "$WORK/classes" \
  app/src/main/java/io/github/heisenbergserein/xiaoaiinline/*.java

# 5. Dex.
"$BT/d8" --lib "$ANDROID_JAR" --min-api 29 --output "$WORK/dex" \
  $(find "$WORK/classes" -name '*.class')

# 6. Add dex + META-INF/xposed config to the APK.
python3 - "$WORK" <<'PY'
import os, sys, zipfile
work = sys.argv[1]
with zipfile.ZipFile(work + "/unsigned.apk", "a",
                     zipfile.ZIP_DEFLATED) as apk:
    apk.write(work + "/dex/classes.dex", "classes.dex")
    base = "app/src/main/resources/META-INF/xposed"
    for name in sorted(os.listdir(base)):
        apk.write(os.path.join(base, name), "META-INF/xposed/" + name)
PY

# 7. Align + sign with a local debug key (generated once).
"$BT/zipalign" -f -p 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"
if [ ! -f "$TOOLCHAIN/debug.keystore" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$TOOLCHAIN/debug.keystore" \
    -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$TOOLCHAIN/debug.keystore" \
  --ks-pass pass:android --key-pass pass:android \
  --out ../XiaoAiInlinePinyin-debug.apk "$WORK/aligned.apk"
"$BT/apksigner" verify ../XiaoAiInlinePinyin-debug.apk
echo "APK: $(cd .. && pwd)/XiaoAiInlinePinyin-debug.apk"
