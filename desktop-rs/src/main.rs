#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod app;
mod archive_reader;
mod episode_detector;
mod image_loader;
mod models;
mod natural_sort;
mod split_volume;
mod storage;

#[cfg(test)]
mod tests;

use std::path::PathBuf;

use app::ZipPicViewerApp;

const APP_ICON_ICO: &[u8] = include_bytes!("../assets/app_icon.ico");

fn load_window_icon() -> Option<egui::IconData> {
    if let Ok(img) = image::load_from_memory(APP_ICON_ICO) {
        let rgba = img.to_rgba8();
        let (w, h) = rgba.dimensions();
        return Some(egui::IconData {
            rgba: rgba.into_raw(),
            width: w,
            height: h,
        });
    }
    None
}

fn main() -> eframe::Result<()> {
    let cli_paths: Vec<PathBuf> = std::env::args_os()
        .skip(1)
        .map(PathBuf::from)
        .filter(|p| p.exists())
        .collect();

    let mut viewport = egui::ViewportBuilder::default()
        .with_inner_size([1120.0, 760.0])
        .with_min_inner_size([780.0, 560.0])
        .with_drag_and_drop(true);
    if let Some(icon) = load_window_icon() {
        viewport = viewport.with_icon(icon);
    }

    let options = eframe::NativeOptions {
        viewport,
        ..Default::default()
    };

    eframe::run_native(
        "压缩包看图",
        options,
        Box::new(move |cc| Ok(Box::new(ZipPicViewerApp::new(cc, cli_paths)))),
    )
}
