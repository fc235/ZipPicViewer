package com.fc.zippicviewer.archive

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.apache.commons.compress.archivers.zip.ZipSplitReadOnlySeekableByteChannel
import org.apache.commons.compress.utils.MultiReadOnlySeekableByteChannel
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.SequenceInputStream
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest

class IncompleteSplitArchiveException(
    message: String
) : IllegalStateException(message)

data class OpenArchiveResult(
    val reader: ArchiveReader,
    val matchedPassword: String?,
    val matchedFromPasswordBook: Boolean
)

object ArchiveRepository {

    private const val CACHE_DIR_NAME = "archives"
    private const val MIN_CACHED_FILES = 8

    fun resolveDisplayName(context: Context, uri: Uri): String {
        if (uri.scheme == "content") {
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) {
                                val name = cursor.getString(idx)
                                if (!name.isNullOrBlank()) return name
                            }
                        }
                    }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "未命名压缩包"
    }

    fun openArchive(context: Context, uri: Uri, password: String? = null): ArchiveReader {
        return openArchiveVolumes(context, listOf(uri), password = password)
    }

    fun openArchiveVolumes(
        context: Context,
        uris: List<Uri>,
        password: String? = null
    ): ArchiveReader {
        return openArchiveVolumesAuto(
            context = context,
            uris = uris,
            explicitPassword = password,
            savedPassword = null,
            passwordBook = emptyList()
        ).reader
    }

    /**
     * Opens single/split/multi-archive URIs with automatic password trial:
     * 1) Explicit password (if provided by user dialog)
     * 2) Saved per-archive password (if available) or unencrypted fast path
     * 3) Common Password Book entries tried sequentially without re-copying archive files
     */
    fun openArchiveVolumesAuto(
        context: Context,
        uris: List<Uri>,
        explicitPassword: String? = null,
        savedPassword: String? = null,
        passwordBook: List<String> = emptyList()
    ): OpenArchiveResult {
        require(uris.isNotEmpty()) { "未选择压缩包文件" }

        // If a single file:// URI points to a split part, try auto-discovering siblings in the same directory
        if (uris.size == 1 && uris[0].scheme == "file" && uris[0].path != null) {
            val singleFile = File(uris[0].path!!)
            if (singleFile.exists() && singleFile.canRead()) {
                val discovered = discoverLocalSiblingVolumes(singleFile)
                if (discovered.size > 1) {
                    val resolved = SplitVolumeHelper.resolveSelection(discovered) { it.name }
                    val displayName = "${resolved.displayName} (${resolved.orderedItems.size}卷)"
                    val plan = ResolvedArchivePlan(
                        displayName = displayName,
                        isMultiArchiveCollection = false,
                        groups = listOf(resolved)
                    )
                    return openPreparedPlanAuto(
                        plan = plan,
                        fileFor = { it },
                        explicitPassword = explicitPassword,
                        savedPassword = savedPassword,
                        passwordBook = passwordBook
                    )
                }
            }
        }

        val plan = try {
            SplitVolumeHelper.resolveSelectionOrCollection(uris) { uri -> resolveDisplayName(context, uri) }
        } catch (e: IllegalArgumentException) {
            throw IncompleteSplitArchiveException(e.message ?: "分卷文件不完整，请将所有分卷一并选中")
        }

        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME)
        val uriToLocal = LinkedHashMap<Uri, File>()
        // Most local document providers expose a seekable file. Keep the descriptor
        // alive with the reader instead of copying the entire archive before page one.
        if (uris.size == 1 && uris[0].scheme == "content" && plan.groups.single().kind == SplitKind.SINGLE) {
            val password = explicitPassword ?: savedPassword?.takeIf { it.isNotEmpty() }
            val stream = runCatching {
                context.contentResolver.openFileDescriptor(uris[0], "r")?.let {
                    ParcelFileDescriptor.AutoCloseInputStream(it)
                }
            }.getOrNull()
            if (stream != null) {
                val direct = tryOpenDirect(stream, plan.displayName, password) { pipe ->
                    // A provider may only allow opening its pipe once.
                    uriToLocal[uris[0]] = ensureLocalFile(context, cacheDir, uris[0], plan.displayName, pipe)
                }
                direct?.let {
                    return OpenArchiveResult(it, password, matchedFromPasswordBook = false)
                }
            }
        }

        for (group in plan.groups) {
            group.orderedItems.forEachIndexed { idx, uri ->
                val name = group.orderedNames[idx]
                uriToLocal.getOrPut(uri) { ensureLocalFile(context, cacheDir, uri, name) }
            }
        }
        pruneOldCaches(cacheDir, keepFiles = uriToLocal.values.toSet())

        return openPreparedPlanAuto(
            plan = plan,
            fileFor = { uriToLocal[it]!! },
            explicitPassword = explicitPassword,
            savedPassword = savedPassword,
            passwordBook = passwordBook
        )
    }

    internal fun tryOpenDirect(
        stream: InputStream,
        name: String,
        password: String?,
        onNonSeekable: (InputStream) -> Unit = {}
    ): ArchiveReader? {
        // Check both size and seek before reading any bytes from a one-shot provider.
        if (stream !is FileInputStream || !canSeek(stream)) {
            stream.use(onNonSeekable)
            return null
        }
        val channel = stream.channel
        var transferred = false
        try {
            val magic = ByteArray(6)
            val count = runCatching { stream.read(magic) }.getOrNull() ?: return null
            if (count <= 0) return null
            // Some pipes report a size and accept position(0) but never advance
            // the file position. Preserve the probe for a one-shot provider.
            val rewound = runCatching {
                channel.position() == count.toLong() && channel.position(0).position() == 0L
            }.getOrDefault(false)
            if (!rewound) {
                onNonSeekable(SequenceInputStream(ByteArrayInputStream(magic, 0, count), stream))
                return null
            }
            if (count < 4) return null
            val reader = try {
                when {
                    isZipSplitMagic(magic) || isGzipMagic(magic) || isRarMagic(magic) -> return null
                    isZipMagic(magic) -> {
                        val zip = ZipArchiveReader(channel, name, listOf(stream))
                        if (zip.hasEncryptedImages) {
                            zip.close()
                            return null
                        }
                        zip
                    }
                    isSevenZMagic(magic) -> SevenZArchiveReader.open(channel, name, password, listOf(stream))
                    name.endsWith(".tar", ignoreCase = true) -> TarArchiveReader(stream, name)
                    else -> return null
                }
            } catch (_: Exception) {
                return null
            }
            transferred = true
            return reader
        } finally {
            if (!transferred) runCatching { stream.close() }
        }
    }

    private fun canSeek(stream: FileInputStream): Boolean = try {
        val channel = stream.channel
        channel.size() > 0L && channel.position(0).position() == 0L
    } catch (_: Exception) {
        false
    }

    private fun <T> openPreparedPlanAuto(
        plan: ResolvedArchivePlan<T>,
        fileFor: (T) -> File,
        explicitPassword: String?,
        savedPassword: String?,
        passwordBook: List<String>
    ): OpenArchiveResult {
        if (explicitPassword != null) {
            val reader = openPreparedPlanWithPassword(plan, fileFor, explicitPassword)
            return OpenArchiveResult(
                reader = reader,
                matchedPassword = explicitPassword,
                matchedFromPasswordBook = false
            )
        }

        // First attempt: saved per-archive password (if any) or unencrypted (null)
        val firstPassword = savedPassword?.takeIf { it.isNotEmpty() }
        try {
            val reader = openPreparedPlanWithPassword(plan, fileFor, firstPassword)
            return OpenArchiveResult(
                reader = reader,
                matchedPassword = firstPassword,
                matchedFromPasswordBook = false
            )
        } catch (firstErr: ArchivePasswordRequiredException) {
            // Try common passwords from Password Book in order
            val candidates = passwordBook
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != firstPassword }
                .distinct()

            for (candidate in candidates) {
                try {
                    val reader = openPreparedPlanWithPassword(plan, fileFor, candidate)
                    return OpenArchiveResult(
                        reader = reader,
                        matchedPassword = candidate,
                        matchedFromPasswordBook = true
                    )
                } catch (_: ArchivePasswordRequiredException) {
                    // Wrong candidate, continue trying next password in book
                }
            }

            if (candidates.isNotEmpty()) {
                throw ArchivePasswordRequiredException(
                    isWrongPassword = false,
                    message = "已自动尝试密码本中的 ${candidates.size} 个常用密码均未匹配，请手动输入密码"
                )
            }
            throw firstErr
        }
    }

    private fun <T> openPreparedPlanWithPassword(
        plan: ResolvedArchivePlan<T>,
        fileFor: (T) -> File,
        password: String?
    ): ArchiveReader {
        // Single archive or single split-volume archive
        if (!plan.isMultiArchiveCollection && plan.groups.size == 1) {
            val resolved = plan.groups[0]
            val localFiles = resolved.orderedItems.map(fileFor)
            val displayName = plan.displayName

            if (localFiles.size == 1 && resolved.kind != SplitKind.SINGLE) {
                return try {
                    openLocalFiles(
                        files = localFiles,
                        baseName = resolved.displayName,
                        displayName = displayName,
                        kind = resolved.kind,
                        orderedNames = resolved.orderedNames,
                        password = password
                    )
                } catch (e: ArchivePasswordRequiredException) {
                    throw e
                } catch (_: Throwable) {
                    throw IncompleteSplitArchiveException(
                        "检测到分卷文件“${resolved.orderedNames[0]}”，请使用“多选分卷”或“从文件夹打开”选中同一组全部分卷。"
                    )
                }
            }

            return openLocalFiles(
                files = localFiles,
                baseName = resolved.displayName,
                displayName = displayName,
                kind = resolved.kind,
                orderedNames = resolved.orderedNames,
                password = password
            )
        }

        // Multi-archive collection: open each archive in natural order and merge seamlessly
        val openedReaders = ArrayList<ArchiveReader>(plan.groups.size)
        try {
            for (group in plan.groups) {
                val localFiles = group.orderedItems.map(fileFor)
                val subDisplay = if (localFiles.size > 1) {
                    "${group.displayName} (${localFiles.size}卷)"
                } else {
                    group.displayName
                }
                val subReader = openLocalFiles(
                    files = localFiles,
                    baseName = group.displayName,
                    displayName = subDisplay,
                    kind = group.kind,
                    orderedNames = group.orderedNames,
                    password = password
                )
                openedReaders.add(subReader)
            }
            return MergedArchiveReader(openedReaders, plan.displayName)
        } catch (e: Throwable) {
            openedReaders.forEach { runCatching { it.close() } }
            throw e
        }
    }

    /**
     * Pure local-file multi-selection entrypoint with optional password book auto-trial.
     */
    fun openLocalSelection(
        files: List<File>,
        password: String? = null
    ): ArchiveReader {
        return openLocalSelectionAuto(
            files = files,
            explicitPassword = password,
            savedPassword = null,
            passwordBook = emptyList()
        ).reader
    }

    fun openLocalSelectionAuto(
        files: List<File>,
        explicitPassword: String? = null,
        savedPassword: String? = null,
        passwordBook: List<String> = emptyList()
    ): OpenArchiveResult {
        val plan = SplitVolumeHelper.resolveSelectionOrCollection(files) { it.name }
        return openPreparedPlanAuto(
            plan = plan,
            fileFor = { it },
            explicitPassword = explicitPassword,
            savedPassword = savedPassword,
            passwordBook = passwordBook
        )
    }

    /**
     * Pure local-file entrypoint supporting single, multi-volume, and password-protected archives.
     */
    fun openLocalFiles(
        files: List<File>,
        baseName: String,
        displayName: String,
        kind: SplitKind,
        orderedNames: List<String> = files.map { it.name },
        password: String? = null
    ): ArchiveReader {
        require(files.isNotEmpty()) { "压缩包文件列表为空" }

        val firstMagic = readMagicBytes(files[0])
        val lowerBase = baseName.lowercase()

        // 1. Classic ZIP split (.z01, .z02, ..., .zip)
        if (kind == SplitKind.ZIP_SPLIT) {
            return openMultiZipReader(
                files = files,
                orderedNames = orderedNames,
                displayName = displayName,
                preferZipSplitChannel = isZipSplitMagic(firstMagic),
                password = password
            )
        }

        // 2. RAR multi-volume (.part1.rar / .rar + .r00)
        if (kind == SplitKind.RAR_PART || kind == SplitKind.RAR_OLD) {
            checkNotRar5(firstMagic)
            return RarArchiveReader(files, displayName, password = password)
        }

        // 3. Single file fast path
        if (files.size == 1) {
            return createSingleFileReader(files[0], lowerBase, displayName, firstMagic, password)
        }

        // 4. Generic numeric split (.7z.001, .zip.001, .tar.001, .tar.gz.001, .rar.001, .001)
        if (isZipSplitMagic(firstMagic)) {
            return openMultiZipReader(
                files = files,
                orderedNames = orderedNames,
                displayName = displayName,
                preferZipSplitChannel = true,
                password = password
            )
        }
        if (isZipMagic(firstMagic)) {
            return openMultiZipReader(
                files = files,
                orderedNames = orderedNames,
                displayName = displayName,
                preferZipSplitChannel = false,
                password = password
            )
        }
        if (isSevenZMagic(firstMagic)) {
            val (channel, closeables) = openConcatSeekableChannel(files)
            return SevenZArchiveReader.open(channel, displayName, password = password, extraCloseables = closeables)
        }
        if (isRarMagic(firstMagic)) {
            checkNotRar5(firstMagic)
            val merged = mergeFilesToTemp(files, ".rar")
            return try {
                RarArchiveReader(listOf(merged), displayName, password = password, extraCleanupFiles = listOf(merged))
            } catch (e: Throwable) {
                runCatching { merged.delete() }
                throw e
            }
        }
        if (isGzipMagic(firstMagic)) {
            return TarArchiveReader(files, displayName, isGzip = true)
        }

        return when {
            lowerBase.endsWith(".zip") || lowerBase.endsWith(".cbz") -> {
                openMultiZipReader(
                    files = files,
                    orderedNames = orderedNames,
                    displayName = displayName,
                    preferZipSplitChannel = false,
                    password = password
                )
            }

            lowerBase.endsWith(".7z") || lowerBase.endsWith(".cb7") -> {
                val (channel, closeables) = openConcatSeekableChannel(files)
                SevenZArchiveReader.open(channel, displayName, password = password, extraCloseables = closeables)
            }

            lowerBase.endsWith(".tar.gz") || lowerBase.endsWith(".tgz") -> {
                TarArchiveReader(files, displayName, isGzip = true)
            }

            lowerBase.endsWith(".tar") -> {
                TarArchiveReader(files, displayName, isGzip = false)
            }

            lowerBase.endsWith(".rar") || lowerBase.endsWith(".cbr") -> {
                val merged = mergeFilesToTemp(files, ".rar")
                try {
                    RarArchiveReader(listOf(merged), displayName, password = password, extraCleanupFiles = listOf(merged))
                } catch (e: Throwable) {
                    runCatching { merged.delete() }
                    throw e
                }
            }

            else -> {
                try {
                    openMultiZipReader(
                        files = files,
                        orderedNames = orderedNames,
                        displayName = displayName,
                        preferZipSplitChannel = false,
                        password = password
                    )
                } catch (e: ArchivePasswordRequiredException) {
                    throw e
                } catch (_: Throwable) {
                    throw IllegalStateException("无法识别该分卷压缩包格式，请确认全部分卷完整且未损坏")
                }
            }
        }
    }

    private fun createSingleFileReader(
        file: File,
        lowerName: String,
        displayName: String,
        magic: ByteArray,
        password: String?
    ): ArchiveReader {
        if (isZipSplitMagic(magic)) {
            throw IncompleteSplitArchiveException(
                "该文件是分卷 ZIP 的片段（$displayName），请将所有分卷文件（.z01/.z02 与 .zip）一并选中打开"
            )
        }
        if (isZipMagic(magic)) {
            return openSingleZipReader(file, displayName, password)
        }
        if (isSevenZMagic(magic)) {
            return SevenZArchiveReader.open(file, displayName, password = password)
        }
        if (isRarMagic(magic)) {
            checkNotRar5(magic)
            return RarArchiveReader(file, displayName, password = password)
        }
        if (isGzipMagic(magic)) {
            return TarArchiveReader(file, displayName, isGzip = true)
        }

        return when {
            lowerName.endsWith(".zip") || lowerName.endsWith(".cbz") -> openSingleZipReader(file, displayName, password)
            lowerName.endsWith(".7z") || lowerName.endsWith(".cb7") -> SevenZArchiveReader.open(file, displayName, password = password)
            lowerName.endsWith(".rar") || lowerName.endsWith(".cbr") -> RarArchiveReader(file, displayName, password = password)
            lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz") -> TarArchiveReader(file, displayName, isGzip = true)
            lowerName.endsWith(".tar") -> TarArchiveReader(file, displayName, isGzip = false)
            else -> {
                try {
                    openSingleZipReader(file, displayName, password)
                } catch (e: ArchivePasswordRequiredException) {
                    throw e
                } catch (_: Throwable) {
                    throw IllegalStateException("不支持的压缩包格式，请选择 ZIP / CBZ / 7Z / RAR / TAR 或对应分卷文件")
                }
            }
        }
    }

    private fun openSingleZipReader(
        file: File,
        displayName: String,
        password: String?
    ): ArchiveReader {
        val plainReader = ZipArchiveReader(file, displayName)
        if (!plainReader.hasEncryptedImages) {
            return plainReader
        }
        plainReader.close()
        if (password.isNullOrEmpty()) {
            throw ArchivePasswordRequiredException(
                isWrongPassword = false,
                message = "该 ZIP 压缩包已加密，请输入密码"
            )
        }
        return EncryptedZipArchiveReader(file, displayName, password)
    }

    private fun openMultiZipReader(
        files: List<File>,
        orderedNames: List<String>,
        displayName: String,
        preferZipSplitChannel: Boolean,
        password: String?
    ): ArchiveReader {
        val plainReader = openPlainMultiZipReader(files, displayName, preferZipSplitChannel)
        if (!plainReader.hasEncryptedImages) {
            return plainReader
        }
        plainReader.close()

        if (password.isNullOrEmpty()) {
            throw ArchivePasswordRequiredException(
                isWrongPassword = false,
                message = "该分卷 ZIP 压缩包已加密，请输入密码"
            )
        }

        return if (preferZipSplitChannel) {
            // Classic .z01/.z02/.zip split: ensure files share original split names in one directory for zip4j
            val (lastZipFile, cleanupDirs) = prepareZip4jSplitFiles(files, orderedNames)
            EncryptedZipArchiveReader(lastZipFile, displayName, password, cleanupTargets = cleanupDirs)
        } else {
            // Numeric byte-split .zip.001/.zip.002: merge into a temp .zip for zip4j decryption
            val merged = mergeFilesToTemp(files, ".zip")
            EncryptedZipArchiveReader(merged, displayName, password, cleanupTargets = listOf(merged))
        }
    }

    private fun openPlainMultiZipReader(
        files: List<File>,
        displayName: String,
        preferZipSplitChannel: Boolean
    ): ZipArchiveReader {
        if (preferZipSplitChannel) {
            val attempt = runCatching {
                val (channel, closeables) = openZipSplitChannel(files)
                try {
                    ZipArchiveReader(channel, displayName, closeables)
                } catch (e: Throwable) {
                    runCatching { channel.close() }
                    closeables.forEach { runCatching { it.close() } }
                    throw e
                }
            }
            if (attempt.isSuccess) return attempt.getOrThrow()
        }

        val (channel, closeables) = openConcatSeekableChannel(files)
        return try {
            ZipArchiveReader(channel, displayName, closeables)
        } catch (e: Throwable) {
            runCatching { channel.close() }
            closeables.forEach { runCatching { it.close() } }
            throw e
        }
    }

    /**
     * zip4j locates split segments (.z01, .z02, ..., .zip) by matching filenames in the same folder.
     * If files are already named properly in the same directory, use them directly; otherwise stage them
     * under a temporary directory with their original split names.
     */
    private fun prepareZip4jSplitFiles(
        files: List<File>,
        orderedNames: List<String>
    ): Pair<File, List<File>> {
        val sameParent = files.map { it.parentFile?.absolutePath }.distinct().size == 1
        val namesMatch = files.size == orderedNames.size &&
            files.indices.all { files[it].name.equals(orderedNames[it], ignoreCase = true) }
        if (sameParent && namesMatch) {
            return files.last() to emptyList()
        }

        val parent = files[0].parentFile ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        val stageDir = File(parent, "z4j_split_${System.currentTimeMillis()}").apply { mkdirs() }
        var lastFile = files.last()
        for (i in files.indices) {
            val safeName = orderedNames.getOrElse(i) { files[i].name }
                .substringAfterLast('/').substringAfterLast('\\')
            val dest = File(stageDir, safeName)
            files[i].copyTo(dest, overwrite = true)
            if (i == files.lastIndex) {
                lastFile = dest
            }
        }
        return lastFile to listOf(stageDir)
    }

    /**
     * API 24-safe: builds SeekableByteChannels via RandomAccessFile.channel instead of java.nio.file.Files.
     */
    internal fun openConcatSeekableChannel(files: List<File>): Pair<SeekableByteChannel, List<Closeable>> {
        require(files.isNotEmpty()) { "压缩包文件列表为空" }
        val rafs = ArrayList<RandomAccessFile>(files.size)
        val channels = ArrayList<SeekableByteChannel>(files.size)
        try {
            for (f in files) {
                val raf = RandomAccessFile(f, "r")
                rafs.add(raf)
                channels.add(raf.channel)
            }
            val combined: SeekableByteChannel = if (channels.size == 1) {
                channels[0]
            } else {
                MultiReadOnlySeekableByteChannel(channels)
            }
            return combined to rafs
        } catch (e: Throwable) {
            rafs.forEach { runCatching { it.close() } }
            throw e
        }
    }

    private fun openZipSplitChannel(files: List<File>): Pair<SeekableByteChannel, List<Closeable>> {
        val rafs = ArrayList<RandomAccessFile>(files.size)
        val channels = ArrayList<SeekableByteChannel>(files.size)
        try {
            for (f in files) {
                val raf = RandomAccessFile(f, "r")
                rafs.add(raf)
                channels.add(raf.channel)
            }
            val splitChannel = ZipSplitReadOnlySeekableByteChannel(channels)
            return splitChannel to rafs
        } catch (e: Throwable) {
            rafs.forEach { runCatching { it.close() } }
            throw e
        }
    }

    private fun mergeFilesToTemp(files: List<File>, suffix: String): File {
        val parent = files[0].parentFile ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        val merged = File(parent, "merged_${System.currentTimeMillis()}$suffix")
        merged.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            for (part in files) {
                FileInputStream(part).use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                }
            }
        }
        return merged
    }

    private fun discoverLocalSiblingVolumes(singleFile: File): List<File> {
        val dir = singleFile.parentFile ?: return listOf(singleFile)
        val siblings = dir.listFiles()?.filter { it.isFile && it.canRead() } ?: return listOf(singleFile)
        val groups = SplitVolumeHelper.groupDirectoryArchives(siblings, { it.name }, { it.length() })
        val matched = groups.firstOrNull { group ->
            group.items.any { it.absolutePath == singleFile.absolutePath }
        }
        return matched?.items ?: listOf(singleFile)
    }

    private fun ensureLocalFile(
        context: Context,
        cacheDir: File,
        uri: Uri,
        displayName: String,
        pipe: InputStream? = null
    ): File {
        if (uri.scheme == "file" && uri.path != null) {
            val direct = File(uri.path!!)
            if (direct.exists() && direct.canRead()) {
                return direct
            }
        }

        val expectedSize = queryFileSize(context, uri)
        val hashKey = sha256("${uri}_${expectedSize}")
        val ext = displayName.substringAfterLast('.', "part").lowercase()
            .replace(Regex("[^a-z0-9]"), "").ifEmpty { "part" }
        val targetFile = File(cacheDir, "${hashKey.take(24)}.$ext")

        if (targetFile.exists() && targetFile.length() > 0 && (expectedSize <= 0 || targetFile.length() == expectedSize)) {
            targetFile.setLastModified(System.currentTimeMillis())
            return targetFile
        }

        if (pipe != null) return cacheArchive(pipe, targetFile)
        return context.contentResolver.openInputStream(uri)?.use { cacheArchive(it, targetFile) }
            ?: throw IllegalStateException("无法读取文件“$displayName”，可能权限已失效或文件已被移除")
    }

    internal fun cacheArchive(input: InputStream, targetFile: File): File {
        val cacheDir = targetFile.parentFile
        cacheDir?.mkdirs()
        val tmpFile = File.createTempFile("archive_", ".tmp", cacheDir)
        try {
            tmpFile.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
            if (!tmpFile.renameTo(targetFile)) tmpFile.copyTo(targetFile, overwrite = true)
        } finally {
            tmpFile.delete()
        }
        return targetFile
    }

    private fun queryFileSize(context: Context, uri: Uri): Long {
        if (uri.scheme != "content") return -1L
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else -1L
                    } else -1L
                } ?: -1L
        }.getOrDefault(-1L)
    }

    private fun pruneOldCaches(cacheDir: File, keepFiles: Set<File>) {
        val keepPaths = keepFiles.map { it.absolutePath }.toSet()
        val extraKeep = (MIN_CACHED_FILES - keepPaths.size).coerceAtLeast(2)
        val others = cacheDir.listFiles()
            ?.filter { it.isFile && !it.name.startsWith("archive_") && it.absolutePath !in keepPaths }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        others.drop(extraKeep).forEach { runCatching { it.delete() } }
    }

    private fun readMagicBytes(file: File): ByteArray {
        val buf = ByteArray(16)
        val count = FileInputStream(file).use { it.read(buf) }.coerceAtLeast(0)
        return buf.copyOf(count)
    }

    private fun isZipMagic(magic: ByteArray): Boolean {
        return magic.size >= 4 && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte()
    }

    private fun isZipSplitMagic(magic: ByteArray): Boolean {
        return magic.size >= 4 &&
            magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
            magic[2] == 0x07.toByte() && magic[3] == 0x08.toByte()
    }

    private fun isSevenZMagic(magic: ByteArray): Boolean {
        return magic.size >= 6 &&
            magic[0] == 0x37.toByte() && magic[1] == 0x7A.toByte() &&
            magic[2] == 0xBC.toByte() && magic[3] == 0xAF.toByte() &&
            magic[4] == 0x27.toByte() && magic[5] == 0x1C.toByte()
    }

    private fun isRarMagic(magic: ByteArray): Boolean {
        return magic.size >= 6 &&
            magic[0] == 0x52.toByte() && magic[1] == 0x61.toByte() &&
            magic[2] == 0x72.toByte() && magic[3] == 0x21.toByte() &&
            magic[4] == 0x1A.toByte() && magic[5] == 0x07.toByte()
    }

    private fun checkNotRar5(magic: ByteArray) {
        if (magic.size >= 8 && isRarMagic(magic) && magic[6] == 0x01.toByte() && magic[7] == 0x00.toByte()) {
            throw IllegalStateException("检测到 RAR5 格式，暂仅支持 RAR4 / ZIP / CBZ / 7Z / TAR 及对应分卷格式")
        }
    }

    private fun isGzipMagic(magic: ByteArray): Boolean {
        return magic.size >= 2 && magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte()
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
