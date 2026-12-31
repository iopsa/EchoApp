package echo.celestine.app.engine;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

/**
 * 0.27.17 metadata stamp + installed-clone detection logic:
 * every clone base manifest carries echoapp.clone /
 * echoapp.original_package / echoapp.clone_number meta-data so a
 * reinstalled EchoApp recognises installed clones offline.
 * args: sampleApk splitApk outDir keystore
 */
public class TestStage39 {
    private static int checks;

    private static void check(boolean c, String m) {
        if (!c) throw new AssertionError("FAIL: " + m);
        checks++;
        System.out.println("OK: " + m);
    }

    private static byte[] entry(File apk, String name) throws Exception {
        try (ZipFile zip = new ZipFile(apk)) {
            java.util.zip.ZipEntry e = zip.getEntry(name);
            if (e == null) return null;
            try (java.io.InputStream in = zip.getInputStream(e)) {
                return in.readAllBytes();
            }
        }
    }

    private static Axml manifest(File apk) throws Exception {
        return Axml.parse(entry(apk, "AndroidManifest.xml"));
    }

    /** Application-level meta-data names in document order. */
    private static List<String> metaDataNames(Axml axml) {
        List<String> out = new ArrayList<>();
        for (int ci : axml.startElements) {
            if (!"meta-data".equals(axml.elementName(ci))) continue;
            for (int[] at : axml.attributes(ci)) {
                if ("name".equals(axml.canonicalAttrName(at))) {
                    out.add(axml.attrValue(at));
                }
            }
        }
        return out;
    }

    private static long countName(List<String> names, String name) {
        return names.stream().filter(name::equals).count();
    }

    public static void main(String[] args) throws Exception {
        File sample = new File(args[0]);
        File split = new File(args[1]);
        File outDir = new File(args[2]);
        outDir.mkdirs();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[3])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test",
                "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");

        CloneEngine.Metadata src = CloneEngine.readMetadata(sample);
        check(!src.echoStamped, "original fixture carries no stamp");
        List<String> srcMeta = metaDataNames(manifest(sample));
        check(srcMeta.size() >= 1,
                "fixture already has meta-data (" + srcMeta.size() + ")");

        // --- single clone: stamp written, existing meta-data kept ---
        File clone2 = new File(outDir, "stamp-echo2.apk");
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Stamp Clone";
        CloneEngine.cloneApk(sample, clone2, src.packageName,
                src.packageName + ".echo2", opts, key, cert);
        CloneEngine.Metadata m2 = CloneEngine.readMetadata(clone2);
        check(m2.echoStamped, "clone stamp read back (echoapp.clone=1)");
        check(src.packageName.equals(m2.echoOriginalPackage),
                "stamp original package verbatim: "
                        + m2.echoOriginalPackage);
        check(m2.echoCloneNumber == 2,
                "stamp clone number 2, got " + m2.echoCloneNumber);
        List<String> meta2 = metaDataNames(manifest(clone2));
        check(countName(meta2, Axml.STAMP_CLONE) == 1
                        && countName(meta2, Axml.STAMP_ORIGINAL) == 1
                        && countName(meta2, Axml.STAMP_NUMBER) == 1,
                "each stamp key exactly once");
        check(meta2.size() == srcMeta.size() + 3,
                "existing meta-data kept, only stamp added ("
                        + srcMeta.size() + " -> " + meta2.size() + ")");

        // --- re-clone of a stamped clone: stamp overwritten ---
        File clone3 = new File(outDir, "stamp-echo3.apk");
        CloneEngine.cloneApk(clone2, clone3, src.packageName + ".echo2",
                src.packageName + ".echo3", new CloneOptions(), key, cert);
        CloneEngine.Metadata m3 = CloneEngine.readMetadata(clone3);
        check(m3.echoStamped
                        && (src.packageName + ".echo2")
                            .equals(m3.echoOriginalPackage)
                        && m3.echoCloneNumber == 3,
                "re-clone stamp overwritten with new original/number");
        List<String> meta3 = metaDataNames(manifest(clone3));
        check(meta3.size() == meta2.size()
                        && countName(meta3, Axml.STAMP_CLONE) == 1,
                "re-clone does not duplicate stamp entries");

        // --- custom package name: stamp still identifies clone ---
        File custom = new File(outDir, "stamp-custom.apk");
        CloneEngine.cloneApk(sample, custom, src.packageName,
                "com.example.customclone", new CloneOptions(), key, cert);
        CloneEngine.Metadata mc = CloneEngine.readMetadata(custom);
        check(mc.echoStamped
                        && src.packageName.equals(mc.echoOriginalPackage)
                        && mc.echoCloneNumber == -1,
                "custom-package clone stamped (no number entry)");

        // --- split part: never stamped ---
        CloneEngine.Metadata sm = CloneEngine.readMetadata(split);
        File splitClone = new File(outDir, "stamp-split.apk");
        CloneEngine.cloneApk(split, splitClone, sm.packageName,
                sm.packageName + ".echo1",
                new CloneOptions().forSplit(), key, cert);
        CloneEngine.Metadata ms = CloneEngine.readMetadata(splitClone);
        check(!ms.echoStamped, "split part carries no stamp");
        check(metaDataNames(manifest(splitClone)).stream()
                        .noneMatch(Axml::isStampKey),
                "split manifest has no stamp keys");

        // --- merged clone: stamp once in merged base ---
        File signedBase = new File(outDir, "stamp-signed-base.apk");
        File signedSplit = new File(outDir, "stamp-signed-split.apk");
        CloneEngine.signApkCopy(sample, signedBase, key, cert);
        CloneEngine.signApkCopy(split, signedSplit, key, cert);
        CloneOptions mergeOpts = new CloneOptions();
        mergeOpts.mergeSplits = true;
        File merged = new File(outDir, "stamp-merged.apk");
        CloneEngine.mergeCloneApks(List.of(signedBase, signedSplit),
                merged, src.packageName, src.packageName + ".echo1",
                mergeOpts, key, cert);
        CloneEngine.Metadata mm = CloneEngine.readMetadata(merged);
        check(mm.echoStamped
                        && src.packageName.equals(mm.echoOriginalPackage)
                        && mm.echoCloneNumber == 1,
                "merged clone stamped once with number 1");
        check(countName(metaDataNames(manifest(merged)),
                        Axml.STAMP_CLONE) == 1,
                "merged manifest stamp not duplicated by transplant");

        // --- detection logic (pure) ---
        String[] parsed = AppListLogic.parseEchoClone(
                "com.whatsapp.echo12");
        check(parsed != null && "com.whatsapp".equals(parsed[0])
                        && "12".equals(parsed[1]),
                "parseEchoClone splits original and number");
        check(AppListLogic.parseEchoClone("com.whatsapp") == null,
                "plain package is not a clone");
        check(AppListLogic.parseEchoClone("com.whatsapp.echo0") == null,
                "echo0 rejected");
        check(AppListLogic.parseEchoClone("com.whatsapp.echo01") == null,
                "leading-zero echo number rejected");
        check(AppListLogic.parseEchoClone("echo.celestine.app") == null,
                "EchoApp itself never parses as clone");
        check(AppListLogic.parseEchoClone("app.echo1") == null,
                "single-segment original rejected");
        check(AppListLogic.isDetectedClone("com.whatsapp.echo1", false),
                "pre-stamp clone detected by suffix");
        check(AppListLogic.isDetectedClone("com.example.custom", true),
                "stamped custom-package clone detected by stamp");
        check(!AppListLogic.isDetectedClone("com.example.custom", false),
                "unstamped non-echo package not detected");
        check(!AppListLogic.isDetectedClone("echo.celestine.app", true),
                "EchoApp excluded even if stamped");
        check(Axml.echoCloneNumberOf("a.b.echo999") == 999
                        && Axml.echoCloneNumberOf("a.b") == -1,
                "echoCloneNumberOf bounds");

        System.out.println("TestStage39 checks=" + checks);
    }
}
