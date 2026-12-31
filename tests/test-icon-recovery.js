// 0.27.20: custom icon recovered from the installed clone itself
// (App Cloner style) on update/edit/export-rebuild when the note
// has no custom image. Run: node tests/test-icon-recovery.js
"use strict";
const fs = require("fs");
const path = require("path");
const root = path.join(__dirname, "..");
const src = fs.readFileSync(path.join(root, "src/main.js"), "utf8");
const bridge = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/java/echo/celestine/app/CloneBridge.java"), "utf8");
const engine = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/java/echo/celestine/app/engine/IconRecovery.java"), "utf8");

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
check(bridge.includes("extractCloneIcon")
    && bridge.includes("IconRecovery")
    && bridge.includes("embeddedWholeIconPng")
    && bridge.includes("renderAppIconDataUri(packageName, 512)"),
  "bridge extracts embedded icon, else renders launcher icon");
check(engine.includes("echoapp_icon") && engine.includes("_fg"),
  "engine reads whole-icon entry, rejects foreground-only");
check(slice("async function updateOneClone", "async function updateClones")
    .includes("recoverIconFromInstalledClone(c, options, warnings)"),
  "update recovers icon from installed clone");
check(slice("async function buildCloneFromNote", "async function migrateCloneFilesToDocuments")
    .includes("recoverIconFromInstalledClone(c, options, iconWarnings)"),
  "export-rebuild recovers icon from installed clone");
check(slice("async function editClone", "function renderClones")
    .includes("recoverIconFromInstalledClone(c, editOptions, null)"),
  "edit prefills icon from installed clone");
check(src.includes("rec.options = storedNoteOptions(options)"),
  "recovered icon saved into internal note after rebuild");

// --- Behaviour: real helpers ---
const OPTION_WHITELIST = new Set(["preset", "usePickedIcon",
  "replacementIconDataUri", "iconBadgeNumber", "iconTintRgb",
  "iconGrayscale", "iconFlipHorizontal", "iconRotateDegrees",
  "strippedImages", "stampOptions", "stampName"]);
const helpers = slice("function iconKindOf", "function buildCloneNote")
  + slice("function noteOptions", "function stampOptionsString")
  + slice("function parseStampOptions", "function roundedSize")
  + slice("// ICON_RECOVERY_BEGIN", "// ICON_RECOVERY_END");
const api = new Function("OPTION_WHITELIST", "STAMP_OPTION_DROP",
  "bridgeCall",
  helpers + "\nreturn { iconKindOf, parseStampOptions, "
  + "iconRecoveryNeeded, applyRecoveredIcon, "
  + "recoverIconFromInstalledClone, storedNoteOptions };")(
  OPTION_WHITELIST,
  new Set(["replacementIconDataUri", "splashImageDataUri",
    "drawableReplacements", "strippedImages", "stampOptions",
    "stampName"]),
  async (method, pkg) => {
    if (method !== "extractCloneIcon") throw new Error(method);
    if (pkg === "com.example.gone.echo1") {
      return { ok: false, error: "Installed clone not found." };
    }
    return { ok: true, source: "embedded",
      iconDataUri: "data:image/png;base64,AAAA" };
  });

// Stamp keeps the custom flag, drops the image.
const stamped = api.parseStampOptions(JSON.stringify({
  preset: "custom", usePickedIcon: true,
  replacementIconDataUri: "data:image/png;base64,SECRET" }));
check(stamped.usePickedIcon === true
    && stamped.replacementIconDataUri === "",
  "stamp options keep custom-icon flag without image");

// Needed / not-needed matrix.
check(api.iconRecoveryNeeded({ pkg: "a.b.echo1" },
    { usePickedIcon: true, replacementIconDataUri: "" }),
  "custom flag without image needs recovery");
check(!api.iconRecoveryNeeded({ pkg: "a.b.echo1" },
    { usePickedIcon: true,
      replacementIconDataUri: "data:image/png;base64,AAAA" }),
  "explicit icon image wins, no recovery");
check(api.iconRecoveryNeeded({ pkg: "a.b.echo1" },
    { strippedImages: ["icon"] }),
  "stripped stored icon needs recovery");
check(api.iconRecoveryNeeded(
    { pkg: "a.b.echo1", recovered: true, options: stamped },
    stamped),
  "recovered custom clone needs recovery");
check(api.iconRecoveryNeeded(
    { pkg: "a.b.echo1", recovered: true, options: null }, {}),
  "recovered pre-stamp clone preserves appearance");
check(!api.iconRecoveryNeeded(
    { pkg: "a.b.echo1", recovered: true,
      options: { preset: "safe" } },
    { preset: "safe" }),
  "recovered original-icon clone left alone");
check(!api.iconRecoveryNeeded({ pkg: "a.b.echo1" },
    { preset: "safe" }),
  "normal original-icon update does not extract");

// Apply: final icon baked in, edits cleared, stripped note gone.
const edited = { usePickedIcon: false, iconBadgeNumber: 3,
  iconTintRgb: 0x336699, iconGrayscale: true,
  iconFlipHorizontal: true, iconRotateDegrees: 90,
  strippedImages: ["icon"] };
api.applyRecoveredIcon(edited, "data:image/png;base64,AAAA");
check(edited.usePickedIcon === true
    && edited.replacementIconDataUri.endsWith("AAAA")
    && edited.iconBadgeNumber === 0 && edited.iconTintRgb === -1
    && !edited.iconGrayscale && !edited.iconFlipHorizontal
    && edited.iconRotateDegrees === 0
    && !edited.strippedImages,
  "recovered final icon clears baked-in edits");

// Async recovery + failure fallback.
(async () => {
  const warnings = [];
  const options = { usePickedIcon: true,
    replacementIconDataUri: "" };
  const ok = await api.recoverIconFromInstalledClone(
    { pkg: "com.example.app.echo1" }, options, warnings);
  check(ok && options.replacementIconDataUri.endsWith("AAAA")
      && warnings.some(w => w.includes("recovered")),
    "recovery fills icon and logs plainly");

  const warnings2 = [];
  const options2 = { usePickedIcon: true,
    replacementIconDataUri: "" };
  const ok2 = await api.recoverIconFromInstalledClone(
    { pkg: "com.example.gone.echo1" }, options2, warnings2);
  check(!ok2 && !options2.replacementIconDataUri
      && warnings2.some(w => w.includes("Original icon used")),
    "missing installed clone falls back with plain note");

  const stored = api.storedNoteOptions({
    usePickedIcon: true,
    replacementIconDataUri: "data:image/png;base64,AAAA",
    stampOptions: "{}", stampName: "X" });
  check(stored.replacementIconDataUri && !stored.stampOptions
      && !stored.stampName,
    "note stores recovered icon without stamp fields");

  console.log("test-icon-recovery: " + n + " checks");
})().catch(e => { console.error(e); process.exit(1); });
