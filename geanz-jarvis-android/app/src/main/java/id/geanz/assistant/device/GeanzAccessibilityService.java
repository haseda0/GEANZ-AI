package id.geanz.assistant.device;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.annotation.NonNull;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Full-device UI observation & automation engine modeled on DroidRun / Open-AutoGLM.
 */
public class GeanzAccessibilityService extends AccessibilityService {

    private static volatile GeanzAccessibilityService instance;
    private static volatile String lastKnownPackage = "";

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event != null && event.getPackageName() != null) {
            String pkg = event.getPackageName().toString();
            if (!pkg.isEmpty() && !"com.android.systemui".equals(pkg)) {
                lastKnownPackage = pkg;
            }
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    public static GeanzAccessibilityService getInstance() {
        return instance;
    }

    public static boolean isActive(Context ctx) {
        if (instance != null) return true;
        try {
            String enabled = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null || enabled.isEmpty()) return false;
            ComponentName cn = new ComponentName(ctx, GeanzAccessibilityService.class);
            TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
            splitter.setString(enabled);
            while (splitter.hasNext()) {
                if (cn.flattenToString().equalsIgnoreCase(splitter.next())) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public String getActivePackage() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return lastKnownPackage;
        try {
            if (root.getPackageName() != null) {
                return root.getPackageName().toString();
            }
            return lastKnownPackage;
        } finally {
            recycleSafe(root);
        }
    }

    private static void recycleSafe(AccessibilityNodeInfo node) {
        if (node != null) {
            try { node.recycle(); } catch (Throwable ignored) {}
        }
    }

    private static void recycleNodes(List<AccessibilityNodeInfo> list, AccessibilityNodeInfo keep) {
        if (list == null) return;
        for (AccessibilityNodeInfo n : list) {
            if (n != null && n != keep) recycleSafe(n);
        }
    }

    public String dumpUiTreeCompact(int maxChars) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "";
        try {
            String pkg = root.getPackageName() == null ? lastKnownPackage : root.getPackageName().toString();
            StringBuilder sb = new StringBuilder();
            sb.append("Pkg=").append(pkg).append("\n");
            Set<String> seen = new HashSet<>();
            int[] count = {0};
            collectNodes(root, sb, seen, count, 0, Math.max(800, maxChars));
            return sb.toString().trim();
        } finally {
            recycleSafe(root);
        }
    }

    private void collectNodes(
            AccessibilityNodeInfo node,
            StringBuilder sb,
            Set<String> seen,
            int[] count,
            int depth,
            int maxChars
    ) {
        if (node == null || depth > 20 || sb.length() >= maxChars || count[0] >= 115) return;
        try {
            if (node.isPassword()) return;
            Rect rect = new Rect();
            node.getBoundsInScreen(rect);
            boolean visible = rect.width() > 6 && rect.height() > 6 && rect.right > 0 && rect.bottom > 0;

            String txt = node.getText() == null ? "" : node.getText().toString().replace('\n', ' ').trim();
            String desc = node.getContentDescription() == null ? "" : node.getContentDescription().toString().replace('\n', ' ').trim();
            String resId = node.getViewIdResourceName() == null ? "" : node.getViewIdResourceName();
            String shortId = resId.contains("/") ? resId.substring(resId.indexOf('/') + 1) : resId;
            String cls = node.getClassName() == null ? "View" : node.getClassName().toString();
            String shortCls = cls.contains(".") ? cls.substring(cls.lastIndexOf('.') + 1) : cls;
            int children = node.getChildCount();
            // ColorOS/Realme Recents ListView keeps desc="Tidak ada tugas terbaru" even when task cards exist!
            String lowDesc = desc.toLowerCase(Locale.ROOT);
            if (children > 0 && (lowDesc.contains("tidak ada tugas") || lowDesc.contains("no recent") || "kosong".equals(lowDesc))) {
                desc = "";
            }
            boolean interesting = node.isClickable() || node.isEditable() || node.isCheckable() || !txt.isEmpty() || !desc.isEmpty();

            if (visible && interesting) {
                int cx = rect.centerX();
                int cy = rect.centerY();
                String sig = shortCls + "|" + shortId + "|" + txt + "|" + desc + "|" + cx + "," + cy;
                if (!seen.contains(sig)) {
                    seen.add(sig);
                    count[0]++;
                    sb.append("[").append(count[0]).append("] <").append(shortCls).append(">");
                    if (!shortId.isEmpty() && (node.isClickable() || shortId.contains("clear") || shortId.contains("overview"))) {
                        sb.append(" id=\"").append(trimForTree(shortId)).append("\"");
                    }
                    if (!txt.isEmpty()) sb.append(" text=\"").append(trimForTree(txt)).append("\"");
                    if (!desc.isEmpty() && !desc.equals(txt)) sb.append(" desc=\"").append(trimForTree(desc)).append("\"");
                    if (node.isEditable()) sb.append(" editable");
                    if (node.isClickable()) sb.append(" click");
                    if (node.isScrollable()) sb.append(" scroll");
                    if (node.isChecked()) sb.append(" checked");
                    sb.append(" @(").append(cx).append(",").append(cy).append(")\n");
                }
            }
            for (int i = 0; i < children; i++) {
                AccessibilityNodeInfo ch = node.getChild(i);
                if (ch != null) {
                    try {
                        collectNodes(ch, sb, seen, count, depth + 1, maxChars);
                    } finally {
                        ch.recycle();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String trimForTree(String s) {
        return s.length() > 64 ? s.substring(0, 64) + "..." : s;
    }

    public boolean tapAt(int x, int y) {
        if (x < 0 || y < 0) return false;
        Path path = new Path();
        path.moveTo(x, y);
        return dispatchStroke(path, 45, 1400);
    }

    public boolean longPressAt(int x, int y) {
        return holdAt(x, y, 720);
    }

    /** Holds a finger stationary at `(x, y)` for `durationMs` (ideal for fire/ADS/sprint buttons). */
    public boolean holdAt(int x, int y, int durationMs) {
        if (x < 0 || y < 0) return false;
        long hold = Math.max(120L, Math.min(5000L, durationMs));
        Path path = new Path();
        path.moveTo(x, y);
        return dispatchStroke(path, hold, hold + 1800L);
    }

    public boolean swipe(int x1, int y1, int x2, int y2, int durationMs) {
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return false;
        long clamped = Math.max(60L, Math.min(3500L, durationMs));
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        return dispatchStroke(path, clamped, Math.max(2000L, clamped + 1800L));
    }

    /** Human-like cubic/quadratic Bezier camera aim/recoil sweep (non-robotic subtle curve). */
    public boolean curvedAimSwipe(int x1, int y1, int x2, int y2, int durationMs) {
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return false;
        long clamped = Math.max(70L, Math.min(2500L, durationMs));
        Path path = new Path();
        int[] nativePts = id.geanz.assistant.core.NativeBridge.bezierSwipePoints(x1, y1, x2, y2, 8, 0.06f);
        if (nativePts != null && nativePts.length >= 4) {
            path.moveTo(Math.max(0, nativePts[0]), Math.max(0, nativePts[1]));
            for (int i = 2; i + 1 < nativePts.length; i += 2) {
                path.lineTo(Math.max(0, nativePts[i]), Math.max(0, nativePts[i + 1]));
            }
        } else {
            float dx = x2 - x1;
            float dy = y2 - y1;
            float midX = (x1 + x2) * 0.5f;
            float midY = (y1 + y2) * 0.5f;
            float ctrlX = Math.max(0f, midX - dy * 0.06f);
            float ctrlY = Math.max(0f, midY + dx * 0.06f);
            path.moveTo(x1, y1);
            path.quadTo(ctrlX, ctrlY, x2, y2);
        }
        return dispatchStroke(path, clamped, Math.max(2000L, clamped + 1800L));
    }

    /**
     * Dispatches TRUE 2-finger simultaneous multi-touch (e.g., left-thumb joystick move/hold WHILE right-thumb aims or fires).
     */
    public boolean performSimultaneousTouch(
            int x1a, int y1a, int x2a, int y2a, int durA,
            int x1b, int y1b, int x2b, int y2b, int durB, long delayB
    ) {
        if (x1a < 0 || y1a < 0 || x2a < 0 || y2a < 0 || x1b < 0 || y1b < 0 || x2b < 0 || y2b < 0) {
            return false;
        }
        long clampedDurA = Math.max(80L, Math.min(4500L, durA));
        long clampedDurB = Math.max(55L, Math.min(4500L, durB));
        long clampedDelayB = Math.max(0L, Math.min(600L, delayB));

        Path pathA = new Path();
        pathA.moveTo(x1a, y1a);
        if (Math.abs(x2a - x1a) > 2 || Math.abs(y2a - y1a) > 2) {
            pathA.lineTo(x2a, y2a);
        }

        Path pathB = new Path();
        pathB.moveTo(x1b, y1b);
        if (Math.abs(x2b - x1b) > 2 || Math.abs(y2b - y1b) > 2) {
            float midX = (x1b + x2b) * 0.5f;
            float midY = (y1b + y2b) * 0.5f;
            float ctrlX = Math.max(0f, midX - (y2b - y1b) * 0.05f);
            float ctrlY = Math.max(0f, midY + (x2b - x1b) * 0.05f);
            pathB.quadTo(ctrlX, ctrlY, x2b, y2b);
        }

        GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(pathA, 0L, clampedDurA))
                .addStroke(new GestureDescription.StrokeDescription(pathB, clampedDelayB, clampedDurB))
                .build();
        CompletableFuture<Boolean> fut = new CompletableFuture<>();
        boolean dispatched = dispatchGesture(gd, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription gestureDescription) { fut.complete(true); }
            @Override public void onCancelled(GestureDescription gestureDescription) { fut.complete(false); }
        }, null);
        if (!dispatched) return false;
        try {
            long waitMs = Math.max(clampedDurA, clampedDelayB + clampedDurB) + 2200L;
            return Boolean.TRUE.equals(fut.get(waitMs, TimeUnit.MILLISECONDS));
        } catch (Throwable e) {
            return false;
        }
    }

    /** Glides smoothly from `(x1, y1)` to `(x2, y2)` and optionally keeps the touch held at destination. */
    public boolean smoothDragAndHold(int x1, int y1, int x2, int y2, int moveMs, int holdMs) {
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return false;
        long moveDur = Math.max(80L, Math.min(2500L, moveMs));
        long holdDur = Math.max(0L, Math.min(4500L, holdMs));
        if (holdDur <= 0L) {
            return swipe(x1, y1, x2, y2, (int) moveDur);
        }
        Path movePath = new Path();
        movePath.moveTo(x1, y1);
        movePath.lineTo(x2, y2);
        Path holdPath = new Path();
        holdPath.moveTo(x2, y2);

        GestureDescription.StrokeDescription firstStroke =
                new GestureDescription.StrokeDescription(movePath, 0, moveDur, true);
        GestureDescription firstGd = new GestureDescription.Builder()
                .addStroke(firstStroke)
                .build();
        CompletableFuture<Boolean> fut = new CompletableFuture<>();
        boolean dispatched = dispatchGesture(firstGd, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                try {
                    GestureDescription.StrokeDescription cont =
                            firstStroke.continueStroke(holdPath, 0, holdDur, false);
                    GestureDescription secondGd = new GestureDescription.Builder()
                            .addStroke(cont)
                            .build();
                    boolean secondOk = dispatchGesture(secondGd, new GestureResultCallback() {
                        @Override
                        public void onCompleted(GestureDescription gd2) {
                            fut.complete(true);
                        }

                        @Override
                        public void onCancelled(GestureDescription gd2) {
                            fut.complete(false);
                        }
                    }, null);
                    if (!secondOk) fut.complete(false);
                } catch (Throwable e) {
                    fut.complete(false);
                }
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                fut.complete(false);
            }
        }, null);
        if (!dispatched) return false;
        try {
            return Boolean.TRUE.equals(fut.get(moveDur + holdDur + 2500L, TimeUnit.MILLISECONDS));
        } catch (Throwable e) {
            return false;
        }
    }

    /** Executes rapid repeated taps at `(x, y)` (e.g., burst shots or rapid item confirmation). */
    public boolean multiTap(int x, int y, int count, int intervalMs) {
        if (x < 0 || y < 0) return false;
        int n = Math.max(1, Math.min(12, count));
        int gap = Math.max(30, Math.min(400, intervalMs));
        boolean anyOk = false;
        for (int i = 0; i < n; i++) {
            if (tapAt(x, y)) anyOk = true;
            if (i + 1 < n) {
                try { Thread.sleep(gap); } catch (InterruptedException ignored) { break; }
            }
        }
        return anyOk;
    }

    public int[] getLiveDisplaySize() {
        try {
            DisplayManager dmSvc = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display disp = dmSvc != null ? dmSvc.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (disp != null) {
                DisplayMetrics realDm = new DisplayMetrics();
                disp.getRealMetrics(realDm);
                if (realDm.widthPixels > 0 && realDm.heightPixels > 0) {
                    return new int[]{realDm.widthPixels, realDm.heightPixels};
                }
            }
        } catch (Throwable ignored) {
        }
        DisplayMetrics dm = getResources().getDisplayMetrics();
        return new int[]{Math.max(480, dm.widthPixels), Math.max(480, dm.heightPixels)};
    }

    private boolean dispatchStroke(Path path, long durationMs, long timeoutMs) {
        GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();
        CompletableFuture<Boolean> fut = new CompletableFuture<>();
        boolean dispatched = dispatchGesture(gd, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription gestureDescription) { fut.complete(true); }
            @Override public void onCancelled(GestureDescription gestureDescription) { fut.complete(false); }
        }, null);
        if (!dispatched) return false;
        try {
            return Boolean.TRUE.equals(fut.get(timeoutMs, TimeUnit.MILLISECONDS));
        } catch (Throwable e) {
            return false;
        }
    }

    public boolean scroll(String direction) {
        int[] sz = getLiveDisplaySize();
        int w = sz[0];
        int h = sz[1];
        int cx = w / 2;
        int cy = h / 2;
        String d = (direction == null ? "down" : direction.trim().toLowerCase(Locale.ROOT));
        switch (d) {
            case "up":
                return swipe(cx, Math.round(h * 0.28f), cx, Math.round(h * 0.78f), 320);
            case "left":
                return swipe(Math.round(w * 0.20f), cy, Math.round(w * 0.85f), cy, 280);
            case "right":
                return swipe(Math.round(w * 0.85f), cy, Math.round(w * 0.20f), cy, 280);
            case "down":
            default:
                return swipe(cx, Math.round(h * 0.76f), cx, Math.round(h * 0.26f), 320);
        }
    }

    public boolean clickFirstMatching(String... queries) {
        return clickFirstMatchingFiltered(false, queries);
    }

    public static final class RecentsTaskCard {
        public final String title;
        public final Rect bounds;

        public RecentsTaskCard(String title, Rect bounds) {
            this.title = title == null ? "" : title.trim();
            this.bounds = bounds == null ? new Rect() : new Rect(bounds);
        }
    }

    public static final class RecentsSnapshot {
        public final boolean inRecents;
        public final boolean hasClearAllButton;
        public final List<RecentsTaskCard> cards;

        public RecentsSnapshot(boolean inRecents, boolean hasClearAllButton, List<RecentsTaskCard> cards) {
            this.inRecents = inRecents;
            this.hasClearAllButton = hasClearAllButton;
            this.cards = cards == null ? Collections.emptyList() : cards;
        }
    }

    /** Inspects live Recents UI directly so Recent Apps cards & Clear All button are counted accurately without LLM guesswork. */
    public RecentsSnapshot inspectRecentsSnapshot() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return new RecentsSnapshot(false, false, Collections.emptyList());
        try {
            String pkg = root.getPackageName() == null ? "" : root.getPackageName().toString().toLowerCase(Locale.ROOT);
            int[] sz = getLiveDisplaySize();
            boolean looksRecentsPkg = pkg.contains("launcher") || pkg.contains("recents") || pkg.contains("systemui");
            boolean[] foundOverviewOrClear = {false, false}; // [0]=overviewOrClearMarker, [1]=hasClearBtn
            List<RecentsTaskCard> cards = new ArrayList<>();
            collectRecentsInfo(root, sz[0], sz[1], 0, foundOverviewOrClear, cards);
            boolean inRecents = foundOverviewOrClear[0] || (looksRecentsPkg && !cards.isEmpty());
            return new RecentsSnapshot(inRecents, foundOverviewOrClear[1], cards);
        } finally {
            recycleSafe(root);
        }
    }

    private void collectRecentsInfo(
            AccessibilityNodeInfo node,
            int screenW,
            int screenH,
            int depth,
            boolean[] markers,
            List<RecentsTaskCard> cards
    ) {
        if (node == null || depth > 14) return;
        String resId = node.getViewIdResourceName() == null ? "" : node.getViewIdResourceName().toLowerCase(Locale.ROOT);
        String txt = node.getText() == null ? "" : node.getText().toString().trim();
        String desc = node.getContentDescription() == null ? "" : node.getContentDescription().toString().trim();
        String lowRes = resId;
        String lowCombined = (txt + " " + desc).toLowerCase(Locale.ROOT);

        if (lowRes.endsWith("overview_panel") || lowRes.endsWith("recents_view")
                || lowRes.endsWith("oplus_clear_all_panel") || lowRes.endsWith("btn_clear")
                || lowRes.endsWith("clear_all") || lowCombined.contains("tugas terbaru")) {
            markers[0] = true;
        }
        if (node.isEnabled() && (lowRes.endsWith(":id/btn_clear")
                || lowRes.endsWith(":id/clear_all")
                || lowRes.endsWith(":id/clear_all_button")
                || (node.isClickable() && (lowCombined.contains("tutup semua")
                || lowCombined.contains("hapus semua")
                || lowCombined.contains("clear all")
                || lowCombined.contains("close all")
                || "tutup".equalsIgnoreCase(txt)
                || "bersihkan".equalsIgnoreCase(txt))))) {
            markers[1] = true;
        }

        if (lowRes.endsWith("overview_panel") || lowRes.endsWith("recents_view")) {
            int cc = node.getChildCount();
            for (int i = 0; i < cc; i++) {
                AccessibilityNodeInfo ch = node.getChild(i);
                if (ch == null) continue;
                try {
                    Rect r = new Rect();
                    ch.getBoundsInScreen(r);
                    if (r.height() >= Math.round(screenH * 0.25f)
                            && r.width() >= Math.round(screenW * 0.14f)
                            && r.centerY() < Math.round(screenH * 0.78f)) {
                        String title = extractRecentsCardTitle(ch, 0);
                        if (title.isEmpty()) title = "Aplikasi";
                        cards.add(new RecentsTaskCard(title, r));
                    }
                } finally {
                    recycleSafe(ch);
                }
            }
            return;
        }

        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo ch = node.getChild(i);
            if (ch != null) {
                try {
                    collectRecentsInfo(ch, screenW, screenH, depth + 1, markers, cards);
                } finally {
                    recycleSafe(ch);
                }
            }
        }
    }

    private String extractRecentsCardTitle(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 5) return "";
        String d = node.getContentDescription() == null ? "" : node.getContentDescription().toString().trim();
        if (!d.isEmpty() && !d.equalsIgnoreCase("Lengkapnya") && !d.equalsIgnoreCase("More")) return d;
        String t = node.getText() == null ? "" : node.getText().toString().trim();
        if (!t.isEmpty()) return t;
        int c = node.getChildCount();
        for (int i = 0; i < c; i++) {
            AccessibilityNodeInfo ch = node.getChild(i);
            if (ch == null) continue;
            try {
                String found = extractRecentsCardTitle(ch, depth + 1);
                if (!found.isEmpty()) return found;
            } finally {
                recycleSafe(ch);
            }
        }
        return "";
    }

    /** Clicks the actual Recents Clear-All / Tutup button (by resource ID first, then exact clickable button text). */
    public boolean clickRecentsClearAllButton() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        try {
            List<AccessibilityNodeInfo> idMatches = new ArrayList<>();
            findByResourceIdSuffix(root, new String[]{":id/btn_clear", ":id/clear_all", ":id/clear_all_button", ":id/button_clear_all"}, idMatches, 0);
            try {
                for (AccessibilityNodeInfo n : idMatches) {
                    if (!n.isEnabled()) continue;
                    if (n.isClickable() && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                    Rect r = new Rect();
                    n.getBoundsInScreen(r);
                    if (r.width() > 6 && r.height() > 6 && tapAt(r.centerX(), r.centerY())) return true;
                }
            } finally {
                recycleNodes(idMatches, root);
            }
        } finally {
            recycleSafe(root);
        }
        return clickFirstButtonMatching("tutup semua", "hapus semua", "clear all", "close all", "bersihkan", "tutup");
    }

    private void findByResourceIdSuffix(AccessibilityNodeInfo node, String[] suffixes, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 14 || out.size() >= 6) return;
        String resId = node.getViewIdResourceName() == null ? "" : node.getViewIdResourceName().toLowerCase(Locale.ROOT);
        for (String suf : suffixes) {
            if (resId.endsWith(suf)) {
                out.add(node);
                return;
            }
        }
        int cc = node.getChildCount();
        for (int i = 0; i < cc; i++) {
            AccessibilityNodeInfo ch = node.getChild(i);
            if (ch == null) continue;
            int before = out.size();
            findByResourceIdSuffix(ch, suffixes, out, depth + 1);
            if (out.size() == before || !out.contains(ch)) {
                recycleSafe(ch);
            }
        }
    }

    /** Clicks a Cache Clear control cleanly while strictly skipping any Clear Data / Uninstall node. */
    public boolean clickClearCacheSafeButton() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        try {
            String[] targets = {"hapus cache", "clear cache", "bersihkan cache"};
            for (String t : targets) {
                List<AccessibilityNodeInfo> candidates = new ArrayList<>();
                findMatchingNodes(root, t, candidates, 0);
                try {
                    for (AccessibilityNodeInfo n : candidates) {
                        if (n.isEditable() || !n.isEnabled()) continue;
                        String txt = (n.getText() == null ? "" : n.getText().toString()).toLowerCase(Locale.ROOT);
                        String desc = (n.getContentDescription() == null ? "" : n.getContentDescription().toString()).toLowerCase(Locale.ROOT);
                        String combined = (txt + " " + desc).trim();
                        if (!combined.contains("cache")) continue;
                        if (combined.contains("data") || combined.contains("semua") || combined.contains("all")
                                || combined.contains("uninstal") || combined.contains("kelola")) {
                            continue;
                        }
                        AccessibilityNodeInfo clickTarget = findClickableAncestorOrSelf(n);
                        if (clickTarget != null) {
                            boolean clicked = !clickTarget.isEditable() && clickTarget.isEnabled()
                                    && clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                            if (clickTarget != n && clickTarget != root) recycleSafe(clickTarget);
                            if (clicked) return true;
                        }
                        Rect r = new Rect();
                        n.getBoundsInScreen(r);
                        if (r.width() > 4 && r.height() > 4 && tapAt(r.centerX(), r.centerY())) {
                            return true;
                        }
                    }
                } finally {
                    recycleNodes(candidates, root);
                }
            }
            return false;
        } finally {
            recycleSafe(root);
        }
    }

    /** Clicks first matching non-editable button/label (avoids tapping back into an EditText search box). */
    public boolean clickFirstButtonMatching(String... queries) {
        return clickFirstMatchingFiltered(true, queries);
    }

    public boolean performImeEnter() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root != null) {
                try {
                    AccessibilityNodeInfo focused = findEditableNode(root, "", 0);
                    if (focused != null) {
                        try {
                            if (focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) {
                                return true;
                            }
                        } finally {
                            if (focused != root) recycleSafe(focused);
                        }
                    }
                } finally {
                    recycleSafe(root);
                }
            }
        }
        return false;
    }

    private boolean clickFirstMatchingFiltered(boolean skipEditable, String... queries) {
        if (queries == null) return false;
        for (String q : queries) {
            if (q != null && !q.trim().isEmpty() && clickByTextOrDescFiltered(q, skipEditable)) {
                return true;
            }
        }
        return false;
    }

    public boolean clickByTextOrDesc(String query) {
        return clickByTextOrDescFiltered(query, false);
    }

    private boolean clickByTextOrDescFiltered(String query, boolean skipEditable) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || query == null || query.trim().isEmpty()) {
            recycleSafe(root);
            return false;
        }
        try {
            String q = query.trim().toLowerCase(Locale.ROOT);
            List<AccessibilityNodeInfo> candidates = new ArrayList<>();
            findMatchingNodes(root, q, candidates, 0);
            try {
                for (AccessibilityNodeInfo n : candidates) {
                    if (skipEditable && n.isEditable()) continue;
                    AccessibilityNodeInfo clickTarget = findClickableAncestorOrSelf(n);
                    if (clickTarget != null) {
                        boolean ok = (!skipEditable || !clickTarget.isEditable())
                                && clickTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                        if (clickTarget != n && clickTarget != root) recycleSafe(clickTarget);
                        if (ok) return true;
                    }
                    if (!skipEditable) {
                        Rect r = new Rect();
                        n.getBoundsInScreen(r);
                        if (r.width() > 4 && r.height() > 4 && tapAt(r.centerX(), r.centerY())) {
                            return true;
                        }
                    }
                }
            } finally {
                recycleNodes(candidates, root);
            }
            return false;
        } finally {
            recycleSafe(root);
        }
    }

    private void findMatchingNodes(AccessibilityNodeInfo node, String lowQuery, List<AccessibilityNodeInfo> out, int depth) {
        if (node == null || depth > 20 || out.size() >= 12) return;
        String txt = node.getText() == null ? "" : node.getText().toString().toLowerCase(Locale.ROOT);
        String desc = node.getContentDescription() == null ? "" : node.getContentDescription().toString().toLowerCase(Locale.ROOT);
        boolean matched = txt.equals(lowQuery) || desc.equals(lowQuery) || txt.contains(lowQuery) || desc.contains(lowQuery);
        if (matched) {
            if (txt.equals(lowQuery) || desc.equals(lowQuery)) {
                out.add(0, node);
            } else {
                out.add(node);
            }
        }
        int c = node.getChildCount();
        for (int i = 0; i < c; i++) {
            AccessibilityNodeInfo ch = node.getChild(i);
            if (ch == null) continue;
            int sizeBefore = out.size();
            findMatchingNodes(ch, lowQuery, out, depth + 1);
            if (out.size() == sizeBefore || !out.contains(ch)) {
                recycleSafe(ch);
            }
        }
    }

    private AccessibilityNodeInfo findClickableAncestorOrSelf(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        for (int i = 0; i < 6 && cur != null; i++) {
            if (cur.isClickable()) return cur;
            AccessibilityNodeInfo next = cur.getParent();
            if (cur != node) recycleSafe(cur);
            cur = next;
        }
        if (cur != node) recycleSafe(cur);
        return null;
    }

    public boolean typeText(String targetHint, String text) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || text == null) {
            recycleSafe(root);
            return false;
        }
        AccessibilityNodeInfo target = null;
        try {
            target = findEditableNode(root, targetHint == null ? "" : targetHint.trim().toLowerCase(Locale.ROOT), 0);
            if (target == null) return false;
            Rect r = new Rect();
            target.getBoundsInScreen(r);
            if (!target.isFocused() && r.width() > 4 && r.height() > 4) {
                tapAt(r.centerX(), r.centerY());
                try { Thread.sleep(160); } catch (InterruptedException ignored) {}
            }
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return true;
            }
            ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cb != null) {
                cb.setPrimaryClip(ClipData.newPlainText("GEANZ", text));
                return target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
            }
            return false;
        } finally {
            if (target != root) recycleSafe(target);
            recycleSafe(root);
        }
    }

    private AccessibilityNodeInfo findEditableNode(AccessibilityNodeInfo node, String lowHint, int depth) {
        if (node == null || depth > 20) return null;
        if (node.isEditable()) {
            if (lowHint.isEmpty()) {
                if (node.isFocused()) return node;
            } else {
                String txt = node.getText() == null ? "" : node.getText().toString().toLowerCase(Locale.ROOT);
                String desc = node.getContentDescription() == null ? "" : node.getContentDescription().toString().toLowerCase(Locale.ROOT);
                String hint = (Build.VERSION.SDK_INT >= 26 && node.getHintText() != null)
                        ? node.getHintText().toString().toLowerCase(Locale.ROOT) : "";
                if (txt.contains(lowHint) || desc.contains(lowHint) || hint.contains(lowHint)) return node;
            }
        }
        AccessibilityNodeInfo firstEditable = null;
        int c = node.getChildCount();
        for (int i = 0; i < c; i++) {
            AccessibilityNodeInfo ch = node.getChild(i);
            if (ch == null) continue;
            AccessibilityNodeInfo found = findEditableNode(ch, lowHint, depth + 1);
            if (found != ch) recycleSafe(ch);
            if (found != null) {
                if (!lowHint.isEmpty() || found.isFocused()) {
                    recycleSafe(firstEditable);
                    return found;
                }
                if (firstEditable == null) {
                    firstEditable = found;
                } else {
                    recycleSafe(found);
                }
            }
        }
        if (lowHint.isEmpty() && node.isEditable()) {
            recycleSafe(firstEditable);
            return node;
        }
        return lowHint.isEmpty() ? firstEditable : null;
    }

    public boolean performGlobalNav(String action) {
        if (action == null) return false;
        switch (action.trim().toLowerCase(Locale.ROOT)) {
            case "back": return performGlobalAction(GLOBAL_ACTION_BACK);
            case "home": return performGlobalAction(GLOBAL_ACTION_HOME);
            case "recents": return performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications": return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            case "quick_settings": return performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS);
            case "lock":
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    return performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
                }
                return false;
            case "power": return performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
            default: return false;
        }
    }

    public String captureScreenJpegBase64() {
        return captureScreenJpegBase64(1080, 76);
    }

    public String captureScreenJpegBase64(int maxDim, int quality) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "";
        final int targetMax = Math.max(480, Math.min(1440, maxDim));
        final int targetQuality = Math.max(45, Math.min(95, quality));
        CompletableFuture<String> fut = new CompletableFuture<>();
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override
                public void onSuccess(@NonNull ScreenshotResult screenshot) {
                    HardwareBuffer hb = null;
                    Bitmap hwBmp = null;
                    Bitmap swBmp = null;
                    Bitmap scaled = null;
                    try {
                        hb = screenshot.getHardwareBuffer();
                        hwBmp = Bitmap.wrapHardwareBuffer(hb, screenshot.getColorSpace());
                        if (hwBmp == null) {
                            fut.complete("");
                            return;
                        }
                        swBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false);
                        scaled = swBmp;
                        if (swBmp.getWidth() > targetMax || swBmp.getHeight() > targetMax) {
                            float r = Math.min((float) targetMax / swBmp.getWidth(), (float) targetMax / swBmp.getHeight());
                            scaled = Bitmap.createScaledBitmap(swBmp,
                                    Math.max(1, Math.round(swBmp.getWidth() * r)),
                                    Math.max(1, Math.round(swBmp.getHeight() * r)), true);
                        }
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        scaled.compress(Bitmap.CompressFormat.JPEG, targetQuality, bos);
                        fut.complete(Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP));
                    } catch (Throwable e) {
                        fut.complete("");
                    } finally {
                        if (scaled != null && scaled != swBmp) scaled.recycle();
                        if (swBmp != null) swBmp.recycle();
                        if (hwBmp != null) hwBmp.recycle();
                        if (hb != null) hb.close();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    fut.complete("");
                }
            });
            return fut.get(3500, TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            return "";
        }
    }

    /** Captures tiny scaled ARGB pixel grid directly via A11y screenshot with ZERO JPEG/Base64 conversion. */
    public int[] captureLocalPixelGrid(int dstW, int dstH) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        int targetW = Math.max(16, dstW);
        int targetH = Math.max(16, dstH);
        CompletableFuture<int[]> fut = new CompletableFuture<>();
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override
                public void onSuccess(@NonNull ScreenshotResult screenshot) {
                    HardwareBuffer hb = null;
                    Bitmap hwBmp = null;
                    Bitmap swBmp = null;
                    Bitmap tiny = null;
                    try {
                        hb = screenshot.getHardwareBuffer();
                        hwBmp = Bitmap.wrapHardwareBuffer(hb, screenshot.getColorSpace());
                        if (hwBmp == null) {
                            fut.complete(null);
                            return;
                        }
                        swBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false);
                        tiny = Bitmap.createScaledBitmap(swBmp, targetW, targetH, false);
                        int[] px = new int[targetW * targetH];
                        tiny.getPixels(px, 0, targetW, 0, 0, targetW, targetH);
                        fut.complete(px);
                    } catch (Throwable e) {
                        fut.complete(null);
                    } finally {
                        if (tiny != null && tiny != swBmp) tiny.recycle();
                        if (swBmp != null) swBmp.recycle();
                        if (hwBmp != null) hwBmp.recycle();
                        if (hb != null) hb.close();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    fut.complete(null);
                }
            });
            return fut.get(2200, TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            return null;
        }
    }
}
