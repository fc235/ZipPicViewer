use std::collections::{HashMap, HashSet};
use std::io::Cursor;
use std::num::NonZeroUsize;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;

use crossbeam_channel::{unbounded, Receiver, Sender};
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

    // Apply EXIF orientation if present in JPEG/TIFF header
    if let Some(orient) = parse_jpeg_exif_orientation(bytes) {
        img = apply_exif_orientation(img, orient);
    }

    let (w, h) = (img.width(), img.height());
    if w == 0 || h == 0 {
        return (None, None);
    }
    let aspect = w as f32 / h as f32;

    if w > max_w || h > max_h {
        img = img.resize(max_w, max_h, FilterType::Triangle);
    }

    let rgba = img.to_rgba8();
    let size = [rgba.width() as usize, rgba.height() as usize];
    let color_img = ColorImage::from_rgba_unmultiplied(size, rgba.as_raw());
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
    inflight: Arc<Mutex<HashSet<(DecodeKind, String)>>>,
    full_tex: LruCache<String, Option<TextureHandle>>,
    wf_tex: LruCache<String, Option<TextureHandle>>,
    thumb_tex: LruCache<String, Option<TextureHandle>>,
    aspect_ratios: HashMap<String, f32>,
}

impl AsyncImageCache {
    pub fn new(reader: Arc<dyn ArchiveReader>, egui_ctx: Context) -> Self {
        let (req_tx, req_rx) = unbounded::<DecodeRequest>();
        let (res_tx, res_rx) = unbounded::<DecodeResult>();
        let shutdown = Arc::new(AtomicBool::new(false));
        let inflight = Arc::new(Mutex::new(HashSet::<(DecodeKind, String)>::new()));

        let worker_count = thread::available_parallelism()
            .map(|n| n.get().clamp(2, 4))
            .unwrap_or(3);

        for _ in 0..worker_count {
            let rx = req_rx.clone();
            let tx = res_tx.clone();
            let rdr = Arc::clone(&reader);
            let sd = Arc::clone(&shutdown);
            let inf = Arc::clone(&inflight);
            let ctx = egui_ctx.clone();

            thread::spawn(move || {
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
                    if let Ok(mut set) = inf.lock() {
                        set.remove(&(req.kind, req.entry.id.clone()));
                    }
                    let _ = tx.send(DecodeResult {
                        kind: req.kind,
                        entry_id: req.entry.id,
                        image,
                        aspect_ratio,
                    });
                    ctx.request_repaint();
                }
            });
        }

        Self {
            req_tx,
            res_rx,
            shutdown,
            inflight,
            full_tex: LruCache::new(NonZeroUsize::new(24).unwrap()),
            wf_tex: LruCache::new(NonZeroUsize::new(140).unwrap()),
            thumb_tex: LruCache::new(NonZeroUsize::new(360).unwrap()),
            aspect_ratios: HashMap::new(),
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
                }
                DecodeKind::Waterfall => {
                    self.wf_tex.put(res.entry_id, tex_opt);
                }
                DecodeKind::Thumb => {
                    self.thumb_tex.put(res.entry_id, tex_opt);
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
        self.thumb_tex
            .get(entry_id)
            .and_then(|opt| opt.as_ref())
    }

    pub fn get_waterfall(&mut self, entry: &ImageEntry, max_w: u32) -> Option<Option<&TextureHandle>> {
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
        self.enqueue(DecodeKind::Thumb, entry, 180, 240);
        None
    }

    pub fn preload_adjacent(&mut self, entries: &[ImageEntry], current_idx: usize) {
        for offset in [1isize, -1, 2] {
            let target = current_idx as isize + offset;
            if target >= 0 && (target as usize) < entries.len() {
                let e = &entries[target as usize];
                if !self.full_tex.contains(&e.id) {
                    self.enqueue(DecodeKind::Full, e, 3200, 3200);
                }
            }
        }
    }

    fn enqueue(&self, kind: DecodeKind, entry: &ImageEntry, max_w: u32, max_h: u32) {
        if let Ok(mut set) = self.inflight.lock() {
            if !set.insert((kind, entry.id.clone())) {
                return;
            }
        }
        let _ = self.req_tx.send(DecodeRequest {
            kind,
            entry: entry.clone(),
            max_w,
            max_h,
        });
    }
}

impl Drop for AsyncImageCache {
    fn drop(&mut self) {
        self.shutdown.store(true, Ordering::Relaxed);
    }
}
