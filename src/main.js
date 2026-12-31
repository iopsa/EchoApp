const KEY = "localclone-clones"; // new package identity: old app records do not carry over
const FIRST_RUN_KEY = "localclone-first-run-note-seen";
const PKG_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/;
let loadNotice = "";
const OPTION_WHITELIST = new Set(["versionName","nativeHooksMode","preset",
  "intentScheme","intentHost","forceLocale","ruleId","ruleName","themeStyle",
  "versionCode","orientation","iconTintRgb","iconRotateDegrees",
  "iconBadgeNumber","splashColorRgb","minSdkOverride","targetSdkOverride",
  "hideFromLauncher","disableBootReceivers","usePickedIcon","iconGrayscale",
  "iconFlipHorizontal","mergeSplits","slimClone","removeDeepLinkFilters",
  "debuggable","allowBackup","largeHeap","usesCleartextTraffic",
  "resizeableActivity","hardwareAccelerated","supportsRtl",
  "extractNativeLibs","excludeFromRecents","removePermissions",
  "disableComponents","removeIntentFilters","strippedImages",
  "colorEdits","stringEdits","hexReplacements","drawableReplacements",
  "replacementIconDataUri","splashImageDataUri","splashColorName",
  "shortcutAlias"]);
let optionsTooLargeNotice = "";

// localStorage can throw (quota, disabled storage); never let it kill the UI.
function safeGet(key) { try { return localStorage.getItem(key); } catch (e) { return null; } }
function safeSet(key, value) { try { localStorage.setItem(key, value); return true; } catch (e) { return false; } }

// --- Clone note (0.27.18) ---
// Update/edit read a small internal note about the clone instead of
// depending on the stored clone APK file. The note lives inside the
// clone record (internal storage, Full backup carries it) and a
// compact copy without icon image/key is stamped into the clone.
// CLONE_NOTE_BEGIN
const STAMP_OPTION_DROP = new Set(["replacementIconDataUri",
  "splashImageDataUri", "drawableReplacements", "strippedImages",
  "stampOptions", "stampName"]);
function iconKindOf(o) {
  o = o || {};
  if (o.usePickedIcon) return "custom";
  if (o.iconBadgeNumber > 0 || o.iconTintRgb >= 0 || o.iconGrayscale
      || o.iconFlipHorizontal || o.iconRotateDegrees) return "edited";
  return "original";
}
function buildCloneNote(rec) {
  const o = (rec && rec.options && typeof rec.options === "object")
    ? rec.options : null;
  return {
    v: 1,
    name: rec.name || "",
    originalPackage: rec.originalPackage || "",
    number: rec.number || 1,
    pkg: rec.pkg || "",
    preset: (o && o.preset) || "custom",
    iconKind: iconKindOf(o),
    sourceVersionName: rec.sourceVersionName || "",
    sourceVersionCode: rec.sourceVersionCode || 0,
    signerFingerprint: rec.signerFingerprint || "",
    options: o
  };
}
function noteOptions(c) {
  if (c && c.note && c.note.options
      && typeof c.note.options === "object") return c.note.options;
  return (c && c.options) || null;
}
// Compact stamp encoding: whitelisted options only, no icon image,
// no splash/drawable images, no key material. Shrinks by dropping
// bulky edit maps before giving up to a preset-only note.
function stampOptionsString(options) {
  const o = {};
  Object.keys(options || {}).forEach(k => {
    if (OPTION_WHITELIST.has(k) && !STAMP_OPTION_DROP.has(k)
        && options[k] !== undefined) o[k] = options[k];
  });
  let text = JSON.stringify(o);
  const dropOrder = ["hexReplacements", "stringEdits", "colorEdits",
    "removeIntentFilters", "disableComponents", "removePermissions"];
  for (const k of dropOrder) {
    if (text.length <= 6000) break;
    delete o[k];
    text = JSON.stringify(o);
  }
  if (text.length > 6000) {
    text = JSON.stringify({ preset: o.preset || "custom",
      nativeHooksMode: o.nativeHooksMode || "essential" });
  }
  return text;
}
function parseStampOptions(text) {
  if (typeof text !== "string" || !text || text.length > 8000) return null;
  let parsed;
  try { parsed = JSON.parse(text); } catch (e) { return null; }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return null;
  }
  const clean = {};
  Object.keys(parsed).forEach(k => {
    if (OPTION_WHITELIST.has(k) && !STAMP_OPTION_DROP.has(k)) {
      clean[k] = parsed[k];
    }
  });
  if (!Object.keys(clean).length) return null;
  // 0.27.20: keep the custom-icon flag (the image itself is not
  // stamped) so update/edit know to recover the icon from the
  // installed clone instead of reverting to the original icon.
  clean.usePickedIcon = parsed.usePickedIcon === true;
  clean.replacementIconDataUri = "";
  clean.splashImageDataUri = "";
  clean.drawableReplacements = {};
  return clean;
}
function roundedSize(bytes) {
  const n = Number(bytes) || 0;
  if (n >= 1048576) return Math.round(n / 1048576) + " MB";
  if (n >= 1024) return Math.round(n / 1024) + " KB";
  return n + " B";
}
const LOG_JARGON_RE = /whole-icon|anydpi|nodpi|task affinity|icon log:|icon entries|native libraries kept|package references rewritten|resource entries|vector layer|monochrome|density-scaled|signing key notice|device key certificate was encoded/i;
function plainLogNotes(lines) {
  const out = [];
  const seen = new Set();
  const push = t => {
    const key = t.toLowerCase();
    if (t && !seen.has(key)) { seen.add(key); out.push(t); }
  };
  (Array.isArray(lines) ? lines : []).forEach(raw => {
    let line = String(raw || "").trim();
    if (!line) return;
    line = line.replace(/^Split [^:]+:\s*/, "");
    if (/signature and Google checks cannot be bypassed/i.test(line)
        || /may verify its signature or original package/i.test(line)) {
      push("This app may check its signature or original package. "
        + "If it refuses to run, that cannot be fixed locally.");
      return;
    }
    if (/compatibility rule applied:\s*split-heavy/i.test(line)) {
      push("Split-heavy app rule applied.");
      return;
    }
    if (/^compatibility rule applied:/i.test(line)
        || /^rule applied:/i.test(line)) {
      push(line.replace(/^compatibility /i, "Compatibility "));
      return;
    }
    if (LOG_JARGON_RE.test(line)) return;
    if (/^(source:|preset:|signing key:|clone built:|package renamed|signed with|split part|no launcher icon|no icon entry|icon entries processed|compatibility: split part)/i
        .test(line)) return;
    push(line.length > 240 ? line.slice(0, 240) : line);
  });
  return out.slice(0, 12);
}
// Short human log shown on screen. Full technical lines are kept
// separately (most recent clone only) for Export log.
function cloneLogSummary(input) {
  const c = input || {};
  const lines = [];
  lines.push((c.name || "Clone") + " — clone ready");
  lines.push("Source: " + (c.originalPackage || "?")
    + (c.sourceVersionName ? " " + c.sourceVersionName : ""));
  lines.push("Clone: " + (c.pkg || "?"));
  const parts = Number(c.parts) || ((c.splitCount || 0) + 1);
  lines.push("Parts: " + parts
    + (parts > 1 ? " (base + " + (parts - 1) + " splits)" : "")
    + (c.sizeBytes ? ", " + roundedSize(c.sizeBytes) : ""));
  const preset = c.preset
    || (c.options && c.options.preset) || "custom";
  lines.push("Preset: " + preset.charAt(0).toUpperCase()
    + preset.slice(1));
  lines.push("Icon: " + (c.iconReplaced
    || iconKindOf(c.options) !== "original" ? "replaced" : "kept"));
  if (c.signingKeyMode || c.signingValidYear) {
    const signingLabel = c.signingKeyMode === "shared"
      ? "EchoApp shared key"
      : c.signingKeyMode === "software" ? "personal key"
      : c.signingKeyMode === "device" ? "device key"
      : (c.signingKeyMode || "key");
    lines.push("Signing: " + signingLabel
      + (c.signingValidYear
        ? ", valid to " + c.signingValidYear : ""));
  }
  const notes = plainLogNotes(c.notes || c.warnings || c.log || []);
  if (notes.length) {
    lines.push("");
    lines.push("Notes:");
    notes.forEach(n => lines.push("- " + n));
  }
  return lines;
}
// --- Icon recovery from installed clone (0.27.20) ---
// The custom icon image is not in the stamp and the internal note
// is lost on uninstall, but the final icon is embedded in the
// installed clone. Like App Cloner, read it back from there on
// update/edit/export-rebuild instead of reverting to the original
// icon. Fallback only: an explicit icon choice always wins.
// ICON_RECOVERY_BEGIN
function iconRecoveryNeeded(c, options) {
  const o = options || {};
  if (o.replacementIconDataUri) return false;
  if (o.usePickedIcon) return true;
  if (Array.isArray(o.strippedImages)
      && o.strippedImages.includes("icon")) return true;
  // Recovered record: stamp said custom/edited, or no options at
  // all (pre-stamp clone) so appearance is preserved as-is. A
  // recovered clone whose stamp says original icon is left alone
  // so it keeps following the original app's icon.
  if (c && c.recovered
      && (!noteOptions(c) || iconKindOf(o) !== "original")) {
    return true;
  }
  return false;
}
function applyRecoveredIcon(options, dataUri) {
  options.usePickedIcon = true;
  options.replacementIconDataUri = dataUri;
  // The recovered image is the final rendered icon: badge, tint,
  // grayscale, flip and rotate are already baked in, so clear
  // them instead of applying them a second time.
  options.iconBadgeNumber = 0;
  options.iconTintRgb = -1;
  options.iconGrayscale = false;
  options.iconFlipHorizontal = false;
  options.iconRotateDegrees = 0;
  if (Array.isArray(options.strippedImages)) {
    options.strippedImages = options.strippedImages
      .filter(x => x !== "icon");
    if (!options.strippedImages.length) {
      delete options.strippedImages;
    }
  }
  return options;
}
async function recoverIconFromInstalledClone(c, options, warnings) {
  if (!c || !c.pkg || !iconRecoveryNeeded(c, options)) return false;
  try {
    const r = await bridgeCall("extractCloneIcon", c.pkg);
    if (r && r.ok && typeof r.iconDataUri === "string"
        && r.iconDataUri.startsWith("data:image/")) {
      applyRecoveredIcon(options, r.iconDataUri);
      if (warnings) {
        warnings.push("Icon recovered from installed clone.");
      }
      return true;
    }
  } catch (e) { /* fall through to the plain note below */ }
  if (warnings) {
    warnings.push("Custom icon could not be recovered from the "
      + "installed clone. Original icon used.");
  }
  return false;
}
function storedNoteOptions(options) {
  const copy = Object.assign({}, options || {});
  delete copy.stampOptions;
  delete copy.stampName;
  return copy;
}
// ICON_RECOVERY_END
// CLONE_NOTE_END

// Validate/coerce one stored record. Existing records keep all their fields;
// entries that are not usable objects are dropped instead of crashing render.
function sanitizeRecord(c) {
  if (!c || typeof c !== "object" || Array.isArray(c)) return null;
  // Package identity is never truncated: an overlong/invalid package
  // makes the record unusable rather than silently pointing elsewhere.
  if (typeof c.pkg !== "string" || c.pkg.length > 255 || !PKG_RE.test(c.pkg)) return null;
  const rec = Object.assign({}, c);
  const capStr = (v, max) => typeof v === "string" ? v.slice(0, max) : "";
  rec.name = (typeof c.name === "string" && c.name ? c.name : c.pkg).slice(0, 200);
  rec.number = Number.isFinite(c.number) && c.number >= 1
    ? Math.min(999, Math.floor(c.number)) : 1;
  rec.label = (typeof c.label === "string" && c.label
    ? c.label : rec.name).slice(0, 200);
  // Stage 22 migration: old records stored label "Name #N"; the number
  // is only an EchoApp marker, so strip that exact suffix.
  if (rec.label === rec.name + " #" + rec.number) rec.label = rec.name;
  rec.path = typeof c.path === "string" && c.path && c.path.length <= 1000
    ? c.path : undefined;
  // Empty-string placeholders keep split part indexes (incomplete
  // bundle parts are marked, never renumbered).
  rec.paths = Array.isArray(c.paths)
    ? c.paths.filter(x => typeof x === "string" && x.length <= 1000).slice(0, 64)
    : (rec.path ? [rec.path] : undefined);
  if (!rec.path && rec.paths) rec.path = rec.paths.find(Boolean);
  rec.incomplete = c.incomplete === true
    || !!(rec.paths && rec.paths.some(x => !x));
  // 0.27.17: record rebuilt from an installed clone (no local APK
  // files, no saved options). Kept only while it has no paths;
  // a later rebuild/update that restores files clears it.
  rec.recovered = c.recovered === true && !rec.path
    ? true : undefined;
  rec.splitNames = Array.isArray(c.splitNames)
    ? c.splitNames.filter(x => typeof x === "string").slice(0, 64)
        .map(x => x.slice(0, 200)) : undefined;
  rec.signerFingerprint = capStr(c.signerFingerprint, 200) || undefined;
  rec.iconDataUri = (typeof c.iconDataUri === "string"
    && c.iconDataUri.startsWith("data:image/")
    && c.iconDataUri.length <= 400000) ? c.iconDataUri : undefined;
  rec.lastFailure = capStr(c.lastFailure, 500) || undefined;
  rec.splitCount = Number.isFinite(c.splitCount) && c.splitCount >= 0
    ? Math.min(63, Math.floor(c.splitCount)) : 0;
  if (rec.paths && rec.paths.length) {
    rec.splitCount = Math.max(rec.splitCount, rec.paths.length - 1);
    if (rec.splitCount + 1 > rec.paths.length) rec.incomplete = true;
  } else if (rec.splitCount > 0) {
    rec.incomplete = true;
  }
  rec.sizeBytes = Number.isFinite(c.sizeBytes) && c.sizeBytes >= 0 ? c.sizeBytes : 0;
  rec.status = capStr(c.status, 100);
  rec.originalPackage = PKG_RE.test(c.originalPackage || "") ? c.originalPackage : "";
  rec.sourceVersionCode = Number.isFinite(c.sourceVersionCode) && c.sourceVersionCode >= 0 ? c.sourceVersionCode : 0;
  rec.sourceVersionName = capStr(c.sourceVersionName, 100);
  rec.created = capStr(c.created, 64) || undefined;
  rec.updated = capStr(c.updated, 64) || undefined;
  // Pending-update proof fields (stage 17): keep only sane numbers/flags.
  ["pendingSourceVersionCode", "pendingCloneVersionCode",
   "pendingPreviousCloneVersionCode", "pendingBuiltAt", "installOpenedAt"]
    .forEach(k => {
      if (Number.isFinite(c[k]) && c[k] >= 0) rec[k] = c[k];
      else delete rec[k];
    });
  rec.pendingSourceVersionName = capStr(c.pendingSourceVersionName, 100) || undefined;
  rec.pendingInstallConfirmed = c.pendingInstallConfirmed === true ? true : undefined;
  rec.options = null;
  const rawOptions = (c.options && typeof c.options === "object"
      && !Array.isArray(c.options)) ? c.options
    : (c.note && c.note.options && typeof c.note.options === "object"
      && !Array.isArray(c.note.options)) ? c.note.options : null;
  if (rawOptions) {
    rec.options = {};
    Object.keys(rawOptions).forEach(k => {
      if (OPTION_WHITELIST.has(k)) rec.options[k] = rawOptions[k];
    });
  }
  if (rec.options) {
    try {
      if (JSON.stringify(rec.options).length > 2000000) {
        rec.options = null;
        optionsTooLargeNotice = "Stored options for " + rec.pkg
          + " options were too large and dropped. Recreate to restore.";
      }
    } catch (e) { rec.options = null; }
  }
  Object.keys(rec).forEach(k => {
    if (typeof rec[k] === "string" && rec[k].length > 1000
        && k !== "path") rec[k] = rec[k].slice(0, 1000);
  });
  rec.log = Array.isArray(c.log)
    ? c.log.filter(x => typeof x === "string").slice(-60)
        .map(x => x.length > 300 ? x.slice(0, 300) : x)
    : [];
  // 0.27.18: short summary for screen; full technical log only on
  // the most recent clone (enforced when a clone is built).
  rec.logSummary = Array.isArray(c.logSummary)
    ? c.logSummary.filter(x => typeof x === "string").slice(0, 40)
        .map(x => x.slice(0, 500))
    : undefined;
  rec.fullLog = Array.isArray(c.fullLog) && c.fullLog.length
    ? c.fullLog.filter(x => typeof x === "string").slice(-400)
        .map(x => x.slice(0, 2000))
    : undefined;
  rec.note = buildCloneNote(rec);
  return rec;
}
const load = () => {
  try {
    const parsed = JSON.parse(safeGet(KEY));
    if (!Array.isArray(parsed)) return [];
    const seen = new Set();
    const out = [];
    let dropped = 0;
    parsed.forEach(raw => {
      const rec = sanitizeRecord(raw);
      if (!rec || seen.has(rec.pkg) || out.length >= 1000) {
        dropped++; return;
      }
      seen.add(rec.pkg);
      out.push(rec);
    });
    if (dropped) loadNotice = dropped
      + " invalid/duplicate clone record(s) were ignored.";
    return out;
  } catch (e) { return []; }
};

// Picked icon/splash/drawable images live inside record options as data URIs.
// Cap what is persisted so a few clones cannot blow the ~5 MB WebView quota:
// oversized images are stripped from the stored copy only (the clone being
// built still uses the full image) and noted in options.strippedImages so an
// update can warn that the original image will be used instead.
const MAX_STORED_IMAGE_CHARS = 180000;
const MAX_STORED_IMAGES_PER_RECORD = 380000;
// 0.27.8: the picked icon is stored as a lossless 512px PNG (no
// JPEG recompression, no shrink-to-fit blur), so it gets its own
// larger cap. A detailed 512px photo PNG is ~550k chars; the cap
// covers worst-case noise. Quota failure still falls back to the
// aggressive slim below with a visible stripped-image warning.
const MAX_ICON_IMAGE_CHARS = 1600000;
let lastSaveStripped = [];
function slimRecordForStorage(rec, aggressive) {
  const copy = JSON.parse(JSON.stringify(rec));
  // Note options duplicate record options; stored once, the note
  // is rehydrated from options on load (sanitizeRecord).
  if (copy.note) delete copy.note.options;
  const o = copy.options;
  if (!o || typeof o !== "object") return copy;
  const perImage = aggressive ? 30000 : MAX_STORED_IMAGE_CHARS;
  const iconCap = aggressive ? 30000 : MAX_ICON_IMAGE_CHARS;
  const totalCap = aggressive ? 60000
    : MAX_STORED_IMAGES_PER_RECORD + MAX_ICON_IMAGE_CHARS;
  const stripped = new Set(Array.isArray(o.strippedImages) ? o.strippedImages : []);
  const images = [];
  if (typeof o.replacementIconDataUri === "string" && o.replacementIconDataUri)
    images.push(["icon", () => o.replacementIconDataUri, v => { o.replacementIconDataUri = v; if (!v) o.usePickedIcon = false; }, iconCap]);
  if (typeof o.splashImageDataUri === "string" && o.splashImageDataUri)
    images.push(["splash image", () => o.splashImageDataUri, v => { o.splashImageDataUri = v; }, perImage]);
  if (o.drawableReplacements && typeof o.drawableReplacements === "object")
    Object.keys(o.drawableReplacements).forEach(name => {
      if (typeof o.drawableReplacements[name] === "string" && o.drawableReplacements[name])
        images.push(["drawable " + name, () => o.drawableReplacements[name],
          v => { if (v) o.drawableReplacements[name] = v; else delete o.drawableReplacements[name]; }, perImage]);
    });
  images.sort((a, b) => b[1]().length - a[1]().length); // largest first
  let total = images.reduce((sum, img) => sum + img[1]().length, 0);
  images.forEach(([label, get, set, cap]) => {
    if (get().length > cap || total > totalCap) {
      total -= get().length;
      set("");
      stripped.add(label);
      lastSaveStripped.push({ pkg: copy.pkg || "", label });
    }
  });
  if (stripped.size) o.strippedImages = Array.from(stripped);
  if (aggressive && Array.isArray(copy.log)) copy.log = copy.log.slice(-20);
  return copy;
}
// Returns true on success. On quota failure retries once with aggressively
// slimmed records; never throws, so saving can never block an install.
function save(list) {
  const seenSave = new Set();
  const records = (Array.isArray(list) ? list : [])
    .map(sanitizeRecord).filter(rec => {
      if (!rec || seenSave.has(rec.pkg) || seenSave.size >= 1000) {
        return false;
      }
      seenSave.add(rec.pkg);
      return true;
    });
  lastSaveStripped = [];
  try {
    const stored = JSON.stringify(records.map(r => slimRecordForStorage(r, false)));
    localStorage.setItem(KEY, stored);
    mirrorStateSoon("records", stored);
    return true;
  } catch (e) { /* fall through to aggressive slimming */ }
  // Reset so the aggressive retry does not duplicate the first
  // attempt's stripped-image notes.
  lastSaveStripped = [];
  try {
    const stored = JSON.stringify(records.map(r => slimRecordForStorage(r, true)));
    localStorage.setItem(KEY, stored);
    mirrorStateSoon("records", stored);
    return true;
  } catch (e) { return false; }
}
// Stripped-image note for one record (focusPkg) or, without one, for
// every record stripped by the last save, deduplicated and named by
// package so a warning never blames the wrong clone.
function saveWarningText(focusPkg) {
  const seen = new Set();
  const items = [];
  lastSaveStripped.forEach(entry => {
    const pkg = typeof entry === "string" ? "" : (entry.pkg || "");
    const label = typeof entry === "string" ? entry : entry.label;
    if (focusPkg && pkg !== focusPkg) return;
    const key = pkg + "\n" + label;
    if (seen.has(key)) return;
    seen.add(key);
    items.push(focusPkg || !pkg ? label : label + " (" + pkg + ")");
  });
  return items.length
    ? " Note: " + items.join(", ") + " too large to store. Original used on update."
    : "";
}

// --- Native bridge (CloneBridge.java) ---
const pending = {};
let cbSeq = 0;
window.__cloneCallback = (id, json) => {
  const entry = pending[id];
  if (!entry) return; // late callback after a timeout: ignore
  delete pending[id];
  clearTimeout(entry.timer);
  try { entry.resolve(JSON.parse(json)); } catch (e) { entry.reject(e); }
};
// A native callback that never arrives must not lock the overlay forever.
// Picker/installer calls wait on the user, so they get a long budget; the
// timeout only fires when the bridge is truly stuck.
// Timeouts are aligned to be >= the native operation they wait for:
// a JS timeout does NOT cancel native work, so firing early only
// frees the UI while the bridge is still busy (and can orphan a
// built clone or report a data import failed after it succeeded).
// Native budgets: PackageInstaller session 15 min (after parts are
// written), run-as 15 min per leg (import = backup + import +
// possible rollback = 3 legs), pending picker slot 10 min, busy
// guard stale after 60 min. createClone has no native timeout, so
// it gets the full busy-guard budget.
const BRIDGE_TIMEOUTS_MS = {
  getAppIcon: 60000, signingKeyInfo: 60000,
  installedVersions: 60000, installedPackageNames: 60000, cloneDataInfo: 60000,
  listInstalledApps: 180000,
  useExportableKey: 300000, useDeviceKey: 300000,
  pickIcon: 900000, exportRecords: 900000, importRecords: 900000,
  exportTextFile: 900000, importTextFile: 900000,
  exportSigningKey: 900000, importSigningKey: 900000,
  selectInstalledApp: 1800000, // copying base + splits (free-space capped)
  pickApk: 2400000, // user picker time + copying picked parts
  installClone: 1800000, // writing parts + 15 min session confirmation
  exportApp: 1800000, // streaming a large split clone to Documents
  exportCloneData: 1500000, // one 15 min run-as leg + validate/copy
  importCloneData: 3300000, // backup + import + rollback run-as legs
  exportCloneBundle: 3600000, importCloneBundle: 3600000,
  finalizeBundleImport: 900000, discardBundleImport: 300000,
  deleteCloneFiles: 300000,
  createClone: 3600000,
  mirrorState: 60000, loadMirror: 60000, storageInfo: 60000,
  cleanupOrphans: 300000, scanOrphanClones: 300000,
  scanInstalledClones: 120000, openInstalledApp: 60000,
  clearKeyWarning: 60000, applyImportedBackupKey: 300000,
  clearPendingInstall: 60000,
  checkForUpdate: 60000,
  downloadUpdate: 1800000 // download + verify, slow networks
};
const BRIDGE_USER_TIMEOUT_MS = 900000; // SAF pickers, installer confirmation
function waitForBridge(method, timeoutMs) {
  // The native side attaches in onWebViewCreate, before page load, so
  // this normally resolves instantly. The wait only covers a slow
  // WebView start / fallback attach instead of failing immediately.
  return new Promise(resolve => {
    const started = Date.now();
    (function check() {
      if (window.LocalClone && typeof window.LocalClone[method] === "function") resolve(true);
      else if (Date.now() - started >= timeoutMs) resolve(false);
      else setTimeout(check, 200);
    })();
  });
}
const progressHandlers = {};
window.__cloneProgress = (id, json) => {
  const fn = progressHandlers[id];
  if (!fn) return;
  try { fn(JSON.parse(json)); } catch (e) {}
};
async function bridgeCall(method, ...args) {
  return bridgeCallP(method, null, ...args);
}
let activeLoadingOp = null; // {cancelled, bridgeIds:Set} for Stop
function cancelledError() {
  const e = new Error("Stopped.");
  e.cancelled = true;
  return e;
}
function isCancelled(e) { return !!(e && e.cancelled); }
async function bridgeCallP(method, onProgress, ...args) {
  if (activeLoadingOp && activeLoadingOp.cancelled) throw cancelledError();
  if (!window.LocalClone || typeof window.LocalClone[method] !== "function") {
    const ready = await waitForBridge(method, 10000);
    if (!ready) throw new Error("Native bridge unavailable (not running in the Android app).");
  }
  return new Promise((resolve, reject) => {
    const id = "cb" + (++cbSeq);
    const timeoutMs = BRIDGE_TIMEOUTS_MS[method] || BRIDGE_USER_TIMEOUT_MS;
    const timer = setTimeout(() => {
      delete pending[id];
      delete progressHandlers[id];
      // Honest timeout: native work is not cancelled by this timer.
      // It may still be running, or may already have finished, so
      // the user must check before retrying (a blind retry could
      // duplicate a clone or repeat a data import).
      const err = new Error("EchoApp stopped waiting for \"" + method
        + "\" after " + Math.round(timeoutMs / 60000) + " minutes. "
        + "The operation may still be running on the device or may "
        + "already have finished - it was NOT cancelled. Check the "
        + "Cloned list / the clone itself before retrying, and wait "
        + "a bit if another operation reports it is still busy.");
      err.bridgeTimeout = true;
      err.bridgeMethod = method;
      badgeRecheckQueued = true;
      reject(err);
    }, timeoutMs);
    pending[id] = { resolve, reject, timer };
    if (onProgress) progressHandlers[id] = onProgress;
    const op = activeLoadingOp;
    if (op) op.bridgeIds.add(id);
    const settleCleanup = () => {
      delete progressHandlers[id];
      if (op) op.bridgeIds.delete(id);
    };
    const origResolve = resolve, origReject = reject;
    resolve = v => { settleCleanup(); origResolve(v); };
    reject = e => { settleCleanup(); origReject(e); };
    pending[id] = { resolve, reject, timer };
    try {
      window.LocalClone[method](id, ...args);
    } catch (e) {
      delete pending[id];
      clearTimeout(timer);
      reject(e);
    }
  });
}

const $ = id => document.getElementById(id);
function debounce(fn, ms) {
  let timer = null;
  return (...args) => {
    clearTimeout(timer);
    timer = setTimeout(() => fn(...args), ms || 150);
  };
}

// --- Center loading overlay + busy guard ---
// Every async process goes through withLoading(): overlay blocks interaction,
// duplicate triggers return {skipped:true} (callers must honor it and not
// report success), bridge calls time out instead of hanging, and the overlay
// always hides afterwards (success, error, or cancellation).
let busy = false;
let badgeRecheckQueued = false;
let stageTimer = null;

function setProgress(pct, label) {
  const wrap = $("loading-progress");
  if (!wrap) return;
  if (pct == null || !Number.isFinite(pct)) { wrap.hidden = true; return; }
  const clamped = Math.max(0, Math.min(100, Math.round(pct)));
  wrap.hidden = false;
  $("loading-bar-fill").style.width = clamped + "%";
  const bar = $("loading-bar");
  if (bar) bar.setAttribute("aria-valuenow", String(clamped));
  $("loading-progress-label").textContent = label || (clamped + "%");
}
let focusBeforeLoading = null;
// Shared inert stack: loading overlay and modals (log/choice, possibly
// nested) each hold a named token; background is inert while ANY token
// is held, so closing one layer never un-inerts another still open.
const inertTokens = new Set();
function applyInert() {
  const inert = inertTokens.size > 0;
  document.querySelectorAll("main, header, .tabbar").forEach(el => {
    try { el.inert = inert; } catch (e) { /* older WebView */ }
    if (inert) el.setAttribute("aria-hidden", "true");
    else el.removeAttribute("aria-hidden");
  });
}
function acquireInert(token) { inertTokens.add(token); applyInert(); }
function releaseInert(token) { inertTokens.delete(token); applyInert(); }
function showLoading(title, sub) {
  $("loading-title").textContent = title || "Working…";
  $("loading-sub").textContent = sub || "";
  setProgress(null);
  $("loading-overlay").hidden = false;
  focusBeforeLoading = document.activeElement;
  acquireInert("loading");
  const card = document.querySelector(".loading-card");
  if (card) { card.setAttribute("tabindex", "-1"); card.focus(); }
}
// progress: optional {pct, label}; a manual progress update stops the
// automatic stage cycler so it cannot overwrite a real per-item value.
function setLoading(title, sub, progress) {
  if (title) $("loading-title").textContent = title;
  $("loading-sub").textContent = sub || "";
  if (progress) {
    if (stageTimer) { clearInterval(stageTimer); stageTimer = null; }
    setProgress(progress.pct, progress.label);
  }
}
function hideLoading() {
  if (stageTimer) { clearInterval(stageTimer); stageTimer = null; }
  $("loading-overlay").hidden = true;
  const stop = $("loading-stop");
  if (stop) stop.hidden = true;
  releaseInert("loading");
  if (focusBeforeLoading && focusBeforeLoading.focus
      && document.contains(focusBeforeLoading)) focusBeforeLoading.focus();
  focusBeforeLoading = null;
}

// Runs fn while showing the overlay. Returns {skipped:true} if another
// process is already running (double-tap protection). `stages` optionally
// cycles descriptive sub-status text during long single bridge calls.
async function withLoading(title, sub, fn, stages) {
  if (busy) return { skipped: true };
  busy = true;
  const op = { cancelled: false, bridgeIds: new Set() };
  activeLoadingOp = op;
  showLoading(title, sub);
  showStopButton(true);
  if (stages && stages.length) {
    // Deterministic stage-based estimate: the bridge reports no byte
    // progress, so the % only reflects which stage we believe we are
    // in, and the label says so honestly.
    let i = 0;
    const showStage = () => {
      $("loading-sub").textContent = stages[i];
      // Cap the estimate at 95%: the last stage is not done until
      // the bridge call actually returns.
      const pct = Math.min(95, (i + 1) / stages.length * 100);
      setProgress(pct,
        "Stage " + (i + 1) + "/" + stages.length + " · ~"
        + Math.round(pct) + "% (estimate)");
    };
    showStage();
    stageTimer = setInterval(() => {
      i = Math.min(i + 1, stages.length - 1);
      showStage();
    }, 2600);
  }
  try {
    return await fn();
  } catch (e) {
    if (isCancelled(e) || op.cancelled) return { cancelled: true };
    throw e;
  } finally {
    // Only the current op owns the overlay: a stopped op finishing
    // late must not hide a newer op's overlay.
    if (activeLoadingOp === op) {
      activeLoadingOp = null;
      busy = false;
      hideLoading();
    }
    if (badgeRecheckQueued && !busy) { badgeRecheckQueued = false; checkCloneUpdates(); }
  }
}
// Stop: close the overlay NOW, reject the waiting bridge call(s) and
// tell native to cancel (download disconnects + deletes the partial
// file, install session is abandoned, a build result is discarded
// instead of opening the installer).
function stopActiveLoading() {
  const op = activeLoadingOp;
  if (!op || op.cancelled) return;
  op.cancelled = true;
  stopAfterCurrent = true;
  for (const id of Array.from(op.bridgeIds)) {
    try {
      if (window.LocalClone
          && typeof window.LocalClone.cancelOperation === "function") {
        window.LocalClone.cancelOperation(id);
      }
    } catch (e) { /* native cancel is best-effort; UI stops anyway */ }
    const p = pending[id];
    if (p) {
      clearTimeout(p.timer);
      delete pending[id];
      delete progressHandlers[id];
      p.reject(cancelledError());
    }
  }
  op.bridgeIds.clear();
  activeLoadingOp = null;
  busy = false;
  hideLoading();
  toast("Stopped.");
}

// --- Toast (replaces alert for validation / errors) ---
let toastTimer = null;
function toast(message) {
  const el = $("toast");
  let text = String(message || "")
    .replace(/\s*[-—:]?\s*Preview only[^.]*\.?/gi, "")
    .replace(/\s+/g, " ").trim();
  const seen = new Set();
  text = text.split(/(?<=\.)\s+/).filter(part => {
    const key = part.trim().toLowerCase();
    if (!key || seen.has(key)) return false;
    seen.add(key); return true;
  }).join(" ");
  // Toasts stay short (user decision): detail belongs in the
  // clone Log, never a wall of engine warnings on screen.
  if (text.length > 160) text = text.slice(0, 157).trimEnd() + "…";
  el.textContent = text;
  el.hidden = false;
  if (toastTimer) clearTimeout(toastTimer);
  const ms = Math.min(12000, Math.max(3400, 2200 + text.length * 45));
  toastTimer = setTimeout(() => { el.hidden = true; }, ms);
}

// Diagnostics log stored with each clone record (stage 13), capped.
function capLog(lines) {
  if (!Array.isArray(lines)) return [];
  // Keep the tail: errors and warnings land at the end of the log.
  // No mid-line ellipsis: a cut line reads as broken information.
  return lines.slice(-60).map(l => String(l).slice(0, 500));
}
function capFullLog(lines) {
  if (!Array.isArray(lines)) return [];
  return lines.slice(-400).map(l => String(l).slice(0, 2000));
}
// Full technical log is kept for the most recent clone only;
// every other record keeps just its short summary.
function keepFullLogOnlyFor(list, pkg) {
  (list || []).forEach(rec => {
    if (rec.pkg !== pkg) delete rec.fullLog;
  });
}
let currentLogClone = null;
// Mirror of ApksExport.fileName for the hint text only; the
// bridge returns the actual saved path for the toast.
function exportAppFileName(c) {
  const parts = (c.paths || [c.path]).filter(Boolean).length;
  let name = String(c.name || "Clone")
    .replace(/[\\/:*?"<>|\u0000-\u001f\u007f]/g, " ")
    .replace(/\s+/g, " ").trim()
    .replace(/^[.-]+|[.-]+$/g, "").trim();
  if (name.length > 80) name = name.slice(0, 80).trim();
  if (!name) name = "Clone";
  return name + (parts > 1 ? ".apks" : ".apk");
}
function showCloneLog(c) {
  currentLogClone = c;
  const exportStatus = $("log-export-app-status");
  const exportBtn = $("log-export-app");
  const hasFiles = (c.paths || [c.path]).filter(Boolean).length > 0;
  // Export works from stored files, or by rebuilding from the
  // clone note + installed original (0.27.18).
  const canRebuild = !!(c.originalPackage && noteOptions(c));
  if (exportBtn) exportBtn.hidden = !(hasFiles || canRebuild);
  if (exportStatus) {
    exportStatus.hidden = !(hasFiles || canRebuild);
    exportStatus.textContent = hasFiles
      ? "Saves to Documents/EchoApp/Apps/" + exportAppFileName(c)
      : canRebuild
        ? "Rebuilds from clone note, saves to Documents/EchoApp/Apps/"
          + exportAppFileName(c)
        : "";
  }
  const editBtn = $("log-edit-clone");
  if (editBtn) editBtn.hidden = !c.originalPackage;
  const saveBtn = $("log-save-rule");
  if (saveBtn) {
    const canSave = !!(c.originalPackage && noteOptions(c));
    saveBtn.hidden = !canSave;
    if (canSave) saveBtn.textContent = "Save as rule";
  }
  $("log-title").textContent = "Clone log — " + c.name + " #" + c.number;
  const summary = (Array.isArray(c.logSummary) && c.logSummary.length)
    ? c.logSummary
    : cloneLogSummary(Object.assign({}, c, {
        options: noteOptions(c), log: c.log || [] }));
  $("log-body").textContent = (c.lastFailure
    ? ["Last failure: " + c.lastFailure, ""] : [])
    .concat(summary).join("\n");
  $("log-modal").hidden = false;
  openModal("log-modal");
  $("log-close").focus();
}
let lastFocusedBeforeModal = null;
const modalStack = []; // [{id, prevFocus}] nested log -> choice etc.
function openModal(id) {
  if (modalStack.some(m => m.id === id)) return;
  modalStack.push({ id, prevFocus: document.activeElement });
  lastFocusedBeforeModal = modalStack[0].prevFocus;
  acquireInert("modal:" + id);
}
function closeModalLayer(id) {
  const idx = modalStack.findIndex(m => m.id === id);
  if (idx < 0) return; // already closed: never double-release
  const wasTop = idx === modalStack.length - 1;
  modalStack.splice(idx, 1);
  releaseInert("modal:" + id);
  if (modalStack.length) {
    // A modal underneath is still open: keep focus inside it.
    if (wasTop) {
      const under = $(modalStack[modalStack.length - 1].id);
      const btn = under && under.querySelector("button");
      if (btn) btn.focus();
    }
    lastFocusedBeforeModal = modalStack[0].prevFocus;
  } else {
    if (lastFocusedBeforeModal && lastFocusedBeforeModal.focus
        && document.contains(lastFocusedBeforeModal)) {
      lastFocusedBeforeModal.focus();
    }
    lastFocusedBeforeModal = null;
  }
}
function closeLogModal() {
  if ($("log-modal").hidden) return;
  $("log-modal").hidden = true;
  closeModalLayer("log-modal");
}

// In-page choice dialog (no dependence on WebView confirm()/alert()).
// Resolves to the chosen button value, or null on Escape/backdrop/Cancel.
let choiceResolve = null;
function choiceDialog(title, body, buttons) {
  return new Promise(resolve => {
    if (choiceResolve) { const prev = choiceResolve; choiceResolve = null; prev(null); }
    choiceResolve = resolve;
    $("choice-title").textContent = title;
    $("choice-body").textContent = body;
    const box = $("choice-buttons");
    box.innerHTML = "";
    buttons.forEach(b => {
      const btn = document.createElement("button");
      btn.textContent = b.label;
      btn.className = b.danger ? "primary danger-btn" : (b.primary ? "primary" : "ghost");
      btn.addEventListener("click", () => closeChoiceDialog(b.value));
      box.appendChild(btn);
    });
    $("choice-modal").hidden = false;
    openModal("choice-modal");
    const first = box.querySelector("button");
    if (first) first.focus();
  });
}
function closeChoiceDialog(value) {
  if ($("choice-modal").hidden) return;
  $("choice-modal").hidden = true;
  closeModalLayer("choice-modal");
  if (choiceResolve) { const r = choiceResolve; choiceResolve = null; r(value); }
}
document.addEventListener("keydown", (e) => {
  if (!$("choice-modal").hidden) {
    if (e.key === "Escape") closeChoiceDialog(null);
    if (e.key === "Tab") trapTab(e, $("choice-modal"));
  } else if (!$("log-modal").hidden) {
    if (e.key === "Escape") closeLogModal();
    if (e.key === "Tab") trapTab(e, $("log-modal"));
  }
});
function trapTab(e, container) {
  const focusables = Array.from(container.querySelectorAll("button, [tabindex]"))
    .filter(el => !el.disabled && el.offsetParent !== null);
  if (!focusables.length) return;
  const first = focusables[0], last = focusables[focusables.length - 1];
  if (e.shiftKey && document.activeElement === first) { e.preventDefault(); last.focus(); }
  else if (!e.shiftKey && document.activeElement === last) { e.preventDefault(); first.focus(); }
}

// Single-APK installs use ACTION_VIEW: bridge ok:true there only
// means the installer was OPENED (installed:false, confirmed:false),
// never that installation finished. Split session installs report
// installed/confirmed:true only on system success. Every caller
// must use these helpers instead of treating ok as success.
function installConfirmed(inst) {
  return !!(inst && inst.ok && (inst.installed === true || inst.confirmed === true));
}
function installOpenedOnly(inst) {
  return !!(inst && inst.ok && !installConfirmed(inst));
}
const INSTALL_OPENED_NOTE = "Confirm install. Cancelled? Tap Install in Cloned.";

function go(screen) {
  if (typeof setupLocked !== "undefined" && setupLocked) return;
  document.body.dataset.screen = screen;
  document.querySelectorAll(".screen").forEach(s => s.classList.toggle("active", s.id === "screen-" + screen));
  document.querySelectorAll(".tabbar button").forEach(b => {
    const active = b.dataset.go === screen;
    b.classList.toggle("active", active);
    if (active) b.setAttribute("aria-current", "page");
    else b.removeAttribute("aria-current");
  });
  window.scrollTo({ top: 0 });
  const heading = document.querySelector("#screen-" + screen + " h2");
  if (heading) heading.focus({ preventScroll: true });
  updateHomeCounts();
  if (screen === "settings") refreshStoragePanel();
  if (screen === "clones") {
    try { renderClones(); } catch (e) { /* keep nav working */ }
    checkCloneUpdates();
    // Fresh install (no records): offer installed clones once;
    // dismissal is remembered, manual scan lives in Settings.
    if (!load().length) offerInstalledCloneDetection(false);
  }
  if (screen === "apps" && typeof loadApps === "function") loadApps(false);
}
document.querySelectorAll("[data-go]").forEach(el => el.addEventListener("click", () => { if (!busy && !setupLocked) go(el.dataset.go); }));

let picked = null;
let sourceGen = 0; // bumped on every source change; stale async work checks it
let pkgEdited = false;
let cloneNumber = 1;
// Device-feedback 0.25.1: ALL mutable UI state is declared here, before
// any handler/init can run. Previously splashImageDataUri (line ~3918)
// and the icon queue (line ~4711) were declared far below the functions
// that use them; if any top-level init threw on device, script execution
// stopped before those declarations and selecting an app / loading icons
// died with TDZ ReferenceErrors (user screenshots 2026-12-27).
let sourceIconImg = null;
let pickedIconImg = null;
let usePickedIcon = false;
let pickedIconDataUri = null;
let tintEnabled = false;
let bootReceiversOff = false;
let sourceComponents = [];
const selectedComponents = new Set();
let currentPreset = "balanced";
let sourceColors = [];
let sourceStrings = [];
let stringEditsMap = {};
let colorEditsMap = {};
let keyMode = null;
let keyStatusGen = 0;
let appliedRule = null;
let sourceMeta = null;
let bundledRulesCache = null;
let userRulesCacheKey = null;
let userRulesCache = [];
let sourceDrawables = [];
let drawableReplacementMap = {};
let splashImageDataUri = null;
let splashColorRgbValue = -1;
let forceLocaleValue = "";
let selectedPermissions = new Set();
let sourcePermissions = [];
let keyFingerprint = "";
let keyHasExportable = false;
// Signing-key note from the bridge (e.g. software-key fallback).
// Log only, never a toast (user decision 2026-12-30).
let keyWarningNote = "";
let stopAfterCurrent = false;
let mirrorTimers = {};
let mirrorWarned = false;
let mirrorPending = {};
let iconLoadActive = 0;
const iconLoadQueue = [];
let editingClonePkg = null; // set by Cloned Apps > Edit; guards auto-number

function echoPackage(origin, num) { return origin + ".echo" + num; }
const MAX_CLONE_NUMBER = 999;
function setCloneNumber(num) {
  cloneNumber = Math.min(MAX_CLONE_NUMBER, Math.max(1, Math.floor(num) || 1));
  $("clone-number-value").value = String(cloneNumber);
  $("num-down").disabled = cloneNumber <= 1;
  $("num-up").disabled = cloneNumber >= MAX_CLONE_NUMBER;
  preview();
  drawIconPreview();
}
function preview() {
  if (!pkgEdited) {
    const origin = $("pkg-origin").value.trim() || "com.example.app";
    $("pkg-preview").value = echoPackage(origin, cloneNumber);
  }
  updateEditBanner();
}
// --- Edit existing clone in place (0.25.2) ---
// Pure decision helpers (unit-tested in tests/test-device-feedback.js):
// choosing a package that already has a record for the SAME original
// is an edit/update of that clone, not a duplicate to block. A record
// for a different original stays blocked for safety.
function existingCloneForPackage(records, newPkg, originalPackage) {
  const rec = (records || []).find(c => c && c.pkg === newPkg);
  if (!rec) return { kind: "none", record: null };
  if (rec.originalPackage && originalPackage
      && rec.originalPackage !== originalPackage) {
    return { kind: "mismatch", record: rec };
  }
  if (!rec.originalPackage && originalPackage
      && !newPkg.startsWith(originalPackage + ".echo")) {
    return { kind: "mismatch", record: rec };
  }
  return { kind: "edit", record: rec };
}
function effectiveCloneVersion(rec) {
  const o = (rec && rec.options) || {};
  return {
    versionName: o.versionName || (rec && rec.sourceVersionName) || "",
    versionCode: o.versionCode > 0 ? o.versionCode
      : ((rec && rec.sourceVersionCode) || 0)
  };
}
// Editing icon/options must not change the existing clone's version.
// Preserve it (actual installed version wins over the record) unless
// the user explicitly changed the Version name/code fields away from
// the saved override. The forced preserve override is build-only:
// stored options keep the explicit fields, so a later source Update
// can still bump the version.
function editVersionOptions(rec, fieldName, fieldCode, installed) {
  const saved = (rec && rec.options) || {};
  const savedName = saved.versionName || "";
  const savedCode = saved.versionCode > 0 ? saved.versionCode : -1;
  const explicit = (fieldName || "") !== savedName
    || (fieldCode > 0 ? fieldCode : -1) !== savedCode;
  const existing = installed && installed.versionCode > 0
    ? { versionName: installed.versionName || "",
        versionCode: installed.versionCode }
    : effectiveCloneVersion(rec);
  if (explicit) {
    return { versionName: fieldName || "",
      versionCode: fieldCode > 0 ? fieldCode : -1,
      preserved: false, existing };
  }
  if (existing.versionCode > 0) {
    return { versionName: existing.versionName,
      versionCode: existing.versionCode, preserved: true, existing };
  }
  return { versionName: fieldName || "",
    versionCode: fieldCode > 0 ? fieldCode : -1,
    preserved: false, existing };
}
function mergeEditedRecord(rec, patch) {
  return Object.assign({}, rec, patch, {
    pkg: rec.pkg, number: rec.number,
    originalPackage: rec.originalPackage,
    sourceVersionCode: rec.sourceVersionCode,
    sourceVersionName: rec.sourceVersionName,
    created: rec.created
  });
}
function upsertRecord(list, rec) {
  const idx = list.findIndex(c => c.pkg === rec.pkg);
  if (idx >= 0) list[idx] = rec; else list.push(rec);
  return list;
}
function currentEditState() {
  if (!picked) return { kind: "none", record: null };
  return existingCloneForPackage(load(),
    $("pkg-preview").value.trim(), picked.packageName);
}
function updateEditBanner() {
  const banner = $("edit-banner");
  if (!banner) return;
  const state = currentEditState();
  const fab = $("create-clone");
  if (state.kind === "edit") {
    const v = effectiveCloneVersion(state.record);
    banner.hidden = false;
    banner.textContent = "Editing echo" + state.record.number
      + " — updates in place. Version stays " + (v.versionName || "-") + ".";
    if (fab) { fab.setAttribute("aria-label", "Update existing clone");
      fab.title = "Update existing clone"; }
  } else if (state.kind === "mismatch") {
    banner.hidden = false;
    banner.textContent = "Package " + state.record.pkg
      + " already belongs to a clone of "
      + (state.record.originalPackage || "another app")
      + ". Pick another number.";
    if (fab) { fab.setAttribute("aria-label", "Create clone");
      fab.title = "Create clone"; }
  } else {
    banner.hidden = true;
    banner.textContent = "";
    if (fab) { fab.setAttribute("aria-label", "Create clone");
      fab.title = "Create clone"; }
  }
}
// Smallest number whose (original).echo<N> is not used by a clone record
// or an installed package. Echo1 taken -> 2, then 3, and so on.
async function autoCloneNumber(origin) {
  const used = new Set(load().map(c => c.pkg));
  try {
    const r = await bridgeCall("installedPackageNames");
    if (r.ok && r.packages) r.packages.forEach(pkg => used.add(pkg));
  } catch (e) { /* records-only fallback */ }
  let n = 1;
  while (used.has(echoPackage(origin, n))) n++;
  return n;
}
$("num-down").addEventListener("click", () => setCloneNumber(cloneNumber - 1));
$("num-up").addEventListener("click", () => setCloneNumber(cloneNumber + 1));
$("pkg-preview").addEventListener("input", () => {
  pkgEdited = true;
  $("pkg-reset-auto").hidden = false;
  updateEditBanner();
});
preview();

// Pick an APK file (SAF). Overlay shows while the picker is open and while
// the picked file's metadata is read; cancellation surfaces as an error.
$("pick-apk").addEventListener("click", async () => {
  const btn = $("pick-apk");
  btn.disabled = true;
  try {
    const result = await withLoading("Opening file picker…", "Pick an APK.", async () => {
      const r = await bridgeCall("pickApk");
      if (!r.ok) { $("create-status").textContent = friendlyError(r.error); toast(friendlyError(r.error)); return; }
      setLoading("Reading APK…", "Checking APK…");
      applyPicked(r);
    });
    if (result && result.skipped) toast("Please wait.");
  } catch (e) {
    persistLastFailure(newPkg, friendlyError(e));
    $("create-status").textContent = friendlyError(e);
    toast(friendlyError(e));
  } finally {
    btn.disabled = false;
  }
});

// Create the clone: rename + re-sign (single bridge call, staged sub-status),
// then hand the result to the system installer.
$("create-clone").addEventListener("click", async () => {
  const name = $("clone-name").value.trim();
  if (!picked) { showCreateError("Pick an app or APK first.", "pick-apk"); return; }
  if (!name) { showCreateError("Enter a clone name.", "clone-name"); return; }
  if (name.length > 100) {
    showCreateError("Name too long (max 100).", "clone-name");
    return;
  }
  const num = cloneNumber;
  const newPkg = $("pkg-preview").value.trim();
  if (!PKG_RE.test(newPkg)) { showCreateError("Invalid package name. Example: com.example.app.echo1", "pkg-preview"); return; }
  if (picked && newPkg === picked.packageName) { showCreateError("Package must differ from original.", "pkg-preview"); return; }
  const editState = existingCloneForPackage(load(), newPkg, picked.packageName);
  if (editState.kind === "mismatch") {
    showCreateError("Package " + newPkg + " already belongs to a clone of "
      + (editState.record.originalPackage || "another app")
      + ". Pick another number.", "clone-number-value");
    return;
  }
  const editRecord = editState.kind === "edit" ? editState.record : null;
  const advancedError = validateAdvancedOptions();
  if (advancedError.message) {
    showCreateError(advancedError.message, advancedError.fieldId);
    return;
  }
  const confirmChoice = await choiceDialog(
    editRecord ? "Update this clone?" : "Create this clone?",
    "App: " + (picked.label || picked.packageName)
      + "\nClone name: " + name
      + "\nPackage: " + newPkg + " (echo" + num + ")",
    [{ label: "Cancel", value: null },
     { label: editRecord ? "Update" : "Clone", value: "yes", primary: true }]);
  if (confirmChoice !== "yes") return;
  if (!(await preflightCreate())) return;
  const btn = $("create-clone");
  btn.disabled = true;
  let learnOffer = null;   // {packageName, options} after a successful build
  let failureOffer = null; // {packageName, error, options} after a known failure
  try {
    const result = await withLoading(
      editRecord ? "Updating existing clone…" : "Creating clone…",
      "Renaming to " + newPkg + "…",
      async () => {
        // Warn (but allow) if the package is installed without a record:
        // installing over it only works with the same signing key.
        try {
          const names = editRecord ? { ok: false }
            : await bridgeCall("installedPackageNames");
          if (names.ok && names.packages && names.packages.includes(newPkg)) {
            toast(newPkg + " is already installed. Same signing key needed to replace it.");
          }
        } catch (e) { /* check is best-effort */ }
        const options = collectOptions(num);
        // Edit in place: preserve the existing clone's version
        // (actual installed version if readable) unless the user
        // explicitly changed the version fields. Build-only
        // override; stored options keep the explicit fields.
        let buildOptions = options;
        let versionDecision = null;
        if (editRecord) {
          let installed = null;
          try {
            const v = await bridgeCall("installedVersions",
              JSON.stringify([newPkg]));
            const info = v.ok && v.versions ? v.versions[newPkg] : null;
            if (info && info.installed) installed = info;
          } catch (e) { /* record version is the fallback */ }
          versionDecision = editVersionOptions(editRecord,
            options.versionName, options.versionCode, installed);
          buildOptions = Object.assign({}, options, {
            versionName: versionDecision.versionName,
            versionCode: versionDecision.versionCode
          });
        }
        buildOptions = Object.assign({}, buildOptions,
          { stampName: name });
        const r = await bridgeCall("createClone", name, num, newPkg, JSON.stringify(buildOptions));
        if (!r.ok) {
          persistLastFailure(newPkg, friendlyError(r.error));
          $("create-status").textContent = friendlyError(r.error)
            + " (saved in Log)";
          toast(friendlyError(r.error));
          failureOffer = { packageName: picked.packageName, error: r.error, options };
          return;
        }
        clearLastFailure(newPkg);
        invalidateIconCache(newPkg);
        learnOffer = { packageName: r.originalPackage || picked.packageName, options };
        const ruleLogLine = options.ruleId
          ? ["Rule applied: " + (options.ruleName || options.ruleId) + "."]
          : [];
        const engineLog = Array.isArray(r.log) ? r.log : [];
        const editLogLine = editRecord ? [
          "Editing echo" + editRecord.number + " — updates in place (" + newPkg + ").",
          versionDecision && versionDecision.preserved
            ? "Version stays " + (versionDecision.existing.versionName || "-") + "."
            : "Version set from Version fields."
        ] : [];
        const fullLog = editLogLine.concat(
          engineLog.some(l => String(l).includes("Compatibility rule"))
            ? engineLog : ruleLogLine.concat(engineLog));
        const logSummary = cloneLogSummary({
          name, originalPackage: r.originalPackage || picked.packageName,
          sourceVersionName: r.sourceVersionName || picked.versionName || "",
          pkg: r.packageName, parts: (r.splitCount || 0) + 1,
          sizeBytes: r.sizeBytes, preset: options.preset,
          options, iconReplaced: r.iconReplaced,
          signingKeyMode: r.signingKeyMode,
          signingValidYear: r.signingValidYear,
          notes: fullLog.concat(r.warnings || [])
        });
        const list = load();
        keepFullLogOnlyFor(list, r.packageName);
        if (editRecord) {
          const fresh = list.find(c => c.pkg === newPkg) || editRecord;
          upsertRecord(list, mergeEditedRecord(fresh, {
            name, label: r.label, path: r.path,
            paths: r.paths || [r.path], splitCount: r.splitCount || 0,
            sizeBytes: r.sizeBytes, status: "created",
            updated: new Date().toISOString(),
            splitNames: picked.splitNames || fresh.splitNames || [],
            signerFingerprint: keyFingerprint || fresh.signerFingerprint,
            iconDataUri: (options.usePickedIcon && options.replacementIconDataUri)
              || picked.sourceIcon || fresh.iconDataUri,
            incomplete: false,
            recovered: undefined,
            options,
            logSummary,
            fullLog: capFullLog(fullLog),
            log: capLog(logSummary)
          }));
        } else {
          list.push({
            name, number: num, pkg: r.packageName, label: r.label, path: r.path,
            paths: r.paths || [r.path], splitCount: r.splitCount || 0,
            sizeBytes: r.sizeBytes, status: "created", created: new Date().toISOString(),
            originalPackage: r.originalPackage || picked.packageName,
            sourceVersionCode: r.sourceVersionCode != null ? r.sourceVersionCode : picked.versionCode,
            sourceVersionName: r.sourceVersionName || picked.versionName || "",
            splitNames: picked.splitNames || [],
            iconDataUri: (options.usePickedIcon && options.replacementIconDataUri)
              || picked.sourceIcon || undefined,
            signerFingerprint: keyFingerprint || undefined,
            options,
            logSummary,
            fullLog: capFullLog(fullLog),
            log: capLog(logSummary)
          });
        }
        // Saving must never block the installer: the clone APK already exists.
        const saved = save(list);
        const saveNote = saved ? saveWarningText(r.packageName)
          : " Warning: record not saved (storage full).";
        if (r.warnings && r.warnings.length) {
          toast((editRecord ? "Clone updated." : "Clone created.")
            + " See Log for warnings.");
        }
        $("create-status").textContent = (editRecord ? "Clone updated. " : "Clone created. ") + "Opening installer…" + saveNote;
        setLoading("Opening installer…", r.splitCount
          ? "Installing base + " + r.splitCount + " parts. Confirm install."
          : "Confirm install.",
          { pct: 95, label: "Stage 5/5 · ~95% (estimate)" });
        const openedAt = Date.now();
        const inst = await bridgeCall("installClone", JSON.stringify(r.paths || [r.path]));
        if (!inst.ok) {
          $("create-status").textContent = friendlyError(inst.error) + saveNote;
          toast(friendlyError(inst.error));
          const l2 = load();
          persistLastFailure(r.packageName, friendlyError(inst.error));
          const rec = l2.find(x => x.pkg === r.packageName);
          if (rec) { rec.status = "install failed"; save(l2); }
        } else if (installOpenedOnly(inst)) {
          // Installer merely opened: record stays unconfirmed until
          // checkCloneUpdates proves the package was (re)installed
          // after openedAt (lastUpdateTime), or the user retries.
          const l2 = load();
          const rec = l2.find(x => x.pkg === r.packageName);
          if (rec) {
            rec.status = "installer opened";
            rec.installOpenedAt = openedAt;
            save(l2);
          }
          $("create-status").textContent = (editRecord ? "Clone updated. " : "Clone created. ") + INSTALL_OPENED_NOTE + saveNote;
          toast(editRecord ? "Clone updated." : "Clone created.");
          badgeRecheckQueued = true;
        } else {
          $("create-status").textContent = (editRecord ? "Clone updated and installed." : "Clone created and installed.") + saveNote;
          toast(editRecord ? "Clone updated." : "Clone created.");
        }
        go("clones"); // badge recheck queues until this overlay closes
        if (!editRecord) {
          // Keep the source ready for another clone with the next
          // free number. After an edit, stay on the edited number.
          const gen = sourceGen;
          autoCloneNumber(picked.packageName).then(n => {
            if (gen === sourceGen && picked && !editingClonePkg) setCloneNumber(n);
          }).catch(() => {});
        }
      },
      [
        "Renaming to " + newPkg + "…",
        "Rewriting app…",
        "Signing clone…",
        "Finishing…"
      ]
    );
    if (result && result.skipped) toast("Please wait.");
    else if (failureOffer) {
      await offerFailureRule(failureOffer.packageName, failureOffer.error, failureOffer.options);
    } else if (learnOffer) {
      autoSaveLearnedRule(learnOffer.packageName, learnOffer.options);
    }
  } catch (e) {
    persistLastFailure(newPkg, friendlyError(e));
    $("create-status").textContent = friendlyError(e);
    toast(friendlyError(e));
  } finally {
    btn.disabled = false;
  }
});

// --- Clone updates (stage 9) ---
// Records store originalPackage + sourceVersionCode + options, so an
// outdated clone can be re-cloned from the installed original with the
// same package name/number (same signing key -> installs over itself).
let cloneVersions = {}; // originalPackage -> installed version info
let checkingUpdates = false;

function cloneUpdateInfo(c) {
  // 0.27.18: update reads the clone note, not the stored APK.
  // A recovered clone whose stamp carried options can update too;
  // signer mismatch still blocks until the old key is imported.
  if (c.signerFingerprint && keyFingerprint
      && normalizeFingerprint(c.signerFingerprint)
        !== normalizeFingerprint(keyFingerprint)
      && (c.recovered || !c.path)) {
    return { updatable: false,
      reason: "Different signing key. Recreate this clone to "
        + "move it to the EchoApp shared key. Clone data is "
        + "not carried over." };
  }
  if (!c.originalPackage || !noteOptions(c)
      || !(c.sourceVersionCode > 0)) {
    if (c.recovered) {
      return { updatable: false,
        reason: "Recovered from installed clone. Recreate once "
          + "to enable updates." };
    }
    return { updatable: false, reason: "Recreate once to enable updates." };
  }
  const v = cloneVersions[c.originalPackage];
  if (!v) return { updatable: true, available: false, unknown: true };
  if (!v.installed) return { updatable: false, reason: "Original app is not installed anymore." };
  return {
    updatable: true,
    available: v.versionCode > c.sourceVersionCode,
    versionName: v.versionName, versionCode: v.versionCode
  };
}

async function checkCloneUpdates() {
  if (checkingUpdates || busy) { badgeRecheckQueued = true; return; }
  refreshCloneFilePresence();
  const records = load();
  const originals = [...new Set(records.map(c => c.originalPackage).filter(Boolean))];
  // Also ask about clones with a pending update or an unconfirmed
  // single-APK installer, to prove the install landed before their
  // recorded source version/status is raised (see updateOneClone).
  const pendingPkgs = records
    .filter(c => c.pendingSourceVersionCode > 0 || c.status === "installer opened")
    .map(c => c.pkg);
  const clonePkgs = records.map(c => c.pkg).filter(Boolean);
  const query = [...new Set(originals.concat(pendingPkgs, clonePkgs))];
  if (!query.length) { renderClones(); return; }
  checkingUpdates = true;
  try {
    // The bridge caps one installedVersions call at 500 packages;
    // chunk at 400 so the badge/promotion keep working with many
    // records instead of failing silently forever.
    const merged = {};
    let anyOk = false;
    for (let i = 0; i < query.length; i += 400) {
      const chunk = query.slice(i, i + 400);
      try {
        const r = await bridgeCall("installedVersions", JSON.stringify(chunk));
        if (r.ok && r.versions) {
          Object.assign(merged, r.versions);
          anyOk = true;
        }
      } catch (e) { /* keep other chunks / last known */ }
    }
    if (anyOk) {
      // Merge into last known so one failed chunk does not blank
      // the badge for records in other chunks.
      cloneVersions = Object.assign({}, cloneVersions, merged);
      promotePendingUpdates(merged);
    }
  } catch (e) { /* keep last known */ }
  finally { checkingUpdates = false; }
  renderClones();
  if (badgeRecheckQueued && !busy) { badgeRecheckQueued = false; checkCloneUpdates(); }
}

// An update's new source version is only recorded once the installed clone
// actually carries it. Until then the record keeps the old version, so the
// update badge stays if the installer was cancelled or failed.
// Note: this relies on installedVersions answering for clone packages too;
// if the bridge cannot, pending records simply keep their badge (safe side).
// Pending-install marker reconciliation (stage 30): a single-APK
// install is proven only by a (re)install stamp after the
// installer opened; a marker older than 7 days expires instead
// of nagging forever. Proven/expired markers also clear the
// native pending-install marker in-process, so the next process
// start (e.g. after updating EchoApp itself) stays silent.
const PENDING_INSTALL_STALE_MS = 7 * 24 * 60 * 60 * 1000;
function pendingMarkerAction(rec, v, now) {
  const openedAt = rec && rec.installOpenedAt > 0
    ? rec.installOpenedAt : 0;
  if (v && v.installed && openedAt > 0
      && v.lastUpdateTime > openedAt) return "proven";
  if (openedAt > 0 && now - openedAt > PENDING_INSTALL_STALE_MS) {
    return "stale";
  }
  return "waiting";
}
function clearNativePendingInstall(pkg) {
  try {
    bridgeCall("clearPendingInstall", pkg || "").catch(() => {});
  } catch (e) { /* native reconcile is the backstop */ }
}

function promotePendingUpdates(versions) {
  const list = load();
  let changed = false;
  list.forEach(rec => {
    const v = versions[rec.pkg];
    // Unconfirmed single-APK install (create/bulk/Install button):
    // only a (re)install timestamp after the installer was opened
    // proves the user actually confirmed it.
    if (rec.status === "installer opened" && !(rec.pendingSourceVersionCode > 0)) {
      const action = pendingMarkerAction(rec, v, Date.now());
      if (action === "proven") {
        rec.status = "created";
        delete rec.installOpenedAt;
        changed = true;
        clearNativePendingInstall(rec.pkg);
      } else if (action === "stale") {
        rec.status = v && v.installed ? "created" : "install failed";
        delete rec.installOpenedAt;
        changed = true;
        clearNativePendingInstall(rec.pkg);
      }
      return;
    }
    if (!(rec.pendingSourceVersionCode > 0)) return;
    const expected = rec.pendingCloneVersionCode > 0
      ? rec.pendingCloneVersionCode : rec.pendingSourceVersionCode;
    // Proof the update install actually landed, in order:
    // 1. split session confirmed by the system, or
    // 2. package (re)installed after the update was built
    //    (lastUpdateTime > pendingBuiltAt) - this also covers a
    //    versionCode override <= the old clone version, where the
    //    version alone can never distinguish confirm from cancel, or
    // 3. installed version rose to at least the expected version
    //    above the version installed before the update.
    // Legacy pending records without proof fields only promote on a
    // strict version rise over the recorded source version.
    let proven = rec.pendingInstallConfirmed === true;
    if (!proven && v && v.installed) {
      if (rec.pendingBuiltAt > 0 && v.lastUpdateTime > rec.pendingBuiltAt) {
        proven = true;
      } else if (rec.pendingPreviousCloneVersionCode != null
          && expected > rec.pendingPreviousCloneVersionCode
          && v.versionCode >= expected) {
        proven = true;
      } else if (rec.pendingBuiltAt == null
          && rec.pendingPreviousCloneVersionCode == null
          && expected > rec.sourceVersionCode
          && v.versionCode >= expected) {
        proven = true;
      }
    }
    if (proven) {
      rec.sourceVersionCode = rec.pendingSourceVersionCode;
      rec.sourceVersionName = rec.pendingSourceVersionName || rec.sourceVersionName;
      rec.status = "updated";
      delete rec.pendingSourceVersionCode;
      delete rec.pendingSourceVersionName;
      delete rec.pendingCloneVersionCode;
      delete rec.pendingPreviousCloneVersionCode;
      delete rec.pendingBuiltAt;
      delete rec.pendingInstallConfirmed;
      delete rec.installOpenedAt;
      changed = true;
      clearNativePendingInstall(rec.pkg);
    }
  });
  if (changed) save(list);
}

// Re-clone one record from its installed original and open the installer.
// Caller owns the loading overlay; throws/returns {ok,error} per clone so
// a batch can continue past individual failures.
async function updateOneClone(c, onProgress) {
  // Version installed before this update, for promotion proof when
  // a versionCode override makes the new version ambiguous.
  let previousCloneVersionCode = 0;
  try {
    const before = await bridgeCall("installedVersions", JSON.stringify([c.pkg]));
    const bv = before.ok && before.versions ? before.versions[c.pkg] : null;
    if (bv && bv.installed && bv.versionCode > 0) {
      previousCloneVersionCode = bv.versionCode;
    }
  } catch (e) { /* lastUpdateTime proof still applies */ }
  if (onProgress) onProgress({ pct: 3, label: "Preparing…" });
  const sel = await bridgeCallP("selectInstalledApp",
    pr => onProgress && onProgress({ pct: 3 + (pr.pct || 0) * 0.22,
      label: pr.label || "Copying app…" }), c.originalPackage);
  if (!sel.ok) {
    const missing = /not (found|installed)|no such|unknown package/i
      .test(String(sel.error || ""));
    return { ok: false, error: missing
      ? "Original app is not installed anymore. Install "
        + c.originalPackage + " again to update this clone."
      : sel.error };
  }
  const options = Object.assign({}, noteOptions(c) || {});
  const warnings = [];
  // 0.27.20: no custom icon image in the note (recovered record
  // or stripped) — take the icon from the installed clone itself.
  await recoverIconFromInstalledClone(c, options, warnings);
  options.stampOptions = stampOptionsString(options);
  options.stampName = c.name;
  if (options.iconBadgeNumber > 0) options.iconBadgeNumber = c.number;
  if (sel.warnings && sel.warnings.length) warnings.push(...sel.warnings);
  if (Array.isArray(options.strippedImages) && options.strippedImages.length) {
    warnings.push("Stored " + options.strippedImages.join(", ")
      + " was too large. Original image used.");
  }
  if (onProgress) onProgress({ pct: 28, label: "Building clone…" });
  const r = await bridgeCallP("createClone",
    pr => onProgress && onProgress({ pct: 28 + (pr.pct || 0) * 0.5,
      label: pr.label || "Building clone…" }),
    c.name, c.number, c.pkg, JSON.stringify(options));
  if (!r.ok) return { ok: false, error: r.error };
  warnings.push(...(r.warnings || []));
  const newSourceCode = r.sourceVersionCode != null ? r.sourceVersionCode : sel.versionCode;
  const newSourceName = r.sourceVersionName || sel.versionName || "";
  const list = load();
  const rec = list.find(x => x.pkg === c.pkg);
  if (rec) {
    rec.path = r.path;
    rec.paths = r.paths || [r.path];
    rec.splitCount = r.splitCount || 0;
    rec.sizeBytes = r.sizeBytes;
    // Do NOT raise sourceVersionCode yet: the installer may still fail or be
    // cancelled. It is promoted by promotePendingUpdates() once the
    // installed clone proves it carries the new version.
    rec.pendingSourceVersionCode = newSourceCode;
    rec.pendingSourceVersionName = newSourceName;
    rec.pendingCloneVersionCode = options.versionCode > 0 ? options.versionCode : newSourceCode;
    rec.pendingPreviousCloneVersionCode = previousCloneVersionCode;
    rec.pendingBuiltAt = Date.now();
    delete rec.pendingInstallConfirmed;
    rec.status = "update built";
    rec.updated = new Date().toISOString();
    rec.splitNames = sel.splitNames || rec.splitNames || [];
    rec.signerFingerprint = keyFingerprint || rec.signerFingerprint;
    rec.incomplete = false;
    rec.recovered = undefined;
    // Store the options actually built with, so a recovered icon
    // lands in the internal note for later updates.
    rec.options = storedNoteOptions(options);
    if (options.usePickedIcon && options.replacementIconDataUri) {
      rec.iconDataUri = options.replacementIconDataUri;
    } else if (sel.sourceIcon) rec.iconDataUri = sel.sourceIcon;
    delete rec.lastFailure;
    clearLastFailure(c.pkg);
    invalidateIconCache(c.pkg);
    const fullLog = (options.ruleId
      && !(r.log || []).some(l => String(l).includes("Compatibility rule"))
      ? ["Compatibility rule applied: " + (options.ruleName || options.ruleId)
         + " (" + options.ruleId + ")."] : []).concat(r.log || []);
    rec.logSummary = cloneLogSummary({
      name: rec.name, originalPackage: rec.originalPackage,
      sourceVersionName: newSourceName, pkg: rec.pkg,
      parts: (r.splitCount || 0) + 1, sizeBytes: r.sizeBytes,
      preset: options.preset, options,
      iconReplaced: r.iconReplaced,
      signingKeyMode: r.signingKeyMode,
      signingValidYear: r.signingValidYear,
      notes: fullLog.concat(warnings)
    });
    rec.fullLog = capFullLog(fullLog);
    rec.log = capLog(rec.logSummary);
    keepFullLogOnlyFor(list, rec.pkg);
    if (!save(list)) warnings.push("Record not saved (storage full).");
    else if (saveWarningText(c.pkg)) warnings.push(saveWarningText(c.pkg).trim());
  }
  if (onProgress) onProgress({ pct: 82, label: "Opening installer…" });
  const inst = await bridgeCallP("installClone",
    pr => onProgress && onProgress({ pct: 82 + (pr.pct || 0) * 0.17,
      label: pr.label || "Installing…" }),
    JSON.stringify(r.paths || [r.path]));
  if (!inst.ok) {
    const l2 = load();
    const rec2 = l2.find(x => x.pkg === c.pkg);
    if (rec2) { rec2.status = "install failed"; save(l2); }
    return { ok: false, error: inst.error, built: true, warnings };
  }
  if (installOpenedOnly(inst)) {
    // Single-APK installer merely opened. Do NOT count this as
    // updated and do NOT promote the pending version: promotion
    // happens on a later check only if the package was actually
    // (re)installed after pendingBuiltAt. The badge stays meanwhile.
    const l2 = load();
    const rec2 = l2.find(x => x.pkg === c.pkg);
    if (rec2) {
      rec2.status = "installer opened";
      rec2.installOpenedAt = Date.now();
      save(l2);
    }
    badgeRecheckQueued = true;
    return { ok: false, opened: true, built: true, warnings,
      error: "installer opened, not confirmed yet" };
  }
  // Split session confirmed by the system: record that proof, then
  // promote right away.
  const l3 = load();
  const rec3 = l3.find(x => x.pkg === c.pkg);
  if (rec3) { rec3.pendingInstallConfirmed = true; save(l3); }
  try {
    const v = await bridgeCall("installedVersions", JSON.stringify([c.pkg]));
    if (v.ok && v.versions) promotePendingUpdates(v.versions);
    else promotePendingUpdates({});
  } catch (e) { promotePendingUpdates({}); }
  badgeRecheckQueued = true;
  return { ok: true, warnings };
}

async function updateClones(records) {
  if (!records.length) return;
  const confirmChoice = await choiceDialog(
    records.length > 1 ? "Update these clones?" : "Update this clone?",
    records.map(c => c.name + " (echo" + c.number + ")\n" + c.pkg).join("\n\n"),
    [{ label: "Cancel", value: null },
     { label: "Update", value: "yes", primary: true }]);
  if (confirmChoice !== "yes") return;
  if (!(await ensureInstallPermission())) return;
  try {
    await refreshKeyStatus();
    const fps = [...new Set(records
      .map(c => c.signerFingerprint).filter(Boolean))];
    if (keyFingerprint && fps.some(fp => normalizeFingerprint(fp) !== normalizeFingerprint(keyFingerprint))) {
      const choice = await choiceDialog("Different signing key",
        "Old clones were signed with a different key. Updates "
        + "cannot install over them; recreate them to move to "
        + "the EchoApp shared key. Continue anyway?",
        [{ label: "Cancel", value: null },
         { label: "Continue", value: "yes", primary: true }]);
      if (choice !== "yes") return;
    }
    const info = await bridgeCall("storageInfo");
    const estimate = records.reduce(
      (sum, c) => sum + (c.sizeBytes || 0), 0) * 3 + 64 * 1048576;
    if (info.ok && info.freeBytes > 0 && info.freeBytes < estimate) {
      const choice = await choiceDialog("Low free storage",
        "Needs about " + Math.round(estimate / 1048576)
        + " MB free; about " + Math.round(info.freeBytes / 1048576)
        + " MB free. Free space first?",
        [{ label: "Go back", value: null },
         { label: "Try anyway", value: "yes", primary: true }]);
      if (choice !== "yes") return;
    }
  } catch (e) { /* preflight is best-effort */ }
  const total = records.length;
  let done = 0;
  let opened = 0;
  let notAttempted = 0;
  const failures = [];
  const warnings = [];
  stopAfterCurrent = false;
  const result = await withLoading("Updating clones…", "", async () => {
    for (let i = 0; i < records.length; i++) {
      const c = records[i];
      const startedAt = Date.now();
      let curPct = 0, curLabel = "Preparing…";
      const paint = () => {
        const overall = (i + curPct / 100) / total * 100;
        const secs = Math.round((Date.now() - startedAt) / 1000);
        setLoading("Updating " + (i + 1) + " of " + total + ": " + c.name + " #" + c.number,
          curLabel + " (" + secs + "s)",
          { pct: overall,
            label: "Clone " + (i + 1) + "/" + total + " · " + Math.round(overall) + "%" });
      };
      paint();
      const ticker = setInterval(paint, 1000);
      try {
        const r = await updateOneClone(c, pr => {
          curPct = Math.max(curPct, Math.min(99, pr.pct || 0));
          if (pr.label) curLabel = pr.label;
          paint();
        });
        if (r.warnings) warnings.push(...r.warnings);
        if (r.ok) {
          done++;
        } else if (r.opened) {
          // Installer is waiting for the user. Stop the batch here
          // instead of stacking more installers / counting this as
          // updated; remaining clones keep their update badge.
          opened++;
          notAttempted = total - i - 1;
          clearInterval(ticker);
          break;
        } else {
          failures.push(c.name + " #" + c.number + ": " + friendlyError(r.error));
          persistLastFailure(c.pkg, friendlyError(r.error));
        }
      } catch (e) {
        if (isCancelled(e)) {
          clearInterval(ticker);
          notAttempted = records.length - i;
          break;
        }
        failures.push(c.name + " #" + c.number + ": " + friendlyError(e));
        persistLastFailure(c.pkg, friendlyError(e));
      }
      clearInterval(ticker);
      if (stopAfterCurrent) {
        notAttempted = records.length - i - 1;
        break;
      }
    }
  });
  if (result && result.skipped) {
    toast("Please wait.");
    badgeRecheckQueued = true;
    return;
  }
  if (result && result.cancelled) {
    clearCreateSource("Stopped.");
    toast("Stopped. Updated " + done + " of " + total + ".");
    checkCloneUpdates();
    return;
  }
  // Updating swapped the bridge source to the last updated original
  // (selectInstalledApp), exactly like bulk cloning. Clear the
  // Create screen so it cannot clone that original by mistake with
  // the previous source's label/package/options still showing.
  clearCreateSource("Update done.");
  await checkCloneUpdates();
  const warnText = warnings.length ? " See Log for warnings." : "";
  if (opened) {
    toast("Updated " + done + " of " + total + " confirmed. "
      + INSTALL_OPENED_NOTE
      + (notAttempted
        ? " " + notAttempted + " clone(s) left. Update again after confirming."
        : "")
      + (failures.length ? " Failed: " + failures.join(" ") : "")
      + warnText);
  } else if (failures.length) {
    toast("Updated " + done + " of " + total + ". Failed: " + failures.join(" ") + warnText);
  } else {
    toast("All " + total + " clone" + (total === 1 ? "" : "s") + " updated." + warnText);
  }
  showResultSummary("Update result",
    "Confirmed " + done + " of " + total + "."
    + (opened ? " Installer opened for 1." : "")
    + (notAttempted ? " Not attempted: " + notAttempted + "." : "")
    + (failures.length ? "\nFailed:\n" + failures.join("\n") : "")
    + (warnings.length ? "\nWarnings: " + warnings.join(" ") : ""));
}

$("update-all").addEventListener("click", () => {
  const outdated = load().filter(c => cloneUpdateInfo(c).available);
  if (outdated.length) updateClones(outdated);
});

function updateCloneBadge(count) {
  const badge = $("clones-badge");
  if (!badge) return;
  badge.textContent = count > 99 ? "99+" : String(count);
  badge.hidden = count <= 0;
  badge.setAttribute("aria-label", count + " clone update" + (count === 1 ? "" : "s") + " available");
  const tab = document.querySelector('.tabbar button[data-go="clones"]');
  if (tab) tab.setAttribute("aria-label", "Cloned"
    + (count ? ", " + count + " update" + (count === 1 ? "" : "s") + " available" : ""));
  updateHomeCounts(count);
}

// Prefill Create with a clone record's saved options (Edit in place).
function applySavedOptions(o) {
  o = o || {};
  const preset = ["safe", "balanced", "privacy", "minimal", "custom"]
    .includes(o.preset) ? o.preset : "custom";
  applyPreset(preset, true);
  currentPreset = preset;
  loadRemovedUiOptions(o);
  manifestToggleState = { allowBackup:o.allowBackup??null, largeHeap:o.largeHeap??null,
    usesCleartextTraffic:o.usesCleartextTraffic??null, resizeableActivity:o.resizeableActivity??null,
    hardwareAccelerated:o.hardwareAccelerated??null, supportsRtl:o.supportsRtl??null,
    extractNativeLibs:o.extractNativeLibs??null, excludeFromRecents:o.excludeFromRecents??null };
  if (o.nativeHooksMode) setNativeHooks(o.nativeHooksMode);
  $("opt-merge-splits").checked = !!o.mergeSplits;
  intentFilterState = { removeIntentFilters:(o.removeIntentFilters||[]).slice(),
    removeDeepLinkFilters:!!o.removeDeepLinkFilters,
    intentScheme:o.intentScheme||"", intentHost:o.intentHost||"" };
  splashColorRgbValue = o.splashColorRgb >= 0 ? o.splashColorRgb : -1;
  splashImageDataUri = o.splashImageDataUri || null;
  forceLocaleValue = o.forceLocale || "";
  // Icon edits.
  $("icon-badge").checked = o.iconBadgeNumber > 0;
  $("icon-gray").checked = !!o.iconGrayscale;
  $("icon-flip").checked = !!o.iconFlipHorizontal;
  $("icon-rotate").value = String(o.iconRotateDegrees || 0);
  $("icon-rotate-value").textContent = (o.iconRotateDegrees || 0) + "°";
  if (o.iconTintRgb >= 0 && o.iconTintRgb != null) {
    setTint("#" + Number(o.iconTintRgb).toString(16).padStart(6, "0").slice(-6));
  } else setTint(null);
  if (o.iconGrayscale) { tintEnabled = false; refreshTintUi(); }
  if (o.usePickedIcon && o.replacementIconDataUri) {
    pickedIconDataUri = o.replacementIconDataUri;
    const gen = sourceGen;
    const img = new Image();
    img.onload = () => {
      if (gen !== sourceGen) return;
      pickedIconImg = img;
      usePickedIcon = true;
      $("reset-icon").hidden = false;
      $("icon-note").textContent = "Using your image as icon.";
      drawIconPreview();
      updateVectorWarning();
    };
    img.src = pickedIconDataUri;
  }
  // Permissions / components / resources / drawables.
  selectedPermissions = new Set(o.removePermissions || []);
  renderPermissions(sourcePermissions, true);
  selectedComponents.clear();
  (o.disableComponents || []).forEach(k => selectedComponents.add(k));
  bootReceiversOff = !!o.disableBootReceivers;
  renderComponents(sourceComponents);
  syncBootReceiversFlag();
  colorEditsMap = Object.assign({}, o.colorEdits || {});
  stringEditsMap = Object.assign({}, o.stringEdits || {});
  if (sourceColors.length || sourceStrings.length) {
    renderResources(sourceColors, sourceStrings, sourceMeta);
  }
  drawableReplacementMap = Object.assign({}, o.drawableReplacements || {});
  drawIconPreview();
  updateVectorWarning();
  updateContextualOptions();
  updateOptionsSummary();
}

// Cloned Apps > Edit: open Create prefilled for in-place update.
async function editClone(c) {
  if (!c.originalPackage) {
    toast("Original app unknown. Pick it in Create, use echo" + c.number + ".");
    return;
  }
  try {
    const result = await withLoading("Preparing " + c.name + "…",
      "Loading saved options…",
      async () => {
        const r = await bridgeCall("selectInstalledApp", c.originalPackage);
        if (!r.ok) {
          toast(/not (found|installed)|no such|unknown package/i
            .test(String(r.error || ""))
            ? "Original app is not installed anymore. Install "
              + c.originalPackage + " again to edit this clone."
            : friendlyError(r.error));
          return;
        }
        applyPicked(r);
        editingClonePkg = c.pkg;
        $("clone-name").value = c.name || "";
        pkgEdited = c.pkg !== echoPackage(c.originalPackage, c.number);
        $("pkg-reset-auto").hidden = !pkgEdited;
        setCloneNumber(c.number);
        $("pkg-preview").value = c.pkg;
        const editOptions = Object.assign({}, noteOptions(c) || {});
        // 0.27.20: prefill the icon from the installed clone when
        // the note has no custom image; the user can still change
        // or reset it explicitly in the editor.
        await recoverIconFromInstalledClone(c, editOptions, null);
        applySavedOptions(editOptions);
        $("num-hint").textContent = "Editing echo" + c.number + ". Pick a free number for a new clone.";
        $("create-status").textContent = "Editing echo" + c.number + ". Tap the round button to update.";
        updateEditBanner();
        go("create");
      });
    if (result && result.skipped) {
      toast("Please wait.");
    }
  } catch (e) { toast(friendlyError(e)); }
}

function renderClones() {
  const all = load();
  const q = ($("clone-search") ? $("clone-search").value : "").trim().toLowerCase();
  const list = q ? all.filter(c => (c.name + " " + c.pkg + " "
    + (c.originalPackage || "")).toLowerCase().includes(q)) : all;
  const ul = $("clone-list");
  ul.innerHTML = "";
  $("clone-empty").style.display = all.length ? "none" : "block";
  if (all.length && !list.length) {
    const li = document.createElement("li");
    li.textContent = "No clones match your search.";
    ul.appendChild(li);
  }
  const infoByPkg = new Map(all.map(c => [c.pkg, cloneUpdateInfo(c)]));
  const outdated = all.filter(c => infoByPkg.get(c.pkg).available);
  updateCloneBadge(outdated.length);
  $("update-bar").hidden = outdated.length === 0;
  if (outdated.length) {
    $("update-bar-text").textContent =
      outdated.length + " clone update" + (outdated.length === 1 ? "" : "s") + " available";
  }
  const fragment = document.createDocumentFragment();
  list.forEach((c, i) => {
    const li = document.createElement("li");
    li.style.animationDelay = Math.min(i * 40, 320) + "ms";
    const icon = document.createElement("div");
    icon.className = "app-icon";
    icon.textContent = (c.name || "?").charAt(0).toUpperCase();
    icon.dataset.pkg = c.pkg;
    icon.dataset.cacheKey = c.pkg + "|" + (c.sourceVersionCode || "");
    queueCloneIcon(icon, c);
    const meta = document.createElement("div");
    meta.className = "app-meta grow";
    const title = document.createElement("strong");
    title.textContent = `${c.name} #${c.number}`;
    const pkg = document.createElement("div");
    pkg.className = "pkg";
    pkg.textContent = c.pkg + (c.sourceVersionName ? " · v" + c.sourceVersionName : "")
      + (c.splitCount ? " · split app (" + (c.splitCount + 1) + " parts)" : "")
      + (c.signerFingerprint ? " · signer " + c.signerFingerprint.slice(0, 11) + "…" : "");
    meta.append(title, pkg);
    const info = infoByPkg.get(c.pkg);
    const failed = /fail/i.test(c.status || "") || !!c.lastFailure;
    if (c.recovered) {
      const pill = document.createElement("span");
      pill.className = "status-pill";
      pill.textContent = "recovered";
      meta.appendChild(pill);
    }
    if (c.incomplete) {
      const pill = document.createElement("span");
      pill.className = "update-pill";
      pill.textContent = "Incomplete — rebuild needed";
      meta.appendChild(pill);
    } else if (failed) {
      const pill = document.createElement("span");
      pill.className = "update-pill";
      pill.textContent = c.status || "failed";
      meta.appendChild(pill);
    } else if (c.pendingSourceVersionCode > 0) {
      const pill = document.createElement("span");
      pill.className = "status-pill";
      pill.textContent = "update pending install";
      meta.appendChild(pill);
    } else if (info.available) {
      const pill = document.createElement("span");
      pill.className = "update-pill";
      pill.textContent = "Update available" + (info.versionName ? " · v" + info.versionName : "");
      meta.appendChild(pill);
    } else if (c.status) {
      const pill = document.createElement("span");
      pill.className = "status-pill";
      pill.textContent = c.status;
      meta.appendChild(pill);
    }
    if (!info.updatable && info.reason) {
      const note = document.createElement("div");
      note.className = "pkg";
      note.textContent = info.reason;
      meta.appendChild(note);
    }
    const top = document.createElement("div");
    top.className = "clone-top";
    top.append(icon, meta);
    // Tap the card head for clone detail (log + Export app);
    // the card itself keeps at most two action buttons.
    top.setAttribute("role", "button");
    top.setAttribute("tabindex", "0");
    top.setAttribute("aria-label",
      "Clone detail " + c.name + " #" + c.number);
    top.addEventListener("click", () => { if (!busy) showCloneLog(c); });
    top.addEventListener("keydown", e => {
      if ((e.key === "Enter" || e.key === " ") && !busy) {
        e.preventDefault();
        showCloneLog(c);
      }
    });
    li.appendChild(top);
    const actions = document.createElement("div");
    actions.className = "clone-actions";
    const cloneInstalled = cloneVersions[c.pkg]
      ? cloneVersions[c.pkg].installed === true : null;
    if (c.recovered && info.available) {
      // 0.27.18: stamp options recovered, update from the note.
      const upd = document.createElement("button");
      upd.className = "update-btn";
      upd.textContent = "Update";
      upd.setAttribute("aria-label", "Update " + c.name + " #" + c.number + " (" + c.pkg + ")");
      upd.addEventListener("click", () => updateClones([c]));
      actions.appendChild(upd);
    } else if (c.recovered) {
      const open = document.createElement("button");
      open.textContent = "Open";
      open.setAttribute("aria-label",
        "Open " + c.name + " #" + c.number + " (" + c.pkg + ")");
      open.addEventListener("click", async () => {
        if (busy) return;
        try {
          const r = await bridgeCall("openInstalledApp", c.pkg);
          if (!r.ok) toast(friendlyError(r.error));
        } catch (e) { toast(friendlyError(e)); }
      });
      actions.appendChild(open);
    } else if (info.available) {
      const upd = document.createElement("button");
      upd.className = "update-btn";
      upd.textContent = "Update";
      upd.setAttribute("aria-label", "Update " + c.name + " #" + c.number + " (" + c.pkg + ")");
      upd.addEventListener("click", () => updateClones([c]));
      actions.appendChild(upd);
    } else if (cloneInstalled === false) {
      const install = document.createElement("button");
      install.textContent = "Install";
      install.setAttribute("aria-label", "Install " + c.name + " #" + c.number + " (" + c.pkg + ")");
      install.addEventListener("click", async () => {
        if (!c.path || c.incomplete) { rebuildClone(c); return; }
        install.disabled = true;
        try {
          const result = await withLoading("Opening installer…", "Installing " + c.name + " #" + c.number + ".", async () => {
            const openedAt = Date.now();
            const r = await bridgeCallP("installClone", pr =>
              setLoading("Installing " + c.name + "…", pr.label || "Installing…",
                { pct: pr.pct || 0, label: Math.round(pr.pct || 0) + "%" }),
              JSON.stringify(c.paths || [c.path]));
            if (!r.ok) {
              persistLastFailure(c.pkg, friendlyError(r.error));
              toast(friendlyError(r.error));
            } else if (installOpenedOnly(r)) {
              const l = load();
              const rec = l.find(x => x.pkg === c.pkg);
              if (rec) {
                rec.status = "installer opened";
                rec.installOpenedAt = openedAt;
                save(l);
              }
              toast(INSTALL_OPENED_NOTE);
              badgeRecheckQueued = true;
            } else {
              toast(c.name + " #" + c.number + " installed.");
              badgeRecheckQueued = true;
            }
          });
          if (result && result.skipped) toast("Please wait.");
        } catch (e) {
          persistLastFailure(c.pkg, friendlyError(e));
          toast(friendlyError(e));
        }
        finally { install.disabled = false; }
      });
      actions.appendChild(install);
    }
    const del = document.createElement("button");
    del.className = "danger";
    del.textContent = "Delete";
    del.setAttribute("aria-label", "Delete " + c.name + " #" + c.number + " (" + c.pkg + ")");
    del.addEventListener("click", async () => {
      if (busy) return;
      const choice = c.recovered
        ? await choiceDialog("Delete clone record?",
            "Delete record for " + c.name + " #" + c.number
              + "? The installed clone stays.",
            [{ label: "Cancel", value: null },
             { label: "Delete record", value: "record", danger: true }])
        : await choiceDialog("Delete clone record?",
            "Delete record for " + c.name + " #" + c.number + "? The installed clone stays. You can also delete its APK files.",
            [{ label: "Cancel", value: null },
             { label: "Delete record only", value: "record" },
             { label: "Delete record + APK files", value: "files", danger: true }]);
      if ((choice !== "record" && choice !== "files") || busy) return;
      const l = load();
      const idx = l.findIndex(x => x.pkg === c.pkg);
      if (idx < 0) { renderClones(); return; }
      const removed = l[idx];
      l.splice(idx, 1);
      if (!save(l)) { toast("Could not delete (storage full)."); renderClones(); return; }
      // A deleted recovered record must not be re-offered by the
      // next automatic installed-clone scan (manual scan can).
      if (removed.recovered) dismissDetectedClones([removed.pkg]);
      deleteLearnedRuleIfOrphaned(removed.originalPackage, l);
      let fileNote = "";
      if (choice === "files") {
        // Only delete files no remaining record references.
        const stillUsed = new Set();
        l.forEach(x => (x.paths || [x.path]).filter(Boolean)
          .forEach(path => stillUsed.add(path)));
        const orphanPaths = (removed.paths || [removed.path]).filter(Boolean)
          .filter(path => !stillUsed.has(path));
        const samePkgLeft = l.some(x => x.pkg === removed.pkg);
        try {
          const cleanup = await withLoading("Deleting clone files…",
            "Removing files for " + removed.pkg + ".",
            async () => bridgeCall("deleteCloneFiles",
              JSON.stringify(orphanPaths), samePkgLeft ? "" : removed.pkg));
          const r = cleanup && cleanup.skipped
            ? { ok: false, error: "another process is running" } : cleanup;
          fileNote = r.ok ? "" : " File cleanup failed.";
        } catch (e) {
          fileNote = " File cleanup failed.";
        }
      }
      invalidateIconCache(removed.pkg);
      renderClones();
      checkCloneUpdates();
      toast("Clone record deleted." + fileNote);
    });
    actions.appendChild(del);
    li.appendChild(actions);
    fragment.appendChild(li);
  });
  ul.appendChild(fragment);
}
try { renderClones(); } catch (e) { /* handlers below must still register */ }

// --- Installed apps (stage 3) ---
let installedApps = null;
const iconCacheJs = new Map(); // access-order LRU, cap 2000 (all apps)
// 0.27.7 root cause: preload filled this cache, then renderApps called
// loadIcon() while rows were still in a detached DocumentFragment.
// Cache hits completed synchronously and loadIcon's isConnected guard
// discarded the icon, leaving letters. Rows are now appended first.
// Cache is versioned and failures/invalid URIs are never cached.
const ICON_CACHE_VERSION = "v2-0.27.20";
try {
  if (localStorage.getItem("echoapp-icon-cache-version") !== ICON_CACHE_VERSION) {
    iconCacheJs.clear();
    localStorage.setItem("echoapp-icon-cache-version", ICON_CACHE_VERSION);
  }
} catch (e) {}
const iconDiagnostics = { requested:0, cacheHit:0, nativeOk:0, nativeFail:0, uiApplied:0, uiFail:0, lastFailures:[] };
function iconDiagText() {
  return "Icon log: requested " + iconDiagnostics.requested
    + ", cache " + iconDiagnostics.cacheHit
    + ", native ok " + iconDiagnostics.nativeOk
    + ", native fail " + iconDiagnostics.nativeFail
    + ", shown " + iconDiagnostics.uiApplied
    + ", not shown " + iconDiagnostics.uiFail
    + (iconDiagnostics.lastFailures.length ? ". Last: " + iconDiagnostics.lastFailures.slice(-3).join("; ") : ".");
}
// Export log (0.27.9): plain-text diagnostics for Settings > Export
// log. Whitelisted fields only -- never options data URIs, paths to
// signing material, passwords, tokens, or private keys. Log lines
// that mention secrets are redacted defensively.
// EXPORT_LOG_BEGIN
function buildExportLogText(records, iconDiag, exportedAt, echoVersion,
    keyNote) {
  const secretRe = /(password|passwd|token|private[_ ]?key|keystore|secret|BEGIN [A-Z ]*KEY)/i;
  const clean = v => {
    const t = String(v == null ? "" : v).replace(/[\r\n]+/g, " ").trim();
    return secretRe.test(t) ? "[redacted]" : t;
  };
  const lines = [];
  lines.push("EchoApp log");
  lines.push("EchoApp version: " + clean(echoVersion || "unknown"));
  lines.push("Exported: " + clean(exportedAt || ""));
  lines.push("Android: __ANDROID_VERSION__");
  lines.push(clean(iconDiag || "Icon log: none."));
  if (keyNote) lines.push("Signing key note: " + clean(keyNote));
  lines.push("");
  const list = Array.isArray(records) ? records : [];
  lines.push("Clones: " + list.length);
  if (!list.length) lines.push("No clones saved yet.");
  list.forEach(c => {
    if (!c || typeof c !== "object") return;
    lines.push("");
    lines.push("=== " + clean(c.name || c.pkg || "Clone")
      + " #" + (Number.isFinite(c.number) ? c.number : 1) + " ===");
    lines.push("Clone package: " + clean(c.pkg));
    lines.push("Original package: " + clean(c.originalPackage));
    lines.push("Source version: " + clean(c.sourceVersionName)
      + (c.sourceVersionCode ? " (" + c.sourceVersionCode + ")" : ""));
    lines.push("Status: " + clean(c.status || "unknown")
      + (c.incomplete ? " (incomplete)" : ""));
    const parts = Number.isFinite(c.splitCount) ? c.splitCount + 1 : 1;
    lines.push("Split parts: " + parts
      + (Array.isArray(c.splitNames) && c.splitNames.length
        ? " (" + c.splitNames.map(clean).join(", ") + ")" : ""));
    if (c.created) lines.push("Created: " + clean(c.created));
    if (c.updated) lines.push("Updated: " + clean(c.updated));
    if (c.signerFingerprint) {
      lines.push("Signer fingerprint: " + clean(c.signerFingerprint));
    }
    const o = (c.options && typeof c.options === "object") ? c.options : {};
    lines.push("Custom icon: "
      + (o.usePickedIcon || o.replacementIconDataUri ? "yes" : "no")
      + (o.mergeSplits ? ", merge splits: yes" : "")
      + (o.preset ? ", preset: " + clean(o.preset) : ""));
    if (c.lastFailure) lines.push("Last failure: " + clean(c.lastFailure));
    lines.push("--- Log ---");
    // Full technical log exists only for the most recent clone;
    // older clones export their short summary.
    const log = (Array.isArray(c.fullLog) && c.fullLog.length)
      ? c.fullLog
      : (Array.isArray(c.logSummary) && c.logSummary.length)
        ? c.logSummary
        : (Array.isArray(c.log) ? c.log : []);
    if (!log.length) lines.push("(no log lines)");
    log.forEach(l => lines.push(clean(l)));
  });
  lines.push("");
  return lines.join("\n");
}
// EXPORT_LOG_END
function validIconUri(uri) {
  return typeof uri === "string" && uri.startsWith("data:image/")
    && uri.includes(";base64,") && uri.length > 100 && uri.length <= 2000000;
}
function cacheIcon(key, uri) {
  if (!validIconUri(uri)) return false;
  iconCacheJs.set(ICON_CACHE_VERSION + "|" + key, uri);
  while (iconCacheJs.size > 2000) iconCacheJs.delete(iconCacheJs.keys().next().value);
  return true;
}
function cachedIcon(key) {
  const full = ICON_CACHE_VERSION + "|" + key;
  const uri = iconCacheJs.get(full);
  if (!uri) return null;
  if (!validIconUri(uri)) { iconCacheJs.delete(full); return null; }
  iconCacheJs.delete(full); iconCacheJs.set(full, uri);
  return uri;
}
function invalidateIconCache(pkg) {
  if (!pkg) { iconCacheJs.clear(); return; }
  [...iconCacheJs.keys()].forEach(key => {
    if (key === pkg || key.startsWith(pkg + "@")
        || key.startsWith(pkg + "|")) iconCacheJs.delete(key);
  });
}
let iconObserver = null;
// Bulk cloning selection (stage 14): packageName -> app row.
let bulkSelectMode = false;
const bulkSelected = new Map();

// Reset every per-source clone option so choices made for the previous app
// (splash image, version override, merge, locale, tint, edits, ...) never
// leak into the next source. Preset choice itself is kept, except Custom
// falls back to Balanced because its manual choices were just reset.
function resetCreateOptions() {
  resetRemovedUiOptions();
  resetAdvancedState();
  $("opt-merge-splits").checked = false;
  splashColorRgbValue = -1;
  splashImageDataUri = null;
  forceLocaleValue = "";
  $("icon-badge").checked = false;
  $("icon-gray").checked = false;
  $("icon-flip").checked = false;
  $("icon-rotate").value = "0";
  $("icon-rotate-value").textContent = "0°";
  if (typeof setTint === "function") setTint(null);
  selectedComponents.clear();
  stringEditsMap = {};
  colorEditsMap = {};
  bootReceiversOff = false;
  if (currentPreset === "custom") currentPreset = "balanced";
}

// Clear the whole Create screen (used after bulk cloning, whose bridge
// source points at the last bulk app, so the screen cannot clone it by
// mistake while looking ready).
function clearCreateSource(statusText) {
  sourceGen++;
  picked = null;
  editingClonePkg = null;
  pkgEdited = false;
  $("apk-name").value = "";
  $("apk-meta").textContent = "";
  $("clone-name").value = "";
  $("pkg-origin").value = "";
  $("create-status").textContent = statusText || "";
  $("num-hint").textContent = "Next free number is auto-picked.";
  resetCreateOptions();
  renderPermissions([]);
  sourceComponents = [];
  sourceColors = [];
  sourceStrings = [];
  sourceDrawables = [];
  drawableReplacementMap = {};
  setSourceIcon(null, null);
  sourceMeta = null;
  clearAppliedRule();
  updateVectorWarning();
  $("icon-note").textContent = "Pick a source to see its icon.";
  applyPreset(currentPreset === "custom" ? "balanced" : currentPreset, true);
  setCloneNumber(1);
  preview();
  updateEditBanner();
  updateOptionsEnabled();
  updateContextualOptions();
  updateOptionsSummary();
}

function applyPicked(r) {
  const gen = ++sourceGen;
  editingClonePkg = null; // Edit button re-sets it after prefill
  resetCreateOptions();
  picked = r;
  $("apk-name").value = (r.label || r.packageName) + " " + (r.versionName || "");
  $("pkg-origin").value = r.packageName;
  // Always set the name from the new source (package fallback), so an
  // empty label never keeps the previous source's clone name.
  $("clone-name").value = r.label || r.packageName || "";
  $("apk-meta").textContent =
    `Package ${r.packageName} · version ${r.versionName || "-"} (${r.versionCode}) · ` +
    `${(r.sizeBytes / 1048576).toFixed(1)} MB` +
    (r.splitCount ? ` · split app (${r.splitCount + 1} parts)` : "");
  // Bridge sends warnings as an array (e.g. duplicate split names);
  // older/single warning field is honoured too.
  const sourceWarnings = []
    .concat(r.warning ? [r.warning] : [])
    .concat(Array.isArray(r.warnings) ? r.warnings : []);
  $("create-status").textContent = sourceWarnings.length
    ? sourceWarnings.join(" ")
    : (r.splitCount
      ? "Split app: base + " + r.splitCount + " part(s), installed together."
      : "Source ready.");
  if (sourceWarnings.length) toast("Source ready. See status for warnings.");
  pkgEdited = false;
  preview();
  autoCloneNumber(r.packageName).then(n => {
    if (gen !== sourceGen) return; // a newer source was picked meanwhile
    if (editingClonePkg) return; // Edit prefill chose the number
    if (n > MAX_CLONE_NUMBER) {
      setCloneNumber(MAX_CLONE_NUMBER);
      $("num-hint").textContent = "All numbers used. Edit package or delete a clone.";
      return;
    }
    setCloneNumber(n);
    $("num-hint").textContent = n > 1
      ? "Next: echo" + n + ". Pick an old number to edit it."
      : "Next free number is auto-picked.";
  }).catch(() => {});
  renderPermissions(r.permissions || []);
  renderComponents(r.components || []);
  renderResources(r.colors || [], r.strings || [], r);
  renderIntentFilters(r.intentFilters || []);
  renderDrawables(r.drawables || [], r);
  renderLocales(r.locales || [], r);
  // Compatibility rule (if any) presets the options; otherwise keep
  // the preset the user had selected. Manual changes override either.
  if (!applyRuleForSource(r)) applyPreset(currentPreset, true);
  setSourceIcon(r.sourceIcon || null, r, gen);
  updateVectorWarning();
  if (r.metadataPartial) {
    $("create-status").textContent += " Some details unreadable; options may be incomplete.";
  }
  $("options-source-note").textContent =
    "Options reset. Manual changes = Custom.";
  updateOptionsEnabled();
  updateContextualOptions();
  updateOptionsSummary();
}

// Loading the installed-apps list (first open + Reload). Cached revisits and
// search filtering are instant and intentionally show no overlay.
let appsStale = false;
let loadAppsRetryTimer = null;
let preloadAppsPromise = null;
// Startup preload: ALL installed apps and ALL of their icons are
// fetched and cached while the splash is up; Home is only shown
// after this resolves, so the Apps menu opens instantly with
// complete icons and never loads again. Only the Reload list
// button refreshes afterwards. Failed icons retry (3 attempts)
// inside the preload instead of leaving letter placeholders.
function preloadAppsAndIcons() {
  if (preloadAppsPromise) return preloadAppsPromise;
  if (installedApps) return Promise.resolve();
  preloadAppsPromise = (async () => {
    try {
      const r = await bridgeCall("listInstalledApps");
      if (!r.ok) return;
      installedApps = r.apps || [];
      appsStale = false;
      const iconJobs = [];
      for (const a of installedApps) {
        const cacheKey = a.packageName + "|" + (a.versionCode || "")
          + "|" + (a.lastUpdateTime || "");
        if (cachedIcon(cacheKey)) { iconDiagnostics.cacheHit++; continue; }
        iconJobs.push((async () => {
          for (let attempt = 0; attempt < 3; attempt++) {
            try {
              iconDiagnostics.requested++;
              const ir = await queueIconLoad(
                () => bridgeCall("getAppIcon", a.packageName));
              if (ir && ir.ok && cacheIcon(cacheKey, ir.icon)) {
                iconDiagnostics.nativeOk++;
                return;
              }
              iconDiagnostics.nativeFail++;
              iconDiagnostics.lastFailures.push(a.packageName + ": " + ((ir && ir.error) || "invalid icon data"));
             
            } catch (e) { /* retry below */ }
            if (attempt < 2) {
              await new Promise(res => setTimeout(res, 500 * (attempt + 1)));
            }
          }
        })());
      }
      await Promise.allSettled(iconJobs);
      if (document.body.dataset.screen === "apps") renderApps();
    } catch (e) { /* Apps screen loads normally on open */ }
    finally { preloadAppsPromise = null; }
  })();
  return preloadAppsPromise;
}
async function loadApps(force) {
  if (loadAppsRetryTimer) { clearInterval(loadAppsRetryTimer); loadAppsRetryTimer = null; }
  if (installedApps && !force) { renderApps(); return; }
  if (!force && preloadAppsPromise) {
    await preloadAppsPromise;
    if (installedApps) { renderApps(); return; }
  }
  const btn = $("apps-reload");
  btn.disabled = true;
  try {
    const result = await withLoading("Loading installed apps…", "Reading apps…", async () => {
      const r = await bridgeCall("listInstalledApps");
      if (!r.ok) throw new Error(r.error || "Could not read the installed apps list.");
      installedApps = r.apps || [];
      appsStale = false;
      renderApps();
    });
    if (result && result.skipped) {
      // Retry once the running process finishes instead of showing
      // nothing. One timer only: repeated skipped calls replace it
      // instead of stacking intervals that all fire later.
      if (loadAppsRetryTimer) clearInterval(loadAppsRetryTimer);
      const deadline = Date.now() + 30000;
      loadAppsRetryTimer = setInterval(() => {
        if (!busy) {
          clearInterval(loadAppsRetryTimer);
          loadAppsRetryTimer = null;
          loadApps(force);
        } else if (Date.now() > deadline) {
          clearInterval(loadAppsRetryTimer);
          loadAppsRetryTimer = null;
        }
      }, 600);
    }
  } catch (e) {
    if (installedApps) {
      appsStale = true;
      renderApps();
      toast("Reload failed. Old list shown.");
    } else {
      $("apps-status").textContent = friendlyError(e);
      toast(friendlyError(e));
    }
  } finally {
    btn.disabled = false;
  }
}


// Stage 29: EchoApp and its clones never appear in Installed Apps
// (cannot clone a clone). The bridge already filters self +
// .echo<N> suffix; this also filters recorded clone packages
// (custom names) and keeps search/count consistent.
function isHiddenFromApps(packageName, recordPkgs) {
  if (!packageName) return true;
  if (packageName === "echo.celestine.app") return true;
  if (/\.echo[1-9][0-9]*$/.test(packageName)) return true;
  return !!(recordPkgs && recordPkgs.has(packageName));
}
function visibleInstalledApps() {
  const recordPkgs = new Set(load().map(c => c && c.pkg).filter(Boolean));
  return (installedApps || []).filter(a =>
    !isHiddenFromApps(a.packageName, recordPkgs));
}

function renderApps() {
  const q = $("app-search").value.trim().toLowerCase();
  const list = visibleInstalledApps().filter(a =>
    !q || a.label.toLowerCase().includes(q) || a.packageName.toLowerCase().includes(q));
  $("apps-status").textContent =
    `${list.length} apps` + (q ? ` matching "${q}"` : "") + ". Tap one to clone."
    + (appsStale ? " (old list)" : "");
  const ul = $("app-list");
  ul.innerHTML = "";
  const empty = $("apps-empty");
  if (empty) empty.hidden = !(installedApps && visibleInstalledApps().length && !list.length);
  updateHomeCounts();
  if (iconObserver) iconObserver.disconnect();
  iconObserver = typeof IntersectionObserver === "function"
    ? new IntersectionObserver(entries => {
        entries.forEach(en => {
          if (!en.isIntersecting) return;
          iconObserver.unobserve(en.target);
          loadIcon(en.target);
        });
      }, { rootMargin: "400px" })
    : null;
  const fragment = document.createDocumentFragment();
  const iconBoxes = [];
  list.forEach((a, i) => {
    const li = document.createElement("li");
    li.style.animationDelay = Math.min(i * 30, 300) + "ms";
    const iconBox = document.createElement("div");
    iconBox.className = "app-icon loading"; // shimmer placeholder until the icon arrives
    iconBox.dataset.pkg = a.packageName;
    iconBox.dataset.cacheKey = a.packageName + "|" + (a.versionCode || "")
      + "|" + (a.lastUpdateTime || "");
    iconBox.textContent = (a.label || "?").charAt(0).toUpperCase();
    const meta = document.createElement("div");
    meta.className = "app-meta";
    const title = document.createElement("strong");
    title.textContent = a.label;
    const pkg = document.createElement("div");
    pkg.className = "pkg";
    pkg.textContent = `${a.packageName} · version ${a.versionName || "-"} (${a.versionCode})`;
    meta.append(title, pkg);
    if (a.archived || a.enabled === false) {
      const badge = document.createElement("span");
      badge.className = "app-split";
      badge.textContent = a.archived ? "Archived" : "Disabled";
      meta.appendChild(badge);
    }
    if (a.splitCount) {
      const split = document.createElement("span");
      split.className = "app-split";
      split.textContent = "Split app · " + (a.splitCount + 1) + " parts";
      meta.appendChild(split);
    }
    const risk = cloneRisk(a);
    if (risk.risky) {
      const badge = document.createElement("span");
      badge.className = "app-risk";
      badge.innerHTML = CLONE_RISK_TRIANGLE;
      const text = document.createElement("span");
      text.textContent = risk.reason;
      badge.appendChild(text);
      meta.appendChild(badge);
    }
    const chevron = document.createElement("span");
    chevron.className = "chevron";
    chevron.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="m9 6 6 6-6 6"/></svg>';
    li.append(iconBox, meta, chevron);
    li.tabIndex = 0;
    li.setAttribute("role", "button");
    li.setAttribute("aria-label", "Clone " + a.label + ", " + a.packageName
      + (risk.risky ? ". Warning: may refuse clones" : ""));
    li.addEventListener("click", () => selectApp(a));
    li.addEventListener("keydown", e => {
      if (e.key === "Enter" || e.key === " ") { e.preventDefault(); selectApp(a); }
    });
    fragment.appendChild(li);
    iconBoxes.push(iconBox);
  });
  // Append BEFORE loading: detached-fragment cache hits were
  // discarded by the isConnected guard (0.27.7 root cause).
  ul.appendChild(fragment);
  iconBoxes.forEach((iconBox, i) => {
    if (!iconObserver || i < 60) loadIcon(iconBox);
    else iconObserver.observe(iconBox);
  });
}

// Per-icon loading: shimmer placeholder only, never the overlay.
async function loadIcon(box, attempt) {
  const pkg = box.dataset.pkg;
  const cacheKey = box.dataset.cacheKey || pkg;
  if (box.dataset.iconLoaded === "1") return;
  try {
    let uri = cachedIcon(cacheKey);
    if (uri) {
      iconDiagnostics.cacheHit++;
    } else {
      iconDiagnostics.requested++;
      const r = await queueIconLoad(() => bridgeCall("getAppIcon", pkg));
      if (!r || !r.ok || !cacheIcon(cacheKey, r.icon)) {
        iconDiagnostics.nativeFail++;
        iconDiagnostics.lastFailures.push(pkg + ": " + ((r && r.error) || "invalid icon data"));
       
        throw new Error((r && r.error) || "Icon unavailable.");
      }
      iconDiagnostics.nativeOk++;
      uri = r.icon;
    }
    // Do not discard detached boxes: applying to the node is safe
    // even if its row is inserted a tick later.
   
    const img = document.createElement("img");
    img.alt = "";
    img.src = uri;
    box.textContent = "";
    box.appendChild(img);
    box.dataset.iconLoaded = "1";
    box.classList.remove("loading");
    iconDiagnostics.uiApplied++;
  } catch (e) {
    // Retries with backoff: a transient bridge/queue failure must
    // not leave a permanent letter placeholder for a visible app.
    if ((attempt || 0) < 3 && box.isConnected) {
      const next = (attempt || 0) + 1;
      setTimeout(() => { if (box.isConnected) loadIcon(box, next); },
        700 * next);
    } else {
      box.classList.remove("loading"); /* initial letter stays visible */
      iconDiagnostics.uiFail++;
    }
  }
}

// Preparing a selected installed app (copies its base APK locally).
async function selectApp(a) {
  if (a.archived || a.enabled === false) {
    const choice = await choiceDialog(a.archived ? "Archived app" : "Disabled app",
      a.label + " is " + (a.archived ? "archived" : "disabled")
      + ". Its APK may be incomplete. Try anyway?",
      [{ label: "Cancel", value: null },
       { label: "Try anyway", value: "yes", primary: true }]);
    if (choice !== "yes") return;
  }
  try {
    const result = await withLoading("Preparing " + a.label + "…", a.splitCount
        ? "Copying base + " + a.splitCount + " split parts…"
        : "Copying APK…", async () => {
      const r = await bridgeCall("selectInstalledApp", a.packageName);
      if (!r.ok) { $("apps-status").textContent = friendlyError(r.error); toast(friendlyError(r.error)); return; }
      applyPicked(r);
      go("create");
    });
    if (result && result.skipped) toast("Please wait.");
  } catch (e) {
    $("apps-status").textContent = friendlyError(e);
    toast(friendlyError(e));
  }
}

let appSearchTimer = null;
$("app-search").addEventListener("input", () => {
  clearTimeout(appSearchTimer);
  appSearchTimer = setTimeout(renderApps, 150);
});
$("apps-reload").addEventListener("click", () => loadApps(true));

// --- First-run note about the new package identity (stage 4) ---
if (!safeGet(FIRST_RUN_KEY)) {
  $("first-run-note").style.display = "block";
}
$("log-close").addEventListener("click", closeLogModal);
$("log-modal").addEventListener("click", (e) => {
  if (e.target === $("log-modal")) closeLogModal();
});
$("choice-modal").addEventListener("click", (e) => {
  if (e.target === $("choice-modal")) closeChoiceDialog(null);
});
$("first-run-dismiss").addEventListener("click", () => {
  safeSet(FIRST_RUN_KEY, "1");
  $("first-run-note").style.display = "none";
});

// --- Settings (stage 6, Concept D) ---
// Theme persists locally. Hints are always shown.
const THEME_KEY = "echoapp-theme";
function themeChoice() {
  const saved = safeGet(THEME_KEY);
  if (["system", "light", "dark"].includes(saved)) return saved;
  const old = safeGet("localclone-dark-mode");
  return old === "1" ? "dark" : old === "0" ? "light" : "system";
}
function applySettings() {
  const choice = themeChoice();
  const dark = choice === "dark" || (choice === "system"
    && window.matchMedia
    && window.matchMedia("(prefers-color-scheme: dark)").matches);
  document.body.classList.toggle("dark", dark);
  document.documentElement.classList.toggle("dark", dark);
  document.documentElement.style.background = ""; // clear prepaint
  document.querySelectorAll("[data-theme-choice]").forEach((card) => {
    const selected = card.dataset.themeChoice === (dark ? "dark" : "light");
    card.classList.toggle("selected", selected);
    card.setAttribute("aria-pressed", selected ? "true" : "false");
  });
  // Legacy cleanup: hints used to be toggleable; drop the old key.
  try { localStorage.removeItem("localclone-prototype-notes"); } catch (e) {}
}
document.querySelectorAll("[data-theme-choice]").forEach((card) => {
  card.addEventListener("click", () => {
    safeSet(THEME_KEY, card.dataset.themeChoice);
    applySettings();
  });
});
if (window.matchMedia) {
  const mq = window.matchMedia("(prefers-color-scheme: dark)");
  if (mq.addEventListener) mq.addEventListener("change", applySettings);
}
try { applySettings(); } catch (e) { /* init must not stop script */ }

// --- In-app update (0.26.1): GitHub Releases, user-tapped only ---
// Cloning stays local; the native bridge makes the only network
// calls in EchoApp, only from these two buttons. The pure helpers
// below mirror the native UpdateLogic validation (fixed repo,
// https GitHub URLs, exact asset names); native re-checks every
// value and verifies the SHA-256 before opening the installer.
const UPDATE_INFO = {
  currentVersion: "0.27.20",
  source: "github.com/iopsa/EchoApp"
};
function parseVersionParts(v) {
  if (typeof v !== "string") return null;
  let t = v.trim();
  if (t.startsWith("v") || t.startsWith("V")) t = t.slice(1);
  t = t.split("-")[0].split("+")[0];
  if (!t || t.length > 32) return null;
  const parts = t.split(".");
  if (parts.length < 1 || parts.length > 4) return null;
  const out = [];
  for (const part of parts) {
    if (!/^[0-9]{1,6}$/.test(part)) return null;
    out.push(parseInt(part, 10));
  }
  return out;
}
function compareVersions(a, b) {
  const pa = parseVersionParts(a);
  const pb = parseVersionParts(b);
  if (!pa || !pb) return null;
  const len = Math.max(pa.length, pb.length);
  for (let i = 0; i < len; i++) {
    const va = i < pa.length ? pa[i] : 0;
    const vb = i < pb.length ? pb[i] : 0;
    if (va !== vb) return va < vb ? -1 : 1;
  }
  return 0;
}
function isReleaseApkName(name) {
  return typeof name === "string"
    && /^EchoApp-[0-9]+\.[0-9]+\.[0-9]+-arm64-release\.apk$/.test(name);
}
function isAllowedUpdateUrl(url, assetName) {
  if (typeof url !== "string" || typeof assetName !== "string") return false;
  const prefix = "https://github.com/iopsa/EchoApp/releases/download/";
  if (!url.startsWith(prefix)) return false;
  if (/[?#@\\]/.test(url)) return false;
  const rest = url.slice(prefix.length);
  const slash = rest.indexOf("/");
  if (slash <= 0 || slash !== rest.lastIndexOf("/")) return false;
  const tag = rest.slice(0, slash);
  if (rest.slice(slash + 1) !== assetName) return false;
  if (tag.includes("..") || tag.includes("%")) return false;
  return parseVersionParts(tag) !== null;
}
function pickUpdateAssets(assets) {
  let apk = null;
  let sums = null;
  if (!Array.isArray(assets)) return { apk, sums };
  for (const a of assets.slice(0, 50)) {
    if (!a || typeof a.name !== "string" || typeof a.url !== "string") continue;
    if (!isAllowedUpdateUrl(a.url, a.name)) continue;
    if (isReleaseApkName(a.name)) {
      const ver = a.name.slice("EchoApp-".length,
        a.name.length - "-arm64-release.apk".length);
      if (!apk || compareVersions(ver, apk.version) > 0) {
        apk = { name: a.name, url: a.url,
          size: Number.isFinite(a.size) ? a.size : 0, version: ver };
      }
    } else if ((a.name === "SHA256SUMS" || a.name === "SHA256SUMS.txt")
        && !sums) {
      sums = { name: a.name, url: a.url,
        size: Number.isFinite(a.size) ? a.size : 0 };
    }
  }
  return { apk, sums };
}
function parseSha256Sums(text, fileName) {
  if (typeof text !== "string" || typeof fileName !== "string") return null;
  if (text.length > 65536) return null;
  for (const line of text.split(/\r?\n/)) {
    const t = line.trim();
    if (!t || t.startsWith("#")) continue;
    const m = t.match(/^([0-9a-fA-F]{64})[ \t]+\*?(\.\/)?(.+)$/);
    if (m && m[3].trim() === fileName) return m[1].toLowerCase();
  }
  return null;
}
function formatUpdateSize(bytes) {
  if (!Number.isFinite(bytes) || bytes <= 0) return "";
  return " (" + (bytes / 1048576).toFixed(1) + " MB)";
}
let updateState = null; // {latestVersion, apk, sums, debugBuild}
// idle | checking | up-to-date | error | update-available | no-file
let updateUiState = "idle";
function setUpdateUiState(state, statusText) {
  updateUiState = state;
  const btn = $("update-download");
  // Download appears only when a newer installable update exists.
  if (btn) btn.hidden = state !== "update-available" || !updateState;
  const check = $("update-check");
  if (check) {
    check.disabled = state === "checking";
    check.textContent = state === "checking"
      ? "Checking…" : "Check for updates";
  }
  renderUpdateInfo(statusText);
}
function renderUpdateInfo(statusText) {
  const cur = $("update-current");
  if (cur) cur.textContent = "Current version: " + UPDATE_INFO.currentVersion;
  if (statusText != null) {
    const st = $("update-status");
    if (st) st.textContent = statusText;
  }
}
function setUpdateNotes(notes) {
  const el = $("update-notes");
  if (!el) return;
  const text = typeof notes === "string" ? notes.trim().slice(0, 4000) : "";
  el.textContent = text;
  el.hidden = !text;
}
async function checkForAppUpdate() {
  updateState = null;
  setUpdateUiState("checking", "Checking for updates…");
  const result = await withLoading("Checking for updates",
    "Checking GitHub…", async () => {
      let r;
      try {
        r = await bridgeCall("checkForUpdate");
      } catch (e) {
        setUpdateUiState("error", String(e && e.message || "").includes(
          "Native bridge unavailable")
          ? "Open EchoApp on your phone."
          : "Could not check for updates. Try again.");
        return;
      }
      if (!r || !r.ok) {
        updateState = null;
        setUpdateNotes("");
        setUpdateUiState("error",
          (r && r.error) || "Could not check for updates. Try again.");
        return;
      }
      if (typeof r.currentVersion === "string" && r.currentVersion) {
        UPDATE_INFO.currentVersion = r.currentVersion;
      }
      const cmp = compareVersions(r.latestVersion,
        UPDATE_INFO.currentVersion);
      const picked = pickUpdateAssets(r.assets);
      if (cmp !== null && cmp > 0 && picked.apk && picked.sums) {
        updateState = { latestVersion: r.latestVersion,
          apk: picked.apk, sums: picked.sums,
          debugBuild: r.debugBuild === true };
        const btn = $("update-download");
        btn.textContent = "Download and install " + r.latestVersion
          + formatUpdateSize(picked.apk.size);
        setUpdateNotes(r.notes);
        setUpdateUiState("update-available", "Update available: " + r.latestVersion
          + " (you have " + UPDATE_INFO.currentVersion + ")."
          + (updateState.debugBuild
            ? " Debug build: this update cannot install over it."
            : ""));
      } else if (cmp !== null && cmp > 0) {
        updateState = null;
        setUpdateNotes(r.notes);
        setUpdateUiState("no-file", "Update " + r.latestVersion
          + " is out, but no file found.");
      } else {
        updateState = null;
        setUpdateNotes("");
        setUpdateUiState("up-to-date", "You're up to date ("
          + UPDATE_INFO.currentVersion + ").");
      }
    });
  if (result && result.skipped) {
    setUpdateUiState("idle", "Not checked yet.");
    toast("Please wait.");
  }
}
async function downloadAppUpdate() {
  if (!updateState) return;
  const state = updateState;
  const result = await withLoading("Downloading update",
    "Downloading…", async () => {
      let r;
      try {
        // Real native progress (bytes downloaded, verify, installer
        // session) — no timer estimate that can claim "Opening
        // installer" while the download is still running.
        r = await bridgeCallP("downloadUpdate", pr => {
          setLoading("Downloading update", pr.label || "Downloading…",
            { pct: pr.pct || 0,
              label: Math.round(pr.pct || 0) + "%" });
        }, state.apk.name, state.apk.url, state.sums.url,
          state.apk.size || 0);
      } catch (e) {
        if (isCancelled(e)) {
          renderUpdateInfo("Stopped. Tap Download to retry.");
          return;
        }
        renderUpdateInfo("Download failed. Try again.");
        return;
      }
      if (r && r.ok && (r.installed || r.confirmed)) {
        renderUpdateInfo("Update installed.");
        toast("Update installed.");
      } else if (r && r.ok && r.installerOpened) {
        renderUpdateInfo("Confirm install to finish.");
        toast("Confirm install to finish.");
      } else {
        renderUpdateInfo((r && r.error)
          || "Download failed. Try again.");
      }
    });
  if (result && result.skipped) toast("Please wait.");
}
try {
  setUpdateUiState("idle");
  $("update-check").addEventListener("click", checkForAppUpdate);
  $("update-download").addEventListener("click", downloadAppUpdate);
} catch (e) { /* settings card must not stop the app */ }


// --- Stage 7 clone options ---

function collectOptions(num) {
  const collected = collectOptionsRaw(num);
  collected.stampOptions = stampOptionsString(collected);
  return collected;
}
function collectOptionsRaw(num) {
  const removePermissions = Array.from(selectedPermissions);
  const matchedRule = appliedRule && picked
    ? matchRule(picked.packageName, picked) : null;
  const ruleStillApplies = !!(matchedRule
    && matchedRule.id === appliedRule.id);
  return {
    versionName: removedUiOptions.versionName.trim(),
    versionCode: removedUiOptions.versionCode > 0
      ? removedUiOptions.versionCode : -1,
    orientation: removedUiOptions.orientation,
    removePermissions,
    debuggable: removedUiOptions.debuggable,
    hideFromLauncher: removedUiOptions.hideFromLauncher,
    allowBackup: manifestToggleState.allowBackup,
    largeHeap: manifestToggleState.largeHeap,
    usesCleartextTraffic: manifestToggleState.usesCleartextTraffic,
    resizeableActivity: manifestToggleState.resizeableActivity,
    hardwareAccelerated: manifestToggleState.hardwareAccelerated,
    supportsRtl: manifestToggleState.supportsRtl,
    extractNativeLibs: manifestToggleState.extractNativeLibs,
    excludeFromRecents: manifestToggleState.excludeFromRecents,
    disableComponents: Array.from(selectedComponents),
    disableBootReceivers: bootReceiversOff,
    nativeHooksMode: (document.querySelector('input[name="native-hooks"]:checked') || {}).value || "essential",
    replacementIconDataUri: usePickedIcon ? (pickedIconDataUri || "") : "",
    usePickedIcon,
    iconTintRgb: tintEnabled
      ? parseInt($("icon-tint").value.slice(1), 16) : -1,
    iconGrayscale: $("icon-gray").checked,
    iconRotateDegrees: parseInt($("icon-rotate").value, 10),
    iconFlipHorizontal: $("icon-flip").checked,
    iconBadgeNumber: $("icon-badge").checked ? num : 0,
    preset: currentPreset,
    colorEdits: collectColorEdits(),
    stringEdits: collectStringEdits(),
    removeIntentFilters: intentFilterState.removeIntentFilters.slice(),
    removeDeepLinkFilters: intentFilterState.removeDeepLinkFilters,
    intentScheme: intentFilterState.intentScheme.trim(),
    intentHost: intentFilterState.intentHost.trim(),
    drawableReplacements: Object.assign({}, drawableReplacementMap),
    mergeSplits: $("opt-merge-splits").checked,
    ruleId: ruleStillApplies ? appliedRule.id : "",
    ruleName: ruleStillApplies ? appliedRule.name : "",
    slimClone: removedUiOptions.slimClone,
    minSdkOverride: removedUiOptions.minSdkOverride > 0
      ? removedUiOptions.minSdkOverride : -1,
    targetSdkOverride: removedUiOptions.targetSdkOverride > 0
      ? removedUiOptions.targetSdkOverride : -1,
    themeStyle: removedUiOptions.themeStyle || "",
    shortcutAlias: removedUiOptions.shortcutAlias,
    hexReplacements: collectHexReplacements(),
    splashColorRgb: splashColorRgbValue,
    splashImageDataUri: splashImageDataUri || "",
    forceLocale: forceLocaleValue || ""
  };
}


// Checked components survive search filtering (hidden rows keep their state).

function renderComponents(comps) {
  sourceComponents = comps || [];
  if (bootReceiversOff) sourceComponents.forEach(c => {
    if (c.boot) selectedComponents.add(c.type + ":" + c.name);
  });
}
function syncBootReceiversFlag() {
  const boot = sourceComponents.filter(c => c.boot);
  if (boot.length) bootReceiversOff = boot.every(c =>
    selectedComponents.has(c.type + ":" + c.name));
}

// Permissions UI removed; source permissions are kept only so the
// Privacy preset, learned rules, and saved clone options still apply
// their removed-permission lists via the engine.
function renderPermissions(perms, keepSelection) {
  if (!keepSelection) {
    sourcePermissions = perms || [];
    selectedPermissions.clear();
  }
}

function defaultIconNote() {
  if (!picked) return "Pick a source to see its icon.";
  const meta = sourceMeta || picked;
  if (meta && meta.adaptiveIconCount > 0) {
    return "Adaptive icon.";
  }
  if (meta && meta.iconEntryCount === 0 && !meta.webpIconCount
      && !meta.vectorIconCount) {
    return "No icon image found. Icon edits may not work.";
  }
  return "Preview updates live.";
}
function setSourceIcon(dataUri, meta, gen) {
  usePickedIcon = false;
  pickedIconImg = null;
  pickedIconDataUri = null;
  $("reset-icon").hidden = true;
  const note = $("icon-note");
  if (meta && meta.adaptiveIconCount > 0) {
    note.textContent = "Adaptive icon.";
  } else if (meta && meta.iconEntryCount === 0 && !meta.webpIconCount && !meta.vectorIconCount) {
    note.textContent = "No icon image found. Icon edits may not work.";
  } else if (meta && meta.unprocessableIconCount > 0) {
    note.textContent = meta.iconEntryCount + " icon size(s) editable; " + meta.unprocessableIconCount + " unchanged.";
  } else {
    note.textContent = "Preview updates live.";
  }
  if (!dataUri) { sourceIconImg = null; drawIconPreview(); return; }
  const img = new Image();
  img.onload = () => {
    if (gen != null && gen !== sourceGen) return; // newer source picked meanwhile
    sourceIconImg = img; drawIconPreview();
  };
  img.src = dataUri;
}

// Canvas preview mirroring the engine transforms (tint/gray/flip/rotate/badge).
function drawIconPreview() {
  const canvas = $("icon-preview");
  if (!canvas) return;
  const ctx = canvas.getContext("2d");
  const size = canvas.width;
  ctx.clearRect(0, 0, size, size);
  const img = usePickedIcon && pickedIconImg ? pickedIconImg : sourceIconImg;
  if (!img) {
    ctx.fillStyle = "#94a3b8";
    ctx.font = "600 13px system-ui, sans-serif";
    ctx.textAlign = "center";
    ctx.fillText("No icon", size / 2, size / 2);
    return;
  }
  const off = document.createElement("canvas");
  off.width = size; off.height = size;
  const octx = off.getContext("2d");
  const side = Math.min(img.width, img.height);
  octx.drawImage(img, (img.width - side) / 2, (img.height - side) / 2,
    side, side, 0, 0, size, size);
  if ($("icon-gray").checked || tintEnabled) {
    const data = octx.getImageData(0, 0, size, size);
    const tint = parseInt($("icon-tint").value.slice(1), 16);
    const tr = (tint >> 16) & 255, tg = (tint >> 8) & 255, tb = tint & 255;
    for (let i = 0; i < data.data.length; i += 4) {
      if (data.data[i + 3] === 0) continue;
      const lum = (data.data[i] * 299 + data.data[i + 1] * 587 + data.data[i + 2] * 114) / 1000;
      if (tintEnabled) {
        data.data[i] = Math.min(255, lum * tr / 128);
        data.data[i + 1] = Math.min(255, lum * tg / 128);
        data.data[i + 2] = Math.min(255, lum * tb / 128);
      } else {
        data.data[i] = data.data[i + 1] = data.data[i + 2] = lum;
      }
    }
    octx.putImageData(data, 0, 0);
  }
  ctx.save();
  ctx.translate(size / 2, size / 2);
  ctx.rotate(parseInt($("icon-rotate").value, 10) * Math.PI / 180);
  if ($("icon-flip").checked) ctx.scale(-1, 1);
  ctx.drawImage(off, -size / 2, -size / 2);
  ctx.restore();
  if ($("icon-badge").checked) {
    const num = cloneNumber;
    const radius = size / 4;
    const cx = size - radius - 2, cy = size - radius - 2;
    ctx.beginPath(); ctx.arc(cx, cy, radius + 2, 0, Math.PI * 2);
    ctx.fillStyle = "#ffffff"; ctx.fill();
    ctx.beginPath(); ctx.arc(cx, cy, radius, 0, Math.PI * 2);
    ctx.fillStyle = "#111827"; ctx.fill();
    ctx.fillStyle = "#ffffff";
    ctx.font = "700 " + Math.round(radius * (String(num).length > 2 ? 0.8 : 1.1)) + "px system-ui, sans-serif";
    ctx.textAlign = "center"; ctx.textBaseline = "middle";
    ctx.fillText(String(num), cx, cy + 1);
  }
}
["icon-badge", "icon-flip"]
  .forEach(id => $(id).addEventListener("input", () => {
    drawIconPreview();
    if (typeof updateVectorWarning === "function") updateVectorWarning();
  }));
// Tint picker: tapping a swatch or choosing a custom color applies the
// tint immediately (previously the color input did nothing until a
// separate switch was turned on, so the preview never changed).
function refreshTintUi() {
  const current = $("icon-tint").value.toLowerCase();
  document.querySelectorAll(".tint-swatch").forEach(el => {
    const on = tintEnabled && el.dataset.color === current;
    el.classList.toggle("selected", on);
    el.setAttribute("aria-pressed", on ? "true" : "false");
  });
  const isPreset = Array.from(document.querySelectorAll(".tint-swatch"))
    .some(el => el.dataset.color === current);
  document.querySelector(".tint-custom").classList.toggle("selected", tintEnabled && !isPreset);
  $("tint-clear").classList.toggle("selected", !tintEnabled);
  $("tint-clear").setAttribute("aria-pressed", !tintEnabled ? "true" : "false");
  $("tint-value").textContent = tintEnabled ? current.toUpperCase() : "None";
}
function setTint(color) {
  if (color) $("icon-tint").value = color;
  tintEnabled = !!color;
  if (tintEnabled) $("icon-gray").checked = false;
  refreshTintUi();
  drawIconPreview();
}
document.querySelectorAll(".tint-swatch").forEach(el =>
  el.addEventListener("click", () => {
    setTint(el.dataset.color); markPresetCustom(); updateOptionsSummary();
  }));
$("icon-tint").addEventListener("input", () => {
  setTint($("icon-tint").value); markPresetCustom(); updateOptionsSummary();
});
$("tint-clear").addEventListener("click", () => {
  setTint(null); markPresetCustom(); updateOptionsSummary();
});
$("icon-gray").addEventListener("input", () => {
  if ($("icon-gray").checked && tintEnabled) { tintEnabled = false; refreshTintUi(); }
  drawIconPreview();
});
try { refreshTintUi(); } catch (e) { /* init must not stop script */ }
$("icon-rotate").addEventListener("input", () => {
  $("icon-rotate-value").textContent = $("icon-rotate").value + "°";
  drawIconPreview();
});

// Downscale a picked image before it is stored in a clone record, so update
// options stay small enough for localStorage. Falls back to the original.
function downscaleDataUri(uri, maxDim) {
  return new Promise(resolve => {
    if (!uri || uri.length < 60000) { resolve(uri); return; }
    const img = new Image();
    img.onload = () => {
      try {
        let dim = maxDim;
        let out = uri;
        for (let attempt = 0; attempt < 3; attempt++) {
          const scale = Math.min(1, dim / Math.max(img.width, img.height, 1));
          const canvas = document.createElement("canvas");
          canvas.width = Math.max(1, Math.round(img.width * scale));
          canvas.height = Math.max(1, Math.round(img.height * scale));
          canvas.getContext("2d").drawImage(img, 0, 0, canvas.width, canvas.height);
          out = canvas.toDataURL("image/png");
          if (out.length <= MAX_STORED_IMAGE_CHARS) break;
          dim = Math.round(dim / 2);
        }
        resolve(out.length < uri.length ? out : uri);
      } catch (e) { resolve(uri); }
    };
    img.onerror = () => resolve(uri);
    img.src = uri;
  });
}

// 0.27.8: resize a picked icon to exactly 512px, losslessly.
// Center-crop square (no distortion), downscale in halving steps
// with high-quality smoothing (one coarse step aliases detail;
// a small intermediate would blur), and always store PNG — the
// old JPEG storage recompressed photos before they reached the
// APK. The preview and the clone both use this same 512px PNG.
function preparePickedIconDataUri(uri) {
  return new Promise(resolve => {
    const img = new Image();
    img.onload = () => {
      try {
        const side = Math.min(img.width, img.height);
        if (!side) { resolve(uri); return; }
        const drawSquare = (source, sx, sy, sSide, dim) => {
          const canvas = document.createElement("canvas");
          canvas.width = dim; canvas.height = dim;
          const ctx = canvas.getContext("2d");
          ctx.imageSmoothingEnabled = true;
          ctx.imageSmoothingQuality = "high";
          ctx.drawImage(source, sx, sy, sSide, sSide, 0, 0, dim, dim);
          return canvas;
        };
        // First canvas caps a huge source at 2048px; the bridge
        // already hands over at most 768px, so this is a guard.
        let dim = Math.min(side, 2048);
        let canvas = drawSquare(img,
          (img.width - side) / 2, (img.height - side) / 2, side, dim);
        while (dim / 2 >= 512) {
          dim = Math.round(dim / 2);
          canvas = drawSquare(canvas, 0, 0, canvas.width, dim);
        }
        if (dim !== 512) {
          canvas = drawSquare(canvas, 0, 0, canvas.width, 512);
        }
        resolve(canvas.toDataURL("image/png") || uri);
      } catch (e) { resolve(uri); }
    };
    img.onerror = () => resolve(uri);
    img.src = uri;
  });
}

$("pick-icon").addEventListener("click", async () => {
  const btn = $("pick-icon");
  const gen = sourceGen;
  btn.disabled = true;
  try {
    const result = await withLoading("Opening image picker…", "Pick an icon image.", async () => {
      const r = await bridgeCall("pickIcon");
      if (!r.ok) { toast(friendlyError(r.error)); return; }
      const uri = await preparePickedIconDataUri(r.icon);
      if (gen !== sourceGen) { toast("Source changed. Icon not applied."); return; }
      pickedIconDataUri = uri;
      const img = new Image();
      img.onload = () => {
        if (gen !== sourceGen) return;
        pickedIconImg = img;
        usePickedIcon = true;
        $("reset-icon").hidden = false;
        $("icon-note").textContent = "Using your image as icon.";
        markPresetCustom();
        drawIconPreview();
        updateVectorWarning();
      };
      img.src = uri;
    });
    if (result && result.skipped) toast("Please wait.");
  } catch (e) { toast(friendlyError(e)); }
  finally { btn.disabled = false; }
});
$("reset-icon").addEventListener("click", () => {
  usePickedIcon = false;
  pickedIconImg = null;
  pickedIconDataUri = null;
  $("reset-icon").hidden = true;
  $("icon-note").textContent = defaultIconNote();
  drawIconPreview();
  updateVectorWarning();
  updateOptionsSummary();
});
try { drawIconPreview(); } catch (e) { /* init must not stop script */ }


// --- Stage 13: compatibility presets, resource editing, signing key ---
// Advanced sections removed from UI; preset/rule/saved defaults still apply.
let manifestToggleState = { allowBackup:null, largeHeap:null, usesCleartextTraffic:null,
  resizeableActivity:null, hardwareAccelerated:null, supportsRtl:null,
  extractNativeLibs:null, excludeFromRecents:null };
let intentFilterState = { removeIntentFilters:[], removeDeepLinkFilters:false,
  intentScheme:"", intentHost:"" };
// Identity & manifest and Size, SDK & advanced sections removed from
// the Create UI (0.27.15, user choice). Their values live in memory
// only, so saved clones, rules, presets and failure recovery still
// apply them through the engine exactly as before.
function defaultRemovedUiOptions() {
  return { versionName:"", versionCode:-1, orientation:-2,
    debuggable:null, hideFromLauncher:false, slimClone:false,
    shortcutAlias:false, minSdkOverride:-1, targetSdkOverride:-1,
    themeStyle:"", hexReplacements:[] };
}
let removedUiOptions = defaultRemovedUiOptions();
function resetRemovedUiOptions() {
  removedUiOptions = defaultRemovedUiOptions();
}
function loadRemovedUiOptions(o) {
  o = o || {};
  removedUiOptions = {
    versionName: typeof o.versionName === "string" ? o.versionName : "",
    versionCode: o.versionCode > 0 ? o.versionCode : -1,
    orientation: Number.isFinite(o.orientation) ? o.orientation : -2,
    debuggable: o.debuggable == null ? null : !!o.debuggable,
    hideFromLauncher: !!o.hideFromLauncher,
    slimClone: !!o.slimClone,
    shortcutAlias: !!o.shortcutAlias,
    minSdkOverride: o.minSdkOverride > 0 ? o.minSdkOverride : -1,
    targetSdkOverride: o.targetSdkOverride > 0 ? o.targetSdkOverride : -1,
    themeStyle: typeof o.themeStyle === "string" ? o.themeStyle : "",
    hexReplacements: (Array.isArray(o.hexReplacements)
      ? o.hexReplacements : []).map(h => ({
        entry: h && typeof h.entry === "string" ? h.entry : "",
        find: h && typeof h.find === "string" ? h.find : "",
        replace: h && typeof h.replace === "string" ? h.replace : "" }))
  };
}
function resetAdvancedState(){ manifestToggleState={allowBackup:null,largeHeap:null,usesCleartextTraffic:null,resizeableActivity:null,hardwareAccelerated:null,supportsRtl:null,extractNativeLibs:null,excludeFromRecents:null}; intentFilterState={removeIntentFilters:[],removeDeepLinkFilters:false,intentScheme:"",intentHost:""}; }
const PRESET_NOTES = {
  safe: "Safe: keep everything. Most compatible.",
  balanced: "Balanced: this device's libraries only.",
  privacy: "Privacy: fewer permissions. Some features may break.",
  minimal: "Minimal: smaller, quieter clone.",
  custom: "Custom: your choices."
};
const SENSITIVE_PERMISSIONS = [
  "CAMERA", "RECORD_AUDIO", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION",
  "READ_CONTACTS", "WRITE_CONTACTS", "READ_SMS", "SEND_SMS", "RECEIVE_SMS",
  "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "READ_MEDIA_IMAGES",
  "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO", "READ_PHONE_STATE", "CALL_PHONE",
  "BODY_SENSORS", "READ_CALENDAR", "WRITE_CALENDAR", "GET_ACCOUNTS",
  "ACCESS_BACKGROUND_LOCATION", "BLUETOOTH_CONNECT", "NEARBY_WIFI_DEVICES"
];
// 0.27.8: Advertising ID permission, exact name only.
function isSensitivePermission(perm) {
  return perm === "com.google.android.gms.permission.AD_ID"
    || SENSITIVE_PERMISSIONS.includes(String(perm).split(".").pop());
}
function setNativeHooks(mode) {
  document.querySelectorAll('input[name="native-hooks"]').forEach(el => {
    el.checked = el.value === mode;
  });
}
function applyPreset(name, silent) {
  currentPreset = name;
  document.querySelectorAll(".preset-btn").forEach(el => {
    const on = el.dataset.preset === name;
    el.classList.toggle("selected", on);
    el.setAttribute("aria-pressed", on ? "true" : "false");
  });
  $("preset-note").textContent = PRESET_NOTES[name] || PRESET_NOTES.custom;
  if (name === "custom") return;
  resetManualOptionsForPreset();
  // Reset risky choices first, then apply the preset.
  selectedPermissions.clear();
  selectedComponents.clear();
  bootReceiversOff = false;
  resetAdvancedState();
  removedUiOptions.orientation = -2;
  removedUiOptions.debuggable = null;
  removedUiOptions.hideFromLauncher = false;
  if (name === "safe") {
    setNativeHooks("full");
  } else if (name === "balanced") {
    setNativeHooks("essential");
  } else if (name === "minimal") {
    setNativeHooks("essential");
    bootReceiversOff = true;
    sourceComponents.forEach(c => { if (c.boot) selectedComponents.add(c.type + ":" + c.name); });
  } else if (name === "privacy") {
    setNativeHooks("essential");
    sourcePermissions.forEach(perm => {
      if (isSensitivePermission(perm)) selectedPermissions.add(perm);
    });
    bootReceiversOff = true;
    sourceComponents.forEach(c => { if (c.boot) selectedComponents.add(c.type + ":" + c.name); });
    manifestToggleState.allowBackup = false;
    manifestToggleState.usesCleartextTraffic = false;
    removedUiOptions.debuggable = false;
  }
  updateOptionsSummary();
  if (!silent) toast(PRESET_NOTES[name]);
}
document.querySelectorAll(".preset-btn").forEach(el =>
  el.addEventListener("click", () => applyPreset(el.dataset.preset)));
// Manual edits after a preset switch it to Custom (stored with the clone).
function markPresetCustom() {
  if (currentPreset === "custom") return;
  currentPreset = "custom";
  document.querySelectorAll(".preset-btn").forEach(el => {
    el.classList.remove("selected");
    el.setAttribute("aria-pressed", "false");
  });
  $("preset-note").textContent = PRESET_NOTES.custom;
}
$("screen-create").addEventListener("change", (e) => {
  const id = e.target.id || "";
  if (["clone-name", "pkg-preview", "pkg-origin", "apk-name",
       "clone-number-value"].includes(id)) {
    return;
  }
  if (e.target.closest && e.target.closest(".preset-row")) return;
  markPresetCustom();
});

// Colors & strings UI removed; source values kept only so saved
// color/string edits from older clones still apply via the engine.
const HEX_COLOR_RE = /^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/;
function renderResources(colors, strings, meta) {
  sourceColors = colors;
  sourceStrings = strings;
}
function collectColorEdits() {
  const edits = {};
  const byName = new Map(sourceColors.map(c => [c.name, c]));
  Object.keys(colorEditsMap).forEach(name => {
    const original = byName.get(name);
    if (!original || !HEX_COLOR_RE.test(String(original.value || ""))) {
      return;
    }
    const origRgb = "#" + String(original.value).replace("#", "")
      .slice(-6).toLowerCase();
    const value = colorEditsMap[name].toLowerCase();
    if (value !== origRgb) {
      const alpha = String(original.value).replace("#", "").length === 8
        ? String(original.value).replace("#", "").slice(0, 2) : "FF";
      edits[name] = "#" + alpha + value.slice(1).toUpperCase();
    }
  });
  return edits;
}
function collectStringEdits() {
  const edits = {};
  const byName = new Map(sourceStrings.map(s => [s.name, s]));
  Object.keys(stringEditsMap).forEach(name => {
    const original = byName.get(name);
    if (original && stringEditsMap[name] !== original.value) {
      edits[name] = stringEditsMap[name];
    }
  });
  return edits;
}

// Signing key is automatic (no Settings card). Info is still read
// for the clone log / fingerprint and Full backup, which can include
// the exportable key internally.
function normalizeFingerprint(fp) {
  const plain = String(fp || "").trim().replace(/:/g, "").toLowerCase();
  return /^[0-9a-f]{64}$/.test(plain) ? plain : "";
}
async function refreshKeyStatus() {
  const gen = ++keyStatusGen;
  try {
    const r = await bridgeCall("signingKeyInfo");
    if (gen !== keyStatusGen || !r.ok) return;
    keyMode = ["shared", "software", "device"].includes(r.mode)
      ? r.mode : "shared";
    const sharedBtn = $("use-shared-key");
    if (sharedBtn) sharedBtn.hidden = keyMode === "shared";
    keyFingerprint = r.fingerprint || "";
    keyHasExportable = !!r.hasExportableKey;
    // No toast for key warnings: the persisted fallback note
    // repeated on every open. It goes to the exported Log;
    // real key errors still surface when cloning.
    keyWarningNote = r.keyWarning ? String(r.keyWarning) : "";
  } catch (e) { /* preview: key info unavailable, cloning UI unaffected */ }
}
refreshKeyStatus();


// --- Stage 23: local compatibility rules, friendly errors, learn-from-log ---
// Rules only preset file-level clone options EchoApp can honestly apply.
// They never inject runtime code and cannot bypass signature/integrity or
// server checks. Bundled seed is tiny (generic categories, ~15 KB); user rules
// live in localStorage and win over bundled rules of the same match tier.
const RULES_KEY = "echoapp-rules-v1";
const BUNDLED_RULES = [
  { id: "bundled-muse", name: "Muse (tested settings)", match: "exact",
    package: "com.facebook.aura", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    iconNote: "Vector icon. Replace, badge, tint, grayscale work.",
    note: "Safe. Keep everything. Do not merge splits." },
  { id: "bundled-whatsapp", name: "WhatsApp", match: "exact",
    package: "com.whatsapp", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Keep everything. Login may fail." },
  { id: "bundled-telegram", name: "Telegram", match: "exact",
    package: "org.telegram.messenger", preset: "balanced", nativeHooksMode: "essential",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Balanced. Do not merge splits." },
  { id: "bundled-spotify", name: "Spotify (split-heavy)", match: "exact",
    package: "com.spotify.music", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Do not merge splits." },
  { id: "bundled-meta", name: "Meta apps", match: "prefix",
    package: "com.facebook.", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Keep everything. Some features may fail." },
  { id: "bundled-instagram", name: "Instagram", match: "prefix",
    package: "com.instagram.", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Keep everything. Do not merge splits." },
  { id: "bundled-google", name: "Google apps", match: "prefix",
    package: "com.google.", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Keep everything. Play services/licensing may fail." },
  { id: "bundled-bank", name: "Banking app warning", match: "contains",
    package: "bank", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true,
    note: "Banking: do not clone. Never bank from a clone." },
  { id: "bundled-finance", name: "Finance app warning", match: "contains",
    package: "finance", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true,
    note: "Finance: login likely fails. Keep everything." },
  { id: "bundled-wallet", name: "Wallet / payment warning", match: "contains",
    package: "wallet", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true,
    note: "Payments: do not pay from a clone." },
  { id: "bundled-split-heavy", name: "Split-heavy app", match: "condition",
    package: "", minSplitCount: 3, preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Many splits. Do not merge." },
  // Iteration 1: generic category rules. These only preset safe
  // file-level options and warn; they are not per-app tested claims.
  // Vendor prefixes: large-vendor apps often check signatures or
  // bundle native code, so keep everything and do not merge.
  { id: "bundled-microsoft", name: "Microsoft apps", match: "prefix", package: "com.microsoft.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-amazon", name: "Amazon apps", match: "prefix", package: "com.amazon.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-adobe", name: "Adobe apps", match: "prefix", package: "com.adobe.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-mozilla", name: "Mozilla apps", match: "prefix", package: "org.mozilla.", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Do not merge splits." },
  { id: "bundled-opera", name: "Opera apps", match: "prefix", package: "com.opera.", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Do not merge splits." },
  { id: "bundled-samsung", name: "Samsung apps", match: "prefix", package: "com.samsung.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-xiaomi", name: "Xiaomi / MIUI apps", match: "prefix", package: "com.xiaomi.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-miui", name: "MIUI apps", match: "prefix", package: "com.miui.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  // Keyword categories (segment-aware matching, see keywordMatches).
  { id: "bundled-messenger", name: "Messenger / chat app", match: "contains", package: "messenger", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-chat", name: "Chat app", match: "contains", package: "chat", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Login may fail." },
  { id: "bundled-mail", name: "Mail app", match: "contains", package: "mail", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Sign-in is per clone, notifications may need re-enabling." },
  { id: "bundled-browser", name: "Browser app", match: "contains", package: "browser", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Set the clone as default browser separately if wanted." },
  { id: "bundled-music", name: "Music / audio app", match: "contains", package: "music", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep libraries. Subscriptions may not carry over." },
  { id: "bundled-audio", name: "Audio app", match: "contains", package: "audio", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep native libraries for codecs; do not merge splits." },
  { id: "bundled-podcast", name: "Podcast app", match: "contains", package: "podcast", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Downloads are stored per clone." },
  { id: "bundled-video", name: "Video / streaming app", match: "contains", package: "video", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep libraries. Protected playback may fail." },
  { id: "bundled-streaming", name: "Streaming app", match: "contains", package: "streaming", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-game", name: "Game", match: "contains", package: "game", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep all libraries. Do not merge. Anti-cheat may block." },
  { id: "bundled-shopping", name: "Shopping app", match: "contains", package: "shopping", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Do not pay from a clone." },
  { id: "bundled-shop", name: "Shop app", match: "contains", package: "shop", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Do not pay from a clone." },
  { id: "bundled-marketplace", name: "Marketplace app", match: "contains", package: "marketplace", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Payment may fail." },
  { id: "bundled-photo", name: "Photo app", match: "contains", package: "photo", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Photo library access is granted per clone." },
  { id: "bundled-camera", name: "Camera app", match: "contains", package: "camera", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep libraries + camera. Vendor features may fail." },
  { id: "bundled-gallery", name: "Gallery app", match: "contains", package: "gallery", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Media access is granted per clone." },
  { id: "bundled-maps", name: "Maps app", match: "contains", package: "maps", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-navigation", name: "Navigation app", match: "contains", package: "navigation", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything + location permission. Offline maps are per clone." },
  { id: "bundled-news", name: "News app", match: "contains", package: "news", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Subscriptions may not carry over." },
  { id: "bundled-social", name: "Social app", match: "contains", package: "social", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Login may fail." },
  { id: "bundled-health", name: "Health app", match: "contains", package: "health", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Health-data sync is per clone and may refuse." },
  { id: "bundled-fitness", name: "Fitness app", match: "contains", package: "fitness", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything + sensor permissions. Wearable pairing is per clone." },
  { id: "bundled-education", name: "Education app", match: "contains", package: "education", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Course downloads are per clone." },
  { id: "bundled-learning", name: "Learning app", match: "contains", package: "learning", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Progress syncs through the account, not the clone." },
  { id: "bundled-office", name: "Office / documents app", match: "contains", package: "office", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Documents are stored per clone unless cloud-synced." },
  { id: "bundled-document", name: "Document app", match: "contains", package: "document", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. File access is granted per clone." },
  { id: "bundled-cloud", name: "Cloud / drive app", match: "contains", package: "cloud", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Sign-in and sync are per clone." },
  { id: "bundled-backup", name: "Backup app", match: "contains", package: "backup", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. A clone can only back up its own data." },
  { id: "bundled-password", name: "Password manager warning", match: "contains", package: "password", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Do not store passwords in a clone." },
  { id: "bundled-authenticator", name: "Authenticator warning", match: "contains", package: "authenticator", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Codes do not transfer. Keep original." },
  { id: "bundled-crypto", name: "Crypto warning", match: "contains", package: "crypto", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Never hold funds in a clone." },
  { id: "bundled-trading", name: "Trading warning", match: "contains", package: "trading", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Do not trade from a clone." },
  { id: "bundled-loan", name: "Loan / credit warning", match: "contains", package: "loan", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Loan apps usually refuse clones." },
  { id: "bundled-insurance", name: "Insurance warning", match: "contains", package: "insurance", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Keep original for claims." },
  { id: "bundled-vpn", name: "VPN app", match: "contains", package: "vpn", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Only one VPN can run at a time." },
  // Iteration 2: more generic categories + vendor prefixes. Same
  // rules as iteration 1: safe file-level presets and honest notes
  // only, no per-app tested claims.
  { id: "bundled-huawei", name: "Huawei apps", match: "prefix", package: "com.huawei.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-honor", name: "Honor apps", match: "prefix", package: "com.hihonor.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-oppo", name: "OPPO apps", match: "prefix", package: "com.oppo.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-vivo", name: "vivo apps", match: "prefix", package: "com.vivo.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-oneplus", name: "OnePlus apps", match: "prefix", package: "com.oneplus.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-sony", name: "Sony apps", match: "prefix", package: "com.sony", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-lg", name: "LG apps", match: "prefix", package: "com.lge.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-motorola", name: "Motorola apps", match: "prefix", package: "com.motorola.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-asus", name: "ASUS apps", match: "prefix", package: "com.asus.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-lenovo", name: "Lenovo apps", match: "prefix", package: "com.lenovo.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-delivery", name: "Delivery app", match: "contains", package: "delivery", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything + location. Do not pay from a clone." },
  { id: "bundled-food", name: "Food app", match: "contains", package: "food", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-ride", name: "Ride / transport app", match: "contains", package: "ride", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything + location permission. Payment steps may refuse a clone." },
  { id: "bundled-travel", name: "Travel app", match: "contains", package: "travel", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Some features may fail." },
  { id: "bundled-hotel", name: "Hotel / booking app", match: "contains", package: "hotel", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Payment may fail." },
  { id: "bundled-ticket", name: "Ticket app", match: "contains", package: "ticket", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Tickets/QR may not show." },
  { id: "bundled-weather", name: "Weather app", match: "contains", package: "weather", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Location is granted per clone." },
  { id: "bundled-notes", name: "Notes app", match: "contains", package: "notes", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Notes are stored per clone unless cloud-synced." },
  { id: "bundled-calendar", name: "Calendar app", match: "contains", package: "calendar", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Calendar access and reminders are per clone." },
  { id: "bundled-keyboard", name: "Keyboard app", match: "contains", package: "keyboard", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Enable clone keyboard in Settings." },
  { id: "bundled-launcher", name: "Launcher app", match: "contains", package: "launcher", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Set the clone as home app separately if wanted." },
  { id: "bundled-wallpaper", name: "Wallpaper app", match: "contains", package: "wallpaper", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Live wallpaper must be re-applied from the clone." },
  { id: "bundled-reader", name: "Reader / ebook app", match: "contains", package: "reader", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Purchased books may not open." },
  { id: "bundled-ebook", name: "Ebook app", match: "contains", package: "ebook", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Purchased books may not open." },
  { id: "bundled-dictionary", name: "Dictionary app", match: "contains", package: "dictionary", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Offline data is downloaded per clone." },
  { id: "bundled-translator", name: "Translator app", match: "contains", package: "translator", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Offline language packs are per clone." },
  { id: "bundled-scanner", name: "Scanner app", match: "contains", package: "scanner", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep native libraries and camera permission." },
  { id: "bundled-recorder", name: "Recorder app", match: "contains", package: "recorder", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep libraries + microphone. Recordings per clone." },
  { id: "bundled-sport", name: "Sports app", match: "contains", package: "sport", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced. Live-stream subscriptions may not carry over." },
  { id: "bundled-dating", name: "Dating app", match: "contains", package: "dating", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything. Login may fail." },
  { id: "bundled-government", name: "Government app warning", match: "contains", package: "government", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Keep original for official use." },
  { id: "bundled-identity", name: "Identity app warning", match: "contains", package: "identity", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Never verify identity in a clone." },
  // Conditional: any split at all, and very large apps.
  { id: "bundled-split-any", name: "Split app", match: "condition", package: "", minSplitCount: 1, preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Do not merge splits." },
  { id: "bundled-large", name: "Large app", match: "condition", package: "", minSizeMb: 200, preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Large app. Keep libraries, do not merge, free space needed." }
];

function sanitizeRule(r, source) {
  if (!r || typeof r !== "object" || Array.isArray(r)) return null;
  const match = ["exact", "prefix", "contains", "condition"].includes(r.match) ? r.match : "exact";
  const pkg = typeof r.package === "string" ? r.package.trim().slice(0, 255) : "";
  if (match !== "condition" && !pkg) return null;
  if (match === "exact" && !PKG_RE.test(pkg)) return null;
  const preset = ["safe", "balanced", "privacy", "minimal", "custom"].includes(r.preset) ? r.preset : "balanced";
  const native = ["essential", "full", "disable"].includes(r.nativeHooksMode) ? r.nativeHooksMode : "essential";
  return {
    id: (typeof r.id === "string" && r.id ? r.id : "user-" + Date.now() + "-" + Math.floor(Math.random() * 1e6)).slice(0, 120),
    name: (typeof r.name === "string" && r.name.trim() ? r.name.trim() : pkg || "Rule").slice(0, 120),
    match, package: pkg, preset, nativeHooksMode: native,
    mergeAllowed: r.mergeAllowed === true,
    keepPermissions: r.keepPermissions !== false,
    keepComponents: r.keepComponents !== false,
    warningOnly: r.warningOnly === true,
    slimClone: r.slimClone === true,
    minSplitCount: Number.isFinite(r.minSplitCount) ? Math.max(0, Math.floor(r.minSplitCount)) : undefined,
    minSizeMb: Number.isFinite(r.minSizeMb) ? Math.max(0, Math.floor(r.minSizeMb)) : undefined,
    // Keep toggles win over learned lists everywhere (form, import,
    // apply, bulk): keep=true means the learned list is cleared.
    removedPermissions: r.keepPermissions !== false ? []
      : (Array.isArray(r.removedPermissions)
        ? r.removedPermissions.filter(x => typeof x === "string").slice(0, 200) : []),
    disabledComponents: r.keepComponents !== false ? []
      : (Array.isArray(r.disabledComponents)
        ? r.disabledComponents.filter(x => typeof x === "string").slice(0, 500) : []),
    iconNote: typeof r.iconNote === "string" ? r.iconNote.slice(0, 300) : "",
    note: typeof r.note === "string" ? r.note.slice(0, 500) : "",
    source: source || (r.source === "bundled" ? "bundled" : "user")
  };
}
function loadUserRules() {
  const raw = safeGet(RULES_KEY);
  if (raw === userRulesCacheKey) return userRulesCache.slice();
  try {
    const parsed = JSON.parse(raw);
    userRulesCache = Array.isArray(parsed)
      ? parsed.map(r => sanitizeRule(r, "user")).filter(Boolean)
          .slice(0, 1000)
      : [];
  } catch (e) { userRulesCache = []; }
  userRulesCacheKey = raw;
  return userRulesCache.slice();
}
function saveUserRules(rules) {
  const stored = JSON.stringify(rules.slice(0, 1000));
  const ok = safeSet(RULES_KEY, stored);
  if (ok) {
    userRulesCacheKey = null;
    mirrorStateSoon("rules", stored);
  }
  return ok;
}
function allRules() {
  if (!bundledRulesCache) {
    bundledRulesCache = BUNDLED_RULES
      .map(r => sanitizeRule(r, "bundled")).filter(Boolean);
  }
  return bundledRulesCache.concat(loadUserRules());
}
function sameStringList(a, b) {
  const left = Array.from(new Set(a || [])).sort();
  const right = Array.from(new Set(b || [])).sort();
  return left.length === right.length
    && left.every((v, i) => v === right[i]);
}
// Keyword rules match a package segment, not any substring: the
// pattern must equal a dot segment, start it (bank -> banking,
// bankapp) or, for patterns of 4+ letters, end it (mail -> gmail,
// bank -> mybank). "embankment" or "scamper" no longer match.
// Patterns containing a dot keep plain substring behaviour.
function keywordMatches(pkg, pat) {
  if (!pat) return false;
  if (pat.includes(".")) return pkg.includes(pat);
  return pkg.split(".").some(seg => seg === pat
    || seg.startsWith(pat)
    || (pat.length >= 4 && seg.endsWith(pat)));
}
// Exact package beats prefix beats keyword/condition; within a tier a
// user rule beats a bundled one, and a longer pattern beats a shorter.
function matchRule(packageName, meta) {
  if (!packageName) return null;
  const pkg = String(packageName).toLowerCase();
  let best = null, bestScore = -1;
  allRules().forEach(rule => {
    const pat = (rule.package || "").toLowerCase();
    let score = -1;
    if (rule.match === "exact" && pkg === pat) score = 1000;
    else if (rule.match === "prefix" && pat && pkg.startsWith(pat)) score = 500 + pat.length;
    else if (rule.match === "contains" && keywordMatches(pkg, pat)) score = 100 + pat.length;
    else if (rule.match === "condition" && meta) {
      const splitOk = !rule.minSplitCount
        || (meta.splitCount || 0) >= rule.minSplitCount;
      const sizeOk = !rule.minSizeMb
        || (meta.sizeBytes || 0) >= rule.minSizeMb * 1048576;
      // A condition with no threshold at all never matches; more
      // specific conditions (more splits / large) score higher.
      // Split-heavy (most specific about install shape) outranks
      // large-app, which outranks any-split; iteration 1 scored
      // large (15) above split-heavy (13), hiding the split note.
      if ((rule.minSplitCount || rule.minSizeMb) && splitOk && sizeOk)
        score = 10 + (rule.minSplitCount || 0) * 2
          + (rule.minSizeMb ? 3 : 0);
    }
    if (score >= 0 && rule.source === "user") score += 20;
    if (score > bestScore) { bestScore = score; best = rule; }
  });
  return best;
}
// 0.27.20: clone-risk warning triangle in the Apps list. Apps
// stay visible and tappable; risky ones (banking/finance/payment
// categories from the bundled warning rules, payment keywords, or
// Play Integrity / licensing meta-data signals from the bridge)
// get a small triangle + "May refuse clones". Honest heuristic
// only: a false positive never blocks cloning. Results cached
// per package+version so the list stays fast; no dex scanning.
// CLONE_RISK_BEGIN
const CLONE_RISK_KEYWORDS = ["payment", "pay", "ewallet",
  "mbanking", "banking", "fintech"];
const cloneRiskCache = new Map();
function cloneRisk(app, rules) {
  const pkg = String((app && app.packageName) || "").toLowerCase();
  if (!pkg) return { risky: false, reason: "" };
  const cacheKey = pkg + "|" + ((app && app.versionCode) || "");
  if (!rules && cloneRiskCache.has(cacheKey)) {
    return cloneRiskCache.get(cacheKey);
  }
  let risky = false;
  const signals = (app && app.riskSignals) || [];
  if (signals.includes("integrity")
      || signals.includes("licensing")) {
    risky = true;
  }
  if (!risky) {
    risky = CLONE_RISK_KEYWORDS.some(k => keywordMatches(pkg, k));
  }
  if (!risky) {
    risky = (rules || BUNDLED_RULES).some(rule => {
      if (!rule.warningOnly) return false;
      const pat = (rule.package || "").toLowerCase();
      if (!pat) return false;
      if (rule.match === "exact") return pkg === pat;
      if (rule.match === "prefix") return pkg.startsWith(pat);
      if (rule.match === "contains") {
        return keywordMatches(pkg, pat);
      }
      return false;
    });
  }
  const result = { risky,
    reason: risky ? "May refuse clones" : "" };
  if (!rules) cloneRiskCache.set(cacheKey, result);
  return result;
}
const CLONE_RISK_TRIANGLE = '<svg viewBox="0 0 24 24" fill="none" '
  + 'stroke="currentColor" stroke-width="2.2" '
  + 'stroke-linecap="round" stroke-linejoin="round" '
  + 'aria-hidden="true"><path d="M12 3.5 22 20.5H2z"/>'
  + '<path d="M12 10v4.5"/><circle cx="12" cy="17.4" r="0.4" '
  + 'fill="currentColor"/></svg>';
// CLONE_RISK_END
function clearAppliedRule() {
  appliedRule = null;
  const banner = $("rule-banner");
  if (banner) { banner.hidden = true; banner.textContent = ""; }
}
// Apply a matched rule to the Create UI. Nothing is locked: the banner
// says manual changes override, and the change listener marks Custom.
function applyRuleForSource(r) {
  sourceMeta = r;
  const rule = matchRule(r.packageName, r);
  appliedRule = rule;
  const banner = $("rule-banner");
  if (!rule) { clearAppliedRule(); sourceMeta = r; return null; }
  applyPreset(rule.preset, true);
  setNativeHooks(rule.nativeHooksMode);
  $("opt-merge-splits").checked = rule.mergeAllowed === true;
  removedUiOptions.slimClone = rule.slimClone === true;
  if (rule.keepPermissions) {
    selectedPermissions.clear();
  }
  if (rule.keepComponents) {
    selectedComponents.clear();
    bootReceiversOff = false;
  }
  // Learned rules store the exact removed lists and re-apply them.
  (rule.removedPermissions || []).forEach(perm => selectedPermissions.add(perm));
  (rule.disabledComponents || []).forEach(key => selectedComponents.add(key));
  syncBootReceiversFlag();
  banner.hidden = false;
  banner.innerHTML = "";
  const head = document.createElement("strong");
  // warningOnly rules (banking/identity/...) lead with the warning;
  // safe settings are still applied, and the banner says so.
  head.textContent = (rule.warningOnly
    ? "Warning: " + rule.name
    : "Rule: " + rule.name);
  const body = document.createElement("span");
  body.textContent = (rule.note || "")
    + (rule.iconNote ? " Icon: " + rule.iconNote : "")
    + " (" + rule.preset + ", libraries " + rule.nativeHooksMode
    + (rule.mergeAllowed ? ", merge on" : ", merge off")
    + (rule.slimClone ? ", slim" : "") + ").";
  banner.append(head, body);
  return rule;
}
function ruleFromOptions(packageName, options, note, name) {
  const o = options || {};
  return sanitizeRule({
    id: "user-" + packageName,
    name: name || packageName,
    match: "exact", package: packageName,
    preset: o.preset || "custom",
    nativeHooksMode: o.nativeHooksMode || "essential",
    mergeAllowed: o.mergeSplits === true,
    slimClone: o.slimClone === true,
    keepPermissions: !(o.removePermissions && o.removePermissions.length),
    keepComponents: !(o.disableComponents && o.disableComponents.length)
      && !o.disableBootReceivers,
    removedPermissions: Array.isArray(o.removePermissions) ? o.removePermissions : [],
    disabledComponents: Array.isArray(o.disableComponents) ? o.disableComponents : [],
    note: note || "Saved from a clone that worked with these options."
  }, "user");
}
function saveLearnedRule(packageName, options, note, name) {
  const rule = ruleFromOptions(packageName, options, note, name);
  if (!rule) return null;
  const rules = loadUserRules().filter(x =>
    !(x.match === "exact" && x.package.toLowerCase() === packageName.toLowerCase())
    && x.id !== rule.id);
  rules.push(rule);
  if (!saveUserRules(rules)) return null;
  return rule;
}
// 0.27.16 (user choice): no post-clone dialog. A successful clone
// auto-saves its options as the exact-match rule for the original
// package, replacing any previous one. Silent: no dialog, no toast,
// and a storage failure never breaks the clone flow.
function autoSaveLearnedRule(packageName, options) {
  if (!packageName || !options) return;
  try { saveLearnedRule(packageName, options); } catch (e) { /* silent */ }
}
// Config lives as long as a clone of the original does: deleting the
// last clone record of an original package deletes its learned
// exact-match rule too. Bundled rules and prefix/keyword user rules
// are never touched.
function deleteLearnedRuleIfOrphaned(originalPackage, remainingRecords) {
  if (!originalPackage || typeof originalPackage !== "string") return;
  const wanted = originalPackage.toLowerCase();
  const stillUsed = (remainingRecords || []).some(x => x
    && typeof x.originalPackage === "string"
    && x.originalPackage.toLowerCase() === wanted);
  if (stillUsed) return;
  const rules = loadUserRules();
  const kept = rules.filter(x => !(x.match === "exact"
    && x.package.toLowerCase() === wanted));
  if (kept.length !== rules.length) saveUserRules(kept);
}
// 0.27.20: stamp recovery also restores the learned rule. When
// detection/orphan rebuild recovers clones carrying stamp options
// and no learned exact rule exists for the original package yet,
// seed one from the stamp (same shape as auto-save) so a future
// new clone of that original gets the recovered config after
// reinstall. An existing learned rule is never overwritten;
// bundled rules are untouched. Several recovered clones of one
// original: the most recently installed/updated wins, ties break
// deterministically by package then number. Deleting the last
// clone still cleans the rule (deleteLearnedRuleIfOrphaned).
// STAMP_RULE_SEED_BEGIN
function recoveredRecordTime(rec) {
  const times = [Number(rec && rec.lastUpdateTime) || 0,
    Date.parse(rec && rec.updated) || 0,
    Date.parse(rec && rec.created) || 0];
  return Math.max(...times);
}
function planSeededLearnedRules(records, existingRules) {
  const existing = new Set((existingRules || [])
    .filter(x => x && x.match === "exact"
      && typeof x.package === "string")
    .map(x => x.package.toLowerCase()));
  const byOriginal = new Map();
  (Array.isArray(records) ? records : []).forEach(rec => {
    if (!rec || typeof rec.originalPackage !== "string"
        || !PKG_RE.test(rec.originalPackage)) return;
    const options = noteOptions(rec);
    if (!options || typeof options !== "object"
        || !Object.keys(options).length) return;
    const key = rec.originalPackage.toLowerCase();
    if (existing.has(key)) return;
    if (!byOriginal.has(key)) byOriginal.set(key, []);
    byOriginal.get(key).push(rec);
  });
  const plan = [];
  [...byOriginal.keys()].sort().forEach(key => {
    const candidates = byOriginal.get(key).slice().sort((a, b) =>
      recoveredRecordTime(b) - recoveredRecordTime(a)
      || String(a.pkg).localeCompare(String(b.pkg))
      || (a.number || 0) - (b.number || 0));
    const winner = candidates[0];
    plan.push({ packageName: winner.originalPackage,
      options: noteOptions(winner), name: winner.name });
  });
  return plan;
}
function seedLearnedRulesFromRecovered(records) {
  try {
    const plan = planSeededLearnedRules(records, loadUserRules());
    let seeded = 0;
    plan.forEach(p => {
      if (saveLearnedRule(p.packageName, p.options,
          "Restored from a recovered clone note.", p.name)) {
        seeded++;
      }
    });
    return seeded;
  } catch (e) { return 0; }
}
// STAMP_RULE_SEED_END
// Known failure patterns -> a safer rule the user can save (and apply now).
function suggestRuleFromError(errorText, options) {
  const text = String(errorText || "").toLowerCase();
  const o = Object.assign({}, options || {});
  const base = { preset: "safe", nativeHooksMode: "full", mergeSplits: false };
  if (/merge|merged|split/.test(text) && /fail|error|invalid|missing|duplicate|conflict/.test(text)) {
    return { kind: "merge", options: Object.assign(o, base),
      body: "Problem: merged splits. Use Safe, keep libraries, do not merge." };
  }
  if (/native|\.so\b|library|libraries|unsatisfiedlink|abi/.test(text)) {
    return { kind: "native", options: Object.assign(o, base),
      body: "Problem: native library. Use Safe, keep all libraries." };
  }
  if (/permission|component|activity|receiver|provider|service/.test(text)) {
    return { kind: "keep", options: Object.assign(o, base,
        { removePermissions: [], disableComponents: [], disableBootReceivers: false }),
      body: "Problem: removed permission/component. Use Safe, keep everything." };
  }
  if (/out of memory|not enough memory|too large to|malformed or too large/.test(text)) {
    return { kind: "slim", options: Object.assign(o, base, { slimClone: true }),
      body: "App too large. Use Safe + Slim, do not merge." };
  }
  if (/insufficient[ _]storage|no space|storage full|enospc/.test(text)) {
    return { kind: "slim", options: Object.assign(o, base, { slimClone: true }),
      body: "Not enough storage. Use Safe + Slim, free space, retry." };
  }
  if (/conflicting[ _]provider|provider.*conflict|duplicate.*authority/.test(text)) {
    return { kind: "keep", options: Object.assign(o, base,
        { removePermissions: [], disableComponents: [], disableBootReceivers: false }),
      body: "Provider clash. Use Safe. May still fail." };
  }
  if (/icon|vector|adaptive/.test(text) && /fail|error|skipped|not.*found|unsupported/.test(text)) {
    return { kind: "icon", options: Object.assign(o, base,
        { removePermissions: [], disableComponents: [], disableBootReceivers: false,
          replacementIconDataUri: "", usePickedIcon: false }),
      body: "Icon failed. Use Safe; picked image cleared. Try tint/grayscale." };
  }
  if (/signature|integrity|certificate/.test(text)) {
    return { kind: "keep", options: Object.assign(o, base,
        { removePermissions: [], disableComponents: [], disableBootReceivers: false }),
      body: "Signature check likely. Safe is best try; may still refuse." };
  }
  return null;
}
function applySuggestedToUi(suggestion) {
  const o = suggestion.options;
  applyPreset(o.preset || "safe", true);
  setNativeHooks(o.nativeHooksMode || "full");
  $("opt-merge-splits").checked = o.mergeSplits === true;
  if (suggestion.kind === "slim") removedUiOptions.slimClone = true;
  if (suggestion.kind === "icon") {
    // Actually clear the picked replacement image, or "apply now"
    // retries the exact icon choice that just failed.
    usePickedIcon = false;
    pickedIconImg = null;
    pickedIconDataUri = null;
    $("reset-icon").hidden = true;
    $("icon-note").textContent = defaultIconNote();
    drawIconPreview();
  }
  if (suggestion.kind === "keep" || suggestion.kind === "icon") {
    selectedPermissions.clear();
    selectedComponents.clear();
    bootReceiversOff = false;
  }
  updateOptionsSummary();
}
async function offerFailureRule(packageName, errorText, options) {
  const suggestion = suggestRuleFromError(errorText, options);
  if (!suggestion || !packageName) return;
  const choice = await choiceDialog("Save a safer rule?",
    suggestion.body + "\nSave as rule for " + packageName + "?",
    [{ label: "Not now", value: "no" },
     { label: "Save rule only", value: "save" },
     { label: "Save rule & apply now", value: "apply", primary: true }]);
  if (choice !== "save" && choice !== "apply") return;
  const saved = saveLearnedRule(packageName, suggestion.options,
    "Safer rule: " + suggestion.body);
  if (choice === "apply") applySuggestedToUi(suggestion);
  toast(saved ? "Rule saved for " + packageName + "."
    + (choice === "apply" ? " Settings applied. Try again." : "")
    : "Rule not saved. Storage full.");
}
// Plain-English errors for toast/status; the original detail stays in
// the console (and in the clone Log when the engine recorded one).
function friendlyError(raw) {
  const original = String((raw && raw.message) || raw || "Something went wrong.");
  try { console.error("[EchoApp]", original); } catch (e) { /* no console */ }
  const t = original.toLowerCase();
  if (/cancelled|canceled|selection cancelled/.test(t))
    return "Cancelled.";
  if (/bridge unavailable|not running in the android app|localclone/.test(t))
    return "Open EchoApp on your phone.";
  if (/certificate.*(expired|not yet valid)|expired.*certificate|cert.*expired/.test(t))
    return "Signing key expired. A new key is made on next clone.";
  if (/signature mismatch|signatures do not match|install_failed_update_incompatible|incompatible.*signature/.test(t))
    return "Different signing key. Recreate the clone to move it to the shared key.";
  if (/resources\.arsc|arsc|string pool/.test(t))
    return "Cannot read app resources. Try Safe, no icon edits.";
  if (/merge|merged/.test(t) && /split/.test(t))
    return "Merge failed. Turn off Merge splits.";
  if (/no space|storage full|disk full|not enough space|enospc/.test(t))
    return "Not enough storage. Free space, retry.";
  if (/invalid package|package name is not valid|not a valid package/.test(t))
    return "Invalid package name. Example: com.example.app.echo1";
  if (/out of memory|not enough memory|malformed or too large/.test(t))
    return "App too large. Try Safe + Slim, no merge.";
  if (/not a zip|invalid apk|no androidmanifest|androidmanifest\.xml not found|zip.*(corrupt|invalid)|malformed/.test(t))
    return "Not a valid APK file. Pick the original.";
  if (/unknown sources|request_install|install unknown|not allowed to install/.test(t))
    return "Allow “Install unknown apps” for EchoApp, then retry.";
  if (/downgrade|version.*older|install_failed_version_downgrade/.test(t))
    return "Installed clone is newer. Uninstall it, or clone the newer app.";
  if (/wrong password|bad password|keystore.*password|unrecoverablekey|failed to decrypt/.test(t))
    return "Wrong key password. Try again.";
  if (/no such file|file not found|enoent|does not exist/.test(t))
    return "File missing. Pick it again.";
  if (/insufficient_storage|insufficient storage/.test(t))
    return "Not enough storage. Free space, retry.";
  if (/conflicting_provider|conflicting provider/.test(t))
    return "Provider authority clash. Try Safe.";
  if (/no_matching_abis|no matching abis/.test(t))
    return "No native libraries for this CPU. Use “All CPU types”.";
  if (/missing_split|missing split/.test(t))
    return "A split part is missing. Turn off Merge splits.";
  if (/older_sdk|newer_sdk|requires a newer|sdk version/.test(t))
    return "SDK settings do not fit this device.";
  if (/invalid_apk|parse_failed|not a valid apk/.test(t))
    return "Clone file unreadable. Clone again; try Safe.";
  if (/duplicate_package/.test(t))
    return "Package exists. Pick next number or uninstall old copy.";
  if (/installer|install_failed|packageinstaller|session/.test(t))
    return "Install failed. Check space, tap Install in Cloned.";
  if (/another operation|already in progress|another process/.test(t))
    return "Please wait.";
  if (/duplicate.*(androidmanifest|resources\.arsc|essential)|duplicate.*entry/.test(t))
    return "Duplicate files in APK. Pick a clean original.";
  if (/container|\.apks|\.xapk|\.apkm/.test(t))
    return "Container unreadable. Pick original or base + splits.";
  if (/not enough free storage|free space/.test(t))
    return "Not enough storage. Free space in Settings.";
  if (/timed out|stopped waiting/.test(t)) return original.slice(0, 500);
  return original.slice(0, 500);
}
// Saved/rule clone options validation (version code, SDK, scheme,
// host, hex). These fields have no Create UI anymore; validation
// still guards values carried in from saved clones and backups.
// Returns {message, fieldId}; message "" when valid.
function validateAdvancedOptions() {
  const bad = message => ({ message, fieldId: "" });
  const vc = removedUiOptions.versionCode;
  if (vc > 2100000000)
    return bad("Version code: 1\u20132100000000, or blank.");
  const minSdk = removedUiOptions.minSdkOverride;
  const targetSdk = removedUiOptions.targetSdkOverride;
  const sdkOk = v => v <= 0 || v <= 100;
  if (!sdkOk(minSdk)) return bad("Min SDK: 1\u2013100, or blank.");
  if (!sdkOk(targetSdk)) return bad("Target SDK: 1\u2013100, or blank.");
  if (minSdk > 0 && targetSdk > 0 && minSdk > targetSdk)
    return bad("Minimum SDK cannot be higher than target SDK.");
  const scheme = intentFilterState.intentScheme.trim();
  if (scheme && (scheme.length > 64
      || !/^[a-zA-Z][a-zA-Z0-9+.-]*$/.test(scheme)))
    return bad("Invalid scheme: letters, digits, +, -, . only (max 64), or blank.");
  const host = intentFilterState.intentHost.trim();
  if (host) {
    const bare = host.startsWith("*.") ? host.slice(2) : host;
    const hostOk = host.length <= 253 && bare.length > 0
      && bare.split(".").every(label =>
        /^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$/.test(label));
    if (!hostOk)
      return bad("Invalid hostname: example.com or *.example.com, or blank.");
  }
  for (const hex of removedUiOptions.hexReplacements) {
    const entry = (hex.entry || "").trim();
    const find = (hex.find || "").replace(/\s+/g, "");
    const replace = (hex.replace || "").replace(/\s+/g, "");
    if (!entry && !find && !replace) continue;
    if (!entry || !find || !replace)
      return bad("Fill entry, find, and replace \u2014 or leave all blank.");
    if (entry.startsWith("/") || entry.includes("\\")
        || entry.split("/").includes(".."))
      return bad("Entry must be an APK path, like classes.dex.");
    const hexOk = v => /^[0-9a-fA-F]+$/.test(v) && v.length % 2 === 0;
    if (!hexOk(find)) return bad("Find must be even-length hex.");
    if (!hexOk(replace)) return bad("Replace must be even-length hex.");
    if (entry.length > 512)
      return bad("Entry path too long (max 512).");
    if (find.length > 8192 || replace.length > 8192)
      return bad("Hex too long (max 4096 bytes).");
    if (find.length !== replace.length)
      return bad("Find/replace must be same length ("
        + find.length + " vs " + replace.length + " characters).");
  }
  return bad("");
}
function collectHexReplacements() {
  return removedUiOptions.hexReplacements
    .map(h => ({ entry: (h.entry || "").trim(),
      find: (h.find || "").replace(/\s+/g, "").toLowerCase(),
      replace: (h.replace || "").replace(/\s+/g, "").toLowerCase() }))
    .filter(h => h.entry && h.find && h.replace);
}
// Vector-only icon note: metadata counts PNG (iconEntryCount), WebP
// and vector entries separately. Replace repoints the vector resource
// at a generated PNG and badge draws a vector group (stage 23); the
// caveat is a resource id shared with non-icon places.
function updateVectorWarning() {
  const el = $("icon-vector-warning");
  if (!el) return;
  const m = sourceMeta;
  const vectorOnly = !!(m && m.vectorIconCount > 0
    && !m.iconEntryCount && !m.webpIconCount);
  const wantsRaster = usePickedIcon || $("icon-badge").checked;
  if (vectorOnly && wantsRaster) {
    el.hidden = false;
    el.textContent = "Vector icon. Replace/badge may affect other places.";
  } else if (m && m.vectorIconCount > 0 && !m.iconEntryCount && !m.webpIconCount) {
    el.hidden = false;
    el.textContent = "Vector icon. Tint, grayscale, rotate, flip, replace, badge work.";
  } else {
    el.hidden = true;
    el.textContent = "";
  }
}
$("log-save-rule").addEventListener("click", async () => {
  const c = currentLogClone;
  if (!c || !c.originalPackage || !noteOptions(c)) return;
  const existing = loadUserRules().find(x => x.match === "exact"
    && x.package.toLowerCase() === c.originalPackage.toLowerCase());
  if (existing) {
    const choice = await choiceDialog("Replace your rule?",
      "Rule exists for " + c.originalPackage + ". Replace with these options?",
      [{ label: "Keep existing rule", value: null },
       { label: "Replace rule", value: "yes", primary: true }]);
    if (choice !== "yes") return;
  }
  const saved = saveLearnedRule(c.originalPackage, noteOptions(c));
  toast(saved ? "Rule saved for " + c.originalPackage + "."
    : "Rule not saved. Storage full.");
  if (saved) closeLogModal();
});

// --- Stage 14: bulk cloning, intent filters, drawables, records ---

function updateBulkBar() { /* bulk selector UI removed 0.25.1 */ }
// Options for one bulk clone from the shared preset. Permissions and
// boot receivers come from the prepared source metadata (sel).
function bulkOptions(preset, num, sel) {
  const options = {
    versionName: "", versionCode: -1, orientation: -2,
    removePermissions: [], debuggable: null, hideFromLauncher: false,
    allowBackup: null, largeHeap: null, usesCleartextTraffic: null,
    resizeableActivity: null, hardwareAccelerated: null, supportsRtl: null,
    extractNativeLibs: null, excludeFromRecents: null,
    disableComponents: [], disableBootReceivers: false,
    nativeHooksMode: preset === "safe" ? "full" : "essential",
    replacementIconDataUri: "", usePickedIcon: false,
    iconTintRgb: -1, iconGrayscale: false, iconRotateDegrees: 0,
    iconFlipHorizontal: false, iconBadgeNumber: num,
    preset, colorEdits: {}, stringEdits: {},
    removeIntentFilters: [], removeDeepLinkFilters: false,
    intentScheme: "", intentHost: "", drawableReplacements: {},
    mergeSplits: false, splashColorRgb: -1, splashImageDataUri: "",
    forceLocale: "",
    ruleId: "", ruleName: "", slimClone: false,
    minSdkOverride: -1, targetSdkOverride: -1, themeStyle: "",
    shortcutAlias: false, hexReplacements: []
  };
  // A compatibility rule for this app wins over the shared bulk preset.
  const bulkRule = matchRule(sel.packageName || "", sel);
  if (bulkRule) {
    options.ruleId = bulkRule.id;
    options.ruleName = bulkRule.name;
    options.preset = bulkRule.preset;
    options.nativeHooksMode = bulkRule.nativeHooksMode;
    options.mergeSplits = bulkRule.mergeAllowed === true;
    options.slimClone = bulkRule.slimClone === true;
    if (bulkRule.keepPermissions) options.removePermissions = [];
    if (bulkRule.keepComponents) {
      options.disableComponents = [];
      options.disableBootReceivers = false;
    }
    preset = bulkRule.preset;
  }
  // Learned exact lists win over preset and keep flags: they are what
  // previously worked (or was saved) for this exact app.
  if (bulkRule && (bulkRule.removedPermissions || []).length) {
    options.removePermissions = bulkRule.removedPermissions.slice();
  }
  if (bulkRule && (bulkRule.disabledComponents || []).length) {
    options.disableComponents = bulkRule.disabledComponents.slice();
    const bootKeys = (sel.components || [])
      .filter(c => c.boot)
      .map(c => c.key || ((c.type || "") + ":" + (c.name || "")));
    options.disableBootReceivers = bootKeys.length > 0
      && bootKeys.every(k => options.disableComponents.includes(k));
  }
  if ((preset === "minimal" || preset === "privacy")
      && !(bulkRule && bulkRule.keepComponents)
      && !(bulkRule && (bulkRule.disabledComponents || []).length)) {
    options.disableBootReceivers = true;
  }
  if (preset === "privacy" && !(bulkRule && bulkRule.keepPermissions)
      && !(bulkRule && (bulkRule.removedPermissions || []).length)) {
    options.removePermissions = (sel.permissions || []).filter(
      isSensitivePermission);
    options.allowBackup = false;
    options.usesCleartextTraffic = false;
    options.debuggable = false;
  }
  return options;
}

// Intent-filter list (stage 14): checkbox = remove from clone.
function renderIntentFilters(filters) { /* UI removed; defaults kept in state */ }

// Drawable images UI removed; source values kept only so saved
// drawable replacements from older clones still apply via the engine.
function renderDrawables(drawables, meta) {
  sourceDrawables = drawables || [];
  drawableReplacementMap = {};
}

// Clone records/bundle engine helpers remain for Full backup restore.

// Force language / splash UI removed; saved options still apply via engine.
function renderLocales(locales, meta) {}
async function cloneDataDialog(c) {
  try {
    const result = await withLoading("Checking clone data…", c.name + " #" + c.number, async () => {
      const info = await bridgeCall("cloneDataInfo", c.pkg);
      if (!info.ok) { toast(friendlyError(info.error)); return; }
      if (!info.canBackup) {
        await choiceDialog("Clone data", info.message,
          [{ label: "OK", value: "ok", primary: true }]);
        return;
      }
      const scopeNote = "\nPrivate data only."
        + (info.running ? "\nWarning: clone is running. Force-stop it first." : "");
      const choice = await choiceDialog("Clone data", info.message + scopeNote, [
        { label: "Cancel", value: null },
        { label: "Import .tar…", value: "import" },
        { label: "Export .tar…", value: "export", primary: true }
      ]);
      if (choice === "export") {
        setLoading("Exporting clone data…", "Exporting data for " + c.name + " #" + c.number + ".");
        const r = await bridgeCall("exportCloneData", c.pkg);
        toast(r.ok ? r.message : friendlyError(r.error));
      } else if (choice === "import") {
        const sure = await choiceDialog("Import clone data?",
          "Import data into " + c.name + " #" + c.number + "? Current data will be replaced. Force-stop clone first.",
          [{ label: "Cancel", value: null },
           { label: "Import", value: "yes", danger: true }]);
        if (sure !== "yes") return;
        setLoading("Importing clone data…", "Replacing data for " + c.name + " #" + c.number + ".");
        const r = await bridgeCall("importCloneData", c.pkg);
        toast(r.ok ? r.message : friendlyError(r.error));
      }
    });
    if (result && result.skipped) toast("Please wait.");
  } catch (e) { toast(friendlyError(e)); }
}

// Shared records import (JSON file or bundle), apkPaths optional.
// Strict validation: a hand-edited or foreign file must not be able to plant
// malformed records that later break rendering or updates.
const OPTION_STRING_KEYS = ["versionName", "nativeHooksMode", "preset", "intentScheme", "intentHost", "forceLocale", "ruleId", "ruleName", "themeStyle"];
const OPTION_NUMBER_KEYS = ["versionCode", "orientation", "iconTintRgb", "iconRotateDegrees", "iconBadgeNumber", "splashColorRgb", "minSdkOverride", "targetSdkOverride"];
const OPTION_BOOL_KEYS = ["hideFromLauncher", "disableBootReceivers", "usePickedIcon",
  "iconGrayscale", "iconFlipHorizontal", "removeDeepLinkFilters", "mergeSplits",
  "slimClone", "shortcutAlias"];
const OPTION_TRISTATE_KEYS = ["debuggable", "allowBackup", "largeHeap", "usesCleartextTraffic",
  "resizeableActivity", "hardwareAccelerated", "supportsRtl", "extractNativeLibs", "excludeFromRecents"];
const OPTION_STRING_ARRAY_KEYS = ["removePermissions", "disableComponents", "removeIntentFilters", "strippedImages"];
function sanitizeImportedOptions(o) {
  if (!o || typeof o !== "object" || Array.isArray(o)) return null;
  const clean = {};
  OPTION_STRING_KEYS.forEach(k => { if (typeof o[k] === "string") clean[k] = o[k].slice(0, 500); });
  OPTION_NUMBER_KEYS.forEach(k => { if (Number.isFinite(o[k])) clean[k] = o[k]; });
  OPTION_BOOL_KEYS.forEach(k => { if (typeof o[k] === "boolean") clean[k] = o[k]; });
  OPTION_TRISTATE_KEYS.forEach(k => { if (o[k] === null || typeof o[k] === "boolean") clean[k] = o[k]; });
  OPTION_STRING_ARRAY_KEYS.forEach(k => {
    if (Array.isArray(o[k])) clean[k] = o[k].filter(x => typeof x === "string").slice(0, 500).map(x => x.slice(0, 500));
  });
  ["colorEdits", "stringEdits"].forEach(k => {
    if (o[k] && typeof o[k] === "object" && !Array.isArray(o[k])) {
      clean[k] = {};
      Object.keys(o[k]).slice(0, 500).forEach(name => {
        if (typeof o[k][name] === "string") clean[k][name.slice(0, 200)] = o[k][name].slice(0, 2000);
      });
    }
  });
  clean.hexReplacements = [];
  if (Array.isArray(o.hexReplacements)) {
    o.hexReplacements.slice(0, 20).forEach(h => {
      if (h && typeof h.entry === "string" && typeof h.find === "string"
          && typeof h.replace === "string"
          && h.entry.length <= 500 && !h.entry.startsWith("/")
          && !h.entry.split("/").includes("..")
          && /^[0-9a-fA-F]+$/.test(h.find) && /^[0-9a-fA-F]+$/.test(h.replace)
          && h.find.length % 2 === 0 && h.find.length === h.replace.length
          && h.find.length <= 8192) {
        clean.hexReplacements.push({ entry: h.entry,
          find: h.find.toLowerCase(), replace: h.replace.toLowerCase() });
      }
    });
  }
  const imageOk = v => typeof v === "string" && v.startsWith("data:image/")
    && v.length <= MAX_STORED_IMAGE_CHARS;
  const iconOk = v => typeof v === "string" && v.startsWith("data:image/")
    && v.length <= MAX_ICON_IMAGE_CHARS;
  clean.replacementIconDataUri = iconOk(o.replacementIconDataUri) ? o.replacementIconDataUri : "";
  if (!clean.replacementIconDataUri) clean.usePickedIcon = false;
  clean.splashImageDataUri = imageOk(o.splashImageDataUri) ? o.splashImageDataUri : "";
  clean.drawableReplacements = {};
  if (o.drawableReplacements && typeof o.drawableReplacements === "object"
      && !Array.isArray(o.drawableReplacements)) {
    Object.keys(o.drawableReplacements).slice(0, 100).forEach(name => {
      if (imageOk(o.drawableReplacements[name]))
        clean.drawableReplacements[name.slice(0, 300)] = o.drawableReplacements[name];
    });
  }
  return clean;
}
function importRecordsPayload(content, apkPaths) {
  let parsed;
  try { parsed = JSON.parse(content); }
  catch (e) { toast("Invalid JSON file."); return null; }
  let incoming;
  if (Array.isArray(parsed)) {
    incoming = parsed;
  } else if (parsed && typeof parsed === "object"
      && (parsed.kind === "clone-records" || parsed.kind === "clone-bundle")
      && Array.isArray(parsed.records)) {
    if (parsed.version != null
        && (!Number.isInteger(parsed.version) || parsed.version < 1
          || parsed.version > 1)) {
      toast("Unsupported backup version.");
      return null;
    }
    incoming = parsed.records;
  } else {
    toast("Not an EchoApp backup.");
    return null;
  }
  if (incoming.length > 500) {
    toast("Too many records (" + incoming.length + "). Import stopped.");
    return null;
  }
  const mode = "skip"; // Full backup restore keeps existing clones.
  const list = load();
  const seenInFile = new Set();
  let added = 0, skipped = 0, overwritten = 0, invalid = 0, withApk = 0;
  const keptBundlePkgs = []; // bundle APKs whose record was kept
  incoming.forEach(rec => {
    const valid = rec && typeof rec === "object" && !Array.isArray(rec)
      && typeof rec.pkg === "string" && PKG_RE.test(rec.pkg)
      && typeof rec.name === "string" && rec.name.trim() && rec.name.length <= 200
      && (!rec.originalPackage || (typeof rec.originalPackage === "string" && PKG_RE.test(rec.originalPackage)))
      && (rec.number == null || (Number.isInteger(rec.number) && rec.number >= 1 && rec.number <= MAX_CLONE_NUMBER))
      && (rec.sourceVersionCode == null || (Number.isInteger(rec.sourceVersionCode) && rec.sourceVersionCode >= 0 && rec.sourceVersionCode <= 2100000000))
      && (rec.splitCount == null || (Number.isInteger(rec.splitCount) && rec.splitCount >= 0 && rec.splitCount <= 63))
      && (rec.sizeBytes == null || (Number.isFinite(rec.sizeBytes) && rec.sizeBytes >= 0));
    if (!valid || seenInFile.has(rec.pkg)) { invalid++; return; }
    seenInFile.add(rec.pkg);
    const bundlePaths = apkPaths && Array.isArray(apkPaths[rec.pkg])
      ? apkPaths[rec.pkg].map(x => typeof x === "string" ? x : "") : null;
    const clean = {
      name: rec.name.trim(),
      number: Number.isInteger(rec.number) ? rec.number : 1,
      pkg: rec.pkg,
      label: (typeof rec.label === "string" && rec.label
        && rec.label !== rec.name.trim() + " #" + (rec.number || 1)
        ? rec.label : rec.name.trim()).slice(0, 200),
      splitCount: Number.isInteger(rec.splitCount) ? rec.splitCount : 0,
      sizeBytes: Number.isFinite(rec.sizeBytes) ? rec.sizeBytes : 0,
      status: "imported",
      created: (typeof rec.created === "string" && !Number.isNaN(Date.parse(rec.created)))
        ? rec.created : new Date().toISOString(),
      originalPackage: rec.originalPackage || "",
      sourceVersionCode: Number.isInteger(rec.sourceVersionCode) ? rec.sourceVersionCode : 0,
      sourceVersionName: typeof rec.sourceVersionName === "string" ? rec.sourceVersionName.slice(0, 100) : "",
      splitNames: Array.isArray(rec.splitNames) ? rec.splitNames : undefined,
      signerFingerprint: typeof rec.signerFingerprint === "string"
        ? rec.signerFingerprint.slice(0, 200) : undefined,
      options: sanitizeImportedOptions(rec.options
        || (rec.note && rec.note.options)),
      log: capLog(rec.log)
    };
    if (bundlePaths && bundlePaths.length) {
      clean.path = bundlePaths.find(Boolean);
      clean.paths = bundlePaths;
      clean.splitCount = bundlePaths.length - 1;
      clean.incomplete = bundlePaths.some(x => !x);
    }
    const idx = list.findIndex(c => c.pkg === clean.pkg);
    if (idx >= 0) {
      if (mode === "overwrite") {
        if (!clean.path) {
          clean.path = list[idx].path;
          clean.paths = list[idx].paths;
        }
        list[idx] = clean;
        overwritten++;
        if (clean.path) withApk++;
        if (bundlePaths && bundlePaths.some(Boolean)) keptBundlePkgs.push(clean.pkg);
      } else {
        skipped++;
      }
    } else {
      list.push(clean);
      added++;
      if (clean.path) withApk++;
      if (bundlePaths && bundlePaths.some(Boolean)) keptBundlePkgs.push(clean.pkg);
    }
  });
  const saved = save(list);
  renderClones();
  badgeRecheckQueued = true; // runs after the import overlay closes
  const summary = "Imported " + added + " new, " + skipped + " skipped"
    + (invalid ? ", " + invalid + " invalid" : "") + "."
    + (saved ? saveWarningText()
      : " Warning: not saved (storage full). Lost on restart.");
  return { summary, added, overwritten, skipped, invalid, withApk, saved,
    keptBundlePkgs };
}

// Full backup removed in 0.27.19 (user choice): shared key
// needs no backup, clones recover via detection + stamp,
// clone files live in Documents/EchoApp/Apps.

// --- Loop round 2 iteration 1: storage mirror, preflight, UX ---
function datedName(base, ext) {
  const d = new Date();
  const pad = n => String(n).padStart(2, "0");
  return base + "-" + d.getFullYear() + "-" + pad(d.getMonth() + 1)
    + "-" + pad(d.getDate()) + ext;
}
function mirrorMeta(kind) {
  try {
    const parsed = JSON.parse(safeGet("echoapp-mirror-meta-" + kind));
    if (parsed && Number.isFinite(parsed.generation)) return parsed;
  } catch (e) { /* fresh */ }
  return { generation: 0, updatedAt: 0 };
}
async function flushMirror(kind) {
  const pending = mirrorPending[kind];
  if (!pending) return;
  delete mirrorPending[kind];
  try {
    const r = await bridgeCall("mirrorState", kind, pending);
    if (!r.ok && !mirrorWarned) {
      mirrorWarned = true;
      toast("Backup copy failed.");
    }
  } catch (e) {
    if (!mirrorWarned && window.LocalClone) {
      mirrorWarned = true;
      toast("Backup copy unavailable.");
    }
  }
}
function flushAllMirrors() {
  Object.keys(mirrorPending).forEach(kind => { flushMirror(kind); });
}
function mirrorStateSoon(kind, stored) {
  const meta = mirrorMeta(kind);
  meta.generation = (meta.generation || 0) + 1;
  meta.updatedAt = Date.now();
  safeSet("echoapp-mirror-meta-" + kind, JSON.stringify(meta));
  let payload;
  try {
    payload = kind === "records"
      ? { records: JSON.parse(stored) }
      : { rules: JSON.parse(stored) };
  } catch (e) { return; }
  mirrorPending[kind] = JSON.stringify({
    generation: meta.generation,
    updatedAt: meta.updatedAt,
    kind,
    payload
  });
  clearTimeout(mirrorTimers[kind]);
  mirrorTimers[kind] = setTimeout(() => flushMirror(kind), 400);
}
function showCreateError(message, focusId) {
  const el = $("create-error");
  if (el) el.textContent = message;
  $("create-status").textContent = message;
  toast(message);
  const target = focusId && $(focusId);
  if (target) {
    target.scrollIntoView({ block: "center", behavior: "smooth" });
    if (target.focus) target.focus({ preventScroll: true });
  }
}
function persistLastFailure(pkg, message) {
  try {
    safeSet("echoapp-last-failure", JSON.stringify({
      pkg, message: String(message || "").slice(0, 500),
      at: new Date().toISOString()
    }));
  } catch (e) { /* best effort */ }
  const list = load();
  const rec = list.find(x => x.pkg === pkg);
  if (rec) {
    rec.lastFailure = String(message || "").slice(0, 500);
    rec.log = capLog((rec.log || []).concat(
      ["— Failure " + new Date().toLocaleString() + ": "
       + String(message || "").slice(0, 300)]));
    save(list);
  }
}
function readLastFailure() {
  try {
    const parsed = JSON.parse(safeGet("echoapp-last-failure"));
    if (parsed && typeof parsed.message === "string") return parsed;
  } catch (e) { /* none */ }
  return null;
}
function clearLastFailure(pkg) {
  const current = readLastFailure();
  if (current && (!pkg || current.pkg === pkg)) {
    try { localStorage.removeItem("echoapp-last-failure"); }
    catch (e) { /* best effort */ }
  }
  if (pkg) {
    const list = load();
    const rec = list.find(x => x.pkg === pkg);
    if (rec && rec.lastFailure) {
      delete rec.lastFailure;
      save(list);
    }
  }
}
function showStopButton(show) {
  const btn = $("loading-stop");
  if (btn) {
    btn.hidden = !show;
    btn.disabled = false;
    btn.textContent = "Stop";
  }
}
$("loading-stop").addEventListener("click", stopActiveLoading);
function showResultSummary(title, text) {
  ["result-summary", "result-summary-apps"].forEach(id => {
    const box = $(id);
    if (!box) return;
    box.hidden = false;
    box.innerHTML = "";
    const head = document.createElement("strong");
    head.textContent = title;
    const body = document.createElement("p");
    body.className = "summary-body";
    body.textContent = text;
    const dismiss = document.createElement("button");
    dismiss.className = "secondary";
    dismiss.textContent = "Dismiss summary";
    dismiss.setAttribute("aria-label", "Dismiss " + title);
    dismiss.addEventListener("click", () => {
      ["result-summary", "result-summary-apps"].forEach(other => {
        const el = $(other);
        if (el) el.hidden = true;
      });
    });
    box.append(head, body, dismiss);
  });
}
function updateHomeCounts(updateCount) {
  const clones = load();
  const updates = typeof updateCount === "number" ? updateCount
    : clones.filter(c => cloneUpdateInfo(c).available).length;
  const cc = $("home-count-clones");
  if (cc) cc.textContent = clones.length
    ? clones.length + " clone" + (clones.length === 1 ? "" : "s") : "Your clones";
  const cu = $("home-count-updates");
  if (cu) cu.textContent = updates
    ? updates + " clone update" + (updates === 1 ? "" : "s") + " available"
    : "Preferences";
  const ca = $("home-count-apps");
  if (ca && installedApps) ca.textContent = visibleInstalledApps().length + " installed apps";
}
function canInstallNow() {
  try {
    return !!(window.LocalClone
      && typeof window.LocalClone.canInstall === "function"
      && window.LocalClone.canInstall() === true);
  } catch (e) { return false; }
}
// --- First-launch setup gate ---
// Install permission + storage access are asked once, right after
// install. Until both are allowed the app stays locked behind the
// gate; there are no permission rows in Settings. Storage has no
// Android runtime permission in EchoApp today (SAF + app storage),
// so the native check is "storage ready"; a future native
// storageAccessGranted()/requestStorageAccess() bridge method is
// used automatically when present. Preview mock simulates both.
let setupLocked = safeGet("echoapp-setup-complete") !== "1";
let setupState = { install: !setupLocked, storage: !setupLocked, checking: setupLocked };
function isPreviewBridge() {
  try { return !!(window.LocalClone && window.LocalClone.isPreview === true); }
  catch (e) { return false; }
}
async function storageAccessGranted() {
  try {
    if (window.LocalClone
        && typeof window.LocalClone.storageAccessGranted === "function") {
      return window.LocalClone.storageAccessGranted() === true;
    }
    const info = await bridgeCall("storageInfo");
    return !!(info && info.ok
      && (typeof info.freeBytes !== "number" || info.freeBytes > 0));
  } catch (e) { return false; }
}
function renderSetupGate() {
  const gate = $("setup-gate");
  if (!gate) return;
  const rows = [
    ["install", setupState.install,
      setupState.checking ? "Checking…"
        : setupState.install ? "Allowed"
        : "Needed to install clones."],
    ["storage", setupState.storage,
      setupState.checking ? "Checking…"
        : setupState.storage ? "Allowed"
        : "Needed to store clones."]
  ];
  rows.forEach(([name, done, status]) => {
    $("setup-row-" + name).classList.toggle("done", done);
    $("setup-check-" + name).textContent = done ? "✓" : "○";
    $("setup-status-" + name).textContent = status;
    const btn = $("setup-" + name);
    btn.disabled = setupState.checking || done;
    btn.textContent = "Allow";
  });
  $("setup-continue").disabled =
    setupState.checking || !setupState.install || !setupState.storage;
  gate.hidden = !setupLocked;
  if (setupLocked) document.documentElement.classList.remove("setup-done");
  document.body.classList.toggle("setup-locked", setupLocked);
  document.querySelectorAll("header.appbar, main, nav.tabbar").forEach(el => {
    if (setupLocked) el.setAttribute("inert", "");
    else el.removeAttribute("inert");
  });
}
async function refreshSetupGate() {
  const wasLocked = setupLocked;
  setupState.checking = true;
  renderSetupGate();
  const install = canInstallNow();
  const storage = await storageAccessGranted();
  setupState = { install, storage, checking: false };
  const complete = safeGet("echoapp-setup-complete") === "1";
  // Already set up + install permission still granted: never lock
  // (storage here is app-storage readiness, not a runtime grant).
  if (install && (storage || complete)) setupLocked = false;
  else setupLocked = true;
  renderSetupGate();
  return setupState;
}
function refreshInstallPermission() {
  // Kept for existing callers: re-checks the gate state.
  if (setupLocked) refreshSetupGate();
}
async function ensureInstallPermission() {
  refreshInstallPermission();
  if (canInstallNow()) return true;
  const choice = await choiceDialog("Install permission needed",
    "Allow install in Settings, then Clone again. Or build now.",
    [{ label: "Cancel", value: null },
     { label: "Build anyway", value: "build" },
     { label: "Open settings", value: "settings", primary: true }]);
  if (choice === "settings") {
    try { window.LocalClone.openInstallSettings(); } catch (e) { /* preview */ }
    toast("Allow install, then tap Clone again.");
    return false;
  }
  return choice === "build";
}
async function warnFirstDeviceKey() {
  // Retired in 0.27.19: clones are signed with the embedded
  // EchoApp shared key by default; no key is created and no
  // backup is needed for updates after reinstall.
  return true;
}
async function preflightCreate() {
  $("create-error").textContent = "";
  if (removedUiOptions.hideFromLauncher && removedUiOptions.shortcutAlias) {
    const choice = await choiceDialog("Hide + shortcut alias",
      "Hidden clone may only open from its shortcut. Continue?",
      [{ label: "Go back", value: null },
       { label: "Continue", value: "yes", primary: true }]);
    if (choice !== "yes") return false;
  }
  if (!(await ensureInstallPermission())) return false;
  if (!(await warnFirstDeviceKey())) return false;
  try {
    const info = await bridgeCall("storageInfo");
    if (info.ok && picked && picked.sizeBytes && info.freeBytes > 0) {
      const estimate = picked.sizeBytes * 3 + 64 * 1048576;
      if (info.freeBytes < estimate) {
        const choice = await choiceDialog("Low free storage",
          "Needs about " + Math.round(estimate / 1048576)
          + " MB free; about " + Math.round(info.freeBytes / 1048576)
          + " MB free. Free space first?",
          [{ label: "Go back", value: null },
           { label: "Try anyway", value: "yes", primary: true }]);
        if (choice !== "yes") return false;
      }
    }
  } catch (e) { /* storage estimate is best-effort */ }
  return true;
}
function fmtMb(bytes) {
  return (Math.max(0, bytes || 0) / 1048576).toFixed(1) + " MB";
}
let storageNoticeShown = false;
async function refreshStoragePanel() {
  // Storage status no longer lives in Settings; only surface a
  // one-time startup notice (e.g. previous install did not finish).
  if (storageNoticeShown) return;
  try {
    const info = await bridgeCall("storageInfo");
    if (info.ok && info.startupNotice) {
      storageNoticeShown = true;
      showResultSummary("Previous operation", info.startupNotice);
    }
  } catch (e) { /* preview */ }
}
$("log-export").addEventListener("click", async () => {
  const status = $("log-export-status");
  try {
    const text = buildExportLogText(load(), iconDiagText(),
      new Date().toISOString(), UPDATE_INFO.currentVersion,
      keyWarningNote);
    const r = await bridgeCall("exportLog", text);
    const msg = r && r.ok
      ? "Log saved to " + (r.path || "Documents/EchoApp") + "."
      : friendlyError(r && r.error ? r.error : "Export failed.");
    if (status) status.textContent = msg;
    toast(msg);
  } catch (e) {
    const msg = friendlyError(e);
    if (status) status.textContent = msg;
    toast(msg);
  }
});
$("storage-cleanup").addEventListener("click", async () => {
  const choice = await choiceDialog("Clean orphan temp files?",
    "Deletes temp files only. Clones stay.",
    [{ label: "Cancel", value: null },
     { label: "Clean orphans", value: "yes", primary: true }]);
  if (choice !== "yes") return;
  try {
    const referenced = [];
    load().forEach(c => (c.paths || [c.path]).filter(Boolean)
      .forEach(path => referenced.push(path)));
    const result = await withLoading("Cleaning orphan files…",
      "Removing temp files only.", async () => {
        const r = await bridgeCall("cleanupOrphans", JSON.stringify(referenced));
        toast(r.ok ? r.message : friendlyError(r.error));
      });
    if (result && result.skipped) toast("Please wait.");
    refreshStoragePanel();
  } catch (e) { toast(friendlyError(e)); }
});
// --- Installed-clone detection (0.27.17) ---
// After EchoApp uninstall/reinstall its records are gone, but the
// clones stay installed. The bridge scans installed packages for
// the echoapp.clone metadata stamp or the (original).echo<N>
// package shape; records are rebuilt from what Android reports.
// Config/options and the signing key cannot be recovered this way.
// INSTALLED_CLONES_BEGIN
const DETECTED_DISMISSED_KEY = "echoapp-detected-dismissed";
function parseEchoClonePackage(pkg) {
  if (typeof pkg !== "string" || pkg === "echo.celestine.app") return null;
  const match = pkg.match(/^(.+)\.echo([1-9][0-9]*)$/);
  if (!match || !PKG_RE.test(match[1])) return null;
  const number = parseInt(match[2], 10);
  if (!(number >= 1) || number > 999) return null;
  return { originalPackage: match[1], number };
}
function detectedCloneRecord(d) {
  if (!d || typeof d !== "object") return null;
  const pkg = typeof d.pkg === "string" ? d.pkg : "";
  if (!PKG_RE.test(pkg) || pkg === "echo.celestine.app") return null;
  const parsed = parseEchoClonePackage(pkg);
  if (!parsed && d.stamped !== true) return null;
  const originalPackage = PKG_RE.test(d.originalPackage || "")
    ? d.originalPackage
    : (parsed ? parsed.originalPackage : "");
  let number = Number.isFinite(d.number) ? Math.floor(d.number) : 0;
  if (number < 1 && parsed) number = parsed.number;
  if (number < 1) number = 1;
  if (number > 999) return null;
  const label = (typeof d.label === "string" && d.label
    ? d.label : pkg).slice(0, 200);
  const stampOptions = parseStampOptions(d.stampOptions);
  const stampName = (typeof d.stampName === "string" && d.stampName
    ? d.stampName : label).slice(0, 100);
  return {
    name: stampName,
    number,
    pkg,
    label,
    recovered: true,
    incomplete: false,
    splitCount: 0,
    sizeBytes: 0,
    status: "recovered",
    created: Number.isFinite(d.firstInstallTime) && d.firstInstallTime > 0
      ? new Date(d.firstInstallTime).toISOString()
      : new Date().toISOString(),
    lastUpdateTime: Number.isFinite(d.lastUpdateTime)
      && d.lastUpdateTime > 0 ? d.lastUpdateTime : undefined,
    originalPackage,
    sourceVersionCode: Number.isFinite(d.versionCode)
      && d.versionCode > 0 ? d.versionCode : 0,
    sourceVersionName: typeof d.versionName === "string"
      ? d.versionName.slice(0, 100) : "",
    signerFingerprint: typeof d.signerFingerprint === "string"
      && d.signerFingerprint ? d.signerFingerprint.slice(0, 200)
      : undefined,
    options: stampOptions,
    log: ["Record recovered from installed clone."
      + (stampOptions ? " Options restored from clone note." : "")]
  };
}
function planDetectedClones(detected, records, dismissedPkgs) {
  const known = new Set((records || []).map(c => c.pkg));
  const dismissed = new Set(dismissedPkgs || []);
  const fresh = [];
  const seen = new Set();
  (Array.isArray(detected) ? detected : []).forEach(d => {
    const rec = detectedCloneRecord(d);
    if (!rec || known.has(rec.pkg) || seen.has(rec.pkg)) return;
    seen.add(rec.pkg);
    if (dismissed.has(rec.pkg)) return;
    fresh.push(rec);
  });
  return fresh;
}
function loadDismissedDetected() {
  try {
    const parsed = JSON.parse(safeGet(DETECTED_DISMISSED_KEY));
    return Array.isArray(parsed)
      ? parsed.filter(x => typeof x === "string").slice(0, 500) : [];
  } catch (e) { return []; }
}
function dismissDetectedClones(pkgs) {
  const merged = [...new Set(loadDismissedDetected().concat(pkgs || []))]
    .slice(0, 500);
  safeSet(DETECTED_DISMISSED_KEY, JSON.stringify(merged));
}
// INSTALLED_CLONES_END
let detectingInstalledClones = false;
async function offerInstalledCloneDetection(manual) {
  if (detectingInstalledClones || busy) return false;
  detectingInstalledClones = true;
  try {
    const r = await bridgeCall("scanInstalledClones");
    if (!r.ok || !Array.isArray(r.clones)) {
      if (manual) toast(friendlyError(r.error || "Clone scan failed."));
      return false;
    }
    // Manual scan ignores earlier "Not now" dismissals.
    const fresh = planDetectedClones(r.clones, load(),
      manual ? [] : loadDismissedDetected());
    if (!fresh.length) {
      if (manual) toast("No installed clones without records found.");
      return false;
    }
    const choice = await choiceDialog("Installed clones found",
      "Found " + fresh.length + " installed clone(s) without records: "
        + fresh.map(c => c.name + " #" + c.number).join(", ")
        + ". Add them to Cloned Apps? Options are restored when "
        + "the clone carries its note.",
      [{ label: "Not now", value: null },
       { label: "Add clones", value: "yes", primary: true }]);
    if (choice !== "yes") {
      dismissDetectedClones(fresh.map(c => c.pkg));
      return false;
    }
    const list = load();
    const known = new Set(list.map(c => c.pkg));
    const addedRecs = [];
    fresh.forEach(rec => {
      if (!known.has(rec.pkg)) { list.push(rec); addedRecs.push(rec); }
    });
    const added = addedRecs.length;
    if (!save(list)) {
      toast("Records not saved. Storage full.");
      return false;
    }
    // 0.27.20: recovered stamp options also restore the learned
    // rule for future clones of the same original.
    seedLearnedRulesFromRecovered(addedRecs);
    renderClones();
    checkCloneUpdates();
    toast("Added " + added + " installed clone(s).");
    return true;
  } catch (e) {
    if (manual) toast(friendlyError(e));
    return false;
  } finally {
    detectingInstalledClones = false;
  }
}
async function offerOrphanRebuild(manual) {
  try {
    const r = await bridgeCall("scanOrphanClones");
    if (!r.ok || !Array.isArray(r.clones) || !r.clones.length) {
      if (manual) toast("No clone APKs found.");
      return;
    }
    const scanNote = (r.truncated
        ? " Some APKs may be missing." : "")
      + (r.unreadable
        ? " " + r.unreadable + " APK(s) unreadable." : "");
    const records = load();
    const known = new Map(records.map(c => [c.pkg, c]));
    const groups = {};
    r.clones.forEach(part => {
      if (!part.pkg) return;
      (groups[part.pkg] = groups[part.pkg] || []).push(part);
    });
    const valid = {};
    const invalid = [];
    Object.keys(groups).forEach(pkg => {
      const parts = groups[pkg].slice().sort((a, b) =>
        (a.splitName ? 1 : 0) - (b.splitName ? 1 : 0)
        || String(a.splitName || "").localeCompare(
            String(b.splitName || "")));
      const bases = parts.filter(part => !part.splitName);
      const match = pkg.match(/^(.*)\.echo(\d+)$/);
      const number = match ? parseInt(match[2], 10) : 1;
      const splitNames = parts.slice(1).map(part => part.splitName || "");
      const signers = [...new Set(parts
        .map(part => part.signerFingerprint).filter(Boolean))];
      const versions = [...new Set(parts
        .map(part => part.versionCode).filter(v => v > 0))];
      let problem = "";
      if (bases.length !== 1) problem = "needs exactly one base APK";
      else if (parts.length > 64) problem = "too many parts";
      else if (match && (number < 1 || number > MAX_CLONE_NUMBER))
        problem = "echo number over " + MAX_CLONE_NUMBER;
      else if (new Set(splitNames).size !== splitNames.length
          || splitNames.some(name => !name))
        problem = "duplicate or missing split name";
      else if (versions.length > 1) problem = "parts have different versions";
      else if (parts.length > 1
          && parts.some(part => !part.signerFingerprint))
        problem = "a split signer could not be read";
      else if (signers.length > 1) problem = "parts have different signers";
      if (problem) invalid.push(pkg + " (" + problem + ")");
      else valid[pkg] = { parts, base: bases[0], match, number };
    });
    const rebuildPkgs = Object.keys(valid)
      .filter(pkg => !known.has(pkg));
    const repairPkgs = Object.keys(valid).filter(pkg => {
      const rec = known.get(pkg);
      if (!rec) return false;
      const paths = valid[pkg].parts.map(part => part.path);
      const current = (rec.paths || [rec.path]).filter(Boolean);
      return rec.incomplete || current.length !== paths.length
        || current.some((path, i) => path !== paths[i]);
    });
    if (!rebuildPkgs.length && !repairPkgs.length) {
      if (manual) {
        toast((invalid.length
          ? "Nothing to rebuild. Invalid: "
            + invalid.join(", ") + "."
          : "All clone APKs have records.")
          + scanNote);
      }
      return;
    }
    const choice = await choiceDialog("Rebuild clone records?",
      (rebuildPkgs.length
        ? "Found " + rebuildPkgs.length
          + " clone(s) without records: "
          + rebuildPkgs.join(", ") + ". " : "")
      + (repairPkgs.length
        ? repairPkgs.length
          + " record(s) can be repaired: "
          + repairPkgs.join(", ") + ". " : "")
      + (invalid.length
        ? "Skipped: " + invalid.join(", ") + ". " : "")
      + "Rebuild records? Options are restored when the clone "
      + "file carries its note."
      + scanNote,
      [{ label: "Not now", value: null },
       { label: "Rebuild records", value: "yes", primary: true }]);
    if (choice !== "yes") return;
    const list = load();
    const rebuiltRecs = [];
    rebuildPkgs.forEach(pkg => {
      const { parts, base, match, number } = valid[pkg];
      const rebuiltRec = {
        name: (base.stampName || base.label || pkg).slice(0, 100),
        number,
        pkg, label: base.label || pkg,
        path: base.path, paths: parts.map(part => part.path),
        splitNames: parts.slice(1).map(part => part.splitName || ""),
        splitCount: parts.length - 1,
        incomplete: false,
        sizeBytes: parts.reduce((sum, part) => sum + (part.sizeBytes || 0), 0),
        status: "imported",
        created: Number.isFinite(base.modifiedAt) && base.modifiedAt > 0
          ? new Date(base.modifiedAt).toISOString()
          : new Date().toISOString(),
        lastUpdateTime: Number.isFinite(base.modifiedAt)
          && base.modifiedAt > 0 ? base.modifiedAt : undefined,
        originalPackage: base.originalPackage
          || (match ? match[1] : ""),
        sourceVersionCode: base.versionCode || 0,
        sourceVersionName: base.versionName || "",
        signerFingerprint: base.signerFingerprint || undefined,
        options: parseStampOptions(base.stampOptions),
        log: ["Record rebuilt from clone files."]
      };
      list.push(rebuiltRec);
      rebuiltRecs.push(rebuiltRec);
    });
    repairPkgs.forEach(pkg => {
      const rec = list.find(x => x.pkg === pkg);
      if (!rec) return;
      const { parts, base } = valid[pkg];
      rec.path = base.path;
      rec.paths = parts.map(part => part.path);
      rec.splitNames = parts.slice(1).map(part => part.splitName || "");
      rec.splitCount = parts.length - 1;
      rec.incomplete = false;
      rec.recovered = undefined;
      rec.sizeBytes = parts.reduce(
        (sum, part) => sum + (part.sizeBytes || 0), 0);
      if (!rec.signerFingerprint && base.signerFingerprint) {
        rec.signerFingerprint = base.signerFingerprint;
      }
      rec.log = capLog((rec.log || []).concat(
        ["Paths repaired."]));
    });
    if (!save(list)) {
      toast("Records not saved. Storage full.");
      return;
    }
    seedLearnedRulesFromRecovered(rebuiltRecs);
    renderClones();
    toast("Rebuilt " + rebuildPkgs.length + " and repaired "
      + repairPkgs.length + " clone record(s)."
      + (invalid.length ? " Skipped invalid: " + invalid.join(", ") : "")
      + scanNote);
  } catch (e) {
    if (manual) toast(friendlyError(e));
  }
}
$("orphan-scan").addEventListener("click", async () => {
  await offerInstalledCloneDetection(true);
  offerOrphanRebuild(true);
});
// Icon loading concurrency cap (4) shared by apps + clones.
function queueIconLoad(fn) {
  return new Promise((resolve, reject) => {
    const run = async () => {
      iconLoadActive++;
      try { resolve(await fn()); }
      catch (e) { reject(e); }
      finally {
        iconLoadActive--;
        const next = iconLoadQueue.shift();
        if (next) next();
      }
    };
    if (iconLoadActive < 4) run();
    else iconLoadQueue.push(run);
  });
}
function queueCloneIcon(box, clone) {
  setTimeout(async () => {
    if (!box.isConnected) return;
    const saved = clone.iconDataUri
      || (clone.options && clone.options.usePickedIcon
        && clone.options.replacementIconDataUri);
    if (saved && String(saved).startsWith("data:image/")) {
      const img = document.createElement("img");
      img.alt = ""; img.src = saved;
      box.textContent = ""; box.appendChild(img);
      box.dataset.iconLoaded = "1";
      return;
    }
    // Installed clone icon first, original app icon as fallback
    // (clone not installed yet / icon unreadable): logo, not letter.
    for (const pkg of [clone.pkg, clone.originalPackage]) {
      if (!pkg) continue;
      box.dataset.pkg = pkg;
      box.dataset.cacheKey = pkg + "|" + (clone.sourceVersionCode || "");
      delete box.dataset.iconLoaded;
      await loadIcon(box, 2);
      if (box.dataset.iconLoaded === "1") return;
    }
  }, 0);
}
async function rebuildClone(c) {
  if (!c.originalPackage) {
    const choice = await choiceDialog("Original app unknown",
      "Original app unknown. Pick it in Create, set package to " + c.pkg + ", clone again.",
      [{ label: "Cancel", value: null },
       { label: "Open Create", value: "create", primary: true }]);
    if (choice === "create") {
      go("create");
      showCreateError("Pick original, set package to " + c.pkg + ".", "pick-apk");
    }
    return;
  }
  if (!(await ensureInstallPermission())) return;
  const list = load();
  const rec = list.find(x => x.pkg === c.pkg);
  if (rec && !rec.options) {
    rec.options = {
      versionName: "", versionCode: -1, orientation: -2,
      removePermissions: [], debuggable: null, hideFromLauncher: false,
      allowBackup: null, largeHeap: null, usesCleartextTraffic: null,
      resizeableActivity: null, hardwareAccelerated: null, supportsRtl: null,
      extractNativeLibs: null, excludeFromRecents: null,
      disableComponents: [], disableBootReceivers: false,
      nativeHooksMode: "essential", replacementIconDataUri: "",
      usePickedIcon: false, iconTintRgb: -1, iconGrayscale: false,
      iconRotateDegrees: 0, iconFlipHorizontal: false,
      iconBadgeNumber: c.number, preset: "balanced",
      colorEdits: {}, stringEdits: {}, removeIntentFilters: [],
      removeDeepLinkFilters: false, intentScheme: "", intentHost: "",
      drawableReplacements: {}, mergeSplits: false, splashColorRgb: -1,
      splashImageDataUri: "", forceLocale: "", ruleId: "", ruleName: "",
      slimClone: false, minSdkOverride: -1, targetSdkOverride: -1,
      themeStyle: "", shortcutAlias: false, hexReplacements: []
    };
    if (!save(list)) {
      toast("Options not saved. Storage full.");
      return;
    }
    c = rec;
  }
  await updateClones([c]);
}
function updateOptionsEnabled() {
  const enabled = !!picked;
  document.querySelectorAll("#screen-create .card").forEach((card, index) => {
    if (index < 2) return; // source + name cards stay usable
    card.querySelectorAll("input, select, button, textarea").forEach(el => {
      el.disabled = !enabled;
    });
    card.style.opacity = enabled ? "" : "0.55";
  });
  const fab = $("create-clone");
  if (fab) {
    fab.disabled = !enabled;
    fab.setAttribute("aria-label", enabled
      ? "Create clone" : "Create clone (pick a source first)");
    fab.title = enabled ? "Create clone" : "Pick a source first";
  }
  const fabNote = $("fab-source-note");
  if (fabNote) fabNote.hidden = enabled;
  if (!enabled) {
    $("options-source-note").textContent =
      "Pick a source first. Options reset per source.";
  }
}
function updateContextualOptions() {
  const merge = $("opt-merge-splits");
  if (merge) {
    merge.disabled = !picked || !picked.splitCount;
    if (merge.disabled) merge.checked = false;
  }
}
function updateOptionsSummary() {
  const el = $("options-changes-summary");
  if (!el) return;
  if (!picked) { el.textContent = ""; return; }
  const parts = [];
  if (selectedPermissions.size) parts.push(selectedPermissions.size + " permission(s) removed");
  if (selectedComponents.size) parts.push(selectedComponents.size + " component(s) disabled");
  if (bootReceiversOff) parts.push("boot receivers disabled");
  const colors = Object.keys(collectColorEdits()).length;
  if (colors) parts.push(colors + " color edit(s)");
  const strings = Object.keys(collectStringEdits()).length;
  if (strings) parts.push(strings + " string edit(s)");
  const drawables = Object.keys(drawableReplacementMap).length;
  if (drawables) parts.push(drawables + " drawable replacement(s)");
  const filters = intentFilterState.removeIntentFilters.length;
  if (filters) parts.push(filters + " intent filter(s) removed");
  if (usePickedIcon) parts.push("replacement icon");
  if (typeof tintEnabled !== "undefined" && tintEnabled) parts.push("icon tint " + ($("icon-tint").value || "").toUpperCase());
  if ($("icon-gray").checked) parts.push("grayscale icon");
  if ($("icon-flip").checked) parts.push("flipped icon");
  if (+$("icon-rotate").value) parts.push("icon rotated " + $("icon-rotate").value + "°");
  if ($("icon-badge").checked) parts.push("number badge");
  if (splashImageDataUri) parts.push("replacement splash image");
  if (splashColorRgbValue >= 0) parts.push("splash color");
  if ($("opt-merge-splits").checked) parts.push("merge splits");
  if (removedUiOptions.slimClone) parts.push("slim clone");
  const native = (document.querySelector(
    'input[name="native-hooks"]:checked') || {}).value;
  if (native) parts.push("native libraries: " + native);
  if (removedUiOptions.versionName.trim()) parts.push("version name override");
  if (removedUiOptions.versionCode > 0) parts.push("version code override");
  if (removedUiOptions.orientation !== -2) parts.push("orientation override");
  if (removedUiOptions.hideFromLauncher) parts.push("hidden from launcher");
  if (removedUiOptions.debuggable != null)
    parts.push("debuggable " + removedUiOptions.debuggable);
  Object.entries(manifestToggleState).forEach(([k,v]) => { if (v !== null) parts.push(k + " " + v); });
  if (intentFilterState.removeDeepLinkFilters) parts.push("deep-link filters removed");
  if (intentFilterState.intentScheme.trim()) parts.push("deep-link scheme override");
  if (intentFilterState.intentHost.trim()) parts.push("deep-link host override");
  if (removedUiOptions.minSdkOverride > 0) parts.push("min SDK override");
  if (removedUiOptions.targetSdkOverride > 0) parts.push("target SDK override");
  if (removedUiOptions.themeStyle) parts.push("theme style override");
  if (removedUiOptions.shortcutAlias) parts.push("shortcut alias");
  if (collectHexReplacements().length) parts.push("hex replacement");
  if (forceLocaleValue) parts.push("forced locale " + forceLocaleValue);
  el.textContent = parts.length
    ? "Changes: " + parts.join(", ") + "."
    : "Changes: none yet.";
}
function resetManualOptionsForPreset() {
  // A preset is a full reset of manual choices, not a partial overlay.
  resetRemovedUiOptions();
  $("opt-merge-splits").checked = false;
  forceLocaleValue = "";
  splashColorRgbValue = -1;
  splashImageDataUri = null;
  usePickedIcon = false;
  pickedIconImg = null;
  pickedIconDataUri = null;
  $("reset-icon").hidden = true;
  $("icon-note").textContent = defaultIconNote();
  $("icon-badge").checked = false;
  $("icon-gray").checked = false;
  $("icon-flip").checked = false;
  $("icon-rotate").value = "0";
  $("icon-rotate-value").textContent = "0°";
  if (typeof setTint === "function") setTint(null);
  stringEditsMap = {};
  colorEditsMap = {};
  drawableReplacementMap = {};
  if (sourceColors.length || sourceStrings.length) {
    renderResources(sourceColors, sourceStrings, sourceMeta);
  }
  drawIconPreview();
  updateVectorWarning();
  updateContextualOptions();
  updateOptionsSummary();
}
function bulkFailurePkg(app) {
  const rec = load().find(c => c.originalPackage === app.packageName
    && (c.status === "install failed" || c.lastFailure));
  return rec ? rec.pkg : app.packageName;
}
async function bulkPreflight(apps) {
  const preset = ($("bulk-preset") || {}).value || "balanced";
  let extraLines = [];
  try {
    await refreshKeyStatus();
    extraLines.push("Signing key: "
      + (keyFingerprint ? keyFingerprint.slice(0, 23) + "…" : "will be created/unknown")
      + (keyHasExportable ? " (exportable key available)" : ""));
    const info = await bridgeCall("storageInfo");
    const estimate = apps.reduce(
      (sum, a) => sum + (a.sizeBytes || 0), 0) * 3 + 64 * 1048576;
    if (info.ok && info.freeBytes > 0) {
      extraLines.push("Free storage about "
        + Math.round(info.freeBytes / 1048576) + " MB; build+install may need about "
        + Math.round(estimate / 1048576) + " MB."
        + (info.freeBytes < estimate ? " WARNING: may run out." : ""));
    }
    extraLines.push(canInstallNow()
      ? "Install permission: allowed."
      : "Install permission: not allowed yet; you will be asked next.");
  } catch (e) { /* best effort */ }
  const q = $("app-search").value.trim().toLowerCase();
  const visible = new Set((installedApps || [])
    .filter(a => !q || a.label.toLowerCase().includes(q)
      || a.packageName.toLowerCase().includes(q))
    .map(a => a.packageName));
  const lines = apps.map(a => {
    const rule = matchRule(a.packageName, a);
    return "• " + a.label + " (" + a.packageName + ")"
      + (visible.has(a.packageName) ? "" : " [hidden]")
      + (rule ? " — rule: " + rule.name
          + " (" + rule.preset + ")" : " — preset " + preset)
      + (a.splitCount ? " — split app" : "")
      + (a.archived ? " — archived" : "")
      + (a.enabled === false ? " — disabled" : "");
  });
  const choice = await choiceDialog("Bulk clone preflight",
    lines.concat(extraLines).join("\n")
    + "\nConfirm each install.",
    [{ label: "Cancel", value: null },
     { label: "Clone " + apps.length + " app(s)", value: "yes", primary: true }]);
  return choice === "yes";
}
// Reset signing to the embedded EchoApp shared key (shown only
// while an imported personal key overrides it).
(function addUseSharedKeyButton() {
  const btn = document.createElement("button");
  btn.className = "secondary";
  btn.id = "use-shared-key";
  btn.textContent = "Use EchoApp shared key";
  btn.hidden = true;
  $("orphan-scan").after(btn);
  btn.addEventListener("click", async () => {
    const choice = await choiceDialog("Use EchoApp shared key?",
      "New clones and updates will use the shared key built "
      + "into EchoApp. Clones signed with your personal key "
      + "cannot update with it.",
      [{ label: "Cancel", value: null },
       { label: "Use shared key", value: "yes", primary: true }]);
    if (choice !== "yes") return;
    try {
      const r = await bridgeCall("useSharedKey");
      if (!r.ok) { toast(friendlyError(r.error)); return; }
      toast(r.message || "EchoApp shared key active.");
      await refreshKeyStatus();
    } catch (e) { toast(friendlyError(e)); }
  });
})();
// Rebuild clone files from the note + installed original, without
// installing. Used by Export app when stored files are gone.
async function buildCloneFromNote(c) {
  const sel = await bridgeCall("selectInstalledApp", c.originalPackage);
  if (!sel.ok) {
    throw new Error(/not (found|installed)|no such|unknown package/i
      .test(String(sel.error || ""))
      ? "Original app is not installed anymore. Install "
        + c.originalPackage + " again first."
      : friendlyError(sel.error));
  }
  const options = Object.assign({}, noteOptions(c) || {});
  const iconWarnings = [];
  await recoverIconFromInstalledClone(c, options, iconWarnings);
  if (options.iconBadgeNumber > 0) options.iconBadgeNumber = c.number;
  options.stampOptions = stampOptionsString(options);
  options.stampName = c.name;
  const r = await bridgeCall("createClone", c.name, c.number, c.pkg,
    JSON.stringify(options));
  if (!r.ok) throw new Error(friendlyError(r.error));
  const list = load();
  const rec = list.find(x => x.pkg === c.pkg);
  if (rec) {
    rec.path = r.path;
    rec.paths = r.paths || [r.path];
    rec.splitCount = r.splitCount || 0;
    rec.sizeBytes = r.sizeBytes;
    rec.incomplete = false;
    rec.recovered = undefined;
    rec.options = storedNoteOptions(options);
    if (options.usePickedIcon && options.replacementIconDataUri) {
      rec.iconDataUri = options.replacementIconDataUri;
    }
    rec.signerFingerprint = keyFingerprint || rec.signerFingerprint;
    rec.updated = new Date().toISOString();
    rec.logSummary = cloneLogSummary({
      name: rec.name, originalPackage: rec.originalPackage,
      sourceVersionName: r.sourceVersionName || rec.sourceVersionName,
      pkg: rec.pkg, parts: (r.splitCount || 0) + 1,
      sizeBytes: r.sizeBytes, preset: options.preset, options,
      iconReplaced: r.iconReplaced,
      signingKeyMode: r.signingKeyMode,
      signingValidYear: r.signingValidYear,
      notes: (r.log || []).concat(r.warnings || [], iconWarnings)
    });
    rec.fullLog = capFullLog(r.log || []);
    rec.log = capLog(rec.logSummary);
    keepFullLogOnlyFor(list, rec.pkg);
    save(list);
  }
  clearCreateSource("Export done.");
  return r.paths || [r.path];
}
// 0.27.18 migration: move internal clone files to
// Documents/EchoApp/Apps once storage access allows. Records are
// repointed only for files the bridge verified and moved.
let migratingCloneFiles = false;
async function migrateCloneFilesToDocuments() {
  if (migratingCloneFiles || busy) return;
  const records = load();
  const internalPaths = [];
  records.forEach(c => (c.paths || [c.path]).filter(Boolean)
    .forEach(path => {
      if (!path.includes("/Documents/EchoApp/Apps/")) {
        internalPaths.push(path);
      }
    }));
  if (!internalPaths.length) return;
  migratingCloneFiles = true;
  try {
    const r = await bridgeCall("migrateCloneFilesToDocuments",
      JSON.stringify([...new Set(internalPaths)]));
    if (!r.ok || !r.moved || !Object.keys(r.moved).length) return;
    const list = load();
    let changed = false;
    list.forEach(rec => {
      const remap = path => r.moved[path] || path;
      if (rec.paths) {
        const next = rec.paths.map(x => x ? remap(x) : x);
        if (JSON.stringify(next) !== JSON.stringify(rec.paths)) {
          rec.paths = next;
          rec.path = next.find(Boolean);
          changed = true;
        }
      } else if (rec.path && r.moved[rec.path]) {
        rec.path = r.moved[rec.path];
        changed = true;
      }
    });
    if (changed) { save(list); renderClones(); }
  } catch (e) { /* files stay internal; retried next launch */ }
  finally { migratingCloneFiles = false; }
}
// Mark records incomplete when their clone file was deleted or
// moved manually (Documents). Update-from-note still works.
async function refreshCloneFilePresence() {
  const records = load();
  const paths = [];
  records.forEach(c => (c.paths || [c.path]).filter(Boolean)
    .forEach(path => paths.push(path)));
  if (!paths.length) return;
  try {
    const r = await bridgeCall("existingCloneFiles",
      JSON.stringify([...new Set(paths)]));
    if (!r.ok || !Array.isArray(r.existing)) return;
    const existing = new Set(r.existing);
    const list = load();
    let changed = false;
    list.forEach(rec => {
      const parts = (rec.paths || [rec.path]).filter(Boolean);
      if (!parts.length) return;
      const missing = parts.some(path => !existing.has(path));
      if (missing && !rec.incomplete) {
        rec.incomplete = true;
        changed = true;
      } else if (!missing && rec.incomplete
          && !(rec.paths || []).some(x => !x)) {
        rec.incomplete = false;
        changed = true;
      }
    });
    if (changed) { save(list); renderClones(); }
  } catch (e) { /* presence check is best-effort */ }
}
$("log-edit-clone").addEventListener("click", async () => {
  const c = currentLogClone;
  if (!c || busy) return;
  closeLogModal();
  await editClone(c);
});
$("log-export-app").addEventListener("click", async () => {
  const c = currentLogClone;
  if (!c || busy) return;
  const status = $("log-export-app-status");
  let paths = (c.paths || [c.path]).filter(Boolean);
  if (!paths.length && !(c.originalPackage && noteOptions(c))) {
    const msg = "Clone file missing and no clone note to rebuild from.";
    if (status) status.textContent = msg;
    toast(msg);
    return;
  }
  closeLogModal();
  try {
    const result = await withLoading("Exporting app…",
      "Saving " + exportAppFileName(c) + ".", async () => {
        if (!paths.length) {
          setLoading("Rebuilding from clone note…",
            "Building " + c.name + " from the original app.");
          paths = await buildCloneFromNote(c);
        }
        const r = await bridgeCallP("exportApp", pr =>
          setLoading("Exporting app…", pr.label || "Exporting…",
            { pct: pr.pct || 0,
              label: Math.round(pr.pct || 0) + "%" }),
          c.name || "Clone", JSON.stringify(paths));
        const msg = r && r.ok
          ? "Saved to " + r.path + "."
          : friendlyError(r && r.error ? r.error : "Export failed.");
        toast(msg);
      });
    if (result && result.skipped) toast("Please wait.");
  } catch (e) {
    toast(friendlyError(e));
  }
});
$("log-copy").addEventListener("click", async () => {
  const text = $("log-body").textContent || "";
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(text);
    } else {
      const ta = document.createElement("textarea");
      ta.value = text;
      document.body.appendChild(ta);
      ta.select();
      document.execCommand("copy");
      ta.remove();
    }
    toast("Log copied.");
  } catch (e) { toast("Could not copy log."); }
});
$("clone-search").addEventListener("input", debounce(renderClones, 150));
$("apps-clear-search").addEventListener("click", () => {
  $("app-search").value = "";
  renderApps();
});
$("pkg-reset-auto").addEventListener("click", () => {
  pkgEdited = false;
  $("pkg-reset-auto").hidden = true;
  preview();
});
$("clone-number-value").addEventListener("change", () =>
  setCloneNumber(parseInt($("clone-number-value").value, 10)));
$("screen-create").addEventListener("input", debounce(updateOptionsSummary, 250));
document.addEventListener("visibilitychange", () => {
  if (document.hidden) flushAllMirrors();
  else refreshSetupGate();
});
window.addEventListener("pagehide", flushAllMirrors);
async function restoreFromMirrors() {
  [[KEY, "records"], [RULES_KEY, "rules"]].forEach(([key]) => {
    const raw = safeGet(key);
    if (!raw) return;
    try { JSON.parse(raw); }
    catch (e) {
      safeSet(key + ".corrupt-" + Date.now(), raw);
      localStorage.removeItem(key);
      toast("Corrupt " + key + " data set aside. Restoring backup if available.");
    }
  });
  try {
    const localRecords = load();
    const r = await bridgeCall("loadMirror", "records");
    if (r.ok && r.corrupt) toast(r.warning);
    else if (r.ok && r.content) {
      const meta = mirrorMeta("records");
      const mirrorNewer = (r.generation || 0) > (meta.generation || 0)
        || ((r.generation || 0) === (meta.generation || 0)
          && (r.updatedAt || 0) > (meta.updatedAt || 0));
      if (!localRecords.length || mirrorNewer) {
        const parsed = JSON.parse(r.content);
        const records = Array.isArray(parsed) ? parsed : parsed.records;
        // Recheck after the await: the user may have created or
        // imported records while the mirror was loading.
        const current = load();
        const stillWanted = !current.length || mirrorNewer;
        if (stillWanted && Array.isArray(records) && records.length
            && JSON.stringify(current) !== JSON.stringify(records)) {
          // save() bumps mirror generation/meta itself; writing
          // the mirror's older generation back would roll meta
          // back and make the next save look stale/equal.
          save(records);
          renderClones();
          toast("Clone records restored.");
        }
      }
    }
    const localRules = loadUserRules();
    const rr = await bridgeCall("loadMirror", "rules");
    if (rr.ok && rr.corrupt) toast(rr.warning);
    else if (rr.ok && rr.content) {
      const meta = mirrorMeta("rules");
      const mirrorNewer = (rr.generation || 0) > (meta.generation || 0)
        || ((rr.generation || 0) === (meta.generation || 0)
          && (rr.updatedAt || 0) > (meta.updatedAt || 0));
      if (!localRules.length || mirrorNewer) {
        const parsed = JSON.parse(rr.content);
        const rules = Array.isArray(parsed) ? parsed : parsed.rules;
        const current = loadUserRules();
        const stillWanted = !current.length || mirrorNewer;
        if (stillWanted && Array.isArray(rules) && rules.length) {
          saveUserRules(rules.map(x => sanitizeRule(x, "user"))
            .filter(Boolean));
          toast("Rules restored.");
        }
      }
    }
  } catch (e) { /* preview / bridge not ready: local state kept */ }
  if (loadNotice) toast(loadNotice);
  if (optionsTooLargeNotice) toast(optionsTooLargeNotice);
  const failure = readLastFailure();
  let startupNotice = "";
  try {
    const info = await bridgeCall("storageInfo");
    if (info.ok && info.startupNotice) startupNotice = info.startupNotice;
  } catch (e) { /* best effort */ }
  if ((failure && failure.message) || startupNotice) {
    // One combined summary: startup notice must not overwrite the
    // persisted last failure (or vice versa).
    showResultSummary(startupNotice && failure ? "Startup notices"
        : startupNotice ? "Previous operation" : "Last failure",
      [startupNotice,
       failure && failure.message
         ? "Last failure: " + failure.message
           + (failure.at ? "\n" + failure.at : "") : ""]
        .filter(Boolean).join("\n"));
    if (startupNotice) toast(startupNotice);
  }
  if (!load().length) {
    // Installed clones first (uninstall/reinstall case), then any
    // leftover clone APK files (records-only loss case).
    offerInstalledCloneDetection(false).then(() => {
      if (!load().length) offerOrphanRebuild(false);
    });
  } else {
    // Move internal clone files to Documents/EchoApp/Apps and
    // mark manually deleted/moved files incomplete.
    migrateCloneFilesToDocuments()
      .then(() => refreshCloneFilePresence());
  }
  updateHomeCounts();
  refreshInstallPermission();
}
$("setup-install").addEventListener("click", async () => {
  try {
    if (window.LocalClone
        && typeof window.LocalClone.requestInstallPermission === "function") {
      window.LocalClone.requestInstallPermission();
    } else if (window.LocalClone) window.LocalClone.openInstallSettings();
  } catch (e) { /* preview */ }
  setTimeout(refreshSetupGate, 600);
});
$("setup-storage").addEventListener("click", async () => {
  try {
    if (window.LocalClone
        && typeof window.LocalClone.requestStorageAccess === "function") {
      window.LocalClone.requestStorageAccess();
    }
  } catch (e) { /* preview */ }
  setTimeout(refreshSetupGate, 300);
});
$("setup-continue").addEventListener("click", () => {
  if (!setupState.install || !setupState.storage) return;
  safeSet("echoapp-setup-complete", "1");
  setupLocked = false;
  renderSetupGate();
});
renderSetupGate();
refreshSetupGate();
updateOptionsEnabled();
updateHomeCounts();

document.body.dataset.screen = "home";
try { setCloneNumber(1); } catch (e) { /* keep startup going */ }
try {
  // One-time slimming of records stored by older versions with huge images,
  // so they cannot push localStorage over quota on the next save.
  const stored = safeGet(KEY);
  if (stored && stored.length > 3500000) save(load());
} catch (e) { /* non-fatal */ }
try { renderClones(); } catch (e) { /* keep startup going */ }
checkCloneUpdates(); // pill badge count on startup, before opening Cloned
// Native startup splash stays up until ALL apps + ALL icons are
// preloaded and cached, then fades into the app (or setup gate).
// No short race: Home must not appear with icons still loading.
(async () => {
  try {
    await preloadAppsAndIcons();
  } catch (e) { /* enter app; Apps can reload */ }
  // Native splash (installed before the first frame) loops jump
  // in/out while preload runs; signal at once when done and native
  // moves to the whole logo before fading into the ready UI.
  try {
    if (window.LocalClone
        && typeof window.LocalClone.startupSplashDone === "function") {
      window.LocalClone.startupSplashDone();
    }
  } catch (e) { /* native safety cap dismisses it */ }
})();
restoreFromMirrors();
// The native bridge may attach after the first script run (slow
// Tauri/WebView start). If it was missing, retry key status and the
// update badge once it appears instead of staying stale/preview.
(function retryAfterBridgeAttach() {
  if (window.LocalClone) return;
  let attempts = 0;
  const timer = setInterval(() => {
    attempts++;
    if (window.LocalClone) {
      clearInterval(timer);
      restoreFromMirrors();
      refreshKeyStatus();
      refreshSetupGate();
      preloadAppsAndIcons();
      badgeRecheckQueued = true;
      if (!busy) { badgeRecheckQueued = false; checkCloneUpdates(); }
    } else if (attempts >= 120) {
      clearInterval(timer); // ~60s, matching the bridge attach retry
    }
  }, 500);
})();
