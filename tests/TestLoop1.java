package echo.celestine.app.engine;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Iteration 1 gap-fix regression tests: locale normalization/packed
 * codes, splash names/colors, merge version/config safety, and the
 * vector-replace shared-resource measurement.
 * args: sampleIn splitIn obfuscatedIn outDir keystore
 */
public class TestLoop1 {
    private static PrivateKey key;
    private static X509Certificate cert;
    private static File outDir;

    private static void check(boolean c, String m) {
        if (!c) throw new AssertionError(m);
        System.out.println("OK: " + m);
    }

    private static byte[] entry(File apk, String name) throws Exception {
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry e = zip.getEntry(name);
            if (e == null) return null;
            try (java.io.InputStream in = zip.getInputStream(e)) {
                return in.readAllBytes();
            }
        }
    }

    /** Copy of apk with one entry replaced and/or one entry added. */
    private static File variant(File apk, String outName,
                                String replaceName, byte[] replaceBytes,
                                String addName, byte[] addBytes)
            throws Exception {
        File out = new File(outDir, outName);
        try (ZipFile zip = new ZipFile(apk);
             ZipOutputStream zos = new ZipOutputStream(
                     new FileOutputStream(out))) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                zos.putNextEntry(new ZipEntry(e.getName()));
                if (e.getName().equals(replaceName)) {
                    zos.write(replaceBytes);
                } else {
                    try (java.io.InputStream in = zip.getInputStream(e)) {
                        zos.write(in.readAllBytes());
                    }
                }
                zos.closeEntry();
            }
            if (addName != null) {
                zos.putNextEntry(new ZipEntry(addName));
                zos.write(addBytes);
                zos.closeEntry();
            }
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        File sample = new File(args[0]);
        File split = new File(args[1]);
        File obfuscated = new File(args[2]);
        outDir = new File(args[3]);
        outDir.mkdirs();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[4])) {
            ks.load(in, "testpass".toCharArray());
        }
        String alias = ks.aliases().nextElement();
        key = (PrivateKey) ks.getKey(alias, "testpass".toCharArray());
        cert = (X509Certificate) ks.getCertificate(alias);

        // --- Locale normalization / legacy codes / packed codes ---
        check("id-ID".equals(Arsc.normalizeLocale("in_ID")),
                "normalize in_ID -> id-ID");
        check("he".equals(Arsc.normalizeLocale("iw")),
                "normalize iw -> he");
        check(Arsc.localeMatches("in", "id-ID"),
                "legacy in entry matches id-ID request");
        check(Arsc.localeMatches("id-ID", "in"),
                "id-ID entry matches legacy in request");
        check(Arsc.localeMatches("en-US", "en"),
                "language-only request matches country variant");
        check(!Arsc.localeMatches("en-US", "en-GB"),
                "different country does not match");
        check(!Arsc.localeMatches("", "id"),
                "default config never matches forced locale");
        // Packed 3-letter "fil": b0=0x80|((5)<<2)|((8)>>3), b1=((8&7)<<5)|11
        byte[] packed = new byte[]{(byte) (0x80 | (5 << 2) | (8 >> 3)),
                (byte) (((8 & 7) << 5) | 11)};
        check("fil".equals(Arsc.configCode(packed, 0, false)),
                "packed 3-letter language decodes (fil)");
        byte[] plain = new byte[]{'i', 'n'};
        check("in".equals(Arsc.configCode(plain, 0, false)),
                "plain 2-letter language decodes");

        // Forced locale with modern code over legacy fixture strings.
        CloneEngine.Metadata m = CloneEngine.readMetadata(sample);
        CloneOptions locOpts = new CloneOptions();
        locOpts.newLabel = "Locale Test";
        locOpts.forceLocale = "id-ID";
        CloneOptions.Result loc = CloneEngine.cloneApk(sample,
                new File(outDir, "loop1-locale.apk"), m.packageName,
                m.packageName + ".echo1", locOpts, key, cert);
        check(loc.localeStringsForced >= 1,
                "forceLocale id-ID forces legacy in strings: "
                        + loc.localeStringsForced);

        // --- Splash names and colors ---
        check(CloneEngine.isSplashEntry("res/drawable/starting_window.xml"),
                "starting_window splash entry recognized");
        check(CloneEngine.isSplashEntry("res/drawable/boot_screen.png"),
                "boot_screen splash entry recognized");
        check(!CloneEngine.isSplashEntry("res/drawable/splash.9.png"),
                "nine-patch splash excluded");
        check(Arsc.isSplashColorName("windowSplashScreenBackground"),
                "Android 12 splash color name recognized");
        check(Arsc.isSplashColorName("launch_screen_color"),
                "launch_screen color name recognized");
        byte[] splashXml = entry(sample, "res/drawable/splash_background.xml");
        int[] count = new int[1];
        byte[] patched = AdaptiveIcon.patchSplashDrawable(
                splashXml, 0x112233, count);
        check(patched != null && count[0] >= 1,
                "splash drawable colors patched: " + count[0]);

        // --- Merge safety: config split warning ---
        CloneOptions mergeOpts = new CloneOptions();
        mergeOpts.newLabel = "Merged";
        File signedSample = new File(outDir, "loop1-signed-base.apk");
        File signedSplit = new File(outDir, "loop1-signed-split.apk");
        CloneEngine.signApkCopy(sample, signedSample, key, cert);
        CloneEngine.signApkCopy(split, signedSplit, key, cert);
        CloneOptions.Result merged = CloneEngine.mergeCloneApks(
                List.of(signedSample, signedSplit), new File(outDir, "loop1-merged.apk"),
                m.packageName, m.packageName + ".echo1", mergeOpts,
                key, cert);
        check(merged.warnings.stream().anyMatch(
                        w -> w.contains("configuration split")),
                "config split merge warned: " + merged.warnings);

        // --- Merge safety: versionCode mismatch falls back ---
        byte[] splitManifest = entry(split, "AndroidManifest.xml");
        CloneOptions vcOpts = new CloneOptions();
        vcOpts.versionCode = 99;
        byte[] bumped = Axml.parse(splitManifest)
                .patch(m.packageName, m.packageName, vcOpts);
        File badSplit = variant(split, "loop1-bad-split.apk",
                "AndroidManifest.xml", bumped, null, null);
        boolean mergeFailed = false;
        try {
            File signedBadSplit = new File(outDir, "loop1-signed-bad-split.apk");
            CloneEngine.signApkCopy(badSplit, signedBadSplit, key, cert);
            CloneEngine.mergeCloneApks(List.of(signedSample, signedBadSplit),
                    new File(outDir, "loop1-bad-merged.apk"),
                    m.packageName, m.packageName + ".echo1",
                    new CloneOptions(), key, cert);
        } catch (CloneEngine.MergeFailedException e) {
            mergeFailed = e.getMessage().contains("versionCode");
            System.out.println("merge mismatch error: " + e.getMessage());
        }
        check(mergeFailed,
                "versionCode-mismatched split merge refused (fallback)");

        // --- Vector replace shared-resource measurement ---
        CloneEngine.Metadata om = CloneEngine.readMetadata(obfuscated);
        byte[] banner = entry(sample, "res/drawable/banner.png");
        CloneOptions iconOpts = new CloneOptions();
        iconOpts.newLabel = "Vector Test";
        iconOpts.replacementIconPng = banner;
        CloneOptions.Result solo = CloneEngine.cloneApk(obfuscated,
                new File(outDir, "loop1-vector-solo.apk"), om.packageName,
                om.packageName + ".echo1", iconOpts, key, cert);
        // Stage 29: fixture has a monochrome layer, so replacement
        // uses the whole-icon fallback instead of foreground-only
        // repoint (themed launchers kept the original silhouette).
        check(solo.iconFallbackApplied >= 1,
                "whole-icon fallback applied: " + solo.iconFallbackApplied);
        check(solo.iconEntriesSkipped == 0,
                "fallback replacement: nothing skipped");
        check(solo.log.stream().anyMatch(
                        l -> l.contains("whole-icon fallback")),
                "log states whole-icon fallback");

        // Same fixture plus a non-icon XML referencing the adaptive
        // foreground id (a copy of the adaptive icon XML under a
        // layout name): the shared use must be counted and warned.
        byte[] adaptive = entry(obfuscated, "res/mipmap-anydpi-v26/a.xml");
        File shared = variant(obfuscated, "loop1-shared-input.apk",
                null, null, "res/layout/shared_ref.xml", adaptive);
        CloneOptions.Result sharedResult = CloneEngine.cloneApk(shared,
                new File(outDir, "loop1-vector-shared.apk"), om.packageName,
                om.packageName + ".echo1", iconOpts, key, cert);
        // Fallback repoints only the manifest icon ids, so the
        // shared foreground resource is no longer changed at all:
        // no shared-use warning is correct now.
        check(sharedResult.iconFallbackApplied >= 1,
                "shared fixture also falls back: "
                        + sharedResult.iconFallbackApplied);
        check(sharedResult.warnings.stream().noneMatch(
                        w -> w.contains("also used by")),
                "no stale shared-resource warning under fallback: "
                        + sharedResult.warnings);

        // --- Loop iteration 1 bug-audit regressions (0.21.0) ---
        // Locale script/variant are read, not collapsed to language.
        byte[] cfgChunk = new byte[20 + 64];
        Le.putI32(cfgChunk, 20, 64); // config size
        cfgChunk[28] = 'z'; cfgChunk[29] = 'h'; // language at +20+8
        cfgChunk[56] = 'H'; cfgChunk[57] = 'a'; // script at +20+36
        cfgChunk[58] = 'n'; cfgChunk[59] = 's';
        check("zh-Hans".equals(Arsc.configLocale(cfgChunk, 0)),
                "locale script read (zh-Hans): "
                        + Arsc.configLocale(cfgChunk, 0));
        check("zh-Hans".equals(Arsc.normalizeLocale("ZH-hans")),
                "normalize script titlecase");
        check(Arsc.localeMatches("zh-Hans", "zh-Hans")
                        && !Arsc.localeMatches("zh-Hant", "zh-Hans"),
                "script locales distinguished");
        // Splash detection is drawable/mipmap only.
        check(!CloneEngine.isSplashEntry("res/layout/splash_screen.xml"),
                "layout splash XML not counted as splash drawable");
        check(CloneEngine.isSplashEntry("res/mipmap-xxxhdpi/splash.png"),
                "mipmap splash entry recognized");
        // Default-locale independence (Turkish dotted I).
        java.util.Locale prev = java.util.Locale.getDefault();
        try {
            java.util.Locale.setDefault(new java.util.Locale("tr", "TR"));
            check(CloneEngine.isSplashEntry("res/drawable/SPLASH_ICON.PNG"),
                    "splash detection under Turkish locale");
            check(Arsc.isSplashColorName("WINDOW_SPLASH_SCREEN"),
                    "splash color name under Turkish locale");
        } finally {
            java.util.Locale.setDefault(prev);
        }

        System.out.println("LOOP1 TESTS PASSED");
    }
}
