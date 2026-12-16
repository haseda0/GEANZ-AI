package id.geanz.assistant.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JVM parser and coordinate resolver for `uiautomator dump` XML over Shizuku.
 * Provides Accessibility-equivalent UI Tree & exact element coordinates even when
 * AccessibilityService is unbound.
 */
public final class ShizukuUiTree {

    private static final Pattern ATTR_PATTERN = Pattern.compile("([a-zA-Z0-9_-]+)=(\"([^\"]*)\"|'([^']*)')");
    private static final Pattern BOUNDS_PATTERN = Pattern.compile("\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]");

    private ShizukuUiTree() {}

    /** Normalized UI node extracted from `uiautomator dump` XML. */
    public static final class UiNode {
        public final String cls;
        public final String pkg;
        public final String text;
        public final String desc;
        public final boolean clickable;
        public final boolean editable;
        public final boolean scrollable;
        public final boolean checkable;
        public final boolean checked;
        public final int cx;
        public final int cy;

        public UiNode(
                String cls,
                String pkg,
                String text,
                String desc,
                boolean clickable,
                boolean editable,
                boolean scrollable,
                boolean checkable,
                boolean checked,
                int cx,
                int cy
        ) {
            this.cls = cls;
            this.pkg = pkg;
            this.text = text;
            this.desc = desc;
            this.clickable = clickable;
            this.editable = editable;
            this.scrollable = scrollable;
            this.checkable = checkable;
            this.checked = checked;
            this.cx = cx;
            this.cy = cy;
        }
    }

    /** Result containing active foreground package, formatted LLM UI tree, and node coordinates. */
    public static final class DumpResult {
        public final String activePackage;
        public final String compactTree;
        public final List<UiNode> nodes;

        public DumpResult(String activePackage, String compactTree, List<UiNode> nodes) {
            this.activePackage = activePackage == null ? "" : activePackage;
            this.compactTree = compactTree == null ? "" : compactTree;
            this.nodes = nodes == null ? Collections.emptyList() : Collections.unmodifiableList(nodes);
        }
    }

    public static DumpResult parse(String xml, int maxChars) {
        if (xml == null || xml.trim().isEmpty() || !xml.contains("<node")) {
            return new DumpResult("", "", Collections.emptyList());
        }

        int cap = Math.max(800, maxChars);
        String activePkg = "";
        List<UiNode> nodes = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        StringBuilder sb = new StringBuilder();
        int idx = 0;

        int cursor = 0;
        while (cursor < xml.length() && nodes.size() < 160 && sb.length() < cap) {
            int nodeIdx = xml.indexOf("<node", cursor);
            if (nodeIdx < 0) break;
            int afterTag = nodeIdx + 5;
            if (afterTag >= xml.length() || !Character.isWhitespace(xml.charAt(afterTag))) {
                cursor = afterTag;
                continue;
            }
            int tagEnd = findNodeEndHonoringQuotes(xml, afterTag);
            if (tagEnd < 0) break;
            String attrsRaw = xml.substring(afterTag, tagEnd);
            cursor = tagEnd + 1;
            String text = "";
            String desc = "";
            String cls = "View";
            String pkg = "";
            String bounds = "";
            boolean clickable = false;
            boolean editable = false;
            boolean scrollable = false;
            boolean checkable = false;
            boolean checked = false;
            boolean password = false;

            Matcher am = ATTR_PATTERN.matcher(attrsRaw);
            while (am.find()) {
                String k = am.group(1);
                String rawVal = am.group(3) != null ? am.group(3) : (am.group(4) != null ? am.group(4) : "");
                String v = unescapeXml(rawVal).replace('\n', ' ').trim();
                switch (k) {
                    case "text": text = v; break;
                    case "content-desc": desc = v; break;
                    case "class": cls = v; break;
                    case "package": pkg = v; break;
                    case "bounds": bounds = v; break;
                    case "clickable": clickable = "true".equalsIgnoreCase(v); break;
                    case "editable": editable = "true".equalsIgnoreCase(v); break;
                    case "scrollable": scrollable = "true".equalsIgnoreCase(v); break;
                    case "checkable": checkable = "true".equalsIgnoreCase(v); break;
                    case "checked": checked = "true".equalsIgnoreCase(v); break;
                    case "password": password = "true".equalsIgnoreCase(v); break;
                    default: break;
                }
            }

            if (activePkg.isEmpty() && !pkg.isEmpty() && !"com.android.systemui".equals(pkg)) {
                activePkg = pkg;
            }
            if (password) continue;

            Matcher bm = BOUNDS_PATTERN.matcher(bounds);
            if (!bm.find()) continue;
            int x1 = parseIntSafe(bm.group(1));
            int y1 = parseIntSafe(bm.group(2));
            int x2 = parseIntSafe(bm.group(3));
            int y2 = parseIntSafe(bm.group(4));
            if ((x2 - x1) <= 6 || (y2 - y1) <= 6 || x2 <= 0 || y2 <= 0) continue;

            boolean interesting = clickable || editable || checkable || !text.isEmpty() || !desc.isEmpty();
            if (!interesting) continue;

            int cx = (x1 + x2) / 2;
            int cy = (y1 + y2) / 2;
            String shortCls = cls.contains(".") ? cls.substring(cls.lastIndexOf('.') + 1) : cls;
            String sig = shortCls + "|" + text + "|" + desc + "|" + cx + "," + cy;
            if (seen.contains(sig)) continue;
            seen.add(sig);

            if (sb.length() == 0 && !activePkg.isEmpty()) {
                sb.append("Pkg=").append(activePkg).append("\n");
            }
            idx++;
            sb.append("[").append(idx).append("] <").append(shortCls).append(">");
            if (!text.isEmpty()) sb.append(" text=\"").append(trimForTree(text)).append("\"");
            if (!desc.isEmpty() && !desc.equals(text)) sb.append(" desc=\"").append(trimForTree(desc)).append("\"");
            if (editable) sb.append(" editable");
            if (clickable) sb.append(" click");
            if (scrollable) sb.append(" scroll");
            if (checked) sb.append(" checked");
            sb.append(" @(").append(cx).append(",").append(cy).append(")\n");

            nodes.add(new UiNode(shortCls, pkg, text, desc, clickable, editable, scrollable, checkable, checked, cx, cy));
        }

        String[] nativeSummary = NativeBridge.extractCompactUiTree(xml, cap);
        String finalPkg = (nativeSummary != null && !nativeSummary[0].isEmpty()) ? nativeSummary[0] : activePkg;
        String finalTree = (nativeSummary != null && !nativeSummary[1].isEmpty()) ? nativeSummary[1] : sb.toString().trim();
        return new DumpResult(finalPkg, finalTree, nodes);
    }

    /** Finds center `[cx, cy]` of the node best matching query by text or content-desc. */
    public static int[] findCenterByTextOrDesc(List<UiNode> nodes, String query) {
        if (nodes == null || nodes.isEmpty() || query == null) return null;
        String q = query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return null;
        UiNode best = null;
        int bestTier = 0;
        for (UiNode n : nodes) {
            String t = n.text.toLowerCase(Locale.ROOT);
            String d = n.desc.toLowerCase(Locale.ROOT);
            boolean exact = t.equals(q) || d.equals(q);
            boolean partial = !exact && (t.contains(q) || d.contains(q));
            if (!exact && !partial) continue;
            int tier = (exact ? 2 : 0) + ((n.clickable || n.editable) ? 3 : 0);
            if (tier > bestTier) {
                bestTier = tier;
                best = n;
                if (tier >= 5) break;
            }
        }
        return best == null ? null : new int[]{best.cx, best.cy};
    }

    private static int findNodeEndHonoringQuotes(String xml, int startIdx) {
        char quote = 0;
        for (int i = startIdx; i < xml.length(); i++) {
            char c = xml.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    /** Finds center `[cx, cy]` of an editable field matching hint (or first editable node). */
    public static int[] findEditableCenter(List<UiNode> nodes, String hint) {
        if (nodes == null || nodes.isEmpty()) return null;
        String q = hint == null ? "" : hint.trim().toLowerCase(Locale.ROOT);
        UiNode firstEditable = null;
        for (UiNode n : nodes) {
            if (!n.editable && !n.cls.toLowerCase(Locale.ROOT).contains("edittext")) continue;
            if (firstEditable == null) firstEditable = n;
            if (!q.isEmpty()) {
                String t = n.text.toLowerCase(Locale.ROOT);
                String d = n.desc.toLowerCase(Locale.ROOT);
                if (t.contains(q) || d.contains(q)) {
                    return new int[]{n.cx, n.cy};
                }
            }
        }
        return firstEditable == null ? null : new int[]{firstEditable.cx, firstEditable.cy};
    }

    private static String unescapeXml(String s) {
        if (s == null || s.isEmpty() || !s.contains("&")) return s == null ? "" : s;
        return s.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'");
    }

    private static String trimForTree(String s) {
        return s.length() > 64 ? s.substring(0, 64) + "..." : s;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return 0;
        }
    }
}
