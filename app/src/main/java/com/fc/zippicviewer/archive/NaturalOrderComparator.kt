package com.fc.zippicviewer.archive

import com.fc.zippicviewer.model.ImageEntry
import com.fc.zippicviewer.model.SortType

/**
 * Natural order comparator supporting both Arabic digits (01 < 2 < 10)
 * and Chinese numerals (第一章 < 第二章 < 第十章 < 第十一章 < 第二十三章).
 */
object NaturalOrderComparator : Comparator<String> {

    private val cnDigitMap = mapOf(
        '零' to 0L, '〇' to 0L,
        '一' to 1L, '壹' to 1L,
        '二' to 2L, '两' to 2L, '兩' to 2L, '贰' to 2L, '貳' to 2L,
        '三' to 3L, '叁' to 3L, '參' to 3L,
        '四' to 4L, '肆' to 4L,
        '五' to 5L, '伍' to 5L,
        '六' to 6L, '陆' to 6L, '陸' to 6L,
        '七' to 7L, '柒' to 7L,
        '八' to 8L, '捌' to 8L,
        '九' to 9L, '玖' to 9L
    )

    private val cnUnitMap = mapOf(
        '十' to 10L, '拾' to 10L,
        '百' to 100L, '佰' to 100L,
        '千' to 1000L, '仟' to 1000L,
        '万' to 10_000L, '萬' to 10_000L
    )

    override fun compare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        val lenA = a.length
        val lenB = b.length

        while (ia < lenA && ib < lenB) {
            val ca = a[ia]
            val cb = b[ib]

            // 1. Both Arabic digit chunks
            if (ca.isAsciiDigit() && cb.isAsciiDigit()) {
                val startA = ia
                while (ia < lenA && a[ia].isAsciiDigit()) ia++
                val startB = ib
                while (ib < lenB && b[ib].isAsciiDigit()) ib++

                val cmpNum = compareNumberChunks(a, startA, ia, b, startB, ib)
                if (cmpNum != 0) return cmpNum
                continue
            }

            // 2. Both Chinese numeral chunks (or mixed Chinese numeral vs Arabic digits)
            val isNumA = ca.isAsciiDigit() || ca.isChineseNumeralChar()
            val isNumB = cb.isAsciiDigit() || cb.isChineseNumeralChar()
            if (isNumA && isNumB) {
                val (valA, nextA) = readFlexibleNumber(a, ia)
                val (valB, nextB) = readFlexibleNumber(b, ib)
                if (valA != null && valB != null) {
                    val cmp = valA.compareTo(valB)
                    if (cmp != 0) return cmp
                    ia = nextA
                    ib = nextB
                    continue
                }
            }

            // 3. Regular case-insensitive character comparison
            val lowerA = ca.lowercaseChar()
            val lowerB = cb.lowercaseChar()
            if (lowerA != lowerB) {
                return lowerA.compareTo(lowerB)
            }
            ia++
            ib++
        }
        return (lenA - ia).compareTo(lenB - ib)
    }

    private fun readFlexibleNumber(s: String, start: Int): Pair<Long?, Int> {
        val len = s.length
        if (s[start].isAsciiDigit()) {
            var end = start
            while (end < len && s[end].isAsciiDigit()) end++
            val parsed = s.substring(start, end).toLongOrNull()
            return parsed to end
        }
        if (s[start].isChineseNumeralChar()) {
            var end = start
            while (end < len && s[end].isChineseNumeralChar()) end++
            val parsed = parseChineseNumeral(s.substring(start, end))
            return parsed to end
        }
        return null to start
    }

    fun parseChineseNumeral(text: String): Long? {
        if (text.isEmpty()) return null
        // Pure positional digits like "二零二六" or "一二三"
        if (text.all { it in cnDigitMap }) {
            var result = 0L
            for (ch in text) {
                val d = cnDigitMap[ch] ?: return null
                result = result * 10L + d
            }
            return result
        }

        var total = 0L
        var section = 0L
        var number = 0L
        var hasValue = false

        for (ch in text) {
            val digit = cnDigitMap[ch]
            if (digit != null) {
                number = digit
                hasValue = true
                continue
            }
            val unit = cnUnitMap[ch] ?: return null
            hasValue = true
            if (unit == 10_000L) {
                section = (section + number).let { if (it == 0L) 1L else it }
                total += section * unit
                section = 0L
                number = 0L
            } else {
                val factor = if (number == 0L && unit == 10L && section == 0L) 1L else number
                section += factor * unit
                number = 0L
            }
        }
        if (!hasValue) return null
        return total + section + number
    }

    private fun compareNumberChunks(
        a: String, startA: Int, endA: Int,
        b: String, startB: Int, endB: Int
    ): Int {
        var nzA = startA
        while (nzA < endA && a[nzA] == '0') nzA++
        var nzB = startB
        while (nzB < endB && b[nzB] == '0') nzB++

        val sigLenA = endA - nzA
        val sigLenB = endB - nzB
        if (sigLenA != sigLenB) {
            return sigLenA.compareTo(sigLenB)
        }

        for (i in 0 until sigLenA) {
            val ca = a[nzA + i]
            val cb = b[nzB + i]
            if (ca != cb) return ca.compareTo(cb)
        }

        return (endA - startA).compareTo(endB - startB)
    }

    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

    private fun Char.isChineseNumeralChar(): Boolean = this in cnDigitMap || this in cnUnitMap
}

object ImageEntrySorter {

    private val nameAscComparator = Comparator<ImageEntry> { a, b ->
        val folderCmp = NaturalOrderComparator.compare(a.folder, b.folder)
        if (folderCmp != 0) return@Comparator folderCmp
        val nameCmp = NaturalOrderComparator.compare(a.name, b.name)
        if (nameCmp != 0) return@Comparator nameCmp
        a.archiveIndex.compareTo(b.archiveIndex)
    }

    private val nameDescComparator = Comparator<ImageEntry> { a, b ->
        nameAscComparator.compare(b, a)
    }

    private val timeAscComparator = Comparator<ImageEntry> { a, b ->
        val timeCmp = a.lastModified.compareTo(b.lastModified)
        if (timeCmp != 0) return@Comparator timeCmp
        nameAscComparator.compare(a, b)
    }

    private val timeDescComparator = Comparator<ImageEntry> { a, b ->
        val timeCmp = b.lastModified.compareTo(a.lastModified)
        if (timeCmp != 0) return@Comparator timeCmp
        nameAscComparator.compare(a, b)
    }

    fun sort(items: List<ImageEntry>, sortType: SortType): List<ImageEntry> {
        val comparator = when (sortType) {
            SortType.NAME_ASC -> nameAscComparator
            SortType.NAME_DESC -> nameDescComparator
            SortType.TIME_ASC -> timeAscComparator
            SortType.TIME_DESC -> timeDescComparator
        }
        return items.sortedWith(comparator)
    }
}
