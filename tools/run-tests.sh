#!/usr/bin/env bash
# Compile and run the pure-logic unit tests on a desktop JVM.
set -euo pipefail
cd "$(dirname "$0")/.."
TOOLCHAIN="$(cd ../toolchain && pwd)"
ANDROID_JAR="$TOOLCHAIN/android-sdk/platforms/android-34/android.jar"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
"$TOOLCHAIN/jdk/bin/javac" -encoding UTF-8 -cp "$ANDROID_JAR" -d "$OUT" \
  app/src/main/java/io/github/heisenbergserein/xiaoaiinline/PinyinLogic.java \
  app/src/test/java/io/github/heisenbergserein/xiaoaiinline/PinyinLogicTest.java
"$TOOLCHAIN/jdk/bin/java" -cp "$OUT" \
  io.github.heisenbergserein.xiaoaiinline.PinyinLogicTest
