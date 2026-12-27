package echo.celestine.app.engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.text.Normalizer;

/**
 * Round-2 loop guards (0.23.0): linear-time glob / byte search,
 * ZIP entry-name and duplicate-essential validation, entry-count
 * cap, finite viewport and attribute-count checks. Pure Java so
 * the JVM fuzz/regression tests exercise exactly what ships.
 */
final class Loop2Guard {
    private Loop2Guard() {}

    /** Sane APK entry cap: real apps stay far below this. */
    static final int MAX_ENTRIES = 200_000;
    /** Hex needle cap (bytes); longer rules are rejected, not run. */
    static final int MAX_HEX_NEEDLE = 4096;
    static final int MAX_HEX_PATTERN = 512;

    static boolean isEssentialEntry(String name) {
        return "AndroidManifest.xml".equals(name)
                || "resources.arsc".equals(name);
    }

    /**
     * Reject entry names that are unsafe or ambiguous on any
     * filesystem/Android version: absolute, parent traversal,
     * backslash separators, leading space/dot segments, empty
     * segments, control chars. Throws clean IOException.
     */
    static void checkEntryNameStrict(String name) throws IOException {
        if (name == null || name.isEmpty()) {
            throw new IOException("APK contains an entry with an empty name");
        }
        if (name.startsWith("/") || name.startsWith(" ")
                || name.startsWith("\\")) {
            throw new IOException("APK entry name is absolute or starts "
                    + "with a space and cannot be cloned safely: "
                    + printable(name));
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '\\' || c < 0x20 || (c >= 0x7f && c <= 0x9f)
                    || c == '<' || c == '>' || c == ':' || c == '"'
                    || c == '|' || c == '?' || c == '*'
                    || c == '\u00a0' || c == '\u1680'
                    || (c >= '\u2000' && c <= '\u200a')
                    || c == '\u202f' || c == '\u205f' || c == '\u3000'
                    || c == '\u180e' || c == '\u200b' || c == '\u200c'
                    || c == '\u200d' || c == '\u2060' 
                    || c == '\u200e' || c == '\u200f' || c == '\u061c'
                    || (c >= '\u202a' && c <= '\u202e')
                    || (c >= '\u2066' && c <= '\u2069') || c == '\ufeff'
                    || (Character.isHighSurrogate(c)
                        && (i + 1 >= name.length()
                            || !Character.isLowSurrogate(name.charAt(i + 1))))
                    || (Character.isLowSurrogate(c)
                        && (i == 0
                            || !Character.isHighSurrogate(name.charAt(i - 1))))) {
                throw new IOException("APK entry name contains a "
                        + "backslash/control character and cannot be "
                        + "cloned safely: " + printable(name));
            }
        }
        String[] seg = name.split("/", -1);
        for (int i = 0; i < seg.length; i++) {
            String s = seg[i];
            boolean last = i == seg.length - 1;
            if (s.equals("..") || s.equals(".")) {
                throw new IOException("APK entry name contains a "
                        + "path-traversal segment: " + printable(name));
            }
            if (s.isEmpty() && !(last && name.endsWith("/"))) {
                throw new IOException("APK entry name contains an "
                        + "empty path segment: " + printable(name));
            }
            String segBase = s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
            String stem = segBase;
            int dot = stem.indexOf('.');
            if (dot >= 0) stem = stem.substring(0, dot);
            String upperStem = stem.toUpperCase(Locale.ROOT);
            if (segBase.endsWith(".") && !segBase.equals(".")
                    && !segBase.equals("..")) {
                throw new IOException("APK entry name segment ends with "
                        + "a dot: " + printable(name));
            }
            if (upperStem.equals("CON") || upperStem.equals("PRN")
                    || upperStem.equals("AUX") || upperStem.equals("NUL")
                    || upperStem.matches("COM[0-9]|LPT[0-9]")) {
                throw new IOException("APK entry name uses a reserved "
                        + "device name: " + printable(name));
            }
            if (s.startsWith(" ") || s.endsWith(" ")) {
                throw new IOException("APK entry name segment starts or "
                        + "ends with a space: " + printable(name));
            }
        }
        if (name.getBytes(StandardCharsets.UTF_8).length > 65535) {
            throw new IOException("APK entry name is too long: "
                    + printable(name.substring(0, Math.min(64, name.length())))
                    + "...");
        }
    }

    static String printable(String name) {
        if (name == null) return "(null)";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length() && i < 120; i++) {
            char c = name.charAt(i);
            sb.append(c < 0x20 || c == 0x7f ? '?' : c);
        }
        return sb.toString();
    }

    /**
     * Track names seen in one APK. Duplicate essential entries
     * (manifest/arsc) and case-insensitive duplicates are rejected:
     * readers (ZipFile.getEntry = last copy) and the shipper
     * (first copy wins) would otherwise disagree about which
     * package/resources ship. Other exact duplicates return false
     * (caller keeps first, warns) for consistent handling.
     */
    static final class EntryTracker {
        private final Set<String> exact = new HashSet<>();
        private final Set<String> lower = new HashSet<>();
        private int count;

        /** @return true if first occurrence, false if exact duplicate. */
        boolean add(String name) throws IOException {
            if (++count > MAX_ENTRIES) {
                throw new IOException("APK contains too many entries (over "
                        + MAX_ENTRIES + "); refusing to clone it");
            }
            checkEntryNameStrict(name);
            // NFKC (not just NFC): compatibility variants (fullwidth,
            // ligatures) collide on some filesystems/readers too.
            // ASCII fast path avoids Normalizer cost per entry.
            boolean ascii = true;
            for (int i = 0; i < name.length(); i++) {
                if (name.charAt(i) >= 0x80) { ascii = false; break; }
            }
            String low = ascii ? name.toLowerCase(Locale.ROOT)
                    : Normalizer.normalize(name, Normalizer.Form.NFKC)
                            .toLowerCase(Locale.ROOT);
            boolean exactDup = exact.contains(name);
            if (!exactDup && lower.contains(low)) {
                throw new IOException("APK contains entry names that "
                        + "differ only by case (\"" + printable(name)
                        + "\"); refusing to clone it because readers "
                        + "would disagree about which copy ships");
            }
            if (exactDup && isEssentialEntry(name)) {
                throw new IOException("APK contains duplicate "
                        + name + " entries; refusing to clone it "
                        + "because the package/resources that would "
                        + "ship are ambiguous");
            }
            exact.add(name);
            lower.add(low);
            return !exactDup;
        }

        int count() { return count; }
    }

    /**
     * Linear glob match (* = any run including '/', ? = exactly
     * one character other than '/'), classic
     * two-pointer with star backtracking: O(n*m) worst only in
     * pathological star counts but never exponential, and with
     * pattern length capped by callers it is effectively linear.
     * No regex, so no catastrophic backtracking.
     */
    static boolean globMatches(String pattern, String name) {
        if (pattern == null || name == null) return false;
        if (pattern.indexOf('*') < 0 && pattern.indexOf('?') < 0) {
            return name.contains(pattern);
        }
        // NFA simulation: O(name x pattern), O(pattern) memory.
        // The old star-backtracking rescanned the suffix for
        // patterns like *????...b (quadratic in name length).
        int plen = pattern.length();
        boolean[] cur = new boolean[plen + 1];
        boolean[] next = new boolean[plen + 1];
        cur[0] = true;
        for (int p = 0; p < plen; p++) {
            if (pattern.charAt(p) == '*' && cur[p]) cur[p + 1] = true;
        }
        for (int n = 0; n < name.length(); n++) {
            java.util.Arrays.fill(next, false);
            char c = name.charAt(n);
            for (int p = 0; p < plen; p++) {
                if (!cur[p]) continue;
                char pc = pattern.charAt(p);
                if (pc == '*') next[p] = true;
                else if ((pc == '?' && c != '/') || pc == c) next[p + 1] = true;
            }
            for (int p = 0; p < plen; p++) {
                if (pattern.charAt(p) == '*' && next[p]) next[p + 1] = true;
            }
            boolean[] tmp = cur; cur = next; next = tmp;
        }
        return cur[plen];
    }

    /** KMP byte search: linear in haystack length. */
    static int indexOfBytes(byte[] hay, byte[] needle, int from) {
        if (hay == null || needle == null || needle.length == 0) return -1;
        int start = Math.max(0, from);
        if (start > hay.length - needle.length) return -1;
        int[] lps = new int[needle.length];
        for (int i = 1, len = 0; i < needle.length;) {
            if (needle[i] == needle[len]) lps[i++] = ++len;
            else if (len > 0) len = lps[len - 1];
            else lps[i++] = 0;
        }
        for (int i = start, j = 0; i < hay.length;) {
            if (hay[i] == needle[j]) {
                i++; j++;
                if (j == needle.length) return i - j;
            } else if (j > 0) {
                j = lps[j - 1];
            } else {
                i++;
            }
        }
        return -1;
    }

    /** Finite, positive, sane vector viewport dimension. */
    static boolean saneViewport(float v) {
        return Float.isFinite(v) && v >= 1f && v <= 100000f;
    }

    /** Pair check: minimum size and at most 100:1 aspect. */
    static boolean saneViewport(float w, float h) {
        return saneViewport(w) && saneViewport(h)
                && Math.max(w, h) <= Math.min(w, h) * 100f;
    }

    /** Attribute count must fit the u16 AXML field without wrap. */
    static void checkAttrCount(int count) {
        if (count < 0 || count > 0xffff) {
            throw new IllegalArgumentException(
                    "manifest element has too many attributes (" + count + ")");
        }
    }

    /** True when bytes from off are all zero padding (or empty). */
    static boolean onlyZeroPadding(byte[] data, int off) {
        for (int i = Math.max(0, off); i < data.length; i++) {
            if (data[i] != 0) return false;
        }
        return true;
    }
}
