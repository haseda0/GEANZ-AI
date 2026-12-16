package id.geanz.assistant.core;

import org.junit.Test;

import static org.junit.Assert.*;

public class GameVisionAnalyzerTest {

    @Test
    public void detectsEnemyCrimsonTargetAndCalculatesCentroid() {
        int w = 100;
        int h = 50;
        int[] px = new int[w * h];
        // Neutral sky/ground texture with varied contrast so not treated as wall/dark
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v = ((x + y) % 2 == 0) ? 130 : 95;
                px[y * w + x] = (0xFF << 24) | (v << 16) | (v << 8) | v;
            }
        }
        // Place bright crimson enemy chevron around rx=600, ry=420 (x=60..63, y=20..21)
        for (int y = 20; y <= 21; y++) {
            for (int x = 60; x <= 63; x++) {
                px[y * w + x] = (0xFF << 24) | (235 << 16) | (35 << 8) | 35;
            }
        }

        GameVisionAnalyzer.FrameInsight insight = GameVisionAnalyzer.analyzeArgbGrid(px, w, h);
        assertFalse(insight.darkSplash);
        assertTrue(insight.hasEnemySignal);
        assertTrue("Enemy rx expected ~600..630, got " + insight.enemyRx, insight.enemyRx >= 590 && insight.enemyRx <= 640);
        assertTrue("Enemy ry expected ~400..440, got " + insight.enemyRy, insight.enemyRy >= 390 && insight.enemyRy <= 450);
    }

    @Test
    public void detectsFlatWallAheadWhileOpenSkyOnLeft() {
        int w = 100;
        int h = 50;
        int[] px = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (x < 35) {
                    int v = (x % 2 == 0) ? 170 : 120; // high contrast open terrain left
                    px[y * w + x] = (0xFF << 24) | (v << 16) | (v << 8) | v;
                } else {
                    int v = 90; // flat smooth cliff blocking center & right
                    px[y * w + x] = (0xFF << 24) | (v << 16) | ((v - 8) << 8) | (v - 16);
                }
            }
        }

        GameVisionAnalyzer.FrameInsight insight = GameVisionAnalyzer.analyzeArgbGrid(px, w, h);
        assertTrue(insight.wallBlocked);
        assertEquals(-1, insight.recommendedTurn);
        assertTrue(insight.toPromptHint().contains("kiri"));
    }

    @Test
    public void normalizesStretchedSlangWordsCleanly() {
        assertEquals("maju dan serang", GameVisionAnalyzer.normalizeStretchedWords("majuuu dan serangggg"));
        assertTrue(GameVisionAnalyzer.isGameCombatCommand("serangggg musuhh"));
    }

    @Test
    public void distinguishes3dFpsFromDeployMenuAndMeasuresFrameStagnation() {
        int w = 100;
        int h = 50;
        int[] fps = new int[w * h];
        for (int y = 0; y < h; y++) {
            int ry = (y * 1000) / h;
            for (int x = 0; x < w; x++) {
                int base = ry < 400 ? 185 : 70; // bright sky above textured dark ground
                int tex = ((x + y) % 2 == 0) ? 16 : -16;
                int v = Math.max(0, Math.min(255, base + tex));
                fps[y * w + x] = (0xFF << 24) | (v << 16) | (v << 8) | v;
            }
        }
        GameVisionAnalyzer.FrameInsight fpsInsight = GameVisionAnalyzer.analyzeArgbGrid(fps, w, h);
        assertTrue(fpsInsight.looksLike3dFps);
        assertFalse(fpsInsight.hasDeployButton);
        assertNotNull(fpsInsight.smallLumaGrid);
        assertEquals(0, GameVisionAnalyzer.computeSmallGridDiffPct(fpsInsight.smallLumaGrid, fpsInsight.smallLumaGrid));

        // Simulate bottom-right teal DEPLOY button overlay
        int[] deploy = fps.clone();
        for (int y = 42; y <= 47; y++) {
            for (int x = 76; x <= 91; x++) {
                deploy[y * w + x] = (0xFF << 24) | (45 << 16) | (210 << 8) | 165;
            }
        }
        GameVisionAnalyzer.FrameInsight deployInsight = GameVisionAnalyzer.analyzeArgbGrid(deploy, w, h);
        assertTrue(deployInsight.hasDeployButton);
        assertFalse(deployInsight.looksLike3dFps);

        assertTrue(GameVisionAnalyzer.isCenterViewportTap(500, 420));
        assertFalse(GameVisionAnalyzer.isCenterViewportTap(830, 690));
        assertFalse(GameVisionAnalyzer.isCenterViewportTap(190, 740));
    }
}
