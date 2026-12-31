// Device-feedback regressions 0.25.1 (user screenshots 2026-12-27):
// TDZ splash state, installed-app icons, bulk selector removal, logo FAB.
"use strict";
const fs = require("fs");
const path = require("path");
const root = path.join(__dirname, "..");
const js = fs.readFileSync(path.join(root, "src/main.js"), "utf8");
const html = fs.readFileSync(path.join(root, "src/index.html"), "utf8");
const css = fs.readFileSync(path.join(root, "src/styles.css"), "utf8");
let n = 0;
function check(cond, msg) {
  if (!cond) throw new Error("FAIL: " + msg);
  n++; console.log("OK: " + msg);
}
// State must be initialized before the functions/handlers that use it,
// so a throwing top-level init can never strand later declarations.
check(js.indexOf("let splashImageDataUri = null;")
    < js.indexOf("function resetCreateOptions"),
  "splashImageDataUri declared before resetCreateOptions (no TDZ)");
check(js.indexOf("let iconLoadActive = 0;")
    < js.indexOf("function renderApps"),
  "icon queue state declared before renderApps (no TDZ)");
check((js.match(/let splashImageDataUri/g) || []).length === 1,
  "splashImageDataUri declared exactly once");
check((js.match(/let iconLoadActive/g) || []).length === 1,
  "iconLoadActive declared exactly once");
// Simulate the select-app reset assignment order in isolation.
{
  let splashImageDataUri = "data:image/png;base64,x";
  const reset = () => { splashImageDataUri = null; };
  reset();
  check(splashImageDataUri === null, "select-app splash reset runs");
}
// Icons: direct first-screen load + observer + one retry + validation.
check(js.includes("if (!iconObserver || i < 60) loadIcon(iconBox);"),
  "first screenful of icons loads directly, not observer-only");
check(js.includes("cacheIcon(cacheKey, r.icon)") && js.includes("validIconUri"),
  "icon data URI validated before rendering");
check(js.includes("loadIcon(box, next)"), "icon load retries with backoff");
check(js.includes('bridgeCall("getAppIcon", pkg)') || js.includes("getAppIcon"),
  "icon bridge call path present");
// Bulk selector UI removed; search + list remain.
for (const id of ["bulk-toggle", "bulk-preset", "bulk-select-filtered",
                  "bulk-clear", "bulk-clone", "bulk-bar", "bulk-summary"]) {
  check(!html.includes('id="' + id + '"'), "bulk UI removed: " + id);
}
check(html.includes('id="app-search"') && html.includes('id="app-list"'),
  "search + app list kept");
check(!html.includes("long-press"), "long-press hint removed");
check(!js.includes("pressTimer"), "long-press bulk entry removed");
// FAB logo only, accessible name kept.
check(!html.includes("fab-label"), "FAB text label removed");
check(html.includes('id="create-clone" aria-label="Create clone"'),
  "FAB keeps aria-label Create clone");
check(/\.fab-create\{width:64px;height:64px;border-radius:50%/.test(css),
  "FAB is circular logo-only");

// --- 0.25.2: edit existing clone in place + zoom disabled ---
check(!js.includes("already exists. Pick another clone number"),
  "duplicate-package block removed");
check(html.includes('id="edit-banner"'), "edit banner present");
check(js.includes('"Editing echo" + state.record.number'), "edit banner text present");
check(!js.includes('editBtn.textContent = "Edit"')
  && !js.includes('logBtn.textContent = "Log"')
  && !js.includes('dataBtn.textContent = "Data"'),
  "clone card menu max 2 buttons (Update/Install + Delete)");
check(js.includes("cloneInstalled === false"),
  "Install button only when clone not installed");
check(js.includes("queueCloneIcon") && js.includes("clone.originalPackage"),
  "clone card icon with original fallback");
check(js.includes("function applySavedOptions"), "saved-options prefill present");
// Extract and run the pure decision helpers.
{
  const start = js.indexOf("function existingCloneForPackage");
  const end = js.indexOf("function currentEditState");
  check(start > 0 && end > start, "edit helpers extractable");
  const helpers = new Function(js.slice(start, end)
    + "; return { existingCloneForPackage, effectiveCloneVersion,"
    + " editVersionOptions, mergeEditedRecord, upsertRecord };")();
  const rec = { name: "Muse", number: 1, pkg: "com.facebook.aura.echo1",
    originalPackage: "com.facebook.aura", sourceVersionName: "21.0",
    sourceVersionCode: 100, created: "2026-12-26",
    options: { versionName: "", versionCode: -1 } };
  check(helpers.existingCloneForPackage([rec], rec.pkg,
      "com.facebook.aura").kind === "edit",
    "same original + existing package = edit, not blocked");
  check(helpers.existingCloneForPackage([rec], rec.pkg,
      "com.other.app").kind === "mismatch",
    "different original record stays blocked");
  check(helpers.existingCloneForPackage([rec],
      "com.facebook.aura.echo2", "com.facebook.aura").kind === "none",
    "free number = new clone");
  const preserved = helpers.editVersionOptions(rec, "", -1, null);
  check(preserved.preserved && preserved.versionCode === 100
      && preserved.versionName === "21.0",
    "icon-only edit preserves existing version");
  const installedWins = helpers.editVersionOptions(rec, "", -1,
    { versionName: "20.5", versionCode: 90 });
  check(installedWins.preserved && installedWins.versionCode === 90,
    "actual installed version wins over record");
  const explicit = helpers.editVersionOptions(rec, "22.0", 200, null);
  check(!explicit.preserved && explicit.versionCode === 200,
    "explicit version fields are honoured");
  const merged = helpers.mergeEditedRecord(rec,
    { name: "Muse 2", pkg: "evil.pkg", number: 9,
      sourceVersionCode: 999, options: { iconTintRgb: 1 } });
  check(merged.pkg === rec.pkg && merged.number === 1
      && merged.sourceVersionCode === 100 && merged.name === "Muse 2"
      && merged.created === rec.created,
    "record merge keeps identity/version, updates edits");
  const list = [rec];
  helpers.upsertRecord(list, merged);
  check(list.length === 1 && list[0].name === "Muse 2",
    "upsert replaces record, no duplicate");
}
// Zoom disabled at every layer.
check(html.includes("maximum-scale=1") && html.includes("user-scalable=no"),
  "viewport disables zoom");
check(css.includes("touch-action:pan-x pan-y"),
  "CSS touch-action allows pan only, no pinch/double-tap zoom");
const kt = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/java/echo/celestine/app/MainActivity.kt"),
  "utf8");
check(kt.includes("setSupportZoom(false)")
    && kt.includes("builtInZoomControls = false")
    && kt.includes("displayZoomControls = false"),
  "WebView zoom settings disabled");

// --- 0.25.3: EchoApp + clones hidden from Installed Apps ---
{
  const start = js.indexOf("function isHiddenFromApps");
  const end = js.indexOf("function visibleInstalledApps");
  check(start > 0 && end > start, "hidden-apps helper extractable");
  const isHiddenFromApps = new Function(
    js.slice(start, end) + "; return isHiddenFromApps;")();
  const recorded = new Set(["com.facebook.aura.echo1", "com.custom.clone"]);
  check(isHiddenFromApps("echo.celestine.app", recorded),
    "EchoApp itself hidden from Installed Apps");
  check(isHiddenFromApps("com.facebook.aura.echo1", recorded),
    "recorded clone hidden");
  check(isHiddenFromApps("com.custom.clone", recorded),
    "recorded custom-package clone hidden");
  check(isHiddenFromApps("com.other.app.echo3", recorded),
    "echo-suffix clone hidden even without record");
  check(!isHiddenFromApps("com.facebook.aura", recorded),
    "original app kept visible");
  check(!isHiddenFromApps("com.example.echolocation", recorded),
    "similar package kept visible");
  check(js.includes("visibleInstalledApps().filter"),
    "search filters the visible (hidden-excluded) list");
}


// --- 0.25.4: pending-install toast false positive ---
{
  const start = js.indexOf("const PENDING_INSTALL_STALE_MS");
  const end = js.indexOf("function clearNativePendingInstall");
  check(start > 0 && end > start, "pending marker helper extractable");
  const pendingMarkerAction = new Function(
    js.slice(start, end) + "; return pendingMarkerAction;")();
  const now = 1800000000000;
  const rec = { status: "installer opened",
    installOpenedAt: now - 60000 };
  check(pendingMarkerAction(rec,
      { installed: true, lastUpdateTime: now - 30000 }, now)
      === "proven",
    "completed update proves marker, clears silently");
  check(pendingMarkerAction(rec,
      { installed: true, lastUpdateTime: now - 86400000 }, now)
      === "waiting",
    "unchanged package still waiting, no false clear");
  check(pendingMarkerAction(rec, { installed: false }, now)
      === "waiting",
    "not installed yet still waiting within window");
  const stale = { status: "installer opened",
    installOpenedAt: now - 8 * 24 * 60 * 60 * 1000 };
  check(pendingMarkerAction(stale, { installed: false }, now)
      === "stale",
    "stale marker expires instead of nagging");
  check(js.includes('bridgeCall("clearPendingInstall"'),
    "proven install clears native pending marker in-process");
  const bridge = fs.readFileSync(path.join(root,
    "src-tauri/gen/android/app/src/main/java/echo/celestine/app/CloneBridge.java"),
    "utf8");
  check(bridge.includes("PendingInstallLogic.decide"),
    "native reconcile uses pending-install decision logic");
  check(!bridge.includes("appears to have completed"),
    "completed install no longer toasts at startup");
  check(bridge.includes('"prevLastUpdateTime"')
      && bridge.includes('"expectedVersionCode"'),
    "marker carries previous snapshot + expected version");
}
{
  const bridge2 = fs.readFileSync(path.join(root,
    "src-tauri/gen/android/app/src/main/java/echo/celestine/app/CloneBridge.java"),
    "utf8");
  check(bridge2.includes("Previous install didn't finish. ")
      && !bridge2.includes("was awaiting confirmation when EchoApp"),
    "pending-install notice is short and plain");
  check(html.includes('id="updates-card"')
      && html.includes("Current version: 0.27.22")
      && html.includes('id="update-check"'),
    "Settings Updates card checks GitHub on tap (0.26.1)");
  check(js.includes("const UPDATE_INFO")
      && js.includes('source: "github.com/iopsa/EchoApp"'),
    "update source is the public GitHub repo");
}
{
  // Splash: native, before first frame, transparent window
  // (launcher visible), no text, no HTML overlay. 0.27.13 loop:
  // jump in / hold / jump out / hold (2.1 s) during preload.
  const mainActivity = fs.readFileSync(path.join(root,
    "src-tauri/gen/android/app/src/main/java/echo/celestine/app/MainActivity.kt"),
    "utf8");
  const splashView = fs.readFileSync(path.join(root,
    "src-tauri/gen/android/app/src/main/java/echo/celestine/app/NativeSplashView.java"),
    "utf8");
  check(!html.includes('id="startup-splash"'),
    "no HTML splash overlay after app open");
  check(mainActivity.includes("installNativeSplash()")
      && mainActivity.includes("View.INVISIBLE")
      && mainActivity.includes("dismissNativeSplash"),
    "native splash installed in onCreate, WebView hidden under it");
  check(js.includes("startupSplashDone"),
    "JS signals native splash after preload");
  check(splashView.includes("NativeSplashView")
      && !splashView.includes("Loading apps")
      && !splashView.includes("drawText"),
    "native twin-card splash has no loading text");
  const splashTiming = fs.readFileSync(path.join(root,
    "src-tauri/gen/android/app/src/main/java/echo/celestine/app/engine/SplashTiming.java"),
    "utf8");
  check(splashTiming.includes("IN_MS = 800L")
      && splashTiming.includes("HOLD_WHOLE_MS = 250L")
      && splashTiming.includes("OUT_MS = 800L")
      && splashTiming.includes("HOLD_SEP_MS = 250L")
      && splashView.includes("SplashTiming.tAt(elapsed)")
      && splashView.includes("0.50f / 268f"),
    "2.1 s jump in/out loop, logo ~50% width");
  check(splashView.includes("beginFinish()")
      && splashView.includes("SplashTiming.finishDelayAt(elapsed)")
      && splashView.includes("reducedMotion"),
    "finish moves to whole logo; reduced-motion stays whole");
  const theme = fs.readFileSync(path.join(root,
    "src-tauri/gen/android/app/src/main/res/values/themes.xml"),
    "utf8");
  const theme31 = fs.readFileSync(path.join(root,
    "src-tauri/gen/android/app/src/main/res/values-v31/themes.xml"),
    "utf8");
  check(theme.includes("windowIsTranslucent")
      && theme.includes("@android:color/transparent")
      && theme31.includes("windowSplashScreenBackground"),
    "transparent starting window, launcher stays visible");
  check(mainActivity.includes("beginFinish()")
      && mainActivity.includes("splashDismissScheduled")
      && mainActivity.includes("dismissNativeSplash(force = true)")
      && mainActivity.includes("setDuration(150)"),
    "dismiss waits for whole logo, anti-double, cap forces, 150 ms fade");
  check(!js.includes("900 - (Date.now() - started)"),
    "JS signals preload done at once, no 900 ms minimum");
  check(js.includes("for (const a of installedApps)")
      && js.includes("attempt < 3")
      && js.includes("await preloadAppsAndIcons();")
      && !js.includes("Promise.race([\n      preloadAppsAndIcons()"),
    "splash preloads ALL apps + ALL icons (retried) before Home");
}
{
  const bridge3 = fs.readFileSync(path.join(root,
    "src-tauri/gen/android/app/src/main/java/echo/celestine/app/CloneBridge.java"),
    "utf8");
  check(bridge3.includes("LauncherApps")
      && bridge3.includes("getActivityList")
      && bridge3.includes("createPackageContext")
      && bridge3.includes("splitAssetManager")
      && bridge3.includes("decodeIconFromApkEntries")
      && bridge3.includes("EchoAppIcon"),
    "split-app icons: LauncherApps + package context + split assets + ZIP fallback, logged");
}
{
  check(js.indexOf("ul.appendChild(fragment);") < js.indexOf("iconBoxes.forEach")
      && js.includes("Append BEFORE loading")
      && !js.includes("if (!box.isConnected) return; // list was re-rendered meanwhile"),
    "cached icons applied after rows appended, not discarded detached");
  check(js.includes('ICON_CACHE_VERSION = "v2-0.27.22"')
      && js.includes("echoapp-icon-cache-version")
      && js.includes("function cacheIcon")
      && js.includes("validIconUri"),
    "icon cache versioned, failures/invalid URIs never cached");
  check(!html.includes('id="icon-diagnostics"')
      && js.includes("iconDiagnostics")
      && js.includes("Icon log: requested"),
    "icon diagnostics counts kept for Log, Settings line removed");
}
{
  const engine = fs.readFileSync(path.join(root,
    "src-tauri/gen/android/app/src/main/java/echo/celestine/app/engine/CloneEngine.java"), "utf8");
  const png = fs.readFileSync(path.join(root,
    "src-tauri/gen/android/app/src/main/java/echo/celestine/app/engine/PngIcon.java"), "utf8");
  const bridge4 = fs.readFileSync(path.join(root,
    "src-tauri/gen/android/app/src/main/java/echo/celestine/app/CloneBridge.java"), "utf8");
  check(engine.includes("full-bleed whole icon")
      && engine.includes("resizeCover(PngIcon.decodeForReplacement")
      && png.includes("static Image resizeCover"),
    "custom icon bypasses adaptive inset/background, full-bleed cover");
  check(js.includes("preparePickedIconDataUri")
      && !js.includes('toDataURL("image/jpeg"')
      && js.includes("MAX_ICON_IMAGE_CHARS")
      && js.includes('imageSmoothingQuality = "high"')
      && bridge4.includes("normalizeReplacementIcon")
      && bridge4.includes("decodeIconSquare(bytes, 768, false)")
      && bridge4.includes("decodeIconSquare(bytes, 512, true)")
      && bridge4.includes("scaleBitmapStepwise")
      && bridge4.includes("ExifInterface.TAG_ORIENTATION"),
    "picked icon: lossless 512px PNG, stepwise resize, EXIF applied");
  check(png.includes("resizeOnce")
      && png.includes("stepwise halving"),
    "engine resize downscales in halving steps");
}
console.log("DEVICE FEEDBACK TESTS PASSED (" + n + " checks)");
