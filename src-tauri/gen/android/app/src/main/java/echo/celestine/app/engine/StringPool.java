package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** ResStringPool chunk reader/writer (UTF-8 and UTF-16 pools). */
final class StringPool {
    /** Original encoded entry (length prefixes + payload + terminator). */
    private static final class RawEntry {
        final byte[] data;
        final int off;
        final int len;
        RawEntry(byte[] data, int off, int len) {
            this.data = data; this.off = off; this.len = len;
        }
    }

    final List<String> strings = new ArrayList<>();
    /**
     * Decoded values as parsed, parallel to {@link #strings}. A raw
     * entry is reused on rebuild only while its decoded value is
     * unchanged. This is essential for real-world pools containing
     * invalid or modified UTF-8 (for example C0 80, CESU surrogate
     * bytes, overlong forms, or stray continuation bytes): decoding
     * with U+FFFD is enough for inspection/package matching, but
     * re-encoding that replacement would silently alter resources
     * the clone did not need to touch.
     */
    private final List<String> originalStrings = new ArrayList<>();
    private final List<RawEntry> rawEntries = new ArrayList<>();
    final boolean utf8;
    private final boolean sorted;
    private boolean mutated;
    final int styleCount;
    final byte[] styleOffsets; // raw, relative to stylesStart
    final byte[] styleData;    // raw bytes after string data, may be empty
    final int chunkSize;
    /**
     * Lazily built first-occurrence index (stage 17): pool unions
     * and manifest transplants intern thousands of strings, and a
     * linear scan per string made large merges quadratic. Invalidated
     * when strings are renamed in place; a size change (direct list
     * appends) also forces a rebuild.
     */
    private Map<String, Integer> indexCache;
    private int indexCacheSize = -1;

    private StringPool(boolean utf8, boolean sorted, int styleCount,
                       byte[] styleOffsets, byte[] styleData, int chunkSize) {
        this.utf8 = utf8;
        this.sorted = sorted;
        this.styleCount = styleCount;
        this.styleOffsets = styleOffsets;
        this.styleData = styleData;
        this.chunkSize = chunkSize;
    }

    static StringPool parse(byte[] data, int off) {
        Le.check(data, off, 28, "string pool header");
        int type = Le.u16(data, off);
        if (type != 0x0001) throw new IllegalArgumentException("not a string pool: " + type);
        int headerSize = Le.u16(data, off + 2);
        int size = Le.i32(data, off + 4);
        int count = Le.i32(data, off + 8);
        int styleCount = Le.i32(data, off + 12);
        int flags = Le.i32(data, off + 16);
        int stringsStart = Le.i32(data, off + 20);
        int stylesStart = Le.i32(data, off + 24);
        boolean utf8 = (flags & (1 << 8)) != 0;
        boolean sorted = (flags & 1) != 0;
        if (headerSize < 28 || size < headerSize || off > data.length - size) {
            throw new IllegalArgumentException("malformed string pool chunk size");
        }
        // Counts must fit inside the chunk; this also caps allocation
        // from a hostile header (no OOM from a tiny file).
        if (count < 0 || styleCount < 0
                || (long) headerSize + ((long) count + styleCount) * 4L > size) {
            throw new IllegalArgumentException("malformed string pool counts");
        }
        int offsetsEnd = headerSize + (count + styleCount) * 4;
        if (stringsStart < 0 || stringsStart > size
                || stylesStart < 0 || stylesStart > size
                || (count > 0 && stringsStart < offsetsEnd)
                || (stylesStart != 0 && stylesStart < stringsStart)
                || (styleCount > 0 && stylesStart == 0)) {
            throw new IllegalArgumentException("malformed string pool offsets");
        }
        int chunkEnd = off + size;
        int stringsEnd = stylesStart != 0 ? off + stylesStart : chunkEnd;
        byte[] styleOffsets = new byte[styleCount * 4];
        System.arraycopy(data, off + headerSize + count * 4, styleOffsets, 0, styleOffsets.length);
        byte[] styleData = new byte[0];
        if (stylesStart != 0 && stylesStart < size) {
            styleData = new byte[size - stylesStart];
            System.arraycopy(data, off + stylesStart, styleData, 0, styleData.length);
        }
        StringPool pool = new StringPool(utf8, sorted, styleCount,
                styleOffsets, styleData, size);
        int base = off + stringsStart;
        for (int i = 0; i < count; i++) {
            int rel = Le.i32(data, off + headerSize + i * 4);
            if (rel < 0 || base > stringsEnd - rel) {
                throw new IllegalArgumentException("malformed string pool string offset");
            }
            int p = base + rel;
            ParsedString parsed = utf8 ? readUtf8(data, p, stringsEnd)
                    : readUtf16(data, p, stringsEnd);
            pool.strings.add(parsed.value);
            pool.originalStrings.add(parsed.value);
            pool.rawEntries.add(new RawEntry(data, p, parsed.entryLen));
        }
        return pool;
    }

    private static final class ParsedString {
        final String value;
        final int entryLen;
        ParsedString(String value, int entryLen) {
            this.value = value; this.entryLen = entryLen;
        }
    }

    private static ParsedString readUtf8(byte[] d, int p, int end) {
        int start = p;
        int[] r = readLen8(d, p, end); p = r[1]; // UTF-16 char count
        r = readLen8(d, p, end); int len = r[0]; p = r[1]; // byte count
        if (len < 0 || p > end - len - 1 || d[p + len] != 0) {
            throw new IllegalArgumentException("malformed UTF-8 string in pool");
        }
        // Tolerant decoding for inspection/matching only. Invalid,
        // modified, overlong, CESU and stray bytes become U+FFFD in
        // the Java string, while build() reuses the exact original
        // entry bytes unless this string was actually rewritten.
        String value = new String(d, p, len, StandardCharsets.UTF_8);
        return new ParsedString(value, p + len + 1 - start);
    }

    private static int[] readLen8(byte[] d, int p, int end) {
        if (p < 0 || p >= end) {
            throw new IllegalArgumentException("malformed UTF-8 length in pool");
        }
        int b = d[p] & 0xff;
        if ((b & 0x80) != 0) {
            if (p + 1 >= end) {
                throw new IllegalArgumentException("malformed UTF-8 length in pool");
            }
            return new int[]{((b & 0x7f) << 8) | (d[p + 1] & 0xff), p + 2};
        }
        return new int[]{b, p + 1};
    }

    private static ParsedString readUtf16(byte[] d, int p, int end) {
        int start = p;
        if (p < 0 || p > end - 2) {
            throw new IllegalArgumentException("malformed UTF-16 string in pool");
        }
        int len = Le.u16(d, p); p += 2;
        if ((len & 0x8000) != 0) {
            if (p > end - 2) {
                throw new IllegalArgumentException("malformed UTF-16 string in pool");
            }
            len = ((len & 0x7fff) << 16) | Le.u16(d, p); p += 2;
        }
        // len is UTF-16 code units; require payload plus NUL terminator.
        if (len < 0 || (long) len * 2L + 2L > (long) (end - p)
                || d[p + len * 2] != 0 || d[p + len * 2 + 1] != 0) {
            throw new IllegalArgumentException("malformed UTF-16 string length in pool");
        }
        // Java preserves unpaired surrogates here; raw entry reuse
        // also preserves their exact bytes on rebuild.
        String value = new String(d, p, len * 2, StandardCharsets.UTF_16LE);
        return new ParsedString(value, p + len * 2 + 2 - start);
    }

    private Map<String, Integer> indexCache() {
        if (indexCache == null || indexCacheSize != strings.size()) {
            indexCache = new HashMap<>(Math.max(16, strings.size() * 2));
            for (int i = 0; i < strings.size(); i++) {
                indexCache.putIfAbsent(strings.get(i), i);
            }
            indexCacheSize = strings.size();
        }
        return indexCache;
    }

    /** First index of s, or -1 without adding it. */
    int find(String s) {
        Integer i = indexCache().get(s);
        return i == null ? -1 : i;
    }

    int indexOf(String s) {
        Map<String, Integer> cache = indexCache();
        Integer existing = cache.get(s);
        if (existing != null) return existing;
        strings.add(s);
        originalStrings.add(s);
        rawEntries.add(null);
        mutated = true;
        int i = strings.size() - 1;
        cache.put(s, i);
        indexCacheSize = strings.size();
        return i;
    }

    /**
     * Intern a string from another pool, carrying its exact encoded
     * entry when both pools use the same encoding. Used by split
     * resource/manifest merging so untouched invalid UTF-8 in a
     * split is not lossily re-encoded merely because it moved pools.
     * If the decoded value already exists here, that existing entry
     * (and its raw bytes) is reused, matching normal pool dedup.
     */
    int internFrom(StringPool source, int sourceIndex) {
        String value = source.strings.get(sourceIndex);
        Map<String, Integer> cache = indexCache();
        Integer existing = cache.get(value);
        if (existing != null) return existing;
        strings.add(value);
        originalStrings.add(value);
        RawEntry raw = null;
        if (source.utf8 == utf8
                && sourceIndex < source.rawEntries.size()
                && value.equals(source.originalStrings.get(sourceIndex))) {
            raw = source.rawEntries.get(sourceIndex);
        }
        rawEntries.add(raw);
        mutated = true;
        int i = strings.size() - 1;
        cache.put(value, i);
        indexCacheSize = strings.size();
        return i;
    }

    /** Replace exact oldPkg and oldPkg + "." prefixed strings. Returns count changed. */
    int renamePackage(String oldPkg, String newPkg) {
        return renamePackageDeep(oldPkg, newPkg);
    }

    /**
     * Stage 13 deeper package-reference rewriting. Rewrites exact
     * original-package occurrences in delimited contexts: whole string,
     * authority lists ("a;b"), content:// and other URIs, meta-data
     * values, intent-filter scheme/host values, deep-link strings and
     * slash-form references (com/example/app/fileprovider).
     *
     * Conservative guard: a reference whose suffix is a class name
     * (old.ui.MainActivity) is NOT rewritten, because the clone's dex
     * still contains the original classes - rewriting component or
     * reflection class names would break the clone. Authority,
     * permission and action suffixes (lowercase or ALL_CAPS segments)
     * are rewritten. Returns the number of occurrences rewritten.
     */
    int renamePackageDeep(String oldPkg, String newPkg) {
        int changed = 0;
        // Memoize identical strings (crafted pools repeat one long
        // dotted string thousands of times).
        java.util.Map<String, String> memo = new java.util.HashMap<>();
        java.util.Map<String, Integer> memoCount = new java.util.HashMap<>();
        for (int i = 0; i < strings.size(); i++) {
            String s = strings.get(i);
            int[] n = new int[1];
            String r = memo.get(s);
            if (r != null) {
                n[0] = memoCount.getOrDefault(s, 0);
            } else {
                r = rewriteReference(s, oldPkg, newPkg, n);
                if (memo.size() < 200000) {
                    memo.put(s, r);
                    memoCount.put(s, n[0]);
                }
            }
            if (!r.equals(s)) {
                strings.set(i, r);
                if (i < rawEntries.size()) rawEntries.set(i, null);
                mutated = true;
                changed += n[0];
            }
        }
        if (changed > 0) {
            indexCache = null;
            indexCacheSize = -1;
        }
        return changed;
    }

    static String rewriteReference(String s, String oldPkg, String newPkg) {
        return rewriteReference(s, oldPkg, newPkg, new int[1]);
    }

    /**
     * Rewrite for attribute contexts that are never class names
     * (provider authorities, permission names, intent actions...).
     * Unlike rewriteReference, a CamelCase suffix such as
     * "com.foo.MyProvider" IS rewritten: casing cannot distinguish an
     * authority from a class, only the attribute context can.
     */
    static String rewriteReferenceForce(String s, String oldPkg, String newPkg,
                                        int[] count) {
        if (s == null || oldPkg == null || oldPkg.isEmpty()) return s;
        String out = rewriteDelimited(s, oldPkg, newPkg, '.', count, true);
        String oldSlash = oldPkg.replace('.', '/');
        String newSlash = newPkg.replace('.', '/');
        out = rewriteDelimited(out, oldSlash, newSlash, '/', count, true);
        return out;
    }

    static String rewriteReference(String s, String oldPkg, String newPkg, int[] count) {
        if (s == null || oldPkg == null || oldPkg.isEmpty()) return s;
        String out = rewriteDelimited(s, oldPkg, newPkg, '.', count, false);
        String oldSlash = oldPkg.replace('.', '/');
        String newSlash = newPkg.replace('.', '/');
        out = rewriteDelimited(out, oldSlash, newSlash, '/', count, false);
        return out;
    }

    private static String rewriteDelimited(String s, String oldRef, String newRef, char sep,
                                           int[] count, boolean force) {
        StringBuilder out = null;
        int at = 0;
        while (true) {
            int idx = s.indexOf(oldRef, at);
            if (idx < 0) break;
            int end = idx + oldRef.length();
            boolean beforeOk = idx == 0 || isDelimiterBefore(s.charAt(idx - 1));
            boolean afterOk = end == s.length() || isDelimiterAfter(s.charAt(end), sep);
            boolean classLike = !force && afterOk && end < s.length() && s.charAt(end) == sep
                    && isClassLikeSuffix(s, end + 1, sep);
            if (beforeOk && afterOk && !classLike) {
                if (out == null) out = new StringBuilder();
                out.append(s, at, idx).append(newRef);
                count[0]++;
                at = end;
            } else {
                // Advance past the whole match, not one char: an
                // overlapping occurrence inside oldRef would have a
                // letter/dot before it and could never qualify, and
                // char-by-char rescanning is quadratic on crafted
                // dotted strings (round-2 fuzz finding).
                if (out == null) out = new StringBuilder();
                out.append(s, at, end);
                at = end;
            }
        }
        if (out == null) return s;
        out.append(s, at, s.length());
        return out.toString();
    }

    private static boolean isDelimiterBefore(char c) {
        return !(Character.isLetterOrDigit(c) || c == '_' || c == '.');
    }

    private static boolean isDelimiterAfter(char c, char sep) {
        if (c == sep) return true;
        return !(Character.isLetterOrDigit(c) || c == '_');
    }

    /**
     * True when the suffix after "oldPkg." looks like a class name:
     * dot/slash separated identifier segments whose last segment starts
     * with an uppercase letter but is not ALL_CAPS (actions and
     * permission constants are ALL_CAPS and must be rewritten).
     */
    private static boolean isClassLikeSuffix(String s, int start, char sep) {
        // Bounded scan: a real class/action suffix is short. A
        // crafted multi-KB dotted chain is treated as class-like
        // (conservative: not rewritten) instead of rescanning it
        // for every package occurrence.
        if (s.length() - start > 1024) return true;
        int i = start;
        String last = null;
        int segments = 0;
        while (i < s.length()) {
            if (++segments > 64) return true;
            int j = i;
            while (j < s.length()) {
                char c = s.charAt(j);
                if (Character.isLetterOrDigit(c) || c == '_' || c == '$') j++;
                else break;
            }
            if (j == i) return false;
            last = s.substring(i, j);
            if (j < s.length() && s.charAt(j) == sep) { i = j + 1; continue; }
            break;
        }
        if (last == null || last.isEmpty()) return false;
        char first = last.charAt(0);
        if (!Character.isUpperCase(first)) return false;
        // ALL_CAPS / digits / underscore suffixes are actions/constants.
        for (int k = 0; k < last.length(); k++) {
            char c = last.charAt(k);
            if (Character.isLowerCase(c)) return true; // mixed case = class
        }
        return false;
    }

    byte[] build() {
        // UTF-8 pool length fields cap at 32767 (char count and byte
        // count). A longer rewritten/new string would be truncated
        // and corrupt the rest of the pool, so convert the whole pool
        // to UTF-16, whose length encoding has no such practical
        // limit. Untouched raw UTF-8 entries already fit by format.
        boolean writeUtf8 = utf8;
        if (writeUtf8) {
            for (int i = 0; i < strings.size(); i++) {
                if (isUnchangedRaw(i)) continue;
                String s = strings.get(i);
                if (s.length() > 32767 || utf8ByteLength(s) > 32767) {
                    writeUtf8 = false;
                    break;
                }
            }
        }
        ByteArrayOutputStream blob = new ByteArrayOutputStream();
        int[] offsets = new int[strings.size()];
        for (int i = 0; i < strings.size(); i++) {
            offsets[i] = blob.size();
            if (writeUtf8 == utf8 && isUnchangedRaw(i)) {
                RawEntry raw = rawEntries.get(i);
                blob.write(raw.data, raw.off, raw.len);
                continue;
            }
            String s = strings.get(i);
            if (writeUtf8) {
                byte[] b = s.getBytes(StandardCharsets.UTF_8);
                writeLen8(blob, s.length());
                writeLen8(blob, b.length);
                blob.write(b, 0, b.length);
                blob.write(0);
            } else {
                byte[] b = s.getBytes(StandardCharsets.UTF_16LE);
                int len = s.length();
                if (len < 0x8000) Le.writeU16(blob, len);
                else { Le.writeU16(blob, 0x8000 | (len >> 16)); Le.writeU16(blob, len & 0xffff); }
                blob.write(b, 0, b.length);
                blob.write(0); blob.write(0);
            }
        }
        while ((blob.size() & 3) != 0) blob.write(0);
        int headerSize = 28;
        int stringsStart = headerSize + (strings.size() + styleCount) * 4;
        int stylesStart = styleData.length > 0 ? stringsStart + blob.size() : 0;
        long sizeLong = (long) stringsStart + blob.size() + styleData.length;
        if (sizeLong > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("string pool is too large to rebuild");
        }
        int size = (int) sizeLong;
        ByteArrayOutputStream out = new ByteArrayOutputStream(size);
        Le.writeU16(out, 0x0001);
        Le.writeU16(out, headerSize);
        Le.writeI32(out, size);
        Le.writeI32(out, strings.size());
        Le.writeI32(out, styleCount);
        // Preserve SORTED only if nothing was appended/renamed;
        // otherwise order may no longer be sorted.
        Le.writeI32(out, (writeUtf8 ? (1 << 8) : 0)
                | (!mutated && sorted ? 1 : 0));
        Le.writeI32(out, stringsStart);
        Le.writeI32(out, stylesStart);
        for (int o : offsets) Le.writeI32(out, o);
        out.write(styleOffsets, 0, styleOffsets.length);
        byte[] b = blob.toByteArray();
        out.write(b, 0, b.length);
        out.write(styleData, 0, styleData.length);
        return out.toByteArray();
    }

    private boolean isUnchangedRaw(int i) {
        return i < rawEntries.size() && rawEntries.get(i) != null
                && i < originalStrings.size()
                && strings.get(i).equals(originalStrings.get(i));
    }

    /** UTF-8 encoded length, counting unpaired surrogates as U+FFFD. */
    private static int utf8ByteLength(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) n += 1;
            else if (c < 0x800) n += 2;
            else if (Character.isHighSurrogate(c)
                    && i + 1 < s.length()
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                n += 4;
                i++;
            } else n += 3;
            if (n > 32767) return n;
        }
        return n;
    }

    private static void writeLen8(ByteArrayOutputStream out, int n) {
        if (n < 0x80) out.write(n);
        else { out.write(0x80 | (n >> 8)); out.write(n & 0xff); }
    }
}
