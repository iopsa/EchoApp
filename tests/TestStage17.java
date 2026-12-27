import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneOptions;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Stage 17 audit regression tests. args: baseIn splitIn keystore workDir */
public class TestStage17 {
    static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("OK: " + m);
    }
    interface Throwing { void run() throws Exception; }
    static void expectFail(Throwing t, String m) throws Exception {
        try { t.run(); } catch (Exception e) {
            System.out.println("OK: " + m + " (" + e.getClass().getSimpleName()
                    + ": " + e.getMessage() + ")");
            return;
        }
        throw new AssertionError("expected failure: " + m);
    }

    /** Copy a zip, optionally replacing one entry and/or appending entries. */
    static File rewriteZip(File in, File out, String replaceName, byte[] replaceData,
                           String[] extraNames, byte[][] extraData) throws Exception {
        try (ZipFile zf = new ZipFile(in);
             ZipOutputStream zo = new ZipOutputStream(new FileOutputStream(out))) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                zo.putNextEntry(new ZipEntry(e.getName()));
                if (e.getName().equals(replaceName)) zo.write(replaceData);
                else zf.getInputStream(e).transferTo(zo);
                zo.closeEntry();
            }
            if (extraNames != null) {
                for (int i = 0; i < extraNames.length; i++) {
                    zo.putNextEntry(new ZipEntry(extraNames[i]));
                    zo.write(extraData[i]);
                    zo.closeEntry();
                }
            }
        }
        return out;
    }

    /** Rebuild zip with raw STORED entries so duplicate names are possible. */
    static File rawAppend(File in, File out, String[] extraNames,
                          byte[][] extraData) throws Exception {
        java.util.List<String> names = new java.util.ArrayList<>();
        java.util.List<byte[]> datas = new java.util.ArrayList<>();
        try (ZipFile zf = new ZipFile(in)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                names.add(e.getName());
                datas.add(zf.getInputStream(e).readAllBytes());
            }
        }
        for (int i = 0; i < extraNames.length; i++) {
            names.add(extraNames[i]); datas.add(extraData[i]);
        }
        try (FileOutputStream fos = new FileOutputStream(out)) {
            long[] offsets = new long[names.size()];
            long pos = 0;
            for (int i = 0; i < names.size(); i++) {
                byte[] name = names.get(i).getBytes("UTF-8");
                byte[] data = datas.get(i);
                java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                crc.update(data);
                offsets[i] = pos;
                writeInt(fos, 0x04034b50); writeShort(fos, 20);
                writeShort(fos, 0x800); writeShort(fos, 0);
                writeShort(fos, 0); writeShort(fos, 0x21);
                writeInt(fos, (int) crc.getValue());
                writeInt(fos, data.length); writeInt(fos, data.length);
                writeShort(fos, name.length); writeShort(fos, 0);
                fos.write(name); fos.write(data);
                pos += 30 + name.length + data.length;
            }
            long cdStart = pos;
            for (int i = 0; i < names.size(); i++) {
                byte[] name = names.get(i).getBytes("UTF-8");
                byte[] data = datas.get(i);
                java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                crc.update(data);
                writeInt(fos, 0x02014b50); writeShort(fos, 20);
                writeShort(fos, 20); writeShort(fos, 0x800);
                writeShort(fos, 0); writeShort(fos, 0); writeShort(fos, 0x21);
                writeInt(fos, (int) crc.getValue());
                writeInt(fos, data.length); writeInt(fos, data.length);
                writeShort(fos, name.length); writeShort(fos, 0);
                writeShort(fos, 0); writeShort(fos, 0); writeShort(fos, 0);
                writeInt(fos, 0); writeInt(fos, (int) offsets[i]);
                fos.write(name);
                pos += 46 + name.length;
            }
            writeInt(fos, 0x06054b50); writeShort(fos, 0); writeShort(fos, 0);
            writeShort(fos, names.size()); writeShort(fos, names.size());
            writeInt(fos, (int) (pos - cdStart)); writeInt(fos, (int) cdStart);
            writeShort(fos, 0);
        }
        return out;
    }
    static void writeShort(FileOutputStream f, int v) throws Exception {
        f.write(v & 0xff); f.write((v >> 8) & 0xff);
    }
    static void writeInt(FileOutputStream f, int v) throws Exception {
        f.write(v & 0xff); f.write((v >> 8) & 0xff);
        f.write((v >> 16) & 0xff); f.write((v >> 24) & 0xff);
    }

    static boolean zipHas(File f, String name) throws Exception {
        try (ZipFile zf = new ZipFile(f)) { return zf.getEntry(name) != null; }
    }
    static String zipText(File f, String name) throws Exception {
        try (ZipFile zf = new ZipFile(f)) {
            ZipEntry e = zf.getEntry(name);
            return e == null ? null
                    : new String(zf.getInputStream(e).readAllBytes(), "UTF-8");
        }
    }

    public static void main(String[] args) throws Exception {
        File base = new File(args[0]), split = new File(args[1]);
        File work = new File(args[3]); work.mkdirs();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[2])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");
        CloneEngine.Metadata m = CloneEngine.readMetadata(base);
        String pkg = m.packageName, clonePkg = pkg + ".echo1";

        // K2/K4: garbage resources.arsc fails cleanly, no output shipped.
        File badArsc = rewriteZip(base, new File(work, "bad-arsc.apk"),
                "resources.arsc", new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, null, null);
        File out1 = new File(work, "out1.apk");
        expectFail(() -> CloneEngine.cloneApk(badArsc, out1, pkg, clonePkg,
                new CloneOptions(), key, cert), "garbage arsc clone fails");
        check(!out1.exists(), "no output after arsc failure");

        // K2: arsc chunk claiming a huge size must not OOM.
        byte[] huge = new byte[64];
        huge[0] = 0x02; huge[1] = 0x00;              // RES_TABLE_TYPE
        huge[2] = 12;                                // headerSize
        int sz = Integer.MAX_VALUE - 4;
        huge[4] = (byte) sz; huge[5] = (byte) (sz >> 8);
        huge[6] = (byte) (sz >> 16); huge[7] = (byte) (sz >> 24);
        File hugeArsc = rewriteZip(base, new File(work, "huge-arsc.apk"),
                "resources.arsc", huge, null, null);
        expectFail(() -> CloneEngine.cloneApk(hugeArsc, out1, pkg, clonePkg,
                new CloneOptions(), key, cert), "huge arsc chunk fails cleanly");
        check(!out1.exists(), "no output after huge arsc failure");

        // K4 merge variant: merge failure is MergeFailedException (fallback).
        CloneOptions mo = new CloneOptions(); mo.mergeSplits = true;
        try {
            CloneEngine.mergeCloneApks(List.of(badArsc, split),
                    new File(work, "merged-bad.apk"), pkg, clonePkg, mo, key, cert);
            throw new AssertionError("expected merge failure");
        } catch (CloneEngine.MergeFailedException e) {
            System.out.println("OK: bad arsc merge -> MergeFailedException");
        }

        // S-5: two bases / duplicate split names fail merge.
        File base2 = new File(work, "base2.apk");
        Files.copy(base.toPath(), base2.toPath());
        try {
            CloneEngine.mergeCloneApks(List.of(base, base2),
                    new File(work, "merged-2base.apk"), pkg, clonePkg,
                    new CloneOptions(), key, cert);
            throw new AssertionError("expected two-base merge failure");
        } catch (CloneEngine.MergeFailedException e) {
            System.out.println("OK: two bases -> MergeFailedException");
        }
        File split2 = new File(work, "split2.apk");
        Files.copy(split.toPath(), split2.toPath());
        try {
            CloneEngine.mergeCloneApks(List.of(base, split, split2),
                    new File(work, "merged-dupsplit.apk"), pkg, clonePkg,
                    new CloneOptions(), key, cert);
            throw new AssertionError("expected duplicate split failure");
        } catch (CloneEngine.MergeFailedException e) {
            System.out.println("OK: duplicate splitName -> MergeFailedException");
        }

        // S-6: services inline comments stripped on merge.
        File svcBase = rewriteZip(base, new File(work, "svc-base.apk"), null, null,
                new String[]{"META-INF/services/com.example.Plugin"},
                new byte[][]{"com.example.Alpha # main plugin\n".getBytes("UTF-8")});
        File svcSplit = rewriteZip(split, new File(work, "svc-split.apk"), null, null,
                new String[]{"META-INF/services/com.example.Plugin"},
                new byte[][]{"com.example.Beta # extra\n# full comment\n".getBytes("UTF-8")});
        File svcMerged = new File(work, "svc-merged.apk");
        File svcBaseSigned = new File(work, "svc-base-signed.apk");
        File svcSplitSigned = new File(work, "svc-split-signed.apk");
        CloneEngine.signApkCopy(svcBase, svcBaseSigned, key, cert);
        CloneEngine.signApkCopy(svcSplit, svcSplitSigned, key, cert);
        CloneEngine.mergeCloneApks(List.of(svcBaseSigned, svcSplitSigned), svcMerged,
                pkg, clonePkg, new CloneOptions(), key, cert);
        String svc = zipText(svcMerged, "META-INF/services/com.example.Plugin");
        check(svc != null && svc.contains("com.example.Alpha")
                && svc.contains("com.example.Beta") && !svc.contains("#"),
                "services merged without inline comments: " + svc);

        // S-7: invalid replacement icon/splash -> warning + original, success.
        CloneOptions badIcon = new CloneOptions();
        badIcon.replacementIconPng = new byte[]{9, 9, 9, 9};
        CloneOptions.Result r1 = CloneEngine.cloneApk(base, new File(work, "badicon.apk"),
                pkg, clonePkg, badIcon, key, cert);
        check(r1.warnings.stream().anyMatch(w -> w.toLowerCase().contains("icon")),
                "invalid replacement icon warns, clone succeeds");

        // Lows: duplicate entry warning + INDEX.LIST stripped.
        // ZipOutputStream refuses duplicates, so append raw stored entries
        // by rebuilding the archive manually.
        File dup = rawAppend(base, new File(work, "dup.apk"),
                new String[]{"META-INF/INDEX.LIST", "assets/dup.txt", "assets/dup.txt"},
                new byte[][]{"x".getBytes(), "one".getBytes(), "two".getBytes()});
        File dupOut = new File(work, "dup-out.apk");
        CloneOptions.Result r2 = CloneEngine.cloneApk(dup, dupOut, pkg, clonePkg,
                new CloneOptions(), key, cert);
        check(!zipHas(dupOut, "META-INF/INDEX.LIST"), "INDEX.LIST stripped");
        check(r2.duplicateEntriesSkipped >= 1, "duplicate entry counted");
        int dupCount = 0; String dupFirst = null;
        try (ZipFile zf = new ZipFile(dupOut)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.getName().equals("assets/dup.txt")) {
                    dupCount++;
                    if (dupFirst == null) dupFirst = new String(
                            zf.getInputStream(e).readAllBytes(), "UTF-8");
                }
            }
        }
        check(dupCount == 1 && "one".equals(dupFirst),
                "duplicate first-wins (count=" + dupCount + " first=" + dupFirst + ")");

        // Preset applied by engine + caller options not mutated (S-11).
        CloneOptions preset = new CloneOptions();
        preset.preset = "privacy";
        CloneOptions.Result r3 = CloneEngine.cloneApk(base, new File(work, "preset.apk"),
                pkg, clonePkg, preset, key, cert);
        check("privacy".equals(r3.presetApplied), "presetApplied reported");
        check(preset.allowBackup == null && preset.removePermissions.isEmpty(),
                "caller options unchanged after preset clone");
        CloneOptions unknown = new CloneOptions();
        unknown.preset = "nope";
        CloneOptions.Result r4 = CloneEngine.cloneApk(base, new File(work, "unknown.apk"),
                pkg, clonePkg, unknown, key, cert);
        check(r4.warnings.stream().anyMatch(w -> w.toLowerCase().contains("preset")),
                "unknown preset warns");

        // Version override range validation.
        CloneOptions badVer = new CloneOptions();
        badVer.versionCodeLong = -5;
        expectFail(() -> CloneEngine.cloneApk(base, new File(work, "badver.apk"),
                pkg, clonePkg, badVer, key, cert), "negative version override rejected");

        // Package validation relaxed to Android rules.
        File single = new File(work, "single.apk");
        CloneEngine.cloneApk(base, single, pkg, "echoapp",
                new CloneOptions(), key, cert);
        check("echoapp".equals(CloneEngine.readMetadata(single).packageName),
                "single-segment package accepted");
        expectFail(() -> CloneEngine.cloneApk(base, new File(work, "badpkg.apk"),
                pkg, "9bad.pkg", new CloneOptions(), key, cert),
                "digit-start package rejected");

        System.out.println("TestStage17 PASSED");
    }
}
