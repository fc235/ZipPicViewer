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

// Run once per input so callers can control file caching outside of the timed work.
#[test]
#[ignore = "设置 VIEWER_BENCH_ARCHIVE 为含至少 37 张图片的压缩包绝对路径"]
fn benchmark_archive_path() {
    use crate::image_loader::AsyncImageCache;
    use std::sync::Arc;

    let path =
        PathBuf::from(std::env::var_os("VIEWER_BENCH_ARCHIVE").expect("VIEWER_BENCH_ARCHIVE"));
    let ctx = egui::Context::default();
    let start = Instant::now();
    let opened = open_archives_auto(&[path], None, None, &[], false).unwrap();
    let open = start.elapsed();
    let entries = sort_image_entries(opened.reader.list_images(), SortType::NameAsc);
    assert!(entries.len() > 36);
    let episodes = detect_episodes(&entries, EpisodeRule::Auto);
    assert!(!episodes.groups.is_empty());
    let sort_group = start.elapsed() - open;
    let reader: Arc<dyn crate::archive_reader::ArchiveReader> = Arc::from(opened.reader);
    let mut cache = AsyncImageCache::new(reader.clone(), ctx.clone());
    let wait_for_page = |cache: &mut AsyncImageCache, entry: &ImageEntry| {
        let request = Instant::now();
        loop {
            cache.poll_uploads(&ctx);
            if let Some(texture) = cache.get_full(entry) {
                return texture.expect("page failed to decode").size();
            }
            assert!(request.elapsed() < Duration::from_secs(60));
            std::thread::sleep(Duration::from_millis(1));
        }
    };
    let first_size = wait_for_page(&mut cache, &entries[0]);
    let first = start.elapsed();
    for entry in &entries[..36] {
        cache.get_thumb(entry);
    }
    let jump_start = Instant::now();
    let last_size = wait_for_page(&mut cache, entries.last().unwrap());
    let jump = jump_start.elapsed();
    let to_last = start.elapsed();
    // New full-size texture. In a solid archive this page may already have
    // passed through the same decoder on the way to the last image.
    let back_start = Instant::now();
    wait_for_page(&mut cache, &entries[entries.len() - 2]);
    let back = back_start.elapsed();
    cache.shutdown_and_wait();
    let ms = |t: Duration| t.as_secs_f64() * 1_000.0;
    println!(
        "pages={} first={first_size:?} last={last_size:?} open_ms={:.3} sort_group_ms={:.3} first_ms={:.3} jump_ms={:.3} to_last_ms={:.3} back_ms={:.3}",
        entries.len(), ms(open), ms(sort_group), ms(first), ms(jump), ms(to_last), ms(back)
    );

    // Optional correctness check outside the timed section. Reverse order also
    // exercises reads from earlier pages in the decoded prefix of a solid block.
    if let Some(reference) = std::env::var_os("VIEWER_BENCH_REFERENCE") {
        let reference = open_archives_auto(&[reference.into()], None, None, &[], false).unwrap();
        let expected = sort_image_entries(reference.reader.list_images(), SortType::NameAsc);
        assert_eq!(entries.len(), expected.len());
        for (entry, original) in entries.iter().zip(&expected).rev() {
            assert_eq!(entry.display_path, original.display_path);
            let bytes = reader.read_entry_bytes(entry).expect("cannot read page");
            let other = reference.reader.read_entry_bytes(original).expect("cannot read reference");
            assert!(bytes == other, "page differs: {}", entry.display_path);
        }
        println!("verified {} pages against reference", entries.len());
    }
}

#[test]
#[ignore = "性能基准，使用 cargo test --release benchmark_large_album -- --ignored --nocapture"]
fn benchmark_large_album() {
    use crate::image_loader::AsyncImageCache;
    use std::sync::Arc;

    let dir = TempDir::new().unwrap();
    let path = dir.path().join("album.cbz");
    let mut zip = ZipWriter::new(std::io::BufWriter::new(File::create(&path).unwrap()));
    let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
    let mut bytes = Vec::new();
    let img = image::RgbImage::from_fn(1920, 1280, |x, y| {
        image::Rgb([x as u8, y as u8, (x ^ y) as u8])
    });
    image::codecs::jpeg::JpegEncoder::new(&mut bytes).encode_image(&img).unwrap();
    for i in 0..10_000 {
        zip.start_file(format!("page_{i:05}.jpg"), opts).unwrap();
        zip.write_all(&bytes).unwrap();
    }
    zip.finish().unwrap().flush().unwrap();
    println!("10,000 JPEGs, {} MiB", path.metadata().unwrap().len() >> 20);
    for _ in 0..3 {
        let start = Instant::now();
        let opened = open_archives_auto(std::slice::from_ref(&path), None, None, &[], false).unwrap();
        let index = start.elapsed();
        let entries = sort_image_entries(opened.reader.list_images(), SortType::NameAsc);
        let episodes = detect_episodes(&entries, EpisodeRule::Auto);
        assert_eq!(entries.len(), 10_000);
        assert!(!episodes.groups.is_empty());
        let sort_group = start.elapsed() - index;
        let ctx = egui::Context::default();
        let mut cache = AsyncImageCache::new(Arc::from(opened.reader), ctx.clone());
        for e in &entries[..36] {
            cache.get_thumb(e);
        }
        let jump = Instant::now();
        let target = &entries[9_999];
        loop {
            cache.poll_uploads(&ctx);
            if let Some(result) = cache.get_full(target) {
                assert_eq!(result.unwrap().size(), [1920, 1280]);
                break;
            }
            assert!(jump.elapsed() < Duration::from_secs(60));
            std::thread::sleep(Duration::from_millis(1));
        }
        println!("index {index:?}, sort+group {sort_group:?}, jump {:?}", jump.elapsed());
        cache.shutdown_and_wait();
    }
}

#[test]
fn parallel_zip_reads_keep_independent_positions_across_volumes() {
    let dir = TempDir::new().unwrap();
    let path = dir.path().join("parallel.zip");
    let mut zip = ZipWriter::new(File::create(&path).unwrap());
    let mut pages = Vec::new();
    let mut rng = rand::thread_rng();
    for idx in 0..12 {
        let method = if idx % 2 == 0 {
            CompressionMethod::Deflated
        } else {
            CompressionMethod::Stored
        };
        zip.start_file(
            format!("目录/{idx}.jpg"),
            SimpleFileOptions::default().compression_method(method),
        ).unwrap();
        let mut data = vec![0u8; 140_000 + idx * 71];
        rand::RngCore::fill_bytes(&mut rng, &mut data);
        zip.write_all(&data).unwrap();
        pages.push(data);
    }
    drop(zip.finish().unwrap());

    let parts = split_file(&path, dir.path(), "parallel.zip", 110_500);
    for paths in [vec![path], parts] {
        let opened = open_archives_auto(&paths, None, None, &[], false).unwrap();
        let reader = &opened.reader;
        let images = reader.list_images();
        assert_eq!(images.len(), pages.len());
        let pages = &pages;
        std::thread::scope(|scope| {
            for worker in 0..4 {
                scope.spawn(move || {
                    for i in 0..images.len() {
                        let index = (worker + i * 7) % images.len();
                        assert_eq!(images[index].size as usize, pages[index].len());
                        assert!(reader.read_entry_bytes(&images[index]).unwrap() == pages[index]);
                    }
                });
            }
        });
    }
}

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
fn seven_z_solid_pages_survive_skipped_files_duplicate_names_and_split_reads() {
    use sevenz_rust::{SeqReader, SevenZArchiveEntry, SevenZWriter, SourceReader};

    let dir = TempDir::new().unwrap();
    let path = dir.path().join("solid.7z");
    let mut writer = SevenZWriter::create(&path).unwrap();
    let mut entry = SevenZArchiveEntry::new();
    entry.name = "empty.png".into();
    writer.push_archive_entry::<&[u8]>(entry, None).unwrap();
    let pages = [vec![1; 13001], vec![2; 901], vec![3; 322], vec![4; 5012]];
    for pair in pages.chunks_exact(2) {
        let entries = ["目录/same.jpg", "notes.txt", "__MACOSX/a.png", "目录/same.jpg"]
            .map(|path| {
                let mut e = SevenZArchiveEntry::new();
                e.name = path.to_string();
                e.has_stream = true;
                e
            });
        let sources = [pair[0].as_slice(), b"notes", b"skip", pair[1].as_slice()]
            .map(SourceReader::new);
        writer
            .push_archive_entries(entries.into(), SeqReader::new(sources.into()))
            .unwrap();
    }
    drop(writer.finish().unwrap());
    let parts = split_file(&path, dir.path(), "split.7z", 43);
    assert!(parts.len() > 2);
    for paths in [vec![path], parts] {
        let opened = open_archives_auto(&paths, None, None, &[], false).unwrap();
        let reader = &opened.reader;
        let entries = reader.list_images();
        assert_eq!(entries.len(), 5);
        let empty = entries.iter().find(|e| e.name == "empty.png").unwrap();
        assert!(reader.read_entry_bytes(empty).unwrap().is_empty());
        let images: Vec<_> = entries.iter().filter(|e| e.name == "same.jpg").collect();
        assert_eq!(images.len(), 4);
        assert_ne!(images[0].id, images[1].id);
        assert_eq!(reader.read_entry_bytes(images[0]).unwrap(), pages[0]);
        assert_eq!(reader.read_entry_bytes(images[2]).unwrap(), pages[2]);
        let (images, pages) = (&images, &pages);
        std::thread::scope(|scope| {
            for worker in 0..4 {
                scope.spawn(move || {
                    for step in 0..12 {
                        let i = (3 * step + worker) % 4;
                        assert_eq!(reader.read_entry_bytes(images[i]).unwrap(), pages[i]);
                    }
                });
            }
        });
    }
}

#[test]
fn seven_z_opens_before_reading_independent_image_blocks() {
    use sevenz_rust::{SevenZArchiveEntry, SevenZWriter};
    use std::io::{Seek, SeekFrom};

    let dir = TempDir::new().unwrap();
    let path = dir.path().join("independent.cb7");
    let mut writer = SevenZWriter::create(&path).unwrap();
    for (name, data) in [("a.jpg", b"first"), ("b.jpg", b"other")] {
        let mut e = SevenZArchiveEntry::new();
        e.name = name.to_owned();
        writer.push_archive_entry(e, Some(data.as_slice())).unwrap();
    }
    drop(writer.finish().unwrap());
    // Damage only the first packed stream. The second page is independently decodable.
    let mut file = File::options().write(true).open(&path).unwrap();
    file.seek(SeekFrom::Start(32)).unwrap();
    file.write_all(&[0; 6]).unwrap();
    drop(file);
    let opened = open_archives_auto(&[path], None, None, &[], false).unwrap();
    let entries = opened.reader.list_images();
    assert_eq!(entries.len(), 2);
    assert_eq!(opened.reader.read_entry_bytes(&entries[1]).unwrap(), b"other");
    assert!(opened.reader.read_entry_bytes(&entries[0]).is_none());
}

#[test]
fn seven_z_encrypted_data_and_headers_prompt_before_listing_and_support_split_volumes() {
    use sevenz_rust::{AesEncoderOptions, SevenZArchiveEntry, SevenZMethod, SevenZWriter};
    let dir = TempDir::new().unwrap();
    let secret = "test-password";
    for encrypted_header in [false, true] {
        let path = dir.path().join(format!("encrypted-{encrypted_header}.7z"));
        let mut writer = SevenZWriter::create(&path).unwrap();
        writer.set_encrypt_header(encrypted_header);
        writer.set_content_methods(vec![
            AesEncoderOptions::new(secret.into()).into(),
            SevenZMethod::LZMA2.into(),
        ]);
        let mut e = SevenZArchiveEntry::new();
        e.name = "page.jpg".into();
        writer.push_archive_entry(e, Some(&b"page data"[..])).unwrap();
        drop(writer.finish().unwrap());
        let parts = split_file(&path, dir.path(), "locked.7z", 71);
        assert!(parts.len() > 1);
        for pwd in [None, Some("incorrect")] {
            let err = open_archives_auto(&parts, pwd, None, &[], false).err().unwrap();
            assert!(matches!(err, ArchiveError::PasswordRequired { is_wrong_password, .. }
                if is_wrong_password == pwd.is_some()), "{err}");
        }
        let opened = open_archives_auto(&parts, None, None, &[secret.into()], false).unwrap();
        assert!(opened.matched_from_password_book);
        let page = &opened.reader.list_images()[0];
        assert_eq!(opened.reader.read_entry_bytes(page).unwrap(), b"page data");
    }
}

#[test]
fn tar_reads_only_requested_pages_and_rejects_truncated_entries() {
    use std::io::{Seek, SeekFrom};

    let dir = TempDir::new().unwrap();
    let path = dir.path().join("album.tar");
    let mut tar = tar::Builder::new(File::create(&path).unwrap());
    let mut header = tar::Header::new_gnu();
    header.set_size(4);
    tar.append_data(&mut header, "cover.jpg", &b"old!"[..])
        .unwrap();
    drop(tar.into_inner().unwrap());

    let paths = std::slice::from_ref(&path);
    let opened = open_archives_auto(paths, None, None, &[], false).unwrap();
    let entry = &opened.reader.list_images()[0];
    let mut file = File::options().write(true).open(&path).unwrap();
    file.seek(SeekFrom::Start(512)).unwrap();
    file.write_all(b"new!").unwrap();
    assert_eq!(opened.reader.read_entry_bytes(entry).unwrap(), b"new!");
    file.set_len(514).unwrap();
    assert!(opened.reader.read_entry_bytes(entry).is_none());
    assert!(open_archives_auto(paths, None, None, &[], false).is_err());
}

#[test]
fn tar_and_tgz_keep_page_identity_across_split_headers_and_data() {
    use flate2::{write::GzEncoder, Compression};

    let dir = TempDir::new().unwrap();
    let path = dir.path().join("album.tar");
    let mut tar = tar::Builder::new(Vec::new());
    let long_name = format!("目录/{}.jpg", "a".repeat(128));
    let pages = [vec![1; 5011], vec![2; 8083], vec![3; 3001]];
    for (name, bytes) in [
        ("readme.txt", &b"skip"[..]),
        ("same.png", &pages[0]),
        ("__MACOSX/hidden.png", &b"skip"[..]),
        (long_name.as_str(), &pages[1]),
        ("same.png", &pages[2]),
    ] {
        let mut header = tar::Header::new_gnu();
        header.set_size(bytes.len() as u64);
        header.set_mtime(1700000000);
        tar.append_data(&mut header, name, bytes).unwrap();
    }
    let data = tar.into_inner().unwrap();
    std::fs::write(&path, &data).unwrap();
    let parts = split_file(&path, dir.path(), "pages.tar", 1237);
    let gzip = dir.path().join("compressed.tgz");
    let mut encoder = GzEncoder::new(File::create(&gzip).unwrap(), Compression::fast());
    encoder.write_all(&data).unwrap();
    drop(encoder.finish().unwrap());
    let gz_parts = split_file(&gzip, dir.path(), "other.tar.gz", 85);
    assert!(gz_parts.len() > 1);

    for paths in [vec![path], parts, vec![gzip], gz_parts] {
        let opened = open_archives_auto(&paths, None, None, &[], false).unwrap();
        let reader = &opened.reader;
        let entries = reader.list_images();
        assert_eq!(entries.len(), 3);
        assert_eq!(entries[1].display_path, long_name);
        assert_ne!(entries[0].id, entries[2].id);
        let pages = &pages;
        std::thread::scope(|scope| {
            for worker in 0..4 {
                scope.spawn(move || {
                    for i in 0..12 {
                        let idx = (i + worker) % 3;
                        assert_eq!(entries[idx].last_modified, 1700000000);
                        assert_eq!(entries[idx].size as usize, pages[idx].len());
                        assert_eq!(reader.read_entry_bytes(&entries[idx]).unwrap(), pages[idx]);
                    }
                });
            }
        });
    }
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
