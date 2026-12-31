package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Local basic-clone engine: rename package + label, apply clone
 * options (version, orientation, permissions, debuggable,
 * hide-from-launcher, icon processing), rebuild ZIP with alignment,
 * re-sign (APK Signature Schemes v1+v2+v3). Pure Java, no Android
 * dependencies, so it can be unit-tested on a desktop JVM.
 */
public final class CloneEngine {
    private CloneEngine() {}

    /**
     * A split merge cannot be done safely (resource id collisions,
     * unmergeable split manifest/resources, ...). Bridge/frontend
     * should catch this specific type and fall back to session
     * install (cloning each part separately) instead of treating it
     * as a generic clone failure. No output file is produced.
     */
    public static final class MergeFailedException extends IOException {
        public MergeFailedException(String message) { super(message); }
        public MergeFailedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class Metadata {
        public String packageName;
        public int versionCode = -1;
        public int versionCodeMajor = 0;
        /**
         * Long version code (versionCodeMajor << 32 | versionCode),
         * matching PackageManager.getLongVersionCode(). Bridge should
         * store/compare this, not the int, or apps with
         * versionCodeMajor > 0 always look like they have an update.
         */
        public long versionCodeLong = -1;
        public String versionName;
        public String label;
        public final List<String> permissions = new ArrayList<>();
        /** Components: [type, name, bootReceiver(0/1), launcher(0/1)]. */
        public final List<String[]> components = new ArrayList<>();
        /** Replaceable launcher-icon bitmap entries found in the APK. */
        public int iconEntryCount;
        /** Launcher icon entries in formats we cannot process (WebP/XML). */
        public int unprocessableIconCount;
        /** Split name (manifest split="..."); null for a base APK. */
        public String splitName;
        /** Adaptive icon XML entries (mipmap-anydpi-v26/ic_launcher*.xml). */
        public int adaptiveIconCount;
        /** WebP launcher icon entries (processed via platform codec). */
        public int webpIconCount;
        /** Vector drawable launcher icon entries (recolor-only). */
        public int vectorIconCount;
        /** Stage 13 discovered resources: [name, #AARRGGBB]. */
        public final List<String[]> colors = new ArrayList<>();
        /** Stage 13 discovered resources: [name, value]. */
        public final List<String[]> strings = new ArrayList<>();
        /** Stage 14 intent filters: [key, type, component, actions,
         *  categories, dataSummary, deepLink(0/1), launcher(0/1)]. */
        public final List<String[]> intentFilters = new ArrayList<>();
        /** Stage 14 replaceable drawable entries: [entryName, sizeBytes]. */
        public final List<String[]> drawables = new ArrayList<>();
        /** Stage 15 locales with string resources, e.g. "in", "en-US". */
        public final List<String> locales = new ArrayList<>();
        /** Stage 15 splash/window-background drawable entries found. */
        public int splashEntryCount;
        /** Stage 23: uses-sdk values; -1 when absent. */
        public int minSdkVersion = -1;
        public int targetSdkVersion = -1;
        /** Stage 23: application android:theme resource id; 0 absent. */
        public int themeResId;
        /** 0.27.17 EchoApp metadata stamp read-back. */
        public boolean echoStamped;
        public String echoOriginalPackage;
        public int echoCloneNumber = -1;
        public String echoStampOptions;
        public String echoStampName;
    }

    public static Metadata readMetadata(File apk) throws IOException {
        byte[] manifest = readEntry(apk, "AndroidManifest.xml", 16L * 1024 * 1024);
        if (manifest == null) throw new IOException("AndroidManifest.xml not found");
        Axml.Metadata m = Axml.parse(manifest).metadata();
        Metadata out = new Metadata();
        out.packageName = m.packageName;
        out.versionCode = m.versionCode;
        out.versionCodeMajor = m.versionCodeMajor;
        out.versionCodeLong = m.versionCodeLong;
        out.versionName = m.versionName;
        out.label = m.label;
        out.permissions.addAll(m.permissions);
        out.components.addAll(m.components);
        out.intentFilters.addAll(m.intentFilters);
        out.splitName = m.splitName;
        out.minSdkVersion = m.minSdkVersion;
        out.targetSdkVersion = m.targetSdkVersion;
        out.themeResId = m.themeResId;
        out.echoStamped = m.echoStamped;
        out.echoOriginalPackage = m.echoOriginalPackage;
        out.echoCloneNumber = m.echoCloneNumber;
        out.echoStampOptions = m.echoStampOptions;
        out.echoStampName = m.echoStampName;
        try {
            byte[] arsc = readEntry(apk, "resources.arsc", 128L * 1024 * 1024);
            if (arsc != null) {
                out.locales.addAll(Arsc.locales(arsc));
                for (Arsc.ResourceInfo r : Arsc.resources(arsc, 40000)) {
                    // Cap metadata lists so a crafted table cannot
                    // flood memory/UI (round-2).
                    if ("color".equals(r.type)) {
                        if (out.colors.size() < 20000) out.colors.add(new String[]{r.name, r.value});
                    } else if (out.strings.size() < 20000) {
                        out.strings.add(new String[]{r.name, r.value});
                    }
                }
            }
        } catch (IOException e) {
            // Duplicate resources.arsc is ambiguous, not best-effort.
            if (e.getMessage() != null
                    && e.getMessage().contains("duplicate resources.arsc")) {
                throw e;
            }
        } catch (Exception | OutOfMemoryError ignored) {
            // Resource discovery is best-effort; a huge/malformed
            // table must not take metadata reading down with it.
        }
        java.util.Set<String> resolvedIcons = resolveIconEntries(apk, null);
        try (ZipFile zip = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            int scanned = 0;
            while (entries.hasMoreElements()) {
                if (++scanned > 200000) break; // metadata scan cap
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (isSplashEntry(name)) out.splashEntryCount++;
                if (isDrawableEntry(name) && !resolvedIcons.contains(name)
                        && out.drawables.size() < 20000) {
                    out.drawables.add(new String[]{name,
                            String.valueOf(entry.getSize())});
                }
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                if (AdaptiveIcon.isAdaptiveIconXml(name)) out.adaptiveIconCount++;
                if (isLauncherIconEntry(name) || resolvedIcons.contains(name)) {
                    if (lower.endsWith(".png")) out.iconEntryCount++;
                    else if (lower.endsWith(".webp")) out.webpIconCount++;
                    else if (lower.endsWith(".xml")) {
                        // Classify by content: obfuscated names hide
                        // whether this is the adaptive icon itself or
                        // a vector part (foreground/monochrome).
                        boolean adaptive = AdaptiveIcon.isAdaptiveIconXml(name);
                        if (!adaptive && resolvedIcons.contains(name)) {
                            try (InputStream in = zip.getInputStream(entry)) {
                                adaptive = AdaptiveIcon.isAdaptiveIconContent(
                                        readAll(in, 16L * 1024 * 1024));
                            } catch (Exception ignored) {
                            }
                        }
                        if (adaptive) {
                            if (!AdaptiveIcon.isAdaptiveIconXml(name)) {
                                out.adaptiveIconCount++;
                            }
                        } else {
                            out.vectorIconCount++;
                        }
                    } else if (!AdaptiveIcon.isAdaptiveIconXml(name)) {
                        out.unprocessableIconCount++;
                    }
                }
            }
        }
        return out;
    }

    /**
     * Stage 22: resolve the real launcher-icon entries through
     * manifest android:icon/roundIcon -> resources.arsc -> file
     * paths, then through adaptive-icon / layer-list XML drawable
     * references (foreground/background/monochrome). Real apps
     * obfuscate entry names (res/xx.png), so the name heuristic
     * alone finds nothing and icon edits silently do nothing.
     * Color ids found along the way go to colorIdsOut when given.
     */
    /** Manifest icon/roundIcon resource ids of one APK (base part).
     *  The bridge passes these to every split part via
     *  CloneOptions.knownIconResIds so density splits repoint the
     *  same icon resource in their own table (0.27.9). */
    public static java.util.Set<Integer> manifestIconResIds(File apk) {
        try {
            byte[] manifest = readEntry(apk, "AndroidManifest.xml",
                    16L * 1024 * 1024);
            if (manifest == null) return new java.util.HashSet<>();
            return Axml.parse(manifest).iconResourceIds();
        } catch (Exception e) {
            return new java.util.HashSet<>();
        }
    }

    static java.util.Set<String> resolveIconEntries(
            File apk, java.util.Set<Integer> colorIdsOut) {
        return resolveIconEntries(apk, colorIdsOut, null);
    }

    static java.util.Set<String> resolveIconEntries(
            File apk, java.util.Set<Integer> colorIdsOut,
            java.util.Set<Integer> knownIconIds) {
        java.util.Set<String> paths = new java.util.HashSet<>();
        try {
            byte[] manifest = readEntry(apk, "AndroidManifest.xml",
                    16L * 1024 * 1024);
            byte[] arsc = readEntry(apk, "resources.arsc",
                    128L * 1024 * 1024);
            if (manifest == null || arsc == null) return paths;
            java.util.Set<Integer> pending =
                    Axml.parse(manifest).iconResourceIds();
            if (knownIconIds != null) pending.addAll(knownIconIds);
            java.util.Set<Integer> seenIds = new java.util.HashSet<>();
            java.util.Set<String> seenXml = new java.util.HashSet<>();
            for (int depth = 0; depth < 5 && !pending.isEmpty(); depth++) {
                pending.removeAll(seenIds);
                if (pending.isEmpty()) break;
                seenIds.addAll(pending);
                if (colorIdsOut != null) {
                    colorIdsOut.addAll(Arsc.colorResIds(arsc, pending));
                }
                java.util.Map<Integer, java.util.List<String>> resolved =
                        Arsc.filePathsForResIds(arsc, pending);
                java.util.Set<Integer> next = new java.util.HashSet<>();
                for (java.util.List<String> ps : resolved.values()) {
                    for (String path : ps) {
                        if (paths.size() >= 512) break;
                        paths.add(path);
                        if (path.toLowerCase(java.util.Locale.ROOT).endsWith(".xml")
                                && seenXml.add(path)) {
                            byte[] xml = readEntry(apk, path,
                                    16L * 1024 * 1024);
                            if (xml != null) {
                                next.addAll(AdaptiveIcon.drawableRefIds(xml));
                            }
                        }
                    }
                }
                pending = next;
            }
            // Heuristic adaptive XMLs may reference parts even when
            // the manifest icon points at a legacy bitmap.
            try (ZipFile zip = new ZipFile(apk)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                java.util.Set<Integer> extra = new java.util.HashSet<>();
                int scanned = 0;
                while (entries.hasMoreElements()) {
                    if (++scanned > 200000 || paths.size() >= 512) break;
                    ZipEntry e = entries.nextElement();
                    if (!AdaptiveIcon.isAdaptiveIconXml(e.getName())) continue;
                    paths.add(e.getName());
                    try (InputStream in = zip.getInputStream(e)) {
                        extra.addAll(AdaptiveIcon.drawableRefIds(
                                readAll(in, 16L * 1024 * 1024)));
                    }
                }
                extra.removeAll(seenIds);
                if (!extra.isEmpty()) {
                    if (colorIdsOut != null) {
                        colorIdsOut.addAll(Arsc.colorResIds(arsc, extra));
                    }
                    for (java.util.List<String> ps
                            : Arsc.filePathsForResIds(arsc, extra).values()) {
                        paths.addAll(ps);
                    }
                }
            }
        } catch (Exception | OutOfMemoryError ignored) {
            // Best-effort; name heuristic still applies.
        }
        return paths;
    }

    /**
     * Launcher icon bitmap entries we can replace. Heuristic: files
     * under res/mipmap-* or res/drawable-* whose name mentions the
     * launcher icon (ic_launcher, ic_launcher_round, launcher_icon...).
     * Adaptive-icon XML drawables are not bitmaps and cannot be
     * recolored this way; they are counted as unprocessable.
     */
    static boolean isLauncherIconEntry(String name) {
        if (!name.startsWith("res/")) return false;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        String base = lower.substring(lower.lastIndexOf('/') + 1);
        // ic_app_icon*, not ic_apple (Apple sign-in drawable,
        // device log 2026-12-30: reported as a kept icon entry).
        if (!lower.contains("launcher") && !base.startsWith("app_icon")
                && !base.startsWith("ic_app_icon")
                && !base.startsWith("ic_appicon")
                && !lower.contains("monochrome")) return false;
        return lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".xml");
    }

    /**
     * Replaceable drawable bitmap entries (stage 14): PNG/WebP under
     * res/drawable* that are not launcher icons. Nine-patch (.9.png)
     * is excluded because resizing would break its patch regions.
     */
    static boolean isDrawableEntry(String name) {
        if (!name.startsWith("res/drawable")) return false;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".9.png")) return false;
        if (!lower.endsWith(".png") && !lower.endsWith(".webp")) return false;
        return !isLauncherIconEntry(name);
    }

    /** Splash / window-background drawable entries (stage 15). */
    static boolean isSplashEntry(String name) {
        // Drawable/mipmap only: a layout or menu XML that merely
        // has "splash" in its name is not a patchable splash
        // drawable and must not be counted as one.
        if (!name.startsWith("res/drawable")
                && !name.startsWith("res/mipmap")) return false;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (!lower.contains("splash") && !lower.contains("window_background")
                && !lower.contains("windowbackground")
                && !lower.contains("launch_screen")
                && !lower.contains("launchscreen")
                && !lower.contains("starting_window")
                && !lower.contains("startingwindow")
                && !lower.contains("boot_screen")
                && !lower.contains("startup_screen")) {
            return false;
        }
        // Nine-patch splash images keep their patch regions; a
        // resized/solid replacement would break them.
        if (lower.endsWith(".9.png")) return false;
        return lower.endsWith(".png") || lower.endsWith(".webp")
                || lower.endsWith(".xml");
    }

    /** Largest launcher-icon PNG in the APK, or null. For UI preview. */
    public static byte[] readLargestIconPng(File apk) throws IOException {
        // Scan capped; choose by declared size and read only the
        // winner (reading every icon entry is the expensive part).
        ZipEntry bestEntry = null;
        try (ZipFile zip = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            int scanned = 0;
            while (entries.hasMoreElements()) {
                if (++scanned > 200000) break;
                ZipEntry e = entries.nextElement();
                if (isLauncherIconEntry(e.getName())
                        && e.getName().toLowerCase(
                                java.util.Locale.ROOT).endsWith(".png")
                        && e.getSize() > 0
                        && e.getSize() <= 16L * 1024 * 1024
                        && (bestEntry == null
                            || e.getSize() > bestEntry.getSize())) {
                    bestEntry = e;
                }
            }
            if (bestEntry == null) return null;
            try (InputStream in = zip.getInputStream(bestEntry)) {
                return readAll(in, 16L * 1024 * 1024);
            }
        }
    }

    /** Produce a cloned APK at outFile (package + label only). */
    public static void cloneApk(File input, File outFile, String oldPkg, String newPkg,
                                String newLabel, PrivateKey key, X509Certificate cert)
            throws Exception {
        CloneOptions opts = new CloneOptions();
        opts.newLabel = newLabel;
        cloneApk(input, outFile, oldPkg, newPkg, opts, key, cert);
    }

    /** Produce a cloned APK at outFile with clone options. */
    public static CloneOptions.Result cloneApk(File input, File outFile, String oldPkg,
                                               String newPkg, CloneOptions opts,
                                               PrivateKey key, X509Certificate cert)
            throws Exception {
        try {
            return cloneApkInternal(input, outFile, oldPkg, newPkg, opts,
                    key, cert);
        } catch (OutOfMemoryError e) {
            // Engine boundary (stage 17, K2): a malformed/huge APK
            // must fail with a clean error, not crash the app.
            throw new IOException("not enough memory to clone this APK "
                    + "(it may be malformed or too large)", e);
        }
    }

    private static CloneOptions.Result cloneApkInternal(
            File input, File outFile, String oldPkg, String newPkg,
            CloneOptions opts, PrivateKey key, X509Certificate cert)
            throws Exception {
        validatePackages(oldPkg, newPkg);
        checkInputOutput(java.util.Collections.singletonList(input), outFile);
        manifestMetadata(input, oldPkg); // oldPkg must match the manifest
        ApkSigner.validateKeyCert(key, cert);
        // Work on a copy: preset application and the adaptive-icon
        // prescan mutate options, and that internal state must not
        // leak into the caller's object or the next clone (S-11).
        opts = opts == null ? new CloneOptions() : opts.copy();
        String presetWarning = opts.applyPreset();
        validateOptions(opts);
        List<String> prescanWarnings = prescanIcons(
                java.util.Collections.singletonList(input), opts);
        Transform transform = new Transform(oldPkg, newPkg, opts);
        if (presetWarning != null) transform.result.warnings.add(presetWarning);
        transform.result.warnings.addAll(prescanWarnings);
        transform.result.presetApplied = opts.preset;
        try (ZipFile zip = new ZipFile(input)) {
            List<ZipRebuild.Source> sources = ZipRebuild.collect(input, zip);
            transform.prepareSlim(sourceNames(sources));
            addVectorReplaceEntry(sources, opts);
            buildAndSign(sources, outFile, transform, key, cert);
        }
        finishResult(opts, transform);
        return transform.result;
    }

    /** Range-check clone options; invalid values fail cleanly. */
    static void validateOptions(CloneOptions opts) throws IOException {
        if (opts.versionCode < -1 || opts.versionCode == 0) {
            throw new IOException("versionCode override must be at "
                    + "least 1 (or unset): " + opts.versionCode);
        }
        if (opts.versionCodeLong < -1 || opts.versionCodeLong == 0
                || (opts.versionCodeLong >> 32) > Integer.MAX_VALUE) {
            throw new IOException("versionCodeLong override out of range: "
                    + opts.versionCodeLong);
        }
        if (opts.orientation < -2 || opts.orientation > 14) {
            throw new IOException("screen orientation out of range: "
                    + opts.orientation);
        }
        if (opts.iconTintRgb < -1 || opts.iconTintRgb > 0xffffff) {
            throw new IOException("icon tint color out of range");
        }
        if (opts.splashColorRgb < -1 || opts.splashColorRgb > 0xffffff) {
            throw new IOException("splash color out of range");
        }
        if (opts.iconBadgeNumber < 0) {
            throw new IOException("icon badge number out of range");
        }
        String mode = opts.nativeHooksMode == null
                ? "essential" : opts.nativeHooksMode;
        if (!"essential".equals(mode) && !"full".equals(mode)
                && !"disable".equals(mode)) {
            throw new IOException("unknown native hooks mode: " + mode);
        }
        if (opts.deviceAbi != null
                && !opts.deviceAbi.trim().matches("[A-Za-z0-9._-]+")) {
            throw new IOException("invalid device ABI: " + opts.deviceAbi);
        }
        if (opts.minSdkOverride < -1 || opts.minSdkOverride == 0
                || opts.minSdkOverride > 100) {
            throw new IOException("minSdk override out of range: "
                    + opts.minSdkOverride);
        }
        if (opts.targetSdkOverride < -1 || opts.targetSdkOverride == 0
                || opts.targetSdkOverride > 100) {
            throw new IOException("targetSdk override out of range: "
                    + opts.targetSdkOverride);
        }
    }

    /**
     * Stage 15: merge base + split APKs into ONE cloned APK.
     * Split dex entries are renamed to free classesN.dex indices
     * (never dropped); META-INF/services files are merged line-wise;
     * split manifest components/permissions/meta-data are
     * transplanted into the base manifest; resources.arsc tables are
     * merged with collision checks. When any of that cannot be done
     * safely, MergeFailedException is thrown and no output is
     * produced: the caller should fall back to session install.
     * Other duplicate entries: base wins, except split res/ and lib/
     * entries which win over base; every duplicate is warned about.
     * Clone options apply once to the merged result. Some apps may
     * break merged (they expect split loading); the UI warns and
     * session install remains the default.
     */
    public static CloneOptions.Result mergeCloneApks(List<File> inputs, File outFile,
                                                     String oldPkg, String newPkg,
                                                     CloneOptions opts,
                                                     PrivateKey key,
                                                     X509Certificate cert)
            throws Exception {
        try {
            return mergeCloneApksInternal(inputs, outFile, oldPkg, newPkg,
                    opts, key, cert);
        } catch (OutOfMemoryError e) {
            throw new MergeFailedException(
                    "not enough memory to merge these APK parts; use "
                            + "session install instead of merging", e);
        } catch (IllegalArgumentException e) {
            // Parser failures during a merge are merge failures:
            // the caller falls back to session install (S-2).
            throw new MergeFailedException(
                    "split parts could not be merged safely ("
                            + e.getMessage() + "); use session install "
                            + "instead of merging", e);
        }
    }

    private static CloneOptions.Result mergeCloneApksInternal(
            List<File> inputs, File outFile, String oldPkg, String newPkg,
            CloneOptions opts, PrivateKey key, X509Certificate cert)
            throws Exception {
        if (inputs == null || inputs.isEmpty()) {
            throw new IOException("no APK parts to merge");
        }
        validatePackages(oldPkg, newPkg);
        checkInputOutput(inputs, outFile);
        java.util.Set<String> seenInputs = new java.util.HashSet<>();
        for (File input : inputs) {
            if (!seenInputs.add(input.getCanonicalPath())) {
                throw new MergeFailedException(
                        "the same APK part was supplied twice for merging");
            }
        }
        Axml.Metadata baseMeta = manifestMetadata(inputs.get(0), oldPkg);
        if (baseMeta.splitName != null && !baseMeta.splitName.isEmpty()) {
            throw new MergeFailedException("the first APK part is a split (\""
                    + baseMeta.splitName + "\"), not the base APK; "
                    + "merge needs the base first");
        }
        // Validate every non-base part really is a split (S-5): a
        // second base APK or a duplicated split name means the part
        // selection is wrong, and merging would produce a wrong APK
        // instead of falling back to session install.
        List<byte[]> splitManifests = new ArrayList<>();
        java.util.Set<String> seenSplitNames = new java.util.HashSet<>();
        for (int i = 1; i < inputs.size(); i++) {
            Axml.Metadata splitMeta;
            byte[] manifest;
            try {
                splitMeta = manifestMetadata(inputs.get(i), oldPkg);
                manifest = readEntry(inputs.get(i), "AndroidManifest.xml",
                        64L * 1024 * 1024);
            } catch (IOException e) {
                throw new MergeFailedException(
                        "a split part could not be read for merging ("
                                + e.getMessage() + ")", e);
            }
            if (splitMeta.splitName == null
                    || splitMeta.splitName.trim().isEmpty()) {
                throw new MergeFailedException(
                        "APK part " + (i + 1) + " (" + inputs.get(i).getName()
                                + ") is not a split (no split name in its "
                                + "manifest); merge needs one base APK "
                                + "followed by split APKs");
            }
            // Android requires every part of a split install to
            // carry the same versionCode; a mismatched set is the
            // wrong selection and must fall back, not merge wrong.
            if (splitMeta.versionCodeLong != baseMeta.versionCodeLong) {
                throw new MergeFailedException(
                        "split part \"" + splitMeta.splitName
                        + "\" has versionCode "
                        + splitMeta.versionCodeLong
                        + " but the base has "
                        + baseMeta.versionCodeLong
                        + "; merge needs parts from the same app version"
                        + " -- use session install with matching parts");
            }
            if (!seenSplitNames.add(splitMeta.splitName)) {
                throw new MergeFailedException(
                        "two APK parts claim the same split name \""
                                + splitMeta.splitName + "\"; merge needs "
                                + "each split only once");
            }
            if (manifest == null) {
                throw new MergeFailedException(
                        "a split part has no AndroidManifest.xml");
            }
            splitManifests.add(manifest);
        }
        // Engine-level signer check (bridge also checks): every part
        // must carry the identical signer set, multi-signer included.
        // Unsigned/unreadable parts refuse merge -> session install.
        java.util.Set<String> baseSigners =
                ApkSigner.signerFingerprints(inputs.get(0));
        if (baseSigners.isEmpty()) {
            throw new MergeFailedException(
                    "the base APK signer could not be read; merge needs "
                            + "signed parts from one app -- use session "
                            + "install instead of merging");
        }
        for (int i = 1; i < inputs.size(); i++) {
            java.util.Set<String> partSigners =
                    ApkSigner.signerFingerprints(inputs.get(i));
            if (!partSigners.equals(baseSigners)) {
                throw new MergeFailedException(
                        "split part " + (i + 1) + " is signed by a "
                                + "different key than the base; merge "
                                + "needs parts from the same app -- use "
                                + "session install with matching parts");
            }
        }
        ApkSigner.validateKeyCert(key, cert);
        opts = opts == null ? new CloneOptions() : opts.copy();
        String presetWarning = opts.applyPreset();
        validateOptions(opts);
        opts.mergeSplits = true;
        // Configuration splits (config.<abi/density/language>) merged
        // into one APK carry every configuration at once: bigger,
        // and the app may pick a configuration it would not have
        // been installed with. Warn; session install stays safer.
        java.util.List<String> configSplits = new ArrayList<>();
        for (String splitName : seenSplitNames) {
            if (splitName.startsWith("config.")) {
                configSplits.add(splitName);
            }
        }
        List<String> prescanWarnings = prescanIcons(inputs, opts);
        Transform transform = new Transform(oldPkg, newPkg, opts);
        transform.splitManifests = splitManifests;
        CloneOptions.Result result = transform.result;
        if (presetWarning != null) result.warnings.add(presetWarning);
        result.warnings.addAll(prescanWarnings);
        result.presetApplied = opts.preset;
        result.mergedParts = inputs.size();
        if (!configSplits.isEmpty()) {
            result.warnings.add("Merged APK includes configuration "
                    + "split(s) " + String.join(", ", configSplits)
                    + ": every configuration ships in one file, so the "
                    + "clone is larger and may load a configuration it "
                    + "would not have been installed with. Session "
                    + "install (no merge) is the safer path.");
        }

        // Merge resource tables first (base + splits). A base without
        // resources.arsc keeps the split table instead of losing it.
        // All tables plus the merged table live in RAM together, so
        // cap their total, not just each part (stage 17).
        List<byte[]> tables = new ArrayList<>();
        long totalTableBytes = 0;
        for (File input : inputs) {
            byte[] table;
            try {
                table = readEntry(input, "resources.arsc",
                        512L * 1024 * 1024);
            } catch (IOException e) {
                throw new MergeFailedException(
                        "split resources could not be read for merging ("
                                + e.getMessage() + ")", e);
            }
            if (table != null) totalTableBytes += table.length;
            tables.add(table);
        }
        if (totalTableBytes > 512L * 1024 * 1024) {
            throw new MergeFailedException(
                    "split resource tables total " + totalTableBytes
                            + " bytes, too large to merge in memory; use "
                            + "session install instead of merging");
        }
        boolean anyArsc = false;
        for (byte[] t : tables) if (t != null) anyArsc = true;
        if (anyArsc && inputs.size() > 1) {
            transform.mergedArsc = Arsc.merge(tables, result);
        } else if (anyArsc) {
            transform.mergedArsc = tables.get(0);
        }

        List<ZipFile> openZips = new ArrayList<>();
        try {
            java.util.LinkedHashMap<String, ZipRebuild.Source> chosen =
                    new java.util.LinkedHashMap<>();
            java.util.Set<Integer> usedDexIndices = new java.util.HashSet<>();
            List<String> duplicateWarnings = new ArrayList<>();
            for (int part = 0; part < inputs.size(); part++) {
                ZipFile zip;
                try {
                    zip = new ZipFile(inputs.get(part));
                } catch (IOException e) {
                    throw new MergeFailedException(
                            "an APK part could not be opened for merging ("
                                    + e.getMessage() + ")", e);
                }
                openZips.add(zip);
                java.util.Map<String, Integer> nameTotals =
                        new java.util.HashMap<>();
                Enumeration<? extends ZipEntry> countEntries = zip.entries();
                while (countEntries.hasMoreElements()) {
                    ZipEntry e = countEntries.nextElement();
                    if (!e.isDirectory()) {
                        nameTotals.merge(e.getName(), 1, Integer::sum);
                    }
                }
                java.util.Map<String, Integer> nameSeen =
                        new java.util.HashMap<>();
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    int occurrence = entry.isDirectory() ? 0
                            : nameSeen.merge(name, 1, Integer::sum) - 1;
                    if (entry.isDirectory() || ZipRebuild.isSignatureFile(name)) {
                        continue;
                    }
                    if (part > 0 && (name.equals("AndroidManifest.xml")
                            || name.equals("resources.arsc"))) {
                        continue; // base manifest + merged resources only
                    }
                    ZipRebuild.Source source = ZipRebuild.fromZipEntry(
                            zip, entry, inputs.get(part), occurrence,
                            nameTotals.getOrDefault(name, 1));
                    Integer dexIndex = dexIndex(name);
                    if (dexIndex != null) {
                        if (!usedDexIndices.contains(dexIndex)) {
                            usedDexIndices.add(dexIndex);
                            if (chosen.putIfAbsent(name, source) != null) {
                                duplicateWarnings.add(name);
                                result.mergedDuplicatesResolved++;
                            }
                        } else {
                            // Split dex would collide: rename to the
                            // next free classesN.dex index instead of
                            // dropping the split's code.
                            int free = 2;
                            while (usedDexIndices.contains(free)) free++;
                            usedDexIndices.add(free);
                            String renamed = "classes" + free + ".dex";
                            chosen.put(renamed, renamedSource(source, renamed));
                            duplicateWarnings.add(name + " (renamed to "
                                    + renamed + ")");
                            result.mergedDexRenamed++;
                            result.mergedDuplicatesResolved++;
                        }
                        continue;
                    }
                    if (name.startsWith("META-INF/services/")
                            && chosen.containsKey(name)) {
                        // Merge service provider lists line-wise.
                        byte[] merged;
                        try {
                            merged = mergeServiceFiles(
                                    readSource(chosen.get(name)),
                                    readSource(source), result);
                        } catch (IOException e) {
                            throw new MergeFailedException(
                                    "service provider lists could not be "
                                            + "merged (" + e.getMessage()
                                            + ")", e);
                        }
                        chosen.put(name, bytesSource(name, merged));
                        result.mergedServices++;
                        result.mergedDuplicatesResolved++;
                        continue;
                    }
                    ZipRebuild.Source existing = chosen.get(name);
                    if (existing == null) {
                        chosen.put(name, source);
                    } else {
                        result.mergedDuplicatesResolved++;
                        duplicateWarnings.add(name);
                        String lowerName = name.toLowerCase(
                                java.util.Locale.ROOT);
                        boolean splitWins = part > 0
                                && (lowerName.startsWith("res/")
                                        || lowerName.startsWith("lib/"));
                        if (splitWins) chosen.put(name, source);
                    }
                }
            }
            if (!duplicateWarnings.isEmpty()) {
                int shown = Math.min(5, duplicateWarnings.size());
                result.warnings.add(duplicateWarnings.size()
                        + " duplicate entr"
                        + (duplicateWarnings.size() == 1 ? "y was" : "ies were")
                        + " resolved during merge (base wins, except split "
                        + "res/ and lib/): "
                        + String.join(", ", duplicateWarnings.subList(0, shown))
                        + (duplicateWarnings.size() > shown ? ", ..." : ""));
            }
            // Base had no resources.arsc but a split did: insert the
            // (merged) table as a new entry.
            if (transform.mergedArsc != null
                    && !chosen.containsKey("resources.arsc")) {
                chosen.put("resources.arsc",
                        bytesSource("resources.arsc", transform.mergedArsc));
            }
            List<ZipRebuild.Source> sources =
                    new ArrayList<>(chosen.values());
            transform.prepareSlim(sourceNames(sources));
            addVectorReplaceEntry(sources, opts);
            result.mergedEntries = sources.size();
            try {
                buildAndSign(sources, outFile, transform, key, cert);
            } catch (MergeFailedException e) {
                throw e;
            } catch (Exception e) {
                // Entry-size caps, unsupported compression and other
                // build failures specific to the merged set are
                // merge failures: session install clones parts
                // separately and may succeed (S-2).
                throw new MergeFailedException(
                        "merged APK could not be built (" + e.getMessage()
                                + "); use session install instead", e);
            }
        } finally {
            for (ZipFile zip : openZips) {
                try { zip.close(); } catch (Exception ignored) {}
            }
        }
        result.log.add("Merged " + result.mergedParts + " parts into one APK ("
                + result.mergedEntries + " entries, "
                + result.mergedDuplicatesResolved + " duplicates resolved, "
                + result.mergedDexRenamed + " dex renamed, "
                + result.mergedServices + " service files merged).");
        result.warnings.add("Merged split APK: some apps expect split loading "
                + "and may not run merged. If it fails, clone again without "
                + "merging (session install).");
        finishResult(opts, transform);
        return result;
    }

    /** classes.dex -> 1, classesN.dex -> N, else null. */
    private static Integer dexIndex(String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("classes(\\d*)\\.dex").matcher(name);
        if (!m.matches()) return null;
        if (m.group(1).isEmpty()) return 1;
        try {
            int n = Integer.parseInt(m.group(1));
            return n >= 2 ? n : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static ZipRebuild.Source renamedSource(ZipRebuild.Source source,
                                                   String newName) {
        return new ZipRebuild.Source() {
            public String name() { return newName; }
            public int method() { return source.method(); }
            public InputStream open() throws IOException { return source.open(); }
            public long size() { return source.size(); }
            public long time() { return source.time(); }
        };
    }

    private static ZipRebuild.Source bytesSource(String name, byte[] bytes) {
        return new ZipRebuild.Source() {
            public String name() { return name; }
            public int method() { return ZipEntry.DEFLATED; }
            public InputStream open() {
                return new java.io.ByteArrayInputStream(bytes);
            }
            public long size() { return bytes.length; }
        };
    }

    private static byte[] readSource(ZipRebuild.Source source) throws IOException {
        try (InputStream in = source.open()) {
            return readAll(in, 16L * 1024 * 1024);
        }
    }

    /**
     * Union of META-INF/services provider lines, order preserved.
     * Inline comments are stripped (stage 17, S-6):
     * "com.foo.Provider # comment" must merge as the provider name
     * alone, not as a literal class name with the comment attached.
     * Lines that are not valid provider class names are dropped
     * with a warning instead of breaking ServiceLoader at runtime.
     */
    private static byte[] mergeServiceFiles(byte[] a, byte[] b,
                                            CloneOptions.Result result) {
        java.util.LinkedHashSet<String> lines = new java.util.LinkedHashSet<>();
        int invalid = 0;
        for (byte[] content : new byte[][]{a, b}) {
            String text = new String(content, java.nio.charset.StandardCharsets.UTF_8);
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            for (String line : text.split("\\r?\\n")) {
                int comment = line.indexOf('#');
                if (comment >= 0) line = line.substring(0, comment);
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                if (!trimmed.matches("[A-Za-z_$][A-Za-z0-9_$]*"
                        + "(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")) {
                    invalid++;
                    continue;
                }
                lines.add(trimmed);
            }
        }
        if (invalid > 0 && result != null) {
            result.warnings.add(invalid + " invalid service provider "
                    + "line(s) were dropped while merging "
                    + "META-INF/services files.");
        }
        StringBuilder sb = new StringBuilder();
        for (String line : lines) sb.append(line).append('\n');
        return sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Stage 22: resolve real icon entries + adaptive background
     * colors before rebuilding (manifest/arsc references, not just
     * file-name guesses).
     */
    private static List<String> prescanIcons(List<File> inputs,
                                             CloneOptions opts) {
        List<String> warnings = new ArrayList<>();
        // Slim filtering also needs the resolved icon entries so it
        // never drops a referenced icon variant.
        if (!opts.hasIconOptions() && !opts.slimClone) return warnings;
        for (File input : inputs) {
            opts.resolvedIconEntries.addAll(resolveIconEntries(
                    input, opts.adaptiveBackgroundColorResIds,
                    opts.knownIconResIds));
            if (opts.replacementIconPng != null) {
                // 0.27.10: a density split may carry the launcher
                // bitmap under an entry id that differs from the
                // base manifest icon id (device log 2026-12-30,
                // config.xxhdpi). Replace every bitmap file under
                // the icon type id(s) directly, so whichever entry
                // Android config selection picks shows the custom
                // icon at a sharp size.
                try {
                    java.util.Set<Integer> typeIds =
                            new java.util.HashSet<>();
                    for (int id : opts.knownIconResIds) {
                        typeIds.add((id >> 16) & 0xff);
                    }
                    for (int id : manifestIconResIds(input)) {
                        typeIds.add((id >> 16) & 0xff);
                    }
                    byte[] arsc = readEntry(input, "resources.arsc",
                            128L * 1024 * 1024);
                    if (arsc != null && !typeIds.isEmpty()) {
                        for (String path : Arsc.filePathsForTypeIds(
                                arsc, typeIds)) {
                            String lower = path.toLowerCase(
                                    java.util.Locale.ROOT);
                            if (lower.endsWith(".png")
                                    || lower.endsWith(".webp")) {
                                opts.resolvedIconEntries.add(path);
                            }
                        }
                        opts.iconFallbackKeyNames.addAll(
                                Arsc.iconKeyNames(arsc,
                                        opts.knownIconResIds));
                    }
                } catch (Exception ignored) {
                    // Best-effort; arsc repointing still applies.
                }
            }
        }
        if (opts.replacementIconPng != null) {
            prescanVectorReplace(inputs, opts, warnings);
        }
        if (opts.hasIconOptions()) {
            prescanIconFallback(inputs, opts, warnings);
        }
        return warnings;
    }

    private static List<String> sourceNames(List<ZipRebuild.Source> sources) {
        List<String> names = new ArrayList<>();
        for (ZipRebuild.Source s : sources) names.add(s.name());
        return names;
    }

    /** Append generated PNG entries (vector replace + fallback). */
    private static void addVectorReplaceEntry(
            List<ZipRebuild.Source> sources, CloneOptions opts) {
        String[][] added = {
                {opts.vectorReplaceEntryName, null},
                {opts.iconFallbackEntryName, null}};
        byte[][] bytes = {opts.vectorReplacePngBytes,
                opts.iconFallbackPngBytes};
        for (int i = 0; i < added.length; i++) {
            String name = added[i][0];
            if (name == null || bytes[i] == null) continue;
            boolean exists = false;
            for (ZipRebuild.Source src : sources) {
                if (src.name().equals(name)) { exists = true; break; }
            }
            if (!exists) sources.add(bytesSource(name, bytes[i]));
        }
    }

    /**
     * Stage 29: whole-icon fallback. Device evidence (Muse clone
     * "Adudu", 0.25.2): the name changed but the icon did not, with
     * "1 icon entry could not be processed (unsupported form)". Real
     * adaptive icons wrap their layers in forms the per-entry
     * processing cannot change: <inset> padding around the vector,
     * layer-list/selector/ripple wrappers, alias chains, gradient
     * or color-reference vectors, and a monochrome layer that a
     * replacement image never touches (themed launchers keep
     * showing the original silhouette).
     *
     * This prescan classifies every resolved icon entry by content.
     * Wrappers whose referenced parts are processable are marked so
     * they count as processed, vector color references are collected
     * for arsc recoloring, and when any layer is unsupported for the
     * requested edit the manifest icon/roundIcon resource ids are
     * repointed at a generated edited PNG (replacement image, or a
     * composite of the source bitmap layers), bypassing all layers
     * including monochrome so the edited icon always wins.
     */
    private static void prescanIconFallback(List<File> inputs,
                                            CloneOptions opts,
                                            List<String> warnings) {
        try {
            boolean replace = opts.replacementIconPng != null;
            boolean recolor = opts.iconTintRgb >= 0 || opts.iconGrayscale;
            boolean transform = opts.iconRotateDegrees % 360 != 0
                    || opts.iconFlipHorizontal;
            boolean badge = opts.iconBadgeNumber > 0;
            java.util.Set<String> unsupported = new java.util.TreeSet<>();
            java.util.Set<Integer> manifestIconIds = new java.util.HashSet<>(
                    opts.knownIconResIds);
            java.util.Set<String> allNames = new java.util.HashSet<>();
            boolean hasMonochrome = false;
            // Source bitmap layers for a composite fallback image:
            // adaptive background first, then foreground, else the
            // largest resolved PNG.
            List<byte[]> bgPngs = new ArrayList<>();
            List<byte[]> fgPngs = new ArrayList<>();
            byte[] largestPng = null;
            for (File input : inputs) {
                byte[] manifest = readEntry(input, "AndroidManifest.xml",
                        16L * 1024 * 1024);
                byte[] arsc = readEntry(input, "resources.arsc",
                        128L * 1024 * 1024);
                if (manifest != null) {
                    manifestIconIds.addAll(
                            Axml.parse(manifest).iconResourceIds());
                }
                if (arsc != null) {
                    opts.iconFallbackKeyNames.addAll(
                            Arsc.iconKeyNames(arsc, manifestIconIds));
                }
                // Adaptive part roles by path, for composite order
                // and monochrome detection.
                java.util.Set<String> bgPaths = new java.util.HashSet<>();
                java.util.Set<String> fgPaths = new java.util.HashSet<>();
                if (arsc != null) {
                    for (String path : new ArrayList<>(
                            opts.resolvedIconEntries)) {
                        if (!path.toLowerCase(java.util.Locale.ROOT)
                                .endsWith(".xml")) continue;
                        byte[] xml = readEntry(input, path,
                                16L * 1024 * 1024);
                        if (xml == null
                                || !AdaptiveIcon.isAdaptiveIconContent(xml)) {
                            continue;
                        }
                        for (String part : new String[]{
                                "background", "foreground", "monochrome"}) {
                            java.util.Set<Integer> ids =
                                    AdaptiveIcon.partRefIds(xml, part);
                            if ("monochrome".equals(part)
                                    && !ids.isEmpty()) {
                                hasMonochrome = true;
                            }
                            for (List<String> ps : Arsc
                                    .filePathsForResIds(arsc, ids)
                                    .values()) {
                                if ("background".equals(part)) {
                                    bgPaths.addAll(ps);
                                } else if ("foreground".equals(part)) {
                                    fgPaths.addAll(ps);
                                }
                            }
                        }
                    }
                }
                try (ZipFile zip = new ZipFile(input)) {
                    Enumeration<? extends ZipEntry> entries = zip.entries();
                    int scanned = 0;
                    while (entries.hasMoreElements()) {
                        if (++scanned > 200000) break;
                        allNames.add(entries.nextElement().getName());
                    }
                }
                for (String path : opts.resolvedIconEntries) {
                    String lower = path.toLowerCase(java.util.Locale.ROOT);
                    byte[] bytes = readEntry(input, path,
                            16L * 1024 * 1024);
                    if (bytes == null) continue;
                    if (lower.endsWith(".png") && PngIcon.isPng(bytes)) {
                        if (bgPaths.contains(path)) bgPngs.add(bytes);
                        else if (fgPaths.contains(path)) fgPngs.add(bytes);
                        if (largestPng == null
                                || bytes.length > largestPng.length) {
                            largestPng = bytes;
                        }
                        continue;
                    }
                    if (lower.endsWith(".webp")) {
                        if (opts.webpCodec == null) {
                            unsupported.add(path + " (webp, no codec)");
                        }
                        continue;
                    }
                    if (!lower.endsWith(".xml")) {
                        unsupported.add(path + " ("
                                + lower.substring(
                                        lower.lastIndexOf('.') + 1)
                                + ")");
                        continue;
                    }
                    if (AdaptiveIcon.isAdaptiveIconContent(bytes)) {
                        continue; // parts classified separately
                    }
                    String root = AdaptiveIcon.rootElementName(bytes);
                    if (root == null) root = "xml";
                    if ("vector".equals(root)) {
                        if (recolor) {
                            opts.iconColorResIds.addAll(
                                    AdaptiveIcon.colorRefIds(bytes));
                            // Pure-recolor vector whose colors are
                            // references/gradient files: the change
                            // happens in arsc / the gradient entry,
                            // so count this entry processed, not
                            // skipped.
                            if (!replace && !transform && !badge
                                    && AdaptiveIcon.recolorVector(bytes,
                                            opts.iconTintRgb,
                                            opts.iconGrayscale) == null
                                    && !AdaptiveIcon.colorRefIds(bytes)
                                            .isEmpty()) {
                                opts.iconWrapperPaths.add(path);
                            }
                        }
                        boolean repointed =
                                opts.vectorReplacePaths.contains(path);
                        if (replace && !repointed) {
                            unsupported.add(path + " (vector layer, "
                                    + "replacement does not reach it)");
                        } else if (!repointed && recolor
                                && AdaptiveIcon.recolorVector(bytes,
                                        opts.iconTintRgb,
                                        opts.iconGrayscale) == null
                                && AdaptiveIcon.colorRefIds(bytes)
                                        .isEmpty()) {
                            unsupported.add(path + " (vector, no "
                                    + "literal or referenced colors)");
                        } else if (!repointed && transform
                                && AdaptiveIcon.transformVector(bytes,
                                        opts.iconRotateDegrees,
                                        opts.iconFlipHorizontal) == null) {
                            unsupported.add(path + " (vector, "
                                    + "transform unsupported)");
                        } else if (!repointed && badge
                                && AdaptiveIcon.addVectorBadge(bytes,
                                        opts.iconBadgeNumber) == null) {
                            unsupported.add(path + " (vector, "
                                    + "badge unsupported)");
                        }
                        continue;
                    }
                    // Wrapper drawable (inset/layer-list/bitmap/
                    // selector/ripple/shape/...): processable only
                    // when it references parts that are themselves
                    // resolved icon entries. A shape/gradient with
                    // literal colors can be recolored directly.
                    java.util.Set<Integer> refs =
                            AdaptiveIcon.drawableRefIds(bytes);
                    boolean refsResolved = false;
                    if (arsc != null && !refs.isEmpty()) {
                        for (List<String> ps : Arsc
                                .filePathsForResIds(arsc, refs).values()) {
                            for (String psPath : ps) {
                                if (opts.resolvedIconEntries
                                        .contains(psPath)) {
                                    refsResolved = true;
                                }
                            }
                        }
                    }
                    if (refsResolved) {
                        opts.iconWrapperPaths.add(path);
                    } else if (!replace && ("gradient".equals(root)
                            || "shape".equals(root))) {
                        // Color-only drawable (extracted gradient /
                        // shape fill): recolored literally when
                        // tinting, otherwise it needs no change
                        // for badge/transform of its parent vector.
                        opts.iconWrapperPaths.add(path);
                    } else if (recolor && !replace
                            && AdaptiveIcon.recolorVector(bytes,
                                    opts.iconTintRgb,
                                    opts.iconGrayscale) != null) {
                        opts.iconWrapperPaths.add(path);
                    } else {
                        unsupported.add(path + " (" + root + ")");
                    }
                }
            }
            if (replace) {
                // 0.27.7: a picked photo must fill the launcher
                // frame. Applying it per adaptive layer shrinks it
                // through the 108dp canvas, inset wrappers and the
                // original (often white) background, leaving a tiny
                // blurry square. Always repoint the manifest icon
                // at one full-bleed generated PNG instead; this
                // also bypasses monochrome/themed layers.
                unsupported.add("custom replacement image "
                        + "(full-bleed whole icon"
                        + (hasMonochrome ? ", monochrome layer bypassed" : "")
                        + ")");
            }
            // Vector color refs are not adaptive backgrounds even
            // though reference resolution collected them there;
            // keep the counts/log honest.
            opts.adaptiveBackgroundColorResIds.removeAll(
                    opts.iconColorResIds);
            if (unsupported.isEmpty() || manifestIconIds.isEmpty()) {
                return;
            }
            // Render the fallback image.
            PngIcon.Image img = null;
            if (replace) {
                img = PngIcon.resizeCover(PngIcon.decodeForReplacement(
                        opts.replacementIconPng, 1024), 512, 512);
            } else if (!bgPngs.isEmpty() || !fgPngs.isEmpty()) {
                img = new PngIcon.Image(432, 432);
                for (byte[] layer : bgPngs) {
                    compositeOver(img, PngIcon.resize(
                            PngIcon.decode(layer), 432, 432));
                }
                for (byte[] layer : fgPngs) {
                    compositeOver(img, PngIcon.resize(
                            PngIcon.decode(layer), 432, 432));
                }
            } else if (largestPng != null) {
                img = PngIcon.resize(PngIcon.decode(largestPng),
                        432, 432);
            }
            if (img == null) {
                warnings.add("Icon layer form(s) " + unsupported
                        + " could not be processed and no source "
                        + "bitmap was available to build a fallback "
                        + "icon; the original icon was kept. Picking "
                        + "a replacement image always works.");
                return;
            }
            if (opts.iconGrayscale) PngIcon.grayscale(img);
            if (opts.iconTintRgb >= 0) PngIcon.tint(img, opts.iconTintRgb);
            if (opts.iconFlipHorizontal) PngIcon.flipHorizontal(img);
            img = PngIcon.rotate(img, opts.iconRotateDegrees);
            if (opts.iconBadgeNumber > 0) {
                PngIcon.badge(img, opts.iconBadgeNumber);
            }
            // 0.27.9: nodpi directory so no density bucket scaling
            // can shrink the whole-icon PNG; the repointed entry
            // configs keep their own density, and the bitmap itself
            // is 512px, scaled down to icon bounds by Android.
            String entryName = "res/drawable-nodpi/echoapp_icon.png";
            int n = 2;
            while (allNames.contains(entryName)) {
                entryName = "res/drawable-nodpi/echoapp_icon"
                        + (n++) + ".png";
            }
            opts.iconFallbackResIds.addAll(manifestIconIds);
            opts.iconFallbackEntryName = entryName;
            opts.iconFallbackPngBytes = PngIcon.encode(img);
            opts.iconFallbackForms.addAll(unsupported);
            opts.iconFallbackPaths.addAll(opts.resolvedIconEntries);
            // The fallback bypasses the foreground entirely, so a
            // planned vector-foreground repoint is redundant.
            opts.vectorReplaceResIds.clear();
            opts.vectorReplacePaths.clear();
            opts.vectorReplaceEntryName = null;
            opts.vectorReplacePngBytes = null;
            opts.vectorReplaceSharedRefs = 0;
            opts.vectorReplaceSharedNames.clear();
            warnings.removeIf(w -> w.contains(
                    "vector icon resource is also used by"));
        } catch (Exception e) {
            opts.iconFallbackResIds.clear();
            opts.iconFallbackEntryName = null;
            opts.iconFallbackPngBytes = null;
            opts.iconFallbackForms.clear();
            opts.iconFallbackPaths.clear();
            warnings.add("Whole-icon fallback could not be prepared ("
                    + e.getMessage() + "); original icon layers "
                    + "were processed as far as possible.");
        }
    }

    /** Alpha-composite src over dst (same dimensions). */
    private static void compositeOver(PngIcon.Image dst,
                                      PngIcon.Image src) {
        for (int i = 0; i < dst.argb.length; i++) {
            int s = src.argb[i];
            int sa = (s >>> 24) & 0xff;
            if (sa == 0) continue;
            if (sa == 255) { dst.argb[i] = s; continue; }
            int d = dst.argb[i];
            int da = (d >>> 24) & 0xff;
            double sf = sa / 255.0;
            double df = da / 255.0 * (1 - sf);
            double outA = sf + df;
            if (outA <= 0) { dst.argb[i] = 0; continue; }
            int r = (int) Math.round((((s >> 16) & 0xff) * sf
                    + ((d >> 16) & 0xff) * df) / outA);
            int g = (int) Math.round((((s >> 8) & 0xff) * sf
                    + ((d >> 8) & 0xff) * df) / outA);
            int b = (int) Math.round(((s & 0xff) * sf
                    + (d & 0xff) * df) / outA);
            dst.argb[i] = ((int) Math.round(outA * 255) << 24)
                    | (r << 16) | (g << 8) | b;
        }
    }

    /**
     * Stage 23: when the adaptive-icon foreground (or a direct
     * launcher icon) is a pure vector and a replacement image was
     * picked, plan to repoint that drawable resource at a newly
     * added PNG entry (res/drawable-nodpi/echoapp_icon_fg.png) in resources.arsc.
     * Monochrome parts are left alone (badge/tint still apply).
     * Best-effort: any failure leaves the vector in place and the
     * usual skipped-icon warning explains it.
     */
    private static void prescanVectorReplace(List<File> inputs,
                                             CloneOptions opts,
                                             List<String> warnings) {
        try {
            PngIcon.Image replacement = PngIcon.decodeForReplacement(
                    opts.replacementIconPng, 1024);
            java.util.Set<String> allNames = new java.util.HashSet<>();
            for (File input : inputs) {
                byte[] manifest = readEntry(input, "AndroidManifest.xml",
                        64L * 1024 * 1024);
                byte[] arsc = readEntry(input, "resources.arsc",
                        512L * 1024 * 1024);
                if (manifest == null || arsc == null) continue;
                try (ZipFile zip = new ZipFile(input)) {
                    Enumeration<? extends ZipEntry> entries = zip.entries();
                    List<String> xmlNames = new ArrayList<>();
                    while (entries.hasMoreElements()) {
                        ZipEntry e = entries.nextElement();
                        allNames.add(e.getName());
                        if (e.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".xml")
                                && (AdaptiveIcon.isAdaptiveIconXml(e.getName())
                                        || opts.resolvedIconEntries
                                                .contains(e.getName()))) {
                            xmlNames.add(e.getName());
                        }
                    }
                    java.util.Set<Integer> candidateIds =
                            new java.util.HashSet<>();
                    for (String xmlName : xmlNames) {
                        byte[] xml = readEntry(input, xmlName,
                                16L * 1024 * 1024);
                        if (xml == null
                                || !AdaptiveIcon.isAdaptiveIconContent(xml)) {
                            continue;
                        }
                        candidateIds.addAll(
                                AdaptiveIcon.partRefIds(xml, "foreground"));
                    }
                    // Direct vector launcher icon (no adaptive XML):
                    // manifest icon/roundIcon ids that resolve to a
                    // vector drawable file.
                    java.util.Set<Integer> iconIds =
                            Axml.parse(manifest).iconResourceIds();
                    java.util.Map<Integer, List<String>> iconPaths =
                            Arsc.filePathsForResIds(arsc, iconIds);
                    for (java.util.Map.Entry<Integer, List<String>> e
                            : iconPaths.entrySet()) {
                        for (String path : e.getValue()) {
                            if (!path.toLowerCase(java.util.Locale.ROOT).endsWith(".xml")) {
                                continue;
                            }
                            byte[] xml = readEntry(input, path,
                                    16L * 1024 * 1024);
                            if (xml != null
                                    && AdaptiveIcon.isVectorContent(xml)) {
                                candidateIds.add(e.getKey());
                            }
                        }
                    }
                    java.util.Map<Integer, List<String>> resolved =
                            Arsc.filePathsForResIds(arsc, candidateIds);
                    for (java.util.Map.Entry<Integer, List<String>> e
                            : resolved.entrySet()) {
                        for (String path : e.getValue()) {
                            if (!path.toLowerCase(java.util.Locale.ROOT).endsWith(".xml")) {
                                continue;
                            }
                            byte[] xml = readEntry(input, path,
                                    16L * 1024 * 1024);
                            if (xml != null
                                    && AdaptiveIcon.isVectorContent(xml)) {
                                opts.vectorReplaceResIds.add(e.getKey());
                                opts.vectorReplacePaths.add(path);
                            }
                        }
                    }
                }
            }
            if (opts.vectorReplaceResIds.isEmpty()) return;
            // Iteration 1 caveat mitigation: repointing a resource
            // id changes every user of that id, not only the icon.
            // Measure non-icon XML references to the id(s) so the
            // warning/Log can say whether the icon shares its
            // resource. (Duplicating the entry under a new id would
            // need a fuller resources.arsc rebuild.)
            scanVectorSharedRefs(inputs, opts, warnings);
            String entryName = "res/drawable-nodpi/echoapp_icon_fg.png";
            int n = 2;
            while (allNames.contains(entryName)) {
                entryName = "res/drawable-nodpi/echoapp_icon_fg"
                        + (n++) + ".png";
            }
            // 432px = 108dp adaptive canvas at xxxhdpi. Badge is
            // drawn into the replacement so badge+replace compose;
            // tint/grayscale/flip/rotate mirror bitmap processing.
            PngIcon.Image img = PngIcon.resizeCover(replacement, 512, 512);
            if (opts.iconGrayscale) PngIcon.grayscale(img);
            if (opts.iconTintRgb >= 0) PngIcon.tint(img, opts.iconTintRgb);
            if (opts.iconFlipHorizontal) PngIcon.flipHorizontal(img);
            img = PngIcon.rotate(img, opts.iconRotateDegrees);
            if (opts.iconBadgeNumber > 0) {
                PngIcon.badge(img, opts.iconBadgeNumber);
            }
            opts.vectorReplaceEntryName = entryName;
            opts.vectorReplacePngBytes = PngIcon.encode(img);
        } catch (Exception e) {
            opts.vectorReplaceResIds.clear();
            opts.vectorReplacePaths.clear();
            opts.vectorReplaceEntryName = null;
            opts.vectorReplacePngBytes = null;
            opts.vectorReplaceSharedRefs = 0;
            opts.vectorReplaceSharedNames.clear();
            warnings.add("Vector icon replacement could not be "
                    + "prepared (" + e.getMessage()
                    + "); the original vector icon was kept.");
        }
    }

    /**
     * Count non-icon XML entries referencing a vector-replace
     * resource id. Icon entries themselves (resolved icon entries,
     * adaptive-icon XML, the vector parts) are expected users and
     * are not counted. Caps keep a huge APK from stalling the scan;
     * hitting a cap records -1 (unknown) instead of a wrong zero.
     */
    private static void scanVectorSharedRefs(List<File> inputs,
                                             CloneOptions opts,
                                             List<String> warnings) {
        int scanned = 0;
        try {
            for (File input : inputs) {
                try (ZipFile zip = new ZipFile(input)) {
                    Enumeration<? extends ZipEntry> entries =
                            zip.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry entry = entries.nextElement();
                        String name = entry.getName();
                        if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".xml")
                                // The manifest's icon/roundIcon
                                // reference IS the icon use (direct
                                // vector launcher icon), not sharing.
                                || name.equals("AndroidManifest.xml")
                                || opts.resolvedIconEntries.contains(name)
                                || opts.vectorReplacePaths.contains(name)
                                || AdaptiveIcon.isAdaptiveIconXml(name)) {
                            continue;
                        }
                        if (++scanned > 4000
                                || entry.getSize() > 16L * 1024 * 1024) {
                            opts.vectorReplaceSharedRefs = -1;
                            return;
                        }
                        byte[] xml;
                        try (InputStream in = zip.getInputStream(entry)) {
                            xml = readAll(in, 16L * 1024 * 1024);
                        }
                        java.util.Set<Integer> refs =
                                AdaptiveIcon.referenceIds(xml);
                        refs.retainAll(opts.vectorReplaceResIds);
                        if (!refs.isEmpty()) {
                            opts.vectorReplaceSharedRefs++;
                            if (opts.vectorReplaceSharedNames.size() < 5) {
                                opts.vectorReplaceSharedNames.add(name);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            opts.vectorReplaceSharedRefs = -1;
            return;
        }
        if (opts.vectorReplaceSharedRefs > 0) {
            warnings.add("The vector icon resource is also used by "
                    + opts.vectorReplaceSharedRefs
                    + " non-icon entr"
                    + (opts.vectorReplaceSharedRefs == 1 ? "y" : "ies")
                    + " (" + String.join(", ",
                            opts.vectorReplaceSharedNames)
                    + "); replacing the icon image changes those "
                    + "places too. Tint/grayscale would not.");
        }
    }

    private static String joinCapped(java.util.Set<String> values) {
        List<String> list = new ArrayList<>(values);
        if (list.size() <= 4) return String.join(", ", list);
        return String.join(", ", list.subList(0, 4))
                + ", +" + (list.size() - 4) + " more";
    }

    private static void finishResult(CloneOptions opts, Transform transform) {
        CloneOptions.Result result = transform.result;
        boolean iconOpts = opts.hasIconOptions();
        if (!opts.splitPart && !opts.drawableReplacements.isEmpty()
                && transform.drawablesDone.size() < opts.drawableReplacements.size()) {
            result.warnings.add((opts.drawableReplacements.size()
                    - transform.drawablesDone.size())
                    + " drawable replacement(s) did not match an entry in "
                    + "this app or could not be decoded, and were skipped.");
        }
        if ("disable".equals(opts.nativeHooksMode) && result.nativeLibsRemoved > 0) {
            result.warnings.add("Native hooks disabled: " + result.nativeLibsRemoved
                    + " native libraries were removed; the clone may not run.");
        }
        if (iconOpts && result.iconEntriesReplaced == 0
                && result.vectorEntriesRecolored == 0
                && result.vectorEntriesTransformed == 0
                && result.vectorBadgeApplied == 0
                && result.vectorReplacedPng == 0
                && result.iconFallbackApplied == 0
                && result.iconColorRefsRecolored == 0
                && result.adaptiveBackgroundColorsRecolored == 0) {
            if (opts.splitPart) {
                // Language/abi/feature splits normally carry no
                // launcher icon; the base part governs. A split
                // that does carry an icon entry but could not be
                // repointed warns from Arsc instead.
                result.log.add("No launcher icon entry in this "
                        + "split part; the base icon applies.");
            } else {
                result.warnings.add("No replaceable launcher icon bitmap was found, "
                        + "so icon changes may not take effect. Adaptive icons whose "
                        + "foreground/background are unresolved vector references "
                        + "cannot be changed this way.");
            }
        } else if (iconOpts && result.iconEntriesSkipped > 0) {
            result.warnings.add(result.iconEntriesSkipped
                    + " icon entr" + (result.iconEntriesSkipped == 1 ? "y" : "ies")
                    + " could not be processed (unsupported form) and kept the original look"
                    + (result.iconSkippedNames.isEmpty() ? ""
                            : ": " + String.join(", ",
                                    result.iconSkippedNames))
                    + ". Vector icon parts support tint/grayscale/rotate/flip, "
                    + "badge overlay, and foreground replacement via a "
                    + "repointed PNG entry.");
        }
        if (!transform.hexRules.isEmpty()
                && result.hexReplacementsApplied == 0) {
            result.warnings.add("Hex replacement rule(s) matched no "
                    + "bytes in this app; nothing was replaced.");
        }
        if (opts.themeStyle != null && !opts.themeStyle.trim().isEmpty()
                && !"keep".equalsIgnoreCase(opts.themeStyle.trim())
                && result.themeApplied) {
            result.warnings.add("Application theme was overridden to "
                    + opts.themeStyle.trim() + "; apps built for "
                    + "AppCompat/MaterialComponents themes may look "
                    + "wrong or crash under a framework theme.");
        }
        if (result.duplicateEntriesSkipped > 0) {
            result.warnings.add(result.duplicateEntriesSkipped
                    + " duplicate ZIP entr"
                    + (result.duplicateEntriesSkipped == 1 ? "y was" : "ies were")
                    + " skipped (first copy kept): "
                    + String.join(", ", transform.duplicateNames)
                    + (result.duplicateEntriesSkipped
                            > transform.duplicateNames.size() ? ", ..." : ""));
        }
        if (transform.tooLargeSkipped > 0) {
            result.warnings.add(transform.tooLargeSkipped
                    + " entr"
                    + (transform.tooLargeSkipped == 1 ? "y was" : "ies were")
                    + " too large to process and copied unchanged "
                    + "(package references in them were not rewritten): "
                    + String.join(", ", transform.tooLargeNames)
                    + (transform.tooLargeSkipped
                            > transform.tooLargeNames.size() ? ", ..." : ""));
        }
        if (result.xmlRewriteFailures > 0) {
            result.warnings.add(result.xmlRewriteFailures
                    + " XML resource file(s) could not be rewritten "
                    + "and may still reference the original package.");
        }
        if (transform.splashFailures > 0
                && result.splashEntriesPatched > 0) {
            result.warnings.add(transform.splashFailures
                    + " splash entr"
                    + (transform.splashFailures == 1 ? "y" : "ies")
                    + " could not be patched and kept the original look.");
        }
        if ((opts.splashColorRgb >= 0 || opts.splashImagePng != null)
                && result.splashEntriesPatched == 0) {
            result.warnings.add("No patchable splash/window-background entry "
                    + "was found, so the splash option had no effect. Apps "
                    + "without a splash drawable or splash color cannot be "
                    + "changed this way (no activity is injected).");
        }
        result.ruleId = opts.ruleId;
        result.ruleName = opts.ruleName;
        if ((opts.ruleName != null && !opts.ruleName.trim().isEmpty())
                || (opts.ruleId != null && !opts.ruleId.trim().isEmpty())) {
            result.log.add("Compatibility rule applied: "
                    + (opts.ruleName != null
                            && !opts.ruleName.trim().isEmpty()
                            ? opts.ruleName.trim() : "(unnamed)")
                    + (opts.ruleId != null
                            && !opts.ruleId.trim().isEmpty()
                            ? " (" + opts.ruleId.trim() + ")" : "")
                    + ".");
        }
        result.log.add("Package renamed " + transform.oldPkg + " -> "
                + transform.newPkg + ".");
        if (opts.slimClone) {
            result.log.add("Slim clone: " + result.slimEntriesRemoved
                    + " entries removed (non-device ABI libs, "
                    + "lower-density variants, dexopt/baseline "
                    + "artifacts, junk files).");
        }
        if (result.hexReplacementsApplied > 0) {
            result.log.add("Hex replacements applied: "
                    + result.hexReplacementsApplied + " occurrence(s).");
        }
        if (result.sdkOverridesApplied > 0) {
            result.log.add("SDK overrides applied: "
                    + (opts.minSdkOverride >= 0
                            ? "minSdk=" + opts.minSdkOverride + " " : "")
                    + (opts.targetSdkOverride >= 0
                            ? "targetSdk=" + opts.targetSdkOverride : "")
                    + ".");
        }
        if (result.themeApplied) {
            result.log.add("Application theme overridden: "
                    + opts.themeStyle + ".");
        }
        if (result.shortcutAliasAdded > 0) {
            result.log.add("Shortcut alias added: " + transform.newPkg
                    + ".EchoShortcut (extra launcher entry).");
        }
        result.vectorReplaceSharedRefs = opts.vectorReplaceSharedRefs;
        if (result.vectorReplacedPng > 0) {
            result.log.add(opts.vectorReplaceSharedRefs > 0
                    ? "Vector icon resource is shared with "
                            + opts.vectorReplaceSharedRefs
                            + " non-icon entr"
                            + (opts.vectorReplaceSharedRefs == 1
                                    ? "y" : "ies")
                            + "; those places show the replacement too."
                    : opts.vectorReplaceSharedRefs == 0
                    ? "No non-icon XML entry references the vector "
                            + "icon resource; replacement affects "
                            + "the icon only as far as XML references "
                            + "show."
                    : "Could not fully check whether the vector icon "
                            + "resource is shared with non-icon places.");
        }
        if (result.iconFallbackApplied > 0
                && !opts.iconFallbackForms.isEmpty()) {
            result.log.add("Icon entries changed via whole-icon "
                    + "fallback because these layer forms are "
                    + "unsupported per-entry: "
                    + String.join(", ", opts.iconFallbackForms)
                    + ".");
        }
        if (result.iconColorRefsRecolored > 0) {
            result.log.add("Vector icon color references recolored: "
                    + result.iconColorRefsRecolored + " entr"
                    + (result.iconColorRefsRecolored == 1 ? "y" : "ies")
                    + ".");
        }
        if (result.vectorBadgeApplied > 0) {
            result.log.add("Vector icon badge applied to "
                    + result.vectorBadgeApplied + " entr"
                    + (result.vectorBadgeApplied == 1 ? "y" : "ies") + ".");
        }
        result.log.add("Package references rewritten: " + result.referenceRewrites
                + " (manifest, resources, " + result.xmlFilesRewritten + " XML files).");
        if (result.iconEntriesReplaced > 0 || result.vectorEntriesRecolored > 0
                || result.vectorEntriesTransformed > 0
                || result.vectorBadgeApplied > 0
                || result.vectorReplacedPng > 0
                || result.iconFallbackApplied > 0
                || result.iconColorRefsRecolored > 0
                || result.adaptiveBackgroundColorsRecolored > 0) {
            result.log.add("Icon entries processed: " + result.iconEntriesReplaced
                    + " bitmap, " + result.vectorEntriesRecolored + " vector recolored, "
                    + result.vectorEntriesTransformed + " vector transformed, "
                    + result.adaptiveBackgroundColorsRecolored
                    + " adaptive background colors.");
            if (!result.iconProcessedNames.isEmpty()) {
                result.log.add("Icon entries changed: "
                        + String.join(", ", result.iconProcessedNames) + ".");
            }
            if (!result.iconSkippedNames.isEmpty()) {
                result.log.add("Icon entries kept original: "
                        + String.join(", ", result.iconSkippedNames) + ".");
            }
        }
        if (result.intentFiltersRemoved > 0) {
            result.log.add("Intent filters removed: " + result.intentFiltersRemoved + ".");
        }
        if (result.drawableEntriesReplaced > 0) {
            result.log.add("Drawable entries replaced: "
                    + result.drawableEntriesReplaced + ".");
        }
        if (result.splashEntriesPatched > 0) {
            result.log.add("Splash entries patched: "
                    + result.splashEntriesPatched + ".");
        }
        if (result.localeStringsForced > 0) {
            result.log.add("Forced locale strings: "
                    + result.localeStringsForced + ".");
        } else if (opts.forceLocale != null
                && !opts.forceLocale.trim().isEmpty()) {
            result.log.add("Forced locale " + opts.forceLocale.trim()
                    + ": no strings needed repointing (already that "
                    + "locale, or no matching string resources; see "
                    + "warnings). In-app language pickers may still "
                    + "override it.");
        }
        result.log.add("Signed with APK Signature Schemes v1 + v2 + v3.");
        if (result.colorEditsApplied > 0 || result.stringEditsApplied > 0) {
            result.log.add("Resource edits applied: " + result.colorEditsApplied
                    + " colors, " + result.stringEditsApplied + " strings.");
        }
        result.log.add("Native libraries kept: " + result.nativeLibsKept
                + ", removed: " + result.nativeLibsRemoved + ".");
        // 0.27.8 compatibility summary: short, detected facts only.
        if (result.relativeClassesExpanded > 0) {
            result.log.add("Relative class names expanded: "
                    + result.relativeClassesExpanded + ".");
        }
        if (result.sharedUserRemoved) {
            result.log.add("Compatibility: sharedUserId removed.");
        }
        if (result.knownSignerCleaned > 0) {
            result.log.add("Compatibility: knownSigner data cleared.");
        }
        if (result.taskAffinityIsolated > 0) {
            result.log.add("Compatibility: vendor task affinity isolated ("
                    + result.taskAffinityIsolated + ").");
        }
        if (result.duplicateAuthoritiesRemoved > 0
                || result.duplicatePermissionDeclsRemoved > 0) {
            result.log.add("Compatibility: duplicate declarations removed ("
                    + result.duplicateAuthoritiesRemoved + " authority, "
                    + result.duplicatePermissionDeclsRemoved
                    + " permission).");
        }
        if (!result.vendorAuthoritiesKept.isEmpty()) {
            result.log.add("Compatibility: vendor authority kept: "
                    + joinCapped(result.vendorAuthoritiesKept) + ".");
        }
        if (!result.vendorPermissionsKept.isEmpty()) {
            result.log.add("Compatibility: vendor permission kept: "
                    + joinCapped(result.vendorPermissionsKept) + ".");
        }
        if (result.unresolvedIdentityRefs > 0) {
            result.log.add("Compatibility: "
                    + result.unresolvedIdentityRefs
                    + " authority/permission reference(s) kept as-is"
                    + " (string resource).");
        }
        if (result.adIdDeclared) {
            result.log.add(result.adIdRemoved
                    ? "Compatibility: Advertising ID permission removed."
                    : "Compatibility: Advertising ID permission kept.");
        }
        if (result.mergedParts > 1) {
            result.log.add("Compatibility: split parts merged into one APK.");
        } else if (opts.splitPart) {
            result.log.add("Compatibility: split part, install with"
                    + " the base in one session.");
        }
        if (result.dexChecksumsFixed > 0) {
            result.log.add("DEX checksum fixed after hex edit: "
                    + result.dexChecksumsFixed + ".");
        }
        result.log.add("Compatibility: signature and Google checks"
                + " cannot be bypassed.");
        for (String w : result.warnings) result.log.add("Warning: " + w);
    }

    /** Entry transform shared by single-APK and merged cloning. */
    private static final class Transform implements ZipRebuild.EntryTransform {
        final String oldPkg;
        final String newPkg;
        final CloneOptions options;
        final CloneOptions.Result result = new CloneOptions.Result();
        final PngIcon.Image replacement;
        final PngIcon.Image splashReplacement;
        final boolean iconOpts;
        final boolean splashOpts;
        final java.util.Set<String> drawablesDone = new java.util.HashSet<>();
        final List<String> duplicateNames = new ArrayList<>();
        final List<String> tooLargeNames = new ArrayList<>();
        int tooLargeSkipped;
        int splashFailures;
        byte[] mergedArsc;
        List<byte[]> splitManifests;
        /** Stage 23 compiled hex rules: [pattern, find, replace]. */
        final List<Object[]> hexRules = new ArrayList<>();
        /** Stage 23 slim density-variant drops, precomputed. */
        final java.util.Set<String> slimDropNames =
                new java.util.HashSet<>();

        Transform(String oldPkg, String newPkg, CloneOptions options) {
            this.oldPkg = oldPkg;
            this.newPkg = newPkg;
            this.options = options;
            // Large/invalid picked images (S-7): downscale when
            // possible, otherwise warn and fall back to the original
            // icon/splash instead of failing the whole clone.
            this.replacement = decodePickedImage(
                    options.replacementIconPng, 1024, "replacement icon");
            this.splashReplacement = decodePickedImage(
                    options.splashImagePng, 2048, "splash image");
            this.iconOpts = options.hasIconOptions();
            this.splashOpts = options.splashColorRgb >= 0
                    || options.splashImagePng != null;
            compileHexRules();
        }

        /** Validate hex rules once; invalid rules warn and skip. */
        private void compileHexRules() {
            int i = 0;
            for (String[] rule : options.hexReplacements) {
                i++;
                String why = null;
                byte[] find = null, replace = null;
                String pattern = null;
                if (rule == null || rule.length < 3) {
                    why = "rule needs {entryPattern, findHex, replaceHex}";
                } else {
                    pattern = rule[0] == null ? "" : rule[0].trim();
                    find = parseHex(rule[1]);
                    replace = parseHex(rule[2]);
                    if (pattern.isEmpty()) why = "empty entry pattern";
                    else if (pattern.length() > Loop2Guard.MAX_HEX_PATTERN) {
                        why = "entry pattern too long (max "
                                + Loop2Guard.MAX_HEX_PATTERN + " chars)";
                    } else if (find != null
                            && find.length > Loop2Guard.MAX_HEX_NEEDLE) {
                        why = "find hex too long (max "
                                + Loop2Guard.MAX_HEX_NEEDLE + " bytes)";
                    }
                    else if (find == null || find.length == 0) {
                        why = "invalid find hex";
                    } else if (replace == null) {
                        why = "invalid replace hex";
                    } else if (find.length != replace.length) {
                        why = "find/replace lengths differ ("
                                + find.length + " vs " + replace.length
                                + " bytes); only same-length replacement "
                                + "is supported";
                    }
                }
                if (why != null) {
                    result.warnings.add("Hex replacement rule " + i
                            + " was skipped: " + why + ".");
                } else {
                    hexRules.add(new Object[]{pattern, find, replace});
                }
            }
        }

        /** Hex string (spaces / 0x prefix tolerated) or null. */
        private static byte[] parseHex(String s) {
            if (s == null) return null;
            String t = s.replaceAll("\\s+", "");
            if (t.startsWith("0x") || t.startsWith("0X")) t = t.substring(2);
            if (t.isEmpty() || (t.length() & 1) != 0) return null;
            byte[] out = new byte[t.length() / 2];
            for (int i = 0; i < out.length; i++) {
                int hi = Character.digit(t.charAt(i * 2), 16);
                int lo = Character.digit(t.charAt(i * 2 + 1), 16);
                if (hi < 0 || lo < 0) return null;
                out[i] = (byte) ((hi << 4) | lo);
            }
            return out;
        }

        /** Glob (* ?) or substring match on the entry name. */
        boolean hexMatches(String name) {
            if (hexRules.isEmpty() || ZipRebuild.isSignatureFile(name)) {
                return false;
            }
            for (Object[] rule : hexRules) {
                if (entryPatternMatches((String) rule[0], name)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean entryPatternMatches(String pattern,
                                                   String name) {
            // Linear glob, no regex: "*a*a*a*..." patterns caused
            // catastrophic regex backtracking (round-2 fuzz).
            return Loop2Guard.globMatches(pattern, name);
        }

        /** Apply matching hex rules; counts occurrences replaced. */
        byte[] applyHex(String name, byte[] bytes) {
            if (bytes == null || hexRules.isEmpty()
                    || ZipRebuild.isSignatureFile(name)) return bytes;
            byte[] work = bytes;
            int appliedBefore = result.hexReplacementsApplied;
            for (Object[] rule : hexRules) {
                if (!entryPatternMatches((String) rule[0], name)) continue;
                byte[] find = (byte[]) rule[1];
                byte[] replace = (byte[]) rule[2];
                int from = 0;
                while (from <= work.length - find.length) {
                    int at = indexOfBytes(work, find, from);
                    if (at < 0) break;
                    if (work == bytes) work = bytes.clone();
                    System.arraycopy(replace, 0, work, at, replace.length);
                    result.hexReplacementsApplied++;
                    from = at + replace.length;
                }
            }
            if (work != bytes && isDexEntry(name)) {
                // 0.27.8: a hex edit inside a DEX invalidates its
                // header SHA-1/Adler32; recompute both, or revert
                // the edit when the header is not a valid DEX header
                // (shipping a corrupt dex would break the clone).
                if (fixDexChecksum(work)) {
                    result.dexChecksumsFixed++;
                } else {
                    result.hexReplacementsApplied = appliedBefore;
                    String warning = "Hex changes to " + name
                            + " were skipped: invalid DEX header.";
                    if (!result.warnings.contains(warning)) {
                        result.warnings.add(warning);
                    }
                    return bytes;
                }
            }
            return work;
        }

        private static boolean isDexEntry(String name) {
            String base = name.substring(name.lastIndexOf('/') + 1);
            return base.matches("classes[0-9]*\\.dex");
        }

        /**
         * Recompute DEX header signature (SHA-1 over bytes[32:])
         * and checksum (Adler32 over bytes[12:]). Returns false
         * without mutating checksums when the header is invalid.
         */
        static boolean fixDexChecksum(byte[] dex) {
            if (dex == null || dex.length < 112) return false;
            if (dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x'
                    || dex[3] != '\n' || dex[7] != 0) return false;
            for (int i = 4; i < 7; i++) {
                if (dex[i] < '0' || dex[i] > '9') return false;
            }
            if (Le.i32(dex, 32) != dex.length) return false; // file_size
            if (Le.i32(dex, 36) != 112) return false;        // header_size
            if (Le.i32(dex, 40) != 0x12345678) return false; // endian_tag
            try {
                java.security.MessageDigest sha1 =
                        java.security.MessageDigest.getInstance("SHA-1");
                sha1.update(dex, 32, dex.length - 32);
                byte[] sig = sha1.digest();
                System.arraycopy(sig, 0, dex, 12, 20);
                java.util.zip.Adler32 adler = new java.util.zip.Adler32();
                adler.update(dex, 12, dex.length - 12);
                Le.putI32(dex, 8, (int) adler.getValue());
                return true;
            } catch (java.security.NoSuchAlgorithmException e) {
                return false;
            }
        }

        private static int indexOfBytes(byte[] hay, byte[] needle,
                                        int from) {
            return Loop2Guard.indexOfBytes(hay, needle, from); // KMP
        }

        /**
         * Stage 23 slim: precompute lower-density drawable/mipmap
         * variants to drop. A variant is dropped only when the same
         * resource (same directory qualifiers ignoring density and
         * -vNN, same file name) also exists at a strictly higher
         * explicit density. Icon entries (resolved or heuristic),
         * drawable replacements and splash entries are protected.
         */
        void prepareSlim(List<String> names) {
            if (!options.slimClone) return;
            java.util.Map<String, Integer> bestDensity =
                    new java.util.HashMap<>();
            java.util.Map<String, String[]> parsed =
                    new java.util.HashMap<>();
            for (String name : names) {
                String[] p = densityVariant(name);
                if (p == null) continue;
                parsed.put(name, p);
                int density = Integer.parseInt(p[1]);
                bestDensity.merge(p[0], density, Math::max);
            }
            for (java.util.Map.Entry<String, String[]> e
                    : parsed.entrySet()) {
                String name = e.getKey();
                int density = Integer.parseInt(e.getValue()[1]);
                if (density >= bestDensity.get(e.getValue()[0])) continue;
                if (isSlimProtected(name)) continue;
                slimDropNames.add(name);
            }
        }

        private boolean isSlimProtected(String name) {
            return name.equals("AndroidManifest.xml")
                    || name.equals("resources.arsc")
                    || dexIndex(name) != null
                    || options.resolvedIconEntries.contains(name)
                    || options.vectorReplacePaths.contains(name)
                    || isLauncherIconEntry(name)
                    || AdaptiveIcon.isAdaptiveIconXml(name)
                    || options.drawableReplacements.containsKey(name)
                    || (splashOpts && isSplashEntry(name))
                    || name.startsWith("META-INF/services/");
        }

        /**
         * [groupKey, densityRank] for res drawable/mipmap entries
         * entries with an explicit density qualifier, else null.
         * Qualifiers other than density and -vNN must match for two
         * entries to group (e.g. night variants stay separate).
         */
        private static String[] densityVariant(String name) {
            if (!name.startsWith("res/")) return null;
            int slash = name.indexOf('/', 4);
            if (slash < 0) return null;
            String dir = name.substring(4, slash);
            String file = name.substring(slash + 1);
            if (file.contains("/")) return null;
            String[] parts = dir.split("-");
            if (!"drawable".equals(parts[0]) && !"mipmap".equals(parts[0])) {
                return null;
            }
            java.util.Map<String, Integer> ranks =
                    new java.util.HashMap<>();
            ranks.put("ldpi", 120);
            ranks.put("mdpi", 160);
            ranks.put("hdpi", 240);
            ranks.put("xhdpi", 320);
            ranks.put("xxhdpi", 480);
            ranks.put("xxxhdpi", 640);
            Integer rank = null;
            List<String> rest = new ArrayList<>();
            rest.add(parts[0]);
            for (int i = 1; i < parts.length; i++) {
                if (ranks.containsKey(parts[i])) {
                    if (rank != null) return null; // two densities: odd
                    rank = ranks.get(parts[i]);
                } else if (parts[i].matches("v\\d+")) {
                    // version qualifier: ignore for grouping
                } else {
                    rest.add(parts[i]);
                }
            }
            if (rank == null) return null;
            return new String[]{String.join("-", rest) + "/" + file,
                    String.valueOf(rank)};
        }

        /** Slim drops that need no precomputation. */
        boolean isSlimJunk(String name) {
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            String base = lower.substring(lower.lastIndexOf('/') + 1);
            if (base.equals(".ds_store") || base.equals("thumbs.db")
                    || base.equals("desktop.ini")) return true;
            // dexopt / baseline-profile artifacts: startup hints for
            // the original package; safe (if slower) to drop.
            if (lower.startsWith("assets/dexopt/")
                    || lower.startsWith("dexopt/")
                    || lower.startsWith("oat/")
                    || base.equals("baseline.prof")
                    || base.equals("baseline.profm")
                    || lower.endsWith(".odex") || lower.endsWith(".vdex")
                    || lower.endsWith(".art")) return true;
            return false;
        }

        private PngIcon.Image decodePickedImage(byte[] png, int maxLongEdge,
                                                String what) {
            if (png == null) return null;
            try {
                return PngIcon.decodeForReplacement(png, maxLongEdge);
            } catch (Exception e) {
                result.warnings.add("The picked " + what
                        + " could not be used (" + e.getMessage()
                        + "); the original was kept.");
                return null;
            }
        }

        @Override
        public void duplicateSkipped(String name) {
            result.duplicateEntriesSkipped++;
            if (duplicateNames.size() < 5) duplicateNames.add(name);
        }

        @Override
        public void transformSkippedTooLarge(String name, long size) {
            tooLargeSkipped++;
            if (tooLargeNames.size() < 5) tooLargeNames.add(name);
        }

        @Override
        public boolean drop(String name) {
            if (options.slimClone && !isSlimProtected(name)) {
                boolean slimDrop = slimDropNames.contains(name)
                        || isSlimJunk(name)
                        // Slim drops non-device ABI libs even when
                        // native mode is "full".
                        || (CloneLogic.isNativeLibEntry(name)
                                && !CloneLogic.keepEntry("essential", name,
                                        options.deviceAbi));
                if (slimDrop) {
                    result.slimEntriesRemoved++;
                    if (CloneLogic.isNativeLibEntry(name)) {
                        result.nativeLibsRemoved++;
                    }
                    return true;
                }
            }
            boolean keep = CloneLogic.keepEntry(options.nativeHooksMode, name,
                    options.deviceAbi);
            if (CloneLogic.isNativeLibEntry(name)) {
                if (keep) result.nativeLibsKept++;
                else result.nativeLibsRemoved++;
            }
            return !keep;
        }

        @Override
        public boolean wants(String name) {
            return name.equals("AndroidManifest.xml") || name.equals("resources.arsc")
                    || (iconOpts && isIconEntry(name))
                    || options.drawableReplacements.containsKey(name)
                    || (splashOpts && isSplashEntry(name))
                    || isXmlResourceEntry(name)
                    || hexMatches(name);
        }

        @Override
        public byte[] transform(String name, byte[] original) throws IOException {
            if (name.equals("AndroidManifest.xml")) {
                try {
                    Axml axml = Axml.parse(original);
                    byte[] patched = axml.patch(oldPkg, newPkg, options,
                            splitManifests, result.warnings);
                    result.referenceRewrites += axml.referenceRewrites;
                    result.relativeClassesExpanded += axml.relativeClassesExpanded;
                    result.sharedUserRemoved |= axml.sharedUserRemoved;
                    result.knownSignerCleaned += axml.knownSignerCleaned;
                    result.taskAffinityIsolated += axml.taskAffinityIsolated;
                    result.duplicateAuthoritiesRemoved +=
                            axml.duplicateAuthoritiesRemoved;
                    result.duplicatePermissionDeclsRemoved +=
                            axml.duplicatePermissionDeclsRemoved;
                    result.unresolvedIdentityRefs += axml.unresolvedIdentityRefs;
                    result.adIdDeclared |= axml.adIdDeclared;
                    result.adIdRemoved |= axml.adIdRemoved;
                    result.vendorAuthoritiesKept.addAll(axml.vendorAuthoritiesKept);
                    result.vendorPermissionsKept.addAll(axml.vendorPermissionsKept);
                    result.intentFiltersRemoved += axml.intentFiltersRemoved;
                    result.sdkOverridesApplied += axml.sdkOverridesApplied;
                    result.themeApplied |= axml.themeApplied;
                    result.shortcutAliasAdded += axml.shortcutAliasAdded;
                    return applyHex(name, patched);
                } catch (MergeFailedException e) {
                    throw e;
                } catch (Exception e) {
                    if (options.mergeSplits) {
                        throw new MergeFailedException(
                                "split manifests could not be merged ("
                                        + e.getMessage() + ")", e);
                    }
                    if (e instanceof IOException) throw (IOException) e;
                    throw new IOException("AndroidManifest.xml patch "
                            + "failed: " + e.getMessage(), e);
                }
            }
            if (name.equals("resources.arsc")) {
                byte[] base = mergedArsc != null ? mergedArsc : original;
                try {
                    return applyHex(name,
                            Arsc.patch(base, oldPkg, newPkg, options, result));
                } catch (IOException e) {
                    // In merge mode an unpatchable table is a merge
                    // failure (session-install fallback), not a
                    // generic clone failure (S-2/K4).
                    if (options.mergeSplits) {
                        throw new MergeFailedException(e.getMessage(), e);
                    }
                    throw e;
                }
            }
            byte[] current = null;
            if (options.drawableReplacements.containsKey(name)) {
                current = replaceDrawable(name, original,
                        options.drawableReplacements.get(name), options);
                if (current != null) {
                    result.drawableEntriesReplaced++;
                    drawablesDone.add(name);
                }
            }
            if (splashOpts && isSplashEntry(name) && current == null) {
                current = patchSplashEntry(name, original);
            }
            if (iconOpts && isIconEntry(name)) {
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                boolean adaptivePart = AdaptiveIcon.isAdaptivePartEntry(name)
                        || options.resolvedIconEntries.contains(name);
                try {
                    if (!options.iconFallbackResIds.isEmpty()
                            && options.iconFallbackPaths.contains(name)
                            && lower.endsWith(".xml")) {
                        // Stage 29: whole-icon fallback repoints
                        // the manifest icon at a generated PNG;
                        // this original XML layer no longer displays.
                        // Bitmap layers fall through and are still
                        // processed below (0.27.9): if any config or
                        // split table still resolves to a layer file,
                        // it must show the edited icon at a sharp
                        // size, never the original or a tiny stub.
                        result.iconEntriesReplaced++;
                        if (adaptivePart) result.adaptiveEntriesProcessed++;
                        current = original;
                    } else if (options.iconWrapperPaths.contains(name)) {
                        // Wrapper (inset/layer-list/...) whose
                        // referenced parts are processed below /
                        // in their own entries; recolor literal
                        // shape/gradient colors when present.
                        byte[] recolored = AdaptiveIcon.recolorVector(
                                original, options.iconTintRgb,
                                options.iconGrayscale);
                        if (recolored != null) {
                            result.vectorEntriesRecolored++;
                            current = recolored;
                        } else {
                            current = original;
                        }
                        result.iconEntriesReplaced++;
                        if (adaptivePart) result.adaptiveEntriesProcessed++;
                    } else if (lower.endsWith(".png") && PngIcon.isPng(original)) {
                        byte[] processed = PngIcon.process(original, options, replacement);
                        result.iconEntriesReplaced++;
                        if (adaptivePart) result.adaptiveEntriesProcessed++;
                        current = processed;
                    } else if (lower.endsWith(".webp") && options.webpCodec != null) {
                        byte[] processed = options.webpCodec.processWebp(
                                original, options, options.replacementIconPng);
                        if (processed != null) {
                            result.iconEntriesReplaced++;
                            if (adaptivePart) result.adaptiveEntriesProcessed++;
                            current = processed;
                        }
                    }
                    if (current == null
                            && options.vectorReplacePaths.contains(name)) {
                        // Stage 23: this vector foreground is being
                        // repointed at the replacement PNG in
                        // resources.arsc; the vector file itself
                        // ships unchanged but no longer displays.
                        result.iconEntriesReplaced++;
                        if (adaptivePart) result.adaptiveEntriesProcessed++;
                        current = original;
                    }
                    if (current == null && (AdaptiveIcon.isVectorIconEntry(name)
                            || (options.resolvedIconEntries.contains(name)
                                    && lower.endsWith(".xml")))) {
                        byte[] work = original;
                        byte[] recolored = AdaptiveIcon.recolorVector(
                                work, options.iconTintRgb, options.iconGrayscale);
                        if (recolored != null) {
                            result.vectorEntriesRecolored++;
                            work = recolored;
                        }
                        byte[] transformed = AdaptiveIcon.transformVector(
                                work, options.iconRotateDegrees,
                                options.iconFlipHorizontal);
                        if (transformed != null) {
                            result.vectorEntriesTransformed++;
                            work = transformed;
                        }
                        if (options.iconBadgeNumber > 0) {
                            byte[] badged = AdaptiveIcon.addVectorBadge(
                                    work, options.iconBadgeNumber);
                            if (badged != null) {
                                result.vectorBadgeApplied++;
                                work = badged;
                            }
                        }
                        if (work != original) {
                            if (adaptivePart) result.adaptiveEntriesProcessed++;
                            current = work;
                        }
                    }
                } catch (Exception e) {
                    // fall through to skipped
                }
                if (current != null) {
                    if (result.iconProcessedNames.size() < 24) {
                        result.iconProcessedNames.add(name);
                    }
                } else if (!AdaptiveIcon.isAdaptiveIconXml(name)
                        && !AdaptiveIcon.isAdaptiveIconContent(original)) {
                    result.iconEntriesSkipped++;
                    if (result.iconSkippedNames.size() < 24) {
                        result.iconSkippedNames.add(name);
                    }
                }
            }
            if (isXmlResourceEntry(name)) {
                byte[] base = current != null ? current : original;
                int[] count = new int[1];
                int[] failures = new int[1];
                byte[] rewritten = Axml.rewriteReferences(
                        base, oldPkg, newPkg, count, failures);
                result.xmlRewriteFailures += failures[0];
                if (count[0] > 0) {
                    result.referenceRewrites += count[0];
                    result.xmlFilesRewritten++;
                    current = rewritten;
                }
            }
            // Stage 23 hex rules run last, over the processed bytes.
            byte[] base = current != null ? current : original;
            byte[] hexed = applyHex(name, base);
            return hexed != base ? hexed : current;
        }

        private boolean isIconEntry(String name) {
            return isLauncherIconEntry(name)
                    || options.resolvedIconEntries.contains(name);
        }

        private byte[] patchSplashEntry(String name, byte[] original) {
            try {
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                if (splashReplacement != null && lower.endsWith(".png")
                        && PngIcon.isPng(original)) {
                    int[] target = PngIcon.dimensions(original);
                    if (target == null) throw new IOException("bad splash PNG");
                    result.splashEntriesPatched++;
                    return PngIcon.encode(PngIcon.resize(
                            splashReplacement, target[0], target[1]));
                }
                if (splashReplacement != null && lower.endsWith(".webp")
                        && options.webpCodec != null) {
                    CloneOptions plain = new CloneOptions();
                    plain.webpCodec = options.webpCodec;
                    byte[] processed = options.webpCodec.processWebp(
                            original, plain, options.splashImagePng);
                    if (processed != null) result.splashEntriesPatched++;
                    return processed;
                }
                if (options.splashColorRgb >= 0 && lower.endsWith(".webp")
                        && options.webpCodec != null) {
                    // Solid-color splash over a WebP entry, through
                    // the platform codec (it resizes to the entry).
                    PngIcon.Image solid = new PngIcon.Image(64, 64);
                    java.util.Arrays.fill(solid.argb,
                            0xff000000 | options.splashColorRgb);
                    CloneOptions plain = new CloneOptions();
                    plain.webpCodec = options.webpCodec;
                    byte[] processed = options.webpCodec.processWebp(
                            original, plain, PngIcon.encode(solid));
                    if (processed != null) result.splashEntriesPatched++;
                    return processed;
                }
                if (options.splashColorRgb >= 0 && lower.endsWith(".xml")) {
                    int[] count = new int[1];
                    byte[] patched = AdaptiveIcon.patchSplashDrawable(
                            original, options.splashColorRgb, count);
                    if (patched != null) {
                        // Count entries patched, not colors set,
                        // matching the PNG/WebP branches.
                        result.splashEntriesPatched++;
                        return patched;
                    }
                }
                if (options.splashColorRgb >= 0 && lower.endsWith(".png")
                        && PngIcon.isPng(original)) {
                    int[] dims = PngIcon.dimensions(original);
                    if (dims == null) throw new IOException("bad splash PNG");
                    PngIcon.Image solid = new PngIcon.Image(dims[0], dims[1]);
                    java.util.Arrays.fill(solid.argb,
                            0xff000000 | options.splashColorRgb);
                    result.splashEntriesPatched++;
                    return PngIcon.encode(solid);
                }
            } catch (Exception ignored) {
                // Keep original; counted so finishResult can warn
                // even when other splash entries patched fine.
                splashFailures++;
            }
            return null;
        }
    }

    /**
     * Replace one drawable entry with a picked image, resized to the
     * entry's own dimensions (stage 14). PNG goes through PngIcon;
     * WebP through the platform codec with icon transforms disabled.
     * Returns null to keep the original entry.
     */
    private static byte[] replaceDrawable(String name, byte[] original,
                                          byte[] replacementPng,
                                          CloneOptions options) {
        try {
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            if (lower.endsWith(".png") && PngIcon.isPng(original)
                    && PngIcon.isPng(replacementPng)) {
                int[] target = PngIcon.dimensions(original);
                if (target == null) return null;
                PngIcon.Image repl = PngIcon.decodeForReplacement(
                        replacementPng, 2048);
                return PngIcon.encode(PngIcon.resizeCover(
                        repl, target[0], target[1]));
            }
            if (lower.endsWith(".webp") && options.webpCodec != null) {
                CloneOptions plain = new CloneOptions();
                plain.webpCodec = options.webpCodec;
                return options.webpCodec.processWebp(original, plain, replacementPng);
            }
        } catch (Exception ignored) {
            // Keep the original entry; caller counts it as not replaced.
        }
        return null;
    }

    /** Binary XML resource entries under res/ (stage 13 reference rewrite). */
    static boolean isXmlResourceEntry(String name) {
        return name.startsWith("res/") && name.toLowerCase(java.util.Locale.ROOT).endsWith(".xml");
    }

    private static byte[] readEntry(File apk, String name) throws IOException {
        return readEntry(apk, name, 512L * 1024 * 1024);
    }

    private static byte[] readEntry(File apk, String name, long cap)
            throws IOException {
        try (ZipFile zip = new ZipFile(apk)) {
            // Consistency with the shipper: duplicate essential
            // entries are rejected everywhere, not read as the
            // last copy here and shipped as the first copy there.
            if (Loop2Guard.isEssentialEntry(name)) {
                int seenEssential = 0;
                Enumeration<? extends ZipEntry> scan = zip.entries();
                while (scan.hasMoreElements()) {
                    if (name.equals(scan.nextElement().getName())
                            && ++seenEssential > 1) {
                        throw new IOException("APK contains duplicate "
                                + name + " entries; refusing to clone "
                                + "it because the package/resources "
                                + "that would ship are ambiguous");
                    }
                }
            }
            ZipEntry entry = zip.getEntry(name);
            if (entry == null) return null;
            if (entry.getSize() > cap) {
                throw new IOException("entry \"" + name + "\" in "
                        + apk.getName() + " is too large (" + entry.getSize()
                        + " bytes, limit " + cap + ")");
            }
            try (InputStream in = zip.getInputStream(entry)) {
                return readAll(in, cap);
            }
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        return readAll(in, 512L * 1024 * 1024);
    }

    private static byte[] readAll(InputStream in, long cap) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (out.size() + n > cap) {
                throw new IOException("entry expands beyond the limit ("
                        + cap + " bytes)");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    // --- Validation / output safety ---

    private static final java.util.regex.Pattern PACKAGE_PATTERN =
            java.util.regex.Pattern.compile(
                    "[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*");

    /**
     * Validate old/new package names. The new name must be a valid
     * Android package name and fit the 127-char resources.arsc
     * package-name field. Stage 17: no stricter than Android --
     * single-segment names and segments starting with an underscore
     * (both installable) are accepted.
     */
    static void validatePackages(String oldPkg, String newPkg) throws IOException {
        if (oldPkg == null || oldPkg.isEmpty()) {
            throw new IOException("original package name is missing");
        }
        if (newPkg == null || !PACKAGE_PATTERN.matcher(newPkg).matches()) {
            throw new IOException("new package name \"" + newPkg
                    + "\" is not a valid Android package name");
        }
        if (oldPkg.length() > 255) {
            throw new IOException("original package name is too long ("
                    + oldPkg.length() + " chars, maximum 255)");
        }
        if (newPkg.length() > 127) {
            throw new IOException("new package name is too long ("
                    + newPkg.length() + " chars, maximum 127)");
        }
        if (oldPkg.equals(newPkg)) {
            throw new IOException("new package name must differ from the original");
        }
    }

    /** The manifest package of an APK part; validates against oldPkg. */
    private static Axml.Metadata manifestMetadata(File apk, String oldPkg)
            throws IOException {
        byte[] manifest = readEntry(apk, "AndroidManifest.xml", 16L * 1024 * 1024);
        if (manifest == null) {
            throw new IOException("AndroidManifest.xml not found in "
                    + apk.getName());
        }
        Axml.Metadata m;
        try {
            m = Axml.parse(manifest).metadata();
        } catch (IllegalArgumentException e) {
            throw new IOException("malformed AndroidManifest.xml in "
                    + apk.getName() + ": " + e.getMessage(), e);
        }
        if (m.packageName == null || !m.packageName.equals(oldPkg)) {
            throw new IOException("package mismatch: manifest of "
                    + apk.getName() + " is \"" + m.packageName
                    + "\" but cloning was requested for \"" + oldPkg
                    + "\"; refusing to produce a clone that could "
                    + "overwrite the original app");
        }
        return m;
    }

    /** Re-sign a copy of an APK with the given key, entries and
     *  package unchanged (old signature files stripped). Used to
     *  prepare signed split fixtures; merge requires signed parts. */
    public static void signApkCopy(File input, File outFile,
                                   PrivateKey key, X509Certificate cert)
            throws Exception {
        checkInputOutput(java.util.Collections.singletonList(input), outFile);
        ApkSigner.validateKeyCert(key, cert);
        File parent = outFile.getAbsoluteFile().getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = File.createTempFile("clone-sign", ".apk", parent);
        boolean done = false;
        try {
            long cdOffset = ZipRebuild.rebuild(input, tmp,
                    (name, original) -> null);
            ApkSigner.sign(tmp, cdOffset, key, cert);
            try {
                java.nio.file.Files.move(tmp.toPath(), outFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException moveFailed) {
                if (!tmp.renameTo(outFile)) throw moveFailed;
            }
            done = true;
        } finally {
            if (!done) tmp.delete();
        }
    }

    private static void checkInputOutput(List<File> inputs, File outFile)
            throws IOException {
        String outCanonical = outFile.getCanonicalPath();
        for (File input : inputs) {
            if (input.getCanonicalPath().equals(outCanonical)) {
                throw new IOException("output file must differ from the "
                        + "source APK (refusing to overwrite the original)");
            }
        }
    }

    /**
     * Build + sign into a unique temp file in the output directory,
     * then move into place. A failure leaves any previous output
     * untouched and no partial APK behind.
     */
    private static void buildAndSign(List<ZipRebuild.Source> sources,
                                     File outFile, Transform transform,
                                     PrivateKey key, X509Certificate cert)
            throws Exception {
        File parent = outFile.getAbsoluteFile().getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = File.createTempFile("clone-out", ".apk", parent);
        boolean done = false;
        try {
            long cdOffset = ZipRebuild.rebuildSources(sources, tmp, transform);
            ApkSigner.sign(tmp, cdOffset, key, cert);
            try {
                java.nio.file.Files.move(tmp.toPath(), outFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException moveFailed) {
                if (!tmp.renameTo(outFile)) throw moveFailed;
            }
            done = true;
        } finally {
            if (!done) tmp.delete();
        }
    }
}
