// 0.27.20: clone-risk warning triangle in Apps list. Risky apps
// stay visible/tappable; heuristic only, never blocks cloning.
// Run: node tests/test-clone-risk.js
"use strict";
const fs = require("fs");
const path = require("path");
const root = path.join(__dirname, "..");
const src = fs.readFileSync(path.join(root, "src/main.js"), "utf8");
const css = fs.readFileSync(path.join(root, "src/styles.css"), "utf8");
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

check(src.includes('badge.className = "app-risk"')
    && src.includes("CLONE_RISK_TRIANGLE")
    && src.includes("May refuse clones"),
  "app row shows warning triangle + short text");
check(css.includes(".app-risk") && css.includes("var(--warn-text)"),
  "triangle badge is theme-aware");
check(bridge.includes("GET_META_DATA")
    && bridge.includes("riskSignals")
    && bridge.includes('"integrity"'),
  "bridge flags integrity/licensing meta-data cheaply");
check(slice("function renderApps", "async function loadIcon")
    .includes('li.addEventListener("click", () => selectApp(a))'),
  "risky apps stay tappable into Create");

const helpers = slice("function keywordMatches",
    "// Exact package beats prefix")
  + slice("// CLONE_RISK_BEGIN", "// CLONE_RISK_END");
const api = new Function("BUNDLED_RULES",
  helpers + "\nreturn { cloneRisk, CLONE_RISK_TRIANGLE };")([]);
const rules = [
  { warningOnly: true, match: "contains", package: "bank" },
  { warningOnly: true, match: "contains", package: "wallet" },
  { warningOnly: false, match: "contains", package: "chat" },
  { warningOnly: true, match: "prefix", package: "com.gov." },
];
const app = (packageName, extra) =>
  Object.assign({ packageName, versionCode: 1 }, extra || {});

check(api.cloneRisk(app("com.example.mybank"), rules).risky,
  "banking keyword flagged");
check(api.cloneRisk(app("id.co.ewallet.app"), rules).risky,
  "e-wallet payment keyword flagged");
check(api.cloneRisk(app("com.shop.payments"), rules).risky,
  "payment keyword flagged");
check(api.cloneRisk(app("com.gov.services"), rules).risky,
  "warning prefix rule flagged");
check(api.cloneRisk(app("com.example.chatapp",
    { riskSignals: ["integrity"] }), rules).risky,
  "Play Integrity signal flagged");
check(api.cloneRisk(app("com.example.game",
    { riskSignals: ["licensing"] }), rules).risky,
  "licensing signal flagged");
check(!api.cloneRisk(app("com.example.chatapp"), rules).risky,
  "non-warning rule alone not flagged");
check(!api.cloneRisk(app("com.example.notes"), rules).risky,
  "ordinary app not flagged");
check(!api.cloneRisk(app("com.example.embankment"), rules).risky,
  "segment-aware matching avoids substring false positive");
check(api.cloneRisk(app("com.example.mybank"), rules).reason
    === "May refuse clones",
  "short honest reason text");
check(api.CLONE_RISK_TRIANGLE.includes("<svg")
    && api.CLONE_RISK_TRIANGLE.includes("M12 3.5"),
  "inline SVG warning triangle");

console.log("test-clone-risk: " + n + " checks");
