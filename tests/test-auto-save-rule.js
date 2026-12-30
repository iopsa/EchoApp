// 0.27.16: post-clone save dialog removed (config auto-saves),
// learned exact rule deleted with the last clone of its original,
// Settings Compatibility rules card removed while rules keep working.
// Extracts the real functions from src/main.js with stubs.
// Run: node tests/test-auto-save-rule.js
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

// --- Static: dialog + Settings card gone, kept surfaces present ---
check(!src.includes("offerSaveRule"), "post-clone save dialog function gone");
check(!src.includes("Save these options as a rule"),
  "post-clone save dialog text gone");
check(src.includes("autoSaveLearnedRule(learnOffer.packageName"),
  "clone success auto-saves config");
check(src.includes("deleteLearnedRuleIfOrphaned(removed.originalPackage, l)"),
  "clone delete cleans up orphaned config");
check(src.includes("Save a safer rule?"),
  "failure-suggestion dialog kept");
check(src.includes('$("log-save-rule")'), "Log save-as-rule button kept");
check(src.includes('$("full-backup-export")')
    && src.includes("rules: loadUserRules()")
    && src.includes('$("full-backup-import")'),
  "Full backup still carries rules both ways");
for (const gone of ["Compatibility rules", "rules-search",
    "rules-bundled-toggle", "rules-list", "rules-export",
    "rules-import", "rules-status"]) {
  check(!html.includes(gone) && !src.includes(gone),
    "Settings rules UI gone: " + gone);
}
const settingsOrder = ["<strong>Theme</strong>", "<strong>Storage</strong>",
  "<strong>Full backup</strong>", "<strong>Log</strong>",
  "<strong>Updates</strong>", "EchoApp 0.27.16"]
  .map(s => html.indexOf(s));
check(settingsOrder.every((v, i) => v >= 0
    && (i === 0 || v > settingsOrder[i - 1])),
  "Settings order: Theme, Storage, Full backup, Log, Updates, About");
// About card: functional only (name+version, package, icon diagnostics).
check(!html.includes("Cloning is fully on-device")
    && !html.includes("Keep updating this build"),
  "About cloning description text removed");
check(html.includes("<code>echo.celestine.app</code>")
    && !html.includes('id="icon-diagnostics"')
    && !src.includes("icon-diagnostics"),
  "About keeps package only, icon diagnostics line removed");

// --- Behaviour: real rule functions with stub storage ---
let store = {};
let failWrites = false;
const PKG_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;
function safeGet(key) { return key in store ? store[key] : null; }
function safeSet(key, value) {
  if (failWrites) return false;
  store[key] = value; return true;
}
function mirrorStateSoon() {}
let bundledRulesCache = null;
let userRulesCacheKey = null;
let userRulesCache = [];

const api = {};
eval(slice("const RULES_KEY", "function clearAppliedRule")
  + slice("function ruleFromOptions", "// Known failure patterns")
  + ";Object.assign(api, { BUNDLED_RULES, loadUserRules, saveUserRules,"
  + " matchRule, autoSaveLearnedRule, deleteLearnedRuleIfOrphaned });");
const { BUNDLED_RULES, loadUserRules, saveUserRules, matchRule,
  autoSaveLearnedRule, deleteLearnedRuleIfOrphaned } = api;

// Auto-save creates the exact rule, silently.
autoSaveLearnedRule("com.example.app",
  { preset: "balanced", nativeHooksMode: "essential" });
let rules = loadUserRules();
check(rules.length === 1 && rules[0].match === "exact"
    && rules[0].package === "com.example.app"
    && rules[0].preset === "balanced",
  "auto-save stores exact rule after clone");
check(matchRule("com.example.app", {}).package === "com.example.app",
  "auto-saved rule applies on next clone");

// Auto-save replaces the previous exact rule for the same package.
autoSaveLearnedRule("com.example.app",
  { preset: "safe", nativeHooksMode: "full", mergeSplits: false });
rules = loadUserRules();
check(rules.length === 1 && rules[0].preset === "safe"
    && rules[0].nativeHooksMode === "full",
  "auto-save replaces previous exact rule");

// Storage failure never throws into the clone flow.
failWrites = true;
autoSaveLearnedRule("com.example.other", { preset: "safe" });
failWrites = false;
check(true, "auto-save storage failure is silent");

// Rule kept while another clone of the same original remains.
deleteLearnedRuleIfOrphaned("com.example.app",
  [{ originalPackage: "com.example.app" }]);
check(loadUserRules().length === 1,
  "rule kept while a clone of the original remains");

// Rule deleted with the last clone; prefix/keyword rules untouched.
saveUserRules(loadUserRules().concat([
  { id: "p1", match: "prefix", package: "com.example.",
    preset: "safe", nativeHooksMode: "full" },
  { id: "k1", match: "contains", package: "example",
    preset: "safe", nativeHooksMode: "full" }]));
deleteLearnedRuleIfOrphaned("com.example.app",
  [{ originalPackage: "com.other.app" }]);
rules = loadUserRules();
check(!rules.some(r => r.match === "exact"
      && r.package === "com.example.app"),
  "exact rule deleted with last clone");
check(rules.some(r => r.id === "p1") && rules.some(r => r.id === "k1"),
  "prefix/contains user rules untouched");
check(BUNDLED_RULES.length >= 85
    && matchRule("com.facebook.katana", {}).id === "bundled-meta",
  "bundled rules untouched and still apply");

// Case-insensitive package match; missing original is a no-op.
autoSaveLearnedRule("Com.Example.App", { preset: "balanced" });
deleteLearnedRuleIfOrphaned("com.example.app", []);
check(!loadUserRules().some(r => r.match === "exact"),
  "orphan cleanup matches package case-insensitively");
deleteLearnedRuleIfOrphaned(null, []);
deleteLearnedRuleIfOrphaned(undefined, null);
check(true, "orphan cleanup tolerates missing originalPackage");

console.log("AUTO-SAVE RULE TESTS PASSED (" + n + " checks)");
