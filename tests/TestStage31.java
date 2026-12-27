import echo.celestine.app.engine.UpdateLogic;

import java.util.Arrays;
import java.util.Collections;

/** 0.26.0 in-app update logic: version compare, asset pick,
 *  SHA256SUMS parse, URL/host validation. */
public class TestStage31 {
    private static int n;
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        n++;
        System.out.println("OK: " + msg);
    }

    public static void main(String[] args) {
        // Version parsing / comparison.
        check(UpdateLogic.compareVersions("0.26.0", "0.25.4") > 0,
                "0.26.0 newer than 0.25.4");
        check(UpdateLogic.compareVersions("v0.26.0", "0.26.0") == 0,
                "v prefix equals bare version");
        check(UpdateLogic.compareVersions("0.26", "0.26.0") == 0,
                "missing patch reads as 0");
        check(UpdateLogic.compareVersions("0.9.9", "0.10.0") < 0,
                "numeric compare, not lexicographic");
        check(UpdateLogic.compareVersions("1.0.0", "0.99.99") > 0,
                "major wins");
        check(UpdateLogic.compareVersions("abc", "0.26.0")
                == Integer.MIN_VALUE, "invalid version rejected");
        check(UpdateLogic.parseVersion("") == null, "empty rejected");
        check(UpdateLogic.parseVersion(null) == null, "null rejected");
        check(UpdateLogic.parseVersion("0.26.x") == null,
                "non-numeric part rejected");
        check(UpdateLogic.isUpdateAvailable("0.26.0", "v0.27.0"),
                "update available when latest is newer");
        check(!UpdateLogic.isUpdateAvailable("0.26.0", "v0.26.0"),
                "same version is not an update");
        check(!UpdateLogic.isUpdateAvailable("0.26.0", "v0.25.4"),
                "older release is not an update");
        check(!UpdateLogic.isUpdateAvailable("0.26.0", "junk"),
                "unparseable latest is not an update");

        // Asset name shape + picking.
        check(UpdateLogic.isReleaseApkName(
                "EchoApp-0.26.0-arm64-release.apk"), "release APK name");
        check(!UpdateLogic.isReleaseApkName(
                "EchoApp-0.26.0-arm64-debug.apk"), "debug APK rejected");
        check(!UpdateLogic.isReleaseApkName(
                "EchoApp-0.26.0-arm64-release.apk.idsig"),
                "idsig rejected");
        check(!UpdateLogic.isReleaseApkName(
                "../EchoApp-0.26.0-arm64-release.apk"),
                "path traversal rejected");
        check(!UpdateLogic.isReleaseApkName("Other-0.26.0-arm64-release.apk"),
                "other app rejected");
        check("0.26.0".equals(UpdateLogic.versionFromApkName(
                "EchoApp-0.26.0-arm64-release.apk")),
                "version read from asset name");
        check("EchoApp-0.27.0-arm64-release.apk".equals(
                UpdateLogic.pickApkAsset(Arrays.asList(
                        "EchoApp-0.26.0-arm64-release.apk",
                        "SHA256SUMS",
                        "EchoApp-0.27.0-arm64-release.apk",
                        "EchoApp-0.99.0-arm64-debug.apk"))),
                "highest release APK picked, debug ignored");
        check(UpdateLogic.pickApkAsset(
                Collections.singletonList("SHA256SUMS")) == null,
                "no APK asset -> null");
        check("SHA256SUMS".equals(UpdateLogic.pickSumsAsset(
                Arrays.asList("EchoApp-0.26.0-arm64-release.apk",
                        "SHA256SUMS"))), "SHA256SUMS picked");
        check("SHA256SUMS.txt".equals(UpdateLogic.pickSumsAsset(
                Collections.singletonList("SHA256SUMS.txt"))),
                "SHA256SUMS.txt picked");

        // SHA256SUMS parsing.
        String hash = "0123456789abcdef0123456789abcdef"
                + "0123456789abcdef0123456789abcdef";
        String sums = hash.toUpperCase()
                + "  EchoApp-0.26.0-arm64-release.apk\n"
                + hash + " *EchoApp-0.26.0-arm64-debug.apk\n"
                + "# comment\nnot a checksum line\n";
        check(hash.equals(UpdateLogic.parseSha256Sums(sums,
                "EchoApp-0.26.0-arm64-release.apk")),
                "checksum parsed, lowercased");
        check(hash.equals(UpdateLogic.parseSha256Sums(sums,
                "EchoApp-0.26.0-arm64-debug.apk")),
                "binary-mode *name parsed");
        check(UpdateLogic.parseSha256Sums(sums,
                "EchoApp-0.27.0-arm64-release.apk") == null,
                "missing entry -> null (abort)");
        check(UpdateLogic.parseSha256Sums(
                "zzzz  EchoApp-0.26.0-arm64-release.apk",
                "EchoApp-0.26.0-arm64-release.apk") == null,
                "malformed hash -> null");
        check(hash.equals(UpdateLogic.parseSha256Sums(
                hash + "  ./EchoApp-0.26.0-arm64-release.apk",
                "EchoApp-0.26.0-arm64-release.apk")),
                "./ prefix accepted");

        // Download URL validation: fixed repo, https, exact asset.
        String good = "https://github.com/iopsa/EchoApp/releases/"
                + "download/v0.26.0/EchoApp-0.26.0-arm64-release.apk";
        check(UpdateLogic.isAllowedDownloadUrl(good,
                "EchoApp-0.26.0-arm64-release.apk"), "release URL allowed");
        check(!UpdateLogic.isAllowedDownloadUrl(
                "http://github.com/iopsa/EchoApp/releases/download/"
                        + "v0.26.0/EchoApp-0.26.0-arm64-release.apk",
                "EchoApp-0.26.0-arm64-release.apk"), "http rejected");
        check(!UpdateLogic.isAllowedDownloadUrl(
                "https://github.com/other/EchoApp/releases/download/"
                        + "v0.26.0/EchoApp-0.26.0-arm64-release.apk",
                "EchoApp-0.26.0-arm64-release.apk"),
                "other repository rejected");
        check(!UpdateLogic.isAllowedDownloadUrl(
                "https://evil.example/iopsa/EchoApp/releases/download/"
                        + "v0.26.0/EchoApp-0.26.0-arm64-release.apk",
                "EchoApp-0.26.0-arm64-release.apk"), "other host rejected");
        check(!UpdateLogic.isAllowedDownloadUrl(good + "?x=1",
                "EchoApp-0.26.0-arm64-release.apk"), "query rejected");
        check(!UpdateLogic.isAllowedDownloadUrl(good,
                "EchoApp-0.27.0-arm64-release.apk"),
                "name mismatch rejected");
        check(!UpdateLogic.isAllowedDownloadUrl(
                "https://github.com/iopsa/EchoApp/releases/download/"
                        + "../EchoApp-0.26.0-arm64-release.apk",
                "EchoApp-0.26.0-arm64-release.apk"),
                "traversal tag rejected");

        // Redirect hosts.
        check(UpdateLogic.isAllowedRedirectUrl(
                "https://release-assets.githubusercontent.com/x?y=1"),
                "GitHub asset CDN redirect allowed");
        check(UpdateLogic.isAllowedRedirectUrl(
                "https://objects.githubusercontent.com/x"),
                "legacy GitHub CDN redirect allowed");
        check(!UpdateLogic.isAllowedRedirectUrl(
                "https://evil.example/x"), "foreign redirect rejected");
        check(!UpdateLogic.isAllowedRedirectUrl(
                "http://github.com/x"), "http redirect rejected");
        check(!UpdateLogic.isAllowedRedirectUrl(
                "https://github.com.evil.example/x"),
                "lookalike host rejected");

        // Atom feed parsing (0.26.3, avoids REST API rate limit).
        String feed = "<feed><entry><updated>2026-12-27T06:25:20Z</updated>"
                + "<link href=\"https://github.com/iopsa/EchoApp/releases/tag/v0.26.3\"/>"
                + "<title>EchoApp 0.26.3</title>"
                + "<content type=\"html\">&lt;p&gt;Fix &amp;amp; polish.&lt;/p&gt;</content>"
                + "</entry><entry><link href=\"https://github.com/iopsa/EchoApp/releases/tag/v0.26.1\"/>"
                + "</entry></feed>";
        check("v0.26.3".equals(UpdateLogic.atomLatestTag(feed)),
                "atom first entry tag parsed");
        check("EchoApp 0.26.3".equals(UpdateLogic.atomLatestTitle(feed)),
                "atom title parsed");
        check("Fix & polish.".equals(UpdateLogic.atomLatestNotes(feed)),
                "atom notes decoded to plain text");
        check(UpdateLogic.atomLatestTag("<feed></feed>") == null,
                "empty feed rejected");
        check("EchoApp-0.26.3-arm64-release.apk".equals(
                UpdateLogic.apkNameForVersion("0.26.3")),
                "asset name built from version");
        check(("https://github.com/iopsa/EchoApp/releases/download/"
                + "v0.26.3/SHA256SUMS").equals(
                UpdateLogic.downloadUrl("v0.26.3", "SHA256SUMS")),
                "download URL built and validated");

        System.out.println("TestStage31 PASSED (" + n + " checks)");
    }
}
