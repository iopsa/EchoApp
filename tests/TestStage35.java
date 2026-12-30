package echo.celestine.app.engine;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 0.27.11 regression from the real device logs (2026-12-30,
 * EchoApp 0.27.10): Twitard (split) and MX Player Proto (no
 * split) both logged whole-icon fallback repointing succeeding,
 * yet the installer/launcher icon was a cream square with a tiny
 * blurred black dot. Cause: the winning entry is the anydpi
 * adaptive-icon entry; repointing it at a PNG keeps its anydpi
 * config, and BitmapFactory.decodeResourceStream only exempts
 * DENSITY_NONE, so the 512px PNG decodes at density 65534 scaled
 * by 480/65534 to ~4px, which the launcher stretches over the
 * slot. Fix: an anydpi type chunk whose entries are all being
 * repointed to the fallback PNG is converted to nodpi config.
 * args: adaptiveApk twitlikeApk outDir keystore
 */
public class TestStage35 {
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

    /** Densities of all ResTable_type chunks in an arsc. */
    private static java.util.List<Integer> chunkDensities(byte[] data) {
        java.util.List<Integer> out = new java.util.ArrayList<>();
        int headerSize = Le.u16(data, 2);
        int off = headerSize;
        while (off + 8 <= data.length) {
            int type = Le.u16(data, off);
            int size = Le.i32(data, off + 4);
            if (size < 8 || off > data.length - size) break;
            if (type == 0x0200) {
                int pkgHeader = Le.u16(data, off + 2);
                int end = off + size;
                int o = off + pkgHeader;
                while (o + 8 <= end) {
                    int t = Le.u16(data, o);
                    int sz = Le.i32(data, o + 4);
                    if (sz < 8 || o > end - sz) break;
                    if (t == 0x0201 && sz >= 36
                            && Le.i32(data, o + 20) >= 16) {
                        out.add(Le.u16(data, o + 20 + 14));
                    }
                    o += sz;
                }
            }
            off += size;
        }
        return out;
    }

    private static CloneOptions.Result cloneWithIcon(File in,
            String outName) throws Exception {
        CloneEngine.Metadata m = CloneEngine.readMetadata(in);
        PngIcon.Image img = new PngIcon.Image(512, 512);
        int cream = 0xfff3e9d2, red = 0xffe63a1e, black = 0xff141414;
        for (int y = 0; y < 512; y++) {
            for (int x = 0; x < 512; x++) {
                int c = cream;
                double dx = x - 256, dy = y - 256;
                if (dx * dx + dy * dy < 150.0 * 150.0) c = red;
                if (Math.abs(dx - dy) < 30 && Math.abs(dx) < 150
                        && Math.abs(dy) < 150) c = black;
                if (Math.abs(dx + dy) < 30 && Math.abs(dx) < 150
                        && Math.abs(dy) < 150) c = black;
                img.argb[y * 512 + x] = c;
            }
        }
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Proto";
        opts.replacementIconPng = PngIcon.encode(img);
        opts.knownIconResIds.addAll(CloneEngine.manifestIconResIds(in));
        return CloneEngine.cloneApk(in, new File(outDir, outName),
                m.packageName, m.packageName + ".echo1", opts, key, cert);
    }

    public static void main(String[] args) throws Exception {
        File adaptive = new File(args[0]);
        File twitlike = new File(args[1]);
        outDir = new File(args[2]);
        outDir.mkdirs();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[3])) {
            ks.load(in, "testpass".toCharArray());
        }
        key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        cert = (X509Certificate) ks.getCertificate("test");

        // Non-split adaptive app (MX Player case): the anydpi
        // entry must not survive pointing at a bitmap.
        check(chunkDensities(entry(adaptive, "resources.arsc"))
                        .contains(0xfffe),
                "fixture really has an anydpi icon chunk");
        CloneOptions.Result r = cloneWithIcon(adaptive, "s35-mx.apk");
        File out = new File(outDir, "s35-mx.apk");
        System.out.println("mx-like log=" + r.log);
        check(r.iconFallbackApplied >= 1,
                "fallback repointed: " + r.iconFallbackApplied);
        check(!chunkDensities(entry(out, "resources.arsc"))
                        .contains(0xfffe),
                "no anydpi config chunk remains after clone");
        check(chunkDensities(entry(out, "resources.arsc"))
                        .contains(0xffff),
                "anydpi icon chunk converted to nodpi");
        boolean logged = false;
        for (String l : r.log) {
            if (l.contains("anydpi icon config converted to nodpi")) {
                logged = true;
            }
        }
        check(logged, "conversion is logged");
        Set<Integer> ids = CloneEngine.manifestIconResIds(adaptive);
        Map<Integer, List<String>> paths = Arsc.filePathsForResIds(
                entry(out, "resources.arsc"), ids);
        boolean allPng = true;
        for (List<String> ps : paths.values()) {
            for (String p : ps) {
                if (!p.equals("res/drawable-nodpi/echoapp_icon.png")) {
                    allPng = false;
                }
            }
        }
        check(allPng, "manifest icon resolves only to fallback PNG: "
                + paths);
        PngIcon.Image png = PngIcon.decode(entry(out,
                "res/drawable-nodpi/echoapp_icon.png"));
        check(png.w == 512 && png.h == 512,
                "fallback PNG is 512x512: " + png.w + "x" + png.h);
        int corner = png.argb[4 * png.w + 4];
        int center = png.argb[(png.h / 2) * png.w + png.w / 2];
        check(((corner >> 16) & 0xff) > 235
                        && ((center >> 16) & 0xff) < 60,
                "fallback PNG is full-bleed cream corner, black center");
        // The device decode math that produced the tiny dot:
        int decodedAnydpi = Math.max(1,
                Math.round(512 * 480f / 65534f));
        check(decodedAnydpi <= 4,
                "anydpi bitmap would decode to ~4px (the bug): "
                        + decodedAnydpi);

        // Split-app base (Twitter case) converts too.
        CloneOptions.Result r2 = cloneWithIcon(twitlike, "s35-tw.apk");
        File out2 = new File(outDir, "s35-tw.apk");
        check(!chunkDensities(entry(out2, "resources.arsc"))
                        .contains(0xfffe),
                "twitlike base anydpi chunk converted as well");
        check(r2.iconFallbackApplied >= 3,
                "twitlike fallback repoints: " + r2.iconFallbackApplied);

        System.out.println("TestStage35 checks=" + checks);
    }
}
