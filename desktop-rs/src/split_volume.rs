use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use regex::Regex;

use crate::natural_sort::natural_compare;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SplitKind {
    Single,
    NumericSplit, // .7z.001, .zip.001, .tar.001, .rar.001, .001
    ZipSplit,     // .z01, .z02, ..., .zip
    RarPart,      // .part1.rar, .part2.rar
    RarOld,       // .rar, .r00, .r01, ...
}

#[derive(Debug, Clone)]
pub struct ParsedVolume {
    pub file_name: String,
    pub group_key: String,
    pub display_base_name: String,
    pub kind: SplitKind,
    pub order: i64,
    pub is_zip_terminal: bool,
    pub is_rar_old_first: bool,
}

#[derive(Debug, Clone)]
pub struct ResolvedVolumeSet<T> {
    pub display_name: String,
    pub kind: SplitKind,
    pub ordered_items: Vec<T>,
    pub ordered_names: Vec<String>,
}

#[derive(Debug, Clone)]
pub struct ArchiveGroup<T> {
    pub display_name: String,
    pub kind: SplitKind,
    pub items: Vec<T>,
    pub total_size: u64,
}

#[derive(Debug, Clone)]
pub struct ResolvedArchivePlan<T> {
    pub display_name: String,
    pub is_multi_archive_collection: bool,
    pub groups: Vec<ResolvedVolumeSet<T>>,
}

impl<T: Clone> ResolvedArchivePlan<T> {
    pub fn all_ordered_items(&self) -> Vec<T> {
        self.groups
            .iter()
            .flat_map(|g| g.ordered_items.iter().cloned())
            .collect()
    }
}

fn re_numeric() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"^(.+)\.(\d{3,4})$").unwrap())
}
fn re_zip_part() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"(?i)^(.+)\.z(\d{2,4})$").unwrap())
}
fn re_zip_ext() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"(?i)^(.+)\.zip$").unwrap())
}
fn re_rar_part() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"(?i)^(.+)\.part(\d+)\.rar$").unwrap())
}
fn re_rar_old_part() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"(?i)^(.+)\.([r-y])(\d{2})$").unwrap())
}
fn re_rar_ext() -> &'static Regex {
    static R: OnceLock<Regex> = OnceLock::new();
    R.get_or_init(|| Regex::new(r"(?i)^(.+)\.rar$").unwrap())
}

pub fn parse_volume_name(file_name: &str) -> ParsedVolume {
    let trimmed = file_name.trim();

    if let Some(c) = re_rar_part().captures(trimmed) {
        let base = &c[1];
        let num = c[2].parse::<i64>().unwrap_or(1);
        return ParsedVolume {
            file_name: trimmed.to_string(),
            group_key: format!("rar_part:{}", base.to_lowercase()),
            display_base_name: format!("{base}.rar"),
            kind: SplitKind::RarPart,
            order: num,
            is_zip_terminal: false,
            is_rar_old_first: false,
        };
    }

    if let Some(c) = re_zip_part().captures(trimmed) {
        let base = &c[1];
        let num = c[2].parse::<i64>().unwrap_or(1);
        return ParsedVolume {
            file_name: trimmed.to_string(),
            group_key: format!("zip_split:{}", base.to_lowercase()),
            display_base_name: format!("{base}.zip"),
            kind: SplitKind::ZipSplit,
            order: num,
            is_zip_terminal: false,
            is_rar_old_first: false,
        };
    }

    if let Some(c) = re_rar_old_part().captures(trimmed) {
        let base = &c[1];
        let letter = c[2].to_lowercase().chars().next().unwrap_or('r');
        let num = c[3].parse::<i64>().unwrap_or(0);
        let order = (letter as i64 - 'r' as i64) * 100 + num + 1;
        return ParsedVolume {
            file_name: trimmed.to_string(),
            group_key: format!("rar_old:{}", base.to_lowercase()),
            display_base_name: format!("{base}.rar"),
            kind: SplitKind::RarOld,
            order,
            is_zip_terminal: false,
            is_rar_old_first: false,
        };
    }

    if let Some(c) = re_numeric().captures(trimmed) {
        let base = &c[1];
        let num = c[2].parse::<i64>().unwrap_or(1);
        return ParsedVolume {
            file_name: trimmed.to_string(),
            group_key: format!("numeric:{}", base.to_lowercase()),
            display_base_name: base.to_string(),
            kind: SplitKind::NumericSplit,
            order: num,
            is_zip_terminal: false,
            is_rar_old_first: false,
        };
    }

    ParsedVolume {
        file_name: trimmed.to_string(),
        group_key: format!("single:{}", trimmed.to_lowercase()),
        display_base_name: trimmed.to_string(),
        kind: SplitKind::Single,
        order: 0,
        is_zip_terminal: false,
        is_rar_old_first: false,
    }
}

pub fn is_likely_split_part(file_name: &str) -> bool {
    parse_volume_name(file_name).kind != SplitKind::Single
}

pub fn is_archive_or_split_file(file_name: &str) -> bool {
    if is_likely_split_part(file_name) {
        return true;
    }
    let lower = file_name.to_lowercase();
    if lower.ends_with(".tar.gz") {
        return true;
    }
    match lower.rsplit_once('.') {
        Some((_, ext)) => matches!(
            ext,
            "zip" | "cbz" | "7z" | "cb7" | "rar" | "cbr" | "tar" | "tgz" | "gz"
        ),
        None => false,
    }
}

pub fn strip_archive_extension(file_name: &str) -> String {
    let lower = file_name.to_lowercase();
    if lower.ends_with(".tar.gz") && file_name.len() > 7 {
        return file_name[..file_name.len() - 7].to_string();
    }
    if let Some(dot) = file_name.rfind('.') {
        if dot > 0 {
            return file_name[..dot].to_string();
        }
    }
    file_name.to_string()
}

fn validate_contiguous(orders: &[i64], expected_start: i64, label: &str) -> Result<(), String> {
    if orders.is_empty() {
        return Ok(());
    }
    if orders[0] != expected_start {
        return Err(format!(
            "{label}缺少第 {expected_start} 卷（起始卷），请将全部分卷一并选中"
        ));
    }
    let mut seen = HashSet::new();
    for (idx, &val) in orders.iter().enumerate() {
        if !seen.insert(val) {
            return Err(format!("{label}中存在重复编号的分卷文件"));
        }
        let expected = expected_start + idx as i64;
        if val != expected {
            return Err(format!(
                "{label}不完整：缺少第 {expected} 卷，请将全部分卷一并选中"
            ));
        }
    }
    Ok(())
}

pub fn resolve_single_or_split<T: Clone, F: Fn(&T) -> String>(
    items: &[T],
    name_of: &F,
) -> Result<ResolvedVolumeSet<T>, String> {
    if items.is_empty() {
        return Err("未选择任何文件".to_string());
    }
    if items.len() == 1 {
        let name = name_of(&items[0]);
        let parsed = parse_volume_name(&name);
        return Ok(ResolvedVolumeSet {
            display_name: name.clone(),
            kind: parsed.kind,
            ordered_items: vec![items[0].clone()],
            ordered_names: vec![name],
        });
    }

    let mut entries: Vec<(T, ParsedVolume)> = items
        .iter()
        .map(|it| (it.clone(), parse_volume_name(&name_of(it))))
        .collect();

    // 1. Classic ZIP split (.z01, .z02, ..., .zip)
    if let Some((_, first_zip)) = entries.iter().find(|(_, p)| p.kind == SplitKind::ZipSplit) {
        let base_lower = first_zip
            .group_key
            .trim_start_matches("zip_split:")
            .to_string();
        let display_base = first_zip.display_base_name.clone();
        let mut normalized = Vec::with_capacity(entries.len());

        for (item, p) in entries {
            if p.kind == SplitKind::ZipSplit && p.group_key == format!("zip_split:{base_lower}") {
                normalized.push((item, p));
            } else if let Some(c) = re_zip_ext().captures(&p.file_name) {
                if c[1].to_lowercase() == base_lower {
                    normalized.push((
                        item,
                        ParsedVolume {
                            file_name: p.file_name,
                            group_key: format!("zip_split:{base_lower}"),
                            display_base_name: display_base.clone(),
                            kind: SplitKind::ZipSplit,
                            order: i64::MAX,
                            is_zip_terminal: true,
                            is_rar_old_first: false,
                        },
                    ));
                } else {
                    return Err(format!(
                        "所选文件“{}”不属于同一组 ZIP 分卷（{display_base}）",
                        p.file_name
                    ));
                }
            } else {
                return Err(format!(
                    "所选文件“{}”不属于同一组 ZIP 分卷（{display_base}）",
                    p.file_name
                ));
            }
        }

        if !normalized.iter().any(|(_, p)| p.is_zip_terminal) {
            return Err(format!(
                "ZIP 分卷缺少主卷（{display_base}），请将 .z01/.z02 与 .zip 全部选中"
            ));
        }
        normalized.sort_by_key(|(_, p)| p.order);
        let non_term_orders: Vec<i64> = normalized
            .iter()
            .filter(|(_, p)| !p.is_zip_terminal)
            .map(|(_, p)| p.order)
            .collect();
        validate_contiguous(&non_term_orders, 1, "ZIP 分卷")?;

        return Ok(ResolvedVolumeSet {
            display_name: display_base,
            kind: SplitKind::ZipSplit,
            ordered_items: normalized.iter().map(|(i, _)| i.clone()).collect(),
            ordered_names: normalized.into_iter().map(|(_, p)| p.file_name).collect(),
        });
    }

    // 2. RAR old split (.rar, .r00, .r01)
    if let Some((_, first_old)) = entries.iter().find(|(_, p)| p.kind == SplitKind::RarOld) {
        let base_lower = first_old
            .group_key
            .trim_start_matches("rar_old:")
            .to_string();
        let display_base = first_old.display_base_name.clone();
        let mut normalized = Vec::with_capacity(entries.len());

        for (item, p) in entries {
            if p.kind == SplitKind::RarOld && p.group_key == format!("rar_old:{base_lower}") {
                normalized.push((item, p));
            } else if let Some(c) = re_rar_ext().captures(&p.file_name) {
                if c[1].to_lowercase() == base_lower {
                    normalized.push((
                        item,
                        ParsedVolume {
                            file_name: p.file_name,
                            group_key: format!("rar_old:{base_lower}"),
                            display_base_name: display_base.clone(),
                            kind: SplitKind::RarOld,
                            order: 0,
                            is_zip_terminal: false,
                            is_rar_old_first: true,
                        },
                    ));
                } else {
                    return Err(format!(
                        "所选文件“{}”不属于同一组 RAR 分卷（{display_base}）",
                        p.file_name
                    ));
                }
            } else {
                return Err(format!(
                    "所选文件“{}”不属于同一组 RAR 分卷（{display_base}）",
                    p.file_name
                ));
            }
        }

        if !normalized.iter().any(|(_, p)| p.is_rar_old_first) {
            return Err(format!(
                "RAR 分卷缺少首卷（{display_base}），请将 .rar 与 .r00/.r01 全部选中"
            ));
        }
        normalized.sort_by_key(|(_, p)| p.order);
        return Ok(ResolvedVolumeSet {
            display_name: display_base,
            kind: SplitKind::RarOld,
            ordered_items: normalized.iter().map(|(i, _)| i.clone()).collect(),
            ordered_names: normalized.into_iter().map(|(_, p)| p.file_name).collect(),
        });
    }

    // 3. RAR part split (.part1.rar, .part2.rar)
    if let Some((_, first_part)) = entries.iter().find(|(_, p)| p.kind == SplitKind::RarPart) {
        let gkey = first_part.group_key.clone();
        let display_base = first_part.display_base_name.clone();
        for (_, p) in &entries {
            if p.group_key != gkey {
                return Err(format!(
                    "所选文件“{}”不属于同一组 RAR 分卷（{display_base}）",
                    p.file_name
                ));
            }
        }
        entries.sort_by_key(|(_, p)| p.order);
        let orders: Vec<i64> = entries.iter().map(|(_, p)| p.order).collect();
        validate_contiguous(&orders, 1, "RAR 分卷")?;
        return Ok(ResolvedVolumeSet {
            display_name: display_base,
            kind: SplitKind::RarPart,
            ordered_items: entries.iter().map(|(i, _)| i.clone()).collect(),
            ordered_names: entries.into_iter().map(|(_, p)| p.file_name).collect(),
        });
    }

    // 4. Numeric split (.7z.001, .zip.001, .tar.001, .001)
    if let Some((_, first_num)) = entries
        .iter()
        .find(|(_, p)| p.kind == SplitKind::NumericSplit)
    {
        let gkey = first_num.group_key.clone();
        let display_base = first_num.display_base_name.clone();
        for (_, p) in &entries {
            if p.group_key != gkey {
                return Err(format!(
                    "所选文件“{}”不属于同一组分卷（{display_base}）",
                    p.file_name
                ));
            }
        }
        entries.sort_by_key(|(_, p)| p.order);
        let orders: Vec<i64> = entries.iter().map(|(_, p)| p.order).collect();
        let start = if orders[0] == 0 { 0 } else { 1 };
        validate_contiguous(&orders, start, "数字分卷")?;
        return Ok(ResolvedVolumeSet {
            display_name: display_base,
            kind: SplitKind::NumericSplit,
            ordered_items: entries.iter().map(|(i, _)| i.clone()).collect(),
            ordered_names: entries.into_iter().map(|(_, p)| p.file_name).collect(),
        });
    }

    Err(format!(
        "所选的 {} 个文件不是同一组分卷压缩包",
        items.len()
    ))
}

pub fn group_directory_archives<T, FN, FS>(
    items: &[T],
    name_of: &FN,
    size_of: &FS,
) -> Vec<ArchiveGroup<T>>
where
    T: Clone,
    FN: Fn(&T) -> String,
    FS: Fn(&T) -> u64,
{
    let parsed: Vec<(T, ParsedVolume)> = items
        .iter()
        .filter(|it| is_archive_or_split_file(&name_of(it)))
        .map(|it| (it.clone(), parse_volume_name(&name_of(it))))
        .collect();

    if parsed.is_empty() {
        return Vec::new();
    }

    let zip_bases: HashSet<String> = parsed
        .iter()
        .filter(|(_, p)| p.kind == SplitKind::ZipSplit)
        .map(|(_, p)| p.group_key.trim_start_matches("zip_split:").to_string())
        .collect();

    let rar_old_bases: HashSet<String> = parsed
        .iter()
        .filter(|(_, p)| p.kind == SplitKind::RarOld)
        .map(|(_, p)| p.group_key.trim_start_matches("rar_old:").to_string())
        .collect();

    let mut buckets: HashMap<String, Vec<(T, ParsedVolume)>> = HashMap::new();
    for (it, mut p) in parsed {
        if p.kind == SplitKind::Single {
            if let Some(c) = re_zip_ext().captures(&p.file_name) {
                let base = c[1].to_string();
                let bl = base.to_lowercase();
                if zip_bases.contains(&bl) {
                    p = ParsedVolume {
                        file_name: p.file_name,
                        group_key: format!("zip_split:{bl}"),
                        display_base_name: format!("{base}.zip"),
                        kind: SplitKind::ZipSplit,
                        order: i64::MAX,
                        is_zip_terminal: true,
                        is_rar_old_first: false,
                    };
                }
            } else if let Some(c) = re_rar_ext().captures(&p.file_name) {
                let base = c[1].to_string();
                let bl = base.to_lowercase();
                if rar_old_bases.contains(&bl) {
                    p = ParsedVolume {
                        file_name: p.file_name,
                        group_key: format!("rar_old:{bl}"),
                        display_base_name: format!("{base}.rar"),
                        kind: SplitKind::RarOld,
                        order: 0,
                        is_zip_terminal: false,
                        is_rar_old_first: true,
                    };
                }
            }
        }
        buckets.entry(p.group_key.clone()).or_default().push((it, p));
    }

    let mut groups: Vec<ArchiveGroup<T>> = buckets
        .into_values()
        .map(|mut bucket| {
            bucket.sort_by_key(|(_, p)| p.order);
            let display_name = bucket[0].1.display_base_name.clone();
            let kind = bucket[0].1.kind;
            let total_size = bucket.iter().map(|(it, _)| size_of(it)).sum();
            let items = bucket.into_iter().map(|(it, _)| it).collect();
            ArchiveGroup {
                display_name,
                kind,
                items,
                total_size,
            }
        })
        .collect();

    groups.sort_by(|a, b| natural_compare(&a.display_name, &b.display_name));
    groups
}

pub fn build_collection_display_name(names: &[String]) -> String {
    if names.is_empty() {
        return "压缩包合集".to_string();
    }
    if names.len() == 1 {
        return names[0].clone();
    }
    let stripped: Vec<String> = names.iter().map(|n| strip_archive_extension(n)).collect();
    let mut prefix_chars: Vec<char> = stripped[0].chars().collect();
    for s in &stripped[1..] {
        let cur: Vec<char> = s.chars().collect();
        let max_len = prefix_chars.len().min(cur.len());
        let mut j = 0;
        while j < max_len
            && prefix_chars[j].to_lowercase().next() == cur[j].to_lowercase().next()
        {
            j += 1;
        }
        prefix_chars.truncate(j);
        if prefix_chars.is_empty() {
            break;
        }
    }
    let prefix: String = prefix_chars.into_iter().collect();
    let cleaned = prefix
        .trim_end_matches(|c: char| " _-.第[(（【".contains(c))
        .trim();
    if cleaned.chars().count() >= 2 {
        format!("{cleaned} (合集·{}包)", names.len())
    } else {
        format!("{} 等 {} 个压缩包", stripped[0], names.len())
    }
}

pub fn resolve_selection_or_collection<T: Clone, F: Fn(&T) -> String>(
    items: &[T],
    name_of: &F,
) -> Result<ResolvedArchivePlan<T>, String> {
    if items.is_empty() {
        return Err("未选择任何文件".to_string());
    }
    if items.len() == 1 {
        let single = resolve_single_or_split(items, name_of)?;
        return Ok(ResolvedArchivePlan {
            display_name: single.display_name.clone(),
            is_multi_archive_collection: false,
            groups: vec![single],
        });
    }

    match resolve_single_or_split(items, name_of) {
        Ok(split) => {
            let title = format!("{} ({}卷)", split.display_name, split.ordered_items.len());
            Ok(ResolvedArchivePlan {
                display_name: title,
                is_multi_archive_collection: false,
                groups: vec![split],
            })
        }
        Err(split_err) => {
            let grouped = group_directory_archives(items, name_of, &|_| 0);
            let total: usize = grouped.iter().map(|g| g.items.len()).sum();
            if grouped.len() >= 2 && total == items.len() {
                let mut resolved_groups = Vec::with_capacity(grouped.len());
                for g in grouped {
                    resolved_groups.push(resolve_single_or_split(&g.items, name_of)?);
                }
                let names: Vec<String> = resolved_groups
                    .iter()
                    .map(|g| g.display_name.clone())
                    .collect();
                return Ok(ResolvedArchivePlan {
                    display_name: build_collection_display_name(&names),
                    is_multi_archive_collection: true,
                    groups: resolved_groups,
                });
            }
            Err(split_err)
        }
    }
}

fn norm_key(p: &Path) -> String {
    let abs = std::fs::canonicalize(p).unwrap_or_else(|_| p.to_path_buf());
    abs.to_string_lossy().to_lowercase()
}

/// Automatically discovers sibling split parts when a single part is opened on desktop,
/// and expands dropped folders into their contained archives.
pub fn expand_local_paths_with_siblings(paths: &[PathBuf]) -> Vec<PathBuf> {
    let mut expanded = Vec::new();
    let mut seen = HashSet::new();

    let mut push_unique = |p: PathBuf| {
        let k = norm_key(&p);
        if seen.insert(k) {
            expanded.push(p);
        }
    };

    for raw in paths {
        if !raw.exists() {
            continue;
        }
        if raw.is_dir() {
            if let Ok(rd) = std::fs::read_dir(raw) {
                let files: Vec<PathBuf> = rd
                    .flatten()
                    .map(|e| e.path())
                    .filter(|p| {
                        p.is_file()
                            && p.file_name()
                                .and_then(|n| n.to_str())
                                .map(is_archive_or_split_file)
                                .unwrap_or(false)
                    })
                    .collect();
                let groups = group_directory_archives(
                    &files,
                    &|p| {
                        p.file_name()
                            .and_then(|n| n.to_str())
                            .unwrap_or("")
                            .to_string()
                    },
                    &|p| p.metadata().map(|m| m.len()).unwrap_or(0),
                );
                for g in groups {
                    for f in g.items {
                        push_unique(f);
                    }
                }
            }
            continue;
        }

        let fname = raw
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("")
            .to_string();
        if paths.len() == 1 || is_likely_split_part(&fname) {
            if let Some(parent) = raw.parent() {
                if let Ok(rd) = std::fs::read_dir(parent) {
                    let siblings: Vec<PathBuf> = rd
                        .flatten()
                        .map(|e| e.path())
                        .filter(|p| {
                            p.is_file()
                                && p.file_name()
                                    .and_then(|n| n.to_str())
                                    .map(is_archive_or_split_file)
                                    .unwrap_or(false)
                        })
                        .collect();
                    let groups = group_directory_archives(
                        &siblings,
                        &|p| {
                            p.file_name()
                                .and_then(|n| n.to_str())
                                .unwrap_or("")
                                .to_string()
                        },
                        &|p| p.metadata().map(|m| m.len()).unwrap_or(0),
                    );
                    let target_k = norm_key(raw);
                    if let Some(matched) = groups
                        .into_iter()
                        .find(|g| g.items.len() > 1 && g.items.iter().any(|f| norm_key(f) == target_k))
                    {
                        for f in matched.items {
                            push_unique(f);
                        }
                        continue;
                    }
                }
            }
        }
        push_unique(raw.clone());
    }

    expanded
}
