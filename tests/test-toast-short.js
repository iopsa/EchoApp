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
// 0.27.14: persisted key warning must never toast on open
// (user decision 2026-12-30); it is recorded in the Log.
assert(!/toast\(r\.keyWarning\)/.test(main),
  "key warning is never toasted at startup");
assert(main.includes("keyWarningNote"),
  "key warning kept as a Log note");
assert(main.includes("Signing key note: "),
  "key warning written to the exported Log");
assert(bridge.includes("deviceValidityEnd()"),
  "device key certificate capped at 2049");
assert(!bridge.includes("setCertificateNotAfter(SigningKeyFile.validityEnd())"),
  "device key no longer requests a post-2049 date");
console.log("OK: toast-short checks=10");
