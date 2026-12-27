package echo.celestine.app.engine;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * Pure naming / numbering / update / native-lib logic (stage 9).
 * Kept free of Android APIs so it can be unit-tested on the JVM and
 * mirrored by the UI.
 */
public final class CloneLogic {
    private CloneLogic() {}

    /** Clone package name: (original).echo&lt;N&gt;, e.g. com.example.app.echo1. */
    public static String echoPackage(String originalPackage, int number) {
        return originalPackage + ".echo" + Math.max(1, number);
    }

    /**
     * Smallest clone number (&gt;= 1) whose echo package is not already
     * used. {@code usedPackages} should contain clone-record packages
     * and installed package names. If echo1 is taken, returns 2, etc.
     */
    public static int nextFreeNumber(String originalPackage,
                                     Collection<String> usedPackages) {
        Set<String> used = usedPackages == null
                ? new HashSet<>() : new HashSet<>(usedPackages);
        int n = 1;
        while (used.contains(echoPackage(originalPackage, n))) n++;
        return n;
    }

    /** True when the installed original is newer than the clone record. */
    public static boolean isUpdateAvailable(long cloneSourceVersionCode,
                                            long installedVersionCode) {
        return cloneSourceVersionCode > 0
                && installedVersionCode > cloneSourceVersionCode;
    }

    /** True when a manifest split name marks this APK as a split part. */
    public static boolean isSplit(String splitName) {
        return splitName != null && !splitName.trim().isEmpty();
    }

    /**
     * Output file name for one cloned part: base is "<pkg>.apk", splits
     * are "<pkg>-split-<splitName>.apk" (split names sanitized).
     */
    public static String partFileName(String clonePackage, String splitName) {
        if (!isSplit(splitName)) return clonePackage + ".apk";
        String safe = splitName.replaceAll("[^A-Za-z0-9._-]", "_");
        return clonePackage + "-split-" + safe + ".apk";
    }

    public static boolean isNativeLibEntry(String name) {
        // Case-insensitive: some packers write LIB/.../X.SO; the
        // alignment and filtering heuristics must still see them.
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("lib/") && lower.endsWith(".so");
    }

    /**
     * Native hooks mode -> which native libs ship in the clone.
     * This engine injects no runtime hooks; the mode only filters the
     * app's own native libraries:
     *   essential: only arm64-v8a (EchoApp's own ABI; use full on
     *              non-arm64 devices), best result on arm64
     *   full:      every ABI
     *   disable:   no native libs at all
     * Non-native-lib entries are always kept.
     */
    public static boolean keepEntry(String nativeHooksMode, String entryName) {
        return keepEntry(nativeHooksMode, entryName, "arm64-v8a");
    }

    /**
     * As keepEntry, but "essential" keeps the given device ABI
     * instead of assuming arm64-v8a (stage 17). The bridge should
     * pass Build.SUPPORTED_ABIS[0]; null/empty falls back to
     * arm64-v8a, EchoApp's own ABI.
     */
    public static boolean keepEntry(String nativeHooksMode, String entryName,
                                    String deviceAbi) {
        if (!isNativeLibEntry(entryName)) return true;
        String mode = nativeHooksMode == null ? "essential" : nativeHooksMode;
        switch (mode) {
            case "full":
                return true;
            case "disable":
                return false;
            case "essential":
            default:
                String abi = (deviceAbi == null || deviceAbi.trim().isEmpty())
                        ? "arm64-v8a" : deviceAbi.trim();
                String lower = entryName.toLowerCase(java.util.Locale.ROOT);
                return lower.startsWith(
                        "lib/" + abi.toLowerCase(java.util.Locale.ROOT) + "/");
        }
    }
}
