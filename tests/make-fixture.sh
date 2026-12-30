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

# Stage 32 (0.27.8): manifest-identity fixture + DEX hex fixtures.
rm -rf identity-compiled && mkdir identity-compiled
$AAPT2 compile --dir sample-identity/res -o identity-compiled/res.zip
$AAPT2 link -o sample-identity-unsigned.apk -I "$ANDROID_JAR" \
  --manifest sample-identity/AndroidManifest.xml identity-compiled/res.zip
python3 - << 'PY3'
import struct, zipfile, hashlib, zlib
def make_dex(valid=True):
    data = bytearray(256)
    data[0:8] = b"dex\n035\x00" if valid else b"notadex\x00"
    struct.pack_into("<I", data, 32, len(data))   # file_size
    struct.pack_into("<I", data, 36, 112)          # header_size
    struct.pack_into("<I", data, 40, 0x12345678)   # endian_tag
    data[112:116] = bytes.fromhex("deadbeef")
    if valid:
        data[12:32] = hashlib.sha1(bytes(data[32:])).digest()
        struct.pack_into("<I", data, 8, zlib.adler32(bytes(data[12:])))
    return bytes(data)
with zipfile.ZipFile("sample-identity-unsigned.apk", "a",
                     zipfile.ZIP_STORED) as z:
    existing = set(z.namelist())
    for name, data in {"classes.dex": make_dex(True),
                       "classes2.dex": make_dex(False)}.items():
        if name not in existing:
            z.writestr(name, data)
print("identity fixture rebuilt")
PY3

# Stage 33 (0.27.9): Twitter-like split custom-icon fixture.
# Base: adaptive icon (inset foreground + monochrome), obfuscated
# resource names, tiny legacy stub mipmaps. Density split: no icon
# in its manifest, xxhdpi/xxxhdpi icon configs in its own table.
rm -rf twitlike-compiled twitlike-split-compiled && mkdir twitlike-compiled twitlike-split-compiled
$AAPT2 compile --dir sample-twitlike/res -o twitlike-compiled/res.zip
$AAPT2 link -o sample-twitlike-unsigned.apk -I "$ANDROID_JAR" \
  --manifest sample-twitlike/AndroidManifest.xml twitlike-compiled/res.zip --emit-ids twitlike-ids.txt
$AAPT2 compile --dir sample-twitlike-split/res -o twitlike-split-compiled/res.zip
$AAPT2 link -o sample-twitlike-split-unsigned.apk -I "$ANDROID_JAR" \
  --manifest sample-twitlike-split/AndroidManifest.xml twitlike-split-compiled/res.zip --stable-ids twitlike-ids.txt
echo "twitlike split fixtures rebuilt"
