package echo.celestine.app.engine;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Stage 23 engine: compatibility-rule log fields, slim clone,
 * min/targetSdk + theme overrides, shortcut activity-alias, hex
 * replacements, vector badge overlay and vector-foreground
 * replacement via arsc repoint + added PNG entry.
 * args: sampleIn obfuscatedIn outDir keystore
 */
public class TestStage23 {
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

    private static Set<String> names(File apk) throws Exception {
        Set<String> out = new HashSet<>();
        try (ZipFile zip = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                out.add(entries.nextElement().getName());
            }
        }
        return out;
    }

    private static CloneOptions.Result clone(File in, String outName,
                                             CloneOptions opts)
            throws Exception {
        CloneEngine.Metadata m = CloneEngine.readMetadata(in);
        return CloneEngine.cloneApk(in, new File(outDir, outName),
                m.packageName, m.packageName + ".echo1", opts, key, cert);
    }

    /** Copy of sample with slim-test extra entries appended. */
    private static File augmentedSample(File sample) throws Exception {
        File out = new File(outDir, "augmented-input.apk");
        byte[] banner = entry(sample, "res/drawable/banner.png");
        try (ZipFile zip = new ZipFile(sample);
             ZipOutputStream zos = new ZipOutputStream(
                     new FileOutputStream(out))) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                zos.putNextEntry(new ZipEntry(e.getName()));
                try (java.io.InputStream in = zip.getInputStream(e)) {
                    zos.write(in.readAllBytes());
                }
                zos.closeEntry();
            }
            String[][] extras = {
                    {"res/drawable-mdpi-v4/banner.png", null},
                    {"res/drawable-hdpi-v4/banner.png", null},
                    {"res/drawable-night-mdpi-v4/banner.png", null},
                    {"assets/dexopt/baseline.prof", "prof"},
                    {".DS_Store", "junk"},
                    {"META-INF/services/com.example.Svc",
                            "com.example.SvcImpl\n"},
            };
            for (String[] extra : extras) {
                zos.putNextEntry(new ZipEntry(extra[0]));
                zos.write(extra[1] == null ? banner
                        : extra[1].getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return out;
    }

    /** Copy of the APK with the <uses-sdk> element removed. */
    private static File stripUsesSdk(File apk) throws Exception {
        byte[] manifest = entry(apk, "AndroidManifest.xml");
        StringPool pool = null;
        java.util.List<int[]> chunks = new java.util.ArrayList<>();
        int off = Le.u16(manifest, 2);
        while (off + 8 <= manifest.length) {
            int type = Le.u16(manifest, off);
            int size = Le.i32(manifest, off + 4);
            if (type == 0x0001 && pool == null) {
                pool = StringPool.parse(manifest, off);
            }
            chunks.add(new int[]{off, size, type});
            off += size;
        }
        java.io.ByteArrayOutputStream stripped =
                new java.io.ByteArrayOutputStream();
        stripped.write(manifest, 0, Le.u16(manifest, 2));
        boolean skipping = false;
        for (int[] chunk : chunks) {
            String name = (chunk[2] == 0x0102 || chunk[2] == 0x0103)
                    && pool != null
                    ? pool.strings.get(Le.i32(manifest, chunk[0] + 20))
                    : null;
            if ("uses-sdk".equals(name) && chunk[2] == 0x0102) {
                skipping = true;
                continue;
            }
            if (skipping && "uses-sdk".equals(name)) {
                skipping = false;
                continue;
            }
            if (!skipping) {
                stripped.write(manifest, chunk[0], chunk[1]);
            }
        }
        byte[] newManifest = stripped.toByteArray();
        Le.putI32(newManifest, 4, newManifest.length);
        File out = new File(outDir, "nosdk-input.apk");
        try (ZipFile zip = new ZipFile(apk);
             ZipOutputStream zos = new ZipOutputStream(
                     new FileOutputStream(out))) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                zos.putNextEntry(new ZipEntry(e.getName()));
                if (e.getName().equals("AndroidManifest.xml")) {
                    zos.write(newManifest);
                } else {
                    try (java.io.InputStream in =
                                 zip.getInputStream(e)) {
                        zos.write(in.readAllBytes());
                    }
                }
                zos.closeEntry();
            }
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(args[3])) {
            ks.load(in, "testpass".toCharArray());
        }
        key = (PrivateKey) ks.getKey("test", "testpass".toCharArray());
        cert = (X509Certificate) ks.getCertificate("test");
        File sample = new File(args[0]);
        File obfuscated = new File(args[1]);
        outDir = new File(args[2]);
        outDir.mkdirs();

        // --- options copy/forSplit/reset contract ---
        CloneOptions base = new CloneOptions();
        base.ruleId = "rule-1";
        base.ruleName = "Test Rule";
        base.slimClone = true;
        base.minSdkOverride = 26;
        base.targetSdkOverride = 34;
        base.themeStyle = "material-light";
        base.shortcutAlias = true;
        base.hexReplacements.add(new String[]{"a", "00", "11"});
        CloneOptions copy = base.copy();
        check("rule-1".equals(copy.ruleId) && copy.slimClone
                && copy.minSdkOverride == 26
                && copy.targetSdkOverride == 34
                && "material-light".equals(copy.themeStyle)
                && copy.shortcutAlias
                && copy.hexReplacements.size() == 1,
                "copy() carries stage23 fields");
        copy.hexReplacements.get(0)[0] = "mutated";
        check("a".equals(base.hexReplacements.get(0)[0]),
                "copy() deep-copies hex rules");
        CloneOptions split = base.forSplit();
        check(split.slimClone && split.minSdkOverride == 26
                && split.targetSdkOverride == 34
                && split.hexReplacements.size() == 1
                && "rule-1".equals(split.ruleId),
                "forSplit carries slim/sdk/hex/rule");
        check(split.themeStyle == null && !split.shortcutAlias,
                "forSplit leaves theme/alias to the base");
        base.vectorReplaceResIds.add(1);
        base.vectorReplaceEntryName = "res/x.png";
        base.resetInternalState();
        check(base.vectorReplaceResIds.isEmpty()
                && base.vectorReplaceEntryName == null,
                "resetInternalState clears vector-replace state");

        // --- main clone: rule + slim + sdk + theme + alias + hex ---
        File augmented = augmentedSample(sample);
        CloneOptions opts = new CloneOptions();
        opts.newLabel = "Testo23";
        opts.ruleId = "claude-compat";
        opts.ruleName = "Muse tested";
        opts.slimClone = true;
        opts.nativeHooksMode = "full"; // slim must still drop other ABIs
        opts.minSdkOverride = 26;
        opts.targetSdkOverride = 34;
        opts.themeStyle = "material-light";
        opts.shortcutAlias = true;
        opts.hexReplacements.add(new String[]{
                "lib/arm64-v8a/libsample.so", "7f454c46", "7f454c47"});
        opts.hexReplacements.add(new String[]{
                "res/drawable*/banner.png", "89504e47", "89504e48"});
        opts.hexReplacements.add(new String[]{"x", "00", "0011"});
        opts.hexReplacements.add(new String[]{"x", "zz", "00"});
        opts.hexReplacements.add(new String[]{
                "META-INF/*.SF", "00", "11"});
        CloneOptions.Result r = clone(augmented, "stage23-main.apk", opts);
        File main = new File(outDir, "stage23-main.apk");
        System.out.println("main: slim=" + r.slimEntriesRemoved
                + " hex=" + r.hexReplacementsApplied
                + " alias=" + r.shortcutAliasAdded
                + " sdk=" + r.sdkOverridesApplied
                + " theme=" + r.themeApplied
                + " warnings=" + r.warnings);
        Set<String> mainNames = names(main);
        check(!mainNames.contains("lib/armeabi-v7a/libsample.so")
                && !mainNames.contains("lib/x86_64/libsample.so")
                && mainNames.contains("lib/arm64-v8a/libsample.so"),
                "slim drops non-device ABI libs even in full mode");
        check(!mainNames.contains("res/drawable-mdpi-v4/banner.png")
                && !mainNames.contains("res/drawable-hdpi-v4/banner.png")
                && mainNames.contains("res/drawable-xxxhdpi-v4/banner.png"),
                "slim drops lower-density variants, keeps highest");
        check(mainNames.contains("res/drawable-night-mdpi-v4/banner.png"),
                "slim keeps night variant (separate qualifier group)");
        check(mainNames.contains("res/drawable/banner.png"),
                "slim keeps default-density drawable");
        check(mainNames.contains("res/mipmap-mdpi-v4/ic_launcher.png"),
                "slim never drops icon entries");
        check(!mainNames.contains("assets/dexopt/baseline.prof")
                && !mainNames.contains(".DS_Store"),
                "slim drops dexopt/baseline + junk");
        check(mainNames.contains("META-INF/services/com.example.Svc"),
                "slim keeps META-INF/services");
        check(r.slimEntriesRemoved >= 6,
                "slimEntriesRemoved counted: " + r.slimEntriesRemoved);
        check(r.hexReplacementsApplied == 4,
                "hex applied 1x .so + 3x banner, got "
                        + r.hexReplacementsApplied);
        check(entry(main, "lib/arm64-v8a/libsample.so")[3] == 0x47,
                "hex byte actually replaced");
        check(r.warnings.toString().contains("lengths differ")
                && r.warnings.toString().contains("invalid find hex"),
                "invalid hex rules warn");
        CloneEngine.Metadata cm = CloneEngine.readMetadata(main);
        check(cm.minSdkVersion == 26 && cm.targetSdkVersion == 34,
                "sdk overrides in manifest: " + cm.minSdkVersion
                        + "/" + cm.targetSdkVersion);
        check(r.sdkOverridesApplied == 2, "sdkOverridesApplied=2");
        check(cm.themeResId == 0x01030237 && r.themeApplied,
                "theme material-light = Theme_Material_Light id");
        check(r.shortcutAliasAdded == 1, "shortcutAliasAdded=1");
        boolean aliasFound = false;
        for (String[] c : cm.components) {
            if ("activity-alias".equals(c[0])
                    && c[1] != null && c[1].endsWith(".EchoShortcut")
                    && "1".equals(c[3])) aliasFound = true;
        }
        check(aliasFound, "EchoShortcut alias is a launcher component");
        check("claude-compat".equals(r.ruleId)
                && r.log.toString().contains(
                        "Compatibility rule applied: Muse tested "
                                + "(claude-compat)"),
                "rule id/name echoed + logged");
        check(r.log.toString().contains("Slim clone:"),
                "slim logged");

        // --- guard rails: min>target, unknown theme, alias+hide ---
        CloneOptions guard = new CloneOptions();
        guard.minSdkOverride = 35;
        guard.targetSdkOverride = 26;
        guard.themeStyle = "neon";
        guard.shortcutAlias = true;
        guard.hideFromLauncher = true;
        CloneOptions.Result gr = clone(sample, "stage23-guard.apk", guard);
        CloneEngine.Metadata gm = CloneEngine.readMetadata(
                new File(outDir, "stage23-guard.apk"));
        check(gr.sdkOverridesApplied == 0 && gm.minSdkVersion == 24,
                "min>target SDK override skipped, original kept");
        check(!gr.themeApplied, "unknown theme skipped");
        check(gr.shortcutAliasAdded == 0,
                "alias skipped when hideFromLauncher");
        check(gr.warnings.toString().contains("SDK overrides were skipped")
                && gr.warnings.toString().contains("Unknown theme")
                && gr.warnings.toString().contains("hide-from-launcher"),
                "guard warnings present");

        // --- vector badge on obfuscated adaptive icon ---
        CloneOptions badge = new CloneOptions();
        badge.newLabel = "Badged";
        badge.iconBadgeNumber = 7;
        CloneOptions.Result br = clone(obfuscated,
                "stage23-badge.apk", badge);
        File badgeApk = new File(outDir, "stage23-badge.apk");
        System.out.println("badge: vectorBadgeApplied="
                + br.vectorBadgeApplied + " warnings=" + br.warnings);
        check(br.vectorBadgeApplied >= 2,
                "badge applied to foreground + monochrome vectors");
        byte[] bXml = entry(badgeApk, "res/drawable/b.xml");
        check(bXml.length > entry(obfuscated, "res/drawable/b.xml").length
                && new String(bXml, StandardCharsets.UTF_8)
                        .contains("echoapp_badge"),
                "badge group inserted into foreground vector");
        check(AdaptiveIcon.isVectorContent(bXml),
                "badged entry still a vector");

        // --- vector foreground replacement via arsc repoint ---
        CloneOptions repl = new CloneOptions();
        repl.newLabel = "Replaced";
        repl.replacementIconPng = entry(obfuscated,
                "res/mipmap-xxxhdpi-v4/d.png");
        repl.iconBadgeNumber = 3;
        CloneOptions.Result rr = clone(obfuscated,
                "stage23-replace.apk", repl);
        File replApk = new File(outDir, "stage23-replace.apk");
        System.out.println("replace: vectorReplacedPng="
                + rr.vectorReplacedPng + " badge=" + rr.vectorBadgeApplied
                + " processed=" + rr.iconProcessedNames
                + " warnings=" + rr.warnings);
        // Stage 29: this fixture has a monochrome layer, which a
        // foreground-only repoint never reaches (themed launchers
        // kept the original silhouette on device). Replacement now
        // uses the whole-icon fallback: manifest icon ids repoint
        // at the generated PNG, bypassing every layer.
        check(rr.iconFallbackApplied >= 1,
                "whole-icon fallback repointed manifest icon");
        byte[] fgPng = entry(replApk, "res/drawable-nodpi/echoapp_icon.png");
        check(fgPng != null && PngIcon.isPng(fgPng),
                "fallback PNG entry added");
        check(Arrays.equals(entry(obfuscated, "res/drawable/b.xml"),
                entry(replApk, "res/drawable/b.xml")),
                "vector file ships unchanged (bypassed, not edited)");
        Set<Integer> iconIds = Axml.parse(
                entry(replApk, "AndroidManifest.xml")).iconResourceIds();
        Map<Integer, List<String>> paths = Arsc.filePathsForResIds(
                entry(replApk, "resources.arsc"), iconIds);
        check(paths.values().toString()
                        .contains("res/drawable-nodpi/echoapp_icon.png"),
                "manifest icon ids now resolve to fallback PNG: "
                        + paths);
        check(rr.iconProcessedNames.contains("res/drawable/b.xml"),
                "bypassed vector counted as processed");
        check(rr.iconEntriesSkipped == 0,
                "fallback replacement: nothing skipped");
        // --- uses-sdk absent: element inserted when overridden ---
        File noSdk = stripUsesSdk(obfuscated);
        check(CloneEngine.readMetadata(noSdk).minSdkVersion == -1,
                "fixture really has no uses-sdk");
        CloneOptions sdkOnly = new CloneOptions();
        sdkOnly.minSdkOverride = 28;
        CloneOptions.Result sr = clone(noSdk, "stage23-nosdk.apk", sdkOnly);
        CloneEngine.Metadata sm = CloneEngine.readMetadata(
                new File(outDir, "stage23-nosdk.apk"));
        check(sr.sdkOverridesApplied == 1 && sm.minSdkVersion == 28
                && sm.targetSdkVersion == -1,
                "uses-sdk inserted with minSdk=28 only");

        System.out.println("TestStage23 PASSED");
    }
}
