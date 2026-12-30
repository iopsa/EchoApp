import echo.celestine.app.engine.ApksExport;
import echo.celestine.app.engine.CloneEngine;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Stage 36 (0.27.12): Export app -- one clone to
 *  Documents/EchoApp/Apps. Single part exports as .apk,
 *  base+split as one .apks bundle EchoApp can read back.
 *  args: baseApk splitApk outDir */
public class TestStage36 {
    static int n = 0;
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        n++; System.out.println("OK: " + msg);
    }

    public static void main(String[] args) throws Exception {
        File base = new File(args[0]);
        File split = new File(args[1]);
        File outDir = new File(args[2]);
        outDir.mkdirs();

        // File naming: extension follows part count (user rule).
        check(ApksExport.fileName("Twitard", 6).equals("Twitard.apks"),
                "split clone exports as .apks");
        check(ApksExport.fileName("MX Player Proto", 1)
                        .equals("MX Player Proto.apk"),
                "single-part clone exports as .apk");
        check(ApksExport.fileName("a/b:c*d?e\"f<g>h|i\\j", 1)
                        .equals("a b c d e f g h i j.apk"),
                "unsafe characters become spaces");
        check(ApksExport.fileName("  ..hidden..  ", 2)
                        .equals("hidden.apks"),
                "leading/trailing dots trimmed");
        check(ApksExport.fileName("", 1).equals("Clone.apk"),
                "empty name falls back to Clone");
        check(ApksExport.fileName(null, 3).equals("Clone.apks"),
                "null name falls back to Clone");
        check(ApksExport.entryName(null, 0).equals("base.apk"),
                "base entry name");
        check(ApksExport.entryName("config.xxhdpi", 5)
                        .equals("split_config.xxhdpi.apk"),
                "split entry name keeps split name");

        // Single-part export: byte-identical copy, streamed.
        File single = new File(outDir, "MX Player Proto.apk");
        long[] progress = {0, 0};
        try (FileOutputStream out = new FileOutputStream(single)) {
            long written = ApksExport.copySingle(base, out,
                    (done, total) -> {
                        progress[0] = done; progress[1] = total;
                    });
            check(written == base.length(), "single copy byte count");
        }
        check(Arrays.equals(Files.readAllBytes(single.toPath()),
                        Files.readAllBytes(base.toPath())),
                "single .apk is byte-identical to the clone file");
        check(progress[0] == base.length()
                        && progress[1] == base.length(),
                "single copy reports full progress");

        // Split bundle: base + split entries, readable back.
        CloneEngine.Metadata splitMeta =
                CloneEngine.readMetadata(split);
        List<File> parts = Arrays.asList(base, split);
        List<String> entries = Arrays.asList(
                ApksExport.entryName(null, 0),
                ApksExport.entryName(splitMeta.splitName, 1));
        File bundle = new File(outDir, "Twitard.apks");
        try (FileOutputStream out = new FileOutputStream(bundle)) {
            ApksExport.writeBundle(parts, entries, out, null);
        }
        List<String> names = new ArrayList<>();
        try (ZipFile zip = new ZipFile(bundle)) {
            check(zip.getEntry("AndroidManifest.xml") == null,
                    "bundle is a container, not an APK itself");
            java.util.Enumeration<? extends ZipEntry> e = zip.entries();
            while (e.hasMoreElements()) names.add(e.nextElement().getName());
            check(names.size() == 2, "bundle holds both parts");
            check(names.get(0).equals("base.apk"),
                    "bundle base entry first");
            // Round-trip: extract like the .apks import path and
            // read each part's manifest identity back.
            for (int i = 0; i < names.size(); i++) {
                File extracted = new File(outDir, "roundtrip" + i + ".apk");
                try (InputStream in = zip.getInputStream(
                        zip.getEntry(names.get(i)));
                     FileOutputStream out =
                             new FileOutputStream(extracted)) {
                    in.transferTo(out);
                }
                CloneEngine.Metadata m =
                        CloneEngine.readMetadata(extracted);
                CloneEngine.Metadata want =
                        CloneEngine.readMetadata(parts.get(i));
                check(want.packageName.equals(m.packageName)
                                && java.util.Objects.equals(
                                        want.splitName, m.splitName),
                        "round-trip part " + i + " identity preserved");
                check(Arrays.equals(Files.readAllBytes(extracted.toPath()),
                                Files.readAllBytes(parts.get(i).toPath())),
                        "round-trip part " + i + " byte-identical");
            }
        }

        // Overwrite: writing the same export again replaces it.
        long firstSize = bundle.length();
        try (FileOutputStream out = new FileOutputStream(bundle)) {
            ApksExport.writeBundle(parts, entries, out, null);
        }
        check(bundle.length() == firstSize,
                "re-export overwrites with the same bundle");

        // Duplicate entry names are made unique, not fatal.
        File dup = new File(outDir, "dup.apks");
        try (FileOutputStream out = new FileOutputStream(dup)) {
            ApksExport.writeBundle(parts,
                    Arrays.asList("base.apk", "base.apk"), out, null);
        }
        try (ZipFile zip = new ZipFile(dup)) {
            check(zip.getEntry("base.apk") != null
                            && zip.getEntry("base-2.apk") != null,
                    "duplicate entries deduped");
        }

        System.out.println("Stage36 checks: " + n);
    }
}
