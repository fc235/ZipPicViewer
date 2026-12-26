package com.fc.zippicviewer.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.viewpager2.widget.ViewPager2
import com.fc.zippicviewer.R
import com.fc.zippicviewer.archive.ArchivePasswordRequiredException
import com.fc.zippicviewer.archive.ArchiveReader
import com.fc.zippicviewer.archive.ArchiveRepository
import com.fc.zippicviewer.archive.ImageEntrySorter
import com.fc.zippicviewer.archive.IncompleteSplitArchiveException
import com.fc.zippicviewer.archive.SmartEpisodeDetector
import com.fc.zippicviewer.data.PrefsStore
import com.fc.zippicviewer.data.PrivateSpaceSession
import com.fc.zippicviewer.databinding.ActivityViewerBinding
import com.fc.zippicviewer.databinding.DialogEpisodesBinding
import com.fc.zippicviewer.databinding.DialogPasswordInputBinding
import com.fc.zippicviewer.databinding.DialogSortOptionsBinding
import com.fc.zippicviewer.databinding.DialogViewModeBinding
import com.fc.zippicviewer.image.ArchiveImageLoader
import com.fc.zippicviewer.model.EpisodeDetectionResult
import com.fc.zippicviewer.model.EpisodeRule
import com.fc.zippicviewer.model.ImageEntry
import com.fc.zippicviewer.model.RecentArchive
import com.fc.zippicviewer.model.SortType
import com.fc.zippicviewer.model.ViewMode
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityViewerBinding
    private lateinit var prefsStore: PrefsStore
    private lateinit var insetsController: WindowInsetsControllerCompat

    private var archiveUris: List<Uri> = emptyList()
    private var archiveKey: String? = null
    private var isPrivateSpaceArchive: Boolean = false
    private var archiveReader: ArchiveReader? = null
    private var imageLoader: ArchiveImageLoader? = null

    private val pickSplitVolumesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        PrivateSpaceSession.isPickingSystemFiles = false
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            archiveUris = uris
            archiveKey = buildArchiveKey(uris)
            loadArchiveVolumes(uris)
        }
    }

    private val appendArchivesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { newUris: List<Uri> ->
        PrivateSpaceSession.isPickingSystemFiles = false
        if (newUris.isEmpty()) return@registerForActivityResult
        newUris.forEach { uri ->
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val existingSet = archiveUris.map { it.toString() }.toSet()
        val added = newUris.filterNot { it.toString() in existingSet }
        if (added.isEmpty()) {
            showHintToast("所选压缩包已在当前合集中")
            return@registerForActivityResult
        }
        val currentImageName = sortedEntries.getOrNull(currentIndex)?.name
        val combined = archiveUris + added
        archiveUris = combined
        archiveKey = buildArchiveKey(combined)
        showHintToast(getString(R.string.append_archives_added, added.size))
        loadArchiveVolumes(combined, preferredAnchorName = currentImageName)
    }

    private var rawEntries: List<ImageEntry> = emptyList()
    private var allSortedEntries: List<ImageEntry> = emptyList()
    private var sortedEntries: List<ImageEntry> = emptyList()
    private var currentSortType: SortType = SortType.NAME_ASC
    private var currentViewMode: ViewMode = ViewMode.SINGLE_PAGE
    private var currentIndex: Int = 0

    private var episodeRule: EpisodeRule = EpisodeRule.AUTO
    private var episodeResult: EpisodeDetectionResult =
        EpisodeDetectionResult(emptyList(), "", EpisodeRule.AUTO)
    private var activeEpisodeIndex: Int? = null

    private var pageAdapter: ImagePageAdapter? = null
    private var waterfallAdapter: WaterfallAdapter? = null
    private var thumbAdapter: ThumbnailAdapter? = null
    private var thumbLayoutManager: LinearLayoutManager? = null
    private var pendingThumbnailScroll: Runnable? = null

    private var isMenuVisible: Boolean = true
    private var isUserSeeking: Boolean = false
    private var volumePagingEnabled: Boolean = true
    private var isProgrammaticScroll: Boolean = false

    private var topSystemBarInset: Int = 0
    private var bottomSystemBarInset: Int = 0

    private var maxDecodeW: Int = 2048
    private var maxDecodeH: Int = 2048
    private var lastToastTime: Long = 0L

    private val metaDateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefsStore = PrefsStore(this)
        currentSortType = prefsStore.sortType
        currentViewMode = prefsStore.viewMode
        volumePagingEnabled = prefsStore.volumeKeyPagingEnabled

        val dm = resources.displayMetrics
        maxDecodeW = (dm.widthPixels * 1.5f).toInt().coerceIn(1080, 2880)
        maxDecodeH = (dm.heightPixels * 1.5f).toInt().coerceIn(1080, 2880)

        setupWindowInsets()
        setupControls()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        pendingThumbnailScroll?.let { binding.rvThumbnails.removeCallbacks(it) }
        super.onDestroy()
        saveCurrentProgress()
        imageLoader?.clear()
        archiveReader?.close()
    }

    override fun onPause() {
        super.onPause()
        saveCurrentProgress()
    }

    private fun setupWindowInsets() {
        insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        val margin = (10 * resources.displayMetrics.density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(binding.viewerRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topSystemBarInset = bars.top
            bottomSystemBarInset = bars.bottom
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.topMenu.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                setMargins(margin + safe.left, margin + safe.top, margin + safe.right, 0)
            }
            binding.bottomMenu.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                setMargins(margin + safe.left, 0, margin + safe.right, margin + safe.bottom)
            }
            applyWaterfallPadding()
            insets
        }
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { finish() }
        binding.btnErrorBack.setOnClickListener { finish() }
        binding.btnEnterPassword.setOnClickListener {
            showPasswordPrompt(isWrongPassword = false, reason = getString(R.string.password_required_hint))
        }
        binding.btnPickSplitVolumes.setOnClickListener {
            PrivateSpaceSession.isPickingSystemFiles = true
            pickSplitVolumesLauncher.launch(arrayOf("*/*"))
        }
        binding.btnSort.setOnClickListener { showSortDialog() }
        binding.btnEpisodes.setOnClickListener { showEpisodesDialog() }
        binding.btnViewMode.setOnClickListener { showViewModeDialog() }

        binding.btnPrevEpisode.setOnClickListener { switchEpisodeByDelta(-1, startAtEnd = false) }
        binding.btnNextEpisode.setOnClickListener { switchEpisodeByDelta(1, startAtEnd = false) }
        binding.tvCurrentEpisodeChip.setOnClickListener { showEpisodesDialog() }
        binding.btnExitEpisodeFilter.setOnClickListener { exitEpisodeFilter(keepCurrentImage = true) }

        updateViewModeIcon()
        updateVolumeToggleIcon()
        binding.btnVolumeToggle.setOnClickListener {
            volumePagingEnabled = !volumePagingEnabled
            prefsStore.volumeKeyPagingEnabled = volumePagingEnabled
            updateVolumeToggleIcon()
            showHintToast(
                getString(
                    if (volumePagingEnabled) R.string.volume_key_on else R.string.volume_key_off
                )
            )
        }

        thumbLayoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvThumbnails.layoutManager = thumbLayoutManager
        binding.rvThumbnails.itemAnimator = null

        binding.viewPager.offscreenPageLimit = 1
        binding.viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                super.onPageSelected(position)
                // Programmatic jumps update the controls and start loading the page themselves.
                if (position != currentIndex && currentViewMode == ViewMode.SINGLE_PAGE && position in sortedEntries.indices) {
                    currentIndex = position
                    onCurrentPageUpdated(scrollThumbs = true)
                }
            }
        })

        binding.rvWaterfall.itemAnimator = null
        binding.rvWaterfall.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            private var accumulatedDy = 0

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                super.onScrollStateChanged(recyclerView, newState)
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    isProgrammaticScroll = false
                    accumulatedDy = 0
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                super.onScrolled(recyclerView, dx, dy)
                if (currentViewMode == ViewMode.SINGLE_PAGE || sortedEntries.isEmpty()) return

                // Sync current index with first visible item in waterfall
                val firstVisible = findFirstVisibleWaterfallIndex()
                if (firstVisible in sortedEntries.indices && firstVisible != currentIndex && !isProgrammaticScroll) {
                    currentIndex = firstVisible
                    onCurrentPageUpdated(scrollThumbs = true)
                }

                // In 2-column waterfall grid, auto-hide menus when scrolling down and reveal when scrolling up
                if (currentViewMode == ViewMode.WATERFALL_GRID && !isProgrammaticScroll && dy != 0) {
                    if ((dy > 0 && accumulatedDy < 0) || (dy < 0 && accumulatedDy > 0)) {
                        accumulatedDy = 0
                    }
                    accumulatedDy += dy
                    val threshold = (48 * resources.displayMetrics.density).toInt()
                    if (accumulatedDy > threshold && isMenuVisible) {
                        setMenusVisible(visible = false, animate = true)
                        accumulatedDy = 0
                    } else if (accumulatedDy < -threshold && !isMenuVisible) {
                        setMenusVisible(visible = true, animate = true)
                        accumulatedDy = 0
                    }
                }
            }
        })

        binding.seekBarPage.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || sortedEntries.isEmpty()) return
                val target = progress.coerceIn(0, sortedEntries.lastIndex)
                if (target != currentIndex) {
                    currentIndex = target
                    if (currentViewMode == ViewMode.SINGLE_PAGE) {
                        binding.viewPager.setCurrentItem(target, false)
                    } else {
                        scrollWaterfallTo(target)
                    }
                    onCurrentPageUpdated(scrollThumbs = true)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                if (currentIndex in sortedEntries.indices) {
                    centerThumbnailAt(currentIndex, smooth = true)
                }
            }
        })
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val extraUris = intent?.getStringArrayListExtra(EXTRA_VOLUME_URIS)
            ?.mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
            .orEmpty()
        val uris = when {
            extraUris.isNotEmpty() -> extraUris
            intent?.data != null -> listOf(intent.data!!)
            else -> emptyList()
        }
        if (uris.isEmpty()) {
            showError("未收到有效的压缩包文件", showSplitPicker = false)
            return
        }
        archiveUris = uris
        archiveKey = buildArchiveKey(uris)
        val key = archiveKey.orEmpty()
        isPrivateSpaceArchive = (intent?.getBooleanExtra(EXTRA_PRIVATE_SPACE, false) == true) ||
            prefsStore.isInPrivateSpace(key)
        loadArchiveVolumes(uris)
    }

    private fun loadArchiveVolumes(
        uris: List<Uri>,
        explicitPassword: String? = null,
        rememberPassword: Boolean = false,
        saveToPasswordBook: Boolean = false,
        preferredAnchorName: String? = null
    ) {
        imageLoader?.clear()
        archiveReader?.close()
        archiveReader = null
        imageLoader = null

        binding.loadingOverlay.visibility = View.VISIBLE
        binding.errorOverlay.visibility = View.GONE
        binding.btnEnterPassword.visibility = View.GONE
        binding.btnPickSplitVolumes.visibility = View.GONE
        binding.viewPager.visibility = View.INVISIBLE
        binding.rvWaterfall.visibility = View.GONE

        val key = archiveKey ?: buildArchiveKey(uris)
        val savedPassword = if (explicitPassword == null) prefsStore.getSavedPassword(key) else null
        val passwordBook = if (explicitPassword == null) prefsStore.getPasswordBook() else emptyList()
        val triedSavedPassword = explicitPassword == null && savedPassword != null

        val openingSort = currentSortType
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val openRes = ArchiveRepository.openArchiveVolumesAuto(
                        context = this@ViewerActivity,
                        uris = uris,
                        explicitPassword = explicitPassword,
                        savedPassword = savedPassword,
                        passwordBook = passwordBook
                    )
                    try {
                        val sorted = ImageEntrySorter.sort(openRes.reader.listImages(), openingSort)
                        Triple(openRes, sorted, SmartEpisodeDetector.detect(sorted, EpisodeRule.AUTO))
                    } catch (e: Throwable) {
                        openRes.reader.close()
                        throw e
                    }
                }
            }

            binding.loadingOverlay.visibility = View.GONE

            result.onFailure { err ->
                when (err) {
                    is ArchivePasswordRequiredException -> {
                        if (triedSavedPassword) {
                            prefsStore.clearSavedPassword(key)
                        }
                        showPasswordPrompt(
                            isWrongPassword = err.isWrongPassword && !triedSavedPassword,
                            reason = err.message ?: getString(R.string.password_required_hint)
                        )
                    }

                    is IncompleteSplitArchiveException -> {
                        showError(
                            message = err.message ?: "分卷压缩包不完整，请将同一组全部分卷一并选中",
                            showSplitPicker = true
                        )
                    }

                    else -> {
                        showError(
                            message = getString(R.string.open_failed, err.message ?: err.javaClass.simpleName),
                            showSplitPicker = false
                        )
                    }
                }
            }.onSuccess { (openRes, sorted, episodes) ->
                val reader = openRes.reader
                if (rememberPassword && !explicitPassword.isNullOrEmpty()) {
                    prefsStore.savePassword(key, explicitPassword)
                }
                if (saveToPasswordBook && !explicitPassword.isNullOrEmpty()) {
                    prefsStore.addPasswordsToBook(listOf(explicitPassword))
                }
                if (openRes.matchedFromPasswordBook && !openRes.matchedPassword.isNullOrEmpty()) {
                    prefsStore.savePassword(key, openRes.matchedPassword)
                    showHintToast(getString(R.string.password_auto_unlocked))
                }

                if (sorted.isEmpty()) {
                    reader.close()
                    showError(getString(R.string.empty_archive), showSplitPicker = false)
                    return@onSuccess
                }

                archiveReader = reader
                rawEntries = reader.listImages()
                allSortedEntries = sorted
                episodeRule = EpisodeRule.AUTO
                episodeResult = episodes
                activeEpisodeIndex = null
                sortedEntries = allSortedEntries

                val loader = ArchiveImageLoader(reader)
                imageLoader = loader

                val anchorIdx = if (preferredAnchorName != null) {
                    sortedEntries.indexOfFirst { it.name == preferredAnchorName }
                } else {
                    -1
                }
                val savedPage = if (anchorIdx >= 0) {
                    anchorIdx
                } else {
                    prefsStore.getLastPage(key, isPrivateSpace = isPrivateSpaceArchive)
                        .coerceIn(0, sortedEntries.lastIndex)
                }
                currentIndex = savedPage

                prefsStore.upsertRecentArchive(
                    RecentArchive(
                        uriString = key,
                        volumeUriStrings = uris.map { it.toString() },
                        displayName = reader.archiveName,
                        lastOpened = System.currentTimeMillis(),
                        imageCount = allSortedEntries.size,
                        lastPage = currentIndex
                    ),
                    isPrivateSpace = isPrivateSpaceArchive
                )

                bindAdapters(loader, reader.archiveName)
            }
        }
    }

    private fun showPasswordPrompt(isWrongPassword: Boolean, reason: String) {
        if (isFinishing || isDestroyed) return
        val dlgBinding = DialogPasswordInputBinding.inflate(layoutInflater)
        dlgBinding.tvPasswordMessage.text = if (isWrongPassword) {
            getString(R.string.password_wrong_hint)
        } else {
            reason
        }
        if (isWrongPassword) {
            dlgBinding.tilPassword.error = getString(R.string.password_wrong_hint)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.password_dialog_title)
            .setView(dlgBinding.root)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ ->
                showError(
                    message = getString(R.string.password_required_hint),
                    showSplitPicker = false,
                    showPasswordButton = true
                )
            }
            .setPositiveButton(R.string.confirm, null)
            .create()

        fun submitPassword() {
            val pwd = dlgBinding.etPassword.text?.toString().orEmpty()
            if (pwd.isEmpty()) {
                dlgBinding.tilPassword.error = getString(R.string.password_empty_error)
                return
            }
            dlgBinding.tilPassword.error = null
            val remember = dlgBinding.cbRememberPassword.isChecked
            val saveToBook = dlgBinding.cbSaveToBook.isChecked
            dialog.dismiss()
            if (archiveUris.isNotEmpty()) {
                loadArchiveVolumes(
                    uris = archiveUris,
                    explicitPassword = pwd,
                    rememberPassword = remember,
                    saveToPasswordBook = saveToBook
                )
            }
        }

        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                submitPassword()
            }
            dlgBinding.etPassword.requestFocus()
        }

        dlgBinding.etPassword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitPassword()
                true
            } else {
                false
            }
        }

        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    private fun bindAdapters(loader: ArchiveImageLoader, archiveName: String) {
        binding.tvArchiveSubTitle.text = archiveName

        pageAdapter = ImagePageAdapter(
            scope = lifecycleScope,
            imageLoader = loader,
            maxWidth = maxDecodeW,
            maxHeight = maxDecodeH,
            onSingleTap = { toggleMenus() }
        ).also {
            it.submitList(sortedEntries)
            binding.viewPager.adapter = it
        }

        thumbAdapter = ThumbnailAdapter(
            scope = lifecycleScope,
            imageLoader = loader,
            onThumbClick = { targetPos ->
                jumpToPage(targetPos, smoothPager = false)
            }
        ).also {
            it.submitList(sortedEntries, currentIndex)
            binding.rvThumbnails.adapter = it
        }

        binding.seekBarPage.max = (sortedEntries.size - 1).coerceAtLeast(0)
        applyViewMode(currentViewMode, persist = false, showToast = false)
        setMenusVisible(visible = true, animate = false)
    }

    private fun applyViewMode(mode: ViewMode, persist: Boolean, showToast: Boolean) {
        currentViewMode = mode
        if (persist) {
            prefsStore.viewMode = mode
        }
        updateViewModeIcon()

        val loader = imageLoader
        if (loader == null || sortedEntries.isEmpty()) return

        when (mode) {
            ViewMode.SINGLE_PAGE -> {
                binding.rvWaterfall.visibility = View.GONE
                binding.viewPager.visibility = View.VISIBLE
                binding.viewPager.setCurrentItem(currentIndex, false)
            }

            ViewMode.WATERFALL_GRID -> {
                binding.viewPager.visibility = View.GONE
                binding.rvWaterfall.visibility = View.VISIBLE
                val lm = StaggeredGridLayoutManager(2, StaggeredGridLayoutManager.VERTICAL).apply {
                    gapStrategy = StaggeredGridLayoutManager.GAP_HANDLING_NONE
                }
                binding.rvWaterfall.layoutManager = lm
                applyWaterfallPadding()

                val screenW = resources.displayMetrics.widthPixels
                val colW = ((screenW - (24 * resources.displayMetrics.density)) / 2f).toInt().coerceAtLeast(240)
                waterfallAdapter = WaterfallAdapter(
                    scope = lifecycleScope,
                    imageLoader = loader,
                    isGridMode = true,
                    itemWidthPx = colW,
                    maxDecodeW = maxDecodeW,
                    maxDecodeH = maxDecodeH,
                    onItemClick = { pos ->
                        currentIndex = pos
                        applyViewMode(ViewMode.SINGLE_PAGE, persist = true, showToast = false)
                    },
                    onItemLongClick = { toggleMenus() }
                ).also {
                    it.submitList(sortedEntries, currentIndex)
                    binding.rvWaterfall.adapter = it
                }
                scrollWaterfallTo(currentIndex)
            }

            ViewMode.WATERFALL_VERTICAL -> {
                binding.viewPager.visibility = View.GONE
                binding.rvWaterfall.visibility = View.VISIBLE
                val lm = LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false)
                binding.rvWaterfall.layoutManager = lm
                applyWaterfallPadding()

                val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(480)
                waterfallAdapter = WaterfallAdapter(
                    scope = lifecycleScope,
                    imageLoader = loader,
                    isGridMode = false,
                    itemWidthPx = screenW,
                    maxDecodeW = maxDecodeW,
                    maxDecodeH = maxDecodeH,
                    onItemClick = { toggleMenus() }
                ).also {
                    it.submitList(sortedEntries, currentIndex)
                    binding.rvWaterfall.adapter = it
                }
                scrollWaterfallTo(currentIndex)
            }
        }

        onCurrentPageUpdated(scrollThumbs = true)
        if (showToast) {
            showHintToast("已切换：${viewModeLabel(mode)}")
        }
    }

    private fun applyWaterfallPadding() {
        val density = resources.displayMetrics.density
        when (currentViewMode) {
            ViewMode.WATERFALL_GRID -> {
                val side = (4 * density).toInt()
                val top = topSystemBarInset + (66 * density).toInt()
                val bottom = bottomSystemBarInset + (160 * density).toInt()
                binding.rvWaterfall.setPadding(side, top, side, bottom)
            }

            ViewMode.WATERFALL_VERTICAL -> {
                val top = topSystemBarInset
                val bottom = bottomSystemBarInset + (40 * density).toInt()
                binding.rvWaterfall.setPadding(0, top, 0, bottom)
            }

            ViewMode.SINGLE_PAGE -> Unit
        }
    }

    private fun scrollWaterfallTo(position: Int) {
        if (position !in sortedEntries.indices) return
        isProgrammaticScroll = true
        binding.rvWaterfall.stopScroll()
        when (val lm = binding.rvWaterfall.layoutManager) {
            is StaggeredGridLayoutManager -> lm.scrollToPositionWithOffset(position, 0)
            is LinearLayoutManager -> lm.scrollToPositionWithOffset(position, 0)
            else -> binding.rvWaterfall.scrollToPosition(position)
        }
        binding.rvWaterfall.post { isProgrammaticScroll = false }
    }

    private fun findFirstVisibleWaterfallIndex(): Int {
        return when (val lm = binding.rvWaterfall.layoutManager) {
            is StaggeredGridLayoutManager -> {
                val arr = lm.findFirstVisibleItemPositions(null)
                arr.filter { it >= 0 }.minOrNull() ?: RecyclerView.NO_POSITION
            }

            is LinearLayoutManager -> lm.findFirstVisibleItemPosition()
            else -> RecyclerView.NO_POSITION
        }
    }

    private fun onCurrentPageUpdated(scrollThumbs: Boolean) {
        if (sortedEntries.isEmpty() || currentIndex !in sortedEntries.indices) return
        val entry = sortedEntries[currentIndex]

        binding.tvImageTitle.text = entry.name
        binding.tvPageIndicator.text = "${currentIndex + 1} / ${sortedEntries.size}"

        val archiveTitle = archiveReader?.archiveName.orEmpty()
        val epIdx = activeEpisodeIndex ?: findEpisodeIndexForEntry(entry.id)
        val epGroup = episodeResult.groups.getOrNull(epIdx)
        binding.tvArchiveSubTitle.text = when {
            activeEpisodeIndex != null && epGroup != null -> "[${epGroup.title}] · $archiveTitle"
            episodeResult.groups.size > 1 && epGroup != null -> "${epGroup.title} · $archiveTitle"
            else -> archiveTitle
        }
        updateEpisodeNavBar()

        val metaParts = ArrayList<String>(4)
        metaParts.add(viewModeShortLabel(currentViewMode))
        metaParts.add(sortShortLabel(currentSortType))
        if (entry.lastModified > 0L) {
            metaParts.add(metaDateFormat.format(Date(entry.lastModified)))
        }
        if (entry.size > 0L) {
            metaParts.add(Formatter.formatShortFileSize(this, entry.size))
        }
        binding.tvImageMeta.text = metaParts.joinToString(" · ")

        if (!isUserSeeking) {
            binding.seekBarPage.progress = currentIndex
        }

        thumbAdapter?.setSelectedIndex(currentIndex)
        waterfallAdapter?.setHighlightedIndex(currentIndex)
        if (scrollThumbs) {
            centerThumbnailAt(currentIndex, smooth = !isUserSeeking)
        }

        if (currentViewMode == ViewMode.SINGLE_PAGE) {
            imageLoader?.preloadAdjacent(
                scope = lifecycleScope,
                entries = sortedEntries,
                currentIndex = currentIndex,
                maxWidth = maxDecodeW,
                maxHeight = maxDecodeH
            )
        } else {
            imageLoader?.cancelPreload()
        }
    }

    private fun centerThumbnailAt(position: Int, smooth: Boolean) {
        val rv = binding.rvThumbnails
        val lm = thumbLayoutManager ?: return
        pendingThumbnailScroll?.let { rv.removeCallbacks(it) }
        // During a series of jumps, avoid binding an entire strip for every intermediate page.
        val firstVisible = lm.findFirstVisibleItemPosition()
        val distant = firstVisible >= 0 &&
            (position < firstVisible - 1 || position > lm.findLastVisibleItemPosition() + 1)
        val center = Runnable {
            pendingThumbnailScroll = null
            val rvWidth = rv.width
            if (rvWidth <= 0) {
                lm.scrollToPosition(position)
                return@Runnable
            }
            val itemWidthPx = (62 * resources.displayMetrics.density).toInt()
            val offset = (rvWidth - itemWidthPx) / 2
            val first = lm.findFirstVisibleItemPosition()
            val last = lm.findLastVisibleItemPosition()
            val isNearby = first != -1 && kotlin.math.abs(position - (first + last) / 2) <= 10
            if (smooth && isNearby) {
                val scroller = object : LinearSmoothScroller(this) {
                    override fun calculateDtToFit(
                        viewStart: Int,
                        viewEnd: Int,
                        boxStart: Int,
                        boxEnd: Int,
                        snapPreference: Int
                    ): Int {
                        return (boxStart + (boxEnd - boxStart) / 2) - (viewStart + (viewEnd - viewStart) / 2)
                    }
                }
                scroller.targetPosition = position
                lm.startSmoothScroll(scroller)
            } else {
                lm.scrollToPositionWithOffset(position, offset)
            }
        }
        pendingThumbnailScroll = center
        rv.postDelayed(center, if (distant) 64L else 0L)
    }

    private fun jumpToPage(targetIndex: Int, smoothPager: Boolean) {
        if (sortedEntries.isEmpty()) return
        val clamped = targetIndex.coerceIn(0, sortedEntries.lastIndex)
        if (clamped == currentIndex && currentViewMode == ViewMode.SINGLE_PAGE) return
        currentIndex = clamped
        if (currentViewMode == ViewMode.SINGLE_PAGE) {
            binding.viewPager.setCurrentItem(clamped, smoothPager)
        } else {
            scrollWaterfallTo(clamped)
        }
        onCurrentPageUpdated(scrollThumbs = true)
    }

    /**
     * Hardware volume buttons:
     * - Single-page mode: next / previous image
     * - Waterfall modes: smooth scroll one screen down / up
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (volumePagingEnabled && sortedEntries.isNotEmpty()) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (currentViewMode == ViewMode.SINGLE_PAGE) {
                            if (currentIndex < sortedEntries.lastIndex) {
                                jumpToPage(currentIndex + 1, smoothPager = false)
                            } else if (activeEpisodeIndex != null && activeEpisodeIndex!! < episodeResult.groups.lastIndex) {
                                switchEpisodeByDelta(1, startAtEnd = false)
                            } else {
                                showHintToast(getString(R.string.last_page_hint))
                            }
                        } else {
                            if (binding.rvWaterfall.canScrollVertically(1)) {
                                val step = (binding.rvWaterfall.height * 0.8f).toInt().coerceAtLeast(300)
                                binding.rvWaterfall.smoothScrollBy(0, step)
                            } else {
                                showHintToast(getString(R.string.last_page_hint))
                            }
                        }
                    }
                    return true
                }

                KeyEvent.KEYCODE_VOLUME_UP -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (currentViewMode == ViewMode.SINGLE_PAGE) {
                            if (currentIndex > 0) {
                                jumpToPage(currentIndex - 1, smoothPager = false)
                            } else if (activeEpisodeIndex != null && activeEpisodeIndex!! > 0) {
                                switchEpisodeByDelta(-1, startAtEnd = true)
                            } else {
                                showHintToast(getString(R.string.first_page_hint))
                            }
                        } else {
                            if (binding.rvWaterfall.canScrollVertically(-1)) {
                                val step = (binding.rvWaterfall.height * 0.8f).toInt().coerceAtLeast(300)
                                binding.rvWaterfall.smoothScrollBy(0, -step)
                            } else {
                                showHintToast(getString(R.string.first_page_hint))
                            }
                        }
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun toggleMenus() {
        setMenusVisible(visible = !isMenuVisible, animate = true)
    }

    private fun setMenusVisible(visible: Boolean, animate: Boolean) {
        isMenuVisible = visible
        val topMenu = binding.topMenu
        val bottomMenu = binding.bottomMenu

        if (visible) {
            insetsController.show(WindowInsetsCompat.Type.systemBars())
            topMenu.visibility = View.VISIBLE
            bottomMenu.visibility = View.VISIBLE
            if (animate) {
                topMenu.animate().cancel()
                bottomMenu.animate().cancel()
                topMenu.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(200L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
                bottomMenu.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(200L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            } else {
                topMenu.translationY = 0f
                topMenu.alpha = 1f
                bottomMenu.translationY = 0f
                bottomMenu.alpha = 1f
            }
        } else {
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
            if (animate) {
                val topOffset = -(topMenu.height.takeIf { it > 0 }?.toFloat() ?: 220f)
                val bottomOffset = bottomMenu.height.takeIf { it > 0 }?.toFloat() ?: 360f
                topMenu.animate().cancel()
                bottomMenu.animate().cancel()
                topMenu.animate()
                    .translationY(topOffset)
                    .alpha(0f)
                    .setDuration(190L)
                    .setInterpolator(DecelerateInterpolator())
                    .withEndAction {
                        if (!isMenuVisible) topMenu.visibility = View.GONE
                    }
                    .start()
                bottomMenu.animate()
                    .translationY(bottomOffset)
                    .alpha(0f)
                    .setDuration(190L)
                    .setInterpolator(DecelerateInterpolator())
                    .withEndAction {
                        if (!isMenuVisible) bottomMenu.visibility = View.GONE
                    }
                    .start()
            } else {
                topMenu.visibility = View.GONE
                bottomMenu.visibility = View.GONE
            }
        }
    }

    private fun showViewModeDialog() {
        val dialog = BottomSheetDialog(this)
        val sheetBinding = DialogViewModeBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)

        sheetBinding.checkSinglePage.visibility =
            if (currentViewMode == ViewMode.SINGLE_PAGE) View.VISIBLE else View.INVISIBLE
        sheetBinding.checkWaterfallGrid.visibility =
            if (currentViewMode == ViewMode.WATERFALL_GRID) View.VISIBLE else View.INVISIBLE
        sheetBinding.checkWaterfallVertical.visibility =
            if (currentViewMode == ViewMode.WATERFALL_VERTICAL) View.VISIBLE else View.INVISIBLE

        fun select(mode: ViewMode) {
            dialog.dismiss()
            if (mode != currentViewMode) {
                applyViewMode(mode, persist = true, showToast = true)
            }
        }

        sheetBinding.optSinglePage.setOnClickListener { select(ViewMode.SINGLE_PAGE) }
        sheetBinding.optWaterfallGrid.setOnClickListener { select(ViewMode.WATERFALL_GRID) }
        sheetBinding.optWaterfallVertical.setOnClickListener { select(ViewMode.WATERFALL_VERTICAL) }

        dialog.show()
    }

    private fun showSortDialog() {
        val dialog = BottomSheetDialog(this)
        val sheetBinding = DialogSortOptionsBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)

        sheetBinding.checkNameAsc.visibility =
            if (currentSortType == SortType.NAME_ASC) View.VISIBLE else View.INVISIBLE
        sheetBinding.checkNameDesc.visibility =
            if (currentSortType == SortType.NAME_DESC) View.VISIBLE else View.INVISIBLE
        sheetBinding.checkTimeAsc.visibility =
            if (currentSortType == SortType.TIME_ASC) View.VISIBLE else View.INVISIBLE
        sheetBinding.checkTimeDesc.visibility =
            if (currentSortType == SortType.TIME_DESC) View.VISIBLE else View.INVISIBLE

        fun applyAndDismiss(type: SortType) {
            dialog.dismiss()
            applySort(type)
        }

        sheetBinding.optNameAsc.setOnClickListener { applyAndDismiss(SortType.NAME_ASC) }
        sheetBinding.optNameDesc.setOnClickListener { applyAndDismiss(SortType.NAME_DESC) }
        sheetBinding.optTimeAsc.setOnClickListener { applyAndDismiss(SortType.TIME_ASC) }
        sheetBinding.optTimeDesc.setOnClickListener { applyAndDismiss(SortType.TIME_DESC) }

        dialog.show()
    }

    private fun showEpisodesDialog() {
        val loader = imageLoader ?: return
        if (allSortedEntries.isEmpty()) return

        val dialog = BottomSheetDialog(this)
        val sheetBinding = DialogEpisodesBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)

        val currentEntryId = sortedEntries.getOrNull(currentIndex)?.id
        lateinit var episodeAdapter: EpisodeAdapter

        fun refreshSheet() {
            val groups = episodeResult.groups
            sheetBinding.tvEpisodeSheetTitle.text = "${getString(R.string.episodes_title)} (${groups.size} 集)"
            sheetBinding.tvEpisodeStrategy.text = episodeResult.strategyLabel
            sheetBinding.btnShowAllEpisodes.visibility =
                if (activeEpisodeIndex != null) View.VISIBLE else View.GONE

            val highlightIdx = activeEpisodeIndex
                ?: currentEntryId?.let { findEpisodeIndexForEntry(it) }
                ?: -1
            episodeAdapter.submitList(groups, highlightIdx, filteredMode = activeEpisodeIndex != null)
            if (highlightIdx in groups.indices) {
                sheetBinding.rvEpisodes.post {
                    sheetBinding.rvEpisodes.scrollToPosition(highlightIdx)
                }
            }
        }

        episodeAdapter = EpisodeAdapter(
            scope = lifecycleScope,
            imageLoader = loader,
            onSelectEpisode = { epIdx ->
                dialog.dismiss()
                enterEpisodeFilter(epIdx, startAtEnd = false)
            },
            onJumpInAll = { epIdx ->
                dialog.dismiss()
                jumpToEpisodeInAll(epIdx)
            }
        )

        sheetBinding.rvEpisodes.layoutManager = LinearLayoutManager(this)
        sheetBinding.rvEpisodes.adapter = episodeAdapter

        when (episodeRule) {
            EpisodeRule.AUTO -> sheetBinding.chipRuleAuto.isChecked = true
            EpisodeRule.FOLDER -> sheetBinding.chipRuleFolder.isChecked = true
            EpisodeRule.FILENAME -> sheetBinding.chipRuleFilename.isChecked = true
            EpisodeRule.DATE -> sheetBinding.chipRuleDate.isChecked = true
        }

        sheetBinding.chipGroupRule.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val newRule = when (checkedId) {
                R.id.chipRuleFolder -> EpisodeRule.FOLDER
                R.id.chipRuleFilename -> EpisodeRule.FILENAME
                R.id.chipRuleDate -> EpisodeRule.DATE
                else -> EpisodeRule.AUTO
            }
            if (newRule != episodeRule) {
                episodeRule = newRule
                episodeResult = SmartEpisodeDetector.detect(allSortedEntries, episodeRule)
                if (activeEpisodeIndex != null) {
                    exitEpisodeFilter(keepCurrentImage = true, showToast = false)
                }
                refreshSheet()
            }
        }

        sheetBinding.btnAppendArchives.setOnClickListener {
            dialog.dismiss()
            PrivateSpaceSession.isPickingSystemFiles = true
            appendArchivesLauncher.launch(arrayOf("*/*"))
        }

        sheetBinding.btnShowAllEpisodes.setOnClickListener {
            dialog.dismiss()
            exitEpisodeFilter(keepCurrentImage = true)
        }

        refreshSheet()
        dialog.show()
    }

    private fun enterEpisodeFilter(episodeIdx: Int, startAtEnd: Boolean) {
        val group = episodeResult.groups.getOrNull(episodeIdx) ?: return
        if (group.entries.isEmpty()) return

        activeEpisodeIndex = episodeIdx
        sortedEntries = group.entries
        currentIndex = if (startAtEnd) sortedEntries.lastIndex else 0
        refreshActiveDisplayList()
        showHintToast("已进入：${group.title} (${group.count} 张)")
    }

    private fun jumpToEpisodeInAll(episodeIdx: Int) {
        val group = episodeResult.groups.getOrNull(episodeIdx) ?: return
        val targetGlobal = group.startIndexInAll.coerceIn(0, (allSortedEntries.size - 1).coerceAtLeast(0))
        val wasFiltered = activeEpisodeIndex != null
        activeEpisodeIndex = null
        sortedEntries = allSortedEntries
        currentIndex = targetGlobal
        if (wasFiltered) {
            refreshActiveDisplayList()
        } else {
            if (currentViewMode == ViewMode.SINGLE_PAGE) {
                binding.viewPager.setCurrentItem(currentIndex, false)
            } else {
                scrollWaterfallTo(currentIndex)
            }
            onCurrentPageUpdated(scrollThumbs = true)
        }
        showHintToast("已跳转到：${group.title}")
    }

    private fun exitEpisodeFilter(keepCurrentImage: Boolean, showToast: Boolean = true) {
        if (activeEpisodeIndex == null) return
        val currentId = sortedEntries.getOrNull(currentIndex)?.id
        activeEpisodeIndex = null
        sortedEntries = allSortedEntries
        currentIndex = if (keepCurrentImage && currentId != null) {
            allSortedEntries.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
        } else {
            0
        }
        refreshActiveDisplayList()
        if (showToast) {
            showHintToast("已恢复查看全部 (${allSortedEntries.size} 张)")
        }
    }

    private fun switchEpisodeByDelta(delta: Int, startAtEnd: Boolean) {
        val cur = activeEpisodeIndex ?: return
        val target = cur + delta
        if (target !in episodeResult.groups.indices) {
            showHintToast(if (delta > 0) "已经是最后一集" else "已经是第一集")
            return
        }
        enterEpisodeFilter(target, startAtEnd = startAtEnd)
    }

    private fun refreshActiveDisplayList() {
        binding.seekBarPage.max = (sortedEntries.size - 1).coerceAtLeast(0)
        pageAdapter?.submitList(sortedEntries)
        waterfallAdapter?.submitList(sortedEntries, currentIndex)
        thumbAdapter?.submitList(sortedEntries, currentIndex)
        if (currentViewMode == ViewMode.SINGLE_PAGE) {
            binding.viewPager.setCurrentItem(currentIndex, false)
        } else {
            scrollWaterfallTo(currentIndex)
        }
        onCurrentPageUpdated(scrollThumbs = true)
    }

    private fun updateEpisodeNavBar() {
        val epIdx = activeEpisodeIndex
        val groups = episodeResult.groups
        if (epIdx == null || epIdx !in groups.indices) {
            binding.episodeNavBar.visibility = View.GONE
            return
        }
        val group = groups[epIdx]
        binding.episodeNavBar.visibility = View.VISIBLE
        binding.tvCurrentEpisodeChip.text = "${group.title} (${epIdx + 1}/${groups.size})"
        binding.btnPrevEpisode.alpha = if (epIdx > 0) 1.0f else 0.35f
        binding.btnPrevEpisode.isEnabled = epIdx > 0
        binding.btnNextEpisode.alpha = if (epIdx < groups.lastIndex) 1.0f else 0.35f
        binding.btnNextEpisode.isEnabled = epIdx < groups.lastIndex
    }

    private fun findEpisodeIndexForEntry(entryId: String): Int {
        return episodeResult.groups.indexOfFirst { group ->
            group.entries.any { it.id == entryId }
        }
    }

    private fun applySort(newSortType: SortType) {
        if (newSortType == currentSortType || rawEntries.isEmpty()) return

        val currentItemId = sortedEntries.getOrNull(currentIndex)?.id
        currentSortType = newSortType
        prefsStore.sortType = newSortType

        allSortedEntries = ImageEntrySorter.sort(rawEntries, currentSortType)
        episodeResult = SmartEpisodeDetector.detect(allSortedEntries, episodeRule)

        if (activeEpisodeIndex != null && currentItemId != null) {
            val matchedEp = findEpisodeIndexForEntry(currentItemId)
            if (matchedEp in episodeResult.groups.indices) {
                activeEpisodeIndex = matchedEp
                sortedEntries = episodeResult.groups[matchedEp].entries
            } else {
                activeEpisodeIndex = null
                sortedEntries = allSortedEntries
            }
        } else {
            activeEpisodeIndex = null
            sortedEntries = allSortedEntries
        }

        currentIndex = if (currentItemId != null) {
            sortedEntries.indexOfFirst { it.id == currentItemId }.coerceAtLeast(0)
        } else {
            0
        }

        refreshActiveDisplayList()
        showHintToast("已切换：${sortFullLabel(newSortType)}")
    }

    private fun updateViewModeIcon() {
        val iconRes = when (currentViewMode) {
            ViewMode.SINGLE_PAGE -> R.drawable.ic_mode_single
            ViewMode.WATERFALL_GRID -> R.drawable.ic_mode_waterfall
            ViewMode.WATERFALL_VERTICAL -> R.drawable.ic_mode_vertical
        }
        binding.btnViewMode.setImageResource(iconRes)
    }

    private fun viewModeLabel(mode: ViewMode): String = when (mode) {
        ViewMode.SINGLE_PAGE -> getString(R.string.mode_single_page)
        ViewMode.WATERFALL_GRID -> getString(R.string.mode_waterfall_grid)
        ViewMode.WATERFALL_VERTICAL -> getString(R.string.mode_waterfall_vertical)
    }

    private fun viewModeShortLabel(mode: ViewMode): String = when (mode) {
        ViewMode.SINGLE_PAGE -> "单页"
        ViewMode.WATERFALL_GRID -> "双列瀑布流"
        ViewMode.WATERFALL_VERTICAL -> "竖向连看"
    }

    private fun sortShortLabel(type: SortType): String = when (type) {
        SortType.NAME_ASC -> "名称 ↑"
        SortType.NAME_DESC -> "名称 ↓"
        SortType.TIME_ASC -> "时间 ↑"
        SortType.TIME_DESC -> "时间 ↓"
    }

    private fun sortFullLabel(type: SortType): String = when (type) {
        SortType.NAME_ASC -> getString(R.string.sort_name_asc)
        SortType.NAME_DESC -> getString(R.string.sort_name_desc)
        SortType.TIME_ASC -> getString(R.string.sort_time_asc)
        SortType.TIME_DESC -> getString(R.string.sort_time_desc)
    }

    private fun updateVolumeToggleIcon() {
        binding.btnVolumeToggle.setImageResource(
            if (volumePagingEnabled) R.drawable.ic_volume_on else R.drawable.ic_volume_off
        )
        binding.btnVolumeToggle.alpha = if (volumePagingEnabled) 1.0f else 0.55f
    }

    private fun saveCurrentProgress() {
        val key = archiveKey ?: return
        if (allSortedEntries.isNotEmpty()) {
            val currentId = sortedEntries.getOrNull(currentIndex)?.id
            val globalPage = if (currentId != null) {
                allSortedEntries.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
            } else {
                currentIndex.coerceIn(0, allSortedEntries.lastIndex)
            }
            prefsStore.updateRecentProgress(
                uriString = key,
                imageCount = allSortedEntries.size,
                lastPage = globalPage,
                isPrivateSpace = isPrivateSpaceArchive
            )
        }
    }

    private fun showError(
        message: String,
        showSplitPicker: Boolean = false,
        showPasswordButton: Boolean = false
    ) {
        binding.loadingOverlay.visibility = View.GONE
        binding.viewPager.visibility = View.GONE
        binding.rvWaterfall.visibility = View.GONE
        binding.errorOverlay.visibility = View.VISIBLE
        binding.tvErrorMsg.text = message
        binding.btnEnterPassword.visibility = if (showPasswordButton) View.VISIBLE else View.GONE
        binding.btnPickSplitVolumes.visibility = if (showSplitPicker) View.VISIBLE else View.GONE
        setMenusVisible(visible = true, animate = false)
        binding.bottomMenu.visibility = View.GONE
    }

    private fun showHintToast(message: String) {
        val now = System.currentTimeMillis()
        if (now - lastToastTime < 500L) return
        lastToastTime = now
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_VOLUME_URIS = "extra_volume_uris"
        const val EXTRA_PRIVATE_SPACE = "extra_private_space"

        fun buildArchiveKey(uris: List<Uri>): String {
            return if (uris.size <= 1) {
                uris.firstOrNull()?.toString().orEmpty()
            } else {
                uris.joinToString("|") { it.toString() }
            }
        }
    }
}
