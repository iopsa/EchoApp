package echo.celestine.app.engine;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 0.27.10 regression from the real device log (2026-12-30,
 * EchoApp 0.27.9, Twitter 12.54.3, 6 parts): base whole-icon
 * fallback succeeded, but split config.en and config.xxhdpi
 * warned "The edited fallback icon could not be repointed in
 * resources.arsc; the original icon layers were kept", and every
 * split warned "No replaceable launcher icon bitmap was found".
 * Fixture: twitlike density split whose resources.arsc is mutated
 * the way real split tables differ from the base table -- package
 * byte 0x7e instead of 0x7f and a trimmed type string pool (icon
 * type id has no name) -- plus a language-style split with no
 * icon entry at all. Before the fix the mutated split repointed
 * 0 entries; the language split warned as if the icon failed.
 * args: twitlikeBaseApk twitlikeSplitApk langSplitApk outDir keystore
 */
public class TestStage34 {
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

    /** Copy an APK with its resources.arsc mutated: package byte
     *  0x7e and type string pool count zeroed (trimmed pool). */
    private static File mutatedSplit(File in, String outName)
            throws Exception {
        File out = new File(outDir, outName);
        try (ZipFile zip = new ZipFile(in);
             ZipOutputStream zos = new ZipOutputStream(
                     new FileOutputStream(out))) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                byte[] bytes;
                try (java.io.InputStream is = zip.getInputStream(e)) {
                    bytes = is.readAllBytes();
                }
                if (e.getName().equals("resources.arsc")) {
                    bytes = mutateArsc(bytes);
                }
                zos.putNextEntry(new ZipEntry(e.getName()));
                zos.write(bytes);
                zos.closeEntry();
            }
        }
        return out;
    }

    private static byte[] mutateArsc(byte[] data) {
        byte[] out = data.clone();
        int headerSize = Le.u16(out, 2);
        int off = headerSize;
        while (off + 8 <= out.length) {
            int type = Le.u16(out, off);
            int size = Le.i32(out, off + 4);
            if (size < 8 || off > out.length - size) break;
            if (type == 0x0200) {
                // Package byte differs from the base table.
                Le.putI32(out, off + 8, 0x7e);
                int typeStringsOff = Le.i32(out, off + 268);
                // Trimmed type pool: no type names at all.
                Le.putI32(out, off + typeStringsOff + 8, 0);
            }
            off += size;
        }
        return out;
    }

    private static boolean anyWarning(CloneOptions.Result r,
                                      String needle) {
        for (String w : r.warnings) {
            if (w.contains(needle)) return true;
        }
        return false;
    }

    private static boolean anyLog(CloneOptions.Result r, String needle) {
        for (String w : r.log) {
            if (w.contains(needle)) return true;
        }
        return false;
    }

    public static void main(String[] args) throws Exception {
        File base = new File(args[0]);
        File split = new File(args[1]);
        File langSplit = new File(args[2]);
        outDir = new File(args[3]);
        outDir.mkdirs();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[4])) {
            ks.load(in, "testpass".toCharArray());
        }
        key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        cert = (X509Certificate) ks.getCertificate("test");

        byte[] replacement = PngIcon.encode(syntheticIcon());
        Set<Integer> iconIds = CloneEngine.manifestIconResIds(base);
        check(!iconIds.isEmpty(), "base manifest icon ids found");

        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Twitard";
        opts.replacementIconPng = replacement;
        opts.knownIconResIds.addAll(iconIds);
        CloneOptions.Result rb = clone(base, "s34-base.apk", opts);
        check(rb.iconFallbackApplied >= 3,
                "base fallback repoints: " + rb.iconFallbackApplied);

        // Density split with mutated table (config.xxhdpi case).
        File mutated = mutatedSplit(split, "s34-split-mutated.apk");
        CloneOptions.Result rs = clone(mutated, "s34-split.apk",
                opts.forSplit());
        File splitOut = new File(outDir, "s34-split.apk");
        System.out.println("mutated split log=" + rs.log);
        System.out.println("mutated split warnings=" + rs.warnings);
        check(rs.iconFallbackApplied >= 1,
                "mutated split fallback repoints despite package "
                        + "byte/type pool: " + rs.iconFallbackApplied);
        check(!anyWarning(rs, "could not be repointed"),
                "mutated split has no repoint warning");
        check(!anyWarning(rs, "No replaceable launcher icon"),
                "mutated split has no no-bitmap warning");
        Set<String> want = new HashSet<>();
        want.add("res/drawable-nodpi/echoapp_icon.png");
        check(iconPaths(splitOut, iconIds).equals(want),
                "mutated split icon id resolves only to whole-icon "
                        + "PNG: " + iconPaths(splitOut, iconIds));
        PngIcon.Image xx = PngIcon.decode(entry(splitOut,
                "res/mipmap-xxhdpi-v4/a.png"));
        check(Math.min(xx.w, xx.h) >= 256,
                "xxhdpi bitmap file itself is custom and sharp: "
                        + xx.w + "x" + xx.h);
        int corner = xx.argb[4 * xx.w + 4];
        int center = xx.argb[(xx.h / 2) * xx.w + xx.w / 2];
        check(((corner >> 16) & 0xff) > 235
                        && ((center >> 16) & 0xff) < 60,
                "xxhdpi bitmap shows cream corner, black X center");

        // Language-style split with no icon entry (config.en case):
        // no scary warnings, one short log note.
        CloneOptions langOpts = opts.forSplit();
        CloneOptions.Result rl = clone(langSplit, "s34-lang.apk",
                langOpts);
        System.out.println("lang split log=" + rl.log);
        System.out.println("lang split warnings=" + rl.warnings);
        check(!anyWarning(rl, "could not be repointed"),
                "lang split has no repoint warning");
        check(!anyWarning(rl, "No replaceable launcher icon"),
                "lang split has no no-bitmap warning");
        check(anyLog(rl, "base icon applies"),
                "lang split logs that the base icon applies");

        // ic_apple is an Apple sign-in drawable, not a launcher
        // icon; ic_app_icon still counts.
        check(!CloneEngine.isLauncherIconEntry(
                        "res/drawable/ic_apple.xml"),
                "ic_apple.xml is not a launcher icon entry");
        check(CloneEngine.isLauncherIconEntry(
                        "res/mipmap-anydpi-v26/ic_app_icon_31.xml"),
                "ic_app_icon_31.xml is a launcher icon entry");

        System.out.println("TestStage34 checks=" + checks);
    }
}
