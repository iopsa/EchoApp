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
 * 0.27.18 stamp v2: compact options note + clone name in the
 * clone base manifest (echoapp.options / echoapp.name), so a
 * reinstalled EchoApp restores options and updates from the note.
 * No icon image, no key material. Splits stay unstamped.
 * args: sampleApk splitApk outDir keystore
 */
public class TestStage40 {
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

    private static List<String> metaDataNames(File apk) throws Exception {
        Axml axml = Axml.parse(entry(apk, "AndroidManifest.xml"));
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
        int srcMeta = metaDataNames(sample).size();

        String stampOptions = "{\"preset\":\"balanced\","
                + "\"nativeHooksMode\":\"essential\",\"slimClone\":true,"
                + "\"iconBadgeNumber\":1,\"usePickedIcon\":false}";
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Twitard";
        opts.stampName = "Twitard";
        opts.stampOptions = stampOptions;

        // --- single clone: stamp v2 written + read back ---
        File clone1 = new File(outDir, "note-echo1.apk");
        CloneEngine.cloneApk(sample, clone1, src.packageName,
                src.packageName + ".echo1", opts, key, cert);
        CloneEngine.Metadata m1 = CloneEngine.readMetadata(clone1);
        check(m1.echoStamped && stampOptions.equals(m1.echoStampOptions),
                "stamp options round-trip verbatim");
        check("Twitard".equals(m1.echoStampName),
                "stamp clone name read back");
        check(!m1.echoStampOptions.contains("data:image"),
                "stamp carries no icon image");
        List<String> meta1 = metaDataNames(clone1);
        check(countName(meta1, Axml.STAMP_OPTIONS) == 1
                        && countName(meta1, Axml.STAMP_NAME) == 1
                        && meta1.size() == srcMeta + 5,
                "existing meta-data kept, stamp v2 added once ("
                        + srcMeta + " -> " + meta1.size() + ")");

        // --- edit/re-clone: stamp overwritten, never duplicated ---
        CloneOptions edit = new CloneOptions();
        edit.newLabel = "Twitard Baru";
        edit.stampName = "Twitard Baru";
        edit.stampOptions = "{\"preset\":\"privacy\"}";
        File clone1b = new File(outDir, "note-echo1-edit.apk");
        CloneEngine.cloneApk(clone1, clone1b, src.packageName + ".echo1",
                src.packageName + ".echo2", edit, key, cert);
        CloneEngine.Metadata m1b = CloneEngine.readMetadata(clone1b);
        check("{\"preset\":\"privacy\"}".equals(m1b.echoStampOptions)
                        && "Twitard Baru".equals(m1b.echoStampName),
                "edit overwrites stamp options/name");
        check(metaDataNames(clone1b).size() == meta1.size(),
                "edit does not duplicate stamp entries");

        // --- split part: never stamped, even with note options ---
        CloneEngine.Metadata sm = CloneEngine.readMetadata(split);
        CloneOptions splitOpts = opts.forSplit();
        splitOpts.stampOptions = stampOptions;
        splitOpts.stampName = "Twitard";
        File splitClone = new File(outDir, "note-split.apk");
        CloneEngine.cloneApk(split, splitClone, sm.packageName,
                sm.packageName + ".echo1", splitOpts, key, cert);
        CloneEngine.Metadata ms = CloneEngine.readMetadata(splitClone);
        check(!ms.echoStamped && ms.echoStampOptions == null
                        && metaDataNames(splitClone).stream()
                                .noneMatch(Axml::isStampKey),
                "split part carries no stamp v2");

        // --- merged clone: stamp v2 once ---
        File signedBase = new File(outDir, "note-signed-base.apk");
        File signedSplit = new File(outDir, "note-signed-split.apk");
        CloneEngine.signApkCopy(sample, signedBase, key, cert);
        CloneEngine.signApkCopy(split, signedSplit, key, cert);
        CloneOptions mergeOpts = new CloneOptions();
        mergeOpts.mergeSplits = true;
        mergeOpts.stampName = "Twitard";
        mergeOpts.stampOptions = stampOptions;
        File merged = new File(outDir, "note-merged.apk");
        CloneEngine.mergeCloneApks(List.of(signedBase, signedSplit),
                merged, src.packageName, src.packageName + ".echo1",
                mergeOpts, key, cert);
        CloneEngine.Metadata mm = CloneEngine.readMetadata(merged);
        check(stampOptions.equals(mm.echoStampOptions)
                        && countName(metaDataNames(merged),
                                Axml.STAMP_OPTIONS) == 1,
                "merged clone stamp v2 once");

        // --- oversized stamp options: dropped, clone still builds ---
        CloneOptions big = new CloneOptions();
        big.stampName = "Big";
        big.stampOptions = "{\"preset\":\"custom\",\"pad\":\""
                + "x".repeat(9000) + "\"}";
        File bigClone = new File(outDir, "note-big.apk");
        CloneEngine.cloneApk(sample, bigClone, src.packageName,
                src.packageName + ".echo2", big, key, cert);
        CloneEngine.Metadata mb = CloneEngine.readMetadata(bigClone);
        check(mb.echoStamped && mb.echoStampOptions == null
                        && "Big".equals(mb.echoStampName),
                "oversized stamp options dropped, name kept");

        System.out.println("TestStage40 checks=" + checks);
    }
}
