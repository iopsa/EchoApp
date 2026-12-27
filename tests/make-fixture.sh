#!/bin/bash
# Rebuild sample-unsigned.apk from sample/ with aapt2 (stage 7 fixture:
# launcher icon PNGs in mipmap densities + INTERNET/CAMERA/RECORD_AUDIO).
set -e
cd "$(dirname "$0")"
AAPT2=$HOME/workspace/tools/android-15/aapt2
ANDROID_JAR=$HOME/workspace/tools/android-sdk/platforms/android-35/android.jar
rm -rf sample-compiled && mkdir sample-compiled
$AAPT2 compile --dir sample/res -o sample-compiled/res.zip
$AAPT2 link -o sample-unsigned.apk -I "$ANDROID_JAR" \
  --manifest sample/AndroidManifest.xml sample-compiled/res.zip --emit-ids sample-ids.txt
echo "sample-unsigned.apk rebuilt"
# Stage 9: add multi-ABI native libs (stored) for native-hooks mode tests.
python3 - << 'PY'
import zipfile
libs = {
    "lib/arm64-v8a/libsample.so": b"\x7fELF-arm64-sample-lib",
    "lib/armeabi-v7a/libsample.so": b"\x7fELF-armv7-sample-lib",
    "lib/x86_64/libsample.so": b"\x7fELF-x86_64-sample-lib",
}
with zipfile.ZipFile("sample-unsigned.apk", "a", zipfile.ZIP_STORED) as z:
    existing = set(z.namelist())
    for name, data in libs.items():
        if name not in existing:
            z.writestr(name, data)
print("multi-ABI libs added")
PY

# Stage 12: adaptive-icon fixture + split fixture.
rm -rf adaptive-compiled split-compiled && mkdir adaptive-compiled split-compiled
$AAPT2 compile --dir sample-adaptive/res -o adaptive-compiled/res.zip
$AAPT2 link -o sample-adaptive-unsigned.apk -I "$ANDROID_JAR" \
  --manifest sample-adaptive/AndroidManifest.xml adaptive-compiled/res.zip
$AAPT2 compile --dir sample-split/res -o split-compiled/res.zip
$AAPT2 link -o sample-split-unsigned.apk -I "$ANDROID_JAR" \
  --manifest sample-split/AndroidManifest.xml split-compiled/res.zip --stable-ids sample-ids.txt
echo "adaptive + split fixtures rebuilt"
# Stage 15: split native libs (one duplicate of base, split must win merge).
python3 - << 'PY2'
import zipfile
libs = {
    "lib/arm64-v8a/libsplit.so": b"\x7fELF-arm64-split-lib",
    "lib/arm64-v8a/libsample.so": b"\x7fELF-arm64-split-wins",
}
with zipfile.ZipFile("sample-split-unsigned.apk", "a", zipfile.ZIP_STORED) as z:
    existing = set(z.namelist())
    for name, data in libs.items():
        if name not in existing:
            z.writestr(name, data)
print("split libs added")
PY2

# Stage 22: obfuscated icon names + monochrome fixture.
rm -rf obfuscated-compiled && mkdir obfuscated-compiled
$AAPT2 compile --dir sample-obfuscated/res -o obfuscated-compiled/res.zip
$AAPT2 link -o sample-obfuscated-unsigned.apk -I "$ANDROID_JAR" \
  --manifest sample-obfuscated/AndroidManifest.xml obfuscated-compiled/res.zip
echo "obfuscated fixture rebuilt"

# Stage 29: unsupported icon forms (inset, layer-list gradient, alias).
for name in icon-inset icon-gradient icon-alias; do
  rm -rf "$name-compiled" && mkdir "$name-compiled"
  $AAPT2 compile --dir "sample-$name/res" -o "$name-compiled/res.zip"
  $AAPT2 link -o "sample-$name-unsigned.apk" -I "$ANDROID_JAR" \
    --manifest "sample-$name/AndroidManifest.xml" "$name-compiled/res.zip"
done
echo "icon-form fixtures rebuilt"
