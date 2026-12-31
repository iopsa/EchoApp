package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 0.27.20: recover a clone's custom icon from the installed clone
 * itself, the way App Cloner does. The custom image is not in the
 * metadata stamp and the internal note is lost on uninstall, but
 * the icon the user sees is embedded in the installed clone. When
 * EchoApp built the clone with the whole-icon fallback, that final
 * icon is a plain PNG entry (res/drawable-nodpi/echoapp_icon.png,
 * possibly numbered) and can be read back losslessly. The
 * foreground-only entry (echoapp_icon_fg.png) is NOT a whole icon
 * and is never returned; callers fall back to rendering the
 * installed clone's launcher icon instead.
 */
public final class IconRecovery {
    private IconRecovery() {}

    private static final int MAX_ENTRY_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ICON_EDGE = 512;

    static boolean isWholeIconEntry(String name) {
        if (name == null) return false;
        if (!name.startsWith("res/drawable-nodpi/echoapp_icon")
                || !name.endsWith(".png")) {
            return false;
        }
        String mid = name.substring(
                "res/drawable-nodpi/echoapp_icon".length(),
                name.length() - ".png".length());
        // "" = echoapp_icon.png, digits = numbered collision copy.
        // "_fg" (foreground layer) and anything else is rejected.
        if (mid.isEmpty()) return true;
        for (int i = 0; i < mid.length(); i++) {
            if (!Character.isDigit(mid.charAt(i))) return false;
        }
        return true;
    }

    /**
     * Embedded whole-icon PNG bytes from a clone APK, normalized to
     * at most 512px on the long edge (the existing lossless icon
     * pipeline size). Returns null when the APK has no usable
     * embedded whole icon; never throws for a bad/missing file.
     */
    public static byte[] embeddedWholeIconPng(File apk) {
        if (apk == null || !apk.isFile()) return null;
        byte[] best = null;
        int bestEdge = 0;
        try (ZipFile zip = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()
                        || !isWholeIconEntry(entry.getName())
                        || entry.getSize() > MAX_ENTRY_BYTES) {
                    continue;
                }
                byte[] bytes = readEntry(zip, entry);
                if (bytes == null) continue;
                PngIcon.Image img;
                try {
                    img = PngIcon.decode(bytes);
                } catch (IOException | RuntimeException e) {
                    continue;
                }
                if (img == null || img.w < 48 || img.h < 48) {
                    continue;
                }
                int edge = Math.max(img.w, img.h);
                if (edge <= bestEdge) continue;
                if (edge > MAX_ICON_EDGE) {
                    double scale = (double) MAX_ICON_EDGE / edge;
                    img = PngIcon.resize(img,
                            Math.max(1, (int) Math.round(
                                    img.w * scale)),
                            Math.max(1, (int) Math.round(
                                    img.h * scale)));
                    bytes = PngIcon.encode(img);
                }
                best = bytes;
                bestEdge = edge;
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        return best;
    }

    private static byte[] readEntry(ZipFile zip, ZipEntry entry) {
        try (InputStream in = zip.getInputStream(entry)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_ENTRY_BYTES) return null;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
