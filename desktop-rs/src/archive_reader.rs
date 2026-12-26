use std::collections::HashMap;
use std::fs::File;
use std::io::{self, BufReader, Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::{Arc, Mutex};

use chrono::{Local, NaiveDate, NaiveDateTime, TimeZone};
use encoding_rs::GB18030;
use flate2::read::GzDecoder;
use tempfile::TempDir;
use zip::result::ZipError;

use crate::models::ImageEntry;
use crate::split_volume::{
    expand_local_paths_with_siblings, resolve_selection_or_collection, strip_archive_extension,
    ResolvedArchivePlan, SplitKind,
};

#[derive(Debug, Clone)]
pub enum ArchiveError {
    PasswordRequired {
        is_wrong_password: bool,
        message: String,
    },
    IncompleteSplit(String),
    Other(String),
}

impl std::fmt::Display for ArchiveError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ArchiveError::PasswordRequired { message, .. } => write!(f, "{message}"),
            ArchiveError::IncompleteSplit(m) => write!(f, "{m}"),
            ArchiveError::Other(m) => write!(f, "{m}"),
        }
    }
}

impl std::error::Error for ArchiveError {}

pub struct OpenArchiveResult {
    pub reader: Box<dyn ArchiveReader>,
    pub ordered_paths: Vec<PathBuf>,
    pub matched_password: Option<String>,
    pub matched_from_password_book: bool,
}

pub trait ArchiveReader: Send + Sync {
    fn archive_name(&self) -> &str;
    fn list_images(&self) -> &[ImageEntry];
    fn read_entry_bytes(&self, entry: &ImageEntry) -> Option<Vec<u8>>;

    /// The viewer is closing this archive. Stop long-running reads at a safe boundary.
    fn cancel_pending_reads(&self) {}
}

pub fn is_supported_image(path: &str) -> bool {
    let norm = path.replace('\\', "/");
    if norm.ends_with('/') {
        return false;
    }
    for seg in norm.split('/') {
        if seg.eq_ignore_ascii_case("__MACOSX") {
            return false;
        }
    }
    let fname = norm.rsplit('/').next().unwrap_or("");
    if fname.is_empty() || fname.starts_with('.') {
        return false;
    }
    match fname.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() => matches!(
            ext.to_ascii_lowercase().as_str(),
            "jpg" | "jpeg" | "png" | "webp" | "gif" | "bmp" | "heic" | "heif" | "avif"
        ),
        _ => false,
    }
}

pub fn split_entry_path(path: &str) -> (String, String) {
    let norm = path.replace('\\', "/");
    let trimmed = norm.trim_start_matches('/');
    match trimmed.rsplit_once('/') {
        Some((folder, name)) => (folder.to_string(), name.to_string()),
        None => (String::new(), trimmed.to_string()),
    }
}

/// Virtual read-only seekable stream concatenating multiple split files without disk copying.
pub struct ConcatSeekableFile {
    files: Vec<File>,
    sizes: Vec<u64>,
    pub segment_offsets: Vec<u64>,
    pub total_size: u64,
    pos: u64,
}

impl ConcatSeekableFile {
    pub fn open(paths: &[PathBuf]) -> io::Result<Self> {
        let mut files = Vec::with_capacity(paths.len());
        let mut sizes = Vec::with_capacity(paths.len());
        let mut segment_offsets = Vec::with_capacity(paths.len());
        let mut acc = 0u64;
        for p in paths {
            let f = File::open(p)?;
            let sz = f.metadata()?.len();
            segment_offsets.push(acc);
            acc += sz;
            sizes.push(sz);
            files.push(f);
        }
        Ok(Self {
            files,
            sizes,
            segment_offsets,
            total_size: acc,
            pos: 0,
        })
    }
}

impl Read for ConcatSeekableFile {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.pos >= self.total_size || buf.is_empty() {
            return Ok(0);
        }
        let mut written = 0usize;
        let max_read = (self.total_size - self.pos).min(buf.len() as u64) as usize;

        // Binary search segment
        let mut lo = 0usize;
        let mut hi = self.files.len().saturating_sub(1);
        while lo < hi {
            let mid = (lo + hi + 1) / 2;
            if self.segment_offsets[mid] <= self.pos {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }

        let mut seg = lo;
        while written < max_read && seg < self.files.len() {
            let seg_off = self.pos - self.segment_offsets[seg];
            let seg_avail = self.sizes[seg].saturating_sub(seg_off);
            if seg_avail == 0 {
                seg += 1;
                continue;
            }
            let want = (max_read - written).min(seg_avail as usize);
            let f = &mut self.files[seg];
            f.seek(SeekFrom::Start(seg_off))?;
            let n = f.read(&mut buf[written..written + want])?;
            if n == 0 {
                break;
            }
            written += n;
            self.pos += n as u64;
            if n < want {
                // A short read can still leave us in the current volume.
                break;
            }
            seg += 1;
        }
        Ok(written)
    }
}

impl Seek for ConcatSeekableFile {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        let target: i128 = match pos {
            SeekFrom::Start(v) => v as i128,
            SeekFrom::Current(d) => self.pos as i128 + d as i128,
            SeekFrom::End(d) => self.total_size as i128 + d as i128,
        };
        if target < 0 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid seek to negative position",
            ));
        }
        self.pos = (target as u64).min(self.total_size);
        Ok(self.pos)
    }
}

/// Appends a patched in-memory Central Directory + EOCD tail for classic multi-disk `.z01/.z02/.zip`.
struct VirtualTailSeekableFile {
    base: ConcatSeekableFile,
    tail: Vec<u8>,
    pos: u64,
}

impl VirtualTailSeekableFile {
    fn total_len(&self) -> u64 {
        self.base.total_size + self.tail.len() as u64
    }
}

impl Read for VirtualTailSeekableFile {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let total = self.total_len();
        if self.pos >= total || buf.is_empty() {
            return Ok(0);
        }
        let want = (total - self.pos).min(buf.len() as u64) as usize;
        let mut written = 0usize;
        if self.pos < self.base.total_size {
            let n_base = want.min((self.base.total_size - self.pos) as usize);
            self.base.seek(SeekFrom::Start(self.pos))?;
            let n = self.base.read(&mut buf[..n_base])?;
            written += n;
            self.pos += n as u64;
        }
        if written < want && self.pos >= self.base.total_size {
            let tail_off = (self.pos - self.base.total_size) as usize;
            let n_tail = (want - written).min(self.tail.len().saturating_sub(tail_off));
            buf[written..written + n_tail]
                .copy_from_slice(&self.tail[tail_off..tail_off + n_tail]);
            written += n_tail;
            self.pos += n_tail as u64;
        }
        Ok(written)
    }
}

impl Seek for VirtualTailSeekableFile {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        let total = self.total_len();
        let target: i128 = match pos {
            SeekFrom::Start(v) => v as i128,
            SeekFrom::Current(d) => self.pos as i128 + d as i128,
            SeekFrom::End(d) => total as i128 + d as i128,
        };
        if target < 0 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "invalid seek to negative position",
            ));
        }
        self.pos = (target as u64).min(total);
        Ok(self.pos)
    }
}

enum ZipStream {
    Single(File),
    Concat(ConcatSeekableFile),
    PatchedSpanned(VirtualTailSeekableFile),
}

impl Read for ZipStream {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match self {
            ZipStream::Single(f) => f.read(buf),
            ZipStream::Concat(c) => c.read(buf),
            ZipStream::PatchedSpanned(v) => v.read(buf),
        }
    }
}

impl Seek for ZipStream {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        match self {
            ZipStream::Single(f) => f.seek(pos),
            ZipStream::Concat(c) => c.seek(pos),
            ZipStream::PatchedSpanned(v) => v.seek(pos),
        }
    }
}

fn decode_zip_name(raw: &[u8]) -> String {
    if let Ok(s) = std::str::from_utf8(raw) {
        return s.to_string();
    }
    let (cow, _, _) = GB18030.decode(raw);
    cow.into_owned()
}

fn zip_dt_to_ts(dt: Option<zip::DateTime>) -> i64 {
    let Some(d) = dt else { return 0 };
    let Some(date) = NaiveDate::from_ymd_opt(d.year() as i32, d.month() as u32, d.day() as u32) else {
        return 0;
    };
    let Some(naive) = date.and_hms_opt(d.hour() as u32, d.minute() as u32, d.second() as u32) else {
        return 0;
    };
    Local
        .from_local_datetime(&naive)
        .earliest()
        .map(|dt| dt.timestamp())
        .unwrap_or_else(|| NaiveDateTime::and_utc(&naive).timestamp())
}

fn build_spanned_zip_stream(paths: &[PathBuf]) -> Result<ZipStream, ArchiveError> {
    let mut concat = ConcatSeekableFile::open(paths)
        .map_err(|e| ArchiveError::Other(format!("无法打开分卷文件：{e}")))?;
    // The end record is at most one 16-bit comment length from the end.
    let tail_len = concat.sizes.last().copied().unwrap_or(0).min(22 + u16::MAX as u64);
    let mut last_bytes = vec![0; tail_len as usize];
    concat
        .seek(SeekFrom::End(-(tail_len as i64)))
        .and_then(|_| concat.read_exact(&mut last_bytes))
        .map_err(|e| ArchiveError::Other(format!("无法读取主卷：{e}")))?;

    let eocd_sig = b"PK\x05\x06";
    let eocd_pos = last_bytes
        .windows(4)
        .rposition(|w| w == eocd_sig)
        .ok_or_else(|| ArchiveError::Other("无法找到分卷 ZIP 目录结束标记 (EOCD)".to_string()))?;

    if eocd_pos + 22 > last_bytes.len() {
        return Err(ArchiveError::Other("分卷 ZIP 目录结构损坏".to_string()));
    }

    let disk_num = u16::from_le_bytes([last_bytes[eocd_pos + 4], last_bytes[eocd_pos + 5]]) as usize;
    let cd_disk = u16::from_le_bytes([last_bytes[eocd_pos + 6], last_bytes[eocd_pos + 7]]) as usize;
    let entries_total = u16::from_le_bytes([last_bytes[eocd_pos + 10], last_bytes[eocd_pos + 11]]);
    let cd_size = u32::from_le_bytes([
        last_bytes[eocd_pos + 12],
        last_bytes[eocd_pos + 13],
        last_bytes[eocd_pos + 14],
        last_bytes[eocd_pos + 15],
    ]) as usize;
    let cd_offset = u32::from_le_bytes([
        last_bytes[eocd_pos + 16],
        last_bytes[eocd_pos + 17],
        last_bytes[eocd_pos + 18],
        last_bytes[eocd_pos + 19],
    ]) as u64;

    if disk_num == 0 && cd_disk == 0 {
        return Ok(ZipStream::Concat(concat));
    }
    if cd_disk >= concat.segment_offsets.len() {
        return Err(ArchiveError::IncompleteSplit(
            "ZIP 分卷数量与目录标记不匹配，可能缺少分卷".to_string(),
        ));
    }

    let abs_cd_off = concat.segment_offsets[cd_disk] + cd_offset;
    concat
        .seek(SeekFrom::Start(abs_cd_off))
        .map_err(|e| ArchiveError::Other(e.to_string()))?;
    let mut cd_bytes = vec![0u8; cd_size];
    concat
        .read_exact(&mut cd_bytes)
        .map_err(|e| ArchiveError::Other(format!("读取分卷 ZIP 目录失败：{e}")))?;

    let mut pos = 0usize;
    while pos + 46 <= cd_bytes.len() {
        if &cd_bytes[pos..pos + 4] != b"PK\x01\x02" {
            break;
        }
        let fname_len = u16::from_le_bytes([cd_bytes[pos + 28], cd_bytes[pos + 29]]) as usize;
        let extra_len = u16::from_le_bytes([cd_bytes[pos + 30], cd_bytes[pos + 31]]) as usize;
        let cmt_len = u16::from_le_bytes([cd_bytes[pos + 32], cd_bytes[pos + 33]]) as usize;
        let disk_start = u16::from_le_bytes([cd_bytes[pos + 34], cd_bytes[pos + 35]]) as usize;
        let rel_off = u32::from_le_bytes([
            cd_bytes[pos + 42],
            cd_bytes[pos + 43],
            cd_bytes[pos + 44],
            cd_bytes[pos + 45],
        ]) as u64;

        if disk_start < concat.segment_offsets.len() {
            let abs_local = (concat.segment_offsets[disk_start] + rel_off) as u32;
            cd_bytes[pos + 34..pos + 36].copy_from_slice(&0u16.to_le_bytes());
            cd_bytes[pos + 42..pos + 46].copy_from_slice(&abs_local.to_le_bytes());
        }
        pos += 46 + fname_len + extra_len + cmt_len;
    }

    let virtual_cd_start = concat.total_size as u32;
    let mut tail = cd_bytes;
    tail.extend_from_slice(b"PK\x05\x06");
    tail.extend_from_slice(&0u16.to_le_bytes());
    tail.extend_from_slice(&0u16.to_le_bytes());
    tail.extend_from_slice(&entries_total.to_le_bytes());
    tail.extend_from_slice(&entries_total.to_le_bytes());
    tail.extend_from_slice(&((tail.len() - 12) as u32).to_le_bytes());
    tail.extend_from_slice(&virtual_cd_start.to_le_bytes());
    tail.extend_from_slice(&0u16.to_le_bytes());

    Ok(ZipStream::PatchedSpanned(VirtualTailSeekableFile {
        base: concat,
        tail,
        pos: 0,
    }))
}

// ZipArchive clones share the parsed directory. Give each decoder a logical
// cursor; only the physical read needs the lock, not decryption or inflation.
#[derive(Clone)]
struct ZipCursor {
    source: Arc<Mutex<ZipSource>>,
    pos: u64,
    len: u64,
}

struct ZipSource {
    reader: BufReader<ZipStream>,
    pos: u64,
}

impl ZipCursor {
    fn new(mut stream: ZipStream) -> io::Result<Self> {
        let len = stream.seek(SeekFrom::End(0))?;
        stream.rewind()?;
        let reader = BufReader::with_capacity(32 * 1024, stream);
        Ok(Self {
            source: Arc::new(Mutex::new(ZipSource { reader, pos: 0 })),
            pos: 0,
            len,
        })
    }
}

impl Seek for ZipCursor {
    fn seek(&mut self, from: SeekFrom) -> io::Result<u64> {
        self.pos = match from {
            SeekFrom::Start(pos) => Some(pos),
            SeekFrom::Current(delta) => self.pos.checked_add_signed(delta),
            SeekFrom::End(delta) => self.len.checked_add_signed(delta),
        }
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "invalid ZIP offset"))?;
        Ok(self.pos)
    }
}

impl Read for ZipCursor {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.pos >= self.len {
            return Ok(0);
        }
        let mut src = self.source.lock().map_err(|_| io::Error::other("ZIP stream poisoned"))?;
        if self.pos != src.pos {
            // Extra fields/comments are commonly skipped between adjacent
            // central records. Preserve buffered data for short forward seeks.
            let delta = self.pos as i128 - src.pos as i128;
            if let Ok(relative) = i64::try_from(delta) {
                src.reader.seek_relative(relative)?;
            } else {
                src.reader.seek(SeekFrom::Start(self.pos))?;
            }
            src.pos = self.pos;
        }
        let n = src.reader.read(buf)?;
        self.pos += n as u64;
        src.pos = self.pos;
        Ok(n)
    }
}

struct ZipInfo {
    size: u64,
    encrypted: bool,
    modified: Option<zip::DateTime>,
}

// zip 2.x by_index_raw seeks to each local header. Read only the listing
// fields sequentially and match every name against the library's index.
// Unknown layouts, duplicate names, legacy encodings and ZIP64 sizes fall
// back to the library. All data offsets and extraction stay with zip.
fn directory_info(mut cursor: ZipCursor, archive: &zip::ZipArchive<ZipCursor>) -> Option<Vec<ZipInfo>> {
    cursor.seek(SeekFrom::Start(archive.central_directory_start())).ok()?;
    let mut info = Vec::with_capacity(archive.len());
    let mut name = Vec::new();
    for expected in archive.file_names() {
        let mut header = [0; 46];
        cursor.read_exact(&mut header).ok()?;
        let word = |i: usize| u16::from_le_bytes([header[i], header[i + 1]]);
        let size = u32::from_le_bytes(header[24..28].try_into().ok()?);
        if &header[..4] != b"PK\x01\x02" || size == u32::MAX {
            return None;
        }
        name.resize(word(28) as usize, 0);
        cursor.read_exact(&mut name).ok()?;
        if name != expected.as_bytes() {
            return None;
        }
        let skip = i64::from(word(30)) + i64::from(word(32));
        cursor.seek(SeekFrom::Current(skip)).ok()?;
        info.push(ZipInfo {
            size: size as u64,
            encrypted: word(8) & 1 != 0,
            modified: zip::DateTime::try_from_msdos(word(14), word(12)).ok(),
        });
    }
    let mut end = [0; 4];
    cursor.read_exact(&mut end).ok()?;
    matches!(&end, b"PK\x05\x06" | b"PK\x06\x06").then_some(info)
}

pub struct ZipArchiveReader {
    name: String,
    archive: zip::ZipArchive<ZipCursor>,
    password: Option<Vec<u8>>,
    index_map: HashMap<String, usize>,
    probe_cache: Mutex<HashMap<String, Vec<u8>>>,
    images: Vec<ImageEntry>,
}

impl ZipArchiveReader {
    pub fn open(
        paths: &[PathBuf],
        archive_name: String,
        password: Option<&str>,
        is_classic_split: bool,
    ) -> Result<Self, ArchiveError> {
        let stream = if paths.len() == 1 {
            ZipStream::Single(
                File::open(&paths[0])
                    .map_err(|e| ArchiveError::Other(format!("无法打开文件：{e}")))?,
            )
        } else if is_classic_split {
            build_spanned_zip_stream(paths)?
        } else {
            ZipStream::Concat(
                ConcatSeekableFile::open(paths)
                    .map_err(|e| ArchiveError::Other(format!("无法打开分卷文件：{e}")))?,
            )
        };

        let cursor = ZipCursor::new(stream).map_err(|e| ArchiveError::Other(e.to_string()))?;
        let mut zf = zip::ZipArchive::new(cursor.clone())
            .map_err(|e| ArchiveError::Other(format!("ZIP 解析失败：{e}")))?;

        let mut images = Vec::new();
        let mut index_map = HashMap::new();
        let mut first_encrypted: Option<(String, usize)> = None;
        let mut img_idx = 0usize;

        let directory = directory_info(cursor, &zf);
        for i in 0..zf.len() {
            let (decoded_path, size, encrypted, modified) = if let Some(ref info) = directory {
                let row = &info[i];
                let name = zf.name_for_index(i).expect("index within ZIP directory");
                (name.to_owned(), row.size, row.encrypted, row.modified)
            } else {
                let Ok(file) = zf.by_index_raw(i) else { continue };
                (
                    decode_zip_name(file.name_raw()),
                    file.size(),
                    file.encrypted(),
                    file.last_modified(),
                )
            };
            if !is_supported_image(&decoded_path) {
                continue;
            }
            let mod_ts = zip_dt_to_ts(modified);
            let id = format!("{img_idx}_{decoded_path}");
            index_map.insert(id.clone(), i);
            if encrypted && first_encrypted.is_none() {
                first_encrypted = Some((id.clone(), i));
            }
            let (folder, name) = split_entry_path(&decoded_path);
            images.push(ImageEntry {
                id,
                display_path: decoded_path,
                name,
                folder,
                size,
                last_modified: mod_ts,
                archive_index: img_idx,
            });
            img_idx += 1;
        }

        let pwd_bytes = password.filter(|p| !p.is_empty()).map(|p| p.as_bytes().to_vec());
        let mut probe_cache = HashMap::new();

        if let Some((enc_id, zip_idx)) = first_encrypted {
            let Some(ref pw) = pwd_bytes else {
                return Err(ArchiveError::PasswordRequired {
                    is_wrong_password: false,
                    message: "该 ZIP 压缩包已加密，请输入密码".to_string(),
                });
            };
            let mut buf = Vec::new();
            let read_res = match zf.by_index_decrypt(zip_idx, pw) {
                Ok(mut file) => file.read_to_end(&mut buf).map_err(ZipError::Io),
                Err(e) => Err(e),
            };
            match read_res {
                Ok(_) => {
                    probe_cache.insert(enc_id, buf);
                }
                Err(e) => {
                    if is_zip_password_err(&e) {
                        return Err(ArchiveError::PasswordRequired {
                            is_wrong_password: true,
                            message: "密码错误，请重新输入".to_string(),
                        });
                    }
                    return Err(ArchiveError::Other(format!("ZIP 解密失败：{e}")));
                }
            }
        }

        Ok(Self {
            name: archive_name,
            archive: zf,
            password: pwd_bytes,
            index_map,
            probe_cache: Mutex::new(probe_cache),
            images,
        })
    }
}

fn is_zip_password_err(e: &ZipError) -> bool {
    match e {
        ZipError::InvalidPassword => true,
        ZipError::InvalidArchive(msg) => {
            let l = msg.to_lowercase();
            l.contains("password") || l.contains("mac") || l.contains("crc") || l.contains("decrypt")
        }
        ZipError::Io(io_e) => {
            let l = io_e.to_string().to_lowercase();
            l.contains("password") || l.contains("crc") || l.contains("mac") || l.contains("invalid")
        }
        _ => false,
    }
}

impl ArchiveReader for ZipArchiveReader {
    fn archive_name(&self) -> &str {
        &self.name
    }

    fn list_images(&self) -> &[ImageEntry] {
        &self.images
    }

    fn read_entry_bytes(&self, entry: &ImageEntry) -> Option<Vec<u8>> {
        if let Ok(mut cache) = self.probe_cache.lock() {
            if let Some(hit) = cache.remove(&entry.id) {
                return Some(hit);
            }
        }
        let &zip_idx = self.index_map.get(&entry.id)?;
        let mut zf = self.archive.clone();
        let mut buf = Vec::with_capacity(entry.size.min(8 * 1024 * 1024) as usize);
        if let Some(ref pw) = self.password {
            let mut file = zf.by_index_decrypt(zip_idx, pw).ok()?;
            file.read_to_end(&mut buf).ok()?;
        } else {
            let mut file = zf.by_index(zip_idx).ok()?;
            file.read_to_end(&mut buf).ok()?;
        }
        Some(buf)
    }
}

mod seven_z;
pub use seven_z::SevenZArchiveReader;

fn translate_7z_error(msg: &str, has_pwd: bool) -> ArchiveError {
    let l = msg.to_lowercase();
    if l.contains("password") || l.contains("encrypt") || l.contains("aes") || l.contains("decrypt") {
        return ArchiveError::PasswordRequired {
            is_wrong_password: has_pwd,
            message: if has_pwd {
                "密码错误，请重新输入".to_string()
            } else {
                "该 7Z 压缩包已加密，请输入密码".to_string()
            },
        };
    }
    if has_pwd && (l.contains("crc") || l.contains("corrupt") || l.contains("lzma") || l.contains("checksum") || l.contains("eof")) {
        return ArchiveError::PasswordRequired {
            is_wrong_password: true,
            message: "密码错误，请重新输入".to_string(),
        };
    }
    if !has_pwd && l.contains("wrong password") {
        return ArchiveError::PasswordRequired {
            is_wrong_password: false,
            message: "该 7Z 压缩包已加密，请输入密码".to_string(),
        };
    }
    ArchiveError::Other(format!("7Z 解析失败：{msg}"))
}

enum TarStorage {
    Indexed {
        source: Mutex<ConcatSeekableFile>,
        offsets: Vec<u64>,
    },
    Extracted(TempDir),
}

pub struct TarArchiveReader {
    name: String,
    storage: TarStorage,
    images: Vec<ImageEntry>,
}

impl TarArchiveReader {
    pub fn open(
        paths: &[PathBuf],
        archive_name: String,
        is_gzip: bool,
    ) -> Result<Self, ArchiveError> {
        let mut source = ConcatSeekableFile::open(paths)
            .map_err(|e| ArchiveError::Other(format!("无法打开 TAR 文件：{e}")))?;
        let parse_error = |e| ArchiveError::Other(format!("TAR 解析失败：{e}"));
        let (images, storage) = if is_gzip {
            // Gzip offsets refer to decompressed bytes. Keep streaming those entries to disk.
            let dir = TempDir::new()
                .map_err(|e| ArchiveError::Other(format!("创建临时目录失败：{e}")))?;
            let mut tar = tar::Archive::new(GzDecoder::new(source));
            let images = index_tar_images(tar.entries().map_err(parse_error)?, |idx, entry| {
                let mut out = File::create(dir.path().join(format!("img_{idx}")))?;
                if io::copy(entry, &mut out)? != entry.size() {
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "TAR 条目不完整",
                    ));
                }
                Ok(())
            })
            .map_err(parse_error)?;
            (images, TarStorage::Extracted(dir))
        } else {
            let len = source.total_size;
            let mut tar = tar::Archive::new(&mut source);
            let mut offsets = Vec::new();
            let entries = tar.entries_with_seek().map_err(parse_error)?;
            let images = index_tar_images(entries, |_, entry| {
                // Entry::size includes any PAX override. A seek past EOF can succeed.
                let offset = entry.raw_file_position();
                if offset > len || entry.size() > len - offset {
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "TAR 条目不完整",
                    ));
                }
                offsets.push(offset);
                Ok(())
            })
            .map_err(parse_error)?;
            (
                images,
                TarStorage::Indexed {
                    source: Mutex::new(source),
                    offsets,
                },
            )
        };
        Ok(Self {
            name: archive_name,
            storage,
            images,
        })
    }
}

fn index_tar_images<R: Read>(
    entries: tar::Entries<'_, R>,
    mut record: impl FnMut(usize, &mut tar::Entry<'_, R>) -> io::Result<()>,
) -> io::Result<Vec<ImageEntry>> {
    let mut images = Vec::new();
    for item in entries {
        let mut entry = item?;
        if !entry.header().entry_type().is_file() {
            continue;
        }
        let path = entry.path()?.to_string_lossy().replace('\\', "/");
        if !is_supported_image(&path) {
            continue;
        }
        let idx = images.len();
        record(idx, &mut entry)?;
        let (folder, name) = split_entry_path(&path);
        images.push(ImageEntry {
            id: format!("{idx}_{path}"),
            display_path: path,
            name,
            folder,
            size: entry.size(),
            last_modified: entry.header().mtime().unwrap_or(0) as i64,
            archive_index: idx,
        });
    }
    Ok(images)
}

impl ArchiveReader for TarArchiveReader {
    fn archive_name(&self) -> &str {
        &self.name
    }

    fn list_images(&self) -> &[ImageEntry] {
        &self.images
    }

    fn read_entry_bytes(&self, entry: &ImageEntry) -> Option<Vec<u8>> {
        let idx = entry.archive_index;
        let original = self.images.get(idx)?;
        if entry.id != original.id {
            return None;
        }
        match &self.storage {
            TarStorage::Indexed { source, offsets } => {
                let offset = *offsets.get(idx)?;
                let size = usize::try_from(original.size).ok()?;
                let mut bytes = Vec::new();
                bytes.try_reserve_exact(size).ok()?;
                let mut file = source.lock().ok()?;
                file.seek(SeekFrom::Start(offset)).ok()?;
                (&mut *file)
                    .take(original.size)
                    .read_to_end(&mut bytes)
                    .ok()?;
                (bytes.len() == size).then_some(bytes)
            }
            TarStorage::Extracted(dir) => std::fs::read(dir.path().join(format!("img_{idx}"))).ok(),
        }
    }
}

pub struct RarArchiveReader {
    name: String,
    _tmp_dir: TempDir,
    extracted_map: HashMap<String, PathBuf>,
    images: Vec<ImageEntry>,
}

impl RarArchiveReader {
    fn find_rar_tool() -> Option<(PathBuf, bool)> {
        let candidates = [
            (r"C:\Program Files\WinRAR\UnRAR.exe", true),
            (r"C:\Program Files (x86)\WinRAR\UnRAR.exe", true),
            (r"C:\Program Files\7-Zip\7z.exe", false),
            (r"C:\Program Files (x86)\7-Zip\7z.exe", false),
        ];
        for (p, is_unrar) in candidates {
            let pb = PathBuf::from(p);
            if pb.is_file() {
                return Some((pb, is_unrar));
            }
        }
        None
    }

    pub fn open(
        paths: &[PathBuf],
        archive_name: String,
        password: Option<&str>,
        is_numeric_split: bool,
    ) -> Result<Self, ArchiveError> {
        let (tool, is_unrar) = Self::find_rar_tool().ok_or_else(|| {
            ArchiveError::Other("打开 RAR 压缩包需要系统安装 WinRAR 或 7-Zip".to_string())
        })?;

        let tmp_dir =
            TempDir::new().map_err(|e| ArchiveError::Other(format!("创建临时目录失败：{e}")))?;
        let extract_dir = tmp_dir.path().join("out");
        std::fs::create_dir_all(&extract_dir)
            .map_err(|e| ArchiveError::Other(format!("创建解压目录失败：{e}")))?;

        let target_rar = if is_numeric_split && paths.len() > 1 {
            let merged = tmp_dir.path().join("merged.rar");
            let mut out = File::create(&merged)
                .map_err(|e| ArchiveError::Other(format!("合并 RAR 分卷失败：{e}")))?;
            for p in paths {
                let mut f = File::open(p)
                    .map_err(|e| ArchiveError::Other(format!("读取 RAR 分卷失败：{e}")))?;
                io::copy(&mut f, &mut out)
                    .map_err(|e| ArchiveError::Other(format!("合并 RAR 分卷失败：{e}")))?;
            }
            merged
        } else {
            paths[0].clone()
        };

        let has_pwd = password.map(|p| !p.is_empty()).unwrap_or(false);
        let mut cmd = Command::new(&tool);
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }

        if is_unrar {
            cmd.arg("x").arg("-y").arg("-o+").arg("-inul");
            if let Some(p) = password.filter(|p| !p.is_empty()) {
                cmd.arg(format!("-p{p}"));
            } else {
                cmd.arg("-p-");
            }
            cmd.arg(&target_rar).arg(&extract_dir);
        } else {
            cmd.arg("x").arg("-y");
            if let Some(p) = password.filter(|p| !p.is_empty()) {
                cmd.arg(format!("-p{p}"));
            } else {
                cmd.arg("-p");
            }
            cmd.arg(format!("-o{}", extract_dir.display()))
                .arg(&target_rar);
        }

        let output = cmd
            .output()
            .map_err(|e| ArchiveError::Other(format!("调用 RAR 解压工具失败：{e}")))?;

        if !output.status.success() {
            let err_txt = format!(
                "{} {}",
                String::from_utf8_lossy(&output.stdout),
                String::from_utf8_lossy(&output.stderr)
            )
            .to_lowercase();
            let code = output.status.code().unwrap_or(-1);
            if code == 11
                || err_txt.contains("password")
                || err_txt.contains("encrypted")
                || err_txt.contains("wrong password")
                || (has_pwd && err_txt.contains("crc"))
            {
                return Err(ArchiveError::PasswordRequired {
                    is_wrong_password: has_pwd,
                    message: if has_pwd {
                        "密码错误，请重新输入".to_string()
                    } else {
                        "该 RAR 压缩包已加密，请输入密码".to_string()
                    },
                });
            }
            return Err(ArchiveError::Other(format!(
                "RAR 解析失败 (exit {code})"
            )));
        }

        let mut collected: Vec<(String, PathBuf, u64, i64)> = Vec::new();
        walk_extracted_images(&extract_dir, &extract_dir, &mut collected);

        let mut images = Vec::with_capacity(collected.len());
        let mut extracted_map = HashMap::with_capacity(collected.len());
        for (idx, (rel_path, full_path, size, mtime)) in collected.into_iter().enumerate() {
            let id = format!("{idx}_{rel_path}");
            extracted_map.insert(id.clone(), full_path);
            let (folder, name) = split_entry_path(&rel_path);
            images.push(ImageEntry {
                id,
                display_path: rel_path,
                name,
                folder,
                size,
                last_modified: mtime,
                archive_index: idx,
            });
        }

        Ok(Self {
            name: archive_name,
            _tmp_dir: tmp_dir,
            extracted_map,
            images,
        })
    }
}

fn walk_extracted_images(root: &Path, dir: &Path, out: &mut Vec<(String, PathBuf, u64, i64)>) {
    let Ok(rd) = std::fs::read_dir(dir) else {
        return;
    };
    for ent in rd.flatten() {
        let p = ent.path();
        if p.is_dir() {
            walk_extracted_images(root, &p, out);
        } else if p.is_file() {
            if let Ok(rel) = p.strip_prefix(root) {
                let rel_str = rel.to_string_lossy().replace('\\', "/");
                if is_supported_image(&rel_str) {
                    let meta = p.metadata().ok();
                    let size = meta.as_ref().map(|m| m.len()).unwrap_or(0);
                    let mtime = meta
                        .and_then(|m| m.modified().ok())
                        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                        .map(|d| d.as_secs() as i64)
                        .unwrap_or(0);
                    out.push((rel_str, p, size, mtime));
                }
            }
        }
    }
}

impl ArchiveReader for RarArchiveReader {
    fn archive_name(&self) -> &str {
        &self.name
    }

    fn list_images(&self) -> &[ImageEntry] {
        &self.images
    }

    fn read_entry_bytes(&self, entry: &ImageEntry) -> Option<Vec<u8>> {
        let p = self.extracted_map.get(&entry.id)?;
        std::fs::read(p).ok()
    }
}

pub struct MergedArchiveReader {
    name: String,
    sub_readers: Vec<Box<dyn ArchiveReader>>,
    routing: HashMap<String, (usize, ImageEntry)>,
    images: Vec<ImageEntry>,
}

impl MergedArchiveReader {
    pub fn new(sub_readers: Vec<Box<dyn ArchiveReader>>, archive_name: String) -> Self {
        let mut routing = HashMap::new();
        let mut images = Vec::new();
        let mut global_idx = 0usize;

        for (r_idx, reader) in sub_readers.iter().enumerate() {
            let chapter_label = strip_archive_extension(reader.archive_name());
            let chapter_label = if chapter_label.trim().is_empty() {
                format!("压缩包 {}", r_idx + 1)
            } else {
                chapter_label.trim().to_string()
            };

            for orig in reader.list_images() {
                let merged_id = format!("arc{r_idx}_{}", orig.id);
                let merged_folder = if orig.folder.trim().is_empty() {
                    chapter_label.clone()
                } else {
                    format!("{chapter_label}/{}", orig.folder)
                };
                let merged_path = if orig.display_path.trim().is_empty() {
                    format!("{chapter_label}/{}", orig.name)
                } else {
                    format!("{chapter_label}/{}", orig.display_path)
                };
                routing.insert(merged_id.clone(), (r_idx, orig.clone()));
                images.push(ImageEntry {
                    id: merged_id,
                    display_path: merged_path,
                    name: orig.name.clone(),
                    folder: merged_folder,
                    size: orig.size,
                    last_modified: orig.last_modified,
                    archive_index: global_idx,
                });
                global_idx += 1;
            }
        }

        Self {
            name: archive_name,
            sub_readers,
            routing,
            images,
        }
    }
}

impl ArchiveReader for MergedArchiveReader {
    fn archive_name(&self) -> &str {
        &self.name
    }

    fn list_images(&self) -> &[ImageEntry] {
        &self.images
    }

    fn read_entry_bytes(&self, entry: &ImageEntry) -> Option<Vec<u8>> {
        let (r_idx, orig) = self.routing.get(&entry.id)?;
        self.sub_readers.get(*r_idx)?.read_entry_bytes(orig)
    }

    fn cancel_pending_reads(&self) {
        for reader in &self.sub_readers {
            reader.cancel_pending_reads();
        }
    }
}

fn read_magic(path: &Path) -> [u8; 16] {
    let mut buf = [0u8; 16];
    if let Ok(mut f) = File::open(path) {
        let _ = f.read(&mut buf);
    }
    buf
}

fn open_single_group(
    paths: &[PathBuf],
    base_name: &str,
    display_name: String,
    kind: SplitKind,
    password: Option<&str>,
) -> Result<Box<dyn ArchiveReader>, ArchiveError> {
    if paths.is_empty() {
        return Err(ArchiveError::Other("压缩包文件列表为空".to_string()));
    }
    let magic = read_magic(&paths[0]);
    let lower = base_name.to_lowercase();

    if kind == SplitKind::ZipSplit {
        let is_spanned = magic.starts_with(b"PK\x07\x08");
        return Ok(Box::new(ZipArchiveReader::open(
            paths,
            display_name,
            password,
            is_spanned,
        )?));
    }

    if matches!(kind, SplitKind::RarPart | SplitKind::RarOld) {
        return Ok(Box::new(RarArchiveReader::open(
            paths,
            display_name,
            password,
            false,
        )?));
    }

    if magic.starts_with(b"PK\x07\x08") {
        if paths.len() == 1 {
            return Err(ArchiveError::IncompleteSplit(format!(
                "检测到分卷 ZIP 片段（{display_name}），缺少同组其他分卷"
            )));
        }
        return Ok(Box::new(ZipArchiveReader::open(
            paths,
            display_name,
            password,
            true,
        )?));
    }
    if magic.starts_with(b"PK") {
        return Ok(Box::new(ZipArchiveReader::open(
            paths,
            display_name,
            password,
            false,
        )?));
    }
    if magic.starts_with(b"7z\xbc\xaf\x27\x1c") {
        return Ok(Box::new(SevenZArchiveReader::open(
            paths,
            display_name,
            password,
        )?));
    }
    if magic.starts_with(b"Rar!\x1a\x07") {
        return Ok(Box::new(RarArchiveReader::open(
            paths,
            display_name,
            password,
            paths.len() > 1,
        )?));
    }
    if magic.starts_with(b"\x1f\x8b") {
        return Ok(Box::new(TarArchiveReader::open(paths, display_name, true)?));
    }

    if lower.ends_with(".zip") || lower.ends_with(".cbz") {
        return Ok(Box::new(ZipArchiveReader::open(
            paths,
            display_name,
            password,
            false,
        )?));
    }
    if lower.ends_with(".7z") || lower.ends_with(".cb7") {
        return Ok(Box::new(SevenZArchiveReader::open(
            paths,
            display_name,
            password,
        )?));
    }
    if lower.ends_with(".rar") || lower.ends_with(".cbr") {
        return Ok(Box::new(RarArchiveReader::open(
            paths,
            display_name,
            password,
            paths.len() > 1,
        )?));
    }
    if lower.ends_with(".tar.gz") || lower.ends_with(".tgz") {
        return Ok(Box::new(TarArchiveReader::open(paths, display_name, true)?));
    }
    if lower.ends_with(".tar") {
        return Ok(Box::new(TarArchiveReader::open(paths, display_name, false)?));
    }

    // Last attempt as ZIP
    ZipArchiveReader::open(paths, display_name.clone(), password, false)
        .map(|r| Box::new(r) as Box<dyn ArchiveReader>)
        .map_err(|e| match e {
            ArchiveError::PasswordRequired { .. } => e,
            _ => ArchiveError::Other(format!("不支持或已损坏的压缩包格式：{display_name}")),
        })
}

fn open_plan_with_password(
    plan: &ResolvedArchivePlan<PathBuf>,
    password: Option<&str>,
) -> Result<Box<dyn ArchiveReader>, ArchiveError> {
    if !plan.is_multi_archive_collection && plan.groups.len() == 1 {
        let g = &plan.groups[0];
        return open_single_group(
            &g.ordered_items,
            &g.display_name,
            plan.display_name.clone(),
            g.kind,
            password,
        );
    }

    let mut sub_readers = Vec::with_capacity(plan.groups.len());
    for g in &plan.groups {
        let sub_title = if g.ordered_items.len() > 1 {
            format!("{} ({}卷)", g.display_name, g.ordered_items.len())
        } else {
            g.display_name.clone()
        };
        let r = open_single_group(
            &g.ordered_items,
            &g.display_name,
            sub_title,
            g.kind,
            password,
        )?;
        sub_readers.push(r);
    }
    Ok(Box::new(MergedArchiveReader::new(
        sub_readers,
        plan.display_name.clone(),
    )))
}

/// Main desktop entry point with automatic Password Book trial before prompting!
pub fn open_archives_auto(
    paths: &[PathBuf],
    explicit_password: Option<&str>,
    saved_password: Option<&str>,
    password_book: &[String],
    auto_discover_siblings: bool,
) -> Result<OpenArchiveResult, ArchiveError> {
    let actual_paths = if auto_discover_siblings {
        expand_local_paths_with_siblings(paths)
    } else {
        paths.to_vec()
    };

    if actual_paths.is_empty() {
        return Err(ArchiveError::Other("所选压缩包文件不存在或已被移除".to_string()));
    }

    let plan = resolve_selection_or_collection(&actual_paths, &|p: &PathBuf| {
        p.file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("")
            .to_string()
    })
    .map_err(ArchiveError::IncompleteSplit)?;

    let ordered_paths = plan.all_ordered_items();

    if let Some(pwd) = explicit_password {
        let reader = open_plan_with_password(&plan, Some(pwd))?;
        return Ok(OpenArchiveResult {
            reader,
            ordered_paths,
            matched_password: Some(pwd.to_string()),
            matched_from_password_book: false,
        });
    }

    let first_pwd = saved_password.filter(|s| !s.is_empty());
    match open_plan_with_password(&plan, first_pwd) {
        Ok(reader) => Ok(OpenArchiveResult {
            reader,
            ordered_paths,
            matched_password: first_pwd.map(str::to_string),
            matched_from_password_book: false,
        }),
        Err(first_err @ ArchiveError::PasswordRequired { .. }) => {
            let mut candidates: Vec<&str> = Vec::new();
            for raw in password_book {
                let p = raw.trim();
                if p.is_empty() || Some(p) == first_pwd || candidates.contains(&p) {
                    continue;
                }
                candidates.push(p);
            }

            for cand in &candidates {
                if let Ok(reader) = open_plan_with_password(&plan, Some(cand)) {
                    return Ok(OpenArchiveResult {
                        reader,
                        ordered_paths,
                        matched_password: Some((*cand).to_string()),
                        matched_from_password_book: true,
                    });
                }
            }

            if !candidates.is_empty() {
                return Err(ArchiveError::PasswordRequired {
                    is_wrong_password: false,
                    message: format!(
                        "已自动尝试密码本中的 {} 个常用密码均未匹配，请手动输入密码",
                        candidates.len()
                    ),
                });
            }
            Err(first_err)
        }
        Err(other) => Err(other),
    }
}
