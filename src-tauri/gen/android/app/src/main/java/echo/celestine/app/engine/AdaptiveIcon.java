package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Adaptive-icon helpers (stage 12).
 *
 * Modern apps often ship only an adaptive icon: an
 * res/mipmap-anydpi-v26/ic_launcher.xml pointing at foreground and
 * background drawables, which may be PNG/WebP bitmaps, vector drawable
 * XML, or a color resource. The engine handles what can be changed
 * safely by replacing existing ZIP entries:
 *   - foreground/background PNG bitmaps: full icon processing
 *     (replace/tint/grayscale/rotate/flip/badge) via PngIcon;
 *   - foreground/background WebP bitmaps: via the platform WebpCodec
 *     hook (Android BitmapFactory in the bridge);
 *   - vector drawable XML: tint/grayscale by patching fillColor /
 *     strokeColor color values; rotate/flip by wrapping the vector
 *     children in a <group> with rotation/scaleX transform attributes
 *     (stage 15). Replace and badge cannot be applied to vectors this
 *     way and are reported honestly in the clone result warnings.
 *   - background color resources: the adaptive XML background
 *     reference is resolved to a color resource id and recolored in
 *     resources.arsc (stage 15).
 * Adding brand-new resource entries would require rebuilding
 * resources.arsc and is deliberately not attempted.
 */
final class AdaptiveIcon {
    private AdaptiveIcon() {}

    /** res/mipmap-anydpi-v26/ic_launcher*.xml style adaptive icon XML. */
    static boolean isAdaptiveIconXml(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("res/")
                && lower.contains("anydpi")
                && lower.contains("launcher")
                && lower.endsWith(".xml");
    }

    /** Foreground/background part of an adaptive icon (any format). */
    static boolean isAdaptivePartEntry(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("res/")
                && lower.contains("launcher")
                && (lower.contains("foreground") || lower.contains("background"));
    }

    /** Vector/bitmap drawable XML that may be an adaptive icon part. */
    static boolean isVectorIconEntry(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("res/drawable")
                && (lower.contains("launcher") || lower.contains("app_icon"))
                && lower.endsWith(".xml")
                && !lower.contains("anydpi");
    }

    /**
     * Recolor fillColor/strokeColor values in a binary-XML vector
     * drawable. Returns patched bytes, or null when no literal color
     * attribute was found (colors may be resource references, which we
     * cannot resolve without parsing resources.arsc).
     */
    static byte[] recolorVector(byte[] axml, int tintRgb, boolean grayscale) {
        if (axml == null || axml.length < 8) return null;
        if (tintRgb < 0 && !grayscale) return null;
        try {
            if (Le.u16(axml, 0) != 0x0003) return null;
            StringPool pool = null;
            List<int[]> chunks = chunks(axml);
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0001 && pool == null) {
                    pool = StringPool.parse(axml, chunk[0]);
                }
            }
            if (pool == null) return null;
            byte[] out = axml.clone();
            int changed = 0;
            for (int[] chunk : chunks) {
                if (chunk[2] != 0x0102) continue; // START_ELEMENT
                for (int[] at : attributes(axml, chunk)) {
                    int a = at[0];
                    String attrName = str(pool, at[2]);
                    // Stage 29: gradient stops and shape solid/stroke
                    // colors are literal colors too; a gradient-filled
                    // vector (common in Meta icons) previously had no
                    // recolorable fillColor and was skipped whole.
                    if (!"fillColor".equals(attrName)
                            && !"strokeColor".equals(attrName)
                            && !"startColor".equals(attrName)
                            && !"centerColor".equals(attrName)
                            && !"endColor".equals(attrName)
                            && !"color".equals(attrName)) continue;
                    if (!isAndroidAttr(pool, at[1])) continue;
                    int dataType = axml[a + 15] & 0xff;
                    // Typed color values: 0x1c ARGB8, 0x1d RGB8,
                    // 0x1e ARGB4, 0x1f RGB4. Normalize 4-bit/RGB
                    // forms to ARGB8 before recoloring and write
                    // back as ARGB8; recoloring the packed 4-bit
                    // value as if it were ARGB8 destroys the color.
                    if (dataType < 0x1c || dataType > 0x1f) continue;
                    int argb = Arsc.normalizeColor(dataType, Le.i32(axml, a + 16));
                    int recolored = recolor(argb, tintRgb, grayscale);
                    if (recolored != argb || dataType != 0x1c) {
                        out[a + 15] = 0x1c;
                        Le.putI32(out, a + 16, recolored);
                        changed++;
                    }
                }
            }
            return changed > 0 ? out : null;
        } catch (Exception e) {
            return null; // malformed XML: keep original entry
        }
    }

    /** True for android-namespace (or namespace-less) attributes. */
    private static boolean isAndroidAttr(StringPool pool, int nsIdx) {
        if (nsIdx < 0) return true;
        return ANDROID_NS.equals(str(pool, nsIdx));
    }

    private static int recolor(int argb, int tintRgb, boolean grayscale) {
        return Arsc.recolor(argb, tintRgb, grayscale);
    }

    private static final String ANDROID_NS =
            "http://schemas.android.com/apk/res/android";

    /**
     * Color resource ids referenced as adaptive-icon background
     * (<background android:drawable="@color/..."/>). Empty when the
     * background is a bitmap/vector drawable instead.
     */
    static Set<Integer> backgroundColorResIds(byte[] axml) {
        Set<Integer> out = new HashSet<>();
        try {
            if (axml == null || axml.length < 8 || Le.u16(axml, 0) != 0x0003) return out;
            StringPool pool = null;
            List<int[]> chunks = chunks(axml);
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0001 && pool == null) pool = StringPool.parse(axml, chunk[0]);
            }
            if (pool == null) return out;
            for (int[] chunk : chunks) {
                if (chunk[2] != 0x0102) continue;
                String element = str(pool, Le.i32(axml, chunk[0] + 20));
                if (!"background".equals(element)) continue;
                for (int[] at : attributes(axml, chunk)) {
                    String name = str(pool, at[2]);
                    int dataType = axml[at[0] + 15] & 0xff;
                    if ("drawable".equals(name) && dataType == 0x01
                            && isAndroidAttr(pool, at[1])) {
                        out.add(Le.i32(axml, at[0] + 16));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * Stage 22: drawable resource ids referenced by an adaptive-icon
     * XML (<foreground>/<background>/<monochrome>) or any drawable XML
     * (layer-list items, bitmap src). Names are obfuscated in real
     * apps, so parts must be found by reference, not by file name.
     */
    static java.util.Set<Integer> drawableRefIds(byte[] axml) {
        java.util.Set<Integer> out = new HashSet<>();
        try {
            if (axml == null || axml.length < 8 || Le.u16(axml, 0) != 0x0003) return out;
            StringPool pool = null;
            List<int[]> chunks = chunks(axml);
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0001 && pool == null) {
                    pool = StringPool.parse(axml, chunk[0]);
                }
            }
            if (pool == null) return out;
            for (int[] chunk : chunks) {
                if (chunk[2] != 0x0102) continue;
                String element = str(pool, Le.i32(axml, chunk[0] + 20));
                // Stage 29: wrapper drawables too. An adaptive
                // foreground is very often an <inset> (padding)
                // around the real vector/bitmap, or a layer-list /
                // selector / ripple; not following those left the
                // inner icon unresolved and the edit silently
                // skipped (device: Muse icon unchanged).
                boolean part = "foreground".equals(element)
                        || "background".equals(element)
                        || "monochrome".equals(element)
                        || "item".equals(element)
                        || "bitmap".equals(element)
                        || "inset".equals(element)
                        || "layer-list".equals(element)
                        || "selector".equals(element)
                        || "ripple".equals(element)
                        || "scale".equals(element)
                        || "clip".equals(element)
                        || "rotate".equals(element)
                        || "animated-vector".equals(element)
                        || "level-list".equals(element)
                        || "transition".equals(element)
                        || "path".equals(element);
                if (!part) continue;
                for (int[] at : attributes(axml, chunk)) {
                    String name = str(pool, at[2]);
                    int dataType = axml[at[0] + 15] & 0xff;
                    // Stage 29: fillColor/strokeColor references
                    // point at gradient drawables aapt2 extracted
                    // to their own XML file ($name__0.xml); follow
                    // them so gradient stops get recolored too.
                    if (("drawable".equals(name) || "src".equals(name)
                            || "fillColor".equals(name)
                            || "strokeColor".equals(name))
                            && dataType == 0x01
                            && isAndroidAttr(pool, at[1])) {
                        out.add(Le.i32(axml, at[0] + 16));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * Stage 23: drawable ids referenced by one adaptive-icon part
     * element ("foreground" / "background" / "monochrome") only,
     * so vector-foreground replacement does not touch monochrome.
     */
    static java.util.Set<Integer> partRefIds(byte[] axml, String part) {
        java.util.Set<Integer> out = new HashSet<>();
        try {
            if (axml == null || axml.length < 8 || Le.u16(axml, 0) != 0x0003) return out;
            StringPool pool = null;
            List<int[]> chunks = chunks(axml);
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0001 && pool == null) {
                    pool = StringPool.parse(axml, chunk[0]);
                }
            }
            if (pool == null) return out;
            for (int[] chunk : chunks) {
                if (chunk[2] != 0x0102) continue;
                if (!part.equals(str(pool, Le.i32(axml, chunk[0] + 20)))) {
                    continue;
                }
                for (int[] at : attributes(axml, chunk)) {
                    String name = str(pool, at[2]);
                    int dataType = axml[at[0] + 15] & 0xff;
                    if ("drawable".equals(name) && dataType == 0x01
                            && isAndroidAttr(pool, at[1])) {
                        out.add(Le.i32(axml, at[0] + 16));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** True when the binary XML root element is <vector>. */
    /**
     * Every resource id referenced by a typed attribute value
     * (dataType 0x01) anywhere in this binary XML. Used to measure
     * whether a vector icon resource id is shared with non-icon
     * places before it is repointed at a replacement PNG.
     */
    static java.util.Set<Integer> referenceIds(byte[] axml) {
        java.util.Set<Integer> out = new HashSet<>();
        try {
            if (axml == null || axml.length < 8
                    || Le.u16(axml, 0) != 0x0003) return out;
            for (int[] chunk : chunks(axml)) {
                if (chunk[2] != 0x0102) continue;
                for (int[] at : attributes(axml, chunk)) {
                    int dataType = axml[at[0] + 15] & 0xff;
                    if (dataType == 0x01) {
                        out.add(Le.i32(axml, at[0] + 16));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static boolean isVectorContent(byte[] axml) {
        try {
            if (axml == null || axml.length < 8 || Le.u16(axml, 0) != 0x0003) {
                return false;
            }
            StringPool pool = null;
            List<int[]> chunks = chunks(axml);
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0001 && pool == null) {
                    pool = StringPool.parse(axml, chunk[0]);
                }
            }
            if (pool == null) return false;
            return rootVector(axml, chunks, pool) != null;
        } catch (Exception ignored) {
        }
        return false;
    }

    // 3x5 digit font, same glyphs as PngIcon.badge.
    private static final String[] BADGE_DIGITS = {
        "111101101101111", "010110010010111", "111001111100111",
        "111001111001111", "101101111001001", "111100111001111",
        "111100111101111", "111001010010010", "111101111101111",
        "111101111001111"
    };

    private static String num(float v) {
        String s = String.format(java.util.Locale.US, "%.2f", v);
        if (s.contains(".")) {
            s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        }
        return s;
    }

    private static String circlePath(float cx, float cy, float r) {
        return "M" + num(cx - r) + "," + num(cy)
                + " a" + num(r) + "," + num(r) + " 0 1,0 "
                + num(2 * r) + ",0 a" + num(r) + "," + num(r)
                + " 0 1,0 " + num(-2 * r) + ",0 Z";
    }

    /**
     * Stage 23: badge overlay on a vector drawable: a named group
     * (white ring circle, dark circle, white digit rects) inserted
     * just before </vector>, mirroring PngIcon.badge placement.
     * Returns patched bytes, or null when not a vector / no badge.
     */
    /**
     * Locate the ROOT <vector>: first start element, no namespace
     * (or android ns), matching end at depth 0, no nested vector.
     * Returns [startIdx,endIdx] or null. Nested/inner vectors must
     * not supply the viewport or receive the badge/transform.
     */
    private static int[] rootVector(byte[] axml, List<int[]> chunks,
                                    StringPool pool) {
        int depth = 0, start = -1;
        for (int i = 0; i < chunks.size(); i++) {
            int[] chunk = chunks.get(i);
            if (chunk[2] == 0x0102) {
                String name = str(pool, Le.i32(axml, chunk[0] + 20));
                int ns = Le.i32(axml, chunk[0] + 16);
                if (depth == 0 && start < 0) {
                    if (!"vector".equals(name)) return null;
                    if (ns >= 0 && !ANDROID_NS.equals(str(pool, ns))) {
                        return null;
                    }
                    start = i;
                } else if ("vector".equals(name)) {
                    return null; // nested vector: ambiguous viewport
                }
                depth++;
            } else if (chunk[2] == 0x0103) {
                depth--;
                if (depth < 0) return null;
                if (depth == 0 && start >= 0) {
                    if (!"vector".equals(
                            str(pool, Le.i32(axml, chunk[0] + 20)))) {
                        return null;
                    }
                    return new int[]{start, i};
                }
            }
        }
        return null;
    }

    static byte[] addVectorBadge(byte[] axml, int number) {
        if (axml == null || axml.length < 8 || Le.u16(axml, 0) != 0x0003) {
            return null;
        }
        if (number <= 0) return null;
        try {
            List<int[]> chunks = chunks(axml);
            StringPool pool = null;
            int poolOff = -1;
            int vectorEnd = -1;
            float viewportW = 108f, viewportH = 108f;
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0001 && pool == null) {
                    pool = StringPool.parse(axml, chunk[0]);
                    poolOff = chunk[0];
                }
            }
            if (pool == null) return null;
            int[] root = rootVector(axml, chunks, pool);
            if (root == null) return null;
            vectorEnd = root[1];
            boolean seenW = false, seenH = false;
            for (int[] at : attributes(axml, chunks.get(root[0]))) {
                if (!isAndroidAttr(pool, at[1])) continue;
                String name = str(pool, at[2]);
                int dataType = axml[at[0] + 15] & 0xff;
                int data = Le.i32(axml, at[0] + 16);
                if ("viewportWidth".equals(name) && !seenW) {
                    seenW = true;
                    viewportW = numeric(dataType, data, Float.NaN);
                }
                if ("viewportHeight".equals(name) && !seenH) {
                    seenH = true;
                    viewportH = numeric(dataType, data, Float.NaN);
                }
            }
            if (!seenW || !seenH) return null;
            if (vectorEnd < 0 || !Loop2Guard.saneViewport(viewportW, viewportH)) {
                // NaN/Infinity/absurd viewport: keep original icon
                // (caller counts it skipped / warns), never emit
                // NaN path data.
                return null;
            }
            float min = Math.min(viewportW, viewportH);
            if (min < 16f) return null; // degenerate: badge would cover icon
            float r = min / 4f;
            float margin = Math.max(1f, min * 0.02f);
            float cx = viewportW - r - margin;
            float cy = viewportH - r - margin;
            String text = Integer.toString(number);
            float cell = Math.min((r * 1.1f) / 5f,
                    (r * 1.7f) / (text.length() * 4 - 1));
            float textW = cell * (text.length() * 4 - 1);
            float textH = cell * 5;
            StringBuilder digits = new StringBuilder();
            for (int d = 0; d < text.length(); d++) {
                String glyph = BADGE_DIGITS[text.charAt(d) - '0'];
                for (int gy = 0; gy < 5; gy++) {
                    for (int gx = 0; gx < 3; gx++) {
                        if (glyph.charAt(gy * 3 + gx) != '1') continue;
                        float x = cx - textW / 2 + (d * 4 + gx) * cell;
                        float y = cy - textH / 2 + gy * cell;
                        digits.append("M").append(num(x)).append(',')
                                .append(num(y)).append("h").append(num(cell))
                                .append('v').append(num(cell)).append('h')
                                .append(num(-cell)).append('Z');
                    }
                }
            }
            int nsIdx = pool.indexOf(ANDROID_NS);
            Map<Integer, Integer> attrResIds = new HashMap<>();
            // Verified against android.jar R$attr.
            attrResIds.put(pool.indexOf("name"), 0x01010003);
            attrResIds.put(pool.indexOf("fillColor"), 0x01010404);
            attrResIds.put(pool.indexOf("pathData"), 0x01010405);
            attrResIds.put(pool.indexOf("strokeColor"), 0x01010406);
            attrResIds.put(pool.indexOf("strokeWidth"), 0x01010407);
            ByteArrayOutputStream group = new ByteArrayOutputStream();
            List<int[]> groupAttrs = new ArrayList<>();
            int groupName = pool.indexOf("echoapp_badge");
            groupAttrs.add(new int[]{pool.indexOf("name"),
                    0x03, groupName, groupName});
            byte[] groupStart = startElementTyped(-1, nsIdx,
                    pool.indexOf("group"), groupAttrs);
            group.write(groupStart, 0, groupStart.length);
            String[][] paths = {
                    {circlePath(cx, cy, r * 1.08f), "white"},
                    {circlePath(cx, cy, r), "dark"},
                    {digits.toString(), "white"},
            };
            for (String[] p : paths) {
                int pathIdx = pool.indexOf(p[0]);
                List<int[]> attrs = new ArrayList<>();
                attrs.add(new int[]{pool.indexOf("fillColor"), 0x1c,
                        "white".equals(p[1]) ? 0xffffffff : 0xff111827, -1});
                attrs.add(new int[]{pool.indexOf("pathData"),
                        0x03, pathIdx, pathIdx});
                byte[] start = startElementTyped(-1, nsIdx,
                        pool.indexOf("path"), attrs);
                group.write(start, 0, start.length);
                byte[] end = endElement(-1, pool.indexOf("path"));
                group.write(end, 0, end.length);
            }
            byte[] groupEnd = endElement(-1, pool.indexOf("group"));
            group.write(groupEnd, 0, groupEnd.length);
            byte[] badgeBytes = group.toByteArray();

            byte[] newPool = pool.build();
            boolean hasResourceMap = false;
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0180) hasResourceMap = true;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(axml, 0, Math.min(8, poolOff));
            int prevEnd = Math.min(8, poolOff);
            for (int i = 0; i < chunks.size(); i++) {
                int[] chunk = chunks.get(i);
                if (chunk[0] > prevEnd) {
                    out.write(axml, prevEnd, chunk[0] - prevEnd);
                }
                prevEnd = chunk[0] + chunk[1];
                if (chunk[0] == poolOff && chunk[2] == 0x0001) {
                    out.write(newPool, 0, newPool.length);
                    if (!hasResourceMap) {
                        int needed = 0;
                        for (int idx : attrResIds.keySet()) {
                            if (idx >= 0) needed = Math.max(needed, idx + 1);
                        }
                        byte[] map = new byte[8 + needed * 4];
                        Le.putU16(map, 0, 0x0180);
                        Le.putU16(map, 2, 8);
                        Le.putI32(map, 4, map.length);
                        for (Map.Entry<Integer, Integer> e
                                : attrResIds.entrySet()) {
                            if (e.getKey() >= 0) {
                                Le.putI32(map, 8 + e.getKey() * 4,
                                        e.getValue());
                            }
                        }
                        out.write(map, 0, map.length);
                    }
                    continue;
                }
                if (chunk[2] == 0x0180) {
                    byte[] map = patchResourceMap(axml, chunk, attrResIds);
                    out.write(map, 0, map.length);
                    continue;
                }
                if (i == vectorEnd) out.write(badgeBytes, 0, badgeBytes.length);
                out.write(axml, chunk[0], chunk[1]);
            }
            if (prevEnd < axml.length) {
                out.write(axml, prevEnd, axml.length - prevEnd);
            }
            byte[] result = out.toByteArray();
            Le.putI32(result, 4, result.length);
            return result;
        } catch (Exception e) {
            return null;
        }
    }


    /** Root element name of a binary XML drawable, or null. */
    static String rootElementName(byte[] axml) {
        try {
            if (axml == null || axml.length < 8 || Le.u16(axml, 0) != 0x0003) {
                return null;
            }
            StringPool pool = null;
            List<int[]> chunks = chunks(axml);
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0001 && pool == null) {
                    pool = StringPool.parse(axml, chunk[0]);
                }
            }
            if (pool == null) return null;
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0102) {
                    return str(pool, Le.i32(axml, chunk[0] + 20));
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * Stage 29: color resource ids referenced by vector/shape color
     * attributes (fillColor="@color/brand", gradient stops, solid).
     * Recoloring those color entries in resources.arsc changes the
     * icon even when no literal color exists to patch.
     */
    static java.util.Set<Integer> colorRefIds(byte[] axml) {
        java.util.Set<Integer> out = new HashSet<>();
        try {
            if (axml == null || axml.length < 8 || Le.u16(axml, 0) != 0x0003) return out;
            StringPool pool = null;
            List<int[]> chunks = chunks(axml);
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0001 && pool == null) {
                    pool = StringPool.parse(axml, chunk[0]);
                }
            }
            if (pool == null) return out;
            for (int[] chunk : chunks) {
                if (chunk[2] != 0x0102) continue;
                for (int[] at : attributes(axml, chunk)) {
                    String name = str(pool, at[2]);
                    int dataType = axml[at[0] + 15] & 0xff;
                    if (("fillColor".equals(name)
                            || "strokeColor".equals(name)
                            || "startColor".equals(name)
                            || "centerColor".equals(name)
                            || "endColor".equals(name)
                            || "color".equals(name))
                            && dataType == 0x01
                            && isAndroidAttr(pool, at[1])) {
                        int id = Le.i32(axml, at[0] + 16);
                        if ((id >>> 24) == 0x7f) out.add(id);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** True for adaptive-icon XML regardless of obfuscated name. */
    static boolean isAdaptiveIconContent(byte[] axml) {
        try {
            if (axml == null || axml.length < 8 || Le.u16(axml, 0) != 0x0003) {
                return false;
            }
            StringPool pool = null;
            List<int[]> chunks = chunks(axml);
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0001 && pool == null) {
                    pool = StringPool.parse(axml, chunk[0]);
                }
            }
            if (pool == null) return false;
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0102 && "adaptive-icon".equals(
                        str(pool, Le.i32(axml, chunk[0] + 20)))) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /**
     * Rotate/flip a vector drawable by wrapping its children in a
     * <group> transform (stage 15). Returns patched bytes or null when
     * the file is not a vector or no transform was requested.
     */
    static byte[] transformVector(byte[] axml, int rotateDegrees, boolean flip) {
        if (axml == null || axml.length < 8 || Le.u16(axml, 0) != 0x0003) return null;
        if (rotateDegrees % 360 == 0 && !flip) return null;
        try {
            List<int[]> chunks = chunks(axml);
            StringPool pool = null;
            int poolOff = -1;
            int vectorStart = -1;
            int vectorEnd = -1;
            float viewportW = 108f, viewportH = 108f;
            for (int i = 0; i < chunks.size(); i++) {
                int[] chunk = chunks.get(i);
                if (chunk[2] == 0x0001 && pool == null) {
                    pool = StringPool.parse(axml, chunk[0]);
                    poolOff = chunk[0];
                }
            }
            if (pool == null) return null;
            int[] root = rootVector(axml, chunks, pool);
            if (root == null) return null;
            vectorStart = root[0];
            vectorEnd = root[1];
            boolean seenW = false, seenH = false;
            for (int[] at : attributes(axml, chunks.get(vectorStart))) {
                if (!isAndroidAttr(pool, at[1])) continue;
                String name = str(pool, at[2]);
                int dataType = axml[at[0] + 15] & 0xff;
                int data = Le.i32(axml, at[0] + 16);
                if ("viewportWidth".equals(name) && !seenW) {
                    seenW = true;
                    viewportW = numeric(dataType, data, Float.NaN);
                }
                if ("viewportHeight".equals(name) && !seenH) {
                    seenH = true;
                    viewportH = numeric(dataType, data, Float.NaN);
                }
            }
            if (!seenW || !seenH) return null;
            if (vectorStart < 0 || vectorEnd < 0
                    || !Loop2Guard.saneViewport(viewportW, viewportH)) return null;
            int nsIdx = pool.indexOf(ANDROID_NS);
            int groupIdx = pool.indexOf("group");
            Map<Integer, Integer> attrResIds = new HashMap<>();
            attrResIds.put(pool.indexOf("rotation"), 0x01010326);
            attrResIds.put(pool.indexOf("pivotX"), 0x010101b5);
            attrResIds.put(pool.indexOf("pivotY"), 0x010101b6);
            attrResIds.put(pool.indexOf("scaleX"), 0x01010324);
            attrResIds.put(pool.indexOf("scaleY"), 0x01010325);
            List<int[]> groupAttrs = new ArrayList<>();
            if (rotateDegrees % 360 != 0) {
                groupAttrs.add(floatAttr(pool.indexOf("rotation"), rotateDegrees));
            }
            if (flip) {
                groupAttrs.add(floatAttr(pool.indexOf("scaleX"), -1f));
                groupAttrs.add(floatAttr(pool.indexOf("scaleY"), 1f));
            }
            groupAttrs.add(floatAttr(pool.indexOf("pivotX"), viewportW / 2f));
            groupAttrs.add(floatAttr(pool.indexOf("pivotY"), viewportH / 2f));
            byte[] groupStart = startElement(nsIdx, groupIdx, groupAttrs);
            byte[] groupEnd = endElement(-1, groupIdx);
            byte[] newPool = pool.build();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(axml, 0, Math.min(8, poolOff));
            int prevEnd = Math.min(8, poolOff);
            for (int i = 0; i < chunks.size(); i++) {
                int[] chunk = chunks.get(i);
                if (chunk[0] > prevEnd) {
                    out.write(axml, prevEnd, chunk[0] - prevEnd);
                }
                prevEnd = chunk[0] + chunk[1];
                if (chunk[0] == poolOff && chunk[2] == 0x0001) {
                    out.write(newPool, 0, newPool.length);
                    continue;
                }
                if (chunk[2] == 0x0180) {
                    byte[] map = patchResourceMap(axml, chunk, attrResIds);
                    out.write(map, 0, map.length);
                    continue;
                }
                if (i == vectorEnd) out.write(groupEnd, 0, groupEnd.length);
                out.write(axml, chunk[0], chunk[1]);
                if (i == vectorStart) out.write(groupStart, 0, groupStart.length);
            }
            if (prevEnd < axml.length) out.write(axml, prevEnd, axml.length - prevEnd);
            byte[] result = out.toByteArray();
            Le.putI32(result, 4, result.length);
            return result;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Set literal colors in a splash/window-background drawable XML
     * (shape <solid android:color>, gradient start/center/end colors,
     * stroke color, vector fillColor, layer-list items). Reference
     * colors (@color/...) are left alone; the arsc splash-color pass
     * covers named splash colors. Returns patched bytes or null;
     * countOut[0] receives the number of colors set.
     */
    static byte[] patchSplashDrawable(byte[] axml, int colorRgb, int[] countOut) {
        if (axml == null || axml.length < 8 || Le.u16(axml, 0) != 0x0003) return null;
        try {
            List<int[]> chunks = chunks(axml);
            StringPool pool = null;
            for (int[] chunk : chunks) {
                if (chunk[2] == 0x0001 && pool == null) pool = StringPool.parse(axml, chunk[0]);
            }
            if (pool == null) return null;
            byte[] out = axml.clone();
            int changed = 0;
            for (int[] chunk : chunks) {
                if (chunk[2] != 0x0102) continue;
                for (int[] at : attributes(axml, chunk)) {
                    String name = str(pool, at[2]);
                    int dataType = axml[at[0] + 15] & 0xff;
                    if (("color".equals(name) || "fillColor".equals(name)
                            || "startColor".equals(name)
                            || "centerColor".equals(name)
                            || "endColor".equals(name)
                            || "strokeColor".equals(name))
                            && isAndroidAttr(pool, at[1])
                            && dataType >= 0x1c && dataType <= 0x1f) {
                        out[at[0] + 15] = 0x1c;
                        Le.putI32(out, at[0] + 16, 0xff000000 | colorRgb);
                        changed++;
                    }
                }
            }
            if (countOut != null) countOut[0] += changed;
            return changed > 0 ? out : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static List<int[]> chunks(byte[] axml) {
        List<int[]> chunks = new ArrayList<>();
        int off = Le.u16(axml, 2);
        if (off < 8 || off > axml.length) {
            throw new IllegalArgumentException("malformed binary XML header");
        }
        while (off + 8 <= axml.length) {
            int type = Le.u16(axml, off);
            int size = Le.i32(axml, off + 4);
            // Overflow-safe: size near Integer.MAX_VALUE must not wrap.
            if (size < 8 || off > axml.length - size) break;
            chunks.add(new int[]{off, size, type});
            off += size;
        }
        return chunks;
    }

    /** Attributes: [attrOff, nsIdx, nameIdx]. */
    private static List<int[]> attributes(byte[] axml, int[] chunk) {
        List<int[]> out = new ArrayList<>();
        if (chunk[1] < 36) return out;
        int attrStart = Le.u16(axml, chunk[0] + 16 + 8);
        int attrSize = Le.u16(axml, chunk[0] + 16 + 10);
        int attrCount = Le.u16(axml, chunk[0] + 16 + 12);
        if (attrSize < 20 || attrStart < 20
                || 16L + attrStart + (long) attrCount * attrSize > chunk[1]) {
            return out;
        }
        int base = chunk[0] + 16 + attrStart;
        int chunkEnd = chunk[0] + chunk[1];
        for (int i = 0; i < attrCount; i++) {
            int a = base + i * attrSize;
            if (a < chunk[0] || a > chunkEnd - 20 || a > axml.length - 20) break;
            out.add(new int[]{a, Le.i32(axml, a), Le.i32(axml, a + 4)});
        }
        return out;
    }

    private static String str(StringPool pool, int idx) {
        return (idx >= 0 && idx < pool.strings.size()) ? pool.strings.get(idx) : null;
    }

    private static float numeric(int dataType, int data, float fallback) {
        if (dataType == 0x04) return Float.intBitsToFloat(data);
        if (dataType == 0x10) return data;
        // Viewport is a float; dimension/reference/string typed
        // values are not a viewport (fallback NaN -> rejected).
        return fallback;
    }

    private static int[] floatAttr(int nameIdx, float value) {
        return new int[]{nameIdx, Float.floatToIntBits(value)};
    }

    private static byte[] startElement(int nsIdx, int nameIdx, List<int[]> attrs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Le.writeU16(out, 0x0102);
        Le.writeU16(out, 16);
        Le.writeI32(out, 36 + attrs.size() * 20);
        Le.writeI32(out, 0);   // line number
        Le.writeI32(out, -1);  // comment
        Le.writeI32(out, -1);  // element namespace (aapt2 shape)
        Le.writeI32(out, nameIdx);
        Le.writeU16(out, 20);  // attributeStart
        Le.writeU16(out, 20);  // attributeSize
        Le.writeU16(out, attrs.size());
        Le.writeU16(out, 0);   // idIndex
        Le.writeU16(out, 0);   // classIndex
        Le.writeU16(out, 0);   // styleIndex
        for (int[] attr : attrs) {
            Le.writeI32(out, nsIdx);
            Le.writeI32(out, attr[0]);
            Le.writeI32(out, -1); // rawValue
            Le.writeU16(out, 8);  // typed value size
            out.write(0);
            out.write(0x04);      // TYPE_FLOAT
            Le.writeI32(out, attr[1]);
        }
        return out.toByteArray();
    }

    /** Start element with typed attrs [nameIdx, type, data, rawIdx];
     *  element namespace is separate (aapt2 emits -1 for vector
     *  children, android namespace on the attributes). */
    private static byte[] startElementTyped(int elementNsIdx, int nsIdx,
                                            int nameIdx,
                                            List<int[]> attrs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Le.writeU16(out, 0x0102);
        Le.writeU16(out, 16);
        Le.writeI32(out, 36 + attrs.size() * 20);
        Le.writeI32(out, 0);
        Le.writeI32(out, -1);
        Le.writeI32(out, elementNsIdx);
        Le.writeI32(out, nameIdx);
        Le.writeU16(out, 20);
        Le.writeU16(out, 20);
        Le.writeU16(out, attrs.size());
        Le.writeU16(out, 0);
        Le.writeU16(out, 0);
        Le.writeU16(out, 0);
        for (int[] attr : attrs) {
            Le.writeI32(out, nsIdx);
            Le.writeI32(out, attr[0]);
            Le.writeI32(out, attr[3]);
            Le.writeU16(out, 8);
            out.write(0);
            out.write(attr[1]);
            Le.writeI32(out, attr[2]);
        }
        return out.toByteArray();
    }

    private static byte[] endElement(int nsIdx, int nameIdx) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Le.writeU16(out, 0x0103);
        Le.writeU16(out, 16);
        Le.writeI32(out, 24);
        Le.writeI32(out, 0);
        Le.writeI32(out, -1);
        Le.writeI32(out, nsIdx);
        Le.writeI32(out, nameIdx);
        return out.toByteArray();
    }

    private static byte[] patchResourceMap(byte[] data, int[] chunk,
                                           Map<Integer, Integer> attrResIds) {
        int headerSize = Le.u16(data, chunk[0] + 2);
        if (headerSize < 8 || headerSize > chunk[1]
                || ((chunk[1] - headerSize) & 3) != 0) {
            // Malformed resource map: keep the original chunk rather
            // than crashing with AIOOBE on a hostile file (stage 17).
            byte[] copy = new byte[chunk[1]];
            System.arraycopy(data, chunk[0], copy, 0, chunk[1]);
            return copy;
        }
        int count = (chunk[1] - headerSize) / 4;
        int needed = count;
        for (int idx : attrResIds.keySet()) {
            if (idx >= 0) needed = Math.max(needed, idx + 1);
        }
        byte[] out = new byte[headerSize + needed * 4];
        System.arraycopy(data, chunk[0], out, 0, chunk[1]);
        Le.putI32(out, 4, out.length);
        for (Map.Entry<Integer, Integer> e : attrResIds.entrySet()) {
            if (e.getKey() < 0) continue;
            int at = headerSize + e.getKey() * 4;
            if (Le.i32(out, at) == 0) Le.putI32(out, at, e.getValue());
        }
        return out;
    }
}
