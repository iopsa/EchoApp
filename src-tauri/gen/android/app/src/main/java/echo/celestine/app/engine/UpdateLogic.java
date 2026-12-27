package echo.celestine.app.engine;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Pure logic for the in-app update check (0.26.0).
 *
 * The clone engine stays fully local. The only network use in
 * EchoApp is this update path, and only when the user taps
 * "Check for updates" / "Download and install" in Settings:
 * the latest-release JSON, the SHA256SUMS file and the release
 * APK are fetched from the public GitHub repository below.
 * Everything here is validation so a compromised or unexpected
 * response can never point the downloader/installer elsewhere:
 * fixed repository, https only, GitHub hosts only, fixed asset
 * name shape, and hard size caps.
 */
public final class UpdateLogic {
    private UpdateLogic() {}

    public static final String REPO = "iopsa/EchoApp";
    public static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/" + REPO + "/releases/latest";
    /**
     * Public releases feed. The unauthenticated REST API is capped
     * at 60 requests/hour per IP and mobile carrier NAT makes that
     * limit easy to hit, so the check reads this feed instead.
     */
    public static final String RELEASES_ATOM =
            "https://github.com/" + REPO + "/releases.atom";
    private static final String DOWNLOAD_PREFIX =
            "https://github.com/" + REPO + "/releases/download/";

    /** Caps: release JSON, checksum file, and the APK itself. */
    public static final long MAX_JSON_BYTES = 1024L * 1024;
    public static final long MAX_SUMS_BYTES = 64L * 1024;
    public static final long MAX_APK_BYTES = 64L * 1024 * 1024;
    public static final int MAX_ASSETS = 50;
    public static final int MAX_NOTES_CHARS = 8000;

    private static final Pattern APK_NAME = Pattern.compile(
            "EchoApp-[0-9]+\\.[0-9]+\\.[0-9]+-arm64-release\\.apk");
    private static final Pattern SHA256_HEX = Pattern.compile(
            "[0-9a-fA-F]{64}");

    /**
     * Parse "v0.26.0", "0.26.0" or "0.26" into numeric parts.
     * Returns null for anything else (pre-release suffixes after
     * '-' or '+' are ignored, so "v0.27.0-beta" reads as 0.27.0;
     * the release asset name check still pins the exact build).
     */
    public static int[] parseVersion(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        int cut = s.length();
        int dash = s.indexOf('-');
        if (dash >= 0) cut = Math.min(cut, dash);
        int plus = s.indexOf('+');
        if (plus >= 0) cut = Math.min(cut, plus);
        s = s.substring(0, cut);
        if (s.isEmpty() || s.length() > 32) return null;
        String[] parts = s.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) return null;
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 6) return null;
            for (int j = 0; j < p.length(); j++) {
                if (!Character.isDigit(p.charAt(j))) return null;
            }
            try {
                out[i] = Integer.parseInt(p);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }

    /** -1 / 0 / 1, or Integer.MIN_VALUE when either side is invalid. */
    public static int compareVersions(String a, String b) {
        int[] pa = parseVersion(a);
        int[] pb = parseVersion(b);
        if (pa == null || pb == null) return Integer.MIN_VALUE;
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length ? pa[i] : 0;
            int vb = i < pb.length ? pb[i] : 0;
            if (va != vb) return va < vb ? -1 : 1;
        }
        return 0;
    }

    public static boolean isUpdateAvailable(String current, String latest) {
        int cmp = compareVersions(latest, current);
        return cmp != Integer.MIN_VALUE && cmp > 0;
    }

    /** Exact release asset shape: EchoApp-X.Y.Z-arm64-release.apk */
    public static boolean isReleaseApkName(String name) {
        return name != null && APK_NAME.matcher(name).matches();
    }

    public static boolean isSumsName(String name) {
        return "SHA256SUMS".equals(name) || "SHA256SUMS.txt".equals(name);
    }

    /** Version embedded in a release APK asset name, or null. */
    public static String versionFromApkName(String name) {
        if (!isReleaseApkName(name)) return null;
        return name.substring("EchoApp-".length(),
                name.length() - "-arm64-release.apk".length());
    }

    /**
     * Pick the release APK asset: exact name shape only; if a
     * release ever carries several, the highest version wins.
     */
    public static String pickApkAsset(List<String> names) {
        String best = null;
        if (names == null) return null;
        for (String name : names) {
            if (!isReleaseApkName(name)) continue;
            if (best == null || compareVersions(
                    versionFromApkName(name),
                    versionFromApkName(best)) > 0) {
                best = name;
            }
        }
        return best;
    }

    public static String pickSumsAsset(List<String> names) {
        if (names == null) return null;
        for (String name : names) {
            if (isSumsName(name)) return name;
        }
        return null;
    }

    /**
     * Expected SHA-256 for fileName from SHA256SUMS content
     * ("<hex>  <name>" or "<hex> *<name>" lines, optional "./").
     * Returns lowercase hex, or null when absent/malformed.
     */
    public static String parseSha256Sums(String text, String fileName) {
        if (text == null || fileName == null) return null;
        if (text.length() > MAX_SUMS_BYTES) return null;
        for (String line : text.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            int sp = -1;
            for (int i = 0; i < t.length(); i++) {
                if (Character.isWhitespace(t.charAt(i))) { sp = i; break; }
            }
            if (sp < 0) continue;
            String hash = t.substring(0, sp);
            String name = t.substring(sp).trim();
            if (name.startsWith("*")) name = name.substring(1).trim();
            if (name.startsWith("./")) name = name.substring(2);
            if (!SHA256_HEX.matcher(hash).matches()) continue;
            if (name.equals(fileName)) {
                return hash.toLowerCase(Locale.US);
            }
        }
        return null;
    }

    public static String apkNameForVersion(String version) {
        if (parseVersion(version) == null) return null;
        String v = version.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        return "EchoApp-" + v + "-arm64-release.apk";
    }

    public static String downloadUrl(String tag, String assetName) {
        String url = DOWNLOAD_PREFIX + tag + "/" + assetName;
        return isAllowedDownloadUrl(url, assetName) ? url : null;
    }

    /** First Atom entry's release tag, e.g. v0.26.3, or null. */
    public static String atomLatestTag(String xml) {
        if (xml == null || xml.length() > MAX_JSON_BYTES) return null;
        int entry = xml.indexOf("<entry>");
        if (entry < 0) return null;
        String marker = "https://github.com/" + REPO + "/releases/tag/";
        int at = xml.indexOf(marker, entry);
        if (at < 0) return null;
        int start = at + marker.length();
        int end = start;
        while (end < xml.length()) {
            char c = xml.charAt(end);
            if (!(Character.isLetterOrDigit(c) || c == '.' || c == '-'
                    || c == '+' || c == '_')) break;
            end++;
        }
        String tag = xml.substring(start, end);
        return parseVersion(tag) == null ? null : tag;
    }

    private static String atomEntryField(String xml, String tag) {
        if (xml == null) return "";
        int entry = xml.indexOf("<entry>");
        if (entry < 0) return "";
        String open = "<" + tag;
        int at = xml.indexOf(open, entry);
        if (at < 0) return "";
        int gt = xml.indexOf('>', at);
        int close = xml.indexOf("</" + tag + ">", gt);
        if (gt < 0 || close < 0) return "";
        return xml.substring(gt + 1, close);
    }

    public static String atomLatestTitle(String xml) {
        return plainText(atomEntryField(xml, "title"));
    }

    public static String atomLatestNotes(String xml) {
        String notes = plainText(atomEntryField(xml, "content"));
        return notes.length() > MAX_NOTES_CHARS
                ? notes.substring(0, MAX_NOTES_CHARS) + "\n..." : notes;
    }

    public static String atomLatestUpdated(String xml) {
        return plainText(atomEntryField(xml, "updated"));
    }

    /** Decode the feed's escaped HTML into short plain text. */
    static String plainText(String raw) {
        if (raw == null) return "";
        String s = raw;
        for (int i = 0; i < 2; i++) {
            s = s.replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&#39;", "'")
                    .replace("&apos;", "'").replace("&amp;", "&");
        }
        s = s.replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</(p|li|h[1-6])>", "\n")
                .replaceAll("<[^>]+>", " ");
        s = s.replaceAll("[ \\t\\x0B\\f]+", " ")
                .replaceAll(" *\\n *", "\n")
                .replaceAll("\\n{3,}", "\n\n");
        return s.trim();
    }

    /**
     * A download URL the bridge may fetch directly: https on
     * github.com under this repository's release-download path,
     * ending in exactly the expected asset name. No query, no
     * fragment, no user-info, no other repository.
     */
    public static boolean isAllowedDownloadUrl(String url,
                                               String assetName) {
        if (url == null || assetName == null) return false;
        if (!url.startsWith(DOWNLOAD_PREFIX)) return false;
        if (url.indexOf('?') >= 0 || url.indexOf('#') >= 0
                || url.indexOf('@') >= 0 || url.indexOf('\\') >= 0) {
            return false;
        }
        String rest = url.substring(DOWNLOAD_PREFIX.length());
        // <tag>/<assetName>, tag is a single plain segment.
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash != rest.lastIndexOf('/')) return false;
        String tag = rest.substring(0, slash);
        String name = rest.substring(slash + 1);
        if (!name.equals(assetName)) return false;
        if (tag.contains("..") || tag.contains("%")) return false;
        return parseVersion(tag) != null;
    }

    /**
     * Redirect hops GitHub uses for release assets. https only,
     * GitHub-owned hosts only; the final bytes are still checked
     * against SHA256SUMS, so a redirect can never substitute a
     * different file unnoticed.
     */
    public static boolean isAllowedRedirectUrl(String url) {
        if (url == null || !url.startsWith("https://")) return false;
        String rest = url.substring("https://".length());
        int slash = rest.indexOf('/');
        String host = (slash < 0 ? rest : rest.substring(0, slash))
                .toLowerCase(Locale.US);
        return host.equals("github.com")
                || host.equals("api.github.com")
                || host.equals("release-assets.githubusercontent.com")
                || host.equals("objects.githubusercontent.com");
    }
}
