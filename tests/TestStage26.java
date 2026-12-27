package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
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
 * Round-2 loop iteration 3 regression + deterministic fuzz (0.25.0):
 * PNG APNG/npTc/bKGD/hIST/tIME/pHYs/sRGB+iCCP/zlib trailing,
 * ZIP windows-invalid/NFKC/unicode spaces, glob ? not crossing /,
 * bundle case-variant incomplete/index cap64/-0/no fabricated
 * fingerprint, JSON lone surrogate/-0/package length, merge signer
 * check. args: workDir sampleUnsigned splitUnsigned keystore
 */
public class TestStage26 {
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
                else if ((pc == '?' && n.charAt(j - 1) != '/')
                        || pc == n.charAt(j - 1)) {
                    dp[i][j] = dp[i - 1][j - 1];
                }
            }
        }
        return dp[p.length()][n.length()];
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        dir.mkdirs();
        File sample = new File(args[1]);
        File split = new File(args[2]);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[3])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");

        // --- Glob ? semantics + deterministic fuzz (seed 26025) ---
        check(!Loop2Guard.globMatches("res/?icon.png", "res//icon.png"),
                "glob ? does not match /");
        check(Loop2Guard.globMatches("res/*icon.png", "res/a/bicon.png"),
                "glob * matches across /");
        check(Loop2Guard.globMatches("res/?con.png", "res/icon.png"),
                "glob ? matches one non-slash char");
        Random rnd = new Random(26025);
        String alphabet = "ab/*?";
        for (int iter = 0; iter < 6000; iter++) {
            StringBuilder p = new StringBuilder(), n = new StringBuilder();
            int pl = rnd.nextInt(10), nl = rnd.nextInt(10);
            for (int i = 0; i < pl; i++) {
                p.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
            }
            for (int i = 0; i < nl; i++) {
                n.append("ab/".charAt(rnd.nextInt(3)));
            }
            if (Loop2Guard.globMatches(p.toString(), n.toString())
                    != naiveGlob(p.toString(), n.toString())) {
                throw new AssertionError("glob mismatch p=" + p + " n=" + n);
            }
        }
        check(true, "glob matches naive DP ( ? != / ) on 6000 fuzz cases seed 26025");

        // --- ZIP names: windows invalid, unicode spaces, NFKC ---
        String[] bad = {"res/a<b.png", "res/a>b.png", "res/a:b.png",
                "res/a\"b.png", "res/a|b.png", "res/a?b.png", "res/a*b.png",
                "res/a\u00a0b.png", "res/a\u2003b.png", "res/a\u3000b.png",
                "res/a\u200bb.png", "res/COM0.png", "res/LPT0"};
        for (String name : bad) {
            expectFail(() -> Loop2Guard.checkEntryNameStrict(name),
                    "entry name rejected: " + name.replaceAll("[^ -~]", "?"));
        }
        Loop2Guard.EntryTracker tracker = new Loop2Guard.EntryTracker();
        tracker.add("res/\ufb01le.png"); // fi ligature
        expectFail(() -> tracker.add("res/file.png"),
                "NFKC-duplicate entry rejected");
        // Tracker fuzz: random ascii names never crash, duplicates caught.
        Random trnd = new Random(26026);
        Loop2Guard.EntryTracker t2 = new Loop2Guard.EntryTracker();
        java.util.Set<String> seen = new java.util.HashSet<>();
        int dups = 0;
        for (int i = 0; i < 2000; i++) {
            String name = "res/f" + trnd.nextInt(500) + ".png";
            boolean isDup = !seen.add(name);
            boolean first = t2.add(name);
            if (isDup && first) {
                throw new AssertionError("dup not caught " + name);
            }
            if (!isDup && !first) {
                throw new AssertionError("false dup " + name);
            }
            if (isDup) dups++;
        }
        check(dups > 0, "tracker fuzz caught " + dups + " duplicates seed 26026");

        // --- PNG strictness ---
        PngIcon.Image img = new PngIcon.Image(2, 2);
        img.argb = new int[]{0xffff0000, 0xff00ff00, 0xff0000ff, 0xffffffff};
        byte[] png = PngIcon.encode(img);
        check(PngIcon.decode(png).w == 2, "valid PNG decodes");
        expectFail(() -> PngIcon.decode(insertChunk(png, 1, "acTL",
                new byte[8])), "APNG acTL rejected");
        expectFail(() -> PngIcon.decode(insertChunk(png, 1, "fcTL",
                new byte[26])), "APNG fcTL rejected");
        expectFail(() -> PngIcon.decode(insertChunk(png, 1, "npTc",
                new byte[32])), "nine-patch npTc rejected");
        byte[] bkgd = insertChunk(png, 1, "bKGD",
                new byte[]{0, 1, 0, 2, 0, 3});
        PngIcon.decode(bkgd);
        expectFail(() -> PngIcon.decode(insertChunk(bkgd, 2, "bKGD",
                new byte[]{0, 1, 0, 2, 0, 3})), "duplicate bKGD rejected");
        expectFail(() -> PngIcon.decode(insertChunk(png, 1, "bKGD",
                new byte[]{0, 1})), "bKGD wrong length rejected");
        expectFail(() -> PngIcon.decode(insertChunk(png, 2, "bKGD",
                new byte[]{0, 1, 0, 2, 0, 3})), "bKGD after IDAT rejected");
        expectFail(() -> PngIcon.decode(insertChunk(png, 1, "hIST",
                new byte[]{0, 1})), "hIST without PLTE rejected");
        expectFail(() -> PngIcon.decode(insertChunk(png, 1, "tIME",
                new byte[]{0x07, (byte) 0xe8, 13, 1, 0, 0, 0})),
                "tIME month 13 rejected");
        byte[] time = insertChunk(png, 1, "tIME",
                new byte[]{0x07, (byte) 0xe8, 12, 31, 23, 59, 60});
        PngIcon.decode(time);
        expectFail(() -> PngIcon.decode(insertChunk(time, 2, "tIME",
                new byte[]{0x07, (byte) 0xe8, 12, 31, 23, 59, 60})),
                "duplicate tIME rejected");
        expectFail(() -> PngIcon.decode(insertChunk(png, 1, "pHYs",
                new byte[8])), "pHYs wrong length rejected");
        expectFail(() -> PngIcon.decode(insertChunk(png, 1, "pHYs",
                new byte[]{0, 0, 0x0e, (byte) 0xc2, 0, 0, 0x0e,
                        (byte) 0xc2, 2})), "pHYs unit 2 rejected");
        byte[] srgb = insertChunk(png, 1, "sRGB", new byte[]{0});
        PngIcon.decode(srgb);
        expectFail(() -> PngIcon.decode(insertChunk(srgb, 2, "iCCP",
                new byte[]{'x', 0, 0, 1, 2, 3})),
                "sRGB+iCCP together rejected");
        // zlib trailing bytes inside IDAT: append garbage to IDAT data.
        byte[] trailingZlib = mutateIdat(png, true);
        expectFail(() -> PngIcon.decode(trailingZlib),
                "zlib trailing bytes rejected");
        byte[] truncatedZlib = mutateIdat(png, false);
        expectFail(() -> PngIcon.decode(truncatedZlib),
                "zlib truncated stream rejected");
        // PNG fuzz: random mutations/truncations throw cleanly.
        Random prnd = new Random(26027);
        int clean = 0;
        for (int i = 0; i < 500; i++) {
            byte[] mutated = png.clone();
            int mode = prnd.nextInt(3);
            if (mode == 0 && mutated.length > 20) {
                mutated = Arrays.copyOf(mutated,
                        8 + prnd.nextInt(mutated.length - 8));
            } else {
                for (int j = 0; j < 4; j++) {
                    mutated[prnd.nextInt(mutated.length)] =
                            (byte) prnd.nextInt(256);
                }
            }
            try {
                PngIcon.decode(mutated);
                clean++;
            } catch (java.io.IOException e) {
                clean++;
            } catch (RuntimeException e) {
                throw new AssertionError("PNG fuzz runtime exception: " + e);
            }
        }
        check(clean == 500, "PNG mutation fuzz clean failures seed 26027");

        // --- JSON: lone surrogate, -0, package length ---
        expectFail(() -> CloneBundle.validateRecordsJson(
                "{\"records\":[{\"pkg\":\"a.b\",\"name\":\"\\ud800\"}]}"),
                "JSON lone high surrogate rejected");
        expectFail(() -> CloneBundle.validateRecordsJson(
                "{\"records\":[{\"pkg\":\"a.b\",\"name\":\"\\udc00\"}]}"),
                "JSON lone low surrogate rejected");
        CloneBundle.validateRecordsJson(
                "{\"records\":[{\"pkg\":\"a.b\",\"name\":\"\\ud83d\\ude00\"}]}");
        check(true, "JSON valid surrogate pair accepted");
        expectFail(() -> CloneBundle.validateRecordsJson(
                "{\"records\":[],\"x\":-0}"), "JSON -0 rejected");
        expectFail(() -> CloneBundle.validateRecordsJson(
                "{\"records\":[],\"x\":-0.0}"), "JSON -0.0 rejected");
        StringBuilder longPkg = new StringBuilder("a");
        for (int i = 0; i < 130; i++) longPkg.append(".ab");
        expectFail(() -> CloneBundle.validateRecordsJson(
                "{\"records\":[{\"pkg\":\"" + longPkg + "\"}]}"),
                "record package >255 rejected");
        // JSON fuzz: random bytes never crash parser with runtime ex.
        Random jrnd = new Random(26028);
        String chars = "{}[]\",:0123456789.eE+-truefalsn\\ud800x";
        for (int i = 0; i < 1000; i++) {
            StringBuilder sb = new StringBuilder();
            int len = jrnd.nextInt(60);
            for (int j = 0; j < len; j++) {
                sb.append(chars.charAt(jrnd.nextInt(chars.length())));
            }
            try {
                CloneBundle.validateRecordsJson(sb.toString());
            } catch (java.io.IOException e) {
                // expected
            } catch (RuntimeException e) {
                throw new AssertionError("JSON fuzz runtime exception: "
                        + e + " input=" + sb);
            }
        }
        check(true, "JSON fuzz clean failures seed 26028");

        // --- Bundle: no fabricated fingerprint, index cap, -0, case ---
        File part0 = new File(dir, "bpart0.apk");
        Files.write(part0.toPath(), "base-bytes".getBytes("UTF-8"));
        Map<String, List<File>> apkFiles = new LinkedHashMap<>();
        apkFiles.put("com.example.app.echo1", Arrays.asList(part0, null));
        Map<String, String> fps = new LinkedHashMap<>();
        String fp = "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:"
                + "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99";
        // Per-part map present but empty for part0: global fingerprint
        // must NOT be fabricated into the part manifest.
        String records = "{\"app\":\"EchoApp\",\"kind\":\"clone-records\","
                + "\"version\":1,\"records\":[{\"name\":\"App\",\"number\":1,"
                + "\"pkg\":\"com.example.app.echo1\"}]}";
        File bundle = new File(dir, "bundle26.zip");
        CloneBundle.write(bundle, records, apkFiles, fp, null, null, fps);
        CloneBundle.Imported imported = CloneBundle.read(bundle,
                new File(dir, "dest26"));
        check(!imported.partFingerprints.containsKey("com.example.app.echo1#0"),
                "missing per-part fingerprint not fabricated from global");
        check(imported.apkPaths.get("com.example.app.echo1").size() == 2
                && imported.apkPaths.get("com.example.app.echo1").get(1).isEmpty(),
                "trailing incomplete placeholder preserved");
        check(CloneBundle.normalizeFingerprint(fp).equals(
                CloneBundle.normalizeFingerprint(
                        fp.replace(":", "").toLowerCase())),
                "fingerprint normalize colon/plain/case");
        check(CloneBundle.normalizeFingerprint("xyz") == null,
                "fingerprint normalize rejects garbage");
        String[][] mutations = {
            {"\"format\":1", "\"format\":-0"},
            {"\"index\":0", "\"index\":-0"},
            {"\"index\":1", "\"index\":64"},
            {"\"size\":10", "\"size\":-0"},
            // incomplete part1 listed with case-variant package while
            // present part0 uses canonical case: duplicate/case check.
            {"\"pkg\":\"com.example.app.echo1\",\"index\":1",
             "\"pkg\":\"COM.EXAMPLE.APP.ECHO1\",\"index\":1"},
        };
        for (String[] mut : mutations) {
            File mutated = mutateBundle(dir, bundle, mut[0], mut[1]);
            expectFail(() -> CloneBundle.read(mutated,
                    new File(dir, "dest-mut-" + System.nanoTime())),
                    "bundle mutation rejected: " + mut[1]);
        }

        // --- Merge signer check ---
        CloneEngine.Metadata m = CloneEngine.readMetadata(sample);
        expectFail(() -> CloneEngine.mergeCloneApks(
                List.of(sample, split), new File(dir, "merged-unsigned.apk"),
                m.packageName, m.packageName + ".echo1",
                new CloneOptions(), key, cert),
                "unsigned merge parts refused");
        File signedBase = new File(dir, "signed-base.apk");
        File signedSplit = new File(dir, "signed-split.apk");
        CloneEngine.signApkCopy(sample, signedBase, key, cert);
        CloneEngine.signApkCopy(split, signedSplit, key, cert);
        check(!ApkSigner.signerFingerprints(signedBase).isEmpty()
                && ApkSigner.signerFingerprints(signedBase)
                        .equals(ApkSigner.signerFingerprints(signedSplit)),
                "signer fingerprint sets extracted and equal");
        CloneOptions.Result merged = CloneEngine.mergeCloneApks(
                List.of(signedBase, signedSplit),
                new File(dir, "merged-signed.apk"),
                m.packageName, m.packageName + ".echo1",
                new CloneOptions(), key, cert);
        check(merged.mergedParts == 2, "signed same-signer merge succeeds");
        // Different signer split: generate a second key.
        SigningKeyFile.Holder other = SigningKeyFile.generate();
        File otherSplit = new File(dir, "other-signed-split.apk");
        CloneEngine.signApkCopy(split, otherSplit, other.key, other.cert);
        expectFail(() -> CloneEngine.mergeCloneApks(
                List.of(signedBase, otherSplit),
                new File(dir, "merged-diff.apk"),
                m.packageName, m.packageName + ".echo1",
                new CloneOptions(), key, cert),
                "different-signer merge refused");

        System.out.println("STAGE26 TESTS PASSED (" + checks + " checks)");
    }

    private static byte[] mutateIdat(byte[] png, boolean append)
            throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(png, 0, 8);
        int off = 8;
        while (off + 12 <= png.length) {
            int len = ((png[off] & 0xff) << 24) | ((png[off + 1] & 0xff) << 16)
                    | ((png[off + 2] & 0xff) << 8) | (png[off + 3] & 0xff);
            String type = new String(png, off + 4, 4, "US-ASCII");
            byte[] data = Arrays.copyOfRange(png, off + 8, off + 8 + len);
            if (type.equals("IDAT")) {
                if (append) {
                    data = Arrays.copyOf(data, data.length + 3);
                    data[data.length - 1] = 0x55;
                } else if (data.length > 4) {
                    data = Arrays.copyOf(data, data.length - 3);
                }
                out.write(chunk("IDAT", data));
            } else {
                out.write(png, off, 12 + len);
            }
            off += 12 + len;
        }
        return out.toByteArray();
    }

    private static File mutateBundle(File dir, File bundle, String from,
                                     String to) throws Exception {
        File out = new File(dir, "mut26-" + System.nanoTime() + ".zip");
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
