// Export log: Settings button writes
// Documents/EchoApp/EchoApp-<date>.log (0.27.18, was file.log),
// removing previous EchoApp-*.log so logs never pile up.
// Content is whitelisted, no secrets.
"use strict";
const fs = require("fs");
const path = require("path");
const root = path.join(__dirname, "..");
const js = fs.readFileSync(path.join(root, "src/main.js"), "utf8");
const html = fs.readFileSync(path.join(root, "src/index.html"), "utf8");
const bridge = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/java/echo/celestine/app/CloneBridge.java"), "utf8");
const manifest = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/AndroidManifest.xml"), "utf8");
let n = 0;
function check(cond, msg) {
  if (!cond) throw new Error("FAIL: " + msg);
  n++; console.log("OK: " + msg);
}
// Extract and run the pure builder.
const begin = js.indexOf("// EXPORT_LOG_BEGIN");
const end = js.indexOf("// EXPORT_LOG_END");
check(begin >= 0 && end > begin, "export log builder extractable");
const buildExportLogText = new Function(
  js.slice(begin, end) + "\nreturn buildExportLogText;")();

// Empty log still produces a header file.
const empty = buildExportLogText([], "Icon log: none.",
  "2026-12-30T05:00:00.000Z", "0.27.9");
check(empty.includes("EchoApp log")
  && empty.includes("EchoApp version: 0.27.9")
  && empty.includes("Exported: 2026-12-30")
  && empty.includes("Android: __ANDROID_VERSION__")
  && empty.includes("Clones: 0")
  && empty.includes("No clones saved yet."),
  "empty export still has full header");

// Clone header + icon/compat lines; secrets never included.
const rec = {
  name: "Twitard", number: 1, pkg: "com.twitter.android.echo1",
  originalPackage: "com.twitter.android",
  sourceVersionName: "12.54.3-prod.01", sourceVersionCode: 12540301,
  status: "install failed", splitCount: 5,
  splitNames: ["base", "config.xxhdpi"],
  created: "2026-12-30", updated: "2026-12-30",
  signerFingerprint: "AA:BB",
  lastFailure: "INSTALL_FAILED",
  options: { usePickedIcon: true, replacementIconDataUri: "data:image/png;base64,SECRETICON",
             preset: "balanced" },
  log: ["Custom icon: whole-icon fallback applied to 3 entries",
        "Compatibility: adaptive icon replaced",
        "password=hunter2", "token: abc123"],
};
const text = buildExportLogText([rec],
  "Icon log: requested 4, native ok 4.",
  "2026-12-30T05:00:00.000Z", "0.27.9");
check(text.includes("=== Twitard #1 ===")
  && text.includes("Clone package: com.twitter.android.echo1")
  && text.includes("Original package: com.twitter.android")
  && text.includes("Source version: 12.54.3-prod.01 (12540301)")
  && text.includes("Status: install failed")
  && text.includes("Split parts: 6")
  && text.includes("Custom icon: yes")
  && text.includes("whole-icon fallback")
  && text.includes("Compatibility: adaptive icon replaced")
  && text.includes("Signer fingerprint: AA:BB"),
  "clone header, split parts and icon lines present");
check(!text.includes("hunter2") && !text.includes("abc123")
  && !text.includes("SECRETICON") && !text.includes("data:image")
  && text.includes("[redacted]"),
  "no secrets or icon data URIs in export");

// UI wiring: one tap in Settings, exact path stated.
check(html.includes('id="log-export"')
  && html.includes("Export log")
  && html.includes("Documents/EchoApp/EchoApp-&lt;date&gt;.log"),
  "Settings Export log button with dated path");
check(js.includes('bridgeCall("exportLog", text)')
  && js.includes('"Log saved to " + (r.path'),
  "export handler + success toast with dated path");

// Native path logic: MediaStore RELATIVE_PATH on API 29+, exact
// name, previous export deleted (no file(1).log), legacy fallback
// only under maxSdkVersion 28 permission.
check(bridge.includes('"Documents/EchoApp"')
  && bridge.includes('"EchoApp-"')
  && bridge.includes('SimpleDateFormat("yyyy-MM-dd"')
  && bridge.includes("RELATIVE_PATH")
  && bridge.includes("resolver.delete(old")
  && bridge.includes("IS_PENDING"),
  "MediaStore writes dated EchoApp log, previous removed");
check(bridge.includes("DIRECTORY_DOCUMENTS")
  && manifest.includes("WRITE_EXTERNAL_STORAGE")
  && manifest.includes('android:maxSdkVersion="28"'),
  "legacy fallback permission capped at API 28");
check(manifest.includes("MANAGE_EXTERNAL_STORAGE"),
  "All-files access declared for Documents clone storage (0.27.18)");

console.log("EXPORT LOG TESTS PASSED (" + n + " checks)");
