package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Clone bundle export/import (stage 15): one ZIP holding the clone
 * records JSON plus the EchoApp-managed clone APK files, so clones can
 * move to another device with their installable files. This does NOT
 * include private app data of clones: Android does not let EchoApp
 * read another app's private storage without root or a debuggable
 * clone (see the bridge data-backup attempt). No signing key material
 * is included; export the signing key separately.
 *
 * Bundle layout:
 *   echoapp-bundle.json          records JSON (as supplied by the UI)
 *   clones/<package>/part0.apk   clone APK parts, in record order
 *   clones/<package>/part1.apk
 *
 * Import is defensive: streaming size caps (zip-bomb guard),
 * duplicate/colliding entries rejected, extraction into a temp
 * directory moved into place only on success, and existing clone
 * files are never overwritten silently.
 */
public final class CloneBundle {
    private CloneBundle() {}

    public static final String MANIFEST_NAME = "echoapp-bundle.json";
    /** Explicit per-part manifest: pkg/index/size/sha256/fingerprint. */
    public static final String PARTS_NAME = "echoapp-parts.json";
    static final int MAX_PART_INDEX = 63; // at most 64 parts (0..63)

    static final long MAX_MANIFEST_BYTES = 16L * 1024 * 1024;
    static final long MAX_PART_BYTES = 2L * 1024 * 1024 * 1024;
    static final long MAX_TOTAL_BYTES = 8L * 1024 * 1024 * 1024;
    static final int MAX_ENTRIES = 10000;

    public static final class Imported {
        public String recordsJson;
        /** package -> extracted APK paths, in numeric part order. */
        public final Map<String, List<String>> apkPaths = new LinkedHashMap<>();
        /** Non-fatal import notes (e.g. part numbering gaps). */
        public final List<String> warnings = new ArrayList<>();
        /** Known extra entries (rules / encrypted key / backup
         *  manifest) captured on import, name -> bytes (capped). */
        public final Map<String, byte[]> extraEntries = new LinkedHashMap<>();
        /** "pkg#index" -> signer fingerprint from the part manifest. */
        public final Map<String, String> partFingerprints = new LinkedHashMap<>();
        /** "pkg#index" -> manifest split name (absent = base). */
        public final Map<String, String> partSplitNames = new LinkedHashMap<>();
        /** package -> part indices marked incomplete at export. */
        public final Map<String, List<Integer>> incompleteParts =
                new LinkedHashMap<>();
    }

    /**
     * Write a bundle. apkFiles maps clone package -> APK part files
     * that exist on this device; missing files are skipped (parts are
     * renumbered without gaps) and counted in the return value.
     * Written via temp file + rename; the output may not be one of
     * the input APK files.
     */
    public static int write(File out, String recordsJson,
                            Map<String, List<File>> apkFiles) throws IOException {
        return write(out, recordsJson, apkFiles, null, null);
    }

    /**
     * As write(), with the signing-certificate fingerprint and
     * optional split names ("pkg#index" -> split name) recorded in
     * the explicit part manifest. Missing parts keep their original
     * index (a gap + incomplete marker), never renumbered: part
     * identity (base vs split) must not silently shift.
     */
    public static int write(File out, String recordsJson,
                            Map<String, List<File>> apkFiles,
                            String signerFingerprint,
                            Map<String, String> splitNames) throws IOException {
        return write(out, recordsJson, apkFiles, signerFingerprint,
                splitNames, null);
    }

    /** Per-part signer fingerprints ("pkg#index" -> fingerprint);
     *  falls back to the single fingerprint when absent. */
    public static int write(File out, String recordsJson,
                            Map<String, List<File>> apkFiles,
                            String signerFingerprint,
                            Map<String, String> splitNames,
                            Map<String, byte[]> extraEntries,
                            Map<String, String> partFingerprints)
            throws IOException {
        return writeInternal(out, recordsJson, apkFiles,
                signerFingerprint, splitNames, extraEntries,
                partFingerprints);
    }

    /** Full-backup write: extra named entries (rules JSON,
     *  password-encrypted signing key, backup manifest). Only
     *  allow-listed names, each capped, are accepted. */
    public static int write(File out, String recordsJson,
                            Map<String, List<File>> apkFiles,
                            String signerFingerprint,
                            Map<String, String> splitNames,
                            Map<String, byte[]> extraEntries) throws IOException {
        return writeInternal(out, recordsJson, apkFiles,
                signerFingerprint, splitNames, extraEntries, null);
    }

    private static int writeInternal(File out, String recordsJson,
                            Map<String, List<File>> apkFiles,
                            String signerFingerprint,
                            Map<String, String> splitNames,
                            Map<String, byte[]> extraEntries,
                            Map<String, String> partFingerprints)
            throws IOException {
        if (recordsJson == null) throw new IOException("bundle records are missing");
        validateRecordsJson(recordsJson);
        byte[] recordsBytes = recordsJson.getBytes(StandardCharsets.UTF_8);
        if (recordsBytes.length > MAX_MANIFEST_BYTES) {
            throw new IOException("bundle records file is too large");
        }
        String outCanonical = out.getCanonicalPath();
        if (apkFiles.size() > 500) {
            throw new IOException("bundle contains too many clone "
                    + "packages (maximum 500)");
        }
        Set<String> seenPackages = new HashSet<>();
        long totalInputBytes = recordsBytes.length;
        long entryCount = 2;
        for (Map.Entry<String, List<File>> e : apkFiles.entrySet()) {
            String pkg = e.getKey();
            if (pkg == null || pkg.isEmpty()) continue;
            // Reject names that would need sanitization instead of
            // silently renaming them into a possible collision with
            // another clone's folder (stage 17, S-9).
            if (!pkg.equals(sanitize(pkg)) || !isSafePackageDir(pkg)) {
                throw new IOException("unsafe clone package name in bundle: "
                        + pkg);
            }
            if (!seenPackages.add(pkg.toLowerCase(java.util.Locale.ROOT))) {
                throw new IOException("duplicate clone package in bundle: " + pkg);
            }
            if (e.getValue().size() > 64) {
                throw new IOException("too many APK parts for " + pkg
                        + " (maximum 64)");
            }
            for (File file : e.getValue()) {
                if (file != null && file.exists()) {
                    if (file.length() > MAX_PART_BYTES) {
                        throw new IOException("bundle part is too large: "
                                + file.getName());
                    }
                    totalInputBytes += file.length();
                    if (totalInputBytes > MAX_TOTAL_BYTES) {
                        throw new IOException("bundle exceeds the total "
                                + "size limit");
                    }
                    if (++entryCount > MAX_ENTRIES) {
                        throw new IOException("bundle has too many entries");
                    }
                }
            }
            for (File file : e.getValue()) {
                if (file != null && file.exists()
                        && file.getCanonicalPath().equals(outCanonical)) {
                    throw new IOException("bundle output must differ from "
                            + "the clone APK files it contains");
                }
            }
        }
        File parent = out.getAbsoluteFile().getParentFile();
        if (parent != null) parent.mkdirs();
        checkFreeSpace(parent, totalInputBytes, "exporting the bundle");
        File tmp = File.createTempFile("echoapp-bundle", ".zip", parent);
        int missing = 0;
        boolean done = false;
        try {
            // Hash while copying: the part manifest is written
            // LAST with the size/SHA-256 of the exact bytes shipped,
            // so a source file changing between a pre-hash and the
            // copy can no longer produce a mismatched manifest.
            // Import reads the manifest by name, order-independent.
            List<String> partEntries = new ArrayList<>();
            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(tmp))) {
                zip.putNextEntry(new ZipEntry(MANIFEST_NAME));
                zip.write(recordsBytes);
                zip.closeEntry();
                if (extraEntries != null) {
                    for (Map.Entry<String, byte[]> extra
                            : extraEntries.entrySet()) {
                        if (!isExtraEntryName(extra.getKey())
                                || extra.getValue() == null
                                || extra.getValue().length
                                        > MAX_MANIFEST_BYTES) {
                            throw new IOException("invalid full-backup "
                                    + "entry: " + extra.getKey());
                        }
                        zip.putNextEntry(new ZipEntry(extra.getKey()));
                        zip.write(extra.getValue());
                        zip.closeEntry();
                    }
                }
                byte[] buffer = new byte[64 * 1024];
                for (Map.Entry<String, List<File>> e : apkFiles.entrySet()) {
                    String pkg = e.getKey();
                    if (pkg == null || pkg.isEmpty()) continue;
                    for (int partIndex = 0;
                            partIndex < e.getValue().size(); partIndex++) {
                        File file = e.getValue().get(partIndex);
                        StringBuilder entry = new StringBuilder();
                        entry.append("{\"pkg\":\"").append(jsonEscape(pkg))
                                .append("\",\"index\":").append(partIndex);
                        String split = splitNames == null ? null
                                : splitNames.get(pkg + "#" + partIndex);
                        if (split != null) {
                            entry.append(",\"splitName\":\"")
                                    .append(jsonEscape(split)).append("\"");
                        }
                        String fp = partFingerprints == null ? null
                                : partFingerprints.get(pkg + "#" + partIndex);
                        // No fabricated fallback: when a per-part
                        // map is supplied, a missing entry means
                        // "signer unknown" and stays absent. The
                        // single fingerprint is used only by the
                        // legacy overload that asserts one signer
                        // for every part (partFingerprints == null).
                        if (partFingerprints == null
                                && (fp == null || fp.isEmpty())) {
                            fp = signerFingerprint;
                        }
                        if (fp != null && !fp.isEmpty()) {
                            fp = normalizeFingerprint(fp);
                            if (fp == null) {
                                throw new IOException("invalid signer "
                                        + "fingerprint for bundle part "
                                        + pkg + "#" + partIndex);
                            }
                        }
                        if (fp != null && !fp.isEmpty()) {
                            entry.append(",\"signerFingerprint\":\"")
                                    .append(jsonEscape(fp)).append("\"");
                        }
                        if (file == null || !file.exists()) {
                            missing++;
                            entry.append(",\"incomplete\":true}");
                            partEntries.add(entry.toString());
                            continue; // keep index: gap = incomplete
                        }
                        zip.putNextEntry(new ZipEntry(
                                "clones/" + pkg + "/part" + partIndex + ".apk"));
                        java.security.MessageDigest md;
                        try {
                            md = java.security.MessageDigest
                                    .getInstance("SHA-256");
                        } catch (java.security.NoSuchAlgorithmException ex) {
                            throw new IOException("SHA-256 unavailable", ex);
                        }
                        long shipped = 0;
                        try (InputStream in = new FileInputStream(file)) {
                            int n;
                            while ((n = in.read(buffer)) > 0) {
                                zip.write(buffer, 0, n);
                                md.update(buffer, 0, n);
                                shipped += n;
                                if (shipped > MAX_PART_BYTES) {
                                    throw new IOException("bundle part "
                                            + "is too large: "
                                            + file.getName());
                                }
                            }
                        }
                        zip.closeEntry();
                        StringBuilder sha = new StringBuilder();
                        for (byte b : md.digest()) {
                            sha.append(String.format("%02x", b));
                        }
                        entry.append(",\"size\":").append(shipped)
                                .append(",\"sha256\":\"").append(sha)
                                .append("\"}");
                        partEntries.add(entry.toString());
                    }
                }
                StringBuilder partsJson = new StringBuilder();
                partsJson.append("{\"format\":1,\"parts\":[");
                for (int i = 0; i < partEntries.size(); i++) {
                    if (i > 0) partsJson.append(',');
                    partsJson.append(partEntries.get(i));
                }
                partsJson.append("]}");
                byte[] partsBytes = partsJson.toString()
                        .getBytes(StandardCharsets.UTF_8);
                if (partsBytes.length > MAX_MANIFEST_BYTES) {
                    throw new IOException("bundle part manifest is too large");
                }
                zip.putNextEntry(new ZipEntry(PARTS_NAME));
                zip.write(partsBytes);
                zip.closeEntry();
            }
            moveIntoPlace(tmp, out);
            done = true;
        } finally {
            if (!done) tmp.delete();
        }
        return missing;
    }

    /**
     * Read a bundle, extracting clone APKs under destDir/<package>/.
     * Entry names are sanitized against zip-slip; duplicates and
     * sanitization collisions are rejected; extraction goes to a
     * temp directory first and is moved into place only when the
     * whole bundle validated, so a hostile or corrupt bundle leaves
     * existing clones untouched. Throws when the bundle manifest is
     * absent, caps are exceeded, or a destination already exists.
     */
    public static Imported read(File bundle, File destDir) throws IOException {
        destDir.mkdirs();
        String bundleCanonical = bundle.getCanonicalPath();
        String rootPath = destDir.getCanonicalPath();
        File tempRoot = Files.createTempDirectory(
                destDir.toPath(), ".echoapp-import-").toFile();
        boolean done = false;
        // Transactional move bookkeeping (stage 17, S-9): every file
        // moved into place and every directory created is recorded,
        // so a failure mid-move rolls the import back instead of
        // leaving a partial set of clone APKs behind.
        List<File> movedFiles = new ArrayList<>();
        List<File> createdDirs = new ArrayList<>();
        try {
            Imported imported = new Imported();
            // [pkg, partIndex, tempPath]
            List<Object[]> parts = new ArrayList<>();
            String partsManifestJson = null;
            Set<String> seenEntries = new HashSet<>();
            Set<String> seenDestinations = new HashSet<>();
            Set<String> seenPartIndices = new HashSet<>();
            Map<String, String> rawPackageByDir = new LinkedHashMap<>();
            long totalBytes = 0;
            int entryCount = 0;
            try (ZipFile zip = new ZipFile(bundle)) {
                ZipEntry manifest = zip.getEntry(MANIFEST_NAME);
                if (manifest == null) {
                    throw new IOException("not an EchoApp clone bundle "
                            + "(missing " + MANIFEST_NAME + ")");
                }
                try (InputStream in = zip.getInputStream(manifest)) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (baos.size() + n > MAX_MANIFEST_BYTES) {
                            throw new IOException("bundle records file is too large");
                        }
                        baos.write(buf, 0, n);
                    }
                    imported.recordsJson = new String(baos.toByteArray(),
                            StandardCharsets.UTF_8);
                }
                // Validate records BEFORE extracting anything: a
                // bundle with malformed records must not leave APK
                // files behind that then block a retry.
                validateRecordsJson(imported.recordsJson);
                ZipEntry partsEntry = zip.getEntry(PARTS_NAME);
                if (partsEntry != null) {
                    // Duplicate parts-manifest entries are ambiguous.
                    int partsCount = 0;
                    Enumeration<? extends ZipEntry> dupScan = zip.entries();
                    while (dupScan.hasMoreElements()) {
                        if (PARTS_NAME.equals(dupScan.nextElement().getName())) {
                            partsCount++;
                        }
                    }
                    if (partsCount > 1) {
                        throw new IOException("bundle contains duplicate "
                                + PARTS_NAME + " entries");
                    }
                    try (InputStream in = zip.getInputStream(partsEntry)) {
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (baos.size() + n > MAX_MANIFEST_BYTES) {
                                throw new IOException("bundle part "
                                        + "manifest is too large");
                            }
                            baos.write(buf, 0, n);
                        }
                        partsManifestJson = new String(baos.toByteArray(),
                                StandardCharsets.UTF_8);
                    }
                }
                // Free-space pre-check from declared entry sizes, so
                // an 8 GB bundle fails up front instead of filling
                // the disk during extraction.
                long declaredTotal = 0;
                Enumeration<? extends ZipEntry> sizeScan = zip.entries();
                while (sizeScan.hasMoreElements()) {
                    ZipEntry e = sizeScan.nextElement();
                    if (e.getSize() > 0) declaredTotal += e.getSize();
                }
                checkFreeSpace(destDir,
                        Math.min(declaredTotal, MAX_TOTAL_BYTES),
                        "importing the bundle");
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (++entryCount > MAX_ENTRIES) {
                        throw new IOException("bundle has too many entries");
                    }
                    String name = entry.getName();
                    String entryKey = java.text.Normalizer.normalize(
                            name, java.text.Normalizer.Form.NFC)
                            .toLowerCase(java.util.Locale.ROOT);
                    if (!seenEntries.add(entryKey)) {
                        throw new IOException("bundle contains a duplicate "
                                + "or case-duplicate entry: " + name);
                    }
                    if ((name.equalsIgnoreCase(MANIFEST_NAME)
                                && !name.equals(MANIFEST_NAME))
                            || (name.equalsIgnoreCase(PARTS_NAME)
                                && !name.equals(PARTS_NAME))
                            || (name.regionMatches(true, 0, "clones/", 0, 7)
                                && !name.startsWith("clones/"))) {
                        throw new IOException("bundle entry name differs "
                                + "only by case from a reserved name: "
                                + name);
                    }
                    if (entry.isDirectory()) continue;
                    if (!name.startsWith("clones/")) {
                        if (isExtraEntryName(name)) {
                            if (entry.getSize() > MAX_MANIFEST_BYTES) {
                                throw new IOException("bundle entry "
                                        + name + " is too large");
                            }
                            try (InputStream in = zip.getInputStream(entry)) {
                                ByteArrayOutputStream baos =
                                        new ByteArrayOutputStream();
                                byte[] buf = new byte[64 * 1024];
                                int n;
                                while ((n = in.read(buf)) > 0) {
                                    if (baos.size() + n
                                            > MAX_MANIFEST_BYTES) {
                                        throw new IOException("bundle "
                                                + "entry " + name
                                                + " expands beyond the limit");
                                    }
                                    baos.write(buf, 0, n);
                                }
                                imported.extraEntries.put(name,
                                        baos.toByteArray());
                            }
                        } else if (!name.equals(MANIFEST_NAME)
                                && !name.equals(PARTS_NAME)) {
                            imported.warnings.add("Ignored unexpected "
                                    + "bundle entry: " + name);
                        }
                        continue;
                    }
                    String[] segments = name.split("/");
                    if (segments.length != 3 || !segments[2].endsWith(".apk")) {
                        throw new IOException("bundle entry is not a clone "
                                + "APK part (clones/<package>/part<N>.apk): "
                                + name);
                    }
                    String rawPkg = segments[1];
                    String partName = segments[2];
                    // Reject names needing sanitization: two distinct
                    // raw packages must never sanitize into one folder
                    // and merge two clones' parts.
                    if (!rawPkg.equals(sanitize(rawPkg))
                            || !isSafePackageDir(rawPkg)
                            || !partName.equals(sanitize(partName))
                            || !partName.matches("part(0|[1-9][0-9]*)\\.apk")) {
                        throw new IOException("bundle entry has an unsafe "
                                + "name: " + name);
                    }
                    String previousRaw = rawPackageByDir.putIfAbsent(
                            rawPkg.toLowerCase(java.util.Locale.ROOT),
                            rawPkg);
                    if (previousRaw != null && !previousRaw.equals(rawPkg)) {
                        throw new IOException("bundle packages collide "
                                + "after sanitization: " + rawPkg);
                    }
                    String pkg = rawPkg;
                    if (!seenDestinations.add(pkg + "/" + partName)) {
                        throw new IOException("bundle entries collide after "
                                + "sanitization: " + pkg + "/" + partName);
                    }
                    int partIdx = partIndex(partName);
                    if (partIdx < 0 || partIdx > MAX_PART_INDEX) {
                        throw new IOException("bundle part index out of "
                                + "range: " + name);
                    }
                    if (!seenPartIndices.add(pkg + "#" + partIdx)) {
                        throw new IOException("bundle contains two parts "
                                + "with index " + partIdx + " for " + pkg);
                    }
                    if (entry.getSize() > MAX_PART_BYTES) {
                        throw new IOException("bundle part is too large: " + name);
                    }
                    File dir = new File(tempRoot, pkg);
                    dir.mkdirs();
                    File dest = new File(dir, partName);
                    // Zip-slip guard: dest must stay inside the temp root.
                    String destPath = dest.getCanonicalPath();
                    String tempPath = tempRoot.getCanonicalPath();
                    if (!destPath.startsWith(tempPath + File.separator)) {
                        throw new IOException("bundle entry escapes its "
                                + "destination: " + name);
                    }
                    long partBytes = 0;
                    try (InputStream in = zip.getInputStream(entry);
                         FileOutputStream out = new FileOutputStream(dest)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            partBytes += n;
                            totalBytes += n;
                            if (partBytes > MAX_PART_BYTES) {
                                throw new IOException("bundle part expands "
                                        + "beyond the limit: " + name);
                            }
                            if (totalBytes > MAX_TOTAL_BYTES) {
                                throw new IOException("bundle expands beyond "
                                        + "the total import limit");
                            }
                            out.write(buf, 0, n);
                        }
                    }
                    parts.add(new Object[]{pkg, partIdx, partName});
                }
            }
            // Numeric part order (part2 before part10), grouped by package.
            parts.sort((a, b) -> {
                int byPkg = ((String) a[0]).compareTo((String) b[0]);
                if (byPkg != 0) return byPkg;
                int byIndex = Integer.compare((Integer) a[1], (Integer) b[1]);
                return byIndex != 0 ? byIndex
                        : ((String) a[2]).compareTo((String) b[2]);
            });
            // Records-vs-parts cross-check: parts for a package with
            // no record, and records with no parts, are surfaced --
            // never silently merged into another clone.
            java.util.Set<String> recordPkgs =
                    recordPackages(imported.recordsJson);
            java.util.Set<String> partPkgs = new HashSet<>();
            for (Object[] part : parts) partPkgs.add((String) part[0]);
            for (String pkg : partPkgs) {
                if (!recordPkgs.contains(pkg)) {
                    imported.warnings.add("Bundle contains APK parts for "
                            + pkg + " but no clone record for it; the "
                            + "parts were imported but may not appear "
                            + "in the Cloned list.");
                }
            }
            for (String pkg : recordPkgs) {
                if (!partPkgs.contains(pkg)) {
                    imported.warnings.add("Clone record " + pkg
                            + " has no APK parts in this bundle "
                            + "(incomplete); it can be rebuilt from the "
                            + "original app if still installed.");
                }
            }
            // Explicit part-manifest verification: every listed
            // present part must exist with matching size + SHA-256,
            // every extracted part must be listed, incomplete parts
            // must be absent (gap preserved, not renumbered).
            if (partsManifestJson != null) {
                verifyPartsManifest(partsManifestJson, parts, tempRoot,
                        imported);
            }
            // Refuse to overwrite existing clone files, and validate
            // every destination BEFORE moving any file.
            Set<String> packages = new HashSet<>();
            for (Object[] part : parts) packages.add((String) part[0]);
            for (String pkg : packages) {
                File finalDir = new File(destDir, pkg);
                if (finalDir.exists()) {
                    File[] existing = finalDir.listFiles();
                    if (existing != null && existing.length > 0) {
                        throw new IOException("clone files for " + pkg
                                + " already exist; delete the existing "
                                + "clone before importing this bundle");
                    }
                }
                String finalPath = finalDir.getCanonicalPath();
                if (!finalPath.startsWith(rootPath + File.separator)) {
                    throw new IOException("unsafe bundle package name: " + pkg);
                }
            }
            for (Object[] part : parts) {
                File to = new File(new File(destDir, (String) part[0]),
                        (String) part[2]);
                if (to.getCanonicalPath().equals(bundleCanonical)) {
                    throw new IOException("bundle import would overwrite "
                            + "the bundle file itself");
                }
                if (to.exists()) {
                    throw new IOException("clone file already exists: "
                            + to.getName() + " for " + part[0]);
                }
            }
            // Move validated parts into place, recording each move
            // for rollback on failure.
            Map<String, List<Integer>> indicesByPkg = new LinkedHashMap<>();
            Map<String, java.util.TreeMap<Integer, String>> pathsByPkg =
                    new LinkedHashMap<>();
            for (Object[] part : parts) {
                String pkg = (String) part[0];
                String partName = (String) part[2];
                File from = new File(new File(tempRoot, pkg), partName);
                File finalDir = new File(destDir, pkg);
                if (!finalDir.exists()) {
                    finalDir.mkdirs();
                    createdDirs.add(finalDir);
                }
                File to = new File(finalDir, partName);
                movedFiles.add(to);
                moveIntoPlace(from, to);
                pathsByPkg.computeIfAbsent(pkg,
                                k -> new java.util.TreeMap<>())
                        .put((Integer) part[1], to.getAbsolutePath());
                indicesByPkg.computeIfAbsent(pkg, k -> new ArrayList<>())
                        .add((Integer) part[1]);
            }
            // Preserve missing-part placeholders ("") at their
            // original indices, including trailing incomplete parts
            // from the manifest, so split counts and incomplete
            // state survive import instead of parts renumbering.
            java.util.Set<String> allPkgs = new java.util.LinkedHashSet<>();
            allPkgs.addAll(pathsByPkg.keySet());
            allPkgs.addAll(imported.incompleteParts.keySet());
            for (String pkg : allPkgs) {
                java.util.TreeMap<Integer, String> byIndex =
                        pathsByPkg.get(pkg);
                int max = byIndex == null || byIndex.isEmpty()
                        ? -1 : byIndex.lastKey();
                List<Integer> incomplete =
                        imported.incompleteParts.get(pkg);
                if (incomplete != null) {
                    for (int idx : incomplete) max = Math.max(max, idx);
                }
                List<String> ordered = new ArrayList<>();
                boolean gap = false;
                for (int i = 0; i <= max; i++) {
                    String path = byIndex == null ? null : byIndex.get(i);
                    if (path == null) gap = true;
                    ordered.add(path == null ? "" : path);
                }
                imported.apkPaths.put(pkg, ordered);
                if (gap) {
                    imported.warnings.add("Clone " + pkg
                            + " is incomplete: missing part(s) kept as "
                            + "placeholders at their original indices; "
                            + "rebuild it from the original app.");
                }
            }
            done = true;
            return imported;
        } finally {
            deleteRecursively(tempRoot);
            if (!done) {
                // Roll back partial moves: delete files this import
                // created and directories it created (when empty),
                // so a failed import leaves destDir as it was and a
                // retry is not blocked by orphan APKs.
                for (File moved : movedFiles) {
                    try { Files.deleteIfExists(moved.toPath()); }
                    catch (IOException ignored) {}
                }
                for (int i = createdDirs.size() - 1; i >= 0; i--) {
                    File dir = createdDirs.get(i);
                    File[] left = dir.listFiles();
                    if (left == null || left.length == 0) dir.delete();
                }
            }
        }
    }

    private static void verifyPartsManifest(String json,
            List<Object[]> parts, File tempRoot, Imported imported)
            throws IOException {
        Object parsed;
        try {
            parsed = new JsonParser(json).parse();
        } catch (IllegalArgumentException e) {
            throw new IOException("bundle part manifest is not valid "
                    + "JSON: " + e.getMessage(), e);
        }
        if (!(parsed instanceof Map)
                || !(((Map<?, ?>) parsed).get("parts") instanceof List)) {
            throw new IOException("bundle part manifest has no parts array");
        }
        Map<?, ?> top = (Map<?, ?>) parsed;
        for (Object k : top.keySet()) {
            if (!"format".equals(k) && !"parts".equals(k)) {
                throw new IOException("bundle part manifest has an "
                        + "unknown field: " + k);
            }
        }
        Object format = top.get("format");
        if (!(format instanceof Double)
                || ((Double) format) != 1.0
                || Double.doubleToRawLongBits((Double) format) < 0) {
            throw new IOException("unsupported bundle part manifest "
                    + "format: " + format);
        }
        List<?> listed = (List<?>) ((Map<?, ?>) parsed).get("parts");
        if (listed.size() > 10000) {
            throw new IOException("bundle part manifest lists too many parts");
        }
        java.util.Set<String> listedKeys = new HashSet<>();
        java.util.Set<String> actualKeys = new HashSet<>();
        Map<String, String> pkgCase = new LinkedHashMap<>();
        for (Object[] part : parts) {
            actualKeys.add((part[0] + "#" + part[1])
                    .toLowerCase(java.util.Locale.ROOT));
            String known = pkgCase.putIfAbsent(
                    ((String) part[0]).toLowerCase(java.util.Locale.ROOT),
                    (String) part[0]);
            if (known != null && !known.equals(part[0])) {
                throw new IOException("bundle contains case-variant "
                        + "clone packages: " + known + " / " + part[0]);
            }
        }
        for (Object item : listed) {
            if (!(item instanceof Map)) {
                throw new IOException("bundle part manifest entry is "
                        + "not an object");
            }
            Map<?, ?> m = (Map<?, ?>) item;
            for (Object k : m.keySet()) {
                if (!"pkg".equals(k) && !"index".equals(k)
                        && !"splitName".equals(k)
                        && !"signerFingerprint".equals(k)
                        && !"incomplete".equals(k) && !"size".equals(k)
                        && !"sha256".equals(k)) {
                    throw new IOException("bundle part manifest entry "
                            + "has an unknown field: " + k);
                }
            }
            Object pkg = m.get("pkg");
            Object index = m.get("index");
            if (!(pkg instanceof String) || !(index instanceof Double)
                    || ((Double) index) != Math.floor((Double) index)
                    || ((Double) index) < 0
                    || Double.doubleToRawLongBits((Double) index) < 0
                    || ((Double) index) > MAX_PART_INDEX) {
                throw new IOException("bundle part manifest entry has "
                        + "an invalid package or part index");
            }
            if (!isSafePackageDir((String) pkg)
                    || !((String) pkg).equals(sanitize((String) pkg))) {
                throw new IOException("bundle part manifest entry has "
                        + "an unsafe package: " + pkg);
            }
            Object splitName = m.get("splitName");
            if (splitName != null && (!(splitName instanceof String)
                    || ((String) splitName).isEmpty()
                    || ((String) splitName).length() > 128)) {
                throw new IOException("bundle part manifest entry has "
                        + "an invalid splitName");
            }
            Object fpValue = m.get("signerFingerprint");
            if (fpValue != null && (!(fpValue instanceof String)
                    || !((String) fpValue).matches(
                            "([0-9A-Fa-f]{2}:){31}[0-9A-Fa-f]{2}"
                                    + "|[0-9A-Fa-f]{64}"))) {
                throw new IOException("bundle part manifest entry has "
                        + "an invalid signerFingerprint");
            }
            if (m.containsKey("incomplete")
                    && !(m.get("incomplete") instanceof Boolean)) {
                throw new IOException("bundle part manifest entry has "
                        + "a non-boolean incomplete flag");
            }
            int idx = ((Double) index).intValue();
            String knownPkg = pkgCase.putIfAbsent(
                    ((String) pkg).toLowerCase(java.util.Locale.ROOT),
                    (String) pkg);
            if (knownPkg != null && !knownPkg.equals(pkg)) {
                throw new IOException("bundle part manifest package "
                        + pkg + " differs only by case from " + knownPkg);
            }
            String key = pkg + "#" + idx;
            if (!listedKeys.add(key.toLowerCase(java.util.Locale.ROOT))) {
                throw new IOException("bundle part manifest lists part "
                        + key + " twice");
            }
            boolean incomplete = Boolean.TRUE.equals(m.get("incomplete"));
            if (fpValue instanceof String) {
                imported.partFingerprints.put(key,
                        normalizeFingerprint((String) fpValue));
            }
            if (splitName instanceof String) {
                imported.partSplitNames.put(key, (String) splitName);
            }
            if (incomplete) {
                if (m.containsKey("size") || m.containsKey("sha256")) {
                    throw new IOException("incomplete bundle part " + key
                            + " must not carry size/sha256");
                }
                imported.incompleteParts
                        .computeIfAbsent((String) pkg,
                                k -> new ArrayList<>()).add(idx);
                if (actualKeys.contains(key.toLowerCase(java.util.Locale.ROOT))) {
                    throw new IOException("bundle part " + key
                            + " is marked incomplete but present");
                }
                imported.warnings.add("Clone " + pkg + " part " + idx
                        + " was missing at export (incomplete bundle); "
                        + "the clone may not install until rebuilt.");
                continue;
            }
            if (!actualKeys.contains(key.toLowerCase(java.util.Locale.ROOT))) {
                throw new IOException("bundle is missing part " + key
                        + " listed in its part manifest");
            }
            File extracted = new File(new File(tempRoot, (String) pkg),
                    "part" + idx + ".apk");
            Object size = m.get("size");
            if (!(size instanceof Double)
                    || ((Double) size) != Math.floor((Double) size)
                    || ((Double) size) < 0
                    || Double.doubleToRawLongBits((Double) size) < 0
                    || ((Double) size) > MAX_PART_BYTES) {
                throw new IOException("bundle part " + key
                        + " has an invalid size in its part manifest");
            }
            if (((Double) size).longValue() != extracted.length()) {
                throw new IOException("bundle part " + key
                        + " size does not match its part manifest");
            }
            Object sha = m.get("sha256");
            if (!(sha instanceof String)
                    || !((String) sha).matches("[0-9A-Fa-f]{64}")) {
                throw new IOException("bundle part " + key
                        + " has an invalid SHA-256 in its part manifest");
            }
            if (!((String) sha).equalsIgnoreCase(sha256Hex(extracted))) {
                throw new IOException("bundle part " + key
                        + " SHA-256 does not match its part manifest; "
                        + "the bundle is corrupt or was modified");
            }
        }
        for (String key : actualKeys) {
            if (!listedKeys.contains(
                    key.toLowerCase(java.util.Locale.ROOT))) {
                throw new IOException("bundle contains part " + key
                        + " not listed in its part manifest");
            }
        }
    }

    static boolean isExtraEntryName(String name) {
        return "echoapp-rules.json".equals(name)
                || "echoapp-signing-key.p12".equals(name)
                || "echoapp-backup-manifest.json".equals(name);
    }

    /** Package directory name that is safe without sanitization. */
    private static boolean isSafePackageDir(String pkg) {
        return pkg != null && !pkg.isEmpty()
                && !pkg.startsWith(".") && !pkg.endsWith(".")
                && !pkg.contains("..")
                && pkg.matches("[A-Za-z0-9._-]+");
    }

    private static void checkFreeSpace(File dir, long neededBytes,
                                       String what) throws IOException {
        if (dir == null || neededBytes <= 0) return;
        long usable = dir.getUsableSpace();
        // getUsableSpace returns 0 when it cannot be determined;
        // only fail when we positively know space is insufficient.
        if (usable > 0 && usable < neededBytes) {
            throw new IOException("not enough free space for " + what
                    + ": need about " + neededBytes + " bytes, only "
                    + usable + " available");
        }
    }

    /**
     * Validate bundle records JSON in the engine (stage 17, S-9):
     * well-formed JSON, top-level array of records or an object with
     * a "records" array, at most 500 records, each record an object
     * with a valid package name and no duplicate packages. The UI
     * still does its own stricter sanitization; this stops a
     * malformed bundle before any APK file is extracted.
     */
    private static String jsonEscape(String v) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.toString();
    }

    /** Normalize a SHA-256 fingerprint to plain lowercase hex;
     *  accepts colon-separated or plain hex, any case. Null if
     *  not a 32-byte hex fingerprint. */
    public static String normalizeFingerprint(String fp) {
        if (fp == null) return null;
        String plain = fp.trim().replace(":", "")
                .toLowerCase(java.util.Locale.ROOT);
        return plain.matches("[0-9a-f]{64}") ? plain : null;
    }

    static String sha256Hex(File file) throws IOException {
        try {
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(file)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    /** Packages named by records JSON (validated), for cross-checks. */
    static java.util.Set<String> recordPackages(String recordsJson)
            throws IOException {
        Object parsed;
        try {
            parsed = new JsonParser(recordsJson).parse();
        } catch (IllegalArgumentException e) {
            throw new IOException("bundle records are not valid JSON: "
                    + e.getMessage(), e);
        }
        List<?> records;
        if (parsed instanceof List) records = (List<?>) parsed;
        else if (parsed instanceof Map
                && ((Map<?, ?>) parsed).get("records") instanceof List) {
            records = (List<?>) ((Map<?, ?>) parsed).get("records");
        } else {
            throw new IOException("bundle records JSON has no records array");
        }
        java.util.Set<String> pkgs = new java.util.LinkedHashSet<>();
        for (Object r : records) {
            if (r instanceof Map
                    && ((Map<?, ?>) r).get("pkg") instanceof String) {
                pkgs.add((String) ((Map<?, ?>) r).get("pkg"));
            }
        }
        return pkgs;
    }

    static void validateRecordsJson(String recordsJson) throws IOException {
        Object parsed;
        try {
            parsed = new JsonParser(recordsJson).parse();
        } catch (IllegalArgumentException e) {
            throw new IOException("bundle records are not valid JSON: "
                    + e.getMessage(), e);
        }
        List<?> records;
        if (parsed instanceof List) {
            records = (List<?>) parsed;
        } else if (parsed instanceof Map) {
            Object value = ((Map<?, ?>) parsed).get("records");
            if (!(value instanceof List)) {
                throw new IOException("bundle records JSON has no "
                        + "\"records\" array");
            }
            records = (List<?>) value;
        } else {
            throw new IOException("bundle records JSON is not a records "
                    + "object or array");
        }
        if (records.size() > 500) {
            throw new IOException("bundle contains too many clone records ("
                    + records.size() + ", maximum 500)");
        }
        Set<String> seen = new HashSet<>();
        for (Object record : records) {
            if (!(record instanceof Map)) {
                throw new IOException("bundle record is not an object");
            }
            Object pkg = ((Map<?, ?>) record).get("pkg");
            if (!(pkg instanceof String)
                    || ((String) pkg).length() > 255
                    || !((String) pkg).matches(
                            "[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")) {
                throw new IOException("bundle record has an invalid "
                        + "package name: " + pkg);
            }
            if (!seen.add(((String) pkg)
                    .toLowerCase(java.util.Locale.ROOT))) {
                throw new IOException("bundle contains duplicate clone "
                        + "records for " + pkg);
            }
            Object name = ((Map<?, ?>) record).get("name");
            if (name != null && (!(name instanceof String)
                    || ((String) name).length() > 200)) {
                throw new IOException("bundle record for " + pkg
                        + " has an invalid name");
            }
        }
    }

    /**
     * Minimal JSON parser for records validation (no JSON library
     * in the pure-Java engine). Produces Map/List/String/Double/
     * Boolean/null; depth-capped so hostile nesting cannot overflow
     * the stack.
     */
    private static final class JsonParser {
        private final String text;
        private int pos;
        private int nodes;
        JsonParser(String text) { this.text = text == null ? "" : text; }

        Object parse() {
            Object value = value(0);
            skipWhitespace();
            if (pos != text.length()) fail("trailing characters");
            return value;
        }

        private void fail(String message) {
            throw new IllegalArgumentException(message + " at " + pos);
        }

        private void skipWhitespace() {
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        private Object value(int depth) {
            if (++nodes > 200000) fail("JSON has too many elements");
            if (depth > 100) fail("JSON nested too deeply");
            skipWhitespace();
            if (pos >= text.length()) fail("unexpected end of JSON");
            char c = text.charAt(pos);
            switch (c) {
                case '{': return object(depth);
                case '[': return array(depth);
                case '"': return string(2000000);
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return null;
                default: return number();
            }
        }

        private void expect(String literal) {
            if (!text.startsWith(literal, pos)) fail("invalid literal");
            pos += literal.length();
        }

        private Map<String, Object> object(int depth) {
            Map<String, Object> out = new LinkedHashMap<>();
            pos++; // {
            skipWhitespace();
            if (pos < text.length() && text.charAt(pos) == '}') {
                pos++;
                return out;
            }
            while (true) {
                skipWhitespace();
                if (pos >= text.length() || text.charAt(pos) != '"') {
                    fail("expected object key");
                }
                if (out.size() >= 10000) {
                    fail("JSON object has too many keys");
                }
                String key = string(1000);
                if (out.containsKey(key)) {
                    fail("duplicate JSON object key \"" + key + "\"");
                }
                skipWhitespace();
                if (pos >= text.length() || text.charAt(pos) != ':') {
                    fail("expected ':' in object");
                }
                pos++;
                Object val = value(depth + 1);
                out.put(key, val);
                skipWhitespace();
                if (pos >= text.length()) fail("unterminated object");
                char c = text.charAt(pos++);
                if (c == '}') return out;
                if (c != ',') fail("expected ',' or '}' in object");
            }
        }

        private List<Object> array(int depth) {
            List<Object> out = new ArrayList<>();
            pos++; // [
            skipWhitespace();
            if (pos < text.length() && text.charAt(pos) == ']') {
                pos++;
                return out;
            }
            while (true) {
                if (out.size() >= 10000) {
                    fail("JSON array has too many elements");
                }
                out.add(value(depth + 1));
                skipWhitespace();
                if (pos >= text.length()) fail("unterminated array");
                char c = text.charAt(pos++);
                if (c == ']') return out;
                if (c != ',') fail("expected ',' or ']' in array");
            }
        }

        private String string(int maxLength) {
            StringBuilder sb = new StringBuilder();
            pos++; // opening quote
            while (pos < text.length()) {
                if (sb.length() > maxLength) fail("JSON string too long");
                char c = text.charAt(pos++);
                if (c == '"') {
                    if (sb.length() > maxLength) {
                        fail("JSON string too long");
                    }
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= text.length()) break;
                    char esc = text.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u': {
                            if (pos + 4 > text.length()) {
                                fail("bad unicode escape");
                            }
                            int unit;
                            try {
                                unit = Integer.parseInt(
                                        text.substring(pos, pos + 4), 16);
                            } catch (NumberFormatException e) {
                                fail("bad unicode escape");
                                unit = 0;
                            }
                            pos += 4;
                            if (Character.isHighSurrogate((char) unit)) {
                                // Must be followed by a low escape.
                                if (pos + 6 > text.length()
                                        || text.charAt(pos) != '\\'
                                        || text.charAt(pos + 1) != 'u') {
                                    fail("lone surrogate in JSON string");
                                }
                                int low;
                                try {
                                    low = Integer.parseInt(
                                            text.substring(pos + 2, pos + 6), 16);
                                } catch (NumberFormatException e) {
                                    fail("bad unicode escape");
                                    low = 0;
                                }
                                if (!Character.isLowSurrogate((char) low)) {
                                    fail("lone surrogate in JSON string");
                                }
                                sb.append((char) unit).append((char) low);
                                pos += 6;
                            } else if (Character.isLowSurrogate((char) unit)) {
                                fail("lone surrogate in JSON string");
                            } else {
                                sb.append((char) unit);
                            }
                            break;
                        }
                        default: fail("bad escape character");
                    }
                } else if (c < 0x20) {
                    fail("control character in string");
                } else if (Character.isHighSurrogate(c)) {
                    if (pos >= text.length()
                            || !Character.isLowSurrogate(text.charAt(pos))) {
                        fail("lone surrogate in JSON string");
                    }
                    sb.append(c).append(text.charAt(pos++));
                } else if (Character.isLowSurrogate(c)) {
                    fail("lone surrogate in JSON string");
                } else {
                    sb.append(c);
                }
            }
            fail("unterminated string");
            return null;
        }

        private Double number() {
            // Strict JSON number grammar: -?(0|[1-9][0-9]*)
            // (\.[0-9]+)?([eE][+-]?[0-9]+)? -- no leading zeros,
            // bare '.', '+', '1e', hex, NaN or Infinity.
            int start = pos;
            if (pos < text.length() && text.charAt(pos) == '-') pos++;
            if (pos >= text.length()) fail("invalid JSON number");
            char c = text.charAt(pos);
            if (c == '0') {
                pos++;
            } else if (c >= '1' && c <= '9') {
                while (pos < text.length()
                        && Character.isDigit(text.charAt(pos))) pos++;
            } else {
                fail("invalid JSON number");
            }
            if (pos < text.length() && text.charAt(pos) == '.') {
                pos++;
                if (pos >= text.length()
                        || !Character.isDigit(text.charAt(pos))) {
                    fail("invalid JSON number fraction");
                }
                while (pos < text.length()
                        && Character.isDigit(text.charAt(pos))) pos++;
            }
            if (pos < text.length()
                    && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
                pos++;
                if (pos < text.length()
                        && (text.charAt(pos) == '+'
                                || text.charAt(pos) == '-')) pos++;
                if (pos >= text.length()
                        || !Character.isDigit(text.charAt(pos))) {
                    fail("invalid JSON number exponent");
                }
                while (pos < text.length()
                        && Character.isDigit(text.charAt(pos))) pos++;
            }
            String lexeme = text.substring(start, pos);
            if (lexeme.startsWith("-")
                    && Double.parseDouble(lexeme) == 0.0) {
                fail("negative zero is not accepted");
            }
            try {
                Double v = Double.valueOf(lexeme);
                if (v.isNaN() || v.isInfinite()) {
                    fail("JSON number out of range");
                }
                return v;
            } catch (NumberFormatException e) {
                fail("invalid JSON number");
                return null;
            }
        }
    }

    /** Numeric index from "part<N>.apk"; Integer.MAX_VALUE if absent. */
    private static int partIndex(String partName) {
        String base = partName;
        if (base.endsWith(".apk")) base = base.substring(0, base.length() - 4);
        if (base.startsWith("part")) {
            try {
                return Integer.parseInt(base.substring(4));
            } catch (NumberFormatException ignored) {
                return Integer.MAX_VALUE;
            }
        }
        return Integer.MAX_VALUE;
    }

    private static void moveIntoPlace(File from, File to) throws IOException {
        try {
            Files.move(from.toPath(), to.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            // Fall back to copy + delete (different filesystems).
            try (InputStream in = new FileInputStream(from);
                 FileOutputStream out = new FileOutputStream(to)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            from.delete();
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    private static String sanitize(String name) {
        if (name == null) return "";
        String cleaned = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (cleaned.equals(".") || cleaned.equals("..")) return "";
        return cleaned;
    }
}
