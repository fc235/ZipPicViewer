package com.fc.zippicviewer.ui

import android.content.ClipData
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.format.Formatter
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.fc.zippicviewer.R
import com.fc.zippicviewer.archive.ArchiveGroup
import com.fc.zippicviewer.archive.ArchiveRepository
import com.fc.zippicviewer.archive.FolderArchiveScanner
import com.fc.zippicviewer.archive.SplitVolumeHelper
import com.fc.zippicviewer.archive.TreeFileEntry
import com.fc.zippicviewer.data.PrefsStore
import com.fc.zippicviewer.data.PrivateSpaceSession
import com.fc.zippicviewer.data.SecretTapDetector
import com.fc.zippicviewer.databinding.ActivityMainBinding
import com.fc.zippicviewer.databinding.DialogPasswordBookBinding
import com.fc.zippicviewer.databinding.DialogPrivateSetupBinding
import com.fc.zippicviewer.databinding.DialogPrivateUnlockBinding
import com.fc.zippicviewer.model.RecentArchive
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefsStore: PrefsStore
    private lateinit var recentAdapter: RecentArchiveAdapter

    private val secretTapDetector = SecretTapDetector(requiredTaps = 5, windowMillis = 3_000L)

    private val isViewingPrivateSpace: Boolean
        get() = PrivateSpaceSession.isUnlocked && PrivateSpaceSession.isViewingPrivateSpace

    private val openMultipleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        PrivateSpaceSession.isPickingSystemFiles = false
        if (uris.isNotEmpty()) {
            uris.forEach { persistReadPermission(it) }
            openArchiveViewer(uris, isPrivateSpace = isViewingPrivateSpace)
        }
    }

    private val openFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        PrivateSpaceSession.isPickingSystemFiles = false
        if (treeUri != null) {
            persistReadPermission(treeUri)
            scanAndShowFolderArchives(treeUri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefsStore = PrefsStore(this)
        setupInsets()
        setupUi()
    }

    override fun onResume() {
        super.onResume()
        PrivateSpaceSession.isPickingSystemFiles = false
        PrivateSpaceSession.checkTimeout(SystemClock.elapsedRealtime())
        updateSpaceUiAndList()
    }

    private fun setupInsets() {
        val side = binding.contentContainer.paddingLeft
        val baseTop = binding.contentContainer.paddingTop
        val baseBottom = binding.contentContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.contentContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(
                left = side + bars.left,
                right = side + bars.right,
                top = baseTop + bars.top,
                bottom = baseBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupUi() {
        recentAdapter = RecentArchiveAdapter(
            onClick = { item ->
                val uris = item.volumeUriStrings.map { Uri.parse(it) }
                openArchiveViewer(
                    uris = uris,
                    preferredDisplayName = item.displayName,
                    isPrivateSpace = isViewingPrivateSpace
                )
            },
            onLongClick = { item ->
                showRecentItemActions(item)
            }
        )

        binding.rvRecent.layoutManager = LinearLayoutManager(this)
        binding.rvRecent.adapter = recentAdapter

        binding.cardOpenArchive.setOnClickListener {
            PrivateSpaceSession.isPickingSystemFiles = true
            openMultipleLauncher.launch(arrayOf("*/*"))
        }

        binding.btnHelp.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.tips_title)
                .setMessage(R.string.tips_content)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }

        binding.cardOpenFolder.setOnClickListener {
            PrivateSpaceSession.isPickingSystemFiles = true
            openFolderLauncher.launch(null)
        }

        binding.btnPasswordBook.setOnClickListener {
            showPasswordBookDialog()
        }

        binding.historyTitleTrigger.setOnClickListener {
            if (!isViewingPrivateSpace) {
                if (secretTapDetector.recordTap(SystemClock.elapsedRealtime())) {
                    onRequestEnterPrivateSpace()
                }
            }
        }

        binding.btnImportToPrivate.setOnClickListener {
            showImportFromNormalHistoryDialog()
        }

        binding.btnLockPrivate.setOnClickListener {
            secretTapDetector.reset()
            PrivateSpaceSession.lock()
            updateSpaceUiAndList()
            Toast.makeText(this, R.string.private_locked_toast, Toast.LENGTH_SHORT).show()
        }

        binding.btnPrivateSettings.setOnClickListener {
            showPrivateSpaceSettingsDialog()
        }

        binding.btnClearRecent.setOnClickListener {
            prefsStore.clearRecentArchives(isPrivateSpace = isViewingPrivateSpace)
            updateSpaceUiAndList()
        }
    }

    private fun onRequestEnterPrivateSpace() {
        if (isViewingPrivateSpace) return

        if (!prefsStore.isPrivateSpaceConfigured()) {
            showPrivateSpaceSetupDialog(isChangingPassword = false) {
                PrivateSpaceSession.unlock(enterView = true)
                updateSpaceUiAndList()
            }
            return
        }

        if (PrivateSpaceSession.isUnlocked) {
            PrivateSpaceSession.isViewingPrivateSpace = true
            updateSpaceUiAndList()
            return
        }

        // Prefer fingerprint/biometric prompt when enabled & available, with fallback to password
        if (prefsStore.biometricUnlockEnabled && isBiometricAvailable()) {
            showBiometricUnlockPrompt()
        } else {
            showPrivateUnlockPasswordDialog()
        }
    }

    private fun isBiometricAvailable(): Boolean {
        val bm = BiometricManager.from(this)
        val status = bm.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK
        )
        return status == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun showBiometricUnlockPrompt() {
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    PrivateSpaceSession.unlock(enterView = true)
                    updateSpaceUiAndList()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    when (errorCode) {
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_LOCKOUT,
                        BiometricPrompt.ERROR_LOCKOUT_PERMANENT,
                        BiometricPrompt.ERROR_NO_BIOMETRICS,
                        BiometricPrompt.ERROR_HW_NOT_PRESENT,
                        BiometricPrompt.ERROR_HW_UNAVAILABLE -> {
                            showPrivateUnlockPasswordDialog()
                        }
                    }
                }
            }
        )

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.private_biometric_title))
            .setSubtitle(getString(R.string.private_biometric_subtitle))
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK
            )
            .setNegativeButtonText(getString(R.string.private_use_password))
            .build()

        prompt.authenticate(promptInfo)
    }

    private fun showPrivateUnlockPasswordDialog() {
        val dlgBinding = DialogPrivateUnlockBinding.inflate(layoutInflater)
        val canUseBio = prefsStore.biometricUnlockEnabled && isBiometricAvailable()
        dlgBinding.btnSwitchToFingerprint.visibility = if (canUseBio) View.VISIBLE else View.GONE

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.private_unlock_title)
            .setView(dlgBinding.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm, null)
            .create()

        fun verifyInput() {
            val pwd = dlgBinding.etUnlockPassword.text?.toString().orEmpty()
            if (pwd.isEmpty()) {
                dlgBinding.tilUnlockPassword.error = getString(R.string.password_empty_error)
                return
            }
            if (prefsStore.verifyPrivateSpacePassword(pwd)) {
                dlgBinding.tilUnlockPassword.error = null
                dialog.dismiss()
                PrivateSpaceSession.unlock(enterView = true)
                updateSpaceUiAndList()
            } else {
                dlgBinding.tilUnlockPassword.error = getString(R.string.private_pwd_wrong)
                dlgBinding.etUnlockPassword.setText("")
            }
        }

        dlgBinding.btnSwitchToFingerprint.setOnClickListener {
            dialog.dismiss()
            showBiometricUnlockPrompt()
        }

        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { verifyInput() }
            dlgBinding.etUnlockPassword.requestFocus()
        }

        dlgBinding.etUnlockPassword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                verifyInput()
                true
            } else {
                false
            }
        }

        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    private fun showPrivateSpaceSetupDialog(
        isChangingPassword: Boolean,
        onCompleted: () -> Unit
    ) {
        val dlgBinding = DialogPrivateSetupBinding.inflate(layoutInflater)
        val bioAvailable = isBiometricAvailable()

        if (isChangingPassword) {
            dlgBinding.tvSetupDesc.visibility = View.GONE
            dlgBinding.tilOldPassword.visibility = View.VISIBLE
            dlgBinding.cbEnableBiometric.visibility = View.GONE
        } else {
            dlgBinding.tvSetupDesc.visibility = View.VISIBLE
            dlgBinding.tilOldPassword.visibility = View.GONE
            dlgBinding.cbEnableBiometric.visibility = if (bioAvailable) View.VISIBLE else View.GONE
            dlgBinding.cbEnableBiometric.isChecked = bioAvailable
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (isChangingPassword) R.string.private_change_title else R.string.private_setup_title)
            .setView(dlgBinding.root)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm, null)
            .create()

        fun submitSetup() {
            dlgBinding.tilOldPassword.error = null
            dlgBinding.tilNewPassword.error = null
            dlgBinding.tilConfirmPassword.error = null

            if (isChangingPassword) {
                val oldPwd = dlgBinding.etOldPassword.text?.toString().orEmpty()
                if (!prefsStore.verifyPrivateSpacePassword(oldPwd)) {
                    dlgBinding.tilOldPassword.error = getString(R.string.private_old_pwd_wrong)
                    return
                }
            }

            val newPwd = dlgBinding.etNewPassword.text?.toString().orEmpty()
            val confirmPwd = dlgBinding.etConfirmPassword.text?.toString().orEmpty()

            if (newPwd.length < 4) {
                dlgBinding.tilNewPassword.error = getString(R.string.private_pwd_too_short)
                return
            }
            if (newPwd != confirmPwd) {
                dlgBinding.tilConfirmPassword.error = getString(R.string.private_pwd_mismatch)
                return
            }

            prefsStore.setPrivateSpacePassword(newPwd)
            if (!isChangingPassword) {
                prefsStore.biometricUnlockEnabled = bioAvailable && dlgBinding.cbEnableBiometric.isChecked
            }

            dialog.dismiss()
            Toast.makeText(
                this,
                if (isChangingPassword) R.string.private_change_done else R.string.private_setup_done,
                Toast.LENGTH_SHORT
            ).show()
            onCompleted()
        }

        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { submitSetup() }
            if (isChangingPassword) {
                dlgBinding.etOldPassword.requestFocus()
            } else {
                dlgBinding.etNewPassword.requestFocus()
            }
        }

        dlgBinding.etConfirmPassword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitSetup()
                true
            } else {
                false
            }
        }

        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    private fun showPrivateSpaceSettingsDialog() {
        val bioAvailable = isBiometricAvailable()
        val bioEnabled = prefsStore.biometricUnlockEnabled
        val options = ArrayList<String>()
        options.add(getString(R.string.private_change_title))
        if (bioAvailable) {
            options.add(if (bioEnabled) "关闭指纹解锁" else "开启指纹解锁")
        }
        options.add("立即锁定加密空间")

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.private_settings)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    getString(R.string.private_change_title) -> {
                        showPrivateSpaceSetupDialog(isChangingPassword = true) {}
                    }

                    "关闭指纹解锁" -> {
                        prefsStore.biometricUnlockEnabled = false
                        Toast.makeText(this, "已关闭指纹解锁，下次将使用密码解锁", Toast.LENGTH_SHORT).show()
                    }

                    "开启指纹解锁" -> {
                        prefsStore.biometricUnlockEnabled = true
                        Toast.makeText(this, "已开启指纹解锁", Toast.LENGTH_SHORT).show()
                    }

                    "立即锁定加密空间" -> {
                        secretTapDetector.reset()
                        PrivateSpaceSession.lock()
                        updateSpaceUiAndList()
                        Toast.makeText(this, R.string.private_locked_toast, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showPasswordBookDialog() {
        val dlgBinding = DialogPasswordBookBinding.inflate(layoutInflater)
        var showPlainText = false
        var currentPasswords = prefsStore.getPasswordBook()

        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList<String>())
        dlgBinding.lvPasswordBook.adapter = adapter

        fun maskPassword(pwd: String): String {
            return if (pwd.length <= 2) "••" else "${pwd.first()}${"•".repeat((pwd.length - 2).coerceAtMost(8))}${pwd.last()}"
        }

        fun refreshBookList() {
            currentPasswords = prefsStore.getPasswordBook()
            val display = currentPasswords.map { pwd ->
                if (showPlainText) "$pwd   (点击删除)" else "${maskPassword(pwd)}   (点击删除)"
            }
            adapter.clear()
            adapter.addAll(display)
            adapter.notifyDataSetChanged()

            val isEmpty = currentPasswords.isEmpty()
            dlgBinding.tvBookCount.text = "已存 ${currentPasswords.size} 个常用密码"
            dlgBinding.lvPasswordBook.visibility = if (isEmpty) View.GONE else View.VISIBLE
            dlgBinding.tvBookEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
            dlgBinding.btnClearBook.visibility = if (isEmpty) View.GONE else View.VISIBLE
            dlgBinding.btnToggleMask.visibility = if (isEmpty) View.GONE else View.VISIBLE
            dlgBinding.btnToggleMask.text = if (showPlainText) "隐藏明文" else "显示明文"
        }

        dlgBinding.btnAddBookPassword.setOnClickListener {
            val raw = dlgBinding.etNewBookPasswords.text?.toString().orEmpty()
            val lines = raw.split('\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }
            val added = prefsStore.addPasswordsToBook(lines)
            if (added > 0) {
                dlgBinding.etNewBookPasswords.setText("")
                Toast.makeText(this, getString(R.string.password_book_added, added), Toast.LENGTH_SHORT).show()
                refreshBookList()
            } else {
                Toast.makeText(this, R.string.password_book_duplicate, Toast.LENGTH_SHORT).show()
            }
        }

        dlgBinding.btnToggleMask.setOnClickListener {
            showPlainText = !showPlainText
            refreshBookList()
        }

        dlgBinding.btnClearBook.setOnClickListener {
            prefsStore.clearPasswordBook()
            refreshBookList()
        }

        dlgBinding.lvPasswordBook.setOnItemClickListener { _, _, position, _ ->
            val target = currentPasswords.getOrNull(position) ?: return@setOnItemClickListener
            prefsStore.removePasswordFromBook(target)
            refreshBookList()
        }

        refreshBookList()

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.password_book_title)
            .setView(dlgBinding.root)
            .setPositiveButton(R.string.confirm, null)
            .show()
    }

    private fun updateSpaceUiAndList() {
        val inPrivate = isViewingPrivateSpace

        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val accentPrivate = ContextCompat.getColor(this, R.color.private_accent)

        if (inPrivate) {
            binding.ivPrivateModeBadge.visibility = View.VISIBLE
            binding.tvHistoryTitle.setText(R.string.space_private)
            binding.tvHistoryTitle.setTextColor(accentPrivate)
            binding.privateSpaceBanner.visibility = View.VISIBLE
            binding.btnImportToPrivate.visibility = View.VISIBLE
            binding.btnPrivateSettings.visibility = View.VISIBLE
            binding.btnLockPrivate.visibility = View.VISIBLE
        } else {
            binding.ivPrivateModeBadge.visibility = View.GONE
            binding.tvHistoryTitle.setText(R.string.recent_archives)
            binding.tvHistoryTitle.setTextColor(textPrimary)
            binding.privateSpaceBanner.visibility = View.GONE
            binding.btnImportToPrivate.visibility = View.GONE
            binding.btnPrivateSettings.visibility = View.GONE
            binding.btnLockPrivate.visibility = View.GONE
        }

        val list = prefsStore.getRecentArchives(isPrivateSpace = inPrivate)
        recentAdapter.submitList(list, isPrivateSpace = inPrivate)

        val isEmpty = list.isEmpty()
        binding.tvRecentEmpty.setText(if (inPrivate) R.string.private_recent_empty else R.string.recent_empty)
        binding.tvRecentEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.rvRecent.visibility = if (isEmpty) View.GONE else View.VISIBLE
        binding.btnClearRecent.visibility = if (isEmpty) View.GONE else View.VISIBLE
    }

    private fun showRecentItemActions(item: RecentArchive) {
        val inPrivate = isViewingPrivateSpace
        if (!inPrivate) {
            // Keep normal mode completely discreet with no mention of Private Space
            confirmRemoveRecent(item, isPrivateSpace = false)
            return
        }

        val moveLabel = getString(R.string.move_to_normal)
        val removeLabel = getString(R.string.remove_recent_title)

        MaterialAlertDialogBuilder(this)
            .setTitle(item.displayName)
            .setItems(arrayOf(moveLabel, removeLabel)) { _, which ->
                when (which) {
                    0 -> {
                        prefsStore.moveRecentArchive(item, toPrivateSpace = false)
                        Toast.makeText(this, R.string.moved_to_normal_toast, Toast.LENGTH_SHORT).show()
                        updateSpaceUiAndList()
                    }

                    1 -> confirmRemoveRecent(item, isPrivateSpace = true)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showImportFromNormalHistoryDialog() {
        val normalList = prefsStore.getRecentArchives(isPrivateSpace = false)
        if (normalList.isEmpty()) {
            Toast.makeText(this, R.string.private_import_empty, Toast.LENGTH_SHORT).show()
            return
        }

        val names = normalList.map { it.displayName }.toTypedArray()
        val checked = BooleanArray(normalList.size)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.private_import_title)
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm) { _, _ ->
                var movedCount = 0
                for (i in normalList.indices) {
                    if (checked[i]) {
                        prefsStore.moveRecentArchive(normalList[i], toPrivateSpace = true)
                        movedCount++
                    }
                }
                if (movedCount > 0) {
                    Toast.makeText(this, "已移入 $movedCount 条记录到加密空间", Toast.LENGTH_SHORT).show()
                    updateSpaceUiAndList()
                }
            }
            .show()
    }

    private fun confirmRemoveRecent(item: RecentArchive, isPrivateSpace: Boolean) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.remove_recent_title)
            .setMessage(getString(R.string.remove_recent_msg, item.displayName))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.remove) { _, _ ->
                prefsStore.removeRecentArchive(item.uriString, isPrivateSpace = isPrivateSpace)
                updateSpaceUiAndList()
            }
            .show()
    }

    private fun scanAndShowFolderArchives(treeUri: Uri) {
        Toast.makeText(this, R.string.scanning_folder, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val groups = withContext(Dispatchers.IO) {
                runCatching {
                    FolderArchiveScanner.scanTreeForArchiveGroups(this@MainActivity, treeUri)
                }.getOrDefault(emptyList())
            }

            if (groups.isEmpty()) {
                Toast.makeText(this@MainActivity, R.string.folder_empty_archives, Toast.LENGTH_LONG).show()
                return@launch
            }

            showFolderArchivePicker(groups)
        }
    }

    private fun showFolderArchivePicker(groups: List<ArchiveGroup<TreeFileEntry>>) {
        val labels = groups.map { group ->
            val sizeText = Formatter.formatShortFileSize(this, group.totalSize)
            if (group.items.size > 1) {
                "${group.displayName}\n分卷 (${group.items.size}卷) · $sizeText"
            } else {
                "${group.displayName}\n$sizeText"
            }
        }.toTypedArray()

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.folder_dialog_title)
            .setItems(labels) { _, which ->
                val chosen = groups[which]
                val uris = chosen.items.map { it.uri }
                val label = if (chosen.items.size > 1) {
                    "${chosen.displayName} (${chosen.items.size}卷)"
                } else {
                    chosen.displayName
                }
                openArchiveViewer(
                    uris = uris,
                    preferredDisplayName = label,
                    isPrivateSpace = isViewingPrivateSpace
                )
            }
            .setNegativeButton(R.string.cancel, null)

        if (groups.size >= 2) {
            builder.setNeutralButton(R.string.folder_multi_merge) { _, _ ->
                showFolderMultiMergeDialog(groups)
            }
        }
        builder.show()
    }

    private fun showFolderMultiMergeDialog(groups: List<ArchiveGroup<TreeFileEntry>>) {
        val labels = groups.map { group ->
            if (group.items.size > 1) {
                "${group.displayName} (${group.items.size}卷)"
            } else {
                group.displayName
            }
        }.toTypedArray()
        val checked = BooleanArray(groups.size) { true }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.folder_multi_merge_title)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm) { _, _ ->
                val selectedGroups = groups.indices.filter { checked[it] }.map { groups[it] }
                if (selectedGroups.isEmpty()) return@setPositiveButton
                val allUris = selectedGroups.flatMap { g -> g.items.map { it.uri } }
                val title = if (selectedGroups.size == 1) {
                    val only = selectedGroups[0]
                    if (only.items.size > 1) "${only.displayName} (${only.items.size}卷)" else only.displayName
                } else {
                    SplitVolumeHelper.buildCollectionDisplayName(selectedGroups.map { it.displayName })
                }
                openArchiveViewer(
                    uris = allUris,
                    preferredDisplayName = title,
                    isPrivateSpace = isViewingPrivateSpace
                )
            }
            .show()
    }

    private fun persistReadPermission(uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
    }

    private fun openArchiveViewer(
        uris: List<Uri>,
        preferredDisplayName: String? = null,
        isPrivateSpace: Boolean = false
    ) {
        if (uris.isEmpty()) return

        val plan = runCatching {
            SplitVolumeHelper.resolveSelectionOrCollection(uris) { ArchiveRepository.resolveDisplayName(this, it) }
        }.getOrNull()
        val orderedUris = plan?.allOrderedItems ?: uris

        val primaryKey = ViewerActivity.buildArchiveKey(orderedUris)
        // If this archive already lives in Private Space, keep it strictly inside Private Space
        val targetPrivateSpace = isPrivateSpace || prefsStore.isInPrivateSpace(primaryKey)

        val displayName = preferredDisplayName ?: plan?.displayName ?: run {
            val firstName = ArchiveRepository.resolveDisplayName(this, orderedUris.first())
            if (orderedUris.size > 1) {
                "$firstName 等 ${orderedUris.size} 个文件"
            } else {
                firstName
            }
        }

        val existing = prefsStore.getRecentArchives(isPrivateSpace = targetPrivateSpace)
            .firstOrNull { it.uriString == primaryKey }
        prefsStore.upsertRecentArchive(
            RecentArchive(
                uriString = primaryKey,
                volumeUriStrings = orderedUris.map { it.toString() },
                displayName = displayName,
                lastOpened = System.currentTimeMillis(),
                imageCount = existing?.imageCount ?: 0,
                lastPage = existing?.lastPage ?: 0
            ),
            isPrivateSpace = targetPrivateSpace
        )

        val intent = Intent(this, ViewerActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = orderedUris.first()
            putStringArrayListExtra(
                ViewerActivity.EXTRA_VOLUME_URIS,
                ArrayList(orderedUris.map { it.toString() })
            )
            putExtra(ViewerActivity.EXTRA_PRIVATE_SPACE, targetPrivateSpace)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (orderedUris.size > 1) {
                val clip = ClipData.newUri(contentResolver, "archive_volumes", orderedUris.first())
                orderedUris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                clipData = clip
            }
        }
        startActivity(intent)
    }
}
