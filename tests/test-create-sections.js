// 0.27.15: user chose to remove Create Clone sections No.5
// "Identity & manifest" and No.7 "Size, SDK & advanced"
// ("Hapus No. 7 dan No. 5 sekalian", 2026-12-31). The sections and
// their element ids must be gone from the UI, the remaining sections
// keep their order, and the engine option fields stay in main.js so
// saved clones/rules/presets still apply them.
const fs = require("fs");
const assert = require("assert");
const html = fs.readFileSync(__dirname + "/../src/index.html", "utf8");
const main = fs.readFileSync(__dirname + "/../src/main.js", "utf8");

let n = 0;
function check(cond, msg) {
  assert(cond, msg);
  n++; console.log("OK: " + msg);
}

for (const gone of ["Identity &amp; manifest", "Size, SDK &amp; advanced",
    "Version name override", "Orientation lock", "Hide from launcher",
    "Slim clone", "Shortcut alias", "Minimum SDK override",
    "Target SDK override", "Theme style", "Hex search"]) {
  check(!html.includes(gone), "Create UI has no \"" + gone + "\"");
}
const removedIds = ["opt-version-name", "opt-version-code",
  "opt-orientation", "opt-debuggable", "opt-hide-launcher",
  "opt-slim-clone", "opt-shortcut-alias", "opt-min-sdk",
  "opt-target-sdk", "opt-theme-style", "opt-hex-entry", "opt-hex-find",
  "opt-hex-replace", "hex-note"];
for (const id of removedIds) {
  check(!html.includes(id) && !main.includes(id),
    "removed element id " + id + " is gone from UI and JS");
}

// Remaining Create Clone sections, in order.
const order = ["Source APK", "Clone name", "Clone Options",
  "Compatibility preset", ">Icon<", ">Compatibility<",
  "Native libraries", "Merge splits into one APK", "create-clone"];
let pos = -1;
for (const marker of order) {
  const at = html.indexOf(marker, pos + 1);
  check(at > pos, "Create section order keeps " + marker);
  pos = at;
}

// Engine capability stays: defaults + collect + saved-load paths.
for (const field of ["versionName", "versionCode", "orientation",
    "debuggable", "hideFromLauncher", "slimClone", "shortcutAlias",
    "minSdkOverride", "targetSdkOverride", "themeStyle",
    "hexReplacements"]) {
  check(main.includes(field), "engine option field kept: " + field);
}
check(main.includes("loadRemovedUiOptions(o)"),
  "saved options load UI-less fields into state on edit");
check(main.includes("removedUiOptions.slimClone = rule.slimClone === true"),
  "learned/bundled rules still activate slim");
check(main.includes("removedUiOptions.slimClone = true"),
  "failure recovery still activates slim");
check(main.includes("removedUiOptions.debuggable = false"),
  "Privacy preset still sets debuggable false internally");

console.log("CREATE SECTIONS TESTS PASSED (" + n + " checks)");
