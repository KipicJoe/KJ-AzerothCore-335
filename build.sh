#!/bin/bash
# KipicJoe 艾泽拉斯 APK 构建（无 Gradle / 无 Android Studio）
set -e
P=$(cd "$(dirname "$0")" && pwd)
T=/root/wow/apk/tools
BT="$T/android-14"
ANDROID_JAR="$T/android.jar"
OUT="$P/build"
PKG=com.kipicjoe.wow

QA="qemu-x86_64-static -L /usr/x86_64-linux-gnu"
AAPT2="$QA $BT/aapt2"
ZIPALIGN="$QA $BT/zipalign"
D8="java -cp $BT/lib/d8.jar com.android.tools.r8.D8"
APKSIGNER="java -jar $BT/lib/apksigner.jar"

rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex"

echo "=== 1/6 编译资源（无 res 时跳过）==="
if [ -d "$P/res" ] && [ -n "$(find "$P/res" -name '*.xml' -o -name '*.png' 2>/dev/null)" ]; then
  $AAPT2 compile --dir "$P/res" -o "$OUT/res.zip"
  RES_ARG="-R $OUT/res.zip"
  echo "  资源已编译"
else
  RES_ARG=""
  echo "  无资源，跳过"
fi

echo "=== 2/6 aapt2 link ==="
$AAPT2 link \
    --java "$OUT/gen" \
  -I "$ANDROID_JAR" \
  --manifest "$P/AndroidManifest.xml" \
  $RES_ARG \
  -o "$OUT/base.apk" \
  --auto-add-overlay
echo "  base.apk: $(stat -c%s "$OUT/base.apk") bytes"

echo "=== 3/6 javac ==="
javac -source 8 -target 8 \
  -classpath "$ANDROID_JAR" \
  -encoding UTF-8 \
  -d "$OUT/classes" \
  $(find "$P/src" -name "*.java") $(find "$OUT/gen" -name "*.java" 2>/dev/null)
echo "  $(find "$OUT/classes" -name '*.class' | wc -l) 个 class"

echo "=== 4/6 d8（注意：非 static 嵌套类必崩，代码里全是 static）==="
$D8 --min-api 24 --lib "$ANDROID_JAR" \
  --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')
echo "  classes.dex: $(stat -c%s "$OUT/dex/classes.dex") bytes"

echo "=== 5/6 组装 ==="
python3 - "$OUT" "$P" <<'PY'
import sys, os, zipfile, shutil
out, proj = sys.argv[1], sys.argv[2]
shutil.copyfile(os.path.join(out,'base.apk'), os.path.join(out,'unsigned.apk'))
with zipfile.ZipFile(os.path.join(out,'unsigned.apk'), 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(os.path.join(out,'dex','classes.dex'), 'classes.dex')
    root = os.path.join(proj,'assets')
    n = 0
    for dp, _, fs in os.walk(root):
        for f in fs:
            full = os.path.join(dp, f)
            rel = 'assets/' + os.path.relpath(full, root)
            # env.zip 是 59MB 的 rootfs 数据包，必须不压缩（ZIP_STORED）。
            # 被 deflate 压过的 asset 拿不到 openFd()，只能走 AssetManager
            # 的解压流；真机上取流/内存出问题就表现为一句"解压失败"。
            # 存成 STORED 后 ProotLauncher 用 openFd + FileInputStream 直接
            # 读文件描述符，内存占用是常数，还能被 zipalign 对齐。
            if f == 'env.zip':
                z.write(full, rel, compress_type=zipfile.ZIP_STORED)
            else:
                z.write(full, rel)
            n += 1
    print(f"  assets: {n} 个文件")
    # lib/ 必须原样塞进去且不压缩（ZIP_STORED），否则 Android 的
    # extractNativeLibs 拒绝解压，nativeLibraryDir 里不会有可执行文件。
    ld = os.path.join(proj, 'lib')
    m = 0
    if os.path.isdir(ld):
        for dp, _, fs in os.walk(ld):
            for f in fs:
                full = os.path.join(dp, f)
                z.write(full, os.path.relpath(full, proj), compress_type=zipfile.ZIP_STORED)
                m += 1
    print(f"  lib: {m} 个文件（STORED）")
PY
echo "  unsigned.apk: $(stat -c%s "$OUT/unsigned.apk") bytes"

echo "=== 6/6 对齐 + 签名 ==="
$ZIPALIGN -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
if [ ! -f "$P/keystore.jks" ]; then
  keytool -genkeypair -keystore "$P/keystore.jks" -alias app \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass kipicjoe -keypass kipicjoe \
    -dname "CN=KipicJoe, OU=WoW, O=KipicJoe, L=CN, S=CN, C=CN" 2>/dev/null
  echo "  keystore 已生成"
fi
$APKSIGNER sign \
  --ks "$P/keystore.jks" --ks-pass pass:kipicjoe --key-pass pass:kipicjoe \
  --ks-key-alias app --min-sdk-version 24 \
  --out "$P/app.apk" "$OUT/aligned.apk"
echo "  app.apk: $(stat -c%s "$P/app.apk") bytes"

echo ""
echo "=== 校验 ==="
$AAPT2 dump badging "$P/app.apk" 2>/dev/null | head -4 | sed 's/^/  /'
$APKSIGNER verify --print-certs "$P/app.apk" 2>/dev/null | head -3 | sed 's/^/  /'
echo ""
echo "构建完成: $P/app.apk"
