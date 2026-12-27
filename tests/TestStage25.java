package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Round-2 loop iteration 2 regression + fuzz tests (0.24.0):
 * glob NFA vs naive DP, ZIP name strictness (DEL/reserved/bidi/NFC),
 * viewport aspect, PNG strict chunks, bundle placeholders +
 * per-part fingerprints + strict manifest, JSON parser caps,
 * versionCodeLong 0, spool cleanup on failure, arsc unknown chunk.
 * args: workDir
 */
public class TestStage25 {
    private static int checks;
    private static void check(boolean c, String m) {
        checks++;
        if (!c) throw new AssertionError(m);
        System.out.println("OK: " + m);
    }
    private interface Throwing { void run() throws Exception; }
    private static void expectFail(Throwing r, String m) {
        checks++;
        try { r.run(); } catch (Exception e) {
            System.out.println("OK (rejected): " + m);
            return;
        }
        throw new AssertionError("expected failure: " + m);
    }

    private static boolean naiveGlob(String p, String n) {
        if (!p.contains("*") && !p.contains("?")) return n.contains(p);
        boolean[][] dp = new boolean[p.length() + 1][n.length() + 1];
        dp[0][0] = true;
        for (int i = 1; i <= p.length(); i++) {
            if (p.charAt(i - 1) == '*') dp[i][0] = dp[i - 1][0];
        }
        for (int i = 1; i <= p.length(); i++) {
            for (int j = 1; j <= n.length(); j++) {
                char pc = p.charAt(i - 1);
                if (pc == '*') dp[i][j] = dp[i - 1][j] || dp[i][j - 1];
                else if (pc == '?' || pc == n.charAt(j - 1)) {
                    dp[i][j] = dp[i - 1][j - 1];
                }
            }
        }
        return dp[p.length()][n.length()];
    }

    private static byte[] chunk(String type, byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int len = data.length;
        out.write(len >>> 24); out.write(len >>> 16);
        out.write(len >>> 8); out.write(len);
        byte[] t = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.write(t, 0, 4); out.write(data, 0, data.length);
        CRC32 crc = new CRC32(); crc.update(t); crc.update(data);
        long v = crc.getValue();
        out.write((int) (v >>> 24)); out.write((int) (v >>> 16));
        out.write((int) (v >>> 8)); out.write((int) v);
        return out.toByteArray();
    }

    private static byte[] insertChunk(byte[] png, int afterChunks,
                                      String type, byte[] data)
            throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(png, 0, 8);
        int off = 8, seen = 0;
        while (off + 12 <= png.length) {
            int len = ((png[off] & 0xff) << 24) | ((png[off + 1] & 0xff) << 16)
                    | ((png[off + 2] & 0xff) << 8) | (png[off + 3] & 0xff);
            int total = 12 + len;
            out.write(png, off, total);
            off += total;
            if (++seen == afterChunks) out.write(chunk(type, data));
        }
        return out.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        dir.mkdirs();

        // Glob fuzz vs naive DP + adversarial timing shape.
        Random rnd = new Random(42);
        String alphabet = "ab*?";
        for (int iter = 0; iter < 4000; iter++) {
            StringBuilder p = new StringBuilder(), n = new StringBuilder();
            int pl = rnd.nextInt(9), nl = rnd.nextInt(9);
            for (int i = 0; i < pl; i++) {
                p.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
            }
            for (int i = 0; i < nl; i++) n.append(rnd.nextBoolean() ? 'a' : 'b');
            if (Loop2Guard.globMatches(p.toString(), n.toString())
                    != naiveGlob(p.toString(), n.toString())) {
                throw new AssertionError("glob mismatch p=" + p + " n=" + n);
            }
        }
        check(true, "glob NFA matches naive DP on 4000 fuzz cases");
        StringBuilder adv = new StringBuilder("*");
        for (int i = 0; i < 60; i++) adv.append('?');
        adv.append('b');
        char[] longName = new char[20000];
        Arrays.fill(longName, 'a');
        long t0 = System.nanoTime();
        check(!Loop2Guard.globMatches(adv.toString(), new String(longName)),
                "adversarial glob does not match");
        check(System.nanoTime() - t0 < 2_000_000_000L,
                "adversarial glob is fast (NFA)");

        // ZIP entry-name strictness.
        String[] bad = {"res/a\u007f.png", "res/a\u0085.png", "res/file.",
                "res/CON", "res/con.txt", "res/COM1.png", "res/lpt9",
                "res/a\u202e.png", "res/a\u2066.png", "res/a\ufeff.png",
                "res/\ud800.png"};
        for (String name : bad) {
            expectFail(() -> Loop2Guard.checkEntryNameStrict(name),
                    "entry name rejected: "
                            + name.replaceAll("[^ -~]", "?"));
        }
        Loop2Guard.EntryTracker tracker = new Loop2Guard.EntryTracker();
        tracker.add("res/caf\u00e9.png");
        expectFail(() -> tracker.add("res/cafe\u0301.png"),
                "NFC-duplicate entry rejected");
        check(Loop2Guard.saneViewport(108, 108)
                && !Loop2Guard.saneViewport(100000, 1)
                && !Loop2Guard.saneViewport(0.5f, 108)
                && Loop2Guard.saneViewport(1000, 10),
                "viewport aspect/minimum sane");

        // PNG strictness.
        PngIcon.Image img = new PngIcon.Image(2, 2);
        img.argb = new int[]{0xffff0000, 0xff00ff00,
                0xff0000ff, 0xffffffff};
        byte[] png = PngIcon.encode(img);
        check(PngIcon.decode(png).w == 2, "valid PNG decodes");
        expectFail(() -> PngIcon.decode(insertChunk(png, 1, "gAMA",
                new byte[]{0, 0, 0})), "gAMA wrong length rejected");
        byte[] gama = insertChunk(png, 1, "gAMA", new byte[]{0, 1, 0, 0});
        PngIcon.decode(gama);
        expectFail(() -> PngIcon.decode(insertChunk(gama, 2, "gAMA",
                new byte[]{0, 1, 0, 0})), "duplicate gAMA rejected");
        expectFail(() -> PngIcon.decode(insertChunk(png, 1, "ABCD",
                new byte[0])), "unknown critical chunk rejected");
        byte[] afterIdat = insertChunk(png, 2, "tEXt",
                new byte[]{'k', 0, 'v'});
        expectFail(() -> PngIcon.decode(insertChunk(afterIdat, 3, "IDAT",
                new byte[0])), "non-consecutive IDAT rejected");
        byte[] trailing = Arrays.copyOf(png, png.length + 3);
        expectFail(() -> PngIcon.decode(trailing),
                "trailing partial chunk rejected");

        // versionCodeLong 0.
        CloneOptions opts = new CloneOptions();
        opts.versionCodeLong = 0;
        expectFail(() -> CloneEngine.validateOptions(opts),
                "versionCodeLong 0 rejected");

        // JSON parser caps during parse.
        StringBuilder manyKeys = new StringBuilder("{\"records\":[],\"x\":{");
        for (int i = 0; i < 10001; i++) {
            if (i > 0) manyKeys.append(',');
            manyKeys.append("\"k").append(i).append("\":1");
        }
        manyKeys.append("}}");
        expectFail(() -> CloneBundle.validateRecordsJson(manyKeys.toString()),
                "JSON object key cap during parse");
        StringBuilder manyElems = new StringBuilder("{\"records\":[");
        for (int i = 0; i < 10001; i++) {
            if (i > 0) manyElems.append(',');
            manyElems.append("{\"pkg\":\"a.b\"}");
        }
        manyElems.append("]}");
        expectFail(() -> CloneBundle.validateRecordsJson(manyElems.toString()),
                "JSON array cap during parse");
        expectFail(() -> CloneBundle.validateRecordsJson(
                "{\"records\":[{\"pkg\":\"a.b\"},{\"pkg\":\"A.B\"}]}"),
                "case-duplicate record packages rejected");

        // Bundle placeholders + per-part fingerprints round-trip.
        File part0 = new File(dir, "part0.apk");
        Files.write(part0.toPath(), "base-bytes".getBytes("UTF-8"));
        File part2 = new File(dir, "part2.apk");
        Files.write(part2.toPath(), "split-bytes".getBytes("UTF-8"));
        Map<String, List<File>> apkFiles = new LinkedHashMap<>();
        apkFiles.put("com.example.app.echo1",
                Arrays.asList(part0, null, part2, null));
        Map<String, String> fps = new LinkedHashMap<>();
        String fp = "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99:"
                + "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99";
        fps.put("com.example.app.echo1#0", fp);
        fps.put("com.example.app.echo1#2", fp);
        String records = "{\"app\":\"EchoApp\",\"kind\":\"clone-records\","
                + "\"version\":1,\"records\":[{\"name\":\"App\",\"number\":1,"
                + "\"pkg\":\"com.example.app.echo1\"}]}";
        File bundle = new File(dir, "bundle.zip");
        int missing = CloneBundle.write(bundle, records, apkFiles, null,
                null, null, fps);
        check(missing == 2, "bundle missing parts counted");
        File dest = new File(dir, "dest");
        CloneBundle.Imported imported = CloneBundle.read(bundle, dest);
        List<String> paths = imported.apkPaths.get("com.example.app.echo1");
        check(paths != null && paths.size() == 4
                && !paths.get(0).isEmpty() && paths.get(1).isEmpty()
                && !paths.get(2).isEmpty() && paths.get(3).isEmpty(),
                "incomplete placeholders preserved incl. trailing");
        check(CloneBundle.normalizeFingerprint(fp).equals(
                imported.partFingerprints.get("com.example.app.echo1#0")),
                "per-part fingerprint exposed normalized");
        check(imported.incompleteParts
                .get("com.example.app.echo1").equals(Arrays.asList(1, 3)),
                "incomplete indices exposed");

        // Strict parts manifest mutations.
        String[][] mutations = {
            {"\"format\":1", "\"format\":2"},
            {"\"format\":1", "\"format\":\"1\""},
            {"\"index\":0", "\"index\":0,\"bogus\":1"},
            {"\"size\":10", "\"size\":\"10\""},
        };
        for (String[] mut : mutations) {
            File mutated = mutateBundle(dir, bundle, mut[0], mut[1]);
            expectFail(() -> CloneBundle.read(mutated,
                    new File(dir, "dest-" + System.nanoTime())),
                    "strict manifest mutation rejected: " + mut[1]);
        }

        // Spool cleanup on transform failure.
        File spoolDir = new File(dir, "spool");
        spoolDir.mkdirs();
        File srcApk = new File(dir, "src.apk");
        try (ZipOutputStream zip = new ZipOutputStream(
                new FileOutputStream(srcApk))) {
            zip.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            zip.write(new byte[]{1, 2, 3});
            zip.closeEntry();
        }
        expectFail(() -> ZipRebuild.rebuild(srcApk,
                new File(spoolDir, "out.apk"), (name, original) -> {
                    throw new java.io.IOException("boom");
                }), "transform failure propagates");
        String[] left = spoolDir.list();
        check(left == null || Arrays.stream(left)
                .noneMatch(n -> n.startsWith("clone-")),
                "spool files cleaned in finally");

        // arsc unknown top-level chunk rejected in patch.
        byte[] arsc = new byte[12 + 8];
        arsc[0] = 0x02; arsc[2] = 12;
        Le.putI32(arsc, 4, arsc.length);
        arsc[12] = 0x34; arsc[13] = 0x12; arsc[14] = 8;
        Le.putI32(arsc, 16, 8);
        expectFail(() -> Arsc.patch(arsc, "com.example.app",
                "com.example.app.echo1", new CloneOptions(),
                new CloneOptions.Result()),
                "arsc unknown chunk rejected in patch");

        System.out.println("STAGE25 TESTS PASSED (" + checks + " checks)");
    }

    private static File mutateBundle(File dir, File bundle, String from,
                                     String to) throws Exception {
        File out = new File(dir, "mut-" + System.nanoTime() + ".zip");
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(bundle);
             ZipOutputStream zout = new ZipOutputStream(
                     new FileOutputStream(out))) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                byte[] data = zip.getInputStream(e).readAllBytes();
                if (CloneBundle.PARTS_NAME.equals(e.getName())) {
                    String text = new String(data, "UTF-8");
                    if (!text.contains(from)) {
                        throw new AssertionError("mutation source absent: "
                                + from + " in " + text);
                    }
                    data = text.replace(from, to).getBytes("UTF-8");
                }
                zout.putNextEntry(new ZipEntry(e.getName()));
                zout.write(data);
                zout.closeEntry();
            }
        }
        return out;
    }
}
