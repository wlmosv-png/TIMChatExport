#!/bin/sh
# 第 3 段（Linux 环境）：合包 + 4 字节对齐 + 签名 → build/timchat.apk
#
# 依赖：
#   APKSIGNER_JAR   apksigner.jar
#   KEYSTORE        签名 keystore  （默认 $ROOT/keystore.jks）
#   KEYSTORE_PASS   签名密码        （默认读 $ROOT/keystore.pass）
#   KEY_ALIAS       alias           （默认 timchat）
set -eu
ROOT=$(cd "$(dirname "$0")" && pwd)
SRC=$ROOT/src/app/src/main
WORK=$ROOT/build
REPACK=$WORK/repack
AS=${APKSIGNER_JAR:-/workspace/BB/tools/libs/android-16/lib/apksigner.jar}
KS=${KEYSTORE:-$ROOT/keystore.jks}
KSP=${KEYSTORE_PASS:-$(cat "$ROOT/keystore.pass")}
ALIAS=${KEY_ALIAS:-timchat}

[ -f "$WORK/dex/classes.dex" ] || { echo "FATAL: 先跑 build_dex.sh"; exit 1; }
[ -f "$WORK/res.apk" ] || { echo "FATAL: 先跑 build_res.sh"; exit 1; }

rm -rf "$REPACK"
mkdir -p "$REPACK"
cd "$REPACK"
unzip -q "$WORK/res.apk"

cp "$WORK/dex/classes.dex" "$REPACK/classes.dex"

mkdir -p "$REPACK/META-INF/xposed" "$REPACK/assets"
cp "$SRC/resources/META-INF/xposed/java_init.list" "$REPACK/META-INF/xposed/java_init.list"
cp "$SRC/resources/META-INF/xposed/module.prop"    "$REPACK/META-INF/xposed/module.prop"
cp "$SRC/resources/META-INF/xposed/scope.list"     "$REPACK/META-INF/xposed/scope.list"
cp "$SRC/assets/xposed_init"                       "$REPACK/assets/xposed_init"

python3 - "$REPACK" "$WORK/unsigned.apk" "$WORK/aligned.apk" <<'PYEOF'
import os, sys, struct, zipfile, zlib

src, out_unsigned, out = sys.argv[1], sys.argv[2], sys.argv[3]
ALIGN = 4
FORCE_STORED = {"resources.arsc", "classes.dex", "AndroidManifest.xml"}

items = []
for root, _, files in os.walk(src):
    for f in sorted(files):
        p = os.path.join(root, f)
        rel = os.path.relpath(p, src).replace(os.sep, "/")
        items.append((rel, open(p, "rb").read()))
items.sort(key=lambda x: x[0])

def align_extra(base, a):
    if base % a == 0:
        return b""
    n = (-(base + 4)) % a
    blob = struct.pack("<HH", 0xFFFF, n) + b"\x00" * n
    return blob if (base + len(blob)) % a == 0 else b""

with open(out, "wb") as f:
    central = []
    for name, data in items:
        ct = zipfile.ZIP_STORED if name in FORCE_STORED else zipfile.ZIP_DEFLATED
        if ct == zipfile.ZIP_DEFLATED:
            co = zlib.compressobj(6, zlib.DEFLATED, -15)
            raw = co.compress(data) + co.flush()
        else:
            raw = data
        crc = zlib.crc32(data) & 0xFFFFFFFF
        nameb = name.encode("utf-8")
        base = f.tell() + 30 + len(nameb)
        extra = align_extra(base, ALIGN) if ct == zipfile.ZIP_STORED else b""
        off = f.tell()
        f.write(struct.pack("<IHHHHHIIIHH", 0x04034b50, 20, 0, ct, 0, 0,
                            crc, len(raw), len(data), len(nameb), len(extra)))
        f.write(nameb); f.write(extra); f.write(raw)
        central.append((nameb, ct, crc, len(raw), len(data), off, extra))

    cd_off = f.tell()
    for nameb, ct, crc, csize, usize, off, extra in central:
        f.write(struct.pack("<IHHHHHHIIIHHHHHII", 0x02014b50, 20, 20, 0, ct, 0, 0,
                            crc, csize, usize, len(nameb), len(extra), 0, 0, 0, 0, off))
        f.write(nameb); f.write(extra)
    cd_size = f.tell() - cd_off
    f.write(struct.pack("<IHHHHIIH", 0x06054b50, 0, 0, len(central), len(central), cd_size, cd_off, 0))
print("packed+aligned", os.path.getsize(out), "B")
PYEOF

java -jar "$AS" sign --ks "$KS" --ks-pass "pass:$KSP" --key-pass "pass:$KSP" \
  --ks-key-alias "$ALIAS" --min-sdk-version 26 \
  --out "$WORK/timchat.apk" "$WORK/aligned.apk" 2>&1 | grep -viE '^WARNING|native-access' || true

java -jar "$AS" verify --print-certs "$WORK/timchat.apk" 2>&1 | grep -E 'SHA-256|DN:' || true
ls -la "$WORK/timchat.apk"
sha256sum "$WORK/timchat.apk"
echo PACK_OK
