package echo.celestine.app.engine;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Minimal binary AndroidManifest.xml (AXML) reader/patcher.
 * Renames the package (exact + "old." prefixed strings), sets the
 * application label, and applies stage-7 clone options: version
 * override, orientation lock, permission removal, debuggable toggle,
 * hide-from-launcher.
 */
final class Axml {
    static final class Metadata {
        String packageName;
        int versionCode = -1;
        int versionCodeMajor = 0;
        /** versionCodeMajor << 32 | (versionCode & 0xffffffff). */
        long versionCodeLong = -1;
        String versionName;
        String label; // literal label if present, else null (resource ref)
        /** Stage 23: uses-sdk values; -1 when absent. */
        int minSdkVersion = -1;
        int targetSdkVersion = -1;
        /** Stage 23: application android:theme resource id; 0 absent. */
        int themeResId;
        /** Split name from manifest split="..." attribute; null for base. */
        String splitName;
        /** 0.27.17 EchoApp metadata stamp (application meta-data):
         *  true when echoapp.clone=1 is present; original package
         *  and clone number as stamped, null/-1 when absent. */
        boolean echoStamped;
        String echoOriginalPackage;
        int echoCloneNumber = -1;
        /** 0.27.18 stamp v2: compact options note + clone name. */
        String echoStampOptions;
        String echoStampName;
        final List<String> permissions = new ArrayList<>();
        /** Components: [type, name, bootReceiver(0/1), launcher(0/1)]. */
        final List<String[]> components = new ArrayList<>();
        /** Intent filters (stage 14): [key, type, component, actions,
         *  categories, dataSummary, deepLink(0/1), launcher(0/1)].
         *  Key is "type:name:indexInComponent" for removal options. */
        final List<String[]> intentFilters = new ArrayList<>();
    }

    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

    /**
     * 0.27.17 metadata stamp keys (application-level meta-data in
     * every clone base manifest). Inert lookup keys: no code, no
     * permissions, no behaviour change. They let a reinstalled
     * EchoApp recognise its installed clones offline, App Cloner
     * style, even if the package name was customised.
     */
    static final String STAMP_CLONE = "echoapp.clone";
    static final String STAMP_ORIGINAL = "echoapp.original_package";
    static final String STAMP_NUMBER = "echoapp.clone_number";
    static final String STAMP_OPTIONS = "echoapp.options";
    static final String STAMP_NAME = "echoapp.name";

    static boolean isStampKey(String name) {
        return STAMP_CLONE.equals(name) || STAMP_ORIGINAL.equals(name)
                || STAMP_NUMBER.equals(name) || STAMP_OPTIONS.equals(name)
                || STAMP_NAME.equals(name);
    }

    /** Clone number from a "(original).echo<N>" package, else -1. */
    static int echoCloneNumberOf(String pkg) {
        if (pkg == null) return -1;
        int dot = pkg.lastIndexOf(".echo");
        if (dot <= 0) return -1;
        String tail = pkg.substring(dot + 5);
        if (tail.isEmpty() || tail.length() > 9 || tail.charAt(0) == '0') {
            return -1;
        }
        for (int i = 0; i < tail.length(); i++) {
            if (!Character.isDigit(tail.charAt(i))) return -1;
        }
        try {
            return Integer.parseInt(tail);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private final byte[] data;
    private final int poolOff;
    final StringPool pool;
    /** Resource map: attribute-name string index -> android attr id. */
    private final Map<Integer, Integer> attrResIdByNameIdx = new HashMap<>();

    /**
     * Known android attribute ids (verified against android-35
     * android.jar R$attr), for manifests whose attribute names are
     * stripped/obfuscated but whose resource map still identifies
     * them. Only attributes this engine reads or writes are listed.
     */
    private static final Map<String, Integer> ATTR_ID_BY_NAME = new HashMap<>();
    private static final Map<Integer, String> ATTR_NAME_BY_ID = new HashMap<>();
    static {
        Object[][] ids = {
            {"theme", 0x01010000}, {"label", 0x01010001},
            {"icon", 0x01010002}, {"name", 0x01010003},
            {"manageSpaceActivity", 0x01010004},
            {"permission", 0x01010006}, {"readPermission", 0x01010007},
            {"writePermission", 0x01010008},
            {"protectionLevel", 0x01010009},
            {"permissionGroup", 0x0101000a},
            {"sharedUserId", 0x0101000b}, {"enabled", 0x0101000e},
            {"debuggable", 0x0101000f}, {"exported", 0x01010010},
            {"taskAffinity", 0x01010012},
            {"excludeFromRecents", 0x01010017},
            {"authorities", 0x01010018},
            {"screenOrientation", 0x0101001e},
            {"mimeType", 0x01010026}, {"scheme", 0x01010027},
            {"host", 0x01010028}, {"value", 0x01010024},
            {"resource", 0x01010025}, {"minSdkVersion", 0x0101020c},
            {"targetActivity", 0x01010202},
            {"sharedUserLabel", 0x01010261},
            {"targetSdkVersion", 0x01010270},
            {"backupAgent", 0x0101027f}, {"allowBackup", 0x01010280},
            {"versionCode", 0x0101021b}, {"versionName", 0x0101021c},
            {"parentActivityName", 0x010103a7},
            {"hardwareAccelerated", 0x010102d3},
            {"largeHeap", 0x0101035a}, {"supportsRtl", 0x010103af},
            {"extractNativeLibs", 0x010104ea},
            {"usesCleartextTraffic", 0x010104ec},
            {"resizeableActivity", 0x010104f6},
            {"roundIcon", 0x0101052c},
            {"versionCodeMajor", 0x0101054e},
            {"appComponentFactory", 0x0101057a},
            {"zygotePreloadName", 0x0101059d},
            {"knownCerts", 0x0101062a},
            {"sharedUserMaxSdkVersion", 0x0101064d},
        };
        for (Object[] e : ids) {
            ATTR_ID_BY_NAME.put((String) e[0], (Integer) e[1]);
            ATTR_NAME_BY_ID.put((Integer) e[1], (String) e[0]);
        }
    }
    /** All top-level chunks: [offset, size, type]. */
    private final List<int[]> chunks = new ArrayList<>();
    /** Start elements: chunk index into chunks. */
    final List<Integer> startElements = new ArrayList<>();
    /** Precomputed start-chunk -> matching end-chunk (one pass). */
    private final Map<Integer, Integer> matchingEnds = new HashMap<>();

    private Axml(byte[] data) {
        // Own copy: patch() rewrites some attribute indices in place.
        this.data = data.clone();
        if (data.length < 8 || Le.u16(data, 0) != 0x0003) {
            throw new IllegalArgumentException("not AXML");
        }
        int off = Le.u16(data, 2);
        if (off < 8 || off > data.length) {
            throw new IllegalArgumentException("malformed AXML header");
        }
        int foundPool = -1;
        StringPool found = null;
        while (off + 8 <= data.length) {
            int type = Le.u16(data, off);
            int size = Le.i32(data, off + 4);
            if (size < 8 || off > data.length - size) {
                throw new IllegalArgumentException(
                        "malformed AXML chunk at offset " + off);
            }
            if (type == 0x0001 && foundPool < 0) {
                foundPool = off;
                found = StringPool.parse(data, off);
            }
            if (type == 0x0102) startElements.add(chunks.size());
            chunks.add(new int[]{off, size, type});
            off += size;
        }
        // Trailing non-zero garbage after the last chunk is
        // malformed, not silently copied into the clone.
        if (off < data.length && !Loop2Guard.onlyZeroPadding(data, off)) {
            throw new IllegalArgumentException(
                    "malformed AXML: trailing data after last chunk");
        }
        // One-pass matching-end map (stack), replacing per-call
        // rescans that were quadratic on deep/wide manifests.
        java.util.Deque<Integer> openStack = new java.util.ArrayDeque<>();
        for (int i = 0; i < chunks.size(); i++) {
            int t = chunks.get(i)[2];
            if (t == 0x0102) openStack.push(i);
            else if (t == 0x0103 && !openStack.isEmpty()) {
                matchingEnds.put(openStack.pop(), i);
            }
        }
        for (int[] chunk : chunks) {
            if (chunk[2] != 0x0180) continue;
            int headerSize = Le.u16(data, chunk[0] + 2);
            if (headerSize < 8 || headerSize > chunk[1]
                    || ((chunk[1] - headerSize) & 3) != 0) continue;
            int count = (chunk[1] - headerSize) / 4;
            for (int i = 0; i < count; i++) {
                int resId = Le.i32(data, chunk[0] + headerSize + i * 4);
                if (resId != 0) attrResIdByNameIdx.putIfAbsent(i, resId);
            }
        }
        if (found == null) throw new IllegalArgumentException("manifest string pool not found");
        this.poolOff = foundPool;
        this.pool = found;
    }

    static Axml parse(byte[] data) { return new Axml(data); }

    /** Package references rewritten by the last patch/rewrite call. */
    int referenceRewrites;
    /** Intent filters removed by the last patch call (stage 14). */
    int intentFiltersRemoved;
    /** Stage 23: uses-sdk attributes written by the last patch. */
    int sdkOverridesApplied;
    /** Stage 23: application theme override applied. */
    boolean themeApplied;
    /** Stage 23: 1 when the EchoShortcut activity-alias was added. */
    int shortcutAliasAdded;
    /** 0.27.8 manifest-identity diagnostics for the clone Log. */
    int relativeClassesExpanded;
    boolean sharedUserRemoved;
    int knownSignerCleaned;
    int taskAffinityIsolated;
    int duplicateAuthoritiesRemoved;
    int duplicatePermissionDeclsRemoved;
    int unresolvedIdentityRefs;
    boolean adIdDeclared;
    boolean adIdRemoved;
    final java.util.Set<String> vendorAuthoritiesKept =
            new java.util.TreeSet<>();
    final java.util.Set<String> vendorPermissionsKept =
            new java.util.TreeSet<>();
    /** Final authorities / permission declarations already present. */
    final Set<String> seenAuthorities = new HashSet<>();
    final Set<String> seenPermissionDecls = new HashSet<>();

    /**
     * Stage 23 theme styles -> android.R.style ids, verified
     * against android.jar (android-35) R$style constants:
     * Theme_Material=0x01030224, Theme_Material_Light=0x01030237,
     * Theme_DeviceDefault=0x01030128,
     * Theme_DeviceDefault_Light=0x0103012b.
     */
    static Integer themeStyleResId(String themeStyle) {
        if (themeStyle == null) return null;
        switch (themeStyle.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "":
            case "keep":
                return null;
            case "material-dark": return 0x01030224;
            case "material-light": return 0x01030237;
            case "device-dark": return 0x01030128;
            case "device-light": return 0x0103012b;
            default: return -1;
        }
    }

    /**
     * Stage 13: rewrite original-package references in a binary XML
     * resource (res/xml file-provider paths, backup rules, network
     * security config, layouts...). Returns the original bytes when
     * nothing changed or the file is not binary XML.
     */
    static byte[] rewriteReferences(byte[] data, String oldPkg, String newPkg,
                                    int[] countOut) {
        return rewriteReferences(data, oldPkg, newPkg, countOut, null);
    }

    /**
     * As rewriteReferences, but a binary-XML file that fails to
     * parse/rewrite increments failOut[0] (stage 17, K4 companion):
     * the caller warns instead of silently shipping the resource
     * with original-package references intact.
     */
    static byte[] rewriteReferences(byte[] data, String oldPkg, String newPkg,
                                    int[] countOut, int[] failOut) {
        if (data == null || data.length < 8) return data;
        try {
            if (Le.u16(data, 0) != 0x0003) return data;
            Axml axml = new Axml(data);
            List<Object[]> forceAttrs = axml.captureForceAttrs();
            int n = axml.pool.renamePackageDeep(oldPkg, newPkg);
            n += axml.applyForceAttrs(forceAttrs, oldPkg, newPkg);
            if (n == 0) return data;
            if (countOut != null) countOut[0] += n;
            byte[] newPool = axml.pool.build();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(axml.data, 0, Math.min(8, axml.poolOff));
            int prevEnd = Math.min(8, axml.poolOff);
            for (int[] chunk : axml.chunks) {
                if (chunk[0] > prevEnd) {
                    out.write(axml.data, prevEnd, chunk[0] - prevEnd);
                }
                prevEnd = chunk[0] + chunk[1];
                if (chunk[0] == axml.poolOff && chunk[2] == 0x0001) {
                    out.write(newPool, 0, newPool.length);
                } else {
                    out.write(axml.data, chunk[0], chunk[1]);
                }
            }
            if (prevEnd < axml.data.length) {
                out.write(axml.data, prevEnd, axml.data.length - prevEnd);
            }
            byte[] result = out.toByteArray();
            Le.putI32(result, 4, result.length);
            return result;
        } catch (Exception e) {
            if (failOut != null) failOut[0]++;
            return data;
        }
    }

    /**
     * Attributes whose values are never class names and must be
     * renamed even with a CamelCase suffix (provider authorities,
     * permission names, intent action/category names). Casing alone
     * cannot distinguish "com.foo.MyProvider" the authority from a
     * class name; the attribute context can.
     */
    private static boolean isForceRenameAttr(String element, String attr) {
        if (attr == null) return false;
        if ("authorities".equals(attr) || "permission".equals(attr)
                || "readPermission".equals(attr)
                || "writePermission".equals(attr)
                // Stage 17 (S-3): taskAffinity and permissionGroup
                // values are affinity/group names, never classes;
                // a CamelCase suffix must still rename or clone and
                // original share a task affinity / permission group.
                || "taskAffinity".equals(attr)
                || "permissionGroup".equals(attr)) {
            return true;
        }
        if (!"name".equals(attr)) return false;
        return "permission".equals(element)
                || "uses-permission".equals(element)
                || "uses-permission-sdk-23".equals(element)
                || "uses-permission-sdk-m".equals(element)
                || "permission-group".equals(element)
                || "permission-tree".equals(element)
                // meta-data names are lookup keys (often CamelCase,
                // e.g. com.foo.MyProvider); runtime lookup uses the
                // renamed key, so the declaration must rename too.
                || "meta-data".equals(element)
                || "property".equals(element)
                || "action".equals(element)
                || "category".equals(element);
    }

    /** [attrOffset, originalValue, rawValueIdx, dataType] per force attr. */
    private List<Object[]> captureForceAttrs() {
        List<Object[]> out = new ArrayList<>();
        Map<Integer, String[]> parents = parentInfo();
        for (int ci : startElements) {
            // <queries> describes OTHER apps: its provider
            // authorities/actions must keep pointing at them.
            if ("1".equals(parents.get(ci)[1])) continue;
            String element = elementName(ci);
            for (int[] at : attributes(ci)) {
                if (!isForceRenameAttr(element, canonicalAttrName(at))) continue;
                String value = attrValue(at);
                if (value != null) {
                    out.add(new Object[]{at[0], value, at[3], at[4]});
                }
            }
        }
        return out;
    }

    /**
     * Repoint captured force-rename attributes at force-rewritten
     * strings. Runs after the deep pool rename and adds new pool
     * entries, so a string shared between an authority and a class
     * name keeps the class reference intact.
     */
    private int applyForceAttrs(List<Object[]> forceAttrs, String oldPkg,
                                String newPkg) {
        int changed = 0;
        for (Object[] f : forceAttrs) {
            int attrOff = (Integer) f[0];
            String original = (String) f[1];
            int[] count = new int[1];
            String rewritten = StringPool.rewriteReferenceForce(
                    original, oldPkg, newPkg, count);
            if (count[0] == 0 || rewritten.equals(original)) continue;
            int idx = pool.indexOf(rewritten);
            if ((Integer) f[2] >= 0) Le.putI32(data, attrOff + 8, idx);
            if ((Integer) f[3] == 0x03) Le.putI32(data, attrOff + 16, idx);
            changed += count[0];
        }
        return changed;
    }

    /**
     * Canonical attribute name. When the name string is stripped or
     * obfuscated, the resource map still identifies android
     * attributes by id; that id is authoritative for android
     * namespace attributes (it is what Android itself resolves).
     */
    String canonicalAttrName(int[] at) {
        String name = str(at[2]);
        int ns = at[1];
        if (ns < 0 || ANDROID_NS.equals(str(ns))) {
            Integer id = attrResIdByNameIdx.get(at[2]);
            if (id != null) {
                String canon = ATTR_NAME_BY_ID.get(id);
                if (canon != null) return canon;
            }
        }
        return name;
    }

    /** Attribute name match, android-namespace aware. */
    private boolean attrIs(int[] at, String name) {
        if (!name.equals(canonicalAttrName(at))) return false;
        int ns = at[1];
        return ns < 0 || ANDROID_NS.equals(str(ns));
    }

    /** Chunk index -> [parent element, "1" when inside <queries>]. */
    private Map<Integer, String[]> parentInfo() {
        Map<Integer, String[]> out = new HashMap<>();
        java.util.Deque<String> stack = new java.util.ArrayDeque<>();
        for (int i = 0; i < chunks.size(); i++) {
            int type = chunks.get(i)[2];
            if (type == 0x0102) {
                String parent = stack.peek();
                boolean inQueries = stack.contains("queries");
                out.put(i, new String[]{parent, inQueries ? "1" : "0"});
                String name = elementName(i);
                stack.push(name == null ? "" : name);
            } else if (type == 0x0103 && !stack.isEmpty()) {
                stack.pop();
            }
        }
        return out;
    }

    private static boolean isClassElement(String element) {
        return "application".equals(element) || "activity".equals(element)
                || "activity-alias".equals(element)
                || "service".equals(element) || "receiver".equals(element)
                || "provider".equals(element)
                || "instrumentation".equals(element);
    }

    /** Attributes whose value is a class name in the original dex. */
    private static boolean isClassAttr(String element, String attr) {
        if (attr == null) return false;
        if ("name".equals(attr)) return isClassElement(element);
        return "backupAgent".equals(attr)
                || "manageSpaceActivity".equals(attr)
                || "appComponentFactory".equals(attr)
                || "zygotePreloadName".equals(attr)
                || "parentActivityName".equals(attr)
                || "targetActivity".equals(attr);
    }

    /**
     * Expand a relative class name against the ORIGINAL package:
     * ".MainActivity" and bare "MainActivity" live in the original
     * dex, so after the manifest package changes they must be fully
     * qualified with the original package or Android resolves them
     * against the clone package, where no such class exists.
     * Fully-qualified vendor classes are returned unchanged.
     */
    static String expandClassName(String value, String oldPkg) {
        if (value == null || value.isEmpty() || oldPkg == null) return value;
        if (value.startsWith(".")) return oldPkg + value;
        if (value.indexOf('.') < 0 && value.matches("[A-Za-z_$][A-Za-z0-9_$]*")) {
            return oldPkg + "." + value;
        }
        return value;
    }

    /** Final taskAffinity: vendor affinities are isolated per clone. */
    private static String isolateTaskAffinity(String value, String oldPkg,
                                              String newPkg, int[] count) {
        if (value == null || value.isEmpty() || value.startsWith(":")) {
            return value;
        }
        String renamed = StringPool.rewriteReferenceForce(
                value, oldPkg, newPkg, new int[1]);
        if (!renamed.equals(value)) return renamed;
        if (value.equals(newPkg) || value.startsWith(newPkg + ".")) {
            return value;
        }
        if (count != null) count[0]++;
        return newPkg + "." + value;
    }

    private static boolean isVendorIdentifier(String value, String oldPkg,
                                              String newPkg) {
        return value != null && !value.isEmpty()
                && !value.equals(oldPkg) && !value.startsWith(oldPkg + ".")
                && !value.equals(newPkg) && !value.startsWith(newPkg + ".");
    }

    private void noteVendor(java.util.Set<String> set, String value) {
        if (set.size() < 32) set.add(value);
    }

    String str(int idx) {
        return (idx >= 0 && idx < pool.strings.size()) ? pool.strings.get(idx) : null;
    }

    String elementName(int chunkIdx) {
        int[] chunk = chunks.get(chunkIdx);
        if (chunk[1] < 24) {
            throw new IllegalArgumentException("malformed AXML element chunk");
        }
        return str(Le.i32(data, chunk[0] + 20));
    }

    /** Attributes of a start element: [attrOff, nsIdx, nameIdx, rawValueIdx, dataType, data]. */
    List<int[]> attributes(int chunkIdx) {
        int[] chunk = chunks.get(chunkIdx);
        int chunkOff = chunk[0];
        if (chunk[1] < 36) {
            throw new IllegalArgumentException("malformed AXML start element");
        }
        int attrStart = Le.u16(data, chunkOff + 16 + 8);
        int attrSize = Le.u16(data, chunkOff + 16 + 10);
        int attrCount = Le.u16(data, chunkOff + 16 + 12);
        if (attrSize < 20 || attrStart < 20
                || 16L + attrStart + (long) attrCount * attrSize > chunk[1]) {
            throw new IllegalArgumentException("malformed AXML attributes");
        }
        List<int[]> out = new ArrayList<>();
        int base = chunkOff + 16 + attrStart;
        for (int i = 0; i < attrCount; i++) {
            int a = base + i * attrSize;
            out.add(new int[]{a, Le.i32(data, a), Le.i32(data, a + 4),
                    Le.i32(data, a + 8), data[a + 15] & 0xff, Le.i32(data, a + 16)});
        }
        return out;
    }

    String attrValue(int[] at) {
        if (at[3] >= 0) return str(at[3]);
        if (at[4] == 0x03) return str(at[5]);
        return null;
    }

    /** Component list with chunk indices: [chunkIdx,type,name,boot,launcher]. */
    private List<Object[]> componentList() {
        return componentList(Integer.MAX_VALUE);
    }

    private List<Object[]> componentList(int limit) {
        List<Object[]> out = new ArrayList<>();
        java.util.Deque<Object[]> stack = new java.util.ArrayDeque<>();
        for (int i = 0; i < chunks.size(); i++) {
            int type = chunks.get(i)[2];
            if (type == 0x0102) {
                String name = elementName(i);
                Object[] comp = null;
                if ("activity".equals(name) || "activity-alias".equals(name)
                        || "service".equals(name) || "receiver".equals(name)
                        || "provider".equals(name)) {
                    String cname = null;
                    for (int[] at : attributes(i)) {
                        if (attrIs(at, "name")) cname = attrValue(at);
                    }
                    comp = new Object[]{i, name, cname, false, false};
                    if (out.size() < limit) out.add(comp);
                    else comp = null; // cap during materialization
                } else if (("action".equals(name) || "category".equals(name))
                        && !stack.isEmpty() && stack.peek()[1] != null) {
                    String v = null;
                    for (int[] at : attributes(i)) {
                        if (attrIs(at, "name")) v = attrValue(at);
                    }
                    Object[] owner = (Object[]) stack.peek()[1];
                    if ("android.intent.action.BOOT_COMPLETED".equals(v)) owner[3] = true;
                    if ("android.intent.category.LAUNCHER".equals(v)) owner[4] = true;
                }
                Object[] owner = comp != null ? comp
                        : (!stack.isEmpty() ? (Object[]) stack.peek()[1] : null);
                stack.push(new Object[]{name, owner});
            } else if (type == 0x0103 && !stack.isEmpty()) {
                stack.pop();
            }
        }
        return out;
    }

    /**
     * Intent filters with chunk indices (stage 14). Each entry:
     * [chunkIdx, key, type, component, actionsCsv, categoriesCsv,
     *  dataSummary, deepLink(Boolean), launcher(Boolean)].
     * Deep-link = VIEW action with BROWSABLE category or data
     * scheme/host, i.e. the filters that make clones compete with
     * the original for links.
     */
    private List<Object[]> intentFilterList() {
        return intentFilterList(Integer.MAX_VALUE);
    }

    private List<Object[]> intentFilterList(int limit) {
        List<Object[]> out = new ArrayList<>();
        Map<String, Integer> indexInComponent = new HashMap<>();
        // Stack frames: [elementName, componentType, componentName, filter]
        java.util.Deque<Object[]> stack = new java.util.ArrayDeque<>();
        for (int i = 0; i < chunks.size(); i++) {
            int type = chunks.get(i)[2];
            if (type == 0x0102) {
                String name = elementName(i);
                String compType = null, compName = null;
                Object[] filter = null;
                if (!stack.isEmpty()) {
                    compType = (String) stack.peek()[1];
                    compName = (String) stack.peek()[2];
                    filter = (Object[]) stack.peek()[3];
                }
                if ("activity".equals(name) || "activity-alias".equals(name)
                        || "service".equals(name) || "receiver".equals(name)
                        || "provider".equals(name)) {
                    compType = name;
                    compName = null;
                    for (int[] at : attributes(i)) {
                        if (attrIs(at, "name")) compName = attrValue(at);
                    }
                    filter = null;
                } else if ("intent-filter".equals(name) && compType != null) {
                    String baseKey = compType + ":" + compName;
                    int idx = indexInComponent.getOrDefault(baseKey, 0);
                    indexInComponent.put(baseKey, idx + 1);
                    if (out.size() < limit) {
                        filter = new Object[]{i, baseKey + ":" + idx,
                                compType, compName,
                                new ArrayList<String>(),
                                new ArrayList<String>(),
                                new ArrayList<String>(), false, false,
                                false, false, false};
                        out.add(filter);
                    } else {
                        filter = null; // cap during materialization
                    }
                } else if (filter != null && ("action".equals(name)
                        || "category".equals(name) || "data".equals(name))) {
                    if ("data".equals(name)) {
                        StringBuilder sb = new StringBuilder();
                        for (int[] at : attributes(i)) {
                            String an = canonicalAttrName(at);
                            String v = attrValue(at);
                            if (v == null) continue;
                            if ("scheme".equals(an) || "host".equals(an)
                                    || "port".equals(an) || "path".equals(an)
                                    || "pathPrefix".equals(an)
                                    || "pathPattern".equals(an)
                                    || "mimeType".equals(an)) {
                                if (sb.length() > 0) sb.append(' ');
                                sb.append(an).append('=').append(v);
                            }
                        }
                        if (sb.length() > 0) {
                            @SuppressWarnings("unchecked")
                            List<String> data = (List<String>) filter[6];
                            filter[11] = true; // has data (pre-cap)
                            if (data.size() < 32) {
                                data.add(capJoin(sb.toString()));
                            }
                        }
                    } else {
                        String v = null;
                        for (int[] at : attributes(i)) {
                            if (attrIs(at, "name")) v = attrValue(at);
                        }
                        if (v != null) {
                            @SuppressWarnings("unchecked")
                            List<String> list = (List<String>) filter[
                                    "action".equals(name) ? 4 : 5];
                            if ("android.intent.action.VIEW".equals(v)) filter[9] = true;
                            if ("android.intent.category.BROWSABLE".equals(v)) filter[10] = true;
                            if ("android.intent.category.LAUNCHER".equals(v)) filter[8] = true;
                            if (list.size() < 32) list.add(capJoin(v));
                        }
                    }
                }
                stack.push(new Object[]{name, compType, compName, filter});
            } else if (type == 0x0103 && !stack.isEmpty()) {
                stack.pop();
            }
        }
        for (Object[] f : out) {
            @SuppressWarnings("unchecked")
            List<String> actions = (List<String>) f[4];
            @SuppressWarnings("unchecked")
            List<String> categories = (List<String>) f[5];
            @SuppressWarnings("unchecked")
            List<String> data = (List<String>) f[6];
            boolean launcher = Boolean.TRUE.equals(f[8])
                    || categories.contains("android.intent.category.LAUNCHER");
            boolean deepLink = !launcher
                    && (Boolean.TRUE.equals(f[9])
                        || actions.contains("android.intent.action.VIEW"))
                    && (Boolean.TRUE.equals(f[10])
                            || categories.contains("android.intent.category.BROWSABLE")
                            || Boolean.TRUE.equals(f[11]) || !data.isEmpty());
            // Join amplification cap: bounded entries x bounded
            // length, and a hard total per field.
            f[4] = capJoin(String.join(", ", actions));
            f[5] = capJoin(String.join(", ", categories));
            f[6] = capJoin(String.join("; ", data));
            f[7] = deepLink;
            f[8] = launcher;
        }
        return out;
    }

    /**
     * Stage 22: android:icon / android:roundIcon resource ids on
     * <application> and every <activity>/<activity-alias>, so the
     * engine can resolve the real icon entries through resources.arsc
     * even when entry names are obfuscated (res/xx.png).
     */
    java.util.Set<Integer> iconResourceIds() {
        java.util.Set<Integer> out = new HashSet<>();
        for (int ci : startElements) {
            String name = elementName(ci);
            if (!"application".equals(name) && !"activity".equals(name)
                    && !"activity-alias".equals(name)) continue;
            for (int[] at : attributes(ci)) {
                if ((attrIs(at, "icon") || attrIs(at, "roundIcon"))
                        && at[4] == 0x01) {
                    out.add(at[5]);
                }
            }
        }
        return out;
    }

    private static String capJoin(String v) {
        if (v == null) return null;
        return v.length() > 2000 ? v.substring(0, 2000) : v;
    }

    private static String capStr(String v) {
        if (v == null) return null;
        return v.length() > 1000 ? v.substring(0, 1000) : v;
    }

    Metadata metadata() {
        Metadata m = new Metadata();
        Map<Integer, String[]> parents = parentInfo();
        java.util.Set<String> seenPermissions = new HashSet<>();
        for (Object[] c : componentList(20000)) {
            if (m.components.size() >= 20000) break;
            m.components.add(new String[]{(String) c[1], (String) c[2],
                    Boolean.TRUE.equals(c[3]) ? "1" : "0",
                    Boolean.TRUE.equals(c[4]) ? "1" : "0"});
        }
        for (Object[] f : intentFilterList(20000)) {
            if (m.intentFilters.size() >= 20000) break;
            m.intentFilters.add(new String[]{(String) f[1], (String) f[2],
                    (String) f[3], (String) f[4], (String) f[5], (String) f[6],
                    Boolean.TRUE.equals(f[7]) ? "1" : "0",
                    Boolean.TRUE.equals(f[8]) ? "1" : "0"});
        }
        for (int ci : startElements) {
            String name = elementName(ci);
            if ("manifest".equals(name)) {
                boolean seenVersionCode = false;
                boolean seenVersionCodeMajor = false;
                boolean badVersion = false;
                for (int[] at : attributes(ci)) {
                    String an = canonicalAttrName(at);
                    if ("package".equals(an) && at[1] < 0) {
                        m.packageName = attrValue(at);
                    } else if ("versionCode".equals(an) && attrIs(at, an)) {
                        // Only a typed integer is a version code; a
                        // string/reference typed value must not be
                        // read as a garbage integer (stage 17).
                        if (at[4] == 0x10) {
                            if (seenVersionCode || at[5] <= 0) badVersion = true;
                            m.versionCode = at[5];
                            seenVersionCode = true;
                        } else badVersion = true;
                    } else if ("versionCodeMajor".equals(an) && attrIs(at, an)) {
                        if (at[4] == 0x10 && at[5] >= 0) {
                            if (seenVersionCodeMajor) badVersion = true;
                            m.versionCodeMajor = at[5];
                            seenVersionCodeMajor = true;
                        } else badVersion = true;
                    } else if ("versionName".equals(an) && attrIs(at, an)) {
                        m.versionName = attrValue(at);
                    } else if ("split".equals(an)) {
                        m.splitName = attrValue(at);
                    }
                }
                if (badVersion) {
                    m.versionCode = -1;
                    m.versionCodeMajor = 0;
                    m.versionCodeLong = -1;
                } else if (seenVersionCode || seenVersionCodeMajor) {
                    // versionCodeMajor without versionCode: the low
                    // word is 0, not the -1 "absent" sentinel
                    // (0xffffffff) leaking into the long code.
                    long low = seenVersionCode
                            ? (m.versionCode & 0xffffffffL) : 0L;
                    m.versionCodeLong =
                            ((long) m.versionCodeMajor << 32) | low;
                }
            } else if ("uses-sdk".equals(name)) {
                for (int[] at : attributes(ci)) {
                    if (attrIs(at, "minSdkVersion") && at[4] == 0x10) {
                        m.minSdkVersion = at[5];
                    } else if (attrIs(at, "targetSdkVersion")
                            && at[4] == 0x10) {
                        m.targetSdkVersion = at[5];
                    }
                }
            } else if ("application".equals(name)) {
                for (int[] at : attributes(ci)) {
                    if (m.label == null && attrIs(at, "label")
                            && at[4] == 0x03) m.label = str(at[5]);
                    if (attrIs(at, "theme") && at[4] == 0x01) {
                        m.themeResId = at[5];
                    }
                }
            } else if ("meta-data".equals(name)
                    && "application".equals(parents.get(ci)[0])) {
                // 0.27.17 stamp read-back (application level only).
                String key = null;
                String value = null;
                for (int[] at : attributes(ci)) {
                    if (attrIs(at, "name")) key = attrValue(at);
                    else if (attrIs(at, "value")) value = attrValue(at);
                }
                if (STAMP_CLONE.equals(key) && "1".equals(value)) {
                    m.echoStamped = true;
                } else if (STAMP_ORIGINAL.equals(key) && value != null
                        && !value.isEmpty()) {
                    m.echoOriginalPackage = value;
                } else if (STAMP_OPTIONS.equals(key) && value != null
                        && !value.isEmpty() && value.length() <= 8000) {
                    m.echoStampOptions = value;
                } else if (STAMP_NAME.equals(key) && value != null
                        && !value.isEmpty()) {
                    m.echoStampName = value;
                } else if (STAMP_NUMBER.equals(key) && value != null) {
                    try {
                        int parsed = Integer.parseInt(value.trim());
                        if (parsed >= 1) m.echoCloneNumber = parsed;
                    } catch (NumberFormatException ignored) {}
                }
            } else if ("uses-permission".equals(name)
                    || "uses-permission-sdk-23".equals(name)
                    || "uses-permission-sdk-m".equals(name)) {
                for (int[] at : attributes(ci)) {
                    if (attrIs(at, "name")) {
                        String v = attrValue(at);
                        if (v != null && m.permissions.size() < 20000
                                && seenPermissions.size() < 20000
                                && seenPermissions.add(capStr(v))) {
                            m.permissions.add(capStr(v));
                        }
                    }
                }
            }
        }
        return m;
    }

    static boolean isPermissionElement(String element) {
        return "uses-permission".equals(element)
                || "uses-permission-sdk-23".equals(element)
                || "uses-permission-sdk-m".equals(element);
    }

    /**
     * True when clone options remove this permission: explicitly
     * listed, or a sensitive permission under the privacy preset
     * (stage 17: the engine applies the preset itself).
     */
    static boolean permissionRemoved(CloneOptions opts, String permission) {
        if (permission == null || opts == null) return false;
        if (opts.removePermissions.contains(permission)) return true;
        return opts.preset != null
                && "privacy".equalsIgnoreCase(opts.preset.trim())
                && CloneOptions.isSensitivePermission(permission);
    }

    byte[] patch(String oldPkg, String newPkg, CloneOptions opts) {
        try {
            return patch(oldPkg, newPkg, opts, null, null);
        } catch (CloneEngine.MergeFailedException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * Return patched manifest bytes. Mutates internal pool; call once.
     * opts may be null (package + label only). When splitManifests is
     * non-empty (merge), split components/permissions/meta-data that
     * the base manifest lacks are transplanted into it; failure to
     * transplant safely throws MergeFailedException so the caller can
     * fall back to session install.
     */
    byte[] patch(String oldPkg, String newPkg, CloneOptions opts,
                 List<byte[]> splitManifests, List<String> warnings)
            throws CloneEngine.MergeFailedException {
        if (opts == null) opts = new CloneOptions();
        // Version override range validation (stage 17): -1 keeps the
        // original; any other negative or an out-of-range major part
        // is a caller error, not silently ignored.
        if (opts.versionCode < -1 || opts.versionCode == 0) {
            throw new IllegalArgumentException(
                    "versionCode override must be at least 1 (or unset): "
                            + opts.versionCode);
        }
        if (opts.versionCodeLong < -1 || opts.versionCodeLong == 0
                || (opts.versionCodeLong >> 32) > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "versionCodeLong override out of range: "
                            + opts.versionCodeLong);
        }
        // Capture everything keyed by original names BEFORE renaming:
        // removeIntentFilters / disableComponents / removePermissions
        // keys come from the original manifest metadata, and renaming
        // first made them silently miss renamed components.
        List<Object[]> preComponents = componentList();
        List<Object[]> preFilters = intentFilterList();
        List<Object[]> forceAttrs = captureForceAttrs();
        Set<Integer> preDropPermissions = new HashSet<>();
        for (int ci : startElements) {
            String name = elementName(ci);
            if (!isPermissionElement(name)) continue;
            for (int[] at : attributes(ci)) {
                if (attrIs(at, "name")
                        && permissionRemoved(opts, attrValue(at))) {
                    preDropPermissions.add(ci);
                }
            }
        }
        // 0.27.17 stamp overwrite: an existing stamp (re-cloning a
        // clone, in-place edit of a stamped clone, or an original
        // that already carries our keys) is dropped here and
        // re-stamped with correct values below, never duplicated.
        // Captured pre-rename, application-level only.
        Set<Integer> preDropStamp = new HashSet<>();
        {
            Map<Integer, String[]> stampParents = parentInfo();
            for (int ci : startElements) {
                if (!"meta-data".equals(elementName(ci))
                        || !"application".equals(stampParents.get(ci)[0])) {
                    continue;
                }
                for (int[] at : attributes(ci)) {
                    if (attrIs(at, "name") && isStampKey(attrValue(at))) {
                        preDropStamp.add(ci);
                    }
                }
            }
        }

        // 0.27.8 manifest identity (captured BEFORE renaming, in
        // original-package terms): relative class names expand to
        // the original package, <queries> values are preserved
        // verbatim, vendor taskAffinity is isolated, sharedUserId /
        // knownSigner data is removed, and duplicate authorities /
        // permission declarations created by renaming are dropped.
        // preserveAttrs entries are repointed AFTER the deep pool
        // rename + force rename, so their final values win over any
        // shared pool string that was renamed for other contexts.
        List<Object[]> preserveAttrs = new ArrayList<>();
        Set<Integer> identityDropChunks = new HashSet<>();
        Map<Integer, Set<String>> identityRemoveAttrs = new HashMap<>();
        {
            Map<Integer, String[]> parents = parentInfo();
            List<Object[]> authorityAttrs = new ArrayList<>();
            for (int ci : startElements) {
                String element = elementName(ci);
                boolean inQueries = "1".equals(parents.get(ci)[1]);
                String declName = null;
                for (int[] at : attributes(ci)) {
                    String an = canonicalAttrName(at);
                    String v = attrValue(at);
                    if (inQueries) {
                        if (v != null) {
                            preserveAttrs.add(new Object[]{at[0], v, at[3], at[4]});
                        }
                        continue;
                    }
                    if ("manifest".equals(element)
                            && ("sharedUserId".equals(an)
                                || "sharedUserLabel".equals(an)
                                || "sharedUserMaxSdkVersion".equals(an))) {
                        identityRemoveAttrs
                                .computeIfAbsent(ci, k -> new HashSet<>())
                                .add(an);
                        sharedUserRemoved = true;
                    } else if (("permission".equals(element)
                            || "permission-group".equals(element)
                            || "permission-tree".equals(element))
                            && ("knownCerts".equals(an)
                                || "knownSigner".equals(an))) {
                        identityRemoveAttrs
                                .computeIfAbsent(ci, k -> new HashSet<>())
                                .add(an);
                        knownSignerCleaned++;
                    }
                    if (v == null) {
                        // Authority/permission via @string/... cannot
                        // be resolved here (no resources.arsc in this
                        // layer, config variants); count it so the
                        // Log says it was kept as-is instead of
                        // silently pretending it was renamed.
                        if (at[4] == 0x01
                                && (("provider".equals(element)
                                        && "authorities".equals(an))
                                    || (("permission".equals(element)
                                            || isPermissionElement(element))
                                        && "name".equals(an)))) {
                            unresolvedIdentityRefs++;
                        }
                        continue;
                    }
                    if (isClassAttr(element, an)) {
                        String expanded = expandClassName(v, oldPkg);
                        if (!expanded.equals(v)) relativeClassesExpanded++;
                        preserveAttrs.add(new Object[]{at[0], expanded, at[3], at[4]});
                    } else if ("taskAffinity".equals(an)) {
                        int[] iso = new int[1];
                        String fin = isolateTaskAffinity(v, oldPkg, newPkg, iso);
                        taskAffinityIsolated += iso[0];
                        preserveAttrs.add(new Object[]{at[0], fin, at[3], at[4]});
                    } else if ("provider".equals(element)
                            && "authorities".equals(an)) {
                        authorityAttrs.add(new Object[]{ci, at, v});
                    }
                    if ("name".equals(an)
                            && ("permission".equals(element)
                                || "permission-group".equals(element)
                                || "permission-tree".equals(element))) {
                        declName = v;
                    }
                    if (isPermissionElement(element) && "name".equals(an)
                            && "com.google.android.gms.permission.AD_ID"
                                    .equals(v)) {
                        adIdDeclared = true;
                        if (permissionRemoved(opts, v)) adIdRemoved = true;
                    }
                }
                if (declName != null && !inQueries) {
                    String renamed = StringPool.rewriteReferenceForce(
                            declName, oldPkg, newPkg, new int[1]);
                    if (!seenPermissionDecls.add(renamed)) {
                        duplicatePermissionDeclsRemoved++;
                        identityDropChunks.add(ci);
                        int end = matchingEnd(ci);
                        if (end >= 0) identityDropChunks.add(end);
                    } else if (isVendorIdentifier(declName, oldPkg, newPkg)) {
                        noteVendor(vendorPermissionsKept, declName);
                    }
                }
            }
            for (Object[] entry : authorityAttrs) {
                int ci = (Integer) entry[0];
                int[] at = (int[]) entry[1];
                String v = (String) entry[2];
                List<String> kept = new ArrayList<>();
                for (String part : v.split(";")) {
                    String auth = part.trim();
                    if (auth.isEmpty()) continue;
                    String renamed = StringPool.rewriteReferenceForce(
                            auth, oldPkg, newPkg, new int[1]);
                    if (!seenAuthorities.add(renamed)) {
                        duplicateAuthoritiesRemoved++;
                        continue;
                    }
                    kept.add(renamed);
                    if (isVendorIdentifier(auth, oldPkg, newPkg)) {
                        noteVendor(vendorAuthoritiesKept, auth);
                    }
                }
                if (kept.isEmpty()) {
                    // Every authority duplicated an earlier provider;
                    // keeping this provider would fail installation
                    // with a conflicting-provider error.
                    identityDropChunks.add(ci);
                    int end = matchingEnd(ci);
                    if (end >= 0) identityDropChunks.add(end);
                } else {
                    preserveAttrs.add(new Object[]{at[0],
                            String.join(";", kept), at[3], at[4]});
                }
            }
        }

        // Base element signatures captured BEFORE renaming, so split
        // elements can be compared variant-for-variant in original
        // package terms during transplant (stage 17, S-4).
        Map<String, java.util.Set<String>> preExistingElements = new HashMap<>();
        if (splitManifests != null && !splitManifests.isEmpty()) {
            collectElementSignatures(this, preExistingElements);
        }
        referenceRewrites = pool.renamePackageDeep(oldPkg, newPkg);
        referenceRewrites += applyForceAttrs(forceAttrs, oldPkg, newPkg);
        // Identity-preserved attributes (expanded class names,
        // <queries> values, isolated taskAffinity, deduped
        // authorities) win over the renames above.
        for (Object[] f : preserveAttrs) {
            int attrOff = (Integer) f[0];
            int idx = pool.indexOf((String) f[1]);
            if ((Integer) f[2] >= 0) Le.putI32(data, attrOff + 8, idx);
            if ((Integer) f[3] == 0x03) Le.putI32(data, attrOff + 16, idx);
        }

        // Decide which chunks to drop (permission elements, launcher category).
        boolean[] dropChunks = new boolean[chunks.size()];
        for (int ci : identityDropChunks) {
            if (ci >= 0 && ci < dropChunks.length) dropChunks[ci] = true;
        }
        for (int ci : preDropPermissions) {
            dropChunks[ci] = true;
            int end = matchingEnd(ci);
            if (end >= 0) dropChunks[end] = true;
        }
        for (int ci : preDropStamp) {
            dropChunks[ci] = true;
            int end = matchingEnd(ci);
            if (end >= 0) dropChunks[end] = true;
        }
        if (opts.hideFromLauncher) {
            for (int ci : startElements) {
                if (!"category".equals(elementName(ci))) continue;
                for (int[] at : attributes(ci)) {
                    if (attrIs(at, "name")
                            && "android.intent.category.LAUNCHER".equals(attrValue(at))) {
                        dropChunks[ci] = true;
                        int end = matchingEnd(ci);
                        if (end >= 0) dropChunks[end] = true;
                    }
                }
            }
        }

        // Stage 14: intent-filter removal (whole subtree) and
        // deep-link scheme/host overrides on <data> elements. Keys
        // match the pre-rename component names the UI listed; the
        // renamed form is also accepted for robustness.
        intentFiltersRemoved = 0;
        Set<Integer> deepLinkDataChunks = new HashSet<>();
        if (!opts.removeIntentFilters.isEmpty() || opts.removeDeepLinkFilters
                || (opts.intentScheme != null && !opts.intentScheme.isEmpty())
                || (opts.intentHost != null && !opts.intentHost.isEmpty())) {
            // One pass: decide each filter once, mark removed ranges
            // with a difference array, and collect <data> chunks
            // under any active deep-link filter. Nested/overlapping
            // malformed filters no longer rescan subtrees.
            Map<Integer, Boolean> filterRemove = new HashMap<>();
            Map<Integer, Boolean> filterDeep = new HashMap<>();
            for (Object[] f : preFilters) {
                int ci = (Integer) f[0];
                boolean deepLink = Boolean.TRUE.equals(f[7]);
                String key = (String) f[1];
                String renamedKey = f[2] + ":"
                        + StringPool.rewriteReferenceForce(
                                String.valueOf(f[3]), oldPkg, newPkg, new int[1])
                        + key.substring(key.lastIndexOf(':'));
                boolean remove = opts.removeIntentFilters.contains(key)
                        || opts.removeIntentFilters.contains(renamedKey)
                        || (opts.removeDeepLinkFilters && deepLink);
                filterRemove.put(ci, remove);
                filterDeep.put(ci, deepLink);
                if (remove) intentFiltersRemoved++;
            }
            int[] dropDiff = new int[chunks.size() + 1];
            java.util.Deque<int[]> active = new java.util.ArrayDeque<>();
            int activeDeep = 0;
            for (int i = 0; i < chunks.size(); i++) {
                int type = chunks.get(i)[2];
                if (type == 0x0102) {
                    if (filterRemove.containsKey(i)) {
                        int end = matchingEnd(i);
                        int last = end >= 0 ? end : i;
                        boolean remove = filterRemove.get(i);
                        boolean deep = filterDeep.get(i) && !remove;
                        if (remove) {
                            dropDiff[i]++;
                            if (last + 1 < dropDiff.length) {
                                dropDiff[last + 1]--;
                            }
                        }
                        active.push(new int[]{last, deep ? 1 : 0});
                        if (deep) activeDeep++;
                    } else if (activeDeep > 0
                            && "data".equals(elementName(i))) {
                        deepLinkDataChunks.add(i);
                    }
                }
                while (!active.isEmpty() && active.peek()[0] <= i) {
                    if (active.pop()[1] == 1) activeDeep--;
                }
            }
            int running = 0;
            for (int i = 0; i < chunks.size(); i++) {
                running += dropDiff[i];
                if (running > 0) dropChunks[i] = true;
            }
        }

        // Stage 15 merge: drop split-only elements from the base manifest.
        if (opts.mergeSplits) {
            for (int ci : startElements) {
                String name = elementName(ci);
                boolean drop = "uses-split".equals(name);
                if ("meta-data".equals(name)) {
                    for (int[] at : attributes(ci)) {
                        String v = attrValue(at);
                        if (attrIs(at, "name") && v != null
                                && v.startsWith("com.android.vending.splits")) drop = true;
                    }
                }
                if (drop) {
                    int end = matchingEnd(ci);
                    int last = end >= 0 ? end : ci;
                    for (int i = ci; i <= last; i++) dropChunks[i] = true;
                }
            }
        }

        // Attribute resource IDs for names we may add, registered in
        // the pool BEFORE it is built (registering after build left
        // the resource map pointing past the end of the pool).
        Map<Integer, Integer> attrResIds = new HashMap<>();
        attrResIds.put(pool.indexOf("label"), 0x01010001);
        attrResIds.put(pool.indexOf("debuggable"), 0x0101000f);
        attrResIds.put(pool.indexOf("screenOrientation"), 0x0101001e);
        attrResIds.put(pool.indexOf("versionCode"), 0x0101021b);
        attrResIds.put(pool.indexOf("versionName"), 0x0101021c);
        attrResIds.put(pool.indexOf("versionCodeMajor"), 0x0101054e);
        attrResIds.put(pool.indexOf("enabled"), 0x0101000e);
        attrResIds.put(pool.indexOf("excludeFromRecents"), 0x01010017);
        attrResIds.put(pool.indexOf("allowBackup"), 0x01010280);
        attrResIds.put(pool.indexOf("hardwareAccelerated"), 0x010102d3);
        attrResIds.put(pool.indexOf("largeHeap"), 0x0101035a);
        attrResIds.put(pool.indexOf("supportsRtl"), 0x010103af);
        attrResIds.put(pool.indexOf("extractNativeLibs"), 0x010104ea);
        attrResIds.put(pool.indexOf("usesCleartextTraffic"), 0x010104ec);
        attrResIds.put(pool.indexOf("resizeableActivity"), 0x010104f6);
        attrResIds.put(pool.indexOf("scheme"), 0x01010027);
        attrResIds.put(pool.indexOf("host"), 0x01010028);
        attrResIds.put(pool.indexOf("mimeType"), 0x01010026);
        // Stage 23 attribute ids, verified against android.jar
        // R$attr: theme/minSdkVersion/targetSdkVersion/name/
        // targetActivity/exported/icon.
        attrResIds.put(pool.indexOf("theme"), 0x01010000);
        attrResIds.put(pool.indexOf("icon"), 0x01010002);
        attrResIds.put(pool.indexOf("name"), 0x01010003);
        attrResIds.put(pool.indexOf("exported"), 0x01010010);
        attrResIds.put(pool.indexOf("targetActivity"), 0x01010202);
        attrResIds.put(pool.indexOf("minSdkVersion"), 0x0101020c);
        attrResIds.put(pool.indexOf("targetSdkVersion"), 0x01010270);
        attrResIds.put(pool.indexOf("roundIcon"), 0x0101052c);
        // 0.27.17 stamp meta-data android:value.
        attrResIds.put(pool.indexOf("value"), 0x01010024);
        int androidNsIdx = pool.indexOf(ANDROID_NS);

        // Stage 23 SDK override sanity, hardened in loop iteration 2:
        // the EFFECTIVE min/target pair (override or original value)
        // must satisfy min <= target, and each override must be a
        // plausible API level (1..100, matching the UI). A single
        // override past the original other bound (e.g. minSdk 40 on
        // an app targeting 35, reachable via imported records) would
        // otherwise ship an uninstallable clone. Skip the whole SDK
        // patch with a warning instead.
        boolean sdkOverride = opts.minSdkOverride >= 0
                || opts.targetSdkOverride >= 0;
        if (sdkOverride) {
            Metadata origSdk = metadata();
            int effMin = opts.minSdkOverride >= 0
                    ? opts.minSdkOverride : origSdk.minSdkVersion;
            int effTarget = opts.targetSdkOverride >= 0
                    ? opts.targetSdkOverride : origSdk.targetSdkVersion;
            boolean rangeBad =
                    (opts.minSdkOverride >= 0
                            && (opts.minSdkOverride < 1
                                    || opts.minSdkOverride > 100))
                    || (opts.targetSdkOverride >= 0
                            && (opts.targetSdkOverride < 1
                                    || opts.targetSdkOverride > 100));
            if (rangeBad) {
                if (warnings != null) warnings.add("SDK override out of "
                        + "range (minSdk " + opts.minSdkOverride
                        + ", targetSdk " + opts.targetSdkOverride
                        + "); SDK overrides were skipped.");
                sdkOverride = false;
            } else if (effMin >= 0 && effTarget >= 0
                    && effMin > effTarget) {
                if (warnings != null) warnings.add("Effective minSdk ("
                        + effMin + ") is higher than effective targetSdk ("
                        + effTarget + "); SDK overrides were skipped.");
                sdkOverride = false;
            }
        }
        Integer themeResId = themeStyleResId(opts.themeStyle);
        if (themeResId != null && themeResId < 0) {
            if (warnings != null) warnings.add("Unknown theme style \""
                    + opts.themeStyle + "\" was ignored; the original "
                    + "theme was kept.");
            themeResId = null;
        }

        // Split manifest transplant (merge): collect element subtrees
        // to insert before </application> / </manifest>.
        List<byte[]> insertBeforeAppEnd = new ArrayList<>();
        List<byte[]> insertBeforeManifestEnd = new ArrayList<>();
        List<byte[]> insertAfterManifestStart = new ArrayList<>();
        int appEndChunk = -1;
        int manifestEndChunk = -1;
        int manifestStartChunk = -1;
        int appStartChunk = -1;
        boolean hasUsesSdk = false;
        for (int ci : startElements) {
            String name = elementName(ci);
            if ("manifest".equals(name) && manifestStartChunk < 0) {
                manifestStartChunk = ci;
                manifestEndChunk = matchingEnd(ci);
            } else if ("application".equals(name) && appStartChunk < 0) {
                appStartChunk = ci;
                appEndChunk = matchingEnd(ci);
            } else if ("uses-sdk".equals(name)) {
                hasUsesSdk = true;
            }
        }
        if (splitManifests != null && !splitManifests.isEmpty()) {
            if (appEndChunk < 0 || manifestEndChunk < 0) {
                throw new CloneEngine.MergeFailedException(
                        "base manifest has no application element to merge "
                                + "split components into");
            }
            int transplanted = transplantSplitManifests(splitManifests,
                    oldPkg, newPkg, opts, attrResIds, preExistingElements,
                    insertBeforeAppEnd, insertBeforeManifestEnd, warnings);
            if (warnings != null && transplanted > 0) {
                warnings.add("Merged " + transplanted + " split manifest "
                        + "element(s) (components/permissions/meta-data) "
                        + "into the base manifest.");
            }
        }

        // Stage 23: insert <uses-sdk> when absent but overridden,
        // and the EchoShortcut activity-alias when requested. Both
        // are whole-element inserts using the same chunk shapes
        // aapt2 emits (element ns -1, android-ns attributes).
        sdkOverridesApplied = 0;
        themeApplied = false;
        shortcutAliasAdded = 0;
        if (sdkOverride && !hasUsesSdk) {
            if (manifestStartChunk >= 0) {
                List<int[]> sdkAttrs = new ArrayList<>();
                if (opts.minSdkOverride >= 0) {
                    sdkAttrs.add(new int[]{pool.indexOf("minSdkVersion"),
                            0x10, opts.minSdkOverride, -1});
                    sdkOverridesApplied++;
                }
                if (opts.targetSdkOverride >= 0) {
                    sdkAttrs.add(new int[]{pool.indexOf("targetSdkVersion"),
                            0x10, opts.targetSdkOverride, -1});
                    sdkOverridesApplied++;
                }
                insertAfterManifestStart.add(buildElement(
                        pool.indexOf("uses-sdk"), sdkAttrs, null,
                        androidNsIdx));
            } else if (warnings != null) {
                warnings.add("SDK overrides could not be applied: "
                        + "no manifest element found.");
            }
        }
        if (opts.shortcutAlias && !opts.splitPart) {
            byte[] alias = buildShortcutAlias(opts, oldPkg, newPkg,
                    preComponents, appStartChunk, androidNsIdx, warnings);
            if (alias != null && appEndChunk >= 0) {
                insertBeforeAppEnd.add(alias);
                shortcutAliasAdded = 1;
            } else if (alias != null && warnings != null) {
                warnings.add("Shortcut alias could not be added: "
                        + "no application element found.");
            }
        }
        // 0.27.17 metadata stamp (base manifest only; split parts
        // never carry it). Written after the pool rename, so the
        // original-package value stays verbatim. Plain string
        // values; inert for the cloned app.
        if (!opts.splitPart && appEndChunk >= 0) {
            insertBeforeAppEnd.add(buildMetaData(STAMP_CLONE, "1",
                    androidNsIdx));
            if (oldPkg != null && !oldPkg.isEmpty()) {
                insertBeforeAppEnd.add(buildMetaData(STAMP_ORIGINAL,
                        oldPkg, androidNsIdx));
            }
            int stampNumber = echoCloneNumberOf(newPkg);
            if (stampNumber >= 1) {
                insertBeforeAppEnd.add(buildMetaData(STAMP_NUMBER,
                        String.valueOf(stampNumber), androidNsIdx));
            }
            // 0.27.18 stamp v2: compact options note + clone name,
            // so a reinstalled EchoApp can restore options and
            // update from the note. No icon image, no key material.
            if (opts.stampName != null && !opts.stampName.trim().isEmpty()) {
                String stampName = opts.stampName.trim();
                if (stampName.length() > 100) {
                    stampName = stampName.substring(0, 100);
                }
                insertBeforeAppEnd.add(buildMetaData(STAMP_NAME,
                        stampName, androidNsIdx));
            }
            if (opts.stampOptions != null
                    && !opts.stampOptions.isEmpty()
                    && opts.stampOptions.length() <= 8000) {
                insertBeforeAppEnd.add(buildMetaData(STAMP_OPTIONS,
                        opts.stampOptions, androidNsIdx));
            }
        }

        // Per-element attribute edits / additions, keyed by chunk index.
        Map<Integer, List<int[]>> setAttrs = new HashMap<>(); // [nameIdx, type, data, rawIdx]
        Map<Integer, Object[]> componentByChunk = new HashMap<>();
        for (Object[] c : preComponents) {
            componentByChunk.put((Integer) c[0], c);
        }
        Map<Integer, Set<String>> removeAttrs = new HashMap<>();
        for (int ci : startElements) {
            if (dropChunks[ci]) continue;
            String name = elementName(ci);
            List<int[]> edits = new ArrayList<>();
            Set<String> identityRemove = identityRemoveAttrs.get(ci);
            if (identityRemove != null) {
                removeAttrs.put(ci, new HashSet<>(identityRemove));
            }
            if ("manifest".equals(name)) {
                if (opts.mergeSplits) {
                    Set<String> remove = removeAttrs.computeIfAbsent(
                            ci, k -> new HashSet<>());
                    remove.add("split");
                    remove.add("isSplitRequired");
                    remove.add("requiredSplitTypes");
                    remove.add("splitTypes");
                    remove.add("splitName");
                }
                if (opts.versionCodeLong >= 0) {
                    edits.add(new int[]{pool.indexOf("versionCode"), 0x10,
                            (int) (opts.versionCodeLong & 0xffffffffL), -1});
                    edits.add(new int[]{pool.indexOf("versionCodeMajor"), 0x10,
                            (int) (opts.versionCodeLong >> 32), -1});
                } else if (opts.versionCode >= 0) {
                    edits.add(new int[]{pool.indexOf("versionCode"), 0x10,
                            opts.versionCode, -1});
                    // Clear any major part so the int override is the
                    // effective long version code.
                    edits.add(new int[]{pool.indexOf("versionCodeMajor"), 0x10, 0, -1});
                }
                if (opts.versionName != null && !opts.versionName.isEmpty()) {
                    int idx = pool.indexOf(opts.versionName);
                    edits.add(new int[]{pool.indexOf("versionName"), 0x03, idx, idx});
                }
            } else if ("uses-sdk".equals(name)) {
                if (sdkOverride && opts.minSdkOverride >= 0) {
                    edits.add(new int[]{pool.indexOf("minSdkVersion"),
                            0x10, opts.minSdkOverride, -1});
                    sdkOverridesApplied++;
                }
                if (sdkOverride && opts.targetSdkOverride >= 0) {
                    edits.add(new int[]{pool.indexOf("targetSdkVersion"),
                            0x10, opts.targetSdkOverride, -1});
                    sdkOverridesApplied++;
                }
            } else if ("application".equals(name)) {
                if (opts.newLabel != null) {
                    int idx = pool.indexOf(opts.newLabel);
                    edits.add(new int[]{pool.indexOf("label"), 0x03, idx, idx});
                }
                if (themeResId != null) {
                    edits.add(new int[]{pool.indexOf("theme"),
                            0x01, themeResId, -1});
                    themeApplied = true;
                }
                addBool(edits, "debuggable", opts.debuggable);
                addBool(edits, "allowBackup", opts.allowBackup);
                addBool(edits, "largeHeap", opts.largeHeap);
                addBool(edits, "usesCleartextTraffic", opts.usesCleartextTraffic);
                addBool(edits, "resizeableActivity", opts.resizeableActivity);
                addBool(edits, "hardwareAccelerated", opts.hardwareAccelerated);
                addBool(edits, "supportsRtl", opts.supportsRtl);
                addBool(edits, "extractNativeLibs", opts.extractNativeLibs);
            } else if ("activity".equals(name) || "activity-alias".equals(name)) {
                // Stage 22: launcher label must be exactly the clone
                // name; an activity-level label would otherwise win
                // over the application label in the launcher.
                Object[] comp = componentByChunk.get(ci);
                if (opts.newLabel != null && comp != null
                        && Boolean.TRUE.equals(comp[4])) {
                    int idx = pool.indexOf(opts.newLabel);
                    edits.add(new int[]{pool.indexOf("label"), 0x03, idx, idx});
                }
                if (opts.orientation != -2) {
                    edits.add(new int[]{pool.indexOf("screenOrientation"), 0x10,
                            opts.orientation, -1});
                }
                addBool(edits, "excludeFromRecents", opts.excludeFromRecents);
                addBool(edits, "resizeableActivity", opts.resizeableActivity);
            }
            if ("data".equals(name) && deepLinkDataChunks.contains(ci)) {
                if (opts.intentScheme != null && !opts.intentScheme.isEmpty()) {
                    int idx = pool.indexOf(opts.intentScheme);
                    edits.add(new int[]{pool.indexOf("scheme"), 0x03, idx, idx});
                }
                if (opts.intentHost != null && !opts.intentHost.isEmpty()) {
                    int idx = pool.indexOf(opts.intentHost);
                    edits.add(new int[]{pool.indexOf("host"), 0x03, idx, idx});
                }
            }
            // Disable selected components / boot receivers (enabled=false),
            // matched on pre-rename names (and the renamed form).
            if (!opts.disableComponents.isEmpty() || opts.disableBootReceivers) {
                Object[] c = componentByChunk.get(ci);
                if (c != null) {
                    String key = c[1] + ":" + c[2];
                    String renamedKey = c[1] + ":"
                            + StringPool.rewriteReferenceForce(
                                    String.valueOf(c[2]), oldPkg, newPkg, new int[1]);
                    if (opts.disableComponents.contains(key)
                            || opts.disableComponents.contains(renamedKey)
                            || (opts.disableBootReceivers && "receiver".equals(c[1])
                                    && Boolean.TRUE.equals(c[3]))) {
                        edits.add(new int[]{pool.indexOf("enabled"), 0x12, 0, -1});
                    }
                }
            }
            if (!edits.isEmpty() || removeAttrs.containsKey(ci)) setAttrs.put(ci, edits);
        }

        byte[] newPool = pool.build();
        boolean hasResourceMap = false;
        for (int[] chunk : chunks) if (chunk[2] == 0x0180) hasResourceMap = true;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // File header (8 bytes) rewritten at the end with final size.
        out.write(data, 0, Math.min(8, poolOff));
        int prevEnd = Math.min(8, poolOff);
        for (int i = 0; i < chunks.size(); i++) {
            int[] chunk = chunks.get(i);
            if (chunk[0] > prevEnd) out.write(data, prevEnd, chunk[0] - prevEnd);
            prevEnd = chunk[0] + chunk[1];
            if (i == appEndChunk) {
                for (byte[] insert : insertBeforeAppEnd) {
                    out.write(insert, 0, insert.length);
                }
            }
            if (i == manifestEndChunk) {
                for (byte[] insert : insertBeforeManifestEnd) {
                    out.write(insert, 0, insert.length);
                }
            }
            if (chunk[0] == poolOff && chunk[2] == 0x0001) {
                out.write(newPool, 0, newPool.length);
                if (!hasResourceMap) {
                    // No resource map in the source (stage 17):
                    // synthesize one so attributes we added (label,
                    // version, enabled, ...) resolve to their
                    // android resource ids instead of being ignored.
                    byte[] map = buildResourceMap(attrResIds);
                    out.write(map, 0, map.length);
                }
                continue;
            }
            if (dropChunks[i]) continue;
            if (chunk[2] == 0x0180) { // resource map
                byte[] map = patchResourceMap(chunk, attrResIds);
                out.write(map, 0, map.length);
                continue;
            }
            List<int[]> edits = setAttrs.get(i);
            if (edits == null) {
                out.write(data, chunk[0], chunk[1]);
            } else {
                byte[] patched = patchElement(i, edits, androidNsIdx,
                        removeAttrs.get(i));
                out.write(patched, 0, patched.length);
            }
            if (i == manifestStartChunk) {
                for (byte[] insert : insertAfterManifestStart) {
                    out.write(insert, 0, insert.length);
                }
            }
        }
        if (prevEnd < data.length) out.write(data, prevEnd, data.length - prevEnd);
        byte[] result = out.toByteArray();
        Le.putI32(result, 4, result.length);
        return result;
    }

    /**
     * Transplant split-manifest elements the base lacks: application
     * children (components, meta-data, uses-library, property,
     * profileable) and manifest children (permissions, uses-feature,
     * permission declarations, queries). String indices are remapped
     * into the base pool and package references rewritten with the
     * same context rules as the base manifest.
     *
     * Stage 17 (S-4): clone options apply to transplanted elements
     * too (removed permissions do not reappear from a split,
     * orientation/hide/disable/intent-filter options reach split
     * components); a split element that duplicates a base element
     * with a different variant fails the merge instead of being
     * silently dropped; unknown split elements fail the merge
     * unless byte-for-byte equivalent to a base element. Known
     * base-authoritative elements (uses-sdk and friends, which the
     * base manifest governs for the merged APK) are skipped with a
     * warning. Returns the number of elements transplanted.
     */
    private int transplantSplitManifests(List<byte[]> splitManifests,
                                         String oldPkg, String newPkg,
                                         CloneOptions opts,
                                         Map<Integer, Integer> attrResIds,
                                         Map<String, java.util.Set<String>> existing,
                                         List<byte[]> beforeAppEnd,
                                         List<byte[]> beforeManifestEnd,
                                         List<String> warnings)
            throws CloneEngine.MergeFailedException {
        int transplanted = 0;
        Set<String> ignoredAuthoritative = new java.util.TreeSet<>();
        for (byte[] splitBytes : splitManifests) {
            Axml split;
            try {
                split = new Axml(splitBytes);
            } catch (Exception e) {
                throw new CloneEngine.MergeFailedException(
                        "a split manifest could not be read for merging ("
                                + e.getMessage() + ")", e);
            }
            // Split resource map: attr name index -> resource id.
            Map<Integer, Integer> splitResIds = new HashMap<>();
            for (int[] chunk : split.chunks) {
                if (chunk[2] != 0x0180) continue;
                int headerSize = Le.u16(split.data, chunk[0] + 2);
                if (headerSize < 8 || headerSize > chunk[1]
                        || ((chunk[1] - headerSize) & 3) != 0) continue;
                int count = (chunk[1] - headerSize) / 4;
                for (int i = 0; i < count; i++) {
                    int resId = Le.i32(split.data, chunk[0] + headerSize + i * 4);
                    if (resId != 0) splitResIds.put(i, resId);
                }
            }
            Map<Integer, Object[]> splitComponentByChunk = new HashMap<>();
            for (Object[] c : split.componentList()) {
                splitComponentByChunk.put((Integer) c[0], c);
            }
            Map<Integer, Object[]> splitFilterByChunk = new HashMap<>();
            for (Object[] f : split.intentFilterList()) {
                splitFilterByChunk.put((Integer) f[0], f);
            }
            java.util.Deque<String> stack = new java.util.ArrayDeque<>();
            for (int i = 0; i < split.chunks.size(); i++) {
                int type = split.chunks.get(i)[2];
                if (type == 0x0102) {
                    String element = split.elementName(i);
                    String parent = stack.peek();
                    boolean directChild = "application".equals(parent)
                            || "manifest".equals(parent);
                    if ("application".equals(element)
                            && "manifest".equals(parent)) {
                        // Enter the split application element; its
                        // children are the transplant candidates. The
                        // base application attributes govern.
                        stack.push(element);
                        continue;
                    }
                    if (!directChild || element == null) {
                        stack.push(element == null ? "" : element);
                        continue;
                    }
                    int end = split.matchingEnd(i);
                    if (end < 0) {
                        throw new CloneEngine.MergeFailedException(
                                "split manifest element <" + element
                                        + "> is unbalanced");
                    }
                    // Split markers never transplant into the merged
                    // (non-split) manifest.
                    if ("uses-split".equals(element)
                            || ("meta-data".equals(element)
                                    && (split.elementKeyName(i).startsWith(
                                            "com.android.vending.splits")
                                        // 0.27.17: the base stamp is
                                        // authoritative; a split stamp
                                        // never transplants/duplicates.
                                        || isStampKey(
                                            split.elementKeyName(i))))) {
                        i = end;
                        continue;
                    }
                    // Removed permissions must not reappear via a split.
                    if (isPermissionElement(element)
                            && permissionRemoved(opts,
                                    split.elementKeyName(i))) {
                        i = end;
                        continue;
                    }
                    boolean appChild = "application".equals(parent)
                            && ("activity".equals(element)
                                    || "activity-alias".equals(element)
                                    || "service".equals(element)
                                    || "receiver".equals(element)
                                    || "provider".equals(element)
                                    || "meta-data".equals(element)
                                    || "uses-library".equals(element)
                                    || "property".equals(element)
                                    || "profileable".equals(element));
                    boolean manifestChild = "manifest".equals(parent)
                            && (isPermissionElement(element)
                                    || "uses-feature".equals(element)
                                    || "permission".equals(element)
                                    || "permission-group".equals(element)
                                    || "permission-tree".equals(element)
                                    || "queries".equals(element));
                    String signature = split.subtreeSignature(i, end);
                    if (!appChild && !manifestChild) {
                        if (isBaseAuthoritativeElement(parent, element)) {
                            ignoredAuthoritative.add(element);
                            i = end;
                            continue;
                        }
                        String key = parent + "|" + element + "|"
                                + split.elementKeyName(i);
                        java.util.Set<String> known = existing.get(key);
                        if (known != null && known.contains(signature)) {
                            i = end; // identical to base: nothing lost
                            continue;
                        }
                        throw new CloneEngine.MergeFailedException(
                                "split manifest element <" + element
                                        + "> under <" + parent + "> cannot "
                                        + "be merged safely; use session "
                                        + "install instead of merging");
                    }
                    // <queries> may legitimately repeat with different
                    // contents; other elements are keyed by name and a
                    // differing variant is a conflict, not a silent drop.
                    String key = "queries".equals(element)
                            ? parent + "|" + element + "|" + signature
                            : parent + "|" + element + "|"
                                    + split.elementKeyName(i);
                    java.util.Set<String> known = existing.get(key);
                    if (known != null && known.contains(signature)) {
                        i = end; // identical duplicate
                        continue;
                    }
                    if (known != null && !known.isEmpty()) {
                        throw new CloneEngine.MergeFailedException(
                                "split manifest element <" + element
                                        + " name=\"" + split.elementKeyName(i)
                                        + "\"> differs from the base "
                                        + "manifest's element of the same "
                                        + "name; merging would silently "
                                        + "drop one variant, so use session "
                                        + "install instead");
                    }
                    // Clone options for the transplanted subtree.
                    boolean[] dropInSubtree =
                            new boolean[split.chunks.size()];
                    Map<Integer, List<int[]>> editsByChunk = new HashMap<>();
                    Map<Integer, String> authorityFinal = new HashMap<>();
                    Map<Integer, Set<String>> removeByChunk = new HashMap<>();
                    collectTransplantOptions(split, i, end, element, opts,
                            oldPkg, newPkg, splitComponentByChunk,
                            splitFilterByChunk, dropInSubtree,
                            editsByChunk, authorityFinal, removeByChunk);
                    byte[] subtree;
                    try {
                        subtree = split.remapSubtree(i, end,
                                this, oldPkg, newPkg,
                                splitResIds, attrResIds,
                                dropInSubtree, editsByChunk,
                                authorityFinal, removeByChunk);
                    } catch (CloneEngine.MergeFailedException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new CloneEngine.MergeFailedException(
                                "split manifest element <" + element
                                        + "> could not be merged ("
                                        + e.getMessage() + ")", e);
                    }
                    (appChild ? beforeAppEnd : beforeManifestEnd).add(subtree);
                    existing.computeIfAbsent(key, k -> new HashSet<>())
                            .add(signature);
                    transplanted++;
                    i = end;
                } else if (type == 0x0103) {
                    if (!stack.isEmpty()) stack.pop();
                }
            }
        }
        if (warnings != null && !ignoredAuthoritative.isEmpty()) {
            warnings.add("Split manifest element(s) "
                    + String.join(", ", ignoredAuthoritative)
                    + " were not merged; the base manifest's values "
                    + "govern the merged APK.");
        }
        return transplanted;
    }

    /**
     * Manifest elements the base manifest governs for the whole
     * merged APK; a split's copy is redundant by design (Android
     * manifest merging treats the base as authoritative for these).
     */
    private static boolean isBaseAuthoritativeElement(String parent,
                                                      String element) {
        if (!"manifest".equals(parent)) return false;
        return "uses-sdk".equals(element)
                || "uses-configuration".equals(element)
                || "supports-screens".equals(element)
                || "compatible-screens".equals(element)
                || "supports-gl-texture".equals(element)
                || "feature-group".equals(element)
                || "overlay".equals(element);
    }

    /**
     * Clone-option effects inside one transplanted split subtree:
     * orientation/excludeFromRecents/resizeable on activities,
     * enabled=false for disabled components and boot receivers,
     * launcher-category removal, intent-filter removal and
     * deep-link scheme/host overrides. Edits use base-pool indices.
     */
    private void collectTransplantOptions(Axml split, int from, int to,
                                          String element, CloneOptions opts,
                                          String oldPkg, String newPkg,
                                          Map<Integer, Object[]> componentByChunk,
                                          Map<Integer, Object[]> filterByChunk,
                                          boolean[] dropInSubtree,
                                          Map<Integer, List<int[]>> editsByChunk,
                                          Map<Integer, String> authorityFinal,
                                          Map<Integer, Set<String>> removeByChunk) {
        // 0.27.8 identity rules for transplanted split elements,
        // sharing the base manifest's seen-authority/permission sets
        // so duplicates across base+split are dropped, not shipped.
        {
            java.util.Deque<String> idStack = new java.util.ArrayDeque<>();
            for (int i = from; i <= to; i++) {
                int type = split.chunks.get(i)[2];
                if (type == 0x0103) {
                    if (!idStack.isEmpty()) idStack.pop();
                    continue;
                }
                if (type != 0x0102) continue;
                String el = split.elementName(i);
                boolean inQueries = idStack.contains("queries");
                String declName = null;
                for (int[] at : split.attributes(i)) {
                    String an = split.canonicalAttrName(at);
                    String v = split.attrValue(at);
                    if (!inQueries && ("permission".equals(el)
                            || "permission-group".equals(el)
                            || "permission-tree".equals(el))
                            && ("knownCerts".equals(an)
                                || "knownSigner".equals(an))) {
                        removeByChunk.computeIfAbsent(i, k -> new HashSet<>())
                                .add(an);
                        knownSignerCleaned++;
                    }
                    if (v == null) {
                        if (!inQueries && at[4] == 0x01
                                && (("provider".equals(el)
                                        && "authorities".equals(an))
                                    || (("permission".equals(el)
                                            || isPermissionElement(el))
                                        && "name".equals(an)))) {
                            unresolvedIdentityRefs++;
                        }
                        continue;
                    }
                    if (!inQueries && "name".equals(an)
                            && ("permission".equals(el)
                                || "permission-group".equals(el)
                                || "permission-tree".equals(el))) {
                        declName = v;
                    }
                    if (!inQueries && isPermissionElement(el)
                            && "name".equals(an)
                            && "com.google.android.gms.permission.AD_ID"
                                    .equals(v)) {
                        adIdDeclared = true;
                        if (permissionRemoved(opts, v)) adIdRemoved = true;
                    }
                    if (!inQueries && "provider".equals(el)
                            && "authorities".equals(an)) {
                        List<String> kept = new ArrayList<>();
                        for (String part : v.split(";")) {
                            String auth = part.trim();
                            if (auth.isEmpty()) continue;
                            String renamed =
                                    StringPool.rewriteReferenceForce(
                                            auth, oldPkg, newPkg, new int[1]);
                            if (!seenAuthorities.add(renamed)) {
                                duplicateAuthoritiesRemoved++;
                                continue;
                            }
                            kept.add(renamed);
                            if (isVendorIdentifier(auth, oldPkg, newPkg)) {
                                noteVendor(vendorAuthoritiesKept, auth);
                            }
                        }
                        if (kept.isEmpty()) {
                            int end = split.matchingEnd(i);
                            int last = end >= 0 ? end : i;
                            for (int k = i; k <= last
                                    && k < dropInSubtree.length; k++) {
                                dropInSubtree[k] = true;
                            }
                        } else {
                            authorityFinal.put(i, String.join(";", kept));
                        }
                    }
                }
                if (declName != null && !inQueries) {
                    String renamed = StringPool.rewriteReferenceForce(
                            declName, oldPkg, newPkg, new int[1]);
                    if (!seenPermissionDecls.add(renamed)) {
                        duplicatePermissionDeclsRemoved++;
                        int end = split.matchingEnd(i);
                        int last = end >= 0 ? end : i;
                        for (int k = i; k <= last
                                && k < dropInSubtree.length; k++) {
                            dropInSubtree[k] = true;
                        }
                    } else if (isVendorIdentifier(declName, oldPkg, newPkg)) {
                        noteVendor(vendorPermissionsKept, declName);
                    }
                }
                idStack.push(el == null ? "" : el);
            }
        }
        List<int[]> rootEdits = new ArrayList<>();
        if ("activity".equals(element) || "activity-alias".equals(element)) {
            if (opts.orientation != -2) {
                rootEdits.add(new int[]{pool.indexOf("screenOrientation"),
                        0x10, opts.orientation, -1});
            }
            addBool(rootEdits, "excludeFromRecents", opts.excludeFromRecents);
            addBool(rootEdits, "resizeableActivity", opts.resizeableActivity);
        }
        Object[] comp = componentByChunk.get(from);
        if (comp != null
                && (!opts.disableComponents.isEmpty()
                        || opts.disableBootReceivers)) {
            String key = comp[1] + ":" + comp[2];
            String renamedKey = comp[1] + ":"
                    + StringPool.rewriteReferenceForce(
                            String.valueOf(comp[2]), oldPkg, newPkg, new int[1]);
            if (opts.disableComponents.contains(key)
                    || opts.disableComponents.contains(renamedKey)
                    || (opts.disableBootReceivers
                            && "receiver".equals(comp[1])
                            && Boolean.TRUE.equals(comp[3]))) {
                rootEdits.add(new int[]{pool.indexOf("enabled"), 0x12, 0, -1});
            }
        }
        if (!rootEdits.isEmpty()) editsByChunk.put(from, rootEdits);
        boolean filterOpts = !opts.removeIntentFilters.isEmpty()
                || opts.removeDeepLinkFilters
                || (opts.intentScheme != null && !opts.intentScheme.isEmpty())
                || (opts.intentHost != null && !opts.intentHost.isEmpty());
        if (!opts.hideFromLauncher && !filterOpts) return;
        // Single scan of the subtree: launcher categories, filter
        // decisions (grouped by chunk beforehand) and deep-link
        // <data> edits via an active-filter stack. Removed ranges
        // use a difference array, never per-filter rescans.
        int[] dropDiff = new int[split.chunks.size() + 1];
        java.util.Deque<int[]> active = new java.util.ArrayDeque<>();
        int activeDeep = 0;
        for (int i = from; i <= to; i++) {
            if (split.chunks.get(i)[2] != 0x0102) {
                while (!active.isEmpty() && active.peek()[0] <= i) {
                    if (active.pop()[1] == 1) activeDeep--;
                }
                continue;
            }
            String name = split.elementName(i);
            if (opts.hideFromLauncher && "category".equals(name)) {
                for (int[] at : split.attributes(i)) {
                    if (split.attrIs(at, "name")
                            && "android.intent.category.LAUNCHER"
                                    .equals(split.attrValue(at))) {
                        dropInSubtree[i] = true;
                        int end = split.matchingEnd(i);
                        if (end >= 0 && end < dropInSubtree.length) {
                            dropInSubtree[end] = true;
                        }
                    }
                }
            }
            Object[] f = filterOpts ? filterByChunk.get(i) : null;
            if (f != null) {
                boolean deepLink = Boolean.TRUE.equals(f[7]);
                String key = (String) f[1];
                String renamedKey = f[2] + ":"
                        + StringPool.rewriteReferenceForce(
                                String.valueOf(f[3]), oldPkg, newPkg,
                                new int[1])
                        + key.substring(key.lastIndexOf(':'));
                boolean remove = opts.removeIntentFilters.contains(key)
                        || opts.removeIntentFilters.contains(renamedKey)
                        || (opts.removeDeepLinkFilters && deepLink);
                int end = split.matchingEnd(i);
                int last = end >= 0 ? end : i;
                if (remove) {
                    dropDiff[i]++;
                    if (last + 1 < dropDiff.length) dropDiff[last + 1]--;
                    intentFiltersRemoved++;
                }
                boolean deep = deepLink && !remove;
                active.push(new int[]{last, deep ? 1 : 0});
                if (deep) activeDeep++;
            } else if (filterOpts && activeDeep > 0
                    && "data".equals(name)) {
                List<int[]> edits = new ArrayList<>();
                if (opts.intentScheme != null
                        && !opts.intentScheme.isEmpty()) {
                    int idx = pool.indexOf(opts.intentScheme);
                    edits.add(new int[]{pool.indexOf("scheme"), 0x03, idx, idx});
                }
                if (opts.intentHost != null && !opts.intentHost.isEmpty()) {
                    int idx = pool.indexOf(opts.intentHost);
                    edits.add(new int[]{pool.indexOf("host"), 0x03, idx, idx});
                }
                if (!edits.isEmpty()) editsByChunk.put(i, edits);
            }
            while (!active.isEmpty() && active.peek()[0] <= i) {
                if (active.pop()[1] == 1) activeDeep--;
            }
        }
        int running = 0;
        for (int i = from; i <= to && i < dropInSubtree.length; i++) {
            running += dropDiff[i];
            if (running > 0) dropInSubtree[i] = true;
        }
    }

    /**
     * Signatures of direct manifest/application children, keyed
     * parent|element|name, captured in original-package terms.
     */
    private static void collectElementSignatures(
            Axml axml, Map<String, java.util.Set<String>> out) {
        java.util.Deque<String> stack = new java.util.ArrayDeque<>();
        for (int i = 0; i < axml.chunks.size(); i++) {
            int type = axml.chunks.get(i)[2];
            if (type == 0x0102) {
                String element = axml.elementName(i);
                String parent = stack.peek();
                boolean direct = ("manifest".equals(parent)
                        || "application".equals(parent)) && element != null;
                if (direct && !"application".equals(element)) {
                    int end = axml.matchingEnd(i);
                    String signature = axml.subtreeSignature(i,
                            end >= 0 ? end : i);
                    String key = "queries".equals(element)
                            ? parent + "|" + element + "|" + signature
                            : parent + "|" + element + "|"
                                    + axml.elementKeyName(i);
                    out.computeIfAbsent(key, k -> new HashSet<>())
                            .add(signature);
                    // Skip the whole subtree: children of a direct
                    // child are never direct children themselves,
                    // and <application> is entered without hashing
                    // the entire tree a second time.
                    if (end >= 0) {
                        i = end;
                        continue;
                    }
                }
                stack.push(element == null ? "" : element);
            } else if (type == 0x0103) {
                if (!stack.isEmpty()) stack.pop();
            }
        }
    }

    /**
     * Structural signature of an element subtree in string terms
     * (pool indices resolved), for variant comparison between base
     * and split manifests whose pools differ.
     */
    private String subtreeSignature(int from, int to) {
        // Streaming SHA-256 over length-prefixed fields: memory is
        // O(attributes of one element), not O(subtree text), and
        // field boundaries cannot be spoofed by crafted values.
        try {
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-256");
            for (int i = from; i <= to; i++) {
                int type = chunks.get(i)[2];
                if (type == 0x0102) {
                    digestField(md, "<");
                    digestField(md, str(Le.i32(data, chunks.get(i)[0] + 16)));
                    digestField(md, elementName(i));
                    List<byte[]> attrs = new ArrayList<>();
                    for (int[] at : attributes(i)) {
                        java.security.MessageDigest amd =
                                java.security.MessageDigest
                                        .getInstance("SHA-256");
                        digestField(amd, str(at[1]));
                        digestField(amd, str(at[2]));
                        // Typed value always: a string-typed "1",
                        // int 1 and reference 1 are different
                        // attributes even when attrValue coincides.
                        digestField(amd, "type:" + at[4] + ":" + at[5]);
                        digestField(amd, str(at[3])); // raw value
                        digestField(amd, attrValue(at));
                        attrs.add(amd.digest());
                    }
                    attrs.sort(java.util.Arrays::compare);
                    for (byte[] attr : attrs) {
                        md.update((byte) attr.length);
                        md.update(attr);
                    }
                    digestField(md, ">");
                } else if (type == 0x0103) {
                    digestField(md, "</>");
                    if (chunks.get(i)[1] >= 24) {
                        digestField(md, str(Le.i32(data,
                                chunks.get(i)[0] + 16)));
                        digestField(md, str(Le.i32(data,
                                chunks.get(i)[0] + 20)));
                    }
                } else if (type == 0x0100 || type == 0x0101) {
                    digestField(md, "ns:" + type);
                    if (chunks.get(i)[1] >= 24) {
                        digestField(md, str(Le.i32(data,
                                chunks.get(i)[0] + 16)));
                        digestField(md, str(Le.i32(data,
                                chunks.get(i)[0] + 20)));
                    }
                } else if (type != 0x0104) {
                    // Unknown chunk inside the subtree: digest its
                    // type + bytes so differing subtrees never
                    // compare equal by omission.
                    digestField(md, "chunk:" + type);
                    md.update(data, chunks.get(i)[0], chunks.get(i)[1]);
                } else if (type == 0x0104 && chunks.get(i)[1] >= 20) {
                    digestField(md, "text");
                    digestField(md,
                            str(Le.i32(data, chunks.get(i)[0] + 16)));
                }
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void digestField(java.security.MessageDigest md,
                                    String value) {
        if (value == null) {
            md.update((byte) 0xff); md.update((byte) 0xff);
            md.update((byte) 0xff); md.update((byte) 0xff);
            return;
        }
        byte[] bytes = value
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        md.update((byte) (bytes.length >>> 24));
        md.update((byte) (bytes.length >>> 16));
        md.update((byte) (bytes.length >>> 8));
        md.update((byte) bytes.length);
        md.update(bytes);
    }

    /** android:name value of a start element, or "" when absent. */
    private String elementKeyName(int chunkIdx) {
        for (int[] at : attributes(chunkIdx)) {
            if (attrIs(at, "name")) {
                String v = attrValue(at);
                return v == null ? "" : v;
            }
        }
        return "";
    }

    /**
     * Copy chunks [from,to] of this (split) manifest with string
     * indices remapped into the base pool. Namespace declaration
     * chunks and chunks in dropInSubtree (clone-option removals)
     * are omitted; attribute edits (clone options) are applied to
     * the copied chunks using base-pool indices.
     */
    private byte[] remapSubtree(int from, int to, Axml base, String oldPkg,
                                String newPkg,
                                Map<Integer, Integer> splitResIds,
                                Map<Integer, Integer> baseAttrResIds,
                                boolean[] dropInSubtree,
                                Map<Integer, List<int[]>> editsByChunk,
                                Map<Integer, String> authorityFinal,
                                Map<Integer, Set<String>> removeByChunk)
            throws CloneEngine.MergeFailedException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int androidNsIdx = base.pool.indexOf(ANDROID_NS);
        java.util.Deque<String> stack = new java.util.ArrayDeque<>();
        for (int i = from; i <= to; i++) {
            int[] chunk = chunks.get(i);
            int type = chunk[2];
            boolean inQueries = stack.contains("queries");
            String stackElement = type == 0x0102 ? elementName(i) : null;
            if (type == 0x0102) {
                stack.push(stackElement == null ? "" : stackElement);
            } else if (type == 0x0103 && !stack.isEmpty()) {
                stack.pop();
            }
            if (i < dropInSubtree.length && dropInSubtree[i]) continue;
            if (type == 0x0100 || type == 0x0101) continue; // ns decl
            byte[] copy = new byte[chunk[1]];
            System.arraycopy(data, chunk[0], copy, 0, chunk[1]);
            if (type == 0x0102) {
                String element = stackElement;
                remapStringField(copy, 16, base, null, oldPkg, newPkg, false);
                remapStringField(copy, 20, base, null, oldPkg, newPkg, false);
                for (int[] at : attributes(i)) {
                    int rel = at[0] - chunk[0];
                    String attrName = canonicalAttrName(at);
                    remapStringField(copy, rel, base, null, oldPkg, newPkg, false);
                    int baseNameIdx;
                    if (attrName != null && !attrName.equals(str(at[2]))) {
                        // Stripped/obfuscated name identified by
                        // resource id: intern the canonical name.
                        baseNameIdx = base.pool.indexOf(attrName);
                        Le.putI32(copy, rel + 4, baseNameIdx);
                    } else {
                        baseNameIdx = remapStringField(copy, rel + 4, base,
                                null, oldPkg, newPkg, false);
                    }
                    Integer resId = splitResIds.get(at[2]);
                    if (resId != null && baseNameIdx >= 0) {
                        baseAttrResIds.putIfAbsent(baseNameIdx, resId);
                    }
                    String original = attrValue(at);
                    String exact = null;
                    if (original != null && inQueries) {
                        exact = original;
                    } else if (original != null
                            && isClassAttr(element, attrName)) {
                        exact = expandClassName(original, oldPkg);
                        if (!exact.equals(original)) {
                            base.relativeClassesExpanded++;
                        }
                    } else if (original != null
                            && "taskAffinity".equals(attrName)) {
                        int[] iso = new int[1];
                        exact = isolateTaskAffinity(original, oldPkg,
                                newPkg, iso);
                        base.taskAffinityIsolated += iso[0];
                    } else if ("provider".equals(element)
                            && "authorities".equals(attrName)
                            && authorityFinal.containsKey(i)) {
                        exact = authorityFinal.get(i);
                    }
                    boolean force = isForceRenameAttr(element, attrName);
                    if (at[3] >= 0) {
                        if (exact != null) {
                            Le.putI32(copy, rel + 8,
                                    base.pool.indexOf(exact));
                        } else {
                            remapStringField(copy, rel + 8, base,
                                    str(at[3]), oldPkg, newPkg, force);
                        }
                    }
                    if (at[4] == 0x03) {
                        if (exact != null) {
                            Le.putI32(copy, rel + 16,
                                    base.pool.indexOf(exact));
                        } else {
                            remapStringField(copy, rel + 16, base,
                                    str(at[5]), oldPkg, newPkg, force);
                        }
                    }
                }
                Set<String> removeNames = removeByChunk.get(i);
                if (removeNames != null && !removeNames.isEmpty()) {
                    copy = removeAttrsFromCopy(copy, this, i, removeNames);
                }
                List<int[]> edits = editsByChunk.get(i);
                if (edits != null && !edits.isEmpty()) {
                    copy = applyAttrEditsToCopy(copy, edits, androidNsIdx);
                }
            } else if (type == 0x0103) {
                remapStringField(copy, 16, base, null, oldPkg, newPkg, false);
                remapStringField(copy, 20, base, null, oldPkg, newPkg, false);
            } else if (type == 0x0104) { // text
                if (chunk[1] >= 28) {
                    int idx = Le.i32(copy, 16);
                    remapStringField(copy, 16, base, str(idx),
                            oldPkg, newPkg, false);
                    if ((copy[23] & 0xff) == 0x03) {
                        int dataIdx = Le.i32(copy, 24);
                        remapStringField(copy, 24, base, str(dataIdx),
                                oldPkg, newPkg, false);
                    }
                }
            }
            out.write(copy, 0, copy.length);
        }
        return out.toByteArray();
    }

    /** Remove named attributes from a copied start-element chunk. */
    private static byte[] removeAttrsFromCopy(byte[] copy, Axml split,
                                              int chunkIdx,
                                              Set<String> removeNames) {
        int attrStart = Le.u16(copy, 16 + 8);
        int attrSize = Le.u16(copy, 16 + 10);
        List<int[]> existing = split.attributes(chunkIdx);
        ByteArrayOutputStream rebuilt = new ByteArrayOutputStream();
        rebuilt.write(copy, 0, 16 + attrStart);
        int kept = 0;
        for (int[] at : existing) {
            int rel = at[0] - split.chunks.get(chunkIdx)[0];
            if (removeNames.contains(split.canonicalAttrName(at))
                    && (at[1] < 0 || ANDROID_NS.equals(split.str(at[1])))) {
                continue;
            }
            rebuilt.write(copy, rel, attrSize);
            kept++;
        }
        int tailAt = 16 + attrStart + existing.size() * attrSize;
        rebuilt.write(copy, tailAt, copy.length - tailAt);
        byte[] out = rebuilt.toByteArray();
        Le.putI32(out, 4, out.length);
        out[16 + 12] = (byte) kept;
        out[16 + 13] = (byte) (kept >> 8);
        return out;
    }

    /** Apply [nameIdx,type,data,rawIdx] edits to a copied start element. */
    private static byte[] applyAttrEditsToCopy(byte[] copy, List<int[]> edits,
                                               int androidNsIdx) {
        byte[] work = copy;
        for (int[] edit : edits) {
            int attrStart = Le.u16(work, 16 + 8);
            int attrSize = Le.u16(work, 16 + 10);
            int attrCount = Le.u16(work, 16 + 12);
            if (attrSize < 20 || attrStart < 20
                    || 16L + attrStart + (long) attrCount * attrSize > work.length) {
                throw new IllegalArgumentException(
                        "malformed split manifest element attributes");
            }
            boolean applied = false;
            for (int i = 0; i < attrCount; i++) {
                int a = 16 + attrStart + i * attrSize;
                int ns = Le.i32(work, a);
                if (Le.i32(work, a + 4) == edit[0]
                        && (ns == androidNsIdx || ns < 0)) {
                    Le.putI32(work, a + 8, edit[3]);
                    work[a + 12] = 8; work[a + 13] = 0;
                    work[a + 14] = 0; work[a + 15] = (byte) edit[1];
                    Le.putI32(work, a + 16, edit[2]);
                    applied = true;
                    break;
                }
            }
            if (!applied) {
                if (attrCount >= 0xffff) {
                    throw new IllegalArgumentException(
                            "split manifest element has too many attributes");
                }
                int insertAt = 16 + attrStart + attrCount * attrSize;
                ByteArrayOutputStream grown = new ByteArrayOutputStream();
                grown.write(work, 0, insertAt);
                byte[] attr = new byte[attrSize];
                Le.putI32(attr, 0, androidNsIdx);
                Le.putI32(attr, 4, edit[0]);
                Le.putI32(attr, 8, edit[3]);
                attr[12] = 8; attr[15] = (byte) edit[1];
                Le.putI32(attr, 16, edit[2]);
                grown.write(attr, 0, attr.length);
                grown.write(work, insertAt, work.length - insertAt);
                work = grown.toByteArray();
                Le.putI32(work, 4, work.length);
                work[16 + 12] = (byte) (attrCount + 1);
                work[16 + 13] = (byte) ((attrCount + 1) >> 8);
            }
        }
        return work;
    }

    /**
     * Remap one string-index field in a copied chunk into the base
     * pool. When valueOverride is given it is the original string
     * value to rewrite (force or deep) before interning.
     */
    private int remapStringField(byte[] copy, int fieldOff, Axml base,
                                 String valueOverride, String oldPkg,
                                 String newPkg, boolean force) {
        int idx = Le.i32(copy, fieldOff);
        if (idx < 0) return -1;
        String value = valueOverride != null ? valueOverride : str(idx);
        if (value == null) {
            throw new IllegalArgumentException(
                    "split manifest references a missing string");
        }
        if (valueOverride != null) {
            int[] count = new int[1];
            value = force
                    ? StringPool.rewriteReferenceForce(value, oldPkg, newPkg, count)
                    : StringPool.rewriteReference(value, oldPkg, newPkg, count);
            base.referenceRewrites += count[0];
        }
        // Carry exact encoded bytes when the value was not rewritten
        // (invalid/modified UTF-8 in a split manifest must not be
        // lossily re-encoded just by moving to the base pool).
        int baseIdx = value.equals(str(idx))
                ? base.pool.internFrom(pool, idx)
                : base.pool.indexOf(value);
        Le.putI32(copy, fieldOff, baseIdx);
        return baseIdx;
    }

    /**
     * Stage 23: build one manifest element (start + children + end)
     * in aapt2 chunk shape: element namespace -1, attributes in the
     * android namespace. attrs are [nameIdx, type, data, rawIdx].
     */
    private byte[] buildElement(int nameIdx, List<int[]> attrs,
                                byte[] children, int androidNsIdx) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Le.writeU16(out, 0x0102);
        Le.writeU16(out, 16);
        Le.writeI32(out, 36 + attrs.size() * 20);
        Le.writeI32(out, 0);   // line number
        Le.writeI32(out, -1);  // comment
        Le.writeI32(out, -1);  // element namespace
        Le.writeI32(out, nameIdx);
        Le.writeU16(out, 20);  // attributeStart
        Le.writeU16(out, 20);  // attributeSize
        Le.writeU16(out, attrs.size());
        Le.writeU16(out, 0);   // idIndex
        Le.writeU16(out, 0);   // classIndex
        Le.writeU16(out, 0);   // styleIndex
        for (int[] attr : attrs) {
            Le.writeI32(out, androidNsIdx);
            Le.writeI32(out, attr[0]);
            Le.writeI32(out, attr[3]); // rawValue
            Le.writeU16(out, 8);       // typed value size
            out.write(0);
            out.write(attr[1]);        // dataType
            Le.writeI32(out, attr[2]); // data
        }
        if (children != null) out.write(children, 0, children.length);
        Le.writeU16(out, 0x0103);
        Le.writeU16(out, 16);
        Le.writeI32(out, 24);
        Le.writeI32(out, 0);
        Le.writeI32(out, -1);
        Le.writeI32(out, -1);
        Le.writeI32(out, nameIdx);
        return out.toByteArray();
    }

    /** One application meta-data element, string value (0.27.17). */
    private byte[] buildMetaData(String key, String value,
                                 int androidNsIdx) {
        int keyIdx = pool.indexOf(key);
        int valueIdx = pool.indexOf(value);
        List<int[]> attrs = new ArrayList<>();
        attrs.add(new int[]{pool.indexOf("name"), 0x03, keyIdx, keyIdx});
        attrs.add(new int[]{pool.indexOf("value"), 0x03, valueIdx,
                valueIdx});
        return buildElement(pool.indexOf("meta-data"), attrs, null,
                androidNsIdx);
    }

    /**
     * Resolve a manifest component name to its class FQCN in the
     * ORIGINAL package (0.27.8): the dex still contains the original
     * classes, so a shortcut alias must target the original class,
     * not a clone-package class that does not exist.
     */
    private static String resolveComponentName(String name, String oldPkg,
                                               String newPkg) {
        if (name == null || name.isEmpty()) return null;
        return expandClassName(name, oldPkg);
    }

    /**
     * Stage 23: extra launcher shortcut as an activity-alias
     * (newPackage + ".EchoShortcut") targeting the launcher
     * activity, exported, with a MAIN/LAUNCHER intent-filter and
     * the clone label/icon when known. Returns null (with a
     * warning) when it cannot be added safely: hideFromLauncher
     * also set, no launcher activity, or the alias name is taken.
     */
    private byte[] buildShortcutAlias(CloneOptions opts, String oldPkg,
                                      String newPkg,
                                      List<Object[]> preComponents,
                                      int appStartChunk, int androidNsIdx,
                                      List<String> warnings) {
        if (opts.hideFromLauncher) {
            if (warnings != null) warnings.add("Shortcut alias was "
                    + "skipped because hide-from-launcher is also set.");
            return null;
        }
        String aliasName = newPkg + ".EchoShortcut";
        Object[] launcher = null;
        for (Object[] c : preComponents) {
            String resolved = resolveComponentName((String) c[2],
                    oldPkg, newPkg);
            if (aliasName.equals(resolved)
                    || aliasName.equals(c[2])
                    || (resolved != null && resolved.equals(
                            oldPkg + ".EchoShortcut"))) {
                if (warnings != null) warnings.add("Shortcut alias was "
                        + "skipped: a component named " + aliasName
                        + " already exists.");
                return null;
            }
            if (launcher == null && Boolean.TRUE.equals(c[4])
                    && ("activity".equals(c[1])
                            || "activity-alias".equals(c[1]))) {
                launcher = c;
            }
        }
        if (launcher == null) {
            if (warnings != null) warnings.add("Shortcut alias was "
                    + "skipped: no launcher activity was found.");
            return null;
        }
        String target = null;
        if ("activity-alias".equals(launcher[1])) {
            for (int[] at : attributes((Integer) launcher[0])) {
                if (attrIs(at, "targetActivity")) target = attrValue(at);
            }
        } else {
            target = (String) launcher[2];
        }
        target = resolveComponentName(target, oldPkg, newPkg);
        if (target == null) {
            if (warnings != null) warnings.add("Shortcut alias was "
                    + "skipped: the launcher activity could not be "
                    + "resolved.");
            return null;
        }
        List<int[]> attrs = new ArrayList<>();
        int nameIdx = pool.indexOf(aliasName);
        attrs.add(new int[]{pool.indexOf("name"), 0x03, nameIdx, nameIdx});
        int targetIdx = pool.indexOf(target);
        attrs.add(new int[]{pool.indexOf("targetActivity"),
                0x03, targetIdx, targetIdx});
        attrs.add(new int[]{pool.indexOf("exported"), 0x12, -1, -1});
        if (opts.newLabel != null) {
            int idx = pool.indexOf(opts.newLabel);
            attrs.add(new int[]{pool.indexOf("label"), 0x03, idx, idx});
        }
        // Copy icon/roundIcon references from the launcher activity,
        // else the application, so the shortcut looks like the clone.
        for (String iconAttr : new String[]{"icon", "roundIcon"}) {
            Integer ref = null;
            for (int chunkIdx : new int[]{(Integer) launcher[0],
                    appStartChunk}) {
                if (chunkIdx < 0 || ref != null) continue;
                for (int[] at : attributes(chunkIdx)) {
                    if (attrIs(at, iconAttr) && at[4] == 0x01) ref = at[5];
                }
            }
            if (ref != null) {
                attrs.add(new int[]{pool.indexOf(iconAttr), 0x01, ref, -1});
            }
        }
        ByteArrayOutputStream filterChildren = new ByteArrayOutputStream();
        for (String[] pair : new String[][]{
                {"action", "android.intent.action.MAIN"},
                {"category", "android.intent.category.LAUNCHER"}}) {
            int vIdx = pool.indexOf(pair[1]);
            List<int[]> childAttrs = new ArrayList<>();
            childAttrs.add(new int[]{pool.indexOf("name"),
                    0x03, vIdx, vIdx});
            byte[] child = buildElement(pool.indexOf(pair[0]),
                    childAttrs, null, androidNsIdx);
            filterChildren.write(child, 0, child.length);
        }
        byte[] filter = buildElement(pool.indexOf("intent-filter"),
                new ArrayList<>(), filterChildren.toByteArray(),
                androidNsIdx);
        return buildElement(pool.indexOf("activity-alias"), attrs,
                filter, androidNsIdx);
    }

    private void addBool(List<int[]> edits, String attr, Boolean value) {
        if (value != null) {
            edits.add(new int[]{pool.indexOf(attr), 0x12, value ? -1 : 0, -1});
        }
    }

    /** Fresh resource map chunk from known attribute resource ids. */
    private static byte[] buildResourceMap(Map<Integer, Integer> attrResIds) {
        int needed = 0;
        for (int idx : attrResIds.keySet()) {
            if (idx >= 0) needed = Math.max(needed, idx + 1);
        }
        byte[] out = new byte[8 + needed * 4];
        Le.putU16(out, 0, 0x0180);
        Le.putU16(out, 2, 8);
        Le.putI32(out, 4, out.length);
        for (Map.Entry<Integer, Integer> e : attrResIds.entrySet()) {
            if (e.getKey() >= 0) {
                Le.putI32(out, 8 + e.getKey() * 4, e.getValue());
            }
        }
        return out;
    }

    /** Extend/fix the resource map so added attribute names resolve. */
    private byte[] patchResourceMap(int[] chunk, Map<Integer, Integer> attrResIds) {
        int headerSize = Le.u16(data, chunk[0] + 2);
        if (headerSize < 8 || headerSize > chunk[1]
                || ((chunk[1] - headerSize) & 3) != 0) {
            // Malformed resource map must fail cleanly, not with
            // ArrayIndexOutOfBounds from a negative/huge copy size.
            throw new IllegalArgumentException(
                    "malformed AXML resource map chunk");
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

    /** Index of the END_ELEMENT chunk matching start chunk ci, or -1. */
    int matchingEnd(int ci) {
        Integer end = matchingEnds.get(ci);
        return end == null ? -1 : end;
    }

    /** Apply attribute set/add/remove edits to one START_ELEMENT chunk. */
    private byte[] patchElement(int ci, List<int[]> edits, int androidNsIdx,
                                Set<String> removeNames) {
        if (removeNames != null && !removeNames.isEmpty()) {
            int[] chunk0 = chunks.get(ci);
            List<int[]> existing0 = attributes(ci);
            int attrStart0 = Le.u16(data, chunk0[0] + 16 + 8);
            int attrSize0 = Le.u16(data, chunk0[0] + 16 + 10);
            ByteArrayOutputStream rebuilt = new ByteArrayOutputStream();
            rebuilt.write(data, chunk0[0], 16 + attrStart0);
            int kept = 0;
            for (int[] at : existing0) {
                if (removeNames.contains(canonicalAttrName(at))
                        && (at[1] < 0 || ANDROID_NS.equals(str(at[1])))) continue;
                rebuilt.write(data, at[0], attrSize0);
                kept++;
            }
            int tailAt = chunk0[0] + 16 + attrStart0 + existing0.size() * attrSize0;
            rebuilt.write(data, tailAt, chunk0[0] + chunk0[1] - tailAt);
            byte[] stripped = rebuilt.toByteArray();
            Le.putI32(stripped, 4, stripped.length);
            stripped[16 + 12] = (byte) kept;
            stripped[16 + 13] = (byte) (kept >> 8);
            if (edits.isEmpty()) return stripped;
            // Apply edits on the stripped element via a temp Axml view:
            // simplest is to recurse with a synthetic chunk is complex,
            // so fall through: edits are applied to the original below
            // and removals would be lost. Merge mode rarely combines
            // manifest edits, but version override must still work, so
            // handle edits here by direct attribute rewrite.
            for (int[] edit : edits) {
                // find attribute by name index in stripped bytes
                int count = Le.u16(stripped, 16 + 12);
                int base = 16 + Le.u16(stripped, 16 + 8);
                int size = Le.u16(stripped, 16 + 10);
                boolean applied = false;
                for (int i = 0; i < count; i++) {
                    int a = base + i * size;
                    if (Le.i32(stripped, a + 4) == edit[0]) {
                        Le.putI32(stripped, a + 8, edit[3]);
                        stripped[a + 12] = 8; stripped[a + 13] = 0;
                        stripped[a + 14] = 0; stripped[a + 15] = (byte) edit[1];
                        Le.putI32(stripped, a + 16, edit[2]);
                        applied = true;
                        break;
                    }
                }
                if (!applied) {
                    Loop2Guard.checkAttrCount(count + 1);
                    int insertAt = base + count * size;
                    ByteArrayOutputStream grown = new ByteArrayOutputStream();
                    grown.write(stripped, 0, insertAt);
                    byte[] attr = new byte[size];
                    Le.putI32(attr, 0, androidNsIdx);
                    Le.putI32(attr, 4, edit[0]);
                    Le.putI32(attr, 8, edit[3]);
                    attr[12] = 8; attr[15] = (byte) edit[1];
                    Le.putI32(attr, 16, edit[2]);
                    grown.write(attr, 0, attr.length);
                    grown.write(stripped, insertAt, stripped.length - insertAt);
                    stripped = grown.toByteArray();
                    Le.putI32(stripped, 4, stripped.length);
                    stripped[16 + 12] = (byte) (count + 1);
                    stripped[16 + 13] = (byte) ((count + 1) >> 8);
                }
            }
            return stripped;
        }
        int[] chunk = chunks.get(ci);
        byte[] work = new byte[chunk[1]];
        System.arraycopy(data, chunk[0], work, 0, chunk[1]);
        List<int[]> existing = attributes(ci);
        List<int[]> additions = new ArrayList<>();
        for (int[] edit : edits) {
            boolean applied = false;
            // Prefer the android-namespace attribute; a same-named
            // custom-namespace attribute must not be overwritten.
            List<int[]> ordered = new ArrayList<>(existing);
            ordered.sort((a, b) -> Boolean.compare(
                    a[1] != androidNsIdx, b[1] != androidNsIdx));
            for (int[] at : ordered) {
                if (at[2] == edit[0]
                        && (at[1] == androidNsIdx || at[1] < 0)) {
                    int a = at[0] - chunk[0];
                    Le.putI32(work, a + 8, edit[3]);        // rawValue
                    work[a + 12] = 8; work[a + 13] = 0;     // typedValue size
                    work[a + 14] = 0;                        // res0
                    work[a + 15] = (byte) edit[1];           // dataType
                    Le.putI32(work, a + 16, edit[2]);        // data
                    applied = true;
                    break;
                }
            }
            if (!applied) additions.add(edit);
        }
        if (additions.isEmpty()) return work;
        // Append new attributes at the end of the attribute array.
        int attrStart = Le.u16(work, 16 + 8);
        int attrSize = Le.u16(work, 16 + 10);
        int attrCount = Le.u16(work, 16 + 12);
        if (attrCount + additions.size() > 0xffff) {
            throw new IllegalArgumentException(
                    "manifest element has too many attributes");
        }
        int insertAt = 16 + attrStart + attrCount * attrSize;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(work, 0, insertAt);
        for (int[] edit : additions) {
            byte[] attr = new byte[attrSize];
            Le.putI32(attr, 0, androidNsIdx);
            Le.putI32(attr, 4, edit[0]);
            Le.putI32(attr, 8, edit[3]);
            attr[12] = 8; attr[15] = (byte) edit[1];
            Le.putI32(attr, 16, edit[2]);
            out.write(attr, 0, attr.length);
        }
        out.write(work, insertAt, work.length - insertAt);
        byte[] result = out.toByteArray();
        Le.putI32(result, 4, result.length);                       // chunk size
        result[16 + 12] = (byte) (attrCount + additions.size());   // attributeCount
        result[16 + 13] = (byte) ((attrCount + additions.size()) >> 8);
        return result;
    }
}
