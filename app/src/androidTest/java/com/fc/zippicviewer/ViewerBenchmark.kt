package com.fc.zippicviewer

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import android.view.inspector.WindowInspector
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.fc.zippicviewer.archive.ArchiveRepository
import com.fc.zippicviewer.data.PrefsStore
import com.fc.zippicviewer.model.ViewMode
import com.fc.zippicviewer.ui.MainActivity
import com.fc.zippicviewer.ui.ViewerActivity
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

// Interactive, opt-in instrumentation. Only the system picker requires user input.
class ViewerBenchmark : Instrumentation() {
    private val firstFrame = CountDownLatch(1)
    private lateinit var viewer: ViewerActivity
    private lateinit var pager: ViewPager2
    private var firstMs = 0L
    private var verifyPipe = false

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        verifyPipe = arguments?.getString("verifyPipe") == "true"
        start()
    }

    override fun callActivityOnCreate(activity: Activity, icicle: Bundle?) {
        val start = SystemClock.elapsedRealtime()
        super.callActivityOnCreate(activity, icicle)
        if (activity !is ViewerActivity) return
        viewer = activity
        pager = activity.findViewById(R.id.viewPager)
        observeFrame({ pageReady(pager.currentItem) }) {
            firstMs = SystemClock.elapsedRealtime() - start
            firstFrame.countDown()
        }
    }

    override fun onStart() {
        val result = Bundle()
        val prefs = PrefsStore(targetContext)
        val originalMode = prefs.viewMode
        val status = try {
            check(Build.VERSION.SDK_INT >= 29) { "The benchmark requires Android 10 or later" }
            val before = cachedArchives()
            val main = startActivitySync(
                Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            prefs.viewMode = ViewMode.SINGLE_PAGE
            ui { main.findViewById<View>(R.id.cardOpenArchive).performClick() }
            check(firstFrame.await(180, TimeUnit.SECONDS)) { "No full image in 180 s" }
            result.putLong("first_ms", firstMs)
            val changed = cachedArchives().filter { before[it.key] != it.value }
            result.putLong("new_or_touched_cache_bytes", changed.values.sumOf { it.first })

            val (start, count) = ui { pager.currentItem to checkNotNull(pager.adapter).itemCount }
            check(count >= 64) { "Choose a test archive with at least 64 pages" }
            result.putInt("page_count", count)
            result.putInt("start_page", start + 1)
            val direction = if (start < count / 2) 1 else -1
            val turns = (1..8).map { turn ->
                val index = start + turn * direction
                measureFrame({ pageReady(index) }) { pager.setCurrentItem(index, false) }
            }
            result.putString("turns_ms", turns.joinToString(","))
            val target = if (direction > 0) count - 1 else 0
            for (i in 1..6) {
                ui { pager.setCurrentItem(i * count / 8, false) }
                SystemClock.sleep(16)
            }
            result.putLong("jump_ms", measureFrame({ pageReady(target) }) {
                pager.setCurrentItem(target, false)
            })

            ui { viewer.findViewById<View>(R.id.btnViewMode).performClick() }
            waitForIdleSync()
            val gridOption = ui {
                WindowInspector.getGlobalWindowViews().firstNotNullOf { it.findViewById<View>(R.id.optWaterfallGrid) }
            }
            val grid = ui { viewer.findViewById<RecyclerView>(R.id.rvWaterfall) }
            result.putLong("grid_ms", measureFrame({
                val card = grid.findViewHolderForAdapterPosition(target)?.itemView
                card != null && imageReady(card, R.id.ivWaterfall, R.id.wfProgress)
            }) { gridOption.performClick() })
            val peak = File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("VmHWM:") }?.substringAfter(':')?.trim()
            }
            result.putString("process_peak_rss", peak ?: "unavailable")
            if (verifyPipe) verifyPipeFallback(count, result)
            Activity.RESULT_OK
        } catch (failure: Exception) {
            result.putString("error", failure.message ?: failure.javaClass.simpleName)
            Activity.RESULT_CANCELED
        } finally {
            prefs.viewMode = originalMode
        }
        finish(status, result)
    }

    // Run after measuring RSS. Replay the selected local CBZ through an Android
    // pipe so this check doesn't depend on a particular cloud storage provider.
    private fun verifyPipeFallback(count: Int, result: Bundle) {
        val uri = ui { checkNotNull(viewer.intent.data) }
        val cached = File.createTempFile("pipe-", ".cbz", targetContext.cacheDir)
        try {
            val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
            val writer = FutureTask {
                val hash = MessageDigest.getInstance("SHA-256")
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { output ->
                    val source = checkNotNull(targetContext.contentResolver.openInputStream(uri))
                    DigestInputStream(source, hash).use { it.copyTo(output, 64 * 1024) }
                }
                hash.digest()
            }
            val start = SystemClock.elapsedRealtime()
            val input = ParcelFileDescriptor.AutoCloseInputStream(readEnd)
            val channel = input.channel
            Thread(writer, "cbz-pipe-writer").start()
            val direct = ArchiveRepository.tryOpenDirect(input, cached.name, null) { stream ->
                ArchiveRepository.cacheArchive(stream, cached)
            }
            direct?.close()
            check(direct == null && !channel.isOpen) { "Pipe was not cached and closed" }
            result.putLong("pipe_copy_ms", SystemClock.elapsedRealtime() - start)
            val expected = writer.get(30, TimeUnit.SECONDS)
            val hash = MessageDigest.getInstance("SHA-256")
            DigestInputStream(cached.inputStream(), hash).use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (stream.read(buffer) >= 0) Unit
            }
            check(expected.contentEquals(hash.digest())) { "Cached CBZ differs from source" }
            ArchiveRepository.openLocalSelection(listOf(cached)).use { reader ->
                val entries = reader.listImages()
                check(entries.size == count)
                for (entry in listOf(entries.first(), entries.last())) {
                    check(reader.readEntryBytes(entry)?.isNotEmpty() == true) { "Missing cached page" }
                }
            }
            result.putLong("verified_pipe_bytes", cached.length())
        } finally {
            cached.delete()
        }
    }

    private fun cachedArchives() = File(targetContext.cacheDir, "archives").listFiles().orEmpty()
        .filter { it.isFile }.associate { it.name to (it.length() to it.lastModified()) }

    private fun pageReady(index: Int): Boolean {
        if (!pager.isShown || pager.currentItem != index) return false
        val list = pager.getChildAt(0) as RecyclerView
        val page = list.findViewHolderForAdapterPosition(index)?.itemView ?: return false
        return imageReady(page, R.id.zoomableImage, R.id.pageProgress)
    }

    private fun imageReady(item: View, imageId: Int, progressId: Int): Boolean {
        val image = item.findViewById<ImageView>(imageId)
        return image.isShown && image.getGlobalVisibleRect(Rect()) &&
            image.drawable is BitmapDrawable && item.findViewById<View>(progressId).visibility == View.GONE
    }

    private fun measureFrame(ready: () -> Boolean, action: () -> Unit): Long {
        val frame = CountDownLatch(1)
        var elapsed = 0L
        ui {
            val start = SystemClock.elapsedRealtime()
            observeFrame(ready) {
                elapsed = SystemClock.elapsedRealtime() - start
                frame.countDown()
            }
            action()
        }
        check(frame.await(30, TimeUnit.SECONDS)) { "Image did not become visible in 30 s" }
        return elapsed
    }

    // Stop at pre-draw with a full bitmap bound, excluding placeholders and thumbnail previews.
    private fun observeFrame(ready: () -> Boolean, done: () -> Unit) {
        val root = viewer.window.decorView
        root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (ready()) {
                    root.viewTreeObserver.removeOnPreDrawListener(this)
                    done()
                }
                return true
            }
        })
    }

    private fun <T> ui(block: () -> T): T {
        val task = FutureTask(block)
        runOnMainSync(task)
        return task.get()
    }
}
