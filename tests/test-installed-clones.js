// 0.27.17: installed-clone detection after EchoApp
// uninstall/reinstall. Extracts the real helpers from src/main.js.
// Run: node tests/test-installed-clones.js
"use strict";
const fs = require("fs");
const path = require("path");
const src = fs.readFileSync(
  path.join(__dirname, "..", "src", "main.js"), "utf8");
const html = fs.readFileSync(
  path.join(__dirname, "..", "src", "index.html"), "utf8");

function slice(from, to) {
  const a = src.indexOf(from);
  const b = src.indexOf(to, a);
  if (a < 0 || b < 0) throw new Error("slice not found: " + from);
  return src.slice(a, b);
}

let n = 0;
function check(cond, msg) {
  if (!cond) throw new Error("FAIL: " + msg);
  n++; console.log("OK: " + msg);
}

// --- Static wiring ---
check(src.includes('bridgeCall("scanInstalledClones")'),
  "UI calls bridge installed-clone scan");
check(src.includes('bridgeCall("openInstalledApp", c.pkg)'),
  "recovered card Open uses bridge launch");
check(src.includes("if (!load().length) offerInstalledCloneDetection(false)"),
  "Cloned Apps with no records offers detection");
check(src.includes("offerInstalledCloneDetection(false).then"),
  "startup offers detection before orphan-file rebuild");
check(html.includes('id="orphan-scan">Scan for clones'),
  "Settings manual scan button present");
check(src.includes("await offerInstalledCloneDetection(true)"),
  "manual scan ignores dismissal");
check(src.includes("dismissDetectedClones([removed.pkg])"),
  "deleting recovered record suppresses re-offer");
check(src.includes("deleteLearnedRuleIfOrphaned(removed.originalPackage, l)"),
  "delete still cleans learned config with last clone");
check(src.includes('bridgeCall("installedPackageNames")')
    && src.includes("while (used.has(echoPackage(origin, n))) n++"),
  "number allocation avoids installed clone packages");
check(src.includes("exportBtn.hidden = !(hasFiles || canRebuild)"),
  "Export app via files or note rebuild");
check(src.includes("Different signing key. Recreate this clone to")
    && src.includes("move it to the EchoApp shared key"),
  "signer mismatch explained on recovered card");

// --- Behaviour: real helpers with stub storage ---
const PKG_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;
const OPTION_WHITELIST = new Set(["preset","nativeHooksMode",
  "mergeSplits","iconBadgeNumber","usePickedIcon",
  "replacementIconDataUri","splashImageDataUri",
  "drawableReplacements","strippedImages"]);
let optionsTooLargeNotice = "";
let store = {};
function safeGet(key) { return key in store ? store[key] : null; }
function safeSet(key, value) { store[key] = value; return true; }

const api = {};
eval(slice("// CLONE_NOTE_BEGIN", "// CLONE_NOTE_END")
  + slice("function sanitizeRecord", "const load =")
  + slice("// INSTALLED_CLONES_BEGIN", "// INSTALLED_CLONES_END")
  + ";api.sanitizeRecord=sanitizeRecord;"
  + "api.parseEchoClonePackage=parseEchoClonePackage;"
  + "api.detectedCloneRecord=detectedCloneRecord;"
  + "api.planDetectedClones=planDetectedClones;"
  + "api.loadDismissedDetected=loadDismissedDetected;"
  + "api.dismissDetectedClones=dismissDetectedClones;");

// Suffix parsing / false positives.
check(api.parseEchoClonePackage("com.whatsapp.echo2").number === 2,
  "echo2 parses with number 2");
check(api.parseEchoClonePackage("com.whatsapp") === null,
  "original app not a clone");
check(api.parseEchoClonePackage("com.whatsapp.echo0") === null,
  "echo0 rejected");
check(api.parseEchoClonePackage("com.whatsapp.echo01") === null,
  "leading zero rejected");
check(api.parseEchoClonePackage("echo.celestine.app") === null,
  "EchoApp itself excluded");
check(api.parseEchoClonePackage("com.app.echo1000") === null,
  "number over 999 rejected");

// Record rebuild from bridge payload.
const rec = api.detectedCloneRecord({
  pkg: "com.whatsapp.echo2", label: "WhatsApp 2",
  originalPackage: "com.whatsapp", number: 2, stamped: true,
  versionCode: 123, versionName: "2.0",
  signerFingerprint: "ab".repeat(32), firstInstallTime: 1700000000000
});
check(rec && rec.recovered === true && rec.options === null
    && !rec.path && rec.originalPackage === "com.whatsapp"
    && rec.number === 2 && rec.sourceVersionCode === 123,
  "recovered record rebuilt without files/options");
const unstamped = api.detectedCloneRecord({
  pkg: "org.telegram.messenger.echo1", label: "Telegram",
  originalPackage: "", number: 0, stamped: false
});
check(unstamped && unstamped.originalPackage === "org.telegram.messenger"
    && unstamped.number === 1,
  "pre-stamp clone derived from package suffix");
const custom = api.detectedCloneRecord({
  pkg: "com.example.custom", label: "Custom",
  originalPackage: "com.example.app", number: 5, stamped: true
});
check(custom && custom.number === 5
    && custom.originalPackage === "com.example.app",
  "stamp-only custom package recovered");
check(api.detectedCloneRecord({
    pkg: "com.example.custom", stamped: false }) === null,
  "unstamped non-echo package rejected");
check(api.detectedCloneRecord({
    pkg: "echo.celestine.app", stamped: true }) === null,
  "EchoApp never recovered as clone");

// Dedupe + dismissal planning.
const detected = [
  { pkg: "com.whatsapp.echo1", label: "WA", stamped: true,
    originalPackage: "com.whatsapp", number: 1 },
  { pkg: "com.whatsapp.echo1", label: "WA dup", stamped: true,
    originalPackage: "com.whatsapp", number: 1 },
  { pkg: "com.whatsapp.echo2", label: "WA2", stamped: false },
  { pkg: "org.telegram.messenger.echo1", label: "TG", stamped: false }
];
const fresh = api.planDetectedClones(detected,
  [{ pkg: "com.whatsapp.echo1" }], ["org.telegram.messenger.echo1"]);
check(fresh.length === 1 && fresh[0].pkg === "com.whatsapp.echo2",
  "plan dedupes, skips known records and dismissed clones");
check(api.planDetectedClones(detected, [], []).length === 3,
  "manual plan (no dismissal) offers all unknown clones");

// Dismissal persistence.
api.dismissDetectedClones(["com.whatsapp.echo2"]);
api.dismissDetectedClones(["com.whatsapp.echo2", "a.b.echo1"]);
check(JSON.stringify(api.loadDismissedDetected())
    === JSON.stringify(["com.whatsapp.echo2", "a.b.echo1"]),
  "dismissals persist deduplicated");

// sanitizeRecord keeps recovered only without local files.
const kept = api.sanitizeRecord(rec);
check(kept.recovered === true && kept.incomplete === false,
  "sanitize keeps recovered flag, not incomplete");
const withPath = api.sanitizeRecord(
  Object.assign({}, rec, { path: "/data/clones/wa.apk" }));
check(withPath.recovered === undefined,
  "record with APK path is no longer recovered");

console.log("test-installed-clones checks=" + n);
