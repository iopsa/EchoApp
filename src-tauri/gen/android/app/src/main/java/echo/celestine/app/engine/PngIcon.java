package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Pure-Java PNG codec + icon transforms (no ImageIO on Android, no
 * Android Bitmap in the JVM tests). Decodes 8/16-bit gray, gray+alpha,
 * palette, RGB and RGBA PNGs (non-interlaced and Adam7), encodes RGBA.
 */
final class PngIcon {
    private PngIcon() {}

    static final class Image {
        int w, h;
        int[] argb; // row-major
        /**
         * Color-profile chunks (iCCP/gAMA/cHRM/sRGB) carried from
         * the source PNG so re-encoding does not silently drop the
         * profile and shift colors (stage 17). Each entry is
         * [type, data]; total size is capped at decode time.
         */
        final java.util.List<Object[]> profileChunks = new java.util.ArrayList<>();
        Image(int w, int h) {
            if (w <= 0 || h <= 0 || (long) w * h > 16_777_216L) {
                throw new IllegalArgumentException(
                        "PNG image dimensions out of range: " + w + "x" + h);
            }
            this.w = w; this.h = h; this.argb = new int[w * h];
        }
    }

    /** Largest dimension/pixel count for a normal icon decode. */
    private static final int MAX_DIM = 4096;
    private static final long MAX_PIXELS = 16_777_216L;
    private static final int MAX_PROFILE_BYTES = 1024 * 1024;

    /** IHDR dimensions without decoding pixels, or null. */
    static int[] dimensions(byte[] png) {
        if (!isPng(png) || png.length < 33) return null;
        int len = be32(png, 8);
        if (len != 13 || png[12] != 'I' || png[13] != 'H'
                || png[14] != 'D' || png[15] != 'R') return null;
        int w = be32(png, 16), h = be32(png, 20);
        if (w <= 0 || h <= 0) return null;
        return new int[]{w, h};
    }

    static boolean isPng(byte[] b) {
        return b != null && b.length > 8
                && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
    }

    static Image decode(byte[] png) throws IOException {
        return decode(png, MAX_DIM);
    }

    /**
     * Decode a user-picked replacement/splash image (stage 17):
     * dimensions may exceed the icon cap (e.g. a wide splash photo)
     * as long as the pixel count stays bounded, and the result is
     * downscaled to maxLongEdge so later resizes stay cheap. Throws
     * IOException for invalid/oversized images; callers turn that
     * into a warning + original-image fallback, not a failed clone.
     */
    static Image decodeForReplacement(byte[] png, int maxLongEdge)
            throws IOException {
        Image img = decode(png, 16384);
        int longest = Math.max(img.w, img.h);
        if (longest > maxLongEdge) {
            double scale = (double) maxLongEdge / longest;
            int w = Math.max(1, (int) Math.round(img.w * scale));
            int h = Math.max(1, (int) Math.round(img.h * scale));
            img = resize(img, w, h);
        }
        return img;
    }

    private static Image decode(byte[] png, int maxDim) throws IOException {
        if (!isPng(png) || png.length < 8
                || png[4] != 13 || png[5] != 10 || png[6] != 26 || png[7] != 10) {
            throw new IOException("not a PNG");
        }
        int w = 0, h = 0, bitDepth = 8, colorType = 6, interlace = 0;
        boolean seenIhdr = false;
        boolean seenIend = false;
        boolean seenIdat = false;
        boolean seenTrns = false;
        java.util.Set<String> seenAncillary = new java.util.HashSet<>();
        boolean idatEnded = false;
        java.util.Set<String> seenProfile = new java.util.HashSet<>();
        byte[] palette = null, trns = null;
        java.util.List<Object[]> profileChunks = new java.util.ArrayList<>();
        int profileBytes = 0;
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        int off = 8;
        boolean firstChunk = true;
        while (off < png.length) {
            if (off + 12 > png.length) {
                throw new IOException("truncated PNG chunk header");
            }
            int len = be32(png, off);
            String type = new String(png, off + 4, 4, "ASCII");
            int dataOff = off + 8;
            // Overflow-safe bounds: a chunk length near
            // Integer.MAX_VALUE must not wrap dataOff+len negative
            // and slip past into a huge allocation (stage 17, K2).
            // The 4 CRC bytes after the data must also be present.
            if (len < 0 || len > png.length - dataOff - 4) {
                throw new IOException("truncated PNG chunk " + type);
            }
            // Verify every chunk CRC: a corrupt chunk must fail
            // cleanly here, not produce a silently wrong icon.
            CRC32 crc = new CRC32();
            crc.update(png, off + 4, 4 + len);
            if ((int) crc.getValue() != be32(png, dataOff + len)) {
                throw new IOException("PNG chunk " + type + " has a bad CRC");
            }
            for (int i = 0; i < 4; i++) {
                char tc = type.charAt(i);
                if (!((tc >= 'A' && tc <= 'Z') || (tc >= 'a' && tc <= 'z'))) {
                    throw new IOException("PNG chunk type is not ASCII letters");
                }
            }
            if ((type.charAt(2) & 0x20) != 0) {
                throw new IOException("PNG chunk " + type
                        + " has the reserved bit set");
            }
            boolean knownCritical = "IHDR".equals(type) || "PLTE".equals(type)
                    || "IDAT".equals(type) || "IEND".equals(type);
            if (!knownCritical && Character.isUpperCase(type.charAt(0))) {
                throw new IOException("unknown critical PNG chunk " + type);
            }
            if (seenIdat && !"IDAT".equals(type)) idatEnded = true;
            if (firstChunk && !"IHDR".equals(type)) {
                throw new IOException("PNG does not start with IHDR");
            }
            firstChunk = false;
            switch (type) {
                case "IHDR":
                    if (len != 13 || seenIhdr) throw new IOException("bad PNG IHDR");
                    seenIhdr = true;
                    w = be32(png, dataOff); h = be32(png, dataOff + 4);
                    bitDepth = png[dataOff + 8] & 0xff;
                    colorType = png[dataOff + 9] & 0xff;
                    if ((png[dataOff + 10] & 0xff) != 0
                            || (png[dataOff + 11] & 0xff) != 0) {
                        throw new IOException("unsupported PNG compression/filter method");
                    }
                    interlace = png[dataOff + 12] & 0xff;
                    break;
                case "PLTE":
                    if (palette != null) {
                        throw new IOException("duplicate PNG PLTE chunk");
                    }
                    if (seenIdat) {
                        throw new IOException("PNG PLTE after IDAT");
                    }
                    if (len == 0 || len % 3 != 0 || len > 256 * 3) {
                        throw new IOException("bad PNG palette");
                    }
                    if (colorType == 0 || colorType == 4) {
                        throw new IOException("PNG PLTE is not allowed "
                                + "for grayscale images");
                    }
                    if (seenTrns) {
                        throw new IOException("PNG PLTE after tRNS");
                    }
                    int maxPalette = 1 << Math.min(bitDepth, 8);
                    if (len / 3 > maxPalette) {
                        throw new IOException("PNG palette has too many "
                                + "entries for its bit depth");
                    }
                    palette = new byte[len];
                    System.arraycopy(png, dataOff, palette, 0, len);
                    break;
                case "tRNS":
                    if (seenTrns) {
                        throw new IOException("duplicate PNG tRNS chunk");
                    }
                    seenTrns = true;
                    if (seenIdat) throw new IOException("PNG tRNS after IDAT");
                    if (colorType == 4 || colorType == 6) {
                        throw new IOException("PNG tRNS is not allowed "
                                + "for alpha images");
                    }
                    if (colorType == 3 && palette == null) {
                        throw new IOException("PNG tRNS before PLTE");
                    }
                    if ((colorType == 0 && len != 2)
                            || (colorType == 2 && len != 6)
                            || (colorType == 3
                                && (len == 0 || len > palette.length / 3))
                            || len > 256) {
                        throw new IOException("bad PNG tRNS");
                    }
                    trns = new byte[len];
                    System.arraycopy(png, dataOff, trns, 0, len);
                    break;
                case "iCCP":
                case "gAMA":
                case "cHRM":
                case "sRGB":
                    if (!seenProfile.add(type)) {
                        throw new IOException("duplicate PNG " + type + " chunk");
                    }
                    if (("sRGB".equals(type) && seenProfile.contains("iCCP"))
                            || ("iCCP".equals(type)
                                && seenProfile.contains("sRGB"))) {
                        throw new IOException(
                                "PNG must not contain both sRGB and iCCP");
                    }
                    if (seenIdat || palette != null) {
                        throw new IOException("PNG " + type
                                + " must come before PLTE/IDAT");
                    }
                    if (("gAMA".equals(type) && len != 4)
                            || ("cHRM".equals(type) && len != 32)
                            || ("sRGB".equals(type) && len != 1)) {
                        throw new IOException("bad PNG " + type + " length");
                    }
                    if ("iCCP".equals(type)) {
                        int nul = -1;
                        for (int i = 0; i < len; i++) {
                            if (png[dataOff + i] == 0) { nul = i; break; }
                        }
                        if (nul <= 0 || nul > 79 || nul + 1 >= len
                                || png[dataOff + nul + 1] != 0) {
                            throw new IOException("bad PNG iCCP profile");
                        }
                        for (int i = 0; i < nul; i++) {
                            int ch = png[dataOff + i] & 0xff;
                            if (ch < 32 || ch > 126) {
                                throw new IOException("bad PNG iCCP name");
                            }
                        }
                    }
                    if ("sRGB".equals(type)
                            && (png[dataOff] & 0xff) > 3) {
                        throw new IOException("bad PNG sRGB intent");
                    }
                    // Preserve the color profile for re-encoding,
                    // capped so a hostile profile cannot bloat RAM.
                    if (profileBytes + len <= MAX_PROFILE_BYTES) {
                        byte[] data = new byte[len];
                        System.arraycopy(png, dataOff, data, 0, len);
                        profileChunks.add(new Object[]{type, data});
                        profileBytes += len;
                    }
                    break;
                case "acTL":
                case "fcTL":
                case "fdAT":
                    // Animated PNG: decoding would silently flatten
                    // to the first frame. Reject so callers keep the
                    // original animated entry instead.
                    throw new IOException("animated PNG (APNG) is not "
                            + "supported for icon editing; original kept");
                case "npTc":
                    throw new IOException("nine-patch PNG is not "
                            + "supported for icon editing; original kept");
                case "bKGD": {
                    if (!seenAncillary.add(type)) {
                        throw new IOException("duplicate PNG bKGD chunk");
                    }
                    if (seenIdat) throw new IOException("PNG bKGD after IDAT");
                    if (colorType == 3 && palette == null) {
                        throw new IOException("PNG bKGD before PLTE");
                    }
                    int want = colorType == 3 ? 1
                            : (colorType == 0 || colorType == 4) ? 2 : 6;
                    if (len != want) throw new IOException("bad PNG bKGD length");
                    if (colorType == 3
                            && (png[dataOff] & 0xff) >= palette.length / 3) {
                        throw new IOException("PNG bKGD palette index out of range");
                    }
                    break;
                }
                case "hIST":
                    if (!seenAncillary.add(type)) {
                        throw new IOException("duplicate PNG hIST chunk");
                    }
                    if (seenIdat || palette == null) {
                        throw new IOException("PNG hIST must follow PLTE and precede IDAT");
                    }
                    if (len != palette.length / 3 * 2) {
                        throw new IOException("bad PNG hIST length");
                    }
                    break;
                case "tIME": {
                    if (!seenAncillary.add(type)) {
                        throw new IOException("duplicate PNG tIME chunk");
                    }
                    if (len != 7) throw new IOException("bad PNG tIME length");
                    int month = png[dataOff + 2] & 0xff;
                    int day = png[dataOff + 3] & 0xff;
                    int hour = png[dataOff + 4] & 0xff;
                    int min = png[dataOff + 5] & 0xff;
                    int sec = png[dataOff + 6] & 0xff;
                    if (month < 1 || month > 12 || day < 1 || day > 31
                            || hour > 23 || min > 59 || sec > 60) {
                        throw new IOException("bad PNG tIME value");
                    }
                    break;
                }
                case "pHYs":
                    if (!seenAncillary.add(type)) {
                        throw new IOException("duplicate PNG pHYs chunk");
                    }
                    if (seenIdat) throw new IOException("PNG pHYs after IDAT");
                    if (len != 9 || (png[dataOff + 8] & 0xff) > 1) {
                        throw new IOException("bad PNG pHYs chunk");
                    }
                    break;
                case "IDAT":
                    if (idatEnded) {
                        throw new IOException("PNG IDAT chunks are not "
                                + "consecutive");
                    }
                    if (colorType == 3 && palette == null) {
                        throw new IOException("PNG palette image has "
                                + "no PLTE before IDAT");
                    }
                    seenIdat = true;
                    if ((long) idat.size() + len > 128L * 1024 * 1024) {
                        throw new IOException("PNG image data is too large");
                    }
                    idat.write(png, dataOff, len);
                    break;
                case "IEND":
                    if (len != 0) throw new IOException("bad PNG IEND");
                    seenIend = true;
                    break;
                default:
                    break;
            }
            off = dataOff + len + 4;
            if (seenIend) break;
        }
        if (!seenIend) {
            throw new IOException("PNG is missing its IEND chunk");
        }
        if (!seenIdat) {
            throw new IOException("PNG has no IDAT image data");
        }
        if (seenIend && off < png.length) {
            // Chunks/data after IEND are not part of the image;
            // accepting them would let a second image hide there.
            throw new IOException("PNG has data after IEND");
        }
        if (!seenIhdr || w <= 0 || h <= 0 || w > maxDim || h > maxDim
                || (long) w * h > MAX_PIXELS) {
            throw new IOException("bad PNG size " + w + "x" + h);
        }
        if (interlace != 0 && interlace != 1) {
            throw new IOException("unsupported PNG interlace " + interlace);
        }
        validateBitDepth(colorType, bitDepth);
        if (colorType == 3 && (palette == null || palette.length % 3 != 0
                || palette.length > 256 * 3)) {
            throw new IOException("bad PNG palette");
        }
        int channels = channels(colorType);
        // Cap inflate at exactly the raw size the IHDR geometry
        // implies, so a tiny IDAT cannot expand to gigabytes.
        long expectedRaw = expectedRawSize(w, h, channels, bitDepth, interlace);
        byte[] raw = inflate(idat.toByteArray(), expectedRaw);
        Image img = new Image(w, h);
        img.profileChunks.addAll(profileChunks);
        if (interlace == 1) {
            int[][] passes = {{0,0,8,8},{4,0,8,8},{0,4,4,8},{2,0,4,4},{0,2,2,4},{1,0,2,2},{0,1,1,2}};
            int pos = 0;
            for (int[] p : passes) {
                int pw = (w - p[0] + p[2] - 1) / p[2];
                int ph = (h - p[1] + p[3] - 1) / p[3];
                if (pw <= 0 || ph <= 0) continue;
                pos = decodePass(raw, pos, pw, ph, channels, bitDepth, colorType,
                        palette, trns, img, p[0], p[1], p[2], p[3]);
            }
        } else {
            decodePass(raw, 0, w, h, channels, bitDepth, colorType, palette, trns, img, 0, 0, 1, 1);
        }
        return img;
    }

    private static int channels(int colorType) throws IOException {
        switch (colorType) {
            case 0: return 1;
            case 2: return 3;
            case 3: return 1;
            case 4: return 2;
            case 6: return 4;
            default: throw new IOException("unsupported PNG color type " + colorType);
        }
    }

    private static int decodePass(byte[] raw, int pos, int pw, int ph, int channels,
                                  int bitDepth, int colorType, byte[] palette, byte[] trns,
                                  Image img, int x0, int y0, int dx, int dy) throws IOException {
        int bitsPerPixel = channels * bitDepth;
        int rowBytes = (pw * bitsPerPixel + 7) / 8;
        int bpp = Math.max(1, bitsPerPixel / 8);
        byte[] prev = new byte[rowBytes];
        for (int y = 0; y < ph; y++) {
            if (pos < 0 || rowBytes > raw.length - pos - 1) {
                throw new IOException("truncated PNG");
            }
            int filter = raw[pos++] & 0xff;
            if (filter > 4) throw new IOException("bad PNG row filter " + filter);
            byte[] row = new byte[rowBytes];
            System.arraycopy(raw, pos, row, 0, rowBytes);
            pos += rowBytes;
            unfilter(row, prev, filter, bpp);
            for (int x = 0; x < pw; x++) {
                img.argb[(y0 + y * dy) * img.w + (x0 + x * dx)] =
                        pixel(row, x, channels, bitDepth, colorType, palette, trns);
            }
            prev = row;
        }
        return pos;
    }

    private static void unfilter(byte[] row, byte[] prev, int filter, int bpp) {
        for (int i = 0; i < row.length; i++) {
            int a = i >= bpp ? row[i - bpp] & 0xff : 0;
            int b = prev[i] & 0xff;
            int c = i >= bpp ? prev[i - bpp] & 0xff : 0;
            int v = row[i] & 0xff;
            switch (filter) {
                case 0: break;
                case 1: v += a; break;
                case 2: v += b; break;
                case 3: v += (a + b) / 2; break;
                case 4: v += paeth(a, b, c); break;
                default: break;
            }
            row[i] = (byte) v;
        }
    }

    private static int paeth(int a, int b, int c) {
        int p = a + b - c;
        int pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
        if (pa <= pb && pa <= pc) return a;
        if (pb <= pc) return b;
        return c;
    }

    private static int sample(byte[] row, int index, int bitDepth) {
        if (bitDepth == 8) return row[index] & 0xff;
        if (bitDepth == 16) return row[index * 2] & 0xff;
        // sub-byte: index is pixel index within row for single channel
        int bitPos = index * bitDepth;
        int bytePos = bitPos / 8;
        int shift = 8 - bitDepth - (bitPos % 8);
        int mask = (1 << bitDepth) - 1;
        int v = ((row[bytePos] & 0xff) >> shift) & mask;
        return v * 255 / mask;
    }

    private static int pixel(byte[] row, int x, int channels, int bitDepth,
                             int colorType, byte[] palette, byte[] trns)
            throws IOException {
        int r, g, b, a = 255;
        if (colorType == 3) {
            int idx = bitDepth == 8 ? row[x] & 0xff : rawIndex(row, x, bitDepth);
            if (palette == null || idx * 3 + 2 >= palette.length) {
                throw new IOException("PNG palette index " + idx
                        + " is out of range");
            }
            r = palette[idx * 3] & 0xff;
            g = palette[idx * 3 + 1] & 0xff;
            b = palette[idx * 3 + 2] & 0xff;
            if (trns != null && idx < trns.length) a = trns[idx] & 0xff;
        } else if (channels == 1) {
            r = g = b = sample(row, x, bitDepth);
            // tRNS for grayscale: one transparent gray value (16-bit).
            if (trns != null && trns.length >= 2
                    && rawSample(row, x, bitDepth)
                            == ((trns[0] & 0xff) << 8 | (trns[1] & 0xff))) {
                a = 0;
            }
        } else {
            int base = x * channels;
            r = sample(row, base, bitDepth);
            if (channels >= 3) {
                g = sample(row, base + 1, bitDepth);
                b = sample(row, base + 2, bitDepth);
            } else { g = b = r; }
            if (channels == 2) a = sample(row, base + 1, bitDepth);
            if (channels == 4) a = sample(row, base + 3, bitDepth);
            // tRNS for RGB: one transparent color (3 x 16-bit values;
            // for 8-bit images the low byte must be zero per spec, so
            // comparing raw samples against the 16-bit values works
            // for both depths).
            if (colorType == 2 && trns != null && trns.length >= 6
                    && rawSample(row, base, bitDepth) == be16(trns, 0)
                    && rawSample(row, base + 1, bitDepth) == be16(trns, 2)
                    && rawSample(row, base + 2, bitDepth) == be16(trns, 4)) {
                a = 0;
            }
        }
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int be16(byte[] b, int off) {
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }

    /** Unscaled sample value (for tRNS comparison). */
    private static int rawSample(byte[] row, int index, int bitDepth) {
        if (bitDepth == 8) return row[index] & 0xff;
        if (bitDepth == 16) {
            return ((row[index * 2] & 0xff) << 8) | (row[index * 2 + 1] & 0xff);
        }
        return rawIndex(row, index, bitDepth);
    }

    private static int rawIndex(byte[] row, int x, int bitDepth) {
        int bitPos = x * bitDepth;
        int shift = 8 - bitDepth - (bitPos % 8);
        return ((row[bitPos / 8] & 0xff) >> shift) & ((1 << bitDepth) - 1);
    }

    static byte[] encode(Image img) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (int y = 0; y < img.h; y++) {
            raw.write(0); // filter none
            for (int x = 0; x < img.w; x++) {
                int p = img.argb[y * img.w + x];
                raw.write((p >> 16) & 0xff);
                raw.write((p >> 8) & 0xff);
                raw.write(p & 0xff);
                raw.write((p >> 24) & 0xff);
            }
        }
        byte[] compressed = deflate(raw.toByteArray());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x89); out.write('P'); out.write('N'); out.write('G');
        out.write(13); out.write(10); out.write(26); out.write(10);
        ByteArrayOutputStream ihdr = new ByteArrayOutputStream();
        putBe32(ihdr, img.w); putBe32(ihdr, img.h);
        ihdr.write(8); ihdr.write(6); ihdr.write(0); ihdr.write(0); ihdr.write(0);
        writeChunk(out, "IHDR", ihdr.toByteArray());
        java.util.Set<String> writtenProfile = new java.util.HashSet<>();
        for (Object[] chunk : img.profileChunks) {
            if (writtenProfile.add((String) chunk[0])) {
                writeChunk(out, (String) chunk[0], (byte[]) chunk[1]);
            }
        }
        writeChunk(out, "IDAT", compressed);
        writeChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) {
        putBe32(out, data.length);
        byte[] t = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.write(t, 0, 4);
        out.write(data, 0, data.length);
        CRC32 crc = new CRC32();
        crc.update(t);
        crc.update(data);
        putBe32(out, (int) crc.getValue());
    }

    private static int be32(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    private static void putBe32(ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xff); out.write((v >> 16) & 0xff);
        out.write((v >> 8) & 0xff); out.write(v & 0xff);
    }

    private static void validateBitDepth(int colorType, int bitDepth)
            throws IOException {
        boolean ok;
        switch (colorType) {
            case 0: ok = bitDepth == 1 || bitDepth == 2 || bitDepth == 4
                    || bitDepth == 8 || bitDepth == 16; break;
            case 3: ok = bitDepth == 1 || bitDepth == 2 || bitDepth == 4
                    || bitDepth == 8; break;
            case 2: case 4: case 6:
                ok = bitDepth == 8 || bitDepth == 16; break;
            default: ok = false; break;
        }
        if (!ok) {
            throw new IOException("illegal PNG bit depth " + bitDepth
                    + " for color type " + colorType);
        }
    }

    private static long expectedRawSize(int w, int h, int channels,
                                        int bitDepth, int interlace) {
        long total = 0;
        if (interlace == 1) {
            int[][] passes = {{0,0,8,8},{4,0,8,8},{0,4,4,8},{2,0,4,4},
                    {0,2,2,4},{1,0,2,2},{0,1,1,2}};
            for (int[] pass : passes) {
                int pw = (w - pass[0] + pass[2] - 1) / pass[2];
                int ph = (h - pass[1] + pass[3] - 1) / pass[3];
                if (pw <= 0 || ph <= 0) continue;
                long rowBytes = ((long) pw * channels * bitDepth + 7) / 8;
                total += ph * (1 + rowBytes);
            }
        } else {
            long rowBytes = ((long) w * channels * bitDepth + 7) / 8;
            total = (long) h * (1 + rowBytes);
        }
        return total;
    }

    private static byte[] inflate(byte[] data, long cap) throws IOException {
        Inflater inf = new Inflater();
        inf.setInput(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        try {
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break;
                } else {
                    if (out.size() + n > cap) {
                        throw new IOException("PNG image data expands "
                                + "beyond its declared size");
                    }
                    out.write(buf, 0, n);
                }
            }
        } catch (java.util.zip.DataFormatException e) {
            throw new IOException("bad PNG data: " + e.getMessage());
        }
        try {
            if (!inf.finished()) {
                throw new IOException("truncated PNG zlib stream");
            }
            if (inf.getRemaining() > 0) {
                throw new IOException("PNG zlib stream has trailing bytes");
            }
            if (out.size() != cap) {
                throw new IOException("PNG image data size does not "
                        + "match its declared geometry");
            }
        } finally { inf.end(); }
        return out.toByteArray();
    }

    private static byte[] deflate(byte[] data) {
        Deflater def = new Deflater(Deflater.BEST_COMPRESSION);
        def.setInput(data);
        def.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        while (!def.finished()) {
            int n = def.deflate(buf);
            out.write(buf, 0, n);
        }
        def.end();
        return out.toByteArray();
    }

    // --- Transforms ---

    /**
     * Resize with stepwise halving on large downscales: bilinear
     * in one coarse step (e.g. 1600px to 512px) samples only a
     * few source pixels and aliases fine detail. Halving first
     * keeps every step within a 2:1 ratio. Same-size is a copy.
     */
    static Image resize(Image src, int w, int h) {
        Image cur = src;
        while (cur.w > w || cur.h > h) {
            int nw = cur.w / 2 >= w ? Math.max(w, cur.w / 2) : cur.w;
            int nh = cur.h / 2 >= h ? Math.max(h, cur.h / 2) : cur.h;
            if (nw == cur.w && nh == cur.h) break;
            cur = resizeOnce(cur, nw, nh);
        }
        return resizeOnce(cur, w, h);
    }

    private static Image resizeOnce(Image src, int w, int h) {
        // Always copy: callers mutate the result (tint/flip/badge),
        // and src may be the shared replacement/splash image reused
        // for every icon entry.
        if (src.w == w && src.h == h) {
            Image copy = new Image(w, h);
            System.arraycopy(src.argb, 0, copy.argb, 0, src.argb.length);
            copy.profileChunks.addAll(src.profileChunks);
            return copy;
        }
        Image out = new Image(w, h);
        out.profileChunks.addAll(src.profileChunks);
        for (int y = 0; y < h; y++) {
            double sy = (y + 0.5) * src.h / h - 0.5;
            int y0 = clamp((int) Math.floor(sy), 0, src.h - 1);
            int y1 = clamp(y0 + 1, 0, src.h - 1);
            double fy = clampD(sy - Math.floor(sy), 0, 1);
            for (int x = 0; x < w; x++) {
                double sx = (x + 0.5) * src.w / w - 0.5;
                int x0 = clamp((int) Math.floor(sx), 0, src.w - 1);
                int x1 = clamp(x0 + 1, 0, src.w - 1);
                double fx = clampD(sx - Math.floor(sx), 0, 1);
                out.argb[y * w + x] = bilerp(
                        src.argb[y0 * src.w + x0], src.argb[y0 * src.w + x1],
                        src.argb[y1 * src.w + x0], src.argb[y1 * src.w + x1], fx, fy);
            }
        }
        return out;
    }

    /**
     * Bilinear interpolation in premultiplied-alpha space (stage
     * 17): interpolating straight RGBA lets the RGB of fully
     * transparent pixels bleed into edges as a colored halo.
     */
    private static int bilerp(int p00, int p10, int p01, int p11, double fx, double fy) {
        int[] pixels = {p00, p10, p01, p11};
        double[] weights = {(1 - fx) * (1 - fy), fx * (1 - fy),
                (1 - fx) * fy, fx * fy};
        double a = 0, r = 0, g = 0, b = 0;
        for (int i = 0; i < 4; i++) {
            double pa = ((pixels[i] >> 24) & 0xff) / 255.0;
            a += pa * weights[i];
            r += ((pixels[i] >> 16) & 0xff) * pa * weights[i];
            g += ((pixels[i] >> 8) & 0xff) * pa * weights[i];
            b += (pixels[i] & 0xff) * pa * weights[i];
        }
        if (a <= 0.001) return 0;
        int ia = clamp((int) Math.round(a * 255), 0, 255);
        int ir = clamp((int) Math.round(r / a), 0, 255);
        int ig = clamp((int) Math.round(g / a), 0, 255);
        int ib = clamp((int) Math.round(b / a), 0, 255);
        return (ia << 24) | (ir << 16) | (ig << 8) | ib;
    }

    /** Center-crop to target aspect, then resize (full-bleed cover). */
    static Image resizeCover(Image src, int w, int h) {
        double target = (double) w / h;
        double source = (double) src.w / src.h;
        int cw = src.w, ch = src.h;
        if (source > target) cw = Math.max(1, (int) Math.round(src.h * target));
        else if (source < target) ch = Math.max(1, (int) Math.round(src.w / target));
        int x0 = (src.w - cw) / 2, y0 = (src.h - ch) / 2;
        Image crop = new Image(cw, ch);
        crop.profileChunks.addAll(src.profileChunks);
        for (int y = 0; y < ch; y++) {
            System.arraycopy(src.argb, (y0 + y) * src.w + x0,
                    crop.argb, y * cw, cw);
        }
        return resize(crop, w, h);
    }

    static void tint(Image img, int rgb) {
        int tr = (rgb >> 16) & 0xff, tg = (rgb >> 8) & 0xff, tb = rgb & 0xff;
        for (int i = 0; i < img.argb.length; i++) {
            int p = img.argb[i];
            int a = (p >> 24) & 0xff;
            if (a == 0) continue;
            int lum = luminance(p);
            // Colorize: keep luminance, take hue from tint color.
            int r = clamp(lum * tr / 128, 0, 255);
            int g = clamp(lum * tg / 128, 0, 255);
            int b = clamp(lum * tb / 128, 0, 255);
            img.argb[i] = (a << 24) | (r << 16) | (g << 8) | b;
        }
    }

    static void grayscale(Image img) {
        for (int i = 0; i < img.argb.length; i++) {
            int p = img.argb[i];
            if ((p >>> 24) == 0) { img.argb[i] = 0; continue; }
            int lum = luminance(p);
            img.argb[i] = (p & 0xff000000) | (lum << 16) | (lum << 8) | lum;
        }
    }

    private static int luminance(int p) {
        int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
        return (r * 299 + g * 587 + b * 114) / 1000;
    }

    /**
     * Rotate clockwise by any angle (0-360) within the original canvas
     * (icons are square), bilinear sampling, transparent outside.
     * Exact quarter turns keep crisp pixels via the same sampling grid.
     */
    static Image rotate(Image src, int degrees) {
        int d = ((degrees % 360) + 360) % 360;
        if (d == 0) {
            Image copy = new Image(src.w, src.h);
            System.arraycopy(src.argb, 0, copy.argb, 0, src.argb.length);
            copy.profileChunks.addAll(src.profileChunks);
            return copy;
        }
        double rad = Math.toRadians(d);
        double cos = Math.cos(rad), sin = Math.sin(rad);
        Image out = new Image(src.w, src.h);
        out.profileChunks.addAll(src.profileChunks);
        double cx = (src.w - 1) / 2.0, cy = (src.h - 1) / 2.0;
        for (int y = 0; y < src.h; y++) {
            for (int x = 0; x < src.w; x++) {
                double nx = x - cx, ny = y - cy;
                // Inverse rotation (counter-clockwise) to find source pixel.
                double sx = cx + nx * cos + ny * sin;
                double sy = cy - nx * sin + ny * cos;
                out.argb[y * src.w + x] = sampleBilinear(src, sx, sy);
            }
        }
        return out;
    }

    private static int sampleBilinear(Image src, double sx, double sy) {
        int x0 = (int) Math.floor(sx), y0 = (int) Math.floor(sy);
        double fx = sx - x0, fy = sy - y0;
        double a = 0, r = 0, g = 0, b = 0;
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = 0; dx <= 1; dx++) {
                int px = x0 + dx, py = y0 + dy;
                if (px < 0 || px >= src.w || py < 0 || py >= src.h) continue;
                double w = (dx == 0 ? 1 - fx : fx) * (dy == 0 ? 1 - fy : fy);
                int p = src.argb[py * src.w + px];
                double pa = ((p >> 24) & 0xff) / 255.0;
                a += pa * w;
                r += ((p >> 16) & 0xff) * pa * w;
                g += ((p >> 8) & 0xff) * pa * w;
                b += (p & 0xff) * pa * w;
            }
        }
        if (a <= 0.001) return 0;
        int ia = clamp((int) Math.round(a * 255), 0, 255);
        int ir = clamp((int) Math.round(r / a), 0, 255);
        int ig = clamp((int) Math.round(g / a), 0, 255);
        int ib = clamp((int) Math.round(b / a), 0, 255);
        return (ia << 24) | (ir << 16) | (ig << 8) | ib;
    }

    static void flipHorizontal(Image img) {
        for (int y = 0; y < img.h; y++) {
            for (int x = 0; x < img.w / 2; x++) {
                int i = y * img.w + x, j = y * img.w + (img.w - 1 - x);
                int t = img.argb[i]; img.argb[i] = img.argb[j]; img.argb[j] = t;
            }
        }
    }

    // 3x5 digit font, rows top to bottom.
    private static final String[] DIGITS = {
        "111101101101111", "010110010010111", "111001111100111",
        "111001111001111", "101101111001001", "111100111001111",
        "111100111101111", "111001010010010", "111101111101111",
        "111101111001111"
    };

    /** Draw a filled circle badge with the number at bottom-right. */
    static void badge(Image img, int number) {
        String text = Integer.toString(number);
        int radius = Math.max(10, Math.min(img.w, img.h) / 4);
        int cx = img.w - radius - 2, cy = img.h - radius - 2;
        int badgeColor = 0xff111827;
        int ringColor = 0xffffffff;
        for (int y = 0; y < img.h; y++) {
            for (int x = 0; x < img.w; x++) {
                int dist2 = (x - cx) * (x - cx) + (y - cy) * (y - cy);
                if (dist2 <= radius * radius) img.argb[y * img.w + x] = badgeColor;
                else if (dist2 <= (radius + 2) * (radius + 2)) img.argb[y * img.w + x] = ringColor;
            }
        }
        int scale = Math.max(1, (radius * 2) / (text.length() * 4 + 2));
        int textW = text.length() * 4 * scale - scale;
        int textH = 5 * scale;
        int startX = cx - textW / 2, startY = cy - textH / 2;
        for (int i = 0; i < text.length(); i++) {
            String glyph = DIGITS[text.charAt(i) - '0'];
            for (int gy = 0; gy < 5; gy++) {
                for (int gx = 0; gx < 3; gx++) {
                    if (glyph.charAt(gy * 3 + gx) != '1') continue;
                    for (int sy = 0; sy < scale; sy++) {
                        for (int sx = 0; sx < scale; sx++) {
                            int x = startX + i * 4 * scale + gx * scale + sx;
                            int y = startY + gy * scale + sy;
                            if (x >= 0 && x < img.w && y >= 0 && y < img.h) {
                                img.argb[y * img.w + x] = 0xffffffff;
                            }
                        }
                    }
                }
            }
        }
    }

    /** Apply icon options to one icon PNG; returns new PNG bytes. */
    static byte[] process(byte[] originalPng, CloneOptions opts, Image replacement) throws IOException {
        Image img = decode(originalPng);
        if (replacement != null) {
            // 0.27.9: never shrink the picked image to a tiny stub
            // entry. Split/base APKs often carry placeholder icon
            // entries of a few pixels (real densities live in a
            // density split); resizing the replacement to the stub
            // size produced the tiny blurred blob the installer
            // showed for a Twitter split clone. Keep at least
            // 256px on the short side (capped at 512 long side):
            // Android scales the bitmap down to the icon bounds,
            // which stays sharp, while a stub-size bitmap scaled
            // up is a blur.
            int w = img.w, h = img.h;
            double scale = Math.max(1.0, 256.0 / Math.min(w, h));
            scale = Math.min(scale, 512.0 / Math.max(w, h));
            if (scale > 1.0) {
                w = Math.max(1, (int) Math.round(w * scale));
                h = Math.max(1, (int) Math.round(h * scale));
            }
            img = resizeCover(replacement, w, h);
        }
        if (opts.iconGrayscale) grayscale(img);
        if (opts.iconTintRgb >= 0) tint(img, opts.iconTintRgb);
        if (opts.iconFlipHorizontal) flipHorizontal(img);
        img = rotate(img, opts.iconRotateDegrees);
        if (opts.iconBadgeNumber > 0) badge(img, opts.iconBadgeNumber);
        return encode(img);
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
    private static double clampD(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }
}
