package com.fc.zippicviewer.archive

import com.fc.zippicviewer.model.EpisodeRule
import com.fc.zippicviewer.model.SortType
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

class MultiArchiveMergeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun naturalOrderComparatorSortsChineseChaptersCorrectly() {
        val shuffled = listOf(
            "文件第十章.zip",
            "文件第二章.zip",
            "文件第二十三章.zip",
            "文件第一章.zip",
            "文件第十一章.zip",
            "文件第三章.zip"
        )
        val sorted = shuffled.sortedWith(NaturalOrderComparator)
        assertEquals(
            listOf(
                "文件第一章.zip",
                "文件第二章.zip",
                "文件第三章.zip",
                "文件第十章.zip",
                "文件第十一章.zip",
                "文件第二十三章.zip"
            ),
            sorted
        )
    }

    @Test
    fun mergesNumberedZipArchivesInOrderAndCreatesEpisodes() {
        val rng = Random(301L)
        val p1 = ByteArray(2048).also { rng.nextBytes(it) }
        val p2 = ByteArray(2048).also { rng.nextBytes(it) }
        val p3 = ByteArray(2048).also { rng.nextBytes(it) }
        val p4 = ByteArray(2048).also { rng.nextBytes(it) }

        val dir = tempFolder.newFolder("numbered_zips")
        val z1 = createZip(File(dir, "文件01.zip"), mapOf("001.jpg" to p1, "002.jpg" to p2))
        val z2 = createZip(File(dir, "文件02.zip"), mapOf("001.jpg" to p3))
        val z10 = createZip(File(dir, "文件10.zip"), mapOf("001.jpg" to p4))

        // Pass out of order to verify automatic natural sorting
        ArchiveRepository.openLocalSelection(listOf(z10, z2, z1)).use { reader ->
            assertTrue(reader.archiveName.contains("文件"))
            assertTrue(reader.archiveName.contains("3"))

            val sorted = ImageEntrySorter.sort(reader.listImages(), SortType.NAME_ASC)
            assertEquals(4, sorted.size)
            assertEquals(listOf("文件01", "文件01", "文件02", "文件10"), sorted.map { it.folder })
            assertArrayEquals(p1, reader.readEntryBytes(sorted[0]))
            assertArrayEquals(p2, reader.readEntryBytes(sorted[1]))
            assertArrayEquals(p3, reader.readEntryBytes(sorted[2]))
            assertArrayEquals(p4, reader.readEntryBytes(sorted[3]))

            val episodes = SmartEpisodeDetector.detect(sorted, EpisodeRule.AUTO)
            assertEquals(listOf("文件01", "文件02", "文件10"), episodes.groups.map { it.title })
        }
    }

    @Test
    fun mergesChineseChapterArchivesInOrderAndCreatesEpisodes() {
        val rng = Random(302L)
        val c1 = ByteArray(1024).also { rng.nextBytes(it) }
        val c2 = ByteArray(1024).also { rng.nextBytes(it) }
        val c10 = ByteArray(1024).also { rng.nextBytes(it) }

        val dir = tempFolder.newFolder("cn_chapters")
        val f1 = createZip(File(dir, "文件第一章.zip"), mapOf("1.jpg" to c1))
        val f2 = createZip(File(dir, "文件第二章.zip"), mapOf("1.jpg" to c2))
        val f10 = createZip(File(dir, "文件第十章.zip"), mapOf("1.jpg" to c10))

        ArchiveRepository.openLocalSelection(listOf(f10, f2, f1)).use { reader ->
            val sorted = ImageEntrySorter.sort(reader.listImages(), SortType.NAME_ASC)
            assertEquals(listOf("文件第一章", "文件第二章", "文件第十章"), sorted.map { it.folder })
            assertArrayEquals(c1, reader.readEntryBytes(sorted[0]))
            assertArrayEquals(c2, reader.readEntryBytes(sorted[1]))
            assertArrayEquals(c10, reader.readEntryBytes(sorted[2]))

            val episodes = SmartEpisodeDetector.detect(sorted, EpisodeRule.AUTO)
            assertEquals(listOf("文件第一章", "文件第二章", "文件第十章"), episodes.groups.map { it.title })
        }
    }

    @Test
    fun mergesMixedSplit7zAndStandaloneZipTogether() {
        val rng = Random(303L)
        val imgA = ByteArray(15_000).also { rng.nextBytes(it) }
        val imgB = ByteArray(8_000).also { rng.nextBytes(it) }

        val full7z = tempFolder.newFile("ch1_origin.7z")
        SevenZOutputFile(full7z).use { sz ->
            val entry = SevenZArchiveEntry().apply { name = "01.jpg" }
            sz.putArchiveEntry(entry)
            sz.write(imgA)
            sz.closeArchiveEntry()
        }

        val mixDir = tempFolder.newFolder("mixed_multi")
        val raw7z = full7z.readBytes()
        val half = raw7z.size / 2
        val part1 = File(mixDir, "漫画01.7z.001").apply { writeBytes(raw7z.copyOfRange(0, half)) }
        val part2 = File(mixDir, "漫画01.7z.002").apply { writeBytes(raw7z.copyOfRange(half, raw7z.size)) }
        val zip2 = createZip(File(mixDir, "漫画02.zip"), mapOf("01.jpg" to imgB))

        ArchiveRepository.openLocalSelection(listOf(zip2, part2, part1)).use { reader ->
            val sorted = ImageEntrySorter.sort(reader.listImages(), SortType.NAME_ASC)
            assertEquals(2, sorted.size)
            assertEquals(listOf("漫画01", "漫画02"), sorted.map { it.folder })
            assertArrayEquals(imgA, reader.readEntryBytes(sorted[0]))
            assertArrayEquals(imgB, reader.readEntryBytes(sorted[1]))
        }
    }

    private fun createZip(target: File, entries: Map<String, ByteArray>): File {
        ZipArchiveOutputStream(target).use { zos ->
            for ((name, bytes) in entries) {
                zos.putArchiveEntry(ZipArchiveEntry(name))
                zos.write(bytes)
                zos.closeArchiveEntry()
            }
        }
        return target
    }
}
