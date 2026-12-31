// 0.27.19: shared EchoApp signing key (like App Cloner's shared
// key, cert CN=EchoApp). Default for all clones; imported old
// personal key overrides until reset; old clones signed with a
// personal key get honest recreate/import messaging.
// Run: node tests/test-shared-key.js
"use strict";
const fs = require("fs");
const path = require("path");
const root = path.join(__dirname, "..");
const src = fs.readFileSync(path.join(root, "src/main.js"), "utf8");
const html = fs.readFileSync(path.join(root, "src/index.html"), "utf8");
const bridge = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/java/echo/celestine/app/CloneBridge.java"), "utf8");
const shared = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/java/echo/celestine/app/engine/SharedKey.java"), "utf8");

let n = 0;
function check(cond, msg) {
  if (!cond) throw new Error("FAIL: " + msg);
  n++; console.log("OK: " + msg);
}

// --- Embedded shared key ---
check(shared.includes("public final class SharedKey")
    && shared.includes("KEY_B64") && shared.includes("CERT_B64"),
  "shared key embedded in engine");
check(shared.includes("NOT secret") && shared.includes("extract"),
  "shared key honestly documented as extractable");
check(bridge.includes("import echo.celestine.app.engine.SharedKey;"),
  "bridge imports SharedKey");
check(bridge.includes('"shared".equals(mode)')
    && bridge.includes("holder = SharedKey.holder();"),
  "activeHolder signs with shared key in shared mode");
check(bridge.includes("sharedDefaultApplied")
    && bridge.includes('putString(PREF_MODE, "shared")'),
  "existing installs migrate to shared default once");
check(bridge.includes("public void useSharedKey"),
  "bridge can reset to shared key");
check(bridge.includes('o.put("sharedFingerprint"'),
  "signingKeyInfo reports shared fingerprint");
check(bridge.includes("Shared key needs no backup"),
  "backup export skips key when only shared key exists");
check(bridge.includes("installSoftwareHolder(holder)"),
  "imported personal key still installable (override path)");

// --- UI ---
check(src.includes('"EchoApp shared key"'),
  "log summary names EchoApp shared key");
check(src.includes("Recreate this clone to")
    && src.includes("move it to the EchoApp shared key")
    && src.includes("Clone data is"),
  "old-clone mismatch explains recreate, data not carried");
check(!src.includes("import the old key via Full backup"),
  "mismatch no longer points at removed Full backup");
check(src.includes('id = "use-shared-key"')
    && src.includes('bridgeCall("useSharedKey")'),
  "Settings reset-to-shared button wired");
check(src.includes('keyMode === "shared"'),
  "reset button hidden while shared key active");
check(!src.includes("First clone signing key"),
  "first-device-key dialog retired");
check(!html.includes("Full backup")
    && !html.includes("backup-include-key")
    && !html.includes("backup-key-password")
    && !src.includes('$("full-backup-export")')
    && !src.includes('$("full-backup-import")'),
  "Full backup card and wiring removed, no dead buttons");
check(src.includes('$("orphan-scan").after(btn)'),
  "shared-key reset anchored in Storage card");
check(src.includes('currentVersion: "0.27.22"')
    && html.includes("EchoApp 0.27.22"),
  "version 0.27.22 in UI");

// --- Behaviour: log summary signing line ---
function slice(from, to) {
  const a = src.indexOf(from);
  const b = src.indexOf(to, a);
  if (a < 0 || b < 0) throw new Error("slice not found: " + from);
  return src.slice(a, b);
}
const helpers = slice("function roundedSize", "// CLONE_NOTE_END");
const iconKindOf = () => "original";
const cloneLogSummary = eval(helpers + "\ncloneLogSummary;");
const lines = cloneLogSummary({
  name: "Twitard", originalPackage: "com.twitter.android",
  sourceVersionName: "12.0", pkg: "com.twitter.android.echo1",
  parts: 6, sizeBytes: 243 * 1048576, preset: "custom",
  options: {}, signingKeyMode: "shared", signingValidYear: 2077,
  notes: []
});
check(lines.includes("Signing: EchoApp shared key, valid to 2077"),
  "summary log: Signing: EchoApp shared key, valid to 2077");
const old = cloneLogSummary({
  name: "Old", originalPackage: "a.b", pkg: "a.b.echo1",
  parts: 1, preset: "safe", options: {},
  signingKeyMode: "software", signingValidYear: 2077, notes: []
});
check(old.includes("Signing: personal key, valid to 2077"),
  "summary log: old personal key labelled honestly");

console.log("test-shared-key: " + n + " checks passed");
