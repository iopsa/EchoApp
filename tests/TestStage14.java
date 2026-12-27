import echo.celestine.app.engine.CloneEngine;
import echo.celestine.app.engine.CloneLogic;
import echo.celestine.app.engine.CloneOptions;
import echo.celestine.app.engine.SigningKeyFile;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.zip.ZipFile;

import javax.imageio.ImageIO;

public class TestStage14 {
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

    private static int[] pngSize(byte[] png) {
        int w = ((png[16] & 0xff) << 24) | ((png[17] & 0xff) << 16)
                | ((png[18] & 0xff) << 8) | (png[19] & 0xff);
        int h = ((png[20] & 0xff) << 24) | ((png[21] & 0xff) << 16)
                | ((png[22] & 0xff) << 8) | (png[23] & 0xff);
        return new int[]{w, h};
    }

    public static void main(String[] args) throws Exception {
        // args: sampleIn sampleOut splitIn splitOut keystore
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[4])) {
            ks.load(in, "testpass".toCharArray());
        }
        PrivateKey key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        X509Certificate cert = (X509Certificate) ks.getCertificate("test");

        File in = new File(args[0]);
        CloneEngine.Metadata m = CloneEngine.readMetadata(in);
        System.out.println("intentFilters=" + m.intentFilters.size()
                + " drawables=" + m.drawables.size());
        for (String[] f : m.intentFilters) {
            System.out.println(" filter " + f[0] + " actions=" + f[3]
                    + " categories=" + f[4] + " data=" + f[5]
                    + " deep=" + f[6] + " launcher=" + f[7]);
        }
        for (String[] d : m.drawables) System.out.println(" drawable " + d[0] + " " + d[1]);
        check(m.intentFilters.size() == 3, "3 intent filters discovered");
        check(m.intentFilters.stream().anyMatch(f -> "1".equals(f[7])),
                "launcher filter flagged");
        String deepKey = m.intentFilters.stream()
                .filter(f -> "1".equals(f[6])).map(f -> f[0]).findFirst().orElse(null);
        check(deepKey != null, "deep-link filter flagged: " + deepKey);
        check(m.drawables.stream().anyMatch(d -> d[0].equals("res/drawable/banner.png")),
                "banner drawable discovered");
        check(m.drawables.stream().anyMatch(
                d -> d[0].equals("res/drawable-xxxhdpi-v4/banner.png")),
                "xxxhdpi banner drawable discovered");
        check(m.drawables.stream().noneMatch(d -> d[0].contains("launcher")),
                "launcher icons are not listed as drawables");

        // --- Run 1: remove deep-link filter + replace drawables ---
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Source #1";
        opts.removeDeepLinkFilters = true;
        byte[] red = solidPng(64, 64, 0xe02020);
        opts.drawableReplacements.put("res/drawable/banner.png", red);
        opts.drawableReplacements.put("res/drawable-xxxhdpi-v4/banner.png", red);
        opts.drawableReplacements.put("res/drawable/missing.png", red);
        File out = new File(args[1]);
        CloneOptions.Result r = CloneEngine.cloneApk(in, out, m.packageName,
                CloneLogic.echoPackage(m.packageName, 1), opts, key, cert);
        System.out.println("run1 filtersRemoved=" + r.intentFiltersRemoved
                + " drawablesReplaced=" + r.drawableEntriesReplaced
                + " warnings=" + r.warnings);
        check(r.intentFiltersRemoved == 1, "deep-link filter removed");
        check(r.drawableEntriesReplaced == 2, "2 drawable entries replaced");
        check(r.warnings.stream().anyMatch(w -> w.contains("drawable replacement")),
                "missing drawable warning present");
        CloneEngine.Metadata m2 = CloneEngine.readMetadata(out);
        check(m2.intentFilters.size() == 2, "clone has 2 intent filters left");
        check(m2.intentFilters.stream().noneMatch(f -> "1".equals(f[6])),
                "no deep-link filter in clone");
        check(m2.intentFilters.stream().anyMatch(f -> "1".equals(f[7])),
                "launcher filter kept in clone");
        byte[] banner = entry(out, "res/drawable/banner.png");
        byte[] bannerOrig = entry(in, "res/drawable/banner.png");
        check(banner != null && !java.util.Arrays.equals(banner, bannerOrig),
                "banner bytes changed");
        int[] size = pngSize(banner);
        int[] origSize = pngSize(bannerOrig);
        check(size[0] == origSize[0] && size[1] == origSize[1],
                "banner resized to entry dimensions " + size[0] + "x" + size[1]);
        // v1 signature files present (apksigner verifies schemes externally).
        check(entry(out, "META-INF/MANIFEST.MF") != null, "MANIFEST.MF present");
        check(entry(out, "META-INF/CERT.SF") != null, "CERT.SF present");
        check(entry(out, "META-INF/CERT.RSA") != null, "CERT.RSA present");
        check(contains(entry(out, "META-INF/CERT.SF"), "X-Android-APK-Signed: 2, 3"),
                "CERT.SF declares v2+v3");
        check(r.log.stream().anyMatch(l -> l.contains("v1 + v2 + v3")),
                "log mentions v1+v2+v3 signing");

        // --- Run 2: remove by key + scheme/host override kept filter ---
        CloneOptions opts2 = new CloneOptions();
        opts2.newLabel = "Source #2";
        opts2.intentScheme = "echoapp";
        opts2.intentHost = "clone.example";
        File out2 = new File(out.getParentFile(), "sample-stage14-scheme.apk");
        CloneOptions.Result r2 = CloneEngine.cloneApk(in, out2, m.packageName,
                CloneLogic.echoPackage(m.packageName, 2), opts2, key, cert);
        check(r2.intentFiltersRemoved == 0, "no filter removed in scheme run");
        CloneEngine.Metadata m3 = CloneEngine.readMetadata(out2);
        check(m3.intentFilters.stream().anyMatch(f -> f[5].contains("scheme=echoapp")
                && f[5].contains("host=clone.example")),
                "scheme/host override applied: "
                        + m3.intentFilters.stream().map(f -> f[5]).toList());

        CloneOptions opts3 = new CloneOptions();
        opts3.newLabel = "Source #3";
        opts3.removeIntentFilters.add(deepKey);
        File out3 = new File(out.getParentFile(), "sample-stage14-key.apk");
        CloneOptions.Result r3 = CloneEngine.cloneApk(in, out3, m.packageName,
                CloneLogic.echoPackage(m.packageName, 3), opts3, key, cert);
        check(r3.intentFiltersRemoved == 1, "filter removed by key " + deepKey);

        // --- Split part signed v1+v2+v3 too ---
        File splitIn = new File(args[2]);
        CloneEngine.Metadata sm = CloneEngine.readMetadata(splitIn);
        CloneOptions splitOpts = new CloneOptions();
        splitOpts.newLabel = "Source #1";
        File splitOut = new File(args[3]);
        CloneEngine.cloneApk(splitIn, splitOut, sm.packageName,
                CloneLogic.echoPackage(sm.packageName, 1),
                splitOpts.forSplit(), key, cert);
        check(entry(splitOut, "META-INF/CERT.RSA") != null,
                "split clone has v1 signature files");

        // --- Software-key clone signed v1+v2+v3 ---
        SigningKeyFile.Holder holder = SigningKeyFile.generate();
        File swOut = new File(out.getParentFile(), "sample-stage14-swkey.apk");
        CloneOptions opts4 = new CloneOptions();
        opts4.newLabel = "Source #1";
        CloneEngine.cloneApk(in, swOut, m.packageName,
                CloneLogic.echoPackage(m.packageName, 1), opts4,
                holder.key, holder.cert);
        check(entry(swOut, "META-INF/CERT.RSA") != null,
                "software-key clone has v1 signature files");

        System.out.println("STAGE14 TEST OK");
    }
}
