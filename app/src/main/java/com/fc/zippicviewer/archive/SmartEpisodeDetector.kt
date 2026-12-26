package com.fc.zippicviewer.archive

import com.fc.zippicviewer.model.EpisodeDetectionResult
import com.fc.zippicviewer.model.EpisodeGroup
import com.fc.zippicviewer.model.EpisodeRule
import com.fc.zippicviewer.model.ImageEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object SmartEpisodeDetector {

    // Chinese chapter/episode markers: 第1话, 第02集, 第三卷, 番外1, 特别篇, 序章
    private val cnExplicitRegex = Regex(
        "(第\\s*(?:\\d+(?:\\.\\d+)?|[一二三四五六七八九十百千万两零]+)\\s*[话話集卷回章部篇册冊辑輯期季]|(?:番外|特典|特别篇|特別篇|外传|外傳|附录|附錄|序章|序幕|终章|終章|尾声|尾聲)\\s*\\d*)"
    )

    // English / manga markers: S01E02, EP01, Ch.02, Chapter 3, Vol.01, Part 2, Act 1
    private val enSeasonEpRegex = Regex(
        "(?i)(?:^|[\\s_\\-\\[\\(\\.])(S\\d{1,2}E\\d{1,3})(?=$|[\\s_\\-\\]\\)\\.])"
    )
    private val enExplicitRegex = Regex(
        "(?i)(?:^|[\\s_\\-\\[\\(\\.])(ep(?:isode)?|ch(?:ap(?:ter)?)?|vol(?:ume)?|part|pt|act|stage|issue|book|set|season)[\\s._\\-#]*(\\d+(?:\\.\\d+)?)"
    )

    // Japanese markers: 01話, 2巻, 3章
    private val jpExplicitRegex = Regex(
        "(?:^|[\\s_\\-\\[\\(\\.])(\\d+(?:\\.\\d+)?\\s*[話巻章回部])"
    )

    // Date in filename: 2025-05-01, 2025_05_01, 2025.05.01, or compact 20250501
    private val dateDashRegex = Regex("(?:^|[^\\d])((?:19|20)\\d{2})[-_.](\\d{2})[-_.](\\d{2})(?:$|[^\\d])")
    private val dateCompactRegex = Regex("(?:^|[^\\d])((?:19|20)\\d{2})(0[1-9]|1[0-2])(0[1-9]|[12]\\d|3[01])(?:$|[^\\d])")

    // Compound two-segment numbering: 01-001, 01_002, c01_003
    private val compoundNumRegex = Regex("^([^\\d]{0,12})(\\d{1,4})[\\s_\\-]+(\\d{1,5})(?:[^\\d].*)?$")

    // Trailing page number stripper for semantic prefix grouping
    private val trailingPageRegex = Regex("(?:[\\s_\\-.#]+(?:p|page|img|pic|no)?[\\s_\\-.#]*\\d+|\\s*[\\(\\[]\\d+[\\)\\]]|\\d+)$", RegexOption.IGNORE_CASE)

    private const val AUTO_CHUNK_THRESHOLD = 40
    private const val AUTO_CHUNK_SIZE = 30

    fun detect(
        sortedEntries: List<ImageEntry>,
        rule: EpisodeRule = EpisodeRule.AUTO
    ): EpisodeDetectionResult {
        if (sortedEntries.isEmpty()) {
            return EpisodeDetectionResult(emptyList(), "无图片", rule)
        }

        return when (rule) {
            EpisodeRule.FOLDER -> detectByFolder(sortedEntries)
                ?: singleFallback(sortedEntries, "单目录（全部图片）", EpisodeRule.FOLDER)

            EpisodeRule.FILENAME -> detectByExplicitKeyword(sortedEntries)
                ?: detectByFilenameDate(sortedEntries)
                ?: detectByCompoundNumber(sortedEntries)
                ?: detectBySemanticPrefix(sortedEntries)
                ?: singleFallback(sortedEntries, "未检测到文件名分集特征", EpisodeRule.FILENAME)

            EpisodeRule.DATE -> detectByFilenameDate(sortedEntries)
                ?: detectByModifiedDate(sortedEntries)
                ?: singleFallback(sortedEntries, "所有图片日期相同或无日期", EpisodeRule.DATE)

            EpisodeRule.AUTO -> {
                // Priority 1: Multiple folders inside archive
                detectByFolder(sortedEntries)
                    // Priority 2: Explicit chapter/episode keywords in filename
                    ?: detectByExplicitKeyword(sortedEntries)
                    // Priority 3: Date embedded in filename (e.g. 2025-05-01_001.jpg)
                    ?: detectByFilenameDate(sortedEntries)
                    // Priority 4: Compound chapter-page numbering (e.g. 01-001.jpg, 02-001.jpg)
                    ?: detectByCompoundNumber(sortedEntries)
                    // Priority 5: Shared semantic prefix before trailing page index (e.g. 海边_01.jpg, 森林_01.jpg)
                    ?: detectBySemanticPrefix(sortedEntries)
                    // Priority 6: Archive entry modification date
                    ?: detectByModifiedDate(sortedEntries)
                    // Priority 7: Chunk large flat archives for easy navigation
                    ?: detectByAutoChunks(sortedEntries)
                    ?: singleFallback(sortedEntries, "全部图片", EpisodeRule.AUTO)
            }
        }
    }

    private fun detectByFolder(entries: List<ImageEntry>): EpisodeDetectionResult? {
        val rawFolders = entries.map { normalizeFolder(it.folder) }
        val distinct = rawFolders.distinct()
        if (distinct.size < 2) return null

        val commonPrefix = computeCommonFolderPrefix(distinct.filter { it.isNotEmpty() })
        val grouped = LinkedHashMap<String, MutableList<Pair<Int, ImageEntry>>>()

        entries.forEachIndexed { idx, entry ->
            val folder = normalizeFolder(entry.folder)
            val label = when {
                folder.isEmpty() -> "根目录"
                commonPrefix.isNotEmpty() && folder.startsWith(commonPrefix) -> {
                    folder.removePrefix(commonPrefix).trimStart('/').ifEmpty { folder.substringAfterLast('/') }
                }
                else -> folder
            }
            grouped.getOrPut(label) { ArrayList() }.add(idx to entry)
        }

        if (grouped.size < 2) return null
        return buildResult(grouped, "按子文件夹识别", EpisodeRule.FOLDER)
    }

    private fun detectByExplicitKeyword(entries: List<ImageEntry>): EpisodeDetectionResult? {
        val keys = entries.map { extractExplicitKeyword(stripExtension(it.name)) }
        val matchedCount = keys.count { it != null }
        val distinctKeys = keys.filterNotNull().distinct()

        // Require at least 2 distinct episodes and >= 40% coverage
        if (distinctKeys.size < 2 || matchedCount * 10 < entries.size * 4) return null

        val grouped = LinkedHashMap<String, MutableList<Pair<Int, ImageEntry>>>()
        var lastKnownKey: String? = null
        entries.forEachIndexed { idx, entry ->
            val key = keys[idx]
            val finalKey = if (key != null) {
                lastKnownKey = key
                key
            } else {
                lastKnownKey ?: "封面 / 其他"
            }
            grouped.getOrPut(finalKey) { ArrayList() }.add(idx to entry)
        }

        if (grouped.size < 2) return null
        return buildResult(grouped, "按章节 / 集数关键词识别", EpisodeRule.FILENAME)
    }

    private fun detectByFilenameDate(entries: List<ImageEntry>): EpisodeDetectionResult? {
        val dates = entries.map { extractDateFromFileName(stripExtension(it.name)) }
        val matchedCount = dates.count { it != null }
        val distinctDates = dates.filterNotNull().distinct()
        if (distinctDates.size < 2 || matchedCount * 10 < entries.size * 5) return null

        val grouped = LinkedHashMap<String, MutableList<Pair<Int, ImageEntry>>>()
        entries.forEachIndexed { idx, entry ->
            val label = dates[idx] ?: "其他日期"
            grouped.getOrPut(label) { ArrayList() }.add(idx to entry)
        }
        if (grouped.size < 2) return null
        return buildResult(grouped, "按文件名日期识别", EpisodeRule.DATE)
    }

    private fun detectByCompoundNumber(entries: List<ImageEntry>): EpisodeDetectionResult? {
        val extracted = entries.map { entry ->
            val base = stripExtension(entry.name)
            // Skip names that look like dates (already handled by date detector)
            if (extractDateFromFileName(base) != null) return@map null
            val m = compoundNumRegex.matchEntire(base) ?: return@map null
            val prefix = m.groupValues[1].trim(' ', '_', '-', '.')
            val epNumRaw = m.groupValues[2]
            val epNum = epNumRaw.toIntOrNull() ?: return@map null
            // Reject huge numbers like timestamps/IDs (> 999) as chapter numbers
            if (epNum > 999) return@map null
            if (prefix.isNotEmpty()) "$prefix $epNumRaw" else "第 ${epNum} 集"
        }

        val matchedCount = extracted.count { it != null }
        val nonNull = extracted.filterNotNull()
        val distinct = nonNull.distinct()
        if (distinct.size < 2 || matchedCount * 10 < entries.size * 6) return null

        // Ensure episodes are real groups (average >= 1.5 images per episode, not every file unique)
        if (distinct.size >= entries.size) return null
        val multiImageGroups = nonNull.groupingBy { it }.eachCount().count { it.value >= 2 }
        if (multiImageGroups < 2 && nonNull.size >= 4) return null

        val grouped = LinkedHashMap<String, MutableList<Pair<Int, ImageEntry>>>()
        entries.forEachIndexed { idx, entry ->
            val label = extracted[idx] ?: "其他"
            grouped.getOrPut(label) { ArrayList() }.add(idx to entry)
        }
        if (grouped.size < 2) return null
        return buildResult(grouped, "按编号分段识别", EpisodeRule.FILENAME)
    }

    private fun detectBySemanticPrefix(entries: List<ImageEntry>): EpisodeDetectionResult? {
        val prefixes = entries.map { entry ->
            val base = stripExtension(entry.name)
            val stripped = trailingPageRegex.replace(base, "").trim(' ', '_', '-', '.', '[', ']', '(', ')')
            stripped.takeIf { it.length >= 2 }
        }

        val nonNull = prefixes.filterNotNull()
        if (nonNull.size * 10 < entries.size * 6) return null

        val counts = nonNull.groupingBy { it }.eachCount()
        if (counts.size < 2) return null

        // Avoid exploding into 1-file-per-group when filenames are all random unique strings
        val coveredByMulti = counts.filterValues { it >= 2 }.values.sum()
        if (coveredByMulti * 10 < entries.size * 5) return null
        if (counts.size > (entries.size * 2) / 3 && entries.size >= 6) return null

        val grouped = LinkedHashMap<String, MutableList<Pair<Int, ImageEntry>>>()
        entries.forEachIndexed { idx, entry ->
            val rawPrefix = prefixes[idx]
            val label = if (rawPrefix != null && (counts[rawPrefix] ?: 0) >= 2) {
                rawPrefix
            } else {
                "其他图片"
            }
            grouped.getOrPut(label) { ArrayList() }.add(idx to entry)
        }
        if (grouped.size < 2) return null
        return buildResult(grouped, "按文件名前缀识别", EpisodeRule.FILENAME)
    }

    private fun detectByModifiedDate(entries: List<ImageEntry>): EpisodeDetectionResult? {
        val validTimes = entries.count { it.lastModified > 0L }
        if (validTimes * 10 < entries.size * 6) return null

        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val grouped = LinkedHashMap<String, MutableList<Pair<Int, ImageEntry>>>()
        entries.forEachIndexed { idx, entry ->
            val label = if (entry.lastModified > 0L) fmt.format(Date(entry.lastModified)) else "未知日期"
            grouped.getOrPut(label) { ArrayList() }.add(idx to entry)
        }

        if (grouped.size < 2) return null
        return buildResult(grouped, "按修改日期识别", EpisodeRule.DATE)
    }

    private fun detectByAutoChunks(entries: List<ImageEntry>): EpisodeDetectionResult? {
        if (entries.size < AUTO_CHUNK_THRESHOLD) return null
        val groups = ArrayList<EpisodeGroup>()
        var start = 0
        var part = 1
        while (start < entries.size) {
            val end = (start + AUTO_CHUNK_SIZE).coerceAtMost(entries.size)
            val sub = entries.subList(start, end)
            groups.add(
                EpisodeGroup(
                    id = "chunk_$part",
                    title = "第 $part 段（${start + 1} - $end）",
                    entries = sub,
                    startIndexInAll = start,
                    endIndexInAll = end - 1
                )
            )
            start = end
            part++
        }
        return EpisodeDetectionResult(groups, "按每 $AUTO_CHUNK_SIZE 页自动分段", EpisodeRule.AUTO)
    }

    private fun singleFallback(
        entries: List<ImageEntry>,
        strategyLabel: String,
        rule: EpisodeRule
    ): EpisodeDetectionResult {
        val only = EpisodeGroup(
            id = "all",
            title = "全部图片",
            entries = entries,
            startIndexInAll = 0,
            endIndexInAll = entries.lastIndex
        )
        return EpisodeDetectionResult(listOf(only), strategyLabel, rule)
    }

    private fun buildResult(
        grouped: LinkedHashMap<String, MutableList<Pair<Int, ImageEntry>>>,
        strategyLabel: String,
        ruleUsed: EpisodeRule
    ): EpisodeDetectionResult {
        val groups = grouped.entries.mapIndexed { i, (title, indexedList) ->
            val startIdx = indexedList.minOf { it.first }
            val endIdx = indexedList.maxOf { it.first }
            EpisodeGroup(
                id = "ep_${i}_$title",
                title = title,
                entries = indexedList.map { it.second },
                startIndexInAll = startIdx,
                endIndexInAll = endIdx
            )
        }
        return EpisodeDetectionResult(groups, strategyLabel, ruleUsed)
    }

    private fun extractExplicitKeyword(baseName: String): String? {
        cnExplicitRegex.find(baseName)?.let { m ->
            return m.groupValues[1].replace(Regex("\\s+"), "")
        }
        enSeasonEpRegex.find(baseName)?.let { m ->
            return m.groupValues[1].uppercase(Locale.US)
        }
        enExplicitRegex.find(baseName)?.let { m ->
            val rawPrefix = m.groupValues[1].lowercase(Locale.US)
            val num = m.groupValues[2]
            val nicePrefix = when {
                rawPrefix.startsWith("ep") -> "EP"
                rawPrefix.startsWith("ch") -> "Ch."
                rawPrefix.startsWith("vol") -> "Vol."
                rawPrefix.startsWith("part") || rawPrefix == "pt" -> "Part "
                rawPrefix == "act" -> "Act "
                rawPrefix == "stage" -> "Stage "
                rawPrefix == "season" -> "Season "
                rawPrefix == "book" -> "Book "
                rawPrefix == "set" -> "Set "
                rawPrefix == "issue" -> "Issue "
                else -> rawPrefix.replaceFirstChar { it.uppercaseChar() } + " "
            }
            return "$nicePrefix$num"
        }
        jpExplicitRegex.find(baseName)?.let { m ->
            return m.groupValues[1].replace(Regex("\\s+"), "")
        }
        return null
    }

    private fun extractDateFromFileName(baseName: String): String? {
        dateDashRegex.find(baseName)?.let { m ->
            val y = m.groupValues[1]
            val mo = m.groupValues[2].toIntOrNull() ?: return@let
            val d = m.groupValues[3].toIntOrNull() ?: return@let
            if (mo in 1..12 && d in 1..31) {
                return "%s-%02d-%02d".format(Locale.US, y, mo, d)
            }
        }
        dateCompactRegex.find(baseName)?.let { m ->
            return "${m.groupValues[1]}-${m.groupValues[2]}-${m.groupValues[3]}"
        }
        return null
    }

    private fun normalizeFolder(folder: String): String {
        return folder.replace('\\', '/').trim('/')
    }

    private fun computeCommonFolderPrefix(nonEmptyFolders: List<String>): String {
        if (nonEmptyFolders.size < 2) return ""
        val splitLists = nonEmptyFolders.map { it.split('/') }
        val minDepth = splitLists.minOf { it.size }
        val commonParts = ArrayList<String>()
        for (i in 0 until minDepth - 1) {
            val candidate = splitLists[0][i]
            if (splitLists.all { it[i] == candidate }) {
                commonParts.add(candidate)
            } else {
                break
            }
        }
        return if (commonParts.isEmpty()) "" else commonParts.joinToString("/") + "/"
    }

    private fun stripExtension(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }
}
