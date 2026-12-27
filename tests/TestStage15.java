import echo.celestine.app.engine.CloneBundle;
import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneLogic;
import echo.celestine.app.engine.CloneOptions;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import javax.imageio.ImageIO;

public class TestStage15 {
    private static byte[] entry(File apk, String name) throws Exception {
        try (ZipFile zip = new ZipFile(apk)) {
            java.util.zip.ZipEntry e = zip.getEntry(name);
            if (e == null) return null;
            try (java.io.InputStream in = zip.getInputStream(e)) {
                return in.readAllBytes();
            }
        }
    }

    private static boolean contains(byte[] data, String needle) {
        return data != null && (new String(data, StandardCharsets.ISO_8859_1).contains(needle)
                || new String(data, StandardCharsets.UTF_16LE).contains(needle));
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("OK: " + msg);
    }

    private static byte[] solidPng(int w, int h, int rgb) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) img.setRGB(x, y, 0xff000000 | rgb);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        // args: baseIn mergedOut adaptiveIn adaptiveOut splitIn keystore
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[5])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");

        File baseIn = new File(args[0]);
        File splitIn = new File(args[4]);
        CloneEngine.Metadata m = CloneEngine.readMetadata(baseIn);
        System.out.println("locales=" + m.locales + " splash=" + m.splashEntryCount);
        check(m.locales.contains("in"), "Indonesian locale discovered");
        check(m.splashEntryCount >= 2, "splash entries discovered");

        // --- Merge base+split into one APK, with splash + locale ---
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Source #1";
        opts.mergeSplits = true;
        opts.splashColorRgb = 0xE02020;
        opts.forceLocale = "in";
        File merged = new File(args[1]);
        // Merge requires signed parts (engine signer check): sign
        // the unsigned fixtures with the test key first.
        File signedBase = new File(merged.getParentFile(), "stage15-signed-base.apk");
        File signedSplit = new File(merged.getParentFile(), "stage15-signed-split.apk");
        CloneEngine.signApkCopy(baseIn, signedBase, key, cert);
        CloneEngine.signApkCopy(splitIn, signedSplit, key, cert);
        CloneOptions.Result r = CloneEngine.mergeCloneApks(
                List.of(signedBase, signedSplit), merged, m.packageName,
                CloneLogic.echoPackage(m.packageName, 1), opts, key, cert);
        System.out.println("merge parts=" + r.mergedParts + " entries=" + r.mergedEntries
                + " dup=" + r.mergedDuplicatesResolved + " splash=" + r.splashEntriesPatched
                + " locale=" + r.localeStringsForced + " warnings=" + r.warnings);
        check(r.mergedParts == 2, "merged 2 parts");
        check(entry(merged, "res/drawable/split_banner.png") != null,
                "split-only drawable in merged APK");
        check(entry(merged, "lib/arm64-v8a/libsplit.so") != null,
                "split native lib in merged APK");
        check(contains(entry(merged, "lib/arm64-v8a/libsample.so"), "split-wins"),
                "duplicate native lib resolved to split");
        byte[] banner = entry(merged, "res/drawable/banner.png");
        byte[] splitBanner = entry(splitIn, "res/drawable/banner.png");
        check(java.util.Arrays.equals(banner, splitBanner),
                "duplicate drawable resolved to split resource");
        CloneEngine.Metadata mm = CloneEngine.readMetadata(merged);
        check(mm.splitName == null, "merged manifest has no split name");
        check("com.example.source.echo1".equals(mm.packageName),
                "merged package renamed: " + mm.packageName);
        check(mm.strings.stream().anyMatch(s -> s[0].equals("split_only")
                        && s[1].equals("Only in split")),
                "split string resource merged into arsc");
        check(mm.strings.stream().anyMatch(s -> s[0].equals("welcome")
                        && s[1].equals("Selamat datang di Source")),
                "forced locale welcome string: "
                        + mm.strings.stream().filter(s -> s[0].equals("welcome"))
                                .map(s -> s[1]).toList());
        check(r.localeStringsForced >= 1, "locale strings forced counted");
        check(r.splashEntriesPatched >= 1, "splash entries patched counted");
        check(mm.colors.stream().anyMatch(c -> c[0].equals("splash_color")
                        && c[1].equalsIgnoreCase("#FFE02020")),
                "splash color resource patched: "
                        + mm.colors.stream().filter(c -> c[0].equals("splash_color"))
                                .map(c -> c[1]).toList());
        check(entry(merged, "META-INF/CERT.RSA") != null,
                "merged clone has v1 signature files");
        check(r.warnings.stream().anyMatch(w -> w.contains("Merged split APK")),
                "merged warning present");

        // --- Splash image replacement on single APK ---
        CloneOptions splashOpts = new CloneOptions();
        splashOpts.newLabel = "Source #2";
        splashOpts.splashImagePng = solidPng(64, 64, 0x14B8A6);
        File splashOut = new File(merged.getParentFile(), "sample-stage15-splash.apk");
        CloneOptions.Result sr = CloneEngine.cloneApk(baseIn, splashOut, m.packageName,
                CloneLogic.echoPackage(m.packageName, 2), splashOpts, key, cert);
        check(sr.splashEntriesPatched >= 1, "splash image replaced");
        check(!java.util.Arrays.equals(
                        entry(splashOut, "res/drawable-xxxhdpi-v4/splash_image.png"),
                        entry(baseIn, "res/drawable-xxxhdpi-v4/splash_image.png")),
                "splash image bytes changed");

        // --- Adaptive background color + vector rotate/flip ---
        File adaptiveIn = new File(args[2]);
        CloneEngine.Metadata am = CloneEngine.readMetadata(adaptiveIn);
        CloneOptions ao = new CloneOptions();
        ao.newLabel = "Adaptive #1";
        ao.iconTintRgb = 0x009700;
        ao.iconRotateDegrees = 37;
        ao.iconFlipHorizontal = true;
        ao.webpCodec = (original, o, repl) -> original; // wiring only
        File adaptiveOut = new File(args[3]);
        CloneOptions.Result ar = CloneEngine.cloneApk(adaptiveIn, adaptiveOut,
                am.packageName, CloneLogic.echoPackage(am.packageName, 1),
                ao, key, cert);
        System.out.println("adaptive bg=" + ar.adaptiveBackgroundColorsRecolored
                + " vectorRecolored=" + ar.vectorEntriesRecolored
                + " vectorTransformed=" + ar.vectorEntriesTransformed
                + " warnings=" + ar.warnings);
        check(ar.adaptiveBackgroundColorsRecolored >= 1,
                "adaptive background color resource recolored");
        check(ar.vectorEntriesTransformed >= 1, "vector foreground transformed");
        CloneEngine.Metadata am2 = CloneEngine.readMetadata(adaptiveOut);
        check(am2.colors.stream().anyMatch(c -> c[0].equals("ic_launcher_background")
                        && !c[1].equalsIgnoreCase("#FF336699")),
                "background color value changed: "
                        + am2.colors.stream()
                                .filter(c -> c[0].equals("ic_launcher_background"))
                                .map(c -> c[1]).toList());
        byte[] vec = entry(adaptiveOut, "res/drawable/ic_launcher_foreground.xml");
        check(contains(vec, "group"), "vector wrapped in group transform");
        check(contains(vec, "rotation"), "vector group has rotation attr");
        check(contains(vec, "scaleX"), "vector group has scaleX flip attr");

        // --- Clone bundle round-trip ---
        File bundle = new File(merged.getParentFile(), "sample-stage15-bundle.zip");
        String recordsJson = "{\"app\":\"EchoApp\",\"kind\":\"clone-records\","
                + "\"records\":[{\"name\":\"Source\",\"pkg\":\"com.example.source.echo1\"}]}";
        int missing = CloneBundle.write(bundle, recordsJson, Map.of(
                "com.example.source.echo1", List.of(merged, new File("nope.apk"))));
        check(missing == 1, "bundle counts missing APK file");
        File destDir = new File(merged.getParentFile(), "bundle-import");
        CloneBundle.Imported imported = CloneBundle.read(bundle, destDir);
        check(recordsJson.equals(imported.recordsJson), "bundle records round-trip");
        // Incomplete parts keep their original index as a "" placeholder
        // (never renumbered), so the missing second part stays at index 1.
        check(imported.apkPaths.containsKey("com.example.source.echo1")
                        && imported.apkPaths.get("com.example.source.echo1").size() == 2
                        && new File(imported.apkPaths
                                .get("com.example.source.echo1").get(0)).exists()
                        && imported.apkPaths
                                .get("com.example.source.echo1").get(1).isEmpty()
                        && imported.incompleteParts
                                .getOrDefault("com.example.source.echo1", List.of())
                                .contains(1),
                "bundle APK extracted with incomplete placeholder: "
                        + imported.apkPaths);

        System.out.println("STAGE15 TEST OK");
    }
}
