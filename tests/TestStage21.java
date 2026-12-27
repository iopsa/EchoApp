package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Stage 21: tolerant, byte-preserving ResStringPool parsing.
 * Device regression: cloning Muse failed with
 * "resources.arsc patch failed (invalid UTF-8 in string pool)".
 * Real pools may contain invalid/modified UTF-8; untouched entries
 * must survive byte-for-byte, rewritten entries must encode cleanly,
 * and truly truncated pools must still fail gracefully.
 * args: baseIn outClone
 */
public class TestStage21 {
    static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("OK: " + m);
    }

    static byte[] concat(byte[]... parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p);
        return out.toByteArray();
    }

    static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    static void writeLen8(ByteArrayOutputStream out, int n) {
        if (n < 0x80) out.write(n);
        else { out.write(0x80 | (n >> 8)); out.write(n & 0xff); }
    }

    static byte[] utf8Entry(byte[] payload, int charCount) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeLen8(out, charCount);
        writeLen8(out, payload.length);
        out.write(payload);
        out.write(0);
        return out.toByteArray();
    }

    static byte[] utf8Entry(String s) throws Exception {
        return utf8Entry(s.getBytes(StandardCharsets.UTF_8), s.length());
    }

    static byte[] pool(List<byte[]> entries, boolean utf8, boolean sorted,
                       byte[] styleData) throws Exception {
        int styleCount = styleData.length > 0 ? 1 : 0;
        ByteArrayOutputStream blob = new ByteArrayOutputStream();
        int[] offsets = new int[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            offsets[i] = blob.size();
            blob.write(entries.get(i));
        }
        while ((blob.size() & 3) != 0) blob.write(0);
        int stringsStart = 28 + (entries.size() + styleCount) * 4;
        int stylesStart = styleData.length > 0
                ? stringsStart + blob.size() : 0;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Le.writeU16(out, 0x0001);
        Le.writeU16(out, 28);
        Le.writeI32(out, stringsStart + blob.size() + styleData.length);
        Le.writeI32(out, entries.size());
        Le.writeI32(out, styleCount);
        Le.writeI32(out, (utf8 ? 0x100 : 0) | (sorted ? 1 : 0));
        Le.writeI32(out, stringsStart);
        Le.writeI32(out, stylesStart);
        for (int o : offsets) Le.writeI32(out, o);
        if (styleCount > 0) Le.writeI32(out, 0);
        out.write(blob.toByteArray());
        out.write(styleData);
        return out.toByteArray();
    }

    static boolean contains(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    public static void main(String[] args) throws Exception {
        byte[] invalid = concat(ascii("bad"),
                new byte[]{(byte) 0xc0, (byte) 0x80, (byte) 0xff,
                        (byte) 0x80},
                ascii("end"));
        byte[] cesu = new byte[]{(byte) 0xed, (byte) 0xa0, (byte) 0xbd,
                (byte) 0xed, (byte) 0xb8, (byte) 0x80};
        byte[] overlong = concat(ascii("a"),
                new byte[]{(byte) 0xc0, (byte) 0xaf}, ascii("b"));
        String emoji = "smile \uD83D\uDE00 com.example.source";
        StringBuilder longSb = new StringBuilder();
        for (int i = 0; i < 200; i++) longSb.append('x');
        longSb.append(" com.example.source.provider");
        String longString = longSb.toString();

        // Style span: name=0, firstChar=0, lastChar=4, END.
        ByteArrayOutputStream style = new ByteArrayOutputStream();
        Le.writeI32(style, 0);
        Le.writeI32(style, 0);
        Le.writeI32(style, 4);
        Le.writeI32(style, 0xffffffff);

        List<byte[]> entries = new ArrayList<>();
        entries.add(utf8Entry("com.example.source.provider"));
        entries.add(utf8Entry(invalid, 10));
        entries.add(utf8Entry(cesu, 2));
        entries.add(utf8Entry(overlong, 3));
        entries.add(utf8Entry(emoji));
        entries.add(utf8Entry(longString));
        byte[] poolBytes = pool(entries, true, true, style.toByteArray());

        StringPool parsed = StringPool.parse(poolBytes, 0);
        check(parsed.strings.size() == 6, "invalid UTF-8 pool parses");
        check(parsed.strings.get(1).contains("\uFFFD"),
                "invalid bytes decode with replacement for inspection");
        int rewrites = parsed.renamePackageDeep(
                "com.example.source", "com.example.source.echo1");
        check(rewrites >= 3, "package refs rewritten beside invalid strings: "
                + rewrites);
        byte[] rebuilt = parsed.build();
        StringPool again = StringPool.parse(rebuilt, 0);
        check("com.example.source.echo1.provider".equals(again.strings.get(0)),
                "provider string rewritten");
        check(again.strings.get(4).contains("com.example.source.echo1")
                        && again.strings.get(4).contains("\uD83D\uDE00"),
                "emoji + package string rewritten cleanly");
        check(again.strings.get(5).endsWith(
                        "com.example.source.echo1.provider")
                        && again.strings.get(5).length() > 127,
                "long >127 string rewritten (2-byte lengths)");
        check(contains(rebuilt, invalid),
                "untouched invalid UTF-8 payload byte-preserved");
        check(contains(rebuilt, cesu),
                "untouched CESU/modified UTF-8 payload byte-preserved");
        check(contains(rebuilt, overlong),
                "untouched overlong UTF-8 payload byte-preserved");
        check(contains(rebuilt, style.toByteArray()),
                "style span data preserved");

        // UTF-16 pool with an unpaired surrogate.
        ByteArrayOutputStream u16a = new ByteArrayOutputStream();
        Le.writeU16(u16a, 3);
        u16a.write(new byte[]{'a', 0, 0x3d, (byte) 0xd8, 'b', 0, 0, 0});
        ByteArrayOutputStream u16b = new ByteArrayOutputStream();
        String pkg = "com.example.source.provider";
        Le.writeU16(u16b, pkg.length());
        u16b.write(pkg.getBytes(StandardCharsets.UTF_16LE));
        u16b.write(0); u16b.write(0);
        byte[] u16Pool = pool(Arrays.asList(u16a.toByteArray(),
                u16b.toByteArray()), false, false, new byte[0]);
        StringPool p16 = StringPool.parse(u16Pool, 0);
        p16.renamePackageDeep("com.example.source",
                "com.example.source.echo1");
        byte[] rebuilt16 = p16.build();
        check(contains(rebuilt16, u16a.toByteArray()),
                "untouched UTF-16 unpaired-surrogate entry byte-preserved");
        check(StringPool.parse(rebuilt16, 0).strings.get(1)
                        .equals("com.example.source.echo1.provider"),
                "UTF-16 package string rewritten");

        // Truly truncated/corrupt pools still fail gracefully.
        byte[] truncated = poolBytes.clone();
        // First entry byte-length lies far beyond the chunk.
        int stringsStart = Le.i32(truncated, 20);
        truncated[stringsStart + 1] = (byte) 0xff;
        truncated[stringsStart + 2] = (byte) 0xff;
        boolean failed = false;
        try {
            StringPool.parse(truncated, 0);
        } catch (IllegalArgumentException expected) {
            failed = true;
        }
        check(failed, "truncated UTF-8 entry fails gracefully");

        byte[] noTerminator = poolBytes.clone();
        // Corrupt first entry terminator.
        int firstLen = noTerminator[stringsStart + 1] & 0xff;
        noTerminator[stringsStart + 2 + firstLen] = 0x41;
        failed = false;
        try {
            StringPool.parse(noTerminator, 0);
        } catch (IllegalArgumentException expected) {
            failed = true;
        }
        check(failed, "missing terminator fails gracefully");

        // Large synthetic pool: performance/memory sanity.
        List<byte[]> many = new ArrayList<>();
        for (int i = 0; i < 60000; i++) {
            if (i % 1000 == 0) {
                many.add(utf8Entry(concat(ascii("bad" + i),
                        new byte[]{(byte) 0xff, (byte) 0xfe}), 8));
            } else if (i % 1000 == 1) {
                many.add(utf8Entry("content://com.example.source.p/" + i));
            } else {
                many.add(utf8Entry("string number " + i
                        + " with some ordinary text"));
            }
        }
        long t0 = System.nanoTime();
        StringPool big = StringPool.parse(pool(many, true, false,
                new byte[0]), 0);
        int bigRewrites = big.renamePackageDeep(
                "com.example.source", "com.example.source.echo1");
        byte[] bigBuilt = big.build();
        StringPool bigAgain = StringPool.parse(bigBuilt, 0);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check(bigAgain.strings.size() == 60000 && bigRewrites == 60,
                "large pool 60000 strings, rewrites=" + bigRewrites);
        check(ms < 10000, "large pool parse+rename+build+reparse "
                + ms + "ms");
        System.out.println("large pool: " + bigBuilt.length
                + " bytes in " + ms + "ms");

        // Integration: inject invalid strings into the fixture arsc
        // global pool, then clone end to end.
        File in = new File(args[0]);
        File out = new File(args[1]);
        byte[] arsc;
        List<String> names = new ArrayList<>();
        List<byte[]> contents = new ArrayList<>();
        try (ZipFile zf = new ZipFile(in)) {
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            byte[] found = null;
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                byte[] data = zf.getInputStream(e).readAllBytes();
                names.add(e.getName());
                contents.add(data);
                if ("resources.arsc".equals(e.getName())) found = data;
            }
            arsc = found;
        }
        check(arsc != null, "fixture has resources.arsc");
        int headerSize = Le.u16(arsc, 2);
        int poolOff = headerSize;
        int poolSize = Le.i32(arsc, poolOff + 4);
        StringPool orig = StringPool.parse(arsc, poolOff);
        List<byte[]> injected = new ArrayList<>();
        for (String s : orig.strings) injected.add(utf8Entry(s));
        injected.add(utf8Entry(invalid, 10));
        injected.add(utf8Entry(cesu, 2));
        injected.add(utf8Entry(emoji));
        injected.add(utf8Entry(longString));
        byte[] newPool = pool(injected, true, false, new byte[0]);
        byte[] newArsc = concat(
                Arrays.copyOfRange(arsc, 0, poolOff),
                newPool,
                Arrays.copyOfRange(arsc, poolOff + poolSize, arsc.length));
        // Fix ResTable size.
        Le.putI32(newArsc, 4, newArsc.length);

        File modified = File.createTempFile("stage21-in", ".apk");
        modified.deleteOnExit();
        try (ZipOutputStream zos = new ZipOutputStream(
                new FileOutputStream(modified))) {
            for (int i = 0; i < names.size(); i++) {
                zos.putNextEntry(new ZipEntry(names.get(i)));
                zos.write("resources.arsc".equals(names.get(i))
                        ? newArsc : contents.get(i));
                zos.closeEntry();
            }
        }

        CloneEngine.Metadata m = CloneEngine.readMetadata(modified);
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Testo";
        opts.stringEdits.put("welcome", "Edited \uD83D\uDE00");
        SigningKeyFile.Holder holder = SigningKeyFile.generate();
        CloneOptions.Result result = CloneEngine.cloneApk(modified, out,
                m.packageName, CloneLogic.echoPackage(m.packageName, 1),
                opts, holder.key, holder.cert);
        check(out.length() > 0, "clone with invalid UTF-8 pool succeeds");
        CloneEngine.Metadata m2 = CloneEngine.readMetadata(out);
        check("com.example.source.echo1".equals(m2.packageName),
                "cloned package is echo1: " + m2.packageName);

        byte[] outArsc;
        try (ZipFile zf = new ZipFile(out)) {
            outArsc = zf.getInputStream(
                    zf.getEntry("resources.arsc")).readAllBytes();
        }
        check(contains(outArsc, invalid),
                "clone arsc preserves invalid UTF-8 bytes");
        check(contains(outArsc, cesu),
                "clone arsc preserves CESU bytes");
        check(contains(outArsc, ascii("com.example.source.echo1")),
                "clone arsc contains rewritten package");
        check(!contains(outArsc, ascii("com.example.source.fileprovider")),
                "clone arsc no longer contains original authority");
        check(contains(outArsc,
                        "Edited \uD83D\uDE00".getBytes(StandardCharsets.UTF_8)),
                "string edit with emoji encoded cleanly");
        System.out.println("clone rewrites=" + result.referenceRewrites
                + " warnings=" + result.warnings);
        System.out.println("STAGE21 TEST OK");
    }
}
