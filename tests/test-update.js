// 0.26.1 in-app update: JS pure helpers extracted from src/main.js
// (version compare, asset pick, SHA256SUMS parse, URL validation)
// plus Settings-card wiring. Native UpdateLogic mirrors these rules
// and is covered by TestStage31.
"use strict";
const fs = require("fs");
const path = require("path");
const root = path.join(__dirname, "..");
const js = fs.readFileSync(path.join(root, "src/main.js"), "utf8");
const html = fs.readFileSync(path.join(root, "src/index.html"), "utf8");
let n = 0;
function check(cond, msg) {
  if (!cond) throw new Error("FAIL: " + msg);
  n++; console.log("OK: " + msg);
}
const start = js.indexOf("function parseVersionParts");
const end = js.indexOf("let updateState");
check(start > 0 && end > start, "update helpers extractable");
const h = new Function(js.slice(start, end)
  + "; return { parseVersionParts, compareVersions,"
  + " isReleaseApkName, isAllowedUpdateUrl, pickUpdateAssets,"
  + " parseSha256Sums, formatUpdateSize };")();

// Version compare.
check(h.compareVersions("0.26.1", "0.25.4") > 0, "0.26.1 > 0.25.4");
check(h.compareVersions("v0.26.1", "0.26.1") === 0, "v prefix equal");
check(h.compareVersions("0.26", "0.26.0") === 0, "missing patch = 0");
check(h.compareVersions("0.9.9", "0.10.0") < 0, "numeric, not lexical");
check(h.compareVersions("junk", "0.26.1") === null, "invalid -> null");
check(h.parseVersionParts("") === null, "empty rejected");
check(h.parseVersionParts("0.26.x") === null, "non-numeric rejected");

// Asset picking (only exact release shape + allowed URLs).
const dl = "https://github.com/iopsa/EchoApp/releases/download/v0.27.5/";
const picked = h.pickUpdateAssets([
  { name: "EchoApp-0.26.1-arm64-release.apk",
    url: "https://github.com/iopsa/EchoApp/releases/download/"
      + "v0.26.1/EchoApp-0.26.1-arm64-release.apk", size: 11000000 },
  { name: "EchoApp-0.27.5-arm64-release.apk",
    url: dl + "EchoApp-0.27.5-arm64-release.apk", size: 11100000 },
  { name: "EchoApp-0.99.0-arm64-debug.apk",
    url: dl + "EchoApp-0.99.0-arm64-debug.apk", size: 1 },
  { name: "SHA256SUMS", url: dl + "SHA256SUMS", size: 200 },
  { name: "EchoApp-9.9.9-arm64-release.apk",
    url: "https://evil.example/EchoApp-9.9.9-arm64-release.apk",
    size: 1 },
]);
check(picked.apk && picked.apk.name
    === "EchoApp-0.27.5-arm64-release.apk",
  "highest allowed release APK picked");
check(picked.sums && picked.sums.name === "SHA256SUMS",
  "SHA256SUMS picked");
check(h.pickUpdateAssets([]).apk === null, "empty assets -> no APK");
check(h.pickUpdateAssets(null).sums === null, "null assets safe");
check(!h.isReleaseApkName("EchoApp-0.26.1-arm64-debug.apk"),
  "debug name rejected");

// URL validation.
check(h.isAllowedUpdateUrl(dl + "EchoApp-0.27.5-arm64-release.apk",
    "EchoApp-0.27.5-arm64-release.apk"), "release URL allowed");
check(!h.isAllowedUpdateUrl(
    "http://github.com/iopsa/EchoApp/releases/download/v0.27.5/"
      + "EchoApp-0.27.5-arm64-release.apk",
    "EchoApp-0.27.5-arm64-release.apk"), "http rejected");
check(!h.isAllowedUpdateUrl(
    "https://github.com/other/EchoApp/releases/download/v0.27.5/"
      + "EchoApp-0.27.5-arm64-release.apk",
    "EchoApp-0.27.5-arm64-release.apk"), "other repo rejected");
check(!h.isAllowedUpdateUrl(dl + "EchoApp-0.27.5-arm64-release.apk?x=1",
    "EchoApp-0.27.5-arm64-release.apk"), "query rejected");

// SHA256SUMS parse.
const hash = "0123456789abcdef".repeat(4);
const sums = hash.toUpperCase()
  + "  EchoApp-0.27.5-arm64-release.apk\n"
  + hash + " *other.apk\n";
check(h.parseSha256Sums(sums, "EchoApp-0.27.5-arm64-release.apk")
    === hash, "checksum parsed + lowercased");
check(h.parseSha256Sums(sums, "EchoApp-0.28.0-arm64-release.apk")
    === null, "missing entry -> null");
check(h.parseSha256Sums("junk", "x.apk") === null,
  "malformed sums -> null");
check(h.formatUpdateSize(11088258) === " (10.6 MB)", "size formatted");

// Wiring: card, buttons, bridge calls, plain internet wording.
check(html.includes('id="update-check"')
    && html.includes('id="update-download"')
    && html.includes('id="update-notes"'),
  "Updates card has check/download/notes");
check(html.includes("Current version: 0.27.13"),
  "card shows current version 0.27.13");
check(html.includes("Internet is only used for updates from GitHub, when you tap Check."),
  "plain wording: internet only for update");
check(js.includes('bridgeCall("checkForUpdate")')
    && js.includes('bridgeCallP("downloadUpdate"'),
  "bridge update calls wired with real progress");
check(js.includes('currentVersion: "0.27.13"'), "JS version 0.27.13");
check(!js.includes("source: null"), "placeholder source removed");
const bridge = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/java/echo/celestine/app/CloneBridge.java"),
  "utf8");
check(bridge.includes("public void checkForUpdate")
    && bridge.includes("public void downloadUpdate"),
  "native update bridge methods present");
check(bridge.includes("Checksum mismatch"),
  "checksum mismatch aborts natively");
const manifest = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/AndroidManifest.xml"), "utf8");
check(manifest.includes(
    '<uses-permission android:name="android.permission.INTERNET" />'),
  "INTERNET permission declared");
check(!manifest.includes('tools:node="remove"'),
  "INTERNET no longer removed");

// 0.27.5: Atom feed (no REST rate limit) + download button states.
const css = fs.readFileSync(path.join(root, "src/styles.css"), "utf8");
check(css.includes("#update-download[hidden]{display:none!important}"),
  "hidden download button cannot be overridden by .primary display");
check(html.includes('id="update-download" hidden'),
  "download button hidden by default");
check(js.includes('btn.hidden = state !== "update-available"'),
  "download visible only in update-available state");
for (const st of ["idle", "checking", "up-to-date", "error",
    "update-available", "no-file"]) {
  check(js.includes('"' + st + '"'), "update UI state: " + st);
}
check(bridge.includes("UpdateLogic.RELEASES_ATOM")
    && !bridge.includes("LATEST_RELEASE_API"),
  "native check uses Atom feed, not rate-limited REST API");
// 0.27.5: self-update stuck at fake stage estimate + Stop button.
check(!js.includes("Stop after current") && !html.includes("Stop after current"),
  "stop button renamed to Stop");
check(html.includes('id="loading-stop" hidden>Stop<'), "Stop label in HTML");
check(css.includes("#loading-stop[hidden]{display:none!important}"),
  "hidden Stop cannot be overridden by .secondary display");
check(js.includes("stopActiveLoading") && js.includes("cancelOperation"),
  "Stop cancels overlay + native operation immediately");
check(bridge.includes("public void cancelOperation")
    && bridge.includes("installViaSession(one, callbackId, \"update\""),
  "native cancel + self-update installs via PackageInstaller session");
check(bridge.includes('progress(callbackId, pct,')
    && bridge.includes("Downloading… "),
  "native download reports real byte progress");
check(!js.includes('"Opening installer…"]);'),
  "no fake stage estimate for update download");
console.log("UPDATE TESTS PASSED (" + n + " checks)");
