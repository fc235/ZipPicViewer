package com.fc.zippicviewer.archive

import com.fc.zippicviewer.model.EpisodeRule
import com.fc.zippicviewer.model.ImageEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartEpisodeDetectorTest {

    @Test
    fun detectsSubfoldersAndStripsCommonRootPrefix() {
        val entries = listOf(
            img("漫画合集/第01话", "001.jpg"),
            img("漫画合集/第01话", "002.jpg"),
            img("漫画合集/第02话", "001.jpg"),
            img("漫画合集/第02话", "002.jpg")
        )
        val res = SmartEpisodeDetector.detect(entries, EpisodeRule.AUTO)
        assertEquals(2, res.groups.size)
        assertEquals(listOf("第01话", "第02话"), res.groups.map { it.title })
        assertEquals(0, res.groups[0].startIndexInAll)
        assertEquals(1, res.groups[0].endIndexInAll)
        assertEquals(2, res.groups[1].startIndexInAll)
        assertEquals(3, res.groups[1].endIndexInAll)
    }

    @Test
    fun detectsChineseChapterKeywordsInFlatFolder() {
        val entries = listOf(
            img("", "第1话_001.jpg"),
            img("", "第1话_002.jpg"),
            img("", "第2话_001.jpg"),
            img("", "番外1_001.jpg")
        )
        val res = SmartEpisodeDetector.detect(entries, EpisodeRule.AUTO)
        assertEquals(listOf("第1话", "第2话", "番外1"), res.groups.map { it.title })
        assertEquals(listOf(2, 1, 1), res.groups.map { it.count })
    }

    @Test
    fun detectsEnglishChapterAndSeasonEpisodeKeywords() {
        val entries = listOf(
            img("all", "Ch.01_p01.png"),
            img("all", "Ch.01_p02.png"),
            img("all", "Ch.02_p01.png"),
            img("all", "Ch.02_p02.png")
        )
        val res = SmartEpisodeDetector.detect(entries, EpisodeRule.AUTO)
        assertEquals(listOf("Ch.01", "Ch.02"), res.groups.map { it.title })

        val tvEntries = listOf(
            img("", "S01E01_01.jpg"),
            img("", "S01E01_02.jpg"),
            img("", "S01E02_01.jpg")
        )
        val tvRes = SmartEpisodeDetector.detect(tvEntries, EpisodeRule.AUTO)
        assertEquals(listOf("S01E01", "S01E02"), tvRes.groups.map { it.title })
    }

    @Test
    fun detectsCompoundTwoSegmentNumbering() {
        val entries = listOf(
            img("", "01-001.jpg"),
            img("", "01-002.jpg"),
            img("", "02-001.jpg"),
            img("", "02-002.jpg"),
            img("", "03-001.jpg"),
            img("", "03-002.jpg")
        )
        val res = SmartEpisodeDetector.detect(entries, EpisodeRule.AUTO)
        assertEquals(3, res.groups.size)
        assertEquals(listOf("第 1 集", "第 2 集", "第 3 集"), res.groups.map { it.title })
    }

    @Test
    fun detectsSemanticFilenamePrefixes() {
        val entries = listOf(
            img("", "海边写真_001.jpg"),
            img("", "海边写真_002.jpg"),
            img("", "海边写真_003.jpg"),
            img("", "森林写真_001.jpg"),
            img("", "森林写真_002.jpg")
        )
        val res = SmartEpisodeDetector.detect(entries, EpisodeRule.AUTO)
        assertEquals(listOf("海边写真", "森林写真"), res.groups.map { it.title })
        assertEquals(listOf(3, 2), res.groups.map { it.count })
    }

    @Test
    fun detectsDateEmbeddedInFilename() {
        val entries = listOf(
            img("", "IMG_20260501_001.jpg"),
            img("", "IMG_20260501_002.jpg"),
            img("", "IMG_20260502_001.jpg"),
            img("", "IMG_20260502_002.jpg")
        )
        val res = SmartEpisodeDetector.detect(entries, EpisodeRule.AUTO)
        assertEquals(listOf("2026-05-01", "2026-05-02"), res.groups.map { it.title })
    }

    @Test
    fun chunksLargeFlatSequentialArchiveAutomatically() {
        val entries = (1..50).map { i ->
            img("", "%03d.jpg".format(i), modTime = 0L)
        }
        val res = SmartEpisodeDetector.detect(entries, EpisodeRule.AUTO)
        assertEquals(2, res.groups.size)
        assertEquals(30, res.groups[0].count)
        assertEquals(20, res.groups[1].count)
        assertTrue(res.groups[0].title.contains("1 - 30"))
        assertTrue(res.groups[1].title.contains("31 - 50"))
    }

    private fun img(folder: String, name: String, modTime: Long = 0L): ImageEntry {
        val full = if (folder.isEmpty()) name else "$folder/$name"
        return ImageEntry(
            id = full,
            displayPath = full,
            name = name,
            folder = folder,
            size = 1024L,
            lastModified = modTime,
            archiveIndex = 0
        )
    }
}
