use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq)]
pub struct ImageEntry {
    pub id: String,
    pub display_path: String,
    pub name: String,
    pub folder: String,
    pub size: u64,
    pub last_modified: i64, // Unix timestamp seconds, 0 if unknown
    pub archive_index: usize,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SortType {
    NameAsc,
    NameDesc,
    TimeAsc,
    TimeDesc,
}

impl Default for SortType {
    fn default() -> Self {
        Self::NameAsc
    }
}

impl SortType {
    pub fn all() -> [SortType; 4] {
        [
            SortType::NameAsc,
            SortType::NameDesc,
            SortType::TimeAsc,
            SortType::TimeDesc,
        ]
    }

    pub fn full_label(self) -> &'static str {
        match self {
            SortType::NameAsc => "按名称升序 (A → Z)",
            SortType::NameDesc => "按名称降序 (Z → A)",
            SortType::TimeAsc => "按时间升序 (旧 → 新)",
            SortType::TimeDesc => "按时间降序 (新 → 旧)",
        }
    }

    pub fn short_label(self) -> &'static str {
        match self {
            SortType::NameAsc => "名称 ↑",
            SortType::NameDesc => "名称 ↓",
            SortType::TimeAsc => "时间 ↑",
            SortType::TimeDesc => "时间 ↓",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ViewMode {
    SinglePage,
    WaterfallGrid,
    WaterfallVertical,
}

impl Default for ViewMode {
    fn default() -> Self {
        Self::SinglePage
    }
}

impl ViewMode {
    pub fn all() -> [ViewMode; 3] {
        [
            ViewMode::SinglePage,
            ViewMode::WaterfallGrid,
            ViewMode::WaterfallVertical,
        ]
    }

    pub fn label(self) -> &'static str {
        match self {
            ViewMode::SinglePage => "单页翻页",
            ViewMode::WaterfallGrid => "多列瀑布流",
            ViewMode::WaterfallVertical => "竖向瀑布流（连看）",
        }
    }

    pub fn short_label(self) -> &'static str {
        match self {
            ViewMode::SinglePage => "单页",
            ViewMode::WaterfallGrid => "瀑布流",
            ViewMode::WaterfallVertical => "竖向连看",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EpisodeRule {
    Auto,
    Folder,
    Filename,
    Date,
}

impl EpisodeRule {
    pub fn all() -> [EpisodeRule; 4] {
        [
            EpisodeRule::Auto,
            EpisodeRule::Folder,
            EpisodeRule::Filename,
            EpisodeRule::Date,
        ]
    }

    pub fn label(self) -> &'static str {
        match self {
            EpisodeRule::Auto => "智能",
            EpisodeRule::Folder => "文件夹",
            EpisodeRule::Filename => "文件名",
            EpisodeRule::Date => "日期",
        }
    }
}

#[derive(Debug, Clone)]
pub struct EpisodeGroup {
    pub id: String,
    pub title: String,
    pub entries: Vec<ImageEntry>,
    pub start_index_in_all: usize,
    pub end_index_in_all: usize,
}

impl EpisodeGroup {
    pub fn count(&self) -> usize {
        self.entries.len()
    }
}

#[derive(Debug, Clone)]
pub struct EpisodeDetectionResult {
    pub groups: Vec<EpisodeGroup>,
    pub strategy_label: String,
    pub rule_used: EpisodeRule,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct RecentArchive {
    pub key: String,
    pub paths: Vec<String>,
    pub display_name: String,
    pub last_opened: i64,
    #[serde(default)]
    pub image_count: usize,
    #[serde(default)]
    pub last_page: usize,
}
