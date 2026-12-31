package echo.celestine.app;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ActivityInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.content.res.AssetManager;
import android.content.res.Configuration;
import android.util.DisplayMetrics;
import android.util.Log;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.content.res.Resources;
import android.media.ExifInterface;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.Enumeration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.ECPrivateKey;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.util.Calendar;
import java.util.Date;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.security.auth.x500.X500Principal;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import echo.celestine.app.engine.ApksExport;
import echo.celestine.app.engine.AppListLogic;
import echo.celestine.app.engine.CloneBundle;
import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneLogic;
import echo.celestine.app.engine.CloneOptions;
import echo.celestine.app.engine.SharedKey;
import echo.celestine.app.engine.SigningKeyFile;
import echo.celestine.app.engine.UpdateLogic;

/**
 * JavaScript bridge ("LocalClone") between the Tauri WebView UI and the
 * on-device clone engine. Cloning is fully local: SAF picker, metadata
 * read, package rename + re-sign, system installer. The only network
 * use is the user-tapped update check/download from the public GitHub
 * releases of this app (see checkForUpdate/downloadUpdate); the clone
 * engine itself never touches the network.
 */
public class CloneBridge {
    static final int REQ_PICK_APK = 7101;
    static final int REQ_PICK_ICON = 7102;
    static final int REQ_EXPORT_KEY = 7103;
    static final int REQ_IMPORT_KEY = 7104;
    static final int REQ_EXPORT_RECORDS = 7105;
    static final int REQ_IMPORT_RECORDS = 7106;
    static final int REQ_EXPORT_BUNDLE = 7107;
    static final int REQ_IMPORT_BUNDLE = 7108;
    static final int REQ_EXPORT_DATA = 7109;
    static final int REQ_IMPORT_DATA = 7110;
    static final int REQ_EXPORT_TEXT = 7111;
    static final int REQ_IMPORT_TEXT = 7112;
    private static final String KEY_ALIAS = "localcloneapp-signing";
    private static final String WRAP_ALIAS = "echoapp-key-wrap";
    private static final String PREFS = "echoapp-signing";
    private static final String PREF_MODE = "mode"; // "device" | "software"
    // Internal PKCS12 password for the at-rest copy; the file itself is
    // AES-GCM encrypted with an AndroidKeyStore wrap key, and exports
    // are re-encrypted with the user's own password.
    private static final char[] INTERNAL_PW = "echoapp-internal".toCharArray();

    // Streaming caps (audit: unbounded reads -> OOM / disk full).
    // APK-sized payloads are additionally bounded by free space.
    private static final long MAX_RECORDS_BYTES = 16L * 1024 * 1024;
    private static final long MAX_KEY_BYTES = 4L * 1024 * 1024;
    private static final long MAX_ICON_BYTES = 16L * 1024 * 1024;
    private static final long MAX_JSON_CHARS = 32L * 1024 * 1024;
    private static final long MAX_DATA_TAR_BYTES = 4L * 1024 * 1024 * 1024;
    private static final long MAX_APK_BYTES = 8L * 1024 * 1024 * 1024;
    private static final int MAX_TAR_ENTRIES = 200_000;
    private static final long RUN_AS_TIMEOUT_MS = 15L * 60 * 1000;
    private static final long INSTALL_TIMEOUT_MS = 15L * 60 * 1000;
    private static final long PENDING_TIMEOUT_MS = 10L * 60 * 1000;
    private static final long BUSY_STALE_MS = 60L * 60 * 1000;
    private static final int MIN_EXPORT_PASSWORD = 12;
    private static final Pattern PACKAGE_RE = Pattern.compile(
            "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");

    private final Activity activity;
    private volatile WebView webView;
    private final long createdAtMs = System.currentTimeMillis();
    /** Guards every one-slot pending picker state below. */
    private final Object pendingLock = new Object();
    private final Map<String, Long> pendingSince = new HashMap<>();
    private final Map<String, String> pendingOpTypes = new HashMap<>();
    /** Single heavy mutating operation (create/install/select/...). */
    private String busyOp;
    private String busyCallback;
    private long busySince;
    private Thread busyThread;
    private long busyGeneration;
    /** Guards signing key mode/cache/file as one atomic unit. */
    private final Object keyLock = new Object();
    private String lastKeyWarning;
    /** Guards pickedApk/pickedSplits/pickedSplitNames swaps. */
    private final Object pickedLock = new Object();
    /** Bounded executor for per-app icon rendering. */
    private final ThreadPoolExecutor iconExecutor = new ThreadPoolExecutor(
            2, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "echo-icon");
                t.setDaemon(true);
                return t;
            });
    /** Callback ids the user stopped via the overlay Stop button. */
    private final Set<String> cancelledCallbacks =
            ConcurrentHashMap.newKeySet();
    /** Per-callback native cancel actions (disconnect, abandon...). */
    private final Map<String, Runnable> cancelHooks =
            new ConcurrentHashMap<>();
    private Uri lastGrantedApkUri;
    private String lastGrantedApkPackage;
    private long grantToken;
    private final Object mirrorLock = new Object();
    private static final Object PUBLISH_LOCK = new Object();
    private String startupPendingSnapshot;
    private String pendingPickCallback;
    private String pendingIconCallback;
    private String pendingKeyCallback;
    private char[] pendingKeyPassword;
    private String pendingRecordsCallback;
    private String pendingRecordsJson;
    private String pendingBundleCallback;
    private String pendingBundleJson;
    private String pendingDataCallback;
    private String pendingDataPackage;
    private String pendingTextCallback;
    private String pendingTextContent;
    private String pendingTextName;
    private SigningKeyFile.Holder cachedHolder;
    private String cachedMode;
    private volatile File pickedApk;
    /** Split APK parts of the picked source (stage 12), may be empty. */
    private final List<File> pickedSplits = new ArrayList<>();
    private final List<String> pickedSplitNames = new ArrayList<>();
    private volatile File pickedIconPng;
    /** App icon cache: packageName -> small PNG data URI (LRU, bounded). */
    private final Map<String, String> iconCache =
            new LinkedHashMap<String, String>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        Map.Entry<String, String> eldest) {
                    return size() > 200;
                }
            };

    public CloneBridge(Activity activity) {
        this.activity = activity;
        // Clean leftovers from a previous process (temp bundle/data
        // files, picked inputs whose bridge state died with the old
        // process, partial clone temps). Only entries older than
        // this bridge instance are touched, so a pick started after
        // construction can never be deleted by this cleanup.
        try {
            setKeyWarning(keyPrefs().getString("keyWarning", null));
            // Snapshot synchronously: a pending op from a previous
            // process is surfaced regardless of age (<=60s gap).
            startupPendingSnapshot = keyPrefs()
                    .getString("pendingInstallOp", null);
            if (startupPendingSnapshot == null) {
                startupPendingSnapshot = keyPrefs()
                        .getString("pendingOp", null);
            }
        } catch (Throwable ignored) {}
        startBridgeThread("echo-cleanup", this::cleanupStaleStorage);
        startBridgeThread("echo-reconcile", this::reconcileStartupState);
        InstallResultReceiver.cleanupStale(INSTALL_TIMEOUT_MS);
        // Attach retry beyond MainActivity's ~5s window: keep looking
        // for the WebView for up to ~60s so a slow Tauri/WebView
        // start cannot leave the UI permanently bridgeless.
        try {
            activity.getWindow().getDecorView().postDelayed(
                    () -> attachRetry(0), 250);
        } catch (Throwable ignored) {}
    }

    private void attachRetry(int attempt) {
        if (webView != null || attempt > 120) return;
        try {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            WebView found = findWebView(activity.getWindow().getDecorView());
            if (found != null) {
                attach(found);
                return;
            }
            activity.getWindow().getDecorView().postDelayed(
                    () -> attachRetry(attempt + 1), 500);
        } catch (Throwable ignored) {}
    }

    private static WebView findWebView(android.view.View view) {
        if (view instanceof WebView) return (WebView) view;
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                WebView found = findWebView(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private boolean reloadAfterAttachDone;

    void attach(WebView view) {
        if (view == null) return;
        synchronized (this) {
            if (webView == view) return; // idempotent
            webView = view;
            // Activity recreation: the reload safety net applies
            // again to the new WebView.
            reloadAfterAttachDone = false;
        }
        try {
            view.addJavascriptInterface(this, "LocalClone");
        } catch (Throwable ignored) {}
        // Safety net for the fallback path: if a page already finished
        // loading before the interface was added, that page cannot see
        // window.LocalClone. Verify from JS and reload exactly once so
        // the interface is present on the fresh load. The normal path
        // attaches in onWebViewCreate before any load, so this is a
        // no-op there (progress < 100 / no URL yet).
        try {
            view.postDelayed(() -> {
                try {
                    if (reloadAfterAttachDone) return;
                    String url = view.getUrl();
                    if (url == null || url.isEmpty()
                            || "about:blank".equals(url)
                            || view.getProgress() < 100) return;
                    view.evaluateJavascript(
                            "typeof window.LocalClone", value -> {
                        try {
                            if (!reloadAfterAttachDone
                                    && value != null
                                    && value.contains("undefined")) {
                                reloadAfterAttachDone = true;
                                view.reload();
                            }
                        } catch (Throwable ignored) {}
                    });
                } catch (Throwable ignored) {}
            }, 600);
        } catch (Throwable ignored) {}
    }

    private void callback(String id, JSONObject result) {
        if (id != null) {
            cancelledCallbacks.remove(id);
            cancelHooks.remove(id);
        }
        WebView view = webView;
        if (view == null || id == null || result == null) return;
        if (activity.isFinishing() || activity.isDestroyed()) return;
        String js = "window.__cloneCallback && window.__cloneCallback("
                + JSONObject.quote(id) + "," + JSONObject.quote(result.toString()) + ")";
        try {
            activity.runOnUiThread(() -> {
                try {
                    view.evaluateJavascript(js, null);
                } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
    }

    private boolean isCancelled(String callbackId) {
        return callbackId != null
                && cancelledCallbacks.contains(callbackId);
    }

    private void throwIfCancelled(String callbackId) throws Exception {
        if (isCancelled(callbackId)) throw new Exception("Stopped.");
    }

    /**
     * Overlay Stop button: mark the call cancelled and run its
     * native cancel action (update download disconnects and deletes
     * the partial file; an install session is abandoned). JS has
     * already closed the overlay and rejected its promise, so the
     * eventual callback for this id is a no-op there. Work that
     * cannot be interrupted mid-step (clone build) checks the flag
     * before publishing/opening the installer and discards its
     * result instead.
     */
    @JavascriptInterface
    public void cancelOperation(String callbackId) {
        if (callbackId == null) return;
        cancelledCallbacks.add(callbackId);
        Runnable hook = cancelHooks.remove(callbackId);
        if (hook != null) {
            try { hook.run(); } catch (Throwable ignored) {}
        }
    }

    /** Live progress for a pending bridge call (overlay % + label).
     *  Throttled by callers; never settles the promise. */
    private void progress(String id, int pct, String label) {
        WebView view = webView;
        if (view == null || id == null) return;
        if (activity.isFinishing() || activity.isDestroyed()) return;
        try {
            JSONObject o = new JSONObject();
            o.put("pct", Math.max(0, Math.min(100, pct)));
            o.put("label", label == null ? "" : label);
            String js = "window.__cloneProgress && window.__cloneProgress("
                    + JSONObject.quote(id) + ","
                    + JSONObject.quote(o.toString()) + ")";
            activity.runOnUiThread(() -> {
                try { view.evaluateJavascript(js, null); }
                catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
    }

    /** Error message that is never null/empty/"undefined". */
    static String errMsg(Throwable e) {
        if (e == null) return "unknown error";
        String m = null;
        try {
            m = e.getMessage();
        } catch (Throwable ignored) {}
        if (m == null || m.trim().isEmpty()) {
            m = e.getClass().getSimpleName();
        }
        m = m.trim();
        return m.length() > 500 ? m.substring(0, 500) : m;
    }

    private JSONObject error(String message) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", message == null || message.trim().isEmpty()
                    ? "Operation failed." : message.trim());
            return o;
        } catch (Throwable e) {
            return new JSONObject();
        }
    }

    /**
     * Every bridge worker thread goes through here so a Throwable
     * (including OutOfMemoryError) at the thread boundary is caught
     * instead of silently killing the thread and hanging the JS
     * promise. Workers still catch Throwable themselves to settle
     * their callback with a specific message.
     */
    private void startBridgeThread(String name, Runnable work) {
        Thread t = new Thread(() -> {
            try {
                work.run();
            } catch (Throwable ignored) {
                // Last resort only; see above.
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }

    // --- one-slot pending picker guard ---
    // A second call while a picker is already open is rejected with
    // an error callback instead of overwriting (and hanging) the
    // first call's promise. A slot older than PENDING_TIMEOUT_MS is
    // treated as abandoned: its callback is settled with a timeout
    // error and the new call takes the slot.

    private String pendingCallbackFor(String slot) {
        switch (slot) {
            case "pick": return pendingPickCallback;
            case "icon": return pendingIconCallback;
            case "key": return pendingKeyCallback;
            case "records": return pendingRecordsCallback;
            case "bundle": return pendingBundleCallback;
            case "data": return pendingDataCallback;
            case "text": return pendingTextCallback;
            default: return null;
        }
    }

    private void setPendingCallbackFor(String slot, String cb) {
        switch (slot) {
            case "pick": pendingPickCallback = cb; break;
            case "icon": pendingIconCallback = cb; break;
            case "key": pendingKeyCallback = cb; break;
            case "records": pendingRecordsCallback = cb; break;
            case "bundle": pendingBundleCallback = cb; break;
            case "data": pendingDataCallback = cb; break;
            case "text": pendingTextCallback = cb; break;
            default: break;
        }
    }

    /** Clear a slot and its payload; zero any stored password. */
    private void clearPendingSlotLocked(String slot) {
        setPendingCallbackFor(slot, null);
        pendingSince.remove(slot);
        pendingOpTypes.remove(slot);
        switch (slot) {
            case "key":
                if (pendingKeyPassword != null) {
                    Arrays.fill(pendingKeyPassword, '\0');
                    pendingKeyPassword = null;
                }
                break;
            case "records": pendingRecordsJson = null; break;
            case "bundle": pendingBundleJson = null; break;
            case "data": pendingDataPackage = null; break;
            case "text":
                pendingTextContent = null;
                pendingTextName = null;
                break;
            default: break;
        }
    }

    /** Claim a picker slot bound to an exact operation type
     *  (export vs import etc.): a result for the other operation
     *  can never consume this payload/password. */
    private boolean claimPending(String slot, String callbackId,
                                 String opType) {
        String staleCb = null;
        synchronized (pendingLock) {
            String current = pendingCallbackFor(slot);
            long now = System.currentTimeMillis();
            if (current != null) {
                Long since = pendingSince.get(slot);
                if (since == null || now - since < PENDING_TIMEOUT_MS) {
                    callback(callbackId, error("Another " + slot
                            + " operation is already in progress. "
                            + "Finish or cancel it first."));
                    return false;
                }
                staleCb = current;
                clearPendingSlotLocked(slot);
            }
            setPendingCallbackFor(slot, callbackId);
            pendingSince.put(slot, now);
            pendingOpTypes.put(slot, opType == null ? slot : opType);
        }
        if (staleCb != null) {
            callback(staleCb, error("Previous " + slot
                    + " operation timed out and was abandoned."));
        }
        return true;
    }

    /** Release a slot only if it still belongs to callbackId. */
    private void releasePending(String slot, String callbackId) {
        synchronized (pendingLock) {
            if (callbackId != null
                    && callbackId.equals(pendingCallbackFor(slot))) {
                clearPendingSlotLocked(slot);
            }
        }
    }

    /** Consume and return the bound op type for a slot. Caller
     *  holds pendingLock (synchronized is reentrant). */
    private String consumePendingOpType(String slot) {
        synchronized (pendingLock) {
            return pendingOpTypes.remove(slot);
        }
    }

    // --- single heavy-operation guard (create/install/select/...) ---

    private boolean claimBusy(String op, String callbackId) {
        String staleCb = null;
        String staleOp = null;
        synchronized (pendingLock) {
            long now = System.currentTimeMillis();
            if (busyOp != null) {
                if (now - busySince < BUSY_STALE_MS
                        || (busyThread != null && busyThread.isAlive())) {
                    // Never take over from a live worker: it may
                    // still be writing the same picked/output/key
                    // files. A hung op blocks until restart rather
                    // than racing a second mutating operation.
                    callback(callbackId, error("Another operation ("
                            + busyOp + ") is already in progress. "
                            + "Wait for it to finish first."));
                    return false;
                }
                staleCb = busyCallback;
                staleOp = busyOp;
            }
            busyOp = op;
            busyCallback = callbackId;
            busySince = now;
            busyThread = Thread.currentThread();
            busyGeneration++;
        }
        persistPendingOp(op, "");
        if (staleCb != null) {
            callback(staleCb, error("Previous operation (" + staleOp
                    + ") timed out and was abandoned."));
        }
        return true;
    }

    /**
     * Release the busy guard only for the exact operation instance
     * that claimed it (op name AND callback). Matching the name
     * alone let a stale/abandoned operation release a newer
     * operation of the same kind that had taken over the guard.
     */
    private void releaseBusy(String op, String callbackId) {
        synchronized (pendingLock) {
            if (op != null && op.equals(busyOp)
                    && callbackId != null && callbackId.equals(busyCallback)) {
                busyOp = null;
                busyCallback = null;
                busyThread = null;
                clearPendingOp(op);
            }
        }
    }

    /** True only for the exact busy owner instance. Checked
     *  immediately before irreversible file steps (publish, swap,
     *  finalize, install commit) as a stale-takeover guard. */
    private boolean isBusyCurrent(String op, String callbackId) {
        synchronized (pendingLock) {
            return op != null && op.equals(busyOp)
                    && callbackId != null
                    && callbackId.equals(busyCallback);
        }
    }

    // --- validation / path safety (JS-supplied values are untrusted) ---

    static boolean isValidPackage(String pkg) {
        return pkg != null && pkg.length() <= 255
                && PACKAGE_RE.matcher(pkg).matches();
    }

    private static void requireValidPackage(String pkg) throws Exception {
        if (!isValidPackage(pkg)) {
            throw new Exception("Invalid package name: "
                    + (pkg == null ? "(none)" : pkg));
        }
    }

    /** Canonical file that must live under base (no traversal). */
    private static File canonicalUnder(File base, File file) throws Exception {
        String basePath = base.getCanonicalPath();
        String path = file.getCanonicalPath();
        if (!path.equals(basePath)
                && !path.startsWith(basePath + File.separator)) {
            throw new Exception("Path is outside EchoApp-managed storage: "
                    + file.getName());
        }
        return new File(path);
    }

    private File clonesDir() {
        File dir = new File(activity.getFilesDir(), "clones");
        dir.mkdirs();
        return dir;
    }

    /**
     * 0.27.18: built clone APK files live in
     * Documents/EchoApp/Apps (user choice) so they survive
     * uninstall and can be seen/copied. Notes, records and the
     * signing key stay internal. Direct file access there needs
     * All-files access on Android 11+ (legacy write permission on
     * Android 9 and older); without it EchoApp falls back to
     * internal storage and says so, never silently elsewhere.
     */
    private File documentsAppsDir() {
        File docs = android.os.Environment
                .getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOCUMENTS);
        return new File(new File(docs, "EchoApp"), "Apps");
    }

    @JavascriptInterface
    public boolean storageAccessGranted() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                return android.os.Environment
                        .isExternalStorageManager();
            }
            if (Build.VERSION.SDK_INT <= 28) {
                return activity.checkSelfPermission(
                        android.Manifest.permission
                                .WRITE_EXTERNAL_STORAGE)
                        == PackageManager.PERMISSION_GRANTED;
            }
            return false; // Android 10: scoped, no direct path
        } catch (Throwable e) {
            return false;
        }
    }

    @JavascriptInterface
    public void requestStorageAccess() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Intent intent = new Intent(
                        android.provider.Settings
                                .ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:"
                                + activity.getPackageName()));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(intent);
            } else if (Build.VERSION.SDK_INT <= 28) {
                activity.requestPermissions(new String[]{
                        android.Manifest.permission
                                .WRITE_EXTERNAL_STORAGE}, 0xE109);
            }
        } catch (Throwable e) {
            try {
                Intent intent = new Intent(
                        android.provider.Settings
                                .ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(intent);
            } catch (Throwable ignored) {}
        }
    }

    /** Primary home for built clone files: Documents when
     *  accessible and writable, else internal clones dir. */
    private File cloneFilesDir() {
        if (storageAccessGranted()) {
            File dir = documentsAppsDir();
            if ((dir.isDirectory() || dir.mkdirs()) && dir.canWrite()) {
                return dir;
            }
        }
        return clonesDir();
    }

    private boolean isDocumentsDir(File dir) {
        try {
            return dir != null && dir.getCanonicalPath().equals(
                    documentsAppsDir().getCanonicalPath());
        } catch (Throwable e) {
            return false;
        }
    }

    /** Canonical file under internal clones OR Documents Apps. */
    private File canonicalUnderManaged(File file) throws Exception {
        try {
            return canonicalUnder(clonesDir(), file);
        } catch (Exception internalMiss) {
            return canonicalUnder(documentsAppsDir(), file);
        }
    }

    /**
     * A JS-supplied clone APK path is only accepted if it is an
     * existing .apk file inside files/clones (incl. clones/imported).
     * This stops a compromised WebView from installing/exporting
     * arbitrary readable files (e.g. the encrypted signing key).
     */
    private File managedCloneFile(String path) throws Exception {
        if (path == null || path.trim().isEmpty()) {
            throw new Exception("Clone file not found.");
        }
        File file = canonicalUnderManaged(new File(path.trim()));
        if (!file.isFile() || file.length() == 0
                || !file.getName().toLowerCase(Locale.US).endsWith(".apk")) {
            throw new Exception("Clone file not found: " + file.getName());
        }
        return file;
    }

    /** Copy cap for APK-sized payloads, bounded by free space. */
    private long apkCopyCap(File destDir) {
        long usable = destDir.getUsableSpace();
        long cap = MAX_APK_BYTES;
        if (usable > 0) {
            cap = Math.min(cap, Math.max(0, usable - 64L * 1024 * 1024));
        }
        return cap;
    }

    private static void deleteQuietly(File file) {
        try {
            if (file != null) file.delete();
        } catch (Throwable ignored) {}
    }

    private static void deleteRecursively(File file) {
        deleteCounted(file, new long[1]);
    }

    /** Recursive delete that never follows symlinks and reports
     *  bytes actually freed (only for files confirmed deleted). */
    private static boolean deleteCounted(File file, long[] freed) {
        try {
            if (file == null) return true;
            if (java.nio.file.Files.isSymbolicLink(file.toPath())) {
                return file.delete();
            }
            if (!file.exists()) return true;
            if (file.isDirectory()) {
                boolean ok = true;
                File[] children = file.listFiles();
                if (children != null) {
                    for (File child : children) {
                        if (!deleteCounted(child, freed)) ok = false;
                    }
                }
                return file.delete() && ok;
            }
            long len = file.length();
            if (file.delete()) {
                freed[0] += len;
                return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Direct child of files/input containing file (session root),
     *  walking up through container-uuid subdirectories. Null when
     *  the file is not under input/. */
    private File sessionRootOf(File file) {
        try {
            if (file == null) return null;
            File inputDir = new File(activity.getFilesDir(), "input")
                    .getCanonicalFile();
            File cur = file.getCanonicalFile();
            if (cur.equals(inputDir)) return null;
            while (cur.getParentFile() != null
                    && !cur.getParentFile().equals(inputDir)) {
                cur = cur.getParentFile();
            }
            return cur.getParentFile() != null
                    && cur.getParentFile().equals(inputDir) ? cur : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /** Startup cleanup of stale temps/inputs from a previous process. */
    private void cleanupStaleStorage() {
        try {
            recoverPublishJournals();
            // Pending backup key expires on restart: it is tied to
            // the import that produced it, never carried silently
            // into a later session.
            File pendingKey = new File(stateDir(), "pending-backup-key.p12");
            if (pendingKey.isFile()
                    && pendingKey.lastModified() < createdAtMs) {
                deleteQuietly(pendingKey);
            }
            File cache = activity.getCacheDir();
            File[] cacheFiles = cache == null ? null : cache.listFiles();
            if (cacheFiles != null) {
                for (File f : cacheFiles) {
                    if (f.isFile() && f.getName().startsWith("echoapp-")
                            && f.lastModified() < createdAtMs) {
                        deleteQuietly(f);
                    }
                }
            }
            // Referenced input (current picked source/icon) is never
            // deleted by startup cleanup, even if old.
            File currentParent = null;
            synchronized (pickedLock) {
                if (pickedApk != null) currentParent = sessionRootOf(pickedApk);
            }
            File input = new File(activity.getFilesDir(), "input");
            File[] inputs = input.listFiles();
            if (inputs != null) {
                for (File f : inputs) {
                    boolean referenced = (currentParent != null
                            && f.getCanonicalPath().equals(
                                    currentParent.getCanonicalPath()))
                            || (pickedIconPng != null
                                    && f.getCanonicalPath().equals(
                                            pickedIconPng.getCanonicalPath()));
                    if (!referenced && f.lastModified() < createdAtMs) {
                        deleteRecursively(f);
                    }
                }
            }
            File[] temps = tempDir().listFiles();
            if (temps != null) {
                for (File f : temps) {
                    if (f.isFile() && f.getName().startsWith("echoapp-")
                            && f.lastModified() < createdAtMs) {
                        deleteQuietly(f);
                    }
                }
            }
            File[] clones = clonesDir().listFiles();
            if (clones != null) {
                for (File f : clones) {
                    if (f.lastModified() >= createdAtMs) continue;
                    if (f.isFile() && f.getName().contains(".tmp-")) {
                        deleteQuietly(f);
                    } else if (f.isDirectory()
                            && f.getName().startsWith("imported-staging-")) {
                        // Bundle import staging orphaned by process
                        // death before finalize/discard.
                        deleteRecursively(f);
                    } else if (f.isDirectory()
                            && f.getName().equals("imported")) {
                        File[] imported = f.listFiles();
                        if (imported != null) {
                            for (File pkgDir : imported) {
                                if (pkgDir.isDirectory()
                                        && pkgDir.getName().contains(".tmp-")) {
                                    deleteRecursively(pkgDir);
                                } else if (pkgDir.isDirectory()) {
                                    File[] parts = pkgDir.listFiles();
                                    if (parts != null) {
                                        for (File part : parts) {
                                            if (part.isFile()
                                                    && part.getName().contains(".tmp-")
                                                    && part.lastModified() < createdAtMs) {
                                                deleteQuietly(part);
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // Temp signing-key files from an interrupted save. The
            // live key and quarantined corrupt keys are kept.
            File signing = new File(activity.getFilesDir(), "signing");
            File[] signingFiles = signing.listFiles();
            if (signingFiles != null) {
                for (File f : signingFiles) {
                    if (f.isFile() && f.getName().contains(".tmp-")
                            && f.lastModified() < createdAtMs) {
                        deleteQuietly(f);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    // --- Round-2: native state mirror, orphan scan, storage,
    // pending-operation persistence, session reconciliation ---

    private File stateDir() {
        File dir = new File(activity.getFilesDir(), "state");
        dir.mkdirs();
        return dir;
    }

    private File mirrorFile(String kind) throws Exception {
        if ("records".equals(kind)) return new File(stateDir(), "records.json");
        if ("rules".equals(kind)) return new File(stateDir(), "rules.json");
        throw new Exception("unknown state kind: " + kind);
    }

    /** Atomic write: tmp in same dir + fsync + rename. */
    private static void atomicWrite(File target, byte[] bytes) throws Exception {
        File parent = target.getAbsoluteFile().getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(parent, target.getName() + ".tmp-" + UUID.randomUUID());
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }
            moveFileReplace(tmp, target);
        } finally {
            deleteQuietly(tmp);
        }
    }

    private static void validateMirrorPayload(String kind,
                                              JSONObject payload)
            throws Exception {
        if ("records".equals(kind)) {
            JSONArray records = payload.optJSONArray("records");
            if (records == null || records.length() > 500) {
                throw new Exception("records mirror has no valid "
                        + "records array (max 500)");
            }
        } else if ("rules".equals(kind)) {
            JSONArray rules = payload.optJSONArray("rules");
            if (rules == null || rules.length() > 1000) {
                throw new Exception("rules mirror has no valid "
                        + "rules array (max 1000)");
            }
        } else {
            throw new Exception("unknown state kind: " + kind);
        }
    }

    /** Mirror records/rules JSON natively with a generation
     *  envelope. Writes are ordered under a lock and stale
     *  generations are refused; caps match loadMirror (16 MB). */
    @JavascriptInterface
    public void mirrorState(String callbackId, String kind, String json) {
        startBridgeThread("echo-mirror", () -> {
            try {
                if (json == null) {
                    throw new Exception("state payload missing");
                }
                byte[] bytes = json.getBytes("UTF-8");
                if (bytes.length > MAX_RECORDS_BYTES) {
                    throw new Exception("state payload too large");
                }
                JSONObject envelope = new JSONObject(json);
                long generation = envelope.optLong("generation", -1);
                JSONObject payload = envelope.optJSONObject("payload");
                if (generation < 0 || payload == null
                        || !kind.equals(envelope.optString("kind"))) {
                    // Legacy bare payload: wrap it.
                    payload = envelope;
                    generation = 0;
                    envelope = new JSONObject();
                    envelope.put("generation", 0);
                    envelope.put("updatedAt", System.currentTimeMillis());
                    envelope.put("kind", kind);
                    envelope.put("payload", payload);
                    bytes = envelope.toString().getBytes("UTF-8");
                    if (bytes.length > MAX_RECORDS_BYTES) {
                        throw new Exception("state payload too large");
                    }
                }
                validateMirrorPayload(kind, payload);
                synchronized (mirrorLock) {
                    File file = mirrorFile(kind);
                    if (file.isFile()) {
                        try {
                            String existing = new String(
                                    java.nio.file.Files.readAllBytes(
                                            file.toPath()), "UTF-8");
                            JSONObject existingObj =
                                    new JSONObject(existing);
                            long existingGen = existingObj
                                    .optLong("generation", 0);
                            // Legacy generation 0 never overwrites
                            // a newer mirror; equal generation is
                            // accepted only for identical payload
                            // (idempotent retry), never as a
                            // same-generation rollback.
                            if (generation < existingGen
                                    || (generation == 0
                                        && existingGen > 0)) {
                                throw new Exception("stale mirror "
                                        + "generation refused");
                            }
                            if (generation == existingGen
                                    && existingGen > 0) {
                                JSONObject existingPayload =
                                        existingObj.optJSONObject("payload");
                                if (existingPayload == null
                                        || !existingPayload.toString()
                                                .equals(payload.toString())) {
                                    throw new Exception("stale mirror "
                                            + "generation refused "
                                            + "(equal generation, "
                                            + "different content)");
                                }
                            }
                        } catch (Exception stale) {
                            if (stale.getMessage() != null && stale
                                    .getMessage().contains("stale")) {
                                throw stale;
                            }
                            // Existing mirror unreadable/corrupt:
                            // the new validated write replaces it.
                        }
                    }
                    atomicWrite(file, bytes);
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("generation", generation);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Could not mirror " + kind
                        + " state: " + errMsg(e)));
            }
        });
    }

    /** Load native mirror; a corrupt blob is quarantined aside and
     *  reported, never silently treated as empty. */
    @JavascriptInterface
    public void loadMirror(String callbackId, String kind) {
        startBridgeThread("echo-mirror", () -> {
            try {
                File file = mirrorFile(kind);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                if (!file.isFile()) {
                    o.put("content", JSONObject.NULL);
                    callback(callbackId, o);
                    return;
                }
                byte[] bytes;
                // Hold mirrorLock through parse+quarantine so a
                // concurrent mirrorState cannot write a fresh good
                // mirror that this corrupt-check then renames away.
                synchronized (mirrorLock) {
                try (InputStream in = new FileInputStream(file)) {
                    bytes = readCapped(in, MAX_RECORDS_BYTES,
                            kind + " mirror");
                }
                String text = new String(bytes, "UTF-8");
                try {
                    JSONObject parsed = new JSONObject(text);
                    JSONObject payload = parsed.optJSONObject("payload");
                    if (payload != null
                            && parsed.has("generation")) {
                        validateMirrorPayload(kind, payload);
                        o.put("content", payload.toString());
                        o.put("generation",
                                parsed.optLong("generation", 0));
                        o.put("updatedAt",
                                parsed.optLong("updatedAt", 0));
                    } else {
                        validateMirrorPayload(kind, parsed);
                        o.put("content", text);
                        o.put("generation", 0);
                        o.put("updatedAt", file.lastModified());
                    }
                } catch (Throwable corrupt) {
                    File dest = new File(file.getParentFile(),
                            file.getName() + ".corrupt-"
                                    + System.currentTimeMillis());
                    boolean moved = file.renameTo(dest);
                    o.put("content", JSONObject.NULL);
                    o.put("corrupt", true);
                    o.put("quarantined", moved ? dest.getName() : "");
                    o.put("warning", "The native " + kind + " mirror was "
                            + "corrupt and has been quarantined"
                            + (moved ? " as " + dest.getName() : "")
                            + ". localStorage state was kept.");
                    callback(callbackId, o);
                    return;
                }
                } // mirrorLock
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Could not load " + kind
                        + " mirror: " + errMsg(e)));
            }
        });
    }

    private static long dirBytes(File dir) {
        return dirBytes(dir, new HashSet<>());
    }

    private static long dirBytes(File dir, Set<String> visited) {
        try {
            if (dir == null) return 0;
            if (java.nio.file.Files.isSymbolicLink(dir.toPath())) {
                return 0; // never follow links (cycle-safe)
            }
            if (!dir.exists()) return 0;
            if (dir.isFile()) return dir.length();
            if (!visited.add(dir.getCanonicalPath())) return 0;
            long total = 0;
            File[] children = dir.listFiles();
            if (children != null) {
                for (File child : children) {
                    total += dirBytes(child, visited);
                }
            }
            return total;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private File tempDir() {
        File dir = new File(activity.getFilesDir(), "temp");
        dir.mkdirs();
        return dir;
    }

    /** Storage panel data + pending-op notice + install permission. */
    /** Export log: write Documents/EchoApp/EchoApp-<date>.log
     *  (local date, sortable; 0.27.18, was file.log). Previous
     *  EchoApp-*.log exports in that folder are removed so logs
     *  never pile up: exactly one exported log remains. Only our
     *  own EchoApp-*.log pattern is deleted; the old file.log and
     *  everything else stay untouched. Same-day repeat export
     *  overwrites the same dated file. API 29+ uses MediaStore
     *  with RELATIVE_PATH; older Android writes directly under
     *  the legacy permission. */
    @JavascriptInterface
    public void exportLog(String callbackId, String text) {
        startBridgeThread("echo-export-log", () -> {
            try {
                String body = (text == null ? "" : text).replace(
                        "__ANDROID_VERSION__",
                        Build.VERSION.RELEASE + " (API "
                                + Build.VERSION.SDK_INT + ")");
                byte[] bytes = body.getBytes(
                        java.nio.charset.StandardCharsets.UTF_8);
                String fileName = "EchoApp-" + new java.text
                        .SimpleDateFormat("yyyy-MM-dd", Locale.US)
                        .format(new java.util.Date()) + ".log";
                if (Build.VERSION.SDK_INT >= 29) {
                    exportLogMediaStore(bytes, fileName);
                } else {
                    exportLogLegacy(bytes, fileName);
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("path", "Documents/EchoApp/" + fileName);
                o.put("fileName", fileName);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error(
                        "Log export failed: " + errMsg(e)));
            }
        });
    }

    private void exportLogMediaStore(byte[] bytes, String fileName)
            throws Exception {
        android.content.ContentResolver resolver =
                activity.getContentResolver();
        Uri collection = android.provider.MediaStore.Files
                .getContentUri("external");
        // Remove previous EchoApp-*.log exports (including today's,
        // so the name never becomes EchoApp-<date>(1).log). Only
        // our own pattern in Documents/EchoApp is deleted.
        for (String rel : new String[]{"Documents/EchoApp",
                "Documents/EchoApp/"}) {
            try (android.database.Cursor c = resolver.query(collection,
                    new String[]{
                        android.provider.MediaStore.MediaColumns._ID,
                        android.provider.MediaStore.MediaColumns
                                .DISPLAY_NAME},
                    android.provider.MediaStore.MediaColumns.RELATIVE_PATH
                            + "=?",
                    new String[]{rel}, null)) {
                if (c != null) {
                    while (c.moveToNext()) {
                        String name = c.getString(1);
                        if (name != null && name.startsWith("EchoApp-")
                                && name.endsWith(".log")) {
                            Uri old = android.content.ContentUris
                                    .withAppendedId(collection,
                                            c.getLong(0));
                            resolver.delete(old, null, null);
                        }
                    }
                }
            } catch (Throwable ignored) { /* insert below still tried */ }
        }
        android.content.ContentValues values =
                new android.content.ContentValues();
        values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                fileName);
        values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,
                "text/plain");
        values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                "Documents/EchoApp");
        values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(collection, values);
        if (uri == null) {
            throw new java.io.IOException(
                    "could not create Documents/EchoApp/" + fileName);
        }
        try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
            if (out == null) {
                throw new java.io.IOException(
                        "could not open Documents/EchoApp/" + fileName);
            }
            out.write(bytes);
        }
        values.clear();
        values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
        resolver.update(uri, values, null, null);
    }

    private void exportLogLegacy(byte[] bytes, String fileName)
            throws Exception {
        if (activity.checkSelfPermission(
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            activity.runOnUiThread(() -> activity.requestPermissions(
                    new String[]{android.Manifest.permission
                            .WRITE_EXTERNAL_STORAGE}, 0xE109));
            throw new java.io.IOException(
                    "allow the storage permission, then tap Export log again");
        }
        File dir = new File(android.os.Environment
                .getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOCUMENTS),
                "EchoApp");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new java.io.IOException(
                    "could not create Documents/EchoApp");
        }
        File[] previous = dir.listFiles();
        if (previous != null) {
            for (File old : previous) {
                if (old.isFile() && old.getName().startsWith("EchoApp-")
                        && old.getName().endsWith(".log")) {
                    deleteQuietly(old);
                }
            }
        }
        try (FileOutputStream out =
                     new FileOutputStream(new File(dir, fileName))) {
            out.write(bytes);
        }
    }

    /** Export app (0.27.12): write one clone to
     *  Documents/EchoApp/Apps/<Name>.apk (single part) or
     *  <Name>.apks (base+split bundle), overwriting the previous
     *  export of the same name. Same storage pattern as Export
     *  log: MediaStore RELATIVE_PATH on API 29+ (no storage
     *  permission), direct path under the legacy permission on
     *  older Android. Streaming with progress; a large split
     *  clone is never loaded into memory. Only the stored clone
     *  APK files are exported -- no app data or key material. */
    @JavascriptInterface
    public void exportApp(String callbackId, String cloneName,
                          String pathsJson) {
        startBridgeThread("echo-export-app", () -> {
            if (!claimBusy("export", callbackId)) return;
            try {
                org.json.JSONArray arr =
                        new org.json.JSONArray(
                                pathsJson == null ? "[]" : pathsJson);
                List<File> parts = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    String path = arr.optString(i, "");
                    if (path == null || path.trim().isEmpty()) continue;
                    try {
                        parts.add(managedCloneFile(path));
                    } catch (Exception missing) {
                        throw new Exception("Clone file missing. "
                                + "Rebuild the clone first.");
                    }
                }
                if (parts.isEmpty()) {
                    throw new Exception("Clone file missing. "
                            + "Rebuild the clone first.");
                }
                List<String> entryNames = new ArrayList<>();
                if (parts.size() > 1) {
                    // Order base first and name entries by split.
                    SplitSet set = validateSplitSet(parts);
                    parts = set.parts;
                    for (int i = 0; i < parts.size(); i++) {
                        entryNames.add(ApksExport.entryName(
                                set.splitNames.get(i), i));
                    }
                }
                String fileName = ApksExport.fileName(
                        cloneName, parts.size());
                long total = ApksExport.totalBytes(parts);
                final List<File> exportParts = parts;
                final List<String> exportEntries = entryNames;
                int[] lastPct = {-1};
                ApksExport.Progress progress = (done, all) -> {
                    int pct = all > 0
                            ? (int) Math.min(100, done * 100 / all) : 100;
                    if (pct != lastPct[0]) {
                        lastPct[0] = pct;
                        progress(callbackId, pct, "Exporting…");
                    }
                };
                progress(callbackId, 0, "Exporting…");
                long written;
                if (Build.VERSION.SDK_INT >= 29) {
                    written = exportAppMediaStore(fileName, out ->
                            writeExport(exportParts, exportEntries,
                                    out, progress));
                } else {
                    written = exportAppLegacy(fileName, out ->
                            writeExport(exportParts, exportEntries,
                                    out, progress));
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("path", "Documents/EchoApp/Apps/" + fileName);
                o.put("fileName", fileName);
                o.put("parts", exportParts.size());
                o.put("bytes", written);
                o.put("totalBytes", total);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error(
                        "Export failed: " + errMsg(e)));
            } finally {
                releaseBusy("export", callbackId);
            }
        });
    }

    private interface ExportWriter {
        long write(OutputStream out) throws Exception;
    }

    private long writeExport(List<File> parts, List<String> entries,
                             OutputStream out,
                             ApksExport.Progress progress)
            throws Exception {
        if (parts.size() == 1) {
            return ApksExport.copySingle(parts.get(0), out, progress);
        }
        return ApksExport.writeBundle(parts, entries, out, progress);
    }

    private long exportAppMediaStore(String fileName,
                                     ExportWriter writer)
            throws Exception {
        android.content.ContentResolver resolver =
                activity.getContentResolver();
        Uri collection = android.provider.MediaStore.Files
                .getContentUri("external");
        // Remove our previous export first so the new file keeps
        // the exact name instead of becoming Name(1).apks.
        for (String rel : new String[]{"Documents/EchoApp/Apps",
                "Documents/EchoApp/Apps/"}) {
            try (android.database.Cursor c = resolver.query(collection,
                    new String[]{android.provider.MediaStore
                            .MediaColumns._ID},
                    android.provider.MediaStore.MediaColumns.DISPLAY_NAME
                            + "=? AND "
                            + android.provider.MediaStore.MediaColumns
                                    .RELATIVE_PATH + "=?",
                    new String[]{fileName, rel}, null)) {
                if (c != null) {
                    while (c.moveToNext()) {
                        Uri old = android.content.ContentUris
                                .withAppendedId(collection, c.getLong(0));
                        resolver.delete(old, null, null);
                    }
                }
            } catch (Throwable ignored) { /* insert still tried */ }
        }
        android.content.ContentValues values =
                new android.content.ContentValues();
        values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                fileName);
        values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,
                fileName.endsWith(".apks")
                        ? "application/octet-stream"
                        : "application/vnd.android.package-archive");
        values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                "Documents/EchoApp/Apps");
        values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(collection, values);
        if (uri == null) {
            throw new java.io.IOException("could not create "
                    + "Documents/EchoApp/Apps/" + fileName);
        }
        long written;
        try {
            try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
                if (out == null) {
                    throw new java.io.IOException("could not open "
                            + "Documents/EchoApp/Apps/" + fileName);
                }
                written = writer.write(out);
            }
        } catch (Throwable e) {
            // Never leave a half-written export behind.
            try { resolver.delete(uri, null, null); }
            catch (Throwable ignored) {}
            if (e instanceof Exception) throw (Exception) e;
            throw new java.io.IOException(errMsg(e));
        }
        values.clear();
        values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
        resolver.update(uri, values, null, null);
        return written;
    }

    private long exportAppLegacy(String fileName, ExportWriter writer)
            throws Exception {
        if (activity.checkSelfPermission(
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            activity.runOnUiThread(() -> activity.requestPermissions(
                    new String[]{android.Manifest.permission
                            .WRITE_EXTERNAL_STORAGE}, 0xE109));
            throw new java.io.IOException(
                    "allow the storage permission, then tap Export app again");
        }
        File dir = new File(new File(android.os.Environment
                .getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOCUMENTS),
                "EchoApp"), "Apps");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new java.io.IOException(
                    "could not create Documents/EchoApp/Apps");
        }
        File dest = new File(dir, fileName);
        File temp = new File(dir, fileName + ".tmp-"
                + java.util.UUID.randomUUID());
        long written;
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                written = writer.write(out);
            }
            if (dest.exists() && !dest.delete()) {
                throw new java.io.IOException(
                        "could not replace " + fileName);
            }
            if (!temp.renameTo(dest)) {
                throw new java.io.IOException(
                        "could not save " + fileName);
            }
        } finally {
            deleteQuietly(temp);
        }
        return written;
    }

    @JavascriptInterface
    public void storageInfo(String callbackId) {
        startBridgeThread("echo-storage", () -> {
            try {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("clonesBytes", dirBytes(clonesDir())
                        + (storageAccessGranted()
                            ? dirBytes(documentsAppsDir()) : 0));
                o.put("documentsAccess", storageAccessGranted());
                o.put("inputBytes", dirBytes(new File(
                        activity.getFilesDir(), "input")));
                o.put("tempBytes", dirBytes(tempDir())
                        + dirBytes(activity.getCacheDir()));
                o.put("stateBytes", dirBytes(stateDir()));
                o.put("signingBytes", dirBytes(new File(
                        activity.getFilesDir(), "signing")));
                long pendingBytes = 0;
                File pendingKey = new File(stateDir(),
                        "pending-backup-key.p12");
                if (pendingKey.isFile()) pendingBytes += pendingKey.length();
                File[] cloneEntries = clonesDir().listFiles();
                if (cloneEntries != null) {
                    for (File f : cloneEntries) {
                        if (f.isDirectory() && f.getName()
                                .startsWith("imported-staging-")) {
                            pendingBytes += dirBytes(f);
                        }
                    }
                }
                o.put("pendingBytes", pendingBytes);
                o.put("freeBytes", activity.getFilesDir().getUsableSpace());
                o.put("freeSpacePath",
                        activity.getFilesDir().getAbsolutePath());
                o.put("canInstall", canInstall());
                String pending = null;
                try {
                    pending = keyPrefs().getString("pendingInstallOp", null);
                    if (pending == null) {
                        pending = keyPrefs().getString("pendingOp", null);
                    }
                } catch (Throwable ignored) {}
                if (pending != null) {
                    try {
                        o.put("pendingOp", new JSONObject(pending));
                    } catch (Throwable corrupt) {
                        o.put("pendingOpCorrupt", true);
                    }
                }
                String notice = startupNotice;
                if (notice != null) {
                    o.put("startupNotice", notice);
                    startupNotice = null; // shown once
                }
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Storage check failed: " + errMsg(e)));
            }
        });
    }

    /** Delete orphan temps/staging/cache files; never referenced
     *  clone APKs, never the current picked input. */
    @JavascriptInterface
    public void cleanupOrphans(String callbackId, String referencedJson) {
        startBridgeThread("echo-cleanup-orphans", () -> {
            if (!claimBusy("cleanup", callbackId)) return;
            try {
                Set<String> referenced = new HashSet<>();
                JSONArray arr = new JSONArray(
                        referencedJson == null ? "[]" : referencedJson);
                for (int i = 0; i < arr.length(); i++) {
                    Object item = arr.opt(i);
                    if (!(item instanceof String)) {
                        throw new Exception("referenced paths list is "
                                + "malformed; cleanup refused so "
                                + "referenced files cannot be deleted");
                    }
                    referenced.add(new File((String) item)
                            .getCanonicalPath());
                }
                long freed = 0;
                int removed = 0;
                List<File> roots = new ArrayList<>();
                roots.add(tempDir());
                if (activity.getCacheDir() != null) roots.add(activity.getCacheDir());
                for (File root : roots) {
                    File[] files = root.listFiles();
                    if (files == null) continue;
                    for (File f : files) {
                        if (f.isFile() && f.getName().startsWith("echoapp-")
                                && !referenced.contains(f.getCanonicalPath())) {
                            long len = f.length();
                            if (f.delete()) { removed++; freed += len; }
                        }
                    }
                }
                List<File> cloneRoots = new ArrayList<>();
                cloneRoots.add(clonesDir());
                if (storageAccessGranted()) {
                    cloneRoots.add(documentsAppsDir());
                }
                for (File cloneRoot : cloneRoots) {
                File[] clones = cloneRoot.listFiles();
                if (clones != null) {
                    for (File f : clones) {
                        boolean orphan = (f.isFile()
                                && (f.getName().contains(".tmp-")
                                    || f.getName().startsWith(
                                        ".publish-journal-")))
                                || (f.isDirectory() && f.getName()
                                        .startsWith("imported-staging-"));
                        if (orphan
                                && !referenced.contains(f.getCanonicalPath())) {
                            long[] freedBox = new long[1];
                            if (deleteCounted(f, freedBox)) removed++;
                            freed += freedBox[0];
                        }
                    }
                }
                }
                // Both clone dirs: clones/imported/<pkg> temp dirs
                // and temp part files are orphans too (referenced
                // final APKs are never touched).
                File importedRoot = new File(clonesDir(), "imported");
                File[] importedDirs = importedRoot.listFiles();
                if (importedDirs != null) {
                    for (File pkgDir : importedDirs) {
                        if (pkgDir.isDirectory()
                                && pkgDir.getName().contains(".tmp-")
                                && !referenced.contains(
                                        pkgDir.getCanonicalPath())) {
                            long[] freedBox = new long[1];
                            if (deleteCounted(pkgDir, freedBox)) removed++;
                            freed += freedBox[0];
                        } else if (pkgDir.isDirectory()) {
                            File[] parts = pkgDir.listFiles();
                            if (parts != null) {
                                for (File part : parts) {
                                    if (part.isFile()
                                            && part.getName().contains(".tmp-")
                                            && !referenced.contains(
                                                    part.getCanonicalPath())) {
                                        long[] freedBox = new long[1];
                                        if (deleteCounted(part, freedBox)) {
                                            removed++;
                                        }
                                        freed += freedBox[0];
                                    }
                                }
                            }
                        }
                    }
                }
                // Input sessions other than the current picked source.
                File inputDir = new File(activity.getFilesDir(), "input");
                File currentParent = null;
                synchronized (pickedLock) {
                    if (pickedApk != null) {
                        currentParent = sessionRootOf(pickedApk);
                    }
                }
                File[] inputs = inputDir.listFiles();
                if (inputs != null) {
                    for (File f : inputs) {
                        if (currentParent != null
                                && f.getCanonicalPath().equals(
                                        currentParent.getCanonicalPath())) {
                            continue;
                        }
                        if (pickedIconPng != null && f.getCanonicalPath()
                                .equals(pickedIconPng.getCanonicalPath())) {
                            continue;
                        }
                        long[] freedBox = new long[1];
                        if (deleteCounted(f, freedBox)) removed++;
                        freed += freedBox[0];
                    }
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("removed", removed);
                o.put("freedBytes", freed);
                o.put("message", "Cleaned " + removed + " orphan item(s), "
                        + "freed about " + (freed / (1024 * 1024)) + " MB. "
                        + "Clone APKs and records were not touched.");
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Cleanup failed: " + errMsg(e)));
            } finally {
                releaseBusy("cleanup", callbackId);
            }
        });
    }

    /** Scan EchoApp-managed clone APKs (for rebuilding records
     *  after localStorage loss). Read-only. */
    @JavascriptInterface
    public void scanOrphanClones(String callbackId) {
        startBridgeThread("echo-scan-orphans", () -> {
            try {
                JSONArray found = new JSONArray();
                List<File> apks = new ArrayList<>();
                collectApks(clonesDir(), apks, 0);
                // 0.27.18: clone files also live in
                // Documents/EchoApp/Apps; scan there too so
                // records can be rebuilt after reinstall.
                if (storageAccessGranted()) {
                    List<File> docApks = new ArrayList<>();
                    collectApks(documentsAppsDir(), docApks, 0);
                    Set<String> seenPaths = new HashSet<>();
                    for (File f : apks) {
                        seenPaths.add(f.getCanonicalPath());
                    }
                    for (File f : docApks) {
                        if (seenPaths.add(f.getCanonicalPath())) {
                            apks.add(f);
                        }
                    }
                }
                int unreadable = 0;
                for (File apk : apks) {
                    if (found.length() >= 500) break;
                    try {
                        CloneEngine.Metadata m = CloneEngine.readMetadata(apk);
                        if (m.packageName == null) continue;
                        JSONObject o = new JSONObject();
                        o.put("pkg", m.packageName);
                        o.put("label", m.label == null ? m.packageName : m.label);
                        o.put("path", apk.getAbsolutePath());
                        o.put("sizeBytes", apk.length());
                        o.put("modifiedAt", apk.lastModified());
                        o.put("versionCode", m.versionCodeLong);
                        o.put("versionName",
                                m.versionName == null ? "" : m.versionName);
                        o.put("splitName",
                                m.splitName == null ? "" : m.splitName);
                        String fp = signerFingerprint(apk);
                        if (!fp.isEmpty()) o.put("signerFingerprint", fp);
                        if (m.echoStampOptions != null) {
                            o.put("stampOptions", m.echoStampOptions);
                        }
                        if (m.echoStampName != null) {
                            o.put("stampName", m.echoStampName);
                        }
                        if (m.echoOriginalPackage != null) {
                            o.put("originalPackage",
                                    m.echoOriginalPackage);
                        }
                        found.put(o);
                    } catch (Throwable ignored) {
                        unreadable++;
                    }
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("clones", found);
                o.put("truncated", apks.size() > found.length()
                        + unreadable);
                o.put("unreadable", unreadable);
                o.put("totalApks", apks.size());
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Orphan scan failed: " + errMsg(e)));
            }
        });
    }

    /**
     * 0.27.17: detect installed EchoApp clones offline by scanning
     * installed packages (App Cloner style). A package counts when
     * it carries the echoapp.clone metadata stamp or its name has
     * the (original).echo<N> shape (pre-stamp clones). EchoApp
     * itself is excluded. Read-only; no network.
     */
    @JavascriptInterface
    public void scanInstalledClones(String callbackId) {
        startBridgeThread("echo-scan-installed", () -> {
            try {
                PackageManager pm = activity.getPackageManager();
                int flags = PackageManager.GET_META_DATA
                        | (Build.VERSION.SDK_INT >= 28
                            ? PackageManager.GET_SIGNING_CERTIFICATES
                            : PackageManager.GET_SIGNATURES);
                JSONArray found = new JSONArray();
                for (PackageInfo info : pm.getInstalledPackages(flags)) {
                    try {
                        String pkg = info.packageName;
                        if (pkg == null
                                || pkg.equals(activity.getPackageName())) {
                            continue;
                        }
                        ApplicationInfo ai = info.applicationInfo;
                        Bundle meta = ai == null ? null : ai.metaData;
                        boolean stamped = meta != null
                                && "1".equals(String.valueOf(
                                    meta.get("echoapp.clone")));
                        if (!echo.celestine.app.engine.AppListLogic
                                .isDetectedClone(pkg, stamped)) {
                            continue;
                        }
                        String[] parsed = echo.celestine.app.engine
                                .AppListLogic.parseEchoClone(pkg);
                        String original = meta == null ? null
                                : meta.getString(
                                    "echoapp.original_package");
                        if (original == null || original.isEmpty()) {
                            original = parsed == null ? "" : parsed[0];
                        }
                        int number = -1;
                        if (meta != null) {
                            Object raw = meta.get("echoapp.clone_number");
                            if (raw != null) {
                                try {
                                    number = Integer.parseInt(
                                            String.valueOf(raw).trim());
                                } catch (NumberFormatException ignored) {}
                            }
                        }
                        if (number < 1 && parsed != null) {
                            number = Integer.parseInt(parsed[1]);
                        }
                        CharSequence label = ai == null ? null
                                : pm.getApplicationLabel(ai);
                        JSONObject o = new JSONObject();
                        o.put("pkg", pkg);
                        o.put("label", label == null ? pkg
                                : label.toString());
                        o.put("originalPackage", original);
                        o.put("number", number < 1 ? 1 : number);
                        o.put("stamped", stamped);
                        o.put("versionCode", versionCodeOf(info));
                        o.put("versionName", info.versionName == null
                                ? "" : info.versionName);
                        o.put("firstInstallTime", info.firstInstallTime);
                        o.put("lastUpdateTime", info.lastUpdateTime);
                        String fp = signerFingerprint(info);
                        if (!fp.isEmpty()) {
                            o.put("signerFingerprint", fp);
                        }
                        if (meta != null) {
                            String stampOptions = meta.getString(
                                    "echoapp.options");
                            if (stampOptions != null
                                    && !stampOptions.isEmpty()
                                    && stampOptions.length() <= 8000) {
                                o.put("stampOptions", stampOptions);
                            }
                            String stampName = meta.getString(
                                    "echoapp.name");
                            if (stampName != null
                                    && !stampName.isEmpty()) {
                                o.put("stampName", stampName);
                            }
                        }
                        found.put(o);
                        if (found.length() >= 500) break;
                    } catch (Throwable ignored) {
                        // One broken package must not kill the scan.
                    }
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("clones", found);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId,
                        error("Clone scan failed: " + errMsg(e)));
            }
        });
    }

    /** 0.27.17: open an installed clone (recovered records). */
    @JavascriptInterface
    public void openInstalledApp(String callbackId, String packageName) {
        startBridgeThread("echo-open-app", () -> {
            try {
                if (!isValidPackage(packageName)) {
                    callback(callbackId, error("Invalid package name."));
                    return;
                }
                Intent launch = activity.getPackageManager()
                        .getLaunchIntentForPackage(packageName);
                if (launch == null) {
                    callback(callbackId, error(
                            "This clone has no launcher screen."));
                    return;
                }
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(launch);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId,
                        error("Could not open clone: " + errMsg(e)));
            }
        });
    }

    /**
     * 0.27.20: recover a clone's current icon from the installed
     * clone itself (App Cloner style). The custom image is not in
     * the metadata stamp and the internal note is lost on
     * uninstall, but the final icon is embedded in the installed
     * clone. Prefer the lossless whole-icon PNG EchoApp wrote
     * into the clone; otherwise render the launcher icon Android
     * shows for it. Read-only; failure is reported, never fatal.
     */
    @JavascriptInterface
    public void extractCloneIcon(String callbackId,
            String packageName) {
        startBridgeThread("echo-extract-icon", () -> {
            try {
                if (!isValidPackage(packageName)) {
                    callback(callbackId,
                            error("Invalid package name."));
                    return;
                }
                PackageManager pm = activity.getPackageManager();
                ApplicationInfo ai;
                try {
                    ai = pm.getApplicationInfo(packageName, 0);
                } catch (PackageManager.NameNotFoundException e) {
                    callback(callbackId, error(
                            "Installed clone not found."));
                    return;
                }
                byte[] embedded = ai == null || ai.sourceDir == null
                        ? null
                        : echo.celestine.app.engine.IconRecovery
                            .embeddedWholeIconPng(
                                    new File(ai.sourceDir));
                JSONObject o = new JSONObject();
                o.put("ok", true);
                if (embedded != null && embedded.length > 0) {
                    o.put("iconDataUri", "data:image/png;base64,"
                            + Base64.encodeToString(embedded,
                                    Base64.NO_WRAP));
                    o.put("source", "embedded");
                } else {
                    o.put("iconDataUri",
                            renderAppIconDataUri(packageName, 512));
                    o.put("source", "rendered");
                }
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error(
                        "Icon could not be read from installed "
                        + "clone: " + errMsg(e)));
            }
        });
    }

    private static void collectApks(File dir, List<File> out, int depth) {
        if (dir == null || depth > 3 || out.size() > 2000) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                if (!child.getName().startsWith("imported-staging-")) {
                    collectApks(child, out, depth + 1);
                }
            } else if (child.getName().toLowerCase(Locale.US)
                    .endsWith(".apk") && !child.getName().contains(".tmp-")) {
                out.add(child);
            }
        }
    }

    /** SHA-256 signer fingerprint of an APK via PackageManager
     *  archive info, or "" when unavailable. */
    /** Full signer set (multi-signer aware), normalized plain hex
     *  joined with commas; falls back to PackageManager first
     *  signer when the signing block cannot be parsed. */
    private String signerFingerprintSet(File apk) {
        try {
            java.util.TreeSet<String> fps = new java.util.TreeSet<>(
                    echo.celestine.app.engine.ApkSigner
                            .signerFingerprints(apk));
            if (fps != null && !fps.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (String fp : fps) {
                    String norm = CloneBundle.normalizeFingerprint(fp);
                    if (norm == null) continue;
                    if (sb.length() > 0) sb.append(',');
                    sb.append(norm);
                }
                if (sb.length() > 0) return sb.toString();
            }
        } catch (Throwable ignored) {}
        String single = signerFingerprint(apk);
        String norm = CloneBundle.normalizeFingerprint(single);
        return norm == null ? "" : norm;
    }

    private String signerFingerprint(File apk) {
        try {
            PackageManager pm = activity.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= 28
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            PackageInfo info = pm.getPackageArchiveInfo(
                    apk.getAbsolutePath(), flags);
            return signerFingerprint(info);
        } catch (Throwable ignored) {}
        return "";
    }

    /** SHA-256 signer fingerprint from PackageInfo, or "". */
    private String signerFingerprint(PackageInfo info) {
        try {
            if (info == null) return "";
            byte[] certBytes = null;
            if (Build.VERSION.SDK_INT >= 28 && info.signingInfo != null) {
                android.content.pm.Signature[] sigs =
                        info.signingInfo.getApkContentsSigners();
                if (sigs != null && sigs.length > 0) {
                    certBytes = sigs[0].toByteArray();
                }
            } else if (info.signatures != null && info.signatures.length > 0) {
                certBytes = info.signatures[0].toByteArray();
            }
            if (certBytes == null) return "";
            java.security.cert.Certificate cert =
                    java.security.cert.CertificateFactory.getInstance("X.509")
                            .generateCertificate(
                                    new ByteArrayInputStream(certBytes));
            if (cert instanceof X509Certificate) {
                return SigningKeyFile.fingerprint((X509Certificate) cert);
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private volatile String startupNotice;

    private void persistPendingOp(String op, String detail) {
        try {
            JSONObject o = new JSONObject();
            o.put("op", op);
            o.put("detail", detail == null ? "" : detail);
            o.put("startedAt", System.currentTimeMillis());
            // Install pending lives in its own slot: a later busy
            // operation must not overwrite an install still awaiting
            // the user, and vice versa.
            String slot = op != null && op.startsWith("install-")
                    ? "pendingInstallOp" : "pendingOp";
            keyPrefs().edit().putString(slot, o.toString()).commit();
        } catch (Throwable ignored) {}
    }

    private void clearPendingOp(String op) {
        try {
            String slot = op != null && op.startsWith("install-")
                    ? "pendingInstallOp" : "pendingOp";
            String raw = keyPrefs().getString(slot, null);
            if (raw == null) return;
            if (op == null || op.equals(new JSONObject(raw).optString("op"))) {
                keyPrefs().edit().remove(slot).commit();
            }
        } catch (Throwable ignored) {}
    }

    /** Startup: abandon our own stale PackageInstaller sessions
     *  (process death leftovers), but never one that is actively
     *  awaiting user confirmation recently. Surface a notice. */
    private void reconcileStartupState() {
        try {
            // 0.27.22: drop a downloaded update that has landed
            // (installed version reached it) so it never piles up.
            cleanCachedUpdates(null);
            String pending = startupPendingSnapshot;
            if (pending != null) {
                try {
                    JSONObject o = new JSONObject(pending);
                    long startedAt = o.optLong("startedAt", 0);
                    String op = o.optString("op", "unknown");
                    String detail = o.optString("detail", "");
                    boolean previousProcess = startedAt < createdAtMs;
                    if (previousProcess || System.currentTimeMillis()
                            - startedAt > 60_000) {
                        String note = null;
                        boolean keepMarker = false;
                        if ("install-single".equals(op)
                                || "install-session".equals(op)) {
                            InstallReconcile r =
                                    reconcileInstallPending(op, detail);
                            note = r.notice;
                            keepMarker = r.keepMarker;
                            if (keepMarker && r.markNotified) {
                                // Session still open: keep the
                                // marker but flag it notified so
                                // later launches stay silent until
                                // the session resolves.
                                try {
                                    JSONObject d = new JSONObject(detail);
                                    d.put("notified", true);
                                    JSONObject wrap = new JSONObject(pending);
                                    wrap.put("detail", d.toString());
                                    String slot0 = "pendingInstallOp";
                                    if (pending.equals(keyPrefs()
                                            .getString(slot0, null))) {
                                        keyPrefs().edit().putString(
                                                slot0, wrap.toString())
                                                .commit();
                                    }
                                } catch (Throwable ignored) {}
                            }
                        } else {
                            note = "A previous operation (" + op
                                    + ") did not finish before EchoApp "
                                    + "closed. Check the Cloned list "
                                    + "before retrying; nothing was "
                                    + "deleted automatically.";
                        }
                        if (note != null) startupNotice = note;
                        // Clear only if still the snapshot: a new
                        // operation's pending state is never erased.
                        if (!keepMarker) {
                            String slot = op.startsWith("install-")
                                    ? "pendingInstallOp" : "pendingOp";
                            String current = keyPrefs()
                                    .getString(slot, null);
                            if (pending.equals(current)) {
                                keyPrefs().edit().remove(slot).commit();
                            }
                        }
                    }
                } catch (Throwable corrupt) {
                    startupNotice = "A saved pending-operation record "
                            + "was corrupt and has been cleared.";
                    for (String slot : new String[]{"pendingInstallOp",
                            "pendingOp"}) {
                        String current = keyPrefs().getString(slot, null);
                        if (pending.equals(current)) {
                            keyPrefs().edit().remove(slot).commit();
                        }
                    }
                }
            }
            PackageInstaller installer =
                    activity.getPackageManager().getPackageInstaller();
            int abandoned = 0;
            for (PackageInstaller.SessionInfo info : installer.getMySessions()) {
                long age = System.currentTimeMillis()
                        - info.getCreatedMillis();
                if (age > INSTALL_TIMEOUT_MS && !info.isActive()
                        && !InstallResultReceiver.isConfirmLaunched(
                                info.getSessionId())) {
                    try {
                        installer.abandonSession(info.getSessionId());
                        abandoned++;
                    } catch (Throwable ignored) {}
                }
            }
            if (abandoned > 0) {
                startupNotice = (startupNotice == null ? "" : startupNotice + " ")
                        + abandoned + " stale install session(s) from a "
                        + "previous run were abandoned.";
            }
        } catch (Throwable ignored) {}
    }

    /** Outcome of reconciling a pending-install marker. */
    private static final class InstallReconcile {
        String notice;       // null = silent
        boolean keepMarker;  // session still open
        boolean markNotified;
    }

    /** Detail JSON for a pending install: package, when the
     *  installer opened, the built clone's expected version, and
     *  a snapshot of what was installed before, so completion
     *  can be proven (and cleared silently) at next startup
     *  even for same-version edits. */
    private String installPendingDetail(String pkg,
            long expectedVersionCode, String expectedVersionName,
            int sessionId) {
        try {
            JSONObject detail = new JSONObject();
            detail.put("pkg", pkg == null ? "" : pkg);
            detail.put("openedAt", System.currentTimeMillis());
            detail.put("expectedVersionCode", expectedVersionCode);
            detail.put("expectedVersionName",
                    expectedVersionName == null ? ""
                            : expectedVersionName);
            if (sessionId >= 0) detail.put("sessionId", sessionId);
            long prevCode = -1;
            long prevUpdate = 0;
            if (pkg != null && !pkg.isEmpty()) {
                try {
                    PackageInfo info = activity.getPackageManager()
                            .getPackageInfo(pkg, 0);
                    prevCode = Build.VERSION.SDK_INT >= 28
                            ? info.getLongVersionCode()
                            : info.versionCode;
                    prevUpdate = info.lastUpdateTime;
                } catch (Throwable notInstalled) {}
            }
            detail.put("prevVersionCode", prevCode);
            detail.put("prevLastUpdateTime", prevUpdate);
            detail.put("prevKnown", true);
            return detail.toString();
        } catch (Throwable e) {
            return "{\"pkg\":\"" + (pkg == null ? "" : pkg) + "\"}";
        }
    }

    /** Reconcile an install left awaiting the user by process
     *  death. A completed install clears silently (stage 30:
     *  the single-APK installer has no result callback, so the
     *  marker used to survive every success and toast on the
     *  next launch). Only a truly incomplete install warns,
     *  once; an open session keeps its marker, notified. */
    private InstallReconcile reconcileInstallPending(String op,
            String detail) {
        InstallReconcile out = new InstallReconcile();
        String pkg = "";
        long openedAt = 0;
        long expectedCode = -1;
        long prevCode = -1;
        long prevUpdate = 0;
        boolean prevKnown = false;
        boolean notified = false;
        int sessionId = -1;
        try {
            JSONObject d = new JSONObject(detail);
            pkg = d.optString("pkg", "");
            openedAt = d.optLong("openedAt", 0);
            expectedCode = d.optLong("expectedVersionCode", -1);
            prevCode = d.optLong("prevVersionCode", -1);
            prevUpdate = d.optLong("prevLastUpdateTime", 0);
            prevKnown = d.optBoolean("prevKnown", false);
            notified = d.optBoolean("notified", false);
            sessionId = d.optInt("sessionId", -1);
        } catch (Throwable ignored) {}
        boolean sessionOpen = false;
        if (sessionId >= 0) {
            try {
                PackageInstaller.SessionInfo info = activity
                        .getPackageManager().getPackageInstaller()
                        .getSessionInfo(sessionId);
                sessionOpen = info != null;
            } catch (Throwable ignored) {}
        }
        boolean installed = false;
        long installedCode = -1;
        long installedUpdate = 0;
        if (!pkg.isEmpty()) {
            try {
                PackageInfo info = activity.getPackageManager()
                        .getPackageInfo(pkg, 0);
                installed = true;
                installedCode = Build.VERSION.SDK_INT >= 28
                        ? info.getLongVersionCode() : info.versionCode;
                installedUpdate = info.lastUpdateTime;
            } catch (Throwable notInstalled) {}
        }
        echo.celestine.app.engine.PendingInstallLogic.Decision decision =
                echo.celestine.app.engine.PendingInstallLogic.decide(
                        openedAt, expectedCode, prevCode, prevKnown,
                        prevUpdate, installed, installedCode,
                        installedUpdate, sessionOpen, notified,
                        System.currentTimeMillis());
        switch (decision) {
            case SILENT_CLEAR:
            case KEEP_SILENT:
                out.keepMarker = decision
                        == echo.celestine.app.engine
                                .PendingInstallLogic.Decision.KEEP_SILENT;
                return out;
            case WARN_KEEP:
                out.keepMarker = true;
                out.markNotified = true;
                out.notice = "Install still waiting for confirmation.";
                return out;
            default: // WARN_CLEAR
                out.notice = "Previous install didn't finish. "
                        + "You can install again.";
                return out;
        }
    }

    /** JS proof hook: the UI proved (via installedVersions)
     *  that a single-APK install landed, so clear its native
     *  pending marker in-process instead of leaving it for the
     *  next startup to reconcile. Only clears a marker for the
     *  same package. */
    @JavascriptInterface
    public void clearPendingInstall(String callbackId, String pkg) {
        try {
            String raw = keyPrefs().getString("pendingInstallOp", null);
            if (raw != null) {
                JSONObject o = new JSONObject(raw);
                JSONObject d = new JSONObject(o.optString("detail", "{}"));
                if (pkg == null || pkg.isEmpty()
                        || pkg.equals(d.optString("pkg", ""))) {
                    keyPrefs().edit().remove("pendingInstallOp").commit();
                }
            }
        } catch (Throwable ignored) {}
        JSONObject o = new JSONObject();
        try { o.put("ok", true); } catch (Throwable ignored) {}
        callback(callbackId, o);
    }

    // --- In-app update (0.26.0): GitHub Releases, user-tapped only ---
    //
    // The clone engine stays local. These two methods are the only
    // network calls in EchoApp, and they run only when the user taps
    // Check / Download in Settings. Native (not WebView fetch) so the
    // APK streams to disk with a size cap instead of sitting in JS
    // memory, and so URL/host validation cannot be bypassed by the
    // page: fixed repository, https + GitHub hosts only, exact asset
    // name shape, SHA-256 from the release SHA256SUMS must match or
    // the download is deleted and nothing is installed.

    private File updatesDir() {
        File dir = new File(activity.getFilesDir(), "updates");
        dir.mkdirs();
        return dir;
    }

    private static String sha256HexOfFile(File file) {
        try (InputStream in = new java.io.FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) digest.update(buf, 0, n);
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format(Locale.US, "%02x", b));
            }
            return hex.toString();
        } catch (Throwable e) {
            return null;
        }
    }

    private static String readSmallTextFile(File file) {
        try {
            if (!file.isFile() || file.length() > 4096) return null;
            byte[] data = java.nio.file.Files.readAllBytes(
                    file.toPath());
            return new String(data, "UTF-8");
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * Keep at most one downloaded update: delete partials,
     * orphan sidecars, anything at/below the installed version,
     * and every cached APK except keepApkName (or the newest
     * when keepApkName is null).
     */
    private void cleanCachedUpdates(String keepApkName) {
        try {
            File dir = updatesDir();
            File[] files = dir.listFiles();
            if (files == null) return;
            String keep = keepApkName;
            if (keep == null) {
                for (File f : files) {
                    String name = f.getName();
                    if (!f.isFile()
                            || !UpdateLogic.isReleaseApkName(name)
                            || UpdateLogic.cachedStale(name,
                                    currentVersionName())) {
                        continue;
                    }
                    if (keep == null || UpdateLogic.compareVersions(
                            UpdateLogic.versionFromApkName(name),
                            UpdateLogic.versionFromApkName(keep)) > 0) {
                        keep = name;
                    }
                }
            }
            for (File f : files) {
                if (!f.isFile()) continue;
                String name = f.getName();
                boolean keepFile = name.equals(keep)
                        || name.equals(
                                UpdateLogic.cachedHashName(keep));
                if (!keepFile) deleteQuietly(f);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * The already-downloaded, already-verified update for
     * apkName, or null. The file hash is recomputed and must
     * match the sidecar recorded when SHA256SUMS verified it,
     * and the archive must still be EchoApp newer than this
     * build; any mismatch deletes the cache so the caller
     * downloads fresh. No network is touched here.
     */
    private File reusableCachedUpdate(String apkName,
                                      long expectedSize) {
        File dir = updatesDir();
        File apk = new File(dir, apkName);
        File sidecar = new File(dir,
                UpdateLogic.cachedHashName(apkName));
        if (!apk.isFile() || apk.length() == 0
                || apk.length() > UpdateLogic.MAX_APK_BYTES
                || (expectedSize > 0
                        && apk.length() != expectedSize)) {
            deleteQuietly(apk);
            deleteQuietly(sidecar);
            return null;
        }
        PackageInfo archive = activity.getPackageManager()
                .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
        long archiveCode = archive == null ? 0
                : Build.VERSION.SDK_INT >= 28
                        ? archive.getLongVersionCode()
                        : archive.versionCode;
        boolean ok = archive != null
                && activity.getPackageName().equals(
                        archive.packageName)
                && UpdateLogic.cachedReusable(apkName, apk.getName(),
                        readSmallTextFile(sidecar),
                        sha256HexOfFile(apk), archiveCode,
                        currentVersionCode());
        if (!ok) {
            deleteQuietly(apk);
            deleteQuietly(sidecar);
            return null;
        }
        return apk;
    }

    private String currentVersionName() {
        try {
            PackageInfo info = activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), 0);
            return info.versionName == null ? "" : info.versionName;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private long currentVersionCode() {
        try {
            PackageInfo info = activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28
                    ? info.getLongVersionCode() : info.versionCode;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private boolean isDebugBuild() {
        try {
            return (activity.getApplicationInfo().flags
                    & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private JSONObject updateError(String kind, String message) {
        JSONObject o = error(message);
        try { o.put("errorKind", kind); } catch (Throwable ignored) {}
        return o;
    }

    /**
     * GET with manual redirect following: every hop must stay https
     * on a GitHub host (UpdateLogic.isAllowedRedirectUrl). Returns
     * the open connection on HTTP 200; throws UpdateHttpException
     * with the status code otherwise.
     */
    private static final class UpdateHttpException extends Exception {
        final int code;
        UpdateHttpException(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    private HttpURLConnection openUpdateConnection(String url,
            String accept) throws Exception {
        return openUpdateConnection(url, accept, "GET");
    }

    private HttpURLConnection openUpdateConnection(String url,
            String accept, String method) throws Exception {
        String current = url;
        for (int hop = 0; hop <= 5; hop++) {
            if (!UpdateLogic.isAllowedRedirectUrl(current)) {
                throw new Exception("Blocked non-GitHub update URL.");
            }
            HttpURLConnection conn = (HttpURLConnection)
                    new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestMethod(method);
            conn.setRequestProperty("User-Agent",
                    "EchoApp/" + currentVersionName());
            conn.setRequestProperty("Accept", accept);
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new Exception("Update download redirect failed.");
                }
                current = new URL(new URL(current), location).toString();
                continue;
            }
            if (code != 200) {
                conn.disconnect();
                throw new UpdateHttpException(code);
            }
            return conn;
        }
        throw new Exception("Too many update download redirects.");
    }

    /** Read a small response fully, hard-capped. */
    private byte[] readCapped(HttpURLConnection conn, long cap)
            throws Exception {
        long declared = conn.getContentLengthLong();
        if (declared > cap) throw new Exception("Update response too large.");
        try (InputStream in = conn.getInputStream();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            long total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > cap) {
                    throw new Exception("Update response too large.");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            conn.disconnect();
        }
    }

    private String updateHttpMessage(UpdateHttpException e,
                                     boolean checking) {
        if (e.code == 404) {
            return checking ? "No release found yet."
                    : "Update file not found on GitHub.";
        }
        if (e.code == 403 || e.code == 429) {
            return "GitHub rate limit reached. Try again later.";
        }
        return "GitHub returned an error (" + e.code + "). Try again later.";
    }

    /**
     * Check the latest GitHub release. Returns ok + current/latest
     * version, release notes (plain text, capped) and the asset list
     * (name/url/size, download URLs pre-validated); the UI picks the
     * APK + SHA256SUMS assets with the same rules native re-checks
     * on download. Offline / 404 / rate-limit are short plain errors.
     */
    @JavascriptInterface
    public void checkForUpdate(String callbackId) {
        startBridgeThread("echo-update-check", () -> {
            try {
                // Public Atom feed, not the REST API: unauthenticated
                // API calls are rate-limited per IP (60/hour), which
                // mobile carrier NAT exhausts quickly.
                HttpURLConnection conn = openUpdateConnection(
                        UpdateLogic.RELEASES_ATOM,
                        "application/atom+xml");
                String feed = new String(readCapped(conn,
                        UpdateLogic.MAX_JSON_BYTES), "UTF-8");
                String tag = UpdateLogic.atomLatestTag(feed);
                if (tag == null) {
                    callback(callbackId, updateError("parse",
                            "Could not read the latest release info."));
                    return;
                }
                String latest = tag.startsWith("v")
                        || tag.startsWith("V") ? tag.substring(1) : tag;
                String apkName = UpdateLogic.apkNameForVersion(latest);
                String apkUrl = apkName == null ? null
                        : UpdateLogic.downloadUrl(tag, apkName);
                String sumsUrl = UpdateLogic.downloadUrl(tag,
                        "SHA256SUMS");
                JSONArray assets = new JSONArray();
                if (apkUrl != null && sumsUrl != null) {
                    // Prove the checksum file exists and names this
                    // APK before offering the download button.
                    HttpURLConnection sumsConn = openUpdateConnection(
                            sumsUrl, "application/octet-stream");
                    String sumsText = new String(readCapped(sumsConn,
                            UpdateLogic.MAX_SUMS_BYTES), "UTF-8");
                    if (UpdateLogic.parseSha256Sums(sumsText, apkName)
                            != null) {
                        long size = 0;
                        try {
                            HttpURLConnection head =
                                    openUpdateConnection(apkUrl,
                                            "application/octet-stream",
                                            "HEAD");
                            size = Math.max(0,
                                    head.getContentLengthLong());
                            head.disconnect();
                        } catch (Throwable ignored) {
                            // Size is display-only; download re-checks.
                        }
                        JSONObject apk = new JSONObject();
                        apk.put("name", apkName);
                        apk.put("url", apkUrl);
                        apk.put("size", size);
                        assets.put(apk);
                        JSONObject sums = new JSONObject();
                        sums.put("name", "SHA256SUMS");
                        sums.put("url", sumsUrl);
                        sums.put("size", sumsText.length());
                        assets.put(sums);
                    }
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("currentVersion", currentVersionName());
                o.put("currentVersionCode", currentVersionCode());
                o.put("debugBuild", isDebugBuild());
                o.put("latestVersion", latest);
                o.put("tag", tag);
                o.put("releaseName",
                        UpdateLogic.atomLatestTitle(feed));
                o.put("notes", UpdateLogic.atomLatestNotes(feed));
                o.put("publishedAt",
                        UpdateLogic.atomLatestUpdated(feed));
                o.put("assets", assets);
                callback(callbackId, o);
            } catch (UpdateHttpException e) {
                callback(callbackId, updateError(
                        e.code == 404 ? "notfound" : "http",
                        updateHttpMessage(e, true)));
            } catch (java.io.IOException e) {
                callback(callbackId, updateError("offline",
                        "Could not reach GitHub. Check your connection and try again."));
            } catch (Throwable e) {
                callback(callbackId, updateError("parse",
                        "Could not read the latest release info. Try again."));
            }
        });
    }

    /**
     * Download the chosen release APK, verify it against the
     * release SHA256SUMS, then open the system installer (Android
     * asks the user to confirm once). Any validation failure
     * deletes the download and installs nothing. JS-supplied values
     * are re-validated here; the UI cannot point this elsewhere.
     */
    @JavascriptInterface
    public void downloadUpdate(String callbackId, String apkName,
                               String apkUrl, String sumsUrl,
                               long expectedSize) {
        if (!UpdateLogic.isReleaseApkName(apkName)
                || !UpdateLogic.isAllowedDownloadUrl(apkUrl, apkName)) {
            callback(callbackId, updateError("invalid",
                    "Update download was blocked (unexpected file)."));
            return;
        }
        String sumsName = sumsUrl != null
                && sumsUrl.endsWith("/SHA256SUMS.txt")
                ? "SHA256SUMS.txt" : "SHA256SUMS";
        if (!UpdateLogic.isAllowedDownloadUrl(sumsUrl, sumsName)) {
            callback(callbackId, updateError("invalid",
                    "Update download was blocked (no checksum file)."));
            return;
        }
        if (expectedSize < 0
                || expectedSize > UpdateLogic.MAX_APK_BYTES) {
            callback(callbackId, updateError("invalid",
                    "Update download was blocked (unexpected size)."));
            return;
        }
        if (!canInstall()) {
            openInstallSettings();
            callback(callbackId, updateError("permission",
                    "Install permission not granted yet. Allow it for EchoApp, then try again."));
            return;
        }
        if (!claimBusy("update", callbackId)) return;
        startBridgeThread("echo-update-download", () -> {
            File part = null;
            boolean sessionStarted = false;
            AtomicReference<HttpURLConnection> activeConn =
                    new AtomicReference<>();
            cancelHooks.put(callbackId, () -> {
                HttpURLConnection c = activeConn.get();
                if (c != null) {
                    try { c.disconnect(); } catch (Throwable ignored) {}
                }
            });
            try {
                // 0) Reuse a verified download for this exact
                //    version (installer was cancelled last time):
                //    hash re-checked locally, no network at all.
                cleanCachedUpdates(apkName);
                File cached = reusableCachedUpdate(apkName,
                        expectedSize);
                if (cached != null) {
                    throwIfCancelled(callbackId);
                    progress(callbackId, 88,
                            "Using downloaded update…");
                    progress(callbackId, 92, "Opening installer…");
                    sessionStarted = true;
                    List<File> oneCached = new ArrayList<>();
                    oneCached.add(cached);
                    installViaSession(oneCached, callbackId,
                            "update", false, 92, 2);
                    return;
                }
                progress(callbackId, 2, "Downloading…");
                // 1) Checksum first: no expected hash, no download.
                throwIfCancelled(callbackId);
                HttpURLConnection sumsConn = openUpdateConnection(
                        sumsUrl, "application/octet-stream");
                activeConn.set(sumsConn);
                String sumsText = new String(readCapped(sumsConn,
                        UpdateLogic.MAX_SUMS_BYTES), "UTF-8");
                String expectedHash = UpdateLogic.parseSha256Sums(
                        sumsText, apkName);
                if (expectedHash == null) {
                    throw new Exception("Checksum for " + apkName
                            + " not found in SHA256SUMS. Nothing was installed.");
                }
                // 2) Stream the APK to files/updates/*.part, capped
                //    by the hard cap and by free space.
                File dir = updatesDir();
                // One stored update only; the reuse check above
                // already removed an invalid cache for apkName.
                cleanCachedUpdates(apkName);
                long usable = dir.getUsableSpace();
                long cap = UpdateLogic.MAX_APK_BYTES;
                if (usable > 0) {
                    cap = Math.min(cap,
                            Math.max(0, usable - 32L * 1024 * 1024));
                }
                if (expectedSize > 0 && expectedSize > cap) {
                    throw new Exception(
                            "Not enough free space for the update.");
                }
                part = new File(dir, apkName + ".part");
                MessageDigest digest =
                        MessageDigest.getInstance("SHA-256");
                long total = 0;
                throwIfCancelled(callbackId);
                HttpURLConnection conn = openUpdateConnection(
                        apkUrl, "application/octet-stream");
                activeConn.set(conn);
                try {
                    long declared = conn.getContentLengthLong();
                    if (declared > cap
                            || (expectedSize > 0 && declared > 0
                                    && declared != expectedSize)) {
                        throw new Exception(
                                "Update download size does not match the release. Nothing was installed.");
                    }
                    try (InputStream in = conn.getInputStream();
                         FileOutputStream out =
                                 new FileOutputStream(part)) {
                        byte[] buf = new byte[65536];
                        int n;
                        long lastProgressAt = 0;
                        long sizeForPct = declared > 0 ? declared
                                : expectedSize;
                        while ((n = in.read(buf)) >= 0) {
                            throwIfCancelled(callbackId);
                            total += n;
                            if (total > cap) {
                                throw new Exception(
                                        "Update download is too large. Nothing was installed.");
                            }
                            digest.update(buf, 0, n);
                            out.write(buf, 0, n);
                            long now = System.currentTimeMillis();
                            if (now - lastProgressAt >= 250) {
                                lastProgressAt = now;
                                int pct = sizeForPct > 0
                                        ? (int) Math.min(85,
                                                5 + total * 80 / sizeForPct)
                                        : 50;
                                progress(callbackId, pct,
                                        "Downloading… "
                                        + (total / 1048576) + " MB"
                                        + (sizeForPct > 0
                                                ? " / " + (sizeForPct / 1048576)
                                                        + " MB" : ""));
                            }
                        }
                        throwIfCancelled(callbackId);
                        out.flush();
                    }
                } finally {
                    conn.disconnect();
                }
                if (total == 0
                        || (expectedSize > 0 && total != expectedSize)) {
                    throw new Exception(
                            "Update download size does not match the release. Nothing was installed.");
                }
                progress(callbackId, 88, "Verifying SHA-256…");
                // 3) Checksum must match exactly, or abort.
                StringBuilder hex = new StringBuilder();
                for (byte b : digest.digest()) {
                    hex.append(String.format(Locale.US, "%02x", b));
                }
                if (!expectedHash.equals(hex.toString())) {
                    throw new Exception(
                            "Checksum mismatch. The download was deleted and nothing was installed.");
                }
                File apk = new File(dir, apkName);
                if (!part.renameTo(apk)) {
                    throw new Exception(
                            "Could not save the update file.");
                }
                part = null;
                // 4) It must really be EchoApp, and newer than this
                //    build, before the installer ever sees it.
                PackageInfo archive = activity.getPackageManager()
                        .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
                if (archive == null || !activity.getPackageName()
                        .equals(archive.packageName)) {
                    deleteQuietly(apk);
                    throw new Exception(
                            "Downloaded file is not EchoApp. Nothing was installed.");
                }
                long archiveCode = Build.VERSION.SDK_INT >= 28
                        ? archive.getLongVersionCode()
                        : archive.versionCode;
                if (archiveCode <= currentVersionCode()) {
                    deleteQuietly(apk);
                    throw new Exception(
                            "Downloaded version is not newer than this one. Nothing was installed.");
                }
                // Record the verified hash beside the APK so a
                // cancelled installer can reuse this download
                // next tap without fetching it again.
                try {
                    java.nio.file.Files.write(new File(dir,
                            UpdateLogic.cachedHashName(apkName))
                            .toPath(),
                            (expectedHash + "\n").getBytes("UTF-8"));
                } catch (Throwable ignored) {
                    // No sidecar = next tap downloads again;
                    // never block this install over it.
                }
                // 5) PackageInstaller session (not ACTION_VIEW):
                //    the system reports confirmation launched and
                //    the final success/failure back to us, so a
                //    confirmation that cannot open, a cancelled
                //    install, or a failure settles with a clear
                //    retry error instead of leaving the overlay
                //    stuck at "Opening installer…". No pending
                //    marker: this process is replaced by the
                //    update itself on success.
                throwIfCancelled(callbackId);
                progress(callbackId, 92, "Opening installer…");
                sessionStarted = true;
                List<File> one = new ArrayList<>();
                one.add(apk);
                installViaSession(one, callbackId, "update", false, 92, 2);
            } catch (UpdateHttpException e) {
                deleteQuietly(part);
                callback(callbackId, updateError(
                        e.code == 404 ? "notfound" : "http",
                        updateHttpMessage(e, false)));
            } catch (java.io.IOException e) {
                deleteQuietly(part);
                callback(callbackId, isCancelled(callbackId)
                        ? updateError("cancelled", "Stopped.")
                        : updateError("offline",
                        "Download failed. Check your connection and try again."));
            } catch (Throwable e) {
                deleteQuietly(part);
                callback(callbackId, updateError("failed", errMsg(e)));
            } finally {
                // installViaSession releases the busy guard itself
                // when the session settles (success/failure/stop).
                if (!sessionStarted) releaseBusy("update", callbackId);
            }
        });
    }

    private static String datedName(String base, String ext) {
        String date = new java.text.SimpleDateFormat("yyyy-MM-dd",
                Locale.US).format(new Date());
        return base + "-" + date + ext;
    }

    @JavascriptInterface
    public void pickApk(String callbackId) {
        if (!claimPending("pick", callbackId, "pick")) return;
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            // */* with no MIME restriction: .apks/.xapk/.apkm split
            // containers and APKs with odd provider MIME types must
            // still be pickable; content is validated after copy.
            intent.setType("*/*");
            // Split apps: allow picking base + split APKs together.
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            try {
                activity.startActivityForResult(intent, REQ_PICK_APK);
            } catch (Throwable e) {
                releasePending("pick", callbackId);
                callback(callbackId, error("File picker unavailable: " + errMsg(e)));
            }
        });
    }

    /** Pick a replacement launcher icon image (SAF, image/*). */
    @JavascriptInterface
    public void pickIcon(String callbackId) {
        if (!claimPending("icon", callbackId, "icon")) return;
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("image/*");
            try {
                activity.startActivityForResult(intent, REQ_PICK_ICON);
            } catch (Throwable e) {
                releasePending("icon", callbackId);
                callback(callbackId, error("Image picker unavailable: " + errMsg(e)));
            }
        });
    }

    /** Called from MainActivity.onActivityResult. Returns true if handled. */
    boolean onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_EXPORT_BUNDLE || requestCode == REQ_IMPORT_BUNDLE) {
            final String cb;
            final String json;
            synchronized (pendingLock) {
                cb = pendingBundleCallback;
                json = pendingBundleJson;
                pendingBundleCallback = null;
                pendingBundleJson = null;
                pendingSince.remove("bundle");
            }
            if (cb == null) return true; // stale/duplicate result
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                callback(cb, error("Clone bundle file selection cancelled."));
                return true;
            }
            Uri uri = data.getData();
            boolean export = requestCode == REQ_EXPORT_BUNDLE;
            if (!(export ? "export-bundle" : "import-bundle").equals(consumePendingOpType("bundle"))) {
                callback(cb, error("Clone bundle result did not match the pending operation; it was ignored."));
                return true;
            }
            startBridgeThread("echo-bundle", () -> {
                if (!claimBusy("bundle", cb)) return;
                File tmp = null;
                try {
                    if (export) {
                        if (json == null || json.length() > MAX_JSON_CHARS) {
                            throw new Exception("clone records payload is missing or too large");
                        }
                        JSONObject payload = new JSONObject(json);
                        JSONArray records = payload.optJSONArray("records");
                        Map<String, List<File>> apkFiles = new java.util.LinkedHashMap<>();
                        Map<String, String> splitNameMap = new HashMap<>();
                        Map<String, String> partFingerprints = new HashMap<>();
                        List<String> exportWarnings = new ArrayList<>();
                        int missing = 0;
                        if (records != null) {
                            if (records.length() > 500) {
                                throw new Exception("too many clone records in bundle");
                            }
                            for (int i = 0; i < records.length(); i++) {
                                JSONObject rec = records.optJSONObject(i);
                                if (rec == null) continue;
                                String pkg = rec.optString("pkg", "");
                                requireValidPackage(pkg);
                                if (apkFiles.containsKey(pkg)) {
                                    throw new Exception("duplicate clone "
                                            + "record in bundle export: " + pkg);
                                }
                                JSONArray splitNamesArr =
                                        rec.optJSONArray("splitNames");
                                if (splitNamesArr != null) {
                                    for (int j = 0; j < splitNamesArr.length(); j++) {
                                        String sn = splitNamesArr.optString(j, "");
                                        if (!sn.isEmpty()) {
                                            splitNameMap.put(pkg + "#" + (j + 1), sn);
                                        }
                                    }
                                }
                                List<File> files = new ArrayList<>();
                                JSONArray paths = rec.optJSONArray("paths");
                                List<String> rawPaths = new ArrayList<>();
                                if (paths != null) {
                                    for (int j = 0; j < paths.length(); j++) {
                                        rawPaths.add(paths.optString(j, ""));
                                    }
                                } else if (!rec.optString("path", "").isEmpty()) {
                                    rawPaths.add(rec.optString("path", ""));
                                }
                                for (String raw : rawPaths) {
                                    if (raw == null || raw.trim().isEmpty()) {
                                        // Placeholder keeps part index:
                                        // missing parts are incomplete,
                                        // never renumbered.
                                        files.add(null);
                                        continue;
                                    }
                                    // Only EchoApp-managed clone APKs may
                                    // leave via a bundle; anything else
                                    // (signing key, records, arbitrary
                                    // readable files) is rejected, while
                                    // a managed-but-deleted APK counts
                                    // as missing as before.
                                    File managed = canonicalUnderManaged(
                                            new File(raw));
                                    if (!managed.getName().toLowerCase(Locale.US)
                                            .endsWith(".apk")) {
                                        throw new Exception("bundle export refused: "
                                                + "not a clone APK file: "
                                                + managed.getName());
                                    }
                                    if (managed.isFile()) files.add(managed);
                                    else files.add(null); // incomplete gap
                                }
                                apkFiles.put(pkg, files);
                                String recordFp = rec.optString(
                                        "signerFingerprint", "");
                                for (int j = 0; j < files.size(); j++) {
                                    File f = files.get(j);
                                    if (f == null) continue;
                                    String actual = signerFingerprint(f);
                                    if (!actual.isEmpty()) {
                                        partFingerprints.put(
                                                pkg + "#" + j, actual);
                                        String recordFpNorm =
                                                CloneBundle.normalizeFingerprint(recordFp);
                                        if (recordFpNorm != null
                                                && !recordFpNorm.equals(
                                                        CloneBundle.normalizeFingerprint(actual))) {
                                            exportWarnings.add("Clone "
                                                    + pkg + " part " + j
                                                    + " signer differs "
                                                    + "from its record; "
                                                    + "the actual signer "
                                                    + "was recorded.");
                                        }
                                    } else {
                                        // Never fabricate a per-part
                                        // fingerprint from the record:
                                        // absent means unverified and
                                        // import will refuse the part.
                                        exportWarnings.add("Clone " + pkg
                                                + " part " + j
                                                + " signer could not be "
                                                + "read; no fingerprint was "
                                                + "recorded for it, so a "
                                                + "bundle import will refuse "
                                                + "that part until it is "
                                                + "rebuilt.");
                                    }
                                }
                                rec.remove("path");
                                rec.remove("paths");
                            }
                        }
                        // Free-space cap for the temp bundle: it must
                        // hold every APK plus the records before the
                        // SAF target is opened.
                        // Full backup extras (rules / encrypted key /
                        // manifest) ride in the same one file.
                        Map<String, byte[]> extras = new LinkedHashMap<>();
                        JSONObject backupManifest = new JSONObject();
                        backupManifest.put("format", 1);
                        backupManifest.put("createdAt",
                                System.currentTimeMillis());
                        String fingerprint = "";
                        try {
                            fingerprint = signingKeyInfoJson()
                                    .optString("fingerprint", "");
                        } catch (Throwable ignored) {}
                        backupManifest.put("signerFingerprint", fingerprint);
                        backupManifest.put("keyMode", keyMode());
                        if (payload.has("rules")) {
                            extras.put("echoapp-rules.json",
                                    payload.optString("rules", "{}")
                                            .getBytes("UTF-8"));
                            payload.remove("rules");
                            backupManifest.put("includesRules", true);
                        }
                        String backupPassword =
                                payload.optString("backupKeyPassword", "");
                        payload.remove("backupKeyPassword");
                        if (payload.optBoolean("includeSigningKey", false)) {
                            payload.remove("includeSigningKey");
                            if (backupPassword.length() < MIN_EXPORT_PASSWORD) {
                                throw new Exception("Choose a backup key "
                                        + "password of at least "
                                        + MIN_EXPORT_PASSWORD + " characters.");
                            }
                            SigningKeyFile.Holder holder;
                            synchronized (keyLock) {
                                holder = loadSoftwareHolder();
                            }
                            if (holder == null) {
                                // Shared key needs no backup: it is
                                // embedded in every EchoApp install.
                                backupManifest.put("includesSigningKey",
                                        false);
                                holder = null;
                            }
                            if (holder != null) {
                                validateHolder(holder);
                                fingerprint = SigningKeyFile.fingerprint(
                                        holder.cert);
                                backupManifest.put("signerFingerprint",
                                        fingerprint);
                                backupManifest.put("keyMode", "software");
                                char[] pw = backupPassword.toCharArray();
                                try {
                                    extras.put("echoapp-signing-key.p12",
                                            SigningKeyFile.toPkcs12(holder, pw));
                                } finally {
                                    Arrays.fill(pw, '\0');
                                }
                                backupManifest.put("includesSigningKey", true);
                            }
                        } else {
                            payload.remove("includeSigningKey");
                        }
                        extras.put("echoapp-backup-manifest.json",
                                backupManifest.toString().getBytes("UTF-8"));
                        long bundleEstimate = payload.toString().length()
                                + 64L * 1024 * 1024;
                        for (List<File> files : apkFiles.values()) {
                            for (File f : files) {
                                if (f != null) bundleEstimate += f.length();
                            }
                        }
                        for (byte[] extra : extras.values()) {
                            bundleEstimate += extra.length;
                        }
                        long cacheUsable = activity.getCacheDir() == null
                                ? 0 : activity.getCacheDir().getUsableSpace();
                        if (cacheUsable > 0 && cacheUsable < bundleEstimate) {
                            throw new Exception("not enough free storage "
                                    + "to build the clone bundle (need about "
                                    + (bundleEstimate / (1024 * 1024))
                                    + " MB free in cache)");
                        }
                        tmp = uniqueCacheFile("echoapp-bundle-", ".zip");
                        missing += CloneBundle.write(tmp, payload.toString(),
                                apkFiles, fingerprint, splitNameMap,
                                extras, partFingerprints);
                        // Bundle is fully built and validated before
                        // the SAF target is opened/truncated.
                        String overwriteNote = copyFileToUri(tmp, uri);
                        JSONObject o = new JSONObject();
                        o.put("ok", true);
                        boolean includedKey = extras.containsKey(
                                "echoapp-signing-key.p12");
                        o.put("message", "Clone bundle exported (records + clone APK files"
                                + (missing > 0 ? "; " + missing + " APK file(s) were missing" : "")
                                + "). Private clone data is not included. "
                                + (includedKey
                                        ? "The password-encrypted exportable signing key IS included."
                                        : "No signing key is included.")
                                + overwriteNote);
                        if (!exportWarnings.isEmpty()) {
                            o.put("warnings",
                                    new JSONArray(exportWarnings));
                        }
                        callback(cb, o);
                    } else {
                        tmp = uniqueCacheFile("echoapp-bundle-in-", ".zip");
                        copyUri(uri, tmp, apkCopyCap(activity.getCacheDir()));
                        // Expanded-size free-space check before any
                        // extraction (zip entries can expand far
                        // beyond the copied bundle size).
                        long expanded = bundleExpandedBytes(tmp);
                        long clonesUsable = clonesDir().getUsableSpace();
                        if (clonesUsable > 0 && expanded > 0
                                && clonesUsable < expanded + 64L * 1024 * 1024) {
                            throw new Exception("not enough free storage "
                                    + "to import this bundle (need about "
                                    + ((expanded / (1024 * 1024)) + 64)
                                    + " MB free)");
                        }
                        // Extract into a unique staging directory, NOT
                        // clones/imported: the UI validates records
                        // first and then calls finalizeBundleImport
                        // for kept packages only, so invalid/skipped
                        // records leave no orphan APKs and a re-import
                        // is never blocked by a previous attempt.
                        File stagingDir = new File(clonesDir(),
                                "imported-staging-" + UUID.randomUUID());
                        stagingDir.mkdirs();
                        CloneBundle.Imported imported;
                        try {
                            imported = CloneBundle.read(tmp, stagingDir);
                        } catch (Throwable e) {
                            deleteRecursively(stagingDir);
                            throw e;
                        }
                        // Apply check: EVERY present part must
                        // carry a manifest fingerprint matching its
                        // actual signer (normalized), and its
                        // manifest package/split name must match
                        // the APK manifest. A global fingerprint is
                        // never a substitute for a missing per-part
                        // fingerprint.
                        for (Map.Entry<String, List<String>> e
                                : imported.apkPaths.entrySet()) {
                            String pkg = e.getKey();
                            List<String> partPaths = e.getValue();
                            for (int idx = 0; idx < partPaths.size(); idx++) {
                                String path = partPaths.get(idx);
                                if (path == null || path.isEmpty()) continue;
                                String key = pkg + "#" + idx;
                                String expected = imported.partFingerprints
                                        .get(key);
                                String actual = signerFingerprint(
                                        new File(path));
                                if (expected == null
                                        || CloneBundle.normalizeFingerprint(actual) == null
                                        || !CloneBundle.normalizeFingerprint(expected)
                                                .equals(CloneBundle
                                                        .normalizeFingerprint(actual))) {
                                    deleteRecursively(stagingDir);
                                    throw new Exception("Bundle part "
                                            + key + " signer does not "
                                            + "match its manifest (or has "
                                            + "no recorded fingerprint); "
                                            + "the bundle is corrupt or "
                                            + "was modified. Import refused.");
                                }
                                CloneEngine.Metadata meta =
                                        CloneEngine.readMetadata(new File(path));
                                String manifestSplit =
                                        imported.partSplitNames.get(key);
                                boolean splitOk = manifestSplit == null
                                        ? !CloneLogic.isSplit(meta.splitName)
                                        : manifestSplit.equals(meta.splitName);
                                if (!pkg.equals(meta.packageName) || !splitOk) {
                                    deleteRecursively(stagingDir);
                                    throw new Exception("Bundle part "
                                            + key + " package/split name "
                                            + "does not match its APK "
                                            + "manifest; import refused.");
                                }
                            }
                        }
                        JSONObject o = new JSONObject();
                        o.put("ok", true);
                        o.put("stagingDir", stagingDir.getAbsolutePath());
                        o.put("content", imported.recordsJson);
                        JSONObject paths = new JSONObject();
                        for (Map.Entry<String, List<String>> e
                                : imported.apkPaths.entrySet()) {
                            JSONArray arr = new JSONArray();
                            for (String path : e.getValue()) arr.put(path);
                            paths.put(e.getKey(), arr);
                        }
                        o.put("apkPaths", paths);
                        byte[] rulesBytes = imported.extraEntries
                                .get("echoapp-rules.json");
                        if (rulesBytes != null) {
                            o.put("rules", new String(rulesBytes, "UTF-8"));
                        }
                        byte[] manifestBytes = imported.extraEntries
                                .get("echoapp-backup-manifest.json");
                        if (manifestBytes != null) {
                            o.put("backupManifest",
                                    new String(manifestBytes, "UTF-8"));
                        }
                        byte[] keyBytes = imported.extraEntries
                                .get("echoapp-signing-key.p12");
                        if (keyBytes != null) {
                            // Stays INSIDE staging until records are
                            // accepted (finalize moves it to state).
                            // Discard/cancel/restart deletes it with
                            // staging; it can never be applied from
                            // an unaccepted import.
                            atomicWrite(new File(stagingDir,
                                    "pending-backup-key.p12"), keyBytes);
                            o.put("hasEncryptedKey", false);
                            o.put("stagedEncryptedKey", true);
                        }
                        if (imported.warnings != null
                                && !imported.warnings.isEmpty()) {
                            o.put("warnings",
                                    new JSONArray(imported.warnings));
                        }
                        callback(cb, o);
                    }
                } catch (Throwable e) {
                    callback(cb, error("Clone bundle operation failed: " + errMsg(e)));
                } finally {
                    deleteQuietly(tmp);
                    releaseBusy("bundle", cb);
                }
            });
            return true;
        }
        if (requestCode == REQ_EXPORT_DATA || requestCode == REQ_IMPORT_DATA) {
            final String cb;
            final String pkg;
            synchronized (pendingLock) {
                cb = pendingDataCallback;
                pkg = pendingDataPackage;
                pendingDataCallback = null;
                pendingDataPackage = null;
                pendingSince.remove("data");
            }
            if (cb == null) return true;
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                callback(cb, error("Clone data file selection cancelled."));
                return true;
            }
            Uri uri = data.getData();
            boolean export = requestCode == REQ_EXPORT_DATA;
            if (!(export ? "export-data" : "import-data").equals(consumePendingOpType("data"))) {
                callback(cb, error("Clone data result did not match the pending operation; it was ignored."));
                return true;
            }
            startBridgeThread("echo-data", () -> {
                if (!claimBusy("data", cb)) return;
                try {
                    String suffix = export
                            ? exportCloneData(pkg, uri)
                            : importCloneData(pkg, uri);
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    o.put("message", (export
                            ? "Clone data exported via run-as (debuggable clone)."
                            : "Clone data imported via run-as (debuggable clone). "
                                    + "Force-stop the clone before opening it.")
                            + (suffix == null ? "" : suffix));
                    callback(cb, o);
                } catch (Throwable e) {
                    callback(cb, error(errMsg(e)));
                } finally {
                    releaseBusy("data", cb);
                }
            });
            return true;
        }
        if (requestCode == REQ_EXPORT_TEXT || requestCode == REQ_IMPORT_TEXT) {
            final String cb;
            final String content;
            final String name;
            synchronized (pendingLock) {
                cb = pendingTextCallback;
                content = pendingTextContent;
                name = pendingTextName;
                pendingTextCallback = null;
                pendingTextContent = null;
                pendingTextName = null;
                pendingSince.remove("text");
            }
            if (cb == null) return true;
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                callback(cb, error("File selection cancelled."));
                return true;
            }
            Uri uri = data.getData();
            boolean export = requestCode == REQ_EXPORT_TEXT;
            if (!(export ? "export-text" : "import-text").equals(consumePendingOpType("text"))) {
                callback(cb, error("Text file result did not match the pending operation; it was ignored."));
                return true;
            }
            startBridgeThread("echo-text", () -> {
                if (!claimBusy("text", cb)) return;
                try {
                    if (export) {
                        if (content == null || content.isEmpty()
                                || content.length() > MAX_JSON_CHARS) {
                            throw new Exception("text payload is missing or too large");
                        }
                        byte[] bytes = content.getBytes("UTF-8");
                        if (bytes.length > MAX_RECORDS_BYTES) {
                            throw new Exception("text file is too large to export");
                        }
                        String note = writeBytesToUri(uri, bytes);
                        JSONObject o = new JSONObject();
                        o.put("ok", true);
                        o.put("message", "Exported "
                                + (name == null ? "text file" : name) + "." + note);
                        callback(cb, o);
                    } else {
                        byte[] bytes;
                        try (InputStream in = activity.getContentResolver()
                                .openInputStream(uri)) {
                            if (in == null) throw new Exception("file could not be opened");
                            bytes = readCapped(in, MAX_RECORDS_BYTES, "text file");
                        }
                        JSONObject o = new JSONObject();
                        o.put("ok", true);
                        o.put("content", new String(bytes, "UTF-8"));
                        callback(cb, o);
                    }
                } catch (Throwable e) {
                    callback(cb, error("Text file operation failed: " + errMsg(e)));
                } finally {
                    releaseBusy("text", cb);
                }
            });
            return true;
        }
        if (requestCode == REQ_EXPORT_RECORDS || requestCode == REQ_IMPORT_RECORDS) {
            final String cb;
            final String json;
            synchronized (pendingLock) {
                cb = pendingRecordsCallback;
                json = pendingRecordsJson;
                pendingRecordsCallback = null;
                pendingRecordsJson = null;
                pendingSince.remove("records");
            }
            if (cb == null) return true;
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                callback(cb, error("Clone records file selection cancelled."));
                return true;
            }
            Uri uri = data.getData();
            boolean export = requestCode == REQ_EXPORT_RECORDS;
            if (!(export ? "export-records" : "import-records").equals(consumePendingOpType("records"))) {
                callback(cb, error("Clone records result did not match the pending operation; it was ignored."));
                return true;
            }
            startBridgeThread("echo-records", () -> {
                if (!claimBusy("records", cb)) return;
                try {
                    if (export) {
                        if (json == null || json.isEmpty()
                                || json.length() > MAX_JSON_CHARS) {
                            throw new Exception("clone records payload is missing or too large");
                        }
                        byte[] bytes = json.getBytes("UTF-8");
                        if (bytes.length > MAX_RECORDS_BYTES) {
                            throw new Exception("clone records are too large to export");
                        }
                        // Bytes are ready before the SAF target opens.
                        String note = writeBytesToUri(uri, bytes);
                        JSONObject o = new JSONObject();
                        o.put("ok", true);
                        o.put("message", "Clone records exported. The file holds clone "
                                + "names, options and logs - no signing key material." + note);
                        callback(cb, o);
                    } else {
                        byte[] bytes;
                        try (InputStream in = activity.getContentResolver()
                                .openInputStream(uri)) {
                            if (in == null) throw new Exception("file could not be opened");
                            bytes = readCapped(in, MAX_RECORDS_BYTES, "records file");
                        }
                        JSONObject o = new JSONObject();
                        o.put("ok", true);
                        o.put("content", new String(bytes, "UTF-8"));
                        callback(cb, o);
                    }
                } catch (Throwable e) {
                    callback(cb, error("Clone records operation failed: " + errMsg(e)));
                } finally {
                    releaseBusy("records", cb);
                }
            });
            return true;
        }
        if (requestCode == REQ_EXPORT_KEY || requestCode == REQ_IMPORT_KEY) {
            final String cb;
            final char[] password;
            synchronized (pendingLock) {
                cb = pendingKeyCallback;
                password = pendingKeyPassword;
                pendingKeyCallback = null;
                pendingKeyPassword = null;
                pendingSince.remove("key");
            }
            if (cb == null) {
                if (password != null) Arrays.fill(password, '\0');
                return true;
            }
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                if (password != null) Arrays.fill(password, '\0');
                callback(cb, error("Signing key file selection cancelled."));
                return true;
            }
            Uri uri = data.getData();
            boolean export = requestCode == REQ_EXPORT_KEY;
            if (!(export ? "export-key" : "import-key")
                    .equals(consumePendingOpType("key"))) {
                if (password != null) Arrays.fill(password, '\0');
                callback(cb, error("Signing key result did not match the pending operation; it was ignored."));
                return true;
            }
            startBridgeThread("echo-key", () -> {
                if (!claimBusy("key", cb)) {
                    if (password != null) Arrays.fill(password, '\0');
                    return;
                }
                try {
                    if (export) {
                        SigningKeyFile.Holder holder;
                        synchronized (keyLock) {
                            holder = loadSoftwareHolder();
                        }
                        if (holder == null) {
                            callback(cb, error("No exportable key yet. Tap \"Use exportable key\" first."));
                            return;
                        }
                        validateHolder(holder);
                        char[] pwCopy = password == null ? null : password.clone();
                        byte[] p12;
                        try {
                            p12 = SigningKeyFile.toPkcs12(holder, pwCopy);
                        } finally {
                            if (pwCopy != null) Arrays.fill(pwCopy, '\0');
                        }
                        String overwriteNote = "";
                        try {
                            // Encrypted bytes ready before SAF opens.
                            overwriteNote = writeBytesToUri(uri, p12);
                        } finally {
                            Arrays.fill(p12, (byte) 0);
                        }
                        JSONObject o = signingKeyInfoJson();
                        o.put("ok", true);
                        o.put("message", "Signing key exported. Keep the file and password safe - "
                                + "anyone with both can sign clones as you." + overwriteNote);
                        callback(cb, o);
                    } else {
                        byte[] bytes;
                        try (InputStream in = activity.getContentResolver()
                                .openInputStream(uri)) {
                            if (in == null) throw new Exception("file could not be opened");
                            bytes = readCapped(in, MAX_KEY_BYTES, "key file");
                        }
                        SigningKeyFile.Holder holder;
                        char[] pwCopy = password == null ? null : password.clone();
                        try {
                            holder = SigningKeyFile.fromPkcs12(bytes, pwCopy);
                        } catch (Throwable e) {
                            callback(cb, error("Could not import key: wrong password or "
                                    + "not an EchoApp PKCS12 key file."));
                            return;
                        } finally {
                            if (pwCopy != null) Arrays.fill(pwCopy, '\0');
                            Arrays.fill(bytes, (byte) 0);
                        }
                        String backupName =
                                installSoftwareHolder(holder);
                        JSONObject o = signingKeyInfoJson();
                        o.put("ok", true);
                        o.put("message", "Signing key imported and now used for new clones. "
                                + "Clones made with a different key cannot be updated by it."
                                + (backupName == null ? ""
                                        : " The previous key file was backed up as "
                                                + backupName + "."));
                        callback(cb, o);
                    }
                } catch (Throwable e) {
                    callback(cb, error("Signing key operation failed: " + errMsg(e)));
                } finally {
                    if (password != null) Arrays.fill(password, '\0');
                    releaseBusy("key", cb);
                }
            });
            return true;
        }
        if (requestCode == REQ_PICK_ICON) {
            final String cb;
            synchronized (pendingLock) {
                cb = pendingIconCallback;
                pendingIconCallback = null;
                pendingSince.remove("icon");
                consumePendingOpType("icon");
            }
            if (cb == null) return true;
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                callback(cb, error("Icon selection cancelled."));
                return true;
            }
            Uri uri = data.getData();
            startBridgeThread("echo-icon-pick", () -> {
                if (!claimBusy("icon", cb)) return;
                try {
                    byte[] bytes;
                    try (InputStream in = activity.getContentResolver()
                            .openInputStream(uri)) {
                        if (in == null) throw new Exception("image could not be opened");
                        bytes = readCapped(in, MAX_ICON_BYTES, "icon image");
                    }
                    Bitmap bmp = decodeIconBitmap(bytes);
                    File dir = new File(activity.getFilesDir(), "input");
                    dir.mkdirs();
                    File dest = new File(dir, "icon-" + UUID.randomUUID() + ".png");
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, baos);
                    bmp.recycle();
                    File tmp = new File(dir, dest.getName() + ".tmp-" + UUID.randomUUID());
                    try (FileOutputStream out = new FileOutputStream(tmp)) {
                        out.write(baos.toByteArray());
                        out.flush();
                        out.getFD().sync();
                    }
                    if (!tmp.renameTo(dest)) {
                        deleteQuietly(tmp);
                        throw new Exception("icon image could not be saved");
                    }
                    File oldIcon = pickedIconPng;
                    pickedIconPng = dest;
                    if (oldIcon != null && !oldIcon.equals(dest)) {
                        deleteQuietly(oldIcon);
                    }
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    o.put("icon", "data:image/png;base64,"
                            + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP));
                    callback(cb, o);
                } catch (Throwable e) {
                    callback(cb, error("Failed to read icon image: " + errMsg(e)));
                } finally {
                    releaseBusy("icon", cb);
                }
            });
            return true;
        }
        if (requestCode != REQ_PICK_APK) return false;
        final String cb;
        synchronized (pendingLock) {
            cb = pendingPickCallback;
            pendingPickCallback = null;
            pendingSince.remove("pick");
            consumePendingOpType("pick");
        }
        if (cb == null) return true;
        List<Uri> uris = new ArrayList<>();
        if (resultCode == Activity.RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    Uri u = data.getClipData().getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            }
            if (uris.isEmpty() && data.getData() != null) uris.add(data.getData());
        }
        if (uris.isEmpty()) {
            callback(cb, error("APK selection cancelled."));
            return true;
        }
        if (uris.size() > 64) {
            callback(cb, error("Too many APK files selected (max 64 parts)."));
            return true;
        }
        startBridgeThread("echo-pick", () -> {
            if (!claimBusy("pick", cb)) return;
            File sessionDir = null;
            try {
                File inputDir = new File(activity.getFilesDir(), "input");
                inputDir.mkdirs();
                sessionDir = new File(inputDir, "session-" + UUID.randomUUID());
                sessionDir.mkdirs();
                File base = null;
                CloneEngine.Metadata baseMeta = null;
                List<File> splits = new ArrayList<>();
                List<String> splitNames = new ArrayList<>();
                List<String> pickWarnings = new ArrayList<>();
                long totalSize = 0;
                long cap = apkCopyCap(inputDir);
                for (int i = 0; i < uris.size(); i++) {
                    File dest = new File(sessionDir, "part" + i + ".apk");
                    long copied = copyUri(uris.get(i), dest, cap);
                    cap -= copied;
                    // .apks/.xapk/.apkm container: expand to its APKs.
                    ContainerResult container = extractContainerApks(
                            dest, sessionDir, cap);
                    List<File> partFiles;
                    if (container == null) {
                        partFiles = new ArrayList<>();
                        partFiles.add(dest);
                    } else {
                        partFiles = container.files;
                        cap -= container.extractedBytes;
                        pickWarnings.addAll(container.warnings);
                        deleteQuietly(dest);
                    }
                    for (File partFile : partFiles) {
                        CloneEngine.Metadata m =
                                CloneEngine.readMetadata(partFile);
                        totalSize += partFile.length();
                        if (CloneLogic.isSplit(m.splitName)) {
                            splits.add(partFile);
                            splitNames.add(m.splitName);
                        } else if (base == null) {
                            base = partFile;
                            baseMeta = m;
                        } else {
                            throw new Exception("more than one base APK was picked");
                        }
                    }
                }
                if (base == null) {
                    throw new Exception("no base APK in the selection; pick the base APK together with its splits");
                }
                List<File> pickedSet = new ArrayList<>();
                pickedSet.add(base);
                pickedSet.addAll(splits);
                validateSplitSet(pickedSet);
                // Only swap the picked source after the whole new
                // selection validated; a failed pick keeps the old
                // source usable and its files are cleaned up here.
                if (!isBusyCurrent("pick", cb)) {
                    throw new Exception("APK pick was superseded");
                }
                swapPicked(base, splits, splitNames);
                sessionDir = null; // now owned by picked state
                String label = baseMeta.label;
                PackageManager pm = activity.getPackageManager();
                PackageInfo info = pm.getPackageArchiveInfo(base.getAbsolutePath(), 0);
                long longVersion = metadataLongVersion(baseMeta, info);
                if (info != null && info.applicationInfo != null) {
                    info.applicationInfo.sourceDir = base.getAbsolutePath();
                    info.applicationInfo.publicSourceDir = base.getAbsolutePath();
                    CharSequence pmLabel = pm.getApplicationLabel(info.applicationInfo);
                    if (pmLabel != null && pmLabel.length() > 0) label = pmLabel.toString();
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("packageName", baseMeta.packageName);
                // Long version (versionCodeMajor << 32 | versionCode),
                // consistent with installedVersions/listInstalledApps.
                o.put("versionCode", longVersion);
                o.put("sourceVersionCode", longVersion);
                o.put("versionName", baseMeta.versionName == null ? "" : baseMeta.versionName);
                o.put("label", label == null ? "" : label);
                o.put("sizeBytes", totalSize);
                o.put("splitCount", splits.size());
                JSONArray names = new JSONArray();
                for (String n : splitNames) names.put(n);
                o.put("splitNames", names);
                List<String> dupes = duplicateSplitNames(splitNames);
                o.put("duplicateSplitNames", new JSONArray(dupes));
                if (!dupes.isEmpty()) {
                    pickWarnings.add("Duplicate split name(s) picked: "
                            + dupes + ". Output files will be kept "
                            + "separate, but Android may reject "
                            + "installing duplicate splits.");
                }
                if (!pickWarnings.isEmpty()) {
                    o.put("warnings", new JSONArray(pickWarnings));
                }
                enrichMetadata(o, base, baseMeta);
                addRenderedSourceIcon(o, info);
                callback(cb, o);
            } catch (Throwable e) {
                deleteRecursively(sessionDir);
                callback(cb, error("Failed to read APK: " + errMsg(e)));
            } finally {
                releaseBusy("pick", cb);
            }
        });
        return true;
    }

    /**
     * Validate a base+split set: same package, same versionCode,
     * unique split names, exactly the base has no split name, and
     * (when readable) the same signer fingerprint on every part.
     * Used at pick, select, create and pre-install; a bad set fails
     * cleanly instead of silently deduping to a single APK.
     */
    private static final class SplitSet {
        List<File> parts;
        List<String> splitNames;
        CloneEngine.Metadata baseMeta;
        String signer = "";
    }

    /** Validate + order a split set: exactly one base (identified
     *  by manifest splitName, reordered first), same package and
     *  version, unique manifest split names, and for multi-part
     *  sets a readable identical signer on every part. */
    private SplitSet validateSplitSet(List<File> parts) throws Exception {
        if (parts == null || parts.isEmpty()) {
            throw new Exception("No APK parts to validate.");
        }
        if (parts.size() > 64) {
            throw new Exception("Too many APK parts (max 64).");
        }
        List<CloneEngine.Metadata> metas = new ArrayList<>();
        int baseIndex = -1;
        for (int i = 0; i < parts.size(); i++) {
            CloneEngine.Metadata m = CloneEngine.readMetadata(parts.get(i));
            if (m.packageName == null) {
                throw new Exception("APK part " + (i + 1)
                        + " has no readable package name.");
            }
            metas.add(m);
            if (!CloneLogic.isSplit(m.splitName)) {
                if (baseIndex >= 0) {
                    throw new Exception("More than one base APK in "
                            + "the set; pick one base plus its splits.");
                }
                baseIndex = i;
            }
        }
        if (baseIndex < 0) {
            throw new Exception("No base APK in the set; pick the "
                    + "base APK together with its splits.");
        }
        SplitSet set = new SplitSet();
        set.parts = new ArrayList<>();
        set.splitNames = new ArrayList<>();
        set.baseMeta = metas.get(baseIndex);
        List<Integer> order = new ArrayList<>();
        order.add(baseIndex);
        for (int i = 0; i < parts.size(); i++) {
            if (i != baseIndex) order.add(i);
        }
        Set<String> seenNames = new HashSet<>();
        for (int idx : order) {
            CloneEngine.Metadata m = metas.get(idx);
            if (idx != baseIndex) {
                if (!set.baseMeta.packageName.equals(m.packageName)) {
                    throw new Exception("Split " + m.splitName
                            + " belongs to a different package ("
                            + m.packageName + ").");
                }
                if (m.versionCodeLong != set.baseMeta.versionCodeLong) {
                    throw new Exception("Split " + m.splitName
                            + " versionCode " + m.versionCodeLong
                            + " does not match the base ("
                            + set.baseMeta.versionCodeLong + "). Pick "
                            + "parts from the same app version.");
                }
                if (!seenNames.add(m.splitName)) {
                    throw new Exception("Duplicate split name: "
                            + m.splitName + ". Each split may be "
                            + "included only once.");
                }
            }
            String fp = signerFingerprintSet(parts.get(idx));
            if (parts.size() > 1 && fp.isEmpty()) {
                throw new Exception("Signer of APK part "
                        + (idx == baseIndex ? "(base)" : m.splitName)
                        + " could not be read; split sets require a "
                        + "verifiable identical signer on every part.");
            }
            if (!fp.isEmpty()) {
                if (set.signer.isEmpty()) set.signer = fp;
                else if (!set.signer.equals(fp)) {
                    throw new Exception("APK parts are signed with "
                            + "different certificates; they do not "
                            + "belong to the same app install.");
                }
            }
            set.parts.add(parts.get(idx));
            set.splitNames.add(idx == baseIndex ? null : m.splitName);
        }
        return set;
    }

    /**
     * If picked file is a split container (.apks/.xapk/.apkm: a ZIP
     * of APKs with no root AndroidManifest.xml), extract its APK
     * entries into dir and return them; otherwise return null.
     * Entry names are never used as paths (partN.apk), sizes capped.
     */
    private static final class ContainerResult {
        List<File> files;
        List<String> warnings = new ArrayList<>();
        long extractedBytes;
    }

    /** Expand a split container into a UNIQUE subdirectory.
     *  Duplicate/case-duplicate entries are rejected; OBB and
     *  metadata entries produce warnings; nested APKs warn. */
    private ContainerResult extractContainerApks(File picked, File dir,
                                                 long cap) throws Exception {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(picked)) {
            if (zip.getEntry("AndroidManifest.xml") != null) return null;
            List<java.util.zip.ZipEntry> apkEntries = new ArrayList<>();
            ContainerResult result = new ContainerResult();
            Set<String> seenNames = new HashSet<>();
            java.util.Enumeration<? extends java.util.zip.ZipEntry> entries =
                    zip.entries();
            int count = 0;
            boolean hasObb = false;
            boolean hasMetadata = false;
            while (entries.hasMoreElements()) {
                java.util.zip.ZipEntry e = entries.nextElement();
                if (++count > 10000) {
                    throw new Exception("container has too many entries");
                }
                String name = e.getName();
                String key = java.text.Normalizer.normalize(name,
                        java.text.Normalizer.Form.NFC)
                        .toLowerCase(Locale.US);
                if (!seenNames.add(key)) {
                    throw new Exception("container contains a duplicate "
                            + "or case-duplicate entry: " + name);
                }
                String lower = name.toLowerCase(Locale.US);
                if (e.isDirectory()) continue;
                if (lower.endsWith(".obb")) { hasObb = true; continue; }
                if (lower.endsWith(".json") || lower.endsWith(".txt")
                        || lower.endsWith(".png") || lower.endsWith(".jpg")) {
                    hasMetadata = true;
                    continue;
                }
                if (lower.endsWith(".apk") && !name.contains("..")) {
                    apkEntries.add(e);
                    if (name.contains("/")) {
                        result.warnings.add("Nested APK entry " + name
                                + " was treated as a split part.");
                    }
                }
            }
            if (apkEntries.isEmpty()) return null;
            if (apkEntries.size() > 64) {
                throw new Exception("container has too many APK parts (max 64)");
            }
            if (hasObb) {
                result.warnings.add("Container contains OBB expansion "
                        + "file(s); EchoApp clones APK parts only, so "
                        + "OBB data will not be installed with the clone.");
            }
            if (hasMetadata) {
                result.warnings.add("Container metadata/icon files "
                        + "were ignored; clone identity comes from "
                        + "the APK manifests.");
            }
            File subDir = new File(dir, "container-" + UUID.randomUUID());
            subDir.mkdirs();
            result.files = new ArrayList<>();
            long remaining = cap;
            for (int i = 0; i < apkEntries.size(); i++) {
                File dest = new File(subDir, "part" + i + ".apk");
                long copied;
                try (InputStream in = zip.getInputStream(apkEntries.get(i));
                     FileOutputStream out = new FileOutputStream(dest)) {
                    copied = copyStream(in, out, remaining,
                            "container APK part");
                }
                remaining -= copied;
                result.extractedBytes += copied;
                result.files.add(dest);
            }
            return result;
        } catch (java.util.zip.ZipException notZip) {
            return null;
        }
    }

    /** Swap picked source atomically; delete the previous input dir. */
    private void swapPicked(File base, List<File> splits, List<String> splitNames) {
        File oldBase;
        synchronized (pickedLock) {
            oldBase = pickedApk;
            pickedApk = base;
            pickedSplits.clear();
            pickedSplits.addAll(splits);
            pickedSplitNames.clear();
            pickedSplitNames.addAll(splitNames);
        }
        if (oldBase != null && base != null) {
            try {
                File oldRoot = sessionRootOf(oldBase);
                File newRoot = sessionRootOf(base);
                if (oldRoot != null && (newRoot == null
                        || !oldRoot.getCanonicalPath().equals(
                                newRoot.getCanonicalPath()))) {
                    // Whole old session (incl. container-uuid
                    // subdir and splits), not just the base file.
                    deleteRecursively(oldRoot);
                } else if (oldRoot == null
                        && !oldBase.getCanonicalPath().equals(
                                base.getCanonicalPath())) {
                    // Legacy flat input files (source.apk/partN.apk).
                    deleteQuietly(oldBase);
                }
            } catch (Throwable ignored) {}
        }
    }

    static List<String> duplicateSplitNames(List<String> splitNames) {
        List<String> dupes = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String name : splitNames) {
            if (name != null && !seen.add(name) && !dupes.contains(name)) {
                dupes.add(name);
            }
        }
        return dupes;
    }

    /**
     * Long source version for frontend comparison: PackageManager's
     * getLongVersionCode() (includes versionCodeMajor) when
     * available, else the engine metadata version. The metadata
     * field is read into a long so this compiles whether the engine
     * exposes it as int (today) or long.
     */
    private long metadataLongVersion(CloneEngine.Metadata meta, PackageInfo info) {
        if (meta != null && meta.versionCodeLong > 0) {
            return meta.versionCodeLong;
        }
        if (info != null) {
            long v = versionCodeOf(info);
            if (v > 0) return v;
        }
        return meta == null ? -1 : (long) meta.versionCode;
    }

    private File uniqueCacheFile(String prefix, String suffix) {
        // Large temps live in filesDir/temp, not cacheDir: cache can
        // be purged by the system mid-operation and is often smaller.
        return new File(tempDir(), prefix + UUID.randomUUID() + suffix);
    }

    /** Streaming copy with a hard cap; read()==0 never truncates. */
    private static long copyStream(InputStream in, OutputStream out,
                                   long maxBytes, String label) throws Exception {
        return copyStream(in, out, maxBytes, label, null);
    }

    interface CopyProgress { void onBytes(long copied); }

    private static long copyStream(InputStream in, OutputStream out,
                                   long maxBytes, String label,
                                   CopyProgress onProgress) throws Exception {
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        long lastReport = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n == 0) continue;
            total += n;
            if (total > maxBytes) {
                throw new Exception(label + " is too large (limit "
                        + (maxBytes / (1024 * 1024)) + " MB)");
            }
            out.write(buf, 0, n);
            if (onProgress != null && total - lastReport >= 4L * 1024 * 1024) {
                lastReport = total;
                onProgress.onBytes(total);
            }
        }
        out.flush();
        if (onProgress != null) onProgress.onBytes(total);
        return total;
    }

    private static byte[] readCapped(InputStream in, long maxBytes,
                                     String label) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        copyStream(in, baos, maxBytes, label);
        return baos.toByteArray();
    }

    private long copyUri(Uri uri, File dest, long maxBytes) throws Exception {
        try (InputStream in = activity.getContentResolver().openInputStream(uri);
             FileOutputStream out = new FileOutputStream(dest)) {
            if (in == null) throw new Exception("file could not be opened");
            long total = copyStream(in, out, maxBytes, "selected file");
            out.getFD().sync();
            return total;
        } catch (Throwable e) {
            deleteQuietly(dest); // never leave a partial copy behind
            if (e instanceof Exception) throw (Exception) e;
            throw new Exception(errMsg(e));
        }
    }

    private static long copyFile(File src, File dest, long maxBytes)
            throws Exception {
        try (InputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dest)) {
            long total = copyStream(in, out, maxBytes, "source file");
            out.getFD().sync();
            return total;
        } catch (Throwable e) {
            deleteQuietly(dest);
            if (e instanceof Exception) throw (Exception) e;
            throw new Exception(errMsg(e));
        }
    }

    private static long copyFileProgress(File src, File dest,
                                         long maxBytes,
                                         CopyProgress onProgress)
            throws Exception {
        try (InputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dest)) {
            long total = copyStream(in, out, maxBytes, "source file",
                    onProgress);
            out.getFD().sync();
            return total;
        } catch (Throwable e) {
            deleteQuietly(dest);
            if (e instanceof Exception) throw (Exception) e;
            throw new Exception(errMsg(e));
        }
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private String sha256Hex(File file) throws Exception {
        java.security.MessageDigest md =
                java.security.MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > 0) md.update(buf, 0, n);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /** Read back a SAF export and verify size + SHA-256. A provider
     *  that cannot be read back is reported, not silently trusted;
     *  a mismatch is a hard failure. */
    private void verifyUriExport(Uri uri, long expectedSize,
                                 String expectedSha256) throws Exception {
        try (InputStream in = activity.getContentResolver()
                .openInputStream(uri)) {
            if (in == null) {
                throw new Exception("export could not be verified "
                        + "(destination could not be read back)");
            }
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n == 0) continue;
                total += n;
                if (total > expectedSize) {
                    throw new Exception("export verification failed: "
                            + "destination returned more data than "
                            + "was written");
                }
                md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            if (total != expectedSize
                    || !sb.toString().equals(expectedSha256)) {
                throw new Exception("export verification failed: the "
                        + "destination file does not match what was "
                        + "written (size/hash mismatch). The export "
                        + "may be incomplete; try another location.");
            }
        }
    }

    private long safExistingSize(Uri uri) {
        try (android.database.Cursor cursor = activity
                .getContentResolver().query(uri,
                        new String[]{android.provider.OpenableColumns.SIZE},
                        null, null, null)) {
            if (cursor != null && cursor.moveToFirst()
                    && !cursor.isNull(0)) {
                return cursor.getLong(0);
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    /** Note about a pre-existing destination, captured BEFORE the
     *  SAF target is opened/truncated (after writing, the size is
     *  the new file's size and the note would be meaningless). */
    private String overwriteNoteBefore(Uri uri) {
        long existing = safExistingSize(uri);
        return existing > 0
                ? " Note: an existing file (" + existing
                        + " bytes) at the chosen destination was replaced."
                : "";
    }

    private String writeBytesToUri(Uri uri, byte[] bytes) throws Exception {
        String note = overwriteNoteBefore(uri);
        try (OutputStream out = activity.getContentResolver()
                .openOutputStream(uri, "wt")) {
            if (out == null) throw new Exception("file could not be opened");
            out.write(bytes);
            out.flush();
        }
        verifyUriExport(uri, bytes.length, sha256Hex(bytes));
        return note;
    }

    private String copyFileToUri(File src, Uri uri) throws Exception {
        String note = overwriteNoteBefore(uri);
        long size = src.length();
        String sha = sha256Hex(src);
        try (InputStream in = new FileInputStream(src);
             OutputStream out = activity.getContentResolver()
                     .openOutputStream(uri, "wt")) {
            if (out == null) throw new Exception("file could not be opened");
            copyStream(in, out, Long.MAX_VALUE, "export file");
        }
        verifyUriExport(uri, size, sha);
        return note;
    }

    /**
     * Decode a picked icon with bounds/caps and EXIF orientation
     * applied, center-cropped square at up to 768px. Sampling
     * keeps the sampled square at or above the target whenever
     * the source allows, so the final stepwise downscale never
     * starts from a small intermediate that would blur.
     */
    private Bitmap decodeIconBitmap(byte[] bytes) throws Exception {
        return decodeIconSquare(bytes, 768, false);
    }

    private static Bitmap decodeIconSquare(byte[] bytes, int max,
            boolean exact) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new Exception("image format not supported");
        }
        if (bounds.outWidth > 8192 || bounds.outHeight > 8192
                || (long) bounds.outWidth * bounds.outHeight > 32L * 1024 * 1024) {
            throw new Exception("icon image is too large");
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = 1;
        int minDim = Math.min(bounds.outWidth, bounds.outHeight);
        int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
        // Halve while the sampled square stays >= max (detail is
        // preserved for the stepwise scale below), but always
        // halve a very wide/tall source down to a bounded decode.
        while ((minDim / (opts.inSampleSize * 2) >= max
                && maxDim / opts.inSampleSize > max)
                || maxDim / opts.inSampleSize > 4096) {
            opts.inSampleSize *= 2;
        }
        Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (bmp == null) throw new Exception("image format not supported");
        // EXIF orientation (camera photos are often stored rotated).
        try {
            ExifInterface exif = new ExifInterface(new ByteArrayInputStream(bytes));
            int orientation = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            Matrix matrix = new Matrix();
            switch (orientation) {
                case ExifInterface.ORIENTATION_ROTATE_90:
                    matrix.postRotate(90); break;
                case ExifInterface.ORIENTATION_ROTATE_180:
                    matrix.postRotate(180); break;
                case ExifInterface.ORIENTATION_ROTATE_270:
                    matrix.postRotate(270); break;
                case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                    matrix.postScale(-1, 1); break;
                case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                    matrix.postScale(1, -1); break;
                case ExifInterface.ORIENTATION_TRANSPOSE:
                    matrix.postRotate(90); matrix.postScale(-1, 1); break;
                case ExifInterface.ORIENTATION_TRANSVERSE:
                    matrix.postRotate(270); matrix.postScale(-1, 1); break;
                default:
                    break;
            }
            if (!matrix.isIdentity()) {
                Bitmap rotated = Bitmap.createBitmap(
                        bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), matrix, true);
                if (rotated != bmp) {
                    bmp.recycle();
                    bmp = rotated;
                }
            }
        } catch (Throwable ignored) {
            // No/invalid EXIF: use the bitmap as decoded.
        }
        int side = Math.min(bmp.getWidth(), bmp.getHeight());
        int x = (bmp.getWidth() - side) / 2;
        int y = (bmp.getHeight() - side) / 2;
        if (side != bmp.getWidth() || side != bmp.getHeight()) {
            Bitmap cropped = Bitmap.createBitmap(bmp, x, y, side, side);
            if (cropped != bmp) { bmp.recycle(); bmp = cropped; }
        }
        if (bmp.getWidth() > max || (exact && bmp.getWidth() != max)) {
            Bitmap scaled = scaleBitmapStepwise(bmp, max, max);
            if (scaled != bmp) { bmp.recycle(); bmp = scaled; }
        }
        return bmp;
    }

    /**
     * Downscale in halving steps with filtered scaling: a single
     * coarse step (e.g. 4000px to 512px) aliases fine detail,
     * while halving keeps each step's filter footprint honest.
     * Upscaling a smaller source is one filtered step.
     */
    private static Bitmap scaleBitmapStepwise(Bitmap bmp, int w, int h) {
        Bitmap cur = bmp;
        while (cur.getWidth() / 2 >= w && cur.getHeight() / 2 >= h
                && (cur.getWidth() > w || cur.getHeight() > h)) {
            Bitmap half = Bitmap.createScaledBitmap(cur,
                    Math.max(w, cur.getWidth() / 2),
                    Math.max(h, cur.getHeight() / 2), true);
            if (half != cur && cur != bmp) cur.recycle();
            cur = half;
        }
        if (cur.getWidth() != w || cur.getHeight() != h) {
            Bitmap scaled = Bitmap.createScaledBitmap(cur, w, h, true);
            if (scaled != cur && cur != bmp) cur.recycle();
            cur = scaled;
        }
        return cur;
    }

    /**
     * Adaptive-icon preview: when the APK has no PNG launcher icon,
     * render the launcher drawable (adaptive icon included) through
     * PackageManager so the UI preview still shows the real icon.
     */
    private void addRenderedSourceIcon(JSONObject o, PackageInfo info) {
        try {
            if (o.has("sourceIcon") || info == null || info.applicationInfo == null) return;
            o.put("sourceIcon",
                    renderAppIconDataUri(info.packageName, 192));
        } catch (Throwable ignored) {}
    }

    /** Add stage-7 option data: permissions, icon counts, source icon. */
    private void enrichMetadata(JSONObject o, File apk, CloneEngine.Metadata m) {
        try {
            JSONArray perms = new JSONArray();
            for (String perm : m.permissions) perms.put(perm);
            o.put("permissions", perms);
            JSONArray comps = new JSONArray();
            for (String[] c : m.components) {
                JSONObject co = new JSONObject();
                co.put("type", c[0]); co.put("name", c[1]);
                co.put("boot", "1".equals(c[2]));
                co.put("launcher", "1".equals(c[3]));
                comps.put(co);
            }
            o.put("components", comps);
            o.put("iconEntryCount", m.iconEntryCount);
            o.put("unprocessableIconCount", m.unprocessableIconCount);
            o.put("adaptiveIconCount", m.adaptiveIconCount);
            o.put("webpIconCount", m.webpIconCount);
            o.put("vectorIconCount", m.vectorIconCount);
            JSONArray colors = new JSONArray();
            for (int i = 0; i < Math.min(m.colors.size(), 100); i++) {
                JSONObject co = new JSONObject();
                co.put("name", m.colors.get(i)[0]);
                co.put("value", m.colors.get(i)[1]);
                colors.put(co);
            }
            o.put("colors", colors);
            o.put("colorCount", m.colors.size());
            JSONArray strings = new JSONArray();
            for (int i = 0; i < Math.min(m.strings.size(), 300); i++) {
                JSONObject so = new JSONObject();
                so.put("name", m.strings.get(i)[0]);
                String v = m.strings.get(i)[1];
                so.put("value", v.length() > 500 ? v.substring(0, 500) : v);
                strings.put(so);
            }
            o.put("strings", strings);
            o.put("stringCount", m.strings.size());
            JSONArray filters = new JSONArray();
            for (String[] f : m.intentFilters) {
                JSONObject fo = new JSONObject();
                fo.put("key", f[0]); fo.put("type", f[1]); fo.put("component", f[2]);
                fo.put("actions", f[3]); fo.put("categories", f[4]);
                fo.put("data", f[5]);
                fo.put("deepLink", "1".equals(f[6]));
                fo.put("launcher", "1".equals(f[7]));
                filters.put(fo);
            }
            o.put("intentFilters", filters);
            JSONArray drawables = new JSONArray();
            for (int i = 0; i < Math.min(m.drawables.size(), 200); i++) {
                JSONObject dro = new JSONObject();
                dro.put("name", m.drawables.get(i)[0]);
                dro.put("sizeBytes", Long.parseLong(m.drawables.get(i)[1]));
                drawables.put(dro);
            }
            o.put("drawables", drawables);
            o.put("drawableCount", m.drawables.size());
            JSONArray locales = new JSONArray();
            for (String locale : m.locales) locales.put(locale);
            o.put("locales", locales);
            o.put("splashEntryCount", m.splashEntryCount);
            try {
                byte[] icon = CloneEngine.readLargestIconPng(apk);
                if (icon != null) {
                    o.put("sourceIcon", "data:image/png;base64,"
                            + Base64.encodeToString(icon, Base64.NO_WRAP));
                }
            } catch (Throwable iconFailed) {
                o.put("metadataPartial", true);
            }
            o.put("permissionsCount", m.permissions.size());
            o.put("componentsCount", m.components.size());
            o.put("intentFiltersCount", m.intentFilters.size());
        } catch (Throwable e) {
            // Partial metadata is reported, not silently empty:
            // cloning still works, some option lists may be missing.
            try {
                o.put("metadataPartial", true);
                o.put("metadataWarning", "Some app details could not be "
                        + "read (" + errMsg(e) + "); option lists may "
                        + "be incomplete.");
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Installed non-system apps (FLAG_SYSTEM and
     * FLAG_UPDATED_SYSTEM_APP are filtered out; see AppListLogic).
     * Icons are not included here to keep the response light for hundreds
     * of apps; the UI requests icons per visible app (getAppIcon).
     */
    @JavascriptInterface
    public void listInstalledApps(String callbackId) {
        startBridgeThread("echo-bridge", () -> {
            try {
                PackageManager pm = activity.getPackageManager();
                // GET_META_DATA is cheap and lets the Apps list flag
                // Play Integrity / licensing signals (0.27.20
                // clone-risk triangle) without scanning dex.
                List<PackageInfo> packages = pm.getInstalledPackages(
                        PackageManager.GET_META_DATA);
                List<String[]> rows = new ArrayList<>();
                Map<String, JSONObject> byPackage = new HashMap<>();
                for (PackageInfo info : packages) {
                  try {
                    ApplicationInfo ai = info.applicationInfo;
                    if (ai == null || !AppListLogic.isUserApp(ai.flags)) continue;
                    // Stage 29: hide EchoApp itself and its
                    // .echo<N> clones from Installed Apps.
                    if (AppListLogic.isSelfOrEchoClone(info.packageName)) continue;
                    CharSequence labelCs = pm.getApplicationLabel(ai);
                    String label = labelCs == null ? info.packageName : labelCs.toString();
                    JSONObject o = new JSONObject();
                    o.put("packageName", info.packageName);
                    o.put("label", label);
                    o.put("versionName", info.versionName == null ? "" : info.versionName);
                    o.put("versionCode", versionCodeOf(info));
                    o.put("splitCount", ai.splitSourceDirs == null ? 0 : ai.splitSourceDirs.length);
                    // Total size incl. splits (loop iteration 2): the
                    // large-app condition rule matches on this in bulk
                    // cloning, and base-only size undercounted split
                    // apps, so a >200 MB split app missed the rule.
                    long size = 0;
                    if (ai.sourceDir != null) size = new File(ai.sourceDir).length();
                    if (ai.splitSourceDirs != null) {
                        for (String splitDir : ai.splitSourceDirs) {
                            if (splitDir != null) size += new File(splitDir).length();
                        }
                    }
                    o.put("sizeBytes", size);
                    o.put("enabled", ai.enabled);
                    boolean archived = false;
                    try {
                        java.lang.reflect.Field f = ApplicationInfo.class
                                .getField("FLAG_ARCHIVED");
                        archived = (ai.flags & f.getInt(null)) != 0;
                    } catch (Throwable ignored) {}
                    o.put("archived", archived);
                    if (Build.VERSION.SDK_INT >= 26) {
                        o.put("category", ai.category);
                    }
                    JSONArray riskSignals = new JSONArray();
                    if (ai.metaData != null) {
                        for (String key : ai.metaData.keySet()) {
                            String k = key.toLowerCase(Locale.US);
                            if (k.contains("integrity")
                                    || k.contains("safetynet")
                                    || k.contains("licensing")) {
                                riskSignals.put(k.contains("licensing")
                                        ? "licensing" : "integrity");
                                break;
                            }
                        }
                    }
                    if (riskSignals.length() > 0) {
                        o.put("riskSignals", riskSignals);
                    }
                    rows.add(new String[]{label, info.packageName});
                    byPackage.put(info.packageName, o);
                  } catch (Throwable ignored) {
                    // One broken package must not kill the whole list.
                  }
                }
                rows.sort(AppListLogic.byLabelThenPackage());
                JSONArray apps = new JSONArray();
                for (String[] row : rows) apps.put(byPackage.get(row[1]));
                JSONObject result = new JSONObject();
                result.put("ok", true);
                result.put("apps", apps);
                callback(callbackId, result);
            } catch (Throwable e) {
                callback(callbackId, error("Failed to read app list: " + errMsg(e)));
            }
        });
    }

    /** Draw any icon drawable (adaptive/vector/bitmap/layer/inset)
     *  to a square bitmap. Adaptive icons are composed manually
     *  (background full-bleed + foreground in the 72/108 safe zone,
     *  monochrome tinted as fallback) because direct draw() of some
     *  OEM adaptive/vector icons yields a blank/transparent result. */
    private static Bitmap renderIconDrawable(Drawable icon, int size) {
        if (icon == null) return null;
        Bitmap bmp = Bitmap.createBitmap(size, size,
                Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        try {
            Drawable d = icon.mutate();
            d.setAlpha(255);
            d.setVisible(true, true);
            if (Build.VERSION.SDK_INT >= 26
                    && d instanceof AdaptiveIconDrawable) {
                AdaptiveIconDrawable ad = (AdaptiveIconDrawable) d;
                Drawable bg = ad.getBackground();
                Drawable fg = ad.getForeground();
                if (bg != null) {
                    Drawable b = bg.mutate();
                    b.setAlpha(255);
                    b.setBounds(0, 0, size, size);
                    b.draw(canvas);
                }
                if (fg == null && Build.VERSION.SDK_INT >= 33) {
                    try { fg = ad.getMonochrome(); }
                    catch (Throwable ignored) {}
                    if (fg != null) {
                        fg = fg.mutate();
                        fg.setTint(0xFF333333);
                    }
                }
                if (fg != null) {
                    Drawable f = fg.mutate();
                    f.setAlpha(255);
                    int inset = Math.round(size * 18f / 108f);
                    f.setBounds(-inset, -inset,
                            size + inset, size + inset);
                    f.draw(canvas);
                }
            } else if (d instanceof BitmapDrawable
                    && ((BitmapDrawable) d).getBitmap() != null) {
                Bitmap src = ((BitmapDrawable) d).getBitmap();
                if (Build.VERSION.SDK_INT >= 26
                        && src.getConfig() == Bitmap.Config.HARDWARE) {
                    src = src.copy(Bitmap.Config.ARGB_8888, false);
                }
                if (src != null) {
                    Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG
                            | Paint.ANTI_ALIAS_FLAG);
                    canvas.drawBitmap(src, null,
                            new android.graphics.Rect(0, 0, size, size),
                            paint);
                }
            } else {
                d.setBounds(0, 0, size, size);
                d.draw(canvas);
            }
        } catch (Throwable ignored) {}
        return bmp;
    }

    private static boolean bitmapMostlyTransparent(Bitmap bmp) {
        if (bmp == null) return true;
        try {
            int w = bmp.getWidth(), h = bmp.getHeight();
            int[] px = new int[w * h];
            bmp.getPixels(px, 0, w, 0, 0, w, h);
            int visible = 0;
            for (int c : px) if ((c >>> 24) > 16) visible++;
            return visible < px.length / 200; // <0.5% visible
        } catch (Throwable e) {
            return false;
        }
    }

    /** App icon PNG data URI with layered fallbacks. Split apps
     *  (Pinterest/PLN/Point Coffee/Reze/Ruijie on device) keep icon
     *  layers in config/density splits: getApplicationIcon() and
     *  getResourcesForApplication() can return an adaptive drawable
     *  whose layers throw NotFound/blank when drawn outside the
     *  app's own LoadedApk resources, while other split apps
     *  (SeaBank/Sheets/Shopee) keep a plain bitmap in base and work.
     *  Chain: LauncherApps activity icon (what the launcher shows,
     *  split-aware) -> launch ActivityInfo icon -> application icon
     *  -> createPackageContext resources (split res dirs loaded)
     *  -> AssetManager with base+every split added -> direct ZIP
     *  entry decode from base/splits -> logo. Every failure is
     *  logged (tag EchoAppIcon) instead of swallowed silently. */
    private String renderAppIconDataUri(String packageName, int size)
            throws Exception {
        PackageManager pm = activity.getPackageManager();
        ApplicationInfo ai = pm.getApplicationInfo(packageName, 0);
        java.util.List<Drawable> candidates = new ArrayList<>();
        java.util.List<String> sources = new ArrayList<>();
        int density = Resources.getSystem().getDisplayMetrics().densityDpi;
        // 1) LauncherApps: same path the launcher uses, split-aware.
        try {
            LauncherApps la = (LauncherApps) activity
                    .getSystemService(Context.LAUNCHER_APPS_SERVICE);
            if (la != null) {
                for (LauncherActivityInfo info : la.getActivityList(
                        packageName, android.os.Process.myUserHandle())) {
                    try {
                        candidates.add(info.getIcon(density));
                        sources.add("launcherApps");
                    } catch (Throwable e) {
                        Log.w("EchoAppIcon", packageName
                                + " launcherApps: " + e);
                    }
                    try {
                        candidates.add(info.getBadgedIcon(density));
                        sources.add("launcherAppsBadged");
                    } catch (Throwable ignored) {}
                    break;
                }
            }
        } catch (Throwable e) {
            Log.w("EchoAppIcon", packageName + " launcherApps: " + e);
        }
        // 2) Launch activity icon (may differ from application icon).
        try {
            Intent launch = pm.getLaunchIntentForPackage(packageName);
            if (launch != null) {
                ResolveInfo ri = pm.resolveActivity(launch, 0);
                if (ri != null && ri.activityInfo != null) {
                    ActivityInfo act = ri.activityInfo;
                    try {
                        candidates.add(act.loadIcon(pm));
                        sources.add("activityLoadIcon");
                    } catch (Throwable e) {
                        Log.w("EchoAppIcon", packageName
                                + " activityLoadIcon: " + e);
                    }
                    if (act.icon != 0 && act.icon != ai.icon) {
                        addIconResourceCandidates(candidates, sources,
                                pm, ai, act.icon, density, packageName);
                    }
                }
            }
        } catch (Throwable e) {
            Log.w("EchoAppIcon", packageName + " launchActivity: " + e);
        }
        // 3) Application icon / unbadged.
        try { candidates.add(pm.getApplicationIcon(ai));
              sources.add("applicationIcon"); }
        catch (Throwable e) {
            Log.w("EchoAppIcon", packageName + " appIcon: " + e); }
        try { candidates.add(ai.loadUnbadgedIcon(pm));
              sources.add("unbadged"); }
        catch (Throwable ignored) {}
        // 4) Icon resource via package-context + split AssetManager.
        if (ai.icon != 0) {
            addIconResourceCandidates(candidates, sources,
                    pm, ai, ai.icon, density, packageName);
        }
        try { candidates.add(ai.loadLogo(pm)); sources.add("logo"); }
        catch (Throwable ignored) {}
        Bitmap best = null;
        for (int i = 0; i < candidates.size(); i++) {
            Drawable d = candidates.get(i);
            if (d == null) continue;
            Bitmap bmp = renderIconDrawable(d, size);
            if (bmp == null || bitmapMostlyTransparent(bmp)) {
                Log.w("EchoAppIcon", packageName + " blank from "
                        + sources.get(i) + " ("
                        + d.getClass().getSimpleName() + ")");
                if (bmp != null) bmp.recycle();
                continue;
            }
            best = bmp;
            break;
        }
        // 5) Direct ZIP entry decode across base + splits.
        if (best == null) {
            best = decodeIconFromApkEntries(pm, ai, size, packageName);
        }
        if (best == null || bitmapMostlyTransparent(best)) {
            Log.w("EchoAppIcon", packageName
                    + " icon unavailable after all fallbacks, splits="
                    + (ai.splitSourceDirs == null ? 0
                            : ai.splitSourceDirs.length));
            throw new Exception("Icon unavailable.");
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        best.compress(Bitmap.CompressFormat.PNG, 100, baos);
        best.recycle();
        return "data:image/png;base64,"
                + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
    }

    /** Icon resource through split-aware resource loaders at
     *  several density buckets (icon layers may live only in a
     *  density config split, e.g. xxxhdpi). */
    private void addIconResourceCandidates(
            java.util.List<Drawable> candidates,
            java.util.List<String> sources, PackageManager pm,
            ApplicationInfo ai, int resId, int density,
            String packageName) {
        int[] densities = {density, 640, 480, 320, 240, 160};
        java.util.List<Resources> loaders = new ArrayList<>();
        java.util.List<String> loaderNames = new ArrayList<>();
        try {
            Context pkgCtx = activity.createPackageContext(
                    packageName, Context.CONTEXT_IGNORE_SECURITY);
            loaders.add(pkgCtx.getResources());
            loaderNames.add("packageContext");
        } catch (Throwable e) {
            Log.w("EchoAppIcon", packageName + " pkgContext: " + e);
        }
        try {
            AssetManager am = AssetManager.class.newInstance();
            java.lang.reflect.Method add = AssetManager.class
                    .getMethod("addAssetPath", String.class);
            add.invoke(am, ai.sourceDir);
            if (ai.splitSourceDirs != null) {
                for (String split : ai.splitSourceDirs) {
                    add.invoke(am, split);
                }
            }
            DisplayMetrics dm = new DisplayMetrics();
            dm.setTo(Resources.getSystem().getDisplayMetrics());
            loaders.add(new Resources(am, dm,
                    new Configuration(Resources.getSystem()
                            .getConfiguration())));
            loaderNames.add("splitAssetManager");
        } catch (Throwable e) {
            Log.w("EchoAppIcon", packageName + " splitAssets: " + e);
        }
        try {
            loaders.add(pm.getResourcesForApplication(ai));
            loaderNames.add("resourcesForApplication");
        } catch (Throwable ignored) {}
        for (int li = 0; li < loaders.size(); li++) {
            Resources res = loaders.get(li);
            for (int d : densities) {
                try {
                    Drawable dr = res.getDrawableForDensity(resId, d, null);
                    if (dr != null) {
                        candidates.add(dr);
                        sources.add(loaderNames.get(li) + "@" + d);
                    }
                } catch (Throwable e) {
                    Log.w("EchoAppIcon", packageName + " "
                            + loaderNames.get(li) + "@" + d + ": " + e);
                }
            }
            try {
                Drawable dr = res.getDrawable(resId, null);
                if (dr != null) {
                    candidates.add(dr);
                    sources.add(loaderNames.get(li));
                }
            } catch (Throwable ignored) {}
        }
    }

    /** Last resort: find the icon entry by resource entry name in
     *  base + split APK ZIPs (mipmap/drawable, png/webp) and decode
     *  the largest. Covers icons whose drawable XML references
     *  layers in splits that resource loading cannot resolve. */
    private Bitmap decodeIconFromApkEntries(PackageManager pm,
            ApplicationInfo ai, int size, String packageName) {
        java.util.Set<String> names = new HashSet<>();
        try {
            Resources res = pm.getResourcesForApplication(ai);
            if (ai.icon != 0) names.add(res.getResourceEntryName(ai.icon));
        } catch (Throwable ignored) {}
        names.add("ic_launcher");
        names.add("ic_launcher_round");
        names.add("ic_launcher_foreground");
        names.add("icon");
        java.util.List<String> apks = new ArrayList<>();
        apks.add(ai.sourceDir);
        if (ai.splitSourceDirs != null) {
            apks.addAll(Arrays.asList(ai.splitSourceDirs));
        }
        Bitmap best = null;
        long bestArea = 0;
        for (String apk : apks) {
            try (ZipFile zip = new ZipFile(apk)) {
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry entry = en.nextElement();
                    String name = entry.getName();
                    if (!name.startsWith("res/")) continue;
                    String base = name.substring(
                            name.lastIndexOf('/') + 1);
                    int dot = base.lastIndexOf('.');
                    if (dot <= 0) continue;
                    String stem = base.substring(0, dot);
                    String ext = base.substring(dot + 1)
                            .toLowerCase(Locale.ROOT);
                    if (!names.contains(stem)) continue;
                    if (!ext.equals("png") && !ext.equals("webp")
                            && !ext.equals("jpg")) continue;
                    try (InputStream in = zip.getInputStream(entry)) {
                        byte[] bytes = readCapped(in, MAX_ICON_BYTES,
                                "icon entry");
                        Bitmap bmp = BitmapFactory.decodeByteArray(
                                bytes, 0, bytes.length);
                        if (bmp == null) continue;
                        long area = (long) bmp.getWidth()
                                * bmp.getHeight();
                        if (area > bestArea
                                && !bitmapMostlyTransparent(bmp)) {
                            if (best != null) best.recycle();
                            best = bmp;
                            bestArea = area;
                        } else {
                            bmp.recycle();
                        }
                    } catch (Throwable e) {
                        Log.w("EchoAppIcon", packageName + " zip "
                                + name + ": " + e);
                    }
                }
            } catch (Throwable e) {
                Log.w("EchoAppIcon", packageName + " zip " + apk
                        + ": " + e);
            }
        }
        if (best == null) return null;
        if (best.getWidth() == size && best.getHeight() == size) {
            return best;
        }
        Bitmap scaled = Bitmap.createScaledBitmap(best, size, size, true);
        if (scaled != best) best.recycle();
        return scaled;
    }

    /** One app icon as a 96px PNG data URI, cached. Bounded threads. */
    @JavascriptInterface
    public void getAppIcon(String callbackId, String packageName) {
        if (!isValidPackage(packageName)) {
            callback(callbackId, error("Icon unavailable."));
            return;
        }
        Runnable work = () -> {
            try {
                String cacheKey = "v2-0.27.6|" + packageName;
                try {
                    PackageInfo pi = activity.getPackageManager()
                            .getPackageInfo(packageName, 0);
                    cacheKey = "v2-0.27.6|" + packageName + "@" + versionCodeOf(pi)
                            + ":" + pi.lastUpdateTime;
                } catch (Throwable ignored) {}
                String cached;
                synchronized (iconCache) {
                    cached = iconCache.get(cacheKey);
                }
                if (cached == null) {
                    cached = renderAppIconDataUri(packageName, 144);
                    synchronized (iconCache) {
                        iconCache.put(cacheKey, cached);
                    }
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("packageName", packageName);
                o.put("icon", cached);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Icon unavailable."));
            }
        };
        try {
            iconExecutor.execute(work);
        } catch (Throwable rejected) {
            // Queue full: settle the promise instead of hanging it.
            callback(callbackId, error("Icon unavailable (busy)."));
        }
    }

    /**
     * Pick an installed app as clone source: copy its base APK
     * (ApplicationInfo.sourceDir) AND every split APK
     * (splitSourceDirs) to private storage (stage 12). All parts are
     * cloned together and installed in one PackageInstaller session.
     */
    @JavascriptInterface
    public void selectInstalledApp(String callbackId, String packageName) {
        startBridgeThread("echo-select", () -> {
            if (!claimBusy("select", callbackId)) return;
            File sessionDir = null;
            try {
                requireValidPackage(packageName);
                PackageManager pm = activity.getPackageManager();
                PackageInfo info = pm.getPackageInfo(packageName, 0);
                ApplicationInfo ai = info.applicationInfo;
                if (ai == null || ai.sourceDir == null) {
                    callback(callbackId, error("App APK not found."));
                    return;
                }
                if (ai.splitSourceDirs != null && ai.splitSourceDirs.length > 63) {
                    callback(callbackId, error("App has too many split parts."));
                    return;
                }
                File inputDir = new File(activity.getFilesDir(), "input");
                inputDir.mkdirs();
                sessionDir = new File(inputDir, "session-" + UUID.randomUUID());
                sessionDir.mkdirs();
                long cap = apkCopyCap(inputDir);
                long copyTotal = new File(ai.sourceDir).length();
                if (ai.splitSourceDirs != null) {
                    for (String s : ai.splitSourceDirs) {
                        copyTotal += new File(s).length();
                    }
                }
                final long[] copiedSoFar = {0};
                final long copyTotalF = Math.max(1, copyTotal);
                progress(callbackId, 2, "Copying app…");
                File dest = new File(sessionDir, "source.apk");
                cap -= copyFileProgress(new File(ai.sourceDir), dest, cap,
                        done -> progress(callbackId,
                                (int) ((copiedSoFar[0] + done) * 100
                                        / copyTotalF),
                                "Copying app…"));
                copiedSoFar[0] += dest.length();
                List<File> splits = new ArrayList<>();
                List<String> splitNames = new ArrayList<>();
                long totalSize = dest.length();
                if (ai.splitSourceDirs != null) {
                    for (int i = 0; i < ai.splitSourceDirs.length; i++) {
                        File splitDest = new File(sessionDir, "split" + i + ".apk");
                        final long baseCopied = copiedSoFar[0];
                        cap -= copyFileProgress(
                                new File(ai.splitSourceDirs[i]),
                                splitDest, cap,
                                done -> progress(callbackId,
                                        (int) ((baseCopied + done) * 100
                                                / copyTotalF),
                                        "Copying app…"));
                        copiedSoFar[0] += splitDest.length();
                        splits.add(splitDest);
                        totalSize += splitDest.length();
                        String name = (ai.splitNames != null && i < ai.splitNames.length)
                                ? ai.splitNames[i] : null;
                        if (name == null) {
                            try { name = CloneEngine.readMetadata(splitDest).splitName; }
                            catch (Throwable ignored) {}
                        }
                        splitNames.add(name == null ? "split" + i : name);
                    }
                }
                List<File> selectedSet = new ArrayList<>();
                selectedSet.add(dest);
                selectedSet.addAll(splits);
                SplitSet selected = validateSplitSet(selectedSet);
                splitNames = new ArrayList<>(
                        selected.splitNames.subList(1,
                                selected.splitNames.size()));
                if (!isBusyCurrent("select", callbackId)) {
                    throw new Exception("app selection was superseded");
                }
                swapPicked(dest, splits, splitNames);
                sessionDir = null;
                CharSequence labelCs = pm.getApplicationLabel(ai);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("packageName", info.packageName);
                long longVersion = versionCodeOf(info);
                o.put("versionCode", longVersion);
                o.put("sourceVersionCode", longVersion);
                o.put("versionName", info.versionName == null ? "" : info.versionName);
                o.put("label", labelCs == null ? info.packageName : labelCs.toString());
                o.put("sizeBytes", totalSize);
                o.put("splitCount", splits.size());
                JSONArray names = new JSONArray();
                for (String n : splitNames) names.put(n);
                o.put("splitNames", names);
                List<String> dupes = duplicateSplitNames(splitNames);
                o.put("duplicateSplitNames", new JSONArray(dupes));
                if (!dupes.isEmpty()) {
                    JSONArray warnings = new JSONArray();
                    warnings.put("Duplicate split name(s): " + dupes
                            + ". Output files will be kept separate, but "
                            + "Android may reject installing duplicate splits.");
                    o.put("warnings", warnings);
                }
                try {
                    enrichMetadata(o, dest, CloneEngine.readMetadata(dest));
                } catch (Throwable ignored) {}
                addRenderedSourceIcon(o, info);
                progress(callbackId, 100, "App ready.");
                callback(callbackId, o);
            } catch (Throwable e) {
                deleteRecursively(sessionDir);
                callback(callbackId, error("Failed to prepare app: " + errMsg(e)));
            } finally {
                releaseBusy("select", callbackId);
            }
        });
    }

    private static long versionCodeOf(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= 28) return info.getLongVersionCode();
        return info.versionCode;
    }

    /** Create a clone with stage-7 options (JSON; see CloneOptions). */
    @JavascriptInterface
    public void createClone(String callbackId, String cloneName, int cloneNumber,
                            String newPackage, String optionsJson) {
        startBridgeThread("echo-create", () -> {
            if (!claimBusy("create", callbackId)) return;
            List<File> tempOutputs = new ArrayList<>();
            try {
                requireValidPackage(newPackage);
                if (cloneName == null || cloneName.trim().isEmpty()
                        || cloneName.length() > 100) {
                    throw new Exception("Clone name is missing or too long.");
                }
                if (cloneNumber < 1 || cloneNumber > 999) {
                    throw new Exception("Clone number is out of range.");
                }
                // Snapshot picked state so a concurrent pick/select
                // cannot swap inputs mid-build.
                File baseInput;
                List<File> partInputs = new ArrayList<>();
                List<String> partSplitNames = new ArrayList<>();
                synchronized (pickedLock) {
                    baseInput = pickedApk;
                    if (baseInput != null) {
                        partInputs.add(baseInput);
                        partSplitNames.add(null);
                        partInputs.addAll(pickedSplits);
                        partSplitNames.addAll(pickedSplitNames);
                    }
                }
                if (baseInput == null || !baseInput.exists()) {
                    callback(callbackId, error("Pick an APK file first."));
                    return;
                }
                for (File part : partInputs) {
                    if (!part.isFile()) {
                        throw new Exception("Picked APK part is missing: "
                                + part.getName() + ". Pick the app again.");
                    }
                }
                SplitSet validatedSet = validateSplitSet(partInputs);
                // Manifest split names are the truth; picked/record
                // splitNames are only a cache and are cross-checked
                // (replaced) here before output naming.
                if (validatedSet.splitNames.size()
                        == partSplitNames.size()) {
                    partSplitNames = new ArrayList<>(
                            validatedSet.splitNames);
                }
                CloneEngine.Metadata m = CloneEngine.readMetadata(baseInput);
                if (m.packageName == null) {
                    callback(callbackId, error("Source APK package name could not be read."));
                    return;
                }
                requireValidPackage(m.packageName);
                if (m.packageName.equals(newPackage)) {
                    throw new Exception("New package name must differ from the original.");
                }
                // Stage 22: launcher label is exactly the typed name;
                // the echo number is only a marker inside EchoApp.
                String label = cloneName.trim();
                ParsedOptions parsed = parseOptions(optionsJson, label);
                CloneOptions opts = parsed.opts;
                // 0.27.9: split manifests usually declare no icon,
                // so their resource tables kept pointing at the
                // original icon entries while only the base was
                // repointed at the custom icon. Carry the base
                // manifest icon ids into every part (forSplit
                // copies them) so each part repoints its own table.
                opts.knownIconResIds.addAll(
                        CloneEngine.manifestIconResIds(baseInput));
                // Preset safety net (privacy): if the UI named the
                // privacy preset but did not translate its sensitive
                // permission removal, apply it here from the source
                // metadata instead of silently cloning without it.
                if ("privacy".equals(opts.preset)
                        && !parsed.explicitKeys.contains("removePermissions")) {
                    for (String perm : m.permissions) {
                        String shortName = perm.substring(
                                perm.lastIndexOf('.') + 1);
                        if (SENSITIVE_PERMISSIONS.contains(shortName)) {
                            opts.removePermissions.add(perm);
                        }
                    }
                    parsed.warnings.add("Privacy preset: sensitive "
                            + "permissions were removed by the bridge "
                            + "because the request did not list them.");
                }
                File dir = cloneFilesDir();
                boolean inDocuments = isDocumentsDir(dir);
                long totalInput = 0;
                long largestPart = 0;
                for (File part : partInputs) {
                    totalInput += part.length();
                    largestPart = Math.max(largestPart, part.length());
                }
                // Peak extra storage while building: every part's
                // temp output is kept until publish, the engine
                // writes its own temp beside the part being built,
                // and the previous clone output stays in place until
                // the atomic publish replaces it (it is already
                // allocated, so it is not part of the free-space
                // need). Merging peaks at roughly two full copies.
                long estimate = (opts.mergeSplits && partInputs.size() > 1)
                        ? totalInput * 2 + totalInput / 10
                        : totalInput + largestPart + totalInput / 10;
                estimate += 64L * 1024 * 1024;
                long usable = dir.getUsableSpace();
                if (usable > 0 && usable < estimate) {
                    throw new Exception("Not enough free storage to build this clone (need about "
                            + (estimate / (1024 * 1024)) + " MB free for "
                            + "temporary outputs while the previous clone "
                            + "is kept; have about "
                            + (usable / (1024 * 1024)) + " MB).");
                }
                // One atomic holder snapshot: key and cert always
                // belong together even if the mode is switched in
                // another thread between the two reads.
                SigningKeyFile.Holder holder = activeHolder();
                validateHolder(holder);
                PrivateKey key = holder.key;
                X509Certificate cert = holder.cert;
                JSONArray paths = new JSONArray();
                JSONArray warnings = new JSONArray();
                JSONArray log = new JSONArray();
                log.put("Source: " + m.packageName + " " + (m.versionName == null ? "" : m.versionName)
                        + " -> " + newPackage + " (" + label + ")");
                log.put("Preset: " + opts.preset + ". Parts: " + partInputs.size()
                        + " (base + " + (partInputs.size() - 1) + " splits).");
                log.put("Signing key: " + keyMode() + " ("
                        + shortFingerprint(cert) + "), certificate "
                        + "valid until " + cert.getNotAfter() + ".");
                if (lastKeyWarning != null) {
                    // Log only: repeating the device-key fallback
                    // as a toast on every clone buried the screen
                    // (device screenshot 2026-12-30).
                    log.put("Signing key notice: " + lastKeyWarning);
                }
                for (String w : parsed.warnings) warnings.put(w);
                if (!inDocuments) {
                    warnings.put("Storage access not allowed, so the "
                            + "clone file was saved inside EchoApp "
                            + "instead of Documents/EchoApp/Apps.");
                }
                List<String> dupes = duplicateSplitNames(
                        partSplitNames.subList(1, partSplitNames.size()));
                if (!dupes.isEmpty()) {
                    warnings.put("Duplicate split name(s): " + dupes
                            + ". Output files are kept separate, but "
                            + "Android may reject installing duplicate splits.");
                }
                int[] stats = new int[13];
                long totalSize = 0;
                boolean wantMerge = opts.mergeSplits && partInputs.size() > 1;
                boolean merged = false;
                boolean mergeFallback = false;
                String mergeError = null;
                List<File> finalOutputs = new ArrayList<>();
                Set<String> usedNames = new HashSet<>();
                progress(callbackId, 5, "Building clone…");
                if (wantMerge) {
                    try {
                        File finalOut = uniqueCloneOutput(dir, newPackage, null,
                                usedNames, partInputs);
                        File tempOut = tempOutputFor(finalOut);
                        tempOutputs.add(tempOut);
                        progress(callbackId, 20, "Merging parts…");
                        CloneOptions.Result result = CloneEngine.mergeCloneApks(
                                partInputs, tempOut, m.packageName, newPackage,
                                opts, key, cert);
                        finalOutputs.add(finalOut);
                        totalSize += tempOut.length();
                        accumulateStats(stats, result, null, log, warnings);
                        merged = true;
                    } catch (Throwable e) {
                        // Merge is an optimisation; the unmerged
                        // base+splits session install is the canonical
                        // path. Any merge failure (engine merge/arsc/
                        // split errors included) falls back to it with
                        // a clear warning instead of failing the clone.
                        mergeFallback = true;
                        mergeError = errMsg(e);
                        warnings.put("Merging splits failed (" + mergeError
                                + "); falling back to installing the "
                                + "unmerged base + splits in one session.");
                        log.put("Merge failed, using unmerged splits: "
                                + mergeError);
                        for (File tmp : tempOutputs) deleteQuietly(tmp);
                        tempOutputs.clear();
                        finalOutputs.clear();
                        usedNames.clear();
                        totalSize = 0;
                        stats = new int[13];
                    }
                }
                if (!merged) {
                    try {
                        for (int i = 0; i < partInputs.size(); i++) {
                            progress(callbackId,
                                    5 + i * 90 / Math.max(1, partInputs.size()),
                                    "Building part " + (i + 1) + "/"
                                            + partInputs.size() + "…");
                            String splitName = partSplitNames.get(i);
                            File finalOut = uniqueCloneOutput(dir, newPackage,
                                    splitName, usedNames, partInputs);
                            File tempOut = tempOutputFor(finalOut);
                            tempOutputs.add(tempOut);
                            CloneOptions partOpts = (i == 0) ? opts : opts.forSplit();
                            CloneOptions.Result result = CloneEngine.cloneApk(
                                    partInputs.get(i), tempOut, m.packageName,
                                    newPackage, partOpts, key, cert);
                            finalOutputs.add(finalOut);
                            totalSize += tempOut.length();
                            accumulateStats(stats, result, splitName, log, warnings);
                        }
                    } catch (Throwable e) {
                        if (mergeFallback) {
                            throw new Exception("Merge failed (" + mergeError
                                    + ") and the unmerged fallback also "
                                    + "failed: " + errMsg(e));
                        }
                        throw new Exception(errMsg(e));
                    }
                }
                // Publish outputs only once every part built, as one
                // atomic set: previous outputs are moved aside
                // first and restored if any part fails to publish,
                // so a failure mid-publish never leaves a mixed
                // new/old split set behind.
                if (isCancelled(callbackId)) {
                    throw new Exception("Stopped. Clone was not "
                            + "published; previous clone files kept.");
                }
                if (!isBusyCurrent("create", callbackId)) {
                    throw new Exception("clone creation was superseded "
                            + "before publishing; previous clone files "
                            + "were kept");
                }
                progress(callbackId, 97, "Finishing…");
                publishOutputs(tempOutputs, finalOutputs);
                for (File f : finalOutputs) paths.put(f.getAbsolutePath());
                tempOutputs.clear();
                // Remove stale split files of a previous build of
                // this package that are not part of this build.
                Set<String> keep = new HashSet<>();
                for (File f : finalOutputs) keep.add(f.getName());
                File[] existing = dir.listFiles();
                if (existing != null) {
                    for (File f : existing) {
                        String name = f.getName();
                        if (f.isFile() && !keep.contains(name)
                                && (name.equals(newPackage + ".apk")
                                        || name.startsWith(newPackage + "-split-"))) {
                            deleteQuietly(f);
                        }
                    }
                }
                long sourceLongVersion;
                try {
                    PackageInfo archive = activity.getPackageManager()
                            .getPackageArchiveInfo(baseInput.getAbsolutePath(), 0);
                    sourceLongVersion = metadataLongVersion(m, archive);
                } catch (Throwable ignored) {
                    sourceLongVersion = metadataLongVersion(m, null);
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("path", finalOutputs.get(0).getAbsolutePath());
                o.put("paths", paths);
                o.put("splitCount", merged ? 0 : partInputs.size() - 1);
                o.put("merged", merged);
                o.put("mergeFallback", mergeFallback);
                if (mergeError != null) o.put("mergeError", mergeError);
                o.put("packageName", newPackage);
                o.put("label", label);
                o.put("sizeBytes", totalSize);
                o.put("iconEntriesReplaced", stats[0]);
                o.put("nativeLibsKept", stats[1]);
                o.put("nativeLibsRemoved", stats[2]);
                o.put("originalPackage", m.packageName);
                // Long version incl. versionCodeMajor, consistent
                // with installedVersions (getLongVersionCode()).
                o.put("sourceVersionCode", sourceLongVersion);
                o.put("sourceVersionCodeLong", String.valueOf(sourceLongVersion));
                o.put("sourceVersionCodeMajor", sourceLongVersion >>> 32);
                o.put("sourceVersionName", m.versionName == null ? "" : m.versionName);
                o.put("warnings", warnings);
                log.put("Clone built: " + (totalSize / 1048576.0) + " MB total. "
                        + "If the clone does not run, it may verify its signature or "
                        + "original package at runtime - that cannot be fixed locally.");
                o.put("log", log);
                o.put("referenceRewrites", stats[3]);
                o.put("xmlFilesRewritten", stats[4]);
                o.put("colorEditsApplied", stats[5]);
                o.put("stringEditsApplied", stats[6]);
                o.put("preset", opts.preset);
                o.put("storageLocation",
                        inDocuments ? "documents" : "internal");
                o.put("signingKeyMode", keyMode());
                java.util.Calendar certCal = java.util.Calendar
                        .getInstance();
                certCal.setTime(cert.getNotAfter());
                o.put("signingValidYear",
                        certCal.get(java.util.Calendar.YEAR));
                o.put("iconReplaced", stats[0] > 0
                        || opts.replacementIconPng != null);
                o.put("intentFiltersRemoved", stats[7]);
                o.put("drawableEntriesReplaced", stats[8]);
                o.put("splashEntriesPatched", stats[9]);
                o.put("localeStringsForced", stats[10]);
                o.put("vectorEntriesTransformed", stats[11]);
                o.put("adaptiveBackgroundColorsRecolored", stats[12]);
                callback(callbackId, o);
            } catch (Throwable e) {
                for (File tmp : tempOutputs) deleteQuietly(tmp);
                callback(callbackId, error("Failed to create clone: " + errMsg(e)));
            } finally {
                releaseBusy("create", callbackId);
            }
        });
    }

    private void accumulateStats(int[] stats, CloneOptions.Result result,
                                 String splitName, JSONArray log,
                                 JSONArray warnings) throws Exception {
        stats[0] += result.iconEntriesReplaced + result.vectorEntriesRecolored;
        stats[1] += result.nativeLibsKept;
        stats[2] += result.nativeLibsRemoved;
        stats[3] += result.referenceRewrites;
        stats[4] += result.xmlFilesRewritten;
        stats[5] += result.colorEditsApplied;
        stats[6] += result.stringEditsApplied;
        stats[7] += result.intentFiltersRemoved;
        stats[8] += result.drawableEntriesReplaced;
        stats[9] += result.splashEntriesPatched;
        stats[10] += result.localeStringsForced;
        stats[11] += result.vectorEntriesTransformed;
        stats[12] += result.adaptiveBackgroundColorsRecolored;
        for (String line : result.log) {
            log.put(splitName == null ? line : ("Split " + splitName + ": " + line));
        }
        for (String w : result.warnings) {
            warnings.put(splitName == null ? w : ("Split " + splitName + ": " + w));
        }
    }

    /**
     * Unique managed output file for one part. Duplicate split
     * names (or sanitized-name collisions) get a -2/-3 suffix
     * instead of overwriting each other; the name is validated to
     * stay inside the clones dir and differ from every input.
     */
    private File uniqueCloneOutput(File dir, String newPackage, String splitName,
                                   Set<String> usedNames, List<File> inputs)
            throws Exception {
        String name = CloneLogic.partFileName(newPackage, splitName);
        if (name.contains("/") || name.contains("\\") || name.contains("..")) {
            throw new Exception("Invalid clone output name.");
        }
        String base = name.endsWith(".apk")
                ? name.substring(0, name.length() - 4) : name;
        String candidate = name;
        int suffix = 2;
        while (!usedNames.add(candidate.toLowerCase(Locale.US))) {
            candidate = base + "-" + (suffix++) + ".apk";
        }
        File out = canonicalUnder(dir, new File(dir, candidate));
        for (File input : inputs) {
            if (out.getCanonicalPath().equals(input.getCanonicalPath())) {
                throw new Exception("Clone output would overwrite its source APK.");
            }
        }
        return out;
    }

    /**
     * Publish a whole output set atomically (staging + swap +
     * rollback): existing finals are renamed to .tmp-old backups,
     * temps are renamed into place, and on any failure the newly
     * published files are removed and the backups restored.
     */
    private static void publishOutputs(List<File> temps, List<File> finals)
            throws Exception {
        synchronized (PUBLISH_LOCK) {
            publishOutputsLocked(temps, finals);
        }
    }

    private static void publishOutputsLocked(List<File> temps,
                                             List<File> finals)
            throws Exception {
        if (temps.size() != finals.size()) {
            throw new Exception("clone output set is inconsistent");
        }
        List<File> backups = new ArrayList<>();
        for (File dest : finals) {
            backups.add(dest.exists() ? new File(dest.getParentFile(),
                    dest.getName() + ".tmp-old-" + UUID.randomUUID())
                    : null);
        }
        List<File> published = new ArrayList<>();
        // Process-death journal: written+fsynced before staging,
        // marked committed after every final is in place, deleted
        // after backups are removed. Startup recovery rolls back
        // an uncommitted publish instead of deleting .tmp-old.
        File journal = null;
        try {
            File parent = finals.isEmpty() ? null
                    : finals.get(0).getAbsoluteFile().getParentFile();
            if (parent != null) {
                journal = new File(parent, ".publish-journal-"
                        + UUID.randomUUID() + ".json");
                writePublishJournal(journal, temps, finals, backups,
                        "staging");
            }
            for (int i = 0; i < finals.size(); i++) {
                File dest = finals.get(i);
                File backup = backups.get(i);
                if (backup != null && dest.exists()
                        && !dest.renameTo(backup)) {
                    throw new Exception("could not stage previous "
                            + "clone output " + dest.getName()
                            + " for replacement");
                }
            }
            for (int i = 0; i < finals.size(); i++) {
                moveFileReplace(temps.get(i), finals.get(i));
                published.add(finals.get(i));
            }
            if (journal != null) {
                writePublishJournal(journal, temps, finals, backups, "committed");
            }
        } catch (Throwable e) {
            // Roll back: remove any newly published part, restore
            // every previous output that was staged aside.
            boolean restored = true;
            for (File f : published) deleteQuietly(f);
            for (int i = 0; i < finals.size(); i++) {
                File backup = i < backups.size() ? backups.get(i) : null;
                if (backup != null && backup.exists()) {
                    deleteQuietly(finals.get(i));
                    if (!backup.renameTo(finals.get(i))) restored = false;
                }
            }
            throw new Exception("Publishing the clone failed ("
                    + errMsg(e) + "). "
                    + (restored
                        ? "The previous clone files were restored unchanged."
                        : "Restoring the previous clone files also "
                                + "failed; the clone may need to be rebuilt."));
        }
        for (File backup : backups) deleteQuietly(backup);
        deleteQuietly(journal);
    }

    private static void writePublishJournal(File journal, List<File> temps,
                                            List<File> finals,
                                            List<File> backups, String state)
            throws Exception {
        JSONObject o = new JSONObject();
        o.put("state", state);
        JSONArray entries = new JSONArray();
        for (int i = 0; i < finals.size(); i++) {
            JSONObject e = new JSONObject();
            File dest = finals.get(i);
            e.put("final", dest.getAbsolutePath());
            e.put("temp", temps.get(i).getAbsolutePath());
            e.put("existed", dest.exists());
            File backup = i < backups.size() ? backups.get(i) : null;
            e.put("backup", backup == null ? ""
                    : backup.getAbsolutePath());
            entries.put(e);
        }
        o.put("entries", entries);
        File tmp = new File(journal.getParentFile(),
                journal.getName() + ".tmp-" + UUID.randomUUID());
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(o.toString().getBytes("UTF-8"));
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(journal)) {
            deleteQuietly(tmp);
            throw new Exception("could not write publish journal");
        }
    }

    /** Startup recovery for interrupted publishes and imported
     *  .tmp-old directories. Runs before stale cleanup. */
    private void recoverPublishJournals() {
        synchronized (PUBLISH_LOCK) {
        try {
            List<File> journalRoots = new ArrayList<>();
            journalRoots.add(clonesDir());
            if (storageAccessGranted()) {
                journalRoots.add(documentsAppsDir());
            }
            for (File journalRoot : journalRoots) {
            File[] files = journalRoot.listFiles();
            if (files != null) {
                for (File journal : files) {
                    if (!journal.isFile() || !journal.getName()
                            .startsWith(".publish-journal-")) continue;
                    // A journal from this process may belong to a
                    // live publish; recovery only handles journals
                    // left by a previous process.
                    if (journal.lastModified() >= createdAtMs) continue;
                    try {
                        String text = new String(
                                java.nio.file.Files.readAllBytes(
                                        journal.toPath()), "UTF-8");
                        JSONObject o = new JSONObject(text);
                        boolean committed = "committed".equals(
                                o.optString("state"));
                        JSONArray entries = o.optJSONArray("entries");
                        if (entries != null) {
                            for (int i = 0; i < entries.length(); i++) {
                                JSONObject e = entries.optJSONObject(i);
                                if (e == null) continue;
                                // Canonical containment: journal
                                // paths are never trusted blindly.
                                File dest = canonicalUnderManaged(
                                        new File(e.optString("final", "")));
                                File temp = canonicalUnderManaged(
                                        new File(e.optString("temp", "")));
                                String backupPath =
                                        e.optString("backup", "");
                                File backup = backupPath.isEmpty() ? null
                                        : canonicalUnderManaged(
                                                new File(backupPath));
                                if (backup != null && !backup.getName()
                                        .startsWith(dest.getName()
                                                + ".tmp-old-")) {
                                    backup = null;
                                }
                                if (backup == null) {
                                    // Legacy journal without an exact
                                    // backup: deterministic choice =
                                    // newest matching backup only.
                                    File[] siblings = dest.getParentFile()
                                            == null ? null
                                            : dest.getParentFile().listFiles();
                                    if (siblings != null) {
                                        for (File sib : siblings) {
                                            if (sib.getName().startsWith(
                                                    dest.getName()
                                                            + ".tmp-old-")
                                                    && (backup == null
                                                        || sib.lastModified()
                                                            > backup
                                                                .lastModified())) {
                                                backup = sib;
                                            }
                                        }
                                    }
                                }
                                if (committed) {
                                    deleteQuietly(backup);
                                    deleteQuietly(temp);
                                } else if (backup != null
                                        && backup.exists()) {
                                    deleteQuietly(dest);
                                    backup.renameTo(dest);
                                    deleteQuietly(temp);
                                } else if (!e.optBoolean("existed")
                                        && !temp.exists()
                                        && dest.exists()) {
                                    // Newly published, no previous.
                                    deleteQuietly(dest);
                                } else {
                                    deleteQuietly(temp);
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                    deleteQuietly(journal);
                }
            }
            }
            File imported = new File(clonesDir(), "imported");
            File[] pkgDirs = imported.listFiles();
            if (pkgDirs != null) {
                for (File dir : pkgDirs) {
                    String name = dir.getName();
                    int marker = name.indexOf(".tmp-old-");
                    if (marker <= 0) continue;
                    File dest = new File(imported,
                            name.substring(0, marker));
                    if (dir.lastModified() >= createdAtMs) continue;
                    if (!dest.exists()) dir.renameTo(dest);
                    else deleteRecursively(dir);
                }
            }
        } catch (Throwable ignored) {}
        } // PUBLISH_LOCK
    }

    private static File tempOutputFor(File finalOut) {
        return new File(finalOut.getParentFile(),
                finalOut.getName() + ".tmp-" + UUID.randomUUID());
    }

    private static void moveFileReplace(File temp, File dest) throws Exception {
        // Same-directory rename is atomic and replaces the target on
        // Android/Linux; the old file survives until this point.
        if (temp.renameTo(dest)) return;
        File backup = null;
        if (dest.exists()) {
            backup = new File(dest.getParentFile(),
                    dest.getName() + ".tmp-old-" + UUID.randomUUID());
            if (!dest.renameTo(backup)) backup = null;
        }
        if (temp.renameTo(dest)) {
            deleteQuietly(backup);
            return;
        }
        try {
            copyFile(temp, dest, Long.MAX_VALUE);
            deleteQuietly(temp);
            deleteQuietly(backup);
        } catch (Throwable e) {
            deleteQuietly(dest);
            if (backup != null) backup.renameTo(dest); // restore old
            if (e instanceof Exception) throw (Exception) e;
            throw new Exception(errMsg(e));
        }
    }

    /**
     * WebP icon processing via Android Bitmap APIs (stage 12 adaptive
     * icons): decode, apply the same transforms as the PNG path
     * (replace/tint/grayscale/flip/rotate/badge), encode back to WebP.
     */
    private CloneOptions.WebpCodec androidWebpCodec() {
        return (originalWebp, opts, replacementPng) -> {
            if (originalWebp == null || originalWebp.length > 8 * 1024 * 1024) {
                return null;
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(
                    originalWebp, 0, originalWebp.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0
                    || bounds.outWidth > 2048 || bounds.outHeight > 2048) {
                return null;
            }
            Bitmap src = BitmapFactory.decodeByteArray(originalWebp, 0, originalWebp.length);
            if (src == null) return null;
            int w = src.getWidth(), h = src.getHeight();
            if (replacementPng != null) {
                // 0.27.9: same anti-stub rule as the PNG path; a
                // tiny placeholder entry must not shrink the
                // picked image into a blurred blob.
                double scale = Math.max(1.0, 256.0 / Math.min(w, h));
                scale = Math.min(scale, 512.0 / Math.max(w, h));
                if (scale > 1.0) {
                    w = Math.max(1, (int) Math.round(w * scale));
                    h = Math.max(1, (int) Math.round(h * scale));
                }
            }
            Bitmap work = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(work);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            if (opts.iconGrayscale || opts.iconTintRgb >= 0) {
                ColorMatrix cm = new ColorMatrix();
                if (opts.iconTintRgb >= 0) {
                    float tr = ((opts.iconTintRgb >> 16) & 0xff) / 128f;
                    float tg = ((opts.iconTintRgb >> 8) & 0xff) / 128f;
                    float tb = (opts.iconTintRgb & 0xff) / 128f;
                    cm.set(new float[]{
                            0.299f * tr, 0.587f * tr, 0.114f * tr, 0, 0,
                            0.299f * tg, 0.587f * tg, 0.114f * tg, 0, 0,
                            0.299f * tb, 0.587f * tb, 0.114f * tb, 0, 0,
                            0, 0, 0, 1, 0});
                } else {
                    cm.setSaturation(0f);
                }
                paint.setColorFilter(new ColorMatrixColorFilter(cm));
            }
            Bitmap draw = src;
            if (replacementPng != null
                    && replacementPng.length <= 8 * 1024 * 1024) {
                Bitmap repl = BitmapFactory.decodeByteArray(
                        replacementPng, 0, replacementPng.length);
                if (repl != null) draw = repl;
            }
            Matrix matrix = new Matrix();
            matrix.postTranslate(-draw.getWidth() / 2f, -draw.getHeight() / 2f);
            if (opts.iconFlipHorizontal) matrix.postScale(-1f, 1f);
            matrix.postRotate(opts.iconRotateDegrees);
            if (replacementPng != null) {
                float cover = Math.max((float) w / draw.getWidth(),
                        (float) h / draw.getHeight());
                matrix.postScale(cover, cover);
            } else {
                matrix.postScale((float) w / draw.getWidth(),
                        (float) h / draw.getHeight());
            }
            matrix.postTranslate(w / 2f, h / 2f);
            canvas.drawBitmap(draw, matrix, paint);
            if (opts.iconBadgeNumber > 0) {
                float radius = Math.min(w, h) / 4f;
                float cx = w - radius - 2, cy = h - radius - 2;
                Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                badgePaint.setColor(Color.WHITE);
                canvas.drawCircle(cx, cy, radius + 2, badgePaint);
                badgePaint.setColor(Color.rgb(17, 24, 39));
                canvas.drawCircle(cx, cy, radius, badgePaint);
                badgePaint.setColor(Color.WHITE);
                badgePaint.setTextAlign(Paint.Align.CENTER);
                badgePaint.setTextSize(radius * 1.1f);
                Paint.FontMetrics fm = badgePaint.getFontMetrics();
                canvas.drawText(String.valueOf(opts.iconBadgeNumber), cx,
                        cy - (fm.ascent + fm.descent) / 2f, badgePaint);
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            Bitmap.CompressFormat format = Build.VERSION.SDK_INT >= 30
                    ? Bitmap.CompressFormat.WEBP_LOSSLESS
                    : Bitmap.CompressFormat.WEBP;
            if (!work.compress(format, 100, baos)) return null;
            return baos.toByteArray();
        };
    }

    /** Sensitive permission short names (mirrors the UI preset). */
    private static final Set<String> SENSITIVE_PERMISSIONS = new HashSet<>(
            Arrays.asList("CAMERA", "RECORD_AUDIO", "ACCESS_FINE_LOCATION",
                    "ACCESS_COARSE_LOCATION", "READ_CONTACTS", "WRITE_CONTACTS",
                    "READ_SMS", "SEND_SMS", "RECEIVE_SMS", "READ_EXTERNAL_STORAGE",
                    "WRITE_EXTERNAL_STORAGE", "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO",
                    "READ_MEDIA_AUDIO", "READ_PHONE_STATE", "CALL_PHONE",
                    "BODY_SENSORS", "READ_CALENDAR", "WRITE_CALENDAR", "GET_ACCOUNTS",
                    "ACCESS_BACKGROUND_LOCATION", "BLUETOOTH_CONNECT",
                    "NEARBY_WIFI_DEVICES"));

    /** Parsed clone options plus non-fatal translation warnings. */
    private static final class ParsedOptions {
        final CloneOptions opts = new CloneOptions();
        final List<String> warnings = new ArrayList<>();
        /** Option keys explicitly present in the request JSON. */
        final Set<String> explicitKeys = new HashSet<>();
    }

    private static void capWarning(ParsedOptions parsed, String what,
                                   int given, int cap) {
        if (given > cap) {
            parsed.warnings.add(what + ": only the first " + cap + " of "
                    + given + " choices were applied (bridge limit); "
                    + "the rest were ignored.");
        }
    }

    /**
     * Decode a base64 data URI option. Invalid/oversized images are
     * a warning with fallback to the original image, never a failed
     * clone.
     */
    private static byte[] decodeImageOption(ParsedOptions parsed, String uri,
                                            int maxBytes, String what) {
        if (uri == null || uri.isEmpty()) return null;
        if (!uri.contains(",") || uri.length() > 12 * 1024 * 1024) {
            parsed.warnings.add(what + " image was invalid or too large; "
                    + "the original image is used instead.");
            return null;
        }
        try {
            byte[] bytes = Base64.decode(
                    uri.substring(uri.indexOf(',') + 1), Base64.DEFAULT);
            if (bytes.length == 0 || bytes.length > maxBytes) {
                parsed.warnings.add(what + " image was empty or too large; "
                        + "the original image is used instead.");
                return null;
            }
            return bytes;
        } catch (Throwable e) {
            parsed.warnings.add(what + " image could not be decoded; "
                    + "the original image is used instead.");
            return null;
        }
    }

    /** Normalize a picked replacement icon to a 512px
     *  center-cropped PNG for the engine, through the same
     *  bounds/sample/EXIF/stepwise-downscale path as picking.
     *  The UI stores the icon as a lossless 512px PNG, so this
     *  is normally an exact-size pass-through re-encode. */
    private static byte[] normalizeReplacementIcon(byte[] bytes) {
        if (bytes == null) return null;
        try {
            Bitmap scaled = decodeIconSquare(bytes, 512, true);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            boolean ok = scaled.compress(Bitmap.CompressFormat.PNG, 100, out);
            scaled.recycle();
            return ok && out.size() > 0 ? out.toByteArray() : bytes;
        } catch (Throwable e) {
            return bytes;
        }
    }

    private ParsedOptions parseOptions(String json, String label) throws Exception {
        ParsedOptions parsed = new ParsedOptions();
        CloneOptions opts = parsed.opts;
        opts.newLabel = label;
        opts.webpCodec = androidWebpCodec();
        if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) {
            opts.deviceAbi = Build.SUPPORTED_ABIS[0];
        }
        if (json == null || json.isEmpty()) return parsed;
        if (json.length() > MAX_JSON_CHARS) {
            throw new Exception("clone options payload is too large");
        }
        JSONObject o = new JSONObject(json);
        java.util.Iterator<String> allKeys = o.keys();
        while (allKeys.hasNext()) parsed.explicitKeys.add(allKeys.next());
        String vn = o.optString("versionName", "");
        if (vn.length() > 200) {
            parsed.warnings.add("Version name override was truncated to 200 characters.");
            vn = vn.substring(0, 200);
        }
        if (!vn.isEmpty()) opts.versionName = vn;
        long versionCodeLong = o.optLong("versionCode", -1);
        if (versionCodeLong == 0 || versionCodeLong < -1
                || versionCodeLong > 2100000000L) {
            parsed.warnings.add("Version code override "
                    + versionCodeLong + " is not valid (1..2100000000); "
                    + "the original version code is kept.");
            opts.versionCode = -1;
        } else {
            opts.versionCode = (int) versionCodeLong;
        }
        opts.orientation = o.optInt("orientation", -2);
        if (opts.orientation != -2 && opts.orientation != -1
                && opts.orientation != 0 && opts.orientation != 1) {
            parsed.warnings.add("Orientation value " + opts.orientation
                    + " is not recognised; the original orientation is kept.");
            opts.orientation = -2;
        }
        JSONArray remove = o.optJSONArray("removePermissions");
        if (remove != null) {
            capWarning(parsed, "Removed permissions", remove.length(), 500);
            for (int i = 0; i < Math.min(remove.length(), 500); i++) {
                opts.removePermissions.add(remove.getString(i));
            }
        }
        if (o.has("debuggable") && !o.isNull("debuggable")) {
            opts.debuggable = o.optBoolean("debuggable");
        }
        opts.hideFromLauncher = o.optBoolean("hideFromLauncher", false);
        opts.allowBackup = optBool(o, "allowBackup");
        opts.largeHeap = optBool(o, "largeHeap");
        opts.usesCleartextTraffic = optBool(o, "usesCleartextTraffic");
        opts.resizeableActivity = optBool(o, "resizeableActivity");
        opts.hardwareAccelerated = optBool(o, "hardwareAccelerated");
        opts.supportsRtl = optBool(o, "supportsRtl");
        opts.extractNativeLibs = optBool(o, "extractNativeLibs");
        opts.excludeFromRecents = optBool(o, "excludeFromRecents");
        JSONArray disable = o.optJSONArray("disableComponents");
        if (disable != null) {
            capWarning(parsed, "Disabled components", disable.length(), 1000);
            for (int i = 0; i < Math.min(disable.length(), 1000); i++) {
                opts.disableComponents.add(disable.getString(i));
            }
        }
        opts.disableBootReceivers = o.optBoolean("disableBootReceivers", false);
        String hooks = o.optString("nativeHooksMode", "essential");
        if (hooks.equals("essential") || hooks.equals("full") || hooks.equals("disable")) {
            opts.nativeHooksMode = hooks;
        } else if (parsed.explicitKeys.contains("nativeHooksMode")) {
            parsed.warnings.add("Native libraries mode \"" + hooks
                    + "\" is not recognised; \"essential\" is used.");
        }
        opts.iconTintRgb = o.optInt("iconTintRgb", -1);
        opts.iconGrayscale = o.optBoolean("iconGrayscale", false);
        opts.iconRotateDegrees = o.optInt("iconRotateDegrees", 0);
        if (opts.iconRotateDegrees < 0 || opts.iconRotateDegrees > 360) {
            int normalized = ((opts.iconRotateDegrees % 360) + 360) % 360;
            parsed.warnings.add("Icon rotation " + opts.iconRotateDegrees
                    + " degrees was normalised to " + normalized + ".");
            opts.iconRotateDegrees = normalized;
        }
        opts.iconFlipHorizontal = o.optBoolean("iconFlipHorizontal", false);
        opts.iconBadgeNumber = o.optInt("iconBadgeNumber", 0);
        String preset = o.optString("preset", "balanced");
        if (preset.equals("safe") || preset.equals("balanced") || preset.equals("privacy")
                || preset.equals("minimal") || preset.equals("custom")) {
            opts.preset = preset;
        } else {
            // Never silently clone without the named preset.
            parsed.warnings.add("Preset \"" + preset + "\" is not "
                    + "recognised; only the explicit options below "
                    + "were applied (treated as Custom).");
            opts.preset = "custom";
        }
        JSONObject colorEdits = o.optJSONObject("colorEdits");
        if (colorEdits != null) {
            capWarning(parsed, "Color edits", colorEdits.length(), 100);
            java.util.Iterator<String> keys = colorEdits.keys();
            int n = 0;
            while (keys.hasNext() && n++ < 100) {
                String name = keys.next();
                String hex = colorEdits.optString(name, "").replace("#", "");
                try {
                    long v = Long.parseLong(hex, 16);
                    if (hex.length() == 6) v |= 0xff000000L;
                    opts.colorEdits.put(name, (int) v);
                } catch (NumberFormatException ignored) {
                    parsed.warnings.add("Color edit for " + name
                            + " was not a valid hex color and was skipped.");
                }
            }
        }
        JSONObject stringEdits = o.optJSONObject("stringEdits");
        if (stringEdits != null) {
            capWarning(parsed, "String edits", stringEdits.length(), 100);
            java.util.Iterator<String> keys = stringEdits.keys();
            int n = 0;
            while (keys.hasNext() && n++ < 100) {
                String name = keys.next();
                String v = stringEdits.optString(name, "");
                if (v.length() > 500) {
                    parsed.warnings.add("String edit for " + name
                            + " was truncated to 500 characters.");
                    v = v.substring(0, 500);
                }
                opts.stringEdits.put(name, v);
            }
        }
        JSONArray removeFilters = o.optJSONArray("removeIntentFilters");
        if (removeFilters != null) {
            capWarning(parsed, "Removed intent filters", removeFilters.length(), 1000);
            for (int i = 0; i < Math.min(removeFilters.length(), 1000); i++) {
                opts.removeIntentFilters.add(removeFilters.getString(i));
            }
        }
        opts.removeDeepLinkFilters = o.optBoolean("removeDeepLinkFilters", false);
        String scheme = o.optString("intentScheme", "").trim();
        if (!scheme.isEmpty()) {
            if (scheme.length() <= 64 && scheme.matches(
                    "[a-zA-Z][a-zA-Z0-9+.-]*")) {
                opts.intentScheme = scheme;
            } else {
                parsed.warnings.add("Deep-link scheme override \""
                        + scheme + "\" is not a valid scheme; ignored.");
            }
        }
        String host = o.optString("intentHost", "").trim();
        if (!host.isEmpty()) {
            if (host.length() <= 253 && host.matches(
                    "(\\*\\.)?[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?"
                            + "(\\.[a-zA-Z0-9]([a-zA-Z0-9-]*"
                            + "[a-zA-Z0-9])?)*")) {
                opts.intentHost = host;
            } else {
                parsed.warnings.add("Deep-link host override \""
                        + host + "\" is not a valid host name; ignored.");
            }
        }
        JSONObject drawableReplacements = o.optJSONObject("drawableReplacements");
        if (drawableReplacements != null) {
            capWarning(parsed, "Drawable replacements",
                    drawableReplacements.length(), 50);
            java.util.Iterator<String> keys = drawableReplacements.keys();
            int n = 0;
            while (keys.hasNext() && n++ < 50) {
                String entry = keys.next();
                String uri = drawableReplacements.optString(entry, "");
                byte[] bytes = decodeImageOption(parsed, uri,
                        4 * 1024 * 1024, "Drawable " + entry);
                if (bytes != null) {
                    opts.drawableReplacements.put(entry, bytes);
                }
            }
        }
        opts.mergeSplits = o.optBoolean("mergeSplits", false);
        opts.splashColorRgb = o.optInt("splashColorRgb", -1);
        opts.splashImagePng = decodeImageOption(parsed,
                o.optString("splashImageDataUri", ""),
                8 * 1024 * 1024, "Splash");
        String forceLocale = o.optString("forceLocale", "").trim();
        if (!forceLocale.isEmpty()) opts.forceLocale = forceLocale;
        String iconDataUri = o.optString("replacementIconDataUri", "");
        opts.replacementIconPng = normalizeReplacementIcon(
                decodeImageOption(parsed, iconDataUri,
                        8 * 1024 * 1024, "Replacement icon"));
        if (opts.replacementIconPng == null
                && o.optBoolean("usePickedIcon", false)) {
            // Deliberately no fallback to the bridge's currently
            // picked icon file: it may belong to a different source
            // than this clone (stale icon from an earlier pick).
            parsed.warnings.add("The picked replacement icon was not "
                    + "stored with this clone, so the original icon "
                    + "is used instead.");
        }
        // --- Stage 23 options (contract with the frontend/engine) ---
        String ruleId = o.optString("ruleId", "").trim();
        if (ruleId.length() > 200) {
            parsed.warnings.add("Compatibility rule id was truncated.");
            ruleId = ruleId.substring(0, 200);
        }
        opts.ruleId = ruleId;
        String ruleName = o.optString("ruleName", "").trim();
        if (ruleName.length() > 200) {
            parsed.warnings.add("Compatibility rule name was truncated.");
            ruleName = ruleName.substring(0, 200);
        }
        opts.ruleName = ruleName;
        // 0.27.18 stamp v2 note: compact options + clone name for
        // the base manifest. Oversized values are dropped, never
        // truncated into invalid JSON.
        String stampOptions = o.optString("stampOptions", "");
        if (!stampOptions.isEmpty() && stampOptions.length() <= 8000
                && !stampOptions.contains("data:image")) {
            opts.stampOptions = stampOptions;
        } else if (!stampOptions.isEmpty()) {
            parsed.warnings.add("Clone note was too large to stamp "
                    + "into the clone; options stay in EchoApp only.");
        }
        String stampName = o.optString("stampName", "").trim();
        if (!stampName.isEmpty()) {
            opts.stampName = stampName.length() > 100
                    ? stampName.substring(0, 100) : stampName;
        }
        opts.slimClone = o.optBoolean("slimClone", false);
        opts.shortcutAlias = o.optBoolean("shortcutAlias", false);
        opts.minSdkOverride = o.optInt("minSdkOverride", -1);
        opts.targetSdkOverride = o.optInt("targetSdkOverride", -1);
        if (opts.minSdkOverride != -1
                && (opts.minSdkOverride < 1 || opts.minSdkOverride > 100)) {
            parsed.warnings.add("Minimum SDK override " + opts.minSdkOverride
                    + " is not valid; the original value is kept.");
            opts.minSdkOverride = -1;
        }
        if (opts.targetSdkOverride != -1
                && (opts.targetSdkOverride < 1 || opts.targetSdkOverride > 100)) {
            parsed.warnings.add("Target SDK override " + opts.targetSdkOverride
                    + " is not valid; the original value is kept.");
            opts.targetSdkOverride = -1;
        }
        if (opts.minSdkOverride > 0 && opts.targetSdkOverride > 0
                && opts.minSdkOverride > opts.targetSdkOverride) {
            parsed.warnings.add("Minimum SDK override is higher than the "
                    + "target SDK override; both SDK overrides were ignored.");
            opts.minSdkOverride = -1;
            opts.targetSdkOverride = -1;
        }
        String themeStyle = o.optString("themeStyle", "").trim().toLowerCase(java.util.Locale.ROOT);
        if (themeStyle.isEmpty() || themeStyle.equals("keep")
                || themeStyle.equals("material-light")
                || themeStyle.equals("material-dark")
                || themeStyle.equals("device-light")
                || themeStyle.equals("device-dark")) {
            opts.themeStyle = themeStyle;
        } else {
            parsed.warnings.add("Theme style \"" + themeStyle
                    + "\" is not recognised; the original theme is kept.");
            opts.themeStyle = "";
        }
        JSONArray hexReplacements = o.optJSONArray("hexReplacements");
        if (hexReplacements != null) {
            capWarning(parsed, "Hex replacements", hexReplacements.length(), 20);
            for (int i = 0; i < Math.min(hexReplacements.length(), 20); i++) {
                JSONObject h = hexReplacements.optJSONObject(i);
                if (h == null) {
                    parsed.warnings.add("Hex replacement " + (i + 1)
                            + " was not an object and was skipped.");
                    continue;
                }
                String entry = h.optString("entry", "").trim();
                String find = h.optString("find", "")
                        .replaceAll("\\s+", "").toLowerCase(java.util.Locale.ROOT);
                String replace = h.optString("replace", "")
                        .replaceAll("\\s+", "").toLowerCase(java.util.Locale.ROOT);
                boolean entryOk = !entry.isEmpty() && entry.length() <= 500
                        && !entry.startsWith("/") && !entry.contains("\\");
                if (entryOk) {
                    for (String part : entry.split("/")) {
                        if (part.equals("..")) { entryOk = false; break; }
                    }
                }
                boolean hexOk = find.length() >= 2 && find.length() <= 8192
                        && find.length() % 2 == 0
                        && find.length() == replace.length()
                        && find.matches("[0-9a-f]+")
                        && replace.matches("[0-9a-f]+");
                if (!entryOk || !hexOk) {
                    parsed.warnings.add("Hex replacement for \""
                            + (entry.isEmpty() ? "(no entry)" : entry)
                            + "\" was invalid (entry path, or find/replace "
                            + "not same-length hex) and was skipped.");
                    continue;
                }
                if (entry != null && entry.length() > 512) {
                    parsed.warnings.add("Hex replacement entry pattern "
                            + "is too long (max 512 chars) and was skipped.");
                    continue;
                }
                if (find != null && find.replaceAll("\\s+", "").length() > 8192) {
                    parsed.warnings.add("Hex replacement find value is "
                            + "too long (max 4096 bytes) and was skipped.");
                    continue;
                }
                opts.hexReplacements.add(new String[]{entry, find, replace});
            }
        }
        // Preset safety net: the engine ignores the preset name, so
        // if the UI named a preset but forgot to translate a field,
        // apply the preset default for fields that were not sent
        // explicitly. Explicit choices always win, so stored
        // records (which carry the translated fields) are unchanged.
        Set<String> explicit = parsed.explicitKeys;
        switch (opts.preset) {
            case "safe":
                if (!explicit.contains("nativeHooksMode")) {
                    opts.nativeHooksMode = "full";
                }
                break;
            case "minimal":
                if (!explicit.contains("nativeHooksMode")) {
                    opts.nativeHooksMode = "essential";
                }
                if (!explicit.contains("disableBootReceivers")) {
                    opts.disableBootReceivers = true;
                }
                break;
            case "privacy":
                if (!explicit.contains("nativeHooksMode")) {
                    opts.nativeHooksMode = "essential";
                }
                if (!explicit.contains("disableBootReceivers")) {
                    opts.disableBootReceivers = true;
                }
                if (!explicit.contains("allowBackup")) opts.allowBackup = false;
                if (!explicit.contains("usesCleartextTraffic")) {
                    opts.usesCleartextTraffic = false;
                }
                if (!explicit.contains("debuggable")) opts.debuggable = false;
                break;
            default:
                break;
        }
        return parsed;
    }

    private static Boolean optBool(JSONObject o, String key) {
        return (o.has(key) && !o.isNull(key)) ? o.optBoolean(key) : null;
    }

    /** All installed package names (for echo auto-numbering). */
    @JavascriptInterface
    public void installedPackageNames(String callbackId) {
        startBridgeThread("echo-bridge", () -> {
            try {
                PackageManager pm = activity.getPackageManager();
                JSONArray names = new JSONArray();
                for (PackageInfo info : pm.getInstalledPackages(0)) {
                    names.put(info.packageName);
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("packages", names);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Failed to read packages: " + errMsg(e)));
            }
        });
    }

    /**
     * Installed version lookup for clone-update detection.
     * Input: JSON array of package names. Output: versions object
     * mapping package -> {installed, versionCode, versionName, label}.
     */
    @JavascriptInterface
    public void installedVersions(String callbackId, String packagesJson) {
        startBridgeThread("echo-versions", () -> {
            try {
                PackageManager pm = activity.getPackageManager();
                JSONArray wanted = new JSONArray(packagesJson == null ? "[]" : packagesJson);
                if (wanted.length() > 500) {
                    throw new Exception("too many packages to check");
                }
                JSONObject versions = new JSONObject();
                for (int i = 0; i < wanted.length(); i++) {
                    String pkg = wanted.optString(i, "");
                    JSONObject v = new JSONObject();
                    try {
                        if (!isValidPackage(pkg)) {
                            v.put("installed", false);
                            v.put("error", "invalid package name");
                        } else {
                            PackageInfo info = pm.getPackageInfo(pkg, 0);
                            v.put("installed", true);
                            // Long version incl. versionCodeMajor;
                            // compare against sourceVersionCode from
                            // pick/select/create (also long).
                            long vc = versionCodeOf(info);
                            v.put("versionCode", vc);
                            v.put("versionCodeLong", String.valueOf(vc));
                            // Install timestamps let the UI prove a
                            // single-APK installer was confirmed even
                            // when a versionCode override makes the
                            // version itself ambiguous.
                            v.put("lastUpdateTime", info.lastUpdateTime);
                            v.put("firstInstallTime", info.firstInstallTime);
                            v.put("versionName", info.versionName == null ? "" : info.versionName);
                            CharSequence label = info.applicationInfo == null ? null
                                    : pm.getApplicationLabel(info.applicationInfo);
                            v.put("label", label == null ? pkg : label.toString());
                        }
                    } catch (PackageManager.NameNotFoundException e) {
                        v.put("installed", false);
                    } catch (Throwable e) {
                        // Per-item failure: other packages still report.
                        v.put("installed", false);
                        v.put("error", errMsg(e));
                    }
                    if (!pkg.isEmpty()) versions.put(pkg, v);
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("versions", versions);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Failed to check versions: " + errMsg(e)));
            }
        });
    }

    /** JS signals startup preload finished; dismiss native splash. */
    @JavascriptInterface
    public void startupSplashDone() {
        activity.runOnUiThread(() -> {
            if (activity instanceof MainActivity) {
                ((MainActivity) activity).dismissNativeSplash();
            }
        });
    }

    @JavascriptInterface
    public boolean canInstall() {
        try {
            if (Build.VERSION.SDK_INT < 26) return true;
            return activity.getPackageManager().canRequestPackageInstalls();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Open the "install unknown apps" settings screen. Guarded for
     * OEM/TV builds where the intent may not exist: falls back to
     * app-details / general settings and never crashes. Returns
     * whether a settings screen was opened.
     */
    @JavascriptInterface
    public boolean openInstallSettings() {
        final AtomicBoolean opened = new AtomicBoolean(false);
        Runnable open = () -> {
            List<Intent> candidates = new ArrayList<>();
            if (Build.VERSION.SDK_INT >= 26) {
                candidates.add(new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())));
            }
            candidates.add(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + activity.getPackageName())));
            candidates.add(new Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS));
            candidates.add(new Intent(Settings.ACTION_SETTINGS));
            for (Intent intent : candidates) {
                try {
                    if (intent.resolveActivity(
                            activity.getPackageManager()) == null) continue;
                    activity.startActivity(intent);
                    opened.set(true);
                    return;
                } catch (Throwable ignored) {
                    // Try the next fallback.
                }
            }
        };
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                open.run();
            } else {
                activity.runOnUiThread(open);
                // Best-effort result for the JS caller; the UI-thread
                // attempt above is what matters on OEM builds.
                opened.set(true);
            }
        } catch (Throwable ignored) {}
        return opened.get();
    }

    /**
     * Open the system installer for one APK file (clone or a
     * verified self-update) via FileProvider, granting read access
     * only to the resolved installer package. Releases the busy
     * guard (busyOp) when the intent is dispatched or fails.
     * persistPending records the clone-install marker reconciled
     * at startup; self-updates skip it (process is replaced).
     */
    private void openApkInstaller(File apkFile, String callbackId,
                                  String busyOp,
                                  boolean persistPending) {
        activity.runOnUiThread(() -> {
            try {
                if (isCancelled(callbackId)) {
                    callback(callbackId, error("Stopped."));
                    releaseBusy(busyOp, callbackId);
                    return;
                }
                File apk = apkFile;
                Uri uri = FileProvider.getUriForFile(activity,
                        activity.getPackageName() + ".fileprovider", apk);
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(uri, "application/vnd.android.package-archive");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_ACTIVITY_NEW_TASK);
                // Grant only to the resolved installer package,
                // revoke the previous grant, and schedule this
                // grant for revocation so it does not live forever.
                String installerPkg = null;
                java.util.Set<String> installerCandidates =
                        new HashSet<>();
                boolean chooser = false;
                try {
                    android.content.pm.ResolveInfo resolved = activity
                            .getPackageManager().resolveActivity(intent, 0);
                    if (resolved != null && resolved.activityInfo != null) {
                        installerPkg = resolved.activityInfo.packageName;
                        String actName = resolved.activityInfo.name;
                        chooser = "android".equals(installerPkg)
                                || (actName != null
                                        && (actName.contains("ResolverActivity")
                                                || actName.contains("ChooserActivity")));
                    }
                    if (chooser || installerPkg == null) {
                        for (android.content.pm.ResolveInfo candidate
                                : activity.getPackageManager()
                                        .queryIntentActivities(intent, 0)) {
                            if (candidate.activityInfo != null) {
                                installerCandidates.add(
                                        candidate.activityInfo.packageName);
                            }
                        }
                    } else {
                        // Resolved installer only: least privilege.
                        installerCandidates.add(installerPkg);
                    }
                } catch (Throwable ignored) {}
                revokeLastApkGrant();
                for (String candidate : installerCandidates) {
                    try {
                        activity.grantUriPermission(candidate, uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Throwable ignored) {}
                }
                lastGrantedApkUri = uri;
                lastGrantedApkPackage = installerPkg;
                final long token = ++grantToken;
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    if (token == grantToken) revokeLastApkGrant();
                }, 30L * 60 * 1000);
                // Persistent pending state: process death while
                // awaiting the user is reconciled at startup.
                if (persistPending) {
                    try {
                        CloneEngine.Metadata meta =
                                CloneEngine.readMetadata(apk);
                        persistPendingOp("install-single",
                                installPendingDetail(meta.packageName,
                                        meta.versionCodeLong,
                                        meta.versionName, -1));
                    } catch (Throwable ignored) {}
                }
                progress(callbackId, 95, "Opening installer…");
                activity.startActivity(intent);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("installerOpened", true);
                o.put("installed", false);
                o.put("confirmed", false);
                o.put("message", "Installer opened. Confirm the "
                        + "installation in the system installer.");
                callback(callbackId, o);
            } catch (Throwable e) {
                // Installer never opened: revoke the URI grant
                // and clear install-pending immediately instead
                // of leaving both to expire.
                grantToken++;
                revokeLastApkGrant();
                if (persistPending) clearPendingOp("install-single");
                callback(callbackId, error("Failed to open installer: " + errMsg(e)));
            } finally {
                releaseBusy(busyOp, callbackId);
            }
        });
    }

    /**
     * Install one clone APK, or a base+split set in a single
     * PackageInstaller session when pathOrJson is a JSON array of
     * paths (stage 12). Session installs report only after the
     * system confirms success/failure (or a timeout). Single APKs
     * keep the classic ACTION_VIEW flow: ok:true there means the
     * installer was opened (installerOpened:true, installed:false),
     * not that installation finished.
     * Only EchoApp-managed clone APKs (files/clones) may be installed.
     */
    @JavascriptInterface
    public void installClone(String callbackId, String pathOrJson) {
        List<String> rawPaths = new ArrayList<>();
        try {
            if (pathOrJson != null && pathOrJson.trim().startsWith("[")) {
                JSONArray arr = new JSONArray(pathOrJson);
                if (arr.length() > 64) {
                    callback(callbackId, error("Too many APK parts to install."));
                    return;
                }
                for (int i = 0; i < arr.length(); i++) {
                    rawPaths.add(arr.optString(i, ""));
                }
            } else if (pathOrJson != null) {
                rawPaths.add(pathOrJson);
            }
        } catch (Throwable e) {
            callback(callbackId, error("Bad install path list."));
            return;
        }
        if (rawPaths.isEmpty()) {
            callback(callbackId, error("Clone file not found."));
            return;
        }
        List<File> files = new ArrayList<>();
        try {
            Set<String> seen = new HashSet<>();
            for (String raw : rawPaths) {
                File file = managedCloneFile(raw);
                if (!seen.add(file.getCanonicalPath())) {
                    throw new Exception("The same clone APK part was "
                            + "listed twice; refusing to install a "
                            + "deduplicated set silently.");
                }
                files.add(file);
            }
            // Pre-install split-set validation (package/version/
            // signer/unique split names, base first).
            List<File> ordered = validateSplitSet(files).parts;
            files.clear();
            files.addAll(ordered);
        } catch (Throwable e) {
            callback(callbackId, error(errMsg(e)));
            return;
        }
        if (!canInstall()) {
            openInstallSettings();
            callback(callbackId, error(
                    "Install permission not granted yet. Allow it for EchoApp, then try again."));
            return;
        }
        if (!claimBusy("install", callbackId)) return;
        if (files.size() == 1) {
            openApkInstaller(files.get(0), callbackId, "install", true);
            return;
        }
        installViaSession(files, callbackId, "install", true, 0, 90);
    }

    /**
     * Install APK file(s) in one PackageInstaller session and
     * settle only on the system's final result (or timeout/stop):
     * confirmation-launch failure, user cancellation and install
     * failure all return a clear error instead of hanging the
     * overlay. Caller must already hold the busy guard (busyOp);
     * this releases it when the session settles. pctBase/pctSpan
     * map the write progress into the caller's overall progress.
     */
    private void installViaSession(List<File> files, String callbackId,
                                   String busyOp, boolean persistPending,
                                   int pctBase, int pctSpan) {
        // PackageInstaller session install (split clones + self-update).
        startBridgeThread("echo-install", () -> {
            PackageInstaller.Session session = null;
            int sessionId = -1;
            boolean committed = false;
            AtomicBoolean finished = new AtomicBoolean(false);
            Handler timeoutHandler = new Handler(Looper.getMainLooper());
            try {
                InstallResultReceiver.cleanupStale(INSTALL_TIMEOUT_MS);
                throwIfCancelled(callbackId);
                PackageInstaller installer =
                        activity.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                long total = 0;
                for (File file : files) total += file.length();
                params.setSize(total);
                try {
                    CloneEngine.Metadata installMeta =
                            CloneEngine.readMetadata(files.get(0));
                    if (installMeta.packageName != null) {
                        params.setAppPackageName(installMeta.packageName);
                    }
                    if (installMeta.label != null) {
                        params.setAppLabel(installMeta.label);
                    }
                } catch (Throwable ignored) {}
                if (Build.VERSION.SDK_INT >= 31) {
                    params.setRequireUserAction(
                            PackageInstaller.SessionParams
                                    .USER_ACTION_REQUIRED);
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    params.setInstallReason(
                            PackageManager.INSTALL_REASON_USER);
                }
                sessionId = installer.createSession(params);
                if (persistPending) {
                    try {
                        CloneEngine.Metadata meta =
                                CloneEngine.readMetadata(files.get(0));
                        persistPendingOp("install-session",
                                installPendingDetail(meta.packageName,
                                        meta.versionCodeLong,
                                        meta.versionName, sessionId));
                    } catch (Throwable ignored) {}
                }
                session = installer.openSession(sessionId);
                final long installTotal = Math.max(1, total);
                final long[] writtenSoFar = {0};
                progress(callbackId, pctBase + 2, "Preparing install…");
                for (int i = 0; i < files.size(); i++) {
                    File apk = files.get(i);
                    // Unique session entry names: parts sharing a
                    // basename must not overwrite each other.
                    String entryName = "part" + i + "-"
                            + apk.getName().replaceAll("[^A-Za-z0-9._-]", "_");
                    try (OutputStream out = session.openWrite(
                                 entryName, 0, apk.length());
                         InputStream in = new FileInputStream(apk)) {
                        final long baseWritten = writtenSoFar[0];
                        copyStream(in, out, apk.length(), "clone APK part",
                                done -> progress(callbackId,
                                        pctBase + (int) ((baseWritten + done)
                                                * pctSpan / installTotal),
                                        "Preparing install…"));
                        writtenSoFar[0] += apk.length();
                        session.fsync(out);
                    }
                }
                final int sid = sessionId;
                Runnable timeout = () -> {
                    if (!finished.compareAndSet(false, true)) return;
                    boolean awaitingUser =
                            InstallResultReceiver.isConfirmLaunched(sid);
                    if (!awaitingUser) {
                        InstallResultReceiver.unregister(sid);
                    }
                    if (awaitingUser) {
                        // Confirmation is on screen: do not abandon
                        // the session silently under the user.
                        callback(callbackId, error("Install is "
                                + "still waiting for your confirmation "
                                + "in the system installer, so EchoApp "
                                + "stopped waiting but did NOT abandon "
                                + "the install. Confirm or cancel it "
                                + "there, then check the Cloned list."));
                    } else {
                        try {
                            activity.getPackageManager().getPackageInstaller()
                                    .abandonSession(sid);
                        } catch (Throwable ignored) {}
                        if (persistPending) clearPendingOp("install-session");
                        callback(callbackId, error("Install timed out "
                                + "waiting for the system installer. The "
                                + "clone may not be installed; check and retry."));
                    }
                    releaseBusy(busyOp, callbackId);
                };
                InstallResultReceiver.registerProgress(sessionId,
                        () -> progress(callbackId, 98,
                                "Confirm install in the installer."));
                InstallResultReceiver.register(sessionId, (ok, msg) -> {
                    if (!finished.compareAndSet(false, true)) {
                        // Timeout already settled the UI callback
                        // while confirmation was on screen; the
                        // final result still clears install-pending.
                        if (persistPending) clearPendingOp("install-session");
                        return;
                    }
                    timeoutHandler.removeCallbacks(timeout);
                    try {
                        if (ok) {
                            JSONObject o = new JSONObject();
                            o.put("ok", true);
                            o.put("installed", true);
                            o.put("confirmed", true);
                            o.put("installerOpened", true);
                            o.put("parts", files.size());
                            callback(callbackId, o);
                        } else {
                            callback(callbackId, error(msg));
                        }
                    } catch (Throwable e) {
                        callback(callbackId, error(errMsg(e)));
                    } finally {
                        if (persistPending) clearPendingOp("install-session");
                        releaseBusy(busyOp, callbackId);
                    }
                });
                timeoutHandler.postDelayed(timeout, INSTALL_TIMEOUT_MS);
                // Stop button while waiting: abandon the session
                // and settle now instead of waiting for timeout.
                cancelHooks.put(callbackId, () -> {
                    if (!finished.compareAndSet(false, true)) return;
                    timeoutHandler.removeCallbacks(timeout);
                    InstallResultReceiver.unregister(sid);
                    try {
                        activity.getPackageManager()
                                .getPackageInstaller()
                                .abandonSession(sid);
                    } catch (Throwable ignored) {}
                    if (persistPending) clearPendingOp("install-session");
                    callback(callbackId, error("Stopped."));
                    releaseBusy(busyOp, callbackId);
                });
                Intent resultIntent = new Intent(InstallResultReceiver.ACTION);
                resultIntent.setPackage(activity.getPackageName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                PendingIntent pending = PendingIntent.getBroadcast(
                        activity, sessionId, resultIntent, flags);
                throwIfCancelled(callbackId);
                if (!isBusyCurrent(busyOp, callbackId)) {
                    throw new Exception("install was superseded "
                            + "before commit");
                }
                progress(callbackId, 95,
                        "Opening installer… Confirm install.");
                session.commit(pending.getIntentSender());
                committed = true;
                try { session.close(); } catch (Throwable ignored) {}
                session = null;
                // Callback/timeout above settles the promise and
                // releases the busy guard.
            } catch (Throwable e) {
                timeoutHandler.removeCallbacksAndMessages(null);
                if (sessionId >= 0) InstallResultReceiver.unregister(sessionId);
                if (session != null) {
                    try {
                        if (!committed) session.abandon();
                    } catch (Throwable ignored) {}
                    try { session.close(); } catch (Throwable ignored) {}
                } else if (sessionId >= 0 && !committed) {
                    try {
                        activity.getPackageManager().getPackageInstaller()
                                .abandonSession(sessionId);
                    } catch (Throwable ignored) {}
                }
                if (finished.compareAndSet(false, true)) {
                    callback(callbackId, error("Failed to start install: "
                            + errMsg(e)));
                    releaseBusy(busyOp, callbackId);
                }
            }
        });
    }

    private void revokeLastApkGrant() {
        try {
            if (lastGrantedApkUri != null) {
                activity.revokeUriPermission(lastGrantedApkUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
        } catch (Throwable ignored) {}
        lastGrantedApkUri = null;
        lastGrantedApkPackage = null;
    }

    // --- Signing key management (stage 13 exportable key) ---
    // Default since 0.27.19: embedded EchoApp shared key (same on
    // every install; user decision, like App Cloner's shared key).
    // A personal key imported via Full backup overrides it until
    // reset. Legacy: AndroidKeyStore device key; exportable
    // software key stored
    // AES-GCM-encrypted at rest; switching keys means new clones get a
    // different signature and cannot update clones made with the old
    // key. The UI warns about this before switching.

    private SharedPreferences keyPrefs() {
        return activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * Active signing mode: "shared" (default since 0.27.19, the
     * embedded EchoApp shared key, same on every install),
     * "software" (a personal key the user explicitly imported;
     * overrides the shared key until reset via useSharedKey), or
     * legacy "device" (only if explicitly switched back).
     * First run of 0.27.19 migrates existing installs to shared
     * once; old clones keep their old signature and must be
     * recreated or updated with their imported old key.
     */
    private String keyMode() {
        SharedPreferences prefs = keyPrefs();
        if (!prefs.getBoolean("sharedDefaultApplied", false)) {
            prefs.edit().putString(PREF_MODE, "shared")
                    .putBoolean("sharedDefaultApplied", true)
                    .remove("keyWarning").commit();
            lastKeyWarning = null;
            cachedHolder = null;
            cachedMode = null;
        }
        return prefs.getString(PREF_MODE, "shared");
    }

    private void setKeyWarning(String warning) {
        lastKeyWarning = warning;
        try {
            if (warning == null) {
                keyPrefs().edit().remove("keyWarning").commit();
            } else {
                keyPrefs().edit().putString("keyWarning", warning).commit();
            }
        } catch (Throwable ignored) {}
    }

    /** Caller must hold keyLock. Mode+cache change as one unit.
     *  Returns false when the mode commit failed; cache is then
     *  left matching the persisted (old) mode. */
    private boolean setKeyModeLocked(String mode) {
        boolean committed = keyPrefs().edit()
                .putString(PREF_MODE, mode).commit();
        if (!committed) {
            setKeyWarning("The signing-key mode change could not be "
                    + "saved permanently, so it was not applied. "
                    + "Check storage and try again.");
            return false;
        }
        cachedHolder = null;
        cachedMode = null;
        return true;
    }

    private boolean setKeyMode(String mode) {
        synchronized (keyLock) {
            return setKeyModeLocked(mode);
        }
    }

    private File softwareKeyFile() {
        File dir = new File(activity.getFilesDir(), "signing");
        dir.mkdirs();
        return new File(dir, "exportable-key.p12.enc");
    }

    private File softwareKeyFilePath() {
        return new File(new File(activity.getFilesDir(), "signing"),
                "exportable-key.p12.enc");
    }

    private String deviceKeyAlias() {
        return keyPrefs().getString("deviceAlias", KEY_ALIAS);
    }

    private SecretKey wrapKey() throws Exception {
        return wrapKey(true);
    }

    private SecretKey wrapKey(boolean create) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(WRAP_ALIAS)) {
            return (SecretKey) ks.getKey(WRAP_ALIAS, null);
        }
        if (!create) {
            throw new Exception("Key wrap key is missing; the stored "
                    + "exportable key cannot be decrypted on this "
                    + "device (it was not quarantined).");
        }
        KeyGenerator gen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(WRAP_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    /** Stored exportable key was corrupt and has been quarantined. */
    private static final class CorruptKeyException extends Exception {
        CorruptKeyException(String message) { super(message); }
    }

    /**
     * Key/cert must be a matching, currently-valid pair. Verified by
     * a sign/verify round-trip (never logs key material).
     */
    private static void validateHolder(SigningKeyFile.Holder holder)
            throws Exception {
        if (holder == null || holder.key == null || holder.cert == null) {
            throw new Exception("Signing key or certificate is missing.");
        }
        try {
            holder.cert.checkValidity();
        } catch (CertificateExpiredException e) {
            // Distinct from corruption: the key file is intact, its
            // certificate has simply expired. Callers must not
            // quarantine it as corrupt or silently replace it.
            throw new Exception("Signing certificate has EXPIRED ("
                    + holder.cert.getNotAfter() + "). The key file is "
                    + "not corrupt, but clones signed with it may be "
                    + "rejected. Import a valid key or create a new "
                    + "exportable key (different signature).");
        } catch (CertificateNotYetValidException e) {
            throw new Exception("Signing certificate is not yet valid ("
                    + holder.cert.getNotBefore() + "). Check the device "
                    + "date/time, or import a valid key.");
        } catch (Throwable e) {
            throw new Exception("Signing certificate validity could not "
                    + "be checked: " + errMsg(e));
        }
        String alg = holder.key.getAlgorithm();
        String sigAlg = "RSA".equals(alg) ? "SHA256withRSA"
                : "EC".equals(alg) ? "SHA256withECDSA" : null;
        if (sigAlg == null) {
            throw new Exception("Unsupported signing key algorithm: "
                    + alg + ". EchoApp needs an RSA (2048-bit or "
                    + "larger) or EC key.");
        }
        if ("RSA".equals(alg) && holder.key instanceof RSAPrivateKey) {
            int bits = ((RSAPrivateKey) holder.key).getModulus().bitLength();
            if (bits < 2048) {
                throw new Exception("RSA signing key is too weak ("
                        + bits + " bits; at least 2048 required). "
                        + "Import or create a stronger key.");
            }
        }
        if ("EC".equals(alg) && holder.key instanceof ECPrivateKey) {
            try {
                int bits = ((ECPrivateKey) holder.key).getParams()
                        .getCurve().getField().getFieldSize();
                if (bits < 224) {
                    throw new Exception("EC signing key is too weak ("
                            + bits + "-bit field; at least 224 required). "
                            + "Import or create a stronger key.");
                }
            } catch (Exception e) {
                throw e;
            } catch (Throwable ignored) {
                // Curve params unavailable (e.g. KeyStore key): the
                // sign/verify round-trip below still validates it.
            }
        }
        String certAlg = holder.cert.getPublicKey() == null ? null
                : holder.cert.getPublicKey().getAlgorithm();
        if (certAlg != null && !certAlg.equals(alg)) {
            throw new Exception("Signing key (" + alg
                    + ") and certificate (" + certAlg + ") do not match.");
        }
        byte[] probe = "echoapp-key-check".getBytes("UTF-8");
        Signature signer = Signature.getInstance(sigAlg);
        signer.initSign(holder.key);
        signer.update(probe);
        byte[] signature = signer.sign();
        Signature verifier = Signature.getInstance(sigAlg);
        verifier.initVerify(holder.cert);
        verifier.update(probe);
        if (!verifier.verify(signature)) {
            throw new Exception("Signing key and certificate do not match.");
        }
    }

    /**
     * Atomic save: write+fsync a temp file in the same directory,
     * then rename over the target. A crash mid-save leaves either
     * the old key or the new key, never a truncated one.
     */
    private void saveSoftwareHolder(SigningKeyFile.Holder holder) throws Exception {
        validateHolder(holder);
        synchronized (keyLock) {
            char[] pw = INTERNAL_PW.clone();
            byte[] p12;
            try {
                p12 = SigningKeyFile.toPkcs12(holder, pw);
            } finally {
                Arrays.fill(pw, '\0');
            }
            byte[] encrypted;
            byte[] iv;
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, wrapKey());
                iv = cipher.getIV();
                encrypted = cipher.doFinal(p12);
            } finally {
                Arrays.fill(p12, (byte) 0);
            }
            File target = softwareKeyFile();
            File tmp = new File(target.getParentFile(),
                    target.getName() + ".tmp-" + UUID.randomUUID());
            try {
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(iv.length);
                    out.write(iv);
                    out.write(encrypted);
                    out.flush();
                    out.getFD().sync();
                }
                moveFileReplace(tmp, target);
            } finally {
                Arrays.fill(encrypted, (byte) 0);
                deleteQuietly(tmp);
            }
        }
    }

    /**
     * Load the exportable key. A corrupt file (bad length/IV, GCM
     * tag failure, unparseable PKCS12) is quarantined aside instead
     * of permanently locking exportable mode, and a clear
     * CorruptKeyException is thrown. KeyStore/wrap-key failures do
     * NOT quarantine (the file may still be fine).
     */
    private SigningKeyFile.Holder loadSoftwareHolder() throws Exception {
        return loadSoftwareHolder(false);
    }

    /** readOnly: no directory creation, no wrap-key generation,
     *  no quarantine, no persisted warning. */
    private SigningKeyFile.Holder loadSoftwareHolder(boolean readOnly)
            throws Exception {
        synchronized (keyLock) {
            File file = readOnly ? softwareKeyFilePath()
                    : softwareKeyFile();
            if (!file.exists()) return null;
            if (file.length() <= 0 || file.length() > MAX_KEY_BYTES) {
                throw corruptKey(file, readOnly);
            }
            byte[] all;
            try (InputStream in = new FileInputStream(file)) {
                all = readCapped(in, MAX_KEY_BYTES, "signing key file");
            }
            if (all.length < 2) throw corruptKey(file, readOnly);
            int ivLen = all[0] & 0xff;
            if (ivLen < 12 || ivLen > 32 || all.length <= 1 + ivLen + 16) {
                Arrays.fill(all, (byte) 0);
                throw corruptKey(file, readOnly);
            }
            byte[] iv = Arrays.copyOfRange(all, 1, 1 + ivLen);
            byte[] encrypted = Arrays.copyOfRange(all, 1 + ivLen, all.length);
            Arrays.fill(all, (byte) 0);
            SecretKey wrap = wrapKey(!readOnly);
            byte[] p12;
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, wrap,
                        new GCMParameterSpec(128, iv));
                p12 = cipher.doFinal(encrypted);
            } catch (javax.crypto.BadPaddingException
                     | javax.crypto.IllegalBlockSizeException e) {
                throw corruptKey(file, readOnly);
            } finally {
                Arrays.fill(encrypted, (byte) 0);
            }
            char[] pw = INTERNAL_PW.clone();
            SigningKeyFile.Holder holder;
            try {
                holder = SigningKeyFile.fromPkcs12(p12, pw);
            } catch (Throwable e) {
                throw corruptKey(file, readOnly);
            } finally {
                Arrays.fill(pw, '\0');
                Arrays.fill(p12, (byte) 0);
            }
            // Expired/weak/unsupported/mismatched keys are reported
            // as themselves, NOT quarantined as corrupt: the file is
            // intact and the user may still need it (e.g. to export
            // or to understand why old clones cannot update).
            validateHolder(holder);
            return holder;
        }
    }

    private CorruptKeyException corruptKey(File file, boolean readOnly) {
        if (readOnly) {
            return new CorruptKeyException("The stored exportable "
                    + "signing key appears corrupt (not quarantined "
                    + "by this read-only check).");
        }
        return quarantineCorruptKey(file);
    }

    /** Caller must hold keyLock. */
    private CorruptKeyException quarantineCorruptKey(File file) {
        String quarantined = null;
        try {
            File dest = new File(file.getParentFile(), file.getName()
                    + ".corrupt-" + System.currentTimeMillis()
                    + "-" + UUID.randomUUID());
            if (file.renameTo(dest)) {
                quarantined = dest.getName();
            } else {
                copyFile(file, dest, MAX_KEY_BYTES);
                if (file.delete()) quarantined = dest.getName();
                else deleteQuietly(dest);
            }
        } catch (Throwable ignored) {}
        cachedHolder = null;
        cachedMode = null;
        setKeyWarning("The stored exportable signing key was corrupt "
                + (quarantined == null
                        ? "and could NOT be quarantined (the corrupt "
                                + "file is still in place)"
                        : "and has been quarantined as " + quarantined)
                + ". Import your exported key again, or create a new "
                + "exportable key (new clones will have a different "
                + "signature).");
        return new CorruptKeyException(lastKeyWarning);
    }

    /** Atomic key install: unique fsynced backup, save, mode;
     *  restore previous key/mode on failure. Returns backup name. */
    private String installSoftwareHolder(SigningKeyFile.Holder holder)
            throws Exception {
        validateHolder(holder);
        synchronized (keyLock) {
            String previousMode = keyMode();
            File existingKey = softwareKeyFile();
            String backupName = null;
            File backup = null;
            if (existingKey.isFile()) {
                backup = new File(existingKey.getParentFile(),
                        existingKey.getName() + ".backup-"
                                + System.currentTimeMillis() + "-"
                                + UUID.randomUUID());
                if (backup.exists()) {
                    throw new Exception("key backup name collision");
                }
                atomicWrite(backup, java.nio.file.Files.readAllBytes(
                        existingKey.toPath()));
                try (FileOutputStream out = new FileOutputStream(
                        existingKey.getParentFile(), true)) {
                    out.getFD().sync();
                } catch (Throwable ignored) {}
                backupName = backup.getName();
            }
            try {
                saveSoftwareHolder(holder);
                if (!keyPrefs().edit().putString(PREF_MODE, "software")
                        .commit()) {
                    throw new Exception("signing-key mode could not "
                            + "be saved");
                }
                cachedHolder = holder;
                cachedMode = "software";
            } catch (Throwable e) {
                // Restore previous key file + mode.
                try {
                    // Atomic restore: never truncate the live key
                    // file before the backup bytes are safely in
                    // a same-directory temp (atomicWrite renames).
                    if (backup != null && backup.isFile()) {
                        atomicWrite(existingKey,
                                java.nio.file.Files.readAllBytes(
                                        backup.toPath()));
                    } else if (backup == null) {
                        deleteQuietly(existingKey);
                    }
                    if (!keyPrefs().edit()
                            .putString(PREF_MODE, previousMode).commit()) {
                        setKeyWarning("Restoring the previous signing-"
                                + "key mode failed; check Settings "
                                + "before cloning.");
                    }
                    cachedHolder = null;
                    cachedMode = null;
                } catch (Throwable restoreError) {
                    setKeyWarning("Installing the new signing key "
                            + "failed and restoring the previous key "
                            + "also failed (" + errMsg(restoreError)
                            + "). The backup file "
                            + (backupName == null ? "is unavailable"
                                    : backupName)
                            + " was kept; do not clone until the key "
                            + "is checked in Settings.");
                }
                if (e instanceof Exception) throw (Exception) e;
                throw new Exception(errMsg(e));
            }
            return backupName;
        }
    }

    private SigningKeyFile.Holder ensureSoftwareHolder() throws Exception {
        synchronized (keyLock) {
            SigningKeyFile.Holder holder;
            try {
                holder = loadSoftwareHolder();
            } catch (CorruptKeyException e) {
                // Explicit "use exportable key" after quarantine:
                // create a fresh key and surface the warning.
                holder = SigningKeyFile.generate();
                saveSoftwareHolder(holder);
                setKeyWarning((lastKeyWarning == null ? "" : lastKeyWarning)
                        + " A NEW exportable key was created.");
                return holder;
            }
            if (holder == null) {
                holder = SigningKeyFile.generate();
                saveSoftwareHolder(holder);
            }
            return holder;
        }
    }

    /**
     * The active key+cert as one atomic snapshot. Callers must use
     * the returned holder pair, never fetch key and cert separately.
     */
    private SigningKeyFile.Holder activeHolder() throws Exception {
        synchronized (keyLock) {
            String mode = keyMode();
            if (cachedHolder != null && mode.equals(cachedMode)
                    && SigningKeyFile.isCurrentlyValid(cachedHolder.cert)) {
                return cachedHolder;
            }
            cachedHolder = null;
            cachedMode = null;
            SigningKeyFile.Holder holder;
            if ("shared".equals(mode)) {
                // Embedded shared key: identical on every install,
                // so clones update after reinstall, offline.
                holder = SharedKey.holder();
            } else if ("software".equals(mode)) {
                // No silent generation/replacement: a missing,
                // corrupt or expired exportable key fails with a
                // clear, persisted warning. The user explicitly
                // creates/imports a key in Settings (different
                // signature, so this must be their choice).
                holder = loadSoftwareHolder();
                if (holder == null) {
                    setKeyWarning("No exportable signing key exists. "
                            + "Create or import one in Settings "
                            + "before cloning.");
                    throw new Exception(lastKeyWarning);
                }
            } else {
                try {
                    ensureKey();
                } catch (ExpiredKeyException e) {
                    // This phone's AndroidKeyStore cannot encode
                    // a post-2049 date; use our own GeneralizedTime
                    // software certificate (2077) instead.
                    holder = ensureSoftwareHolder();
                    if (!setKeyModeLocked("software")) {
                        throw new Exception(lastKeyWarning);
                    }
                    cachedHolder = holder;
                    cachedMode = "software";
                    setKeyWarning(e.getMessage());
                    return holder;
                }
                KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
                ks.load(null);
                holder = new SigningKeyFile.Holder(
                        (PrivateKey) ks.getKey(deviceKeyAlias(), null),
                        (X509Certificate) ks.getCertificate(
                                deviceKeyAlias()));
            }
            validateHolder(holder);
            cachedHolder = holder;
            cachedMode = mode;
            return holder;
        }
    }

    private static String shortFingerprint(X509Certificate cert) {
        try {
            String fp = SigningKeyFile.fingerprint(cert);
            return fp.length() > 23 ? fp.substring(0, 23) + "..." : fp;
        } catch (Throwable e) {
            return "unknown";
        }
    }

    /**
     * Read-only key info: never generates, replaces or quarantines
     * a key as a side effect of looking. Generation happens only
     * via the explicit useExportableKey / first device-key clone.
     */
    private JSONObject signingKeyInfoJson() throws Exception {
        JSONObject o = new JSONObject();
        String mode = keyMode();
        o.put("mode", mode);
        o.put("minExportPasswordLength", MIN_EXPORT_PASSWORD);
        o.put("fingerprint", "");
        // Truly read-only exportable check, whatever the mode.
        SigningKeyFile.Holder exportable = null;
        String exportableError = null;
        try {
            synchronized (keyLock) {
                exportable = loadSoftwareHolder(true);
            }
        } catch (Throwable e) {
            exportableError = errMsg(e);
        }
        o.put("hasExportableKey", exportable != null);
        o.put("exportableKeyCorrupt", exportableError != null);
        if (exportableError != null) {
            o.put("exportableKeyError", exportableError);
        }
        if (exportable != null) {
            o.put("exportableFingerprint",
                    SigningKeyFile.fingerprint(exportable.cert));
        }
        try {
            o.put("sharedFingerprint", SigningKeyFile.fingerprint(
                    SharedKey.holder().cert));
            if ("shared".equals(mode)) {
                o.put("fingerprint", SigningKeyFile.fingerprint(
                        SharedKey.holder().cert));
            } else if ("software".equals(mode)) {
                if (exportable != null) {
                    o.put("fingerprint", SigningKeyFile.fingerprint(
                            exportable.cert));
                } else {
                    o.put("keyError", exportableError != null
                            ? exportableError
                            : "No exportable key yet. Tap \"Use "
                                    + "exportable key\" to create "
                                    + "one explicitly.");
                }
            } else {
                KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
                ks.load(null);
                String alias = deviceKeyAlias();
                if (!ks.containsAlias(alias)) {
                    o.put("keyError", "No device key yet; it is created "
                            + "on your first clone (or switch to the "
                            + "exportable key).");
                } else {
                    java.security.cert.Certificate cert =
                            ks.getCertificate(alias);
                    if (cert instanceof X509Certificate) {
                        X509Certificate x = (X509Certificate) cert;
                        o.put("fingerprint",
                                SigningKeyFile.fingerprint(x));
                        if (!SigningKeyFile.isCurrentlyValid(x)) {
                            o.put("keyError", "The device signing "
                                    + "certificate is expired/not yet "
                                    + "valid; it will be replaced only "
                                    + "when you create a clone or switch "
                                    + "keys, with a warning.");
                        }
                    }
                }
            }
        } catch (Throwable e) {
            o.put("keyError", errMsg(e));
        }
        if (lastKeyWarning != null) o.put("keyWarning", lastKeyWarning);
        return o;
    }

    @JavascriptInterface
    public void signingKeyInfo(String callbackId) {
        startBridgeThread("echo-bridge", () -> {
            try {
                JSONObject o = signingKeyInfoJson();
                o.put("ok", true);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Failed to read signing key: " + errMsg(e)));
            }
        });
    }

    @JavascriptInterface
    public void useExportableKey(String callbackId) {
        startBridgeThread("echo-key-switch", () -> {
            if (!claimBusy("key", callbackId)) return;
            try {
                SigningKeyFile.Holder holder = ensureSoftwareHolder();
                synchronized (keyLock) {
                    if (!setKeyModeLocked("software")) {
                        throw new Exception(lastKeyWarning);
                    }
                    cachedHolder = holder;
                    cachedMode = "software";
                }
                JSONObject o = signingKeyInfoJson();
                o.put("ok", true);
                o.put("message", "Exportable key is now used for new clones. "
                        + "Clones made with the device key cannot be updated by new clones "
                        + "(different signature) - recreate them, or switch back.");
                if (lastKeyWarning != null) {
                    o.put("message", o.optString("message") + " " + lastKeyWarning);
                }
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Failed to create exportable key: " + errMsg(e)));
            } finally {
                releaseBusy("key", callbackId);
            }
        });
    }

    @JavascriptInterface
    public void useDeviceKey(String callbackId) {
        startBridgeThread("echo-key-switch", () -> {
            if (!claimBusy("key", callbackId)) return;
            try {
                ensureKey();
                if (!setKeyMode("device")) {
                    throw new Exception(lastKeyWarning);
                }
                JSONObject o = signingKeyInfoJson();
                o.put("ok", true);
                o.put("message", "Device key is now used for new clones. "
                        + "Clones made with the exportable key cannot be updated by new clones.");
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Failed to switch key: " + errMsg(e)));
            } finally {
                releaseBusy("key", callbackId);
            }
        });
    }

    /** Reset signing to the embedded EchoApp shared key. */
    @JavascriptInterface
    public void useSharedKey(String callbackId) {
        startBridgeThread("echo-key-switch", () -> {
            if (!claimBusy("key", callbackId)) return;
            try {
                synchronized (keyLock) {
                    if (!setKeyModeLocked("shared")) {
                        throw new Exception(lastKeyWarning);
                    }
                    cachedHolder = SharedKey.holder();
                    cachedMode = "shared";
                    setKeyWarning(null);
                }
                JSONObject o = signingKeyInfoJson();
                o.put("ok", true);
                o.put("message", "EchoApp shared key is now used for "
                        + "clones. They update after reinstall, "
                        + "with no backup needed.");
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Failed to switch key: " + errMsg(e)));
            } finally {
                releaseBusy("key", callbackId);
            }
        });
    }

    @JavascriptInterface
    public void exportSigningKey(String callbackId, String password) {
        // Stronger minimum for NEW exports. Importing an existing
        // key file with a shorter password still works (below).
        if (password == null || password.length() < MIN_EXPORT_PASSWORD
                || password.length() > 256) {
            callback(callbackId, error("Choose an export password of at least "
                    + MIN_EXPORT_PASSWORD + " characters."));
            return;
        }
        try {
            SigningKeyFile.Holder existing;
            synchronized (keyLock) {
                existing = loadSoftwareHolder();
            }
            if (existing == null) {
                callback(callbackId, error("No personal key to export. "
                        + "The EchoApp shared key needs no backup: "
                        + "it is built into every EchoApp install."));
                return;
            }
            validateHolder(existing);
        } catch (Throwable e) {
            callback(callbackId, error(errMsg(e)));
            return;
        }
        if (!claimPending("key", callbackId, "export-key")) return;
        synchronized (pendingLock) {
            if (callbackId.equals(pendingCallbackFor("key"))) {
                pendingKeyPassword = password.toCharArray();
            }
        }
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            // Some SAF providers reject application/x-pkcs12 for
            // CREATE_DOCUMENT; octet-stream + .p12 title is accepted
            // everywhere and import validates content/password.
            intent.setType("application/octet-stream");
            intent.putExtra(Intent.EXTRA_TITLE, datedName("echoapp-signing-key", ".p12"));
            try {
                activity.startActivityForResult(intent, REQ_EXPORT_KEY);
            } catch (Throwable e) {
                releasePending("key", callbackId); // zeroes password
                callback(callbackId, error("File picker unavailable: " + errMsg(e)));
            }
        });
    }

    @JavascriptInterface
    public void importSigningKey(String callbackId, String password) {
        if (password == null || password.isEmpty() || password.length() > 256) {
            callback(callbackId, error("Enter the password of the key file first."));
            return;
        }
        if (!claimPending("key", callbackId, "import-key")) return;
        synchronized (pendingLock) {
            if (callbackId.equals(pendingCallbackFor("key"))) {
                pendingKeyPassword = password.toCharArray();
            }
        }
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/x-pkcs12", "application/pkcs12", "application/octet-stream"});
            try {
                activity.startActivityForResult(intent, REQ_IMPORT_KEY);
            } catch (Throwable e) {
                releasePending("key", callbackId); // zeroes password
                callback(callbackId, error("File picker unavailable: " + errMsg(e)));
            }
        });
    }

    /** Apply the encrypted key from an imported full backup.
     *  UI confirms overwrite first; previous key file is backed up. */
    @JavascriptInterface
    public void applyImportedBackupKey(String callbackId, String password) {
        startBridgeThread("echo-key-apply", () -> {
            if (!claimBusy("key", callbackId)) return;
            try {
                if (password == null || password.isEmpty()
                        || password.length() > 256) {
                    throw new Exception("Enter the backup key password first.");
                }
                File pending = new File(stateDir(), "pending-backup-key.p12");
                if (!pending.isFile()) {
                    throw new Exception("No imported backup key is waiting.");
                }
                byte[] bytes;
                try (InputStream in = new FileInputStream(pending)) {
                    bytes = readCapped(in, MAX_KEY_BYTES, "backup key");
                }
                SigningKeyFile.Holder holder;
                char[] pw = password.toCharArray();
                try {
                    holder = SigningKeyFile.fromPkcs12(bytes, pw);
                } catch (Throwable e) {
                    throw new Exception("Could not import backup key: "
                            + "wrong password or corrupt key entry.");
                } finally {
                    Arrays.fill(pw, '\0');
                    Arrays.fill(bytes, (byte) 0);
                }
                String backupName = installSoftwareHolder(holder);
                deleteQuietly(pending);
                JSONObject o = signingKeyInfoJson();
                o.put("ok", true);
                o.put("message", "Backup signing key imported and now used "
                        + "for new clones."
                        + (backupName == null ? ""
                                : " Previous key backed up as "
                                        + backupName + "."));
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error(errMsg(e)));
            } finally {
                releaseBusy("key", callbackId);
            }
        });
    }

    /** Export clone records JSON (built by the UI) via SAF (stage 14). */
    @JavascriptInterface
    public void exportRecords(String callbackId, String json) {
        if (json == null || json.isEmpty() || json.length() > MAX_JSON_CHARS) {
            callback(callbackId, error("No clone records to export (or payload too large)."));
            return;
        }
        if (!claimPending("records", callbackId, "export-records")) return;
        synchronized (pendingLock) {
            if (callbackId.equals(pendingCallbackFor("records"))) {
                pendingRecordsJson = json;
            }
        }
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/json");
            intent.putExtra(Intent.EXTRA_TITLE, datedName("echoapp-clone-records", ".json"));
            try {
                activity.startActivityForResult(intent, REQ_EXPORT_RECORDS);
            } catch (Throwable e) {
                releasePending("records", callbackId);
                callback(callbackId, error("File picker unavailable: " + errMsg(e)));
            }
        });
    }

    /** Import clone records JSON via SAF; UI validates and merges. */
    @JavascriptInterface
    public void importRecords(String callbackId) {
        if (!claimPending("records", callbackId, "import-records")) return;
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/json", "text/plain", "application/octet-stream"});
            try {
                activity.startActivityForResult(intent, REQ_IMPORT_RECORDS);
            } catch (Throwable e) {
                releasePending("records", callbackId);
                callback(callbackId, error("File picker unavailable: " + errMsg(e)));
            }
        });
    }

    /**
     * Generic text export via SAF (stage 23, e.g. compatibility rules).
     * Filename is sanitised to a plain file name; content is capped.
     */
    @JavascriptInterface
    public void exportTextFile(String callbackId, String filename, String content) {
        if (content == null || content.isEmpty() || content.length() > MAX_JSON_CHARS) {
            callback(callbackId, error("Nothing to export (or payload too large)."));
            return;
        }
        String name = filename == null ? "echoapp-export.json" : filename.trim();
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            name = "echoapp-export.json";
        }
        if (name.length() > 120) name = name.substring(0, 120);
        if (!claimPending("text", callbackId, "export-text")) return;
        synchronized (pendingLock) {
            if (callbackId.equals(pendingCallbackFor("text"))) {
                pendingTextContent = content;
                pendingTextName = name;
            }
        }
        final String title = name;
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType(title.toLowerCase(Locale.US).endsWith(".json")
                    ? "application/json" : "text/plain");
            intent.putExtra(Intent.EXTRA_TITLE, title);
            try {
                activity.startActivityForResult(intent, REQ_EXPORT_TEXT);
            } catch (Throwable e) {
                releasePending("text", callbackId);
                callback(callbackId, error("File picker unavailable: " + errMsg(e)));
            }
        });
    }

    /** Generic text import via SAF; the UI validates and merges. */
    @JavascriptInterface
    public void importTextFile(String callbackId) {
        if (!claimPending("text", callbackId, "import-text")) return;
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/json", "text/plain", "application/octet-stream"});
            try {
                activity.startActivityForResult(intent, REQ_IMPORT_TEXT);
            } catch (Throwable e) {
                releasePending("text", callbackId);
                callback(callbackId, error("File picker unavailable: " + errMsg(e)));
            }
        });
    }

    /**
     * Export clone bundle (stage 15): records JSON (with device paths,
     * stripped by the bridge) + EchoApp-managed clone APK files in one
     * ZIP. Private clone data and signing key are NOT included.
     */
    @JavascriptInterface
    public void exportCloneBundle(String callbackId, String json) {
        if (json == null || json.isEmpty() || json.length() > MAX_JSON_CHARS) {
            callback(callbackId, error("No clone records to export (or payload too large)."));
            return;
        }
        if (!claimPending("bundle", callbackId, "export-bundle")) return;
        synchronized (pendingLock) {
            if (callbackId.equals(pendingCallbackFor("bundle"))) {
                pendingBundleJson = json;
            }
        }
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/zip");
            intent.putExtra(Intent.EXTRA_TITLE, datedName("echoapp-clone-bundle", ".zip"));
            try {
                activity.startActivityForResult(intent, REQ_EXPORT_BUNDLE);
            } catch (Throwable e) {
                releasePending("bundle", callbackId);
                callback(callbackId, error("File picker unavailable: " + errMsg(e)));
            }
        });
    }

    /** Import clone bundle; UI validates records and merges. */
    @JavascriptInterface
    public void importCloneBundle(String callbackId) {
        if (!claimPending("bundle", callbackId, "import-bundle")) return;
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/zip", "application/x-zip-compressed", "application/octet-stream"});
            try {
                activity.startActivityForResult(intent, REQ_IMPORT_BUNDLE);
            } catch (Throwable e) {
                releasePending("bundle", callbackId);
                callback(callbackId, error("File picker unavailable: " + errMsg(e)));
            }
        });
    }

    /** Sum of uncompressed zip entry sizes, capped; -1 if unknown. */
    private static long bundleExpandedBytes(File bundle) {
        long total = 0;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(bundle)) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> entries =
                    zip.entries();
            while (entries.hasMoreElements()) {
                long size = entries.nextElement().getSize();
                if (size < 0) return -1;
                total += size;
                if (total > 8L * 1024 * 1024 * 1024) return total;
            }
        } catch (Throwable e) {
            return -1;
        }
        return total;
    }

    /** Validate a JS-supplied bundle staging directory. */
    private File bundleStagingDir(String path) throws Exception {
        if (path == null || path.trim().isEmpty()) {
            throw new Exception("Bundle staging directory is missing.");
        }
        File dir = canonicalUnder(clonesDir(), new File(path.trim()));
        if (!dir.getName().startsWith("imported-staging-")
                || dir.getParentFile() == null
                || !dir.getParentFile().getCanonicalPath()
                        .equals(clonesDir().getCanonicalPath())) {
            throw new Exception("Invalid bundle staging directory.");
        }
        return dir;
    }

    /**
     * Move kept bundle packages from staging into clones/imported
     * (replacing any previous imported files for that package, with
     * backup/rollback per package) and delete everything else in
     * staging. Packages the UI did not keep (invalid/skipped/
     * record-less) are deleted, never orphaned.
     * Input: stagingDir, JSON array of kept package names.
     * Output: {ok, apkPaths:{pkg:[final paths]}, warnings:[...]}
     */
    @JavascriptInterface
    public void finalizeBundleImport(String callbackId, String stagingPath,
                                     String keepPackagesJson) {
        startBridgeThread("echo-bundle-finalize", () -> {
            if (!claimBusy("bundle", callbackId)) return;
            try {
                File staging = bundleStagingDir(stagingPath);
                JSONArray keepArr = new JSONArray(
                        keepPackagesJson == null ? "[]" : keepPackagesJson);
                if (keepArr.length() > 500) {
                    throw new Exception("too many bundle packages to keep");
                }
                Set<String> keep = new HashSet<>();
                Map<String, Integer> expectedParts = new HashMap<>();
                for (int i = 0; i < keepArr.length(); i++) {
                    // Entries are package strings (legacy) or
                    // {pkg, parts} objects. parts is the full part
                    // count incl. trailing incomplete placeholders,
                    // which have no file in staging and must be
                    // preserved as "" at their original indices.
                    Object item = keepArr.opt(i);
                    String pkg;
                    int parts = -1;
                    if (item instanceof JSONObject) {
                        JSONObject obj = (JSONObject) item;
                        pkg = obj.optString("pkg", "");
                        parts = obj.optInt("parts", -1);
                        if (parts < 0 || parts > 64) {
                            throw new Exception("invalid bundle part "
                                    + "count for " + pkg);
                        }
                    } else {
                        pkg = keepArr.optString(i, "");
                    }
                    requireValidPackage(pkg);
                    if (!keep.add(pkg)) {
                        throw new Exception("duplicate bundle package "
                                + "to keep: " + pkg);
                    }
                    if (parts >= 0) expectedParts.put(pkg, parts);
                }
                File importedRoot = new File(clonesDir(), "imported");
                importedRoot.mkdirs();
                JSONObject apkPaths = new JSONObject();
                JSONArray warnings = new JSONArray();
                if (staging.isDirectory()) {
                    File[] staged = staging.listFiles();
                    if (staged != null) {
                        for (File pkgDir : staged) {
                            if (!pkgDir.isDirectory()) {
                                if (!"pending-backup-key.p12".equals(
                                        pkgDir.getName())) {
                                    deleteRecursively(pkgDir);
                                }
                                continue;
                            }
                            String pkg = pkgDir.getName();
                            if (!keep.contains(pkg) || !isValidPackage(pkg)) {
                                deleteRecursively(pkgDir);
                                continue;
                            }
                            File dest = canonicalUnder(importedRoot,
                                    new File(importedRoot, pkg));
                            File backup = null;
                            boolean moved = false;
                            try {
                                if (!isBusyCurrent("bundle", callbackId)) {
                                    throw new Exception("bundle finalize "
                                            + "was superseded");
                                }
                                // Sanitize staged placeholders/parts
                                // BEFORE touching dest: only
                                // part<0..63>.apk files, no duplicate
                                // index (part0 vs part00), no extras.
                                File[] stagedParts = pkgDir.listFiles();
                                Set<Integer> stagedIdx = new HashSet<>();
                                if (stagedParts != null) {
                                    for (File part : stagedParts) {
                                        int idx = part.isFile()
                                                ? bundlePartIndex(part.getName())
                                                : -1;
                                        if (idx < 0 || idx > 63
                                                || !part.getName().equals(
                                                        "part" + idx + ".apk")
                                                || !stagedIdx.add(idx)) {
                                            throw new Exception(
                                                    "staged bundle part is "
                                                    + "invalid or duplicated: "
                                                    + part.getName());
                                        }
                                    }
                                }
                                if (dest.exists()) {
                                    backup = new File(importedRoot,
                                            pkg + ".tmp-old-" + UUID.randomUUID());
                                    if (!dest.renameTo(backup)) {
                                        throw new Exception("could not stage "
                                                + "previous imported files");
                                    }
                                }
                                if (!pkgDir.renameTo(dest)) {
                                    throw new Exception("could not move "
                                            + "imported files into place");
                                }
                                moved = true;
                                // Backup is deleted only after the
                                // moved set is listed successfully
                                // below (partial-staging rollback).
                                File[] parts = dest.listFiles();
                                List<File> apks = new ArrayList<>();
                                if (parts != null) {
                                    for (File part : parts) {
                                        if (part.isFile() && part.getName()
                                                .toLowerCase(Locale.US)
                                                .endsWith(".apk")) {
                                            apks.add(part);
                                        }
                                    }
                                }
                                apks.sort((a, b) -> a.getName()
                                        .compareTo(b.getName()));
                                // Numeric part order (part2 < part10).
                                apks.sort((a, b) -> Integer.compare(
                                        bundlePartIndex(a.getName()),
                                        bundlePartIndex(b.getName())));
                                JSONArray arr = new JSONArray();
                                int maxIndex = -1;
                                Map<Integer, String> byIndex =
                                        new HashMap<>();
                                for (File apk : apks) {
                                    int idx = bundlePartIndex(
                                            apk.getName());
                                    byIndex.put(idx,
                                            apk.getAbsolutePath());
                                    maxIndex = Math.max(maxIndex, idx);
                                }
                                int expected = expectedParts.containsKey(pkg)
                                        ? expectedParts.get(pkg) : 0;
                                int count = Math.max(maxIndex + 1, expected);
                                for (int idx = 0; idx < count; idx++) {
                                    String path = byIndex.get(idx);
                                    // "" placeholder at the original
                                    // index, incl. trailing incomplete.
                                    arr.put(path == null ? "" : path);
                                }
                                apkPaths.put(pkg, arr);
                                deleteRecursively(backup);
                                backup = null;
                            } catch (Throwable e) {
                                // Roll this package back fully: if
                                // the new set was moved but a later
                                // step failed, move it back to
                                // staging for retry, then restore
                                // the previous imported set.
                                if (moved && dest.exists()
                                        && !pkgDir.exists()) {
                                    dest.renameTo(pkgDir);
                                }
                                if (backup != null && backup.exists()
                                        && !dest.exists()) {
                                    backup.renameTo(dest);
                                }
                                warnings.put("Imported files for " + pkg
                                        + " could not be moved into place ("
                                        + errMsg(e) + "); re-import the "
                                        + "bundle to retry.");
                            }
                        }
                    }
                    // Staging root goes away only when empty; a kept
                    // package that failed to move stays for retry and
                    // is cleaned as stale on next startup otherwise.
                    File[] left = staging.listFiles();
                    if (left == null || left.length == 0) {
                        deleteRecursively(staging);
                    }
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("apkPaths", apkPaths);
                // Records accepted: only now does the staged
                // encrypted key become the pending backup key.
                File stagedKey = new File(staging,
                        "pending-backup-key.p12");
                if (stagedKey.isFile()) {
                  try {
                    atomicWrite(new File(stateDir(),
                            "pending-backup-key.p12"),
                            java.nio.file.Files.readAllBytes(
                                    stagedKey.toPath()));
                    deleteQuietly(stagedKey);
                    File[] stagingLeft = staging.listFiles();
                    if (stagingLeft == null || stagingLeft.length == 0) {
                        deleteRecursively(staging);
                    }
                    o.put("hasEncryptedKey", true);
                  } catch (Throwable keyError) {
                    warnings.put("Imported clone files were kept, but "
                            + "the staged backup key could not be "
                            + "saved (" + errMsg(keyError)
                            + "); re-import the bundle to retry the key.");
                  }
                }
                if (warnings.length() > 0) o.put("warnings", warnings);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Bundle import finalize failed: "
                        + errMsg(e)));
            } finally {
                releaseBusy("bundle", callbackId);
            }
        });
    }

    private static int bundlePartIndex(String name) {
        String base = name.toLowerCase(Locale.US);
        if (base.endsWith(".apk")) base = base.substring(0, base.length() - 4);
        if (base.startsWith("part")) {
            try {
                return Integer.parseInt(base.substring(4));
            } catch (NumberFormatException ignored) {
                return Integer.MAX_VALUE;
            }
        }
        return Integer.MAX_VALUE;
    }

    /** Delete a bundle staging directory the UI decided not to keep. */
    @JavascriptInterface
    public void discardBundleImport(String callbackId, String stagingPath) {
        startBridgeThread("echo-bundle-discard", () -> {
            if (!claimBusy("bundle", callbackId)) return;
            try {
                File staging = bundleStagingDir(stagingPath);
                deleteRecursively(staging);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error(errMsg(e)));
            } finally {
                releaseBusy("bundle", callbackId);
            }
        });
    }

    @JavascriptInterface
    public void discardPendingBackupKey(String callbackId) {
        startBridgeThread("echo-key-discard", () -> {
            if (!claimBusy("key", callbackId)) return;
            try {
                deleteQuietly(new File(stateDir(),
                        "pending-backup-key.p12"));
                JSONObject o = new JSONObject();
                o.put("ok", true);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error(errMsg(e)));
            } finally {
                releaseBusy("key", callbackId);
            }
        });
    }

    /**
     * 0.27.18 migration: move existing internal clone APK files to
     * Documents/EchoApp/Apps. Copy to a temp name there, verify
     * size + SHA-256 against the source, rename into place, and
     * only then delete the internal original. Any failure leaves
     * the original untouched. Input: JSON array of internal
     * paths. Output: {ok, moved:{oldPath:newPath}, skipped}.
     */
    @JavascriptInterface
    public void migrateCloneFilesToDocuments(String callbackId,
                                             String pathsJson) {
        startBridgeThread("echo-migrate-docs", () -> {
            try {
                JSONObject moved = new JSONObject();
                int skipped = 0;
                if (!storageAccessGranted()) {
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    o.put("moved", moved);
                    o.put("skipped", 0);
                    o.put("documentsAccess", false);
                    callback(callbackId, o);
                    return;
                }
                File destDir = documentsAppsDir();
                if (!destDir.isDirectory() && !destDir.mkdirs()) {
                    throw new Exception(
                            "could not create Documents/EchoApp/Apps");
                }
                JSONArray arr = new JSONArray(
                        pathsJson == null ? "[]" : pathsJson);
                if (arr.length() > 500) {
                    throw new Exception("too many clone files");
                }
                String internalRoot = clonesDir().getCanonicalPath();
                for (int i = 0; i < arr.length(); i++) {
                    String raw = arr.optString(i, "");
                    if (raw.trim().isEmpty()) continue;
                    try {
                        File src = canonicalUnder(clonesDir(),
                                new File(raw));
                        if (!src.isFile() || !src.getName()
                                .toLowerCase(Locale.US)
                                .endsWith(".apk")) {
                            skipped++;
                            continue;
                        }
                        File dest = new File(destDir, src.getName());
                        int suffix = 2;
                        while (dest.exists()) {
                            if (dest.length() == src.length()
                                    && sha256Hex(dest).equals(
                                            sha256Hex(src))) {
                                break; // identical copy already there
                            }
                            String base = src.getName().substring(0,
                                    src.getName().length() - 4);
                            dest = new File(destDir,
                                    base + "-" + (suffix++) + ".apk");
                        }
                        if (!dest.exists()) {
                            File temp = new File(destDir,
                                    dest.getName() + ".tmp-"
                                            + UUID.randomUUID());
                            try {
                                copyFile(src, temp, Long.MAX_VALUE);
                                if (temp.length() != src.length()
                                        || !sha256Hex(temp).equals(
                                                sha256Hex(src))) {
                                    throw new Exception(
                                            "copy verification failed");
                                }
                                if (!temp.renameTo(dest)) {
                                    throw new Exception(
                                            "could not move clone file");
                                }
                            } finally {
                                deleteQuietly(temp);
                            }
                        }
                        // Verified copy in Documents: original goes.
                        if (src.getCanonicalPath()
                                .startsWith(internalRoot)
                                && !src.delete()) {
                            // Copy is safe; a leftover internal file
                            // is harmless and cleaned by orphan scan.
                        }
                        moved.put(src.getAbsolutePath(),
                                dest.getAbsolutePath());
                    } catch (Throwable perFile) {
                        skipped++; // original left untouched
                    }
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("moved", moved);
                o.put("skipped", skipped);
                o.put("documentsAccess", true);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error(
                        "Clone file migration failed: " + errMsg(e)));
            }
        });
    }

    /** Which managed clone files still exist (user may delete or
     *  move Documents files manually; records then show
     *  incomplete, update-from-note still works). */
    @JavascriptInterface
    public void existingCloneFiles(String callbackId, String pathsJson) {
        startBridgeThread("echo-existing-files", () -> {
            try {
                JSONArray arr = new JSONArray(
                        pathsJson == null ? "[]" : pathsJson);
                JSONArray existing = new JSONArray();
                for (int i = 0; i < Math.min(arr.length(), 500); i++) {
                    String raw = arr.optString(i, "");
                    if (raw.trim().isEmpty()) continue;
                    try {
                        File file = canonicalUnderManaged(
                                new File(raw));
                        if (file.isFile() && file.length() > 0) {
                            existing.put(raw);
                        }
                    } catch (Throwable ignored) {}
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("existing", existing);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error(errMsg(e)));
            }
        });
    }

    /**
     * Delete EchoApp-managed clone APK files for a deleted record.
     * Input: JSON array of paths (only files under files/clones,
     * .apk only) and optionally the clone package whose
     * clones/imported/<package> directory should also be removed.
     * Output: {ok, deleted}
     */
    @JavascriptInterface
    public void deleteCloneFiles(String callbackId, String pathsJson,
                                 String packageName) {
        startBridgeThread("echo-delete-files", () -> {
            if (!claimBusy("delete", callbackId)) return;
            try {
                JSONArray arr = new JSONArray(
                        pathsJson == null ? "[]" : pathsJson);
                if (arr.length() > 64) {
                    throw new Exception("too many clone files to delete");
                }
                int deleted = 0;
                for (int i = 0; i < arr.length(); i++) {
                    String raw = arr.optString(i, "");
                    if (raw.trim().isEmpty()) continue;
                    File file = canonicalUnderManaged(new File(raw));
                    if (file.isFile() && file.getName()
                            .toLowerCase(Locale.US).endsWith(".apk")
                            && file.delete()) {
                        deleted++;
                    }
                }
                if (packageName != null && !packageName.trim().isEmpty()) {
                    requireValidPackage(packageName.trim());
                    File importedRoot = new File(clonesDir(), "imported");
                    File pkgDir = canonicalUnder(importedRoot,
                            new File(importedRoot, packageName.trim()));
                    if (pkgDir.isDirectory()) {
                        File[] parts = pkgDir.listFiles();
                        if (parts != null) {
                            for (File part : parts) {
                                if (part.isFile() && part.getName()
                                        .toLowerCase(Locale.US)
                                        .endsWith(".apk") && part.delete()) {
                                    deleted++;
                                }
                            }
                        }
                        deleteRecursively(pkgDir);
                    }
                }
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("deleted", deleted);
                callback(callbackId, o);
            } catch (Throwable e) {
                callback(callbackId, error("Clone file cleanup failed: "
                        + errMsg(e)));
            } finally {
                releaseBusy("delete", callbackId);
            }
        });
    }

    /**
     * Clone data capability (stage 15, honest limits): Android does
     * not let EchoApp read another app's private data. Only debuggable
     * clones can be backed up via run-as; allowBackup alone does not
     * grant EchoApp access (backup transport is system/cloud only).
     */
    @JavascriptInterface
    public void cloneDataInfo(String callbackId, String packageName) {
        startBridgeThread("echo-data-info", () -> {
            try {
                requireValidPackage(packageName);
                PackageManager pm = activity.getPackageManager();
                ApplicationInfo ai = pm.getApplicationInfo(packageName, 0);
                boolean debuggable = (ai.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
                boolean allowBackup = (ai.flags & ApplicationInfo.FLAG_ALLOW_BACKUP) != 0;
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("installed", true);
                o.put("debuggable", debuggable);
                o.put("allowBackup", allowBackup);
                o.put("canBackup", debuggable);
                boolean running = false;
                if (debuggable) {
                    try {
                        running = isCloneRunning(packageName);
                    } catch (Throwable ignored) {}
                }
                o.put("running", running);
                o.put("scope", "credential-encrypted storage only "
                        + "(run-as cannot read device-encrypted storage, "
                        + "external app files, or other users' data)");
                o.put("message", debuggable
                        ? "This clone is debuggable, so its credential-"
                                + "encrypted private data can be exported/"
                                + "imported via run-as. Device-encrypted "
                                + "storage and external files are not included."
                                + (running
                                        ? " WARNING: the clone appears to be "
                                                + "running; force-stop it first "
                                                + "or data may change mid-transfer."
                                        : "")
                        : "Private data of this clone cannot be extracted: Android "
                                + "blocks other apps from reading it"
                                + (allowBackup
                                        ? " (allowBackup only enables system/cloud backup, "
                                                + "not access for EchoApp)."
                                        : ".")
                                + " Recreate the clone with Debuggable on if you "
                                + "need data export, or use the app's own backup.");
                callback(callbackId, o);
            } catch (PackageManager.NameNotFoundException e) {
                callback(callbackId, error("Clone is not installed yet, so there "
                        + "is no private data to back up."));
            } catch (Throwable e) {
                callback(callbackId, error("Clone data check failed: " + errMsg(e)));
            }
        });
    }

    @JavascriptInterface
    public void exportCloneData(String callbackId, String packageName) {
        try {
            requireValidPackage(packageName);
            requireDebuggable(packageName);
        } catch (Throwable e) {
            callback(callbackId, error(errMsg(e)));
            return;
        }
        if (!claimPending("data", callbackId, "export-data")) return;
        synchronized (pendingLock) {
            if (callbackId.equals(pendingCallbackFor("data"))) {
                pendingDataPackage = packageName;
            }
        }
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/x-tar");
            intent.putExtra(Intent.EXTRA_TITLE, packageName + "-data.tar");
            try {
                activity.startActivityForResult(intent, REQ_EXPORT_DATA);
            } catch (Throwable e) {
                releasePending("data", callbackId);
                callback(callbackId, error("File picker unavailable: " + errMsg(e)));
            }
        });
    }

    @JavascriptInterface
    public void importCloneData(String callbackId, String packageName) {
        try {
            requireValidPackage(packageName);
            requireDebuggable(packageName);
        } catch (Throwable e) {
            callback(callbackId, error(errMsg(e)));
            return;
        }
        if (!claimPending("data", callbackId, "import-data")) return;
        synchronized (pendingLock) {
            if (callbackId.equals(pendingCallbackFor("data"))) {
                pendingDataPackage = packageName;
            }
        }
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/x-tar", "application/tar", "application/octet-stream"});
            try {
                activity.startActivityForResult(intent, REQ_IMPORT_DATA);
            } catch (Throwable e) {
                releasePending("data", callbackId);
                callback(callbackId, error("File picker unavailable: " + errMsg(e)));
            }
        });
    }

    private void requireDebuggable(String packageName) throws Exception {
        requireValidPackage(packageName);
        ApplicationInfo ai;
        try {
            ai = activity.getPackageManager()
                    .getApplicationInfo(packageName, 0);
        } catch (PackageManager.NameNotFoundException e) {
            throw new Exception("Clone " + packageName
                    + " is not installed, so there is no private data "
                    + "to transfer.");
        }
        if ((ai.flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            throw new Exception("Private data of " + packageName + " cannot be "
                    + "accessed: the clone is not debuggable and Android blocks "
                    + "other apps from reading its private storage. No data was "
                    + "transferred.");
        }
    }

    /**
     * Export via run-as to a temp file first, validate it, and only
     * then open the SAF target: a failed backup can no longer
     * truncate the user's previous backup file.
     */
    /** Multiprocess-aware running check via /proc cmdlines.
     *  Enumeration failure throws (fail closed for transfers). */
    private boolean isCloneRunning(String packageName) throws Exception {
        ProcOutcome ps = runAsCapture(packageName, new String[]{
                "sh", "-c",
                "for d in /proc/[0-9]*; do "
                        + "tr '\\0' ' ' < $d/cmdline 2>/dev/null; echo; done"});
        if (ps.exit != 0) {
            throw new Exception("Could not check whether the clone "
                    + "is running (exit " + ps.exit + ")"
                    + stderrSuffix(ps.stderr)
                    + "; transfer refused. Force-stop the clone "
                    + "and try again.");
        }
        for (String line : ps.stdout.split("\n")) {
            String cmd = line.trim();
            if (cmd.equals(packageName)
                    || cmd.startsWith(packageName + ":")
                    || cmd.startsWith(packageName + " ")) {
                return true;
            }
        }
        return false;
    }

    private void requireCloneStopped(String packageName) throws Exception {
        if (isCloneRunning(packageName)) {
            throw new Exception("The clone is running (including "
                    + "secondary processes). Force-stop it first so "
                    + "data cannot change mid-transfer; nothing "
                    + "was transferred.");
        }
    }

    private String exportCloneData(String packageName, Uri uri) throws Exception {
        requireDebuggable(packageName);
        requireCloneStopped(packageName);
        File tmp = uniqueCacheFile("echoapp-data-out-", ".tar");
        try {
            // Free-space cap for the temp export (was an absolute
            // 4 GB cap that could fill the cache partition).
            long cap = Math.min(MAX_DATA_TAR_BYTES,
                    apkCopyCap(activity.getCacheDir()));
            if (cap <= 0) {
                throw new Exception("Not enough free storage to export "
                        + "clone data. Free some space and try again. "
                        + "The destination file was not touched.");
            }
            ProcOutcome outcome = runAsTarExport(packageName, tmp, cap);
            if (outcome.exit != 0 || tmp.length() == 0) {
                throw new Exception("run-as backup failed (exit "
                        + outcome.exit + ")"
                        + stderrSuffix(outcome.stderr)
                        + ". The clone may not allow run-as on this device, "
                        + "or its data exceeds the free-storage limit. "
                        + "The destination file was not touched.");
            }
            TarReport report = validateTar(tmp);
            String note = copyFileToUri(tmp, uri);
            return note + report.warningSuffix(
                    "special/unsafe entries in the backup will be "
                            + "skipped if it is imported with EchoApp");
        } finally {
            deleteQuietly(tmp);
        }
    }

    /**
     * Import as REPLACE, not merge: the picked tar is copied to
     * temp, validated and sanitized (special/unsafe entries
     * skipped with a warning), the clone's current data is backed
     * up first, the data directory is cleared, and only then is
     * the sanitized tar extracted. A failed import rolls back the
     * same way (clear + extract backup), so files added by a
     * failed import do not survive and files absent from the
     * archive do not linger.
     * Returns a warning suffix for the success message.
     */
    private String importCloneData(String packageName, Uri uri) throws Exception {
        requireDebuggable(packageName);
        requireCloneStopped(packageName);
        File tmpIn = uniqueCacheFile("echoapp-data-in-", ".tar");
        File tmpSanitized = uniqueCacheFile("echoapp-data-clean-", ".tar");
        File backup = uniqueCacheFile("echoapp-data-backup-", ".tar");
        File backupSanitized = uniqueCacheFile("echoapp-data-backup-clean-", ".tar");
        try {
            long cap = Math.min(MAX_DATA_TAR_BYTES,
                    apkCopyCap(activity.getCacheDir()));
            if (cap <= 0) {
                throw new Exception("Not enough free storage to import "
                        + "clone data. Free some space and try again; "
                        + "nothing changed.");
            }
            copyUri(uri, tmpIn, cap);
            TarReport report = validateAndSanitizeTar(tmpIn, tmpSanitized);
            long usableBefore = activity.getCacheDir() == null ? 0
                    : activity.getCacheDir().getUsableSpace();
            long rollbackNeed = report.totalFileBytes
                    + tmpSanitized.length() + 64L * 1024 * 1024;
            if (usableBefore > 0 && usableBefore < rollbackNeed) {
                throw new Exception("Not enough free storage for a "
                        + "safe import with rollback (need about "
                        + (rollbackNeed / (1024 * 1024))
                        + " MB); nothing changed.");
            }
            // Reserve space for the sanitized rollback copy as well
            // as the backup itself before touching clone data.
            long usable = activity.getCacheDir() == null ? 0
                    : activity.getCacheDir().getUsableSpace();
            long backupCap = Math.min(MAX_DATA_TAR_BYTES, Math.max(0,
                    usable - 64L * 1024 * 1024 - tmpSanitized.length()));
            if (usable > 0 && backupCap <= 0) {
                throw new Exception("Not enough free storage to back up "
                        + "the clone's current data before importing, "
                        + "so the import was aborted and nothing changed.");
            }
            ProcOutcome backupOutcome = runAsTarExport(
                    packageName, backup, backupCap > 0 ? backupCap
                            : MAX_DATA_TAR_BYTES);
            if (backupOutcome.exit != 0 || backup.length() == 0) {
                throw new Exception("Could not back up the clone's current "
                        + "data first (exit " + backupOutcome.exit + ")"
                        + stderrSuffix(backupOutcome.stderr)
                        + "), so the import was aborted and nothing changed.");
            }
            validateAndSanitizeTar(backup, backupSanitized);
            long usableAfterBackup = activity.getCacheDir() == null ? 0
                    : activity.getCacheDir().getUsableSpace();
            if (usableAfterBackup > 0
                    && usableAfterBackup < report.totalFileBytes) {
                throw new Exception("Not enough free storage left to "
                        + "extract the import safely; aborted before "
                        + "touching clone data.");
            }
            try {
                replaceCloneData(packageName, tmpSanitized);
            } catch (Throwable importFailure) {
                String rollback;
                try {
                    replaceCloneData(packageName, backupSanitized);
                    rollback = " The clone's previous data was restored "
                            + "(replace, not merge).";
                } catch (Throwable rbFailure) {
                    rollback = " Restoring the previous data also failed ("
                            + errMsg(rbFailure) + "); the clone data may be "
                            + "incomplete.";
                }
                throw new Exception(errMsg(importFailure) + rollback);
            }
            return report.warningSuffix(
                    "special/unsafe entries were skipped and not restored");
        } finally {
            deleteQuietly(tmpIn);
            deleteQuietly(tmpSanitized);
            deleteQuietly(backup);
            deleteQuietly(backupSanitized);
        }
    }

    /** Clear the clone data dir, then extract a sanitized tar. */
    private void replaceCloneData(String packageName, File sanitizedTar)
            throws Exception {
        clearCloneDataDir(packageName);
        ProcOutcome outcome = runAsTarImport(packageName, sanitizedTar);
        if (outcome.exit != 0) {
            throw new Exception("run-as restore failed (exit "
                    + outcome.exit + ")" + stderrSuffix(outcome.stderr));
        }
    }

    /**
     * Remove every top-level entry in the clone's private data
     * directory via run-as. Entry names come from ls -A; each is
     * passed as ./<name> so a name starting with '-' is never an
     * option, and names containing '/' are refused.
     */
    private void clearCloneDataDir(String packageName) throws Exception {
        // NUL-delimited enumeration so names containing newlines
        // cannot split into phantom entries; fall back to ls -A.
        ProcOutcome listed = runAsCapture(packageName,
                new String[]{"find", ".", "-maxdepth", "1", "-print0"});
        boolean nulDelimited = listed.exit == 0
                && (listed.stdout.contains("\0")
                        || listed.stdout.trim().isEmpty());
        if (!nulDelimited) {
            throw new Exception("Could not enumerate the clone data "
                    + "directory safely (find -print0 unavailable); "
                    + "import aborted rather than clearing a partial "
                    + "or ambiguous list.");
        }
        if (listed.exit != 0) {
            throw new Exception("Could not list the clone's data "
                    + "directory (exit " + listed.exit + ")"
                    + stderrSuffix(listed.stderr));
        }
        if (listed.stdout.length() >= 4 * 1024 * 1024 - 1024) {
            throw new Exception("Clone data directory listing was "
                    + "truncated; import aborted rather than clearing "
                    + "a partial list.");
        }
        List<String> entries = new ArrayList<>();
        String[] rawNames = listed.stdout.split("\0");
        for (String line : rawNames) {
            String name = line.replaceFirst("^\\./", "");
            if (name.isEmpty() || name.equals(".") || name.equals("..")) {
                continue;
            }
            // "lib" is the installer-managed symlink to the clone's
            // native libraries. It is not app data: keep it (the
            // sanitized tar deliberately does not restore absolute
            // symlinks, so deleting it would break native libs).
            if (name.equals("lib")) continue;
            if (name.contains("/") || name.contains("\0")) {
                throw new Exception("Unexpected entry in clone data "
                        + "directory; import aborted.");
            }
            entries.add(name);
        }
        for (int i = 0; i < entries.size(); i += 100) {
            List<String> args = new ArrayList<>();
            args.add("rm");
            args.add("-rf");
            for (int j = i; j < Math.min(entries.size(), i + 100); j++) {
                args.add("./" + entries.get(j));
            }
            ProcOutcome removed = runAsCapture(packageName,
                    args.toArray(new String[0]));
            if (removed.exit != 0) {
                throw new Exception("Could not clear the clone's data "
                        + "directory (exit " + removed.exit + ")"
                        + stderrSuffix(removed.stderr));
            }
        }
    }

    /** Run a run-as command capturing bounded stdout/stderr. */
    private ProcOutcome runAsCapture(String packageName, String[] command)
            throws Exception {
        String[] full = new String[command.length + 2];
        full[0] = "run-as";
        full[1] = packageName;
        System.arraycopy(command, 0, full, 2, command.length);
        Process process = new ProcessBuilder(full)
                .redirectErrorStream(false).start();
        try { process.getOutputStream().close(); } catch (Throwable ignored) {}
        ByteArrayOutputStream stderrCapture = new ByteArrayOutputStream();
        ByteArrayOutputStream stdoutCapture = new ByteArrayOutputStream();
        List<Thread> io = new ArrayList<>();
        io.add(drainThread(process.getErrorStream(), stderrCapture, 16 * 1024));
        io.add(drainThread(process.getInputStream(), stdoutCapture,
                4 * 1024 * 1024));
        ProcOutcome outcome = waitRunAs(process, io, stderrCapture);
        synchronized (stdoutCapture) {
            outcome.stdout = stdoutCapture.toString("UTF-8");
        }
        return outcome;
    }

    private static final class ProcOutcome {
        int exit = -1;
        String stderr = "";
        String stdout = "";
    }

    private static String stderrSuffix(String stderr) {
        if (stderr == null || stderr.trim().isEmpty()) return "";
        String clean = stderr.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (clean.length() > 300) clean = clean.substring(0, 300);
        return ": " + clean;
    }

    /** Drain a stream into a bounded buffer (discard beyond cap). */
    private static Thread drainThread(InputStream in,
                                      ByteArrayOutputStream capture,
                                      int captureCap) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            try {
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (n == 0) continue;
                    synchronized (capture) {
                        int room = captureCap - capture.size();
                        if (room > 0) {
                            capture.write(buf, 0, Math.min(room, n));
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }, "echo-runas-drain");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /**
     * Wait for a run-as process and its IO threads with a hard
     * timeout. stderr is always drained concurrently, so a chatty
     * process can never deadlock on a full pipe (the old code read
     * only stdout and waited forever).
     */
    private ProcOutcome waitRunAs(Process process, List<Thread> ioThreads,
                                  ByteArrayOutputStream stderrCapture)
            throws Exception {
        long deadline = System.currentTimeMillis() + RUN_AS_TIMEOUT_MS;
        boolean timedOut = false;
        while (true) {
            boolean processDone;
            try {
                process.exitValue();
                processDone = true;
            } catch (IllegalThreadStateException e) {
                processDone = false;
            }
            boolean ioDone = true;
            for (Thread t : ioThreads) {
                if (t.isAlive()) { ioDone = false; break; }
            }
            if (processDone && ioDone) break;
            if (System.currentTimeMillis() > deadline) {
                timedOut = true;
                break;
            }
            Thread.sleep(50);
        }
        if (timedOut) {
            try { process.destroy(); } catch (Throwable ignored) {}
            long grace = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < grace) {
                try {
                    process.exitValue();
                    break;
                } catch (IllegalThreadStateException e) {
                    Thread.sleep(50);
                }
            }
            if (Build.VERSION.SDK_INT >= 26) {
                try { process.destroyForcibly(); } catch (Throwable ignored) {}
            }
            for (Thread t : ioThreads) {
                try { t.join(1000); } catch (Throwable ignored) {}
            }
            throw new Exception("run-as operation timed out after "
                    + (RUN_AS_TIMEOUT_MS / 60000) + " minutes and was stopped.");
        }
        ProcOutcome outcome = new ProcOutcome();
        outcome.exit = process.exitValue();
        synchronized (stderrCapture) {
            outcome.stderr = stderrCapture.toString("UTF-8");
        }
        return outcome;
    }

    private ProcOutcome runAsTarExport(String packageName, File dest,
                                       long maxBytes) throws Exception {
        Process process = new ProcessBuilder("run-as", packageName,
                "tar", "-cf", "-", ".").redirectErrorStream(false).start();
        try { process.getOutputStream().close(); } catch (Throwable ignored) {}
        ByteArrayOutputStream stderrCapture = new ByteArrayOutputStream();
        List<Thread> io = new ArrayList<>();
        io.add(drainThread(process.getErrorStream(), stderrCapture, 16 * 1024));
        final Throwable[] copyError = new Throwable[1];
        Thread stdoutThread = new Thread(() -> {
            try (InputStream in = process.getInputStream();
                 FileOutputStream out = new FileOutputStream(dest)) {
                copyStream(in, out, maxBytes,
                        "clone data backup (free-storage limit)");
                out.getFD().sync();
            } catch (Throwable e) {
                copyError[0] = e;
                try { process.destroy(); } catch (Throwable ignored) {}
            }
        }, "echo-runas-out");
        stdoutThread.setDaemon(true);
        stdoutThread.start();
        io.add(stdoutThread);
        ProcOutcome outcome = waitRunAs(process, io, stderrCapture);
        if (copyError[0] != null) {
            throw new Exception("run-as backup failed: "
                    + errMsg(copyError[0]));
        }
        return outcome;
    }

    private ProcOutcome runAsTarImport(String packageName, File src)
            throws Exception {
        Process process = new ProcessBuilder("run-as", packageName,
                "tar", "-xf", "-").redirectErrorStream(false).start();
        ByteArrayOutputStream stderrCapture = new ByteArrayOutputStream();
        ByteArrayOutputStream stdoutCapture = new ByteArrayOutputStream();
        List<Thread> io = new ArrayList<>();
        io.add(drainThread(process.getErrorStream(), stderrCapture, 16 * 1024));
        io.add(drainThread(process.getInputStream(), stdoutCapture, 4096));
        final Throwable[] feedError = new Throwable[1];
        Thread stdinThread = new Thread(() -> {
            try (InputStream in = new FileInputStream(src);
                 OutputStream out = process.getOutputStream()) {
                copyStream(in, out, MAX_DATA_TAR_BYTES, "clone data import");
            } catch (Throwable e) {
                // Broken pipe if tar exited early; exit code decides.
                feedError[0] = e;
            }
        }, "echo-runas-in");
        stdinThread.setDaemon(true);
        stdinThread.start();
        io.add(stdinThread);
        ProcOutcome outcome = waitRunAs(process, io, stderrCapture);
        if (outcome.exit == 0 && feedError[0] != null) {
            outcome.exit = -1;
            outcome.stderr = (outcome.stderr + " " + errMsg(feedError[0])).trim();
        }
        return outcome;
    }

    // --- tar validation + sanitizing (import safety, export sanity) ---
    // Rejects absolute/traversal paths, entries escaping through a
    // safe symlink, bad checksums, truncated archives, pax global
    // path/linkpath/size overrides, and size/entry bombs.
    // Legit debuggable-clone data can contain fifos, sockets,
    // devices, hardlinks and absolute/escaping symlinks: those
    // entries are SKIPPED with a warning (and, for import, stripped
    // from the sanitized tar actually extracted) instead of making
    // EchoApp reject its own backup. The app recreates such
    // entries at runtime. Pax size= is honoured as the effective
    // entry size and folded into the sanitized header, so the
    // validator and the extractor can never desync on it; pax
    // path/linkpath are validated the same way.

    private static final class TarReport {
        int entries;
        int kept;
        int skipped;
        long totalFileBytes;
        final Map<String, Integer> skippedByKind = new LinkedHashMap<>();

        void skip(String kind) {
            skipped++;
            Integer n = skippedByKind.get(kind);
            skippedByKind.put(kind, n == null ? 1 : n + 1);
        }

        String warningSuffix(String what) {
            if (skipped == 0) return "";
            StringBuilder detail = new StringBuilder();
            for (Map.Entry<String, Integer> e : skippedByKind.entrySet()) {
                if (detail.length() > 0) detail.append(", ");
                detail.append(e.getKey()).append(" x").append(e.getValue());
            }
            return " Warning: " + skipped + " " + what + " (" + detail + ").";
        }
    }

    private static TarReport validateTar(File file) throws Exception {
        return scanTar(file, null);
    }

    private static TarReport validateAndSanitizeTar(File file, File out)
            throws Exception {
        try (FileOutputStream fos = new FileOutputStream(out)) {
            TarReport report = scanTar(file, fos);
            fos.flush();
            fos.getFD().sync();
            return report;
        } catch (Throwable e) {
            deleteQuietly(out);
            if (e instanceof Exception) throw (Exception) e;
            throw new Exception(errMsg(e));
        }
    }

    private static boolean hasAncestor(Set<String> paths, String normalized) {
        int slash = normalized.indexOf('/');
        while (slash > 0) {
            if (paths.contains(normalized.substring(0, slash))) return true;
            slash = normalized.indexOf('/', slash + 1);
        }
        return false;
    }

    private static TarReport scanTar(File file, OutputStream sanitized)
            throws Exception {
        if (!file.isFile() || file.length() == 0) {
            throw new Exception("clone data archive is empty");
        }
        if (file.length() > MAX_DATA_TAR_BYTES) {
            throw new Exception("clone data archive is too large");
        }
        TarReport report = new TarReport();
        Set<String> seenEntries = new HashSet<>();
        // Hash sets + ancestor-prefix checks: O(depth) per entry,
        // not O(entries x symlinks).
        Set<String> symlinkPaths = new HashSet<>();
        Set<String> skippedSymlinkPaths = new HashSet<>();
        String pendingLongName = null;
        String pendingLongLink = null;
        String pendingPaxPath = null;
        String pendingPaxLink = null;
        Long pendingPaxSize = null;
        int zeroBlocks = 0;
        try (InputStream in = new FileInputStream(file)) {
            byte[] block = new byte[512];
            while (true) {
                int read = readFully(in, block);
                if (read == 0) break; // EOF
                if (read < 512) {
                    throw new Exception("clone data archive is truncated");
                }
                if (isZeroBlock(block)) {
                    zeroBlocks++;
                    if (zeroBlocks >= 2) {
                        byte[] rest = new byte[8192];
                        int n;
                        while ((n = in.read(rest)) != -1) {
                            for (int i = 0; i < n; i++) {
                                if (rest[i] != 0) {
                                    throw new Exception("clone data archive "
                                            + "has data after its end marker");
                                }
                            }
                        }
                        break;
                    }
                    continue;
                }
                zeroBlocks = 0;
                verifyTarChecksum(block);
                String name = tarString(block, 0, 100);
                if (tarString(block, 257, 5).equals("ustar")) {
                    String prefix = tarString(block, 345, 155);
                    if (!prefix.isEmpty()) name = prefix + "/" + name;
                }
                long headerSize = tarSize(block);
                char type = (char) block[156];
                String linkName = tarString(block, 157, 100);
                if (headerSize < 0 || headerSize > MAX_DATA_TAR_BYTES) {
                    throw new Exception("clone data archive entry is too large");
                }
                byte[] headerData = null;
                if (type == 'x' || type == 'g' || type == 'L' || type == 'K') {
                    if (headerSize > 1024 * 1024) {
                        throw new Exception("clone data archive header is too large");
                    }
                    headerData = readTarData(in, headerSize);
                }
                switch (type) {
                    case 'L':
                        pendingLongName = new String(headerData, "UTF-8")
                                .replace("\0", "");
                        continue;
                    case 'K':
                        pendingLongLink = new String(headerData, "UTF-8")
                                .replace("\0", "");
                        continue;
                    case 'x': {
                        Map<String, String> pax = parsePax(headerData);
                        if (pax.containsKey("path")) {
                            pendingPaxPath = pax.get("path");
                        }
                        if (pax.containsKey("linkpath")) {
                            pendingPaxLink = pax.get("linkpath");
                        }
                        if (pax.containsKey("size")) {
                            try {
                                pendingPaxSize = Long.parseLong(
                                        pax.get("size").trim());
                            } catch (NumberFormatException e) {
                                throw new Exception("clone data archive "
                                        + "has a bad pax size");
                            }
                            if (pendingPaxSize < 0
                                    || pendingPaxSize > MAX_DATA_TAR_BYTES) {
                                throw new Exception("clone data archive "
                                        + "entry is too large");
                            }
                        }
                        continue;
                    }
                    case 'g': {
                        Map<String, String> pax = parsePax(headerData);
                        if (pax.containsKey("path")
                                || pax.containsKey("linkpath")
                                || pax.containsKey("size")) {
                            throw new Exception("clone data archive has a "
                                    + "global pax path/linkpath/size "
                                    + "override, which is not allowed");
                        }
                        continue; // other global pax keys are stripped
                    }
                    default:
                        break;
                }
                String effective = pendingPaxPath != null ? pendingPaxPath
                        : pendingLongName != null ? pendingLongName : name;
                String effectiveLink = pendingPaxLink != null ? pendingPaxLink
                        : pendingLongLink != null ? pendingLongLink : linkName;
                // Pax size= is the effective size the extractor
                // would use; parsing with it keeps validator and
                // extractor in sync, and the sanitized header
                // carries it as a plain size field.
                long size = pendingPaxSize != null ? pendingPaxSize : headerSize;
                pendingLongName = null;
                pendingLongLink = null;
                pendingPaxPath = null;
                pendingPaxLink = null;
                pendingPaxSize = null;
                validateTarPath(effective);
                String normalized = normalizeTarPath(effective);
                if (!normalized.isEmpty() && !normalized.equals(".")
                        && !seenEntries.add(normalized)) {
                    throw new Exception("clone data archive contains "
                            + "a duplicate entry: " + effective);
                }
                report.entries++;
                if (report.entries > MAX_TAR_ENTRIES) {
                    throw new Exception("clone data archive has too many entries");
                }
                boolean keep = false;
                char keepType = type;
                boolean libEntry = normalized.equals("lib")
                        || normalized.startsWith("lib/");
                if (libEntry) {
                    // Installer-managed native-lib symlink tree:
                    // never restored from an archive. keep stays
                    // false for every type (file/dir/symlink).
                    report.skip("lib entries");
                    skippedSymlinkPaths.add("lib");
                } else if (hasAncestor(symlinkPaths, normalized)) {
                    throw new Exception("clone data archive entry "
                            + "escapes through a symlink: " + effective);
                }
                if (libEntry) {
                    // skipped above; do not fall through to keep
                } else if (hasAncestor(skippedSymlinkPaths, normalized)) {
                    report.skip("entries under a skipped symlink");
                } else if (type == '0' || type == '\0' || type == '7') {
                    keep = true;
                    keepType = '0';
                    report.totalFileBytes += size;
                    if (report.totalFileBytes > MAX_DATA_TAR_BYTES) {
                        throw new Exception("clone data archive is too large");
                    }
                } else if (type == '5') {
                    keep = true;
                    keepType = '5';
                } else if (type == '2') {
                    boolean safe = true;
                    try {
                        validateSymlinkTarget(normalized, effectiveLink);
                    } catch (Throwable e) {
                        safe = false;
                    }
                    if (safe && !normalized.isEmpty()
                            && !normalized.equals(".")) {
                        keep = true;
                        keepType = '2';
                        symlinkPaths.add(normalized);
                    } else if (normalized.equals("lib")) {
                        // Installer-managed native-lib symlink: kept
                        // in place by clearCloneDataDir, not restored
                        // from the archive, and not a data loss.
                        skippedSymlinkPaths.add(normalized);
                    } else {
                        report.skip("absolute/escaping symlinks");
                        if (!normalized.isEmpty() && !normalized.equals(".")) {
                            skippedSymlinkPaths.add(normalized);
                        }
                    }
                } else if (type == '1') {
                    report.skip("hardlinks");
                } else if (type == '6') {
                    report.skip("fifos");
                } else if (type == '3' || type == '4') {
                    report.skip("device files");
                } else {
                    report.skip("unsupported entry type '" + type + "'");
                }
                if (keep) {
                    report.kept++;
                    if (sanitized != null) {
                        writeTarHeader(sanitized, effective,
                                keepType == '2' ? effectiveLink : "",
                                keepType == '0' ? size : 0, keepType, block);
                        if (keepType == '0') {
                            copyTarEntryData(in, sanitized, size);
                        } else {
                            skipTarData(in, size);
                        }
                    } else {
                        skipTarData(in, size);
                    }
                } else {
                    skipTarData(in, size);
                }
            }
        }
        if (report.entries == 0) {
            throw new Exception("clone data archive contains no entries");
        }
        if (sanitized != null) {
            sanitized.write(new byte[1024]); // two zero end blocks
            sanitized.flush();
        }
        return report;
    }

    private static void copyTarEntryData(InputStream in, OutputStream out,
                                         long size) throws Exception {
        long remaining = size;
        byte[] buf = new byte[64 * 1024];
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n == -1) throw new Exception("clone data archive is truncated");
            if (n == 0) continue;
            out.write(buf, 0, n);
            remaining -= n;
        }
        skipTarPadding(in, size);
        long padding = (512 - (size % 512)) % 512;
        if (padding > 0) out.write(new byte[(int) padding]);
    }

    /**
     * Write one sanitized ustar header. Long paths/links use GNU
     * 'L'/'K' longname entries (what tar itself emits); mode and
     * mtime are carried over from the original header when they
     * parse as octal.
     */
    private static void writeTarHeader(OutputStream out, String path,
                                       String link, long size, char type,
                                       byte[] original) throws Exception {
        byte[] pathBytes = path.getBytes("UTF-8");
        byte[] linkBytes = (link == null ? "" : link).getBytes("UTF-8");
        String nameField = path;
        String prefixField = "";
        if (pathBytes.length > 100) {
            String[] split = splitUstarPath(path);
            if (split != null) {
                prefixField = split[0];
                nameField = split[1];
            } else {
                writeLongNameEntry(out, 'L', pathBytes);
                nameField = truncateUtf8(path, 100);
            }
        }
        String linkField = link == null ? "" : link;
        if (linkBytes.length > 100) {
            writeLongNameEntry(out, 'K', linkBytes);
            linkField = truncateUtf8(linkField, 100);
        }
        byte[] header = new byte[512];
        putTarString(header, 0, 100, nameField);
        // Strip setuid/setgid/sticky bits from restored modes.
        putTarOctal(header, 100, 8, tarOctalField(original, 100, 8,
                type == '5' ? 0755 : 0644) & 0777);
        putTarOctal(header, 108, 8, 0);
        putTarOctal(header, 116, 8, 0);
        putTarOctal(header, 124, 12, size);
        putTarOctal(header, 136, 12, tarOctalField(original, 136, 12, 0));
        for (int i = 148; i < 156; i++) header[i] = ' ';
        header[156] = (byte) type;
        putTarString(header, 157, 100, linkField);
        putTarString(header, 257, 6, "ustar");
        header[263] = '0';
        header[264] = '0';
        putTarString(header, 345, 155, prefixField);
        long checksum = 0;
        for (byte b : header) checksum += b & 0xff;
        String sum = Long.toOctalString(checksum);
        byte[] sumBytes = sum.getBytes("UTF-8");
        int sumOff = 148 + Math.max(0, 6 - sumBytes.length);
        System.arraycopy(sumBytes, 0, header, sumOff,
                Math.min(sumBytes.length, 6));
        header[154] = 0;
        header[155] = ' ';
        out.write(header);
    }

    private static void writeLongNameEntry(OutputStream out, char type,
                                           byte[] value) throws Exception {
        byte[] header = new byte[512];
        putTarString(header, 0, 100, "././@LongLink");
        putTarOctal(header, 100, 8, 0644);
        putTarOctal(header, 108, 8, 0);
        putTarOctal(header, 116, 8, 0);
        putTarOctal(header, 124, 12, value.length + 1L);
        putTarOctal(header, 136, 12, 0);
        for (int i = 148; i < 156; i++) header[i] = ' ';
        header[156] = (byte) type;
        putTarString(header, 257, 6, "ustar");
        header[263] = '0';
        header[264] = '0';
        long checksum = 0;
        for (byte b : header) checksum += b & 0xff;
        String sum = Long.toOctalString(checksum);
        byte[] sumBytes = sum.getBytes("UTF-8");
        int sumOff = 148 + Math.max(0, 6 - sumBytes.length);
        System.arraycopy(sumBytes, 0, header, sumOff,
                Math.min(sumBytes.length, 6));
        header[154] = 0;
        header[155] = ' ';
        out.write(header);
        out.write(value);
        out.write(0);
        long total = value.length + 1L;
        long padding = (512 - (total % 512)) % 512;
        if (padding > 0) out.write(new byte[(int) padding]);
    }

    private static String[] splitUstarPath(String path) throws Exception {
        for (int i = path.length() - 1; i > 0; i--) {
            if (path.charAt(i) != '/') continue;
            String prefix = path.substring(0, i);
            String rest = path.substring(i + 1);
            if (!rest.isEmpty()
                    && prefix.getBytes("UTF-8").length <= 155
                    && rest.getBytes("UTF-8").length <= 100) {
                return new String[]{prefix, rest};
            }
        }
        return null;
    }

    private static String truncateUtf8(String value, int maxBytes)
            throws Exception {
        byte[] bytes = value.getBytes("UTF-8");
        if (bytes.length <= maxBytes) return value;
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xc0) == 0x80) end--;
        return new String(bytes, 0, end, "UTF-8");
    }

    private static void putTarString(byte[] header, int off, int len,
                                     String value) throws Exception {
        byte[] bytes = (value == null ? "" : value).getBytes("UTF-8");
        System.arraycopy(bytes, 0, header, off, Math.min(bytes.length, len));
    }

    private static void putTarOctal(byte[] header, int off, int len,
                                    long value) throws Exception {
        String octal = Long.toOctalString(Math.max(0, value));
        byte[] bytes = octal.getBytes("UTF-8");
        int start = off + Math.max(0, len - 1 - bytes.length);
        for (int i = off; i < off + len - 1; i++) header[i] = '0';
        System.arraycopy(bytes, 0, header, start,
                Math.min(bytes.length, len - 1));
        header[off + len - 1] = 0;
    }

    private static long tarOctalField(byte[] block, int off, int len,
                                      long fallback) {
        try {
            String text = tarString(block, off, len).trim();
            if (text.isEmpty()) return fallback;
            return Long.parseLong(text, 8);
        } catch (Throwable e) {
            return fallback;
        }
    }

    private static int readFully(InputStream in, byte[] buf) throws Exception {
        int total = 0;
        while (total < buf.length) {
            int n = in.read(buf, total, buf.length - total);
            if (n == -1) break;
            if (n == 0) continue;
            total += n;
        }
        return total;
    }

    private static boolean isZeroBlock(byte[] block) {
        for (byte b : block) if (b != 0) return false;
        return true;
    }

    private static String tarString(byte[] block, int off, int len)
            throws Exception {
        int end = off;
        while (end < off + len && block[end] != 0) end++;
        return new String(block, off, end - off, "UTF-8");
    }

    private static long tarSize(byte[] block) throws Exception {
        if ((block[124] & 0x80) != 0) {
            // Base-256 (binary) size.
            long value = block[124] & 0x7f;
            for (int i = 125; i < 136; i++) {
                value = (value << 8) | (block[i] & 0xffL);
                if (value > MAX_DATA_TAR_BYTES) return value;
            }
            return value;
        }
        String octal = tarString(block, 124, 12).trim();
        if (octal.isEmpty()) return 0;
        try {
            return Long.parseLong(octal, 8);
        } catch (NumberFormatException e) {
            throw new Exception("clone data archive has a bad entry size");
        }
    }

    private static void verifyTarChecksum(byte[] block) throws Exception {
        String stored = tarString(block, 148, 8).trim();
        long expected;
        try {
            expected = Long.parseLong(stored, 8);
        } catch (NumberFormatException e) {
            throw new Exception("clone data archive has a bad header checksum");
        }
        long unsigned = 0;
        long signed = 0;
        for (int i = 0; i < 512; i++) {
            int b = (i >= 148 && i < 156) ? ' ' : block[i] & 0xff;
            unsigned += b;
            signed += (i >= 148 && i < 156) ? ' ' : block[i];
        }
        if (expected != unsigned && expected != signed) {
            throw new Exception("clone data archive header checksum mismatch");
        }
    }

    private static byte[] readTarData(InputStream in, long size)
            throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        long remaining = size;
        byte[] buf = new byte[8192];
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n == -1) throw new Exception("clone data archive is truncated");
            if (n == 0) continue;
            baos.write(buf, 0, n);
            remaining -= n;
        }
        skipTarPadding(in, size);
        return baos.toByteArray();
    }

    private static void skipTarData(InputStream in, long size)
            throws Exception {
        long remaining = size;
        byte[] buf = new byte[64 * 1024];
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n == -1) throw new Exception("clone data archive is truncated");
            if (n == 0) continue;
            remaining -= n;
        }
        skipTarPadding(in, size);
    }

    private static void skipTarPadding(InputStream in, long size)
            throws Exception {
        long padding = (512 - (size % 512)) % 512;
        while (padding > 0) {
            long skipped = in.skip(padding);
            if (skipped <= 0) {
                if (in.read() == -1) {
                    throw new Exception("clone data archive is truncated");
                }
                skipped = 1;
            }
            padding -= skipped;
        }
    }

    /**
     * Parse pax records into a key/value map. Record lengths are
     * byte lengths, so parsing is byte-based (non-ASCII paths in
     * pax headers must not desync the parser).
     */
    private static Map<String, String> parsePax(byte[] data) throws Exception {
        Map<String, String> records = new LinkedHashMap<>();
        int i = 0;
        while (i < data.length) {
            int space = -1;
            for (int j = i; j < data.length; j++) {
                if (data[j] == ' ') { space = j; break; }
            }
            if (space < 0) {
                throw new Exception("clone data archive has a bad pax header");
            }
            int len;
            try {
                len = Integer.parseInt(
                        new String(data, i, space - i, "UTF-8"));
            } catch (NumberFormatException e) {
                throw new Exception("clone data archive has a bad pax header");
            }
            if (len <= 0 || i + len > data.length || space + 1 >= i + len) {
                throw new Exception("clone data archive has a bad pax header");
            }
            String record = new String(data, space + 1,
                    i + len - (space + 1), "UTF-8");
            if (record.endsWith("\n")) {
                record = record.substring(0, record.length() - 1);
            }
            int eq = record.indexOf('=');
            if (eq > 0) {
                records.put(record.substring(0, eq),
                        record.substring(eq + 1));
            }
            i += len;
        }
        return records;
    }

    private static void validateTarPath(String path) throws Exception {
        if (path == null || path.isEmpty()) {
            throw new Exception("clone data archive has an empty entry path");
        }
        if (path.startsWith("/") || path.startsWith("\\")) {
            throw new Exception("clone data archive has an absolute path: "
                    + path);
        }
        for (String segment : path.split("/")) {
            if (segment.equals("..")) {
                throw new Exception("clone data archive path escapes the "
                        + "data directory: " + path);
            }
        }
    }

    private static String normalizeTarPath(String path) {
        List<String> parts = new ArrayList<>();
        for (String segment : path.split("/")) {
            if (segment.isEmpty() || segment.equals(".")) continue;
            parts.add(segment);
        }
        StringBuilder joined = new StringBuilder();
        for (String part : parts) {
            if (joined.length() > 0) joined.append('/');
            joined.append(part);
        }
        return joined.toString();
    }

    private static void validateSymlinkTarget(String linkPath, String target)
            throws Exception {
        if (target == null || target.isEmpty()
                || target.startsWith("/") || target.startsWith("\\")) {
            throw new Exception("clone data archive symlink has an unsafe "
                    + "target: " + linkPath);
        }
        // Resolve target relative to the symlink's directory,
        // lexically; it must stay inside the data directory.
        List<String> parts = new ArrayList<>();
        int slash = linkPath.lastIndexOf('/');
        if (slash > 0) {
            for (String segment : linkPath.substring(0, slash).split("/")) {
                if (!segment.isEmpty() && !segment.equals(".")) {
                    parts.add(segment);
                }
            }
        }
        for (String segment : target.split("/")) {
            if (segment.isEmpty() || segment.equals(".")) continue;
            if (segment.equals("..")) {
                if (parts.isEmpty()) {
                    throw new Exception("clone data archive symlink escapes "
                            + "the data directory: " + linkPath);
                }
                parts.remove(parts.size() - 1);
            } else {
                parts.add(segment);
            }
        }
    }

    /** Regenerated device cert still parsed as expired (encoder bug). */
    private static final class ExpiredKeyException extends Exception {
        ExpiredKeyException(String message) { super(message); }
    }

    private void ensureKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        String alias = deviceKeyAlias();
        boolean replacing = false;
        if (ks.containsAlias(alias)) {
            java.security.cert.Certificate existing =
                    ks.getCertificate(alias);
            if (existing instanceof X509Certificate
                    && SigningKeyFile.isCurrentlyValid(
                            (X509Certificate) existing)) {
                return; // valid key: never touch it
            }
            replacing = true;
        }
        // Generate under a NEW alias first; the old (expired) key
        // is deleted only after the replacement verifies. A failed
        // generation leaves the old key untouched.
        String newAlias = replacing
                ? KEY_ALIAS + "-" + UUID.randomUUID() : alias;
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            gen.initialize(new KeyGenParameterSpec.Builder(newAlias,
                    KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(
                            new RSAKeyGenParameterSpec(2048,
                                    RSAKeyGenParameterSpec.F4))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setSignaturePaddings(
                            KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                    .setCertificateSubject(
                            new X500Principal("CN=LocalCloneApp"))
                    .setCertificateSerialNumber(
                            java.math.BigInteger.valueOf(1))
                    .setCertificateNotBefore(
                            SigningKeyFile.validityStart())
                    .setCertificateNotAfter(
                            SigningKeyFile.deviceValidityEnd())
                    .build());
            gen.generateKeyPair();
            java.security.cert.Certificate created =
                    ks.getCertificate(newAlias);
            if (!(created instanceof X509Certificate)
                    || !SigningKeyFile.isCurrentlyValid(
                            (X509Certificate) created)) {
                // Log-only note (0.27.14): never toasted. The
                // software key signs clones exactly the same.
                throw new ExpiredKeyException(
                        "Device key certificate was encoded with an "
                        + "expired date by this phone; using the "
                        + "exportable software key (valid until "
                        + "2077-12-31). The old device key was "
                        + "left untouched.");
            }
        } catch (Throwable e) {
            try { ks.deleteEntry(newAlias); } catch (Throwable ignored) {}
            if (e instanceof Exception) throw (Exception) e;
            throw new Exception(errMsg(e));
        }
        if (replacing) {
            if (!keyPrefs().edit().putString("deviceAlias", newAlias)
                    .commit()) {
                // Old alias still referenced by prefs: delete the
                // NEW entry, never the old key.
                try { ks.deleteEntry(newAlias); } catch (Throwable ignored) {}
                throw new Exception("The new device signing key "
                        + "could not be recorded, so the old key was "
                        + "kept. Check storage and try again.");
            }
            try { ks.deleteEntry(alias); } catch (Throwable ignored) {}
            synchronized (keyLock) {
                cachedHolder = null;
                cachedMode = null;
            }
            setKeyWarning("The old signing certificate was expired "
                    + "and has been replaced with a new device key "
                    + "valid until 2049-12-31. New clones have a "
                    + "different "
                    + "signature; clones made with the old key "
                    + "cannot be updated by them.");
        }
    }
}
