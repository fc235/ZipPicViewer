use super::{
    is_supported_image, split_entry_path, translate_7z_error, ArchiveError, ArchiveReader,
    ConcatSeekableFile, ImageEntry, ZipCursor, ZipStream,
};
use crossbeam_channel::{bounded, Receiver, Sender};
use sevenz_rust::{Archive, BlockDecoder, Password, SevenZMethod};
use std::collections::HashMap;
use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

pub struct SevenZArchiveReader {
    name: String,
    images: Vec<ImageEntry>,
    file_indices: Vec<usize>,
    data: Arc<SevenZData>,
    active: Mutex<Option<SolidDecoder>>,
}

struct SevenZData {
    archive: Archive,
    source: ZipCursor,
    password: Password,
    cache: Mutex<Option<PageCache>>,
    cancelled: AtomicBool,
}

// Only solid blocks need a disk cache. Store the decoded prefix in a single
// delete-on-close file, indexed by archive file number (names may repeat).
struct PageCache {
    file: File,
    offsets: HashMap<usize, u64>,
}

fn copy_entry(input: &mut dyn Read, mut out: impl Write, size: u64) -> io::Result<()> {
    if io::copy(input, &mut out)? != size {
        return Err(io::Error::new(
            io::ErrorKind::UnexpectedEof,
            "7Z 条目不完整",
        ));
    }
    Ok(())
}

impl SevenZArchiveReader {
    pub fn open(
        paths: &[PathBuf],
        name: String,
        password: Option<&str>,
    ) -> Result<Self, ArchiveError> {
        let password = password.map(Password::from).unwrap_or_default();
        let fail = |e: sevenz_rust::Error| translate_7z_error(&e.to_string(), !password.is_empty());
        let mut source = ConcatSeekableFile::open(paths)
            .and_then(|file| ZipCursor::new(ZipStream::Concat(file)))
            .map_err(|e| ArchiveError::Other(format!("无法打开 7Z 文件：{e}")))?;
        let len = source.len;
        let mut archive = Archive::read(&mut source, len, password.as_ref()).map_err(fail)?;

        // BlockDecoder iterates contiguous file records, but 7z counts only
        // streams. Include any empty records interleaved between two streams.
        for (i, file) in archive.files.iter().enumerate() {
            if !file.has_stream {
                if let Some(block) = archive.stream_map.file_folder_index[i] {
                    archive.folders[block].num_unpack_sub_streams += 1;
                }
            }
        }

        // With a plaintext header the password isn't checked until a stream
        // is consumed. Preserve the open-time prompt and password book retry.
        if let Some(block) = archive.folders.iter().position(|folder| {
            folder
                .coders
                .iter()
                .any(|c| c.decompression_method_id() == SevenZMethod::ID_AES256SHA256)
        }) {
            if password.is_empty() {
                return Err(fail(sevenz_rust::Error::PasswordRequired));
            }
            BlockDecoder::new(block, &archive, password.as_ref(), &mut source)
                .for_each_entries(&mut |file, input| {
                    copy_entry(input, io::sink(), file.size())?;
                    Ok(file.size() == 0 || !file.has_crc)
                })
                .map_err(fail)?;
        }

        let mut images = Vec::new();
        let mut file_indices = Vec::new();
        for (i, file) in archive.files.iter().enumerate() {
            if file.is_directory() || !is_supported_image(file.name()) {
                continue;
            }
            let path = file.name().replace('\\', "/");
            let idx = images.len();
            let (folder, name) = split_entry_path(&path);
            let last_modified = if file.has_last_modified_date {
                let ticks = u64::from(file.last_modified_date());
                (ticks.saturating_sub(116_444_736_000_000_000) / 10_000_000) as i64
            } else {
                0
            };
            images.push(ImageEntry {
                id: format!("{idx}_{path}"),
                display_path: path,
                name,
                folder,
                size: file.size(),
                last_modified,
                archive_index: idx,
            });
            file_indices.push(i);
        }
        Ok(Self {
            name,
            images,
            file_indices,
            data: Arc::new(SevenZData {
                archive,
                source,
                password,
                cache: Mutex::new(None),
                cancelled: AtomicBool::new(false),
            }),
            active: Mutex::new(None),
        })
    }
}

impl SevenZData {
    fn cached_page(&self, index: usize) -> Option<Vec<u8>> {
        let mut guard = self.cache.lock().ok()?;
        let cache = guard.as_mut()?;
        let offset = *cache.offsets.get(&index)?;
        cache.file.seek(SeekFrom::Start(offset)).ok()?;
        let size = self.archive.files[index].size();
        let mut bytes = Vec::with_capacity(size.min(8 * 1024 * 1024) as usize);
        (&cache.file).take(size).read_to_end(&mut bytes).ok()?;
        (bytes.len() as u64 == size).then_some(bytes)
    }

    fn cache_page(&self, index: usize, input: &mut dyn Read) -> io::Result<()> {
        let file = &self.archive.files[index];
        // Skipped streams still contribute to the dictionary and CRC of later pages.
        if !is_supported_image(file.name()) || file.is_directory() {
            return copy_entry(input, io::sink(), file.size());
        }
        let mut guard = self
            .cache
            .lock()
            .map_err(|_| io::Error::other("7Z 缓存不可用"))?;
        if guard.is_none() {
            *guard = Some(PageCache {
                file: tempfile::tempfile()?,
                offsets: HashMap::new(),
            });
        }
        let cache = guard.as_mut().unwrap();
        if cache.offsets.contains_key(&index) {
            drop(guard);
            return copy_entry(input, io::sink(), file.size());
        }
        let offset = cache.file.seek(SeekFrom::End(0))?;
        if let Err(err) = copy_entry(input, &mut cache.file, file.size()) {
            let _ = cache.file.set_len(offset);
            return Err(err);
        }
        cache.offsets.insert(index, offset);
        Ok(())
    }
}

// BlockDecoder exposes a callback, not a resumable iterator. Pause inside the
// callback at the requested page so turning a page resumes the same dictionary.
// A block change disconnects the previous worker. Cache hits need no decoder.
struct SolidDecoder {
    block: usize,
    request: Sender<Option<usize>>,
    ready: Receiver<()>,
    worker: Option<thread::JoinHandle<()>>,
}

impl SolidDecoder {
    fn start(data: Arc<SevenZData>, block: usize) -> io::Result<Self> {
        let (request, targets) = bounded(0);
        let (complete, ready) = bounded(1);
        let worker = thread::Builder::new()
            .name("7z-solid".into())
            .spawn(move || {
                let Ok(Some(mut target)) = targets.recv() else {
                    return;
                };
                let mut index = data.archive.stream_map.folder_first_file_index[block];
                let mut source = data.source.clone();
                let decoder =
                    BlockDecoder::new(block, &data.archive, data.password.as_ref(), &mut source);
                let end = index + decoder.entry_count();
                // On failure dropping 'complete' wakes the caller without publishing a partial page.
                let _ = decoder.for_each_entries(&mut |_, input| {
                    if data.cancelled.load(Ordering::Relaxed) {
                        return Ok(false);
                    }
                    data.cache_page(index, input)?;
                    if index == target {
                        if complete.send(()).is_err() || index + 1 == end {
                            return Ok(false);
                        }
                        // Release an idle dictionary even when many archives are merged.
                        let Ok(Some(next)) = targets.recv_timeout(Duration::from_secs(30)) else {
                            return Ok(false);
                        };
                        target = next;
                    }
                    index += 1;
                    Ok(true)
                });
            })?;
        Ok(Self {
            block,
            request,
            ready,
            worker: Some(worker),
        })
    }
}

impl Drop for SolidDecoder {
    fn drop(&mut self) {
        let _ = self.request.send(None);
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}

impl ArchiveReader for SevenZArchiveReader {
    fn archive_name(&self) -> &str {
        &self.name
    }

    fn list_images(&self) -> &[ImageEntry] {
        &self.images
    }

    fn cancel_pending_reads(&self) {
        self.data.cancelled.store(true, Ordering::Relaxed);
    }

    fn read_entry_bytes(&self, entry: &ImageEntry) -> Option<Vec<u8>> {
        let i = entry.archive_index;
        if self.data.cancelled.load(Ordering::Relaxed) || self.images.get(i)?.id != entry.id {
            return None;
        }
        let index = self.file_indices[i];
        let data = &self.data;
        let file = &data.archive.files[index];
        if !file.has_stream {
            return Some(Vec::new());
        }
        let block = data.archive.stream_map.file_folder_index[index]?;
        if data.archive.folders[block].num_unpack_sub_streams == 1 {
            let mut source = data.source.clone();
            let mut bytes = Vec::new();
            BlockDecoder::new(block, &data.archive, data.password.as_ref(), &mut source)
                .for_each_entries(&mut |entry, input| {
                    copy_entry(input, &mut bytes, entry.size())?;
                    Ok(false)
                })
                .ok()?;
            return Some(bytes);
        }

        if let Some(hit) = data.cached_page(index) {
            return Some(hit);
        }
        let mut active = self.active.lock().ok()?;
        // Another request may have advanced through this page while we waited.
        if let Some(hit) = data.cached_page(index) {
            return Some(hit);
        }
        if data.cancelled.load(Ordering::Relaxed) {
            return None;
        }
        let resumed = active.as_ref().is_some_and(|decoder| {
            decoder.block == block && decoder.request.send(Some(index)).is_ok()
        });
        if !resumed {
            let decoder = SolidDecoder::start(data.clone(), block).ok()?;
            decoder.request.send(Some(index)).ok()?;
            *active = Some(decoder);
        }
        if active.as_ref()?.ready.recv().is_err() {
            *active = None;
            return None;
        }
        data.cached_page(index)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use sevenz_rust::{SeqReader, SevenZArchiveEntry, SevenZWriter, SourceReader};

    #[test]
    fn solid_decoder_pauses_resumes_and_releases_its_cache() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("pages.7z");
        let mut writer = SevenZWriter::create(&path).unwrap();
        let pages = [b"000", b"111", b"222", b"333"];
        let entries = (0..pages.len())
            .map(|i| {
                let mut e = SevenZArchiveEntry::new();
                e.name = format!("{i}.jpg");
                e.has_stream = true;
                e
            })
            .collect();
        let sources = pages
            .iter()
            .map(|p| SourceReader::new(p.as_slice()))
            .collect();
        writer
            .push_archive_entries(entries, SeqReader::new(sources))
            .unwrap();
        drop(writer.finish().unwrap());
        let reader = SevenZArchiveReader::open(&[path], "pages.7z".into(), None).unwrap();
        let weak = Arc::downgrade(&reader.data);
        let images = reader.list_images();
        let cached = || {
            reader
                .data
                .cache
                .lock()
                .unwrap()
                .as_ref()
                .map_or(0, |c| c.offsets.len())
        };
        let worker_id = || {
            reader
                .active
                .lock()
                .unwrap()
                .as_ref()
                .unwrap()
                .worker
                .as_ref()
                .unwrap()
                .thread()
                .id()
        };
        assert_eq!(cached(), 0);
        assert_eq!(reader.read_entry_bytes(&images[0]).unwrap(), pages[0]);
        assert_eq!(cached(), 1);
        let first = worker_id();
        assert_eq!(reader.read_entry_bytes(&images[2]).unwrap(), pages[2]);
        assert_eq!(cached(), 3);
        assert_eq!(worker_id(), first);
        // A suspended decoder can be released without losing the decoded prefix.
        reader.active.lock().unwrap().take();
        assert_eq!(reader.read_entry_bytes(&images[1]).unwrap(), pages[1]);
        assert!(reader.active.lock().unwrap().is_none());
        assert_eq!(reader.read_entry_bytes(&images[3]).unwrap(), pages[3]);
        assert_eq!(cached(), 4);
        reader.cancel_pending_reads();
        assert!(reader.read_entry_bytes(&images[1]).is_none());
        drop(reader);
        assert!(weak.upgrade().is_none());
    }
}
