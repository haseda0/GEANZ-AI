use ignore::WalkBuilder;
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

#[derive(Debug, Clone)]
pub struct LessonRecord {
    pub id: i64,
    pub kind: String,
    pub app_pkg: String,
    pub trigger_text: String,
    pub failed_action: String,
    pub root_cause: String,
    pub working_solution: String,
    pub success_count: i32,
    pub failure_count: i32,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ScoredLesson {
    pub id: i64,
    pub score: f64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MacroTemplate {
    pub pattern_phrase: String,
    pub slot_name: String,
    pub extracted_values: Vec<String>,
}

fn tokenize(text: &str) -> Vec<String> {
    text.split(|c: char| !c.is_alphanumeric())
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| s.len() >= 2)
        .collect()
}

/// Computes BM25-weighted relevance score + Reflexion confidence decay (`success_count - failure_count`).
pub fn rank_lessons(
    query: &str,
    active_pkg: &str,
    lessons: &[LessonRecord],
    top_k: usize,
    require_overlap_or_pkg: bool,
) -> Vec<ScoredLesson> {
    if lessons.is_empty() || top_k == 0 {
        return Vec::new();
    }

    let q_tokens: Vec<String> = tokenize(query);
    let q_set: HashSet<String> = q_tokens.iter().cloned().collect();
    let pkg_norm = active_pkg.trim().to_ascii_lowercase();

    // Document frequency across candidate pool for BM25 IDF weighting.
    let n_docs = lessons.len() as f64;
    let mut df: HashMap<String, usize> = HashMap::new();
    let mut doc_tokens: Vec<Vec<String>> = Vec::with_capacity(lessons.len());
    let mut total_len = 0usize;

    for l in lessons {
        let joined = format!("{} {} {}", l.trigger_text, l.root_cause, l.working_solution);
        let toks = tokenize(&joined);
        total_len += toks.len();
        let uniq: HashSet<String> = toks.iter().cloned().collect();
        for u in uniq {
            *df.entry(u).or_insert(0) += 1;
        }
        doc_tokens.push(toks);
    }

    let avg_dl = (total_len as f64 / n_docs).max(1.0);
    let k1 = 1.2f64;
    let b = 0.75f64;

    let mut scored: Vec<(usize, f64)> = Vec::new();
    for (idx, l) in lessons.iter().enumerate() {
        let toks = &doc_tokens[idx];
        let dl = toks.len() as f64;
        let mut tf_map: HashMap<&str, usize> = HashMap::new();
        for t in toks {
            *tf_map.entry(t.as_str()).or_insert(0) += 1;
        }

        let mut bm25 = 0.0f64;
        let mut matched_terms = 0usize;
        for qt in &q_set {
            let tf = *tf_map.get(qt.as_str()).unwrap_or(&0) as f64;
            if tf > 0.0 {
                matched_terms += 1;
                let doc_freq = *df.get(qt.as_str()).unwrap_or(&0) as f64;
                let idf = ((n_docs - doc_freq + 0.5) / (doc_freq + 0.5) + 1.0).ln();
                let num = tf * (k1 + 1.0);
                let den = tf + k1 * (1.0 - b + b * (dl / avg_dl));
                bm25 += idf * (num / den);
            }
        }

        let l_pkg = l.app_pkg.trim().to_ascii_lowercase();
        let same_pkg = !pkg_norm.is_empty() && l_pkg == pkg_norm;
        if require_overlap_or_pkg && !same_pkg && matched_terms == 0 {
            continue;
        }
        // Confidence decay: repeated reuse failures pull score down quickly.
        let net_confidence = (l.success_count.clamp(0, 12) as f64) * 1.4
            - (l.failure_count.clamp(0, 12) as f64) * 2.5;
        if l.failure_count >= 3 && net_confidence < -1.0 {
            continue;
        }

        let pkg_bonus = if same_pkg {
            5.0
        } else if l_pkg.is_empty() {
            0.5
        } else {
            -1.0
        };
        let kind_bonus = if l.kind.eq_ignore_ascii_case("reflexion") {
            1.5
        } else {
            0.0
        };

        let total = bm25 * 4.0 + pkg_bonus + kind_bonus + net_confidence;
        if total > -3.0 {
            scored.push((idx, total));
        }
    }

    scored.sort_by(|a, b| {
        b.1.partial_cmp(&a.1)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then_with(|| lessons[b.0].id.cmp(&lessons[a.0].id))
    });

    scored
        .into_iter()
        .take(top_k)
        .map(|(idx, score)| ScoredLesson {
            id: lessons[idx].id,
            score,
        })
        .collect()
}

/// Computes new `(success_count, failure_count)` after reusing a Reflexion lesson.
pub fn update_reflexion_confidence(success_count: i32, failure_count: i32, reused_ok: bool) -> (i32, i32) {
    if reused_ok {
        (success_count.saturating_add(1), (failure_count - 1).max(0))
    } else {
        (success_count.max(1).saturating_sub(1), failure_count.saturating_add(1))
    }
}

/// Finds common prefix/suffix around a varying entity slot (e.g. `buka spotify` / `buka discord` -> `buka {target}`).
pub fn generalize_macro_phrases(phrases: &[String]) -> Option<MacroTemplate> {
    if phrases.len() < 2 {
        return None;
    }
    let word_lists: Vec<Vec<String>> = phrases
        .iter()
        .map(|p| {
            p.split_whitespace()
                .map(|w| w.trim().to_ascii_lowercase())
                .filter(|w| !w.is_empty())
                .collect::<Vec<_>>()
        })
        .filter(|w| !w.is_empty())
        .collect();
    if word_lists.len() < 2 {
        return None;
    }

    let min_len = word_lists.iter().map(|w| w.len()).min().unwrap_or(0);
    if min_len < 2 {
        return None;
    }

    let mut prefix_len = 0usize;
    while prefix_len < min_len {
        let candidate = &word_lists[0][prefix_len];
        if word_lists.iter().all(|w| &w[prefix_len] == candidate) {
            prefix_len += 1;
        } else {
            break;
        }
    }

    let mut suffix_len = 0usize;
    while prefix_len + suffix_len < min_len {
        let candidate = &word_lists[0][word_lists[0].len() - 1 - suffix_len];
        if word_lists
            .iter()
            .all(|w| &w[w.len() - 1 - suffix_len] == candidate)
        {
            suffix_len += 1;
        } else {
            break;
        }
    }

    if prefix_len == 0 && suffix_len == 0 {
        return None;
    }

    let mut extracted = Vec::with_capacity(word_lists.len());
    for w in &word_lists {
        let end = w.len().saturating_sub(suffix_len);
        if end <= prefix_len {
            return None;
        }
        extracted.push(w[prefix_len..end].join(" "));
    }
    let uniq: HashSet<&String> = extracted.iter().collect();
    if uniq.len() < 2 {
        return None;
    }

    let prefix_str = word_lists[0][..prefix_len].join(" ");
    let suffix_str = if suffix_len > 0 {
        word_lists[0][word_lists[0].len() - suffix_len..].join(" ")
    } else {
        String::new()
    };

    let slot_name = if matches!(
        prefix_str.as_str(),
        "buka" | "tutup" | "open" | "close" | "jalankan" | "matikan"
    ) {
        "target"
    } else if prefix_str.contains("cari") || prefix_str.contains("search") {
        "query"
    } else {
        "arg"
    };

    let mut pattern_parts = Vec::new();
    if !prefix_str.is_empty() {
        pattern_parts.push(prefix_str);
    }
    pattern_parts.push(format!("{{{}}}", slot_name));
    if !suffix_str.is_empty() {
        pattern_parts.push(suffix_str);
    }

    Some(MacroTemplate {
        pattern_phrase: pattern_parts.join(" "),
        slot_name: slot_name.to_string(),
        extracted_values: extracted,
    })
}

/// Multi-threaded local file finder using the `ignore` crate.
pub fn parallel_find_files(roots: &[String], query: &str, max_results: usize) -> Vec<String> {
    let q = query.trim().to_ascii_lowercase();
    if q.is_empty() || roots.is_empty() || max_results == 0 {
        return Vec::new();
    }
    let tokens: Vec<String> = q
        .split_whitespace()
        .map(|s| s.to_string())
        .filter(|s| !s.is_empty())
        .collect();
    if tokens.is_empty() {
        return Vec::new();
    }

    let matches: Arc<Mutex<Vec<(usize, PathBuf)>>> = Arc::new(Mutex::new(Vec::new()));
    let cap = max_results.clamp(1, 200);

    for root in roots {
        let root_path = PathBuf::from(root.trim());
        if !root_path.exists() {
            continue;
        }
        let walker = WalkBuilder::new(&root_path)
            .hidden(true)
            .git_ignore(true)
            .max_depth(Some(7))
            .threads(4)
            .build_parallel();

        let shared = Arc::clone(&matches);
        let toks = tokens.clone();
        walker.run(|| {
            let shared_inner = Arc::clone(&shared);
            let toks_inner = toks.clone();
            Box::new(move |entry| {
                let Ok(dent) = entry else {
                    return ignore::WalkState::Continue;
                };
                if !dent.file_type().map(|ft| ft.is_file()).unwrap_or(false) {
                    return ignore::WalkState::Continue;
                }
                let file_name = dent
                    .file_name()
                    .to_string_lossy()
                    .to_ascii_lowercase();
                let full_lower = dent.path().to_string_lossy().to_ascii_lowercase();
                let hit_count = toks_inner
                    .iter()
                    .filter(|t| file_name.contains(t.as_str()) || full_lower.contains(t.as_str()))
                    .count();
                if hit_count == toks_inner.len() {
                    let score = if file_name.contains(&toks_inner[0]) {
                        hit_count * 10
                    } else {
                        hit_count
                    };
                    if let Ok(mut guard) = shared_inner.lock() {
                        if guard.len() < cap * 4 {
                            guard.push((score, dent.into_path()));
                        } else {
                            return ignore::WalkState::Quit;
                        }
                    }
                }
                ignore::WalkState::Continue
            })
        });
    }

    let mut out = matches
        .lock()
        .map(|g| g.clone())
        .unwrap_or_default();
    out.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.cmp(&b.1)));
    out.into_iter()
        .take(cap)
        .map(|(_, p)| p.to_string_lossy().to_string())
        .collect()
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UserFact {
    pub key: String,
    pub value: String,
    pub importance: i32,
    pub summary: String,
}

fn strip_profanity_tokens(raw: &str) -> String {
    const BAD_PREFIXES: &[&str] = &[
        "bangsat", "anjing", "babi", "tolol", "bego", "goblok", "ngentot",
        "ngntot", "kontol", "memek", "bajingan", "brengsek", "jancok", "jancuk",
        "asu", "budak", "sampah",
    ];
    let kept: Vec<&str> = raw
        .split_whitespace()
        .filter(|w| {
            let clean: String = w
                .chars()
                .filter(|c| c.is_ascii_alphanumeric())
                .map(|c| c.to_ascii_lowercase())
                .collect();
            if clean.is_empty() {
                return false;
            }
            let dedup = clean.chars().fold(String::new(), |mut acc, ch| {
                if !acc.ends_with(ch) {
                    acc.push(ch);
                }
                acc
            });
            !BAD_PREFIXES.iter().any(|p| clean == *p || clean.starts_with(p) || dedup == *p)
        })
        .collect();
    kept.join(" ")
}

fn clean_fact_tail(raw: &str) -> String {
    let mut s = raw
        .trim()
        .trim_matches(|c: char| matches!(c, '"' | '\'' | '.' | ',' | '!' | '?' | ':' | ';'))
        .to_string();
    for cut in [" dan ", " tapi ", " terus ", " soalnya ", " karena ", "\n", ",", "."] {
        if let Some(pos) = s.to_ascii_lowercase().find(cut) {
            if pos >= 2 {
                s = s[..pos].trim().to_string();
            }
        }
    }
    let tail_noise = [" ya", " bro", " bang", " dong", " nih", " sih", " geanz", " jarvis"];
    let mut changed = true;
    while changed {
        changed = false;
        let low = s.to_ascii_lowercase();
        for suffix in tail_noise {
            if low.ends_with(suffix) && s.len() > suffix.len() + 1 {
                s = s[..s.len() - suffix.len()].trim().to_string();
                changed = true;
            }
        }
    }
    strip_profanity_tokens(&s)
}

fn contains_secret_like_token(val: &str) -> bool {
    let low = val.to_ascii_lowercase();
    low.contains("aiza")
        || low.contains("sk-")
        || low.contains("gsk_")
        || low.contains("otp")
        || low.contains("password")
        || low.contains("pin ")
}

/// Zero-LLM deterministic extractor for user identity, preferences, and instructions of ANY prompt length.
pub fn extract_user_facts(prompt: &str) -> Vec<UserFact> {
    let trimmed = prompt.trim();
    if trimmed.is_empty() || trimmed.len() > 400 || trimmed.contains('?') || trimmed.starts_with('[') {
        return Vec::new();
    }
    let low = trimmed.to_ascii_lowercase();
    for q_prefix in ["siapa namaku", "siapa nama aku", "siapa nama saya", "siapa aku", "apa nama", "ingat namaku", "kamu ingat namaku"] {
        if low.starts_with(q_prefix) {
            return Vec::new();
        }
    }

    let mut out = Vec::new();
    let name_triggers = [
        "nama lengkapku ",
        "namaku adalah ",
        "nama aku adalah ",
        "nama saya adalah ",
        "namaku ",
        "nama aku ",
        "nama saya ",
        "panggil aku ",
        "panggil saya ",
        "sebut aku ",
        "call me ",
        "my name is ",
        "kenalin aku ",
        "kenalin saya ",
    ];
    for pat in name_triggers {
        if let Some(pos) = low.find(pat) {
            let after = clean_fact_tail(&trimmed[pos + pat.len()..]);
            let word_cnt = after.split_whitespace().count();
            if !after.is_empty()
                && after.chars().count() <= 36
                && word_cnt <= 4
                && !contains_secret_like_token(&after)
            {
                let low_v = after.to_ascii_lowercase();
                if !matches!(low_v.as_str(), "apa" | "siapa" | "gimana" | "tidak" | "bukan") {
                    out.push(UserFact {
                        key: "user_name".to_string(),
                        value: after.clone(),
                        importance: 3,
                        summary: format!("Nama/panggilan user adalah {}", after),
                    });
                    break;
                }
            }
        }
    }

    let game_triggers = [
        ("game favoritku ", "favorite_game", "Game favorit user"),
        ("favorite game is ", "favorite_game", "User favorite game"),
        ("suka main ", "favorite_game", "User suka main"),
        ("hero favoritku ", "favorite_hero", "Hero favorit MLBB user"),
        ("hero andalanku ", "favorite_hero", "Hero andalan MLBB user"),
        ("hobiku ", "hobby", "Hobi user"),
        ("my hobby is ", "hobby", "User hobby"),
        ("pekerjaanku ", "occupation", "Pekerjaan user"),
        ("my job is ", "occupation", "User occupation"),
        ("aku tinggal di ", "city", "Domisili user"),
        ("rumahku di ", "city", "Domisili user"),
        ("i live in ", "city", "User city"),
    ];
    for (pat, key, label) in game_triggers {
        if let Some(pos) = low.find(pat) {
            let after = clean_fact_tail(&trimmed[pos + pat.len()..]);
            if after.chars().count() >= 2
                && after.chars().count() <= 48
                && !contains_secret_like_token(&after)
            {
                out.push(UserFact {
                    key: key.to_string(),
                    value: after.clone(),
                    importance: 2,
                    summary: format!("{}: {}", label, after),
                });
            }
        }
    }

    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_short_user_identity_and_preferences_without_llm() {
        let short = extract_user_facts("namaku Lan");
        assert_eq!(short.len(), 1);
        assert_eq!(short[0].key, "user_name");
        assert_eq!(short[0].value, "Lan");
        assert_eq!(short[0].importance, 3);

        let nick = extract_user_facts("panggil aku Bos Haseda dong, hero favoritku Gusion");
        assert!(nick.iter().any(|f| f.key == "user_name" && f.value == "Bos Haseda"));
        assert!(nick.iter().any(|f| f.key == "favorite_hero" && f.value == "Gusion"));

        let prof = extract_user_facts("namaku hasedaa bangsattt");
        assert_eq!(prof[0].value, "hasedaa");
        assert!(extract_user_facts("namaku anjing bangsat").is_empty());
    }

    #[test]
    fn ignores_name_questions_and_empty_noise() {
        assert!(extract_user_facts("siapa namaku").is_empty());
        assert!(extract_user_facts("namaku siapa ya?").is_empty());
        assert!(extract_user_facts("").is_empty());
    }

    #[test]
    fn bm25_and_confidence_decay_demotes_failing_lessons() {
        let good = LessonRecord {
            id: 1,
            kind: "reflexion".to_string(),
            app_pkg: "com.bank.id".to_string(),
            trigger_text: "konfirmasi transfer".to_string(),
            failed_action: String::new(),
            root_cause: "ketutup banner".to_string(),
            working_solution: "scroll dulu sebelum tap konfirmasi".to_string(),
            success_count: 3,
            failure_count: 0,
        };
        let decayed = LessonRecord {
            id: 2,
            kind: "reflexion".to_string(),
            app_pkg: "com.bank.id".to_string(),
            trigger_text: "konfirmasi transfer".to_string(),
            failed_action: String::new(),
            root_cause: "salah koordinat".to_string(),
            working_solution: "tap acak tengah layar".to_string(),
            success_count: 1,
            failure_count: 4,
        };
        let unrelated = LessonRecord {
            id: 3,
            kind: "tip".to_string(),
            app_pkg: String::new(),
            trigger_text: "atur alarm pagi".to_string(),
            failed_action: String::new(),
            root_cause: String::new(),
            working_solution: "setel jam 6".to_string(),
            success_count: 2,
            failure_count: 0,
        };

        let ranked = rank_lessons("konfirmasi transfer bank", "com.bank.id", &[decayed, unrelated, good], 5, true);
        assert_eq!(ranked.len(), 1);
        assert_eq!(ranked[0].id, 1);
    }

    #[test]
    fn generalizes_parameterized_macro_slots() {
        let tmpl = generalize_macro_phrases(&[
            "buka aplikasi spotify".to_string(),
            "buka aplikasi discord".to_string(),
            "buka aplikasi chrome".to_string(),
        ])
        .unwrap();
        assert_eq!(tmpl.pattern_phrase, "buka aplikasi {arg}");
        assert_eq!(tmpl.extracted_values, vec!["spotify", "discord", "chrome"]);
    }

    #[test]
    fn confidence_decay_increases_on_success_and_drops_on_failure() {
        assert_eq!(update_reflexion_confidence(2, 1, true), (3, 0));
        assert_eq!(update_reflexion_confidence(2, 1, false), (1, 2));
    }

    #[test]
    fn macro_generalizer_rejects_mismatched_lengths_and_extracts_english_role() {
        assert!(generalize_macro_phrases(&[
            "open settings".to_string(),
            "clear cache apps now".to_string(),
        ])
        .is_none());
        let facts = extract_user_facts("my name is Haseda, my job is Rust Engineer");
        assert!(facts.iter().any(|f| f.key == "user_name" && f.value == "Haseda"));
        assert!(facts.iter().any(|f| f.key == "occupation" && f.value.contains("Rust Engineer")));
    }
}
