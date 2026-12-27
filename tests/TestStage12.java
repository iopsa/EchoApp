import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneLogic;
import echo.celestine.app.engine.CloneOptions;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.zip.ZipFile;

public class TestStage12 {
    private static byte[] entry(File apk, String name) throws Exception {
        try (ZipFile zip = new ZipFile(apk)) {
            java.util.zip.ZipEntry e = zip.getEntry(name);
            if (e == null) return null;
            try (java.io.InputStream in = zip.getInputStream(e)) {
                return in.readAllBytes();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        // args: adaptiveIn adaptiveOut baseIn splitIn baseOut splitOut keystore
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[6])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");

        // --- Adaptive icon fixture ---
        File adaptiveIn = new File(args[0]);
        CloneEngine.Metadata am = CloneEngine.readMetadata(adaptiveIn);
        System.out.println("adaptive meta: pkg=" + am.packageName
                + " adaptive=" + am.adaptiveIconCount
                + " png=" + am.iconEntryCount
                + " webp=" + am.webpIconCount
                + " vector=" + am.vectorIconCount);
        if (am.adaptiveIconCount < 1) throw new AssertionError("adaptive xml not detected");
        if (am.iconEntryCount < 2) throw new AssertionError("foreground/background PNG not counted");
        if (am.webpIconCount < 1) throw new AssertionError("webp foreground not counted");
        if (am.vectorIconCount < 1) throw new AssertionError("vector foreground not counted");

        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Adaptive #1";
        opts.iconTintRgb = 0x00FF00;
        opts.iconBadgeNumber = 1;
        // Fake platform WebP codec: proves engine wiring/counting on JVM.
        opts.webpCodec = (webp, o, repl) -> {
            byte[] out = Arrays.copyOf(webp, webp.length + 1);
            out[webp.length] = 0x42;
            return out;
        };
        File adaptiveOut = new File(args[1]);
        CloneOptions.Result r = CloneEngine.cloneApk(adaptiveIn, adaptiveOut,
                am.packageName, CloneLogic.echoPackage(am.packageName, 1), opts, key, cert);
        System.out.println("adaptive clone: replaced=" + r.iconEntriesReplaced
                + " adaptiveProcessed=" + r.adaptiveEntriesProcessed
                + " vectorRecolored=" + r.vectorEntriesRecolored
                + " skipped=" + r.iconEntriesSkipped + " warnings=" + r.warnings);
        if (r.adaptiveEntriesProcessed < 3)
            throw new AssertionError("adaptive parts not processed");
        if (r.vectorEntriesRecolored < 1)
            throw new AssertionError("vector foreground not recolored");
        if (r.iconEntriesReplaced < 3)
            throw new AssertionError("png+webp adaptive parts not replaced");
        byte[] fgBefore = entry(adaptiveIn, "res/mipmap-xxxhdpi-v4/ic_launcher_foreground.png");
        byte[] fgAfter = entry(adaptiveOut, "res/mipmap-xxxhdpi-v4/ic_launcher_foreground.png");
        if (fgBefore == null || fgAfter == null || Arrays.equals(fgBefore, fgAfter))
            throw new AssertionError("foreground PNG unchanged");
        byte[] vecBefore = entry(adaptiveIn, "res/drawable/ic_launcher_foreground.xml");
        byte[] vecAfter = entry(adaptiveOut, "res/drawable/ic_launcher_foreground.xml");
        if (vecBefore == null || vecAfter == null || Arrays.equals(vecBefore, vecAfter))
            throw new AssertionError("vector foreground unchanged");
        if (entry(adaptiveOut, "res/mipmap-anydpi-v26/ic_launcher.xml") == null)
            throw new AssertionError("adaptive icon xml missing in clone");

        // --- Split fixture pair ---
        if (!CloneLogic.isSplit("config.test")) throw new AssertionError("isSplit");
        if (CloneLogic.isSplit(null) || CloneLogic.isSplit("")) throw new AssertionError("isSplit empty");
        if (!"com.example.source.echo1.apk".equals(
                CloneLogic.partFileName("com.example.source.echo1", null)))
            throw new AssertionError("base part name");
        if (!"com.example.source.echo1-split-config.test.apk".equals(
                CloneLogic.partFileName("com.example.source.echo1", "config.test")))
            throw new AssertionError("split part name");

        File baseIn = new File(args[2]);
        File splitIn = new File(args[3]);
        CloneEngine.Metadata bm = CloneEngine.readMetadata(baseIn);
        CloneEngine.Metadata sm = CloneEngine.readMetadata(splitIn);
        System.out.println("split meta: base=" + bm.packageName + "/" + bm.splitName
                + " split=" + sm.packageName + "/" + sm.splitName);
        if (bm.splitName != null) throw new AssertionError("base should have no split name");
        if (!"config.test".equals(sm.splitName))
            throw new AssertionError("split name not read: " + sm.splitName);
        if (!bm.packageName.equals(sm.packageName))
            throw new AssertionError("split package mismatch");

        CloneOptions baseOpts = new CloneOptions();
        baseOpts.newLabel = "Source #1";
        baseOpts.iconTintRgb = 0x2563EB;
        File baseOut = new File(args[4]);
        File splitOut = new File(args[5]);
        CloneEngine.cloneApk(baseIn, baseOut, bm.packageName,
                CloneLogic.echoPackage(bm.packageName, 1), baseOpts, key, cert);
        CloneEngine.cloneApk(splitIn, splitOut, sm.packageName,
                CloneLogic.echoPackage(sm.packageName, 1), baseOpts.forSplit(), key, cert);
        CloneEngine.Metadata bm2 = CloneEngine.readMetadata(baseOut);
        CloneEngine.Metadata sm2 = CloneEngine.readMetadata(splitOut);
        System.out.println("split clone: base=" + bm2.packageName
                + " split=" + sm2.packageName + "/" + sm2.splitName);
        if (!"com.example.source.echo1".equals(bm2.packageName))
            throw new AssertionError("base clone package wrong");
        if (!"com.example.source.echo1".equals(sm2.packageName))
            throw new AssertionError("split clone package wrong");
        if (!"config.test".equals(sm2.splitName))
            throw new AssertionError("split name not preserved in clone");

        System.out.println("STAGE12 TEST OK");
    }
}
