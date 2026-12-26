use std::cmp::Ordering;

use crate::models::{ImageEntry, SortType};

fn cn_digit(c: char) -> Option<u64> {
    match c {
        '零' | '〇' => Some(0),
        '一' | '壹' => Some(1),
        '二' | '两' | '兩' | '贰' | '貳' => Some(2),
        '三' | '叁' | '參' => Some(3),
        '四' | '肆' => Some(4),
        '五' | '伍' => Some(5),
        '六' | '陆' | '陸' => Some(6),
        '七' | '柒' => Some(7),
        '八' | '捌' => Some(8),
        '九' | '玖' => Some(9),
        _ => None,
    }
}

fn cn_unit(c: char) -> Option<u64> {
    match c {
        '十' | '拾' => Some(10),
        '百' | '佰' => Some(100),
        '千' | '仟' => Some(1000),
        '万' | '萬' => Some(10_000),
        _ => None,
    }
}

fn is_cn_num_char(c: char) -> bool {
    cn_digit(c).is_some() || cn_unit(c).is_some()
}

pub fn parse_chinese_numeral(chars: &[char]) -> Option<u64> {
    if chars.is_empty() {
        return None;
    }
    if chars.iter().all(|&c| cn_digit(c).is_some()) {
        let mut res = 0u64;
        for &c in chars {
            res = res.saturating_mul(10).saturating_add(cn_digit(c)?);
        }
        return Some(res);
    }

    let mut total = 0u64;
    let mut section = 0u64;
    let mut number = 0u64;
    let mut has_val = false;

    for &c in chars {
        if let Some(d) = cn_digit(c) {
            number = d;
            has_val = true;
        } else if let Some(u) = cn_unit(c) {
            has_val = true;
            if u == 10_000 {
                let s = section.saturating_add(number);
                let s = if s == 0 { 1 } else { s };
                total = total.saturating_add(s.saturating_mul(u));
                section = 0;
                number = 0;
            } else {
                let factor = if number == 0 && u == 10 && section == 0 {
                    1
                } else {
                    number
                };
                section = section.saturating_add(factor.saturating_mul(u));
                number = 0;
            }
        } else {
            return None;
        }
    }

    if has_val {
        Some(total.saturating_add(section).saturating_add(number))
    } else {
        None
    }
}

fn read_flexible_number(chars: &[char], start: usize) -> (Option<u64>, usize) {
    let n = chars.len();
    if chars[start].is_ascii_digit() {
        let mut end = start;
        while end < n && chars[end].is_ascii_digit() {
            end += 1;
        }
        let s: String = chars[start..end].iter().collect();
        return (s.parse::<u64>().ok(), end);
    }
    if is_cn_num_char(chars[start]) {
        let mut end = start;
        while end < n && is_cn_num_char(chars[end]) {
            end += 1;
        }
        return (parse_chinese_numeral(&chars[start..end]), end);
    }
    (None, start)
}

fn compare_ascii_num_chunks(a: &[char], b: &[char]) -> Ordering {
    let nz_a = a.iter().position(|&c| c != '0').unwrap_or(a.len());
    let nz_b = b.iter().position(|&c| c != '0').unwrap_or(b.len());
    let sig_a = &a[nz_a..];
    let sig_b = &b[nz_b..];
    match sig_a.len().cmp(&sig_b.len()) {
        Ordering::Equal => {}
        ord => return ord,
    }
    for (&ca, &cb) in sig_a.iter().zip(sig_b.iter()) {
        match ca.cmp(&cb) {
            Ordering::Equal => {}
            ord => return ord,
        }
    }
    a.len().cmp(&b.len())
}

/// Natural order comparison supporting Arabic digits (01 < 2 < 10)
/// and Chinese numerals (第一章 < 第二章 < 第十章 < 第十一章 < 第二十三章).
pub fn natural_compare(a: &str, b: &str) -> Ordering {
    if a == b {
        return Ordering::Equal;
    }
    let ca: Vec<char> = a.chars().collect();
    let cb: Vec<char> = b.chars().collect();
    let (la, lb) = (ca.len(), cb.len());
    let (mut ia, mut ib) = (0usize, 0usize);

    while ia < la && ib < lb {
        let xa = ca[ia];
        let xb = cb[ib];

        if xa.is_ascii_digit() && xb.is_ascii_digit() {
            let sa = ia;
            while ia < la && ca[ia].is_ascii_digit() {
                ia += 1;
            }
            let sb = ib;
            while ib < lb && cb[ib].is_ascii_digit() {
                ib += 1;
            }
            let ord = compare_ascii_num_chunks(&ca[sa..ia], &cb[sb..ib]);
            if ord != Ordering::Equal {
                return ord;
            }
            continue;
        }

        let num_a = xa.is_ascii_digit() || is_cn_num_char(xa);
        let num_b = xb.is_ascii_digit() || is_cn_num_char(xb);
        if num_a && num_b {
            let (va, na) = read_flexible_number(&ca, ia);
            let (vb, nb) = read_flexible_number(&cb, ib);
            if let (Some(va), Some(vb)) = (va, vb) {
                if va != vb {
                    return va.cmp(&vb);
                }
                ia = na;
                ib = nb;
                continue;
            }
        }

        let la_ch = xa.to_lowercase().next().unwrap_or(xa);
        let lb_ch = xb.to_lowercase().next().unwrap_or(xb);
        if la_ch != lb_ch {
            return la_ch.cmp(&lb_ch);
        }
        ia += 1;
        ib += 1;
    }

    (la - ia).cmp(&(lb - ib))
}

fn compare_entries_name_asc(a: &ImageEntry, b: &ImageEntry) -> Ordering {
    natural_compare(&a.folder, &b.folder)
        .then_with(|| natural_compare(&a.name, &b.name))
        .then_with(|| a.archive_index.cmp(&b.archive_index))
}

pub fn sort_image_entries(entries: &[ImageEntry], sort_type: SortType) -> Vec<ImageEntry> {
    let mut out = entries.to_vec();
    match sort_type {
        SortType::NameAsc => out.sort_by(compare_entries_name_asc),
        SortType::NameDesc => out.sort_by(|a, b| compare_entries_name_asc(b, a)),
        SortType::TimeAsc => out.sort_by(|a, b| {
            a.last_modified
                .cmp(&b.last_modified)
                .then_with(|| compare_entries_name_asc(a, b))
        }),
        SortType::TimeDesc => out.sort_by(|a, b| {
            b.last_modified
                .cmp(&a.last_modified)
                .then_with(|| compare_entries_name_asc(a, b))
        }),
    }
    out
}
