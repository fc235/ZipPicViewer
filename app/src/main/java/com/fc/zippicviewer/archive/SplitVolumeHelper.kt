package com.fc.zippicviewer.archive

enum class SplitKind {
    SINGLE,
    NUMERIC_SPLIT, // .7z.001, .zip.001, .tar.001, .rar.001, .001
    ZIP_SPLIT,     // .z01, .z02, ..., .zip
    RAR_PART,      // .part1.rar, .part2.rar
    RAR_OLD        // .rar, .r00, .r01, ...
}

data class ParsedVolume(
    val fileName: String,
    val groupKey: String,
    val displayBaseName: String,
    val kind: SplitKind,
    val order: Int,
    val isZipTerminal: Boolean = false,
    val isRarOldFirst: Boolean = false
)

data class ResolvedVolumeSet<T>(
    val displayName: String,
    val kind: SplitKind,
    val orderedItems: List<T>,
    val orderedNames: List<String>
)

data class ArchiveGroup<T>(
    val displayName: String,
    val kind: SplitKind,
    val items: List<T>,
    val totalSize: Long
)

data class ResolvedArchivePlan<T>(
    val displayName: String,
    val isMultiArchiveCollection: Boolean,
    val groups: List<ResolvedVolumeSet<T>>
) {
    val allOrderedItems: List<T> get() = groups.flatMap { it.orderedItems }
    val allOrderedNames: List<String> get() = groups.flatMap { it.orderedNames }
}

object SplitVolumeHelper {

    private val numericRegex = Regex("^(.+)\\.(\\d{3,4})$")
    private val zipSplitPartRegex = Regex("^(.+)\\.z(\\d{2,4})$", RegexOption.IGNORE_CASE)
    private val zipExtRegex = Regex("^(.+)\\.zip$", RegexOption.IGNORE_CASE)
    private val rarPartRegex = Regex("^(.+)\\.part(\\d+)\\.rar$", RegexOption.IGNORE_CASE)
    private val rarOldPartRegex = Regex("^(.+)\\.([r-y])(\\d{2})$", RegexOption.IGNORE_CASE)
    private val rarExtRegex = Regex("^(.+)\\.rar$", RegexOption.IGNORE_CASE)

    private val singleArchiveExtensions = setOf(
        "zip", "cbz", "7z", "cb7", "rar", "cbr", "tar", "tgz", "gz"
    )

    fun parseFileName(fileName: String): ParsedVolume {
        val trimmed = fileName.trim()

        // 1. RAR new-style part split: foo.part1.rar / foo.part01.rar
        rarPartRegex.matchEntire(trimmed)?.let { m ->
            val base = m.groupValues[1]
            val num = m.groupValues[2].toIntOrNull() ?: 1
            return ParsedVolume(
                fileName = trimmed,
                groupKey = "rar_part:${base.lowercase()}",
                displayBaseName = "$base.rar",
                kind = SplitKind.RAR_PART,
                order = num
            )
        }

        // 2. ZIP classic split part: foo.z01, foo.z02 ...
        zipSplitPartRegex.matchEntire(trimmed)?.let { m ->
            val base = m.groupValues[1]
            val num = m.groupValues[2].toIntOrNull() ?: 1
            return ParsedVolume(
                fileName = trimmed,
                groupKey = "zip_split:${base.lowercase()}",
                displayBaseName = "$base.zip",
                kind = SplitKind.ZIP_SPLIT,
                order = num
            )
        }

        // 3. RAR old-style split part: foo.r00, foo.r01, ..., foo.s00
        rarOldPartRegex.matchEntire(trimmed)?.let { m ->
            val base = m.groupValues[1]
            val letter = m.groupValues[2].lowercase()[0]
            val num = m.groupValues[3].toIntOrNull() ?: 0
            val order = (letter - 'r') * 100 + num + 1
            return ParsedVolume(
                fileName = trimmed,
                groupKey = "rar_old:${base.lowercase()}",
                displayBaseName = "$base.rar",
                kind = SplitKind.RAR_OLD,
                order = order
            )
        }

        // 4. Generic numeric split: foo.7z.001, foo.zip.001, foo.tar.gz.001, foo.001
        numericRegex.matchEntire(trimmed)?.let { m ->
            val base = m.groupValues[1]
            val num = m.groupValues[2].toIntOrNull() ?: 1
            return ParsedVolume(
                fileName = trimmed,
                groupKey = "numeric:${base.lowercase()}",
                displayBaseName = base,
                kind = SplitKind.NUMERIC_SPLIT,
                order = num
            )
        }

        return ParsedVolume(
            fileName = trimmed,
            groupKey = "single:${trimmed.lowercase()}",
            displayBaseName = trimmed,
            kind = SplitKind.SINGLE,
            order = 0
        )
    }

    fun isLikelySplitPart(fileName: String): Boolean {
        return parseFileName(fileName).kind != SplitKind.SINGLE
    }

    fun isArchiveOrSplitFile(fileName: String): Boolean {
        if (isLikelySplitPart(fileName)) return true
        val lower = fileName.lowercase()
        if (lower.endsWith(".tar.gz")) return true
        val ext = lower.substringAfterLast('.', "")
        return ext in singleArchiveExtensions
    }

    /**
     * Resolve and validate a user-selected list of 1 or more files.
     * Automatically detects split format, sorts volumes into exact reading order,
     * and validates completeness (missing first/last volume or gaps).
     */
    fun <T> resolveSelection(
        items: List<T>,
        nameOf: (T) -> String
    ): ResolvedVolumeSet<T> {
        require(items.isNotEmpty()) { "未选择任何文件" }

        if (items.size == 1) {
            val singleName = nameOf(items[0])
            val parsed = parseFileName(singleName)
            return ResolvedVolumeSet(
                displayName = singleName,
                kind = parsed.kind,
                orderedItems = items,
                orderedNames = listOf(singleName)
            )
        }

        val entries = items.map { item ->
            val name = nameOf(item)
            item to parseFileName(name)
        }

        // Check if selection forms a ZIP classic split set (.z01, .z02, ..., .zip)
        val zipSplitParts = entries.filter { it.second.kind == SplitKind.ZIP_SPLIT }
        if (zipSplitParts.isNotEmpty()) {
            val expectedBaseLower = zipSplitParts.first().second.groupKey.removePrefix("zip_split:")
            val displayBase = zipSplitParts.first().second.displayBaseName

            val normalized = entries.map { (item, parsed) ->
                if (parsed.kind == SplitKind.ZIP_SPLIT && parsed.groupKey == "zip_split:$expectedBaseLower") {
                    item to parsed
                } else {
                    val zipMatch = zipExtRegex.matchEntire(parsed.fileName)
                    if (zipMatch != null && zipMatch.groupValues[1].lowercase() == expectedBaseLower) {
                        item to parsed.copy(
                            groupKey = "zip_split:$expectedBaseLower",
                            displayBaseName = displayBase,
                            kind = SplitKind.ZIP_SPLIT,
                            order = Int.MAX_VALUE,
                            isZipTerminal = true
                        )
                    } else {
                        throw IllegalArgumentException("所选文件“${parsed.fileName}”不属于同一组 ZIP 分卷（$displayBase）")
                    }
                }
            }

            val hasTerminalZip = normalized.any { it.second.isZipTerminal }
            if (!hasTerminalZip) {
                throw IllegalArgumentException("ZIP 分卷缺少主卷（$displayBase），请将 .z01/.z02 与 .zip 全部选中")
            }

            val sorted = normalized.sortedBy { it.second.order }
            validateContiguousParts(
                orders = sorted.filterNot { it.second.isZipTerminal }.map { it.second.order },
                expectedStart = 1,
                label = "ZIP 分卷"
            )
            return ResolvedVolumeSet(
                displayName = displayBase,
                kind = SplitKind.ZIP_SPLIT,
                orderedItems = sorted.map { it.first },
                orderedNames = sorted.map { it.second.fileName }
            )
        }

        // Check if selection forms a RAR old-style split set (.rar, .r00, .r01, ...)
        val rarOldParts = entries.filter { it.second.kind == SplitKind.RAR_OLD }
        if (rarOldParts.isNotEmpty()) {
            val expectedBaseLower = rarOldParts.first().second.groupKey.removePrefix("rar_old:")
            val displayBase = rarOldParts.first().second.displayBaseName

            val normalized = entries.map { (item, parsed) ->
                if (parsed.kind == SplitKind.RAR_OLD && parsed.groupKey == "rar_old:$expectedBaseLower") {
                    item to parsed
                } else {
                    val rarMatch = rarExtRegex.matchEntire(parsed.fileName)
                    if (rarMatch != null && rarMatch.groupValues[1].lowercase() == expectedBaseLower) {
                        item to parsed.copy(
                            groupKey = "rar_old:$expectedBaseLower",
                            displayBaseName = displayBase,
                            kind = SplitKind.RAR_OLD,
                            order = 0,
                            isRarOldFirst = true
                        )
                    } else {
                        throw IllegalArgumentException("所选文件“${parsed.fileName}”不属于同一组 RAR 分卷（$displayBase）")
                    }
                }
            }

            if (normalized.none { it.second.isRarOldFirst }) {
                throw IllegalArgumentException("RAR 分卷缺少首卷（$displayBase），请将 .rar 与 .r00/.r01 全部选中")
            }

            val sorted = normalized.sortedBy { it.second.order }
            return ResolvedVolumeSet(
                displayName = displayBase,
                kind = SplitKind.RAR_OLD,
                orderedItems = sorted.map { it.first },
                orderedNames = sorted.map { it.second.fileName }
            )
        }

        // Check RAR part split (.part1.rar, .part2.rar, ...)
        val rarParts = entries.filter { it.second.kind == SplitKind.RAR_PART }
        if (rarParts.isNotEmpty()) {
            val groupKey = rarParts.first().second.groupKey
            val displayBase = rarParts.first().second.displayBaseName
            val mismatch = entries.firstOrNull { it.second.groupKey != groupKey }
            if (mismatch != null) {
                throw IllegalArgumentException("所选文件“${mismatch.second.fileName}”不属于同一组 RAR 分卷（$displayBase）")
            }
            val sorted = entries.sortedBy { it.second.order }
            validateContiguousParts(sorted.map { it.second.order }, expectedStart = 1, label = "RAR 分卷")
            return ResolvedVolumeSet(
                displayName = displayBase,
                kind = SplitKind.RAR_PART,
                orderedItems = sorted.map { it.first },
                orderedNames = sorted.map { it.second.fileName }
            )
        }

        // Check numeric split (.7z.001, .zip.001, .tar.001, .001, ...)
        val numericParts = entries.filter { it.second.kind == SplitKind.NUMERIC_SPLIT }
        if (numericParts.isNotEmpty()) {
            val groupKey = numericParts.first().second.groupKey
            val displayBase = numericParts.first().second.displayBaseName
            val mismatch = entries.firstOrNull { it.second.groupKey != groupKey }
            if (mismatch != null) {
                throw IllegalArgumentException("所选文件“${mismatch.second.fileName}”不属于同一组分卷（$displayBase）")
            }
            val sorted = entries.sortedBy { it.second.order }
            val start = if (sorted.first().second.order == 0) 0 else 1
            validateContiguousParts(sorted.map { it.second.order }, expectedStart = start, label = "数字分卷")
            return ResolvedVolumeSet(
                displayName = displayBase,
                kind = SplitKind.NUMERIC_SPLIT,
                orderedItems = sorted.map { it.first },
                orderedNames = sorted.map { it.second.fileName }
            )
        }

        throw IllegalArgumentException("所选的 ${items.size} 个文件不是同一组分卷压缩包；单卷压缩包请只选择 1 个文件")
    }

    /**
     * Group all archive & split-volume files in a directory into ready-to-open archive entries.
     */
    fun <T> groupDirectoryArchives(
        items: List<T>,
        nameOf: (T) -> String,
        sizeOf: (T) -> Long
    ): List<ArchiveGroup<T>> {
        val archiveItems = items.filter { isArchiveOrSplitFile(nameOf(it)) }
        if (archiveItems.isEmpty()) return emptyList()

        val parsedList = archiveItems.map { it to parseFileName(nameOf(it)) }

        // Track base names that have split parts so .zip / .rar companions merge into the split group
        val zipSplitBases = parsedList
            .filter { it.second.kind == SplitKind.ZIP_SPLIT }
            .map { it.second.groupKey.removePrefix("zip_split:") }
            .toSet()

        val rarOldBases = parsedList
            .filter { it.second.kind == SplitKind.RAR_OLD }
            .map { it.second.groupKey.removePrefix("rar_old:") }
            .toSet()

        val buckets = LinkedHashMap<String, MutableList<Pair<T, ParsedVolume>>>()
        for ((item, parsed) in parsedList) {
            val adjusted = when {
                parsed.kind == SplitKind.SINGLE -> {
                    val zipM = zipExtRegex.matchEntire(parsed.fileName)
                    val rarM = rarExtRegex.matchEntire(parsed.fileName)
                    when {
                        zipM != null && zipM.groupValues[1].lowercase() in zipSplitBases -> {
                            val base = zipM.groupValues[1]
                            parsed.copy(
                                groupKey = "zip_split:${base.lowercase()}",
                                displayBaseName = "$base.zip",
                                kind = SplitKind.ZIP_SPLIT,
                                order = Int.MAX_VALUE,
                                isZipTerminal = true
                            )
                        }

                        rarM != null && rarM.groupValues[1].lowercase() in rarOldBases -> {
                            val base = rarM.groupValues[1]
                            parsed.copy(
                                groupKey = "rar_old:${base.lowercase()}",
                                displayBaseName = "$base.rar",
                                kind = SplitKind.RAR_OLD,
                                order = 0,
                                isRarOldFirst = true
                            )
                        }

                        else -> parsed
                    }
                }

                else -> parsed
            }
            buckets.getOrPut(adjusted.groupKey) { ArrayList() }.add(item to adjusted)
        }

        return buckets.values.map { group ->
            val sorted = group.sortedBy { it.second.order }
            val firstParsed = sorted.first().second
            ArchiveGroup(
                displayName = firstParsed.displayBaseName,
                kind = firstParsed.kind,
                items = sorted.map { it.first },
                totalSize = sorted.sumOf { sizeOf(it.first).coerceAtLeast(0L) }
            )
        }.sortedWith { a, b -> NaturalOrderComparator.compare(a.displayName, b.displayName) }
    }

    /**
     * Resolves a user selection of 1 or more files into either:
     * - a single archive / single split-volume archive, OR
     * - a naturally sorted multi-archive collection (e.g. 文件01.zip + 文件02.zip, 文件第一章.zip + 文件第二章.zip),
     *   supporting even mixed split archives and standalone archives in one selection.
     */
    fun <T> resolveSelectionOrCollection(
        items: List<T>,
        nameOf: (T) -> String
    ): ResolvedArchivePlan<T> {
        require(items.isNotEmpty()) { "未选择任何文件" }

        if (items.size == 1) {
            val single = resolveSelection(items, nameOf)
            return ResolvedArchivePlan(
                displayName = single.displayName,
                isMultiArchiveCollection = false,
                groups = listOf(single)
            )
        }

        // Fast path: check if all selected files belong to one single split archive group
        val singleSplitAttempt = runCatching { resolveSelection(items, nameOf) }
        if (singleSplitAttempt.isSuccess) {
            val res = singleSplitAttempt.getOrThrow()
            return ResolvedArchivePlan(
                displayName = "${res.displayName} (${res.orderedItems.size}卷)",
                isMultiArchiveCollection = false,
                groups = listOf(res)
            )
        }

        // Check if every selected file is a valid archive/split file and can be grouped into multiple distinct archives
        val grouped = groupDirectoryArchives(items, nameOf) { 0L }
        if (grouped.size >= 2 && grouped.sumOf { it.items.size } == items.size) {
            val resolvedGroups = grouped.map { g ->
                resolveSelection(g.items, nameOf)
            }
            val collectionTitle = buildCollectionDisplayName(resolvedGroups.map { it.displayName })
            return ResolvedArchivePlan(
                displayName = collectionTitle,
                isMultiArchiveCollection = true,
                groups = resolvedGroups
            )
        }

        // Fall back to single split validation error (e.g., missing .zip or missing .002 inside one split group)
        throw singleSplitAttempt.exceptionOrNull()
            ?: IllegalArgumentException("所选文件不是有效的压缩包或分卷组合")
    }

    fun buildCollectionDisplayName(archiveNames: List<String>): String {
        if (archiveNames.isEmpty()) return "压缩包合集"
        if (archiveNames.size == 1) return archiveNames[0]
        val stripped = archiveNames.map { stripArchiveExtension(it) }
        val commonPrefix = longestCommonPrefix(stripped)
            .trimEnd(' ', '_', '-', '.', '第', '[', '(', '（', '【')
            .trim()
        return if (commonPrefix.length >= 2) {
            "$commonPrefix (合集·${archiveNames.size}包)"
        } else {
            "${stripped.first()} 等 ${archiveNames.size} 个压缩包"
        }
    }

    fun stripArchiveExtension(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".tar.gz") -> fileName.dropLast(7)
            else -> {
                val dot = fileName.lastIndexOf('.')
                if (dot > 0) fileName.substring(0, dot) else fileName
            }
        }
    }

    private fun longestCommonPrefix(strings: List<String>): String {
        if (strings.isEmpty()) return ""
        var prefix = strings[0]
        for (i in 1 until strings.size) {
            val cur = strings[i]
            var j = 0
            val max = minOf(prefix.length, cur.length)
            while (j < max && prefix[j].lowercaseChar() == cur[j].lowercaseChar()) {
                j++
            }
            prefix = prefix.substring(0, j)
            if (prefix.isEmpty()) break
        }
        return prefix
    }

    private fun validateContiguousParts(orders: List<Int>, expectedStart: Int, label: String) {
        if (orders.isEmpty()) return
        if (orders.first() != expectedStart) {
            throw IllegalArgumentException("${label}缺少第 $expectedStart 卷（起始卷），请将全部分卷一并选中")
        }
        val unique = orders.distinct()
        if (unique.size != orders.size) {
            throw IllegalArgumentException("${label}中存在重复编号的分卷文件")
        }
        for (i in unique.indices) {
            val expected = expectedStart + i
            if (unique[i] != expected) {
                throw IllegalArgumentException("${label}不完整：缺少第 $expected 卷，请将全部分卷一并选中")
            }
        }
    }
}
