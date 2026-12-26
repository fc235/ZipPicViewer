use std::collections::{HashMap, HashSet};
use std::io::Cursor;
use std::num::NonZeroUsize;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;

use crossbeam_channel::{bounded, Receiver, Sender};
use egui::{ColorImage, Context, TextureHandle, TextureOptions};
use image::imageops::FilterType;
use image::{DynamicImage, ImageReader};
use lru::LruCache;

use crate::archive_reader::ArchiveReader;
use crate::models::ImageEntry;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum DecodeKind {
    Full,
    Waterfall,
    Thumb,
}

struct DecodeRequest {
    kind: DecodeKind,
    entry: ImageEntry,
    max_w: u32,
    max_h: u32,
}

struct DecodeResult {
    kind: DecodeKind,
    entry_id: String,
    image: Option<ColorImage>,
    aspect_ratio: Option<f32>,
}

fn decode_bytes_to_color_image(
    bytes: &[u8],
    max_w: u32,
    max_h: u32,
) -> (Option<ColorImage>, Option<f32>) {
    let reader = match ImageReader::new(Cursor::new(bytes)).with_guessed_format() {
        Ok(r) => r,
        Err(_) => return (None, None),
    };
    let mut img = match reader.decode() {
        Ok(i) => i,
        Err(_) => return (None, None),
    };

    // Resize before rotating so a thumbnail never requires rotating a full-size page.
    let orientation = parse_jpeg_exif_orientation(bytes).unwrap_or(1);
    let swapped = matches!(orientation, 5..=8);
    let (max_w, max_h) = if swapped {
        (max_h, max_w)
    } else {
        (max_w, max_h)
    };

    let (w, h) = (img.width(), img.height());
    if w == 0 || h == 0 {
        return (None, None);
    }
    let aspect = if swapped {
        h as f32 / w as f32
    } else {
        w as f32 / h as f32
    };

    if w > max_w || h > max_h {
        img = if max_w.max(max_h) <= 240 {
            img.thumbnail(max_w, max_h)
        } else {
            img.resize(max_w, max_h, FilterType::Triangle)
        };
    }
    img = apply_exif_orientation(img, orientation);
    let size = [img.width() as usize, img.height() as usize];
    let color_img = match img {
        DynamicImage::ImageRgb8(rgb) => ColorImage::from_rgb(size, rgb.as_raw()),
        other => ColorImage::from_rgba_unmultiplied(size, other.into_rgba8().as_raw()),
    };
    (Some(color_img), Some(aspect))
}

/// Lightweight EXIF Orientation tag (0x0112) extractor for JPEG files.
fn parse_jpeg_exif_orientation(data: &[u8]) -> Option<u16> {
    if data.len() < 12 || data[0] != 0xFF || data[1] != 0xD8 {
        return None;
    }
    let mut pos = 2usize;
    while pos + 4 < data.len() {
        if data[pos] != 0xFF {
            break;
        }
        let marker = data[pos + 1];
        if marker == 0xDA || marker == 0xD9 {
            break;
        }
        let seg_len = u16::from_be_bytes([data[pos + 2], data[pos + 3]]) as usize;
        if seg_len < 2 || pos + 2 + seg_len > data.len() {
            break;
        }
        if marker == 0xE1 && seg_len >= 16 && &data[pos + 4..pos + 10] == b"Exif\0\0" {
            let tiff = &data[pos + 10..pos + 2 + seg_len];
            if tiff.len() < 8 {
                return None;
            }
            let le = match &tiff[0..2] {
                b"II" => true,
                b"MM" => false,
                _ => return None,
            };
            let read_u16 = |o: usize| -> Option<u16> {
                if o + 2 > tiff.len() {
                    return None;
                }
                Some(if le {
                    u16::from_le_bytes([tiff[o], tiff[o + 1]])
                } else {
                    u16::from_be_bytes([tiff[o], tiff[o + 1]])
                })
            };
            let read_u32 = |o: usize| -> Option<u32> {
                if o + 4 > tiff.len() {
                    return None;
                }
                Some(if le {
                    u32::from_le_bytes([tiff[o], tiff[o + 1], tiff[o + 2], tiff[o + 3]])
                } else {
                    u32::from_be_bytes([tiff[o], tiff[o + 1], tiff[o + 2], tiff[o + 3]])
                })
            };
            let ifd0 = read_u32(4)? as usize;
            let count = read_u16(ifd0)? as usize;
            for i in 0..count {
                let entry_off = ifd0 + 2 + i * 12;
                let tag = read_u16(entry_off)?;
                if tag == 0x0112 {
                    return read_u16(entry_off + 8);
                }
            }
            return None;
        }
        pos += 2 + seg_len;
    }
    None
}

fn apply_exif_orientation(img: DynamicImage, orientation: u16) -> DynamicImage {
    match orientation {
        2 => img.fliph(),
        3 => img.rotate180(),
        4 => img.flipv(),
        5 => img.rotate90().fliph(),
        6 => img.rotate90(),
        7 => img.rotate270().fliph(),
        8 => img.rotate270(),
        _ => img,
    }
}

pub struct AsyncImageCache {
    req_tx: Sender<DecodeRequest>,
    res_rx: Receiver<DecodeResult>,
    shutdown: Arc<AtomicBool>,
    workers: Vec<thread::JoinHandle<()>>,
    // Only the UI thread owns this set. Keep entries until upload, including
    // completed jobs whose pixels are still waiting in the result channel.
    inflight: HashSet<(DecodeKind, String)>,
    worker_count: usize,
    full_tex: LruCache<String, Option<TextureHandle>>,
    wf_tex: LruCache<String, Option<TextureHandle>>,
    thumb_tex: LruCache<String, Option<TextureHandle>>,
    aspect_ratios: HashMap<String, f32>,
}

// Entry counts alone can leave gigabytes of 3200px textures resident.
// Keep the most recently used image even if it exceeds the budget by itself.
fn trim_textures(cache: &mut LruCache<String, Option<TextureHandle>>, limit: usize) {
    let mut bytes: usize = cache
        .iter()
        .filter_map(|(_, t)| t.as_ref())
        .map(TextureHandle::byte_size)
        .sum();
    while bytes > limit && cache.len() > 1 {
        if let Some((_, Some(texture))) = cache.pop_lru() {
            bytes -= texture.byte_size();
        }
    }
}

impl AsyncImageCache {
    pub fn new(reader: Arc<dyn ArchiveReader>, egui_ctx: Context) -> Self {
        let worker_count = thread::available_parallelism()
            .map(|n| n.get().clamp(2, 4))
            .unwrap_or(3);
        let (req_tx, req_rx) = bounded::<DecodeRequest>(worker_count);
        let (res_tx, res_rx) = bounded::<DecodeResult>(worker_count);
        let shutdown = Arc::new(AtomicBool::new(false));
        let mut workers = Vec::with_capacity(worker_count);

        for _ in 0..worker_count {
            let rx = req_rx.clone();
            let tx = res_tx.clone();
            let rdr = Arc::clone(&reader);
            let sd = Arc::clone(&shutdown);
            let ctx = egui_ctx.clone();

            workers.push(thread::spawn(move || {
                while let Ok(req) = rx.recv() {
                    if sd.load(Ordering::Relaxed) {
                        break;
                    }
                    let raw = rdr.read_entry_bytes(&req.entry);
                    if sd.load(Ordering::Relaxed) {
                        break;
                    }
                    let (image, aspect_ratio) = match raw {
                        Some(bytes) => decode_bytes_to_color_image(&bytes, req.max_w, req.max_h),
                        None => (None, None),
                    };
                    let result = DecodeResult {
                        kind: req.kind,
                        entry_id: req.entry.id,
                        image,
                        aspect_ratio,
                    };
                    if tx.send(result).is_err() {
                        break;
                    }
                    ctx.request_repaint();
                }
            }));
        }

        Self {
            req_tx,
            res_rx,
            shutdown,
            workers,
            inflight: HashSet::new(),
            worker_count,
            full_tex: LruCache::new(NonZeroUsize::new(24).unwrap()),
            wf_tex: LruCache::new(NonZeroUsize::new(140).unwrap()),
            thumb_tex: LruCache::new(NonZeroUsize::new(360).unwrap()),
            aspect_ratios: HashMap::new(),
        }
    }

    /// At process exit, wait for the last archive handle to release its temporary files.
    /// Normal archive switches keep using non-blocking Drop.
    pub fn shutdown_and_wait(mut self) {
        let workers = std::mem::take(&mut self.workers);
        drop(self); // Disconnect both channels before joining idle or busy workers.
        for worker in workers {
            let _ = worker.join();
        }
    }

    /// Uploads completed decoded images into GPU textures (budgeted per frame to keep 60fps smooth).
    pub fn poll_uploads(&mut self, ctx: &Context) -> bool {
        let mut any_new = false;
        let mut uploaded = 0usize;
        while uploaded < 8 {
            let Ok(res) = self.res_rx.try_recv() else {
                break;
            };
            self.inflight.remove(&(res.kind, res.entry_id.clone()));
            any_new = true;
            if let Some(ar) = res.aspect_ratio {
                self.aspect_ratios.insert(res.entry_id.clone(), ar);
            }
            let tex_opt = res.image.map(|cimg| {
                ctx.load_texture(
                    format!("{:?}_{}", res.kind, res.entry_id),
                    cimg,
                    TextureOptions::LINEAR,
                )
            });
            match res.kind {
                DecodeKind::Full => {
                    self.full_tex.put(res.entry_id, tex_opt);
                    trim_textures(&mut self.full_tex, 256 * 1024 * 1024);
                }
                DecodeKind::Waterfall => {
                    self.wf_tex.put(res.entry_id, tex_opt);
                    trim_textures(&mut self.wf_tex, 192 * 1024 * 1024);
                }
                DecodeKind::Thumb => {
                    self.thumb_tex.put(res.entry_id, tex_opt);
                    trim_textures(&mut self.thumb_tex, 48 * 1024 * 1024);
                }
            }
            uploaded += 1;
        }
        any_new
    }

    pub fn aspect_ratio(&self, entry_id: &str) -> Option<f32> {
        self.aspect_ratios.get(entry_id).copied()
    }

    pub fn get_full(&mut self, entry: &ImageEntry) -> Option<Option<&TextureHandle>> {
        if self.full_tex.contains(&entry.id) {
            return self.full_tex.get(&entry.id).map(|slot| slot.as_ref());
        }
        self.enqueue(DecodeKind::Full, entry, 3200, 3200);
        None
    }

    pub fn peek_thumb(&mut self, entry_id: &str) -> Option<&TextureHandle> {
        self.thumb_tex.get(entry_id).and_then(|opt| opt.as_ref())
    }

    pub fn get_waterfall(
        &mut self,
        entry: &ImageEntry,
        max_w: u32,
    ) -> Option<Option<&TextureHandle>> {
        if self.wf_tex.contains(&entry.id) {
            return self.wf_tex.get(&entry.id).map(|slot| slot.as_ref());
        }
        self.enqueue(DecodeKind::Waterfall, entry, max_w.clamp(420, 1200), 1800);
        None
    }

    pub fn get_thumb(&mut self, entry: &ImageEntry) -> Option<Option<&TextureHandle>> {
        if self.thumb_tex.contains(&entry.id) {
            return self.thumb_tex.get(&entry.id).map(|slot| slot.as_ref());
        }
        // The GPU can scale an existing texture directly. Do not keep large
        // textures alive just because the thumbnail strip is still visible.
        if self.full_tex.contains(&entry.id) {
            return self.full_tex.peek(&entry.id).map(Option::as_ref);
        }
        if self.wf_tex.contains(&entry.id) {
            return self.wf_tex.peek(&entry.id).map(Option::as_ref);
        }
        if self.inflight.len() < self.worker_count - 1
            && !self.inflight.iter().any(|(_, id)| id == &entry.id)
        {
            self.enqueue(DecodeKind::Thumb, entry, 180, 240);
        }
        None
    }

    pub fn preload_adjacent(&mut self, entries: &[ImageEntry], current_idx: usize) {
        for offset in [1isize, -1, 2] {
            if self.inflight.len() >= self.worker_count - 1 {
                break;
            }
            let target = current_idx as isize + offset;
            if target >= 0 && (target as usize) < entries.len() {
                let e = &entries[target as usize];
                if !self.full_tex.contains(&e.id) {
                    self.enqueue(DecodeKind::Full, e, 3200, 3200);
                }
            }
        }
    }

    // egui requests visible items every frame. When all slots are busy, the
    // next completion triggers a repaint and only still-visible work is retried.
    fn enqueue(&mut self, kind: DecodeKind, entry: &ImageEntry, max_w: u32, max_h: u32) {
        if self.inflight.len() >= self.worker_count
            || !self.inflight.insert((kind, entry.id.clone()))
        {
            return;
        }
        let request = DecodeRequest {
            kind,
            entry: entry.clone(),
            max_w,
            max_h,
        };
        if self.req_tx.try_send(request).is_err() {
            self.inflight.remove(&(kind, entry.id.clone()));
        }
    }
}

impl Drop for AsyncImageCache {
    fn drop(&mut self) {
        self.shutdown.store(true, Ordering::Relaxed);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct EmptyReader;
    impl ArchiveReader for EmptyReader {
        fn archive_name(&self) -> &str {
            "empty"
        }
        fn list_images(&self) -> &[ImageEntry] {
            &[]
        }
        fn read_entry_bytes(&self, _: &ImageEntry) -> Option<Vec<u8>> {
            None
        }
    }

    fn entry(index: usize) -> ImageEntry {
        ImageEntry {
            id: index.to_string(),
            display_path: String::new(),
            name: String::new(),
            folder: String::new(),
            size: 0,
            last_modified: 0,
            archive_index: index,
        }
    }

    #[test]
    fn shutdown_releases_the_reader_before_returning() {
        let reader = Arc::new(EmptyReader);
        let weak = Arc::downgrade(&reader);
        let mut cache = AsyncImageCache::new(reader, Context::default());
        cache.get_thumb(&entry(0));
        cache.shutdown_and_wait();
        assert!(weak.upgrade().is_none());
    }

    #[test]
    fn thumbnail_flood_reserves_a_page_slot_until_upload() {
        let ctx = Context::default();
        let mut cache = AsyncImageCache::new(Arc::new(EmptyReader), ctx.clone());
        for i in 0..10_000 {
            cache.get_thumb(&entry(i));
        }
        assert_eq!(cache.inflight.len(), cache.worker_count - 1);
        let last = entry(10_000);
        cache.get_full(&last);
        cache.get_full(&last);
        assert!(cache
            .inflight
            .contains(&(DecodeKind::Full, last.id.clone())));
        assert_eq!(cache.inflight.len(), cache.worker_count);
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
        while !cache.inflight.is_empty() {
            assert!(std::time::Instant::now() < deadline);
            cache.poll_uploads(&ctx);
            thread::yield_now();
        }
        assert!(matches!(cache.get_full(&last), Some(None)));
    }

    #[test]
    fn texture_budget_evicts_oldest_and_keeps_the_current_page() {
        let ctx = Context::default();
        let mut cache = LruCache::new(NonZeroUsize::new(5).unwrap());
        for name in ["a", "b", "c"] {
            let image = ColorImage::new([16, 16], egui::Color32::WHITE);
            cache.put(
                name.to_owned(),
                Some(ctx.load_texture(name, image, TextureOptions::LINEAR)),
            );
        }
        cache.get("a");
        trim_textures(&mut cache, 2 * 16 * 16 * 4);
        assert!(!cache.contains("b"));
        assert_eq!(cache.len(), 2);
        trim_textures(&mut cache, 1);
        assert!(cache.contains("a"));
        assert_eq!(cache.len(), 1);
    }

    #[test]
    fn thumbnail_resizes_for_final_exif_orientation() {
        let mut jpeg = Vec::new();
        let rgb = image::RgbImage::new(600, 300);
        image::codecs::jpeg::JpegEncoder::new(&mut jpeg)
            .encode_image(&rgb)
            .unwrap();
        let exif = b"\xff\xe1\x00\x22Exif\0\0II\x2a\0\x08\0\0\0\x01\0\x12\x01\x03\0\x01\0\0\0\x06\0\0\0\0\0\0\0";
        jpeg.splice(2..2, exif.iter().copied());
        let (img, ar) = decode_bytes_to_color_image(&jpeg, 180, 240);
        assert_eq!(ar, Some(0.5));
        assert_eq!(img.unwrap().size, [120, 240]);
    }
}
