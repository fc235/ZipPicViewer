package com.fc.zippicviewer.model

data class ImageEntry(
    val id: String,
    val displayPath: String,
    val name: String,
    val folder: String,
    val size: Long,
    val lastModified: Long,
    val archiveIndex: Int
)

enum class SortType(val prefValue: String) {
    NAME_ASC("name_asc"),
    NAME_DESC("name_desc"),
    TIME_ASC("time_asc"),
    TIME_DESC("time_desc");

    companion object {
        fun fromPref(value: String?): SortType {
            return entries.firstOrNull { it.prefValue == value } ?: NAME_ASC
        }
    }
}

enum class ViewMode(val prefValue: String) {
    SINGLE_PAGE("single_page"),
    WATERFALL_GRID("waterfall_grid"),
    WATERFALL_VERTICAL("waterfall_vertical");

    companion object {
        fun fromPref(value: String?): ViewMode {
            return entries.firstOrNull { it.prefValue == value } ?: SINGLE_PAGE
        }
    }
}

enum class EpisodeRule(val label: String) {
    AUTO("智能识别"),
    FOLDER("按文件夹"),
    FILENAME("按文件名"),
    DATE("按日期")
}

data class EpisodeGroup(
    val id: String,
    val title: String,
    val entries: List<ImageEntry>,
    val startIndexInAll: Int,
    val endIndexInAll: Int
) {
    val count: Int get() = entries.size
}

data class EpisodeDetectionResult(
    val groups: List<EpisodeGroup>,
    val strategyLabel: String,
    val ruleUsed: EpisodeRule
)

data class RecentArchive(
    val uriString: String,
    val volumeUriStrings: List<String> = listOf(uriString),
    val displayName: String,
    val lastOpened: Long,
    val imageCount: Int,
    val lastPage: Int
) {
    val isSplitArchive: Boolean get() = volumeUriStrings.size > 1
    val volumeCount: Int get() = volumeUriStrings.size.coerceAtLeast(1)
}
