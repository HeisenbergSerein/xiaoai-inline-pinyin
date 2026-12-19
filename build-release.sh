#!/usr/bin/env bash
# Build the release-signed APK with the workspace-local toolchain.
# Signing key lives outside the repo: ../release.keystore with its
# password in ../release-keystore-password.txt (both chmod 600,
# never committed). Same offline pipeline as build.sh, release key.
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

# 2. Resources + manifest (libxposed classes.jar fetched by build.sh).
"$BT/aapt2" compile --dir app/src/main/res -o "$WORK/res.zip"
sed 's|<manifest |<manifest package="io.github.heisenbergserein.xiaoaiinline" |' \
  app/src/main/AndroidManifest.xml > "$WORK/AndroidManifest.xml"
"$BT/aapt2" link -o "$WORK/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest "$WORK/AndroidManifest.xml" \
  --min-sdk-version 29 --target-sdk-version 34 \
  --version-code 7 --version-name 0.7.0 \
  "$WORK/res.zip"

# 3. Compile Java (libxposed is compileOnly, not packaged).
"$JAVA_HOME/bin/javac" -encoding UTF-8 -cp "$ANDROID_JAR:$TOOLCHAIN/libxposed-classes.jar" \
  -d "$WORK/classes" \
  app/src/main/java/io/github/heisenbergserein/xiaoaiinline/*.java

# 4. Dex.
"$BT/d8" --lib "$ANDROID_JAR" --min-api 29 --output "$WORK/dex" \
  $(find "$WORK/classes" -name '*.class')

# 5. Add dex + META-INF/xposed config to the APK.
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

# 6. Align + sign with the release key (password read from file).
"$BT/zipalign" -f -p 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"
"$BT/apksigner" sign --ks ../release.keystore --ks-key-alias release \
  --ks-pass file:../release-keystore-password.txt \
  --key-pass file:../release-keystore-password.txt \
  --out ../XiaoAiInlinePinyin-release.apk "$WORK/aligned.apk"
"$BT/apksigner" verify --verbose ../XiaoAiInlinePinyin-release.apk
echo "APK: $(cd .. && pwd)/XiaoAiInlinePinyin-release.apk"
