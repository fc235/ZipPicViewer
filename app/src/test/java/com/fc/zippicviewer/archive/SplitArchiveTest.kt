package com.fc.zippicviewer.archive

import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.Random
import java.util.zip.GZIPOutputStream

class SplitArchiveTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun resolveSelectionOrdersAndValidatesSplitFormats() {
        // ZIP split: .zip must be placed last after .z01, .z02
        val zipSelection = SplitVolumeHelper.resolveSelection(
            listOf("comic.zip", "comic.z02", "comic.z01")
        ) { it }
        assertEquals(SplitKind.ZIP_SPLIT, zipSelection.kind)
        assertEquals(listOf("comic.z01", "comic.z02", "comic.zip"), zipSelection.orderedNames)

        // Numeric split: .001, .002, .003
        val numSelection = SplitVolumeHelper.resolveSelection(
            listOf("art.7z.003", "art.7z.001", "art.7z.002")
        ) { it }
        assertEquals(SplitKind.NUMERIC_SPLIT, numSelection.kind)
        assertEquals(listOf("art.7z.001", "art.7z.002", "art.7z.003"), numSelection.orderedNames)

        // RAR part split: part1, part2, part10
        val rarPart = SplitVolumeHelper.resolveSelection(
            listOf("vol.part3.rar", "vol.part1.rar", "vol.part2.rar")
        ) { it }
        assertEquals(SplitKind.RAR_PART, rarPart.kind)
        assertEquals(listOf("vol.part1.rar", "vol.part2.rar", "vol.part3.rar"), rarPart.orderedNames)

        // RAR old split: .rar first, then .r00, .r01
        val rarOld = SplitVolumeHelper.resolveSelection(
            listOf("book.r01", "book.rar", "book.r00")
        ) { it }
        assertEquals(SplitKind.RAR_OLD, rarOld.kind)
        assertEquals(listOf("book.rar", "book.r00", "book.r01"), rarOld.orderedNames)
    }

    @Test
    fun resolveSelectionRejectsMissingVolumes() {
        try {
            SplitVolumeHelper.resolveSelection(listOf("a.z01", "a.z02")) { it }
            fail("Expected missing .zip terminal volume error")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains(".zip"))
        }

        try {
            SplitVolumeHelper.resolveSelection(listOf("a.7z.001", "a.7z.003")) { it }
            fail("Expected missing .002 gap error")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("2"))
        }
    }

    @Test
    fun groupDirectoryArchivesMergesSplitSetsAutomatically() {
        val files = listOf(
            "manga.7z.002" to 100L,
            "manga.7z.001" to 100L,
            "photos.z01" to 50L,
            "photos.zip" to 30L,
            "single.cbz" to 200L,
            "notes.txt" to 10L
        )
        val groups = SplitVolumeHelper.groupDirectoryArchives(files, { it.first }, { it.second })
        assertEquals(3, groups.size)

        val manga = groups.first { it.displayName == "manga.7z" }
        assertEquals(2, manga.items.size)
        assertEquals("manga.7z.001", manga.items[0].first)
        assertEquals(200L, manga.totalSize)

        val photos = groups.first { it.displayName == "photos.zip" }
        assertEquals(2, photos.items.size)
        assertEquals(listOf("photos.z01", "photos.zip"), photos.items.map { it.first })
        assertEquals(80L, photos.totalSize)
    }

    @Test
    fun readsNumericSplitZipEndToEnd() {
        val rng = Random(1001L)
        val img1 = ByteArray(18_000).also { rng.nextBytes(it) }
        val img2 = ByteArray(22_000).also { rng.nextBytes(it) }

        val fullZip = tempFolder.newFile("origin.zip")
        ZipArchiveOutputStream(fullZip).use { zos ->
            zos.putArchiveEntry(ZipArchiveEntry("ch1/001.jpg"))
            zos.write(img1)
            zos.closeArchiveEntry()
            zos.putArchiveEntry(ZipArchiveEntry("ch1/002.png"))
            zos.write(img2)
            zos.closeArchiveEntry()
        }

        val parts = splitFileBySize(fullZip, "album.zip", chunkSize = 12_000)
        assertTrue("Expected >= 3 split parts, got ${parts.size}", parts.size >= 3)

        val resolved = SplitVolumeHelper.resolveSelection(parts.reversed()) { it.name }
        ArchiveRepository.openLocalFiles(
            files = resolved.orderedItems,
            baseName = resolved.displayName,
            displayName = resolved.displayName,
            kind = resolved.kind
        ).use { reader ->
            val images = reader.listImages()
            assertEquals(2, images.size)
            assertArrayEquals(img1, reader.readEntryBytes(images.first { it.name == "001.jpg" }))
            assertArrayEquals(img2, reader.readEntryBytes(images.first { it.name == "002.png" }))
        }
    }

    @Test
    fun readsClassicZipSplitZ01AndZipEndToEnd() {
        // ZipArchiveOutputStream requires splitSize >= 65536 bytes
        val img1 = ByteArray(90_000) { (it * 13 + 3).toByte() }
        val img2 = ByteArray(95_000) { (it * 29 + 7).toByte() }

        val dir = tempFolder.newFolder("zsplit")
        val targetZip = File(dir, "gallery.zip")
        ZipArchiveOutputStream(targetZip, 65_536L).use { zos ->
            zos.setLevel(0) // Stored so output exceeds split size and produces .z01/.z02/.zip
            zos.putArchiveEntry(ZipArchiveEntry("pic_1.jpg"))
            zos.write(img1)
            zos.closeArchiveEntry()
            zos.putArchiveEntry(ZipArchiveEntry("pic_2.webp"))
            zos.write(img2)
            zos.closeArchiveEntry()
        }

        val splitFiles = dir.listFiles()!!.toList()
        assertTrue("Expected .z01 + .zip segments, got ${splitFiles.map { it.name }}", splitFiles.size >= 2)

        val resolved = SplitVolumeHelper.resolveSelection(splitFiles) { it.name }
        assertEquals(SplitKind.ZIP_SPLIT, resolved.kind)

        ArchiveRepository.openLocalFiles(
            files = resolved.orderedItems,
            baseName = resolved.displayName,
            displayName = resolved.displayName,
            kind = resolved.kind
        ).use { reader ->
            val images = reader.listImages()
            assertEquals(2, images.size)
            assertArrayEquals(img1, reader.readEntryBytes(images.first { it.name == "pic_1.jpg" }))
            assertArrayEquals(img2, reader.readEntryBytes(images.first { it.name == "pic_2.webp" }))
        }
    }

    @Test
    fun readsNumericSplit7zEndToEnd() {
        val rng = Random(2002L)
        val img1 = ByteArray(16_000).also { rng.nextBytes(it) }
        val img2 = ByteArray(14_000).also { rng.nextBytes(it) }

        val full7z = tempFolder.newFile("origin.7z")
        SevenZOutputFile(full7z).use { sz ->
            val e1 = SevenZArchiveEntry().apply { name = "01.jpg" }
            sz.putArchiveEntry(e1)
            sz.write(img1)
            sz.closeArchiveEntry()

            val e2 = SevenZArchiveEntry().apply { name = "02.png" }
            sz.putArchiveEntry(e2)
            sz.write(img2)
            sz.closeArchiveEntry()
        }

        val parts = splitFileBySize(full7z, "comic.7z", chunkSize = 8_000)
        assertTrue("Expected >= 3 split parts for 7z, got ${parts.size}", parts.size >= 3)

        val resolved = SplitVolumeHelper.resolveSelection(parts.reversed()) { it.name }
        ArchiveRepository.openLocalFiles(
            files = resolved.orderedItems,
            baseName = resolved.displayName,
            displayName = resolved.displayName,
            kind = resolved.kind
        ).use { reader ->
            val images = reader.listImages()
            assertEquals(2, images.size)
            assertArrayEquals(img1, reader.readEntryBytes(images.first { it.name == "01.jpg" }))
            assertArrayEquals(img2, reader.readEntryBytes(images.first { it.name == "02.png" }))
        }
    }

    @Test
    fun tarIndexesLocalAndDirectStreamsAndKeepsDuplicateNamesDistinct() {
        val file = tempFolder.newFile("photos.tar")
        val longPath = "目录/" + "a".repeat(120) + ".jpg"
        val pages = listOf("old!", "second", "last")
        TarArchiveOutputStream(file.outputStream()).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tar.setAddPaxHeadersForNonAsciiNames(true)
            listOf("same.jpg", "readme.txt", longPath, "same.jpg").forEachIndexed { i, path ->
                val bytes = listOf(pages[0], "skip", pages[1], pages[2])[i].toByteArray()
                tar.putArchiveEntry(TarArchiveEntry(path).apply { size = bytes.size.toLong() })
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
        val input = file.inputStream()
        checkNotNull(ArchiveRepository.tryOpenDirect(input, file.name, null)).use { direct ->
            ArchiveRepository.openLocalSelection(listOf(file)).use { local ->
                assertTrue(tempFolder.root.listFiles()!!.none { it.isDirectory })
                RandomAccessFile(file, "rw").use { it.seek(512); it.writeBytes("new!") }
                for (reader in listOf(direct, local)) {
                    val entries = reader.listImages()
                    assertEquals(listOf("same.jpg", longPath, "same.jpg"), entries.map { it.displayPath })
                    for (i in listOf(2, 0, 1, 2)) {
                        val expected = if (i == 0) "new!" else pages[i]
                        assertEquals(expected, reader.readEntryBytes(entries[i])!!.decodeToString())
                    }
                }
            }
        }
        assertFalse(input.channel.isOpen)
        RandomAccessFile(file, "rw").use { it.setLength(514) }
        val broken = file.inputStream()
        assertEquals(null, ArchiveRepository.tryOpenDirect(broken, file.name, null))
        assertFalse(broken.channel.isOpen)
    }

    @Test
    fun gzipTarStillExtractsAndCleansUpSingleAndSplitArchives() {
        val file = tempFolder.newFile("pages.tgz")
        val bytes = ByteArray(16000).also { Random(812).nextBytes(it) }
        TarArchiveOutputStream(GZIPOutputStream(file.outputStream())).use { tar ->
            tar.putArchiveEntry(TarArchiveEntry("001.jpg").apply { size = bytes.size.toLong() })
            tar.write(bytes)
            tar.closeArchiveEntry()
        }
        val input = file.inputStream()
        assertEquals(null, ArchiveRepository.tryOpenDirect(input, "renamed.tar", null))
        assertFalse(input.channel.isOpen)
        val parts = splitFileBySize(file, "compressed.tar.gz", 3091)
        for (files in listOf(listOf(file), parts)) {
            val parent = files.first().parentFile!!
            val before = parent.listFiles()!!.toSet()
            ArchiveRepository.openLocalSelection(files).use { reader ->
                assertArrayEquals(bytes, reader.readEntryBytes(reader.listImages().single()))
            }
            assertEquals(before, parent.listFiles()!!.toSet())
        }
    }

    @Test
    fun readsNumericSplitTarEndToEnd() {
        val img1 = ByteArray(10_000) { (it * 5).toByte() }
        val fullTar = tempFolder.newFile("origin.tar")
        TarArchiveOutputStream(FileOutputStream(fullTar)).use { tos ->
            val entry = TarArchiveEntry("folder/sample.jpg").apply { size = img1.size.toLong() }
            tos.putArchiveEntry(entry)
            tos.write(img1)
            tos.closeArchiveEntry()
        }

        val parts = splitFileBySize(fullTar, "bundle.tar", chunkSize = 400)
        assertTrue(parts.size >= 3)

        val resolved = SplitVolumeHelper.resolveSelection(parts) { it.name }
        ArchiveRepository.openLocalFiles(
            files = resolved.orderedItems,
            baseName = resolved.displayName,
            displayName = resolved.displayName,
            kind = resolved.kind
        ).use { reader ->
            val images = reader.listImages()
            assertEquals(1, images.size)
            assertTrue(parts.first().parentFile!!.listFiles()!!.none { it.isDirectory })
            assertArrayEquals(img1, reader.readEntryBytes(images[0]))
        }
    }

    private fun splitFileBySize(source: File, baseName: String, chunkSize: Int): List<File> {
        val data = source.readBytes()
        val outDir = tempFolder.newFolder("split_${baseName.replace('.', '_')}_${System.nanoTime()}")
        val parts = ArrayList<File>()
        var offset = 0
        var index = 1
        while (offset < data.size) {
            val end = (offset + chunkSize).coerceAtMost(data.size)
            val partFile = File(outDir, "$baseName.%03d".format(index))
            partFile.writeBytes(data.copyOfRange(offset, end))
            parts.add(partFile)
            offset = end
            index++
        }
        return parts
    }
}
