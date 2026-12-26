package com.fc.zippicviewer.archive

import com.fc.zippicviewer.model.ImageEntry
import com.fc.zippicviewer.model.SortType
import com.fc.zippicviewer.model.ViewMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
