package echo.celestine.app.engine;

import java.util.Comparator;
import java.util.Locale;

/**
 * Pure filtering/sorting logic for the installed-apps list.
 * Kept free of Android APIs so it can be unit-tested on the JVM.
 *
 * Policy: an app is listed only if it is neither a system app
 * (ApplicationInfo.FLAG_SYSTEM = 1) nor an updated system app
 * (ApplicationInfo.FLAG_UPDATED_SYSTEM_APP = 128). Updated system apps
 * are excluded too: their base APK still lives on the system partition
 * and cloning them with the basic engine is not supported. This also
 * means clones installed by the user (plain user apps) are listed.
 *
 * Stage 29 (device request): EchoApp itself and apps cloned by
 * EchoApp are hidden from Installed Apps so they cannot be cloned
 * again. The bridge filters self + the .echo<N> package suffix;
 * the UI additionally filters packages present in clone records
 * (custom clone package names without the suffix).
 */
public final class AppListLogic {
    public static final int FLAG_SYSTEM = 1;
    public static final int FLAG_UPDATED_SYSTEM_APP = 128;

    private AppListLogic() {
    }

    /** EchoApp's own package; never listed as a clone source. */
    public static final String SELF_PACKAGE = "echo.celestine.app";

    /**
     * True for EchoApp itself and EchoApp clones by package shape:
     * "(original).echo<N>" with N >= 1 (auto-numbered clones).
     * Recorded clones with custom package names are filtered by
     * the UI from clone records.
     */
    public static boolean isSelfOrEchoClone(String packageName) {
        if (packageName == null) return false;
        if (SELF_PACKAGE.equals(packageName)) return true;
        int dot = packageName.lastIndexOf(".echo");
        if (dot <= 0) return false;
        String tail = packageName.substring(dot + 5);
        if (tail.isEmpty() || tail.length() > 9) return false;
        for (int i = 0; i < tail.length(); i++) {
            if (!Character.isDigit(tail.charAt(i))) return false;
        }
        return !"0".equals(tail) && tail.charAt(0) != '0';
    }

    /**
     * 0.27.17 installed-clone detection: parse "(original).echo<N>"
     * into {originalPackage, "N"}, or null when the package does
     * not carry the suffix (N >= 1, no leading zero, original must
     * itself look like a package with at least one dot).
     */
    public static String[] parseEchoClone(String packageName) {
        if (packageName == null || SELF_PACKAGE.equals(packageName)) {
            return null;
        }
        int dot = packageName.lastIndexOf(".echo");
        if (dot <= 0) return null;
        String original = packageName.substring(0, dot);
        String tail = packageName.substring(dot + 5);
        if (tail.isEmpty() || tail.length() > 9 || tail.charAt(0) == '0'
                || original.indexOf('.') <= 0
                || original.endsWith(".")) {
            return null;
        }
        for (int i = 0; i < tail.length(); i++) {
            if (!Character.isDigit(tail.charAt(i))) return null;
        }
        return new String[]{original, tail};
    }

    /**
     * True when an installed package is an EchoApp clone: either
     * it carries the 0.27.17 metadata stamp, or its package name
     * has the .echo<N> shape (clones made before the stamp).
     * EchoApp itself is never a clone.
     */
    public static boolean isDetectedClone(String packageName,
                                          boolean stamped) {
        if (packageName == null || SELF_PACKAGE.equals(packageName)) {
            return false;
        }
        return stamped || parseEchoClone(packageName) != null;
    }

    public static boolean isUserApp(int applicationInfoFlags) {
        return (applicationInfoFlags & FLAG_SYSTEM) == 0
                && (applicationInfoFlags & FLAG_UPDATED_SYSTEM_APP) == 0;
    }

    /** Sort by label (case-insensitive), then package name. Nulls last-ish (treated as empty). */
    public static Comparator<String[]> byLabelThenPackage() {
        return (a, b) -> {
            int c = norm(a[0]).compareTo(norm(b[0]));
            if (c != 0) return c;
            return norm(a[1]).compareTo(norm(b[1]));
        };
    }

    public static boolean matchesQuery(String label, String packageName, String query) {
        if (query == null || query.trim().isEmpty()) return true;
        String q = query.trim().toLowerCase(Locale.ROOT);
        return norm(label).contains(q) || norm(packageName).contains(q);
    }

    private static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
