package echo.celestine.app.engine;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Round-2 loop iteration 1 regression + fuzz-style tests (0.23.0):
 * duplicate essential entries, linear glob/KMP, bounded string-pool
 * rewrite, entry-name strictness, entry cap, attribute-count guard,
 * sane viewport, PNG strictness, bundle part manifest / strict JSON,
 * arsc merge unknown chunk. args: workDir
 */
public class TestStage24 {
    private static int checks;
    private static void check(boolean c, String m) {
        checks++;
        if (!c) throw new AssertionError(m);
        System.out.println("OK: " + m);
    }
    private interface Throwing { void run() throws Exception; }
    private static void expectFail(Throwing r, String m) {
        checks++;
        try {
            r.run();
        } catch (Exception e) {
            System.out.println("OK (rejected): " + m + " -- " + e.getMessage());
            return;
        }
        throw new AssertionError("expected failure: " + m);
    }

    private static File zipOf(File dir, String name, String[][] entries)
            throws Exception {
        File f = new File(dir, name);
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(f))) {
            for (String[] e : entries) {
                zip.putNextEntry(new ZipEntry(e[0]));
                zip.write(e[1].getBytes("UTF-8"));
                zip.closeEntry();
            }
        }
        return f;
    }

    /** Raw stored ZIP with duplicate names (ZipOutputStream refuses). */
    private static File rawDupZip(File dir, String name) throws Exception {
        File f = new File(dir, name);
        String[][] entries = {{"AndroidManifest.xml", "one"},
                {"AndroidManifest.xml", "two"}};
        java.io.ByteArrayOutputStream cd = new java.io.ByteArrayOutputStream();
        try (FileOutputStream out = new FileOutputStream(f)) {
            long offset = 0;
            for (String[] e : entries) {
                byte[] nameB = e[0].getBytes("UTF-8");
                byte[] data = e[1].getBytes("UTF-8");
                CRC32 crc = new CRC32(); crc.update(data);
                java.io.ByteArrayOutputStream lh =
                        new java.io.ByteArrayOutputStream();
                Le.writeI32(lh, 0x04034b50); Le.writeU16(lh, 20);
                Le.writeU16(lh, 0x0800); Le.writeU16(lh, 0);
                Le.writeU16(lh, 0); Le.writeU16(lh, 0x21);
                Le.writeI32(lh, (int) crc.getValue());
                Le.writeI32(lh, data.length); Le.writeI32(lh, data.length);
                Le.writeU16(lh, nameB.length); Le.writeU16(lh, 0);
                lh.write(nameB); lh.write(data);
                out.write(lh.toByteArray());
                Le.writeI32(cd, 0x02014b50); Le.writeU16(cd, 20);
                Le.writeU16(cd, 20); Le.writeU16(cd, 0x0800);
                Le.writeU16(cd, 0); Le.writeU16(cd, 0); Le.writeU16(cd, 0x21);
                Le.writeI32(cd, (int) crc.getValue());
                Le.writeI32(cd, data.length); Le.writeI32(cd, data.length);
                Le.writeU16(cd, nameB.length); Le.writeU16(cd, 0);
                Le.writeU16(cd, 0); Le.writeU16(cd, 0); Le.writeU16(cd, 0);
                Le.writeI32(cd, 0); Le.writeI32(cd, (int) offset);
                cd.write(nameB);
                offset += lh.size();
            }
            long cdOffset = offset;
            out.write(cd.toByteArray());
            java.io.ByteArrayOutputStream eocd =
                    new java.io.ByteArrayOutputStream();
            Le.writeI32(eocd, 0x06054b50); Le.writeU16(eocd, 0);
            Le.writeU16(eocd, 0); Le.writeU16(eocd, entries.length);
            Le.writeU16(eocd, entries.length);
            Le.writeI32(eocd, cd.size()); Le.writeI32(eocd, (int) cdOffset);
            Le.writeU16(eocd, 0);
            out.write(eocd.toByteArray());
        }
        return f;
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        dir.mkdirs();
        Random rnd = new Random(20261227L);

        // 1 duplicate essential / case-duplicate / unsafe names
        Loop2Guard.EntryTracker t = new Loop2Guard.EntryTracker();
        check(t.add("AndroidManifest.xml"), "first manifest accepted");
        expectFail(() -> t.add("AndroidManifest.xml"),
                "duplicate AndroidManifest.xml rejected");
        Loop2Guard.EntryTracker t2 = new Loop2Guard.EntryTracker();
        t2.add("resources.arsc");
        expectFail(() -> t2.add("resources.arsc"),
                "duplicate resources.arsc rejected");
        Loop2Guard.EntryTracker t3 = new Loop2Guard.EntryTracker();
        check(t3.add("res/a.png") && !t3.add("res/a.png"),
                "non-essential exact duplicate = first wins, consistent");
        expectFail(() -> t3.add("RES/A.PNG"), "case-duplicate rejected");
        for (String bad : new String[]{"../evil", "/abs", "a\\b", " lead",
                "a//b", "a/./b", "a/../b", "trail /x", "a\0b", "a\nb"}) {
            expectFail(() -> Loop2Guard.checkEntryNameStrict(bad),
                    "unsafe entry name rejected: "
                            + bad.replace("\0", "NUL").replace("\n", "LF"));
        }
        // ZipRebuild.checkEntryName must not throw PatternSyntaxException on NUL
        try {
            ZipRebuild.checkEntryName("a\0b");
            throw new AssertionError("NUL name accepted");
        } catch (java.io.IOException expected) {
            check(true, "NUL entry name clean IOException, no PatternSyntaxException");
        }
        // duplicate manifest in a real zip: collect() rejects
        File dupApk = rawDupZip(dir, "dup.apk");
        expectFail(() -> {
            try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(dupApk)) {
                ZipRebuild.collect(dupApk, z);
            }
        }, "collect rejects duplicate manifest zip");

        // entry cap (fuzz: many names)
        Loop2Guard.EntryTracker cap = new Loop2Guard.EntryTracker();
        expectFail(() -> {
            for (int i = 0; i <= Loop2Guard.MAX_ENTRIES; i++) {
                cap.add("res/f" + i + ".png");
            }
        }, "entry-count cap enforced");

        // 2 StringPool rewrite bounded/linear on crafted dotted strings
        StringBuilder dotted = new StringBuilder("com.example.source");
        for (int i = 0; i < 20000; i++) dotted.append(".a");
        dotted.append(".MainActivity");
        long start = System.nanoTime();
        String out = StringPool.rewriteReference(dotted.toString(),
                "com.example.source", "com.example.source.echo1",
                new int[1]);
        long ms = (System.nanoTime() - start) / 1_000_000;
        check(ms < 2000, "crafted dotted rewrite fast (" + ms + "ms)");
        check(out.equals(dotted.toString()),
                "overlong class-like suffix conservatively not rewritten");
        StringBuilder repeated = new StringBuilder();
        for (int i = 0; i < 5000; i++) repeated.append("com.example.source;");
        start = System.nanoTime();
        out = StringPool.rewriteReference(repeated.toString(),
                "com.example.source", "com.example.source.echo1", new int[1]);
        ms = (System.nanoTime() - start) / 1_000_000;
        check(ms < 2000 && out.contains("echo1"),
                "repeated authority rewrite linear (" + ms + "ms)");

        // 3 glob linear + KMP vs naive fuzz
        start = System.nanoTime();
        boolean g = Loop2Guard.globMatches("*a*a*a*a*a*a*a*a*b",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        ms = (System.nanoTime() - start) / 1_000_000;
        check(!g && ms < 1000, "catastrophic glob pattern linear (" + ms + "ms)");
        check(Loop2Guard.globMatches("res/*.png", "res/a.png")
                && !Loop2Guard.globMatches("res/*.png", "res/a.jpg")
                && Loop2Guard.globMatches("classes?.dex", "classes2.dex")
                && Loop2Guard.globMatches("dex", "classes.dex"),
                "glob semantics preserved");
        for (int trial = 0; trial < 300; trial++) {
            byte[] hay = new byte[rnd.nextInt(200)];
            byte[] needle = new byte[1 + rnd.nextInt(8)];
            rnd.nextBytes(hay); rnd.nextBytes(needle);
            if (hay.length > needle.length && rnd.nextBoolean()) {
                System.arraycopy(needle, 0, hay,
                        rnd.nextInt(hay.length - needle.length), needle.length);
            }
            int got = Loop2Guard.indexOfBytes(hay, needle, 0);
            int want = -1;
            outer:
            for (int i = 0; i <= hay.length - needle.length; i++) {
                for (int j = 0; j < needle.length; j++) {
                    if (hay[i + j] != needle[j]) continue outer;
                }
                want = i; break;
            }
            if (got != want) throw new AssertionError("KMP mismatch trial " + trial);
        }
        check(true, "KMP matches naive on 300 fuzz trials");

        // 6/7 guards
        expectFail(() -> Loop2Guard.checkAttrCount(0x10000),
                "attribute count wrap rejected");
        Loop2Guard.checkAttrCount(0xffff);
        check(true, "attribute count 0xffff accepted");
        check(!Loop2Guard.saneViewport(Float.NaN)
                && !Loop2Guard.saneViewport(Float.POSITIVE_INFINITY)
                && !Loop2Guard.saneViewport(-1f)
                && !Loop2Guard.saneViewport(0f)
                && Loop2Guard.saneViewport(108f),
                "viewport finite/sane check");

        // 9 PNG strictness
        PngIcon.Image img = new PngIcon.Image(2, 2);
        img.argb[0] = 0xffff0000;
        byte[] png = PngIcon.encode(img);
        check(PngIcon.decode(png).w == 2, "valid PNG still decodes");
        byte[] noIend = java.util.Arrays.copyOf(png, png.length - 12);
        expectFail(() -> PngIcon.decode(noIend), "PNG missing IEND rejected");
        // duplicate PLTE + palette OOB: build palette PNG manually
        expectFail(() -> PngIcon.decode(palettePng(true, 0)),
                "duplicate PLTE rejected");
        expectFail(() -> PngIcon.decode(palettePng(false, 5)),
                "palette index OOB rejected");
        check(PngIcon.decode(palettePng(false, 0)).w == 1,
                "valid palette PNG decodes");

        // 9 bundle: part manifest, no renumber, cross-check, strict JSON
        File part0 = new File(dir, "p0.apk");
        Files.write(part0.toPath(), "base-bytes".getBytes("UTF-8"));
        File part2 = new File(dir, "p2.apk");
        Files.write(part2.toPath(), "split-bytes".getBytes("UTF-8"));
        String records = "{\"records\":[{\"pkg\":\"com.example.source.echo1\","
                + "\"name\":\"Echo\"}]}";
        File bundle = new File(dir, "bundle.zip");
        List<File> parts = new ArrayList<>();
        parts.add(part0); parts.add(null); parts.add(part2);
        int missing = CloneBundle.write(bundle, records,
                Map.of("com.example.source.echo1", parts),
                "AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA", Map.of("com.example.source.echo1#2", "config.arm64"),
                Map.of("echoapp-rules.json", "{}".getBytes("UTF-8")));
        check(missing == 1, "bundle missing part counted");
        File dest = new File(dir, "import1");
        CloneBundle.Imported imp = CloneBundle.read(bundle, dest);
        List<String> paths = imp.apkPaths.get("com.example.source.echo1");
        check(paths != null && paths.size() == 3
                        && paths.get(0).endsWith("part0.apk")
                        && paths.get(1).isEmpty()
                        && paths.get(2).endsWith("part2.apk"),
                "bundle parts not renumbered (gap placeholder preserved)");
        check(imp.warnings.stream().anyMatch(w -> w.contains("incomplete")),
                "incomplete part warned");
        check(imp.extraEntries.containsKey("echoapp-rules.json"),
                "full-backup rules entry captured");
        // tamper: rewrite part bytes inside zip -> sha mismatch
        File tampered = zipOf(dir, "tampered.zip", new String[][]{});
        // build tampered by copying bundle and replacing part0 via new zip
        try (java.util.zip.ZipFile zin = new java.util.zip.ZipFile(bundle);
             ZipOutputStream zout = new ZipOutputStream(
                     new FileOutputStream(tampered))) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> es =
                    zin.entries();
            while (es.hasMoreElements()) {
                java.util.zip.ZipEntry e = es.nextElement();
                zout.putNextEntry(new ZipEntry(e.getName()));
                if (e.getName().endsWith("part0.apk")) {
                    zout.write("evil-bytes!".getBytes("UTF-8"));
                } else {
                    try (java.io.InputStream in = zin.getInputStream(e)) {
                        zout.write(in.readAllBytes());
                    }
                }
                zout.closeEntry();
            }
        }
        expectFail(() -> CloneBundle.read(tampered, new File(dir, "import2")),
                "bundle part SHA-256 mismatch rejected");
        // strict JSON numbers / duplicate keys in records
        expectFail(() -> CloneBundle.validateRecordsJson(
                "{\"records\":[],\"records\":[]}"),
                "duplicate JSON key rejected");
        expectFail(() -> CloneBundle.validateRecordsJson(
                "{\"records\":[{\"pkg\":\"a.b\",\"n\":01}]}"),
                "leading-zero JSON number rejected");
        expectFail(() -> CloneBundle.validateRecordsJson(
                "{\"records\":[{\"pkg\":\"a.b\",\"n\":1e}]}"),
                "bad exponent JSON number rejected");
        CloneBundle.validateRecordsJson(
                "{\"records\":[{\"pkg\":\"a.b\",\"n\":-1.5e3}]}");
        check(true, "valid JSON number accepted");
        // part index bound
        File badIndex = zipOf(dir, "badindex.zip", new String[][]{
                {"echoapp-bundle.json", records},
                {"clones/com.example.source.echo1/part1000.apk", "x"}});
        expectFail(() -> CloneBundle.read(badIndex, new File(dir, "import3")),
                "bundle part index >999 rejected");
        // records-vs-parts cross-check warning
        File orphanParts = zipOf(dir, "orphan.zip", new String[][]{
                {"echoapp-bundle.json", "{\"records\":[]}"},
                {"clones/com.other.echo1/part0.apk", "x"}});
        CloneBundle.Imported imp2 = CloneBundle.read(orphanParts,
                new File(dir, "import4"));
        check(imp2.warnings.stream().anyMatch(w -> w.contains("no clone record")),
                "records-vs-parts mismatch warned");

        // arsc merge unknown top-level chunk fails merge
        byte[] table = minimalArscWithUnknownChunk();
        expectFail(() -> Arsc.merge(List.of(table, table),
                        new CloneOptions.Result()),
                "arsc merge unknown top-level chunk fails");

        System.out.println("STAGE24 TESTS PASSED (" + checks + " checks)");
    }

    private static byte[] chunk(String type, byte[] data) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        put32(out, data.length);
        byte[] t = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.write(t, 0, 4);
        out.write(data, 0, data.length);
        CRC32 crc = new CRC32();
        crc.update(t); crc.update(data);
        put32(out, (int) crc.getValue());
        return out.toByteArray();
    }
    private static void put32(java.io.ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xff); out.write((v >> 16) & 0xff);
        out.write((v >> 8) & 0xff); out.write(v & 0xff);
    }

    private static byte[] palettePng(boolean duplicatePlte, int index)
            throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10});
        java.io.ByteArrayOutputStream ihdr = new java.io.ByteArrayOutputStream();
        put32(ihdr, 1); put32(ihdr, 1);
        ihdr.write(8); ihdr.write(3); ihdr.write(0); ihdr.write(0); ihdr.write(0);
        out.write(chunk("IHDR", ihdr.toByteArray()));
        byte[] plte = new byte[]{0, 0, 0};
        out.write(chunk("PLTE", plte));
        if (duplicatePlte) out.write(chunk("PLTE", plte));
        byte[] raw = new byte[]{0, (byte) index};
        Deflater def = new Deflater();
        def.setInput(raw); def.finish();
        byte[] comp = new byte[64];
        int n = def.deflate(comp);
        def.end();
        out.write(chunk("IDAT", java.util.Arrays.copyOf(comp, n)));
        out.write(chunk("IEND", new byte[0]));
        return out.toByteArray();
    }

    private static byte[] minimalArscWithUnknownChunk() {
        // ResTable header (12) + unknown chunk type 0x9999 size 8.
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        Le.writeU16(out, 0x0002);
        Le.writeU16(out, 12);
        Le.writeI32(out, 20);
        Le.writeI32(out, 0);
        Le.writeU16(out, 0x9999);
        Le.writeU16(out, 8);
        Le.writeI32(out, 8);
        return out.toByteArray();
    }
}
