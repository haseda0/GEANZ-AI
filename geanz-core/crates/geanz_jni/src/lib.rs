use geanz_core::memory::extract_user_facts;
use geanz_core::security::{
    check_android_shell_safety, parse_uiautomator_xml, redact_sensitive_text,
    validate_public_https_url,
};
use geanz_core::vision::{
    analyze_argb_grid, analyze_moba_frame, compute_dhash_64, compute_grid_diff_slice,
    dhash_diff_pct, downsample_rgba_to_argb_grid, generate_cubic_bezier_swipe, FrameInsight,
    MobaInsight, SMALL_GRID_LEN,
};
use jni::objects::{JByteArray, JClass, JIntArray, JString};
use jni::sys::{jboolean, jfloat, jint, jintArray, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

/// Packs `MobaInsight` into a 15-int array (`dhash` split into low/high 32-bit parts).
pub fn pack_moba_insight(m: &MobaInsight) -> [i32; 15] {
    [
        m.phase,
        m.hero_hp_pct,
        i32::from(m.has_enemy_target),
        m.enemy_rx,
        m.enemy_ry,
        i32::from(m.skill1_ready),
        i32::from(m.skill2_ready),
        i32::from(m.skill3_ready),
        m.joy_dx,
        m.joy_dy,
        m.recommended_action,
        m.action_rx,
        m.action_ry,
        (m.dhash & 0xFFFF_FFFF) as i32,
        ((m.dhash >> 32) & 0xFFFF_FFFF) as i32,
    ]
}

/// Serializes `FrameInsight` into a fixed `i32` vector (`10 + SMALL_GRID_LEN`) for zero-object JNI transfer.
pub fn pack_frame_insight(insight: &FrameInsight) -> [i32; 10 + SMALL_GRID_LEN] {
    let mut out = [0i32; 10 + SMALL_GRID_LEN];
    out[0] = i32::from(insight.dark_splash);
    out[1] = i32::from(insight.wall_blocked);
    out[2] = i32::from(insight.has_enemy_signal);
    out[3] = insight.enemy_rx;
    out[4] = insight.enemy_ry;
    out[5] = insight.red_cluster_score;
    out[6] = insight.center_contrast;
    out[7] = insight.recommended_turn;
    out[8] = i32::from(insight.looks_like_3d_fps);
    out[9] = i32::from(insight.has_deploy_button);
    out[10..].copy_from_slice(&insight.small_luma_grid);
    out
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeIsAllowedAndroidShell(
    mut env: JNIEnv,
    _class: JClass,
    command: JString,
) -> jboolean {
    let Ok(jstr) = env.get_string(&command) else {
        return JNI_FALSE;
    };
    let s: String = jstr.into();
    if check_android_shell_safety(&s).is_ok() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeIsAllowedPublicHttpsUrl(
    mut env: JNIEnv,
    _class: JClass,
    raw_url: JString,
) -> jboolean {
    let Ok(jstr) = env.get_string(&raw_url) else {
        return JNI_FALSE;
    };
    let s: String = jstr.into();
    if validate_public_https_url(&s).is_ok() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeRedactSensitiveText(
    mut env: JNIEnv,
    _class: JClass,
    input: JString,
) -> jstring {
    let Ok(jstr) = env.get_string(&input) else {
        return std::ptr::null_mut();
    };
    let s: String = jstr.into();
    let redacted = redact_sensitive_text(&s);
    env.new_string(redacted)
        .map(|js| js.into_raw())
        .unwrap_or_else(|_| std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeExtractCompactUiTree(
    mut env: JNIEnv,
    _class: JClass,
    xml: JString,
    max_chars: jint,
) -> jstring {
    let Ok(jstr) = env.get_string(&xml) else {
        return std::ptr::null_mut();
    };
    let s: String = jstr.into();
    let dump = parse_uiautomator_xml(&s, max_chars.max(800) as usize);
    let payload = format!("{}\n{}", dump.active_package, dump.compact_tree);
    env.new_string(payload)
        .map(|js| js.into_raw())
        .unwrap_or_else(|_| std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeBezierSwipePoints(
    env: JNIEnv,
    _class: JClass,
    x1: jfloat,
    y1: jfloat,
    x2: jfloat,
    y2: jfloat,
    steps: jint,
    curve_bias: jfloat,
) -> jintArray {
    let pts = generate_cubic_bezier_swipe(x1, y1, x2, y2, steps.max(2) as usize, curve_bias);
    let mut flat = Vec::with_capacity(pts.len() * 2);
    for (px, py) in pts {
        flat.push(px);
        flat.push(py);
    }
    let Ok(arr) = env.new_int_array(flat.len() as i32) else {
        return std::ptr::null_mut();
    };
    if env.set_int_array_region(&arr, 0, &flat).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeAnalyzeArgbGrid(
    env: JNIEnv,
    _class: JClass,
    pixels: JIntArray,
    width: jint,
    height: jint,
) -> jintArray {
    if pixels.is_null() || width <= 4 || height <= 4 {
        return std::ptr::null_mut();
    }
    let Ok(len) = env.get_array_length(&pixels) else {
        return std::ptr::null_mut();
    };
    let w = width as usize;
    let h = height as usize;
    let Some(need) = w.checked_mul(h) else {
        return std::ptr::null_mut();
    };
    if len <= 0 || (len as usize) < need || need > 4_194_304 {
        return std::ptr::null_mut();
    }
    let mut buf = vec![0i32; need];
    if env.get_int_array_region(&pixels, 0, &mut buf).is_err() {
        return std::ptr::null_mut();
    }
    let insight = analyze_argb_grid(&buf, w, h);
    let packed = pack_frame_insight(&insight);
    let Ok(arr) = env.new_int_array(packed.len() as i32) else {
        return std::ptr::null_mut();
    };
    if env.set_int_array_region(&arr, 0, &packed).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeComputeGridDiffPct(
    env: JNIEnv,
    _class: JClass,
    prev: JIntArray,
    curr: JIntArray,
) -> jint {
    if prev.is_null() || curr.is_null() {
        return -1;
    }
    let Ok(len_p) = env.get_array_length(&prev) else {
        return -1;
    };
    let Ok(len_c) = env.get_array_length(&curr) else {
        return -1;
    };
    if len_p <= 0 || len_p != len_c || len_p > 1024 {
        return -1;
    }
    let n = len_p as usize;
    let mut buf_p = vec![0i32; n];
    let mut buf_c = vec![0i32; n];
    if env.get_int_array_region(&prev, 0, &mut buf_p).is_err()
        || env.get_int_array_region(&curr, 0, &mut buf_c).is_err()
    {
        return -1;
    }
    compute_grid_diff_slice(&buf_p, &buf_c)
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeAnalyzeMobaFrame(
    env: JNIEnv,
    _class: JClass,
    pixels: JIntArray,
    width: jint,
    height: jint,
) -> jintArray {
    if pixels.is_null() || width < 16 || height < 16 {
        return std::ptr::null_mut();
    }
    let Ok(len) = env.get_array_length(&pixels) else {
        return std::ptr::null_mut();
    };
    let w = width as usize;
    let h = height as usize;
    let Some(need) = w.checked_mul(h) else {
        return std::ptr::null_mut();
    };
    if len <= 0 || (len as usize) < need || need > 4_194_304 {
        return std::ptr::null_mut();
    }
    let mut buf = vec![0i32; need];
    if env.get_int_array_region(&pixels, 0, &mut buf).is_err() {
        return std::ptr::null_mut();
    }
    let moba = analyze_moba_frame(&buf, w, h);
    let packed = pack_moba_insight(&moba);
    let Ok(arr) = env.new_int_array(packed.len() as i32) else {
        return std::ptr::null_mut();
    };
    if env.set_int_array_region(&arr, 0, &packed).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeDownsampleRgbaToArgb(
    env: JNIEnv,
    _class: JClass,
    rgba: JByteArray,
    src_w: jint,
    src_h: jint,
    dst_w: jint,
    dst_h: jint,
) -> jintArray {
    if rgba.is_null() || src_w <= 0 || src_h <= 0 || dst_w <= 0 || dst_h <= 0 {
        return std::ptr::null_mut();
    }
    let Ok(len) = env.get_array_length(&rgba) else {
        return std::ptr::null_mut();
    };
    let sw = src_w as usize;
    let sh = src_h as usize;
    let dw = dst_w as usize;
    let dh = dst_h as usize;
    let Some(need_bytes) = sw.checked_mul(sh).and_then(|p| p.checked_mul(4)) else {
        return std::ptr::null_mut();
    };
    if len <= 0 || (len as usize) < need_bytes || need_bytes > 64_000_000 {
        return std::ptr::null_mut();
    }
    let mut raw_i8 = vec![0i8; need_bytes];
    if env.get_byte_array_region(&rgba, 0, &mut raw_i8).is_err() {
        return std::ptr::null_mut();
    }
    let raw_u8: Vec<u8> = raw_i8.into_iter().map(|b| b as u8).collect();
    let grid = downsample_rgba_to_argb_grid(&raw_u8, sw, sh, dw, dh);
    let Ok(arr) = env.new_int_array(grid.len() as i32) else {
        return std::ptr::null_mut();
    };
    if env.set_int_array_region(&arr, 0, &grid).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeComputeDHash(
    env: JNIEnv,
    _class: JClass,
    pixels: JIntArray,
    width: jint,
    height: jint,
) -> jlong {
    if pixels.is_null() || width < 9 || height < 8 {
        return 0;
    }
    let Ok(len) = env.get_array_length(&pixels) else {
        return 0;
    };
    let w = width as usize;
    let h = height as usize;
    let Some(need) = w.checked_mul(h) else {
        return 0;
    };
    if len <= 0 || (len as usize) < need || need > 4_194_304 {
        return 0;
    }
    let mut buf = vec![0i32; need];
    if env.get_int_array_region(&pixels, 0, &mut buf).is_err() {
        return 0;
    }
    compute_dhash_64(&buf, w, h) as jlong
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeDHashDiffPct(
    _env: JNIEnv,
    _class: JClass,
    a: jlong,
    b: jlong,
) -> jint {
    dhash_diff_pct(a as u64, b as u64)
}

#[no_mangle]
pub extern "system" fn Java_id_geanz_assistant_core_NativeBridge_nativeExtractUserFacts(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
) -> jstring {
    let Ok(jstr) = env.get_string(&text) else {
        return std::ptr::null_mut();
    };
    let s: String = jstr.into();
    let facts = extract_user_facts(&s);
    if facts.is_empty() {
        return env
            .new_string("")
            .map(|js| js.into_raw())
            .unwrap_or_else(|_| std::ptr::null_mut());
    }
    let mut out = String::new();
    for f in facts {
        out.push_str(&format!(
            "{}\t{}\t{}\t{}\n",
            f.key.replace(['\t', '\n'], " "),
            f.value.replace(['\t', '\n'], " "),
            f.importance,
            f.summary.replace(['\t', '\n'], " ")
        ));
    }
    env.new_string(out.trim_end())
        .map(|js| js.into_raw())
        .unwrap_or_else(|_| std::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn packed_frame_insight_matches_expected_layout() {
        let mut grid = [0i32; SMALL_GRID_LEN];
        grid[0] = 42;
        grid[SMALL_GRID_LEN - 1] = 199;
        let fi = FrameInsight {
            dark_splash: false,
            wall_blocked: true,
            has_enemy_signal: true,
            enemy_rx: 615,
            enemy_ry: 420,
            red_cluster_score: 8,
            center_contrast: 5,
            recommended_turn: -1,
            looks_like_3d_fps: true,
            has_deploy_button: false,
            small_luma_grid: grid,
        };
        let packed = pack_frame_insight(&fi);
        assert_eq!(packed.len(), 50);
        assert_eq!(packed[0], 0);
        assert_eq!(packed[1], 1);
        assert_eq!(packed[2], 1);
        assert_eq!(packed[3], 615);
        assert_eq!(packed[4], 420);
        assert_eq!(packed[5], 8);
        assert_eq!(packed[6], 5);
        assert_eq!(packed[7], -1);
        assert_eq!(packed[8], 1);
        assert_eq!(packed[9], 0);
        assert_eq!(packed[10], 42);
        assert_eq!(packed[49], 199);
    }

    #[test]
    fn packed_moba_insight_matches_expected_layout() {
        let m = MobaInsight {
            phase: 4,
            hero_hp_pct: 82,
            has_enemy_target: true,
            enemy_rx: 610,
            enemy_ry: 410,
            skill1_ready: true,
            skill2_ready: false,
            skill3_ready: true,
            joy_dx: 45,
            joy_dy: -25,
            recommended_action: 4,
            action_rx: 895,
            action_ry: 795,
            dhash: 0x0123_4567_89AB_CDEFu64,
        };
        let packed = pack_moba_insight(&m);
        assert_eq!(packed.len(), 15);
        assert_eq!(packed[0], 4);
        assert_eq!(packed[1], 82);
        assert_eq!(packed[2], 1);
        assert_eq!(packed[5], 1);
        assert_eq!(packed[6], 0);
        assert_eq!(packed[7], 1);
        assert_eq!(packed[13], 0x89AB_CDEFu32 as i32);
        assert_eq!(packed[14], 0x0123_4567i32);
    }
}
