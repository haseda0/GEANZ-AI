use ::geanz_core::memory::{
    extract_user_facts, generalize_macro_phrases, parallel_find_files, rank_lessons,
    update_reflexion_confidence, LessonRecord,
};
use ::geanz_core::security::{
    check_android_shell_safety, check_powershell_safety, find_center_by_text_or_desc,
    is_protected_file_path, parse_uiautomator_xml, redact_sensitive_text,
    validate_public_https_url, PinRateLimiter,
};
use ::geanz_core::vision::{
    analyze_argb_grid, compute_dhash_64, dhash_diff_pct, generate_cubic_bezier_swipe,
};
use pyo3::prelude::*;
use std::sync::OnceLock;
use std::time::{SystemTime, UNIX_EPOCH};

static GLOBAL_PIN_LIMITER: OnceLock<PinRateLimiter> = OnceLock::new();

fn limiter() -> &'static PinRateLimiter {
    GLOBAL_PIN_LIMITER.get_or_init(PinRateLimiter::default)
}

fn now_epoch_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[pyfunction]
fn check_pin_rate_limit(client_key: &str, verified: bool) -> (bool, bool, u32, u64) {
    let res = limiter().record_attempt(client_key, verified, now_epoch_secs());
    (
        res.allowed,
        res.locked_out,
        res.remaining_attempts,
        res.retry_after_secs,
    )
}

#[pyfunction]
fn is_pin_client_locked(client_key: &str) -> Option<u64> {
    limiter().is_locked(client_key, now_epoch_secs())
}

#[pyfunction]
#[pyo3(signature = (raw_path, app_data_dir=None))]
fn is_sensitive_path(raw_path: &str, app_data_dir: Option<&str>) -> bool {
    is_protected_file_path(raw_path, app_data_dir)
}

#[pyfunction]
fn validate_powershell(command: &str) -> (bool, String) {
    match check_powershell_safety(command) {
        Ok(()) => (true, String::new()),
        Err(reason) => (false, reason),
    }
}

#[pyfunction]
fn validate_https_url(raw: &str) -> (bool, String) {
    match validate_public_https_url(raw) {
        Ok(url) => (true, url),
        Err(reason) => (false, reason),
    }
}

#[pyfunction]
fn redact_secrets(text: &str) -> String {
    redact_sensitive_text(text)
}

#[pyfunction]
fn find_files_fast(roots: Vec<String>, query: &str, max_results: usize) -> Vec<String> {
    parallel_find_files(&roots, query, max_results)
}

#[pyfunction]
fn generalize_macro(phrases: Vec<String>) -> Option<(String, String, Vec<String>)> {
    generalize_macro_phrases(&phrases)
        .map(|t| (t.pattern_phrase, t.slot_name, t.extracted_values))
}

#[pyfunction]
fn decay_reflexion_confidence(success_count: i32, failure_count: i32, reused_ok: bool) -> (i32, i32) {
    update_reflexion_confidence(success_count, failure_count, reused_ok)
}

type PyLessonTuple = (i64, String, String, String, String, String, String, i32, i32);

#[pyfunction]
#[pyo3(signature = (query, active_pkg, records, top_k=5, require_overlap_or_pkg=true))]
fn rank_lessons_bm25(
    query: &str,
    active_pkg: &str,
    records: Vec<PyLessonTuple>,
    top_k: usize,
    require_overlap_or_pkg: bool,
) -> Vec<(i64, f64)> {
    let parsed: Vec<LessonRecord> = records
        .into_iter()
        .map(
            |(
                id,
                kind,
                app_pkg,
                trigger_text,
                failed_action,
                root_cause,
                working_solution,
                success_count,
                failure_count,
            )| LessonRecord {
                id,
                kind,
                app_pkg,
                trigger_text,
                failed_action,
                root_cause,
                working_solution,
                success_count,
                failure_count,
            },
        )
        .collect();
    rank_lessons(query, active_pkg, &parsed, top_k, require_overlap_or_pkg)
        .into_iter()
        .map(|s| (s.id, s.score))
        .collect()
}

#[pyfunction]
#[pyo3(signature = (x1, y1, x2, y2, steps=10, curve_bias=0.14))]
fn bezier_swipe_points(
    x1: f32,
    y1: f32,
    x2: f32,
    y2: f32,
    steps: usize,
    curve_bias: f32,
) -> Vec<(i32, i32)> {
    generate_cubic_bezier_swipe(x1, y1, x2, y2, steps, curve_bias)
}

#[pyfunction]
fn analyze_frame_argb(pixels: Vec<i64>, width: usize, height: usize) -> (bool, bool, bool, i32, i32, bool) {
    let casted: Vec<i32> = pixels.into_iter().map(|v| v as i32).collect();
    let insight = analyze_argb_grid(&casted, width, height);
    (
        insight.dark_splash,
        insight.wall_blocked,
        insight.has_enemy_signal,
        insight.enemy_rx,
        insight.enemy_ry,
        insight.looks_like_3d_fps,
    )
}

#[pyfunction]
fn extract_user_profile_facts(text: &str) -> Vec<(String, String, i32, String)> {
    extract_user_facts(text)
        .into_iter()
        .map(|f| (f.key, f.value, f.importance, f.summary))
        .collect()
}

#[pyfunction]
fn compute_frame_dhash_diff(pixels_a: Vec<i64>, pixels_b: Vec<i64>, width: usize, height: usize) -> i32 {
    let a: Vec<i32> = pixels_a.into_iter().map(|v| v as i32).collect();
    let b: Vec<i32> = pixels_b.into_iter().map(|v| v as i32).collect();
    let ha = compute_dhash_64(&a, width, height);
    let hb = compute_dhash_64(&b, width, height);
    dhash_diff_pct(ha, hb)
}

#[pyfunction]
#[pyo3(signature = (xml, max_chars=4000))]
fn parse_ui_tree_xml(xml: &str, max_chars: usize) -> (String, String, usize) {
    let dump = parse_uiautomator_xml(xml, max_chars);
    (dump.active_package, dump.compact_tree, dump.nodes.len())
}

#[pyfunction]
fn find_ui_node_center(xml: &str, query: &str) -> Option<(i32, i32)> {
    let dump = parse_uiautomator_xml(xml, 16000);
    find_center_by_text_or_desc(&dump.nodes, query)
}

#[pyfunction]
fn validate_android_shell(command: &str) -> (bool, String) {
    match check_android_shell_safety(command) {
        Ok(()) => (true, String::new()),
        Err(reason) => (false, reason),
    }
}

#[pymodule]
fn geanz_core(m: &Bound<'_, PyModule>) -> PyResult<()> {
    m.add_function(wrap_pyfunction!(check_pin_rate_limit, m)?)?;
    m.add_function(wrap_pyfunction!(is_pin_client_locked, m)?)?;
    m.add_function(wrap_pyfunction!(is_sensitive_path, m)?)?;
    m.add_function(wrap_pyfunction!(validate_powershell, m)?)?;
    m.add_function(wrap_pyfunction!(validate_android_shell, m)?)?;
    m.add_function(wrap_pyfunction!(validate_https_url, m)?)?;
    m.add_function(wrap_pyfunction!(redact_secrets, m)?)?;
    m.add_function(wrap_pyfunction!(parse_ui_tree_xml, m)?)?;
    m.add_function(wrap_pyfunction!(find_ui_node_center, m)?)?;
    m.add_function(wrap_pyfunction!(find_files_fast, m)?)?;
    m.add_function(wrap_pyfunction!(generalize_macro, m)?)?;
    m.add_function(wrap_pyfunction!(decay_reflexion_confidence, m)?)?;
    m.add_function(wrap_pyfunction!(rank_lessons_bm25, m)?)?;
    m.add_function(wrap_pyfunction!(bezier_swipe_points, m)?)?;
    m.add_function(wrap_pyfunction!(analyze_frame_argb, m)?)?;
    m.add_function(wrap_pyfunction!(extract_user_profile_facts, m)?)?;
    m.add_function(wrap_pyfunction!(compute_frame_dhash_diff, m)?)?;
    Ok(())
}
