package echo.celestine.app.engine;

import java.io.File;
import java.io.FileOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 0.27.20 icon recovery from the installed clone: the embedded
 * whole-icon PNG EchoApp wrote into a clone is read back
 * losslessly; foreground-only entries, corrupt PNGs, tiny icons
 * and missing files yield null so the bridge falls back to
 * rendering the launcher icon. Oversized icons are normalized to
 * the 512px pipeline size.
 * args: outDir
 */
public class TestStage42 {
    private static int checks;

    private static void check(boolean c, String m) {
        if (!c) throw new AssertionError("FAIL: " + m);
        checks++;
        System.out.println("OK: " + m);
    }

    private static byte[] png(int w, int h, int argb) {
        PngIcon.Image img = new PngIcon.Image(w, h);
        java.util.Arrays.fill(img.argb, argb);
        return PngIcon.encode(img);
    }

    private static File zip(File dir, String name, Object[][] entries)
            throws Exception {
        File f = new File(dir, name);
        try (ZipOutputStream z = new ZipOutputStream(
                new FileOutputStream(f))) {
            for (Object[] e : entries) {
                z.putNextEntry(new ZipEntry((String) e[0]));
                z.write((byte[]) e[1]);
                z.closeEntry();
            }
        }
        return f;
    }

    public static void main(String[] args) throws Exception {
        File outDir = new File(args[0]);
        outDir.mkdirs();
        byte[] icon512 = png(512, 512, 0xff336699);

        File whole = zip(outDir, "whole.apk", new Object[][]{
            {"AndroidManifest.xml", new byte[]{1, 2, 3}},
            {"res/drawable-nodpi/echoapp_icon.png", icon512},
        });
        byte[] got = IconRecovery.embeddedWholeIconPng(whole);
        check(got != null && java.util.Arrays.equals(got, icon512),
                "embedded whole-icon PNG read back losslessly");

        File numbered = zip(outDir, "numbered.apk", new Object[][]{
            {"res/drawable-nodpi/echoapp_icon2.png", icon512},
        });
        check(IconRecovery.embeddedWholeIconPng(numbered) != null,
                "numbered whole-icon entry accepted");

        File fgOnly = zip(outDir, "fg.apk", new Object[][]{
            {"res/drawable-nodpi/echoapp_icon_fg.png", icon512},
        });
        check(IconRecovery.embeddedWholeIconPng(fgOnly) == null,
                "foreground-only entry is not a whole icon");

        File corrupt = zip(outDir, "corrupt.apk", new Object[][]{
            {"res/drawable-nodpi/echoapp_icon.png",
                "not a png".getBytes("UTF-8")},
        });
        check(IconRecovery.embeddedWholeIconPng(corrupt) == null,
                "corrupt embedded PNG rejected");

        File tiny = zip(outDir, "tiny.apk", new Object[][]{
            {"res/drawable-nodpi/echoapp_icon.png",
                png(16, 16, 0xff000000)},
        });
        check(IconRecovery.embeddedWholeIconPng(tiny) == null,
                "tiny embedded icon rejected");

        File big = zip(outDir, "big.apk", new Object[][]{
            {"res/drawable-nodpi/echoapp_icon.png",
                png(1024, 1024, 0xff224466)},
        });
        byte[] normalized = IconRecovery.embeddedWholeIconPng(big);
        int[] dims = normalized == null ? null
                : PngIcon.dimensions(normalized);
        check(dims != null && dims[0] <= 512 && dims[1] <= 512,
                "oversized embedded icon normalized to 512px");

        File none = zip(outDir, "none.apk", new Object[][]{
            {"res/mipmap-xxxhdpi/ic_launcher.png", icon512},
        });
        check(IconRecovery.embeddedWholeIconPng(none) == null,
                "no embedded whole icon yields null for render fallback");
        check(IconRecovery.embeddedWholeIconPng(
                new File(outDir, "missing.apk")) == null,
                "missing APK yields null, never throws");
        check(IconRecovery.embeddedWholeIconPng(null) == null,
                "null APK yields null");

        System.out.println("TestStage42: " + checks + " checks");
    }
}
