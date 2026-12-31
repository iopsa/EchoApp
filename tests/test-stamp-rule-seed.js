// 0.27.20: stamp recovery seeds the learned exact rule (never
// overwriting an existing one), most recently updated clone wins.
// Run: node tests/test-stamp-rule-seed.js
"use strict";
const fs = require("fs");
const path = require("path");
const root = path.join(__dirname, "..");
const src = fs.readFileSync(path.join(root, "src/main.js"), "utf8");
const bridge = fs.readFileSync(path.join(root,
  "src-tauri/gen/android/app/src/main/java/echo/celestine/app/CloneBridge.java"), "utf8");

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

check(src.includes("seedLearnedRulesFromRecovered(addedRecs)"),
  "installed-clone detection seeds learned rules");
check(src.includes("seedLearnedRulesFromRecovered(rebuiltRecs)"),
  "orphan-file rebuild seeds learned rules");
check(bridge.includes('o.put("lastUpdateTime", info.lastUpdateTime)')
    && bridge.includes('o.put("modifiedAt", apk.lastModified())'),
  "bridge reports clone timestamps for deterministic choice");
check(slice("function deleteLearnedRuleIfOrphaned",
    "// 0.27.20: stamp recovery")
    .includes('x.match === "exact"'),
  "deleting last clone still cleans learned exact rule");

const helpers = "const PKG_RE = "
  + "/^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$/;\n"
  + slice("function noteOptions", "function stampOptionsString")
  + slice("// STAMP_RULE_SEED_BEGIN", "// STAMP_RULE_SEED_END");
let saved = [];
const api = new Function("loadUserRules", "saveLearnedRule",
  helpers + "\nreturn { planSeededLearnedRules, "
  + "seedLearnedRulesFromRecovered };")(
  () => [{ match: "exact", package: "com.kept.app" },
         { match: "keyword", package: "bank" }],
  (packageName, options, note, name) => {
    saved.push({ packageName, options, note, name });
    return { id: "user-" + packageName };
  });

const rec = (pkg, original, preset, t, number) => ({
  pkg, originalPackage: original, name: pkg, number: number || 1,
  lastUpdateTime: t, options: { preset } });

// Most recently updated clone of same original wins.
let plan = api.planSeededLearnedRules([
  rec("com.a.app.echo1", "com.a.app", "safe", 1000, 1),
  rec("com.a.app.echo2", "com.a.app", "privacy", 2000, 2),
  rec("com.b.app.echo1", "com.b.app", "balanced", 500, 1),
], []);
check(plan.length === 2
    && plan[0].packageName === "com.a.app"
    && plan[0].options.preset === "privacy"
    && plan[1].packageName === "com.b.app",
  "newest recovered clone seeds the rule, deterministic order");

// Tie on time: package name order decides.
plan = api.planSeededLearnedRules([
  rec("com.a.app.echo2", "com.a.app", "privacy", 1000, 2),
  rec("com.a.app.echo1", "com.a.app", "safe", 1000, 1),
], []);
check(plan.length === 1 && plan[0].options.preset === "safe",
  "timestamp tie breaks deterministically by package");

// Existing learned exact rule never overwritten (case-insensitive);
// keyword/bundled-style rules do not block seeding.
plan = api.planSeededLearnedRules([
  rec("com.kept.app.echo1", "com.kept.app", "safe", 1000),
  rec("com.bank.app.echo1", "com.bank.app", "safe", 1000),
], [{ match: "exact", package: "COM.KEPT.APP" },
    { match: "keyword", package: "bank" },
    { match: "exact", package: "com.other.app",
      source: "bundled" }]);
check(plan.length === 1
    && plan[0].packageName === "com.bank.app",
  "existing exact rule kept, keyword rule does not block");

// No stamp options / bad original: nothing seeded.
plan = api.planSeededLearnedRules([
  { pkg: "com.a.app.echo1", originalPackage: "com.a.app",
    options: null },
  { pkg: "com.b.app.echo1", originalPackage: "",
    options: { preset: "safe" } },
  { pkg: "com.c.app.echo1", originalPackage: "com.c.app",
    options: {} },
], []);
check(plan.length === 0, "no stamp options, no seeded rule");

// End-to-end seed uses auto-save shape and respects existing rules.
saved = [];
const seeded = api.seedLearnedRulesFromRecovered([
  rec("com.kept.app.echo1", "com.kept.app", "safe", 1000),
  rec("com.new.app.echo1", "com.new.app", "privacy", 1000),
]);
check(seeded === 1 && saved.length === 1
    && saved[0].packageName === "com.new.app"
    && saved[0].options.preset === "privacy"
    && /recovered clone note/.test(saved[0].note),
  "seed saves exact rule only where none exists");

console.log("test-stamp-rule-seed: " + n + " checks");
