#!/usr/bin/env python3
"""Stage 18/19 build-time verification for EchoApp APKs.

Asserts the native bridge is present and reachable by name in the dex
of BOTH debug and release (the device bug was window.LocalClone
missing), frontend assets are embedded in the native lib, and the
launcher icon entries exist. Usage: verify-apks.py APK [APK...]
"""
import re, sys, zipfile, pathlib

BRIDGE_METHODS = [
    "listInstalledApps","getAppIcon","selectInstalledApp","pickApk",
    "pickIcon","createClone","installClone","installedVersions",
    "installedPackageNames","signingKeyInfo","exportSigningKey",
    "importSigningKey","exportRecords","importRecords",
    "exportCloneBundle","importCloneBundle","finalizeBundleImport",
    "discardBundleImport","discardPendingBackupKey","cloneDataInfo","exportCloneData",
    "importCloneData","deleteCloneFiles","exportTextFile","importTextFile",
    "mirrorState","loadMirror","storageInfo","cleanupOrphans",
    "scanOrphanClones","clearKeyWarning","applyImportedBackupKey",
    "clearPendingInstall","checkForUpdate","downloadUpdate","cancelOperation",
    "useExportableKey","useDeviceKey","useSharedKey","canInstall","openInstallSettings",
    "startupSplashDone","exportLog","exportApp",
    "scanInstalledClones","openInstalledApp","extractCloneIcon",
    "migrateCloneFilesToDocuments","existingCloneFiles",
    "storageAccessGranted","requestStorageAccess",
]
REQUIRED_DEX = [
    b"Lecho/celestine/app/MainActivity;",
    b"Lecho/celestine/app/CloneBridge;",
    b"Lecho/celestine/app/TauriActivity;",
    b"Lecho/celestine/app/WryActivity;",
    b"onWebViewCreate", b"addJavascriptInterface", b"LocalClone",
] + [m.encode() for m in BRIDGE_METHODS]

# Stage 19: release force-closed on device while debug opened.
# R8 had renamed/stripped most AndroidX/Kotlin classes. These
# critical classes (startup, JNI, reflection, bridge) must exist
# BY NAME in every APK, and debug/release must agree.
CRITICAL_CLASSES = [
    "echo/celestine/app/MainActivity","echo/celestine/app/TauriActivity",
    "echo/celestine/app/WryActivity","echo/celestine/app/CloneBridge",
    "echo/celestine/app/InstallResultReceiver","echo/celestine/app/NativeSplashView",
    "echo/celestine/app/Rust",
    "echo/celestine/app/RustWebView","echo/celestine/app/RustWebViewClient",
    "echo/celestine/app/RustWebChromeClient","echo/celestine/app/Ipc",
    "app/tauri/plugin/PluginManager",
    "androidx/core/app/CoreComponentFactory",
    "androidx/core/content/FileProvider",
    "androidx/startup/InitializationProvider",
    "androidx/lifecycle/ProcessLifecycleOwner",
    "androidx/appcompat/app/AppCompatActivity",
    "androidx/activity/ComponentActivity",
    "kotlin/Unit","kotlin/jvm/internal/Intrinsics",
]
JNI_SYMBOLS = [
    "Java_echo_celestine_app_Rust_onCreate",
    "Java_echo_celestine_app_Rust_onFirstActivityCreate",
    "Java_echo_celestine_app_Rust_onFirstActivityCreateWry",
    "Java_echo_celestine_app_Rust_handleRequest",
    "Java_echo_celestine_app_Rust_ipc",
    "Java_app_tauri_plugin_PluginManager_handlePluginResponse",
    "Java_app_tauri_plugin_PluginManager_sendChannelData",
]
def critical_sets(apk):
    z = zipfile.ZipFile(apk); names = z.namelist()
    dex = b"".join(z.read(n) for n in names if re.match(r"classes\d*\.dex$", n))
    classes = {c for c in CRITICAL_CLASSES if ("L"+c+";").encode() in dex}
    so = z.read([n for n in names if n.endswith(".so")][0])
    jni = {s for s in JNI_SYMBOLS if s.encode() in so}
    # all exported Java_ symbols visible in dynstr
    all_jni = {m.decode() for m in re.findall(rb"Java_[A-Za-z0-9_]+", so)}
    return classes, jni, all_jni

def check(apk):
    z = zipfile.ZipFile(apk)
    names = z.namelist()
    dex = b"".join(z.read(n) for n in names if re.match(r"classes\d*\.dex$", n))
    assert dex, f"{apk}: no dex"
    missing = [s.decode() for s in REQUIRED_DEX if s not in dex]
    assert not missing, f"{apk}: dex missing {missing}"
    libs = [n for n in names if n.endswith(".so")]
    assert libs == ["lib/arm64-v8a/liblocalclone_lib.so"], f"{apk}: libs {libs}"
    so = z.read(libs[0])
    for marker in (b"index.html", b"styles.css", b"main.js"):
        assert marker in so, f"{apk}: frontend marker {marker} not in native lib"
    # 0.26.0: INTERNET present (update check/download only, on tap).
    manifest = z.read("AndroidManifest.xml")
    assert (b"android.permission.INTERNET" in manifest
            or "android.permission.INTERNET".encode("utf-16-le") in manifest), \
        f"{apk}: INTERNET permission missing"
    icons = [n for n in names if re.match(r"res/mipmap-[^/]+/ic_launcher(_round|_foreground)?\.png$", n)]
    assert len(icons) == 15, f"{apk}: {len(icons)} icon entries, expected 15"
    # 0.26.2 transparent user logo: APK icon bytes must equal source res icons
    res = pathlib.Path(__file__).resolve().parent.parent / "src-tauri/gen/android/app/src/main/res"
    for n in icons:
        m = re.match(r"res/mipmap-(\w+?)(?:-v\d+)?/(ic_launcher(?:_round|_foreground)?\.png)$", n)
        src = res / f"mipmap-{m.group(1)}" / m.group(2)
        assert z.read(n) == src.read_bytes(), f"{apk}: icon {n} != source {src}"
    # adaptive background must stay transparent (#00000000)
    bg = (res / "drawable/ic_launcher_background.xml").read_text()
    assert "#00000000" in bg, f"{apk}: adaptive icon background not transparent"
    # JS interface name in frontend must match native registration
    main_js = pathlib.Path(__file__).resolve().parent.parent / "src" / "main.js"
    assert "window.LocalClone" in main_js.read_text()
    print(f"OK {apk}: bridge+methods in dex, frontend embedded, 15 icons, arm64 lib, INTERNET present")

results = {}
for apk in sys.argv[1:]:
    check(apk)
    classes, jni, all_jni = critical_sets(apk)
    missing_c = sorted(set(CRITICAL_CLASSES) - classes)
    missing_j = sorted(set(JNI_SYMBOLS) - jni)
    assert not missing_c, f"{apk}: critical classes missing by name {missing_c}"
    assert not missing_j, f"{apk}: JNI symbols missing {missing_j}"
    results[apk] = (classes, all_jni)
    print(f"OK {apk}: {len(classes)}/{len(CRITICAL_CLASSES)} critical classes, "
          f"{len(all_jni)} Java_ JNI symbols")
if len(results) > 1:
    sets = list(results.values())
    assert all(s == sets[0] for s in sets), \
        "debug/release critical class or JNI symbol sets differ"
    print("OK debug/release critical class + JNI symbol sets identical")
print("APK VERIFICATION PASSED")
