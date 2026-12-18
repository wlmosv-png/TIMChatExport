#!/system/bin/sh
# 第 2 段（Android 环境）：aapt2 编译 res + link → build/res.apk
#
# 依赖（环境变量指定，或放进 tools/）：
#   AAPT2          aapt2 可执行文件（需 aarch64 Android 版）
#   AAPT2_LIB      aapt2 的依赖库目录
#   ANDROID_JAR    android.jar
set -eu
ROOT=$(cd "$(dirname "$0")" && pwd)
A=${AAPT2:-/data/local/tmp/eta/aapt2run/bin/aapt2}
export LD_LIBRARY_PATH=${AAPT2_LIB:-/data/local/tmp/eta/aapt2run/lib}
SRC=$ROOT/src/app/src/main
W=$ROOT/build
AJ=${ANDROID_JAR:-/data/local/tmp/eta/android.jar}

mkdir -p "$W"
rm -f "$W/flat.zip" "$W/res.apk"

"$A" compile --dir "$SRC/res" -o "$W/flat.zip"
"$A" link -o "$W/res.apk" -I "$AJ" \
  --manifest "$SRC/AndroidManifest.xml" \
  --min-sdk-version 26 --target-sdk-version 35 \
  --version-code "$(grep '^versionCode=' "$SRC/resources/META-INF/xposed/module.prop" | cut -d= -f2)" \
  --version-name "$(grep '^version=' "$SRC/resources/META-INF/xposed/module.prop" | cut -d= -f2)" \
  "$W/flat.zip"
ls -la "$W/res.apk"
echo RES_OK
