package id.geanz.assistant.core;

import java.util.Locale;

/**
 * Pure-JVM on-device RGB bitmap grid analyzer for FPS/MOBA gameplay frames.
 * Computes rock/wall obstacle blocking, hostile crimson marker centroids, and lighting in <10ms
 * without extra cloud LLM calls, preventing bot freezes between Vision planning turns.
 */
public final class GameVisionAnalyzer {

    private GameVisionAnalyzer() {}

    public static final int SMALL_GRID_W = 8;
    public static final int SMALL_GRID_H = 5;

    public static final class FrameInsight {
        public final boolean darkSplash;
        public final boolean wallBlocked;
        public final boolean hasEnemySignal;
        public final int enemyRx;
        public final int enemyRy;
        public final int redPixelCount;
        public final int centerContrast;
        public final int recommendedTurn; // -1 = left, 1 = right, 0 = forward/none
        public final boolean looksLike3dFps;
        public final boolean hasDeployButton;
        public final int[] smallLumaGrid;

        public FrameInsight(
                boolean darkSplash,
                boolean wallBlocked,
                boolean hasEnemySignal,
                int enemyRx,
                int enemyRy,
                int redPixelCount,
                int centerContrast,
                int recommendedTurn
        ) {
            this(darkSplash, wallBlocked, hasEnemySignal, enemyRx, enemyRy,
                    redPixelCount, centerContrast, recommendedTurn, false, false, null);
        }

        public FrameInsight(
                boolean darkSplash,
                boolean wallBlocked,
                boolean hasEnemySignal,
                int enemyRx,
                int enemyRy,
                int redPixelCount,
                int centerContrast,
                int recommendedTurn,
                boolean looksLike3dFps,
                boolean hasDeployButton,
                int[] smallLumaGrid
        ) {
            this.darkSplash = darkSplash;
            this.wallBlocked = wallBlocked;
            this.hasEnemySignal = hasEnemySignal;
            this.enemyRx = enemyRx;
            this.enemyRy = enemyRy;
            this.redPixelCount = redPixelCount;
            this.centerContrast = centerContrast;
            this.recommendedTurn = recommendedTurn;
            this.looksLike3dFps = looksLike3dFps;
            this.hasDeployButton = hasDeployButton;
            this.smallLumaGrid = smallLumaGrid;
        }

        public String toPromptHint() {
            if (darkSplash) {
                return "[LAYAR MEMUAT/GELAP] Game masih loading — tunggu sebentar sebelum mengetuk.";
            }
            StringBuilder sb = new StringBuilder("[RADAR VISUAL LOKAL]");
            if (hasDeployButton) {
                sb.append(" Terdeteksi tombol DEPLOY / MULAI aktif di kanan bawah (rx=840, ry=900)!");
            }
            if (hasEnemySignal) {
                sb.append(" Terdeteksi penanda merah/musuh di sekitar rx=").append(enemyRx)
                        .append(", ry=").append(enemyRy).append(" — bidik & tembak (`curved_aim` + `move_fire`/`strafe_fire`)!");
            }
            if (wallBlocked) {
                String dir = recommendedTurn < 0 ? "kiri" : "kanan";
                sb.append(" Pandangan depan tertutup tembok/tebing (kontras=").append(centerContrast)
                        .append(") — putar kamera tajam ke ").append(dir)
                        .append(" dengan `move_aim` sebelum maju!");
            }
            return sb.length() > "[RADAR VISUAL LOKAL]".length() ? sb.toString() : "";
        }
    }

    /** Analyzes an ARGB pixel buffer `w x h` of an active game screenshot. */
    public static FrameInsight analyzeArgbGrid(int[] pixels, int w, int h) {
        if (pixels == null || w <= 4 || h <= 4 || pixels.length < w * h) {
            return new FrameInsight(false, false, false, -1, -1, 0, 50, 0);
        }
        int expectedGrid = SMALL_GRID_W * SMALL_GRID_H;
        int[] packed = NativeBridge.analyzeArgbGrid(pixels, w, h);
        if (packed != null && packed.length == 10 + expectedGrid) {
            int[] smallGrid = new int[expectedGrid];
            System.arraycopy(packed, 10, smallGrid, 0, expectedGrid);
            return new FrameInsight(
                    packed[0] != 0,
                    packed[1] != 0,
                    packed[2] != 0,
                    packed[3],
                    packed[4],
                    packed[5],
                    packed[6],
                    packed[7],
                    packed[8] != 0,
                    packed[9] != 0,
                    smallGrid
            );
        }

        long totalLuma = 0L;
        int totalCount = 0;

        long leftDiffSum = 0L;
        int leftSamples = 0;
        long centerDiffSum = 0L;
        int centerSamples = 0;
        long rightDiffSum = 0L;
        int rightSamples = 0;

        long redXSum = 0L;
        long redYSum = 0L;
        int redCount = 0;

        long upperLumaSum = 0L;
        int upperSamples = 0;
        long lowerLumaSum = 0L;
        int lowerSamples = 0;
        int deployButtonPixels = 0;

        int gridSize = SMALL_GRID_W * SMALL_GRID_H;
        long[] cellSum = new long[gridSize];
        int[] cellCnt = new int[gridSize];

        // Scan inner combat band (excludes minimap top-left, killfeed far-left, and bottom HUD gun icons)
        for (int y = 0; y < h; y++) {
            int ry = (y * 1000) / h;
            int gy = Math.min(SMALL_GRID_H - 1, (y * SMALL_GRID_H) / h);
            for (int x = 0; x < w; x++) {
                int argb = pixels[y * w + x];
                int r = (argb >> 16) & 0xFF;
                int g = (argb >> 8) & 0xFF;
                int b = argb & 0xFF;
                int luma = (r * 3 + g * 6 + b) / 10;
                totalLuma += luma;
                totalCount++;

                int gx = Math.min(SMALL_GRID_W - 1, (x * SMALL_GRID_W) / w);
                int gIdx = gy * SMALL_GRID_W + gx;
                cellSum[gIdx] += luma;
                cellCnt[gIdx]++;

                int rx = (x * 1000) / w;

                if (ry >= 150 && ry <= 340) {
                    upperLumaSum += luma;
                    upperSamples++;
                } else if (ry >= 670 && ry <= 860 && rx >= 240 && rx <= 760) {
                    lowerLumaSum += luma;
                    lowerSamples++;
                }

                // Bottom-right teal/green/amber DEPLOY / MULAI button detector
                if (rx >= 745 && rx <= 925 && ry >= 835 && ry <= 945) {
                    boolean tealOrGreen = g >= 155 && (g - r) >= 20 && b >= 85;
                    boolean warmAmber = r >= 195 && g >= 120 && (r - b) >= 80;
                    if (tealOrGreen || warmAmber) {
                        deployButtonPixels++;
                    }
                }

                // Edge contrast calculation in middle horizon band (ry=280..650)
                if (ry >= 280 && ry <= 650 && x + 1 < w) {
                    int nArgb = pixels[y * w + x + 1];
                    int nr = (nArgb >> 16) & 0xFF;
                    int ng = (nArgb >> 8) & 0xFF;
                    int nb = nArgb & 0xFF;
                    int nLuma = (nr * 3 + ng * 6 + nb) / 10;
                    int diff = Math.abs(luma - nLuma);
                    if (rx >= 120 && rx < 340) {
                        leftDiffSum += diff;
                        leftSamples++;
                    } else if (rx >= 360 && rx <= 640) {
                        centerDiffSum += diff;
                        centerSamples++;
                    } else if (rx > 660 && rx <= 880) {
                        rightDiffSum += diff;
                        rightSamples++;
                    }
                }

                // Hostile crimson indicator scan (excludes HUD top header & bottom bar & minimap left)
                if (ry >= 210 && ry <= 640 && rx >= 240 && rx <= 780) {
                    if (r >= 180 && (r - g) >= 85 && (r - b) >= 85) {
                        redXSum += rx;
                        redYSum += ry;
                        redCount++;
                    }
                }
            }
        }

        int meanLuma = totalCount > 0 ? (int) (totalLuma / totalCount) : 0;
        boolean darkSplash = meanLuma < 12;

        int leftC = leftSamples > 0 ? (int) (leftDiffSum / leftSamples) : 25;
        int centerC = centerSamples > 0 ? (int) (centerDiffSum / centerSamples) : 25;
        int rightC = rightSamples > 0 ? (int) (rightDiffSum / rightSamples) : 25;

        // Close flat cliff / rock face has low center texture contrast while not pitch-dark loading
        boolean wallBlocked = !darkSplash && centerC <= 7 && Math.max(leftC, rightC) >= centerC + 3;
        int recTurn = wallBlocked ? (leftC >= rightC ? -1 : 1) : 0;

        boolean hasEnemy = !darkSplash && redCount >= 4;
        int ex = hasEnemy ? (int) (redXSum / redCount) : -1;
        int ey = hasEnemy ? (int) (redYSum / redCount) : -1;

        int[] smallGrid = new int[gridSize];
        for (int i = 0; i < gridSize; i++) {
            smallGrid[i] = cellCnt[i] > 0 ? (int) (cellSum[i] / cellCnt[i]) : meanLuma;
        }
        int upperLuma = upperSamples > 0 ? (int) (upperLumaSum / upperSamples) : meanLuma;
        int lowerLuma = lowerSamples > 0 ? (int) (lowerLumaSum / lowerSamples) : meanLuma;
        boolean hasDeployButton = !darkSplash && deployButtonPixels >= Math.max(6, (w * h) / 450);
        boolean skyGroundDepth = upperLuma >= lowerLuma + 16
                && lowerLuma >= 22
                && upperLuma <= 240
                && leftC >= 8
                && rightC >= 8;
        boolean looksLike3dFps = !darkSplash && !hasDeployButton && (wallBlocked || hasEnemy || skyGroundDepth);

        return new FrameInsight(darkSplash, wallBlocked, hasEnemy, ex, ey, redCount, centerC, recTurn,
                looksLike3dFps, hasDeployButton, smallGrid);
    }

    /** Returns percentage (0..100) of coarse grid cells that changed significantly between consecutive frames. */
    public static int computeSmallGridDiffPct(int[] prevGrid, int[] currGrid) {
        if (prevGrid == null || currGrid == null || prevGrid.length == 0 || prevGrid.length != currGrid.length) {
            return -1;
        }
        int nativePct = NativeBridge.computeGridDiffPct(prevGrid, currGrid);
        if (nativePct >= -1) {
            return nativePct;
        }
        int changed = 0;
        for (int i = 0; i < prevGrid.length; i++) {
            if (Math.abs(prevGrid[i] - currGrid[i]) >= 4) {
                changed++;
            }
        }
        return (changed * 100) / prevGrid.length;
    }

    /** True when normalized coordinates sit inside the 3D viewport center (not outer HUD/menu buttons). */
    public static boolean isCenterViewportTap(int rx, int ry) {
        return rx >= 235 && rx <= 735 && ry >= 155 && ry <= 660;
    }

    /** Checks whether a normalized prompt is a direct combat/gameplay request rather than a question. */
    public static boolean isGameCombatCommand(String prompt) {
        if (prompt == null) return false;
        String norm = normalizeStretchedWords(prompt.trim().toLowerCase(Locale.ROOT));
        return norm.contains("serang") || norm.contains("tembak")
                || norm.contains("mainkan") || norm.contains("main mlbb")
                || norm.contains("main mobile legend") || norm.contains("push rank")
                || norm.contains("mode pro") || norm.contains("full kontrol")
                || norm.contains("full control") || norm.contains("menangkan")
                || norm.contains("kalahkan musuh");
    }

    /** Collapses exaggerated repeated trailing/inner letters (`majuuu -> maju`, `serangggg -> serang`). */
    public static String normalizeStretchedWords(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("([a-zA-Z])\\1{2,}", "$1");
    }

    public static final int MOBA_PHASE_LOADING = 0;
    public static final int MOBA_PHASE_LOBBY = 1;
    public static final int MOBA_PHASE_MATCH_FOUND = 2;
    public static final int MOBA_PHASE_DRAFT = 3;
    public static final int MOBA_PHASE_IN_MATCH = 4;
    public static final int MOBA_PHASE_POST_MATCH = 5;
    public static final int MOBA_PHASE_UNKNOWN = 6;

    public static final int MOBA_ACT_WAIT = 0;
    public static final int MOBA_ACT_TAP_ACCEPT = 1;
    public static final int MOBA_ACT_TAP_START = 2;
    public static final int MOBA_ACT_DRAFT_PICK = 3;
    public static final int MOBA_ACT_COMBAT_ATTACK = 4;
    public static final int MOBA_ACT_ADVANCE_LANE = 5;
    public static final int MOBA_ACT_RETREAT_RECALL = 6;
    public static final int MOBA_ACT_POSTMATCH_NEXT = 7;
    public static final int MOBA_ACT_ASK_VLM = 8;

    public static final class MobaInsight {
        public final int phase;
        public final int heroHpPct;
        public final boolean hasEnemyTarget;
        public final int enemyRx;
        public final int enemyRy;
        public final boolean skill1Ready;
        public final boolean skill2Ready;
        public final boolean skill3Ready;
        public final int joyDx;
        public final int joyDy;
        public final int recommendedAction;
        public final int actionRx;
        public final int actionRy;
        public final long dHash;

        public MobaInsight(
                int phase, int heroHpPct, boolean hasEnemyTarget, int enemyRx, int enemyRy,
                boolean skill1Ready, boolean skill2Ready, boolean skill3Ready,
                int joyDx, int joyDy, int recommendedAction, int actionRx, int actionRy, long dHash
        ) {
            this.phase = phase;
            this.heroHpPct = heroHpPct;
            this.hasEnemyTarget = hasEnemyTarget;
            this.enemyRx = enemyRx;
            this.enemyRy = enemyRy;
            this.skill1Ready = skill1Ready;
            this.skill2Ready = skill2Ready;
            this.skill3Ready = skill3Ready;
            this.joyDx = joyDx;
            this.joyDy = joyDy;
            this.recommendedAction = recommendedAction;
            this.actionRx = actionRx;
            this.actionRy = actionRy;
            this.dHash = dHash;
        }
    }

    /** Computes 64-bit difference hash (dHash) via Rust JNI or identical pure-JVM fallback. */
    public static long computeDHash64(int[] pixels, int w, int h) {
        if (pixels == null || w < 9 || h < 8 || pixels.length < w * h) return 0L;
        if (NativeBridge.isAvailable()) {
            return NativeBridge.computeDHash(pixels, w, h);
        }
        int[] luma = new int[72];
        for (int gy = 0; gy < 8; gy++) {
            int sy = Math.min(h - 1, (gy * h) / 8 + (h / 16));
            int row = sy * w;
            for (int gx = 0; gx < 9; gx++) {
                int sx = Math.min(w - 1, (gx * w) / 9 + (w / 18));
                int argb = pixels[row + sx];
                int r = (argb >> 16) & 0xFF;
                int g = (argb >> 8) & 0xFF;
                int b = argb & 0xFF;
                luma[gy * 9 + gx] = (r * 3 + g * 6 + b) / 10;
            }
        }
        long hash = 0L;
        int bit = 0;
        for (int gy = 0; gy < 8; gy++) {
            for (int gx = 0; gx < 8; gx++) {
                if (luma[gy * 9 + gx] > luma[gy * 9 + gx + 1]) {
                    hash |= (1L << bit);
                }
                bit++;
            }
        }
        return hash;
    }

    public static int dHashDiffPct(long a, long b) {
        if (NativeBridge.isAvailable()) {
            int nat = NativeBridge.dHashDiffPct(a, b);
            if (nat >= 0) return nat;
        }
        if (a == b) return 0;
        return (Long.bitCount(a ^ b) * 100) / 64;
    }

    /** High-speed MOBA / Mobile Legends visual state & tactical analyzer (Rust JNI + JVM parity). */
    public static MobaInsight analyzeMobaArgbGrid(int[] pixels, int w, int h) {
        if (pixels == null || w < 16 || h < 16 || pixels.length < w * h) {
            return new MobaInsight(MOBA_PHASE_UNKNOWN, 100, false, -1, -1, false, false, false, 0, 0, MOBA_ACT_ASK_VLM, 500, 500, 0L);
        }
        int[] packed = NativeBridge.analyzeMobaFrame(pixels, w, h);
        if (packed != null && packed.length >= 15) {
            long dh = (((long) packed[14]) << 32) | (packed[13] & 0xFFFFFFFFL);
            return new MobaInsight(
                    packed[0], packed[1], packed[2] != 0, packed[3], packed[4],
                    packed[5] != 0, packed[6] != 0, packed[7] != 0,
                    packed[8], packed[9], packed[10], packed[11], packed[12], dh
            );
        }

        long dhash = computeDHash64(pixels, w, h);
        int expectedLen = w * h;
        long totalLuma = 0L;
        int acceptPx = 0; long acceptRxSum = 0; long acceptRySum = 0;
        int lobbyPx = 0; long lobbyRxSum = 0; long lobbyRySum = 0;
        int hudClusterPx = 0; int attackBtnPx = 0;
        int s1Px = 0; int s2Px = 0; int s3Px = 0;
        int heroGreenPx = 0; int heroRedPx = 0;
        int enemyPx = 0; long enemyRxSum = 0; long enemyRySum = 0;
        int minimapPx = 0;

        for (int y = 0; y < h; y++) {
            int ry = (int) (((long) y * 1000L) / h);
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int rx = (int) (((long) x * 1000L) / w);
                int argb = pixels[row + x];
                int r = (argb >> 16) & 0xFF;
                int g = (argb >> 8) & 0xFF;
                int b = argb & 0xFF;
                totalLuma += (r * 3 + g * 6 + b) / 10;

                if (rx >= 20 && rx <= 210 && ry >= 25 && ry <= 245) {
                    if ((b >= 130 && r <= 120) || (g >= 120 && r <= 110) || (r >= 165 && g >= 130)) minimapPx++;
                }
                if (rx >= 845 && rx <= 945 && ry >= 730 && ry <= 900 && (r >= 130 || g >= 130 || b >= 140)) {
                    attackBtnPx++; hudClusterPx++;
                }
                if (rx >= 710 && rx <= 795 && ry >= 775 && ry <= 885) {
                    if ((Math.abs(r - g) >= 25 || Math.abs(b - r) >= 25 || Math.abs(g - b) >= 25) && (r + g + b) >= 240) {
                        s1Px++; hudClusterPx++;
                    }
                }
                if (rx >= 760 && rx <= 850 && ry >= 625 && ry <= 740) {
                    if ((Math.abs(r - g) >= 25 || Math.abs(b - r) >= 25 || Math.abs(g - b) >= 25) && (r + g + b) >= 240) {
                        s2Px++; hudClusterPx++;
                    }
                }
                if (rx >= 855 && rx <= 945 && ry >= 560 && ry <= 670) {
                    if ((Math.abs(r - g) >= 25 || Math.abs(b - r) >= 25 || Math.abs(g - b) >= 25) && (r + g + b) >= 240) {
                        s3Px++; hudClusterPx++;
                    }
                }
                if (rx >= 420 && rx <= 580 && ry >= 350 && ry <= 465) {
                    if (g >= 155 && (g - r) >= 35 && (g - b) >= 25) heroGreenPx++;
                    else if (r >= 175 && (r - g) >= 65 && (r - b) >= 65) heroRedPx++;
                }
                if (rx >= 180 && rx <= 860 && ry >= 150 && ry <= 740 && r >= 185 && (r - g) >= 85 && (r - b) >= 85) {
                    enemyPx++; enemyRxSum += rx; enemyRySum += ry;
                }
                if (rx >= 410 && rx <= 590 && ry >= 650 && ry <= 790) {
                    boolean cyanReady = b >= 165 && g >= 145 && r <= 120;
                    boolean goldReady = r >= 195 && g >= 145 && b <= 95;
                    if (cyanReady || goldReady) { acceptPx++; acceptRxSum += rx; acceptRySum += ry; }
                }
                if (rx >= 710 && rx <= 930 && ry >= 810 && ry <= 955) {
                    boolean warmGold = r >= 190 && g >= 130 && (r - b) >= 75;
                    boolean azureBtn = b >= 175 && g >= 125 && r <= 115;
                    if (warmGold || azureBtn) { lobbyPx++; lobbyRxSum += rx; lobbyRySum += ry; }
                }
            }
        }
        int meanLuma = (int) (totalLuma / expectedLen);
        if (meanLuma < 12) {
            return new MobaInsight(MOBA_PHASE_LOADING, 100, false, -1, -1, false, false, false, 0, 0, MOBA_ACT_WAIT, 500, 500, dhash);
        }
        int minCluster = Math.max(4, expectedLen / 500);
        int minPill = Math.max(6, expectedLen / 280);
        boolean inMatch = (attackBtnPx >= minCluster && hudClusterPx >= minCluster * 2)
                || (minimapPx >= minCluster * 3 && attackBtnPx >= Math.max(2, minCluster / 2));

        if (!inMatch && acceptPx >= minPill) {
            return new MobaInsight(MOBA_PHASE_MATCH_FOUND, 100, false, -1, -1, false, false, false, 0, 0, MOBA_ACT_TAP_ACCEPT, (int) (acceptRxSum / acceptPx), (int) (acceptRySum / acceptPx), dhash);
        }
        if (!inMatch && lobbyPx >= minPill) {
            return new MobaInsight(MOBA_PHASE_LOBBY, 100, false, -1, -1, false, false, false, 0, 0, MOBA_ACT_TAP_START, (int) (lobbyRxSum / lobbyPx), (int) (lobbyRySum / lobbyPx), dhash);
        }
        if (!inMatch) {
            return new MobaInsight(MOBA_PHASE_UNKNOWN, 100, false, -1, -1, false, false, false, 0, 0, MOBA_ACT_ASK_VLM, 500, 500, dhash);
        }

        boolean hasEnemy = enemyPx >= Math.max(3, expectedLen / 700);
        int ex = hasEnemy ? (int) (enemyRxSum / enemyPx) : -1;
        int ey = hasEnemy ? (int) (enemyRySum / enemyPx) : -1;
        int hpPct = (heroGreenPx + heroRedPx >= 3) ? (heroGreenPx * 100) / (heroGreenPx + heroRedPx) : 100;
        int sMin = Math.max(2, expectedLen / 900);
        boolean s1 = s1Px >= sMin;
        boolean s2 = s2Px >= sMin;
        boolean s3 = s3Px >= sMin;
        int dx;
        int dy;
        int recAct;
        int actRx = 895;
        int actRy = 795;
        if (hpPct <= 28) {
            dx = -85; dy = 55; recAct = MOBA_ACT_RETREAT_RECALL; actRx = 575; actRy = 895;
        } else if (hasEnemy) {
            dx = Math.max(-100, Math.min(100, ((ex - 500) * 100) / 280));
            dy = Math.max(-100, Math.min(100, ((ey - 480) * 100) / 260));
            recAct = MOBA_ACT_COMBAT_ATTACK;
        } else {
            dx = 78; dy = -62; recAct = MOBA_ACT_ADVANCE_LANE;
        }
        return new MobaInsight(MOBA_PHASE_IN_MATCH, hpPct, hasEnemy, ex, ey, s1, s2, s3, dx, dy, recAct, actRx, actRy, dhash);
    }
}
