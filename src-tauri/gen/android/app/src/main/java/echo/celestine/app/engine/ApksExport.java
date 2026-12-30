package echo.celestine.app.engine;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Export one clone to Documents/EchoApp/Apps (0.27.12, user
 * request): a single-part clone exports as a plain .apk; a
 * base+split clone exports as ONE .apks bundle -- a ZIP of the
 * clone APK parts (base.apk + split_<name>.apk), the same
 * container shape EchoApp already reads back when picking an APK
 * (.apks/.xapk/.apkm expansion) and the shape common split
 * installers accept. Only the clone APK files go in: no app
 * data, no keystore, no secrets.
 *
 * Everything streams in fixed-size chunks; a 243 MB split clone
 * is never loaded into memory. Bundle entries are STORED (APKs
 * are already compressed), with the CRC computed in a streaming
 * first pass per part.
 */
public final class ApksExport {
    private ApksExport() {}

    public interface Progress {
        void onBytes(long done, long total);
    }

    private static final int BUFFER = 128 * 1024;

    /** Readable, filesystem-safe base name for the export file. */
    public static String safeBaseName(String name) {
        String s = name == null ? "" : name;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f || "\\/:*?\"<>|".indexOf(c) >= 0) {
                out.append(' ');
            } else {
                out.append(c);
            }
        }
        String cleaned = out.toString().replaceAll("\\s+", " ").trim();
        while (cleaned.startsWith(".") || cleaned.startsWith("-")) {
            cleaned = cleaned.substring(1).trim();
        }
        while (cleaned.endsWith(".") || cleaned.endsWith("-")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        if (cleaned.length() > 80) {
            cleaned = cleaned.substring(0, 80).trim();
        }
        return cleaned.isEmpty() ? "Clone" : cleaned;
    }

    /** 1 part -> .apk, base+split -> .apks (user correction). */
    public static String fileName(String cloneName, int parts) {
        return safeBaseName(cloneName) + (parts > 1 ? ".apks" : ".apk");
    }

    /** Bundle entry name for one part; splitName null/empty = base. */
    public static String entryName(String splitName, int index) {
        if (splitName == null || splitName.trim().isEmpty()) {
            return "base.apk";
        }
        String s = splitName.trim().toLowerCase(Locale.US)
                .replaceAll("[^a-z0-9._-]+", "_");
        while (s.startsWith(".") || s.startsWith("_")) s = s.substring(1);
        while (s.endsWith(".") || s.endsWith("_")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isEmpty()) s = "part" + index;
        return "split_" + s + ".apk";
    }

    public static long totalBytes(List<File> parts) {
        long total = 0;
        for (File f : parts) total += Math.max(0, f.length());
        return total;
    }

    /** Stream one APK file to out (single-part .apk export). */
    public static long copySingle(File part, OutputStream out,
                                  Progress progress) throws IOException {
        long total = Math.max(0, part.length());
        long done = copy(part, out, 0, total, progress);
        out.flush();
        return done;
    }

    /**
     * Stream a .apks bundle: one STORED entry per part, in the
     * given order (base first). Duplicate entry names are made
     * unique with a -2/-3 suffix instead of failing the export.
     */
    public static long writeBundle(List<File> parts,
                                   List<String> entryNames,
                                   OutputStream out,
                                   Progress progress) throws IOException {
        if (parts == null || parts.isEmpty()) {
            throw new IOException("No clone files to export.");
        }
        long total = totalBytes(parts);
        long done = 0;
        Set<String> used = new HashSet<>();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (int i = 0; i < parts.size(); i++) {
                File part = parts.get(i);
                String name = entryNames != null && i < entryNames.size()
                        && entryNames.get(i) != null
                        ? entryNames.get(i) : entryName(null, i);
                String unique = name;
                int suffix = 2;
                while (!used.add(unique.toLowerCase(Locale.US))) {
                    unique = name.substring(0, name.length() - 4)
                            + "-" + (suffix++) + ".apk";
                }
                ZipEntry entry = new ZipEntry(unique);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(part.length());
                entry.setCompressedSize(part.length());
                entry.setCrc(crcOf(part));
                entry.setTime(part.lastModified());
                zip.putNextEntry(entry);
                done = copy(part, zip, done, total, progress);
                zip.closeEntry();
            }
            zip.finish();
        }
        return done;
    }

    private static long crcOf(File file) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buffer = new byte[BUFFER];
        try (InputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buffer)) > 0) crc.update(buffer, 0, n);
        }
        return crc.getValue();
    }

    private static long copy(File file, OutputStream out, long done,
                             long total, Progress progress)
            throws IOException {
        byte[] buffer = new byte[BUFFER];
        try (InputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
                done += n;
                if (progress != null) progress.onBytes(done, total);
            }
        }
        return done;
    }
}
