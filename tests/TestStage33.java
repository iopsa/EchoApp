package echo.celestine.app.engine;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 0.27.9 Twitter-like split custom-icon regression. Device evidence
 * (2026-12-30): a Twitter split clone (6 parts) showed the correct
 * custom icon on the EchoApp card but a tiny blurred blob in the
 * Android installer dialog. Fixture: base with adaptive icon
 * (inset foreground + monochrome), obfuscated resource names and
 * tiny legacy stub mipmaps (8px/12px); density split whose manifest
 * declares no icon and whose table carries the xxhdpi/xxxhdpi icon
 * configs. Before the fix the split part never repointed its icon
 * resource (fallbackApplied=0) and per-entry replacement shrank
 * the picked image to stub entry sizes.
 * args: twitlikeBaseApk twitlikeSplitApk outDir keystore
 */
public class TestStage33 {
    private static PrivateKey key;
    private static X509Certificate cert;
    private static File outDir;
    private static int checks;

    private static byte[] entry(File apk, String name) throws Exception {
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry e = zip.getEntry(name);
            if (e == null) return null;
            try (java.io.InputStream in = zip.getInputStream(e)) {
                return in.readAllBytes();
            }
        }
    }

    private static void check(boolean c, String m) {
        if (!c) throw new AssertionError("FAIL: " + m);
        checks++;
        System.out.println("OK: " + m);
    }

    private static CloneOptions.Result clone(File in, String outName,
                                             CloneOptions opts)
            throws Exception {
        CloneEngine.Metadata m = CloneEngine.readMetadata(in);
        return CloneEngine.cloneApk(in, new File(outDir, outName),
                m.packageName, m.packageName + ".echo1", opts, key, cert);
    }

    private static Set<String> iconPaths(File apk, Set<Integer> ids)
            throws Exception {
        Map<Integer, List<String>> map = Arsc.filePathsForResIds(
                entry(apk, "resources.arsc"), ids);
        Set<String> out = new HashSet<>();
        for (List<String> ps : map.values()) out.addAll(ps);
        return out;
    }

    private static PngIcon.Image syntheticIcon() {
        PngIcon.Image img = new PngIcon.Image(1600, 1600);
        int cream = 0xfff3e9d2, red = 0xffe63a1e, black = 0xff141414;
        for (int y = 0; y < 1600; y++) {
            for (int x = 0; x < 1600; x++) {
                int c = cream;
                double dx = x - 800, dy = y - 800;
                if (dx * dx + dy * dy < 480.0 * 480.0) c = red;
                if (Math.abs(dx - dy) < 95 && Math.abs(dx) < 470
                        && Math.abs(dy) < 470) c = black;
                if (Math.abs(dx + dy) < 95 && Math.abs(dx) < 470
                        && Math.abs(dy) < 470) c = black;
                img.argb[y * 1600 + x] = c;
            }
        }
        return img;
    }

    private static boolean creamCorner(PngIcon.Image img) {
        int corner = img.argb[4 * img.w + 4];
        return ((corner >>> 24) & 0xff) == 255
                && ((corner >> 16) & 0xff) > 235
                && ((corner >> 8) & 0xff) > 220
                && (corner & 0xff) > 185 && corner != 0xffffffff;
    }

    private static boolean blackCenter(PngIcon.Image img) {
        int center = img.argb[(img.h / 2) * img.w + img.w / 2];
        return ((center >> 16) & 0xff) < 60
                && ((center >> 8) & 0xff) < 60;
    }

    public static void main(String[] args) throws Exception {
        File base = new File(args[0]);
        File split = new File(args[1]);
        outDir = new File(args[2]);
        outDir.mkdirs();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[3])) {
            ks.load(in, "testpass".toCharArray());
        }
        key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        cert = (X509Certificate) ks.getCertificate("test");

        byte[] replacement = PngIcon.encode(syntheticIcon());
        Set<Integer> iconIds = CloneEngine.manifestIconResIds(base);
        check(!iconIds.isEmpty(), "base manifest icon ids found: "
                + iconIds);
        check(CloneEngine.manifestIconResIds(split).isEmpty(),
                "density split manifest declares no icon");

        // Clone exactly like the bridge: base with full options,
        // split with forSplit(), known icon ids carried over.
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Twitard";
        opts.replacementIconPng = replacement;
        opts.knownIconResIds.addAll(iconIds);
        CloneOptions.Result rb = clone(base, "twit-base.apk", opts);
        CloneOptions.Result rs = clone(split, "twit-split.apk",
                opts.forSplit());
        File baseOut = new File(outDir, "twit-base.apk");
        File splitOut = new File(outDir, "twit-split.apk");
        System.out.println("base log=" + rb.log);
        System.out.println("split log=" + rs.log);

        check(rb.iconFallbackApplied >= 3,
                "base fallback repoints every icon config: "
                        + rb.iconFallbackApplied);
        check(rs.iconFallbackApplied >= 2,
                "split fallback repoints its icon configs too: "
                        + rs.iconFallbackApplied);
        Set<String> want = new HashSet<>();
        want.add("res/drawable-nodpi/echoapp_icon.png");
        check(iconPaths(baseOut, iconIds).equals(want),
                "base icon id resolves only to whole-icon PNG: "
                        + iconPaths(baseOut, iconIds));
        check(iconPaths(splitOut, iconIds).equals(want),
                "split icon id resolves only to whole-icon PNG: "
                        + iconPaths(splitOut, iconIds));

        // Whole-icon PNG in both parts: 512, full-bleed, sharp.
        for (File part : new File[]{baseOut, splitOut}) {
            PngIcon.Image img = PngIcon.decode(entry(part,
                    "res/drawable-nodpi/echoapp_icon.png"));
            check(img.w == 512 && img.h == 512,
                    part.getName() + " whole icon 512x512");
            check(creamCorner(img) && blackCenter(img),
                    part.getName() + " whole icon cream corner, "
                            + "black X center");
        }

        // Legacy layer files must not keep stub sizes: any config
        // or loader that still reaches them gets a sharp image.
        String[][] legacy = {
                {"twit-base.apk", "res/mipmap-mdpi-v4/a.png"},
                {"twit-base.apk", "res/mipmap-hdpi-v4/a.png"},
                {"twit-split.apk", "res/mipmap-xxhdpi-v4/a.png"},
                {"twit-split.apk", "res/mipmap-xxxhdpi-v4/a.png"}};
        for (String[] pair : legacy) {
            PngIcon.Image img = PngIcon.decode(
                    entry(new File(outDir, pair[0]), pair[1]));
            check(Math.min(img.w, img.h) >= 256,
                    pair[1] + " replacement kept sharp size "
                            + img.w + "x" + img.h);
            check(creamCorner(img) && blackCenter(img),
                    pair[1] + " shows custom icon, not original/stub");
        }

        // Direct anti-stub rule: 8x8 original entry.
        PngIcon.Image stub = new PngIcon.Image(8, 8);
        CloneOptions plain = new CloneOptions();
        byte[] processed = PngIcon.process(PngIcon.encode(stub), plain,
                syntheticIcon());
        PngIcon.Image proc = PngIcon.decode(processed);
        check(proc.w >= 256 && proc.h >= 256,
                "process() never shrinks replacement to stub size: "
                        + proc.w + "x" + proc.h);

        // Non-custom clone keeps the original icon structure.
        CloneOptions plainOpts = new CloneOptions();
        plainOpts.newLabel = "Twitard";
        plainOpts.knownIconResIds.addAll(iconIds);
        clone(base, "twit-plain-base.apk", plainOpts);
        clone(split, "twit-plain-split.apk", plainOpts.forSplit());
        File plainBase = new File(outDir, "twit-plain-base.apk");
        File plainSplit = new File(outDir, "twit-plain-split.apk");
        check(entry(plainBase,
                        "res/drawable-nodpi/echoapp_icon.png") == null,
                "non-custom clone adds no fallback icon entry");
        check(iconPaths(plainBase, iconIds).contains(
                        "res/mipmap-anydpi-v26/a.xml"),
                "non-custom base keeps adaptive icon: "
                        + iconPaths(plainBase, iconIds));
        PngIcon.Image origStub = PngIcon.decode(
                entry(plainBase, "res/mipmap-mdpi-v4/a.png"));
        check(origStub.w == 8 && origStub.h == 8,
                "non-custom legacy stub untouched");
        check(iconPaths(plainSplit, iconIds).contains(
                        "res/mipmap-xxhdpi-v4/a.png"),
                "non-custom split keeps its icon entries");

        // Tint-only still clones and processes icon layers.
        CloneOptions tint = new CloneOptions();
        tint.newLabel = "Twitard";
        tint.iconTintRgb = 0x3366ff;
        tint.knownIconResIds.addAll(iconIds);
        CloneOptions.Result rt = clone(base, "twit-tint.apk", tint);
        check(rt.iconFallbackApplied > 0
                        || rt.iconEntriesReplaced > 0
                        || rt.vectorEntriesRecolored > 0,
                "tint-only clone processes icon layers");

        System.out.println("TestStage33 checks=" + checks);
    }
}
