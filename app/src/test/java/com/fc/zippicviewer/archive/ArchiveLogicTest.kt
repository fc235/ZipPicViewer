package com.fc.zippicviewer.archive

import com.fc.zippicviewer.image.sampleForMaxDimension
import com.fc.zippicviewer.image.withDecodeSlot
import com.fc.zippicviewer.model.ImageEntry
import com.fc.zippicviewer.model.SortType
import com.fc.zippicviewer.model.ViewMode
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

class ArchiveLogicTest {

    @Test
    fun naturalSortOrdersNumbersIntuitively() {
        val entries = listOf(
            entry("page10.jpg", 300L),
            entry("page2.jpg", 100L),
            entry("page1.jpg", 200L),
            entry("page20.jpg", 400L)
        )

        val asc = ImageEntrySorter.sort(entries, SortType.NAME_ASC).map { it.name }
        assertEquals(listOf("page1.jpg", "page2.jpg", "page10.jpg", "page20.jpg"), asc)

        val desc = ImageEntrySorter.sort(entries, SortType.NAME_DESC).map { it.name }
        assertEquals(listOf("page20.jpg", "page10.jpg", "page2.jpg", "page1.jpg"), desc)
    }

    @Test
    fun timeSortOrdersByLastModifiedWithNameTieBreaker() {
        val entries = listOf(
            entry("b.jpg", 1000L),
            entry("a.jpg", 1000L),
            entry("c.jpg", 500L),
            entry("d.jpg", 2000L)
        )

        val asc = ImageEntrySorter.sort(entries, SortType.TIME_ASC).map { it.name }
        assertEquals(listOf("c.jpg", "a.jpg", "b.jpg", "d.jpg"), asc)

        val desc = ImageEntrySorter.sort(entries, SortType.TIME_DESC).map { it.name }
        assertEquals(listOf("d.jpg", "a.jpg", "b.jpg", "c.jpg"), desc)
    }

    @Test
    fun imageFileFilterSkipsMacOsMetadataAndNonImages() {
        assertTrue(ImageFileFilter.isSupportedImage("chapter1/001.jpg"))
        assertTrue(ImageFileFilter.isSupportedImage("photos/IMG_01.WEBP"))
        assertFalse(ImageFileFilter.isSupportedImage("__MACOSX/chapter1/._001.jpg"))
        assertFalse(ImageFileFilter.isSupportedImage("chapter1/.DS_Store"))
        assertFalse(ImageFileFilter.isSupportedImage("readme.txt"))
        assertFalse(ImageFileFilter.isSupportedImage("chapter1/"))
    }

    @Test
    fun viewModePrefRoundTripsSafely() {
        assertEquals(ViewMode.SINGLE_PAGE, ViewMode.fromPref(null))
        assertEquals(ViewMode.SINGLE_PAGE, ViewMode.fromPref("unknown"))
        assertEquals(ViewMode.WATERFALL_GRID, ViewMode.fromPref(ViewMode.WATERFALL_GRID.prefValue))
        assertEquals(ViewMode.WATERFALL_VERTICAL, ViewMode.fromPref(ViewMode.WATERFALL_VERTICAL.prefValue))
    }

    @Test
    fun seekableZipReadsDistantPagesAndReleasesTheStream() {
        val file = File.createTempFile("pages", ".cbz")
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                repeat(2_000) { index ->
                    zip.putNextEntry(ZipEntry("目录/$index.jpg"))
                    zip.write(index.toString().toByteArray())
                    zip.closeEntry()
                }
            }
            val input = file.inputStream()
            val direct = checkNotNull(ArchiveRepository.tryOpenDirect(input, file.name, null))
            direct.use { reader ->
                val images = reader.listImages()
                assertEquals(2_000, images.size)
                for (index in listOf(1999, 0, 865, 0)) {
                    assertEquals("目录/$index.jpg", images[index].displayPath)
                    assertEquals(index.toString(), reader.readEntryBytes(images[index])!!.decodeToString())
                }
            }
            assertFalse(input.channel.isOpen)
            file.writeText("not an archive")
            val invalid = file.inputStream()
            assertEquals(null, ArchiveRepository.tryOpenDirect(invalid, file.name, null))
            assertFalse(invalid.channel.isOpen)
        } finally {
            file.delete()
        }
    }

    @Test
    fun nonSeekablePipeCopiesOnceFromByteZeroAndClosesAfterCaching() {
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            zip.putNextEntry(ZipEntry("001.jpg"))
            zip.write("page".toByteArray())
            zip.closeEntry()
        }
        val pipe = PipedInputStream(archive.size() + 1)
        PipedOutputStream(pipe).use { archive.writeTo(it) }
        val dir = createTempDirectory("one-shot").toFile()
        try {
            val target = File(dir, "album.cbz")
            val direct = ArchiveRepository.tryOpenDirect(pipe, target.name, null) { input ->
                ArchiveRepository.cacheArchive(input, target)
            }
            assertEquals(null, direct)
            assertThrows(IOException::class.java) { pipe.read() }
            assertArrayEquals(archive.toByteArray(), target.readBytes())
            ArchiveRepository.openLocalSelection(listOf(target)).use { reader ->
                assertEquals("page", reader.readEntryBytes(reader.listImages().single())!!.decodeToString())
            }
            assertEquals(listOf(target), dir.listFiles()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pipeWithReportedSizeButNoCursorReplaysTheProbeBeforeCaching() {
        val dir = createTempDirectory("pipe-probe").toFile()
        try {
            val bytes = ByteArrayOutputStream().apply {
                ZipOutputStream(this).use { zip ->
                    zip.putNextEntry(ZipEntry("image.jpg"))
                    zip.write("page".toByteArray())
                    zip.closeEntry()
                }
            }.toByteArray()
            // Some pipe descriptors report available bytes as size and accept seek(0),
            // but consuming the stream never advances the channel's file position.
            val descriptor = File(dir, "descriptor").apply { writeBytes(bytes) }
            val pipe = object : FileInputStream(descriptor) {
                val data = ByteArrayInputStream(bytes)
                override fun read() = data.read()
                override fun read(b: ByteArray) = data.read(b)
                override fun read(b: ByteArray, off: Int, len: Int) = data.read(b, off, len)
            }
            val target = File(dir, "pages.cbz")
            val direct = ArchiveRepository.tryOpenDirect(pipe, target.name, null) { input ->
                ArchiveRepository.cacheArchive(input, target)
            }
            direct?.close()
            assertEquals(null, direct)
            assertFalse(pipe.channel.isOpen)
            assertArrayEquals(bytes, target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun interruptedPipeClosesAndDoesNotPublishAPartialArchive() {
        val pipe = object : InputStream() {
            var closed = false
            private var remaining = 10
            override fun read(): Int = if (remaining-- > 0) 42 else throw IOException("interrupted")
            override fun close() { closed = true }
        }
        val dir = createTempDirectory("interrupted").toFile()
        try {
            val target = File(dir, "album.cbz")
            assertThrows(IOException::class.java) {
                ArchiveRepository.tryOpenDirect(pipe, target.name, null) { input ->
                    ArchiveRepository.cacheArchive(input, target)
                }
            }
            assertTrue(pipe.closed)
            assertTrue(dir.listFiles()!!.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun queuedThumbnailDoesNotBlockTheVisiblePage() = runBlocking {
        val lock = Mutex()
        val thumbnails = Semaphore(1, acquiredPermits = 1)
        val pages = Semaphore(1)
        val order = mutableListOf<String>()
        // Start both requests synchronously up to the first suspension.
        val thumb = launch(start = CoroutineStart.UNDISPATCHED) {
            withDecodeSlot(thumbnails, lock) { order.add("thumbnail") }
        }
        val page = launch(start = CoroutineStart.UNDISPATCHED) {
            withDecodeSlot(pages, lock) { order.add("page") }
        }
        thumbnails.release()
        page.join()
        thumb.join()
        assertEquals(listOf("page", "thumbnail"), order)
    }

    @Test
    fun documentZipBatchesDirectoryReadsAcrossWindowsAndShortReads() {
        val file = File.createTempFile("index", ".cbz")
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.setComment("x".repeat(4096))
                repeat(2000) { index ->
                    zip.putNextEntry(ZipEntry("pages/$index.jpg"))
                    zip.write(index.toString().toByteArray())
                    zip.closeEntry()
                }
            }
            file.inputStream().use { input ->
                val channel = CountingChannel(input.channel, maxRead = 4096)
                ZipArchiveReader.openDocumentZip(channel).use { zip ->
                    assertTrue("Index required ${channel.reads} reads", channel.reads < 100)
                    for (index in listOf(1999, 0, 865, 0)) {
                        val entry = zip.getEntry("pages/$index.jpg")
                        assertEquals(index.toString(), zip.getInputStream(entry).use { it.readBytes().decodeToString() })
                    }
                }
                assertFalse(channel.isOpen)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun storedZipPageUsesBulkReadsAndPreservesBytes() {
        val file = File.createTempFile("stored", ".cbz")
        try {
            val data = ByteArray(512 * 1024) { it.toByte() }
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("page.jpg").apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                })
                zip.write(data)
                zip.closeEntry()
            }
            file.inputStream().use { input ->
                val channel = CountingChannel(input.channel)
                ZipArchiveReader(channel, file.name).use { reader ->
                    val page = reader.listImages().single()
                    channel.reads = 0
                    assertArrayEquals(data, reader.readEntryBytes(page))
                    assertTrue("512 KiB page required ${channel.reads} reads", channel.reads <= 8)
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun sampleBeforeDecodePreservesDetailAndBoundsTallPages() {
        assertEquals(1, sampleForMaxDimension(120, 200, 240))
        assertEquals(1, sampleForMaxDimension(1920, 1080, 1200))
        assertEquals(8, sampleForMaxDimension(1920, 1080, 240))
        assertEquals(16, sampleForMaxDimension(600, 64000, 3840))
        assertEquals(16, sampleForMaxDimension(64000, 600, 3840))
    }

    private class CountingChannel(
        private val source: SeekableByteChannel,
        private val maxRead: Int = Int.MAX_VALUE
    ) : SeekableByteChannel by source {
        var reads = 0
        override fun position(newPosition: Long): SeekableByteChannel {
            source.position(newPosition)
            return this
        }

        override fun read(dst: ByteBuffer): Int {
            reads++
            val limit = dst.limit()
            if (dst.remaining() > maxRead) dst.limit(dst.position() + maxRead)
            return try {
                source.read(dst)
            } finally {
                dst.limit(limit)
            }
        }
    }

    private fun entry(name: String, time: Long): ImageEntry {
        return ImageEntry(
            id = name,
            displayPath = name,
            name = name,
            folder = "",
            size = 1024L,
            lastModified = time,
            archiveIndex = 0
        )
    }
}
