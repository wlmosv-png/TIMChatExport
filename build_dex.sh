#!/bin/sh
# 第 1 段：javac + d8 → build/dex/classes.dex（在 Linux 环境运行）
#
# 依赖（用环境变量指定，或放进 tools/ 目录）：
#   ANDROID_JAR   Android SDK 的 android.jar
#   LIBXPOSED_JAR libxposed-api-102.jar
#   D8_JAR        Android build-tools 的 d8.jar（如 android-16/lib/d8.jar）
set -eu
ROOT=$(cd "$(dirname "$0")" && pwd)
SRC=$ROOT/src/app/src/main
WORK=$ROOT/build
ANDROID_JAR=${ANDROID_JAR:-$ROOT/tools/android.jar}
LIBXPOSED=${LIBXPOSED_JAR:-$ROOT/tools/libxposed-api-102.jar}
D8=${D8_JAR:-$ROOT/tools/d8.jar}

for f in "$ANDROID_JAR" "$LIBXPOSED" "$D8"; do
  [ -f "$f" ] || { echo "FATAL: 缺少 $f（用 ANDROID_JAR / LIBXPOSED_JAR / D8_JAR 指定）"; exit 1; }
done

rm -rf "$WORK/cls" "$WORK/dex"
mkdir -p "$WORK/cls" "$WORK/dex"

find "$SRC/java" -name '*.java' > "$WORK/files.txt"
echo "源文件数: $(wc -l < "$WORK/files.txt")"
javac --release 17 -encoding UTF-8 -nowarn -cp "$ANDROID_JAR:$LIBXPOSED" -d "$WORK/cls" @"$WORK/files.txt"
echo "class 数: $(find "$WORK/cls" -name '*.class' | wc -l)"

find "$WORK/cls" -name '*.class' > "$WORK/cls.txt"
java -cp "$D8" com.android.tools.r8.D8 --release --min-api 26 \
  --lib "$ANDROID_JAR" --lib "$LIBXPOSED" \
  --output "$WORK/dex" @"$WORK/cls.txt" 2>&1 | grep -viE '^warning' || true
ls -la "$WORK/dex/classes.dex"
echo DEX_OK
