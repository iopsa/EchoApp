// 0.27.11: toasts stay short. Device screenshot 2026-12-30 showed
// a giant toast wall of engine warnings after "Clone created".
const fs = require("fs");
const assert = require("assert");
const main = fs.readFileSync(__dirname + "/../src/main.js", "utf8");
const bridge = fs.readFileSync(__dirname
  + "/../src-tauri/gen/android/app/src/main/java/echo/celestine/app/CloneBridge.java",
  "utf8");

assert(main.includes("See Log for warnings."),
  "clone toast points at the Log instead of dumping warnings");
assert(!/toast\(r\.warnings\.join/.test(main),
  "clone warnings are never joined into a toast");
assert(!/toast\(sourceWarnings\.join/.test(main),
  "source warnings are never joined into a toast");
assert(/text\.length > 160/.test(main),
  "toast() caps message length systemically");
assert(!bridge.includes("warnings.put(lastKeyWarning)"),
  "device-key fallback notice goes to the Log only");
console.log("OK: toast-short checks=5");
