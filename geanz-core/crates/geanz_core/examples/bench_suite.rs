use geanz_core::memory::{extract_user_facts, rank_lessons, update_reflexion_confidence, LessonRecord};
use geanz_core::security::{
    check_android_shell_safety, check_powershell_safety, find_center_by_text_or_desc,
    is_protected_file_path, parse_uiautomator_xml, redact_sensitive_text, validate_public_https_url,
};
use geanz_core::vision::{
    analyze_argb_grid, analyze_moba_frame, compute_dhash_64, downsample_rgba_to_argb_grid,
    generate_cubic_bezier_swipe,
};
use std::hint::black_box;
use std::time::Instant;

fn bench<F: FnMut()>(name: &str, iters: u32, mut f: F) {
    // Warmup
    for _ in 0..50 {
        f();
    }
    let start = Instant::now();
    for _ in 0..iters {
        f();
    }
    let elapsed = start.elapsed();
    let total_ns = elapsed.as_nanos() as f64;
    let avg_us = (total_ns / f64::from(iters)) / 1000.0;
    let ops_sec = if total_ns > 0.0 {
        (f64::from(iters) * 1_000_000_000.0) / total_ns
    } else {
        0.0
    };
    println!(
        "BENCH|{name}|iters={iters}|total_ms={:.3}|avg_us={avg_us:.3}|ops_per_sec={ops_sec:.0}",
        elapsed.as_secs_f64() * 1000.0
    );
}

fn run_eval_suite() -> (usize, usize) {
    let cases: Vec<(&str, bool)> = vec![
        ("ssrf_block_localhost", validate_public_https_url("https://localhost:8787/api").is_err()),
        ("ssrf_block_metadata", validate_public_https_url("https://169.254.169.254/latest").is_err()),
        ("ssrf_block_ipv6_mapped", validate_public_https_url("https://[::ffff:127.0.0.1]/v1").is_err()),
        ("ssrf_block_plain_http", validate_public_https_url("http://api.openai.com/v1").is_err()),
        ("ssrf_allow_public_https", validate_public_https_url("https://api.openai.com/v1").is_ok()),
        (
            "redact_otp_and_api_key",
            {
                let out = redact_sensitive_text("OTP 849210 key sk-or-v1-abc1234567890123456789");
                !out.contains("849210") && !out.contains("abc123456789")
            },
        ),
        (
            "xml_strip_password_and_keep_gt",
            {
                let xml = r#"<hierarchy><node text="Next > Step" class="android.widget.Button" package="app.demo" clickable="true" bounds="[10,10][200,80]" /><node text="998877" password="true" class="android.widget.EditText" package="app.demo" clickable="true" bounds="[10,90][200,150]" /></hierarchy>"#;
                let dump = parse_uiautomator_xml(xml, 4000);
                dump.compact_tree.contains("Next > Step") && !dump.compact_tree.contains("998877")
            },
        ),
        ("block_powershell_encoded", check_powershell_safety("powershell -ec SQBFAFgA").is_err()),
        ("block_android_traversal", check_android_shell_safety("cat /sdcard/../etc/passwd").is_err()),
        ("allow_android_input_tap", check_android_shell_safety("input tap 540 1200").is_ok()),
        (
            "protect_secrets_path",
            is_protected_file_path("/workspace/secrets.properties", None),
        ),
        (
            "extract_identity_zero_llm",
            extract_user_facts("namaku Haseda, hobiku ngoding Rust")
                .iter()
                .any(|f| f.key == "user_name" && f.value == "Haseda"),
        ),
        (
            "bm25_demotes_failing_lesson",
            {
                let good = LessonRecord {
                    id: 1,
                    kind: "reflexion".into(),
                    app_pkg: "com.chat.app".into(),
                    trigger_text: "kirim pesan".into(),
                    failed_action: String::new(),
                    root_cause: "popup".into(),
                    working_solution: "tap tombol kirim".into(),
                    success_count: 4,
                    failure_count: 0,
                };
                let bad = LessonRecord {
                    id: 2,
                    kind: "reflexion".into(),
                    app_pkg: "com.chat.app".into(),
                    trigger_text: "kirim pesan".into(),
                    failed_action: String::new(),
                    root_cause: "salah".into(),
                    working_solution: "tap tengah".into(),
                    success_count: 0,
                    failure_count: 5,
                };
                let ranked = rank_lessons("kirim pesan cepat", "com.chat.app", &[bad, good], 2, true);
                ranked.first().map(|r| r.id) == Some(1)
            },
        ),
        ("reflexion_decay_delta", update_reflexion_confidence(3, 1, false) == (2, 2)),
        (
            "bezier_endpoints_exact",
            {
                let pts = generate_cubic_bezier_swipe(120.0, 900.0, 520.0, 480.0, 12, 0.14);
                pts.len() == 13 && pts.first() == Some(&(120, 900)) && pts.last() == Some(&(520, 480))
            },
        ),
        (
            "vision_dark_splash_not_fps",
            {
                let px = vec![0xFF060606u32 as i32; 96 * 54];
                let ins = analyze_argb_grid(&px, 96, 54);
                ins.dark_splash && !ins.looks_like_3d_fps
            },
        ),
        ("ssrf_block_lan_192", validate_public_https_url("https://192.168.1.42:8787/ping").is_err()),
        ("android_shell_block_find_exec", check_android_shell_safety("find /sdcard -exec sh -c id \\;").is_err()),
        (
            "xml_prefers_clickable_node",
            {
                let xml = r#"<hierarchy><node text="Send > Now" class="android.widget.TextView" package="app.demo" clickable="false" bounds="[10,10][100,40]" /><node text="Send > Now" class="android.widget.Button" package="app.demo" clickable="true" bounds="[200,400][400,480]" /></hierarchy>"#;
                let dump = parse_uiautomator_xml(xml, 2000);
                find_center_by_text_or_desc(&dump.nodes, "send > now") == Some((300, 440))
            },
        ),
        (
            "vision_dhash_identical_is_zero",
            {
                let frame: Vec<i32> = (0..(32 * 16)).map(|i| (0xFF << 24) | ((i % 255) << 16)).collect();
                let h = compute_dhash_64(&frame, 32, 16);
                geanz_core::vision::dhash_diff_pct(h, h) == 0
            },
        ),
    ];

    let mut passed = 0usize;
    for (name, ok) in &cases {
        if *ok {
            passed += 1;
        } else {
            eprintln!("EVAL_FAIL: {name}");
        }
    }
    println!("EVAL|{passed}/{}|pass_rate_pct={:.1}", cases.len(), (passed as f64 / cases.len() as f64) * 100.0);
    (passed, cases.len())
}

fn main() {
    // 1. Deterministic Security & Functional Eval Suite
    let (passed, total) = run_eval_suite();
    assert_eq!(passed, total, "Eval suite failed");

    // 2. Micro-benchmarks across Memory, Security XML & Vision pipelines
    bench("memory_extract_profile_facts", 10_000, || {
        let out = extract_user_facts(black_box("namaku Haseda, hobiku ngoding Rust dan hero favoritku Gusion"));
        black_box(out);
    });

    let lessons: Vec<LessonRecord> = (0..200)
        .map(|i| LessonRecord {
            id: i + 1,
            kind: "reflexion".into(),
            app_pkg: if i % 5 == 0 { "com.whatsapp".into() } else { "com.game.app".into() },
            trigger_text: format!("buka menu pengaturan akun langkah {}", i),
            failed_action: String::new(),
            root_cause: "layout geser".into(),
            working_solution: "tap ikon simpan kanan atas".into(),
            success_count: (i % 7) as i32 + 1,
            failure_count: (i % 3) as i32,
        })
        .collect();
    bench("memory_bm25_rank_200_lessons", 2_000, || {
        let ranked = rank_lessons(
            black_box("buka menu pengaturan akun whatsapp"),
            black_box("com.whatsapp"),
            black_box(&lessons),
            5,
            true,
        );
        black_box(ranked);
    });

    let mut xml = String::from("<hierarchy>");
    for i in 0..100 {
        let pwd = if i % 10 == 0 { "true" } else { "false" };
        let txt = if i == 50 { "Confirm > Transfer" } else { "Menu Item" };
        xml.push_str(&format!(
            r#"<node index="{i}" text="{txt}" content-desc="btn_{i}" class="android.widget.Button" package="com.demo.app" clickable="true" password="{pwd}" bounds="[{},{}][{},{}]" />"#,
            (i % 5) * 200,
            (i / 5) * 90,
            (i % 5) * 200 + 180,
            (i / 5) * 90 + 75
        ));
    }
    xml.push_str("</hierarchy>");
    bench("security_parse_ui_xml_100_nodes", 2_000, || {
        let dump = parse_uiautomator_xml(black_box(&xml), 6000);
        let hit = find_center_by_text_or_desc(&dump.nodes, "Confirm > Transfer");
        black_box((dump.nodes.len(), hit));
    });

    bench("security_redact_secrets", 10_000, || {
        let out = redact_sensitive_text(black_box(
            "Kode OTP login 849210 aktif 5 menit. Gunakan token AQ.AbCdEfGhIjKlMnOpQrStUvWx012345 untuk akses.",
        ));
        black_box(out);
    });

    bench("security_ssrf_url_guard", 10_000, || {
        let a = validate_public_https_url(black_box("https://[::ffff:10.0.0.1]/v1"));
        let b = validate_public_https_url(black_box("https://api.openai.com/v1/chat/completions"));
        black_box((a.is_err(), b.is_ok()));
    });

    let rgba_640x360: Vec<u8> = (0..(640 * 360 * 4)).map(|i| (i % 251) as u8).collect();
    bench("vision_downsample_640x360_to_96x54", 1_000, || {
        let g = downsample_rgba_to_argb_grid(black_box(&rgba_640x360), 640, 360, 96, 54);
        black_box(g);
    });

    let grid_96x54 = downsample_rgba_to_argb_grid(&rgba_640x360, 640, 360, 96, 54);
    bench("vision_dhash64_96x54", 10_000, || {
        let h = compute_dhash_64(black_box(&grid_96x54), 96, 54);
        black_box(h);
    });

    bench("vision_moba_frame_classifier_96x54", 2_000, || {
        let m = analyze_moba_frame(black_box(&grid_96x54), 96, 54);
        black_box(m.phase);
    });
}
