// Iteration 1 regression tests for the JS compatibility-rules logic,
// friendly errors and failure suggestions. Extracts the pure functions
// from src/main.js (the rest of the file needs a DOM) and exercises
// them with stubs. Run: node tests/test-rules.js
"use strict";
const fs = require("fs");
const path = require("path");
const src = fs.readFileSync(
  path.join(__dirname, "..", "src", "main.js"), "utf8");

function slice(from, to) {
  const a = src.indexOf(from);
  const b = src.indexOf(to, a);
  if (a < 0 || b < 0) throw new Error("slice not found: " + from);
  return src.slice(a, b);
}

let stubRules = "[]";
const PKG_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;
function safeGet() { return stubRules; }
function safeSet() { return true; }
let bundledRulesCache = null;
let userRulesCacheKey = null;
let userRulesCache = [];

const api = {};
eval(slice("const RULES_KEY", "function clearAppliedRule")
  + slice("function ruleFromOptions", "function saveLearnedRule")
  + slice("function suggestRuleFromError", "function applySuggestedToUi")
  + slice("function friendlyError", "// Saved/rule clone options validation")
  + ";Object.assign(api, { BUNDLED_RULES, sanitizeRule, matchRule,"
  + " ruleFromOptions, suggestRuleFromError, friendlyError });");
const { BUNDLED_RULES, sanitizeRule, matchRule,
  ruleFromOptions, suggestRuleFromError, friendlyError } = api;

let n = 0;
function check(cond, msg) {
  if (!cond) throw new Error("FAIL: " + msg);
  n++; console.log("OK: " + msg);
}

// Seed size + uniqueness + no invented exact per-app claims beyond the
// four long-standing exact rules.
check(BUNDLED_RULES.length >= 50,
  "bundled seed grew to " + BUNDLED_RULES.length + " rules");
check(new Set(BUNDLED_RULES.map(r => r.id)).size === BUNDLED_RULES.length,
  "bundled rule ids are unique");
check(BUNDLED_RULES.filter(r => r.match === "exact").length === 4,
  "exact rules stay the four known apps (rest are generic)");
check(BUNDLED_RULES.every(r => sanitizeRule(r, "bundled")),
  "every bundled rule sanitizes");

// Matching tiers and segment-aware keywords.
check(matchRule("com.facebook.aura", {}).id === "bundled-muse",
  "Muse exact rule wins over Meta prefix");
check(matchRule("com.facebook.katana", {}).id === "bundled-meta",
  "Meta prefix matches other Meta apps");
check(matchRule("com.example.mybank", {}).id === "bundled-bank",
  "keyword ends a segment (mybank -> bank warning)");
check(matchRule("com.example.bankapp", {}).id === "bundled-bank",
  "keyword starts a segment (bankapp -> bank warning)");
check(matchRule("com.example.embankment", {}) === null,
  "substring inside a segment does not match (embankment)");
check(matchRule("com.google.android.gm", {}).id === "bundled-google",
  "prefix beats keyword (gmail under Google prefix)");
check(matchRule("org.example.gmail", {}).id === "bundled-mail",
  "keyword ends a segment (gmail -> mail)");
check(matchRule("com.example.chatapp", {}).id === "bundled-chat",
  "chat category rule matches");
check(matchRule("com.example.passwordmanager", {}).warningOnly === true,
  "password manager warning rule matches");
check(matchRule("com.microsoft.office", {}).id === "bundled-microsoft",
  "vendor prefix beats office keyword");

// Conditional rules: any split, split-heavy, large, no-threshold.
check(matchRule("com.example.plain", { splitCount: 1 }).id
    === "bundled-split-any", "single split gets session-install rule");
check(matchRule("com.example.plain", { splitCount: 5 }).id
    === "bundled-split-heavy", "many splits get split-heavy rule");
check(matchRule("com.example.plain", { splitCount: 0, sizeBytes: 300 * 1048576 }).id
    === "bundled-large", "large app gets large-app rule");
check(matchRule("com.example.plain", { splitCount: 0, sizeBytes: 1024 }) === null,
  "plain small app matches no rule");
stubRules = JSON.stringify([{ id: "u1", name: "empty condition",
  match: "condition", package: "", preset: "safe",
  nativeHooksMode: "full" }]);
check(matchRule("com.example.plain", { splitCount: 9 }).id
    === "bundled-split-heavy",
  "user condition without threshold never matches");
stubRules = JSON.stringify([{ id: "u2", name: "mine", match: "exact",
  package: "com.facebook.aura", preset: "balanced",
  nativeHooksMode: "essential", mergeAllowed: true }]);
check(matchRule("com.facebook.aura", {}).id === "u2",
  "user rule wins within its tier");
stubRules = "[]";

// Friendly errors.
check(/too large/.test(friendlyError("not enough memory to clone")),
  "friendly: out of memory");
check(/valid APK/.test(friendlyError("AndroidManifest.xml not found")),
  "friendly: invalid APK");
check(/unknown apps/i.test(friendlyError("REQUEST_INSTALL_PACKAGES denied: unknown sources")),
  "friendly: unknown sources");
check(/newer/.test(friendlyError("INSTALL_FAILED_VERSION_DOWNGRADE")),
  "friendly: downgrade");
check(/password/.test(friendlyError("UnrecoverableKeyException: wrong password")),
  "friendly: key password");
check(/missing/.test(friendlyError("ENOENT: no such file")),
  "friendly: missing file");
check(friendlyError("some brand new failure") === "some brand new failure",
  "friendly: unknown errors pass through");

// Failure suggestions.
check(suggestRuleFromError("not enough memory to merge", {}).kind === "slim",
  "suggest: memory failure -> slim rule");
check(suggestRuleFromError("merge split failed: duplicate", {}).kind === "merge",
  "suggest: merge failure still first");
check(suggestRuleFromError("icon vector entry unsupported", {}).kind === "icon",
  "suggest: icon failure -> icon rule (clears picked image on apply)");


// Bug-audit regressions (0.21.0): slim + merge rules actually apply.
check(ruleFromOptions("com.example.app",
    { preset: "safe", nativeHooksMode: "full", mergeSplits: true,
      slimClone: true }).slimClone === true,
  "learned rule persists slimClone");
check(sanitizeRule({ match: "exact", package: "com.example.app",
    slimClone: true }, "user").slimClone === true,
  "sanitizeRule keeps slimClone");

// Loop iteration 2: more generic categories/vendors, condition
// specificity, installer-code friendly errors, new suggestions.
check(BUNDLED_RULES.length >= 85,
  "bundled seed grew to " + BUNDLED_RULES.length + " rules (iteration 2)");
check(matchRule("com.huawei.health", {}).id === "bundled-huawei",
  "vendor prefix beats health keyword");
check(matchRule("com.example.fooddelivery", {}).id === "bundled-delivery",
  "delivery category matches (longer keyword wins)");
check(matchRule("com.example.weatherapp", {}).id === "bundled-weather",
  "weather category matches");
check(matchRule("com.example.governmentid", {}).warningOnly === true,
  "government warning rule matches");
check(matchRule("com.example.plain", { splitCount: 5, sizeBytes: 500 * 1048576 }).id
    === "bundled-split-heavy",
  "split-heavy outranks large-app when both match");
check(/storage/.test(friendlyError("INSTALL_FAILED_INSUFFICIENT_STORAGE")),
  "friendly: insufficient storage");
check(/authority/.test(friendlyError("INSTALL_FAILED_CONFLICTING_PROVIDER")),
  "friendly: conflicting provider");
check(/native libraries/.test(friendlyError("INSTALL_FAILED_NO_MATCHING_ABIS")),
  "friendly: no matching ABIs");
check(/split part is missing/.test(friendlyError("INSTALL_FAILED_MISSING_SPLIT")),
  "friendly: missing split");
check(/SDK/.test(friendlyError("INSTALL_FAILED_OLDER_SDK")),
  "friendly: older SDK");
check(suggestRuleFromError("INSTALL_FAILED_INSUFFICIENT_STORAGE", {}).kind === "slim",
  "suggest: storage failure -> slim rule");
check(suggestRuleFromError("INSTALL_FAILED_CONFLICTING_PROVIDER", {}).kind === "keep",
  "suggest: conflicting provider -> keep rule");



// --- DOM-stub execution tests (0.25.0): applyPreset /
// validateAdvancedOptions / learned keep toggles. These execute the
// real functions against a stub DOM instead of checking that strings
// exist in the source (which missed the colorEditsMap.clear crash
// and the opt-deeplink vs opt-intent id mismatch).
(function domStubTests() {
  const elements = new Map();
  function makeEl(id) {
    return {
      id, value: "", checked: false, textContent: "", hidden: false,
      dataset: {}, style: {},
      classList: { toggle() {}, remove() {}, add() {} },
      setAttribute() {}, addEventListener() {},
      scrollIntoView() {}, focus() {}
    };
  }
  function $(id) {
    if (!elements.has(id)) elements.set(id, makeEl(id));
    return elements.get(id);
  }
  const presetBtns = ["safe", "balanced", "privacy", "minimal", "custom"]
    .map(name => { const el = makeEl("preset-" + name);
      el.dataset.preset = name; return el; });
  const nativeHooks = ["full", "essential", "none"]
    .map(v => { const el = makeEl("nh-" + v); el.value = v; return el; });
  const permBoxes = ["android.permission.CAMERA",
    "android.permission.INTERNET"].map(v => {
      const el = makeEl("perm-" + v); el.value = v; return el; });
  const compBoxes = ["receiver:.Boot"].map(v => {
    const el = makeEl("comp-" + v); el.value = v; return el; });
  const documentStub = {
    querySelectorAll(sel) {
      if (sel === ".preset-btn") return presetBtns;
      if (sel.includes("native-hooks")) return nativeHooks;
      if (sel.startsWith("#perm-list")) {
        return sel.includes(":checked")
          ? permBoxes.filter(el => el.checked) : permBoxes;
      }
      if (sel.startsWith("#comp-list")) {
        return sel.includes(":checked")
          ? compBoxes.filter(el => el.checked) : compBoxes;
      }
      return [];
    }
  };
  let currentPreset = "custom";
  let selectedPermissions = new Set(["android.permission.CAMERA"]);
  let selectedComponents = new Set(["receiver:.Boot"]);
  let bootReceiversOff = true;
  let sourceComponents = [{ type: "receiver", name: ".Boot", boot: true }];
  let sourcePermissions = ["android.permission.CAMERA",
    "android.permission.INTERNET",
    "com.google.android.gms.permission.AD_ID"];
  let sourceColors = [], sourceStrings = [], sourceDrawables = [];
  let sourceMeta = null;
  let stringEditsMap = { app_name: "X" };
  let colorEditsMap = { brand: "#112233" }; // plain object, not a Map
  let drawableReplacementMap = { "res/drawable/a.png": "data:," };
  let splashImageDataUri = "data:,", usePickedIcon = true;
  let forceLocaleValue = "id";
  let splashColorRgbValue = 123;
  let pickedIconImg = {}, pickedIconDataUri = "data:,";
  const toasts = [];
  function toast(m) { toasts.push(m); }
  function defaultIconNote() { return "default icon"; }
  function drawIconPreview() {}
  function updateVectorWarning() {}
  function updateContextualOptions() {}
  function updateOptionsSummary() {}
  function setTint() {}
  function renderResources() {}
  function renderDrawableRows() {}
  const document = documentStub;
  const api2 = {};
  eval(slice("let manifestToggleState", "\ndocument.querySelectorAll(\".preset-btn\").forEach(el =>\n  el.addEventListener")
    + slice("function validateAdvancedOptions", "// Vector-only icon note")
    + slice("function resetManualOptionsForPreset", "// Reset signing to the embedded")
    + ";Object.assign(api2, { applyPreset, validateAdvancedOptions,"
    + " resetManualOptionsForPreset, loadRemovedUiOptions,"
    + " collectHexReplacements,"
    + " getState: () => ({ currentPreset, selectedPermissions,"
    + " selectedComponents, bootReceiversOff, stringEditsMap,"
    + " colorEditsMap, drawableReplacementMap, removedUiOptions }) });");
  api2.loadRemovedUiOptions({ versionCode: 42, slimClone: true });
  permBoxes[0].checked = true;
  api2.applyPreset("balanced", true);
  let st = api2.getState();
  check(st.currentPreset === "balanced", "applyPreset balanced executes");
  check(Object.keys(st.colorEditsMap).length === 0
      && Object.keys(st.stringEditsMap).length === 0
      && Object.keys(st.drawableReplacementMap).length === 0,
    "applyPreset clears color/string/drawable edit maps (no .clear crash)");
  check(api2.getState().removedUiOptions.versionCode === -1
      && api2.getState().removedUiOptions.slimClone === false,
    "applyPreset resets UI-less version code and slim");
  check(st.selectedPermissions.size === 0
      && st.selectedComponents.size === 0 && !st.bootReceiversOff,
    "applyPreset balanced clears selections");
  check(nativeHooks.find(el => el.value === "essential").checked,
    "applyPreset balanced sets essential native hooks");
  api2.applyPreset("privacy", true);
  check(api2.getState().removedUiOptions.debuggable === false,
    "applyPreset privacy sets debuggable false internally");
  st = api2.getState();
  check(st.selectedPermissions.has("android.permission.CAMERA")
      && !st.selectedPermissions.has("android.permission.INTERNET"),
    "applyPreset privacy selects sensitive permissions only");
  check(st.selectedPermissions.has(
        "com.google.android.gms.permission.AD_ID"),
    "applyPreset privacy selects Advertising ID permission");
  check(st.bootReceiversOff
      && st.selectedComponents.has("receiver:.Boot"),
    "applyPreset privacy disables boot receivers");
  api2.applyPreset("safe", true);
  check(nativeHooks.find(el => el.value === "full").checked,
    "applyPreset safe sets full native hooks");
  api2.loadRemovedUiOptions({ minSdkOverride: 35, targetSdkOverride: 24 });
  let v = api2.validateAdvancedOptions();
  check(/Minimum SDK/.test(v.message),
    "validate rejects min SDK above target SDK");
  api2.loadRemovedUiOptions({});
  v = api2.validateAdvancedOptions();
  check(v.message === "", "validate accepts default UI-less options");
  api2.loadRemovedUiOptions({ versionCode: 2100000001 });
  v = api2.validateAdvancedOptions();
  check(/Version code/.test(v.message),
    "validate rejects version code above cap");
  // Saved-option round-trip: every UI-less field survives load ->
  // state -> collect helpers unchanged (0.27.15 section removal).
  const saved = { versionName: "9.9", versionCode: 777, orientation: 1,
    debuggable: true, hideFromLauncher: true, slimClone: true,
    shortcutAlias: true, minSdkOverride: 26, targetSdkOverride: 34,
    themeStyle: "material-dark",
    hexReplacements: [{ entry: "classes.dex", find: "00FF",
      replace: "11ee" }, { entry: "lib/x.so", find: "aa", replace: "bb" }] };
  api2.loadRemovedUiOptions(saved);
  const rt = api2.getState().removedUiOptions;
  check(rt.versionName === "9.9" && rt.versionCode === 777
      && rt.orientation === 1 && rt.debuggable === true
      && rt.hideFromLauncher && rt.slimClone && rt.shortcutAlias
      && rt.minSdkOverride === 26 && rt.targetSdkOverride === 34
      && rt.themeStyle === "material-dark",
    "saved UI-less options round-trip through state");
  check(JSON.stringify(api2.collectHexReplacements()) === JSON.stringify([
      { entry: "classes.dex", find: "00ff", replace: "11ee" },
      { entry: "lib/x.so", find: "aa", replace: "bb" }]),
    "saved hex replacements round-trip (all entries kept)");
  check(api2.validateAdvancedOptions().message === "",
    "validate accepts the saved UI-less options");
  api2.loadRemovedUiOptions({});
  const kept = sanitizeRule({ match: "exact",
    package: "com.example.app", keepPermissions: true,
    keepComponents: true,
    removedPermissions: ["android.permission.CAMERA"],
    disabledComponents: ["receiver:.Boot"] }, "user");
  check(kept.removedPermissions.length === 0
      && kept.disabledComponents.length === 0,
    "keep toggles clear learned removed/disabled lists");
  const notKept = sanitizeRule({ match: "exact",
    package: "com.example.app", keepPermissions: false,
    keepComponents: false,
    removedPermissions: ["android.permission.CAMERA"],
    disabledComponents: ["receiver:.Boot"] }, "user");
  check(notKept.removedPermissions.length === 1
      && notKept.disabledComponents.length === 1,
    "keep off preserves learned lists");
})();

console.log("RULES TESTS PASSED (" + n + " checks)");
