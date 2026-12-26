use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use crossbeam_channel::{unbounded, Receiver};
use egui::{
    Align, Color32, Context, FontData, FontDefinitions, FontFamily, Frame, Id, Key, Layout, Margin,
    Order, Pos2, Rect, RichText, Rounding, ScrollArea, Sense, Stroke, Ui, Vec2, ViewportCommand,
};

use crate::archive_reader::{
    open_archives_auto, ArchiveError, ArchiveReader, OpenArchiveResult,
};
use crate::episode_detector::detect_episodes;
use crate::image_loader::AsyncImageCache;
use crate::models::{
    EpisodeDetectionResult, EpisodeRule, ImageEntry, RecentArchive, SortType, ViewMode,
};
use crate::natural_sort::sort_image_entries;
use crate::split_volume::{
    group_directory_archives, is_archive_or_split_file, ArchiveGroup,
};
use crate::storage::{
    build_archive_key, format_file_size, format_timestamp, now_unix_secs, DesktopPrefsStore,
    PrivateSpaceSession, SecretTapDetector, WindowsHelloHelper,
};

// Palette matching our Android & Desktop dark theme
const BG_PRIMARY: Color32 = Color32::from_rgb(16, 16, 18);
const BG_SURFACE: Color32 = Color32::from_rgb(29, 29, 32);
const BG_SURFACE_ELEV: Color32 = Color32::from_rgb(45, 45, 49);
const ACCENT_BLUE: Color32 = Color32::from_rgb(86, 167, 255);
const ACCENT_PRIVATE: Color32 = Color32::from_rgb(167, 139, 250);
const PRIVATE_BG: Color32 = Color32::from_rgb(34, 27, 58);
const TEXT_PRIMARY: Color32 = Color32::from_rgb(248, 248, 250);
const TEXT_SECONDARY: Color32 = Color32::from_rgb(184, 184, 193);
const TEXT_MUTED: Color32 = Color32::from_rgb(148, 148, 159);
const DIVIDER: Color32 = Color32::from_rgb(55, 55, 60);
const ERROR_RED: Color32 = Color32::from_rgb(248, 113, 113);

#[derive(PartialEq, Eq)]
enum Screen {
    Home,
    Viewer,
}

#[derive(Default)]
struct PasswordPromptState {
    open: bool,
    archive_name: String,
    message: String,
    is_wrong: bool,
    input: String,
    show_plain: bool,
    remember_archive: bool,
    save_to_book: bool,
    error_text: String,
}

#[derive(Default)]
struct PasswordBookModal {
    open: bool,
    input_lines: String,
    show_plain: bool,
    notice: String,
}

#[derive(Default)]
struct PrivateSetupModal {
    open: bool,
    is_changing: bool,
    old_pwd: String,
    new_pwd: String,
    confirm_pwd: String,
    enable_biometric: bool,
    error: String,
}

#[derive(Default)]
struct PrivateUnlockModal {
    open: bool,
    pwd: String,
    error: String,
}

#[derive(Default)]
struct FolderPickerModal {
    open: bool,
    folder_name: String,
    groups: Vec<ArchiveGroup<PathBuf>>,
    checked: Vec<bool>,
}

#[derive(Default)]
struct ImportPrivateModal {
    open: bool,
    items: Vec<RecentArchive>,
    checked: Vec<bool>,
}

struct PreparedArchive {
    opened: OpenArchiveResult,
    sorted: Arc<[ImageEntry]>,
    episodes: EpisodeDetectionResult,
}

struct PendingOpen {
    rx: Receiver<Result<PreparedArchive, ArchiveError>>,
    tried_saved_pwd: bool,
    explicit_pwd: Option<String>,
    remember_pwd: bool,
    save_to_book: bool,
    anchor_name: Option<String>,
}

struct ToastState {
    text: String,
    expires_at: Instant,
}

pub struct ZipPicViewerApp {
    prefs: DesktopPrefsStore,
    session: PrivateSpaceSession,
    tap_detector: SecretTapDetector,
    screen: Screen,
    is_fullscreen: bool,
    last_window_focused: bool,

    // Windows Hello async check & verification
    hello_available: Option<bool>,
    hello_check_rx: Option<Receiver<bool>>,
    hello_verify_rx: Option<Receiver<bool>>,

    // Volume key edge detection on Windows
    prev_vol_down: bool,
    prev_vol_up: bool,

    // Active viewer state
    paths: Vec<PathBuf>,
    archive_key: String,
    is_private_archive: bool,
    reader: Option<Arc<dyn ArchiveReader>>,
    image_cache: Option<AsyncImageCache>,
    pending_open: Option<PendingOpen>,
    viewer_error: Option<(String, bool, bool)>, // (msg, show_pwd_btn, show_split_btn)

    all_sorted: Arc<[ImageEntry]>,
    sorted_entries: Arc<[ImageEntry]>,
    current_index: usize,
    sort_type: SortType,
    view_mode: ViewMode,
    volume_paging: bool,

    episode_rule: EpisodeRule,
    episode_result: EpisodeDetectionResult,
    active_episode_idx: Option<usize>,

    // Single page zoom/pan state
    menu_visible: bool,
    zoom: f32,
    pan: Vec2,
    last_click_time: Option<Instant>,
    pending_single_click: Option<Instant>,

    // Waterfall / Thumbnail scroll sync
    wf_scroll_y: f32,
    wf_scroll_target: Option<f32>,
    thumb_scroll_x: f32,
    thumb_center_requested: bool,

    // Modals
    pwd_prompt: PasswordPromptModalWrap,
    pwd_book_modal: PasswordBookModal,
    private_setup_modal: PrivateSetupModal,
    private_unlock_modal: PrivateUnlockModal,
    folder_modal: FolderPickerModal,
    import_private_modal: ImportPrivateModal,
    episodes_modal_open: bool,
    private_settings_open: bool,

    toast: Option<ToastState>,
}

type PasswordPromptModalWrap = PasswordPromptState;

impl ZipPicViewerApp {
    pub fn new(cc: &eframe::CreationContext<'_>, cli_paths: Vec<PathBuf>) -> Self {
        setup_fonts_and_style(&cc.egui_ctx);

        let prefs = DesktopPrefsStore::new(None);
        let sort_type = prefs.sort_type();
        let view_mode = prefs.view_mode();
        let volume_paging = prefs.volume_key_paging();

        // Check Windows Hello availability asynchronously so startup is instant
        let (tx, rx) = unbounded();
        thread::spawn(move || {
            let _ = tx.send(WindowsHelloHelper::is_available());
        });

        let mut app = Self {
            prefs,
            session: PrivateSpaceSession::new(),
            tap_detector: SecretTapDetector::new(5, 3.0),
            screen: Screen::Home,
            is_fullscreen: false,
            last_window_focused: true,
            hello_available: None,
            hello_check_rx: Some(rx),
            hello_verify_rx: None,
            prev_vol_down: false,
            prev_vol_up: false,
            paths: Vec::new(),
            archive_key: String::new(),
            is_private_archive: false,
            reader: None,
            image_cache: None,
            pending_open: None,
            viewer_error: None,
            all_sorted: Arc::default(),
            sorted_entries: Arc::default(),
            current_index: 0,
            sort_type,
            view_mode,
            volume_paging,
            episode_rule: EpisodeRule::Auto,
            episode_result: EpisodeDetectionResult {
                groups: Vec::new(),
                strategy_label: String::new(),
                rule_used: EpisodeRule::Auto,
            },
            active_episode_idx: None,
            menu_visible: true,
            zoom: 1.0,
            pan: Vec2::ZERO,
            last_click_time: None,
            pending_single_click: None,
            wf_scroll_y: 0.0,
            wf_scroll_target: None,
            thumb_scroll_x: 0.0,
            thumb_center_requested: false,
            pwd_prompt: PasswordPromptState::default(),
            pwd_book_modal: PasswordBookModal::default(),
            private_setup_modal: PrivateSetupModal::default(),
            private_unlock_modal: PrivateUnlockModal::default(),
            folder_modal: FolderPickerModal::default(),
            import_private_modal: ImportPrivateModal::default(),
            episodes_modal_open: false,
            private_settings_open: false,
            toast: None,
        };

        if !cli_paths.is_empty() {
            app.open_paths(&cc.egui_ctx, cli_paths, false, None, false, false, None);
        }

        app
    }

    fn show_toast(&mut self, msg: impl Into<String>) {
        self.toast = Some(ToastState {
            text: msg.into(),
            expires_at: Instant::now() + Duration::from_millis(2000),
        });
    }

    fn close_archive(&mut self) {
        self.save_current_progress();
        self.pending_open = None;
        if let Some(reader) = self.reader.take() {
            reader.cancel_pending_reads();
        }
        self.image_cache = None;
        self.all_sorted = Arc::default();
        self.sorted_entries = Arc::default();
        self.episode_result.groups.clear();
        self.active_episode_idx = None;
        self.viewer_error = None;
        self.episodes_modal_open = false;
        self.zoom = 1.0;
        self.pan = Vec2::ZERO;
    }

    fn save_current_progress(&mut self) {
        if self.archive_key.is_empty() || self.all_sorted.is_empty() {
            return;
        }
        let cur_id = self.sorted_entries.get(self.current_index).map(|e| e.id.as_str());
        let global_idx = cur_id
            .and_then(|id| self.all_sorted.iter().position(|e| e.id == id))
            .unwrap_or(0);
        self.prefs.update_recent_progress(
            &self.archive_key,
            self.all_sorted.len(),
            global_idx,
            self.is_private_archive,
        );
    }

    #[allow(clippy::too_many_arguments)]
    fn open_paths(
        &mut self,
        ctx: &Context,
        paths: Vec<PathBuf>,
        is_private_space: bool,
        explicit_password: Option<String>,
        remember_password: bool,
        save_to_book: bool,
        anchor_name: Option<String>,
    ) {
        self.close_archive();
        self.screen = Screen::Viewer;
        self.paths = paths.clone();
        self.archive_key = build_archive_key(&paths);
        self.is_private_archive =
            is_private_space || self.prefs.is_in_private_space(&self.archive_key);
        self.menu_visible = true;

        let saved_pwd = if explicit_password.is_none() {
            self.prefs.get_saved_password(&self.archive_key)
        } else {
            None
        };
        let password_book = if explicit_password.is_none() {
            self.prefs.get_password_book()
        } else {
            Vec::new()
        };
        let tried_saved_pwd = explicit_password.is_none() && saved_pwd.is_some();

        let (tx, rx) = unbounded();
        self.sort_type = self.prefs.sort_type();
        let sort = self.sort_type;
        let exp_clone = explicit_password.clone();
        let ctx_clone = ctx.clone();

        thread::spawn(move || {
            let res = open_archives_auto(
                &paths,
                exp_clone.as_deref(),
                saved_pwd.as_deref(),
                &password_book,
                true,
            ).map(|opened| {
                let sorted: Arc<[ImageEntry]> = sort_image_entries(opened.reader.list_images(), sort).into();
                let episodes = detect_episodes(&sorted, EpisodeRule::Auto);
                PreparedArchive { opened, sorted, episodes }
            });
            let _ = tx.send(res);
            ctx_clone.request_repaint();
        });

        self.pending_open = Some(PendingOpen {
            rx,
            tried_saved_pwd,
            explicit_pwd: explicit_password,
            remember_pwd: remember_password,
            save_to_book,
            anchor_name,
        });
    }

    fn poll_async_tasks(&mut self, ctx: &Context) {
        if let Some(rx) = &self.hello_check_rx {
            if let Ok(avail) = rx.try_recv() {
                self.hello_available = Some(avail);
                self.hello_check_rx = None;
            }
        }

        if let Some(rx) = &self.hello_verify_rx {
            if let Ok(verified) = rx.try_recv() {
                self.hello_verify_rx = None;
                self.session.is_picking_system_files = false;
                if verified {
                    self.session.unlock(true);
                    self.show_toast("已通过 Windows Hello 解锁加密空间");
                } else {
                    self.open_private_unlock_modal();
                }
            }
        }

        if let Some(pending) = self.pending_open.take() {
            match pending.rx.try_recv() {
                Ok(Ok(open_res)) => {
                    self.on_archive_opened(
                        ctx,
                        open_res,
                        pending.explicit_pwd,
                        pending.remember_pwd,
                        pending.save_to_book,
                        pending.anchor_name,
                    );
                }
                Ok(Err(err)) => {
                    self.on_archive_open_failed(err, pending.tried_saved_pwd);
                }
                Err(crossbeam_channel::TryRecvError::Empty) => {
                    self.pending_open = Some(pending);
                }
                Err(crossbeam_channel::TryRecvError::Disconnected) => {
                    self.viewer_error = Some(("压缩包加载线程意外中断".to_string(), false, false));
                }
            }
        }

        if let Some(cache) = &mut self.image_cache {
            cache.poll_uploads(ctx);
        }
    }

    fn on_archive_opened(
        &mut self,
        ctx: &Context,
        prepared: PreparedArchive,
        explicit_pwd: Option<String>,
        remember_pwd: bool,
        save_to_book: bool,
        anchor_name: Option<String>,
    ) {
        let PreparedArchive { opened: open_res, sorted, episodes } = prepared;
        self.paths = open_res.ordered_paths;
        self.archive_key = build_archive_key(&self.paths);
        self.is_private_archive =
            self.is_private_archive || self.prefs.is_in_private_space(&self.archive_key);

        if remember_pwd {
            if let Some(ref p) = explicit_pwd {
                self.prefs.save_password(&self.archive_key, p);
            }
        }
        if save_to_book {
            if let Some(ref p) = explicit_pwd {
                self.prefs.add_passwords_to_book([p.as_str()]);
            }
        }
        if open_res.matched_from_password_book {
            if let Some(ref p) = open_res.matched_password {
                self.prefs.save_password(&self.archive_key, p);
            }
            self.show_toast("已通过密码本自动解锁");
        }

        if sorted.is_empty() {
            self.viewer_error = Some(("该压缩包中未找到支持的图片文件".to_string(), false, false));
            return;
        }

        let archive_name = open_res.reader.archive_name().to_string();
        let reader_arc: Arc<dyn ArchiveReader> = Arc::from(open_res.reader);
        self.image_cache = Some(AsyncImageCache::new(Arc::clone(&reader_arc), ctx.clone()));
        self.reader = Some(reader_arc);

        self.view_mode = self.prefs.view_mode();
        self.all_sorted = sorted;
        self.episode_rule = EpisodeRule::Auto;
        self.episode_result = episodes;
        self.active_episode_idx = None;
        self.sorted_entries = self.all_sorted.clone();

        let anchor_idx = anchor_name
            .as_deref()
            .and_then(|n| self.sorted_entries.iter().position(|e| e.name == n));
        self.current_index = if let Some(idx) = anchor_idx {
            idx
        } else {
            let saved = self.prefs.get_last_page(&self.archive_key, self.is_private_archive);
            saved.min(self.sorted_entries.len().saturating_sub(1))
        };

        self.prefs.upsert_recent_archive(
            RecentArchive {
                key: self.archive_key.clone(),
                paths: self
                    .paths
                    .iter()
                    .map(|p| p.to_string_lossy().into_owned())
                    .collect(),
                display_name: archive_name,
                last_opened: now_unix_secs(),
                image_count: self.all_sorted.len(),
                last_page: self.current_index,
            },
            self.is_private_archive,
        );

        self.zoom = 1.0;
        self.pan = Vec2::ZERO;
        self.thumb_center_requested = true;
        self.wf_scroll_target = None;
    }

    fn on_archive_open_failed(&mut self, err: ArchiveError, tried_saved_pwd: bool) {
        match err {
            ArchiveError::PasswordRequired {
                is_wrong_password,
                message,
            } => {
                if tried_saved_pwd {
                    self.prefs.clear_saved_password(&self.archive_key);
                }
                let archive_name = self
                    .paths
                    .first()
                    .and_then(|p| p.file_name())
                    .and_then(|n| n.to_str())
                    .unwrap_or("压缩包")
                    .to_string();
                self.pwd_prompt = PasswordPromptState {
                    open: true,
                    archive_name,
                    message,
                    is_wrong: is_wrong_password && !tried_saved_pwd,
                    input: String::new(),
                    show_plain: false,
                    remember_archive: true,
                    save_to_book: false,
                    error_text: if is_wrong_password && !tried_saved_pwd {
                        "密码错误，请重新输入".to_string()
                    } else {
                        String::new()
                    },
                };
            }
            ArchiveError::IncompleteSplit(msg) => {
                self.viewer_error = Some((msg, false, true));
            }
            ArchiveError::Other(msg) => {
                self.viewer_error = Some((format!("无法打开压缩包：{msg}"), false, false));
            }
        }
    }

    fn jump_to_page(&mut self, target: usize) {
        if self.sorted_entries.is_empty() {
            return;
        }
        let clamped = target.min(self.sorted_entries.len() - 1);
        self.current_index = clamped;
        self.zoom = 1.0;
        self.pan = Vec2::ZERO;
        self.thumb_center_requested = true;
        if self.view_mode != ViewMode::SinglePage {
            self.wf_scroll_target = Some(clamped as f32);
        }
    }

    fn step_page(&mut self, delta: isize) {
        if self.sorted_entries.is_empty() {
            return;
        }
        if self.view_mode == ViewMode::SinglePage {
            let nxt = self.current_index as isize + delta;
            if nxt >= 0 && (nxt as usize) < self.sorted_entries.len() {
                self.jump_to_page(nxt as usize);
            } else if delta > 0
                && self
                    .active_episode_idx
                    .is_some_and(|i| i + 1 < self.episode_result.groups.len())
            {
                self.switch_episode_delta(1, false);
            } else if delta < 0 && self.active_episode_idx.is_some_and(|i| i > 0) {
                self.switch_episode_delta(-1, true);
            } else {
                self.show_toast(if delta > 0 {
                    "已经是最后一张图片"
                } else {
                    "已经是第一张图片"
                });
            }
        } else {
            // Waterfall mode: step smoothly by ~600px
            let step = if delta > 0 { 520.0 } else { -520.0 };
            self.wf_scroll_y = (self.wf_scroll_y + step).max(0.0);
        }
    }

    fn apply_sort(&mut self, new_sort: SortType) {
        let Some(reader) = self.reader.as_ref() else { return };
        if new_sort == self.sort_type || self.all_sorted.is_empty() {
            return;
        }
        let cur_id = self
            .sorted_entries
            .get(self.current_index)
            .map(|e| e.id.clone());
        self.sort_type = new_sort;
        self.prefs.set_sort_type(new_sort);
        self.all_sorted = sort_image_entries(reader.list_images(), self.sort_type).into();
        self.episode_result = detect_episodes(&self.all_sorted, self.episode_rule);

        if let (Some(_), Some(ref cid)) = (self.active_episode_idx, &cur_id) {
            if let Some(ep_i) = self.find_episode_idx(cid) {
                self.active_episode_idx = Some(ep_i);
                self.sorted_entries = self.episode_result.groups[ep_i].entries.clone().into();
            } else {
                self.active_episode_idx = None;
                self.sorted_entries = self.all_sorted.clone();
            }
        } else {
            self.active_episode_idx = None;
            self.sorted_entries = self.all_sorted.clone();
        }

        self.current_index = cur_id
            .as_deref()
            .and_then(|id| self.sorted_entries.iter().position(|e| e.id == id))
            .unwrap_or(0);
        self.thumb_center_requested = true;
        self.show_toast(format!("已切换：{}", new_sort.full_label()));
    }

    fn apply_view_mode(&mut self, mode: ViewMode, persist: bool, toast: bool) {
        self.view_mode = mode;
        if persist {
            self.prefs.set_view_mode(mode);
        }
        self.zoom = 1.0;
        self.pan = Vec2::ZERO;
        if mode != ViewMode::SinglePage {
            self.wf_scroll_target = Some(self.current_index as f32);
        }
        self.thumb_center_requested = true;
        if toast {
            self.show_toast(format!("已切换：{}", mode.label()));
        }
    }

    fn find_episode_idx(&self, entry_id: &str) -> Option<usize> {
        self.episode_result
            .groups
            .iter()
            .position(|g| g.entries.iter().any(|e| e.id == entry_id))
    }

    fn enter_episode_filter(&mut self, ep_idx: usize, start_at_end: bool) {
        let Some(grp) = self.episode_result.groups.get(ep_idx) else {
            return;
        };
        if grp.entries.is_empty() {
            return;
        }
        let title = grp.title.clone();
        let count = grp.count();
        self.active_episode_idx = Some(ep_idx);
        self.sorted_entries = grp.entries.clone().into();
        self.current_index = if start_at_end {
            self.sorted_entries.len().saturating_sub(1)
        } else {
            0
        };
        self.zoom = 1.0;
        self.pan = Vec2::ZERO;
        self.thumb_center_requested = true;
        if self.view_mode != ViewMode::SinglePage {
            self.wf_scroll_target = Some(self.current_index as f32);
        }
        self.show_toast(format!("已进入：{title} ({count} 张)"));
    }

    fn jump_to_episode_in_all(&mut self, ep_idx: usize) {
        let Some(grp) = self.episode_result.groups.get(ep_idx) else {
            return;
        };
        let title = grp.title.clone();
        let target = grp
            .start_index_in_all
            .min(self.all_sorted.len().saturating_sub(1));
        self.active_episode_idx = None;
        self.sorted_entries = self.all_sorted.clone();
        self.jump_to_page(target);
        self.show_toast(format!("已跳转到：{title}"));
    }

    fn exit_episode_filter(&mut self, keep_current: bool, toast: bool) {
        if self.active_episode_idx.is_none() {
            return;
        }
        let cur_id = self
            .sorted_entries
            .get(self.current_index)
            .map(|e| e.id.clone());
        self.active_episode_idx = None;
        self.sorted_entries = self.all_sorted.clone();
        let idx = if keep_current {
            cur_id
                .as_deref()
                .and_then(|id| self.all_sorted.iter().position(|e| e.id == id))
                .unwrap_or(0)
        } else {
            0
        };
        self.jump_to_page(idx);
        if toast {
            self.show_toast(format!("已恢复查看全部 ({} 张)", self.all_sorted.len()));
        }
    }

    fn switch_episode_delta(&mut self, delta: isize, start_at_end: bool) {
        let Some(cur) = self.active_episode_idx else {
            return;
        };
        let target = cur as isize + delta;
        if target < 0 || (target as usize) >= self.episode_result.groups.len() {
            self.show_toast(if delta > 0 { "已经是最后一集" } else { "已经是第一集" });
            return;
        }
        self.enter_episode_filter(target as usize, start_at_end);
    }

    // ---- File Pickers & Drag-Drop ----

    fn pick_files_and_open(&mut self, ctx: &Context, append_mode: bool) {
        self.session.is_picking_system_files = true;
        let dialog = rfd::FileDialog::new()
            .set_title(if append_mode {
                "选择要追加的压缩包（支持多选）"
            } else {
                "选择压缩包（可多选不同压缩包合并连看，或选择分卷）"
            })
            .add_filter(
                "压缩包及分卷",
                &[
                    "zip", "cbz", "7z", "cb7", "rar", "cbr", "tar", "tgz", "gz", "001", "002",
                    "z01", "z02", "r00", "r01",
                ],
            )
            .add_filter("所有文件", &["*"]);
        let picked = dialog.pick_files();
        self.session.is_picking_system_files = false;

        let Some(files) = picked else { return };
        if files.is_empty() {
            return;
        }

        if append_mode {
            let existing: std::collections::HashSet<String> = self
                .paths
                .iter()
                .map(|p| p.to_string_lossy().to_lowercase())
                .collect();
            let added: Vec<PathBuf> = files
                .into_iter()
                .filter(|p| !existing.contains(&p.to_string_lossy().to_lowercase()))
                .collect();
            if added.is_empty() {
                self.show_toast("所选压缩包已在当前合集中");
                return;
            }
            let cur_name = self
                .sorted_entries
                .get(self.current_index)
                .map(|e| e.name.clone());
            let mut combined = self.paths.clone();
            combined.extend(added.iter().cloned());
            let is_priv = self.is_private_archive;
            self.show_toast(format!("已追加 {} 个文件并合并", added.len()));
            self.open_paths(ctx, combined, is_priv, None, false, false, cur_name);
        } else {
            let is_priv = self.session.in_private_view();
            self.open_paths(ctx, files, is_priv, None, false, false, None);
        }
    }

    fn pick_folder_and_scan(&mut self) {
        self.session.is_picking_system_files = true;
        let picked = rfd::FileDialog::new()
            .set_title("选择包含压缩包的文件夹")
            .pick_folder();
        self.session.is_picking_system_files = false;

        if let Some(folder) = picked {
            self.open_folder_picker_modal(&folder);
        }
    }

    fn open_folder_picker_modal(&mut self, folder: &Path) {
        let Ok(rd) = std::fs::read_dir(folder) else {
            self.show_toast("无法读取该文件夹");
            return;
        };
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
        if groups.is_empty() {
            self.show_toast("该文件夹中未找到压缩包或分卷文件");
            return;
        }
        let len = groups.len();
        self.folder_modal = FolderPickerModal {
            open: true,
            folder_name: folder
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("文件夹")
                .to_string(),
            groups,
            checked: vec![false; len],
        };
    }

    // ---- Private Space Triggers ----

    fn request_enter_private_space(&mut self, ctx: &Context) {
        if self.session.in_private_view() {
            return;
        }
        if !self.prefs.is_private_space_configured() {
            self.private_setup_modal = PrivateSetupModal {
                open: true,
                is_changing: false,
                old_pwd: String::new(),
                new_pwd: String::new(),
                confirm_pwd: String::new(),
                enable_biometric: self.hello_available.unwrap_or(false),
                error: String::new(),
            };
            return;
        }

        if self.session.is_unlocked {
            self.session.is_viewing_private_space = true;
            return;
        }

        if self.prefs.biometric_unlock_enabled() && self.hello_available == Some(true) {
            self.trigger_windows_hello(ctx);
        } else {
            self.open_private_unlock_modal();
        }
    }

    fn trigger_windows_hello(&mut self, ctx: &Context) {
        if self.hello_verify_rx.is_some() {
            return;
        }
        self.session.is_picking_system_files = true;
        let (tx, rx) = unbounded();
        let ctx_c = ctx.clone();
        thread::spawn(move || {
            let ok = WindowsHelloHelper::request_verification("验证指纹或 Windows Hello 以进入加密空间");
            let _ = tx.send(ok);
            ctx_c.request_repaint();
        });
        self.hello_verify_rx = Some(rx);
    }

    fn open_private_unlock_modal(&mut self) {
        self.private_unlock_modal = PrivateUnlockModal {
            open: true,
            pwd: String::new(),
            error: String::new(),
        };
    }

    fn toggle_fullscreen(&mut self, ctx: &Context) {
        self.is_fullscreen = !self.is_fullscreen;
        ctx.send_viewport_cmd(ViewportCommand::Fullscreen(self.is_fullscreen));
    }

    fn return_home(&mut self, ctx: &Context) {
        self.close_archive();
        if self.is_fullscreen {
            self.is_fullscreen = false;
            ctx.send_viewport_cmd(ViewportCommand::Fullscreen(false));
        }
        self.screen = Screen::Home;
    }

    fn check_window_focus_timeout(&mut self, ctx: &Context) {
        let focused = ctx.input(|i| i.viewport().focused).unwrap_or(true);
        let now = Instant::now();
        if focused && !self.last_window_focused {
            if self.session.on_app_foregrounded(now) {
                self.tap_detector.reset();
            }
        } else if !focused && self.last_window_focused {
            self.session.on_app_backgrounded(now);
        }
        self.last_window_focused = focused;
        self.session.check_timeout(now);
    }

    fn handle_dropped_files(&mut self, ctx: &Context) {
        let dropped: Vec<PathBuf> = ctx.input(|i| {
            i.raw
                .dropped_files
                .iter()
                .filter_map(|df| df.path.clone())
                .collect()
        });
        if dropped.is_empty() {
            return;
        }
        if dropped.len() == 1 && dropped[0].is_dir() {
            self.open_folder_picker_modal(&dropped[0]);
        } else {
            let is_priv = self.session.in_private_view();
            self.open_paths(ctx, dropped, is_priv, None, false, false, None);
        }
    }

    fn handle_viewer_shortcuts(&mut self, ctx: &Context) {
        // Ignore shortcuts when a text-input modal is open
        if self.pwd_prompt.open
            || self.pwd_book_modal.open
            || self.private_setup_modal.open
            || self.private_unlock_modal.open
            || self.folder_modal.open
            || self.import_private_modal.open
            || self.episodes_modal_open
        {
            return;
        }

        // Physical Windows volume keys polling (edge-triggered while focused)
        if self.volume_paging && self.last_window_focused && !self.sorted_entries.is_empty() {
            let (vol_down, vol_up) = poll_windows_volume_keys();
            if vol_down && !self.prev_vol_down {
                self.step_page(1);
            }
            if vol_up && !self.prev_vol_up {
                self.step_page(-1);
            }
            self.prev_vol_down = vol_down;
            self.prev_vol_up = vol_up;
        } else {
            self.prev_vol_down = false;
            self.prev_vol_up = false;
        }

        let (next_k, prev_k, f11_k, esc_k, home_k, end_k) = ctx.input(|i| {
            (
                i.key_pressed(Key::ArrowRight)
                    || i.key_pressed(Key::ArrowDown)
                    || i.key_pressed(Key::PageDown)
                    || i.key_pressed(Key::Space),
                i.key_pressed(Key::ArrowLeft)
                    || i.key_pressed(Key::ArrowUp)
                    || i.key_pressed(Key::PageUp),
                i.key_pressed(Key::F11),
                i.key_pressed(Key::Escape),
                i.key_pressed(Key::Home),
                i.key_pressed(Key::End),
            )
        });

        if f11_k {
            self.toggle_fullscreen(ctx);
        }
        if esc_k {
            if self.is_fullscreen {
                self.toggle_fullscreen(ctx);
            } else {
                self.return_home(ctx);
                return;
            }
        }
        if next_k {
            self.step_page(1);
        } else if prev_k {
            self.step_page(-1);
        } else if home_k {
            self.jump_to_page(0);
        } else if end_k && !self.sorted_entries.is_empty() {
            self.jump_to_page(self.sorted_entries.len() - 1);
        }
    }

    // ---- UI Rendering: Home Screen ----

    fn ui_home(&mut self, ctx: &Context) {
        let inset = ((ctx.screen_rect().width() - 1056.0) * 0.5).max(32.0);
        egui::CentralPanel::default()
            .frame(Frame::none().fill(BG_PRIMARY).inner_margin(Margin::symmetric(inset, 26.0)))
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    let (logo, _) = ui.allocate_exact_size(Vec2::splat(38.0), Sense::hover());
                    draw_album(ui.painter(), logo, Color32::from_rgb(10, 122, 245), Color32::WHITE);
                    ui.add_space(3.0);
                    ui.label(RichText::new("压缩包看图").size(25.0).strong().color(TEXT_PRIMARY));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        let count = self.prefs.get_password_book().len();
                        let label = if count == 0 { "密码本".into() } else { format!("密码本  {count}") };
                        if ui.add(egui::Button::new(RichText::new(label).size(14.0).color(TEXT_PRIMARY))
                            .fill(BG_SURFACE_ELEV).stroke(Stroke::NONE).rounding(18.0)
                            .min_size(Vec2::new(88.0, 36.0))).clicked() {
                            self.pwd_book_modal.open = true;
                            self.pwd_book_modal.notice.clear();
                        }
                        ui.menu_button(RichText::new("使用帮助").color(TEXT_SECONDARY).size(14.0), |ui| {
                            ui.set_min_width(260.0);
                            ui.spacing_mut().item_spacing.y = 9.0;
                            for (name, shortcut) in [
                                ("翻页", "方向键 / 滚轮 / 音量键"),
                                ("缩放", "Ctrl + 滚轮 / 双击"),
                                ("显示或隐藏菜单", "单击图片"),
                                ("全屏", "F11"),
                                ("管理历史记录", "右键点击记录"),
                            ] {
                                ui.horizontal(|ui| {
                                    ui.label(name);
                                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                        ui.label(RichText::new(shortcut).color(TEXT_SECONDARY));
                                    });
                                });
                            }
                            ui.separator();
                            ui.label("在分集目录中可以追加压缩包。");
                            ui.label("打开加密压缩包时会自动尝试密码本。");
                        });
                    });
                });
                ui.add_space(20.0);
                let height = (ui.available_height() * 0.40).clamp(188.0, 256.0);
                let (hero, _) = ui.allocate_exact_size(Vec2::new(ui.available_width(), height), Sense::hover());
                ui.painter().rect_filled(hero, Rounding::same(24.0), Color32::from_rgb(25, 35, 74));
                ui.painter().rect_stroke(
                    hero.shrink(0.8),
                    Rounding::same(24.0),
                    Stroke::new(1.0, Color32::from_rgba_unmultiplied(150, 180, 255, 72)),
                );
                let dragging = ctx.input(|i| !i.raw.hovered_files.is_empty());
                if dragging {
                    ui.painter().rect_stroke(hero.shrink(2.0), 22.0, Stroke::new(3.0, ACCENT_BLUE));
                }
                let text_origin = Pos2::new(hero.left() + 34.0, hero.center().y - 56.0);
                let p = ui.painter();
                p.text(text_origin, egui::Align2::LEFT_CENTER,
                    if dragging { "松开即可打开" } else { "拖入压缩包或文件夹" },
                    egui::FontId::proportional(26.0), Color32::WHITE);
                p.text(text_origin + Vec2::new(0.0, 36.0), egui::Align2::LEFT_CENTER,
                    "支持 ZIP、7Z、RAR、TAR，可多选连看或合并分卷",
                    egui::FontId::proportional(14.0), Color32::from_rgb(218, 226, 248));
                let stack_buttons = hero.width() < 386.0;
                let button_top = Pos2::new(
                    hero.left() + 34.0,
                    hero.center().y + if stack_buttons { -2.0 } else { 8.0 },
                );
                let first_button = home_button(ui, button_top, "打开压缩包", true);
                if first_button.clicked() {
                    self.pick_files_and_open(ctx, false);
                }
                let second_pos = if stack_buttons {
                    button_top + Vec2::new(0.0, 52.0)
                } else {
                    button_top + Vec2::new(158.0, 0.0)
                };
                if home_button(ui, second_pos, "从文件夹打开", false).clicked() {
                    self.pick_folder_and_scan();
                }
                ui.add_space(24.0);

                // Discreet History Section Header (5 taps on "历史记录" within 3s enters Private Space)
                let in_priv = self.session.in_private_view();
                let items = self.prefs.get_recent_archives(in_priv);

                ui.horizontal(|ui| {
                    let title_text = if in_priv { "加密空间" } else { "历史记录" };
                    let title_color = if in_priv { ACCENT_PRIVATE } else { TEXT_PRIMARY };
                    let title_resp = ui.add(
                        egui::Label::new(
                            RichText::new(title_text)
                                .size(20.0)
                                .strong()
                                .color(title_color),
                        )
                        .sense(Sense::click()),
                    );
                    if !items.is_empty() {
                        ui.label(RichText::new(items.len().to_string()).color(TEXT_MUTED).size(15.0));
                    }
                    if title_resp.clicked() && !in_priv {
                        if self.tap_detector.record_tap(Instant::now()) {
                            self.request_enter_private_space(ctx);
                        }
                    }

                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if !items.is_empty()
                            && ui
                                .add(
                                    egui::Button::new(
                                        RichText::new("清空").size(14.0).color(ACCENT_BLUE),
                                    )
                                    .frame(false),
                                )
                                .clicked()
                        {
                            self.prefs.clear_recent_archives(in_priv);
                        }

                        if in_priv {
                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new("锁定")
                                            .size(12.0)
                                            .strong()
                                            .color(ACCENT_PRIVATE),
                                    )
                                    .frame(false),
                                )
                                .clicked()
                            {
                                self.tap_detector.reset();
                                self.session.lock();
                                self.show_toast("加密空间已锁定");
                            }

                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new("设置").size(12.0).color(ACCENT_PRIVATE),
                                    )
                                    .frame(false),
                                )
                                .clicked()
                            {
                                self.private_settings_open = true;
                            }

                            if ui
                                .add(
                                    egui::Button::new(
                                        RichText::new("导入").size(12.0).color(ACCENT_PRIVATE),
                                    )
                                    .frame(false),
                                )
                                .clicked()
                            {
                                let normal = self.prefs.get_recent_archives(false);
                                if normal.is_empty() {
                                    self.show_toast("当前普通历史记录为空，没有可移入的记录");
                                } else {
                                    let len = normal.len();
                                    self.import_private_modal = ImportPrivateModal {
                                        open: true,
                                        items: normal,
                                        checked: vec![false; len],
                                    };
                                }
                            }
                        }
                    });
                });

                if in_priv {
                    ui.add_space(6.0);
                    Frame::none()
                        .fill(PRIVATE_BG)
                        .stroke(Stroke::new(1.0_f32, Color32::from_rgb(74, 56, 125)))
                        .rounding(Rounding::same(9.0))
                        .inner_margin(Margin::symmetric(12.0, 6.0))
                        .show(ui, |ui| {
                            ui.set_width(ui.available_width());
                            ui.label(
                                RichText::new("加密空间已解锁 · 此处记录独立隐藏，退出应用或切后台超 20 秒自动锁定")
                                    .size(12.0)
                                    .color(Color32::from_rgb(196, 181, 253)),
                            );
                        });
                }

                ui.add_space(8.0);

                // History List
                if items.is_empty() {
                    let (area, _) = ui.allocate_exact_size(ui.available_size(), Sense::hover());
                    let center = area.center();
                    let p = ui.painter();
                    let clock = center - Vec2::new(0.0, 35.0);
                    let line = Stroke::new(2.5, TEXT_MUTED);
                    p.circle_stroke(clock, 19.0, line);
                    p.line_segment([clock - Vec2::new(0.0, 10.0), clock], line);
                    p.line_segment([clock, clock + Vec2::new(8.0, 5.0)], line);
                    p.text(center + Vec2::new(0.0, 12.0), egui::Align2::CENTER_CENTER,
                        if in_priv { "加密空间暂无记录" } else { "暂无历史记录" },
                        egui::FontId::proportional(17.0), TEXT_PRIMARY);
                    p.text(center + Vec2::new(0.0, 42.0), egui::Align2::CENTER_CENTER,
                        if in_priv { "打开压缩包，或从历史记录导入" } else { "打开过的压缩包和阅读进度会显示在这里" },
                        egui::FontId::proportional(14.0), TEXT_MUTED);
                } else {
                    let mut open_req: Option<Vec<PathBuf>> = None;
                    let mut remove_req: Option<String> = None;
                    let mut move_out_req: Option<RecentArchive> = None;

                    ScrollArea::vertical().auto_shrink([false, false]).show(ui, |ui| {
                        for rec in &items {
                            let resp = history_row(ui, rec, in_priv);
                            if resp.clicked() {
                                open_req = Some(rec.paths.iter().map(PathBuf::from).collect());
                            }
                            resp.context_menu(|ui| {
                                if in_priv && ui.button("移出至历史记录").clicked() {
                                    move_out_req = Some(rec.clone());
                                    ui.close_menu();
                                }
                                if ui.button("移除记录").clicked() {
                                    remove_req = Some(rec.key.clone());
                                    ui.close_menu();
                                }
                            });
                            ui.add_space(8.0);
                        }
                    });

                    if let Some(paths) = open_req {
                        self.open_paths(ctx, paths, in_priv, None, false, false, None);
                    }
                    if let Some(key) = remove_req {
                        self.prefs.remove_recent_archive(&key, in_priv);
                    }
                    if let Some(rec) = move_out_req {
                        self.prefs.move_recent_archive(rec, false);
                        self.show_toast("已移出至历史记录");
                    }
                }
            });
    }

    // ---- UI Rendering: Viewer Screen ----

    fn ui_viewer(&mut self, ctx: &Context) {
        self.handle_viewer_shortcuts(ctx);

        // Fire deferred single click (after double-click window passes)
        if let Some(t) = self.pending_single_click {
            if Instant::now().saturating_duration_since(t) >= Duration::from_millis(210) {
                self.pending_single_click = None;
                self.menu_visible = !self.menu_visible;
            } else {
                ctx.request_repaint_after(Duration::from_millis(30));
            }
        }

        egui::CentralPanel::default()
            .frame(Frame::none().fill(Color32::BLACK))
            .show(ctx, |ui| {
                let full_rect = ui.max_rect();

                if self.pending_open.is_some() {
                    ui.centered_and_justified(|ui| {
                        ui.vertical_centered(|ui| {
                            ui.spinner();
                            ui.add_space(10.0);
                            ui.label(RichText::new("正在解析压缩包…").size(15.0).color(TEXT_SECONDARY));
                        });
                    });
                } else if let Some((msg, show_pwd, show_split)) = self.viewer_error.clone() {
                    ui.centered_and_justified(|ui| {
                        ui.vertical_centered(|ui| {
                            ui.label(RichText::new(&msg).size(15.0).color(TEXT_PRIMARY));
                            ui.add_space(16.0);
                            ui.horizontal(|ui| {
                                if show_pwd
                                    && ui
                                        .add(
                                            egui::Button::new(
                                                RichText::new("输入密码").color(Color32::from_rgb(7, 19, 38)).strong(),
                                            )
                                            .fill(ACCENT_BLUE),
                                        )
                                        .clicked()
                                {
                                    self.pwd_prompt.open = true;
                                    self.pwd_prompt.error_text.clear();
                                }
                                if show_split
                                    && ui
                                        .add(
                                            egui::Button::new(
                                                RichText::new("选择全部分卷").color(Color32::from_rgb(7, 19, 38)).strong(),
                                            )
                                            .fill(ACCENT_BLUE),
                                        )
                                        .clicked()
                                {
                                    self.pick_files_and_open(ctx, false);
                                }
                                if ui.button("返回首页").clicked() {
                                    self.return_home(ctx);
                                }
                            });
                        });
                    });
                } else if !self.sorted_entries.is_empty() {
                    match self.view_mode {
                        ViewMode::SinglePage => self.ui_single_page(ui, full_rect),
                        ViewMode::WaterfallGrid => self.ui_waterfall(ui, full_rect, true),
                        ViewMode::WaterfallVertical => self.ui_waterfall(ui, full_rect, false),
                    }
                }

                // Floating Overlay Menus
                if self.menu_visible || self.viewer_error.is_some() || self.pending_open.is_some() {
                    self.ui_top_overlay(ctx, full_rect);
                }
                if self.menu_visible && !self.sorted_entries.is_empty() && self.viewer_error.is_none() && self.pending_open.is_none() {
                    self.ui_bottom_overlay(ctx, full_rect);
                }
            });
    }

    fn ui_single_page(&mut self, ui: &mut Ui, rect: Rect) {
        let resp = ui.allocate_rect(rect, Sense::click_and_drag());

        // Handle scroll wheel. Raw wheel steps page at normal zoom, while
        // smooth deltas keep zoomed-image panning responsive.
        if resp.hovered() {
            let (raw_y, smooth_y, ctrl, hover_pos) = ui.ctx().input(|i| {
                (
                    i.raw_scroll_delta.y,
                    i.smooth_scroll_delta.y,
                    i.modifiers.ctrl || i.modifiers.command,
                    i.pointer.hover_pos(),
                )
            });
            if raw_y.abs() > 0.1 || smooth_y.abs() > 0.1 {
                if ctrl {
                    let direction = if raw_y.abs() > 0.1 { raw_y } else { smooth_y };
                    let factor = if direction > 0.0 { 1.15 } else { 1.0 / 1.15 };
                    let anchor = hover_pos.unwrap_or(rect.center());
                    self.apply_zoom(self.zoom * factor, anchor, rect);
                } else if self.zoom > 1.02 {
                    self.pan.y += (if smooth_y.abs() > 0.1 { smooth_y } else { raw_y }) * 1.4;
                } else if raw_y.abs() > 0.1 {
                    self.step_page(if raw_y > 0.0 { -1 } else { 1 });
                }
            }
        }

        // Drag to pan when zoomed
        if resp.dragged() && self.zoom > 1.02 {
            self.pan += resp.drag_delta();
        }

        // Double click -> zoom 1.0 <-> 2.5, single click -> toggle overlay menu
        if resp.clicked() {
            let now = Instant::now();
            let pos = resp.interact_pointer_pos().unwrap_or(rect.center());
            if let Some(prev) = self.last_click_time {
                if now.saturating_duration_since(prev) < Duration::from_millis(260) {
                    self.last_click_time = None;
                    self.pending_single_click = None;
                    let target = if self.zoom < 1.8 { 2.5 } else { 1.0 };
                    self.apply_zoom(target, pos, rect);
                } else {
                    self.last_click_time = Some(now);
                    self.pending_single_click = Some(now);
                }
            } else {
                self.last_click_time = Some(now);
                self.pending_single_click = Some(now);
            }
        }

        // Draw current image
        let entry = &self.sorted_entries[self.current_index];
        let mut tex_size_and_id: Option<(egui::TextureId, Vec2)> = None;
        let mut decode_failed = false;

        if let Some(cache) = &mut self.image_cache {
            match cache.get_full(entry) {
                Some(Some(tex)) => {
                    tex_size_and_id = Some((tex.id(), tex.size_vec2()));
                }
                Some(None) => {
                    decode_failed = true;
                }
                None => {
                    if let Some(thumb) = cache.peek_thumb(&entry.id) {
                        tex_size_and_id = Some((thumb.id(), thumb.size_vec2()));
                    }
                }
            }
            cache.preload_adjacent(&self.sorted_entries, self.current_index);
        }

        let painter = ui.painter_at(rect);
        if let Some((tex_id, img_sz)) = tex_size_and_id {
            let base_scale = (rect.width() / img_sz.x).min(rect.height() / img_sz.y);
            let scale = base_scale * self.zoom;
            let disp = img_sz * scale;

            // Clamp pan
            let max_x = ((disp.x - rect.width()) * 0.5).max(0.0);
            let max_y = ((disp.y - rect.height()) * 0.5).max(0.0);
            self.pan.x = self.pan.x.clamp(-max_x, max_x);
            self.pan.y = self.pan.y.clamp(-max_y, max_y);

            let center = rect.center() + self.pan;
            let img_rect = Rect::from_center_size(center, disp);
            painter.image(
                tex_id,
                img_rect,
                Rect::from_min_max(Pos2::ZERO, Pos2::new(1.0, 1.0)),
                Color32::WHITE,
            );
        } else if decode_failed {
            painter.text(
                rect.center(),
                egui::Align2::CENTER_CENTER,
                "图片解码失败",
                egui::FontId::proportional(15.0),
                TEXT_SECONDARY,
            );
        } else {
            painter.text(
                rect.center(),
                egui::Align2::CENTER_CENTER,
                "正在解码图片…",
                egui::FontId::proportional(14.0),
                TEXT_SECONDARY,
            );
        }
    }

    fn apply_zoom(&mut self, new_zoom: f32, anchor: Pos2, rect: Rect) {
        let old = self.zoom;
        let clamped = new_zoom.clamp(1.0, 6.0);
        if (clamped - old).abs() < 1e-4 {
            return;
        }
        let ratio = clamped / old;
        let rel = anchor - rect.center() - self.pan;
        self.pan = anchor - rect.center() - rel * ratio;
        self.zoom = clamped;
        if self.zoom <= 1.01 {
            self.zoom = 1.0;
            self.pan = Vec2::ZERO;
        }
    }

    fn ui_waterfall(&mut self, ui: &mut Ui, rect: Rect, is_grid: bool) {
        let w = rect.width().max(320.0);
        let top_pad = 64.0f32;
        let bottom_pad = 180.0f32;

        // Compute item rects in canvas coordinates
        let mut item_rects: Vec<Rect> = Vec::with_capacity(self.sorted_entries.len());
        let total_height: f32;

        if is_grid {
            let gap = 12.0f32;
            let side = 16.0f32;
            let cols = (((w - side * 2.0) / 250.0) as usize).clamp(2, 5);
            let col_w = ((w - side * 2.0 - gap * (cols - 1) as f32) / cols as f32).max(140.0);
            let mut col_y = vec![top_pad; cols];

            for e in self.sorted_entries.iter() {
                let ar = self
                    .image_cache
                    .as_ref()
                    .and_then(|c| c.aspect_ratio(&e.id))
                    .unwrap_or(0.75)
                    .clamp(0.45, 2.2);
                let h = (col_w / ar).max(120.0);
                let best_col = (0..cols)
                    .min_by(|&a, &b| col_y[a].partial_cmp(&col_y[b]).unwrap())
                    .unwrap_or(0);
                let x = side + best_col as f32 * (col_w + gap);
                let y = col_y[best_col];
                item_rects.push(Rect::from_min_size(Pos2::new(x, y), Vec2::new(col_w, h)));
                col_y[best_col] = y + h + gap;
            }
            total_height = col_y.into_iter().fold(top_pad, f32::max) + bottom_pad;
        } else {
            let gap = 6.0f32;
            let target_w = w.min(1080.0);
            let x = (w - target_w) * 0.5;
            let mut cur_y = top_pad;
            for e in self.sorted_entries.iter() {
                let ar = self
                    .image_cache
                    .as_ref()
                    .and_then(|c| c.aspect_ratio(&e.id))
                    .unwrap_or(0.72)
                    .clamp(0.18, 4.5);
                let h = (target_w / ar).max(180.0);
                item_rects.push(Rect::from_min_size(Pos2::new(x, cur_y), Vec2::new(target_w, h)));
                cur_y += h + gap;
            }
            total_height = cur_y + bottom_pad;
        }

        // Apply programmatic scroll target if requested
        if let Some(target_idx_f) = self.wf_scroll_target.take() {
            let idx = (target_idx_f as usize).min(item_rects.len().saturating_sub(1));
            if let Some(r) = item_rects.get(idx) {
                self.wf_scroll_y = (r.top() - 72.0).max(0.0);
            }
        }

        let mut clicked_card: Option<usize> = None;
        let mut toggle_menu = false;

        let scroll_out = ScrollArea::vertical()
            .id_salt("waterfall_scroll")
            .vertical_scroll_offset(self.wf_scroll_y)
            .auto_shrink([false, false])
            .show(ui, |ui| {
                let (canvas_rect, resp) = ui.allocate_exact_size(
                    Vec2::new(w, total_height.max(rect.height())),
                    Sense::click(),
                );
                let origin = canvas_rect.min;
                let clip = ui.clip_rect();
                let vis_top = clip.top() - origin.y - 500.0;
                let vis_bot = clip.bottom() - origin.y + 500.0;

                if resp.clicked() {
                    if let Some(click_pos) = resp.interact_pointer_pos() {
                        let local = click_pos - origin.to_vec2();
                        if let Some(hit) = item_rects.iter().position(|r| r.contains(local)) {
                            if is_grid {
                                clicked_card = Some(hit);
                            } else {
                                toggle_menu = true;
                            }
                        } else {
                            toggle_menu = true;
                        }
                    }
                }

                let painter = ui.painter();

                for (i, local_r) in item_rects.iter().enumerate() {
                    if local_r.bottom() < vis_top || local_r.top() > vis_bot {
                        continue;
                    }
                    let screen_r = local_r.translate(origin.to_vec2());
                    let entry = &self.sorted_entries[i];

                    if is_grid {
                        painter.rect_filled(screen_r, Rounding::same(10.0), BG_SURFACE);
                    } else {
                        painter.rect_filled(screen_r, Rounding::ZERO, BG_PRIMARY);
                    }

                    let tex_id_opt = if let Some(cache) = &mut self.image_cache {
                        if is_grid {
                            cache
                                .get_waterfall(entry, (local_r.width() * 2.0) as u32)
                                .flatten()
                                .map(|t| t.id())
                        } else {
                            cache.get_full(entry).flatten().map(|t| t.id())
                        }
                    } else {
                        None
                    };

                    if let Some(tid) = tex_id_opt {
                        painter.image(
                            tid,
                            screen_r,
                            Rect::from_min_max(Pos2::ZERO, Pos2::new(1.0, 1.0)),
                            Color32::WHITE,
                        );
                    } else {
                        painter.text(
                            screen_r.center(),
                            egui::Align2::CENTER_CENTER,
                            format!("#{}", i + 1),
                            egui::FontId::proportional(13.0),
                            TEXT_MUTED,
                        );
                    }

                    if is_grid {
                        let is_hl = i == self.current_index;
                        painter.rect_stroke(
                            screen_r,
                            Rounding::same(10.0),
                            Stroke::new(
                                if is_hl { 2.5_f32 } else { 1.0_f32 },
                                if is_hl {
                                    ACCENT_BLUE
                                } else {
                                    Color32::from_rgba_unmultiplied(255, 255, 255, 42)
                                },
                            ),
                        );

                        // Page badge
                        let badge = (i + 1).to_string();
                        let bw = (14.0 + badge.len() as f32 * 7.5).max(28.0);
                        let br = Rect::from_min_size(
                            Pos2::new(screen_r.right() - bw - 6.0, screen_r.bottom() - 25.0),
                            Vec2::new(bw, 19.0),
                        );
                        painter.rect_filled(br, Rounding::same(5.0), Color32::from_black_alpha(185));
                        painter.text(
                            br.center(),
                            egui::Align2::CENTER_CENTER,
                            badge,
                            egui::FontId::proportional(11.0),
                            TEXT_PRIMARY,
                        );
                    }
                }
            });

        self.wf_scroll_y = scroll_out.state.offset.y;

        // Update current_index from first visible item
        let check_y = self.wf_scroll_y + top_pad + 20.0;
        if let Some(first_vis) = item_rects.iter().position(|r| r.bottom() >= check_y) {
            if first_vis != self.current_index {
                self.current_index = first_vis;
                self.thumb_center_requested = true;
            }
        }

        if let Some(idx) = clicked_card {
            self.current_index = idx;
            self.apply_view_mode(ViewMode::SinglePage, true, false);
        } else if toggle_menu {
            self.menu_visible = !self.menu_visible;
        }
    }

    fn ui_top_overlay(&mut self, ctx: &Context, full_rect: Rect) {
        let top_rect = full_rect.shrink(12.0);
        egui::Area::new(Id::new("viewer_top_overlay"))
            .fixed_pos(top_rect.min)
            .order(Order::Foreground)
            .show(ctx, |ui| {
                let glass = Frame::none()
                    .fill(Color32::from_rgba_unmultiplied(22, 23, 31, 201))
                    .rounding(24.0)
                    .stroke(Stroke::NONE)
                    .inner_margin(Margin::symmetric(14.0, 9.0))
                    .show(ui, |ui| {
                        ui.set_width(top_rect.width() - 28.0);
                        ui.spacing_mut().button_padding = Vec2::new(10.0, 5.0);
                        ui.horizontal(|ui| {
                            if overlay_btn(ui, "← 返回", false).clicked() {
                                self.return_home(ctx);
                                return;
                            }

                            ui.add_space(6.0);
                            let cur_name = self
                                .sorted_entries
                                .get(self.current_index)
                                .map(|e| e.name.as_str())
                                .unwrap_or("");
                            let arc_name = self
                                .reader
                                .as_ref()
                                .map(|r| r.archive_name())
                                .unwrap_or("");
                            let ep_sub = if let Some(entry) = self.sorted_entries.get(self.current_index) {
                                let ep_i = self
                                    .active_episode_idx
                                    .or_else(|| self.find_episode_idx(&entry.id));
                                match (self.active_episode_idx, ep_i.and_then(|i| self.episode_result.groups.get(i))) {
                                    (Some(_), Some(g)) => format!("[{}] · {arc_name}", g.title),
                                    (None, Some(g)) if self.episode_result.groups.len() > 1 => {
                                        format!("{} · {arc_name}", g.title)
                                    }
                                    _ => arc_name.to_string(),
                                }
                            } else {
                                arc_name.to_string()
                            };

                            let title_width = (ui.available_width() - 470.0).max(90.0);
                            ui.allocate_ui_with_layout(Vec2::new(title_width, 40.0), Layout::top_down(Align::Min), |ui| {
                                ui.add(egui::Label::new(RichText::new(cur_name).size(15.0).color(TEXT_PRIMARY)).truncate());
                                ui.add(egui::Label::new(RichText::new(ep_sub).size(12.0).color(TEXT_SECONDARY)).truncate());
                            });

                            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                if overlay_btn(ui, "全屏", self.is_fullscreen).clicked() {
                                    self.toggle_fullscreen(ctx);
                                }

                                // Sort dropdown menu
                                let mut picked_sort: Option<SortType> = None;
                                ui.menu_button(
                                    RichText::new(format!("{}  ▾", self.sort_type.short_label()))
                                        .size(12.0)
                                        .color(TEXT_PRIMARY),
                                    |ui| {
                                        for st in SortType::all() {
                                            if ui
                                                .selectable_label(st == self.sort_type, st.full_label())
                                                .clicked()
                                            {
                                                picked_sort = Some(st);
                                                ui.close_menu();
                                            }
                                        }
                                    },
                                );
                                if let Some(s) = picked_sort {
                                    self.apply_sort(s);
                                }

                                // Volume paging toggle
                                let vol_lbl = if self.volume_paging {
                                    "音量翻页 · 开"
                                } else {
                                    "音量翻页 · 关"
                                };
                                if overlay_btn(ui, vol_lbl, self.volume_paging).clicked() {
                                    self.volume_paging = !self.volume_paging;
                                    self.prefs.set_volume_key_paging(self.volume_paging);
                                    self.show_toast(if self.volume_paging {
                                        "已开启音量键翻页"
                                    } else {
                                        "已关闭音量键翻页"
                                    });
                                }

                                // View mode dropdown menu
                                let mut picked_mode: Option<ViewMode> = None;
                                ui.menu_button(
                                    RichText::new(format!("{}  ▾", self.view_mode.short_label()))
                                        .size(12.0)
                                        .color(TEXT_PRIMARY),
                                    |ui| {
                                        for vm in ViewMode::all() {
                                            if ui
                                                .selectable_label(vm == self.view_mode, vm.label())
                                                .clicked()
                                            {
                                                picked_mode = Some(vm);
                                                ui.close_menu();
                                            }
                                        }
                                    },
                                );
                                if let Some(m) = picked_mode {
                                    self.apply_view_mode(m, true, true);
                                }

                                // Episodes button
                                let ep_cnt = self.episode_result.groups.len();
                                let ep_lbl = if ep_cnt > 1 {
                                    format!("分集 ({ep_cnt})")
                                } else {
                                    "分集".to_string()
                                };
                                if overlay_btn(ui, &ep_lbl, self.active_episode_idx.is_some()).clicked()
                                {
                                    self.episodes_modal_open = true;
                                }
                            });
                        });
                    });
                glass_rim(ui, glass.response.rect, 24.0);
            });
    }

    fn ui_bottom_overlay(&mut self, ctx: &Context, full_rect: Rect) {
        let has_ep_bar = self.active_episode_idx.is_some();
        let panel_h = if has_ep_bar { 208.0 } else { 174.0 };
        let panel_w = (full_rect.width() - 24.0).min(1056.0);
        let origin = Pos2::new(full_rect.center().x - panel_w * 0.5, (full_rect.bottom() - panel_h).max(60.0));

        egui::Area::new(Id::new("viewer_bottom_overlay"))
            .fixed_pos(origin)
            .order(Order::Foreground)
            .show(ctx, |ui| {
                let glass = Frame::none()
                    .fill(Color32::from_rgba_unmultiplied(22, 23, 31, 201))
                    .rounding(24.0)
                    .stroke(Stroke::NONE)
                    .inner_margin(Margin::symmetric(16.0, 10.0))
                    .show(ui, |ui| {
                        ui.set_width(panel_w - 32.0);

                        // Single-episode quick navigation row
                        if let Some(ep_i) = self.active_episode_idx {
                            let ep_total = self.episode_result.groups.len();
                            let ep_title = self
                                .episode_result
                                .groups
                                .get(ep_i)
                                .map(|g| g.title.clone())
                                .unwrap_or_default();
                            ui.horizontal(|ui| {
                                if ui
                                    .add_enabled(
                                        ep_i > 0,
                                        egui::Button::new(
                                            RichText::new("上一集").size(12.0).color(ACCENT_BLUE),
                                        )
                                        .frame(false),
                                    )
                                    .clicked()
                                {
                                    self.switch_episode_delta(-1, false);
                                }

                                ui.with_layout(Layout::centered_and_justified(egui::Direction::LeftToRight), |ui| {
                                    if ui
                                        .add(
                                            egui::Button::new(
                                                RichText::new(format!(
                                                    "{ep_title} ({}/{ep_total})",
                                                    ep_i + 1
                                                ))
                                                .size(12.0)
                                                .strong()
                                                .color(TEXT_PRIMARY),
                                            )
                                            .frame(false),
                                        )
                                        .clicked()
                                    {
                                        self.episodes_modal_open = true;
                                    }
                                });

                                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                    if ui
                                        .add(
                                            egui::Button::new(
                                                RichText::new("全部").size(12.0).color(TEXT_SECONDARY),
                                            )
                                            .frame(false),
                                        )
                                        .clicked()
                                    {
                                        self.exit_episode_filter(true, true);
                                    }
                                    if ui
                                        .add_enabled(
                                            ep_i + 1 < ep_total,
                                            egui::Button::new(
                                                RichText::new("下一集").size(12.0).color(ACCENT_BLUE),
                                            )
                                            .frame(false),
                                        )
                                        .clicked()
                                    {
                                        self.switch_episode_delta(1, false);
                                    }
                                });
                            });
                            ui.add_space(4.0);
                        }

                        // Page indicator + metadata
                        let total = self.sorted_entries.len();
                        let meta_text = if let Some(e) = self.sorted_entries.get(self.current_index) {
                            let mut parts = Vec::new();
                            let ts = format_timestamp(e.last_modified);
                            if !ts.is_empty() {
                                parts.push(ts);
                            }
                            if e.size > 0 {
                                parts.push(format_file_size(e.size));
                            }
                            parts.join(" · ")
                        } else {
                            String::new()
                        };

                        ui.horizontal(|ui| {
                            ui.label(
                                RichText::new(format!("{} / {total}", self.current_index + 1))
                                    .size(13.0)
                                    .strong()
                                    .color(TEXT_PRIMARY),
                            );
                            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                ui.label(RichText::new(meta_text).size(12.0).color(TEXT_SECONDARY));
                            });
                        });

                        ui.add_space(6.0);

                        // Horizontal Virtualized Thumbnail Strip
                        let strip_w = ui.available_width();
                        let item_w = 55.0f32;
                        let item_h = 70.0f32;
                        let gap = 8.0f32;
                        let stride = item_w + gap;
                        let pad_x = 10.0f32;
                        let total_strip_w = (pad_x * 2.0 + (total as f32 * stride - gap).max(0.0)).max(strip_w);

                        if self.thumb_center_requested {
                            self.thumb_center_requested = false;
                            let target_x = pad_x + self.current_index as f32 * stride - (strip_w - item_w) * 0.5;
                            self.thumb_scroll_x = target_x.clamp(0.0, (total_strip_w - strip_w).max(0.0));
                        }

                        let mut clicked_thumb: Option<usize> = None;
                        let scroll_out = ScrollArea::horizontal()
                            .id_salt("thumb_strip_scroll")
                            .horizontal_scroll_offset(self.thumb_scroll_x)
                            .max_height(item_h + 10.0)
                            .show(ui, |ui| {
                                let (canvas_rect, resp) = ui.allocate_exact_size(
                                    Vec2::new(total_strip_w, item_h + 6.0),
                                    Sense::click_and_drag(),
                                );

                                // Mouse wheel scrolls thumbnail strip horizontally
                                if resp.hovered() {
                                    let dy = ui.ctx().input(|i| i.smooth_scroll_delta.y);
                                    if dy.abs() > 0.5 {
                                        self.thumb_scroll_x = (self.thumb_scroll_x - dy * 1.6)
                                            .clamp(0.0, (total_strip_w - strip_w).max(0.0));
                                    }
                                }
                                if resp.dragged() {
                                    self.thumb_scroll_x = (self.thumb_scroll_x - resp.drag_delta().x)
                                        .clamp(0.0, (total_strip_w - strip_w).max(0.0));
                                }
                                if resp.clicked() {
                                    if let Some(p) = resp.interact_pointer_pos() {
                                        let lx = p.x - canvas_rect.left() - pad_x;
                                        if lx >= 0.0 {
                                            let idx = (lx / stride) as usize;
                                            if idx < total {
                                                clicked_thumb = Some(idx);
                                            }
                                        }
                                    }
                                }

                                let clip = ui.clip_rect();
                                let vis_l = (clip.left() - canvas_rect.left() - pad_x - item_w).max(0.0);
                                let vis_r = (clip.right() - canvas_rect.left() - pad_x + item_w).max(0.0);
                                let first = ((vis_l / stride) as usize).saturating_sub(2);
                                let last = ((vis_r / stride) as usize + 3).min(total.saturating_sub(1));

                                let painter = ui.painter();
                                for i in first..=last {
                                    let x = canvas_rect.left() + pad_x + i as f32 * stride;
                                    let y = canvas_rect.top() + 3.0;
                                    let r = Rect::from_min_size(Pos2::new(x, y), Vec2::new(item_w, item_h));
                                    let is_sel = i == self.current_index;

                                    painter.rect_filled(r, Rounding::same(7.0), BG_SURFACE_ELEV);

                                    if let Some(cache) = &mut self.image_cache {
                                        if let Some(Some(tex)) = cache.get_thumb(&self.sorted_entries[i]) {
                                            // Center-crop UV calculation
                                            let tsz = tex.size_vec2();
                                            let uv = center_crop_uv(tsz, Vec2::new(item_w, item_h));
                                            egui::Image::new(tex).uv(uv).rounding(7.0).paint_at(ui, r);
                                        } else {
                                            painter.text(
                                                r.center(),
                                                egui::Align2::CENTER_CENTER,
                                                format!("{}", i + 1),
                                                egui::FontId::proportional(11.0),
                                                TEXT_MUTED,
                                            );
                                        }
                                    }

                                    if !is_sel {
                                        painter.rect_filled(r, Rounding::same(7.0), Color32::from_black_alpha(60));
                                    }

                                    painter.rect_stroke(
                                        r,
                                        Rounding::same(7.0),
                                        Stroke::new(
                                            if is_sel { 2.5_f32 } else { 1.0_f32 },
                                            if is_sel {
                                                ACCENT_BLUE
                                            } else {
                                                Color32::from_rgba_unmultiplied(255, 255, 255, 50)
                                            },
                                        ),
                                    );

                                    if !is_sel { continue; }
                                    let btxt = (i + 1).to_string();
                                    let bw = (10.0 + btxt.len() as f32 * 6.5).max(22.0);
                                    let br = Rect::from_min_size(
                                        Pos2::new(r.right() - bw - 4.0, r.bottom() - 19.0),
                                        Vec2::new(bw, 16.0),
                                    );
                                    painter.rect_filled(br, Rounding::same(4.0), Color32::from_black_alpha(185));
                                    painter.text(
                                        br.center(),
                                        egui::Align2::CENTER_CENTER,
                                        btxt,
                                        egui::FontId::proportional(10.0),
                                        TEXT_PRIMARY,
                                    );
                                }
                            });
                        self.thumb_scroll_x = scroll_out.state.offset.x;

                        if let Some(idx) = clicked_thumb {
                            self.jump_to_page(idx);
                        }

                        ui.add_space(4.0);

                        // Page seek slider
                        if total > 1 {
                            let mut slider_val = self.current_index;
                            ui.spacing_mut().slider_width = ui.available_width() - 8.0;
                            let slider_resp = ui.add(
                                egui::Slider::new(&mut slider_val, 0..=(total - 1))
                                    .show_value(false),
                            );
                            if slider_resp.changed() && slider_val != self.current_index {
                                self.jump_to_page(slider_val);
                            }
                        }
                    });
                glass_rim(ui, glass.response.rect, 24.0);
            });
    }

    // ---- Modal Dialogs ----

    fn ui_modals(&mut self, ctx: &Context) {
        self.ui_password_book_modal(ctx);
        self.ui_archive_password_modal(ctx);
        self.ui_episodes_modal(ctx);
        self.ui_folder_modal(ctx);
        self.ui_private_setup_modal(ctx);
        self.ui_private_unlock_modal(ctx);
        self.ui_private_settings_modal(ctx);
        self.ui_import_private_modal(ctx);
        self.ui_toast(ctx);
    }

    fn ui_password_book_modal(&mut self, ctx: &Context) {
        if !self.pwd_book_modal.open {
            return;
        }
        let mut open = true;
        egui::Window::new("密码本（常用密码管理）")
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, Vec2::ZERO)
            .fixed_size(Vec2::new(450.0, 420.0))
            .show(ctx, |ui| {
                ui.label(
                    RichText::new("导入加密压缩包时会自动依次尝试以下常用密码，均不匹配后再提示手动输入。")
                        .size(12.0)
                        .color(TEXT_SECONDARY),
                );
                ui.add_space(8.0);

                ui.horizontal(|ui| {
                    ui.add(
                        egui::TextEdit::multiline(&mut self.pwd_book_modal.input_lines)
                            .hint_text("输入常用密码（支持多行批量粘贴）")
                            .desired_rows(2)
                            .desired_width(345.0),
                    );
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new("添加").strong().color(Color32::from_rgb(7, 19, 38)),
                            )
                            .fill(ACCENT_BLUE)
                            .min_size(Vec2::new(72.0, 44.0)),
                        )
                        .clicked()
                    {
                        let lines: Vec<String> = self
                            .pwd_book_modal
                            .input_lines
                            .lines()
                            .map(|l| l.trim().to_string())
                            .filter(|l| !l.is_empty())
                            .collect();
                        let added = self.prefs.add_passwords_to_book(&lines);
                        if added > 0 {
                            self.pwd_book_modal.input_lines.clear();
                            self.pwd_book_modal.notice = format!("已添加 {added} 个常用密码");
                        } else {
                            self.pwd_book_modal.notice = "密码已存在或输入为空".to_string();
                        }
                    }
                });

                if !self.pwd_book_modal.notice.is_empty() {
                    ui.add_space(4.0);
                    ui.label(
                        RichText::new(&self.pwd_book_modal.notice)
                            .size(12.0)
                            .color(ACCENT_BLUE),
                    );
                }

                ui.add_space(8.0);
                let book = self.prefs.get_password_book();
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new(format!("已存 {} 个常用密码", book.len()))
                            .size(12.0)
                            .color(TEXT_SECONDARY),
                    );
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if !book.is_empty() {
                            if ui.button("清空").clicked() {
                                self.prefs.clear_password_book();
                                self.pwd_book_modal.notice = "已清空密码本".to_string();
                            }
                            let mask_lbl = if self.pwd_book_modal.show_plain {
                                "隐藏明文"
                            } else {
                                "显示明文"
                            };
                            if ui.button(mask_lbl).clicked() {
                                self.pwd_book_modal.show_plain = !self.pwd_book_modal.show_plain;
                            }
                        }
                    });
                });

                ui.separator();

                let mut to_remove: Option<String> = None;
                if book.is_empty() {
                    ui.add_space(36.0);
                    ui.vertical_centered(|ui| {
                        ui.label(
                            RichText::new("密码本为空，在上方添加常用密码即可自动尝试解锁")
                                .size(13.0)
                                .color(TEXT_MUTED),
                        );
                    });
                } else {
                    ScrollArea::vertical().max_height(215.0).show(ui, |ui| {
                        for pwd in &book {
                            ui.horizontal(|ui| {
                                let shown = if self.pwd_book_modal.show_plain {
                                    pwd.clone()
                                } else {
                                    mask_password(pwd)
                                };
                                ui.label(RichText::new(shown).size(13.0).color(TEXT_PRIMARY));
                                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                    if ui
                                        .add(
                                            egui::Button::new(
                                                RichText::new("删除").size(12.0).color(ERROR_RED),
                                            )
                                            .frame(false),
                                        )
                                        .clicked()
                                    {
                                        to_remove = Some(pwd.clone());
                                    }
                                });
                            });
                            ui.separator();
                        }
                    });
                }
                if let Some(rm) = to_remove {
                    self.prefs.remove_password_from_book(&rm);
                }
            });
        if !open {
            self.pwd_book_modal.open = false;
        }
    }

    fn ui_archive_password_modal(&mut self, ctx: &Context) {
        if !self.pwd_prompt.open {
            return;
        }
        let mut submit = false;
        let mut cancel = false;
        let mut open_book = false;

        egui::Window::new("输入压缩包密码")
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, Vec2::ZERO)
            .fixed_size(Vec2::new(410.0, 240.0))
            .show(ctx, |ui| {
                ui.label(
                    RichText::new(format!("压缩包：{}", self.pwd_prompt.archive_name))
                        .size(14.0)
                        .strong()
                        .color(TEXT_PRIMARY),
                );
                ui.add_space(4.0);
                ui.label(
                    RichText::new(&self.pwd_prompt.message)
                        .size(12.0)
                        .color(if self.pwd_prompt.is_wrong {
                            ERROR_RED
                        } else {
                            TEXT_SECONDARY
                        }),
                );
                ui.add_space(10.0);

                ui.horizontal(|ui| {
                    let te = ui.add(
                        egui::TextEdit::singleline(&mut self.pwd_prompt.input)
                            .password(!self.pwd_prompt.show_plain)
                            .hint_text("请输入密码")
                            .desired_width(310.0),
                    );
                    if te.lost_focus() && ui.input(|i| i.key_pressed(Key::Enter)) {
                        submit = true;
                    }
                    if ui
                        .button(if self.pwd_prompt.show_plain { "隐藏" } else { "显示" })
                        .clicked()
                    {
                        self.pwd_prompt.show_plain = !self.pwd_prompt.show_plain;
                    }
                });

                if !self.pwd_prompt.error_text.is_empty() {
                    ui.add_space(4.0);
                    ui.label(RichText::new(&self.pwd_prompt.error_text).size(12.0).color(ERROR_RED));
                }

                ui.add_space(8.0);
                ui.checkbox(&mut self.pwd_prompt.remember_archive, "记住该压缩包密码");
                ui.checkbox(
                    &mut self.pwd_prompt.save_to_book,
                    "同时存入密码本（常用密码）",
                );

                ui.add_space(12.0);
                ui.horizontal(|ui| {
                    if ui
                        .add(
                            egui::Button::new(RichText::new("管理密码本").size(12.0).color(ACCENT_BLUE))
                                .frame(false),
                        )
                        .clicked()
                    {
                        open_book = true;
                    }

                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("确定").strong().color(Color32::from_rgb(7, 19, 38)),
                                )
                                .fill(ACCENT_BLUE),
                            )
                            .clicked()
                        {
                            submit = true;
                        }
                        if ui.button("取消").clicked() {
                            cancel = true;
                        }
                    });
                });
            });

        if open_book {
            self.pwd_book_modal.open = true;
        }
        if submit {
            if self.pwd_prompt.input.is_empty() {
                self.pwd_prompt.error_text = "密码不能为空".to_string();
            } else {
                let pwd = self.pwd_prompt.input.clone();
                let remember = self.pwd_prompt.remember_archive;
                let to_book = self.pwd_prompt.save_to_book;
                self.pwd_prompt.open = false;
                let paths = self.paths.clone();
                let is_priv = self.is_private_archive;
                self.open_paths(ctx, paths, is_priv, Some(pwd), remember, to_book, None);
            }
        } else if cancel {
            self.pwd_prompt.open = false;
            self.viewer_error = Some((
                "该压缩包已加密，需要输入密码才能查看图片".to_string(),
                true,
                false,
            ));
        }
    }

    fn ui_episodes_modal(&mut self, ctx: &Context) {
        if !self.episodes_modal_open {
            return;
        }
        let mut open = true;
        let mut new_rule_req: Option<EpisodeRule> = None;
        let mut select_ep_req: Option<usize> = None;
        let mut jump_ep_req: Option<usize> = None;
        let mut show_all_req = false;
        let mut append_req = false;

        let cur_id = self
            .sorted_entries
            .get(self.current_index)
            .map(|e| e.id.clone());
        let hl_idx = self
            .active_episode_idx
            .or_else(|| cur_id.as_deref().and_then(|id| self.find_episode_idx(id)));

        egui::Window::new(format!("智能分集（共 {} 集）", self.episode_result.groups.len()))
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, Vec2::ZERO)
            .fixed_size(Vec2::new(500.0, 520.0))
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new(&self.episode_result.strategy_label)
                            .size(12.0)
                            .color(TEXT_SECONDARY),
                    );
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if self.active_episode_idx.is_some()
                            && ui
                                .add(
                                    egui::Button::new(
                                        RichText::new("查看全部").strong().color(Color32::from_rgb(7, 19, 38)),
                                    )
                                    .fill(ACCENT_BLUE),
                                )
                                .clicked()
                        {
                            show_all_req = true;
                        }
                        if ui.button("+ 追加压缩包").clicked() {
                            append_req = true;
                        }
                    });
                });

                ui.add_space(6.0);
                ui.horizontal(|ui| {
                    for r in EpisodeRule::all() {
                        let active = r == self.episode_rule;
                        if overlay_btn(ui, r.label(), active).clicked() && !active {
                            new_rule_req = Some(r);
                        }
                    }
                });

                ui.add_space(4.0);
                ui.label(
                    RichText::new("点击“看本集”专注浏览该分集 · 点击“跳转”可在全部图片中直接定位")
                        .size(11.0)
                        .color(TEXT_MUTED),
                );
                ui.separator();

                let groups_snap = &self.episode_result.groups;
                ScrollArea::vertical().max_height(390.0).show(ui, |ui| {
                    for (idx, grp) in groups_snap.iter().enumerate() {
                        let is_cur = hl_idx == Some(idx);
                        Frame::none()
                            .fill(BG_SURFACE_ELEV)
                            .stroke(Stroke::new(1.0_f32, if is_cur { ACCENT_BLUE } else { DIVIDER }))
                            .rounding(Rounding::same(10.0))
                            .inner_margin(Margin::symmetric(10.0, 8.0))
                            .show(ui, |ui| {
                                ui.set_width(ui.available_width());
                                ui.horizontal(|ui| {
                                    // Episode cover thumbnail
                                    let (cr, _) = ui.allocate_exact_size(Vec2::new(42.0, 56.0), Sense::hover());
                                    ui.painter().rect_filled(cr, Rounding::same(5.0), Color32::from_rgb(18, 23, 34));
                                    if let Some(first_e) = grp.entries.first().filter(|_| ui.is_rect_visible(cr)) {
                                        if let Some(cache) = &mut self.image_cache {
                                            if let Some(Some(tex)) = cache.get_thumb(first_e) {
                                                let uv = center_crop_uv(tex.size_vec2(), Vec2::new(42.0, 56.0));
                                                ui.painter().image(tex.id(), cr, uv, Color32::WHITE);
                                            }
                                        }
                                    }

                                    ui.vertical(|ui| {
                                        ui.label(
                                            RichText::new(&grp.title)
                                                .size(13.5)
                                                .strong()
                                                .color(if is_cur { ACCENT_BLUE } else { TEXT_PRIMARY }),
                                        );
                                        let rng = if grp.start_index_in_all == grp.end_index_in_all {
                                            format!("第 {} 页", grp.start_index_in_all + 1)
                                        } else {
                                            format!(
                                                "第 {} - {} 页",
                                                grp.start_index_in_all + 1,
                                                grp.end_index_in_all + 1
                                            )
                                        };
                                        ui.label(
                                            RichText::new(format!("{} 张 · {rng}", grp.count()))
                                                .size(12.0)
                                                .color(TEXT_SECONDARY),
                                        );
                                    });

                                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                        if ui.button("跳转").clicked() {
                                            jump_ep_req = Some(idx);
                                        }
                                        if overlay_btn(ui, "看本集", is_cur).clicked() {
                                            select_ep_req = Some(idx);
                                        }
                                    });
                                });
                            });
                        ui.add_space(6.0);
                    }
                });
            });

        if !open {
            self.episodes_modal_open = false;
        }
        if let Some(rule) = new_rule_req {
            self.episode_rule = rule;
            self.episode_result = detect_episodes(&self.all_sorted, rule);
            if self.active_episode_idx.is_some() {
                self.exit_episode_filter(true, false);
            }
        }
        if let Some(i) = select_ep_req {
            self.episodes_modal_open = false;
            self.enter_episode_filter(i, false);
        }
        if let Some(i) = jump_ep_req {
            self.episodes_modal_open = false;
            self.jump_to_episode_in_all(i);
        }
        if show_all_req {
            self.episodes_modal_open = false;
            self.exit_episode_filter(true, true);
        }
        if append_req {
            self.episodes_modal_open = false;
            self.pick_files_and_open(ctx, true);
        }
    }

    fn ui_folder_modal(&mut self, ctx: &Context) {
        if !self.folder_modal.open {
            return;
        }
        let mut open = true;
        let mut launch_paths: Option<Vec<PathBuf>> = None;

        egui::Window::new(format!(
            "文件夹中的压缩包：{}（共 {} 项）",
            self.folder_modal.folder_name,
            self.folder_modal.groups.len()
        ))
        .open(&mut open)
        .collapsible(false)
        .resizable(false)
        .anchor(egui::Align2::CENTER_CENTER, Vec2::ZERO)
        .fixed_size(Vec2::new(500.0, 440.0))
        .show(ctx, |ui| {
            ui.label(
                RichText::new("点击单个项目右侧“打开”立即浏览，或勾选多个压缩包后点击“合并连看”。")
                    .size(12.0)
                    .color(TEXT_SECONDARY),
            );
            ui.add_space(6.0);

            ScrollArea::vertical().max_height(325.0).show(ui, |ui| {
                for (i, grp) in self.folder_modal.groups.iter().enumerate() {
                    ui.horizontal(|ui| {
                        let vol = if grp.items.len() > 1 {
                            format!(" · 分卷({}卷)", grp.items.len())
                        } else {
                            String::new()
                        };
                        let label = format!(
                            "{}{vol}  ({})",
                            grp.display_name,
                            format_file_size(grp.total_size)
                        );
                        ui.checkbox(&mut self.folder_modal.checked[i], label);
                        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                            if ui.button("打开").clicked() {
                                launch_paths = Some(grp.items.clone());
                            }
                        });
                    });
                    ui.separator();
                }
            });

            ui.add_space(8.0);
            ui.horizontal(|ui| {
                if ui.button("全选").clicked() {
                    self.folder_modal.checked.fill(true);
                }
                if ui.button("取消全选").clicked() {
                    self.folder_modal.checked.fill(false);
                }
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new("合并连看")
                                    .strong()
                                    .color(Color32::from_rgb(7, 19, 38)),
                            )
                            .fill(ACCENT_BLUE),
                        )
                        .clicked()
                    {
                        let selected: Vec<PathBuf> = self
                            .folder_modal
                            .groups
                            .iter()
                            .enumerate()
                            .filter(|(i, _)| self.folder_modal.checked[*i])
                            .flat_map(|(_, g)| g.items.iter().cloned())
                            .collect();
                        if !selected.is_empty() {
                            launch_paths = Some(selected);
                        }
                    }
                });
            });
        });

        if !open {
            self.folder_modal.open = false;
        }
        if let Some(paths) = launch_paths {
            self.folder_modal.open = false;
            let is_priv = self.session.in_private_view();
            self.open_paths(ctx, paths, is_priv, None, false, false, None);
        }
    }

    fn ui_private_setup_modal(&mut self, ctx: &Context) {
        if !self.private_setup_modal.open {
            return;
        }
        let mut open = true;
        let mut done = false;
        let title = if self.private_setup_modal.is_changing {
            "修改加密空间密码"
        } else {
            "设置加密空间密码"
        };

        egui::Window::new(title)
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, Vec2::ZERO)
            .fixed_size(Vec2::new(390.0, 260.0))
            .show(ctx, |ui| {
                if !self.private_setup_modal.is_changing {
                    ui.label(
                        RichText::new("首次进入加密空间请设置独立密码（至少 4 位），加密空间记录与普通历史记录完全隔离。")
                            .size(12.0)
                            .color(TEXT_SECONDARY),
                    );
                    ui.add_space(8.0);
                } else {
                    ui.add(
                        egui::TextEdit::singleline(&mut self.private_setup_modal.old_pwd)
                            .password(true)
                            .hint_text("请输入原密码")
                            .desired_width(350.0),
                    );
                    ui.add_space(6.0);
                }

                ui.add(
                    egui::TextEdit::singleline(&mut self.private_setup_modal.new_pwd)
                        .password(true)
                        .hint_text("请输入新密码（至少 4 位）")
                        .desired_width(350.0),
                );
                ui.add_space(6.0);
                let confirm_te = ui.add(
                    egui::TextEdit::singleline(&mut self.private_setup_modal.confirm_pwd)
                        .password(true)
                        .hint_text("请再次输入确认密码")
                        .desired_width(350.0),
                );
                if confirm_te.lost_focus() && ui.input(|i| i.key_pressed(Key::Enter)) {
                    done = true;
                }

                if !self.private_setup_modal.is_changing && self.hello_available == Some(true) {
                    ui.add_space(6.0);
                    ui.checkbox(
                        &mut self.private_setup_modal.enable_biometric,
                        "允许使用 Windows Hello（指纹 / 人脸 / PIN）解锁",
                    );
                }

                if !self.private_setup_modal.error.is_empty() {
                    ui.add_space(4.0);
                    ui.label(RichText::new(&self.private_setup_modal.error).size(12.0).color(ERROR_RED));
                }

                ui.add_space(12.0);
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new("确定").strong().color(Color32::from_rgb(7, 19, 38)),
                            )
                            .fill(ACCENT_BLUE),
                        )
                        .clicked()
                    {
                        done = true;
                    }
                    if ui.button("取消").clicked() {
                        self.private_setup_modal.open = false;
                    }
                });
            });

        if !open {
            self.private_setup_modal.open = false;
        }
        if done {
            if self.private_setup_modal.is_changing
                && !self
                    .prefs
                    .verify_private_space_password(&self.private_setup_modal.old_pwd)
            {
                self.private_setup_modal.error = "原密码错误".to_string();
            } else if self.private_setup_modal.new_pwd.chars().count() < 4 {
                self.private_setup_modal.error = "密码长度不能少于 4 位".to_string();
            } else if self.private_setup_modal.new_pwd != self.private_setup_modal.confirm_pwd {
                self.private_setup_modal.error = "两次输入的密码不一致".to_string();
            } else {
                let pwd = self.private_setup_modal.new_pwd.clone();
                let changing = self.private_setup_modal.is_changing;
                let enable_bio = self.private_setup_modal.enable_biometric;
                self.prefs.set_private_space_password(&pwd);
                if !changing {
                    self.prefs.set_biometric_unlock_enabled(enable_bio);
                    self.session.unlock(true);
                    self.show_toast("加密空间已设置并解锁");
                } else {
                    self.show_toast("加密空间密码已更新");
                }
                self.private_setup_modal.open = false;
            }
        }
    }

    fn ui_private_unlock_modal(&mut self, ctx: &Context) {
        if !self.private_unlock_modal.open {
            return;
        }
        let mut open = true;
        let mut submit = false;
        let mut ask_hello = false;
        let can_hello = self.prefs.biometric_unlock_enabled() && self.hello_available == Some(true);

        egui::Window::new("解锁加密空间")
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, Vec2::ZERO)
            .fixed_size(Vec2::new(380.0, 175.0))
            .show(ctx, |ui| {
                ui.label(
                    RichText::new("请输入加密空间密码以查看隐藏记录")
                        .size(12.0)
                        .color(TEXT_SECONDARY),
                );
                ui.add_space(10.0);
                let te = ui.add(
                    egui::TextEdit::singleline(&mut self.private_unlock_modal.pwd)
                        .password(true)
                        .hint_text("请输入加密空间密码")
                        .desired_width(345.0),
                );
                if te.lost_focus() && ui.input(|i| i.key_pressed(Key::Enter)) {
                    submit = true;
                }
                if !self.private_unlock_modal.error.is_empty() {
                    ui.add_space(4.0);
                    ui.label(
                        RichText::new(&self.private_unlock_modal.error)
                            .size(12.0)
                            .color(ERROR_RED),
                    );
                }

                ui.add_space(12.0);
                ui.horizontal(|ui| {
                    if can_hello
                        && ui
                            .add(
                                egui::Button::new(
                                    RichText::new("Windows Hello 指纹解锁").color(ACCENT_PRIVATE),
                                )
                                .fill(PRIVATE_BG),
                            )
                            .clicked()
                    {
                        ask_hello = true;
                    }
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if ui
                            .add(
                                egui::Button::new(
                                    RichText::new("解锁").strong().color(Color32::from_rgb(7, 19, 38)),
                                )
                                .fill(ACCENT_BLUE),
                            )
                            .clicked()
                        {
                            submit = true;
                        }
                        if ui.button("取消").clicked() {
                            self.private_unlock_modal.open = false;
                        }
                    });
                });
            });

        if !open {
            self.private_unlock_modal.open = false;
        }
        if ask_hello {
            self.private_unlock_modal.open = false;
            self.trigger_windows_hello(ctx);
        } else if submit {
            if self
                .prefs
                .verify_private_space_password(&self.private_unlock_modal.pwd)
            {
                self.private_unlock_modal.open = false;
                self.session.unlock(true);
            } else {
                self.private_unlock_modal.error = "加密空间密码错误".to_string();
                self.private_unlock_modal.pwd.clear();
            }
        }
    }

    fn ui_private_settings_modal(&mut self, ctx: &Context) {
        if !self.private_settings_open {
            return;
        }
        let mut open = true;
        egui::Window::new("加密空间安全设置")
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, Vec2::ZERO)
            .fixed_size(Vec2::new(320.0, 180.0))
            .show(ctx, |ui| {
                ui.vertical_centered_justified(|ui| {
                    if ui.button("修改加密空间密码").clicked() {
                        self.private_settings_open = false;
                        self.private_setup_modal = PrivateSetupModal {
                            open: true,
                            is_changing: true,
                            old_pwd: String::new(),
                            new_pwd: String::new(),
                            confirm_pwd: String::new(),
                            enable_biometric: false,
                            error: String::new(),
                        };
                    }
                    ui.add_space(6.0);
                    if self.hello_available == Some(true) {
                        let on = self.prefs.biometric_unlock_enabled();
                        let lbl = if on {
                            "关闭 Windows Hello 指纹解锁"
                        } else {
                            "开启 Windows Hello 指纹解锁"
                        };
                        if ui.button(lbl).clicked() {
                            self.prefs.set_biometric_unlock_enabled(!on);
                            self.show_toast(if !on {
                                "已开启 Windows Hello 解锁"
                            } else {
                                "已关闭 Windows Hello 解锁"
                            });
                            self.private_settings_open = false;
                        }
                        ui.add_space(6.0);
                    }
                    if ui.button("立即锁定加密空间").clicked() {
                        self.private_settings_open = false;
                        self.tap_detector.reset();
                        self.session.lock();
                        self.show_toast("加密空间已锁定");
                    }
                });
            });
        if !open {
            self.private_settings_open = false;
        }
    }

    fn ui_import_private_modal(&mut self, ctx: &Context) {
        if !self.import_private_modal.open {
            return;
        }
        let mut open = true;
        let mut confirm = false;
        egui::Window::new("从历史记录移入加密空间")
            .open(&mut open)
            .collapsible(false)
            .resizable(false)
            .anchor(egui::Align2::CENTER_CENTER, Vec2::ZERO)
            .fixed_size(Vec2::new(440.0, 380.0))
            .show(ctx, |ui| {
                ui.label(
                    RichText::new("勾选要移入加密空间的记录（移入后将从普通历史记录中隐藏）：")
                        .size(12.0)
                        .color(TEXT_SECONDARY),
                );
                ui.add_space(6.0);
                ScrollArea::vertical().max_height(275.0).show(ui, |ui| {
                    for (i, item) in self.import_private_modal.items.iter().enumerate() {
                        ui.checkbox(&mut self.import_private_modal.checked[i], &item.display_name);
                    }
                });
                ui.add_space(8.0);
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if ui
                        .add(
                            egui::Button::new(RichText::new("移入加密空间").color(ACCENT_PRIVATE))
                                .fill(PRIVATE_BG),
                        )
                        .clicked()
                    {
                        confirm = true;
                    }
                    if ui.button("取消").clicked() {
                        self.import_private_modal.open = false;
                    }
                });
            });
        if !open {
            self.import_private_modal.open = false;
        }
        if confirm {
            let mut moved = 0usize;
            for (i, item) in self.import_private_modal.items.iter().enumerate() {
                if self.import_private_modal.checked[i] {
                    self.prefs.move_recent_archive(item.clone(), true);
                    moved += 1;
                }
            }
            self.import_private_modal.open = false;
            if moved > 0 {
                self.show_toast(format!("已移入 {moved} 条记录到加密空间"));
            }
        }
    }

    fn ui_toast(&mut self, ctx: &Context) {
        let Some(ref t) = self.toast else { return };
        if Instant::now() >= t.expires_at {
            self.toast = None;
            return;
        }
        let text = t.text.clone();
        egui::Area::new(Id::new("floating_toast"))
            .anchor(egui::Align2::CENTER_TOP, Vec2::new(0.0, 70.0))
            .order(Order::Tooltip)
            .show(ctx, |ui| {
                Frame::none()
                    .fill(Color32::from_rgba_unmultiplied(20, 26, 38, 236))
                    .stroke(Stroke::new(1.0_f32, Color32::from_rgba_unmultiplied(86, 167, 255, 130)))
                    .rounding(Rounding::same(10.0))
                    .inner_margin(Margin::symmetric(16.0, 8.0))
                    .show(ui, |ui| {
                        ui.label(RichText::new(text).size(13.0).color(TEXT_PRIMARY));
                    });
            });
        ctx.request_repaint_after(Duration::from_millis(120));
    }
}

impl eframe::App for ZipPicViewerApp {
    fn update(&mut self, ctx: &Context, _frame: &mut eframe::Frame) {
        self.check_window_focus_timeout(ctx);
        self.poll_async_tasks(ctx);
        self.handle_dropped_files(ctx);

        match self.screen {
            Screen::Home => self.ui_home(ctx),
            Screen::Viewer => self.ui_viewer(ctx),
        }

        self.ui_modals(ctx);

        if self.pending_open.is_some() || self.hello_verify_rx.is_some() {
            ctx.request_repaint_after(Duration::from_millis(40));
        }
    }

    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        let cache = self.image_cache.take();
        self.close_archive();
        if let Some(cache) = cache {
            cache.shutdown_and_wait();
        }
        self.session.lock();
    }
}

// ---- UI Helpers ----

fn draw_album(p: &egui::Painter, rect: Rect, bg: Color32, ink: Color32) {
    p.rect_filled(rect, rect.width() * 0.27, bg);
    let photo = rect.shrink2(rect.size() * Vec2::new(0.19, 0.235));
    p.rect_stroke(photo, 4.0, Stroke::new(1.8, ink));
    p.circle_filled(photo.left_top() + Vec2::splat(6.0), 2.1, ink);
    p.add(egui::Shape::line(vec![
        photo.left_bottom() - Vec2::new(0.0, 5.0),
        photo.center() + Vec2::new(-4.0, 1.0),
        photo.center() + Vec2::new(0.0, 4.0),
        photo.center() + Vec2::new(6.0, -3.0),
        photo.right_center() + Vec2::new(0.0, 2.0),
    ], Stroke::new(1.8, ink)));
}

fn glass_rim(ui: &Ui, rect: Rect, radius: f32) {
    let p = ui.painter();
    let edge = rect.shrink(0.8);
    p.rect_stroke(edge, radius, Stroke::new(1.0, Color32::from_white_alpha(48)));
    let pointer = ui.ctx().pointer_hover_pos().filter(|pos| rect.expand(36.0).contains(*pos));
    let hotspot = pointer.map_or(rect.left() + rect.width() * 0.24, |pos| pos.x);
    let left = edge.left() + radius;
    let right = edge.right() - radius;
    let mut shine = egui::Mesh::default();
    for i in 0..=32u32 {
        let x = egui::lerp(left..=right, i as f32 / 32.0);
        let distance = (x - hotspot) / (rect.width() * 0.15).clamp(30.0, 160.0);
        let opacity = (-distance * distance).exp() * if pointer.is_some() { 185.0 } else { 98.0 };
        shine.colored_vertex(Pos2::new(x, edge.top()), Color32::from_white_alpha(opacity as u8));
        shine.colored_vertex(Pos2::new(x, edge.top() + 3.0), Color32::TRANSPARENT);
        if i > 0 {
            let j = i * 2;
            shine.add_triangle(j - 2, j - 1, j);
            shine.add_triangle(j, j - 1, j + 1);
        }
    }
    p.add(shine);
}

fn home_button(ui: &mut Ui, pos: Pos2, title: &str, primary: bool) -> egui::Response {
    let rect = Rect::from_min_size(pos, Vec2::new(if primary { 146.0 } else { 160.0 }, 44.0));
    let response = ui.interact(rect, ui.id().with(title), Sense::click())
        .on_hover_cursor(egui::CursorIcon::PointingHand);
    response.widget_info(|| egui::WidgetInfo::labeled(egui::WidgetType::Button, true, title));
    let highlight = response.hovered() || response.has_focus();
    let hover = ui.ctx().animate_bool_with_time(response.id, highlight, 0.16);
    let rect = rect.expand(if response.is_pointer_button_down_on() { -1.0 } else { 1.5 * hover });
    let p = ui.painter();
    let ink = if primary { Color32::from_rgb(24, 40, 83) } else { Color32::WHITE };
    let alpha = if response.is_pointer_button_down_on() { 100 } else { 36 + (36.0 * hover) as u8 };
    p.rect_filled(rect, 22.0, if primary {
        if highlight { Color32::from_rgb(213, 233, 255) } else { Color32::WHITE }
    } else { Color32::from_white_alpha(alpha) });
    glass_rim(ui, rect, 22.0);
    let c = rect.left_center() + Vec2::new(28.0, 0.0);
    let pen = Stroke::new(1.7, ink);
    if primary {
        p.line_segment([c - Vec2::new(0.0, 8.0), c + Vec2::new(0.0, 8.0)], pen);
        p.line_segment([c - Vec2::new(8.0, 0.0), c + Vec2::new(8.0, 0.0)], pen);
    } else {
        p.rect_stroke(Rect::from_center_size(c + Vec2::new(0.0, 1.5), Vec2::new(19.0, 12.0)), 2.5, pen);
        p.add(egui::Shape::line(vec![
            c + Vec2::new(-9.5, -1.0), c + Vec2::new(-9.5, -7.0),
            c + Vec2::new(-2.0, -7.0), c + Vec2::new(1.0, -4.5),
        ], pen));
    }
    p.text(rect.center() + Vec2::new(12.0, 0.0), egui::Align2::CENTER_CENTER, title,
        egui::FontId::proportional(15.0), ink);
    response
}

fn history_row(ui: &mut Ui, rec: &RecentArchive, private: bool) -> egui::Response {
    let (r, resp) = ui.allocate_exact_size(Vec2::new(ui.available_width(), 78.0), Sense::click());
    let p = ui.painter();
    let accent = if private { ACCENT_PRIVATE } else { ACCENT_BLUE };
    let active = resp.hovered() || resp.has_focus();
    p.rect_filled(r, 16.0, if active { BG_SURFACE_ELEV } else { BG_SURFACE });
    let icon = Rect::from_center_size(r.left_center() + Vec2::new(40.0, 0.0), Vec2::splat(46.0));
    draw_album(p, icon, accent.gamma_multiply(0.16), accent);
    let start = r.left_center() + Vec2::new(80.0, 0.0);
    let title_rect = Rect::from_min_size(start + Vec2::new(0.0, -27.0), Vec2::new(r.width() - 270.0, 27.0));
    ui.put(title_rect, egui::Label::new(RichText::new(&rec.display_name).size(16.0)
        .color(TEXT_PRIMARY)).truncate().selectable(false).sense(Sense::hover()));
    let p = ui.painter();
    let date = format_timestamp(rec.last_opened);
    p.text(start + Vec2::new(0.0, 14.0), egui::Align2::LEFT_CENTER, date,
        egui::FontId::proportional(13.0), TEXT_MUTED);
    if rec.image_count > 0 {
        let page = rec.last_page.saturating_add(1).min(rec.image_count);
        let end = r.right_center() - Vec2::new(52.0, 0.0);
        p.text(end - Vec2::new(0.0, 10.0), egui::Align2::RIGHT_CENTER,
            format!("{} / {} 张", page, rec.image_count), egui::FontId::proportional(13.0), TEXT_SECONDARY);
        let mut track = Rect::from_min_size(end + Vec2::new(-116.0, 10.0), Vec2::new(116.0, 4.0));
        p.rect_filled(track, 2.0, Color32::from_white_alpha(34));
        track.max.x = track.left() + (116.0 * page as f32 / rec.image_count as f32).max(4.0);
        p.rect_filled(track, 2.0, accent);
    }
    let tip = r.right_center() - Vec2::new(20.0, 0.0);
    p.add(egui::Shape::line(vec![tip - Vec2::new(6.0, 6.0), tip, tip + Vec2::new(-6.0, 6.0)],
        Stroke::new(1.8, if active { accent } else { TEXT_MUTED })));
    resp.on_hover_cursor(egui::CursorIcon::PointingHand)
}

fn overlay_btn(ui: &mut Ui, text: &str, active: bool) -> egui::Response {
    let fill = if active { Color32::from_rgb(25, 82, 145) } else { Color32::from_white_alpha(22) };
    let response = ui.add(egui::Button::new(RichText::new(text).size(13.0).color(TEXT_PRIMARY))
        .fill(fill).stroke(Stroke::NONE).rounding(15.0).min_size(Vec2::new(0.0, 30.0)))
        .on_hover_cursor(egui::CursorIcon::PointingHand);
    if response.hovered() || response.has_focus() {
        ui.painter().rect_filled(response.rect, 15.0, Color32::from_white_alpha(22));
    }
    response
}

fn center_crop_uv(tex_size: Vec2, target_size: Vec2) -> Rect {
    if tex_size.x <= 0.0 || tex_size.y <= 0.0 || target_size.x <= 0.0 || target_size.y <= 0.0 {
        return Rect::from_min_max(Pos2::ZERO, Pos2::new(1.0, 1.0));
    }
    let tex_ar = tex_size.x / tex_size.y;
    let dst_ar = target_size.x / target_size.y;
    if tex_ar > dst_ar {
        let frac = dst_ar / tex_ar;
        let pad = (1.0 - frac) * 0.5;
        Rect::from_min_max(Pos2::new(pad, 0.0), Pos2::new(1.0 - pad, 1.0))
    } else {
        let frac = tex_ar / dst_ar;
        let pad = (1.0 - frac) * 0.5;
        Rect::from_min_max(Pos2::new(0.0, pad), Pos2::new(1.0, 1.0 - pad))
    }
}

fn mask_password(pwd: &str) -> String {
    let chars: Vec<char> = pwd.chars().collect();
    if chars.len() <= 2 {
        "••".to_string()
    } else {
        let mid_len = (chars.len() - 2).min(8);
        format!(
            "{}{}{}",
            chars[0],
            "•".repeat(mid_len),
            chars[chars.len() - 1]
        )
    }
}

fn setup_fonts_and_style(ctx: &Context) {
    // Load Windows system Chinese font (Microsoft YaHei) for crisp CJK rendering
    let mut fonts = FontDefinitions::default();
    let font_candidates = [
        r"C:\Windows\Fonts\msyh.ttc",
        r"C:\Windows\Fonts\msyh.ttf",
        r"C:\Windows\Fonts\simhei.ttf",
        r"C:\Windows\Fonts\simsun.ttc",
    ];
    for path in font_candidates {
        if let Ok(bytes) = std::fs::read(path) {
            fonts
                .font_data
                .insert("cjk_ui".to_owned(), FontData::from_owned(bytes));
            fonts
                .families
                .entry(FontFamily::Proportional)
                .or_default()
                .insert(0, "cjk_ui".to_owned());
            fonts
                .families
                .entry(FontFamily::Monospace)
                .or_default()
                .push("cjk_ui".to_owned());
            break;
        }
    }
    ctx.set_fonts(fonts);

    let mut visuals = egui::Visuals::dark();
    visuals.window_fill = BG_SURFACE;
    visuals.panel_fill = BG_PRIMARY;
    visuals.window_stroke = Stroke::new(1.0_f32, DIVIDER);
    visuals.window_rounding = Rounding::same(18.0);
    visuals.menu_rounding = Rounding::same(12.0);
    visuals.widgets.noninteractive.bg_fill = BG_SURFACE;
    visuals.widgets.inactive.bg_fill = BG_SURFACE_ELEV;
    visuals.widgets.inactive.weak_bg_fill = BG_SURFACE_ELEV;
    visuals.widgets.hovered.bg_fill = Color32::from_rgb(61, 61, 67);
    visuals.widgets.active.bg_fill = Color32::from_rgb(44, 76, 112);
    visuals.selection.bg_fill = Color32::from_rgba_unmultiplied(86, 167, 255, 70);
    visuals.selection.stroke = Stroke::new(1.0_f32, ACCENT_BLUE);
    visuals.widgets.inactive.rounding = Rounding::same(8.0);
    visuals.widgets.hovered.rounding = Rounding::same(8.0);
    visuals.widgets.active.rounding = Rounding::same(8.0);
    ctx.set_visuals(visuals);
    ctx.style_mut(|style| {
        style.spacing.window_margin = Margin::same(18.0);
        style.spacing.menu_margin = Margin::same(8.0);
    });
}

#[cfg(windows)]
fn poll_windows_volume_keys() -> (bool, bool) {
    extern "system" {
        fn GetAsyncKeyState(vkey: i32) -> i16;
    }
    const VK_VOLUME_DOWN: i32 = 0xAE;
    const VK_VOLUME_UP: i32 = 0xAF;
    unsafe {
        let down = (GetAsyncKeyState(VK_VOLUME_DOWN) as u16 & 0x8000) != 0;
        let up = (GetAsyncKeyState(VK_VOLUME_UP) as u16 & 0x8000) != 0;
        (down, up)
    }
}

#[cfg(not(windows))]
fn poll_windows_volume_keys() -> (bool, bool) {
    (false, false)
}
