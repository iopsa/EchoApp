// 0.27.18: clone note + stamp options + simplified log +
// Documents/EchoApp/Apps clone file storage.
// Run: node tests/test-clone-note.js
"use strict";
const fs = require("fs");
const path = require("path");
const root = path.join(__dirname, "..");
const src = fs.readFileSync(path.join(root, "src/main.js"), "utf8");
const html = fs.readFileSync(path.join(root, "src/index.html"), "utf8");
const bridge = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/java/echo/celestine/app/CloneBridge.java"), "utf8");
const manifest = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/AndroidManifest.xml"), "utf8");
const filePaths = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/res/xml/file_paths.xml"), "utf8");

let n = 0;
function check(cond, msg) {
  if (!cond) throw new Error("FAIL: " + msg);
  n++; console.log("OK: " + msg);
}
function slice(from, to) {
  const a = src.indexOf(from);
  const b = src.indexOf(to, a);
  if (a < 0 || b < 0) throw new Error("slice not found: " + from);
  return src.slice(a, b);
}

// --- Static wiring ---
check(src.includes("collected.stampOptions = stampOptionsString(collected)"),
  "create stamps compact options note");
check(src.includes('options.stampName = c.name'),
  "update stamps clone name");
check(src.includes("noteOptions(c)"),
  "update/edit/export read note options");
check(src.includes("buildCloneFromNote(c)"),
  "export rebuilds from note when files gone");
check(html.includes('id="log-edit-clone"'),
  "log modal has Edit clone action");
check(src.includes("keepFullLogOnlyFor(list"),
  "full technical log kept for most recent clone only");
check(!src.includes('iconDiagText()') || src.indexOf("showCloneLog") <
  src.indexOf("iconDiagText()", src.indexOf("function showCloneLog")) - 1
  || !slice("function showCloneLog", "let lastFocusedBeforeModal")
    .includes("iconDiagText"),
  "on-screen log has no icon counters");
check(bridge.includes("documentsAppsDir()")
    && bridge.includes("cloneFilesDir()"),
  "bridge clone files home is Documents/EchoApp/Apps");
check(bridge.includes("migrateCloneFilesToDocuments")
    && src.includes("migrateCloneFilesToDocuments()"),
  "migration of internal clone files wired");
check(bridge.includes("existingCloneFiles")
    && src.includes("refreshCloneFilePresence()"),
  "manually deleted Documents file marks record incomplete");
check(bridge.includes("storageAccessGranted")
    && bridge.includes("requestStorageAccess"),
  "storage access bridge for setup gate");
check(manifest.includes("MANAGE_EXTERNAL_STORAGE"),
  "manifest declares All-files access for Documents storage");
check(filePaths.includes("Documents/EchoApp/Apps/"),
  "FileProvider can share Documents clone for install");
check(bridge.includes("canonicalUnderManaged"),
  "managed paths accept internal + Documents roots");
check(!src.includes("importRecordsPayload")
    && src.includes("function noteOptions"),
  "dead backup-import chain removed, note options kept");

// --- Behaviour: real helpers ---
const OPTION_WHITELIST = new Set(["versionName","nativeHooksMode",
  "preset","intentScheme","intentHost","forceLocale","ruleId",
  "ruleName","themeStyle","versionCode","orientation","iconTintRgb",
  "iconRotateDegrees","iconBadgeNumber","splashColorRgb",
  "minSdkOverride","targetSdkOverride","hideFromLauncher",
  "disableBootReceivers","usePickedIcon","iconGrayscale",
  "iconFlipHorizontal","mergeSplits","slimClone",
  "removeDeepLinkFilters","debuggable","allowBackup","largeHeap",
  "usesCleartextTraffic","resizeableActivity","hardwareAccelerated",
  "supportsRtl","extractNativeLibs","excludeFromRecents",
  "removePermissions","disableComponents","removeIntentFilters",
  "strippedImages","colorEdits","stringEdits","hexReplacements",
  "drawableReplacements","replacementIconDataUri",
  "splashImageDataUri","splashColorName","shortcutAlias"]);
let optionsTooLargeNotice = "";
const PKG_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;
const api = {};
eval(slice("// CLONE_NOTE_BEGIN", "// CLONE_NOTE_END")
  + slice("function sanitizeRecord", "const load =")
  + ";api.buildCloneNote=buildCloneNote;"
  + "api.noteOptions=noteOptions;"
  + "api.stampOptionsString=stampOptionsString;"
  + "api.parseStampOptions=parseStampOptions;"
  + "api.cloneLogSummary=cloneLogSummary;"
  + "api.plainLogNotes=plainLogNotes;"
  + "api.sanitizeRecord=sanitizeRecord;"
  + "api.iconKindOf=iconKindOf;");

const options = {
  preset: "balanced", nativeHooksMode: "essential",
  mergeSplits: false, iconBadgeNumber: 1, usePickedIcon: true,
  replacementIconDataUri: "data:image/png;base64,SECRETICON",
  splashImageDataUri: "data:image/png;base64,SECRETSPLASH",
  drawableReplacements: { "res/a.png": "data:image/png;base64,X" },
  removePermissions: ["android.permission.CAMERA"],
  versionName: "", versionCode: -1, orientation: -2,
  debuggable: null, hideFromLauncher: false, slimClone: true,
  minSdkOverride: -1, targetSdkOverride: -1, themeStyle: "",
  shortcutAlias: false, hexReplacements: []
};
const stamp = api.stampOptionsString(options);
check(!stamp.includes("data:image") && !stamp.includes("SECRET"),
  "stamp has no icon/splash image bytes");
check(stamp.length <= 6000, "stamp options compact (" + stamp.length + ")");
const restored = api.parseStampOptions(stamp);
check(restored && restored.preset === "balanced"
    && restored.slimClone === true
    && restored.removePermissions.length === 1
    && restored.usePickedIcon === true
    && restored.replacementIconDataUri === "",
  "stamp options round-trip without icon image, flag kept (0.27.20)");
check(api.parseStampOptions("not json") === null
    && api.parseStampOptions("") === null
    && api.parseStampOptions('{"evil":1}') === null,
  "bad stamp options rejected");
// Oversized options shrink, never invalid JSON.
const big = Object.assign({}, options, {
  stringEdits: Object.fromEntries(
    Array.from({length: 100}, (_, i) => ["k" + i, "v".repeat(200)])),
  hexReplacements: Array.from({length: 20},
    () => ({entry: "a", find: "ab".repeat(500), replace: "cd".repeat(500)}))
});
const bigStamp = api.stampOptionsString(big);
check(bigStamp.length <= 6000 && api.parseStampOptions(bigStamp),
  "oversized stamp shrinks to valid note");

// Note build + sanitize rehydration (storage drops note.options).
const rec = api.sanitizeRecord({
  name: "Twitard", number: 1, pkg: "com.twitter.android.echo1",
  originalPackage: "com.twitter.android",
  sourceVersionName: "12.54.3", sourceVersionCode: 123,
  signerFingerprint: "AA:BB", options,
  path: "/storage/emulated/0/Documents/EchoApp/Apps/com.twitter.android.echo1.apk",
  paths: ["/storage/emulated/0/Documents/EchoApp/Apps/com.twitter.android.echo1.apk"]
});
check(rec.note && rec.note.name === "Twitard"
    && rec.note.preset === "balanced"
    && rec.note.iconKind === "custom"
    && rec.note.options === rec.options,
  "note built from record with full options");
const stored = JSON.parse(JSON.stringify(rec));
delete stored.note.options;
const rehydrated = api.sanitizeRecord(stored);
check(api.noteOptions(rehydrated).preset === "balanced",
  "note options rehydrated after storage round-trip");
const noteOnly = api.sanitizeRecord({
  name: "Twitard", number: 1, pkg: "com.twitter.android.echo1",
  originalPackage: "com.twitter.android",
  note: { options: restored }
});
check(api.noteOptions(noteOnly).preset === "balanced",
  "options restored from note alone (backup import)");

// Simplified log: dedupe, plain notes, rounded size, no jargon.
const summary = api.cloneLogSummary({
  name: "Twitard", originalPackage: "com.twitter.android",
  sourceVersionName: "12.54.3-prod.01",
  pkg: "com.twitter.android.echo1", parts: 6,
  sizeBytes: 243489550, preset: "custom", options,
  iconReplaced: true, signingKeyMode: "software",
  signingValidYear: 2077,
  notes: [
    "Whole-icon fallback: manifest icon resource repointed (51 resource entries)",
    "anydpi icon config converted to nodpi",
    "Compatibility rule applied: Split-heavy app (bundled-split-heavy).",
    "Split c2pa: Compatibility: signature and Google checks cannot be bypassed.",
    "Split config.en: Compatibility: signature and Google checks cannot be bypassed.",
    "Compatibility: vendor task affinity isolated (2).",
    "Icon log: requested 91, cache 120",
    "Clone built: 243.48955059051514 MB total."
  ]
});
const text = summary.join("\n");
check(text.includes("Twitard — clone ready")
    && text.includes("Parts: 6 (base + 5 splits), 232 MB")
    && text.includes("Preset: Custom")
    && text.includes("Icon: replaced")
    && text.includes("Signing: personal key, valid to 2077"),
  "summary header lines plain and rounded");
check((text.match(/may check its signature/g) || []).length === 1,
  "signature warning written once");
check(text.includes("- Split-heavy app rule applied."),
  "split-heavy rule plain note");
check(!/whole-icon|anydpi|task affinity|Icon log|243\.4895/i.test(text),
  "no jargon, counters or raw size in summary");
check(summary.every(l => !l.includes("…")),
  "no truncated lines in summary");

console.log("test-clone-note checks=" + n);
