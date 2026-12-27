package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Manual ZIP writer: preserves compression method and modification
 * time per entry, aligns STORED entry data (4 bytes, 16384 for
 * native .so so clones load on 16 KB page-size devices), drops old
 * v1 signature files (case-insensitively), de-duplicates entry
 * names (first wins), and writes ZIP64 structures when entry count,
 * sizes or offsets exceed the classic ZIP limits instead of
 * truncating them. Returns offset where central directory starts.
 */
final class ZipRebuild {
    private ZipRebuild() {}

    interface EntryTransform {
        /** True if this entry's bytes should be loaded for transform. */
        default boolean wants(String name) {
            return name.equals("AndroidManifest.xml") || name.equals("resources.arsc");
        }
        /** Return replacement bytes, or null to copy original. */
        byte[] transform(String name, byte[] original) throws IOException;
        /** True to omit this entry from the rebuilt APK entirely. */
        default boolean drop(String name) { return false; }
        /** A duplicate entry name was skipped (first wins). */
        default void duplicateSkipped(String name) {}
        /**
         * An entry was too large to load for transformation and was
         * copied untransformed instead of failing the clone. Only
         * non-essential entries (XML resources, icons, drawables)
         * take this path; manifest/resources.arsc still fail.
         */
        default void transformSkippedTooLarge(String name, long size) {}
    }

    /**
     * JAR/APK v1 signature files, matched case-insensitively over the
     * whole path so "meta-inf/manifest.mf" cannot slip through and
     * collide with the fresh signature. Only direct children of
     * META-INF count (services/ etc. are not signature files).
     */
    static boolean isSignatureFile(String name) {
        String upper = name.toUpperCase(java.util.Locale.ROOT);
        if (!upper.startsWith("META-INF/")) return false;
        String base = upper.substring("META-INF/".length());
        if (base.contains("/")) return false;
        return base.equals("MANIFEST.MF") || base.equals("INDEX.LIST")
                || base.endsWith(".SF") || base.endsWith(".RSA")
                || base.endsWith(".DSA") || base.endsWith(".EC")
                || base.startsWith("SIG-");
    }

    /** Entry names that would inject MANIFEST.MF sections or break ZIP. */
    static void checkEntryName(String name) throws IOException {
        // Round-2: strict validation (traversal/absolute/backslash/
        // leading-space/control). The old replaceAll("[\\r\\n\\0]")
        // threw PatternSyntaxException on a NUL-containing name --
        // exactly the name it was trying to report.
        Loop2Guard.checkEntryNameStrict(name);
    }

    /** One entry to write, from any source APK (stage 15 merge). */
    interface Source {
        String name();
        int method();
        InputStream open() throws IOException;
        /** Uncompressed size if known, else -1. */
        default long size() { return -1; }
        /** Modification time (epoch millis) if known, else -1. */
        default long time() { return -1; }
    }

    static Source fromZipEntry(ZipFile zip, ZipEntry entry) {
        return fromZipEntry(zip, entry, null, 0, 1);
    }

    /**
     * Occurrence-aware source. ZipFile.getInputStream(entry) resolves
     * by name, so for a duplicated entry name every stored ZipEntry
     * reads the LAST occurrence's bytes (stage 17 test caught
     * "first wins" actually shipping the last duplicate). When a name
     * occurs more than once, open() scans local headers sequentially
     * to the requested occurrence instead.
     */
    static Source fromZipEntry(ZipFile zip, ZipEntry entry, File file,
                               int occurrence, int totalOccurrences) {
        return new Source() {
            public String name() { return entry.getName(); }
            public int method() { return entry.getMethod(); }
            public InputStream open() throws IOException {
                if (file == null || totalOccurrences <= 1) {
                    return zip.getInputStream(entry);
                }
                java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(
                        new java.io.BufferedInputStream(
                                new java.io.FileInputStream(file)));
                ZipEntry e;
                int seen = -1;
                while ((e = zin.getNextEntry()) != null) {
                    if (e.getName().equals(entry.getName())
                            && ++seen == occurrence) {
                        return zin;
                    }
                }
                zin.close();
                throw new IOException("entry " + entry.getName()
                        + " occurrence " + occurrence + " not found");
            }
            public long size() { return entry.getSize(); }
            public long time() { return entry.getTime(); }
        };
    }

    /** Collect all file entries of a zip as occurrence-aware sources. */
    static List<Source> collect(File file, ZipFile zip) throws IOException {
        java.util.Map<String, Integer> totals = new java.util.HashMap<>();
        Loop2Guard.EntryTracker tracker = new Loop2Guard.EntryTracker();
        Enumeration<? extends ZipEntry> count = zip.entries();
        while (count.hasMoreElements()) {
            ZipEntry e = count.nextElement();
            if (!e.isDirectory()) {
                // Rejects duplicate manifest/arsc, case-duplicates,
                // unsafe names, and entry counts over the cap, so
                // readers and the shipper can never disagree.
                tracker.add(e.getName());
                totals.merge(e.getName(), 1, Integer::sum);
            }
        }
        List<Source> sources = new ArrayList<>();
        java.util.Map<String, Integer> seen = new java.util.HashMap<>();
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory()) continue;
            int occurrence = seen.merge(entry.getName(), 1, Integer::sum) - 1;
            sources.add(fromZipEntry(zip, entry, file, occurrence,
                    totals.getOrDefault(entry.getName(), 1)));
        }
        return sources;
    }

    private static final class Central {
        String name; int method; long crc; long csize; long usize; long offset;
        int dosTime; int dosDate; boolean zip64;
    }

    /**
     * Cap for entries loaded into RAM for transformation. The
     * generic cap (XML resources, icons, drawables) is 64 MB:
     * binary XML resources are normally a few MB at most, and a
     * larger cap only pressures RAM on small devices. Entries over
     * the cap are copied untransformed with a warning (stage 17)
     * instead of failing the whole clone, except the manifest and
     * resources.arsc, whose package rename is essential.
     */
    private static long transformCap(String name) {
        if (name.equals("resources.arsc")) return 512L * 1024 * 1024;
        if (name.equals("AndroidManifest.xml")) return 64L * 1024 * 1024;
        return 64L * 1024 * 1024;
    }

    private static boolean isEssentialTransform(String name) {
        return name.equals("AndroidManifest.xml")
                || name.equals("resources.arsc");
    }

    /** Writes unsigned APK to outFile; returns central directory offset. */
    static long rebuild(File input, File outFile, EntryTransform transform) throws IOException {
        try (ZipFile zip = new ZipFile(input)) {
            return rebuildSources(collect(input, zip), outFile, transform);
        }
    }

    /** Stage 15: write entries gathered from several APKs into one. */
    static long rebuildSources(List<Source> sources, File outFile,
                               EntryTransform transform) throws IOException {
        List<Central> centrals = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Loop2Guard.EntryTracker tracker = new Loop2Guard.EntryTracker();
        // Round-2: two reusable spool files for the whole rebuild
        // instead of creating/deleting two temp files per entry;
        // created lazily on first entry that needs spooling.
        File rawTmpShared = null;
        File cmpTmpShared = null;
        File parent = outFile.getAbsoluteFile().getParentFile();
        try {
        try (RandomAccessFile out = new RandomAccessFile(outFile, "rw")) {
            out.setLength(0);
            byte[] buffer = new byte[64 * 1024];
            for (Source entry : sources) {
                String name = entry.name();
                if (name.endsWith("/") || isSignatureFile(name)) continue;
                checkEntryName(name);
                tracker.add(name); // cap + duplicate-essential + case-dup
                if (!seen.add(name)) {
                    // Duplicate entry: first wins, but never silently.
                    transform.duplicateSkipped(name);
                    continue;
                }
                if (transform.drop(name)) continue;
                int method = entry.method();
                if (method != ZipEntry.STORED && method != ZipEntry.DEFLATED) {
                    throw new IOException("entry \"" + name + "\" uses unsupported "
                            + "compression method " + method + " (only STORED and "
                            + "DEFLATED can be cloned); this APK cannot be cloned "
                            + "by EchoApp");
                }
                // Spool (possibly transformed) content + compressed
                // form to the shared reusable temp files.
                if (rawTmpShared == null) {
                    rawTmpShared = File.createTempFile("clone-raw", ".bin", parent);
                    cmpTmpShared = File.createTempFile("clone-cmp", ".bin", parent);
                }
                File rawTmp = rawTmpShared;
                File cmpTmp = cmpTmpShared;
                try {
                    CRC32 crc = new CRC32();
                    long usize = 0;
                    boolean needBytes = transform.wants(name);
                    if (needBytes && entry.size() > transformCap(name)) {
                        if (isEssentialTransform(name)) {
                            throw new IOException("entry \"" + name + "\" is too "
                                    + "large to process (" + entry.size()
                                    + " bytes, limit " + transformCap(name) + ")");
                        }
                        // Too large to transform safely: copy it
                        // untransformed and warn, rather than failing
                        // the whole clone over one huge XML/icon entry.
                        transform.transformSkippedTooLarge(name, entry.size());
                        needBytes = false;
                    }
                    try (InputStream in = entry.open();
                         OutputStream rawOut = new FileOutputStream(rawTmp)) {
                        if (needBytes) {
                            long cap = transformCap(name);
                            ByteArrayOutputStream all = new ByteArrayOutputStream();
                            int n;
                            boolean overflow = false;
                            while ((n = in.read(buffer)) > 0) {
                                if (!overflow && all.size() + n > cap) {
                                    if (isEssentialTransform(name)) {
                                        throw new IOException("entry \"" + name
                                                + "\" expands beyond the processing "
                                                + "limit (" + cap + " bytes)");
                                    }
                                    // Declared size lied: spool what we
                                    // buffered plus the rest to disk and
                                    // copy untransformed with a warning.
                                    overflow = true;
                                    transform.transformSkippedTooLarge(
                                            name, (long) all.size() + n);
                                    byte[] buffered = all.toByteArray();
                                    rawOut.write(buffered);
                                    crc.update(buffered);
                                    usize += buffered.length;
                                    all = null;
                                }
                                if (overflow) {
                                    rawOut.write(buffer, 0, n);
                                    crc.update(buffer, 0, n);
                                    usize += n;
                                } else {
                                    all.write(buffer, 0, n);
                                }
                            }
                            if (!overflow) {
                                byte[] original = all.toByteArray();
                                byte[] replacement =
                                        transform.transform(name, original);
                                byte[] bytes = replacement != null
                                        ? replacement : original;
                                rawOut.write(bytes);
                                crc.update(bytes);
                                usize = bytes.length;
                            }
                        } else {
                            int n;
                            while ((n = in.read(buffer)) > 0) {
                                rawOut.write(buffer, 0, n);
                                crc.update(buffer, 0, n);
                                usize += n;
                            }
                        }
                    }
                    long csize;
                    if (method == ZipEntry.DEFLATED) {
                        csize = deflate(rawTmp, cmpTmp);
                    } else {
                        csize = usize;
                    }
                    byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
                    String lowerName = name.toLowerCase(java.util.Locale.ROOT);
                    int align = (method == ZipEntry.STORED)
                            ? (lowerName.startsWith("lib/")
                                    && lowerName.endsWith(".so") ? 16384 : 4) : 1;
                    long localOffset = out.getFilePointer();
                    boolean zip64 = usize >= 0xffffffffL || csize >= 0xffffffffL
                            || localOffset >= 0xffffffffL;
                    // Extra fields: ZIP64 (if needed) then alignment pad.
                    int zip64Extra = zip64 ? 20 : 0; // id+size+usize+csize
                    int alignExtra = 0;
                    if (align > 1) {
                        long dataStart = localOffset + 30 + nameBytes.length + zip64Extra;
                        int pad = (int) ((align - (dataStart % align)) % align);
                        if (pad > 0) {
                            alignExtra = pad;
                            if (alignExtra < 4) alignExtra += align;
                        }
                    }
                    int extraLen = zip64Extra + alignExtra;
                    int[] dos = dosTimeDate(entry.time());
                    // Local file header
                    writeI32(out, 0x04034b50);
                    writeU16(out, zip64 ? 45 : 20); // version needed
                    writeU16(out, 0x0800);        // UTF-8 names
                    writeU16(out, method);
                    writeU16(out, dos[0]);        // mod time
                    writeU16(out, dos[1]);        // mod date
                    writeI32(out, (int) crc.getValue());
                    writeI32(out, zip64 ? -1 : (int) csize);
                    writeI32(out, zip64 ? -1 : (int) usize);
                    writeU16(out, nameBytes.length);
                    writeU16(out, extraLen);
                    out.write(nameBytes);
                    if (zip64) {
                        writeU16(out, 0x0001);    // ZIP64 extra
                        writeU16(out, 16);
                        writeI64(out, usize);
                        writeI64(out, csize);
                    }
                    if (alignExtra > 0) {
                        writeU16(out, 0xd935);    // alignment extra field
                        writeU16(out, alignExtra - 4);
                        for (int i = 0; i < alignExtra - 4; i++) out.write(0);
                    }
                    copyFile(method == ZipEntry.DEFLATED ? cmpTmp : rawTmp, out, buffer);

                    Central c = new Central();
                    c.name = name; c.method = method; c.crc = crc.getValue();
                    c.csize = csize; c.usize = usize; c.offset = localOffset;
                    c.dosTime = dos[0]; c.dosDate = dos[1]; c.zip64 = zip64;
                    centrals.add(c);
                } finally {
                    // Shared spool files are truncated by the next
                    // entry's FileOutputStream/deflate and deleted
                    // once after the loop (below).
                }
            }
            if (rawTmpShared != null) rawTmpShared.delete();
            if (cmpTmpShared != null) cmpTmpShared.delete();
            long cdOffset = out.getFilePointer();
            for (Central c : centrals) {
                byte[] nameBytes = c.name.getBytes(StandardCharsets.UTF_8);
                // Central ZIP64 extra carries only saturated fields,
                // in usize, csize, offset order.
                ByteArrayOutputStream z64 = new ByteArrayOutputStream();
                if (c.usize >= 0xffffffffL) Le.writeI64(z64, c.usize);
                if (c.csize >= 0xffffffffL) Le.writeI64(z64, c.csize);
                if (c.offset >= 0xffffffffL) Le.writeI64(z64, c.offset);
                byte[] z64Bytes = z64.toByteArray();
                writeI32(out, 0x02014b50);
                writeU16(out, c.zip64 || z64Bytes.length > 0 ? 45 : 20); // made by
                writeU16(out, c.zip64 || z64Bytes.length > 0 ? 45 : 20); // needed
                writeU16(out, 0x0800);
                writeU16(out, c.method);
                writeU16(out, c.dosTime);
                writeU16(out, c.dosDate);
                writeI32(out, (int) c.crc);
                writeI32(out, c.csize >= 0xffffffffL ? -1 : (int) c.csize);
                writeI32(out, c.usize >= 0xffffffffL ? -1 : (int) c.usize);
                writeU16(out, nameBytes.length);
                writeU16(out, z64Bytes.length > 0 ? z64Bytes.length + 4 : 0);
                writeU16(out, 0);             // comment
                writeU16(out, 0);             // disk
                writeU16(out, 0);             // internal attrs
                writeI32(out, 0);             // external attrs
                writeI32(out, c.offset >= 0xffffffffL ? -1 : (int) c.offset);
                out.write(nameBytes);
                if (z64Bytes.length > 0) {
                    writeU16(out, 0x0001);
                    writeU16(out, z64Bytes.length);
                    out.write(z64Bytes);
                }
            }
            long cdSize = out.getFilePointer() - cdOffset;
            writeEndOfCentralDirectory(out, centrals.size(), cdSize, cdOffset);
            return cdOffset;
        }
        } finally {
            // Spool cleanup on every path, including transform,
            // deflate and central-directory failures.
            if (rawTmpShared != null) rawTmpShared.delete();
            if (cmpTmpShared != null) cmpTmpShared.delete();
        }
    }

    /**
     * Write ZIP64 EOCD + locator (when counts/sizes/offsets exceed
     * classic limits) followed by the classic EOCD with saturated
     * fields. Shared with ApkSigner, which rewrites this section.
     */
    static boolean needsZip64Eocd(long count, long cdSize, long cdOffset) {
        return count >= 0xffff || cdSize >= 0xffffffffL || cdOffset >= 0xffffffffL;
    }

    static byte[] endOfCentralDirectory(long count, long cdSize, long cdOffset) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (needsZip64Eocd(count, cdSize, cdOffset)) {
            long zip64Offset = cdOffset + cdSize;
            // ZIP64 end of central directory record (56 bytes).
            Le.writeI32(out, 0x06064b50);
            Le.writeI64(out, 44);         // size of remainder
            Le.writeU16(out, 45);         // version made by
            Le.writeU16(out, 45);         // version needed
            Le.writeI32(out, 0);          // disk
            Le.writeI32(out, 0);          // CD disk
            Le.writeI64(out, count);      // entries on this disk
            Le.writeI64(out, count);      // total entries
            Le.writeI64(out, cdSize);
            Le.writeI64(out, cdOffset);
            // ZIP64 EOCD locator (20 bytes).
            Le.writeI32(out, 0x07064b50);
            Le.writeI32(out, 0);          // disk with ZIP64 EOCD
            Le.writeI64(out, zip64Offset);
            Le.writeI32(out, 1);          // total disks
        }
        // When a ZIP64 EOCD is present, saturate every classic field
        // (as apksigner does); readers must use the ZIP64 record.
        boolean zip64 = needsZip64Eocd(count, cdSize, cdOffset);
        Le.writeI32(out, 0x06054b50);
        Le.writeU16(out, 0);
        Le.writeU16(out, 0);
        Le.writeU16(out, zip64 || count >= 0xffff ? 0xffff : (int) count);
        Le.writeU16(out, zip64 || count >= 0xffff ? 0xffff : (int) count);
        Le.writeI32(out, zip64 || cdSize >= 0xffffffffL ? -1 : (int) cdSize);
        Le.writeI32(out, zip64 || cdOffset >= 0xffffffffL ? -1 : (int) cdOffset);
        Le.writeU16(out, 0);
        return out.toByteArray();
    }

    private static void writeEndOfCentralDirectory(RandomAccessFile out, long count,
                                                   long cdSize, long cdOffset)
            throws IOException {
        out.write(endOfCentralDirectory(count, cdSize, cdOffset));
    }

    /** DOS time/date pair; 1980-01-01 when unknown/out of range. */
    static int[] dosTimeDate(long epochMillis) {
        if (epochMillis <= 0) return new int[]{0, 0x21};
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(epochMillis);
        int year = cal.get(Calendar.YEAR);
        if (year < 1980) return new int[]{0, 0x21};
        if (year > 2107) year = 2107;
        int dosTime = (cal.get(Calendar.HOUR_OF_DAY) << 11)
                | (cal.get(Calendar.MINUTE) << 5)
                | (cal.get(Calendar.SECOND) / 2);
        int dosDate = ((year - 1980) << 9)
                | ((cal.get(Calendar.MONTH) + 1) << 5)
                | cal.get(Calendar.DAY_OF_MONTH);
        return new int[]{dosTime, dosDate};
    }

    private static long deflate(File raw, File cmp) throws IOException {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        byte[] inBuf = new byte[64 * 1024];
        byte[] outBuf = new byte[64 * 1024];
        long total = 0;
        try (RandomAccessFile in = new RandomAccessFile(raw, "r");
             OutputStream out = new FileOutputStream(cmp)) {
            int n;
            while ((n = in.read(inBuf)) > 0) {
                deflater.setInput(inBuf, 0, n);
                while (!deflater.needsInput()) {
                    int m = deflater.deflate(outBuf);
                    out.write(outBuf, 0, m);
                    total += m;
                }
            }
            deflater.finish();
            while (!deflater.finished()) {
                int m = deflater.deflate(outBuf);
                out.write(outBuf, 0, m);
                total += m;
            }
        } finally {
            deflater.end();
        }
        return total;
    }

    private static void copyFile(File src, RandomAccessFile out, byte[] buffer) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(src, "r")) {
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        }
    }

    private static void writeU16(RandomAccessFile out, int v) throws IOException {
        out.write(v & 0xff);
        out.write((v >> 8) & 0xff);
    }

    private static void writeI32(RandomAccessFile out, int v) throws IOException {
        out.write(v & 0xff);
        out.write((v >> 8) & 0xff);
        out.write((v >> 16) & 0xff);
        out.write((v >> 24) & 0xff);
    }

    private static void writeI64(RandomAccessFile out, long v) throws IOException {
        for (int i = 0; i < 8; i++) out.write((int) (v >> (8 * i)) & 0xff);
    }
}
