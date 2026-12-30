package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * resources.arsc patcher/merger.
 *  - renames the package in each ResTable_package chunk;
 *  - deep-rewrites original-package references in the global string pool;
 *  - discovers color/string resources and string locales for the UI;
 *  - applies color/string edits, adaptive-icon background color
 *    recoloring, splash color patching and forced-locale strings;
 *  - merges base+split resource tables into one table (stage 15):
 *    global/type/key pools are unioned, type chunks are merged by
 *    type+config, entry conflicts resolve to the split value (split
 *    resources win), string/reference values are remapped. Complex
 *    (bag) entries are copied with key/string/reference remapping;
 *    compact entries are copied only when no remapping is needed.
 */
final class Arsc {
    private Arsc() {}

    static final class ResourceInfo {
        final String type;
        final String name;
        final String value;
        ResourceInfo(String type, String name, String value) {
            this.type = type; this.name = name; this.value = value;
        }
    }

    private static final class EntryRef {
        int valueOff;       // offset of Res_value relative to package base
        String typeName;
        String keyName;
        int dataType;
        int data;
        int packageId;
        int typeId;
        int entryIndex;
        String locale = ""; // "" = default config
        int density;        // config density (0xfffe anydpi, 0xffff nodpi)
        int chunkOff;       // type chunk offset relative to package base
        boolean complex;    // bag entry (plurals/style/array)
        boolean compact;    // compact entry encoding
        int resId() { return (packageId << 24) | (typeId << 16) | entryIndex; }
    }

    static byte[] patch(byte[] data, String oldPkg, String newPkg)
            throws IOException {
        return patch(data, oldPkg, newPkg, null, null);
    }

    /**
     * Patch resources.arsc for the clone. Stage 17 (K4): failure is
     * fatal to the clone/merge. The manifest has already been
     * renamed, so shipping the original-package resource table
     * would produce a clone that fails to install or resolves
     * resources/authorities against the original app while being
     * reported as finished. Callers in merge mode wrap this as
     * MergeFailedException so session install can be tried instead.
     */
    static byte[] patch(byte[] data, String oldPkg, String newPkg,
                        CloneOptions opts, CloneOptions.Result result)
            throws IOException {
        if (data == null || data.length < 12 || Le.u16(data, 0) != 0x0002) {
            throw new IOException("resources.arsc is malformed (not a "
                    + "resource table); refusing to ship a clone whose "
                    + "manifest was renamed but whose resources were not");
        }
        try {
            return patchInternal(data, oldPkg, newPkg, opts, result);
        } catch (Exception e) {
            throw new IOException("resources.arsc patch failed ("
                    + e.getMessage() + "); clone aborted rather than "
                    + "shipping the original package's resource table", e);
        }
    }

    private static byte[] patchInternal(byte[] data, String oldPkg, String newPkg,
                                        CloneOptions opts, CloneOptions.Result result) {
        int headerSize = Le.u16(data, 2);
        if (headerSize < 12 || headerSize > data.length) {
            throw new IllegalArgumentException(
                    "malformed resources.arsc header size " + headerSize);
        }
        StringPool globalPool = null;
        int globalPoolOff = -1;
        int off = headerSize;
        while (off + 8 <= data.length) {
            int type = Le.u16(data, off);
            int size = Le.i32(data, off + 4);
            // Overflow-safe bounds (K2): size near Integer.MAX_VALUE
            // must not wrap off+size and reach new byte[size].
            if (size < 8 || off > data.length - size) {
                throw new IllegalArgumentException(
                        "malformed resources.arsc chunk at offset " + off);
            }
            int chunkHeader = Le.u16(data, off + 2);
            if (chunkHeader < 8 || chunkHeader > size) {
                throw new IllegalArgumentException(
                        "malformed resources.arsc chunk header at " + off);
            }
            if (type == 0x0001) {
                if (globalPool != null) {
                    throw new IllegalArgumentException(
                            "resources.arsc has a duplicate global "
                                    + "string pool");
                }
                globalPool = StringPool.parse(data, off);
                globalPoolOff = off;
            } else if (type != 0x0200) {
                throw new IllegalArgumentException(
                        "resources.arsc contains an unknown top-level "
                                + "chunk type 0x"
                                + Integer.toHexString(type)
                                + "; refusing to copy it unpatched");
            }
            off += size;
        }
        if (off < data.length && !Loop2Guard.onlyZeroPadding(data, off)) {
            throw new IllegalArgumentException(
                    "resources.arsc has trailing data after its last chunk");
        }
        Map<String, Integer> stringEditIndex = new HashMap<>();
        // Stage 23: vector-foreground replacement repoints the
        // drawable entry value at a newly added PNG entry path
        // (global-pool string append; no new resource id needed).
        int vectorReplaceIndex = -1;
        if (globalPool != null && opts != null
                && !opts.vectorReplaceResIds.isEmpty()
                && opts.vectorReplaceEntryName != null) {
            vectorReplaceIndex = globalPool.indexOf(
                    opts.vectorReplaceEntryName);
        }
        int vectorReplaced = 0;
        // Stage 29: whole-icon fallback repoints the manifest
        // icon/roundIcon resource ids themselves at a generated
        // edited PNG, bypassing every adaptive layer (foreground,
        // background and monochrome) whatever form they take.
        int iconFallbackIndex = -1;
        if (globalPool != null && opts != null
                && !opts.iconFallbackResIds.isEmpty()
                && opts.iconFallbackEntryName != null) {
            iconFallbackIndex = globalPool.indexOf(
                    opts.iconFallbackEntryName);
        }
        int iconFallbackRepointed = 0;
        int iconFallbackSeen = 0;
        int anydpiChunksConverted = 0;
        int anydpiEntriesKept = 0;
        // 0.27.10: split tables may carry the icon under a
        // different package byte; match on type+entry (low 24).
        java.util.Set<Integer> iconFallbackLow24 = new HashSet<>();
        if (opts != null) {
            for (int id : opts.iconFallbackResIds) {
                iconFallbackLow24.add(id & 0xffffff);
            }
        }
        int iconColorRefs = 0;
        // Forced locale: key name -> global-pool index of chosen value.
        Map<String, Integer> localeIndex = new HashMap<>();
        String wantLocale = (opts != null && opts.forceLocale != null)
                ? opts.forceLocale.trim() : "";
        if (globalPool != null) {
            int rewrites = globalPool.renamePackageDeep(oldPkg, newPkg);
            if (result != null) result.referenceRewrites += rewrites;
            if (opts != null && !opts.stringEdits.isEmpty()) {
                Set<String> existing = new HashSet<>();
                for (ResourceInfo r : resources(data)) {
                    if ("string".equals(r.type)) existing.add(r.name);
                }
                for (Map.Entry<String, String> e : opts.stringEdits.entrySet()) {
                    if (!existing.contains(e.getKey())) {
                        if (result != null) result.warnings.add(
                                "String resource \"" + e.getKey() + "\" was not found; edit skipped.");
                        continue;
                    }
                    stringEditIndex.put(e.getKey(),
                            globalPool.indexOf(e.getValue()));
                }
            }
            if (!wantLocale.isEmpty()) {
                for (EntryRef e : allEntries(data)) {
                    if ("string".equals(e.typeName) && e.dataType == 0x03
                            && e.keyName != null && localeMatches(e.locale, wantLocale)) {
                        // Prefer exact locale over language-only match.
                        if (!localeIndex.containsKey(e.keyName)
                                || normalizeLocale(e.locale)
                                        .equalsIgnoreCase(
                                                normalizeLocale(wantLocale))) {
                            localeIndex.put(e.keyName, e.data);
                        }
                    }
                }
                if (localeIndex.isEmpty() && result != null) {
                    result.warnings.add("No string resources found for locale \""
                            + wantLocale + "\"; forced locale had no effect.");
                }
            }
        } else if (result != null && opts != null && !opts.stringEdits.isEmpty()) {
            result.warnings.add("No global string pool found; string edits skipped.");
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(data, 0, headerSize);
        int prevEnd = headerSize;
        off = headerSize;
        Set<String> colorsApplied = new HashSet<>();
        Set<String> seenPackageNames = new HashSet<>();
        Set<String> stringsApplied = new HashSet<>();
        Set<String> complexSkipped = new HashSet<>();
        Set<String> localeApplied = new HashSet<>();
        java.util.Set<String> splashColorNames = new HashSet<>();
        int adaptiveBg = 0;
        boolean recolorBg = opts != null && (opts.iconTintRgb >= 0 || opts.iconGrayscale)
                && !opts.adaptiveBackgroundColorResIds.isEmpty();
        boolean renamedPackage = false;
        while (off + 8 <= data.length) {
            int type = Le.u16(data, off);
            int size = Le.i32(data, off + 4);
            if (size < 8 || off > data.length - size) {
                throw new IllegalArgumentException(
                        "malformed resources.arsc chunk at offset " + off);
            }
            if (off > prevEnd) out.write(data, prevEnd, off - prevEnd);
            prevEnd = off + size;
            if (type == 0x0001 && off == globalPoolOff && globalPool != null) {
                byte[] rebuilt = globalPool.build();
                out.write(rebuilt, 0, rebuilt.length);
            } else if (type == 0x0200) {
                byte[] chunk = new byte[size];
                System.arraycopy(data, off, chunk, 0, size);
                String chunkPkgName = packageName(chunk, 0);
                if (chunkPkgName != null && !seenPackageNames.add(
                        chunkPkgName.toLowerCase(java.util.Locale.ROOT))) {
                    throw new IllegalArgumentException(
                            "resources.arsc has duplicate/case-variant "
                                    + "package chunks for " + chunkPkgName);
                }
                if (chunkPkgName != null
                        && chunkPkgName.equalsIgnoreCase(oldPkg)
                        && !chunkPkgName.equals(oldPkg)) {
                    throw new IllegalArgumentException(
                            "resources.arsc package name differs only "
                                    + "by case from the manifest package");
                }
                // Rename only the app's own package chunk; library
                // packages in the same table keep their names. The
                // name field holds at most 127 UTF-16 chars; a longer
                // new package is rejected by CloneEngine up front
                // rather than silently truncated here.
                if (oldPkg.equals(packageName(chunk, 0))) {
                    if (size < 268) {
                        throw new IllegalArgumentException(
                                "resource package chunk for the original "
                                        + "package is too small to rename");
                    }
                    renamedPackage = true;
                    if (newPkg.length() > 127) {
                        throw new IllegalArgumentException(
                                "new package name exceeds 127 characters");
                    }
                    for (int i = 0; i < 128; i++) { chunk[12 + i * 2] = 0; chunk[13 + i * 2] = 0; }
                    byte[] nameBytes = newPkg.getBytes(StandardCharsets.UTF_16LE);
                    System.arraycopy(nameBytes, 0, chunk, 12, nameBytes.length);
                }
                if (opts != null) {
                    List<EntryRef> pkgEntries;
                    java.util.Set<Integer> iconTypeIds = new HashSet<>();
                    try {
                        // 0.27.9: icon repointing must not depend
                        // on the type NAME (obfuscated tables rename
                        // types); scan by the type ids of the icon
                        // resource ids themselves, plus the historic
                        // color/string/drawable/mipmap names.
                        for (int id : opts.iconFallbackResIds) {
                            iconTypeIds.add((id >> 16) & 0xff);
                        }
                        for (int id : opts.vectorReplaceResIds) {
                            iconTypeIds.add((id >> 16) & 0xff);
                        }
                        pkgEntries = (vectorReplaceIndex >= 0
                                || iconFallbackIndex >= 0
                                || (opts.iconColorResIds != null
                                        && !opts.iconColorResIds.isEmpty()))
                                ? entries(chunk, 0, new HashSet<>(
                                        Arrays.asList("color", "string",
                                                "drawable", "mipmap")),
                                        iconTypeIds)
                                : entries(chunk, 0);
                    } catch (IllegalArgumentException badEntries) {
                        // Keep the package rename above; only the
                        // resource edits for this package are skipped.
                        pkgEntries = new ArrayList<>();
                        if (result != null) {
                            result.warnings.add("Some resource entries "
                                    + "could not be read (" + badEntries.getMessage()
                                    + "); resource edits for them were skipped.");
                        }
                    }
                    // 0.27.11: an anydpi-config entry repointed at
                    // a PNG decodes at density 65534 (BitmapFactory
                    // only exempts DENSITY_NONE), so a 512px icon
                    // becomes ~4px and the launcher stretches that
                    // blur over the slot: cream square, tiny dot
                    // (device MX Player/Twitter, 2026-12-30; both
                    // logs showed fallback repointing "succeeded").
                    // When every entry in an anydpi type chunk is
                    // being repointed to the fallback PNG, convert
                    // the chunk config to nodpi (no scaling). When
                    // the chunk is mixed, keep the anydpi entry on
                    // its original adaptive XML instead of
                    // repointing it at a bitmap.
                    boolean[] iconMatches = new boolean[pkgEntries.size()];
                    boolean[] vectorMatches = new boolean[pkgEntries.size()];
                    Map<Integer, int[]> chunkStats = new HashMap<>();
                    for (int i = 0; i < pkgEntries.size(); i++) {
                        EntryRef e = pkgEntries.get(i);
                        iconMatches[i] = iconFallbackIndex >= 0
                                && (iconFallbackLow24.contains(
                                        e.resId() & 0xffffff)
                                    || (e.keyName != null
                                        && opts.iconFallbackKeyNames
                                                .contains(e.keyName)
                                        && iconTypeIds.contains(e.typeId))
                                    || (e.dataType == 0x03
                                        && globalPool != null
                                        && e.data >= 0
                                        && e.data < globalPool.strings.size()
                                        && opts.iconFallbackPaths.contains(
                                                globalPool.strings.get(
                                                        e.data))));
                        vectorMatches[i] = vectorReplaceIndex >= 0
                                && opts.vectorReplaceResIds.contains(
                                        e.resId());
                        int[] st = chunkStats.computeIfAbsent(e.chunkOff,
                                k -> new int[2]);
                        st[0]++;
                        if (iconMatches[i] || vectorMatches[i]) st[1]++;
                    }
                    java.util.Set<Integer> anydpiConvert = new HashSet<>();
                    for (EntryRef e : pkgEntries) {
                        if (e.density == 0xfffe) {
                            int[] st = chunkStats.get(e.chunkOff);
                            if (st != null && st[1] > 0 && st[1] == st[0]) {
                                anydpiConvert.add(e.chunkOff);
                            }
                        }
                    }
                    for (int chunkOff : anydpiConvert) {
                        // ResTable_config density at chunk+20+14.
                        Le.putU16(chunk, chunkOff + 20 + 14, 0xffff);
                        anydpiChunksConverted++;
                    }
                    for (int ei = 0; ei < pkgEntries.size(); ei++) {
                        EntryRef e = pkgEntries.get(ei);
                        boolean iconMatch = iconMatches[ei]
                                && (e.density != 0xfffe
                                        || anydpiConvert.contains(
                                                e.chunkOff));
                        if (iconMatches[ei] && !iconMatch) {
                            anydpiEntriesKept++;
                        }
                        if (iconMatch) iconFallbackSeen++;
                        if (e.complex) {
                            // Bag entries (plurals, string-array, style)
                            // cannot be edited as simple values; record
                            // separately so the warning says why.
                            if (e.keyName != null && opts != null
                                    && (opts.colorEdits.containsKey(e.keyName)
                                            || opts.stringEdits.containsKey(e.keyName))) {
                                complexSkipped.add(e.keyName);
                            }
                            continue;
                        }
                        if (iconMatch) {
                            chunk[e.valueOff + 3] = 0x03;
                            Le.putI32(chunk, e.valueOff + 4,
                                    iconFallbackIndex);
                            iconFallbackRepointed++;
                            continue;
                        }
                        if (vectorMatches[ei]
                                && (e.density != 0xfffe
                                        || anydpiConvert.contains(
                                                e.chunkOff))) {
                            // Repoint every config of the vector
                            // foreground entry at the added PNG.
                            // Works for string-path and alias
                            // (reference) values alike; compact
                            // entries share the +3/+4 layout.
                            chunk[e.valueOff + 3] = 0x03;
                            Le.putI32(chunk, e.valueOff + 4,
                                    vectorReplaceIndex);
                            vectorReplaced++;
                            continue;
                        }
                        if ("color".equals(e.typeName) && isColorType(e.dataType)) {
                            if (opts.colorEdits.containsKey(e.keyName)) {
                                chunk[e.valueOff + 3] = 0x1c;
                                Le.putI32(chunk, e.valueOff + 4, opts.colorEdits.get(e.keyName));
                                colorsApplied.add(e.keyName);
                                continue;
                            }
                            if (recolorBg
                                    && opts.adaptiveBackgroundColorResIds.contains(e.resId())) {
                                int argb = normalizeColor(e.dataType, e.data);
                                int recolored = recolor(argb, opts.iconTintRgb,
                                        opts.iconGrayscale);
                                if (recolored != argb) {
                                    chunk[e.valueOff + 3] = 0x1c;
                                    Le.putI32(chunk, e.valueOff + 4, recolored);
                                    adaptiveBg++;
                                }
                                continue;
                            }
                            if ((opts.iconTintRgb >= 0 || opts.iconGrayscale)
                                    && opts.iconColorResIds != null
                                    && opts.iconColorResIds.contains(e.resId())) {
                                int argb = normalizeColor(e.dataType, e.data);
                                int recolored = recolor(argb, opts.iconTintRgb,
                                        opts.iconGrayscale);
                                if (recolored != argb) {
                                    chunk[e.valueOff + 3] = 0x1c;
                                    Le.putI32(chunk, e.valueOff + 4, recolored);
                                    iconColorRefs++;
                                }
                                continue;
                            }
                            if (opts.splashColorRgb >= 0 && e.keyName != null
                                    && isSplashColorName(e.keyName)) {
                                chunk[e.valueOff + 3] = 0x1c;
                                Le.putI32(chunk, e.valueOff + 4,
                                        0xff000000 | opts.splashColorRgb);
                                splashColorNames.add(e.keyName);
                            }
                        } else if ("string".equals(e.typeName) && e.dataType == 0x03) {
                            if (stringEditIndex.containsKey(e.keyName)) {
                                Le.putI32(chunk, e.valueOff + 4,
                                        stringEditIndex.get(e.keyName));
                                stringsApplied.add(e.keyName);
                            } else if (localeIndex.containsKey(e.keyName)
                                    && e.data != localeIndex.get(e.keyName)) {
                                // Force every config of this string to the
                                // chosen locale value, whatever the device
                                // locale is. In-app language pickers that
                                // load other locales at runtime are not
                                // affected (documented limit).
                                Le.putI32(chunk, e.valueOff + 4,
                                        localeIndex.get(e.keyName));
                                localeApplied.add(e.keyName);
                            }
                        }
                    }
                }
                out.write(chunk, 0, chunk.length);
            } else {
                out.write(data, off, size);
            }
            off += size;
        }
        // Trailing zero padding is stripped (nonzero trailing data
        // was rejected above), matching the merge path.
        if (!renamedPackage && result != null) {
            result.warnings.add("No resources.arsc package chunk matched "
                    + "the original package name, so no resource package "
                    + "was renamed; resource references were still rewritten.");
        }
        if (result != null && opts != null) {
            result.vectorReplacedPng += vectorReplaced;
            if (vectorReplaceIndex >= 0 && vectorReplaced == 0) {
                result.warnings.add("Vector icon foreground could not "
                        + "be repointed at the replacement image in "
                        + "resources.arsc; the original vector icon "
                        + "was kept.");
            } else if (vectorReplaced > 0) {
                result.log.add("Vector icon foreground replaced with "
                        + "the picked image (" + vectorReplaced
                        + " resource entr"
                        + (vectorReplaced == 1 ? "y" : "ies")
                        + " repointed at "
                        + opts.vectorReplaceEntryName + ").");
            }
            result.iconFallbackApplied += iconFallbackRepointed;
            result.iconColorRefsRecolored += iconColorRefs;
            if (iconFallbackIndex >= 0 && iconFallbackRepointed == 0
                    && iconFallbackSeen > 0) {
                result.warnings.add("The edited fallback icon could "
                        + "not be repointed in resources.arsc; the "
                        + "original icon layers were kept.");
            } else if (iconFallbackIndex >= 0
                    && iconFallbackRepointed == 0 && opts.splitPart) {
                // Normal for language/abi splits: this part carries
                // no icon entry, the base fallback governs.
                result.log.add("No icon entry in this part; "
                        + "the base icon applies.");
            } else if (iconFallbackIndex >= 0
                    && iconFallbackRepointed == 0) {
                result.warnings.add("The edited fallback icon could "
                        + "not be repointed in resources.arsc; the "
                        + "original icon layers were kept.");
            } else if (iconFallbackRepointed > 0) {
                result.log.add("Whole-icon fallback: manifest icon "
                        + "resource repointed at "
                        + opts.iconFallbackEntryName + " ("
                        + iconFallbackRepointed + " resource entr"
                        + (iconFallbackRepointed == 1 ? "y" : "ies")
                        + "), bypassing the original adaptive layers "
                        + "including monochrome.");
            }
            if (anydpiChunksConverted > 0) {
                result.log.add("anydpi icon config converted to "
                        + "nodpi (" + anydpiChunksConverted
                        + " chunk(s)) so the fallback PNG is not "
                        + "density-scaled to a few pixels.");
            }
            if (anydpiEntriesKept > 0) {
                result.log.add(anydpiEntriesKept + " anydpi icon "
                        + "entr" + (anydpiEntriesKept == 1 ? "y" : "ies")
                        + " kept on the original adaptive XML "
                        + "(mixed anydpi chunk; a bitmap there would "
                        + "decode at density 65534).");
            }
            result.colorEditsApplied += colorsApplied.size();
            result.stringEditsApplied += stringsApplied.size();
            result.localeStringsForced += localeApplied.size();
            // Distinct splash color names, not per-config hits.
            result.splashEntriesPatched += splashColorNames.size();
            result.adaptiveBackgroundColorsRecolored += adaptiveBg;
            for (String name : opts.colorEdits.keySet()) {
                if (!colorsApplied.contains(name)) {
                    result.warnings.add(complexSkipped.contains(name)
                            ? "Color resource \"" + name + "\" is a complex "
                                    + "(bag) entry and cannot be edited as a "
                                    + "simple color; edit skipped."
                            : "Color resource \"" + name
                                    + "\" was not found as a simple color; edit skipped.");
                }
            }
            for (String name : stringEditIndex.keySet()) {
                if (!stringsApplied.contains(name)) {
                    result.warnings.add(complexSkipped.contains(name)
                            ? "String resource \"" + name + "\" is a complex "
                                    + "(bag) entry such as plurals/string-array "
                                    + "and cannot be edited as a simple string; "
                                    + "edit skipped."
                            : "String resource \"" + name
                                    + "\" could not be repointed; edit skipped.");
                }
            }
            if (!wantLocale.isEmpty()) {
                Set<String> bagStrings = new HashSet<>();
                for (EntryRef e : allEntries(data)) {
                    if (e.complex && "string".equals(e.typeName)
                            && e.keyName != null) {
                        bagStrings.add(e.keyName);
                    }
                }
                if (!bagStrings.isEmpty()) {
                    result.warnings.add(bagStrings.size() + " complex string "
                            + "resource(s) (plurals/string-array) were not "
                            + "forced to locale \"" + wantLocale + "\".");
                }
            }
            if (!wantLocale.isEmpty() && !localeIndex.isEmpty()) {
                result.log.add("Forced locale " + wantLocale + ": "
                        + localeApplied.size() + " strings repointed.");
            }
        }
        byte[] resultBytes = out.toByteArray();
        Le.putI32(resultBytes, 4, resultBytes.length);
        return resultBytes;
    }

    /** Package name from a ResTable_package chunk (UTF-16, 128 chars). */
    private static String packageName(byte[] data, int base) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 128; i++) {
            int at = base + 12 + i * 2;
            if (at + 2 > data.length) break;
            int c = Le.u16(data, at);
            if (c == 0) break;
            sb.append((char) c);
        }
        return sb.toString();
    }

    static boolean isSplashColorName(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        // Covers splash_*, windowSplashScreen* (Android 12 splash
        // theme colors), window_background and launch/starting
        // window color names.
        return n.contains("splash") || n.contains("window_background")
                || n.equals("windowbackground")
                || n.contains("launch_screen")
                || n.contains("starting_window");
    }

    /** Canonical language subtag: legacy codes folded to modern. */
    static String canonicalLang(String lang) {
        String l = lang == null ? "" : lang.trim().toLowerCase(
                java.util.Locale.ROOT);
        switch (l) {
            case "in": return "id"; // Indonesian (legacy -> modern)
            case "iw": return "he"; // Hebrew
            case "ji": return "yi"; // Yiddish
            default: return l;
        }
    }

    /** "in_ID" / "ID-id" -> "id-ID" (lang canonical, region upper). */
    static String normalizeLocale(String locale) {
        if (locale == null) return "";
        String t = locale.trim().replace('_', '-');
        if (t.isEmpty()) return "";
        String[] parts = t.split("-");
        StringBuilder sb = new StringBuilder(canonicalLang(parts[0]));
        for (int i = 1; i < parts.length; i++) {
            if (parts[i].isEmpty()) continue;
            String part = parts[i];
            if (part.length() == 2) {
                part = part.toUpperCase(java.util.Locale.ROOT);
            } else if (part.length() == 4
                    && part.chars().allMatch(Character::isLetter)) {
                // Script subtag (Hans/Hant): title case.
                part = part.substring(0, 1).toUpperCase(
                        java.util.Locale.ROOT)
                        + part.substring(1).toLowerCase(
                                java.util.Locale.ROOT);
            }
            sb.append('-').append(part);
        }
        return sb.toString();
    }

    static boolean localeMatches(String entryLocale, String want) {
        String entry = normalizeLocale(entryLocale);
        String wanted = normalizeLocale(want);
        if (entry.isEmpty() || wanted.isEmpty()) return false;
        if (entry.equalsIgnoreCase(wanted)) return true;
        // Language-only request matches any country variant, and a
        // language-only entry matches a country-specific request.
        // Legacy codes are folded first, so an "in" entry matches an
        // "id-ID" request and vice versa.
        String entryLang = entry.split("-")[0];
        String wantLang = wanted.split("-")[0];
        return entryLang.equalsIgnoreCase(wantLang)
                && (wanted.indexOf('-') < 0 || entry.indexOf('-') < 0);
    }

    static int recolor(int argb, int tintRgb, boolean grayscale) {
        int a = (argb >> 24) & 0xff;
        int r = (argb >> 16) & 0xff, g = (argb >> 8) & 0xff, b = argb & 0xff;
        int lum = (r * 299 + g * 587 + b * 114) / 1000;
        if (tintRgb >= 0) {
            int tr = (tintRgb >> 16) & 0xff, tg = (tintRgb >> 8) & 0xff, tb = tintRgb & 0xff;
            r = clamp(lum * tr / 128); g = clamp(lum * tg / 128); b = clamp(lum * tb / 128);
        } else if (grayscale) {
            r = g = b = lum;
        }
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int clamp(int v) { return Math.max(0, Math.min(255, v)); }

    private static boolean isColorType(int dataType) {
        return dataType >= 0x1c && dataType <= 0x1f;
    }

    static int normalizeColor(int dataType, int data) {
        switch (dataType) {
            case 0x1c: return data;
            case 0x1d: return 0xff000000 | data;
            case 0x1e: {
                int a = (data >> 12) & 0xf, r = (data >> 8) & 0xf,
                    g = (data >> 4) & 0xf, b = data & 0xf;
                return (a * 17 << 24) | (r * 17 << 16) | (g * 17 << 8) | (b * 17);
            }
            case 0x1f: {
                int r = (data >> 8) & 0xf, g = (data >> 4) & 0xf, b = data & 0xf;
                return 0xff000000 | (r * 17 << 16) | (g * 17 << 8) | (b * 17);
            }
            default: return data;
        }
    }

    static List<ResourceInfo> resources(byte[] data) {
        return resources(data, Integer.MAX_VALUE);
    }

    /** Metadata variant: caps materialization during collection. */
    static List<ResourceInfo> resources(byte[] data, int limit) {
        List<ResourceInfo> out = new ArrayList<>();
        if (data == null || data.length < 12 || Le.u16(data, 0) != 0x0002) return out;
        try {
            int headerSize = Le.u16(data, 2);
            if (headerSize < 12 || headerSize > data.length) return out;
            StringPool globalPool = null;
            int off = headerSize;
            List<int[]> packages = new ArrayList<>();
            while (off + 8 <= data.length) {
                int type = Le.u16(data, off);
                int size = Le.i32(data, off + 4);
                if (size < 8 || off > data.length - size) break;
                if (type == 0x0001) {
                    if (globalPool != null) return out; // duplicate pool: ambiguous
                    globalPool = StringPool.parse(data, off);
                } else if (type == 0x0200) packages.add(new int[]{off, size});
                off += size;
            }
            List<EntryRef> all = new ArrayList<>();
            int collectCap = limit == Integer.MAX_VALUE
                    ? 2000000 : Math.max(limit, limit * 4);
            for (int[] pkg : packages) {
                if (all.size() >= collectCap) break;
                all.addAll(entries(data, pkg[0], null, null,
                        collectCap - all.size()));
            }
            // Default-config values first so the UI shows the base text.
            all.sort((a, b) -> Boolean.compare(!a.locale.isEmpty(), !b.locale.isEmpty()));
            Set<String> seen = new HashSet<>();
            for (EntryRef e : all) {
                if (out.size() >= limit) break;
                if (e.keyName == null) continue;
                if ("color".equals(e.typeName) && isColorType(e.dataType)) {
                    if (!seen.add("color:" + e.keyName)) continue;
                    out.add(new ResourceInfo("color", e.keyName,
                            String.format("#%08X", normalizeColor(e.dataType, e.data))));
                } else if ("string".equals(e.typeName) && e.dataType == 0x03
                        && globalPool != null && e.data >= 0
                        && e.data < globalPool.strings.size()) {
                    if (!seen.add("string:" + e.keyName)) continue;
                    out.add(new ResourceInfo("string", e.keyName,
                            globalPool.strings.get(e.data)));
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * Stage 22: resolve resource ids to file paths (all configs),
     * following reference aliases. Real apps obfuscate entry names
     * (res/xx.png), so icon discovery must go manifest -> arsc ->
     * path instead of guessing from file names. Color ids resolve
     * to no path; callers check them via colorResIds().
     */
    static Map<Integer, List<String>> filePathsForResIds(
            byte[] data, Set<Integer> resIds) {
        Map<Integer, List<String>> out = new HashMap<>();
        if (data == null || resIds == null || resIds.isEmpty()) return out;
        try {
            int headerSize = Le.u16(data, 2);
            if (headerSize < 12 || headerSize > data.length) return out;
            StringPool globalPool = null;
            List<Integer> packages = new ArrayList<>();
            int off = headerSize;
            while (off + 8 <= data.length) {
                int type = Le.u16(data, off);
                int size = Le.i32(data, off + 4);
                if (size < 8 || off > data.length - size) break;
                if (type == 0x0001) {
                    if (globalPool != null) return out;
                    globalPool = StringPool.parse(data, off);
                } else if (type == 0x0200) packages.add(off);
                off += size;
            }
            if (globalPool == null) return out;
            Set<String> types = new HashSet<>(Arrays.asList(
                    "mipmap", "drawable", "color"));
            // 0.27.9: also scan by type id so obfuscated type
            // names still resolve icon entries.
            Set<Integer> typeIds = new HashSet<>();
            for (int id : resIds) typeIds.add((id >> 16) & 0xff);
            Map<Integer, List<EntryRef>> byId = new HashMap<>();
            for (int base : packages) {
                for (EntryRef e : entries(data, base, types, typeIds)) {
                    // Low 24 bits: split tables may use a different
                    // package byte for the same icon resource.
                    byId.computeIfAbsent(e.resId() & 0xffffff,
                            k -> new ArrayList<>()).add(e);
                }
            }
            for (int id : resIds) {
                List<String> paths = new ArrayList<>();
                if (out.size() >= 1000) break;
                collectPaths(id & 0xffffff, byId, globalPool, paths,
                        new HashSet<>(), 0);
                if (!paths.isEmpty()) out.put(id, paths);
            }
        } catch (Exception ignored) {
            // Best-effort discovery; name heuristic still applies.
        }
        return out;
    }

    /** Key names of the given resource ids in this table. */
    static Set<String> iconKeyNames(byte[] data, Set<Integer> resIds) {
        Set<String> out = new HashSet<>();
        if (data == null || resIds == null || resIds.isEmpty()) return out;
        try {
            Set<Integer> low24 = new HashSet<>();
            Set<Integer> typeIds = new HashSet<>();
            for (int id : resIds) {
                low24.add(id & 0xffffff);
                typeIds.add((id >> 16) & 0xff);
            }
            int headerSize = Le.u16(data, 2);
            int off = headerSize;
            while (off + 8 <= data.length) {
                int type = Le.u16(data, off);
                int size = Le.i32(data, off + 4);
                if (size < 8 || off > data.length - size) break;
                if (type == 0x0200) {
                    for (EntryRef e : entries(data, off,
                            new HashSet<>(Arrays.asList(
                                    "mipmap", "drawable")), typeIds)) {
                        if (low24.contains(e.resId() & 0xffffff)
                                && e.keyName != null) {
                            out.add(e.keyName);
                        }
                    }
                }
                off += size;
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** All file paths under the given type ids (any entry). Used
     *  so bitmap files in a density split are replaced directly
     *  even when their entry id differs from the base icon id. */
    static Set<String> filePathsForTypeIds(byte[] data,
                                           Set<Integer> typeIds) {
        Set<String> out = new HashSet<>();
        if (data == null || typeIds == null || typeIds.isEmpty()) {
            return out;
        }
        try {
            int headerSize = Le.u16(data, 2);
            StringPool globalPool = null;
            List<Integer> packages = new ArrayList<>();
            int off = headerSize;
            while (off + 8 <= data.length) {
                int type = Le.u16(data, off);
                int size = Le.i32(data, off + 4);
                if (size < 8 || off > data.length - size) break;
                if (type == 0x0001) {
                    if (globalPool != null) return out;
                    globalPool = StringPool.parse(data, off);
                } else if (type == 0x0200) packages.add(off);
                off += size;
            }
            if (globalPool == null) return out;
            for (int base : packages) {
                for (EntryRef e : entries(data, base,
                        new HashSet<>(Arrays.asList(
                                "mipmap", "drawable")), typeIds)) {
                    if (!typeIds.contains(e.typeId) || e.complex) continue;
                    if (e.dataType == 0x03 && e.data >= 0
                            && e.data < globalPool.strings.size()) {
                        String path = globalPool.strings.get(e.data);
                        if (path != null && path.startsWith("res/")
                                && out.size() < 512) {
                            out.add(path);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void collectPaths(int resId,
            Map<Integer, List<EntryRef>> byId, StringPool globalPool,
            List<String> paths, Set<Integer> seen, int depth) {
        if (depth > 6 || !seen.add(resId)) return;
        List<EntryRef> refs = byId.get(resId);
        if (refs == null) return;
        for (EntryRef e : refs) {
            if (e.complex) continue;
            if (e.dataType == 0x03 && e.data >= 0
                    && e.data < globalPool.strings.size()) {
                String path = globalPool.strings.get(e.data);
                if (path != null && path.startsWith("res/")
                        && paths.size() < 64
                        && !paths.contains(path)) paths.add(path);
            } else if (e.dataType == 0x01) {
                collectPaths(e.data & 0xffffff, byId, globalPool, paths,
                        seen, depth + 1);
            }
        }
    }

    /** Which of these ids are color resources (adaptive background). */
    static Set<Integer> colorResIds(byte[] data, Set<Integer> resIds) {
        Set<Integer> out = new HashSet<>();
        if (data == null || resIds == null || resIds.isEmpty()) return out;
        try {
            int headerSize = Le.u16(data, 2);
            if (headerSize < 12 || headerSize > data.length) return out;
            int off = headerSize;
            while (off + 8 <= data.length) {
                int type = Le.u16(data, off);
                int size = Le.i32(data, off + 4);
                if (size < 8 || off > data.length - size) break;
                if (type == 0x0200) {
                    for (EntryRef e : entries(data, off,
                            new HashSet<>(Arrays.asList("color")))) {
                        if (resIds.contains(e.resId())) out.add(e.resId());
                    }
                }
                off += size;
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Locales that have string resources, e.g. ["in", "en-US"].
     *  Scans type-chunk configs only; never materializes entries. */
    static List<String> locales(byte[] data) {
        Set<String> out = new TreeSet<>();
        if (data == null || data.length < 12 || Le.u16(data, 0) != 0x0002) {
            return new ArrayList<>(out);
        }
        try {
            int headerSize = Le.u16(data, 2);
            if (headerSize < 12 || headerSize > data.length) {
                return new ArrayList<>(out);
            }
            int off = headerSize;
            while (off + 8 <= data.length && out.size() < 1000) {
                int type = Le.u16(data, off);
                int size = Le.i32(data, off + 4);
                if (size < 8 || off > data.length - size) break;
                if (type == 0x0200 && size >= 288) {
                    int pkgHeader = Le.u16(data, off + 2);
                    int typeStringsOff = Le.i32(data, off + 268);
                    if (pkgHeader >= 288 && typeStringsOff > 0
                            && typeStringsOff < size) {
                        StringPool typePool = StringPool.parse(
                                data, off + typeStringsOff);
                        int sub = off + pkgHeader;
                        int end = off + size;
                        while (sub + 8 <= end && out.size() < 1000) {
                            int subType = Le.u16(data, sub);
                            int subSize = Le.i32(data, sub + 4);
                            if (subSize < 8 || sub > end - subSize) break;
                            if (subType == 0x0201 && subSize >= 20) {
                                int typeId = data[sub + 8] & 0xff;
                                String typeName = typeId >= 1
                                        && typeId - 1
                                                < typePool.strings.size()
                                        ? typePool.strings.get(typeId - 1)
                                        : null;
                                if ("string".equals(typeName)) {
                                    String locale = configLocale(data, sub);
                                    if (!locale.isEmpty()) out.add(locale);
                                }
                            }
                            sub += subSize;
                        }
                    }
                }
                off += size;
            }
        } catch (Exception ignored) {
        }
        return new ArrayList<>(out);
    }

    private static List<EntryRef> allEntries(byte[] data) {
        List<EntryRef> out = new ArrayList<>();
        int headerSize = Le.u16(data, 2);
        if (headerSize < 12 || headerSize > data.length) {
            throw new IllegalArgumentException(
                    "malformed resources.arsc header size " + headerSize);
        }
        int off = headerSize;
        while (off + 8 <= data.length) {
            int type = Le.u16(data, off);
            int size = Le.i32(data, off + 4);
            if (size < 8 || off > data.length - size) {
                throw new IllegalArgumentException(
                        "malformed resources.arsc chunk at offset " + off);
            }
            if (type == 0x0200) out.addAll(entries(data, off));
            off += size;
        }
        return out;
    }

    private static List<EntryRef> entries(byte[] data, int base) {
        return entries(data, base, null);
    }

    /** types==null keeps the historic color/string-only behaviour. */
    private static List<EntryRef> entries(byte[] data, int base,
                                          Set<String> types) {
        return entries(data, base, types, null, 2000000);
    }

    private static List<EntryRef> entries(byte[] data, int base,
                                          Set<String> types,
                                          Set<Integer> typeIds) {
        return entries(data, base, types, typeIds, 2000000);
    }

    private static List<EntryRef> entries(byte[] data, int base,
                                          Set<String> types,
                                          Set<Integer> typeIds, int limit) {
        List<EntryRef> out = new ArrayList<>();
        Le.check(data, base, 288, "resource package header");
        int pkgHeaderSize = Le.u16(data, base + 2);
        int pkgSize = Le.i32(data, base + 4);
        if (pkgHeaderSize < 288 || pkgSize < pkgHeaderSize
                || base > data.length - pkgSize) {
            throw new IllegalArgumentException("malformed resource package chunk");
        }
        int packageId = Le.i32(data, base + 8);
        int typeStringsOff = Le.i32(data, base + 268);
        int keyStringsOff = Le.i32(data, base + 276);
        if (typeStringsOff <= 0 || keyStringsOff <= 0
                || typeStringsOff >= pkgSize || keyStringsOff >= pkgSize) {
            throw new IllegalArgumentException("malformed resource package pools");
        }
        StringPool typePool = StringPool.parse(data, base + typeStringsOff);
        StringPool keyPool = StringPool.parse(data, base + keyStringsOff);
        int off = base + pkgHeaderSize;
        int end = base + pkgSize;
        while (off + 8 <= end) {
            int type = Le.u16(data, off);
            int size = Le.i32(data, off + 4);
            if (size < 8 || off > end - size) {
                throw new IllegalArgumentException("malformed resource chunk");
            }
            if (type == 0x0201) {
                if (size < 20) {
                    throw new IllegalArgumentException("malformed resource type chunk");
                }
                int chunkHeaderSize = Le.u16(data, off + 2);
                int typeId = data[off + 8] & 0xff;
                int flags = data[off + 9] & 0xff;
                int entryCount = Le.i32(data, off + 12);
                int entriesStart = Le.i32(data, off + 16);
                String typeName = (typeId >= 1 && typeId - 1 < typePool.strings.size())
                        ? typePool.strings.get(typeId - 1) : null;
                String locale = configLocale(data, off);
                int configDensity = 0;
                if (size >= 36 && Le.i32(data, off + 20) >= 16) {
                    configDensity = Le.u16(data, off + 20 + 14);
                }
                // 0.27.10: split tables may trim the type pool so
                // the icon type id has no name at all; matching by
                // type id must not require a name (device log
                // 2026-12-30: config.xxhdpi icon entry was missed).
                if ((types == null
                        ? ("color".equals(typeName) || "string".equals(typeName))
                        : (types.contains(typeName)
                                || (typeIds != null
                                        && typeIds.contains(typeId))))) {
                    boolean sparse = (flags & 0x01) != 0;
                    boolean offset16 = (flags & 0x02) != 0;
                    int indexEntrySize = sparse ? 4 : (offset16 ? 2 : 4);
                    if (chunkHeaderSize < 20 || entryCount < 0
                            || entriesStart < chunkHeaderSize
                            || entriesStart > size
                            || (long) chunkHeaderSize
                                    + (long) entryCount * indexEntrySize > size) {
                        throw new IllegalArgumentException(
                                "malformed resource type entries");
                    }
                    for (int i = 0; i < entryCount; i++) {
                        int at = off + chunkHeaderSize + i * indexEntrySize;
                        int entryIndex = i;
                        int entryOff;
                        if (sparse) {
                            entryIndex = Le.u16(data, at);
                            entryOff = Le.u16(data, at + 2) * 4;
                        } else if (offset16) {
                            int v = Le.u16(data, at);
                            if (v == 0xffff) continue;
                            entryOff = v * 4;
                        } else {
                            entryOff = Le.i32(data, at);
                            if (entryOff == -1) continue;
                        }
                        if (entryOff < 0 || entriesStart > size - entryOff) {
                            throw new IllegalArgumentException(
                                    "malformed resource entry offset");
                        }
                        int entryAt = off + entriesStart + entryOff;
                        if (entryAt > off + size - 8) {
                            throw new IllegalArgumentException(
                                    "malformed resource entry");
                        }
                        int entryFlags = Le.u16(data, entryAt + 2);
                        boolean complex = (entryFlags & 0x0001) != 0;
                        boolean compact = (entryFlags & 0x0008) != 0;
                        EntryRef e = new EntryRef();
                        e.typeName = typeName;
                        e.packageId = packageId;
                        e.typeId = typeId;
                        e.entryIndex = entryIndex;
                        e.locale = locale;
                        e.density = configDensity;
                        e.chunkOff = off - base;
                        e.complex = complex;
                        e.compact = compact;
                        if (compact && !complex) {
                            // Compact: key u16 @0, flags u16 @2 with
                            // dataType in the high byte, data @4.
                            // valueOff points at the entry so the
                            // usual +3 type / +4 data writes apply.
                            int keyIdx = Le.u16(data, entryAt);
                            e.keyName = (keyIdx < keyPool.strings.size())
                                    ? keyPool.strings.get(keyIdx) : null;
                            e.valueOff = entryAt - base;
                            e.dataType = (entryFlags >> 8) & 0xff;
                            e.data = Le.i32(data, entryAt + 4);
                        } else {
                            int entrySize = Le.u16(data, entryAt);
                            if (entrySize < 8 || entryAt > off + size - entrySize) {
                                throw new IllegalArgumentException(
                                        "malformed resource entry size");
                            }
                            int keyIdx = Le.i32(data, entryAt + 4);
                            e.keyName = (keyIdx >= 0 && keyIdx < keyPool.strings.size())
                                    ? keyPool.strings.get(keyIdx) : null;
                            if (complex) {
                                e.dataType = -1;
                                e.valueOff = entryAt - base;
                            } else {
                                int valueAt = entryAt + entrySize;
                                if (valueAt > off + size - 8) {
                                    throw new IllegalArgumentException(
                                            "malformed resource value");
                                }
                                e.valueOff = valueAt - base;
                                e.dataType = data[valueAt + 3] & 0xff;
                                e.data = Le.i32(data, valueAt + 4);
                            }
                        }
                        out.add(e);
                        if (out.size() >= limit) return out;
                    }
                }
            }
            off += size;
        }
        return out;
    }

    /** Locale of a ResTable_type chunk config; "" for default. */
    static String configLocale(byte[] data, int typeChunkOff) {
        // ResTable_type: header(8) id/flags/reserved(4) entryCount(4)
        // entriesStart(4) then ResTable_config: size(4) imsi(4)
        // language[2] country[2] ...
        int configOff = typeChunkOff + 20;
        if (configOff + 16 > data.length) return "";
        int configSize = Le.i32(data, configOff);
        if (configSize < 16) return "";
        String lang = configCode(data, configOff + 8, false);
        String country = configCode(data, configOff + 10, true);
        if (lang.isEmpty()) return "";
        // BCP 47 order lang[-script][-region][-variant]. Script
        // (config +36, 4 chars) and variant (+40, 8 chars) were
        // ignored, collapsing e.g. zh-Hans and zh-Hant into one
        // "zh" that forced whichever came first.
        StringBuilder out = new StringBuilder(lang);
        if (configSize >= 40) {
            String script = configAscii(data, configOff + 36, 4);
            if (script.length() == 4) {
                out.append('-').append(script.substring(0, 1)
                        .toUpperCase(java.util.Locale.ROOT))
                        .append(script.substring(1).toLowerCase(
                                java.util.Locale.ROOT));
            }
        }
        if (!country.isEmpty()) out.append('-').append(country);
        if (configSize >= 48) {
            String variant = configAscii(data, configOff + 40, 8);
            if (!variant.isEmpty()) out.append('-').append(variant);
        }
        return out.toString();
    }

    /**
     * Language/country code from a ResTable_config: either two ASCII
     * letters, or the packed 3-letter form (high bit set, three
     * 5-bit letter values). Iteration 1 decodes the packed form so
     * 3-letter locales (e.g. "fil", "yue") can be listed and forced.
     */
    static String configCode(byte[] data, int off, boolean upper) {
        if (off + 2 > data.length) return "";
        int b0 = data[off] & 0xff;
        int b1 = data[off + 1] & 0xff;
        if (b0 == 0 && b1 == 0) return "";
        char base = upper ? 'A' : 'a';
        if ((b0 & 0x80) != 0) {
            int c0 = (b0 & 0x7f) >> 2;
            int c1 = ((b0 & 0x03) << 3) | ((b1 >> 5) & 0x07);
            int c2 = b1 & 0x1f;
            if (c0 > 25 || c1 > 25 || c2 > 25) return "";
            return "" + (char) (base + c0) + (char) (base + c1)
                    + (char) (base + c2);
        }
        String s = ("" + (char) b0 + (char) b1).trim()
                .replace("\0", "");
        return upper ? s.toUpperCase(java.util.Locale.ROOT)
                : s.toLowerCase(java.util.Locale.ROOT);
    }

    /** NUL-trimmed ASCII field of a ResTable_config, or "". */
    private static String configAscii(byte[] data, int off, int len) {
        if (off < 0 || off + len > data.length) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) {
            int b = data[off + i] & 0xff;
            if (b == 0) break;
            if (b < 0x21 || b > 0x7e) return "";
            sb.append((char) b);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Stage 15: merge base+split resources.arsc into one table.
    // ------------------------------------------------------------------

    private static final class Part {
        byte[] data;
        StringPool globalPool;
        final List<Pkg> packages = new ArrayList<>();
    }

    private static final class Pkg {
        int off;
        int size;
        int id;
        String name;
        StringPool typePool;
        StringPool keyPool;
        final List<int[]> chunks = new ArrayList<>(); // [off,size,type] after header
    }

    /**
     * Merge resource tables from base (first non-null) and splits.
     * Throws CloneEngine.MergeFailedException when merging cannot be
     * done safely (key collision, resource type id would change,
     * malformed table, unmergeable chunk): the caller must fall back
     * to session install instead of shipping a merged APK with wrong
     * or missing resources. Split entries win same-key conflicts.
     * A single table (e.g. base has none, one split does) is
     * returned as-is so it is not lost.
     */
    static byte[] merge(List<byte[]> tables, CloneOptions.Result result)
            throws CloneEngine.MergeFailedException {
        try {
            List<Part> parts = new ArrayList<>();
            byte[] firstTable = null;
            for (byte[] t : tables) {
                if (t == null) continue;
                if (firstTable == null) firstTable = t;
                parts.add(parsePart(t));
            }
            if (parts.isEmpty()) return null;
            if (parts.size() == 1) return firstTable;

            // Union global string pool (first part indices stay stable).
            StringPool mergedPool = parts.get(0).globalPool;
            List<Map<Integer, Integer>> poolMaps = new ArrayList<>();
            for (int pi = 0; pi < parts.size(); pi++) {
                Map<Integer, Integer> map = new HashMap<>();
                StringPool pool = parts.get(pi).globalPool;
                if (pool != null) {
                    for (int i = 0; i < pool.strings.size(); i++) {
                        // First part is the merged pool itself: its
                        // indices are already stable (identity map).
                        // Later parts intern through the pool's hash
                        // index, not a linear scan (stage 17, S-10).
                        map.put(i, pi == 0 ? i
                                : mergedPool.internFrom(pool, i));
                    }
                    if (pi > 0 && pool.styleCount > 0 && result != null) {
                        result.warnings.add("Styled strings from a split part "
                                + "lost their styles in the merged resources.");
                    }
                }
                poolMaps.add(map);
            }

            // Group packages by id, preserving first-seen order.
            Map<Integer, List<int[]>> byId = new LinkedHashMap<>(); // id -> [partIdx,pkgIdx]
            for (int pi = 0; pi < parts.size(); pi++) {
                for (int gi = 0; gi < parts.get(pi).packages.size(); gi++) {
                    int id = parts.get(pi).packages.get(gi).id;
                    byId.computeIfAbsent(id, k -> new ArrayList<>())
                            .add(new int[]{pi, gi});
                }
            }

            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] poolBytes = mergedPool.build();
            body.write(poolBytes, 0, poolBytes.length);
            for (Map.Entry<Integer, List<int[]>> e : byId.entrySet()) {
                byte[] pkgBytes = mergePackage(parts, e.getValue(), poolMaps, result);
                body.write(pkgBytes, 0, pkgBytes.length);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Le.writeU16(out, 0x0002);
            Le.writeU16(out, 12);
            Le.writeI32(out, 12 + body.size());
            Le.writeI32(out, byId.size());
            byte[] bodyBytes = body.toByteArray();
            out.write(bodyBytes, 0, bodyBytes.length);
            return out.toByteArray();
        } catch (CloneEngine.MergeFailedException e) {
            throw e;
        } catch (OutOfMemoryError e) {
            // Merging holds every part's table plus the merged table
            // in RAM; running out here is exactly what the session
            // install fallback (one part at a time) is for.
            throw new CloneEngine.MergeFailedException(
                    "not enough memory to merge split resources; use "
                            + "session install instead of merging", e);
        } catch (Exception e) {
            throw new CloneEngine.MergeFailedException(
                    "split resources could not be merged safely ("
                            + e.getMessage() + "); use session install "
                            + "instead of merging", e);
        }
    }

    private static Part parsePart(byte[] data)
            throws CloneEngine.MergeFailedException {
        if (data.length < 12 || Le.u16(data, 0) != 0x0002) {
            throw new CloneEngine.MergeFailedException(
                    "a split part has a malformed resources.arsc");
        }
        Part part = new Part();
        part.data = data;
        int off = Le.u16(data, 2);
        if (off < 12 || off > data.length) {
            throw new CloneEngine.MergeFailedException(
                    "malformed resources.arsc header");
        }
        while (off + 8 <= data.length) {
            int type = Le.u16(data, off);
            int size = Le.i32(data, off + 4);
            if (size < 8 || off > data.length - size) {
                throw new CloneEngine.MergeFailedException(
                        "malformed resources.arsc chunk");
            }
            if (type == 0x0001) {
                if (part.globalPool != null) {
                    throw new CloneEngine.MergeFailedException(
                            "resources.arsc has duplicate global string "
                                    + "pools; use session install instead "
                                    + "of merging");
                }
                part.globalPool = StringPool.parse(data, off);
            } else if (type == 0x0200) {
                Pkg pkg = new Pkg();
                pkg.off = off;
                pkg.size = size;
                if (size < 288) {
                    throw new CloneEngine.MergeFailedException(
                            "malformed resource package chunk");
                }
                pkg.id = Le.i32(data, off + 8);
                pkg.name = packageName(data, off);
                int headerSize = Le.u16(data, off + 2);
                int typeOff = Le.i32(data, off + 268);
                int keyOff = Le.i32(data, off + 276);
                if (headerSize < 288 || headerSize > size
                        || typeOff <= 0 || keyOff <= 0
                        || typeOff >= size || keyOff >= size) {
                    throw new CloneEngine.MergeFailedException(
                            "malformed resource package pools");
                }
                pkg.typePool = StringPool.parse(data, off + typeOff);
                pkg.keyPool = StringPool.parse(data, off + keyOff);
                int coff = off + headerSize;
                int end = off + size;
                while (coff + 8 <= end) {
                    int ctype = Le.u16(data, coff);
                    int csize = Le.i32(data, coff + 4);
                    if (csize < 8 || coff > end - csize) {
                        throw new CloneEngine.MergeFailedException(
                                "malformed resource package sub-chunk");
                    }
                    pkg.chunks.add(new int[]{coff, csize, ctype});
                    coff += csize;
                }
                if (coff < end && !Loop2Guard.onlyZeroPadding(
                        java.util.Arrays.copyOfRange(data, coff, end), 0)) {
                    throw new CloneEngine.MergeFailedException(
                            "resource package chunk has trailing data; "
                                    + "use session install instead of merging");
                }
                for (Pkg existing : part.packages) {
                    if (existing.id == pkg.id
                            || (existing.name != null && pkg.name != null
                                && existing.name.equalsIgnoreCase(pkg.name))) {
                        throw new CloneEngine.MergeFailedException(
                                "resources.arsc has duplicate/case-variant "
                                        + "package chunks; use session "
                                        + "install instead of merging");
                    }
                }
                part.packages.add(pkg);
            } else {
                // Unknown top-level chunk: merging would silently
                // drop it. Fail the merge (session-install fallback).
                throw new CloneEngine.MergeFailedException(
                        "resources.arsc contains an unknown top-level "
                                + "chunk (type 0x"
                                + Integer.toHexString(type)
                                + ") that cannot be merged safely; use "
                                + "session install instead of merging");
            }
            off += size;
        }
        if (off < data.length && !Loop2Guard.onlyZeroPadding(data, off)) {
            throw new CloneEngine.MergeFailedException(
                    "resources.arsc has trailing data after its last "
                            + "chunk; use session install instead of merging");
        }
        if (part.globalPool == null) {
            part.globalPool = StringPool.parse(emptyPool(), 0);
        }
        if (part.packages.isEmpty()) {
            throw new CloneEngine.MergeFailedException(
                    "resources.arsc has no package chunk");
        }
        return part;
    }

    private static byte[] emptyPool() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Le.writeU16(out, 0x0001);
        Le.writeU16(out, 28);
        Le.writeI32(out, 28);
        Le.writeI32(out, 0);
        Le.writeI32(out, 0);
        Le.writeI32(out, 0x100);
        Le.writeI32(out, 28);
        Le.writeI32(out, 0);
        return out.toByteArray();
    }

    private static byte[] mergePackage(List<Part> parts, List<int[]> members,
                                       List<Map<Integer, Integer>> poolMaps,
                                       CloneOptions.Result result)
            throws CloneEngine.MergeFailedException {
        int basePart = members.get(0)[0];
        Pkg basePkg = parts.get(basePart).packages.get(members.get(0)[1]);
        // Union type/key pools (base order first).
        StringPool typePool = basePkg.typePool;
        StringPool keyPool = basePkg.keyPool;
        // Per member: typeId -> merged typeId, keyIdx -> merged keyIdx.
        // Resource type ids are baked into dex, manifest and binary
        // XML references, which this merge cannot rewrite. If a
        // split's type would land on a different id (its type name is
        // absent from, or ordered differently in, the base type
        // pool), merging would silently point references at the
        // wrong resources: fail the merge instead.
        List<Map<Integer, Integer>> typeMaps = new ArrayList<>();
        List<Map<Integer, Integer>> keyMaps = new ArrayList<>();
        for (int[] member : members) {
            Pkg pkg = parts.get(member[0]).packages.get(member[1]);
            if (pkg.name != null && basePkg.name != null
                    && !pkg.name.equals(basePkg.name)) {
                throw new CloneEngine.MergeFailedException(
                        "split resource package \"" + pkg.name
                                + "\" does not match base package \""
                                + basePkg.name + "\"");
            }
            Map<Integer, Integer> tm = new HashMap<>();
            for (int i = 0; i < pkg.typePool.strings.size(); i++) {
                String typeName = pkg.typePool.strings.get(i);
                // aapt2 pads unused type ids in splits with "?N"
                // placeholders; the id itself is what matters.
                if ((typeName.isEmpty() || typeName.matches("\\?\\d+"))
                        && i < typePool.strings.size()) {
                    tm.put(i + 1, i + 1);
                    continue;
                }
                int existing = typePool.find(typeName);
                if (existing < 0) {
                    throw new CloneEngine.MergeFailedException(
                            "split resource type \"" + typeName
                                    + "\" is not in the base resources; "
                                    + "merging would change resource ids");
                }
                int merged = existing + 1;
                if (merged != i + 1) {
                    throw new CloneEngine.MergeFailedException(
                            "split resource type \"" + typeName
                                    + "\" has a different id in the split "
                                    + "than in the base; merging would "
                                    + "change resource ids");
                }
                tm.put(i + 1, merged);
            }
            typeMaps.add(tm);
            Map<Integer, Integer> km = new HashMap<>();
            boolean isBaseMember = keyMaps.isEmpty();
            for (int i = 0; i < pkg.keyPool.strings.size(); i++) {
                km.put(i, isBaseMember ? i
                        : keyPool.internFrom(pkg.keyPool, i));
            }
            keyMaps.add(km);
        }

        // Cross-config key registry (stage 17, S-1): a resource id
        // (type+index) must mean the same key in EVERY config, and a
        // key must live at the same index in every config. Checking
        // only within one type+config chunk let a split assign a
        // different key to an id in another config, corrupting ids
        // baked into split code.
        Map<Integer, Map<Integer, String>> keyByTypeIndex = new HashMap<>();
        Map<Integer, Map<String, Integer>> indexByTypeKey = new HashMap<>();
        // Collect typeSpec flags and type-chunk entries.
        Map<Integer, int[]> specFlags = new HashMap<>(); // mergedTypeId -> flags
        // key: mergedTypeId + "|" + configKey -> merged chunk data
        Map<String, MergedType> mergedTypes = new LinkedHashMap<>();
        List<byte[]> extraChunks = new ArrayList<>(); // library etc from base
        for (int mi = 0; mi < members.size(); mi++) {
            int pi = members.get(mi)[0];
            Part part = parts.get(pi);
            Pkg pkg = part.packages.get(members.get(mi)[1]);
            Map<Integer, Integer> tm = typeMaps.get(mi);
            Map<Integer, Integer> km = keyMaps.get(mi);
            Map<Integer, Integer> poolMap = poolMaps.get(pi);
            for (int[] chunk : pkg.chunks) {
                int coff = chunk[0], csize = chunk[1], ctype = chunk[2];
                if (ctype == 0x0202) { // typeSpec
                    if (csize < 16) {
                        throw new CloneEngine.MergeFailedException(
                                "malformed resource typeSpec chunk");
                    }
                    int typeId = part.data[coff + 8] & 0xff;
                    Integer mergedBox = tm.get(typeId);
                    if (mergedBox == null) {
                        throw new CloneEngine.MergeFailedException(
                                "split resource type id " + typeId
                                        + " is unknown in the base resources");
                    }
                    int mergedId = mergedBox;
                    int count = Le.i32(part.data, coff + 12);
                    if (count < 0 || 16L + (long) count * 4L > csize) {
                        throw new CloneEngine.MergeFailedException(
                                "malformed resource typeSpec count");
                    }
                    int[] flags = specFlags.computeIfAbsent(mergedId, k -> new int[0]);
                    if (flags.length < count) flags = Arrays.copyOf(flags, count);
                    for (int i = 0; i < count; i++) {
                        int at = coff + 16 + i * 4;
                        if (at + 4 <= coff + csize) flags[i] |= Le.i32(part.data, at);
                    }
                    specFlags.put(mergedId, flags);
                } else if (ctype == 0x0201) { // type
                    if (csize < 20) {
                        throw new CloneEngine.MergeFailedException(
                                "malformed resource type chunk");
                    }
                    int typeId = part.data[coff + 8] & 0xff;
                    Integer mergedBox = tm.get(typeId);
                    if (mergedBox == null) {
                        throw new CloneEngine.MergeFailedException(
                                "split resource type id " + typeId
                                        + " is unknown in the base resources");
                    }
                    int mergedId = mergedBox;
                    byte[] config = configBytes(part.data, coff, csize);
                    String key = mergedId + "|" + configKey(config);
                    MergedType mt = mergedTypes.computeIfAbsent(key, k -> new MergedType());
                    mt.typeId = mergedId;
                    if (config.length > mt.config.length) mt.config = config;
                    mergeTypeEntries(part, pkg, coff, mt, km, poolMap, tm, result,
                            mi, keyByTypeIndex, indexByTypeKey);
                } else if (ctype != 0x0001) {
                    // Type/key string pools are rebuilt above; other
                    // chunks (e.g. library) carry over from the base.
                    // A split-only such chunk cannot be merged safely
                    // unless it is byte-identical to the base one.
                    byte[] copy = new byte[csize];
                    System.arraycopy(part.data, coff, copy, 0, csize);
                    if (mi == 0) {
                        extraChunks.add(copy);
                    } else {
                        boolean identical = false;
                        for (byte[] extra : extraChunks) {
                            if (Arrays.equals(extra, copy)) identical = true;
                        }
                        if (!identical) {
                            throw new CloneEngine.MergeFailedException(
                                    "split resources contain a chunk type 0x"
                                            + Integer.toHexString(ctype)
                                            + " that cannot be merged safely");
                        }
                    }
                }
            }
        }

        // Assemble package: header + type pool + key pool + chunks.
        byte[] typePoolBytes = typePool.build();
        byte[] keyPoolBytes = keyPool.build();
        ByteArrayOutputStream chunksOut = new ByteArrayOutputStream();
        for (byte[] extra : extraChunks) chunksOut.write(extra, 0, extra.length);
        List<Integer> specIds = new ArrayList<>(specFlags.keySet());
        specIds.sort(Integer::compareTo);
        for (int typeId : specIds) {
            int[] flags = specFlags.get(typeId);
            // Entry count must cover merged entries of this type.
            int count = flags.length;
            for (MergedType mt : mergedTypes.values()) {
                if (mt.typeId == typeId) count = Math.max(count, mt.maxIndex + 1);
            }
            ByteArrayOutputStream spec = new ByteArrayOutputStream();
            Le.writeU16(spec, 0x0202);
            Le.writeU16(spec, 16);
            Le.writeI32(spec, 16 + count * 4);
            spec.write(typeId);
            spec.write(0);
            Le.writeU16(spec, 0);
            Le.writeI32(spec, count);
            for (int i = 0; i < count; i++) {
                Le.writeI32(spec, i < flags.length ? flags[i] : 0);
            }
            byte[] b = spec.toByteArray();
            chunksOut.write(b, 0, b.length);
        }
        for (MergedType mt : mergedTypes.values()) {
            byte[] b = buildTypeChunk(mt);
            chunksOut.write(b, 0, b.length);
        }
        int headerSize = 288;
        long totalLong = (long) headerSize + typePoolBytes.length
                + keyPoolBytes.length + chunksOut.size();
        if (totalLong > Integer.MAX_VALUE - 8) {
            throw new CloneEngine.MergeFailedException(
                    "merged resource package is too large; use session "
                            + "install instead of merging");
        }
        int total = (int) totalLong;
        byte[] out = new byte[total];
        System.arraycopy(parts.get(basePart).data, basePkg.off, out, 0, headerSize);
        Le.putI32(out, 4, total);
        Le.putI32(out, 268, headerSize);
        // lastPublicType/lastPublicKey keep base values (usually 0).
        Le.putI32(out, 276, headerSize + typePoolBytes.length);

        System.arraycopy(typePoolBytes, 0, out, headerSize, typePoolBytes.length);
        System.arraycopy(keyPoolBytes, 0, out,
                headerSize + typePoolBytes.length, keyPoolBytes.length);
        byte[] chunkBytes = chunksOut.toByteArray();
        System.arraycopy(chunkBytes, 0, out,
                headerSize + typePoolBytes.length + keyPoolBytes.length,
                chunkBytes.length);
        return out;
    }

    private static final class MergedType {
        int typeId;
        byte[] config = new byte[0];
        final Map<Integer, byte[]> entries = new HashMap<>();
        final Map<Integer, String> keyByIndex = new HashMap<>();
        final Map<String, Integer> indexByKey = new HashMap<>();
        /** Member (part package) each entry came from, to detect
         *  duplicates inside one part vs split-over-base wins. */
        final Map<Integer, Integer> originByIndex = new HashMap<>();
        int maxIndex = -1;
    }

    /**
     * ResTable_config bytes of a type chunk, validated against the
     * type chunk's own bounds (stage 17, K3): previously only the
     * file length was checked, so a config could claim bytes from
     * the following chunk. Malformed config fails the merge.
     */
    private static byte[] configBytes(byte[] data, int typeChunkOff,
                                      int typeChunkSize)
            throws CloneEngine.MergeFailedException {
        int configOff = typeChunkOff + 20;
        int chunkHeaderSize = Le.u16(data, typeChunkOff + 2);
        if (typeChunkSize < 24 || chunkHeaderSize < 24
                || chunkHeaderSize > typeChunkSize
                || configOff > data.length - 4) {
            throw new CloneEngine.MergeFailedException(
                    "malformed split resource type chunk header");
        }
        int configSize = Le.i32(data, configOff);
        if (configSize < 4 || configSize > chunkHeaderSize - 20
                || configSize > typeChunkSize - 20) {
            throw new CloneEngine.MergeFailedException(
                    "split resource config size " + configSize
                            + " exceeds its type chunk; merging would "
                            + "produce a corrupt resource table");
        }
        byte[] config = new byte[configSize];
        System.arraycopy(data, configOff, config, 0, configSize);
        return config;
    }

    /**
     * Normalized config identity (stage 17, K3): the same effective
     * config written with a different configSize (36 vs 48 bytes,
     * trailing zeros) must merge into ONE type chunk. The size
     * field itself is zeroed and trailing zero bytes trimmed, so
     * only the effective config fields distinguish chunks. A longer
     * config with non-zero fields beyond the shorter one still
     * keys differently, as it should.
     */
    private static String configKey(byte[] config) {
        byte[] normalized = config.clone();
        if (normalized.length >= 4) {
            normalized[0] = 0; normalized[1] = 0;
            normalized[2] = 0; normalized[3] = 0;
        }
        int len = normalized.length;
        while (len > 4 && normalized[len - 1] == 0) len--;
        return Arrays.toString(Arrays.copyOf(normalized, len));
    }

    private static void mergeTypeEntries(Part part, Pkg pkg, int coff, MergedType mt,
                                         Map<Integer, Integer> keyMap,
                                         Map<Integer, Integer> poolMap,
                                         Map<Integer, Integer> typeMap,
                                         CloneOptions.Result result,
                                         int memberIndex,
                                         Map<Integer, Map<Integer, String>> keyByTypeIndex,
                                         Map<Integer, Map<String, Integer>> indexByTypeKey)
            throws CloneEngine.MergeFailedException {
        boolean fromSplit = memberIndex > 0;
        byte[] data = part.data;
        int chunkSize = Le.i32(data, coff + 4);
        int chunkHeaderSize = Le.u16(data, coff + 2);
        int flags = data[coff + 9] & 0xff;
        int entryCount = Le.i32(data, coff + 12);
        int entriesStart = Le.i32(data, coff + 16);
        boolean sparse = (flags & 0x01) != 0;
        boolean offset16 = (flags & 0x02) != 0;
        int indexEntrySize = sparse ? 4 : (offset16 ? 2 : 4);
        if (chunkHeaderSize < 20 || entryCount < 0
                || entriesStart < chunkHeaderSize || entriesStart > chunkSize
                || (long) chunkHeaderSize
                        + (long) entryCount * indexEntrySize > chunkSize) {
            throw new CloneEngine.MergeFailedException(
                    "malformed split resource type entries");
        }
        // Duplicates inside this one chunk (sparse tables can repeat
        // an index) must not silently overwrite each other (S-1).
        Set<Integer> seenInChunk = new HashSet<>();
        for (int i = 0; i < entryCount; i++) {
            int at = coff + chunkHeaderSize + i * indexEntrySize;
            int entryIndex = i;
            int entryOff;
            if (sparse) {
                entryIndex = Le.u16(data, at);
                entryOff = Le.u16(data, at + 2) * 4;
            } else if (offset16) {
                int v = Le.u16(data, at);
                if (v == 0xffff) continue;
                entryOff = v * 4;
            } else {
                entryOff = Le.i32(data, at);
                if (entryOff == -1) continue;
            }
            if (!seenInChunk.add(entryIndex)) {
                throw new CloneEngine.MergeFailedException(
                        "a split resource table defines entry index "
                                + entryIndex + " twice in one type chunk; "
                                + "merging would silently drop one value");
            }
            if (entryOff < 0 || entriesStart > chunkSize - entryOff) {
                throw new CloneEngine.MergeFailedException(
                        "malformed split resource entry offset");
            }
            int entryAt = coff + entriesStart + entryOff;
            if (entryAt > coff + chunkSize - 8) {
                throw new CloneEngine.MergeFailedException(
                        "malformed split resource entry");
            }
            int entryFlags = Le.u16(data, entryAt + 2);
            boolean bag = (entryFlags & 0x0001) != 0;
            boolean compact = (entryFlags & 0x0008) != 0;
            int entrySize = compact ? 8 : Le.u16(data, entryAt);
            if (!compact && entrySize < 8) {
                throw new CloneEngine.MergeFailedException(
                        "malformed split resource entry size");
            }
            int totalSize;
            if (compact) {
                totalSize = 8;
            } else if (bag) {
                if (entryAt > coff + chunkSize - 16) {
                    throw new CloneEngine.MergeFailedException(
                            "malformed split bag resource entry");
                }
                int count = Le.i32(data, entryAt + 12);
                if (count < 0 || (long) Math.max(entrySize, 16)
                        + (long) count * 12L > chunkSize) {
                    throw new CloneEngine.MergeFailedException(
                            "malformed split bag resource count");
                }
                totalSize = Math.max(entrySize, 16) + count * 12;
            } else {
                totalSize = entrySize + 8;
            }
            if (entryAt > coff + chunkSize - totalSize) {
                throw new CloneEngine.MergeFailedException(
                        "split resource entry exceeds its chunk");
            }
            byte[] entry = new byte[totalSize];
            System.arraycopy(data, entryAt, entry, 0, totalSize);

            int keyIdx = compact ? Le.u16(entry, 0) : Le.i32(entry, 4);
            String keyName = (keyIdx >= 0 && keyIdx < pkg.keyPool.strings.size())
                    ? pkg.keyPool.strings.get(keyIdx) : null;
            if (keyName == null) {
                throw new CloneEngine.MergeFailedException(
                        "split resource entry has an unknown key");
            }
            // Key collision safety: the same entry index must mean
            // the same key in every part, and the same key must live
            // at the same index; otherwise resource ids baked into
            // split code/manifest would resolve to the wrong entry.
            String existingKey = mt.keyByIndex.get(entryIndex);
            if (existingKey != null && !existingKey.equals(keyName)) {
                throw new CloneEngine.MergeFailedException(
                        "split resource entry index " + entryIndex
                                + " is \"" + keyName + "\" in a split but \""
                                + existingKey + "\" in the base; merging "
                                + "would corrupt resource ids");
            }
            Integer existingIndex = mt.indexByKey.get(keyName);
            if (existingIndex != null && existingIndex != entryIndex) {
                throw new CloneEngine.MergeFailedException(
                        "split resource \"" + keyName + "\" is at index "
                                + entryIndex + " in a split but "
                                + existingIndex + " in the base; merging "
                                + "would corrupt resource ids");
            }
            // Cross-config (S-1): same checks against every other
            // config of this type seen so far, in any part.
            Map<Integer, String> typeKeys = keyByTypeIndex
                    .computeIfAbsent(mt.typeId, k -> new HashMap<>());
            Map<String, Integer> typeIndices = indexByTypeKey
                    .computeIfAbsent(mt.typeId, k -> new HashMap<>());
            String crossKey = typeKeys.get(entryIndex);
            if (crossKey != null && !crossKey.equals(keyName)) {
                throw new CloneEngine.MergeFailedException(
                        "split resource entry index " + entryIndex
                                + " of type " + mt.typeId + " is \""
                                + keyName + "\" in one config but \""
                                + crossKey + "\" in another; merging "
                                + "would corrupt resource ids");
            }
            Integer crossIndex = typeIndices.get(keyName);
            if (crossIndex != null && crossIndex != entryIndex) {
                throw new CloneEngine.MergeFailedException(
                        "split resource \"" + keyName + "\" of type "
                                + mt.typeId + " is at index " + entryIndex
                                + " in one config but " + crossIndex
                                + " in another; merging would corrupt "
                                + "resource ids");
            }
            typeKeys.put(entryIndex, keyName);
            typeIndices.put(keyName, entryIndex);

            Integer mappedKey = keyMap.get(keyIdx);
            if (mappedKey == null) {
                throw new CloneEngine.MergeFailedException(
                        "split resource key could not be remapped");
            }
            if (compact) {
                // Compact: key u16 @0, flags u16 @2 (dataType in the
                // high byte), data @4. Remap key, string value and
                // reference value; expand to a full entry when the
                // merged key index no longer fits in 16 bits.
                int dataType = (entryFlags >> 8) & 0xff;
                int value = Le.i32(entry, 4);
                if (dataType == 0x03) {
                    Integer mapped = poolMap.get(value);
                    if (mapped == null) {
                        throw new CloneEngine.MergeFailedException(
                                "compact split string resource could not "
                                        + "be remapped");
                    }
                    value = mapped;
                } else if (dataType == 0x01 || dataType == 0x02) {
                    value = remapResId(value, pkg.id, typeMap);
                }
                if (mappedKey <= 0xffff) {
                    Le.putU16(entry, 0, mappedKey);
                    Le.putI32(entry, 4, value);
                } else {
                    byte[] full = new byte[16];
                    Le.putU16(full, 0, 8);                    // entry size
                    Le.putU16(full, 2, entryFlags & 0xff);    // flags
                    Le.putI32(full, 4, mappedKey);
                    Le.putU16(full, 8, 8);                    // value size
                    full[11] = (byte) dataType;
                    Le.putI32(full, 12, value);
                    entry = full;
                }
            } else {
                Le.putI32(entry, 4, mappedKey);
                if (bag) {
                    int parent = Le.i32(entry, 8);
                    Le.putI32(entry, 8, remapResId(parent, pkg.id, typeMap));
                    int count = Le.i32(entry, 12);
                    int mapAt = Math.max(entrySize, 16);
                    for (int m = 0; m < count; m++) {
                        int at2 = mapAt + m * 12;
                        if (at2 + 12 > entry.length) {
                            throw new CloneEngine.MergeFailedException(
                                    "malformed split bag resource map");
                        }
                        Le.putI32(entry, at2,
                                remapResId(Le.i32(entry, at2), pkg.id, typeMap));
                        remapValue(entry, at2 + 4, pkg.id, poolMap, typeMap);
                    }
                } else {
                    remapValue(entry, entrySize, pkg.id, poolMap, typeMap);
                }
            }
            if (mt.entries.containsKey(entryIndex)) {
                Integer origin = mt.originByIndex.get(entryIndex);
                if (origin != null && origin == memberIndex) {
                    // Same part defines this entry twice (e.g. two
                    // type chunks for one config): identical bytes
                    // are a harmless duplicate, different bytes are
                    // ambiguous and must not silently overwrite.
                    if (Arrays.equals(mt.entries.get(entryIndex), entry)) {
                        if (result != null) {
                            result.mergedDuplicatesResolved++;
                            result.warnings.add("A split resource table "
                                    + "defines \"" + keyName + "\" twice "
                                    + "with the same value; one copy kept.");
                        }
                        continue;
                    }
                    throw new CloneEngine.MergeFailedException(
                            "a split resource table defines \"" + keyName
                                    + "\" twice with different values; "
                                    + "merging would silently drop one");
                }
                if (result != null) result.mergedDuplicatesResolved++;
                if (!fromSplit) continue; // split resources win conflicts
            }
            mt.entries.put(entryIndex, entry);
            mt.keyByIndex.put(entryIndex, keyName);
            mt.indexByKey.put(keyName, entryIndex);
            mt.originByIndex.put(entryIndex, memberIndex);
            mt.maxIndex = Math.max(mt.maxIndex, entryIndex);
        }
    }

    /**
     * Remap a resource id's type byte, but only for references into
     * this package. Framework references (@android:, package id
     * 0x01) and other packages must pass through untouched.
     */
    private static int remapResId(int resId, int ownPackageId,
                                  Map<Integer, Integer> typeMap) {
        if (resId == 0) return 0;
        int packageId = (resId >> 24) & 0xff;
        if (packageId != (ownPackageId & 0xff)) return resId;
        int typeId = (resId >> 16) & 0xff;
        Integer mapped = typeMap.get(typeId);
        if (mapped == null || mapped == typeId) return resId;
        return (resId & 0xff00ffff) | (mapped << 16);
    }

    private static void remapValue(byte[] entry, int valueAt, int ownPackageId,
                                   Map<Integer, Integer> poolMap,
                                   Map<Integer, Integer> typeMap)
            throws CloneEngine.MergeFailedException {
        if (valueAt + 8 > entry.length) {
            throw new CloneEngine.MergeFailedException(
                    "malformed split resource value");
        }
        int dataType = entry[valueAt + 3] & 0xff;
        int data = Le.i32(entry, valueAt + 4);
        if (dataType == 0x03) {
            Integer mapped = poolMap.get(data);
            if (mapped == null) {
                throw new CloneEngine.MergeFailedException(
                        "split string resource could not be remapped");
            }
            Le.putI32(entry, valueAt + 4, mapped);
        } else if (dataType == 0x01 || dataType == 0x02) {
            Le.putI32(entry, valueAt + 4,
                    remapResId(data, ownPackageId, typeMap));
        }
    }

    private static byte[] buildTypeChunk(MergedType mt) {
        int entryCount = mt.maxIndex + 1;
        int configSize = Math.max(mt.config.length, 28);
        int headerSize = 20 + configSize;
        if ((headerSize & 3) != 0) headerSize += 4 - (headerSize & 3);
        int entriesStart = headerSize + entryCount * 4;
        ByteArrayOutputStream entriesOut = new ByteArrayOutputStream();
        int[] offsets = new int[entryCount];
        Arrays.fill(offsets, -1);
        List<Integer> indexes = new ArrayList<>(mt.entries.keySet());
        indexes.sort(Integer::compareTo);
        for (int index : indexes) {
            byte[] entry = mt.entries.get(index);
            offsets[index] = entriesOut.size();
            entriesOut.write(entry, 0, entry.length);
            while ((entriesOut.size() & 3) != 0) entriesOut.write(0);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Le.writeU16(out, 0x0201);
        Le.writeU16(out, headerSize);
        Le.writeI32(out, entriesStart + entriesOut.size());
        out.write(mt.typeId);
        out.write(0); // flags: dense
        Le.writeU16(out, 0);
        Le.writeI32(out, entryCount);
        Le.writeI32(out, entriesStart);
        byte[] config = new byte[configSize];
        System.arraycopy(mt.config, 0, config, 0,
                Math.min(mt.config.length, configSize));
        Le.putI32(config, 0, configSize);
        out.write(config, 0, config.length);
        while (out.size() < headerSize) out.write(0);
        for (int offset : offsets) Le.writeI32(out, offset);
        byte[] entryBytes = entriesOut.toByteArray();
        out.write(entryBytes, 0, entryBytes.length);
        return out.toByteArray();
    }
}
