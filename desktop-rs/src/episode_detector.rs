use std::collections::{HashMap, HashSet};
use std::sync::OnceLock;

use chrono::{Local, TimeZone};
use regex::Regex;

use crate::models::{EpisodeDetectionResult, EpisodeGroup, EpisodeRule, ImageEntry};

const AUTO_CHUNK_THRESHOLD: usize = 40;
const AUTO_CHUNK_SIZE: usize = 30;

fn re_cn() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| {
        Regex::new(
            r"(第\s*(?:\d+(?:\.\d+)?|[一二三四五六七八九十百千万两零〇]+)\s*[话話集卷回章部篇册冊辑輯期季]|(?:番外|特典|特别篇|特別篇|外传|外傳|附录|附錄|序章|序幕|终章|終章|尾声|尾聲)\s*\d*)",
        )
        .unwrap()
    })
}
fn re_en_season() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"(?i)(?:^|[\s_\-\[\(\.])(S\d{1,2}E\d{1,3})(?:$|[\s_\-\]\)\.])").unwrap())
}
fn re_en_ep() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| {
        Regex::new(
            r"(?i)(?:^|[\s_\-\[\(\.])(ep(?:isode)?|ch(?:ap(?:ter)?)?|vol(?:ume)?|part|pt|act|stage|issue|book|set|season)[\s._\-#]*(\d+(?:\.\d+)?)",
        )
        .unwrap()
    })
}
fn re_jp() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"(?:^|[\s_\-\[\(\.])(\d+(?:\.\d+)?\s*[話巻章回部])").unwrap())
}
fn re_date_dash() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"(?:^|[^\d])((?:19|20)\d{2})[-_.](\d{2})[-_.](\d{2})(?:$|[^\d])").unwrap())
}
fn re_date_compact() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| {
        Regex::new(r"(?:^|[^\d])((?:19|20)\d{2})(0[1-9]|1[0-2])(0[1-9]|[12]\d|3[01])(?:$|[^\d])").unwrap()
    })
}
fn re_compound() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"^([^\d]{0,12})(\d{1,4})[\s_\-]+(\d{1,5})(?:[^\d].*)?$").unwrap())
}
fn re_trailing_page() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| {
        Regex::new(r"(?i)(?:[\s_\-.#]+(?:p|page|img|pic|no)?[\s_\-.#]*\d+|\s*[\(\[]\d+[\)\]]|\d+)$").unwrap()
    })
}

pub fn detect_episodes(sorted_entries: &[ImageEntry], rule: EpisodeRule) -> EpisodeDetectionResult {
    if sorted_entries.is_empty() {
        return EpisodeDetectionResult {
            groups: Vec::new(),
            strategy_label: "无图片".to_string(),
            rule_used: rule,
        };
    }

    match rule {
        EpisodeRule::Folder => {
            detect_by_folder(sorted_entries).unwrap_or_else(|| single_fallback(sorted_entries, "单目录（全部图片）", rule))
        }
        EpisodeRule::Filename => detect_by_explicit_keyword(sorted_entries)
            .or_else(|| detect_by_filename_date(sorted_entries))
            .or_else(|| detect_by_compound_number(sorted_entries))
            .or_else(|| detect_by_semantic_prefix(sorted_entries))
            .unwrap_or_else(|| single_fallback(sorted_entries, "未检测到文件名分集特征", rule)),
        EpisodeRule::Date => detect_by_filename_date(sorted_entries)
            .or_else(|| detect_by_modified_date(sorted_entries))
            .unwrap_or_else(|| single_fallback(sorted_entries, "所有图片日期相同或无日期", rule)),
        EpisodeRule::Auto => detect_by_folder(sorted_entries)
            .or_else(|| detect_by_explicit_keyword(sorted_entries))
            .or_else(|| detect_by_filename_date(sorted_entries))
            .or_else(|| detect_by_compound_number(sorted_entries))
            .or_else(|| detect_by_semantic_prefix(sorted_entries))
            .or_else(|| detect_by_modified_date(sorted_entries))
            .or_else(|| detect_by_auto_chunks(sorted_entries))
            .unwrap_or_else(|| single_fallback(sorted_entries, "全部图片", EpisodeRule::Auto)),
    }
}

fn normalize_folder(f: &str) -> String {
    f.replace('\\', "/").trim_matches('/').to_string()
}

fn strip_ext(name: &str) -> &str {
    match name.rfind('.') {
        Some(dot) if dot > 0 => &name[..dot],
        _ => name,
    }
}

fn common_folder_prefix(folders: &[String]) -> String {
    if folders.len() < 2 {
        return String::new();
    }
    let splits: Vec<Vec<&str>> = folders.iter().map(|f| f.split('/').collect()).collect();
    let min_depth = splits.iter().map(|s| s.len()).min().unwrap_or(0);
    if min_depth < 2 {
        return String::new();
    }
    let mut common = Vec::new();
    for i in 0..(min_depth - 1) {
        let cand = splits[0][i];
        if splits.iter().all(|s| s[i] == cand) {
            common.push(cand);
        } else {
            break;
        }
    }
    if common.is_empty() {
        String::new()
    } else {
        format!("{}/", common.join("/"))
    }
}

fn build_result(
    order: Vec<String>,
    mut map: HashMap<String, Vec<(usize, ImageEntry)>>,
    strategy: &str,
    rule_used: EpisodeRule,
) -> EpisodeDetectionResult {
    let mut groups = Vec::with_capacity(order.len());
    for (i, title) in order.into_iter().enumerate() {
        if let Some(indexed) = map.remove(&title) {
            let start = indexed.iter().map(|(idx, _)| *idx).min().unwrap_or(0);
            let end = indexed.iter().map(|(idx, _)| *idx).max().unwrap_or(0);
            let entries = indexed.into_iter().map(|(_, e)| e).collect();
            groups.push(EpisodeGroup {
                id: format!("ep_{i}_{title}"),
                title,
                entries,
                start_index_in_all: start,
                end_index_in_all: end,
            });
        }
    }
    EpisodeDetectionResult {
        groups,
        strategy_label: strategy.to_string(),
        rule_used,
    }
}

fn single_fallback(entries: &[ImageEntry], strategy: &str, rule: EpisodeRule) -> EpisodeDetectionResult {
    EpisodeDetectionResult {
        groups: vec![EpisodeGroup {
            id: "all".to_string(),
            title: "全部图片".to_string(),
            entries: entries.to_vec(),
            start_index_in_all: 0,
            end_index_in_all: entries.len().saturating_sub(1),
        }],
        strategy_label: strategy.to_string(),
        rule_used: rule,
    }
}

fn insert_ordered(
    order: &mut Vec<String>,
    map: &mut HashMap<String, Vec<(usize, ImageEntry)>>,
    key: String,
    idx: usize,
    entry: ImageEntry,
) {
    if !map.contains_key(&key) {
        order.push(key.clone());
    }
    map.entry(key).or_default().push((idx, entry));
}

fn detect_by_folder(entries: &[ImageEntry]) -> Option<EpisodeDetectionResult> {
    let raw: Vec<String> = entries.iter().map(|e| normalize_folder(&e.folder)).collect();
    let distinct: HashSet<&String> = raw.iter().collect();
    if distinct.len() < 2 {
        return None;
    }
    let non_empty: Vec<String> = distinct.into_iter().filter(|s| !s.is_empty()).cloned().collect();
    let common = common_folder_prefix(&non_empty);

    let mut order = Vec::new();
    let mut map = HashMap::new();
    for (idx, entry) in entries.iter().enumerate() {
        let folder = &raw[idx];
        let label = if folder.is_empty() {
            "根目录".to_string()
        } else if !common.is_empty() && folder.starts_with(&common) {
            let trimmed = folder[common.len()..].trim_start_matches('/');
            if trimmed.is_empty() {
                folder.rsplit('/').next().unwrap_or(folder).to_string()
            } else {
                trimmed.to_string()
            }
        } else {
            folder.clone()
        };
        insert_ordered(&mut order, &mut map, label, idx, entry.clone());
    }
    if order.len() < 2 {
        return None;
    }
    Some(build_result(order, map, "按子文件夹 / 压缩包识别", EpisodeRule::Folder))
}

fn extract_explicit_keyword(base: &str) -> Option<String> {
    if let Some(c) = re_cn().captures(base) {
        return Some(c[1].split_whitespace().collect());
    }
    if let Some(c) = re_en_season().captures(base) {
        return Some(c[1].to_uppercase());
    }
    if let Some(c) = re_en_ep().captures(base) {
        let raw_p = c[1].to_lowercase();
        let num = &c[2];
        let nice = if raw_p.starts_with("ep") {
            "EP".to_string()
        } else if raw_p.starts_with("ch") {
            "Ch.".to_string()
        } else if raw_p.starts_with("vol") {
            "Vol.".to_string()
        } else if raw_p.starts_with("part") || raw_p == "pt" {
            "Part ".to_string()
        } else {
            let mut chs = raw_p.chars();
            match chs.next() {
                Some(f) => format!("{}{} ", f.to_uppercase(), chs.as_str()),
                None => String::new(),
            }
        };
        return Some(format!("{nice}{num}"));
    }
    if let Some(c) = re_jp().captures(base) {
        return Some(c[1].split_whitespace().collect());
    }
    None
}

fn detect_by_explicit_keyword(entries: &[ImageEntry]) -> Option<EpisodeDetectionResult> {
    let keys: Vec<Option<String>> = entries
        .iter()
        .map(|e| extract_explicit_keyword(strip_ext(&e.name)))
        .collect();
    let matched = keys.iter().filter(|k| k.is_some()).count();
    let distinct: HashSet<&String> = keys.iter().filter_map(|k| k.as_ref()).collect();
    if distinct.len() < 2 || matched * 10 < entries.len() * 4 {
        return None;
    }

    let mut order = Vec::new();
    let mut map = HashMap::new();
    let mut last_key: Option<String> = None;
    for (idx, entry) in entries.iter().enumerate() {
        let label = match &keys[idx] {
            Some(k) => {
                last_key = Some(k.clone());
                k.clone()
            }
            None => last_key.clone().unwrap_or_else(|| "封面 / 其他".to_string()),
        };
        insert_ordered(&mut order, &mut map, label, idx, entry.clone());
    }
    if order.len() < 2 {
        return None;
    }
    Some(build_result(order, map, "按章节 / 集数关键词识别", EpisodeRule::Filename))
}

fn extract_date_from_name(base: &str) -> Option<String> {
    if let Some(c) = re_date_dash().captures(base) {
        let y = &c[1];
        let mo: u32 = c[2].parse().ok()?;
        let d: u32 = c[3].parse().ok()?;
        if (1..=12).contains(&mo) && (1..=31).contains(&d) {
            return Some(format!("{y}-{mo:02}-{d:02}"));
        }
    }
    if let Some(c) = re_date_compact().captures(base) {
        return Some(format!("{}-{}-{}", &c[1], &c[2], &c[3]));
    }
    None
}

fn detect_by_filename_date(entries: &[ImageEntry]) -> Option<EpisodeDetectionResult> {
    let dates: Vec<Option<String>> = entries
        .iter()
        .map(|e| extract_date_from_name(strip_ext(&e.name)))
        .collect();
    let matched = dates.iter().filter(|d| d.is_some()).count();
    let distinct: HashSet<&String> = dates.iter().filter_map(|d| d.as_ref()).collect();
    if distinct.len() < 2 || matched * 10 < entries.len() * 5 {
        return None;
    }
    let mut order = Vec::new();
    let mut map = HashMap::new();
    for (idx, entry) in entries.iter().enumerate() {
        let label = dates[idx].clone().unwrap_or_else(|| "其他日期".to_string());
        insert_ordered(&mut order, &mut map, label, idx, entry.clone());
    }
    if order.len() < 2 {
        return None;
    }
    Some(build_result(order, map, "按文件名日期识别", EpisodeRule::Date))
}

fn detect_by_compound_number(entries: &[ImageEntry]) -> Option<EpisodeDetectionResult> {
    let extracted: Vec<Option<String>> = entries
        .iter()
        .map(|e| {
            let base = strip_ext(&e.name);
            if extract_date_from_name(base).is_some() {
                return None;
            }
            let c = re_compound().captures(base)?;
            let prefix = c[1].trim_matches(|ch: char| " _-.".contains(ch));
            let ep_raw = &c[2];
            let ep_num: u32 = ep_raw.parse().ok()?;
            if ep_num > 999 {
                return None;
            }
            if prefix.is_empty() {
                Some(format!("第 {ep_num} 集"))
            } else {
                Some(format!("{prefix} {ep_raw}"))
            }
        })
        .collect();

    let non_null: Vec<&String> = extracted.iter().filter_map(|x| x.as_ref()).collect();
    let mut counts: HashMap<&String, usize> = HashMap::new();
    for s in &non_null {
        *counts.entry(*s).or_insert(0) += 1;
    }
    if counts.len() < 2 || non_null.len() * 10 < entries.len() * 6 || counts.len() >= entries.len() {
        return None;
    }
    let multi = counts.values().filter(|&&c| c >= 2).count();
    if multi < 2 && non_null.len() >= 4 {
        return None;
    }

    let mut order = Vec::new();
    let mut map = HashMap::new();
    for (idx, entry) in entries.iter().enumerate() {
        let label = extracted[idx].clone().unwrap_or_else(|| "其他".to_string());
        insert_ordered(&mut order, &mut map, label, idx, entry.clone());
    }
    if order.len() < 2 {
        return None;
    }
    Some(build_result(order, map, "按编号分段识别", EpisodeRule::Filename))
}

fn detect_by_semantic_prefix(entries: &[ImageEntry]) -> Option<EpisodeDetectionResult> {
    let prefixes: Vec<Option<String>> = entries
        .iter()
        .map(|e| {
            let base = strip_ext(&e.name);
            let stripped = re_trailing_page()
                .replace(base, "")
                .trim_matches(|c: char| " _-.[]()".contains(c))
                .to_string();
            if stripped.chars().count() >= 2 {
                Some(stripped)
            } else {
                None
            }
        })
        .collect();

    let non_null_cnt = prefixes.iter().filter(|p| p.is_some()).count();
    if non_null_cnt * 10 < entries.len() * 6 {
        return None;
    }
    let mut counts: HashMap<String, usize> = HashMap::new();
    for p in prefixes.iter().flatten() {
        *counts.entry(p.clone()).or_insert(0) += 1;
    }
    if counts.len() < 2 {
        return None;
    }
    let covered_multi: usize = counts.values().filter(|&&c| c >= 2).sum();
    if covered_multi * 10 < entries.len() * 5 {
        return None;
    }
    if counts.len() > (entries.len() * 2) / 3 && entries.len() >= 6 {
        return None;
    }

    let mut order = Vec::new();
    let mut map = HashMap::new();
    for (idx, entry) in entries.iter().enumerate() {
        let label = match &prefixes[idx] {
            Some(p) if counts.get(p).copied().unwrap_or(0) >= 2 => p.clone(),
            _ => "其他图片".to_string(),
        };
        insert_ordered(&mut order, &mut map, label, idx, entry.clone());
    }
    if order.len() < 2 {
        return None;
    }
    Some(build_result(order, map, "按文件名前缀识别", EpisodeRule::Filename))
}

fn detect_by_modified_date(entries: &[ImageEntry]) -> Option<EpisodeDetectionResult> {
    let valid = entries.iter().filter(|e| e.last_modified > 0).count();
    if valid * 10 < entries.len() * 6 {
        return None;
    }
    let mut order = Vec::new();
    let mut map = HashMap::new();
    for (idx, entry) in entries.iter().enumerate() {
        let label = if entry.last_modified > 0 {
            Local
                .timestamp_opt(entry.last_modified, 0)
                .single()
                .map(|dt| dt.format("%Y-%m-%d").to_string())
                .unwrap_or_else(|| "未知日期".to_string())
        } else {
            "未知日期".to_string()
        };
        insert_ordered(&mut order, &mut map, label, idx, entry.clone());
    }
    if order.len() < 2 {
        return None;
    }
    Some(build_result(order, map, "按修改日期识别", EpisodeRule::Date))
}

fn detect_by_auto_chunks(entries: &[ImageEntry]) -> Option<EpisodeDetectionResult> {
    if entries.len() < AUTO_CHUNK_THRESHOLD {
        return None;
    }
    let mut groups = Vec::new();
    let mut start = 0usize;
    let mut part = 1usize;
    while start < entries.len() {
        let end = (start + AUTO_CHUNK_SIZE).min(entries.len());
        groups.push(EpisodeGroup {
            id: format!("chunk_{part}"),
            title: format!("第 {part} 段（{} - {}）", start + 1, end),
            entries: entries[start..end].to_vec(),
            start_index_in_all: start,
            end_index_in_all: end - 1,
        });
        start = end;
        part += 1;
    }
    Some(EpisodeDetectionResult {
        groups,
        strategy_label: format!("按每 {AUTO_CHUNK_SIZE} 页自动分段"),
        rule_used: EpisodeRule::Auto,
    })
}
