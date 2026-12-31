package echo.celestine.app.engine;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;

/**
 * Clone options (stage 7), modeled on the manifest/icon-level options of
 * classic cloners. Only options a basic local engine can do honestly:
 * package/label/version, orientation lock, permission removal,
 * debuggable, hide-from-launcher, and launcher-icon processing.
 * Identity spoofing / runtime modding options are out of scope.
 */
public final class CloneOptions {
    /** New application label; null keeps the original. */
    public String newLabel;
    /** Version name override; null/empty keeps the original. */
    public String versionName;
    /** Version code override; -1 keeps the original. Setting this
     *  also clears versionCodeMajor so the override is effective. */
    public int versionCode = -1;
    /**
     * Long version code override (versionCodeMajor << 32 | versionCode);
     * -1 keeps the original. Takes precedence over versionCode.
     * Bridge: pass the user's long version code here.
     */
    public long versionCodeLong = -1;
    /** screenOrientation value for all activities; -2 keeps original,
     *  -1 unspecified, 0 landscape, 1 portrait. */
    public int orientation = -2;
    /** Permissions (uses-permission names) to remove. */
    public final Set<String> removePermissions = new HashSet<>();
    /** android:debuggable override; null keeps the original. */
    public Boolean debuggable;
    /** Remove the LAUNCHER category so the clone has no launcher icon. */
    public boolean hideFromLauncher;

    // --- Stage 8 manifest toggles (null = keep original) ---
    public Boolean allowBackup;
    public Boolean largeHeap;
    public Boolean usesCleartextTraffic;
    public Boolean resizeableActivity;
    public Boolean hardwareAccelerated;
    public Boolean supportsRtl;
    public Boolean extractNativeLibs;
    /** android:excludeFromRecents on all activities. */
    public Boolean excludeFromRecents;
    /** Components to disable: "type:name" (activity/service/receiver/provider). */
    public final Set<String> disableComponents = new HashSet<>();
    /** Disable every receiver listening for BOOT_COMPLETED. */
    public boolean disableBootReceivers;

    // --- Native hooks mode (stage 9) ---
    /**
     * "essential" (default): keep only arm64-v8a native libs - the
     * ABI EchoApp itself ships for; on a non-arm64 device this mode
     * would strip the libs the clone needs, so use "full" there.
     * Smallest, best result on arm64. "full": keep every ABI's
     * native libs. "disable": strip all native libs from the clone
     * (may break apps that need them). This engine injects no runtime
     * hooks; the mode only controls which native libraries ship.
     */
    public String nativeHooksMode = "essential";
    /**
     * Device ABI kept by "essential" native-lib mode (stage 17).
     * Defaults to arm64-v8a (EchoApp's own ABI) for compatibility;
     * the bridge should set this from Build.SUPPORTED_ABIS[0] so
     * essential mode keeps the right libraries on non-arm64 devices.
     */
    public String deviceAbi = "arm64-v8a";

    // --- Icon options ---
    /** Replacement icon image (PNG bytes); null keeps source icon. */
    public byte[] replacementIconPng;
    /** Tint color 0xRRGGBB applied to icon; -1 = no tint. */
    public int iconTintRgb = -1;
    public boolean iconGrayscale;
    /** Rotate icon by any angle 0-360 degrees clockwise. */
    public int iconRotateDegrees;
    public boolean iconFlipHorizontal;
    /** Badge number drawn on icon corner; 0 = no badge. */
    public int iconBadgeNumber;

    /**
     * Platform WebP codec hook (stage 12). The pure-Java engine cannot
     * decode WebP; on Android the bridge supplies a BitmapFactory-based
     * implementation. Returns processed WebP bytes, or null to keep the
     * original entry. JVM tests supply a fake to verify the wiring.
     */
    public interface WebpCodec {
        byte[] processWebp(byte[] originalWebp, CloneOptions opts,
                           byte[] replacementPng) throws Exception;
    }

    /** Optional WebP icon codec; null = WebP icons are skipped. */
    public WebpCodec webpCodec;

    // --- Stage 14: intent-filter editing + drawable replacement ---
    /** Intent filters to remove, keyed "type:name:indexInComponent". */
    public final Set<String> removeIntentFilters = new HashSet<>();
    /** Remove every deep-link (VIEW/BROWSABLE + data) filter except launcher. */
    public boolean removeDeepLinkFilters;
    /** Scheme override for deep-link data elements; null/empty keeps. */
    public String intentScheme;
    /** Host override for deep-link data elements; null/empty keeps. */
    public String intentHost;
    /** Drawable entry replacements: ZIP entry name -> PNG image bytes. */
    public final Map<String, byte[]> drawableReplacements = new HashMap<>();
    /** Internal: true when this options copy targets a split part. */
    public boolean splitPart;

    // --- Stage 15: hard items ---
    /** Merge base+splits into one APK instead of session install. */
    public boolean mergeSplits;
    /** Splash/window-background color 0xRRGGBB; -1 keeps original. */
    public int splashColorRgb = -1;
    /** Replacement splash image (PNG bytes); null keeps original. */
    public byte[] splashImagePng;
    /** Forced locale for string resources, e.g. "in" or "in-ID"; null/empty keeps. */
    public String forceLocale;
    /** Internal: color resource IDs used as adaptive-icon background. */
    public final Set<Integer> adaptiveBackgroundColorResIds = new HashSet<>();
    /** Internal: icon entry paths resolved via manifest/arsc (stage 22). */
    public final Set<String> resolvedIconEntries = new HashSet<>();

    // --- Stage 23: rule log, slim, SDK/theme, alias, hex ---
    /** Compatibility-rule id that produced these options; log only. */
    public String ruleId;
    /** Compatibility-rule display name; log only. */
    public String ruleName;
    /**
     * Slim clone: drop non-device-ABI native libs (even in "full"
     * native mode), lower-density drawable/mipmap variants when a
     * higher-density variant of the same resource exists, dexopt /
     * baseline-profile artifacts, and junk entries (.DS_Store etc.).
     * Never drops dex, resources.arsc, the manifest, resolved icon
     * entries, META-INF/services, or device-ABI libs.
     */
    public boolean slimClone;
    /** uses-sdk android:minSdkVersion override; -1 keeps original. */
    public int minSdkOverride = -1;
    /** uses-sdk android:targetSdkVersion override; -1 keeps original. */
    public int targetSdkOverride = -1;
    /**
     * Application theme override: null/empty/"keep" keeps original,
     * else "material-light", "material-dark", "device-light" or
     * "device-dark" (android.R.style Theme_Material[_Light] /
     * Theme_DeviceDefault[_Light]). Unknown values warn and keep.
     * Warning: apps built for AppCompat/MaterialComponents themes
     * may crash or look wrong under a framework theme.
     */
    public String themeStyle;
    /**
     * Add an extra launcher activity-alias
     * (newPackage + ".EchoShortcut") pointing at the launcher
     * activity, labelled with the clone name. Base APK only;
     * skipped with a warning when there is no launcher activity or
     * hideFromLauncher is also set.
     */
    public boolean shortcutAlias;
    /** 0.27.18 stamp v2: compact options note (JSON string, no icon
     *  image, no key material) written as echoapp.options meta-data
     *  in the clone base manifest; null/empty writes no entry. */
    public String stampOptions;
    /** 0.27.18 stamp v2: clone name written as echoapp.name. */
    public String stampName;
    /**
     * Same-length hex search/replace rules, each
     * {entryPattern, findHex, replaceHex}. entryPattern is a glob
     * (* and ?) or, without wildcards, a substring match on the ZIP
     * entry name. find/replace must decode to the same byte length;
     * signing files are never touched. Invalid rules warn + skip.
     */
    public final List<String[]> hexReplacements = new ArrayList<>();
    /** Internal (stage 23): vector foreground res ids to repoint at
     *  the replacement PNG entry in resources.arsc. */
    public final Set<Integer> vectorReplaceResIds = new HashSet<>();
    /** Internal (stage 23): vector entry paths being replaced. */
    public final Set<String> vectorReplacePaths = new HashSet<>();
    /** Internal (stage 23): added PNG entry name for vector replace. */
    public String vectorReplaceEntryName;
    /** Internal (stage 23): PNG bytes for vectorReplaceEntryName. */
    public byte[] vectorReplacePngBytes;
    /** Internal (iteration 1): non-icon XML entries that also
     *  reference a vector-replace resource id. Repointing changes
     *  those places too, so the count is warned/logged. -1 = the
     *  scan could not run (too many entries). */
    public int vectorReplaceSharedRefs;
    /** Internal (iteration 1): names of those shared entries (cap 5). */
    public final List<String> vectorReplaceSharedNames = new ArrayList<>();

    /** Manifest icon/roundIcon res ids of the BASE apk, supplied by
     *  the caller so split parts (whose manifests usually declare
     *  no icon) still repoint the same icon resource in their own
     *  resources.arsc. Without this a density split keeps pointing
     *  at the original icon entries and Android config selection
     *  can pick those over the base fallback (0.27.9, Twitter
     *  split clone showed a tiny blurred icon in the installer). */
    public final Set<Integer> knownIconResIds = new HashSet<>();

    // --- Stage 29: whole-icon fallback ---
    /** Internal: manifest icon/roundIcon res ids repointed at the
     *  generated edited PNG when some icon layer form is unsupported
     *  (inset/layer-list/alias/monochrome/gradient...), so the edit
     *  always wins on the launcher, themed icons included. */
    public final Set<Integer> iconFallbackResIds = new HashSet<>();
    /** Internal: added PNG entry name for the fallback icon. */
    public String iconFallbackEntryName;
    /** Internal: PNG bytes for iconFallbackEntryName. */
    public byte[] iconFallbackPngBytes;
    /** Internal: "path (form)" lines explaining the fallback. */
    public final List<String> iconFallbackForms = new ArrayList<>();
    /** Internal: resolved icon entries bypassed by the fallback
     *  (counted processed, not skipped). */
    public final Set<String> iconFallbackPaths = new HashSet<>();
    /** Internal (0.27.10): key names of the manifest icon entries
     *  in the base table. Split tables may carry the same icon
     *  under a different package byte or entry index (device log
     *  2026-12-30: config.xxhdpi repoint missed), so Arsc also
     *  matches fallback entries by type id + key name. */
    public final Set<String> iconFallbackKeyNames = new HashSet<>();
    /** Internal: wrapper XML entries (inset/layer-list/...) whose
     *  referenced parts are processed; counted processed. */
    public final Set<String> iconWrapperPaths = new HashSet<>();
    /** Internal: color res ids referenced by vector icon parts,
     *  recolored in resources.arsc on tint/grayscale. */
    public final Set<Integer> iconColorResIds = new HashSet<>();

    // --- Stage 13: preset + resource editing ---
    /**
     * Compatibility preset name: safe/balanced/privacy/minimal/custom.
     * Stage 17: the engine APPLIES a known preset itself (see
     * applyPreset) instead of silently ignoring the field, so a
     * caller that forgets to translate it still gets the preset.
     * The default is therefore "custom" (no preset requested):
     * direct engine callers who set explicit options must not have
     * them overridden by an unrequested default preset. The bridge
     * always sets this from the UI selection.
     */
    public String preset = "custom";

    /** Sensitive permissions removed by the privacy preset. */
    static final java.util.Set<String> SENSITIVE_PERMISSIONS =
            new HashSet<>(java.util.Arrays.asList(
                    "CAMERA", "RECORD_AUDIO", "ACCESS_FINE_LOCATION",
                    "ACCESS_COARSE_LOCATION", "READ_CONTACTS",
                    "WRITE_CONTACTS", "READ_SMS", "SEND_SMS",
                    "RECEIVE_SMS", "READ_EXTERNAL_STORAGE",
                    "WRITE_EXTERNAL_STORAGE", "READ_MEDIA_IMAGES",
                    "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO",
                    "READ_PHONE_STATE", "CALL_PHONE", "BODY_SENSORS",
                    "READ_CALENDAR", "WRITE_CALENDAR", "GET_ACCOUNTS",
                    "ACCESS_BACKGROUND_LOCATION", "BLUETOOTH_CONNECT",
                    "NEARBY_WIFI_DEVICES"));

    /** True when a uses-permission name is sensitive (privacy preset). */
    static boolean isSensitivePermission(String permission) {
        if (permission == null) return false;
        // 0.27.8: Advertising ID permission (exact name only; a
        // vendor *.AD_ID permission is not the Google one).
        if ("com.google.android.gms.permission.AD_ID".equals(permission)) {
            return true;
        }
        int dot = permission.lastIndexOf('.');
        String shortName = dot >= 0 ? permission.substring(dot + 1) : permission;
        return SENSITIVE_PERMISSIONS.contains(shortName);
    }

    /**
     * Apply the named preset to the explicit option fields.
     * Idempotent: a caller (UI/bridge) that already translated the
     * preset into fields gets the same result, because every preset
     * effect is a floor the translated fields already satisfy.
     * Manual choices made after choosing a preset are the caller's
     * responsibility to mark "custom" (the UI does). Returns a
     * warning string for an unknown preset name (treated as custom),
     * or null when the preset was applied / is custom.
     */
    public String applyPreset() {
        String name = preset == null ? "custom" : preset.trim().toLowerCase(java.util.Locale.ROOT);
        switch (name) {
            case "custom":
                return null;
            case "safe":
                nativeHooksMode = "full";
                return null;
            case "balanced":
                nativeHooksMode = "essential";
                return null;
            case "minimal":
                nativeHooksMode = "essential";
                disableBootReceivers = true;
                return null;
            case "privacy":
                nativeHooksMode = "essential";
                disableBootReceivers = true;
                allowBackup = Boolean.FALSE;
                usesCleartextTraffic = Boolean.FALSE;
                debuggable = Boolean.FALSE;
                // Sensitive uses-permission elements are removed in
                // Axml.patch, which can see the actual manifest.
                return null;
            default:
                return "Unknown compatibility preset \"" + preset
                        + "\" was ignored; only the explicit clone "
                        + "options were applied.";
        }
    }

    /**
     * Deep-enough copy: collections/maps are copied and byte arrays
     * cloned, so the engine can mutate its working copy (preset
     * application, adaptive-background prescan, merge flags) without
     * leaking state into the caller's options object. Reusing one
     * CloneOptions for several clones is therefore safe (stage 17).
     * The WebP codec hook is shared by reference.
     */
    public CloneOptions copy() {
        CloneOptions o = new CloneOptions();
        o.newLabel = newLabel;
        o.versionName = versionName;
        o.versionCode = versionCode;
        o.versionCodeLong = versionCodeLong;
        o.orientation = orientation;
        o.removePermissions.addAll(removePermissions);
        o.debuggable = debuggable;
        o.hideFromLauncher = hideFromLauncher;
        o.allowBackup = allowBackup;
        o.largeHeap = largeHeap;
        o.usesCleartextTraffic = usesCleartextTraffic;
        o.resizeableActivity = resizeableActivity;
        o.hardwareAccelerated = hardwareAccelerated;
        o.supportsRtl = supportsRtl;
        o.extractNativeLibs = extractNativeLibs;
        o.excludeFromRecents = excludeFromRecents;
        o.disableComponents.addAll(disableComponents);
        o.disableBootReceivers = disableBootReceivers;
        o.nativeHooksMode = nativeHooksMode;
        o.deviceAbi = deviceAbi;
        o.replacementIconPng = replacementIconPng == null
                ? null : replacementIconPng.clone();
        o.iconTintRgb = iconTintRgb;
        o.iconGrayscale = iconGrayscale;
        o.iconRotateDegrees = iconRotateDegrees;
        o.iconFlipHorizontal = iconFlipHorizontal;
        o.iconBadgeNumber = iconBadgeNumber;
        o.webpCodec = webpCodec;
        o.removeIntentFilters.addAll(removeIntentFilters);
        o.removeDeepLinkFilters = removeDeepLinkFilters;
        o.intentScheme = intentScheme;
        o.intentHost = intentHost;
        for (Map.Entry<String, byte[]> e : drawableReplacements.entrySet()) {
            o.drawableReplacements.put(e.getKey(),
                    e.getValue() == null ? null : e.getValue().clone());
        }
        o.knownIconResIds.addAll(knownIconResIds);
        o.splitPart = splitPart;
        o.mergeSplits = mergeSplits;
        o.splashColorRgb = splashColorRgb;
        o.splashImagePng = splashImagePng == null ? null : splashImagePng.clone();
        o.forceLocale = forceLocale;
        o.adaptiveBackgroundColorResIds.addAll(adaptiveBackgroundColorResIds);
        o.resolvedIconEntries.addAll(resolvedIconEntries);
        o.preset = preset;
        o.colorEdits.putAll(colorEdits);
        o.stringEdits.putAll(stringEdits);
        o.ruleId = ruleId;
        o.ruleName = ruleName;
        o.slimClone = slimClone;
        o.minSdkOverride = minSdkOverride;
        o.targetSdkOverride = targetSdkOverride;
        o.themeStyle = themeStyle;
        o.shortcutAlias = shortcutAlias;
        o.stampOptions = stampOptions;
        o.stampName = stampName;
        for (String[] rule : hexReplacements) {
            o.hexReplacements.add(rule == null ? null : rule.clone());
        }
        // Internal vector-replace state is prescan output for one
        // clone run; it is deliberately not copied (the engine
        // re-prescans its working copy).
        return o;
    }

    /**
     * Clear engine-internal state (adaptive-icon background ids found
     * by a previous prescan, split/merge markers) so this options
     * object can be reused for a different app without leaking the
     * previous app's internal state into it.
     */
    public void resetInternalState() {
        adaptiveBackgroundColorResIds.clear();
        resolvedIconEntries.clear();
        vectorReplaceResIds.clear();
        vectorReplacePaths.clear();
        vectorReplaceEntryName = null;
        vectorReplacePngBytes = null;
        vectorReplaceSharedRefs = 0;
        vectorReplaceSharedNames.clear();
        iconFallbackResIds.clear();
        iconFallbackEntryName = null;
        iconFallbackPngBytes = null;
        iconFallbackForms.clear();
        iconFallbackPaths.clear();
        iconFallbackKeyNames.clear();
        iconWrapperPaths.clear();
        iconColorResIds.clear();
        knownIconResIds.clear();
        splitPart = false;
        mergeSplits = false;
    }
    /** Color resource edits: resource name -> ARGB value. */
    public final Map<String, Integer> colorEdits = new HashMap<>();
    /** String resource edits: resource name -> new value. */
    public final Map<String, String> stringEdits = new HashMap<>();

    /**
     * Options subset applied to split APKs: icon processing,
     * native-lib filtering, preset, permission removal and
     * component-level options (orientation, hide, disable) apply to
     * every part; label, version and application toggles are
     * base-APK concerns and are not repeated on splits.
     */
    public CloneOptions forSplit() {
        CloneOptions o = new CloneOptions();
        // Carry the preset's native-lib mode even when the caller
        // never translated the preset into fields: the base clone
        // applies the preset in the engine, and splits must match.
        String p = preset == null ? "" : preset.trim().toLowerCase(java.util.Locale.ROOT);
        o.nativeHooksMode = "safe".equals(p) ? "full"
                : ("balanced".equals(p) || "minimal".equals(p)
                        || "privacy".equals(p)) ? "essential"
                : nativeHooksMode;
        o.deviceAbi = deviceAbi;
        o.replacementIconPng = replacementIconPng;
        o.knownIconResIds.addAll(knownIconResIds);
        o.iconTintRgb = iconTintRgb;
        o.iconGrayscale = iconGrayscale;
        o.iconRotateDegrees = iconRotateDegrees;
        o.iconFlipHorizontal = iconFlipHorizontal;
        o.iconBadgeNumber = iconBadgeNumber;
        o.webpCodec = webpCodec;
        // Preset and component-level options apply to split
        // manifests too (stage 17, S-4 principle): a permission
        // removed from the base must not reappear from a split, and
        // split activities/receivers get the same orientation,
        // hide-from-launcher and disable treatment as in a merged
        // clone. Label, version and application toggles remain
        // base-manifest concerns.
        o.preset = preset;
        o.removePermissions.addAll(removePermissions);
        o.orientation = orientation;
        o.hideFromLauncher = hideFromLauncher;
        o.excludeFromRecents = excludeFromRecents;
        o.resizeableActivity = resizeableActivity;
        o.disableComponents.addAll(disableComponents);
        o.disableBootReceivers = disableBootReceivers;
        // versionCode/versionCodeLong are base-manifest concerns.
        o.colorEdits.putAll(colorEdits);
        o.stringEdits.putAll(stringEdits);
        // Drawable entries may live in any part; intent filters are a
        // base-manifest concern and are not repeated on splits.
        o.drawableReplacements.putAll(drawableReplacements);
        o.splashColorRgb = splashColorRgb;
        o.splashImagePng = splashImagePng;
        o.forceLocale = forceLocale;
        o.adaptiveBackgroundColorResIds.addAll(adaptiveBackgroundColorResIds);
        o.resolvedIconEntries.addAll(resolvedIconEntries);
        // Stage 23: rule identity (log), slim filtering and hex
        // rules apply to every part; SDK overrides apply to split
        // manifests too so a session install stays consistent.
        // Theme and the shortcut alias are base-manifest concerns
        // (an alias in a split would duplicate the component).
        o.ruleId = ruleId;
        o.ruleName = ruleName;
        o.slimClone = slimClone;
        o.minSdkOverride = minSdkOverride;
        o.targetSdkOverride = targetSdkOverride;
        for (String[] rule : hexReplacements) {
            o.hexReplacements.add(rule == null ? null : rule.clone());
        }
        o.splitPart = true;
        return o;
    }

    public boolean hasIconOptions() {
        return replacementIconPng != null || iconTintRgb >= 0 || iconGrayscale
                || iconRotateDegrees % 360 != 0 || iconFlipHorizontal
                || iconBadgeNumber > 0;
    }

    /** Result details returned to the UI. */
    public static final class Result {
        public int iconEntriesReplaced;
        public int iconEntriesSkipped; // e.g. WebP icons we cannot decode
        /** Adaptive-icon foreground/background entries processed. */
        public int adaptiveEntriesProcessed;
        /** Vector-drawable icon entries recolored (tint/grayscale). */
        public int vectorEntriesRecolored;
        public int nativeLibsKept;
        public int nativeLibsRemoved;
        /** Stage 13 diagnostics. */
        public int referenceRewrites;
        public int xmlFilesRewritten;
        public int colorEditsApplied;
        public int stringEditsApplied;
        /** Stage 14 diagnostics. */
        public int intentFiltersRemoved;
        public int drawableEntriesReplaced;
        /** Stage 15 diagnostics. */
        public int adaptiveBackgroundColorsRecolored;
        public int vectorEntriesTransformed;
        public int splashEntriesPatched;
        public int localeStringsForced;
        public int mergedParts;
        /** Split dex entries renamed to free classesN.dex indices. */
        public int mergedDexRenamed;
        /** META-INF/services files merged across parts. */
        public int mergedServices;
        public int mergedEntries;
        public int mergedDuplicatesResolved;
        /** Stage 17 diagnostics. */
        public String presetApplied;
        public int duplicateEntriesSkipped;
        public int xmlRewriteFailures;
        /** Stage 23 diagnostics. */
        public int slimEntriesRemoved;
        /** Hex byte-sequence occurrences replaced (all rules). */
        public int hexReplacementsApplied;
        /** 1 when the EchoShortcut activity-alias was added. */
        public int shortcutAliasAdded;
        /** Vector icon entries that got a badge overlay group. */
        public int vectorBadgeApplied;
        /** Vector foreground entries repointed at the replacement PNG
         *  (resources.arsc entries repointed, all configs). */
        public int vectorReplacedPng;
        /** Non-icon entries sharing a repointed vector icon id. */
        public int vectorReplaceSharedRefs;
        /** Stage 29: manifest icon entries repointed at the
         *  generated edited PNG (whole-icon fallback). */
        public int iconFallbackApplied;
        /** Stage 29: vector color-reference entries recolored. */
        public int iconColorRefsRecolored;
        /** uses-sdk attributes written (min and/or target). */
        public int sdkOverridesApplied;
        public boolean themeApplied;
        /** Echo of the compatibility rule used, for the log/UI. */
        public String ruleId;
        public String ruleName;
        /** Stage 22: icon entry names processed / skipped, for the log. */
        public final List<String> iconProcessedNames = new ArrayList<>();
        public final List<String> iconSkippedNames = new ArrayList<>();
        /** 0.27.8 manifest-identity diagnostics. */
        public int relativeClassesExpanded;
        public boolean sharedUserRemoved;
        public int knownSignerCleaned;
        public int taskAffinityIsolated;
        public int duplicateAuthoritiesRemoved;
        public int duplicatePermissionDeclsRemoved;
        public int unresolvedIdentityRefs;
        public boolean adIdDeclared;
        public boolean adIdRemoved;
        public final java.util.Set<String> vendorAuthoritiesKept =
                new java.util.TreeSet<>();
        public final java.util.Set<String> vendorPermissionsKept =
                new java.util.TreeSet<>();
        /** DEX headers re-checksummed after manual hex edits. */
        public int dexChecksumsFixed;
        public final List<String> warnings = new ArrayList<>();
        /** Plain-English creation log lines (capped by the UI). */
        public final List<String> log = new ArrayList<>();
    }
}
