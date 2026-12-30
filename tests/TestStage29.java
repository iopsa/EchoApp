package echo.celestine.app.engine;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

/**
 * Stage 29 device feedback: edited Muse clone renamed to "Adudu"
 * but icon unchanged, toast "1 icon entry could not be processed
 * (unsupported form)". Fixtures cover the unsupported forms:
 * inset-wrapped vector foreground, layer-list + gradient vector
 * with a color-reference path, alias -> inset -> PNG chain, and
 * monochrome layers a replacement image never reaches.
 * args: insetApk gradientApk aliasApk outDir keystore
 */
public class TestStage29 {
    private static PrivateKey key;
    private static X509Certificate cert;
    private static File outDir;

    private static byte[] entry(File apk, String name) throws Exception {
        try (ZipFile zip = new ZipFile(apk)) {
            java.util.zip.ZipEntry e = zip.getEntry(name);
            if (e == null) return null;
            try (java.io.InputStream in = zip.getInputStream(e)) {
                return in.readAllBytes();
            }
        }
    }

    private static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("OK: " + m);
    }

    private static CloneOptions.Result clone(File in, String outName,
                                             CloneOptions opts)
            throws Exception {
        CloneEngine.Metadata m = CloneEngine.readMetadata(in);
        return CloneEngine.cloneApk(in, new File(outDir, outName),
                m.packageName, m.packageName + ".echo1", opts, key, cert);
    }

    /** Manifest icon res ids resolve to these paths in the clone. */
    private static String iconPaths(File apk) throws Exception {
        Set<Integer> ids = Axml.parse(entry(apk, "AndroidManifest.xml"))
                .iconResourceIds();
        Map<Integer, List<String>> paths = Arsc.filePathsForResIds(
                entry(apk, "resources.arsc"), ids);
        return paths.values().toString();
    }

    public static void main(String[] args) throws Exception {
        File inset = new File(args[0]);
        File gradient = new File(args[1]);
        File alias = new File(args[2]);
        outDir = new File(args[3]);
        outDir.mkdirs();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[4])) {
            ks.load(in, "testpass".toCharArray());
        }
        key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        cert = (X509Certificate) ks.getCertificate("test");

        // --- inset foreground + tint: inner vector recolored ---
        CloneOptions tint = new CloneOptions();
        tint.newLabel = "Adudu";
        tint.iconTintRgb = 0x00FF00;
        CloneOptions.Result r = clone(inset, "inset-tint.apk", tint);
        File insetTint = new File(outDir, "inset-tint.apk");
        System.out.println("inset tint: processed=" + r.iconProcessedNames
                + " skipped=" + r.iconSkippedNames
                + " fallback=" + r.iconFallbackApplied
                + " warnings=" + r.warnings);
        check(r.iconEntriesSkipped == 0,
                "inset icon: nothing skipped on tint");
        check(!Arrays.equals(entry(inset, "res/drawable/fg_vector.xml"),
                entry(insetTint, "res/drawable/fg_vector.xml")),
                "inset inner vector recolored");
        check(!Arrays.equals(entry(inset, "res/drawable/mono.xml"),
                entry(insetTint, "res/drawable/mono.xml")),
                "monochrome vector recolored on tint");
        check(r.iconProcessedNames.contains("res/drawable/fg_inset.xml"),
                "inset wrapper counted processed");

        // --- inset + replacement + monochrome: whole-icon fallback ---
        CloneOptions repl = new CloneOptions();
        repl.newLabel = "Adudu";
        repl.replacementIconPng = entry(alias,
                "res/drawable-xxxhdpi-v4/fg_png.png");
        repl.iconBadgeNumber = 1;
        CloneOptions.Result rr = clone(inset, "inset-replace.apk", repl);
        File insetRepl = new File(outDir, "inset-replace.apk");
        System.out.println("inset replace: fallback="
                + rr.iconFallbackApplied + " skipped="
                + rr.iconEntriesSkipped + " log=" + rr.log);
        check(rr.iconFallbackApplied >= 1,
                "replacement+monochrome uses whole-icon fallback");
        check(rr.iconEntriesSkipped == 0,
                "fallback: nothing skipped");
        check(entry(insetRepl, "res/drawable-nodpi/echoapp_icon.png") != null
                && PngIcon.isPng(entry(insetRepl, "res/drawable-nodpi/echoapp_icon.png")),
                "fallback PNG entry added");
        check(iconPaths(insetRepl).contains("res/drawable-nodpi/echoapp_icon.png"),
                "manifest icon+roundIcon resolve to fallback PNG: "
                        + iconPaths(insetRepl));
        check(rr.log.toString().contains("whole-icon fallback")
                && rr.log.toString().contains("monochrome"),
                "log explains fallback incl monochrome");

        // --- layer-list gradient + tint: stops + color ref ---
        CloneOptions gt = new CloneOptions();
        gt.newLabel = "Grad";
        gt.iconTintRgb = 0xFF8800;
        CloneOptions.Result gr = clone(gradient, "gradient-tint.apk", gt);
        File gradTint = new File(outDir, "gradient-tint.apk");
        System.out.println("gradient tint: processed="
                + gr.iconProcessedNames + " skipped="
                + gr.iconSkippedNames + " colorRefs="
                + gr.iconColorRefsRecolored + " warnings=" + gr.warnings);
        check(gr.iconEntriesSkipped == 0,
                "gradient icon: nothing skipped on tint");
        check(!Arrays.equals(entry(gradient, "res/drawable/$fg_gradient__0.xml"),
                entry(gradTint, "res/drawable/$fg_gradient__0.xml")),
                "gradient stops recolored");
        check(gr.iconColorRefsRecolored >= 1,
                "color-reference path recolored via arsc");
        check(!Arrays.equals(entry(gradient, "resources.arsc"),
                entry(gradTint, "resources.arsc")),
                "arsc changed (brand color recolored)");

        // --- gradient + badge: badge reaches vectors, no fallback ---
        CloneOptions gb = new CloneOptions();
        gb.newLabel = "GradBadge";
        gb.iconBadgeNumber = 2;
        CloneOptions.Result gbr = clone(gradient, "gradient-badge.apk", gb);
        System.out.println("gradient badge: badge=" + gbr.vectorBadgeApplied
                + " skipped=" + gbr.iconSkippedNames
                + " fallback=" + gbr.iconFallbackApplied);
        check(gbr.vectorBadgeApplied >= 1, "badge applied to vectors");
        check(gbr.iconEntriesSkipped == 0,
                "gradient badge: nothing skipped");

        // --- alias -> inset -> PNG + tint/replace ---
        CloneOptions at = new CloneOptions();
        at.newLabel = "Alias";
        at.iconTintRgb = 0x0000FF;
        CloneOptions.Result ar = clone(alias, "alias-tint.apk", at);
        File aliasTint = new File(outDir, "alias-tint.apk");
        System.out.println("alias tint: processed=" + ar.iconProcessedNames
                + " skipped=" + ar.iconSkippedNames
                + " warnings=" + ar.warnings);
        check(ar.iconEntriesSkipped == 0, "alias chain: nothing skipped");
        check(!Arrays.equals(
                entry(alias, "res/drawable-xxxhdpi-v4/fg_png.png"),
                entry(aliasTint, "res/drawable-xxxhdpi-v4/fg_png.png")),
                "alias inner PNG tinted");

        CloneOptions arp = new CloneOptions();
        arp.newLabel = "AliasRepl";
        arp.replacementIconPng = entry(alias,
                "res/drawable-xxxhdpi-v4/fg_png.png");
        arp.iconTintRgb = 0xFF0000;
        CloneOptions.Result arr = clone(alias, "alias-replace.apk", arp);
        System.out.println("alias replace: processed="
                + arr.iconProcessedNames + " skipped="
                + arr.iconSkippedNames + " fallback="
                + arr.iconFallbackApplied);
        check(arr.iconEntriesSkipped == 0,
                "alias replacement: nothing skipped");

        System.out.println("TestStage29 PASSED");
    }
}
