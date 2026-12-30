package echo.celestine.app.engine;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Adler32;
import java.util.zip.ZipFile;

/**
 * 0.27.8 manifest identity (OpenClone-inspired P0): relative class
 * expansion to the original package, sharedUserId/knownSigner
 * removal, vendor taskAffinity isolation, <queries> preservation,
 * duplicate authority/permission dedupe, AD_ID privacy preset,
 * DEX checksum after manual hex edits, stripped attribute names
 * resolved by resource id, and the full-bleed custom-icon path
 * with a synthetic cream/red-circle/black-X image.
 * args: identityApk adaptiveApk outDir keystore
 */
public class TestStage32 {
    private static PrivateKey key;
    private static X509Certificate cert;
    private static File outDir;
    private static int checks;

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

    private static Axml manifest(File apk) throws Exception {
        return Axml.parse(entry(apk, "AndroidManifest.xml"));
    }

    /** All values of attr on elements named element (document order). */
    private static List<String> attrValues(Axml axml, String element,
                                           String attr) {
        List<String> out = new ArrayList<>();
        for (int ci : axml.startElements) {
            if (!element.equals(axml.elementName(ci))) continue;
            for (int[] at : axml.attributes(ci)) {
                if (attr.equals(axml.canonicalAttrName(at))) {
                    out.add(axml.attrValue(at));
                }
            }
        }
        return out;
    }

    private static boolean hasAttr(Axml axml, String attr) {
        for (int ci : axml.startElements) {
            for (int[] at : axml.attributes(ci)) {
                if (attr.equals(axml.canonicalAttrName(at))) return true;
            }
        }
        return false;
    }

    private static int elementCount(Axml axml, String element) {
        int n = 0;
        for (int ci : axml.startElements) {
            if (element.equals(axml.elementName(ci))) n++;
        }
        return n;
    }

    public static void main(String[] args) throws Exception {
        File identity = new File(args[0]);
        File adaptive = new File(args[1]);
        outDir = new File(args[2]);
        outDir.mkdirs();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[3])) {
            ks.load(in, "testpass".toCharArray());
        }
        key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        cert = (X509Certificate) ks.getCertificate("test");

        // --- identity clone, privacy preset + DEX hex edits ---
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Identity Clone";
        opts.preset = "privacy";
        opts.hexReplacements.add(new String[]{"classes.dex",
                "deadbeef", "cafebabe"});
        opts.hexReplacements.add(new String[]{"classes2.dex",
                "deadbeef", "cafebabe"});
        CloneOptions.Result r = clone(identity, "identity.apk", opts);
        File out = new File(outDir, "identity.apk");
        Axml axml = manifest(out);
        System.out.println("identity log=" + r.log);
        System.out.println("identity warnings=" + r.warnings);

        check(attrValues(axml, "application", "name")
                        .contains("com.example.source.App"),
                "application .App expands to original package");
        check(attrValues(axml, "application", "backupAgent")
                        .contains("com.example.source.BackupAgent"),
                "backupAgent expands");
        check(attrValues(axml, "application", "manageSpaceActivity")
                        .contains("com.example.source.ManageActivity"),
                "bare manageSpaceActivity expands");
        check(attrValues(axml, "application", "appComponentFactory")
                        .contains("com.vendor.Factory"),
                "vendor appComponentFactory unchanged");
        check(attrValues(axml, "application", "zygotePreloadName")
                        .contains("com.example.source.Preload"),
                "zygotePreloadName expands");
        check(attrValues(axml, "application", "taskAffinity")
                        .contains("com.example.source.echo1.com.vendor.task"),
                "vendor taskAffinity isolated per clone");
        check(attrValues(axml, "activity", "name")
                        .contains("com.example.source.MainActivity"),
                "activity .MainActivity expands to original");
        check(attrValues(axml, "activity", "name")
                        .contains("com.vendor.VendorActivity"),
                "vendor activity unchanged");
        check(attrValues(axml, "activity", "parentActivityName")
                        .contains("com.example.source.Parent"),
                "parentActivityName expands");
        check(attrValues(axml, "activity", "taskAffinity")
                        .contains(":remote"),
                ":remote taskAffinity kept");
        check(attrValues(axml, "activity-alias", "name")
                        .contains("com.example.source.Alias"),
                "alias name expands to original");
        check(attrValues(axml, "activity-alias", "targetActivity")
                        .contains("com.example.source.MainActivity"),
                "targetActivity expands to original class");
        check(attrValues(axml, "service", "name")
                        .contains("com.example.source.SyncService"),
                "bare service name expands");
        check(attrValues(axml, "receiver", "name")
                        .contains("com.example.source.BootReceiver"),
                "receiver expands");
        check(attrValues(axml, "instrumentation", "name")
                        .contains("com.example.source.Runner"),
                "instrumentation expands");
        check(elementCount(axml, "provider") == 3,
                "duplicate-authority provider dropped, queries kept: "
                        + elementCount(axml, "provider"));
        check(attrValues(axml, "provider", "authorities").contains(
                        "com.example.source.echo1.provider;com.vendor.provider"),
                "authorities renamed + deduped, vendor kept: "
                        + attrValues(axml, "provider", "authorities"));
        check(attrValues(axml, "provider", "authorities")
                        .contains("com.example.source.fileprovider"),
                "queries provider authority preserved verbatim");
        check(attrValues(axml, "package", "name")
                        .contains("com.example.source"),
                "queries package preserved");
        check(!hasAttr(axml, "sharedUserId")
                        && !hasAttr(axml, "sharedUserLabel")
                        && !hasAttr(axml, "sharedUserMaxSdkVersion"),
                "sharedUserId trio removed");
        check(elementCount(axml, "permission") == 2,
                "duplicate permission declaration dropped");
        check(attrValues(axml, "permission", "name").contains(
                        "com.example.source.echo1.permission.SECRET"),
                "permission declaration renamed");
        check(attrValues(axml, "permission", "name")
                        .contains("com.vendor.permission.SYNC"),
                "vendor permission declaration kept");
        check(!hasAttr(axml, "knownCerts"), "knownCerts removed");
        CloneEngine.Metadata meta = CloneEngine.readMetadata(out);
        check(!meta.permissions.contains(
                        "com.google.android.gms.permission.AD_ID"),
                "privacy preset removes AD_ID");
        check(meta.permissions.contains("android.permission.INTERNET"),
                "privacy preset keeps INTERNET");
        check(r.relativeClassesExpanded >= 10,
                "relative classes counted: " + r.relativeClassesExpanded);
        check(r.sharedUserRemoved && r.knownSignerCleaned >= 1
                        && r.taskAffinityIsolated == 1,
                "identity counters recorded");
        check(r.duplicateAuthoritiesRemoved == 2
                        && r.duplicatePermissionDeclsRemoved == 1,
                "dedupe counted: auth=" + r.duplicateAuthoritiesRemoved
                        + " perm=" + r.duplicatePermissionDeclsRemoved);
        check(r.unresolvedIdentityRefs >= 1,
                "@string authority counted unresolved");
        check(r.adIdDeclared && r.adIdRemoved, "AD_ID declared+removed");
        check(r.vendorAuthoritiesKept.contains("com.vendor.provider")
                        && r.vendorPermissionsKept.contains(
                                "com.vendor.permission.SYNC"),
                "vendor identifiers noted");
        String log = r.log.toString();
        check(log.contains("sharedUserId removed")
                        && log.contains("Advertising ID permission removed")
                        && log.contains("vendor authority kept")
                        && log.contains("signature and Google checks"),
                "compatibility summary in Log");

        // DEX hex: valid header re-checksummed, invalid reverted.
        byte[] dex = entry(out, "classes.dex");
        check(dex != null && (dex[112] & 0xff) == 0xca
                        && (dex[113] & 0xff) == 0xfe,
                "hex edit applied in classes.dex");
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        sha1.update(dex, 32, dex.length - 32);
        check(Arrays.equals(Arrays.copyOfRange(dex, 12, 32), sha1.digest()),
                "DEX SHA-1 recomputed");
        Adler32 adler = new Adler32();
        adler.update(dex, 12, dex.length - 12);
        check(Le.i32(dex, 8) == (int) adler.getValue(),
                "DEX Adler32 recomputed");
        byte[] dex2 = entry(out, "classes2.dex");
        check(dex2 != null && (dex2[112] & 0xff) == 0xde,
                "invalid DEX hex edit reverted");
        check(r.dexChecksumsFixed == 1 && r.hexReplacementsApplied == 1,
                "dex counters: fixed=" + r.dexChecksumsFixed
                        + " applied=" + r.hexReplacementsApplied);
        check(r.warnings.toString().contains("invalid DEX header"),
                "invalid DEX warning shown");

        // --- balanced: AD_ID kept ---
        CloneOptions bal = new CloneOptions();
        bal.newLabel = "Identity Clone";
        bal.preset = "balanced";
        CloneOptions.Result rb = clone(identity, "identity-balanced.apk", bal);
        check(CloneEngine.readMetadata(new File(outDir,
                        "identity-balanced.apk")).permissions.contains(
                        "com.google.android.gms.permission.AD_ID"),
                "balanced preset keeps AD_ID");
        check(rb.log.toString().contains(
                        "Advertising ID permission kept"),
                "AD_ID kept noted in Log");

        // --- stripped attribute names resolved by resource id ---
        byte[] rawManifest = entry(identity, "AndroidManifest.xml");
        Axml stripped = Axml.parse(rawManifest);
        for (String name : new String[]{"authorities", "name"}) {
            int idx = stripped.pool.find(name);
            check(idx >= 0, "pool has " + name);
            stripped.pool.strings.set(idx, "");
        }
        byte[] patched = stripped.patch("com.example.source",
                "com.example.source.echo1", new CloneOptions(),
                null, new ArrayList<>());
        Axml strippedOut = Axml.parse(patched);
        check(attrValues(strippedOut, "provider", "authorities").contains(
                        "com.example.source.echo1.provider;com.vendor.provider"),
                "stripped authorities name resolved by resource id");
        check(attrValues(strippedOut, "activity", "name")
                        .contains("com.example.source.MainActivity"),
                "stripped name attr resolved by resource id");

        // --- knownSigner name removal (aapt2 android-35 cannot
        // emit android:knownSigner, so simulate by renaming the
        // knownCerts pool string; removal branch is shared) ---
        Axml ksAxml = Axml.parse(rawManifest);
        int kcIdx = ksAxml.pool.find("knownCerts");
        check(kcIdx >= 0, "pool has knownCerts");
        ksAxml.pool.strings.set(kcIdx, "knownSigner");
        byte[] ksPatched = ksAxml.patch("com.example.source",
                "com.example.source.echo1", new CloneOptions(),
                null, new ArrayList<>());
        check(!hasAttr(Axml.parse(ksPatched), "knownSigner")
                        && ksAxml.knownSignerCleaned >= 1,
                "knownSigner attribute removed");

        // --- custom icon: synthetic cream/red/black-X, full-bleed ---
        PngIcon.Image img = new PngIcon.Image(1600, 1600);
        int cream = 0xfff3e9d2, red = 0xffe63a1e, black = 0xff141414;
        int petal = 0xfff2b8c6;
        for (int y = 0; y < 1600; y++) {
            for (int x = 0; x < 1600; x++) {
                int c = cream;
                double dx = x - 800, dy = y - 800;
                if (dx * dx + dy * dy < 480.0 * 480.0) c = red;
                if (Math.abs(dx - dy) < 95 && Math.abs(dx) < 470
                        && Math.abs(dy) < 470) c = black;
                if (Math.abs(dx + dy) < 95 && Math.abs(dx) < 470
                        && Math.abs(dy) < 470) c = black;
                if ((x - 170) * (x - 170) + (y - 170) * (y - 170) < 70 * 70
                        || (x - 1430) * (x - 1430)
                                + (y - 1430) * (y - 1430) < 70 * 70) {
                    c = petal;
                }
                img.argb[y * 1600 + x] = c;
            }
        }
        CloneOptions iconOpts = new CloneOptions();
        iconOpts.newLabel = "Icon Clone";
        iconOpts.replacementIconPng = PngIcon.encode(img);
        CloneOptions.Result ri = clone(adaptive, "icon.apk", iconOpts);
        File iconOut = new File(outDir, "icon.apk");
        byte[] iconPng = entry(iconOut, "res/drawable-nodpi/echoapp_icon.png");
        check(iconPng != null && PngIcon.isPng(iconPng),
                "whole-icon PNG entry present");
        PngIcon.Image result = PngIcon.decode(iconPng);
        check(result.w == 512 && result.h == 512,
                "custom icon is 512x512: " + result.w + "x" + result.h);
        int corner = result.argb[4 * 512 + 4];
        check(((corner >>> 24) & 0xff) == 255
                        && ((corner >> 16) & 0xff) > 235
                        && ((corner >> 8) & 0xff) > 220
                        && (corner & 0xff) > 185
                        && corner != 0xffffffff,
                "corner is image cream, opaque, not white frame: "
                        + Integer.toHexString(corner));
        int center = result.argb[256 * 512 + 256];
        check(((center >> 16) & 0xff) < 60 && ((center >> 8) & 0xff) < 60,
                "center is black X");
        int redPx = result.argb[130 * 512 + 256];
        check(((redPx >> 16) & 0xff) > 180 && ((redPx >> 8) & 0xff) < 110,
                "red circle present above center");
        java.util.Set<Integer> ids = manifest(iconOut).iconResourceIds();
        String paths = Arsc.filePathsForResIds(
                entry(iconOut, "resources.arsc"), ids).values().toString();
        check(paths.contains("res/drawable-nodpi/echoapp_icon.png"),
                "icon+roundIcon resolve to whole-icon PNG: " + paths);
        check(ri.iconFallbackApplied >= 1, "whole-icon fallback applied");

        // --- custom icon resize: non-square high-res source ---
        // 2400x1200 with blue side bands: center-crop must drop
        // the bands, keep the square design undistorted at 512.
        PngIcon.Image wide = new PngIcon.Image(2400, 1200);
        int blue = 0xff2040c0;
        for (int y = 0; y < 1200; y++) {
            for (int x = 0; x < 2400; x++) {
                int c = (x < 600 || x >= 1800) ? blue : cream;
                double dx = x - 1200, dy = y - 600;
                if (dx * dx + dy * dy < 360.0 * 360.0) c = red;
                if (Math.abs(dx - dy) < 70 && Math.abs(dx) < 350
                        && Math.abs(dy) < 350) c = black;
                if (Math.abs(dx + dy) < 70 && Math.abs(dx) < 350
                        && Math.abs(dy) < 350) c = black;
                wide.argb[y * 2400 + x] = c;
            }
        }
        CloneOptions wideOpts = new CloneOptions();
        wideOpts.newLabel = "Wide Icon Clone";
        wideOpts.replacementIconPng = PngIcon.encode(wide);
        clone(adaptive, "icon-wide.apk", wideOpts);
        PngIcon.Image wideResult = PngIcon.decode(
                entry(new File(outDir, "icon-wide.apk"),
                        "res/drawable-nodpi/echoapp_icon.png"));
        check(wideResult.w == 512 && wideResult.h == 512,
                "non-square icon resized to 512x512");
        int wideCorner = wideResult.argb[4 * 512 + 4];
        check(((wideCorner >> 16) & 0xff) > 235
                        && (wideCorner & 0xff) > 185
                        && wideCorner != blue,
                "center-crop dropped blue side bands, cream corner: "
                        + Integer.toHexString(wideCorner));
        int wideCenter = wideResult.argb[256 * 512 + 256];
        check(((wideCenter >> 16) & 0xff) < 60
                        && ((wideCenter >> 8) & 0xff) < 60,
                "non-square icon center is black X, undistorted");

        // --- stepwise downscale anti-aliasing ---
        // 1px checkerboard at 1600 must average toward gray at
        // 512, not alias into pure black/white blocks.
        PngIcon.Image checker = new PngIcon.Image(1600, 1600);
        for (int y = 0; y < 1600; y++) {
            for (int x = 0; x < 1600; x++) {
                checker.argb[y * 1600 + x] =
                        ((x + y) % 2 == 0) ? 0xff000000 : 0xffffffff;
            }
        }
        PngIcon.Image small = PngIcon.resize(checker, 512, 512);
        long sum = 0;
        int extreme = 0;
        for (int px : small.argb) {
            int v = (px >> 16) & 0xff;
            sum += v;
            if (v < 40 || v > 215) extreme++;
        }
        double mean = sum / (double) small.argb.length;
        check(mean > 110 && mean < 145
                        && extreme < small.argb.length / 20,
                "stepwise downscale averages checkerboard to gray: mean="
                        + mean + " extreme=" + extreme);

        System.out.println("TestStage32 PASSED (" + checks + " checks)");
    }
}
