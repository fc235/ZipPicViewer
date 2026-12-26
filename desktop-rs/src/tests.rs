use std::fs::File;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use tempfile::TempDir;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipWriter};

use crate::archive_reader::{open_archives_auto, ArchiveError};
use crate::episode_detector::detect_episodes;
use crate::models::{EpisodeRule, ImageEntry, RecentArchive, SortType};
use crate::natural_sort::{natural_compare, sort_image_entries};
use crate::storage::{
    DesktopPrefsStore, PrivateSpaceCrypto, PrivateSpaceSession, SecretTapDetector,
};

fn split_file(src: &Path, out_dir: &Path, base_name: &str, chunk_size: usize) -> Vec<PathBuf> {
    let data = std::fs::read(src).unwrap();
    let mut parts = Vec::new();
    let mut offset = 0usize;
    let mut idx = 1usize;
    while offset < data.len() {
        let end = (offset + chunk_size).min(data.len());
        let p = out_dir.join(format!("{base_name}.{idx:03}"));
        std::fs::write(&p, &data[offset..end]).unwrap();
        parts.push(p);
        offset = end;
        idx += 1;
    }
    parts
}

#[test]
fn chinese_and_arabic_natural_sort() {
    let mut names = vec![
        "文件第十章.zip",
        "文件第二章.zip",
        "文件第二十三章.zip",
        "文件第一章.zip",
        "文件第十一章.zip",
        "文件第三章.zip",
    ];
    names.sort_by(|a, b| natural_compare(a, b));
    assert_eq!(
        names,
        vec![
            "文件第一章.zip",
            "文件第二章.zip",
            "文件第三章.zip",
            "文件第十章.zip",
            "文件第十一章.zip",
            "文件第二十三章.zip",
        ]
    );
}

#[test]
fn split_zip_auto_discovers_siblings_and_reads_end_to_end() {
    let td = TempDir::new().unwrap();
    let raw1: Vec<u8> = (0..18_000u32).map(|i| ((i * 37 + 13) & 0xFF) as u8).collect();
    let raw2: Vec<u8> = (0..18_000u32).map(|i| ((i * 71 + 5) & 0xFF) as u8).collect();

    let origin = td.path().join("orig.zip");
    {
        let f = File::create(&origin).unwrap();
        let mut zw = ZipWriter::new(f);
        let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
        zw.start_file("01.jpg", opts).unwrap();
        zw.write_all(&raw1).unwrap();
        zw.start_file("02.png", opts).unwrap();
        zw.write_all(&raw2).unwrap();
        zw.finish().unwrap();
    }

    let split_dir = td.path().join("split");
    std::fs::create_dir_all(&split_dir).unwrap();
    let parts = split_file(&origin, &split_dir, "album.zip", 12_000);
    assert!(parts.len() >= 3);

    // Open ONLY the first part -> automatically discovers all sibling volumes
    let res = open_archives_auto(&[parts[0].clone()], None, None, &[], true).unwrap();
    assert_eq!(res.ordered_paths.len(), parts.len());
    let imgs = sort_image_entries(res.reader.list_images(), SortType::NameAsc);
    assert_eq!(imgs.len(), 2);
    assert_eq!(res.reader.read_entry_bytes(&imgs[0]).unwrap(), raw1);
    assert_eq!(res.reader.read_entry_bytes(&imgs[1]).unwrap(), raw2);
}

#[test]
fn password_book_auto_unlocks_aes256_zip_and_falls_back_when_unmatched() {
    let td = TempDir::new().unwrap();
    let raw1: Vec<u8> = (0..8_000u32).map(|i| ((i * 19 + 3) & 0xFF) as u8).collect();
    let secret = "BookPwd#2026";

    let zpath = td.path().join("locked_aes.zip");
    {
        let f = File::create(&zpath).unwrap();
        let mut zw = ZipWriter::new(f);
        let opts = SimpleFileOptions::default()
            .compression_method(CompressionMethod::Deflated)
            .with_aes_encryption(zip::AesMode::Aes256, secret);
        zw.start_file("cover.jpg", opts).unwrap();
        zw.write_all(&raw1).unwrap();
        zw.finish().unwrap();
    }

    // 1. No password & empty book -> prompts password
    let err = open_archives_auto(&[zpath.clone()], None, None, &[], false)
        .err()
        .expect("should require password");
    match err {
        ArchiveError::PasswordRequired {
            is_wrong_password, ..
        } => assert!(!is_wrong_password),
        other => panic!("unexpected error: {other}"),
    }

    // 2. Password book has matching password -> unlocks automatically!
    let book = vec![
        "123456".to_string(),
        "wrong_pwd".to_string(),
        secret.to_string(),
        "another".to_string(),
    ];
    let ok = open_archives_auto(&[zpath.clone()], None, None, &book, false).unwrap();
    assert!(ok.matched_from_password_book);
    assert_eq!(ok.matched_password.as_deref(), Some(secret));
    let imgs = ok.reader.list_images();
    assert_eq!(imgs.len(), 1);
    assert_eq!(ok.reader.read_entry_bytes(&imgs[0]).unwrap(), raw1);

    // 3. Password book has only wrong passwords -> prompts user with clear book-tried notice
    let wrong_book = vec!["aaa".to_string(), "bbb".to_string()];
    let err2 = open_archives_auto(&[zpath], None, None, &wrong_book, false)
        .err()
        .expect("should fail after trying book");
    match err2 {
        ArchiveError::PasswordRequired {
            is_wrong_password,
            message,
        } => {
            assert!(!is_wrong_password);
            assert!(message.contains("密码本"));
        }
        other => panic!("unexpected error: {other}"),
    }
}

#[test]
fn multi_archive_merge_chinese_chapters_and_smart_episodes() {
    let td = TempDir::new().unwrap();
    let d = td.path().join("chapters");
    std::fs::create_dir_all(&d).unwrap();

    let make_zip = |name: &str, byte: u8| {
        let p = d.join(name);
        let f = File::create(&p).unwrap();
        let mut zw = ZipWriter::new(f);
        zw.start_file("001.png", SimpleFileOptions::default()).unwrap();
        zw.write_all(&vec![byte; 512]).unwrap();
        zw.finish().unwrap();
        p
    };

    let z1 = make_zip("文件第一章.zip", 11);
    let z2 = make_zip("文件第二章.zip", 22);
    let z10 = make_zip("文件第十章.zip", 33);

    let res = open_archives_auto(&[z10, z2, z1], None, None, &[], false).unwrap();
    let imgs = sort_image_entries(res.reader.list_images(), SortType::NameAsc);
    let folders: Vec<&str> = imgs.iter().map(|e| e.folder.as_str()).collect();
    assert_eq!(folders, vec!["文件第一章", "文件第二章", "文件第十章"]);
    assert_eq!(res.reader.read_entry_bytes(&imgs[0]).unwrap()[0], 11);
    assert_eq!(res.reader.read_entry_bytes(&imgs[1]).unwrap()[0], 22);
    assert_eq!(res.reader.read_entry_bytes(&imgs[2]).unwrap()[0], 33);

    let eps = detect_episodes(&imgs, EpisodeRule::Auto);
    let titles: Vec<&str> = eps.groups.iter().map(|g| g.title.as_str()).collect();
    assert_eq!(titles, vec!["文件第一章", "文件第二章", "文件第十章"]);
}

#[test]
fn private_space_security_taps_timeout_and_password_book_store() {
    // 1. Salted hash
    let (s1, h1) = PrivateSpaceCrypto::hash_password("secret99", None);
    let (s2, h2) = PrivateSpaceCrypto::hash_password("secret99", None);
    assert_ne!(s1, s2);
    assert_ne!(h1, h2);
    assert!(PrivateSpaceCrypto::verify_password("secret99", &s1, &h1));
    assert!(!PrivateSpaceCrypto::verify_password("wrong", &s1, &h1));

    // 2. 5 taps within 3s
    let base = Instant::now();
    let mut det = SecretTapDetector::new(5, 3.0);
    assert!(!det.record_tap(base));
    assert!(!det.record_tap(base + Duration::from_millis(500)));
    assert!(!det.record_tap(base + Duration::from_millis(1000)));
    assert!(!det.record_tap(base + Duration::from_millis(1500)));
    assert!(det.record_tap(base + Duration::from_millis(2400)));
    assert!(!det.record_tap(base + Duration::from_millis(2500)));

    // 3. 20s background timeout
    let mut sess = PrivateSpaceSession::new();
    sess.unlock(true);
    sess.on_app_backgrounded(base);
    assert!(!sess.on_app_foregrounded(base + Duration::from_secs(19)));
    assert!(sess.is_unlocked);
    sess.on_app_backgrounded(base + Duration::from_secs(30));
    assert!(sess.on_app_foregrounded(base + Duration::from_secs(50)));
    assert!(!sess.is_unlocked);

    // 4. Dual-space history + Password Book persistence
    let td = TempDir::new().unwrap();
    let cfg = td.path().join("cfg.json");
    let mut store = DesktopPrefsStore::new(Some(cfg.clone()));
    assert_eq!(store.add_passwords_to_book(["pwd1", "pwd2", "pwd1", "  "]), 2);
    assert_eq!(store.get_password_book(), vec!["pwd2", "pwd1"]);
    store.remove_password_from_book("pwd1");
    assert_eq!(store.get_password_book(), vec!["pwd2"]);

    let r1 = RecentArchive {
        key: "k1".to_string(),
        paths: vec!["a.zip".to_string()],
        display_name: "a.zip".to_string(),
        last_opened: 100,
        image_count: 5,
        last_page: 2,
    };
    store.upsert_recent_archive(r1.clone(), false);
    assert_eq!(store.get_recent_archives(false).len(), 1);
    assert_eq!(store.get_recent_archives(true).len(), 0);
    store.move_recent_archive(r1, true);
    assert_eq!(store.get_recent_archives(false).len(), 0);
    assert_eq!(store.get_recent_archives(true).len(), 1);

    // Reload from disk to verify persistence
    let reloaded = DesktopPrefsStore::new(Some(cfg));
    assert_eq!(reloaded.get_password_book(), vec!["pwd2"]);
    assert_eq!(reloaded.get_recent_archives(true).len(), 1);

    // Verify smart episode semantic prefix grouping
    let entries: Vec<ImageEntry> = ["海边_01.jpg", "海边_02.jpg", "森林_01.jpg", "森林_02.jpg"]
        .iter()
        .enumerate()
        .map(|(i, n)| ImageEntry {
            id: n.to_string(),
            display_path: n.to_string(),
            name: n.to_string(),
            folder: String::new(),
            size: 100,
            last_modified: 0,
            archive_index: i,
        })
        .collect();
    let ep = detect_episodes(&entries, EpisodeRule::Auto);
    assert_eq!(ep.groups.len(), 2);
}
