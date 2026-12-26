use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;
use std::process::Command;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use chrono::TimeZone;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::models::{RecentArchive, SortType, ViewMode};

pub struct PrivateSpaceCrypto;

impl PrivateSpaceCrypto {
    const SALT_BYTES: usize = 16;
    const ITERATIONS: usize = 10_000;

    pub fn hash_password(password: &str, salt_hex: Option<&str>) -> (String, String) {
        let salt = match salt_hex {
            Some(s) if !s.is_empty() => s.to_string(),
            _ => {
                let mut bytes = [0u8; Self::SALT_BYTES];
                rand::thread_rng().fill_bytes(&mut bytes);
                to_hex(&bytes)
            }
        };
        let digest = Self::compute_digest(password, &salt);
        (salt, digest)
    }

    pub fn verify_password(password: &str, salt_hex: &str, expected_hash: &str) -> bool {
        if salt_hex.is_empty() || expected_hash.is_empty() {
            return false;
        }
        let actual = Self::compute_digest(password, salt_hex);
        constant_time_eq(actual.as_bytes(), expected_hash.as_bytes())
    }

    fn compute_digest(password: &str, salt_hex: &str) -> String {
        let mut cur = format!("{salt_hex}:{password}").into_bytes();
        for _ in 0..Self::ITERATIONS {
            let mut hasher = Sha256::new();
            hasher.update(&cur);
            cur = hasher.finalize().to_vec();
        }
        to_hex(&cur)
    }
}

fn to_hex(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        s.push_str(&format!("{b:02x}"));
    }
    s
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

/// Detects N consecutive clicks within a sliding time window (default: 5 taps within 3s).
pub struct SecretTapDetector {
    required_taps: usize,
    window: Duration,
    timestamps: VecDeque<Instant>,
}

impl SecretTapDetector {
    pub fn new(required_taps: usize, window_secs: f64) -> Self {
        Self {
            required_taps,
            window: Duration::from_secs_f64(window_secs),
            timestamps: VecDeque::new(),
        }
    }

    pub fn record_tap(&mut self, now: Instant) -> bool {
        while let Some(&front) = self.timestamps.front() {
            if now.saturating_duration_since(front) > self.window {
                self.timestamps.pop_front();
            } else {
                break;
            }
        }
        self.timestamps.push_back(now);
        if self.timestamps.len() >= self.required_taps {
            self.timestamps.clear();
            return true;
        }
        false
    }

    pub fn reset(&mut self) {
        self.timestamps.clear();
    }
}

/// Stays unlocked inside the app (Home <-> Viewer, native file dialogs),
/// and auto-locks only when the app exits or stays inactive/backgrounded for >= 20 seconds.
pub struct PrivateSpaceSession {
    pub is_unlocked: bool,
    pub is_viewing_private_space: bool,
    pub is_picking_system_files: bool,
    backgrounded_at: Option<Instant>,
}

impl PrivateSpaceSession {
    pub const BACKGROUND_LOCK_TIMEOUT: Duration = Duration::from_secs(20);

    pub fn new() -> Self {
        Self {
            is_unlocked: false,
            is_viewing_private_space: false,
            is_picking_system_files: false,
            backgrounded_at: None,
        }
    }

    pub fn in_private_view(&self) -> bool {
        self.is_unlocked && self.is_viewing_private_space
    }

    pub fn unlock(&mut self, enter_view: bool) {
        self.is_unlocked = true;
        self.backgrounded_at = None;
        if enter_view {
            self.is_viewing_private_space = true;
        }
    }

    pub fn lock(&mut self) {
        self.is_unlocked = false;
        self.is_viewing_private_space = false;
        self.backgrounded_at = None;
    }

    pub fn on_app_backgrounded(&mut self, now: Instant) {
        if self.is_unlocked && !self.is_picking_system_files && self.backgrounded_at.is_none() {
            self.backgrounded_at = Some(now);
        }
    }

    pub fn on_app_foregrounded(&mut self, now: Instant) -> bool {
        let bg = self.backgrounded_at.take();
        if self.is_unlocked && !self.is_picking_system_files {
            if let Some(bg_at) = bg {
                if now.saturating_duration_since(bg_at) >= Self::BACKGROUND_LOCK_TIMEOUT {
                    self.lock();
                    return true;
                }
            }
        }
        false
    }

    pub fn check_timeout(&mut self, now: Instant) -> bool {
        if self.is_unlocked && !self.is_picking_system_files {
            if let Some(bg_at) = self.backgrounded_at {
                if now.saturating_duration_since(bg_at) >= Self::BACKGROUND_LOCK_TIMEOUT {
                    self.lock();
                    return true;
                }
            }
        }
        false
    }
}

pub struct WindowsHelloHelper;

impl WindowsHelloHelper {
    fn run_ps(script: &str) -> String {
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            let output = Command::new("powershell")
                .args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", script])
                .creation_flags(CREATE_NO_WINDOW)
                .output();
            match output {
                Ok(out) => String::from_utf8_lossy(&out.stdout).trim().to_string(),
                Err(_) => "ERROR".to_string(),
            }
        }
        #[cfg(not(windows))]
        {
            let _ = script;
            "UNAVAILABLE".to_string()
        }
    }

    pub fn is_available() -> bool {
        let script = concat!(
            "$ErrorActionPreference='Stop';",
            "[void][Windows.Security.Credentials.UI.UserConsentVerifier,Windows.Security.Credentials.UI,ContentType=WindowsRuntime];",
            "Add-Type -AssemblyName System.Runtime.WindowsRuntime;",
            "$asTask=([System.WindowsRuntimeSystemExtensions].GetMethods()|?{$_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'})[0];",
            "$op=[Windows.Security.Credentials.UI.UserConsentVerifier]::CheckAvailabilityAsync();",
            "$m=$asTask.MakeGenericMethod([Windows.Security.Credentials.UI.UserConsentVerifierAvailability]);",
            "$t=$m.Invoke($null,@($op));$t.Wait();Write-Output $t.Result"
        );
        Self::run_ps(script) == "Available"
    }

    pub fn request_verification(message: &str) -> bool {
        let safe_msg = message.replace('\'', "''");
        let script = format!(
            "$ErrorActionPreference='Stop';\
            [void][Windows.Security.Credentials.UI.UserConsentVerifier,Windows.Security.Credentials.UI,ContentType=WindowsRuntime];\
            Add-Type -AssemblyName System.Runtime.WindowsRuntime;\
            $asTask=([System.WindowsRuntimeSystemExtensions].GetMethods()|?{{$_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'}})[0];\
            $op=[Windows.Security.Credentials.UI.UserConsentVerifier]::RequestVerificationAsync('{safe_msg}');\
            $m=$asTask.MakeGenericMethod([Windows.Security.Credentials.UI.UserConsentVerificationResult]);\
            $t=$m.Invoke($null,@($op));$t.Wait();Write-Output $t.Result"
        );
        Self::run_ps(&script) == "Verified"
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PersistedConfig {
    #[serde(default)]
    sort_type: SortType,
    #[serde(default)]
    view_mode: ViewMode,
    #[serde(default = "default_true")]
    volume_key_paging: bool,
    #[serde(default)]
    private_salt: String,
    #[serde(default)]
    private_hash: String,
    #[serde(default = "default_true")]
    private_biometric: bool,
    #[serde(default)]
    recent_archives: Vec<RecentArchive>,
    #[serde(default)]
    private_recent_archives: Vec<RecentArchive>,
    #[serde(default)]
    saved_passwords: HashMap<String, String>,
    #[serde(default)]
    password_book: Vec<String>,
}

fn default_true() -> bool {
    true
}

impl Default for PersistedConfig {
    fn default() -> Self {
        Self {
            sort_type: SortType::NameAsc,
            view_mode: ViewMode::SinglePage,
            volume_key_paging: true,
            private_salt: String::new(),
            private_hash: String::new(),
            private_biometric: true,
            recent_archives: Vec::new(),
            private_recent_archives: Vec::new(),
            saved_passwords: HashMap::new(),
            password_book: Vec::new(),
        }
    }
}

pub struct DesktopPrefsStore {
    config_path: PathBuf,
    data: PersistedConfig,
}

impl DesktopPrefsStore {
    const MAX_RECENT: usize = 40;
    const MAX_SAVED_PASSWORDS: usize = 80;
    const MAX_PASSWORD_BOOK: usize = 200;

    pub fn new(custom_path: Option<PathBuf>) -> Self {
        let path = custom_path.unwrap_or_else(|| {
            let base = std::env::var("APPDATA")
                .map(PathBuf::from)
                .unwrap_or_else(|_| std::env::temp_dir());
            base.join("ZipPicViewerDesktop").join("config.json")
        });
        if let Some(parent) = path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let data = std::fs::read_to_string(&path)
            .ok()
            .and_then(|s| serde_json::from_str::<PersistedConfig>(&s).ok())
            .unwrap_or_default();
        Self {
            config_path: path,
            data,
        }
    }

    fn save(&self) {
        if let Some(parent) = self.config_path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        if let Ok(json) = serde_json::to_string_pretty(&self.data) {
            let tmp = self.config_path.with_extension("tmp");
            if std::fs::write(&tmp, &json).is_ok() {
                let _ = std::fs::rename(&tmp, &self.config_path);
            } else {
                let _ = std::fs::write(&self.config_path, &json);
            }
        }
    }

    pub fn sort_type(&self) -> SortType {
        self.data.sort_type
    }
    pub fn set_sort_type(&mut self, s: SortType) {
        self.data.sort_type = s;
        self.save();
    }

    pub fn view_mode(&self) -> ViewMode {
        self.data.view_mode
    }
    pub fn set_view_mode(&mut self, v: ViewMode) {
        self.data.view_mode = v;
        self.save();
    }

    pub fn volume_key_paging(&self) -> bool {
        self.data.volume_key_paging
    }
    pub fn set_volume_key_paging(&mut self, enabled: bool) {
        self.data.volume_key_paging = enabled;
        self.save();
    }

    // ---- Private Space Security ----

    pub fn is_private_space_configured(&self) -> bool {
        !self.data.private_salt.is_empty() && !self.data.private_hash.is_empty()
    }

    pub fn set_private_space_password(&mut self, password: &str) {
        let (salt, hash) = PrivateSpaceCrypto::hash_password(password, None);
        self.data.private_salt = salt;
        self.data.private_hash = hash;
        self.save();
    }

    pub fn verify_private_space_password(&self, password: &str) -> bool {
        PrivateSpaceCrypto::verify_password(password, &self.data.private_salt, &self.data.private_hash)
    }

    pub fn biometric_unlock_enabled(&self) -> bool {
        self.data.private_biometric
    }

    pub fn set_biometric_unlock_enabled(&mut self, enabled: bool) {
        self.data.private_biometric = enabled;
        self.save();
    }

    // ---- Dual-Space Recent Archives ----

    pub fn get_recent_archives(&self, is_private: bool) -> Vec<RecentArchive> {
        let mut list = if is_private {
            self.data.private_recent_archives.clone()
        } else {
            self.data.recent_archives.clone()
        };
        list.sort_by(|a, b| b.last_opened.cmp(&a.last_opened));
        list
    }

    pub fn upsert_recent_archive(&mut self, item: RecentArchive, is_private: bool) {
        let target = if is_private {
            &mut self.data.private_recent_archives
        } else {
            &mut self.data.recent_archives
        };
        target.retain(|x| x.key != item.key);
        target.insert(0, item);
        target.truncate(Self::MAX_RECENT);
        self.save();
    }

    pub fn update_recent_progress(
        &mut self,
        key: &str,
        image_count: usize,
        last_page: usize,
        is_private: bool,
    ) {
        let now = now_unix_secs();
        let target = if is_private {
            &mut self.data.private_recent_archives
        } else {
            &mut self.data.recent_archives
        };
        let mut updated = false;
        for it in target.iter_mut() {
            if it.key == key {
                it.last_opened = now;
                it.image_count = image_count;
                it.last_page = last_page;
                updated = true;
            }
        }
        if updated {
            self.save();
        }
    }

    pub fn get_last_page(&self, key: &str, is_private: bool) -> usize {
        let target = if is_private {
            &self.data.private_recent_archives
        } else {
            &self.data.recent_archives
        };
        target.iter().find(|x| x.key == key).map(|x| x.last_page).unwrap_or(0)
    }

    pub fn remove_recent_archive(&mut self, key: &str, is_private: bool) {
        let target = if is_private {
            &mut self.data.private_recent_archives
        } else {
            &mut self.data.recent_archives
        };
        target.retain(|x| x.key != key);
        self.save();
    }

    pub fn clear_recent_archives(&mut self, is_private: bool) {
        if is_private {
            self.data.private_recent_archives.clear();
        } else {
            self.data.recent_archives.clear();
        }
        self.save();
    }

    pub fn move_recent_archive(&mut self, item: RecentArchive, to_private: bool) {
        self.remove_recent_archive(&item.key, !to_private);
        self.upsert_recent_archive(item, to_private);
    }

    pub fn is_in_private_space(&self, key: &str) -> bool {
        self.data.private_recent_archives.iter().any(|x| x.key == key)
    }

    // ---- Per-Archive Saved Passwords ----

    pub fn get_saved_password(&self, key: &str) -> Option<String> {
        self.data.saved_passwords.get(key).cloned()
    }

    pub fn save_password(&mut self, key: &str, password: &str) {
        if key.is_empty() || password.is_empty() {
            return;
        }
        if self.data.saved_passwords.len() >= Self::MAX_SAVED_PASSWORDS {
            if let Some(first_key) = self.data.saved_passwords.keys().next().cloned() {
                self.data.saved_passwords.remove(&first_key);
            }
        }
        self.data
            .saved_passwords
            .insert(key.to_string(), password.to_string());
        self.save();
    }

    pub fn clear_saved_password(&mut self, key: &str) {
        if self.data.saved_passwords.remove(key).is_some() {
            self.save();
        }
    }

    // ---- Common Password Book (密码本) ----

    pub fn get_password_book(&self) -> Vec<String> {
        self.data.password_book.clone()
    }

    pub fn add_passwords_to_book<I, S>(&mut self, passwords: I) -> usize
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        let mut added = 0usize;
        for raw in passwords {
            let p = raw.as_ref().trim();
            if p.is_empty() {
                continue;
            }
            if !self.data.password_book.iter().any(|existing| existing == p) {
                self.data.password_book.insert(0, p.to_string());
                added += 1;
            }
        }
        if added > 0 {
            self.data.password_book.truncate(Self::MAX_PASSWORD_BOOK);
            self.save();
        }
        added
    }

    pub fn remove_password_from_book(&mut self, password: &str) {
        let before = self.data.password_book.len();
        self.data.password_book.retain(|p| p != password);
        if self.data.password_book.len() != before {
            self.save();
        }
    }

    pub fn clear_password_book(&mut self) {
        if !self.data.password_book.is_empty() {
            self.data.password_book.clear();
            self.save();
        }
    }
}

pub fn now_unix_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

pub fn build_archive_key(paths: &[PathBuf]) -> String {
    paths
        .iter()
        .map(|p| {
            std::fs::canonicalize(p)
                .unwrap_or_else(|_| p.clone())
                .to_string_lossy()
                .to_lowercase()
        })
        .collect::<Vec<_>>()
        .join("|")
}

pub fn format_file_size(bytes: u64) -> String {
    let mut val = bytes as f64;
    for unit in ["B", "KB", "MB", "GB"] {
        if val < 1024.0 || unit == "GB" {
            return if unit == "B" {
                format!("{} B", bytes)
            } else {
                format!("{val:.1} {unit}")
            };
        }
        val /= 1024.0;
    }
    format!("{val:.1} GB")
}

pub fn format_timestamp(ts: i64) -> String {
    if ts <= 0 {
        return String::new();
    }
    chrono::Local
        .timestamp_opt(ts, 0)
        .single()
        .map(|dt| dt.format("%Y-%m-%d %H:%M").to_string())
        .unwrap_or_default()
}
