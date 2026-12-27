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
  rec.splitNames = Array.isArray(c.splitNames)
    ? c.splitNames.filter(x => typeof x === "string").slice(0, 64)
        .map(x => x.slice(0, 200)) : undefined;
  rec.signerFingerprint = capStr(c.signerFingerprint, 200) || undefined;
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
  if (c.options && typeof c.options === "object" && !Array.isArray(c.options)) {
    rec.options = {};
    Object.keys(c.options).forEach(k => {
      if (OPTION_WHITELIST.has(k)) rec.options[k] = c.options[k];
    });
  }
  if (rec.options) {
    try {
      if (JSON.stringify(rec.options).length > 2000000) {
        rec.options = null;
        optionsTooLargeNotice = "Stored options for " + rec.pkg
          + " were too large and were dropped; recreate that clone to restore its options.";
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
let lastSaveStripped = [];
function slimRecordForStorage(rec, aggressive) {
  const copy = JSON.parse(JSON.stringify(rec));
  const o = copy.options;
  if (!o || typeof o !== "object") return copy;
  const perImage = aggressive ? 30000 : MAX_STORED_IMAGE_CHARS;
  const totalCap = aggressive ? 60000 : MAX_STORED_IMAGES_PER_RECORD;
  const stripped = new Set(Array.isArray(o.strippedImages) ? o.strippedImages : []);
  const images = [];
  if (typeof o.replacementIconDataUri === "string" && o.replacementIconDataUri)
    images.push(["icon", () => o.replacementIconDataUri, v => { o.replacementIconDataUri = v; if (!v) o.usePickedIcon = false; }]);
  if (typeof o.splashImageDataUri === "string" && o.splashImageDataUri)
    images.push(["splash image", () => o.splashImageDataUri, v => { o.splashImageDataUri = v; }]);
  if (o.drawableReplacements && typeof o.drawableReplacements === "object")
    Object.keys(o.drawableReplacements).forEach(name => {
      if (typeof o.drawableReplacements[name] === "string" && o.drawableReplacements[name])
        images.push(["drawable " + name, () => o.drawableReplacements[name],
          v => { if (v) o.drawableReplacements[name] = v; else delete o.drawableReplacements[name]; }]);
    });
  images.sort((a, b) => b[1]().length - a[1]().length); // largest first
  let total = images.reduce((sum, img) => sum + img[1]().length, 0);
  images.forEach(([label, get, set]) => {
    if (get().length > perImage || total > totalCap) {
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
    ? " Note: " + items.join(", ") + " too large to store for future updates; the original image will be used on update."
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
  exportCloneData: 1500000, // one 15 min run-as leg + validate/copy
  importCloneData: 3300000, // backup + import + rollback run-as legs
  exportCloneBundle: 3600000, importCloneBundle: 3600000,
  finalizeBundleImport: 900000, discardBundleImport: 300000,
  deleteCloneFiles: 300000,
  createClone: 3600000,
  mirrorState: 60000, loadMirror: 60000, storageInfo: 60000,
  cleanupOrphans: 300000, scanOrphanClones: 300000,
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
async function bridgeCall(method, ...args) {
  if (!window.LocalClone || typeof window.LocalClone[method] !== "function") {
    const ready = await waitForBridge(method, 10000);
    if (!ready) throw new Error("Native bridge unavailable (not running in the Android app).");
  }
  return new Promise((resolve, reject) => {
    const id = "cb" + (++cbSeq);
    const timeoutMs = BRIDGE_TIMEOUTS_MS[method] || BRIDGE_USER_TIMEOUT_MS;
    const timer = setTimeout(() => {
      delete pending[id];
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
  showLoading(title, sub);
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
  } finally {
    busy = false;
    hideLoading();
    // A badge recheck requested while the overlay was up runs now.
    if (badgeRecheckQueued) { badgeRecheckQueued = false; checkCloneUpdates(); }
  }
}

// --- Toast (replaces alert for validation / errors) ---
let toastTimer = null;
function toast(message) {
  const el = $("toast");
  const text = String(message || "").slice(0, 700);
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
  return lines.slice(-60).map(l => {
    const text = String(l);
    return text.length > 300 ? text.slice(0, 100) + "…" + text.slice(-197) : text;
  });
}
let currentLogClone = null;
function showCloneLog(c) {
  currentLogClone = c;
  const saveBtn = $("log-save-rule");
  if (saveBtn) {
    const canSave = !!(c.originalPackage && c.options);
    saveBtn.hidden = !canSave;
    if (canSave) saveBtn.textContent = "Save options as rule for " + c.originalPackage;
  }
  $("log-title").textContent = "Clone log — " + c.name + " #" + c.number;
  $("log-body").textContent = ((c.lastFailure
      ? ["Last failure: " + c.lastFailure] : []).concat(c.log || []).length)
    ? (c.lastFailure ? ["Last failure: " + c.lastFailure] : [])
        .concat(c.log || []).join("\n")
    : "No log recorded for this clone. Logs are saved for clones created or updated with EchoApp 0.13.0 and newer.";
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
const INSTALL_OPENED_NOTE = "Installer opened - confirm the installation "
  + "in the system installer. If you cancel, use Install on the Cloned "
  + "screen to try again; nothing is counted as installed yet.";

function go(screen) {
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
  if (screen === "clones") { try { renderClones(); } catch (e) { /* keep nav working */ } checkCloneUpdates(); }
  if (screen === "apps" && typeof loadApps === "function") loadApps(false);
}
document.querySelectorAll("[data-go]").forEach(el => el.addEventListener("click", () => { if (!busy) go(el.dataset.go); }));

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
let editingRuleId = null;
let editingRuleExtra = null;
let bundledRulesCache = null;
let userRulesCacheKey = null;
let userRulesCache = [];
let sourceDrawables = [];
let drawableReplacementMap = {};
let splashImageDataUri = null;
let selectedPermissions = new Set();
let sourcePermissions = [];
let keyFingerprint = "";
let keyHasExportable = false;
let showBundledRules = false;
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
    banner.textContent = "Editing existing clone echo" + state.record.number
      + " — this updates it in place (same package, same signing key). "
      + "Version stays " + (v.versionName || "-")
      + (v.versionCode > 0 ? " (" + v.versionCode + ")" : "")
      + " unless you change Version name/code in Clone Options.";
    if (fab) { fab.setAttribute("aria-label", "Update existing clone");
      fab.title = "Update existing clone"; }
  } else if (state.kind === "mismatch") {
    banner.hidden = false;
    banner.textContent = "Package " + state.record.pkg
      + " already belongs to a clone of "
      + (state.record.originalPackage || "another app")
      + ". Pick another clone number or package name.";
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
    const result = await withLoading("Opening file picker…", "Choose an APK file to clone.", async () => {
      const r = await bridgeCall("pickApk");
      if (!r.ok) { $("create-status").textContent = friendlyError(r.error); toast(friendlyError(r.error)); return; }
      setLoading("Reading APK…", "Checking package, version, and size.");
      applyPicked(r);
    });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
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
  if (!picked) { showCreateError("Pick an APK file or an installed app first.", "pick-apk"); return; }
  if (!name) { showCreateError("Enter a clone name first.", "clone-name"); return; }
  if (name.length > 100) {
    showCreateError("Clone name is too long (100 characters max). Shorten it; the launcher label is exactly this name.", "clone-name");
    return;
  }
  const num = cloneNumber;
  const newPkg = $("pkg-preview").value.trim();
  if (!PKG_RE.test(newPkg)) { showCreateError("New package name is not valid (e.g. com.example.app.echo1).", "pkg-preview"); return; }
  if (picked && newPkg === picked.packageName) { showCreateError("New package name must differ from the original.", "pkg-preview"); return; }
  const editState = existingCloneForPackage(load(), newPkg, picked.packageName);
  if (editState.kind === "mismatch") {
    showCreateError("Package " + newPkg + " already belongs to a clone of "
      + (editState.record.originalPackage || "another app")
      + ". Pick another clone number or package name.", "clone-number-value");
    return;
  }
  const editRecord = editState.kind === "edit" ? editState.record : null;
  const advancedError = validateAdvancedOptions();
  if (advancedError.message) {
    $("hex-note").textContent = advancedError.message;
    showCreateError(advancedError.message, advancedError.fieldId);
    return;
  }
  if (!(await preflightCreate())) return;
  const btn = $("create-clone");
  btn.disabled = true;
  let learnOffer = null;   // {packageName, options} after a successful build
  let failureOffer = null; // {packageName, error, options} after a known failure
  try {
    const result = await withLoading(
      editRecord ? "Updating existing clone…" : "Creating clone…",
      "Renaming package to " + newPkg + "…",
      async () => {
        // Warn (but allow) if the package is installed without a record:
        // installing over it only works with the same signing key.
        try {
          const names = editRecord ? { ok: false }
            : await bridgeCall("installedPackageNames");
          if (names.ok && names.packages && names.packages.includes(newPkg)) {
            toast(newPkg + " is already installed. The clone can only install over it if it was signed with the same key.");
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
        const r = await bridgeCall("createClone", name, num, newPkg, JSON.stringify(buildOptions));
        if (!r.ok) {
          persistLastFailure(newPkg, friendlyError(r.error));
          $("create-status").textContent = friendlyError(r.error)
            + " (saved as last failure; see Settings/storage if space is low)";
          toast(friendlyError(r.error));
          failureOffer = { packageName: picked.packageName, error: r.error, options };
          return;
        }
        clearLastFailure(newPkg);
        invalidateIconCache(newPkg);
        learnOffer = { packageName: r.originalPackage || picked.packageName, options };
        const ruleLogLine = options.ruleId
          ? ["Compatibility rule applied: " + (options.ruleName || options.ruleId)
             + " (" + options.ruleId + "). Manual changes override the rule."]
          : [];
        const engineLog = Array.isArray(r.log) ? r.log : [];
        const editLogLine = editRecord ? [
          "Editing existing clone echo" + editRecord.number
            + " in place (" + newPkg + "); same package and signing key, "
            + "installs over the existing clone.",
          versionDecision && versionDecision.preserved
            ? "Version preserved: " + (versionDecision.existing.versionName || "-")
              + " (" + versionDecision.existing.versionCode + ")"
              + ((r.sourceVersionCode != null ? r.sourceVersionCode : picked.versionCode)
                  !== versionDecision.existing.versionCode
                ? "; source is version "
                  + (r.sourceVersionName || picked.versionName || "-") + " ("
                  + (r.sourceVersionCode != null ? r.sourceVersionCode : picked.versionCode)
                  + "), kept the existing clone version for this edit."
                : ".")
            : "Version set from the explicit Version name/code fields."
        ] : [];
        const fullLog = editLogLine.concat(
          engineLog.some(l => String(l).includes("Compatibility rule"))
            ? engineLog : ruleLogLine.concat(engineLog));
        const list = load();
        if (editRecord) {
          const fresh = list.find(c => c.pkg === newPkg) || editRecord;
          upsertRecord(list, mergeEditedRecord(fresh, {
            name, label: r.label, path: r.path,
            paths: r.paths || [r.path], splitCount: r.splitCount || 0,
            sizeBytes: r.sizeBytes, status: "created",
            updated: new Date().toISOString(),
            splitNames: picked.splitNames || fresh.splitNames || [],
            signerFingerprint: keyFingerprint || fresh.signerFingerprint,
            incomplete: false,
            options,
            log: capLog((fresh.log || []).concat(
              ["— Edit " + new Date().toLocaleString() + " —"], fullLog))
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
            signerFingerprint: keyFingerprint || undefined,
            options,
            log: capLog(fullLog)
          });
        }
        // Saving must never block the installer: the clone APK already exists.
        const saved = save(list);
        const saveNote = saved ? saveWarningText(r.packageName)
          : " Warning: the clone record could not be saved (storage full). The APK was still built; free space and recreate to keep a record.";
        if (r.warnings && r.warnings.length) toast(r.warnings.join(" "));
        $("create-status").textContent = (editRecord ? "Clone updated. " : "Clone created. ") + "Opening installer…" + saveNote;
        setLoading("Opening installer…", r.splitCount
          ? "Installing base + " + r.splitCount + " split parts together. Confirm the installation to finish."
          : "Confirm the installation to finish.",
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
          toast((editRecord ? "Clone updated. " : "Clone created. ") + INSTALL_OPENED_NOTE);
          badgeRecheckQueued = true;
        } else {
          $("create-status").textContent = (editRecord ? "Clone updated and installed." : "Clone created and installed.") + saveNote;
          toast((editRecord ? "Clone updated and installed." : "Clone created and installed.") + saveNote);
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
        "Renaming package to " + newPkg + "…",
        "Rewriting manifest and resources…",
        "Re-signing with your local key…",
        "Almost done — finalizing the clone APK…"
      ]
    );
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
    else if (failureOffer) {
      await offerFailureRule(failureOffer.packageName, failureOffer.error, failureOffer.options);
    } else if (learnOffer) {
      await offerSaveRule(learnOffer.packageName, learnOffer.options);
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
  if (!c.originalPackage || !c.options || !(c.sourceVersionCode > 0)) {
    return { updatable: false, reason: "Created before update support — recreate it once to enable one-tap updates." };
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
  const records = load();
  const originals = [...new Set(records.map(c => c.originalPackage).filter(Boolean))];
  // Also ask about clones with a pending update or an unconfirmed
  // single-APK installer, to prove the install landed before their
  // recorded source version/status is raised (see updateOneClone).
  const pendingPkgs = records
    .filter(c => c.pendingSourceVersionCode > 0 || c.status === "installer opened")
    .map(c => c.pkg);
  const query = [...new Set(originals.concat(pendingPkgs))];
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
async function updateOneClone(c) {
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
  const sel = await bridgeCall("selectInstalledApp", c.originalPackage);
  if (!sel.ok) return { ok: false, error: sel.error };
  const options = Object.assign({}, c.options);
  if (options.iconBadgeNumber > 0) options.iconBadgeNumber = c.number;
  const warnings = [];
  if (sel.warnings && sel.warnings.length) warnings.push(...sel.warnings);
  if (Array.isArray(options.strippedImages) && options.strippedImages.length) {
    warnings.push("Stored " + options.strippedImages.join(", ")
      + " was too large to keep, so the original image is used in this update.");
  }
  const r = await bridgeCall("createClone", c.name, c.number, c.pkg, JSON.stringify(options));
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
    delete rec.lastFailure;
    clearLastFailure(c.pkg);
    invalidateIconCache(c.pkg);
    rec.log = capLog((rec.log || []).concat(
      ["— Update " + new Date().toLocaleString() + " —"],
      (options.ruleId
      && !(r.log || []).some(l => String(l).includes("Compatibility rule"))
      ? ["Compatibility rule applied: " + (options.ruleName || options.ruleId)
         + " (" + options.ruleId + ")."] : []).concat(r.log || [])));
    if (!save(list)) warnings.push("The clone record could not be saved (storage full).");
    else if (saveWarningText(c.pkg)) warnings.push(saveWarningText(c.pkg).trim());
  }
  const inst = await bridgeCall("installClone", JSON.stringify(r.paths || [r.path]));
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
  if (!(await ensureInstallPermission())) return;
  try {
    await refreshKeyStatus();
    const fps = [...new Set(records
      .map(c => c.signerFingerprint).filter(Boolean))];
    if (keyFingerprint && fps.some(fp => normalizeFingerprint(fp) !== normalizeFingerprint(keyFingerprint))) {
      const choice = await choiceDialog("Different signing key",
        "Some clones were signed with a different key than the current one. "
        + "Updating them will build clones that cannot install over the installed copies unless the original key is imported. Continue anyway?",
        [{ label: "Cancel", value: null },
         { label: "Continue", value: "yes", primary: true }]);
      if (choice !== "yes") return;
    }
    const info = await bridgeCall("storageInfo");
    const estimate = records.reduce(
      (sum, c) => sum + (c.sizeBytes || 0), 0) * 3 + 64 * 1048576;
    if (info.ok && info.freeBytes > 0 && info.freeBytes < estimate) {
      const choice = await choiceDialog("Low free storage",
        "Updating may need about " + Math.round(estimate / 1048576)
        + " MB free; about " + Math.round(info.freeBytes / 1048576)
        + " MB is free. Free space first?",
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
    showStopButton(total > 1);
    for (let i = 0; i < records.length; i++) {
      const c = records[i];
      setLoading("Updating " + (i + 1) + " of " + total + ": " + c.name + " #" + c.number,
        "Re-cloning from the installed original, then opening the installer. Confirm each installation.",
        { pct: i / total * 100,
          label: "Clone " + (i + 1) + "/" + total + " · " + Math.round(i / total * 100) + "%" });
      try {
        const r = await updateOneClone(c);
        if (r.warnings) warnings.push(...r.warnings);
        if (r.ok) {
          done++;
        } else if (r.opened) {
          // Installer is waiting for the user. Stop the batch here
          // instead of stacking more installers / counting this as
          // updated; remaining clones keep their update badge.
          opened++;
          notAttempted = total - i - 1;
          break;
        } else {
          failures.push(c.name + " #" + c.number + ": " + friendlyError(r.error));
          persistLastFailure(c.pkg, friendlyError(r.error));
        }
      } catch (e) {
        failures.push(c.name + " #" + c.number + ": " + friendlyError(e));
        persistLastFailure(c.pkg, friendlyError(e));
      }
      if (stopAfterCurrent && i < records.length - 1) {
        notAttempted = records.length - i - 1;
        break;
      }
    }
  });
  if (result && result.skipped) {
    toast("Another process is running. Please wait for it to finish.");
    badgeRecheckQueued = true;
    return;
  }
  // Updating swapped the bridge source to the last updated original
  // (selectInstalledApp), exactly like bulk cloning. Clear the
  // Create screen so it cannot clone that original by mistake with
  // the previous source's label/package/options still showing.
  clearCreateSource("Clone update finished. Pick a source to create another clone.");
  await checkCloneUpdates();
  const warnText = warnings.length ? " " + warnings.join(" ") : "";
  if (opened) {
    toast("Updated " + done + " of " + total + " confirmed. "
      + INSTALL_OPENED_NOTE
      + (notAttempted
        ? " " + notAttempted + " clone(s) were not attempted yet; "
          + "run Update again after confirming."
        : " The update badge clears once the install is confirmed.")
      + (failures.length ? " Failed: " + failures.join(" ") : "")
      + warnText);
  } else if (failures.length) {
    toast("Updated " + done + " of " + total + ". Failed: " + failures.join(" ") + warnText);
  } else {
    toast("All " + total + " clone" + (total === 1 ? "" : "s") + " updated." + warnText);
  }
  showResultSummary("Update result",
    "Confirmed " + done + " of " + total + "."
    + (opened ? " Installer opened for 1 (not confirmed yet)." : "")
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
  $("opt-version-name").value = o.versionName || "";
  $("opt-version-code").value = o.versionCode > 0 ? String(o.versionCode) : "";
  $("opt-orientation").value = String(
    o.orientation != null ? o.orientation : -2);
  $("opt-debuggable").value = o.debuggable == null ? "" : String(o.debuggable);
  $("opt-hide-launcher").checked = !!o.hideFromLauncher;
  [["opt-allow-backup", o.allowBackup], ["opt-large-heap", o.largeHeap],
   ["opt-cleartext", o.usesCleartextTraffic],
   ["opt-resizeable", o.resizeableActivity],
   ["opt-hw-accel", o.hardwareAccelerated], ["opt-rtl", o.supportsRtl],
   ["opt-extract-libs", o.extractNativeLibs],
   ["opt-exclude-recents", o.excludeFromRecents]]
    .forEach(([id, v]) => setTriState(id, v == null ? null : !!v));
  if (o.nativeHooksMode) setNativeHooks(o.nativeHooksMode);
  $("opt-merge-splits").checked = !!o.mergeSplits;
  $("opt-slim-clone").checked = !!o.slimClone;
  $("opt-shortcut-alias").checked = !!o.shortcutAlias;
  $("opt-min-sdk").value = o.minSdkOverride > 0 ? String(o.minSdkOverride) : "";
  $("opt-target-sdk").value = o.targetSdkOverride > 0
    ? String(o.targetSdkOverride) : "";
  $("opt-theme-style").value = o.themeStyle || "";
  $("opt-remove-deeplinks").checked = !!o.removeDeepLinkFilters;
  $("opt-intent-scheme").value = o.intentScheme || "";
  $("opt-intent-host").value = o.intentHost || "";
  const removedFilters = new Set(o.removeIntentFilters || []);
  document.querySelectorAll("#filter-list input").forEach(cb => {
    cb.checked = removedFilters.has(cb.value);
  });
  const hex = (o.hexReplacements || [])[0];
  $("opt-hex-entry").value = hex ? (hex.entry || "") : "";
  $("opt-hex-find").value = hex ? (hex.find || "") : "";
  $("opt-hex-replace").value = hex ? (hex.replace || "") : "";
  $("opt-splash-color-enabled").checked = o.splashColorRgb >= 0
    && o.splashColorRgb != null;
  if (o.splashColorRgb >= 0) {
    $("opt-splash-color").value = "#"
      + Number(o.splashColorRgb).toString(16).padStart(6, "0").slice(-6);
  }
  splashImageDataUri = o.splashImageDataUri || null;
  $("reset-splash").hidden = !splashImageDataUri;
  if (o.forceLocale
      && [...$("opt-force-locale").options].some(x => x.value === o.forceLocale)) {
    $("opt-force-locale").value = o.forceLocale;
  }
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
      $("icon-note").textContent = "Using your picked image as the clone icon.";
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
  if (bootReceiversOff) {
    $("comp-boot").textContent = "Boot receivers will be disabled (tap to undo)";
  }
  colorEditsMap = Object.assign({}, o.colorEdits || {});
  stringEditsMap = Object.assign({}, o.stringEdits || {});
  if (sourceColors.length || sourceStrings.length) {
    renderResources(sourceColors, sourceStrings, sourceMeta);
  }
  drawableReplacementMap = Object.assign({}, o.drawableReplacements || {});
  if (sourceDrawables.length) renderDrawableRows();
  drawIconPreview();
  updateVectorWarning();
  updateContextualOptions();
  updateOptionsSummary();
}

// Cloned Apps > Edit: open Create prefilled for in-place update.
async function editClone(c) {
  if (!c.originalPackage) {
    toast("This record does not know its original app, so it cannot be "
      + "edited automatically. Pick the original on Create and step to "
      + "echo" + c.number + " to update it in place.");
    return;
  }
  try {
    const result = await withLoading("Preparing " + c.name + "…",
      "Loading the original app and this clone's saved options.",
      async () => {
        const r = await bridgeCall("selectInstalledApp", c.originalPackage);
        if (!r.ok) { toast(friendlyError(r.error)); return; }
        applyPicked(r);
        editingClonePkg = c.pkg;
        $("clone-name").value = c.name || "";
        pkgEdited = c.pkg !== echoPackage(c.originalPackage, c.number);
        $("pkg-reset-auto").hidden = !pkgEdited;
        setCloneNumber(c.number);
        $("pkg-preview").value = c.pkg;
        applySavedOptions(c.options || {});
        $("num-hint").textContent = "Editing echo" + c.number
          + " in place. Step to a free number to create a separate clone instead.";
        $("create-status").textContent = "Editing existing clone echo"
          + c.number + ". Change the icon or options, then tap the "
          + "round button to update it in place.";
        updateEditBanner();
        go("create");
      });
    if (result && result.skipped) {
      toast("Another process is running. Please wait for it to finish.");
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
    if (c.incomplete) {
      const pill = document.createElement("span");
      pill.className = "update-pill";
      pill.textContent = "Incomplete — part missing, rebuild needed";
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
    li.appendChild(top);
    const actions = document.createElement("div");
    actions.className = "clone-actions";
    if (info.available) {
      const upd = document.createElement("button");
      upd.className = "update-btn";
      upd.textContent = "Update";
      upd.setAttribute("aria-label", "Update " + c.name + " #" + c.number + " (" + c.pkg + ")");
      upd.addEventListener("click", () => updateClones([c]));
      actions.appendChild(upd);
    }
    if (!c.path || c.incomplete) {
      const rebuild = document.createElement("button");
      rebuild.className = "update-btn";
      rebuild.textContent = "Rebuild";
      rebuild.setAttribute("aria-label", "Rebuild " + c.name + " #" + c.number + " (" + c.pkg + ")");
      rebuild.addEventListener("click", () => rebuildClone(c));
      actions.appendChild(rebuild);
    }
    if (c.path && !c.incomplete) {
      const install = document.createElement("button");
      install.textContent = "Install";
      install.setAttribute("aria-label", "Install " + c.name + " #" + c.number + " (" + c.pkg + ")");
      install.addEventListener("click", async () => {
        install.disabled = true;
        try {
          const result = await withLoading("Opening installer…", "Installing " + c.name + " #" + c.number + ".", async () => {
            const openedAt = Date.now();
            const r = await bridgeCall("installClone", JSON.stringify(c.paths || [c.path]));
            if (!r.ok) {
              persistLastFailure(c.pkg, friendlyError(r.error));
              toast(friendlyError(r.error));
            } else if (installOpenedOnly(r)) {
              const l = load();
              const rec = l.find(x => x.pkg === c.pkg);
              if (rec && !(rec.pendingSourceVersionCode > 0)) {
                rec.status = "installer opened";
                rec.installOpenedAt = openedAt;
                save(l);
              } else if (rec) {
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
          if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
        } catch (e) {
          persistLastFailure(c.pkg, friendlyError(e));
          toast(friendlyError(e));
        }
        finally { install.disabled = false; }
      });
      actions.appendChild(install);
    }
    const editBtn = document.createElement("button");
    editBtn.textContent = "Edit";
    editBtn.setAttribute("aria-label",
      "Edit " + c.name + " #" + c.number + " (" + c.pkg + ") in place");
    editBtn.addEventListener("click", () => editClone(c));
    actions.appendChild(editBtn);
    const logBtn = document.createElement("button");
    logBtn.textContent = "Log";
    logBtn.setAttribute("aria-label", "Log for " + c.name + " #" + c.number + " (" + c.pkg + ")");
    logBtn.addEventListener("click", () => showCloneLog(c));
    actions.appendChild(logBtn);
    const dataBtn = document.createElement("button");
    dataBtn.textContent = "Data";
    dataBtn.setAttribute("aria-label", "Data for " + c.name + " #" + c.number + " (" + c.pkg + ")");
    dataBtn.addEventListener("click", () => cloneDataDialog(c));
    actions.appendChild(dataBtn);
    const del = document.createElement("button");
    del.className = "danger";
    del.textContent = "Delete";
    del.setAttribute("aria-label", "Delete " + c.name + " #" + c.number + " (" + c.pkg + ")");
    del.addEventListener("click", async () => {
      if (busy) return;
      const choice = await choiceDialog("Delete clone record?",
        "Delete the record for " + c.name + " #" + c.number + " (" + c.pkg + ")? "
        + "EchoApp will no longer track or update it. The installed clone "
        + "itself is not uninstalled either way. You can also delete the "
        + "clone APK files EchoApp manages (including imported bundle "
        + "files) to free storage.",
        [{ label: "Cancel", value: null },
         { label: "Delete record only", value: "record" },
         { label: "Delete record + APK files", value: "files", danger: true }]);
      if ((choice !== "record" && choice !== "files") || busy) return;
      const l = load();
      const idx = l.findIndex(x => x.pkg === c.pkg);
      if (idx < 0) { renderClones(); return; }
      const removed = l[idx];
      l.splice(idx, 1);
      if (!save(l)) { toast("Could not save the deletion (storage full). The record is still there."); renderClones(); return; }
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
            "Removing EchoApp-managed APK files for " + removed.pkg + ".",
            async () => bridgeCall("deleteCloneFiles",
              JSON.stringify(orphanPaths), samePkgLeft ? "" : removed.pkg));
          const r = cleanup && cleanup.skipped
            ? { ok: false, error: "another process is running" } : cleanup;
          fileNote = r.ok
            ? " Deleted " + (r.deleted || 0) + " managed APK file(s)."
            : " Record deleted, but APK file cleanup failed: " + r.error;
        } catch (e) {
          fileNote = " Record deleted, but APK file cleanup failed: " + e.message;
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
const iconCacheJs = new Map(); // access-order LRU, cap 120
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
  $("opt-version-name").value = "";
  $("opt-version-code").value = "";
  $("opt-orientation").value = "-2";
  $("opt-debuggable").value = "";
  $("opt-hide-launcher").checked = false;
  ["opt-allow-backup", "opt-large-heap", "opt-cleartext", "opt-resizeable",
   "opt-hw-accel", "opt-rtl", "opt-extract-libs", "opt-exclude-recents"]
    .forEach(id => { $(id).value = ""; });
  $("opt-merge-splits").checked = false;
  $("opt-slim-clone").checked = false;
  $("opt-shortcut-alias").checked = false;
  $("opt-min-sdk").value = "";
  $("opt-target-sdk").value = "";
  $("opt-theme-style").value = "";
  $("opt-hex-entry").value = "";
  $("opt-hex-find").value = "";
  $("opt-hex-replace").value = "";
  $("hex-note").textContent = "";
  $("opt-remove-deeplinks").checked = false;
  $("opt-intent-scheme").value = "";
  $("opt-intent-host").value = "";
  $("opt-splash-color-enabled").checked = false;
  $("opt-splash-color").value = "#111827";
  splashImageDataUri = null;
  $("reset-splash").hidden = true;
  $("opt-force-locale").value = "";
  $("icon-badge").checked = false;
  $("icon-gray").checked = false;
  $("icon-flip").checked = false;
  $("icon-rotate").value = "0";
  $("icon-rotate-value").textContent = "0°";
  if (typeof setTint === "function") setTint(null);
  $("comp-search").value = "";
  $("string-search").value = "";
  $("drawable-search").value = "";
  if ($("perm-search")) $("perm-search").value = "";
  if ($("color-search")) $("color-search").value = "";
  selectedComponents.clear();
  stringEditsMap = {};
  colorEditsMap = {};
  bootReceiversOff = false;
  $("comp-boot").textContent = "Disable boot receivers";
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
  $("num-hint").textContent = "Next free number is picked automatically.";
  resetCreateOptions();
  renderPermissions([]);
  $("perm-list").innerHTML = '<p class="hint">Pick a source app to list its permissions.</p>';
  sourceComponents = [];
  $("comp-list").innerHTML = '<p class="hint">Pick a source app to list its components.</p>';
  $("filter-list").innerHTML = '<p class="hint">Pick a source app to list its intent filters.</p>';
  sourceColors = [];
  sourceStrings = [];
  $("color-list").innerHTML = "";
  $("string-list").innerHTML = '<p class="hint">Pick a source app to list its strings.</p>';
  $("resource-note").textContent = "Pick a source app to edit its color and string resources. Only simple resources can be changed; anything else is skipped with a warning in the clone log.";
  sourceDrawables = [];
  drawableReplacementMap = {};
  $("drawable-list").innerHTML = '<p class="hint">Pick a source app to list its drawables.</p>';
  $("drawable-note").textContent = "Replace drawable PNG/WebP images (banners, splash art, backgrounds) with a picked image, resized to each entry. Launcher icons are handled in the Icon section.";
  $("opt-force-locale").innerHTML = '<option value="">Keep device language</option>';
  $("locale-note").textContent = "Pick a source app to list its languages. Forcing repoints string resources to that language; apps with their own language picker may ignore it.";
  $("splash-note").textContent = "Patch the splash / window-background drawable or color when the app has one. No activity is injected, so apps without a patchable splash stay unchanged.";
  setSourceIcon(null, null);
  sourceMeta = null;
  clearAppliedRule();
  updateVectorWarning();
  $("icon-note").textContent = "Pick a source app to preview its icon.";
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
      ? "Split app — base + " + r.splitCount + " split part" + (r.splitCount === 1 ? "" : "s")
        + " will be cloned and installed together."
      : "Clone source ready.");
  if (sourceWarnings.length) toast(sourceWarnings.join(" "));
  pkgEdited = false;
  preview();
  autoCloneNumber(r.packageName).then(n => {
    if (gen !== sourceGen) return; // a newer source was picked meanwhile
    if (editingClonePkg) return; // Edit prefill chose the number
    if (n > MAX_CLONE_NUMBER) {
      setCloneNumber(MAX_CLONE_NUMBER);
      $("num-hint").textContent = "All echo numbers up to " + MAX_CLONE_NUMBER
        + " are used. Edit the package name manually or delete an old clone.";
      return;
    }
    setCloneNumber(n);
    $("num-hint").textContent = n > 1
      ? "echo1" + (n > 2 ? "–echo" + (n - 1) : "") + " already used, so echo" + n
        + " is next. Step back to an existing number to edit that clone in place."
      : "Next free number is picked automatically.";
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
    $("create-status").textContent += " Some app details could not be read"
      + (r.metadataWarning ? " (" + r.metadataWarning + ")" : "")
      + "; clone options may be incomplete.";
  }
  $("options-source-note").textContent =
    "Options were reset for this source. Manual changes switch the preset to Custom.";
  updateOptionsEnabled();
  updateContextualOptions();
  updateOptionsSummary();
}

// Loading the installed-apps list (first open + Reload). Cached revisits and
// search filtering are instant and intentionally show no overlay.
let appsStale = false;
let loadAppsRetryTimer = null;
async function loadApps(force) {
  if (loadAppsRetryTimer) { clearInterval(loadAppsRetryTimer); loadAppsRetryTimer = null; }
  if (installedApps && !force) { renderApps(); return; }
  const btn = $("apps-reload");
  btn.disabled = true;
  try {
    const result = await withLoading("Loading installed apps…", "Reading non-system apps on this device.", async () => {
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
      toast("Could not reload the apps list. Showing the previous list, which may be out of date.");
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
    `${list.length} non-system apps` + (q ? ` matching "${q}"` : "") + ". Tap one to create a clone."
    + (appsStale ? " (Previous list — reload failed, may be out of date.)" : "");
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
      split.textContent = "Split app — " + (a.splitCount + 1) + " parts cloned together";
      meta.appendChild(split);
    }
    const chevron = document.createElement("span");
    chevron.className = "chevron";
    chevron.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="m9 6 6 6-6 6"/></svg>';
    li.append(iconBox, meta, chevron);
    li.tabIndex = 0;
    li.setAttribute("role", "button");
    li.setAttribute("aria-label", "Clone " + a.label + ", " + a.packageName);
    li.addEventListener("click", () => selectApp(a));
    li.addEventListener("keydown", e => {
      if (e.key === "Enter" || e.key === " ") { e.preventDefault(); selectApp(a); }
    });
    fragment.appendChild(li);
    // Load the first screenful directly (observer alone proved
    // unreliable in the device WebView: letter placeholders stayed);
    // the observer handles the rest as the user scrolls, and without
    // an observer every icon loads through the capped queue.
    if (!iconObserver || i < 24) loadIcon(iconBox);
    else iconObserver.observe(iconBox);
  });
  ul.appendChild(fragment);
}

// Per-icon loading: shimmer placeholder only, never the overlay.
async function loadIcon(box, attempt) {
  const pkg = box.dataset.pkg;
  const cacheKey = box.dataset.cacheKey || pkg;
  if (box.dataset.iconLoaded === "1") return;
  try {
    let uri = iconCacheJs.get(cacheKey);
    if (uri) {
      iconCacheJs.delete(cacheKey);
      iconCacheJs.set(cacheKey, uri); // LRU touch
    } else {
      const r = await queueIconLoad(() => bridgeCall("getAppIcon", pkg));
      if (!r.ok || !r.icon || !String(r.icon).startsWith("data:image/")) {
        throw new Error((r && r.error) || "Icon unavailable.");
      }
      uri = r.icon;
      iconCacheJs.set(cacheKey, uri);
      while (iconCacheJs.size > 120) {
        iconCacheJs.delete(iconCacheJs.keys().next().value);
      }
    }
    if (!box.isConnected) return; // list was re-rendered meanwhile
    const img = document.createElement("img");
    img.alt = "";
    img.src = uri;
    box.textContent = "";
    box.appendChild(img);
    box.dataset.iconLoaded = "1";
    box.classList.remove("loading");
  } catch (e) {
    // One retry: a transient bridge/queue failure must not leave a
    // permanent letter placeholder for a visible app.
    if (!attempt && box.isConnected) {
      setTimeout(() => { if (box.isConnected) loadIcon(box, 1); }, 900);
    } else {
      box.classList.remove("loading"); /* initial letter stays visible */
    }
  }
}

// Preparing a selected installed app (copies its base APK locally).
async function selectApp(a) {
  if (a.archived || a.enabled === false) {
    const choice = await choiceDialog(a.archived ? "Archived app" : "Disabled app",
      a.label + " is " + (a.archived ? "archived" : "disabled")
      + ". Its APK may be unavailable or incomplete. Try anyway?",
      [{ label: "Cancel", value: null },
       { label: "Try anyway", value: "yes", primary: true }]);
    if (choice !== "yes") return;
  }
  try {
    const result = await withLoading("Preparing " + a.label + "…", a.splitCount
        ? "Copying base + " + a.splitCount + " split parts into EchoApp storage."
        : "Copying its APK into EchoApp storage.", async () => {
      const r = await bridgeCall("selectInstalledApp", a.packageName);
      if (!r.ok) { $("apps-status").textContent = friendlyError(r.error); toast(friendlyError(r.error)); return; }
      applyPicked(r);
      go("create");
    });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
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

// --- Settings toggles (stage 6, Concept D) ---
// Dark mode switches to a simple flat dark variant of Concept D; the
// show-hints toggle hides hint notes. Both persist locally.
const THEME_KEY = "echoapp-theme";
const NOTES_KEY = "localclone-prototype-notes";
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
  if ($("opt-theme")) $("opt-theme").value = choice;
  const notes = safeGet(NOTES_KEY) !== "0";
  document.body.classList.toggle("hide-notes", !notes);
  document.documentElement.classList.toggle("hide-notes", !notes);
  $("opt-notice").checked = notes;
}
$("opt-theme").addEventListener("change", () => {
  safeSet(THEME_KEY, $("opt-theme").value);
  applySettings();
});
if (window.matchMedia) {
  const mq = window.matchMedia("(prefers-color-scheme: dark)");
  if (mq.addEventListener) mq.addEventListener("change", applySettings);
}
$("opt-notice").addEventListener("change", () => {
  safeSet(NOTES_KEY, $("opt-notice").checked ? "1" : "0");
  applySettings();
});
try { applySettings(); } catch (e) { /* init must not stop script */ }

// --- In-app update (0.26.1): GitHub Releases, user-tapped only ---
// Cloning stays local; the native bridge makes the only network
// calls in EchoApp, only from these two buttons. The pure helpers
// below mirror the native UpdateLogic validation (fixed repo,
// https GitHub URLs, exact asset names); native re-checks every
// value and verifies the SHA-256 before opening the installer.
const UPDATE_INFO = {
  currentVersion: "0.26.3",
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
    "Contacting GitHub…", async () => {
      let r;
      try {
        r = await bridgeCall("checkForUpdate");
      } catch (e) {
        setUpdateUiState("error", String(e && e.message || "").includes(
          "Native bridge unavailable")
          ? "Update check needs the Android app."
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
            ? " Note: this is the debug build; the release update"
              + " has a different signature, so Android will refuse"
              + " to install it over this build."
            : ""));
      } else if (cmp !== null && cmp > 0) {
        updateState = null;
        setUpdateNotes(r.notes);
        setUpdateUiState("no-file", "Update " + r.latestVersion
          + " is out, but no installable file was found.");
      } else {
        updateState = null;
        setUpdateNotes("");
        setUpdateUiState("up-to-date", "You're up to date ("
          + UPDATE_INFO.currentVersion + ").");
      }
    });
  if (result && result.skipped) {
    setUpdateUiState("idle", "Not checked yet.");
    toast("Another operation is running.");
  }
}
async function downloadAppUpdate() {
  if (!updateState) return;
  const state = updateState;
  const result = await withLoading("Downloading update",
    "Downloading from GitHub…", async () => {
      let r;
      try {
        r = await bridgeCall("downloadUpdate", state.apk.name,
          state.apk.url, state.sums.url, state.apk.size || 0);
      } catch (e) {
        renderUpdateInfo("Download failed. Try again.");
        return;
      }
      if (r && r.ok && r.installerOpened) {
        renderUpdateInfo("Installer opened. Confirm to finish updating.");
        toast("Installer opened. Confirm to finish updating.");
      } else {
        renderUpdateInfo((r && r.error)
          || "Download failed. Try again.");
      }
    }, ["Downloading from GitHub…", "Verifying SHA-256…",
        "Opening installer…"]);
  if (result && result.skipped) toast("Another operation is running.");
}
try {
  setUpdateUiState("idle");
  $("update-check").addEventListener("click", checkForAppUpdate);
  $("update-download").addEventListener("click", downloadAppUpdate);
} catch (e) { /* settings card must not stop the app */ }


// --- Stage 7 clone options ---

function collectOptions(num) {
  const removePermissions = Array.from(selectedPermissions);
  const matchedRule = appliedRule && picked
    ? matchRule(picked.packageName, picked) : null;
  const ruleStillApplies = !!(matchedRule
    && matchedRule.id === appliedRule.id);
  const vc = parseInt($("opt-version-code").value, 10);
  const deb = $("opt-debuggable").value;
  return {
    versionName: $("opt-version-name").value.trim(),
    versionCode: Number.isFinite(vc) && vc > 0 ? vc : -1,
    orientation: parseInt($("opt-orientation").value, 10),
    removePermissions,
    debuggable: deb === "" ? null : deb === "true",
    hideFromLauncher: $("opt-hide-launcher").checked,
    allowBackup: triState("opt-allow-backup"),
    largeHeap: triState("opt-large-heap"),
    usesCleartextTraffic: triState("opt-cleartext"),
    resizeableActivity: triState("opt-resizeable"),
    hardwareAccelerated: triState("opt-hw-accel"),
    supportsRtl: triState("opt-rtl"),
    extractNativeLibs: triState("opt-extract-libs"),
    excludeFromRecents: triState("opt-exclude-recents"),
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
    removeIntentFilters: Array.from(
      document.querySelectorAll("#filter-list input:checked")).map(el => el.value),
    removeDeepLinkFilters: $("opt-remove-deeplinks").checked,
    intentScheme: $("opt-intent-scheme").value.trim(),
    intentHost: $("opt-intent-host").value.trim(),
    drawableReplacements: Object.assign({}, drawableReplacementMap),
    mergeSplits: $("opt-merge-splits").checked,
    ruleId: ruleStillApplies ? appliedRule.id : "",
    ruleName: ruleStillApplies ? appliedRule.name : "",
    slimClone: $("opt-slim-clone").checked,
    minSdkOverride: parseInt($("opt-min-sdk").value, 10) > 0
      ? parseInt($("opt-min-sdk").value, 10) : -1,
    targetSdkOverride: parseInt($("opt-target-sdk").value, 10) > 0
      ? parseInt($("opt-target-sdk").value, 10) : -1,
    themeStyle: $("opt-theme-style").value || "",
    shortcutAlias: $("opt-shortcut-alias").checked,
    hexReplacements: collectHexReplacements(),
    splashColorRgb: $("opt-splash-color-enabled").checked
      ? parseInt($("opt-splash-color").value.slice(1), 16) : -1,
    splashImageDataUri: splashImageDataUri || "",
    forceLocale: $("opt-force-locale").value || ""
  };
}

function triState(id) {
  const v = $(id).value;
  return v === "" ? null : v === "true";
}

// Checked components survive search filtering (hidden rows keep their state).

function renderComponents(comps) {
  sourceComponents = comps;
  const q = $("comp-search").value.trim().toLowerCase();
  const box = $("comp-list");
  box.innerHTML = "";
  const shown = comps.filter(c => !q
    || (c.type + " " + (c.name || "")).toLowerCase().includes(q));
  if (!shown.length) {
    box.innerHTML = '<p class="hint">No components match.</p>';
    return;
  }
  let rendered = 0;
  ["activity", "activity-alias", "service", "receiver", "provider"].forEach(type => {
    const groupAll = shown.filter(c => c.type === type);
    const group = groupAll.slice(0, Math.max(0, 200 - rendered));
    rendered += group.length;
    if (!group.length) return;
    const head = document.createElement("p");
    head.className = "hint comp-head";
    head.textContent = type + " (" + groupAll.length + ")"
      + (group.length < groupAll.length ? " — showing " + group.length + ", search to narrow" : "");
    box.appendChild(head);
    group.forEach(c => {
      const label = document.createElement("label");
      label.className = "perm-item";
      const cb = document.createElement("input");
      cb.type = "checkbox";
      cb.value = c.type + ":" + c.name;
      cb.checked = selectedComponents.has(cb.value);
      cb.setAttribute("aria-label", "Disable " + c.type + " " + (c.name || ""));
      cb.addEventListener("change", () => {
        if (cb.checked) selectedComponents.add(cb.value);
        else selectedComponents.delete(cb.value);
        // Keep disableBootReceivers in sync with the actual boot
        // checkboxes: unchecking one boot receiver must turn the
        // blanket option off (and checking them all turns it on).
        if (c.boot) syncBootReceiversFlag();
      });
      const text = document.createElement("span");
      text.textContent = (c.name || "(unnamed)")
        + (c.launcher ? "  [launcher]" : "") + (c.boot ? "  [boot]" : "");
      label.append(cb, text);
      box.appendChild(label);
    });
  });
}

function syncBootReceiversFlag() {
  const boot = sourceComponents.filter(c => c.boot);
  bootReceiversOff = boot.length > 0
    && boot.every(c => selectedComponents.has(c.type + ":" + c.name));
  $("comp-boot").textContent = bootReceiversOff
    ? "Boot receivers will be disabled (tap to undo)"
    : "Disable boot receivers";
}
$("comp-search").addEventListener("input",
  debounce(() => renderComponents(sourceComponents)));
$("comp-boot").addEventListener("click", () => {
  bootReceiversOff = !bootReceiversOff;
  $("comp-boot").textContent = bootReceiversOff
    ? "Boot receivers will be disabled (tap to undo)"
    : "Disable boot receivers";
  sourceComponents.forEach(c => {
    if (!c.boot) return;
    const key = c.type + ":" + c.name;
    if (bootReceiversOff) selectedComponents.add(key);
    else selectedComponents.delete(key);
  });
  document.querySelectorAll("#comp-list input").forEach(cb => {
    cb.checked = selectedComponents.has(cb.value);
  });
  markPresetCustom(); // button change: no "change" event fires for this
  toast(bootReceiversOff ? "Boot receivers will be disabled in the clone."
    : "Boot receivers kept.");
});

function renderPermissions(perms, keepSelection) {
  if (!keepSelection) {
    sourcePermissions = perms || [];
    selectedPermissions.clear();
  }
  const box = $("perm-list");
  box.innerHTML = "";
  if (!sourcePermissions.length) {
    box.innerHTML = '<p class="hint">This app declares no permissions.</p>';
    return;
  }
  const q = ($("perm-search") ? $("perm-search").value : "").trim().toLowerCase();
  const shownAll = sourcePermissions.filter(perm =>
    !q || perm.toLowerCase().includes(q));
  if (!shownAll.length) {
    box.innerHTML = '<p class="hint">No permissions match.</p>';
    return;
  }
  shownAll.slice(0, 200).forEach(perm => {
    const label = document.createElement("label");
    label.className = "perm-item";
    const cb = document.createElement("input");
    cb.type = "checkbox";
    cb.value = perm;
    cb.checked = selectedPermissions.has(perm);
    cb.setAttribute("aria-label", "Remove permission " + perm);
    cb.addEventListener("change", () => {
      if (cb.checked) selectedPermissions.add(perm);
      else selectedPermissions.delete(perm);
      updateOptionsSummary();
    });
    const text = document.createElement("span");
    text.textContent = perm;
    label.append(cb, text);
    box.appendChild(label);
  });
  if (shownAll.length > 200) {
    const more = document.createElement("p");
    more.className = "hint";
    more.textContent = "Showing 200 of " + shownAll.length
      + " permissions. Search to narrow down. "
      + selectedPermissions.size + " selected for removal.";
    box.appendChild(more);
  }
}

function defaultIconNote() {
  if (!picked) return "Pick a source app to preview its icon.";
  const meta = sourceMeta || picked;
  if (meta && meta.adaptiveIconCount > 0) {
    return "Adaptive icon: foreground/background parts are processed.";
  }
  if (meta && meta.iconEntryCount === 0 && !meta.webpIconCount
      && !meta.vectorIconCount) {
    return "No replaceable icon bitmap found — icon changes may not take effect.";
  }
  return "Preview updates as you change the icon options.";
}
function setSourceIcon(dataUri, meta, gen) {
  usePickedIcon = false;
  pickedIconImg = null;
  pickedIconDataUri = null;
  $("reset-icon").hidden = true;
  const note = $("icon-note");
  if (meta && meta.adaptiveIconCount > 0) {
    note.textContent = "Adaptive icon: foreground/background parts are processed"
      + (meta.vectorIconCount ? " (vector parts support tint/grayscale/rotate/flip; replace/badge work best-effort on vector parts; see the clone Log)" : "")
      + (meta.webpIconCount ? " (WebP parts included)" : "") + ".";
  } else if (meta && meta.iconEntryCount === 0 && !meta.webpIconCount && !meta.vectorIconCount) {
    note.textContent = "No replaceable icon bitmap found — icon changes may not take effect.";
  } else if (meta && meta.unprocessableIconCount > 0) {
    note.textContent = meta.iconEntryCount + " icon sizes can be changed; "
      + meta.unprocessableIconCount + " icon entries keep the original look.";
  } else {
    note.textContent = "Preview updates as you change the icon options.";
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
  octx.drawImage(img, 0, 0, size, size);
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

$("pick-icon").addEventListener("click", async () => {
  const btn = $("pick-icon");
  const gen = sourceGen;
  btn.disabled = true;
  try {
    const result = await withLoading("Opening image picker…", "Choose a replacement launcher icon.", async () => {
      const r = await bridgeCall("pickIcon");
      if (!r.ok) { toast(friendlyError(r.error)); return; }
      const uri = await downscaleDataUri(r.icon, 512);
      if (gen !== sourceGen) { toast("Source changed while picking; icon not applied."); return; }
      pickedIconDataUri = uri;
      const img = new Image();
      img.onload = () => {
        if (gen !== sourceGen) return;
        pickedIconImg = img;
        usePickedIcon = true;
        $("reset-icon").hidden = false;
        $("icon-note").textContent = "Using your picked image as the clone icon.";
        markPresetCustom();
        drawIconPreview();
        updateVectorWarning();
      };
      img.src = uri;
    });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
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
const PRESET_NOTES = {
  safe: "Safe: keeps every native library, permission and component. Best chance the clone runs like the original.",
  balanced: "Balanced: this device's native libraries only, everything else kept.",
  privacy: "Privacy: removes sensitive permissions, disables boot receivers, backup and cleartext off. Some features may stop working.",
  minimal: "Minimal: this device's native libraries only and boot receivers disabled, for a smaller, quieter clone.",
  custom: "Custom: your manual choices below."
};
const SENSITIVE_PERMISSIONS = [
  "CAMERA", "RECORD_AUDIO", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION",
  "READ_CONTACTS", "WRITE_CONTACTS", "READ_SMS", "SEND_SMS", "RECEIVE_SMS",
  "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "READ_MEDIA_IMAGES",
  "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO", "READ_PHONE_STATE", "CALL_PHONE",
  "BODY_SENSORS", "READ_CALENDAR", "WRITE_CALENDAR", "GET_ACCOUNTS",
  "ACCESS_BACKGROUND_LOCATION", "BLUETOOTH_CONNECT", "NEARBY_WIFI_DEVICES"
];
function setNativeHooks(mode) {
  document.querySelectorAll('input[name="native-hooks"]').forEach(el => {
    el.checked = el.value === mode;
  });
}
function setTriState(id, value) {
  $(id).value = value === null ? "" : String(value);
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
  document.querySelectorAll("#perm-list input:checked").forEach(el => { el.checked = false; }); selectedPermissions.clear();
  document.querySelectorAll("#comp-list input:checked").forEach(el => { el.checked = false; });
  selectedComponents.clear();
  bootReceiversOff = false;
  $("comp-boot").textContent = "Disable boot receivers";
  ["opt-allow-backup", "opt-large-heap", "opt-cleartext", "opt-resizeable",
   "opt-hw-accel", "opt-rtl", "opt-extract-libs", "opt-exclude-recents"]
    .forEach(id => setTriState(id, null));
  $("opt-orientation").value = "-2";
  $("opt-debuggable").value = "";
  $("opt-hide-launcher").checked = false;
  if (name === "safe") {
    setNativeHooks("full");
  } else if (name === "balanced") {
    setNativeHooks("essential");
  } else if (name === "minimal") {
    setNativeHooks("essential");
    bootReceiversOff = true;
    $("comp-boot").textContent = "Boot receivers will be disabled (tap to undo)";
    sourceComponents.forEach(c => { if (c.boot) selectedComponents.add(c.type + ":" + c.name); });
    document.querySelectorAll("#comp-list input").forEach(cb => {
      cb.checked = selectedComponents.has(cb.value);
    });
  } else if (name === "privacy") {
    setNativeHooks("essential");
    sourcePermissions.forEach(perm => {
      const short = perm.split(".").pop();
      if (SENSITIVE_PERMISSIONS.includes(short)) {
        selectedPermissions.add(perm);
      }
    });
    document.querySelectorAll("#perm-list input").forEach(cb => {
      cb.checked = selectedPermissions.has(cb.value);
    });
    bootReceiversOff = true;
    $("comp-boot").textContent = "Boot receivers will be disabled (tap to undo)";
    sourceComponents.forEach(c => { if (c.boot) selectedComponents.add(c.type + ":" + c.name); });
    document.querySelectorAll("#comp-list input").forEach(cb => {
      cb.checked = selectedComponents.has(cb.value);
    });
    setTriState("opt-allow-backup", false);
    setTriState("opt-cleartext", false);
    $("opt-debuggable").value = "false";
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
       "string-search", "comp-search", "drawable-search",
       "perm-search", "color-search", "clone-number-value"].includes(id)) {
    return;
  }
  if (e.target.closest && e.target.closest(".preset-row")) return;
  markPresetCustom();
});

// Resource color/string editing (stage 13). Originals kept for diffing;
// only changed values are sent to the engine.
// String edits survive search filtering (hidden rows keep their edits).
const HEX_COLOR_RE = /^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/;
function renderResources(colors, strings, meta) {
  sourceColors = colors;
  sourceStrings = strings;
  const note = $("resource-note");
  const colorBox = $("color-list");
  colorBox.innerHTML = "";
  const editableColors = colors.filter(c => HEX_COLOR_RE.test(String(c.value || "")));
  const skippedColors = colors.length - editableColors.length;
  if (!colors.length && !strings.length) {
    note.textContent = "No simple color or string resources found in this app.";
  } else {
    note.textContent = editableColors.length + " colors and " + strings.length + " strings can be edited"
      + (skippedColors ? " (" + skippedColors + " color value" + (skippedColors === 1 ? " is" : "s are")
          + " not a plain hex color and cannot be edited here)" : "")
      + ((meta && (meta.colorCount > colors.length || meta.stringCount > strings.length))
        ? " (showing the first " + colors.length + " colors and " + strings.length + " strings)"
        : "")
      + ". Changed values are applied to the clone; reset by picking the original again.";
  }
  const colorQ = ($("color-search") ? $("color-search").value : "")
    .trim().toLowerCase();
  const shownColors = editableColors.filter(c =>
    !colorQ || c.name.toLowerCase().includes(colorQ));
  shownColors.slice(0, 100).forEach(c => {
    const row = document.createElement("div");
    row.className = "resource-row";
    const name = document.createElement("span");
    name.className = "res-name";
    name.textContent = c.name;
    const input = document.createElement("input");
    input.type = "color";
    input.dataset.resName = c.name;
    input.setAttribute("aria-label", "Color " + c.name);
    const origRgb = "#" + String(c.value).replace("#", "")
      .slice(-6).toLowerCase();
    input.value = colorEditsMap[c.name] || origRgb;
    const hex = document.createElement("span");
    hex.className = "res-hex";
    hex.textContent = colorEditsMap[c.name]
      ? colorEditsMap[c.name].toUpperCase() : c.value;
    input.addEventListener("input", () => {
      hex.textContent = input.value.toUpperCase();
      if (input.value.toLowerCase() !== origRgb) {
        colorEditsMap[c.name] = input.value.toLowerCase();
      } else {
        delete colorEditsMap[c.name];
      }
      updateOptionsSummary();
    });
    row.append(name, input, hex);
    colorBox.appendChild(row);
  });
  if (shownColors.length > 100) {
    const more = document.createElement("p");
    more.className = "hint";
    more.textContent = "Showing 100 of " + shownColors.length
      + " colors. Search to narrow down.";
    colorBox.appendChild(more);
  }
  renderStringResources();
}
function renderStringResources() {
  const q = $("string-search").value.trim().toLowerCase();
  const box = $("string-list");
  box.innerHTML = "";
  const shown = sourceStrings.filter(s => !q
    || s.name.toLowerCase().includes(q) || String(s.value).toLowerCase().includes(q));
  if (!shown.length) {
    box.innerHTML = '<p class="hint">No strings match.</p>';
    return;
  }
  shown.slice(0, 100).forEach(s => {
    const row = document.createElement("div");
    row.className = "resource-row";
    const name = document.createElement("span");
    name.className = "res-name";
    name.textContent = s.name;
    const input = document.createElement("input");
    input.type = "text";
    input.dataset.resName = s.name;
    input.setAttribute("aria-label", "String " + s.name);
    input.value = stringEditsMap[s.name] != null ? stringEditsMap[s.name] : s.value;
    input.addEventListener("input", () => {
      if (input.value !== s.value) stringEditsMap[s.name] = input.value;
      else delete stringEditsMap[s.name];
      updateOptionsSummary();
    });
    row.append(name, input);
    box.appendChild(row);
  });
  if (shown.length > 100) {
    const more = document.createElement("p");
    more.className = "hint";
    more.textContent = "Showing 100 of " + shown.length + " strings. Search to narrow down.";
    box.appendChild(more);
  }
}
$("string-search").addEventListener("input",
  debounce(renderStringResources));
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

// Signing key settings (stage 13 exportable key).
function normalizeFingerprint(fp) {
  const plain = String(fp || "").trim().replace(/:/g, "").toLowerCase();
  return /^[0-9a-f]{64}$/.test(plain) ? plain : "";
}
async function refreshKeyStatus() {
  const gen = ++keyStatusGen;
  try {
    const r = await bridgeCall("signingKeyInfo");
    if (gen !== keyStatusGen) return;
    if (!r.ok) { $("key-status").textContent = friendlyError(r.error); return; }
    keyMode = r.mode === "software" ? "software" : "device";
    keyFingerprint = r.fingerprint || "";
    keyHasExportable = !!r.hasExportableKey;
    const warnBox = $("key-warning");
    if (warnBox) {
      warnBox.hidden = !r.keyWarning;
      if (r.keyWarning) $("key-warning-text").textContent = r.keyWarning;
    }
    $("key-status").textContent =
      (r.mode === "software"
        ? "Exportable key is used for new clones."
        : "Device key is used for new clones (cannot be exported).")
      + (r.hasExportableKey && r.mode !== "software" ? " An exportable key also exists." : "")
      + (r.fingerprint ? " Fingerprint: " + r.fingerprint.slice(0, 23) + "…" : "")
      + (r.exportableKeyCorrupt
        ? " Problem: the stored exportable key appears corrupt"
          + (r.exportableKeyError ? " (" + r.exportableKeyError + ")" : "")
          + ". It was not quarantined by this check; import your exported key or create a new exportable key."
        : "")
      + (r.keyError ? " Problem: " + r.keyError : "");
    $("key-use-exportable").disabled = keyMode === "software";
    $("key-use-device").disabled = keyMode === "device";
    $("key-export").disabled = !r.hasExportableKey;
    $("key-export").textContent = r.hasExportableKey
      ? "Export signing key… (no mode switch needed)"
      : "Export signing key… (no exportable key yet)";
  } catch (e) {
    if (gen === keyStatusGen) $("key-status").textContent = "Signing key status unavailable in preview.";
  }
}
async function keyAction(method, title, sub, needsPassword) {
  const password = $("key-password").value;
  if (needsPassword) {
    if (method === "exportSigningKey" && password.length < 12) {
      toast("Enter a key file password of at least 12 characters first. Longer is safer.");
      $("key-password").focus();
      return;
    }
    if (method === "importSigningKey" && !password) {
      toast("Enter the password of the key file you want to import first.");
      $("key-password").focus();
      return;
    }
  }
  try {
    const result = await withLoading(title, sub, async () => {
      const r = needsPassword
        ? await bridgeCall(method, password)
        : await bridgeCall(method);
      if (!r.ok) { toast(friendlyError(r.error)); return; }
      if (r.message) toast(r.message);
      $("key-password").value = "";
      await refreshKeyStatus();
    });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
  } catch (e) { toast(friendlyError(e)); }
}
$("key-use-exportable").addEventListener("click", async () => {
  if (keyMode === "software") { toast("The exportable key is already used for new clones."); return; }
  const choice = await choiceDialog("Use exportable key?",
    "New clones will have a different signature and cannot update clones made with the device key. You can switch back anytime.",
    [{ label: "Cancel", value: null },
     { label: "Use exportable key", value: "yes", primary: true }]);
  if (choice !== "yes") return;
  keyAction("useExportableKey", "Creating exportable key…", "Generating a software signing key on this device.");
});
$("key-use-device").addEventListener("click", async () => {
  if (keyMode === "device") { toast("The device key is already used for new clones."); return; }
  const choice = await choiceDialog("Use device key?",
    "New clones cannot update clones made with the exportable key.",
    [{ label: "Cancel", value: null },
     { label: "Use device key", value: "yes", primary: true }]);
  if (choice !== "yes") return;
  keyAction("useDeviceKey", "Switching key…", "New clones will use the device key.");
});
$("key-export").addEventListener("click", () => {
  if (!keyHasExportable) {
    toast("No exportable key exists yet. The device key cannot be exported; create an exportable key first.");
    return;
  }
  keyAction("exportSigningKey", "Exporting signing key…", "Choose where to save the password-protected key file.", true);
});
$("key-import").addEventListener("click", async () => {
  const choice = await choiceDialog("Import signing key?",
    "The imported key becomes the key for new clones and replaces the current exportable key. "
    + "EchoApp first saves a timestamped backup of the current exportable key file on this device. "
    + "Clones signed with a different key cannot update each other.",
    [{ label: "Cancel", value: null },
     { label: "Import and replace", value: "yes", primary: true }]);
  if (choice !== "yes") return;
  keyAction("importSigningKey", "Importing signing key…", "Choose the key file. It becomes the key for new clones.", true);
});
refreshKeyStatus();
$("string-list").innerHTML = '<p class="hint">Pick a source app to list its strings.</p>';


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
    iconNote: "Vector icon: replace repoints the icon resource and badge draws on the vector; tint/grayscale also work.",
    note: "Safe preset, keep all native libraries, permissions and components; do not merge splits — install base + splits together." },
  { id: "bundled-whatsapp", name: "WhatsApp", match: "exact",
    package: "com.whatsapp", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Keep everything; account verification may still refuse a clone." },
  { id: "bundled-telegram", name: "Telegram", match: "exact",
    package: "org.telegram.messenger", preset: "balanced", nativeHooksMode: "essential",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Balanced works; keep splits unmerged (session install)." },
  { id: "bundled-spotify", name: "Spotify (split-heavy)", match: "exact",
    package: "com.spotify.music", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Split-heavy: do not merge; install base + splits together." },
  { id: "bundled-meta", name: "Meta apps", match: "prefix",
    package: "com.facebook.", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Keep all libraries/permissions/components; signature checks may refuse some features." },
  { id: "bundled-instagram", name: "Instagram", match: "prefix",
    package: "com.instagram.", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Keep everything; do not merge splits." },
  { id: "bundled-google", name: "Google apps", match: "prefix",
    package: "com.google.", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Keep everything. Play services / licensing tied to the original package may not work in a clone." },
  { id: "bundled-bank", name: "Banking app warning", match: "contains",
    package: "bank", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true,
    note: "Banking apps usually refuse clones (server + integrity checks). Cloning is not recommended; never use a clone for banking." },
  { id: "bundled-finance", name: "Finance app warning", match: "contains",
    package: "finance", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true,
    note: "Finance apps often refuse clones. If you try, keep everything and expect login to fail." },
  { id: "bundled-wallet", name: "Wallet / payment warning", match: "contains",
    package: "wallet", preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true,
    note: "Payment/wallet apps usually refuse clones; do not use a clone for payments." },
  { id: "bundled-split-heavy", name: "Split-heavy app", match: "condition",
    package: "", minSplitCount: 3, preset: "safe", nativeHooksMode: "full",
    mergeAllowed: false, keepPermissions: true, keepComponents: true,
    note: "Many split parts: do not merge into one APK; install base + splits together (session install)." },
  // Iteration 1: generic category rules. These only preset safe
  // file-level options and warn; they are not per-app tested claims.
  // Vendor prefixes: large-vendor apps often check signatures or
  // bundle native code, so keep everything and do not merge.
  { id: "bundled-microsoft", name: "Microsoft apps", match: "prefix", package: "com.microsoft.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; account sign-in may still refuse a clone." },
  { id: "bundled-amazon", name: "Amazon apps", match: "prefix", package: "com.amazon.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; account/store checks may refuse a clone." },
  { id: "bundled-adobe", name: "Adobe apps", match: "prefix", package: "com.adobe.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; subscription checks tied to the original package may not work." },
  { id: "bundled-mozilla", name: "Mozilla apps", match: "prefix", package: "org.mozilla.", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works for browser-type apps; keep splits unmerged." },
  { id: "bundled-opera", name: "Opera apps", match: "prefix", package: "com.opera.", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works for browser-type apps; keep splits unmerged." },
  { id: "bundled-samsung", name: "Samsung apps", match: "prefix", package: "com.samsung.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-xiaomi", name: "Xiaomi / MIUI apps", match: "prefix", package: "com.xiaomi.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-miui", name: "MIUI apps", match: "prefix", package: "com.miui.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  // Keyword categories (segment-aware matching, see keywordMatches).
  { id: "bundled-messenger", name: "Messenger / chat app", match: "contains", package: "messenger", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; account verification and notifications may still refuse a clone." },
  { id: "bundled-chat", name: "Chat app", match: "contains", package: "chat", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; account verification may still refuse a clone." },
  { id: "bundled-mail", name: "Mail app", match: "contains", package: "mail", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; sign-in is per clone, notifications may need re-enabling." },
  { id: "bundled-browser", name: "Browser app", match: "contains", package: "browser", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; set the clone as default browser separately if wanted." },
  { id: "bundled-music", name: "Music / audio app", match: "contains", package: "music", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep native libraries; subscriptions tied to the original package may not carry over." },
  { id: "bundled-audio", name: "Audio app", match: "contains", package: "audio", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep native libraries for codecs; do not merge splits." },
  { id: "bundled-podcast", name: "Podcast app", match: "contains", package: "podcast", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; downloads are stored per clone." },
  { id: "bundled-video", name: "Video / streaming app", match: "contains", package: "video", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep native libraries (codecs/DRM); protected playback may refuse a clone." },
  { id: "bundled-streaming", name: "Streaming app", match: "contains", package: "streaming", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; protected playback may refuse a clone." },
  { id: "bundled-game", name: "Game", match: "contains", package: "game", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Games are native-heavy: keep all libraries, do not merge splits; anti-cheat may refuse a clone." },
  { id: "bundled-shopping", name: "Shopping app", match: "contains", package: "shopping", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; payment steps may refuse a clone — do not pay from a clone." },
  { id: "bundled-shop", name: "Shop app", match: "contains", package: "shop", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; payment steps may refuse a clone — do not pay from a clone." },
  { id: "bundled-marketplace", name: "Marketplace app", match: "contains", package: "marketplace", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; payment steps may refuse a clone." },
  { id: "bundled-photo", name: "Photo app", match: "contains", package: "photo", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; photo library access is granted per clone." },
  { id: "bundled-camera", name: "Camera app", match: "contains", package: "camera", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep native libraries and camera permission; vendor camera features may not work." },
  { id: "bundled-gallery", name: "Gallery app", match: "contains", package: "gallery", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; media access is granted per clone." },
  { id: "bundled-maps", name: "Maps app", match: "contains", package: "maps", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; map API keys tied to the original package may refuse a clone." },
  { id: "bundled-navigation", name: "Navigation app", match: "contains", package: "navigation", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything and location permission; offline maps are per clone." },
  { id: "bundled-news", name: "News app", match: "contains", package: "news", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; subscriptions may not carry over." },
  { id: "bundled-social", name: "Social app", match: "contains", package: "social", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; account verification may still refuse a clone." },
  { id: "bundled-health", name: "Health app", match: "contains", package: "health", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; health-data sync is per clone and may refuse." },
  { id: "bundled-fitness", name: "Fitness app", match: "contains", package: "fitness", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything and sensor permissions; wearable pairing is per clone." },
  { id: "bundled-education", name: "Education app", match: "contains", package: "education", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; course downloads are per clone." },
  { id: "bundled-learning", name: "Learning app", match: "contains", package: "learning", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; progress syncs through the account, not the clone." },
  { id: "bundled-office", name: "Office / documents app", match: "contains", package: "office", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; documents are stored per clone unless cloud-synced." },
  { id: "bundled-document", name: "Document app", match: "contains", package: "document", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; file access is granted per clone." },
  { id: "bundled-cloud", name: "Cloud / drive app", match: "contains", package: "cloud", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; sign-in and sync are per clone." },
  { id: "bundled-backup", name: "Backup app", match: "contains", package: "backup", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; a clone can only back up its own data." },
  { id: "bundled-password", name: "Password manager warning", match: "contains", package: "password", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Password managers usually refuse clones (integrity checks). Do not store passwords in a clone." },
  { id: "bundled-authenticator", name: "Authenticator warning", match: "contains", package: "authenticator", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Authenticator apps usually refuse clones and codes do not transfer. Keep the original for sign-in codes." },
  { id: "bundled-crypto", name: "Crypto warning", match: "contains", package: "crypto", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Crypto apps usually refuse clones; never hold funds in a clone." },
  { id: "bundled-trading", name: "Trading warning", match: "contains", package: "trading", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Trading apps often refuse clones; do not trade from a clone." },
  { id: "bundled-loan", name: "Loan / credit warning", match: "contains", package: "loan", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Loan/credit apps usually refuse clones (server + integrity checks)." },
  { id: "bundled-insurance", name: "Insurance warning", match: "contains", package: "insurance", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Insurance apps often refuse clones; keep the original for claims." },
  { id: "bundled-vpn", name: "VPN app", match: "contains", package: "vpn", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "A cloned VPN is still one VPN slot on Android; only one VPN can run at a time." },
  // Iteration 2: more generic categories + vendor prefixes. Same
  // rules as iteration 1: safe file-level presets and honest notes
  // only, no per-app tested claims.
  { id: "bundled-huawei", name: "Huawei apps", match: "prefix", package: "com.huawei.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-honor", name: "Honor apps", match: "prefix", package: "com.hihonor.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-oppo", name: "OPPO apps", match: "prefix", package: "com.oppo.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-vivo", name: "vivo apps", match: "prefix", package: "com.vivo.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-oneplus", name: "OnePlus apps", match: "prefix", package: "com.oneplus.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-sony", name: "Sony apps", match: "prefix", package: "com.sony", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-lg", name: "LG apps", match: "prefix", package: "com.lge.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-motorola", name: "Motorola apps", match: "prefix", package: "com.motorola.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-asus", name: "ASUS apps", match: "prefix", package: "com.asus.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-lenovo", name: "Lenovo apps", match: "prefix", package: "com.lenovo.", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Vendor apps may need vendor services; keep everything and expect some features to refuse." },
  { id: "bundled-delivery", name: "Delivery app", match: "contains", package: "delivery", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything and location permission; payment steps may refuse a clone — do not pay from a clone." },
  { id: "bundled-food", name: "Food app", match: "contains", package: "food", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; ordering/payment steps may refuse a clone." },
  { id: "bundled-ride", name: "Ride / transport app", match: "contains", package: "ride", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything and location permission; payment steps may refuse a clone." },
  { id: "bundled-travel", name: "Travel app", match: "contains", package: "travel", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; bookings are tied to the account, payment may refuse a clone." },
  { id: "bundled-hotel", name: "Hotel / booking app", match: "contains", package: "hotel", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; payment steps may refuse a clone." },
  { id: "bundled-ticket", name: "Ticket app", match: "contains", package: "ticket", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; tickets/QR codes are per account and may not show in a clone." },
  { id: "bundled-weather", name: "Weather app", match: "contains", package: "weather", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; location is granted per clone." },
  { id: "bundled-notes", name: "Notes app", match: "contains", package: "notes", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; notes are stored per clone unless cloud-synced." },
  { id: "bundled-calendar", name: "Calendar app", match: "contains", package: "calendar", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; calendar access and reminders are per clone." },
  { id: "bundled-keyboard", name: "Keyboard app", match: "contains", package: "keyboard", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; enable the clone keyboard separately in Android Settings — only one keyboard is active at a time." },
  { id: "bundled-launcher", name: "Launcher app", match: "contains", package: "launcher", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; set the clone as home app separately if wanted." },
  { id: "bundled-wallpaper", name: "Wallpaper app", match: "contains", package: "wallpaper", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; live wallpaper must be re-applied from the clone." },
  { id: "bundled-reader", name: "Reader / ebook app", match: "contains", package: "reader", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; purchased books tied to the original package may not open." },
  { id: "bundled-ebook", name: "Ebook app", match: "contains", package: "ebook", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; purchased books tied to the original package may not open." },
  { id: "bundled-dictionary", name: "Dictionary app", match: "contains", package: "dictionary", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; offline data is downloaded per clone." },
  { id: "bundled-translator", name: "Translator app", match: "contains", package: "translator", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; offline language packs are per clone." },
  { id: "bundled-scanner", name: "Scanner app", match: "contains", package: "scanner", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep native libraries and camera permission." },
  { id: "bundled-recorder", name: "Recorder app", match: "contains", package: "recorder", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep native libraries and microphone permission; recordings are per clone." },
  { id: "bundled-sport", name: "Sports app", match: "contains", package: "sport", preset: "balanced", nativeHooksMode: "essential", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Balanced works; live-stream subscriptions may not carry over." },
  { id: "bundled-dating", name: "Dating app", match: "contains", package: "dating", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Keep everything; account verification may still refuse a clone." },
  { id: "bundled-government", name: "Government app warning", match: "contains", package: "government", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Government/identity apps usually refuse clones (server + integrity checks). Keep the original for official use." },
  { id: "bundled-identity", name: "Identity app warning", match: "contains", package: "identity", preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, warningOnly: true, note: "Identity apps usually refuse clones; never rely on a clone for identity verification." },
  // Conditional: any split at all, and very large apps.
  { id: "bundled-split-any", name: "Split app", match: "condition", package: "", minSplitCount: 1, preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Split app: install base + splits together (session install); merging is riskier." },
  { id: "bundled-large", name: "Large app", match: "condition", package: "", minSizeMb: 200, preset: "safe", nativeHooksMode: "full", mergeAllowed: false, keepPermissions: true, keepComponents: true, note: "Large app: keep all native libraries and do not merge splits; cloning needs free space for a full copy." }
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
  $("opt-slim-clone").checked = rule.slimClone === true;
  if (rule.keepPermissions) {
    selectedPermissions.clear();
    document.querySelectorAll("#perm-list input:checked")
      .forEach(el => { el.checked = false; });
  }
  if (rule.keepComponents) {
    document.querySelectorAll("#comp-list input:checked")
      .forEach(el => { el.checked = false; });
    selectedComponents.clear();
    bootReceiversOff = false;
    $("comp-boot").textContent = "Disable boot receivers";
  }
  // Learned rules store the exact removed lists and re-apply them.
  (rule.removedPermissions || []).forEach(perm => selectedPermissions.add(perm));
  document.querySelectorAll("#perm-list input").forEach(cb => {
    cb.checked = selectedPermissions.has(cb.value);
  });
  (rule.disabledComponents || []).forEach(key => selectedComponents.add(key));
  document.querySelectorAll("#comp-list input").forEach(cb => {
    cb.checked = selectedComponents.has(cb.value);
  });
  syncBootReceiversFlag();
  banner.hidden = false;
  banner.innerHTML = "";
  const head = document.createElement("strong");
  // warningOnly rules (banking/identity/...) lead with the warning;
  // safe settings are still applied, and the banner says so.
  head.textContent = (rule.warningOnly
    ? "Warning: " + rule.name + " — safe settings applied"
    : "Rule applied: " + rule.name) + " (manual changes override)";
  const body = document.createElement("span");
  body.textContent = (rule.note || "")
    + (rule.iconNote ? " Icon: " + rule.iconNote : "")
    + " Preset " + rule.preset + ", native libraries " + rule.nativeHooksMode
    + (rule.mergeAllowed ? ", merge splits on." : ", merge splits off.")
    + (rule.slimClone ? " Slim clone on." : "")
    + ((rule.removedPermissions || []).length
      ? " Removes " + rule.removedPermissions.length + " permission(s) as learned." : "")
    + ((rule.disabledComponents || []).length
      ? " Disables " + rule.disabledComponents.length + " component(s) as learned." : "");
  banner.append(head, body);
  return rule;
}
function ruleFromOptions(packageName, options, note, name) {
  const o = options || {};
  return sanitizeRule({
    id: "user-" + packageName,
    name: name || ("Learned: " + packageName),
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
  renderRules();
  return rule;
}
async function offerSaveRule(packageName, options) {
  if (!packageName || !options) return;
  const existing = loadUserRules().find(x => x.match === "exact"
    && x.package.toLowerCase() === packageName.toLowerCase());
  const candidate = ruleFromOptions(packageName, options);
  if (existing && candidate
      && existing.preset === candidate.preset
      && existing.nativeHooksMode === candidate.nativeHooksMode
      && existing.mergeAllowed === candidate.mergeAllowed
      && !!existing.slimClone === !!candidate.slimClone
      && !!existing.keepPermissions === !!candidate.keepPermissions
      && !!existing.keepComponents === !!candidate.keepComponents
      && sameStringList(existing.removedPermissions,
          candidate.removedPermissions)
      && sameStringList(existing.disabledComponents,
          candidate.disabledComponents)) return;
  const choice = await choiceDialog(existing ? "Replace your rule?" : "Save as compatibility rule?",
    "This clone was built successfully. Save these options as a rule for "
    + packageName + ", so EchoApp applies them automatically next time? "
    + "The exact removed permissions and disabled components are stored in the rule."
    + (existing ? " This replaces your existing rule for this package." : ""),
    [{ label: "Not now", value: "no" },
     { label: "Save options as rule for " + packageName, value: "yes", primary: true }]);
  if (choice === "yes") {
    const saved = saveLearnedRule(packageName, options);
    toast(saved ? "Rule saved for " + packageName + "."
      : "Could not save the rule (storage full).");
  }
}
// Known failure patterns -> a safer rule the user can save (and apply now).
function suggestRuleFromError(errorText, options) {
  const text = String(errorText || "").toLowerCase();
  const o = Object.assign({}, options || {});
  const base = { preset: "safe", nativeHooksMode: "full", mergeSplits: false };
  if (/merge|merged|split/.test(text) && /fail|error|invalid|missing|duplicate|conflict/.test(text)) {
    return { kind: "merge", options: Object.assign(o, base),
      body: "Merging splits looks like the problem. Suggested rule: Safe preset, keep all native libraries, and do not merge splits — install base + splits together instead." };
  }
  if (/native|\.so\b|library|libraries|unsatisfiedlink|abi/.test(text)) {
    return { kind: "native", options: Object.assign(o, base),
      body: "A native library looks like the problem. Suggested rule: Safe preset and keep native libraries for all CPU types." };
  }
  if (/permission|component|activity|receiver|provider|service/.test(text)) {
    return { kind: "keep", options: Object.assign(o, base,
        { removePermissions: [], disableComponents: [], disableBootReceivers: false }),
      body: "A removed permission or disabled component may be the problem. Suggested rule: Safe preset, keep all permissions and components." };
  }
  if (/out of memory|not enough memory|too large to|malformed or too large/.test(text)) {
    return { kind: "slim", options: Object.assign(o, base, { slimClone: true }),
      body: "The app looks too large to process comfortably. Suggested rule: Safe preset, keep native libraries, do not merge splits, and slim the clone (drop other-CPU libraries and lower-density images)." };
  }
  if (/insufficient[ _]storage|no space|storage full|enospc/.test(text)) {
    return { kind: "slim", options: Object.assign(o, base, { slimClone: true }),
      body: "Storage ran out while cloning/installing. Suggested rule: Safe preset, do not merge splits, and slim the clone; also free space on the device before retrying." };
  }
  if (/conflicting[ _]provider|provider.*conflict|duplicate.*authority/.test(text)) {
    return { kind: "keep", options: Object.assign(o, base,
        { removePermissions: [], disableComponents: [], disableBootReceivers: false }),
      body: "A content-provider authority clashed with an installed app. Suggested rule: Safe preset and keep everything; if it still fails, the app likely hard-codes its authority and cannot be cloned this way." };
  }
  if (/icon|vector|adaptive/.test(text) && /fail|error|skipped|not.*found|unsupported/.test(text)) {
    return { kind: "icon", options: Object.assign(o, base,
        { removePermissions: [], disableComponents: [], disableBootReceivers: false,
          replacementIconDataUri: "", usePickedIcon: false }),
      body: "The icon could not be processed as chosen. Suggested rule: Safe preset and keep everything; applying now also clears the picked replacement image — try tint/grayscale instead, which work on vector icons too." };
  }
  if (/signature|integrity|certificate/.test(text)) {
    return { kind: "keep", options: Object.assign(o, base,
        { removePermissions: [], disableComponents: [], disableBootReceivers: false }),
      body: "The app may be checking its signature. A Safe rule (keep everything) is the best local try, but some apps will still refuse to run as clones." };
  }
  return null;
}
function applySuggestedToUi(suggestion) {
  const o = suggestion.options;
  applyPreset(o.preset || "safe", true);
  setNativeHooks(o.nativeHooksMode || "full");
  $("opt-merge-splits").checked = o.mergeSplits === true;
  if (suggestion.kind === "slim") $("opt-slim-clone").checked = true;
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
    document.querySelectorAll("#perm-list input:checked")
      .forEach(el => { el.checked = false; });
    document.querySelectorAll("#comp-list input:checked")
      .forEach(el => { el.checked = false; });
    selectedComponents.clear();
    bootReceiversOff = false;
    $("comp-boot").textContent = "Disable boot receivers";
  }
  updateOptionsSummary();
}
async function offerFailureRule(packageName, errorText, options) {
  const suggestion = suggestRuleFromError(errorText, options);
  if (!suggestion || !packageName) return;
  const choice = await choiceDialog("Save a safer rule?",
    suggestion.body + "\n\nSave it as a rule for " + packageName + "?",
    [{ label: "Not now", value: "no" },
     { label: "Save rule only", value: "save" },
     { label: "Save rule & apply now", value: "apply", primary: true }]);
  if (choice !== "save" && choice !== "apply") return;
  const saved = saveLearnedRule(packageName, suggestion.options,
    "Learned from a failed clone: " + suggestion.body);
  if (choice === "apply") applySuggestedToUi(suggestion);
  toast(saved ? "Rule saved for " + packageName + "."
    + (choice === "apply" ? " Settings applied — try creating the clone again." : "")
    : "Could not save the rule (storage full).");
}
// Plain-English errors for toast/status; the original detail stays in
// the console (and in the clone Log when the engine recorded one).
function friendlyError(raw) {
  const original = String((raw && raw.message) || raw || "Something went wrong.");
  try { console.error("[EchoApp]", original); } catch (e) { /* no console */ }
  const t = original.toLowerCase();
  if (/cancelled|canceled|selection cancelled/.test(t))
    return "Cancelled — nothing was changed.";
  if (/bridge unavailable|not running in the android app|localclone/.test(t))
    return "EchoApp's Android part is not available here. Open EchoApp on your phone and try again.";
  if (/certificate.*(expired|not yet valid)|expired.*certificate|cert.*expired/.test(t))
    return "The signing certificate has expired. EchoApp replaces an expired local key automatically on the next clone; if this keeps happening, export your records and recreate the clone.";
  if (/signature mismatch|signatures do not match|install_failed_update_incompatible|incompatible.*signature/.test(t))
    return "This clone was signed with a different key than the installed copy, so Android will not install it over. Uninstall the old clone first, or import the original signing key in Settings.";
  if (/resources\.arsc|arsc|string pool/.test(t))
    return "EchoApp could not read this app's resources (resources.arsc). Try the Safe preset with no icon/resource edits; some apps cannot be cloned.";
  if (/merge|merged/.test(t) && /split/.test(t))
    return "Merging this app's splits failed. Turn off “Merge splits into one APK” and install base + splits together instead.";
  if (/no space|storage full|disk full|not enough space|enospc/.test(t))
    return "There is not enough free storage. Free some space on the device, then try again.";
  if (/invalid package|package name is not valid|not a valid package/.test(t))
    return "That package name is not valid. Use a name like com.example.app.echo1 (letters, digits, underscores and dots).";
  if (/out of memory|not enough memory|malformed or too large/.test(t))
    return "This app is too large (or too unusual) for EchoApp to process in memory. Try the Safe preset without merging splits, turn on Slim clone, and free some storage first.";
  if (/not a zip|invalid apk|no androidmanifest|androidmanifest\.xml not found|zip.*(corrupt|invalid)|malformed/.test(t))
    return "That file does not look like a valid APK/container. Pick the original .apk, .apks, .xapk or .apkm file and try again.";
  if (/unknown sources|request_install|install unknown|not allowed to install/.test(t))
    return "Android has not allowed EchoApp to install apps yet. Allow “Install unknown apps” for EchoApp in Android Settings, then try again.";
  if (/downgrade|version.*older|install_failed_version_downgrade/.test(t))
    return "The installed clone is newer than the one being installed, so Android refused it. Uninstall the clone first, or clone from the newer original.";
  if (/wrong password|bad password|keystore.*password|unrecoverablekey|failed to decrypt/.test(t))
    return "That signing-key password did not unlock the key file. Check the password used when the key was exported and try again.";
  if (/no such file|file not found|enoent|does not exist/.test(t))
    return "A needed file is missing (it may have been deleted or moved). Pick the app or file again and retry.";
  if (/insufficient_storage|insufficient storage/.test(t))
    return "There is not enough free storage to install the clone. Free some space, turn on Slim clone for large apps, then try again.";
  if (/conflicting_provider|conflicting provider/.test(t))
    return "The clone's content-provider authority clashes with an installed app, so Android refused it. This app likely hard-codes its authority; a Safe-preset retry is the best local try.";
  if (/no_matching_abis|no matching abis/.test(t))
    return "The clone has no native libraries for this device's CPU type. Set Native libraries to “Keep all” (not Disable/Essential) and clone again.";
  if (/missing_split|missing split/.test(t))
    return "A split part is missing, so Android refused the install. Turn off “Merge splits into one APK” and install base + splits together.";
  if (/older_sdk|newer_sdk|requires a newer|sdk version/.test(t))
    return "The clone's SDK settings do not fit this Android version. Clear the min/target SDK overrides (leave them blank) and clone again.";
  if (/invalid_apk|parse_failed|not a valid apk/.test(t))
    return "Android could not parse the clone file. Clone again from the original app; if it keeps happening, try the Safe preset with no icon/resource edits.";
  if (/duplicate_package/.test(t))
    return "A package with the clone's name already exists. Pick the next echo number, or uninstall the existing copy first.";
  if (/installer|install_failed|packageinstaller|session/.test(t))
    return "Android's installer could not finish. Check the installer message, make sure there is free space, and try Install again from the Cloned screen.";
  if (/another operation|already in progress|another process/.test(t))
    return "Another EchoApp operation is still running. Wait for it to finish, then try again.";
  if (/duplicate.*(androidmanifest|resources\.arsc|essential)|duplicate.*entry/.test(t))
    return "This APK contains duplicate essential files (manifest/resources), so EchoApp refused it rather than ship a mismatched clone. Pick a clean original APK/container.";
  if (/container|\.apks|\.xapk|\.apkm/.test(t))
    return "That container (.apks/.xapk/.apkm) could not be read as base + splits. Pick the original container or the base APK plus its splits.";
  if (/not enough free storage|free space/.test(t))
    return "There is not enough free storage. Free some space, then try again. Settings shows EchoApp storage and orphan cleanup.";
  if (/timed out|stopped waiting/.test(t)) return original.slice(0, 500);
  return original.slice(0, 500);
}
// New clone options validation (slim/SDK/theme/shortcut/hex). Returns
// {message, fieldId}; message "" when valid. Hex same-length both sides.
function validateAdvancedOptions() {
  const bad = (message, fieldId) => ({ message, fieldId });
  const vcRaw = $("opt-version-code").value.trim();
  if (vcRaw && (!/^\d+$/.test(vcRaw) || +vcRaw < 1
      || +vcRaw > 2100000000))
    return bad("Version code must be a whole number from 1 to 2100000000, or blank to keep the original.", "opt-version-code");
  const minSdk = $("opt-min-sdk").value.trim();
  const targetSdk = $("opt-target-sdk").value.trim();
  const sdkOk = v => v === "" || (/^\d+$/.test(v) && +v >= 1 && +v <= 100);
  if (!sdkOk(minSdk))
    return bad("Minimum SDK must be a whole number between 1 and 100, or blank to keep the original.", "opt-min-sdk");
  if (!sdkOk(targetSdk))
    return bad("Target SDK must be a whole number between 1 and 100, or blank to keep the original.", "opt-target-sdk");
  if (minSdk && targetSdk && +minSdk > +targetSdk)
    return bad("Minimum SDK cannot be higher than target SDK.", "opt-min-sdk");
  const scheme = $("opt-intent-scheme").value.trim();
  if (scheme && (scheme.length > 64
      || !/^[a-zA-Z][a-zA-Z0-9+.-]*$/.test(scheme)))
    return bad("Deep-link scheme must start with a letter and use only letters, digits, +, - or . (64 characters max), or be blank.", "opt-intent-scheme");
  const host = $("opt-intent-host").value.trim();
  if (host) {
    const bare = host.startsWith("*.") ? host.slice(2) : host;
    const hostOk = host.length <= 253 && bare.length > 0
      && bare.split(".").every(label =>
        /^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$/.test(label));
    if (!hostOk)
      return bad("Deep-link host must be a hostname like example.com or *.example.com, with no scheme, path or port, or be blank.", "opt-intent-host");
  }
  const entry = $("opt-hex-entry").value.trim();
  const find = $("opt-hex-find").value.replace(/\s+/g, "");
  const replace = $("opt-hex-replace").value.replace(/\s+/g, "");
  if (!entry && !find && !replace) return bad("", "");
  if (!entry)
    return bad("Hex replace needs an APK entry, find hex and replace hex — or leave all three blank.", "opt-hex-entry");
  if (!find)
    return bad("Hex replace needs find hex — or leave all three blank.", "opt-hex-find");
  if (!replace)
    return bad("Hex replace needs replace hex — or leave all three blank.", "opt-hex-replace");
  if (entry.startsWith("/") || entry.includes("\\")
      || entry.split("/").includes(".."))
    return bad("Hex entry must be a path inside the APK, like classes.dex (no leading / or ..).", "opt-hex-entry");
  const hexOk = v => /^[0-9a-fA-F]+$/.test(v) && v.length % 2 === 0;
  if (!hexOk(find))
    return bad("Find must be hex (0-9, a-f) with an even number of characters.", "opt-hex-find");
  if (!hexOk(replace))
    return bad("Replace must be hex (0-9, a-f) with an even number of characters.", "opt-hex-replace");
  if (entry.length > 512)
    return bad("Hex entry path is too long (512 characters max).", "opt-hex-entry");
  if (find.length > 8192 || replace.length > 8192)
    return bad("Hex find/replace is too long (4096 bytes max).",
      find.length > 8192 ? "opt-hex-find" : "opt-hex-replace");
  if (find.length !== replace.length)
    return bad("Find and replace hex must be exactly the same length ("
      + find.length + " vs " + replace.length + " characters).",
      "opt-hex-replace");
  return bad("", "");
}
function collectHexReplacements() {
  const entry = $("opt-hex-entry").value.trim();
  const find = $("opt-hex-find").value.replace(/\s+/g, "").toLowerCase();
  const replace = $("opt-hex-replace").value.replace(/\s+/g, "").toLowerCase();
  return entry && find && replace ? [{ entry, find, replace }] : [];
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
    el.textContent = "This app's icon appears to be vector-only. "
      + "Replace image repoints the icon resource at your picture and "
      + "the number badge is drawn on the vector; if the same icon "
      + "resource is used elsewhere in the app, that place changes too "
      + "(the clone Log says whether it is shared).";
  } else if (m && m.vectorIconCount > 0 && !m.iconEntryCount && !m.webpIconCount) {
    el.hidden = false;
    el.textContent = "This app's icon appears to be vector-only: tint, "
      + "grayscale, rotate, flip, replace image and number badge all "
      + "work on it (replace repoints the icon resource; see the Log).";
  } else {
    el.hidden = true;
    el.textContent = "";
  }
}
// --- Settings: rules CRUD + export/import ---
function ruleSummary(rule) {
  const target = rule.match === "condition"
    ? [rule.minSplitCount ? "split apps with " + rule.minSplitCount + "+ parts" : "",
       rule.minSizeMb ? "apps of " + rule.minSizeMb + " MB or more" : ""]
        .filter(Boolean).join(" and ") || "condition (no threshold)"
    : rule.match + ": " + rule.package;
  return target + " · preset " + rule.preset + " · native " + rule.nativeHooksMode
    + " · merge " + (rule.mergeAllowed ? "allowed" : "off")
    + (rule.slimClone ? " · slim" : "")
    + (rule.keepPermissions ? " · keep permissions" : " · removes permissions")
    + (rule.keepComponents ? " · keep components" : " · disables components")
    + ((rule.removedPermissions || []).length
      ? " · learned: removes " + rule.removedPermissions.length
        + " permission(s)" : "")
    + ((rule.disabledComponents || []).length
      ? " · learned: disables " + rule.disabledComponents.length
        + " component(s)" : "")
    + (rule.warningOnly ? " · warning" : "");
}
function renderRules() {
  const box = $("rules-list");
  if (!box) return;
  box.innerHTML = "";
  const q = ($("rules-search") ? $("rules-search").value : "").trim().toLowerCase();
  const user = loadUserRules();
  const bundled = allRules().filter(r => r.source === "bundled");
  const matchQ = rule => !q || (rule.name + " " + rule.package)
    .toLowerCase().includes(q);
  const shown = user.filter(matchQ)
    .concat((showBundledRules || q) ? bundled.filter(matchQ) : []);
  if (!shown.length) {
    box.innerHTML = '<p class="hint">No rules match. Your rules are shown first; bundled rules are collapsed until shown or searched.</p>';
  }
  const frag = document.createDocumentFragment();
  shown.forEach(rule => {
    const item = document.createElement("div");
    item.className = "rule-item";
    const head = document.createElement("div");
    head.className = "rule-head";
    const title = document.createElement("strong");
    title.textContent = rule.name;
    const badge = document.createElement("span");
    badge.className = "rule-badge" + (rule.source === "user" ? " user" : "");
    badge.textContent = rule.source === "user" ? "Your rule" : "Bundled";
    head.append(title, badge);
    const meta = document.createElement("div");
    meta.className = "rule-pkg";
    const summaryText = ruleSummary(rule);
    meta.textContent = summaryText;
    item.append(head, meta);
    if (rule.note) {
      const note = document.createElement("p");
      note.className = "rule-note";
      note.textContent = rule.note;
      item.appendChild(note);
    }
    const actions = document.createElement("div");
    actions.className = "rule-actions";
    const edit = document.createElement("button");
    edit.type = "button";
    edit.textContent = rule.source === "user" ? "Edit" : "Copy & edit";
    edit.setAttribute("aria-label",
      (rule.source === "user" ? "Edit rule " : "Copy and edit rule ")
      + rule.name + " (" + summaryText + ")");
    edit.addEventListener("click", () => fillRuleForm(rule));
    actions.appendChild(edit);
    if (rule.source === "user") {
      const del = document.createElement("button");
      del.type = "button";
      del.className = "danger";
      del.textContent = "Delete";
      del.setAttribute("aria-label", "Delete rule " + rule.name
        + " (" + summaryText + ")");
      del.addEventListener("click", async () => {
        const choice = await choiceDialog("Delete rule?",
          "Delete your rule “" + rule.name + "” (" + summaryText + ")?",
          [{ label: "Keep rule", value: "no" },
           { label: "Delete rule", value: "yes", danger: true }]);
        if (choice !== "yes") return;
        saveUserRules(loadUserRules().filter(x => x.id !== rule.id));
        if (editingRuleId === rule.id) clearRuleForm();
        renderRules();
        $("rules-status").textContent = "Rule deleted.";
      });
      actions.appendChild(del);
    }
    item.appendChild(actions);
    frag.appendChild(item);
  });
  box.appendChild(frag);
}
function fillRuleForm(rule) {
  editingRuleId = rule.source === "user" ? rule.id : null;
  editingRuleExtra = {
    keepPermissions: rule.keepPermissions !== false,
    keepComponents: rule.keepComponents !== false,
    warningOnly: rule.warningOnly === true,
    slimClone: rule.slimClone === true,
    minSplitCount: rule.minSplitCount,
    minSizeMb: rule.minSizeMb,
    removedPermissions: (rule.removedPermissions || []).slice(),
    disabledComponents: (rule.disabledComponents || []).slice(),
    iconNote: rule.iconNote || ""
  };
  if (rule.match === "condition") {
    $("rules-status").textContent = "This is a condition rule ("
      + ruleSummary(rule) + "). Enter a package, prefix or keyword "
      + "to save your copy as a rule for those apps; the original "
      + "condition rule is unchanged.";
  }
  $("rule-package").value = rule.package || "";
  $("rule-name").value = rule.name || "";
  $("rule-preset").value = rule.preset;
  $("rule-native").value = rule.nativeHooksMode;
  $("rule-merge-allowed").checked = rule.mergeAllowed === true;
  $("rule-keep-permissions").checked = rule.keepPermissions !== false;
  $("rule-keep-components").checked = rule.keepComponents !== false;
  $("rule-warning-only").checked = rule.warningOnly === true;
  $("rule-slim").checked = rule.slimClone === true;
  $("rule-note").value = rule.note || "";
  $("rule-form-title").textContent = rule.source === "user"
    ? "Edit your rule" : "Copy bundled rule as your rule";
  $("rule-clear").hidden = false;
  $("rule-package").focus();
}
function clearRuleForm() {
  editingRuleId = null;
  editingRuleExtra = null;
  ["rule-package", "rule-name", "rule-note"].forEach(id => { $(id).value = ""; });
  $("rule-preset").value = "balanced";
  $("rule-native").value = "essential";
  $("rule-merge-allowed").checked = false;
  $("rule-keep-permissions").checked = true;
  $("rule-keep-components").checked = true;
  $("rule-warning-only").checked = false;
  $("rule-slim").checked = false;
  $("rule-form-title").textContent = "Add your rule";
  $("rule-clear").hidden = true;
}
function ruleFromForm() {
  const raw = $("rule-package").value.trim();
  if (!raw) return { error: "Enter a package, a prefix ending with ., or a keyword." };
  let match = "contains";
  if (PKG_RE.test(raw)) match = "exact";
  else if (/^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)*\.$/.test(raw)) match = "prefix";
  else if (!/^[a-zA-Z0-9_.-]+$/.test(raw))
    return { error: "Use a package like com.example.app, a prefix like com.example., or a simple keyword." };
  const rule = sanitizeRule({
    id: editingRuleId || ("user-" + Date.now()),
    name: $("rule-name").value.trim() || raw,
    match, package: raw,
    preset: $("rule-preset").value,
    nativeHooksMode: $("rule-native").value,
    mergeAllowed: $("rule-merge-allowed").checked,
    keepPermissions: $("rule-keep-permissions").checked,
    keepComponents: $("rule-keep-components").checked,
    warningOnly: $("rule-warning-only").checked,
    slimClone: $("rule-slim").checked,
    removedPermissions: $("rule-keep-permissions").checked ? []
      : (editingRuleExtra ? (editingRuleExtra.removedPermissions || []) : []),
    disabledComponents: $("rule-keep-components").checked ? []
      : (editingRuleExtra ? (editingRuleExtra.disabledComponents || []) : []),
    iconNote: editingRuleExtra ? editingRuleExtra.iconNote : "",
    note: $("rule-note").value.trim()
  }, "user");
  return rule ? { rule } : { error: "That rule is not valid. Check the package name." };
}
$("rule-save").addEventListener("click", async () => {
  const { rule, error } = ruleFromForm();
  if (error) { $("rules-status").textContent = error; toast(error); return; }
  const clash = loadUserRules().find(x => x.id !== rule.id
    && x.match === rule.match
    && x.package.toLowerCase() === rule.package.toLowerCase());
  if (clash) {
    const choice = await choiceDialog("Replace existing rule?",
      "You already have a rule “" + clash.name + "” for "
      + clash.match + ": " + clash.package
      + ". Replace it with this rule? Learned removed-permission and "
      + "disabled-component lists from the form are kept.",
      [{ label: "Keep existing rule", value: "no" },
       { label: "Replace rule", value: "yes", primary: true }]);
    if (choice !== "yes") return;
  }
  const rules = loadUserRules().filter(x => x.id !== rule.id
    && !(x.match === rule.match
      && x.package.toLowerCase() === rule.package.toLowerCase()));
  rules.push(rule);
  if (!saveUserRules(rules)) {
    toast("Could not save the rule (storage full).");
    return;
  }
  clearRuleForm();
  renderRules();
  $("rules-status").textContent = "Rule saved: " + ruleSummary(rule) + ".";
  toast("Compatibility rule saved.");
});
$("rule-clear").addEventListener("click", clearRuleForm);
$("rules-export").addEventListener("click", async () => {
  const rules = loadUserRules();
  if (!rules.length) { toast("No rules of your own to export yet. Bundled rules ship with EchoApp."); return; }
  try {
    const result = await withLoading("Exporting rules…", "Choose where to save your compatibility rules.", async () => {
      const payload = JSON.stringify({
        app: "EchoApp", kind: "compatibility-rules", version: 1,
        exportedAt: new Date().toISOString(), rules
      }, null, 2);
      const r = await bridgeCall("exportTextFile", datedName("echoapp-rules", ".json"), payload);
      if (!r.ok) { toast(friendlyError(r.error)); return; }
      $("rules-status").textContent = r.message || "Rules exported.";
      toast(r.message || "Rules exported.");
    });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
  } catch (e) { toast(friendlyError(e)); }
});
$("rules-import").addEventListener("click", async () => {
  try {
    const result = await withLoading("Importing rules…", "Choose an EchoApp rules JSON file.", async () => {
      const r = await bridgeCall("importTextFile");
      if (!r.ok) { toast(friendlyError(r.error)); return; }
      let parsed;
      try { parsed = JSON.parse(r.content || ""); }
      catch (e) { toast("That file is not valid JSON."); return; }
      const incoming = Array.isArray(parsed) ? parsed
        : (parsed && parsed.kind === "compatibility-rules" && Array.isArray(parsed.rules)
          ? parsed.rules : null);
      if (!incoming) { toast("That file does not contain EchoApp compatibility rules."); return; }
      if (parsed && Number.isFinite(parsed.version) && parsed.version > 1) {
        toast("That file was made by a newer EchoApp version and cannot be imported here.");
        return;
      }
      if (incoming.length > 1000) { toast("That file contains too many rules. Import stopped."); return; }
      const rules = loadUserRules();
      let added = 0, replaced = 0, invalid = 0;
      incoming.forEach(raw => {
        const rule = sanitizeRule(raw, "user");
        if (!rule || rule.match === "condition") { invalid++; return; }
        const idx = rules.findIndex(x => x.id === rule.id
          || (x.match === rule.match
            && x.package.toLowerCase() === rule.package.toLowerCase()));
        if (idx >= 0) { rules[idx] = rule; replaced++; }
        else { rules.push(rule); added++; }
      });
      let truncated = 0;
      if (rules.length > 1000) {
        truncated = rules.length - 1000;
        rules.length = 1000;
      }
      const saved = saveUserRules(rules);
      renderRules();
      const summary = "Imported " + added + " new rule(s), replaced " + replaced
        + (invalid ? ", skipped " + invalid + " invalid" : "")
        + (truncated ? ", " + truncated + " over the 1000-rule limit not kept" : "") + "."
        + (saved ? "" : " Warning: rules could not be saved (storage full).");
      $("rules-status").textContent = summary;
      toast(summary);
    });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
  } catch (e) { toast(friendlyError(e)); }
});
$("log-save-rule").addEventListener("click", async () => {
  const c = currentLogClone;
  if (!c || !c.originalPackage || !c.options) return;
  const existing = loadUserRules().find(x => x.match === "exact"
    && x.package.toLowerCase() === c.originalPackage.toLowerCase());
  if (existing) {
    const choice = await choiceDialog("Replace your rule?",
      "You already have a rule for " + c.originalPackage
      + ". Replace it with this clone's options (including its removed permissions/components)?",
      [{ label: "Keep existing rule", value: null },
       { label: "Replace rule", value: "yes", primary: true }]);
    if (choice !== "yes") return;
  }
  const saved = saveLearnedRule(c.originalPackage, c.options);
  toast(saved ? "Rule saved for " + c.originalPackage + "."
    : "Could not save the rule (storage full).");
  if (saved) closeLogModal();
});
["opt-hex-entry", "opt-hex-find", "opt-hex-replace", "opt-min-sdk", "opt-target-sdk",
   "opt-intent-scheme", "opt-intent-host", "opt-version-code"]
  .forEach(id => $(id).addEventListener("input", () => {
    markPresetCustom();
    $("hex-note").textContent = validateAdvancedOptions().message;
  }));
try { renderRules(); } catch (e) { /* init must not stop script */ }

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
    options.removePermissions = (sel.permissions || []).filter(perm =>
      SENSITIVE_PERMISSIONS.includes(perm.split(".").pop()));
    options.allowBackup = false;
    options.usesCleartextTraffic = false;
    options.debuggable = false;
  }
  return options;
}

// Intent-filter list (stage 14): checkbox = remove from clone.
function renderIntentFilters(filters) {
  const box = $("filter-list");
  box.innerHTML = "";
  if (!filters.length) {
    box.innerHTML = '<p class="hint">This app declares no intent filters.</p>';
    return;
  }
  filters.forEach(f => {
    const label = document.createElement("label");
    label.className = "perm-item filter-item";
    const cb = document.createElement("input");
    cb.type = "checkbox";
    cb.value = f.key;
    const meta = document.createElement("span");
    meta.className = "filter-meta";
    const title = document.createElement("strong");
    title.textContent = (f.component || "(unnamed)")
      + (f.launcher ? "  [launcher]" : "") + (f.deepLink ? "  [deep link]" : "");
    const detail = document.createElement("small");
    detail.textContent = [f.actions, f.categories, f.data]
      .filter(Boolean).join(" · ");
    meta.append(title, detail);
    label.append(cb, meta);
    box.appendChild(label);
  });
}

// Drawable replacement (stage 14): entry name -> picked image data URI.
function renderDrawables(drawables, meta) {
  sourceDrawables = drawables;
  drawableReplacementMap = {};
  const note = $("drawable-note");
  note.textContent = drawables.length
    ? drawables.length + " drawable image" + (drawables.length === 1 ? "" : "s")
      + " can be replaced"
      + (meta && meta.drawableCount > drawables.length
        ? " (showing first " + drawables.length + " of " + meta.drawableCount + ")"
        : "")
      + ". Picked images are resized to each entry."
    : "No replaceable drawable images found in this app.";
  renderDrawableRows();
}
function renderDrawableRows() {
  const q = $("drawable-search").value.trim().toLowerCase();
  const box = $("drawable-list");
  box.innerHTML = "";
  const shown = sourceDrawables.filter(d => !q || d.name.toLowerCase().includes(q));
  if (!shown.length) {
    box.innerHTML = '<p class="hint">No drawables match.</p>';
    return;
  }
  shown.slice(0, 100).forEach(d => {
    const row = document.createElement("div");
    row.className = "resource-row";
    const name = document.createElement("span");
    name.className = "res-name";
    name.textContent = d.name;
    const size = document.createElement("span");
    size.className = "res-hex";
    size.textContent = d.sizeBytes ? Math.max(1, Math.round(d.sizeBytes / 1024)) + " KB" : "";
    const btn = document.createElement("button");
    const replaced = !!drawableReplacementMap[d.name];
    btn.textContent = replaced ? "Replaced — clear" : "Replace…";
    btn.setAttribute("aria-label", (replaced
      ? "Clear replacement for drawable " : "Replace drawable ")
      + d.name);
    btn.classList.toggle("replaced", replaced);
    btn.addEventListener("click", async () => {
      if (drawableReplacementMap[d.name]) {
        delete drawableReplacementMap[d.name];
        markPresetCustom();
        renderDrawableRows();
        updateOptionsSummary();
        return;
      }
      const gen = sourceGen;
      try {
        const result = await withLoading("Opening image picker…",
          "Choose a replacement for " + d.name + ".", async () => {
          const r = await bridgeCall("pickIcon");
          if (!r.ok) { toast(friendlyError(r.error)); return; }
          const uri = await downscaleDataUri(r.icon, 1024);
          if (gen !== sourceGen) { toast("Source changed while picking; drawable not applied."); return; }
          drawableReplacementMap[d.name] = uri;
          markPresetCustom();
          renderDrawableRows();
          updateOptionsSummary();
          toast("Drawable will be replaced in the clone.");
        });
        if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
      } catch (e) { toast(friendlyError(e)); }
    });
    row.append(name, size, btn);
    box.appendChild(row);
  });
  if (shown.length > 100) {
    const more = document.createElement("p");
    more.className = "hint";
    more.textContent = "Showing 100 of " + shown.length + " drawables. Search to narrow down.";
    box.appendChild(more);
  }
}
$("drawable-search").addEventListener("input",
  debounce(renderDrawableRows, 150));
$("drawable-list").innerHTML = '<p class="hint">Pick a source app to list its drawables.</p>';

// Clone records export/import (stage 14). Paths are device-specific
// and stripped; options, presets and logs travel with the record.
$("records-export").addEventListener("click", async () => {
  const records = load().map(c => {
    const copy = Object.assign({}, c);
    delete copy.path;
    delete copy.paths;
    return copy;
  });
  if (!records.length) { toast("No clone records to export yet."); return; }
  const payload = JSON.stringify({
    app: "EchoApp", kind: "clone-records", version: 1,
    exportedAt: new Date().toISOString(), records
  }, null, 2);
  try {
    const result = await withLoading("Exporting clone records…",
      "Choose where to save the JSON file.", async () => {
      const r = await bridgeCall("exportRecords", payload);
      if (!r.ok) { toast(friendlyError(r.error)); return; }
      $("records-status").textContent =
        records.length + " clone record(s) exported.";
      toast(r.message || "Clone records exported.");
    });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
  } catch (e) { toast(friendlyError(e)); }
});
$("records-import").addEventListener("click", async () => {
  try {
    const result = await withLoading("Importing clone records…",
      "Choose an EchoApp clone-records JSON file.", async () => {
      const r = await bridgeCall("importRecords");
      if (!r.ok) { toast(friendlyError(r.error)); return; }
      const outcome = importRecordsPayload(r.content, null);
      if (outcome) {
        $("records-status").textContent = outcome.summary
          + " Imported clones have no local APK file until updated or recreated.";
        toast(outcome.summary);
      }
    });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
  } catch (e) { toast(friendlyError(e)); }
});


// --- Stage 15: merge splits, splash, forced locale, bundle, data ---
function renderLocales(locales, meta) {
  const select = $("opt-force-locale");
  select.innerHTML = '<option value="">Keep device language</option>';
  locales.forEach(locale => {
    const opt = document.createElement("option");
    opt.value = locale;
    opt.textContent = locale;
    select.appendChild(opt);
  });
  select.value = ""; // per-source option: reset for every new source
  $("locale-note").textContent = locales.length
    ? "Languages in this app: " + locales.join(", ")
      + ". Forcing repoints string resources; apps with their own language picker may ignore it."
    : "This app has no localized string resources to force.";
  $("splash-note").textContent = meta && meta.splashEntryCount
    ? meta.splashEntryCount + " splash/window-background entr"
      + (meta.splashEntryCount === 1 ? "y" : "ies")
      + " can be patched. No activity is injected."
    : "No splash/window-background drawable found; splash color may still patch a splash color resource. No activity is injected.";
}
$("pick-splash").addEventListener("click", async () => {
  const gen = sourceGen;
  try {
    const result = await withLoading("Opening image picker…", "Choose a replacement splash image.", async () => {
      const r = await bridgeCall("pickIcon");
      if (!r.ok) { toast(friendlyError(r.error)); return; }
      const uri = await downscaleDataUri(r.icon, 1024);
      if (gen !== sourceGen) { toast("Source changed while picking; splash image not applied."); return; }
      splashImageDataUri = uri;
      markPresetCustom();
      $("reset-splash").hidden = false;
      updateOptionsSummary();
      toast("Splash image will be replaced in the clone.");
    });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
  } catch (e) { toast(friendlyError(e)); }
});
$("reset-splash").addEventListener("click", () => {
  splashImageDataUri = null;
  $("reset-splash").hidden = true;
  markPresetCustom();
  updateOptionsSummary();
});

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
      const scopeNote = "\n\nScope: credential-encrypted (CE) private data only. "
        + "Device-encrypted storage, external app files and other users' data cannot be read by run-as."
        + (info.running ? "\n\nWarning: this clone appears to be running. Force-stop it first." : "");
      const choice = await choiceDialog("Clone data", info.message + scopeNote, [
        { label: "Cancel", value: null },
        { label: "Import .tar…", value: "import" },
        { label: "Export .tar…", value: "export", primary: true }
      ]);
      if (choice === "export") {
        setLoading("Exporting clone data…", "Exporting CE private data for " + c.name + " #" + c.number + ".");
        const r = await bridgeCall("exportCloneData", c.pkg);
        toast(r.ok ? r.message : friendlyError(r.error));
      } else if (choice === "import") {
        const sure = await choiceDialog("Import clone data?",
          "Import private data from a .tar file into " + c.name + " #" + c.number
          + "? Existing clone data will be replaced (not merged). "
          + "Force-stop the clone first so it cannot recreate files "
          + "during the import.",
          [{ label: "Cancel", value: null },
           { label: "Import", value: "yes", danger: true }]);
        if (sure !== "yes") return;
        setLoading("Importing clone data…", "Replacing CE private data for " + c.name + " #" + c.number + ".");
        const r = await bridgeCall("importCloneData", c.pkg);
        toast(r.ok ? r.message : friendlyError(r.error));
      }
    });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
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
  clean.replacementIconDataUri = imageOk(o.replacementIconDataUri) ? o.replacementIconDataUri : "";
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
  catch (e) { toast("That file is not valid JSON."); return null; }
  let incoming;
  if (Array.isArray(parsed)) {
    incoming = parsed;
  } else if (parsed && typeof parsed === "object"
      && (parsed.kind === "clone-records" || parsed.kind === "clone-bundle")
      && Array.isArray(parsed.records)) {
    if (parsed.version != null
        && (!Number.isInteger(parsed.version) || parsed.version < 1
          || parsed.version > 1)) {
      toast("That file has an unsupported records version and cannot be imported here.");
      return null;
    }
    incoming = parsed.records;
  } else {
    toast("That file does not contain EchoApp clone records.");
    return null;
  }
  if (incoming.length > 500) {
    toast("That file contains too many records (" + incoming.length + "). Import stopped.");
    return null;
  }
  const mode = $("records-import-mode").value;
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
      options: sanitizeImportedOptions(rec.options),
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
  const summary = "Imported " + added + " new, " + overwritten
    + " overwritten, " + skipped + " skipped (already exists)"
    + (invalid ? ", " + invalid + " invalid" : "") + "."
    + (saved ? saveWarningText()
      : " Warning: records could not be saved (storage full), so this import will be lost on restart.");
  return { summary, added, overwritten, skipped, invalid, withApk, saved,
    keptBundlePkgs };
}

$("bundle-export").addEventListener("click", async () => {
  const records = load();
  if (!records.length) { toast("No clone records to export yet."); return; }
  if (!(await bundleSignerPreflight(records))) return;
  const payload = JSON.stringify({
    app: "EchoApp", kind: "clone-bundle", version: 1,
    exportedAt: new Date().toISOString(), records
  });
  try {
    const result = await withLoading("Exporting clone bundle…",
      "Packing records and clone APK files. Private data and signing key are not included.",
      async () => {
        const r = await bridgeCall("exportCloneBundle", payload);
        if (!r.ok) { toast(friendlyError(r.error)); return; }
        $("bundle-status").textContent = r.message || "Clone bundle exported.";
        toast(r.message || "Clone bundle exported.");
      });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
  } catch (e) { toast(friendlyError(e)); }
});
$("bundle-import").addEventListener("click", async () => {
  try {
    const result = await withLoading("Importing clone bundle…",
      "Choose an EchoApp clone bundle ZIP file.", async () => {
        const r = await bridgeCall("importCloneBundle");
        if (!r.ok) { toast(friendlyError(r.error)); return; }
        // Bundle APKs are extracted to a staging directory first.
        // Only packages whose record is actually kept (added or
        // overwritten) are moved into clones/imported; invalid,
        // skipped and record-less APKs are deleted with the staging
        // directory, so they cannot orphan or block a re-import.
        const stagingDir = r.stagingDir || "";
        const bundleWarnings = Array.isArray(r.warnings) ? r.warnings : [];
        const outcome = importRecordsPayload(r.content, r.apkPaths || {});
        if (!outcome || !outcome.saved) {
          if (stagingDir) {
            try { await bridgeCall("discardBundleImport", stagingDir); }
            catch (e) { /* staging is cleaned on next startup */ }
          }
          if (outcome) {
            $("bundle-status").textContent = outcome.summary;
            toast(outcome.summary);
          }
          return;
        }
        let finalizeNote = "";
        let finalizeResult = null;
        if (stagingDir) {
          try {
            const fin = await bridgeCall("finalizeBundleImport", stagingDir,
              JSON.stringify((outcome.keptBundlePkgs || []).map(pkg => ({
                pkg,
                // Full count incl. trailing incomplete placeholders.
                parts: Array.isArray((r.apkPaths || {})[pkg])
                  ? r.apkPaths[pkg].length : 0
              }))));
            finalizeResult = fin;
            if (fin.ok && fin.apkPaths) {
              // Point kept records at their final imported paths.
              const list = load();
              let changed = false;
              Object.keys(fin.apkPaths).forEach(pkg => {
                const rec = list.find(x => x.pkg === pkg);
                const paths = fin.apkPaths[pkg];
                if (rec && Array.isArray(paths) && paths.length) {
                  rec.paths = paths.map(x => typeof x === "string" ? x : "");
                  rec.path = rec.paths.find(Boolean);
                  rec.incomplete = rec.paths.some(x => !x);
                  rec.splitCount = paths.length - 1;
                  changed = true;
                }
              });
              if (changed) save(list);
              if (fin.warnings && fin.warnings.length) {
                finalizeNote = " " + fin.warnings.join(" ");
              }
            } else {
              finalizeNote = " Bundle APK files could not be moved into "
                + "place (" + (fin.error || "unknown error") + "); "
                + "re-import the bundle to retry.";
            }
          } catch (e) {
            finalizeNote = " Bundle APK files could not be moved into "
              + "place (" + e.message + "); re-import the bundle to retry.";
          }
        }
        renderClones();
        const extrasInput = Object.assign({}, r);
        if (finalizeResult && finalizeResult.hasEncryptedKey) {
          extrasInput.hasEncryptedKey = true;
        }
        const extraNote = await handleBundleExtras(extrasInput);
        const warnNote = (extraNote ? extraNote + " " : "")
          + (bundleWarnings.length ? bundleWarnings.join(" ") : "");
        $("bundle-status").textContent = outcome.summary
          + (outcome.withApk
            ? " " + outcome.withApk + " clone APK file(s) from the bundle are ready to install."
            : " No clone APK files were included for the imported records; update or recreate them to install.")
          + warnNote + finalizeNote;
        toast(outcome.summary + warnNote + finalizeNote);
      });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
  } catch (e) { toast(friendlyError(e)); }
});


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
      toast("Warning: native state mirror failed (" + friendlyError(r.error)
        + "). Records/rules are still in local storage.");
    }
  } catch (e) {
    if (!mirrorWarned && window.LocalClone) {
      mirrorWarned = true;
      toast("Warning: native state mirror unavailable. Records/rules are still in local storage.");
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
    btn.textContent = "Stop after current";
  }
}
$("loading-stop").addEventListener("click", () => {
  stopAfterCurrent = true;
  $("loading-stop").disabled = true;
  $("loading-stop").textContent = "Stopping after current…";
});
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
function refreshInstallPermission() {
  const el = $("install-permission-status");
  if (!el) return;
  el.textContent = !window.LocalClone
    ? "Install permission: unavailable in preview. Open EchoApp on your phone to install clones."
    : canInstallNow()
      ? "Install permission: allowed. EchoApp can open the installer for your clones."
      : "Install permission: not allowed yet. Allow “Install unknown apps” for EchoApp, then tap Check again. Your source and options stay as they are.";
}
async function ensureInstallPermission() {
  refreshInstallPermission();
  if (canInstallNow()) return true;
  const choice = await choiceDialog("Install permission needed",
    "Android has not allowed EchoApp to install apps yet. Open the permission settings, allow EchoApp, come back and tap Create/Clone again — your source and options are kept. Or build the clone now and install it later from Cloned.",
    [{ label: "Cancel", value: null },
     { label: "Build anyway", value: "build" },
     { label: "Open settings", value: "settings", primary: true }]);
  if (choice === "settings") {
    try { window.LocalClone.openInstallSettings(); } catch (e) { /* preview */ }
    toast("Allow EchoApp to install unknown apps, then tap Create again. Nothing was lost.");
    return false;
  }
  return choice === "build";
}
async function warnFirstDeviceKey() {
  try { await refreshKeyStatus(); } catch (e) { /* preview */ }
  if (keyMode === "device" && !keyFingerprint
      && !safeGet("echoapp-device-key-warned")) {
    const choice = await choiceDialog("First clone signing key",
      "No signing key exists yet. This clone will create a device key, which can never be exported. "
      + "If you may reinstall EchoApp or change phones, cancel and create an exportable key in Settings first, then back it up.",
      [{ label: "Cancel", value: null },
       { label: "Create device key and clone", value: "yes", primary: true }]);
    if (choice !== "yes") return false;
    safeSet("echoapp-device-key-warned", "1");
  }
  return true;
}
async function preflightCreate() {
  $("create-error").textContent = "";
  if ($("opt-hide-launcher").checked && $("opt-shortcut-alias").checked) {
    const choice = await choiceDialog("Hide + shortcut alias",
      "“Hide from launcher” removes the launcher entry while “Shortcut alias” adds one. The alias may be the only way to open the clone. Continue?",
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
          "Build + install may need about " + Math.round(estimate / 1048576)
          + " MB free; about " + Math.round(info.freeBytes / 1048576)
          + " MB is free. Free space or turn on Slim clone first?",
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
async function refreshStoragePanel() {
  refreshInstallPermission();
  const el = $("storage-status");
  if (!el) return;
  try {
    const info = await bridgeCall("storageInfo");
    if (!info.ok) { el.textContent = "Storage: " + friendlyError(info.error); return; }
    el.textContent = "Storage — clones " + fmtMb(info.clonesBytes)
      + ", input " + fmtMb(info.inputBytes)
      + ", temp/cache " + fmtMb(info.tempBytes)
      + ", state " + fmtMb(info.stateBytes)
      + ", signing " + fmtMb(info.signingBytes)
      + " (of which pending " + fmtMb(info.pendingBytes) + ")"
      + ", free " + fmtMb(info.freeBytes)
      + (info.freeSpacePath ? " at " + info.freeSpacePath : "")
      + "."
      + (info.pendingOpCorrupt
        ? " A corrupt previous-operation record was found and cleared." : "");
    if (info.startupNotice) {
      showResultSummary("Previous operation", info.startupNotice);
    }
  } catch (e) {
    el.textContent = "Storage: unavailable in preview.";
  }
}
$("install-permission-open").addEventListener("click", () => {
  try { window.LocalClone.openInstallSettings(); } catch (e) { toast("Open Android Settings and allow EchoApp to install unknown apps."); }
});
$("install-permission-check").addEventListener("click", () => {
  refreshInstallPermission();
  toast(!window.LocalClone
    ? "Install permission cannot be checked in preview."
    : canInstallNow() ? "Install permission is allowed."
      : "Install permission is still not allowed.");
});
$("storage-refresh").addEventListener("click", refreshStoragePanel);
$("storage-cleanup").addEventListener("click", async () => {
  const choice = await choiceDialog("Clean orphan temp files?",
    "Deletes EchoApp temp/cache files, stale staging and old input copies. Clone APKs and records are not touched.",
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
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
    refreshStoragePanel();
  } catch (e) { toast(friendlyError(e)); }
});
async function offerOrphanRebuild(manual) {
  try {
    const r = await bridgeCall("scanOrphanClones");
    if (!r.ok || !Array.isArray(r.clones) || !r.clones.length) {
      if (manual) toast("No EchoApp-managed clone APKs found.");
      return;
    }
    const scanNote = (r.truncated
        ? " Scan was truncated, so some clone APKs may be missing." : "")
      + (r.unreadable
        ? " " + r.unreadable + " APK file(s) could not be read." : "");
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
          ? "No valid orphan clone sets to rebuild. Invalid: "
            + invalid.join(", ") + "."
          : "All managed clone APKs already have records.")
          + scanNote);
      }
      return;
    }
    const choice = await choiceDialog("Rebuild clone records?",
      (rebuildPkgs.length
        ? "Found " + rebuildPkgs.length
          + " clone APK set(s) without records: "
          + rebuildPkgs.join(", ") + ". " : "")
      + (repairPkgs.length
        ? repairPkgs.length
          + " known record(s) can have their APK paths repaired: "
          + repairPkgs.join(", ") + ". " : "")
      + (invalid.length
        ? "Invalid sets will be skipped: " + invalid.join(", ") + ". " : "")
      + "Rebuild/repair records? Options/log from before cannot be recovered."
      + scanNote,
      [{ label: "Not now", value: null },
       { label: "Rebuild records", value: "yes", primary: true }]);
    if (choice !== "yes") return;
    const list = load();
    rebuildPkgs.forEach(pkg => {
      const { parts, base, match, number } = valid[pkg];
      list.push({
        name: (base.label || pkg).slice(0, 100),
        number,
        pkg, label: base.label || pkg,
        path: base.path, paths: parts.map(part => part.path),
        splitNames: parts.slice(1).map(part => part.splitName || ""),
        splitCount: parts.length - 1,
        incomplete: false,
        sizeBytes: parts.reduce((sum, part) => sum + (part.sizeBytes || 0), 0),
        status: "imported",
        created: new Date().toISOString(),
        originalPackage: match ? match[1] : "",
        sourceVersionCode: base.versionCode || 0,
        sourceVersionName: base.versionName || "",
        signerFingerprint: base.signerFingerprint || undefined,
        options: null,
        log: ["Record rebuilt from managed clone APKs after local state loss."]
      });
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
      rec.sizeBytes = parts.reduce(
        (sum, part) => sum + (part.sizeBytes || 0), 0);
      if (!rec.signerFingerprint && base.signerFingerprint) {
        rec.signerFingerprint = base.signerFingerprint;
      }
      rec.log = capLog((rec.log || []).concat(
        ["APK paths repaired from managed clone files."]));
    });
    if (!save(list)) {
      toast("Could not save rebuilt clone records (storage full). "
        + "Free space and scan again; no records were changed.");
      return;
    }
    renderClones();
    toast("Rebuilt " + rebuildPkgs.length + " and repaired "
      + repairPkgs.length + " clone record(s)."
      + (invalid.length ? " Skipped invalid: " + invalid.join(", ") : "")
      + scanNote);
  } catch (e) {
    if (manual) toast(friendlyError(e));
  }
}
$("orphan-scan").addEventListener("click", () => offerOrphanRebuild(true));
$("key-warning-dismiss").addEventListener("click", async () => {
  try { await bridgeCall("clearKeyWarning"); } catch (e) { /* preview */ }
  $("key-warning").hidden = true;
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
  // Real clone icon when installed/readable; letter fallback stays.
  setTimeout(() => { if (box.isConnected) loadIcon(box); }, 0);
}
async function rebuildClone(c) {
  if (!c.originalPackage) {
    const choice = await choiceDialog("Original app unknown",
      "This record does not know its original package, so EchoApp cannot rebuild it automatically. "
      + "Pick the original installed app or APK on the Create screen, set the clone package to "
      + c.pkg + " (clone number " + c.number + "), and create it again with the same signing key so it installs over this clone.",
      [{ label: "Cancel", value: null },
       { label: "Open Create", value: "create", primary: true }]);
    if (choice === "create") {
      go("create");
      showCreateError("Pick the original app/APK, then set the new package to "
        + c.pkg + " before creating.", "pick-apk");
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
      toast("Could not save default options for this clone (storage full).");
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
      "Pick a source first — options are disabled until then and reset for each new source.";
  }
}
function updateContextualOptions() {
  const merge = $("opt-merge-splits");
  if (merge) {
    merge.disabled = !picked || !picked.splitCount;
    if (merge.disabled) merge.checked = false;
  }
  const splashPick = $("pick-splash");
  if (splashPick) {
    const noSplash = !picked || !(picked.splashEntryCount > 0);
    splashPick.disabled = noSplash;
    splashPick.textContent = noSplash
      ? "Replace splash image… (no splash drawable found)"
      : "Replace splash image…";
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
  const filters = document.querySelectorAll("#filter-list input:checked").length;
  if (filters) parts.push(filters + " intent filter(s) removed");
  if (usePickedIcon) parts.push("replacement icon");
  if (typeof tintEnabled !== "undefined" && tintEnabled) parts.push("icon tint " + ($("icon-tint").value || "").toUpperCase());
  if ($("icon-gray").checked) parts.push("grayscale icon");
  if ($("icon-flip").checked) parts.push("flipped icon");
  if (+$("icon-rotate").value) parts.push("icon rotated " + $("icon-rotate").value + "°");
  if ($("icon-badge").checked) parts.push("number badge");
  if (splashImageDataUri) parts.push("replacement splash image");
  if ($("opt-splash-color-enabled").checked) parts.push("splash color " + ($("opt-splash-color").value || "").toUpperCase());
  if ($("opt-merge-splits").checked) parts.push("merge splits");
  if ($("opt-slim-clone").checked) parts.push("slim clone");
  const native = (document.querySelector(
    'input[name="native-hooks"]:checked') || {}).value;
  if (native) parts.push("native libraries: " + native);
  if ($("opt-version-name").value.trim()) parts.push("version name override");
  if ($("opt-version-code").value.trim()) parts.push("version code override");
  if ($("opt-orientation").value !== "-2") parts.push("orientation override");
  if ($("opt-hide-launcher").checked) parts.push("hidden from launcher");
  if ($("opt-debuggable").value) parts.push("debuggable " + $("opt-debuggable").value);
  [["opt-allow-backup", "allow backup"], ["opt-large-heap", "large heap"],
   ["opt-cleartext", "cleartext traffic"], ["opt-resizeable", "resizeable"],
   ["opt-hw-accel", "hardware acceleration"], ["opt-rtl", "RTL support"],
   ["opt-extract-libs", "extract native libs"],
   ["opt-exclude-recents", "exclude from recents"]].forEach(([id, label]) => {
    if ($(id).value) parts.push(label + " " + $(id).value);
  });
  if ($("opt-remove-deeplinks").checked) parts.push("deep-link filters removed");
  if ($("opt-intent-scheme").value.trim()) parts.push("deep-link scheme override");
  if ($("opt-intent-host").value.trim()) parts.push("deep-link host override");
  if ($("opt-min-sdk").value.trim()) parts.push("min SDK override");
  if ($("opt-target-sdk").value.trim()) parts.push("target SDK override");
  if ($("opt-theme-style").value) parts.push("theme style override");
  if ($("opt-shortcut-alias").checked) parts.push("shortcut alias");
  if ($("opt-hex-entry").value.trim()) parts.push("hex replacement");
  if ($("opt-force-locale").value) {
    parts.push("forced locale " + $("opt-force-locale").value);
  }
  el.textContent = parts.length
    ? "Changes from original: " + parts.join(", ") + "."
    : "Changes from original: none yet (preset defaults only).";
}
function resetManualOptionsForPreset() {
  // A preset is a full reset of manual choices, not a partial overlay.
  $("opt-version-name").value = "";
  $("opt-version-code").value = "";
  $("opt-merge-splits").checked = false;
  $("opt-slim-clone").checked = false;
  $("opt-shortcut-alias").checked = false;
  $("opt-min-sdk").value = "";
  $("opt-target-sdk").value = "";
  $("opt-theme-style").value = "";
  $("opt-hex-entry").value = "";
  $("opt-hex-find").value = "";
  $("opt-hex-replace").value = "";
  $("hex-note").textContent = "";
  $("opt-force-locale").value = "";
  $("opt-splash-color-enabled").checked = false;
  splashImageDataUri = null;
  $("reset-splash").hidden = true;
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
  $("opt-remove-deeplinks").checked = false;
  $("opt-intent-scheme").value = "";
  $("opt-intent-host").value = "";
  document.querySelectorAll("#filter-list input:checked")
    .forEach(el => { el.checked = false; });
  stringEditsMap = {};
  colorEditsMap = {};
  drawableReplacementMap = {};
  if (sourceColors.length || sourceStrings.length) {
    renderResources(sourceColors, sourceStrings, sourceMeta);
  }
  if (sourceDrawables.length) renderDrawableRows();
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
      + (visible.has(a.packageName) ? "" : " [hidden by search]")
      + (rule ? " — rule overrides preset: " + rule.name
          + " (" + rule.preset + ")" : " — preset " + preset)
      + (a.splitCount ? " — split app" : "")
      + (a.archived ? " — WARNING archived" : "")
      + (a.enabled === false ? " — WARNING disabled" : "");
  });
  const choice = await choiceDialog("Bulk clone preflight",
    lines.concat(extraLines).join("\n")
    + "\n\nEach clone opens the installer in turn. You can stop after the current one from the loading screen.",
    [{ label: "Cancel", value: null },
     { label: "Clone " + apps.length + " app(s)", value: "yes", primary: true }]);
  return choice === "yes";
}
async function bundleSignerPreflight(records) {
  try { await refreshKeyStatus(); } catch (e) { /* preview */ }
  const fps = [...new Set(records.map(c => c.signerFingerprint).filter(Boolean))];
  $("bundle-status").textContent = "Signer fingerprint: "
    + (keyFingerprint ? keyFingerprint.slice(0, 23) + "…" : "unknown")
    + (fps.length ? " · record signer(s): "
      + fps.map(fp => fp.slice(0, 11) + "…").join(", ") : "");
  if (keyFingerprint && fps.some(fp => normalizeFingerprint(fp) !== normalizeFingerprint(keyFingerprint))) {
    const choice = await choiceDialog("Different signer",
      "Some clone records were signed with a different key than the current one. "
      + "They will not install over clones signed with the current key. Export anyway?",
      [{ label: "Cancel", value: null },
       { label: "Export anyway", value: "yes", primary: true }]);
    return choice === "yes";
  }
  return true;
}
async function handleBundleExtras(r) {
  const notes = [];
  if (r.rules) {
    try {
      const parsed = JSON.parse(r.rules);
      const incoming = Array.isArray(parsed) ? parsed
        : (parsed && Array.isArray(parsed.rules) ? parsed.rules : []);
      const rules = loadUserRules();
      let count = 0;
      incoming.slice(0, 1000).forEach(raw => {
        const rule = sanitizeRule(raw, "user");
        if (!rule || rule.match === "condition") return;
        const idx = rules.findIndex(x => x.id === rule.id
          || (x.match === rule.match
            && x.package.toLowerCase() === rule.package.toLowerCase()));
        if (idx >= 0) rules[idx] = rule;
        else rules.push(rule);
        count++;
      });
      if (count && saveUserRules(rules.slice(0, 1000))) {
        renderRules();
        notes.push("Imported " + count + " rule(s) from the backup.");
      }
    } catch (e) { notes.push("Backup rules could not be read."); }
  }
  if (r.backupManifest) {
    try {
      const manifest = JSON.parse(r.backupManifest);
      if (manifest.signerFingerprint) {
        notes.push("Backup signer fingerprint "
          + String(manifest.signerFingerprint).slice(0, 23) + "…");
        if (keyFingerprint
            && normalizeFingerprint(manifest.signerFingerprint)
              !== normalizeFingerprint(keyFingerprint)) {
          notes.push("Warning: backup signer differs from the current key; clones may not install over existing ones.");
        }
      }
    } catch (e) { /* manifest is informational */ }
  }
  if (r.hasEncryptedKey) {
    notes.push("This backup contains an encrypted signing key. Enter its password in “Backup key password”, then tap “Apply imported backup key”, or discard it if you do not want to keep it pending.");
    const btn = $("apply-backup-key");
    if (btn) btn.hidden = false;
    const discard = $("discard-backup-key");
    if (discard) discard.hidden = false;
  }
  return notes.join(" ");
}
$("full-backup-export").addEventListener("click", async () => {
  const records = load();
  if (!records.length) { toast("No clone records to back up yet."); return; }
  if (!(await bundleSignerPreflight(records))) return;
  const includeKey = $("backup-include-key").checked;
  const password = $("backup-key-password").value;
  if (includeKey && password.length < 12) {
    toast("Enter a backup key password of at least 12 characters first.");
    $("backup-key-password").focus();
    return;
  }
  if (includeKey && !keyHasExportable) {
    toast("No exportable key to include. The device key cannot be exported; create an exportable key first or export without the key.");
    return;
  }
  const payload = JSON.stringify({
    app: "EchoApp", kind: "clone-bundle", version: 1,
    exportedAt: new Date().toISOString(), records,
    rules: JSON.stringify({
      app: "EchoApp", kind: "compatibility-rules", version: 1,
      exportedAt: new Date().toISOString(), rules: loadUserRules()
    }),
    includeSigningKey: includeKey,
    backupKeyPassword: includeKey ? password : ""
  });
  try {
    const result = await withLoading("Exporting full backup…",
      "Packing records, rules and clone APKs"
      + (includeKey ? " plus the encrypted signing key." : "."),
      async () => {
        const r = await bridgeCall("exportCloneBundle", payload);
        if (!r.ok) { toast(friendlyError(r.error)); return; }
        $("backup-key-password").value = "";
        $("bundle-status").textContent =
          "Full backup exported (records + rules + APKs"
          + (includeKey ? " + encrypted signing key" : "") + ").";
        toast("Full backup exported.");
      });
    if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
  } catch (e) { toast(friendlyError(e)); }
});
// Apply-imported-key button (created here; shown after bundle import).
(function addApplyBackupKeyButton() {
  const btn = document.createElement("button");
  btn.className = "secondary";
  btn.id = "apply-backup-key";
  btn.textContent = "Apply imported backup key…";
  btn.hidden = true;
  $("full-backup-export").after(btn);
  const discardBtn = document.createElement("button");
  discardBtn.className = "secondary";
  discardBtn.id = "discard-backup-key";
  discardBtn.textContent = "Discard imported backup key";
  discardBtn.hidden = true;
  btn.after(discardBtn);
  discardBtn.addEventListener("click", async () => {
    const choice = await choiceDialog("Discard imported backup key?",
      "The pending encrypted signing key from the imported backup will be deleted. Your current signing key is not changed.",
      [{ label: "Keep pending key", value: null },
       { label: "Discard key", value: "yes", danger: true }]);
    if (choice !== "yes") return;
    try {
      const r = await bridgeCall("discardPendingBackupKey");
      if (!r.ok) { toast(friendlyError(r.error)); return; }
      discardBtn.hidden = true;
      btn.hidden = true;
      toast(r.message || "Imported backup key discarded.");
    } catch (e) { toast(friendlyError(e)); }
  });
  btn.addEventListener("click", async () => {
    const password = $("backup-key-password").value;
    if (!password) {
      toast("Enter the backup key password first.");
      $("backup-key-password").focus();
      return;
    }
    const choice = await choiceDialog("Apply imported signing key?",
      "This replaces the current exportable key (a timestamped backup of it is saved first) and switches new clones to the imported key.",
      [{ label: "Cancel", value: null },
       { label: "Apply key", value: "yes", primary: true }]);
    if (choice !== "yes") return;
    try {
      const result = await withLoading("Applying backup key…",
        "Decrypting and validating the imported key.", async () => {
          const r = await bridgeCall("applyImportedBackupKey", password);
          if (!r.ok) { toast(friendlyError(r.error)); return; }
          $("backup-key-password").value = "";
          btn.hidden = true;
          const discard = $("discard-backup-key");
          if (discard) discard.hidden = true;
          toast(r.message || "Imported signing key applied.");
          await refreshKeyStatus();
        });
      if (result && result.skipped) toast("Another process is running. Please wait for it to finish.");
    } catch (e) { toast(friendlyError(e)); }
  });
})();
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
  } catch (e) { toast("Could not copy the log on this device."); }
});
$("clone-search").addEventListener("input", debounce(renderClones, 150));
$("apps-clear-search").addEventListener("click", () => {
  $("app-search").value = "";
  renderApps();
});
$("perm-search").addEventListener("input", debounce(() =>
  renderPermissions(sourcePermissions, true), 150));
$("color-search").addEventListener("input", debounce(() =>
  renderResources(sourceColors, sourceStrings, sourceMeta), 150));
$("rules-search").addEventListener("input", debounce(renderRules, 150));
$("rules-bundled-toggle").addEventListener("click", () => {
  showBundledRules = !showBundledRules;
  $("rules-bundled-toggle").textContent = showBundledRules
    ? "Hide bundled rules" : "Show bundled rules";
  $("rules-bundled-toggle").setAttribute("aria-expanded",
    showBundledRules ? "true" : "false");
  renderRules();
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
  else refreshInstallPermission();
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
      toast("Corrupt local " + key + " data was quarantined; restoring from the native mirror if available.");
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
          toast("Clone records restored from the native mirror.");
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
          renderRules();
          toast("Compatibility rules restored from the native mirror.");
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
  if (!load().length) offerOrphanRebuild(false);
  updateHomeCounts();
  refreshInstallPermission();
}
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
      if (document.body.dataset.screen === "apps") loadApps(true);
      badgeRecheckQueued = true;
      if (!busy) { badgeRecheckQueued = false; checkCloneUpdates(); }
    } else if (attempts >= 120) {
      clearInterval(timer); // ~60s, matching the bridge attach retry
    }
  }, 500);
})();
