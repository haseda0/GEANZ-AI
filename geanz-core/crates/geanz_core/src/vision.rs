pub const SMALL_GRID_W: usize = 8;
pub const SMALL_GRID_H: usize = 5;
pub const SMALL_GRID_LEN: usize = SMALL_GRID_W * SMALL_GRID_H;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FrameInsight {
    pub dark_splash: bool,
    pub wall_blocked: bool,
    pub has_enemy_signal: bool,
    pub enemy_rx: i32,
    pub enemy_ry: i32,
    pub red_cluster_score: i32,
    pub center_contrast: i32,
    pub recommended_turn: i32,
    pub looks_like_3d_fps: bool,
    pub has_deploy_button: bool,
    pub small_luma_grid: [i32; SMALL_GRID_LEN],
}

/// Analyzes an ARGB screenshot grid to detect 3D FPS depth vs UI menus, enemy clusters, walls, and luma grid.
pub fn analyze_argb_grid(pixels: &[i32], width: usize, height: usize) -> FrameInsight {
    let mut small_grid = [0i32; SMALL_GRID_LEN];
    let Some(expected_len) = width.checked_mul(height) else {
        return empty_insight(small_grid);
    };
    if width <= 4 || height <= 4 || pixels.len() < expected_len {
        return empty_insight(small_grid);
    }

    let mut total_luma = 0i64;
    let mut total_count = 0usize;

    let mut left_diff_sum = 0i64;
    let mut left_samples = 0usize;
    let mut center_diff_sum = 0i64;
    let mut center_samples = 0usize;
    let mut right_diff_sum = 0i64;
    let mut right_samples = 0usize;

    let mut red_x_sum = 0i64;
    let mut red_y_sum = 0i64;
    let mut red_count = 0usize;

    let mut upper_luma_sum = 0i64;
    let mut upper_samples = 0usize;
    let mut lower_luma_sum = 0i64;
    let mut lower_samples = 0usize;
    let mut deploy_button_pixels = 0usize;

    let mut cell_sum = [0i64; SMALL_GRID_LEN];
    let mut cell_cnt = [0i64; SMALL_GRID_LEN];

    for y in 0..height {
        let ry = ((y as i64 * 1000) / height as i64) as i32;
        let gy = ((y * SMALL_GRID_H) / height).min(SMALL_GRID_H - 1);
        let row_offset = y * width;
        for x in 0..width {
            let argb = pixels[row_offset + x];
            let r = (argb >> 16) & 0xFF;
            let g = (argb >> 8) & 0xFF;
            let b = argb & 0xFF;
            let luma = (r * 3 + g * 6 + b) / 10;
            total_luma += luma as i64;
            total_count += 1;

            let gx = ((x * SMALL_GRID_W) / width).min(SMALL_GRID_W - 1);
            let g_idx = gy * SMALL_GRID_W + gx;
            cell_sum[g_idx] += luma as i64;
            cell_cnt[g_idx] += 1;

            let rx = ((x as i64 * 1000) / width as i64) as i32;

            if (150..=340).contains(&ry) {
                upper_luma_sum += luma as i64;
                upper_samples += 1;
            } else if (670..=860).contains(&ry) && (240..=760).contains(&rx) {
                lower_luma_sum += luma as i64;
                lower_samples += 1;
            }

            if (745..=925).contains(&rx) && (835..=945).contains(&ry) {
                let teal_or_green = g >= 155 && (g - r) >= 20 && b >= 85;
                let warm_amber = r >= 195 && g >= 120 && (r - b) >= 80;
                if teal_or_green || warm_amber {
                    deploy_button_pixels += 1;
                }
            }

            if (280..=650).contains(&ry) && x + 1 < width {
                let n_argb = pixels[row_offset + x + 1];
                let nr = (n_argb >> 16) & 0xFF;
                let ng = (n_argb >> 8) & 0xFF;
                let nb = n_argb & 0xFF;
                let n_luma = (nr * 3 + ng * 6 + nb) / 10;
                let diff = (luma - n_luma).abs() as i64;
                if (120..340).contains(&rx) {
                    left_diff_sum += diff;
                    left_samples += 1;
                } else if (360..=640).contains(&rx) {
                    center_diff_sum += diff;
                    center_samples += 1;
                } else if (661..=880).contains(&rx) {
                    right_diff_sum += diff;
                    right_samples += 1;
                }
            }

            if (210..=640).contains(&ry)
                && (240..=780).contains(&rx)
                && r >= 180
                && (r - g) >= 85
                && (r - b) >= 85
            {
                red_x_sum += rx as i64;
                red_y_sum += ry as i64;
                red_count += 1;
            }
        }
    }

    let mean_luma = if total_count > 0 {
        (total_luma / total_count as i64) as i32
    } else {
        0
    };
    let dark_splash = mean_luma < 12;

    let left_c = if left_samples > 0 {
        (left_diff_sum / left_samples as i64) as i32
    } else {
        25
    };
    let center_c = if center_samples > 0 {
        (center_diff_sum / center_samples as i64) as i32
    } else {
        25
    };
    let right_c = if right_samples > 0 {
        (right_diff_sum / right_samples as i64) as i32
    } else {
        25
    };

    let wall_blocked = !dark_splash && center_c <= 7 && left_c.max(right_c) >= center_c + 3;
    let rec_turn = if wall_blocked {
        if left_c >= right_c {
            -1
        } else {
            1
        }
    } else {
        0
    };

    let has_enemy = !dark_splash && red_count >= 4;
    let ex = if has_enemy {
        (red_x_sum / red_count as i64) as i32
    } else {
        -1
    };
    let ey = if has_enemy {
        (red_y_sum / red_count as i64) as i32
    } else {
        -1
    };

    for i in 0..SMALL_GRID_LEN {
        small_grid[i] = if cell_cnt[i] > 0 {
            (cell_sum[i] / cell_cnt[i]) as i32
        } else {
            mean_luma
        };
    }

    let upper_luma = if upper_samples > 0 {
        (upper_luma_sum / upper_samples as i64) as i32
    } else {
        mean_luma
    };
    let lower_luma = if lower_samples > 0 {
        (lower_luma_sum / lower_samples as i64) as i32
    } else {
        mean_luma
    };
    let deploy_threshold = (expected_len / 450).max(6);
    let has_deploy_button = !dark_splash && deploy_button_pixels >= deploy_threshold;
    let sky_ground_depth = upper_luma >= lower_luma + 16
        && lower_luma >= 22
        && upper_luma <= 240
        && left_c >= 8
        && right_c >= 8;
    let looks_like_3d_fps =
        !dark_splash && !has_deploy_button && (wall_blocked || has_enemy || sky_ground_depth);

    FrameInsight {
        dark_splash,
        wall_blocked,
        has_enemy_signal: has_enemy,
        enemy_rx: ex,
        enemy_ry: ey,
        red_cluster_score: red_count as i32,
        center_contrast: center_c,
        recommended_turn: rec_turn,
        looks_like_3d_fps,
        has_deploy_button,
        small_luma_grid: small_grid,
    }
}

fn empty_insight(small_luma_grid: [i32; SMALL_GRID_LEN]) -> FrameInsight {
    FrameInsight {
        dark_splash: false,
        wall_blocked: false,
        has_enemy_signal: false,
        enemy_rx: -1,
        enemy_ry: -1,
        red_cluster_score: 0,
        center_contrast: 50,
        recommended_turn: 0,
        looks_like_3d_fps: false,
        has_deploy_button: false,
        small_luma_grid,
    }
}

/// Computes percentage (0..100) of coarse grid cells that changed significantly between consecutive frames.
pub fn compute_grid_diff_slice(prev: &[i32], curr: &[i32]) -> i32 {
    if prev.is_empty() || prev.len() != curr.len() {
        return -1;
    }
    let changed = prev
        .iter()
        .zip(curr.iter())
        .filter(|(a, b)| (*a - *b).abs() >= 4)
        .count();
    ((changed * 100) / prev.len()) as i32
}

pub fn compute_grid_diff_pct(prev: &[i32; SMALL_GRID_LEN], curr: &[i32; SMALL_GRID_LEN]) -> i32 {
    compute_grid_diff_slice(prev, curr)
}

/// Generates cubic Bezier intermediate swipe points from `(x1, y1)` to `(x2, y2)`.
pub fn generate_cubic_bezier_swipe(
    x1: f32,
    y1: f32,
    x2: f32,
    y2: f32,
    steps: usize,
    curve_bias: f32,
) -> Vec<(i32, i32)> {
    let n = steps.clamp(2, 64);
    let dx = x2 - x1;
    let dy = y2 - y1;
    let ctrl1_x = x1 + dx * 0.30 - dy * curve_bias;
    let ctrl1_y = y1 + dy * 0.30 + dx * curve_bias;
    let ctrl2_x = x1 + dx * 0.72 + dy * (curve_bias * 0.5);
    let ctrl2_y = y1 + dy * 0.72 - dx * (curve_bias * 0.5);

    let mut points = Vec::with_capacity(n + 1);
    for i in 0..=n {
        let t = i as f32 / n as f32;
        let u = 1.0 - t;
        let x = u * u * u * x1
            + 3.0 * u * u * t * ctrl1_x
            + 3.0 * u * t * t * ctrl2_x
            + t * t * t * x2;
        let y = u * u * u * y1
            + 3.0 * u * u * t * ctrl1_y
            + 3.0 * u * t * t * ctrl2_y
            + t * t * t * y2;
        points.push((x.round() as i32, y.round() as i32));
    }
    points
}

/// Computes a compact 64-bit difference hash (dHash: 9x8 horizontal gradient) over any ARGB frame.
pub fn compute_dhash_64(pixels: &[i32], width: usize, height: usize) -> u64 {
    let Some(expected_len) = width.checked_mul(height) else {
        return 0;
    };
    if width < 9 || height < 8 || pixels.len() < expected_len {
        return 0;
    }
    let mut luma_9x8 = [0i32; 72];
    for gy in 0..8usize {
        let sy = ((gy * height) / 8 + (height / 16)).min(height - 1);
        let row = sy * width;
        for gx in 0..9usize {
            let sx = ((gx * width) / 9 + (width / 18)).min(width - 1);
            let argb = pixels[row + sx];
            let r = (argb >> 16) & 0xFF;
            let g = (argb >> 8) & 0xFF;
            let b = argb & 0xFF;
            luma_9x8[gy * 9 + gx] = (r * 3 + g * 6 + b) / 10;
        }
    }
    let mut hash = 0u64;
    let mut bit = 0u32;
    for gy in 0..8usize {
        for gx in 0..8usize {
            let left = luma_9x8[gy * 9 + gx];
            let right = luma_9x8[gy * 9 + gx + 1];
            if left > right {
                hash |= 1u64 << bit;
            }
            bit += 1;
        }
    }
    hash
}

/// Computes percentage (0..100) Hamming difference between two 64-bit dHashes.
pub fn dhash_diff_pct(a: u64, b: u64) -> i32 {
    if a == b {
        return 0;
    }
    let dist = (a ^ b).count_ones() as i32;
    (dist * 100) / 64
}

/// Stride-downsamples raw RGBA bytes directly into a tiny ARGB `i32` grid (saves ~90% RAM vs full Bitmap).
pub fn downsample_rgba_to_argb_grid(
    rgba: &[u8],
    src_w: usize,
    src_h: usize,
    dst_w: usize,
    dst_h: usize,
) -> Vec<i32> {
    if src_w == 0 || src_h == 0 || dst_w == 0 || dst_h == 0 {
        return Vec::new();
    }
    let Some(needed_bytes) = src_w.checked_mul(src_h).and_then(|p| p.checked_mul(4)) else {
        return Vec::new();
    };
    if rgba.len() < needed_bytes {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(dst_w * dst_h);
    for dy in 0..dst_h {
        let sy = ((dy * src_h) / dst_h).min(src_h - 1);
        let row_byte = sy * src_w * 4;
        for dx in 0..dst_w {
            let sx = ((dx * src_w) / dst_w).min(src_w - 1);
            let off = row_byte + sx * 4;
            let r = rgba[off] as i32;
            let g = rgba[off + 1] as i32;
            let b = rgba[off + 2] as i32;
            out.push((0xFF << 24) | (r << 16) | (g << 8) | b);
        }
    }
    out
}

pub const MOBA_PHASE_LOADING: i32 = 0;
pub const MOBA_PHASE_LOBBY: i32 = 1;
pub const MOBA_PHASE_MATCH_FOUND: i32 = 2;
pub const MOBA_PHASE_DRAFT: i32 = 3;
pub const MOBA_PHASE_IN_MATCH: i32 = 4;
pub const MOBA_PHASE_POST_MATCH: i32 = 5;
pub const MOBA_PHASE_UNKNOWN: i32 = 6;

pub const MOBA_ACT_WAIT: i32 = 0;
pub const MOBA_ACT_TAP_ACCEPT: i32 = 1;
pub const MOBA_ACT_TAP_START: i32 = 2;
pub const MOBA_ACT_DRAFT_PICK: i32 = 3;
pub const MOBA_ACT_COMBAT_ATTACK: i32 = 4;
pub const MOBA_ACT_ADVANCE_LANE: i32 = 5;
pub const MOBA_ACT_RETREAT_RECALL: i32 = 6;
pub const MOBA_ACT_POSTMATCH_NEXT: i32 = 7;
pub const MOBA_ACT_ASK_VLM: i32 = 8;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MobaInsight {
    pub phase: i32,
    pub hero_hp_pct: i32,
    pub has_enemy_target: bool,
    pub enemy_rx: i32,
    pub enemy_ry: i32,
    pub skill1_ready: bool,
    pub skill2_ready: bool,
    pub skill3_ready: bool,
    pub joy_dx: i32,
    pub joy_dy: i32,
    pub recommended_action: i32,
    pub action_rx: i32,
    pub action_ry: i32,
    pub dhash: u64,
}

/// Fast (<2ms) local MOBA / Mobile Legends visual state & tactical combat analyzer in Rust.
pub fn analyze_moba_frame(pixels: &[i32], width: usize, height: usize) -> MobaInsight {
    let Some(expected_len) = width.checked_mul(height) else {
        return empty_moba(0);
    };
    if width < 16 || height < 16 || pixels.len() < expected_len {
        return empty_moba(0);
    }
    let dhash = compute_dhash_64(pixels, width, height);

    let mut total_luma = 0i64;
    let mut accept_pill_px = 0usize;
    let mut accept_rx_sum = 0i64;
    let mut accept_ry_sum = 0i64;

    let mut lobby_start_px = 0usize;
    let mut lobby_rx_sum = 0i64;
    let mut lobby_ry_sum = 0i64;

    let mut hud_cluster_px = 0usize;
    let mut attack_btn_px = 0usize;
    let mut skill1_bright_px = 0usize;
    let mut skill2_bright_px = 0usize;
    let mut skill3_bright_px = 0usize;

    let mut hero_hp_green_px = 0usize;
    let mut hero_hp_red_px = 0usize;
    let mut enemy_hp_px = 0usize;
    let mut enemy_rx_sum = 0i64;
    let mut enemy_ry_sum = 0i64;

    let mut minimap_vivid_px = 0usize;

    for y in 0..height {
        let ry = ((y as i64 * 1000) / height as i64) as i32;
        let row = y * width;
        for x in 0..width {
            let rx = ((x as i64 * 1000) / width as i64) as i32;
            let argb = pixels[row + x];
            let r = (argb >> 16) & 0xFF;
            let g = (argb >> 8) & 0xFF;
            let b = argb & 0xFF;
            total_luma += ((r * 3 + g * 6 + b) / 10) as i64;

            // Top-left MLBB minimap square (`rx=20..210, ry=25..245`)
            if (20..=210).contains(&rx) && (25..=245).contains(&ry) {
                let vivid_map = (b >= 130 && r <= 120) || (g >= 120 && r <= 110) || (r >= 165 && g >= 130);
                if vivid_map {
                    minimap_vivid_px += 1;
                }
            }

            // Bottom-right attack + skills cluster (`rx=700..960, ry=540..930`)
            if (845..=945).contains(&rx) && (730..=900).contains(&ry) && (r >= 130 || g >= 130 || b >= 140) {
                attack_btn_px += 1;
                hud_cluster_px += 1;
            }
            if (710..=795).contains(&rx) && (775..=885).contains(&ry) {
                let colored = (r - g).abs() >= 25 || (b - r).abs() >= 25 || (g - b).abs() >= 25;
                if colored && (r + g + b) >= 240 {
                    skill1_bright_px += 1;
                    hud_cluster_px += 1;
                }
            }
            if (760..=850).contains(&rx) && (625..=740).contains(&ry) {
                let colored = (r - g).abs() >= 25 || (b - r).abs() >= 25 || (g - b).abs() >= 25;
                if colored && (r + g + b) >= 240 {
                    skill2_bright_px += 1;
                    hud_cluster_px += 1;
                }
            }
            if (855..=945).contains(&rx) && (560..=670).contains(&ry) {
                let colored = (r - g).abs() >= 25 || (b - r).abs() >= 25 || (g - b).abs() >= 25;
                if colored && (r + g + b) >= 240 {
                    skill3_bright_px += 1;
                    hud_cluster_px += 1;
                }
            }

            // Self hero HP bar centered slightly above hero sprite (`rx=420..580, ry=350..465`)
            if (420..=580).contains(&rx) && (350..=465).contains(&ry) {
                if g >= 155 && (g - r) >= 35 && (g - b) >= 25 {
                    hero_hp_green_px += 1;
                } else if r >= 175 && (r - g) >= 65 && (r - b) >= 65 {
                    hero_hp_red_px += 1;
                }
            }

            // Enemy red HP bars / hostile target indicator inside MOBA combat band (`rx=180..860, ry=150..740`)
            if (180..=860).contains(&rx)
                && (150..=740).contains(&ry)
                && r >= 185
                && (r - g) >= 85
                && (r - b) >= 85
            {
                enemy_hp_px += 1;
                enemy_rx_sum += rx as i64;
                enemy_ry_sum += ry as i64;
            }

            // Match Found "MASUK" / Accept centered bottom pill (`rx=410..590, ry=650..790`)
            if (410..=590).contains(&rx) && (650..=790).contains(&ry) {
                let cyan_ready = b >= 165 && g >= 145 && r <= 120;
                let gold_ready = r >= 195 && g >= 145 && b <= 95;
                if cyan_ready || gold_ready {
                    accept_pill_px += 1;
                    accept_rx_sum += rx as i64;
                    accept_ry_sum += ry as i64;
                }
            }

            // Lobby "MULAI GAME" / Post-match "LANJUTKAN" bright gold/azure button (`rx=710..930, ry=810..955`)
            if (710..=930).contains(&rx) && (810..=955).contains(&ry) {
                let warm_gold = r >= 190 && g >= 130 && (r - b) >= 75;
                let azure_btn = b >= 175 && g >= 125 && r <= 115;
                if warm_gold || azure_btn {
                    lobby_start_px += 1;
                    lobby_rx_sum += rx as i64;
                    lobby_ry_sum += ry as i64;
                }
            }
        }
    }

    let mean_luma = (total_luma / expected_len as i64) as i32;
    if mean_luma < 12 {
        return MobaInsight {
            phase: MOBA_PHASE_LOADING,
            hero_hp_pct: 100,
            has_enemy_target: false,
            enemy_rx: -1,
            enemy_ry: -1,
            skill1_ready: false,
            skill2_ready: false,
            skill3_ready: false,
            joy_dx: 0,
            joy_dy: 0,
            recommended_action: MOBA_ACT_WAIT,
            action_rx: 500,
            action_ry: 500,
            dhash,
        };
    }

    let min_cluster = (expected_len / 500).max(4);
    let min_pill = (expected_len / 280).max(6);
    let in_match_hud = (attack_btn_px >= min_cluster && hud_cluster_px >= min_cluster * 2)
        || (minimap_vivid_px >= min_cluster * 3 && attack_btn_px >= (min_cluster / 2).max(2));

    if !in_match_hud && accept_pill_px >= min_pill {
        return MobaInsight {
            phase: MOBA_PHASE_MATCH_FOUND,
            hero_hp_pct: 100,
            has_enemy_target: false,
            enemy_rx: -1,
            enemy_ry: -1,
            skill1_ready: false,
            skill2_ready: false,
            skill3_ready: false,
            joy_dx: 0,
            joy_dy: 0,
            recommended_action: MOBA_ACT_TAP_ACCEPT,
            action_rx: (accept_rx_sum / accept_pill_px as i64) as i32,
            action_ry: (accept_ry_sum / accept_pill_px as i64) as i32,
            dhash,
        };
    }

    if !in_match_hud && lobby_start_px >= min_pill {
        return MobaInsight {
            phase: MOBA_PHASE_LOBBY,
            hero_hp_pct: 100,
            has_enemy_target: false,
            enemy_rx: -1,
            enemy_ry: -1,
            skill1_ready: false,
            skill2_ready: false,
            skill3_ready: false,
            joy_dx: 0,
            joy_dy: 0,
            recommended_action: MOBA_ACT_TAP_START,
            action_rx: (lobby_rx_sum / lobby_start_px as i64) as i32,
            action_ry: (lobby_ry_sum / lobby_start_px as i64) as i32,
            dhash,
        };
    }

    if !in_match_hud {
        return empty_moba(dhash);
    }

    let enemy_min = (expected_len / 700).max(3);
    let has_enemy = enemy_hp_px >= enemy_min;
    let ex = if has_enemy {
        (enemy_rx_sum / enemy_hp_px as i64) as i32
    } else {
        -1
    };
    let ey = if has_enemy {
        (enemy_ry_sum / enemy_hp_px as i64) as i32
    } else {
        -1
    };

    let hero_hp_pct = if hero_hp_green_px + hero_hp_red_px >= 3 {
        ((hero_hp_green_px * 100) / (hero_hp_green_px + hero_hp_red_px)) as i32
    } else {
        100
    };

    let skill_min = (expected_len / 900).max(2);
    let s1 = skill1_bright_px >= skill_min;
    let s2 = skill2_bright_px >= skill_min;
    let s3 = skill3_bright_px >= skill_min;

    let (joy_dx, joy_dy, rec_act, act_rx, act_ry) = if hero_hp_pct <= 28 {
        (-85, 55, MOBA_ACT_RETREAT_RECALL, 575, 895)
    } else if has_enemy {
        let dx = ((ex - 500) * 100 / 280).clamp(-100, 100);
        let dy = ((ey - 480) * 100 / 260).clamp(-100, 100);
        (dx, dy, MOBA_ACT_COMBAT_ATTACK, 895, 795)
    } else {
        // Default lane push vector toward top-right enemy base (mid/exp lane)
        (78, -62, MOBA_ACT_ADVANCE_LANE, 895, 795)
    };

    MobaInsight {
        phase: MOBA_PHASE_IN_MATCH,
        hero_hp_pct,
        has_enemy_target: has_enemy,
        enemy_rx: ex,
        enemy_ry: ey,
        skill1_ready: s1,
        skill2_ready: s2,
        skill3_ready: s3,
        joy_dx,
        joy_dy,
        recommended_action: rec_act,
        action_rx: act_rx,
        action_ry: act_ry,
        dhash,
    }
}

fn empty_moba(dhash: u64) -> MobaInsight {
    MobaInsight {
        phase: MOBA_PHASE_UNKNOWN,
        hero_hp_pct: 100,
        has_enemy_target: false,
        enemy_rx: -1,
        enemy_ry: -1,
        skill1_ready: false,
        skill2_ready: false,
        skill3_ready: false,
        joy_dx: 0,
        joy_dy: 0,
        recommended_action: MOBA_ACT_ASK_VLM,
        action_rx: 500,
        action_ry: 500,
        dhash,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dark_splash_does_not_classify_as_3d_fps() {
        let pixels = vec![0xFF050505u32 as i32; 96 * 54];
        let insight = analyze_argb_grid(&pixels, 96, 54);
        assert!(insight.dark_splash);
        assert!(!insight.looks_like_3d_fps);
    }

    #[test]
    fn detects_enemy_crimson_centroid_and_wall_turn() {
        let w = 100usize;
        let h = 50usize;
        let mut px = vec![0i32; w * h];
        for y in 0..h {
            for x in 0..w {
                let v = if (x + y) % 2 == 0 { 130 } else { 95 };
                px[y * w + x] = (0xFF << 24) | (v << 16) | (v << 8) | v;
            }
        }
        for y in 20..=21 {
            for x in 60..=63 {
                px[y * w + x] = (0xFF << 24) | (235 << 16) | (35 << 8) | 35;
            }
        }
        let enemy = analyze_argb_grid(&px, w, h);
        assert!(enemy.has_enemy_signal);
        assert!((590..=640).contains(&enemy.enemy_rx));
        assert!((390..=450).contains(&enemy.enemy_ry));

        let mut wall = vec![0i32; w * h];
        for y in 0..h {
            for x in 0..w {
                if x < 35 {
                    let v = if x % 2 == 0 { 170 } else { 120 };
                    wall[y * w + x] = (0xFF << 24) | (v << 16) | (v << 8) | v;
                } else {
                    let v = 90;
                    wall[y * w + x] = (0xFF << 24) | (v << 16) | ((v - 8) << 8) | (v - 16);
                }
            }
        }
        let w_insight = analyze_argb_grid(&wall, w, h);
        assert!(w_insight.wall_blocked);
        assert_eq!(w_insight.recommended_turn, -1);
    }

    #[test]
    fn distinguishes_3d_fps_from_deploy_button_and_computes_diff() {
        let w = 100usize;
        let h = 50usize;
        let mut fps = vec![0i32; w * h];
        for y in 0..h {
            let ry = (y * 1000) / h;
            for x in 0..w {
                let base = if ry < 400 { 185 } else { 70 };
                let tex = if (x + y) % 2 == 0 { 16 } else { -16 };
                let v = (base + tex).clamp(0, 255);
                fps[y * w + x] = (0xFF << 24) | (v << 16) | (v << 8) | v;
            }
        }
        let fps_insight = analyze_argb_grid(&fps, w, h);
        assert!(fps_insight.looks_like_3d_fps);
        assert!(!fps_insight.has_deploy_button);
        assert_eq!(
            compute_grid_diff_pct(&fps_insight.small_luma_grid, &fps_insight.small_luma_grid),
            0
        );

        let mut deploy = fps.clone();
        for y in 42..=47 {
            for x in 76..=91 {
                deploy[y * w + x] = (0xFF << 24) | (45 << 16) | (210 << 8) | 165;
            }
        }
        let deploy_insight = analyze_argb_grid(&deploy, w, h);
        assert!(deploy_insight.has_deploy_button);
        assert!(!deploy_insight.looks_like_3d_fps);
        assert_eq!(compute_grid_diff_slice(&[1, 2], &[1]), -1);
    }

    #[test]
    fn bezier_swipe_starts_and_ends_at_targets() {
        let pts = generate_cubic_bezier_swipe(100.0, 500.0, 700.0, 420.0, 10, 0.15);
        assert_eq!(pts.first(), Some(&(100, 500)));
        assert_eq!(pts.last(), Some(&(700, 420)));
        assert_eq!(pts.len(), 11);
    }

    #[test]
    fn dhash_and_downsample_detect_real_frame_change() {
        let w = 64usize;
        let h = 32usize;
        let mut rgba_a = vec![0u8; w * h * 4];
        let mut rgba_b = vec![0u8; w * h * 4];
        for y in 0..h {
            for x in 0..w {
                let off = (y * w + x) * 4;
                let va = ((x * 4) % 255) as u8;
                rgba_a[off] = va;
                rgba_a[off + 1] = va;
                rgba_a[off + 2] = va;
                rgba_a[off + 3] = 255;

                let vb = (((w - 1 - x) * 4) % 255) as u8;
                rgba_b[off] = vb;
                rgba_b[off + 1] = vb;
                rgba_b[off + 2] = vb;
                rgba_b[off + 3] = 255;
            }
        }
        let grid_a = downsample_rgba_to_argb_grid(&rgba_a, w, h, 32, 16);
        let grid_b = downsample_rgba_to_argb_grid(&rgba_b, w, h, 32, 16);
        assert_eq!(grid_a.len(), 32 * 16);
        let ha = compute_dhash_64(&grid_a, 32, 16);
        let hb = compute_dhash_64(&grid_b, 32, 16);
        assert_eq!(dhash_diff_pct(ha, ha), 0);
        assert!(dhash_diff_pct(ha, hb) >= 50);
    }

    #[test]
    fn analyze_moba_frame_identifies_match_found_and_in_match_combat() {
        let w = 100usize;
        let h = 50usize;
        let mut accept_frame = vec![(0xFF << 24) | (40 << 16) | (45 << 8) | 60; w * h];
        // Center-bottom cyan Match Found accept pill (`rx=410..590, ry=650..790`)
        for y in 33..=38 {
            for x in 42..=57 {
                accept_frame[y * w + x] = (0xFF << 24) | (40 << 16) | (200 << 8) | 230;
            }
        }
        let accept = analyze_moba_frame(&accept_frame, w, h);
        assert_eq!(accept.phase, MOBA_PHASE_MATCH_FOUND);
        assert_eq!(accept.recommended_action, MOBA_ACT_TAP_ACCEPT);

        // In-match MOBA frame: minimap top-left + skills/attack bottom-right + red enemy HP bar
        let mut match_frame = vec![(0xFF << 24) | (55 << 16) | (75 << 8) | 55; w * h];
        for y in 2..=11 {
            for x in 3..=19 {
                match_frame[y * w + x] = (0xFF << 24) | (30 << 16) | (165 << 8) | 190;
            }
        }
        for y in 37..=44 {
            for x in 86..=93 {
                match_frame[y * w + x] = (0xFF << 24) | (210 << 16) | (175 << 8) | 70;
            }
        }
        for y in 39..=43 {
            for x in 72..=78 {
                match_frame[y * w + x] = (0xFF << 24) | (60 << 16) | (190 << 8) | 240;
            }
        }
        for y in 18..=20 {
            for x in 60..=66 {
                match_frame[y * w + x] = (0xFF << 24) | (240 << 16) | (35 << 8) | 35;
            }
        }
        let combat = analyze_moba_frame(&match_frame, w, h);
        assert_eq!(combat.phase, MOBA_PHASE_IN_MATCH);
        assert!(combat.has_enemy_target);
        assert_eq!(combat.recommended_action, MOBA_ACT_COMBAT_ATTACK);
        assert!(combat.skill1_ready);
    }

    #[test]
    fn vision_handles_empty_or_mismatched_buffers_without_panicking() {
        assert!(downsample_rgba_to_argb_grid(&[], 0, 0, 32, 16).is_empty());
        assert_eq!(compute_dhash_64(&[], 0, 0), 0);
        let ins = analyze_argb_grid(&[], 0, 0);
        assert!(!ins.looks_like_3d_fps);
        let moba = analyze_moba_frame(&[], 0, 0);
        assert_eq!(moba.phase, MOBA_PHASE_UNKNOWN);
    }
}
