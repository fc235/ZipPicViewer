package com.fc.zippicviewer.archive

import com.fc.zippicviewer.model.ImageEntry
import com.github.junrar.Archive
import com.github.junrar.exception.RarException
import com.github.junrar.rarfile.FileHeader
import com.github.junrar.volume.FileVolume
import com.github.junrar.volume.Volume
import com.github.junrar.volume.VolumeManager
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.FileHeader as Zip4jFileHeader
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.util.Collections

class ArchivePasswordRequiredException(
    val isWrongPassword: Boolean,
    message: String
) : IllegalStateException(message)

interface ArchiveReader : Closeable {
    val archiveName: String
    fun listImages(): List<ImageEntry>
    fun readEntryBytes(entry: ImageEntry): ByteArray?
}

object ImageFileFilter {
    private val supportedExtensions = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif"
    )

    fun isSupportedImage(path: String): Boolean {
        val normalized = path.replace('\\', '/')
        if (normalized.endsWith("/")) return false
        val segments = normalized.split('/')
        for (seg in segments) {
            if (seg.equals("__MACOSX", ignoreCase = true)) return false
        }
        val fileName = segments.lastOrNull().orEmpty()
        if (fileName.isEmpty() || fileName.startsWith(".")) return false
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return false
        val ext = fileName.substring(dot + 1).lowercase()
        return ext in supportedExtensions
    }

    fun splitPath(path: String): Pair<String, String> {
        val normalized = path.replace('\\', '/').trimStart('/')
        val slash = normalized.lastIndexOf('/')
        return if (slash >= 0) {
            normalized.substring(0, slash) to normalized.substring(slash + 1)
        } else {
            "" to normalized
        }
    }
}

class ZipArchiveReader private constructor(
    private val zipFile: ZipFile,
    override val archiveName: String,
    private val extraCloseables: List<Closeable>
) : ArchiveReader {

    constructor(file: File, archiveName: String) : this(
        zipFile = ZipFile.Builder().setFile(file).get(),
        archiveName = archiveName,
        extraCloseables = emptyList()
    )

    constructor(
        channel: SeekableByteChannel,
        archiveName: String,
        extraCloseables: List<Closeable> = emptyList()
    ) : this(
        zipFile = ZipFile.Builder().setSeekableByteChannel(channel).get(),
        archiveName = archiveName,
        extraCloseables = listOf(channel) + extraCloseables
    )

    private val lock = Any()
    private val entryMap = LinkedHashMap<String, ZipArchiveEntry>()
    private val images: List<ImageEntry>
    val hasEncryptedImages: Boolean

    init {
        val list = ArrayList<ImageEntry>()
        var encryptedFound = false
        val enumEntries = zipFile.entries
        var index = 0
        while (enumEntries.hasMoreElements()) {
            val ze = enumEntries.nextElement()
            if (ze.isDirectory) continue
            val decodedPath = decodeZipEntryName(ze)
            if (!ImageFileFilter.isSupportedImage(decodedPath)) continue
            if (ze.generalPurposeBit.usesEncryption()) {
                encryptedFound = true
            }
            val id = "${index}_$decodedPath"
            entryMap[id] = ze
            val (folder, name) = ImageFileFilter.splitPath(decodedPath)
            val modTime = ze.lastModifiedDate?.time ?: ze.time.takeIf { it > 0L } ?: 0L
            list.add(
                ImageEntry(
                    id = id,
                    displayPath = decodedPath,
                    name = name,
                    folder = folder,
                    size = ze.size.coerceAtLeast(0L),
                    lastModified = modTime,
                    archiveIndex = index
                )
            )
            index++
        }
        images = list
        hasEncryptedImages = encryptedFound
    }

    override fun listImages(): List<ImageEntry> = images

    override fun readEntryBytes(entry: ImageEntry): ByteArray? {
        val ze = entryMap[entry.id] ?: return null
        return synchronized(lock) {
            zipFile.getInputStream(ze).use { input ->
                input.readBytes()
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            runCatching { zipFile.close() }
            extraCloseables.forEach { runCatching { it.close() } }
        }
    }

    companion object {
        internal val gbkCharset: Charset = runCatching {
            Charset.forName("GB18030")
        }.getOrElse {
            runCatching { Charset.forName("GBK") }.getOrDefault(StandardCharsets.UTF_8)
        }

        private fun decodeZipEntryName(entry: ZipArchiveEntry): String {
            if (entry.generalPurposeBit.usesUTF8ForNames()) {
                return entry.name
            }
            val raw = entry.rawName ?: return entry.name
            return try {
                StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString()
            } catch (_: Exception) {
                String(raw, gbkCharset)
            }
        }
    }
}

/**
 * Supports password-protected ZIP archives (ZipCrypto & WinZip AES-128/192/256),
 * including single-file and split ZIP volumes via zip4j.
 */
class EncryptedZipArchiveReader(
    primaryZipFile: File,
    override val archiveName: String,
    password: String?,
    private val cleanupTargets: List<File> = emptyList()
) : ArchiveReader {

    private val lock = Any()
    private val zip4jFile: net.lingala.zip4j.ZipFile
    private val headerMap = LinkedHashMap<String, Zip4jFileHeader>()
    private val probeCache = HashMap<String, ByteArray>()
    private val images: List<ImageEntry>

    init {
        val zf = if (!password.isNullOrEmpty()) {
            net.lingala.zip4j.ZipFile(primaryZipFile, password.toCharArray())
        } else {
            net.lingala.zip4j.ZipFile(primaryZipFile)
        }
        zip4jFile = zf

        try {
            var headers = zf.fileHeaders
            // If non-UTF8 entries decoded with replacement characters, switch charset to GB18030/GBK
            if (headers.any { !it.isFileNameUTF8Encoded && it.fileName.contains('\uFFFD') }) {
                zf.charset = ZipArchiveReader.gbkCharset
                headers = zf.fileHeaders
            }

            val list = ArrayList<ImageEntry>()
            var firstEncryptedId: String? = null
            var index = 0
            for (fh in headers) {
                if (fh.isDirectory) continue
                val path = fh.fileName.orEmpty().replace('\\', '/')
                if (!ImageFileFilter.isSupportedImage(path)) continue
                val id = "${index}_$path"
                headerMap[id] = fh
                if (fh.isEncrypted && firstEncryptedId == null) {
                    firstEncryptedId = id
                }
                val (folder, name) = ImageFileFilter.splitPath(path)
                val modTime = fh.lastModifiedTimeEpoch.takeIf { it > 0L } ?: 0L
                list.add(
                    ImageEntry(
                        id = id,
                        displayPath = path,
                        name = name,
                        folder = folder,
                        size = fh.uncompressedSize.coerceAtLeast(0L),
                        lastModified = modTime,
                        archiveIndex = index
                    )
                )
                index++
            }

            if (firstEncryptedId != null) {
                if (password.isNullOrEmpty()) {
                    throw ArchivePasswordRequiredException(
                        isWrongPassword = false,
                        message = "该 ZIP 压缩包已加密，请输入密码"
                    )
                }
                // Upfront password verification by reading & validating the first encrypted image
                val firstHeader = headerMap[firstEncryptedId]!!
                val verifiedBytes = try {
                    zf.getInputStream(firstHeader).use { it.readBytes() }
                } catch (e: ZipException) {
                    if (isZipPasswordError(e)) {
                        throw ArchivePasswordRequiredException(
                            isWrongPassword = true,
                            message = "密码错误，请重新输入"
                        )
                    }
                    throw e
                } catch (e: IOException) {
                    if (isZipPasswordError(e)) {
                        throw ArchivePasswordRequiredException(
                            isWrongPassword = true,
                            message = "密码错误，请重新输入"
                        )
                    }
                    throw e
                }
                probeCache[firstEncryptedId] = verifiedBytes
            }

            images = list
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    override fun listImages(): List<ImageEntry> = images

    override fun readEntryBytes(entry: ImageEntry): ByteArray? {
        probeCache.remove(entry.id)?.let { return it }
        val fh = headerMap[entry.id] ?: return null
        return synchronized(lock) {
            zip4jFile.getInputStream(fh).use { input ->
                input.readBytes()
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            runCatching { zip4jFile.close() }
            cleanupTargets.forEach { target ->
                runCatching {
                    if (target.isDirectory) target.deleteRecursively() else target.delete()
                }
            }
        }
    }

    private fun isZipPasswordError(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is ZipException) {
                if (cur.type == ZipException.Type.WRONG_PASSWORD ||
                    cur.type == ZipException.Type.CHECKSUM_MISMATCH
                ) {
                    return true
                }
            }
            val msg = cur.message?.lowercase().orEmpty()
            if ("wrong password" in msg || "invalid password" in msg ||
                "mac" in msg || "crc" in msg || "checksum" in msg || "decrypt" in msg
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }
}

class SevenZArchiveReader private constructor(
    private val sevenZFile: SevenZFile,
    override val archiveName: String,
    password: String?,
    private val extraCloseables: List<Closeable>
) : ArchiveReader {

    private val lock = Any()
    private val entryMap = LinkedHashMap<String, SevenZArchiveEntry>()
    private val probeCache = HashMap<String, ByteArray>()
    private val images: List<ImageEntry>

    init {
        try {
            val list = ArrayList<ImageEntry>()
            var index = 0
            for (ze in sevenZFile.entries) {
                if (ze.isDirectory) continue
                val path = ze.name ?: continue
                if (!ImageFileFilter.isSupportedImage(path)) continue
                val id = "${index}_$path"
                entryMap[id] = ze
                val (folder, name) = ImageFileFilter.splitPath(path)
                val modTime = if (ze.hasLastModifiedDate) ze.lastModifiedDate.time else 0L
                list.add(
                    ImageEntry(
                        id = id,
                        displayPath = path,
                        name = name,
                        folder = folder,
                        size = ze.size.coerceAtLeast(0L),
                        lastModified = modTime,
                        archiveIndex = index
                    )
                )
                index++
            }

            // Upfront probe on first image so content-only encrypted 7z prompts for password immediately
            val firstEntry = list.firstOrNull()
            if (firstEntry != null) {
                val ze = entryMap[firstEntry.id]!!
                val verified = try {
                    sevenZFile.getInputStream(ze).use { it.readBytes() }
                } catch (e: Throwable) {
                    throw translateSevenZPasswordError(e, hasPassword = !password.isNullOrEmpty())
                }
                probeCache[firstEntry.id] = verified
            }

            images = list
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    override fun listImages(): List<ImageEntry> = images

    override fun readEntryBytes(entry: ImageEntry): ByteArray? {
        probeCache.remove(entry.id)?.let { return it }
        val ze = entryMap[entry.id] ?: return null
        return synchronized(lock) {
            sevenZFile.getInputStream(ze).use { input ->
                input.readBytes()
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            runCatching { sevenZFile.close() }
            extraCloseables.forEach { runCatching { it.close() } }
        }
    }

    companion object {
        fun open(file: File, archiveName: String, password: String? = null): SevenZArchiveReader {
            val sz = try {
                val builder = SevenZFile.Builder().setFile(file)
                if (!password.isNullOrEmpty()) {
                    builder.setPassword(password.toCharArray())
                }
                builder.get()
            } catch (e: Throwable) {
                throw translateSevenZPasswordError(e, hasPassword = !password.isNullOrEmpty())
            }
            return SevenZArchiveReader(sz, archiveName, password, emptyList())
        }

        fun open(
            channel: SeekableByteChannel,
            archiveName: String,
            password: String? = null,
            extraCloseables: List<Closeable> = emptyList()
        ): SevenZArchiveReader {
            val allCloseables = listOf(channel) + extraCloseables
            val sz = try {
                val builder = SevenZFile.Builder().setSeekableByteChannel(channel)
                if (!password.isNullOrEmpty()) {
                    builder.setPassword(password.toCharArray())
                }
                builder.get()
            } catch (e: Throwable) {
                allCloseables.forEach { runCatching { it.close() } }
                throw translateSevenZPasswordError(e, hasPassword = !password.isNullOrEmpty())
            }
            return SevenZArchiveReader(sz, archiveName, password, allCloseables)
        }

        private fun translateSevenZPasswordError(e: Throwable, hasPassword: Boolean): Throwable {
            if (e is ArchivePasswordRequiredException) return e
            var cur: Throwable? = e
            while (cur != null) {
                if (cur is PasswordRequiredException) {
                    return ArchivePasswordRequiredException(
                        isWrongPassword = false,
                        message = "该 7Z 压缩包已加密，请输入密码"
                    )
                }
                if (cur is GeneralSecurityException) {
                    return ArchivePasswordRequiredException(
                        isWrongPassword = hasPassword,
                        message = if (hasPassword) "密码错误，请重新输入" else "该 7Z 压缩包已加密，请输入密码"
                    )
                }
                val msg = cur.message?.lowercase().orEmpty()
                if ("password" in msg || "encrypted" in msg) {
                    return ArchivePasswordRequiredException(
                        isWrongPassword = hasPassword,
                        message = if (hasPassword) "密码错误，请重新输入" else "该 7Z 压缩包已加密，请输入密码"
                    )
                }
                cur = cur.cause
            }
            // When user supplied a password and 7z fails with CRC/corrupted stream, it usually indicates wrong password
            if (hasPassword && e is IOException) {
                return ArchivePasswordRequiredException(
                    isWrongPassword = true,
                    message = "密码错误，请重新输入"
                )
            }
            return e
        }
    }
}

private class IndexedRarVolumeManager(
    private val files: List<File>
) : VolumeManager {
    override fun nextVolume(archive: Archive, lastVolume: Volume?): Volume? {
        if (files.isEmpty()) return null
        if (lastVolume == null) return FileVolume(archive, files[0])
        val lastFile = (lastVolume as? FileVolume)?.file ?: return null
        val idx = files.indexOfFirst { it.absolutePath == lastFile.absolutePath }
        return if (idx >= 0 && idx + 1 < files.size) {
            FileVolume(archive, files[idx + 1])
        } else {
            null
        }
    }
}

class RarArchiveReader(
    files: List<File>,
    override val archiveName: String,
    password: String? = null,
    private val extraCleanupFiles: List<File> = emptyList()
) : ArchiveReader {

    constructor(file: File, archiveName: String, password: String? = null) : this(
        files = listOf(file),
        archiveName = archiveName,
        password = password
    )

    private val lock = Any()
    private val isMultiVolume = files.size > 1
    private val rarArchive: Archive?
    private val headerMap = LinkedHashMap<String, FileHeader>()
    private val probeCache = HashMap<String, ByteArray>()
    private val extractedPathMap = LinkedHashMap<String, String>()
    private val extractedCacheDir: File?
    private val images: List<ImageEntry>

    init {
        require(files.isNotEmpty()) { "RAR 文件列表为空" }
        val hasPassword = !password.isNullOrEmpty()
        val archive = try {
            if (isMultiVolume) {
                Archive(IndexedRarVolumeManager(files), null, password)
            } else if (hasPassword) {
                Archive(files[0], password)
            } else {
                Archive(files[0])
            }
        } catch (e: Throwable) {
            extraCleanupFiles.forEach { runCatching { it.delete() } }
            throw translateRarPasswordError(e, hasPassword)
        }

        if (archive.isEncrypted && !hasPassword) {
            runCatching { archive.close() }
            extraCleanupFiles.forEach { runCatching { it.delete() } }
            throw ArchivePasswordRequiredException(
                isWrongPassword = false,
                message = "该 RAR 压缩包已加密，请输入密码"
            )
        }

        val list = ArrayList<ImageEntry>()
        var index = 0

        if (!isMultiVolume) {
            extractedCacheDir = null
            rarArchive = archive
            try {
                var firstEncryptedId: String? = null
                for (fh in archive.fileHeaders) {
                    if (fh.isDirectory) continue
                    val path = fh.fileName.orEmpty().replace('\\', '/')
                    if (!ImageFileFilter.isSupportedImage(path)) continue
                    val id = "${index}_$path"
                    headerMap[id] = fh
                    if (fh.isEncrypted && firstEncryptedId == null) {
                        firstEncryptedId = id
                    }
                    val (folder, name) = ImageFileFilter.splitPath(path)
                    val modTime = fh.mTime?.time ?: 0L
                    list.add(
                        ImageEntry(
                            id = id,
                            displayPath = path,
                            name = name,
                            folder = folder,
                            size = fh.fullUnpackSize.coerceAtLeast(0L),
                            lastModified = modTime,
                            archiveIndex = index
                        )
                    )
                    index++
                }

                if (firstEncryptedId != null) {
                    if (!hasPassword) {
                        throw ArchivePasswordRequiredException(
                            isWrongPassword = false,
                            message = "该 RAR 压缩包已加密，请输入密码"
                        )
                    }
                    val fh = headerMap[firstEncryptedId]!!
                    val out = ByteArrayOutputStream(fh.fullUnpackSize.toInt().coerceIn(4096, 16 * 1024 * 1024))
                    try {
                        archive.extractFile(fh, out)
                    } catch (e: Throwable) {
                        throw translateRarPasswordError(e, hasPassword = true)
                    }
                    probeCache[firstEncryptedId] = out.toByteArray()
                }
            } catch (e: Throwable) {
                close()
                throw e
            }
        } else {
            val cacheDir = File(
                files[0].parentFile ?: File(System.getProperty("java.io.tmpdir") ?: "."),
                "${files[0].nameWithoutExtension}_rar_split_${System.currentTimeMillis()}"
            ).apply { mkdirs() }
            extractedCacheDir = cacheDir
            rarArchive = null

            try {
                while (true) {
                    val fh = archive.nextFileHeader() ?: break
                    if (fh.isDirectory || fh.isSplitBefore) continue
                    val path = fh.fileName.orEmpty().replace('\\', '/')
                    if (!ImageFileFilter.isSupportedImage(path)) continue
                    if (fh.isEncrypted && !hasPassword) {
                        throw ArchivePasswordRequiredException(
                            isWrongPassword = false,
                            message = "该 RAR 压缩包已加密，请输入密码"
                        )
                    }
                    val id = "${index}_$path"
                    val outFile = File(cacheDir, "img_$index")
                    outFile.outputStream().use { out ->
                        archive.extractFile(fh, out)
                    }
                    extractedPathMap[id] = outFile.absolutePath
                    val (folder, name) = ImageFileFilter.splitPath(path)
                    val modTime = fh.mTime?.time ?: 0L
                    list.add(
                        ImageEntry(
                            id = id,
                            displayPath = path,
                            name = name,
                            folder = folder,
                            size = outFile.length().coerceAtLeast(fh.fullUnpackSize),
                            lastModified = modTime,
                            archiveIndex = index
                        )
                    )
                    index++
                }
            } catch (e: Throwable) {
                runCatching { archive.close() }
                runCatching { cacheDir.deleteRecursively() }
                extraCleanupFiles.forEach { runCatching { it.delete() } }
                throw translateRarPasswordError(e, hasPassword)
            } finally {
                runCatching { archive.close() }
            }
        }
        images = list
    }

    override fun listImages(): List<ImageEntry> = images

    override fun readEntryBytes(entry: ImageEntry): ByteArray? {
        probeCache.remove(entry.id)?.let { return it }
        return synchronized(lock) {
            if (!isMultiVolume) {
                val fh = headerMap[entry.id] ?: return null
                val archive = rarArchive ?: return null
                val out = ByteArrayOutputStream(fh.fullUnpackSize.toInt().coerceIn(4096, 16 * 1024 * 1024))
                archive.extractFile(fh, out)
                out.toByteArray()
            } else {
                val path = extractedPathMap[entry.id] ?: return null
                val f = File(path)
                if (f.exists()) f.readBytes() else null
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            runCatching { rarArchive?.close() }
            runCatching { extractedCacheDir?.deleteRecursively() }
            extraCleanupFiles.forEach { runCatching { it.delete() } }
        }
    }

    private fun translateRarPasswordError(e: Throwable, hasPassword: Boolean): Throwable {
        if (e is ArchivePasswordRequiredException) return e
        var cur: Throwable? = e
        while (cur != null) {
            val msg = cur.message?.lowercase().orEmpty()
            val name = cur.javaClass.simpleName.lowercase()
            if ("password" in msg || "encrypted" in msg || "wrongpassword" in name) {
                return ArchivePasswordRequiredException(
                    isWrongPassword = hasPassword,
                    message = if (hasPassword) "密码错误，请重新输入" else "该 RAR 压缩包已加密，请输入密码"
                )
            }
            if (hasPassword && (cur is RarException || "crc" in msg || "corrupt" in msg)) {
                return ArchivePasswordRequiredException(
                    isWrongPassword = true,
                    message = "密码错误，请重新输入"
                )
            }
            cur = cur.cause
        }
        return e
    }
}

class TarArchiveReader(
    private val files: List<File>,
    override val archiveName: String,
    private val isGzip: Boolean
) : ArchiveReader {

    constructor(file: File, archiveName: String, isGzip: Boolean) : this(listOf(file), archiveName, isGzip)

    private val lock = Any()
    private val entryOffsets = LinkedHashMap<String, String>()
    private val images: List<ImageEntry>
    private val extractedCacheDir: File

    init {
        require(files.isNotEmpty()) { "TAR 文件列表为空" }
        extractedCacheDir = File(
            files[0].parentFile ?: File(System.getProperty("java.io.tmpdir") ?: "."),
            "${files[0].nameWithoutExtension}_tar_cache_${System.currentTimeMillis()}"
        ).apply {
            mkdirs()
        }
        val list = ArrayList<ImageEntry>()
        var index = 0
        openTarStream().use { tis ->
            while (true) {
                val entry = tis.nextEntry ?: break
                if (entry.isDirectory) continue
                val path = entry.name ?: continue
                if (!ImageFileFilter.isSupportedImage(path)) continue
                val id = "${index}_$path"
                val cacheFile = File(extractedCacheDir, "img_$index")
                cacheFile.outputStream().use { out -> tis.copyTo(out) }
                entryOffsets[id] = cacheFile.absolutePath
                val (folder, name) = ImageFileFilter.splitPath(path)
                val modTime = entry.modTime?.time ?: 0L
                list.add(
                    ImageEntry(
                        id = id,
                        displayPath = path,
                        name = name,
                        folder = folder,
                        size = entry.size.coerceAtLeast(0L),
                        lastModified = modTime,
                        archiveIndex = index
                    )
                )
                index++
            }
        }
        images = list
    }

    private fun openTarStream(): TarArchiveInputStream {
        val rawStream: InputStream = if (files.size == 1) {
            BufferedInputStream(FileInputStream(files[0]))
        } else {
            val streams = files.map { FileInputStream(it) }
            BufferedInputStream(SequenceInputStream(Collections.enumeration(streams)))
        }
        val stream = if (isGzip) GzipCompressorInputStream(rawStream) else rawStream
        return TarArchiveInputStream(stream)
    }

    override fun listImages(): List<ImageEntry> = images

    override fun readEntryBytes(entry: ImageEntry): ByteArray? {
        val path = entryOffsets[entry.id] ?: return null
        return synchronized(lock) {
            val f = File(path)
            if (f.exists()) f.readBytes() else null
        }
    }

    override fun close() {
        synchronized(lock) {
            runCatching { extractedCacheDir.deleteRecursively() }
        }
    }
}

/**
 * Combines multiple independent ArchiveReaders (e.g. 文件01.zip + 文件02.zip, 文件第一章.zip + 文件第二章.zip)
 * into a single continuous virtual ArchiveReader. Each sub-archive's name is prefixed to its entries'
 * folder path so SmartEpisodeDetector automatically turns each archive into an episode/chapter!
 */
class MergedArchiveReader(
    private val subReaders: List<ArchiveReader>,
    override val archiveName: String
) : ArchiveReader {

    private data class MappedEntry(
        val reader: ArchiveReader,
        val original: ImageEntry
    )

    private val entryRouting = LinkedHashMap<String, MappedEntry>()
    private val combinedImages: List<ImageEntry>

    init {
        val list = ArrayList<ImageEntry>()
        var globalIndex = 0
        subReaders.forEachIndexed { readerIdx, reader ->
            val chapterLabel = SplitVolumeHelper.stripArchiveExtension(reader.archiveName).trim()
                .ifEmpty { "压缩包 ${readerIdx + 1}" }
            for (orig in reader.listImages()) {
                val mergedId = "arc${readerIdx}_${orig.id}"
                val mergedFolder = if (orig.folder.isBlank()) {
                    chapterLabel
                } else {
                    "$chapterLabel/${orig.folder}"
                }
                val mergedPath = if (orig.displayPath.isBlank()) {
                    "$chapterLabel/${orig.name}"
                } else {
                    "$chapterLabel/${orig.displayPath}"
                }
                entryRouting[mergedId] = MappedEntry(reader, orig)
                list.add(
                    orig.copy(
                        id = mergedId,
                        displayPath = mergedPath,
                        folder = mergedFolder,
                        archiveIndex = globalIndex
                    )
                )
                globalIndex++
            }
        }
        combinedImages = list
    }

    override fun listImages(): List<ImageEntry> = combinedImages

    override fun readEntryBytes(entry: ImageEntry): ByteArray? {
        val mapped = entryRouting[entry.id] ?: return null
        return mapped.reader.readEntryBytes(mapped.original)
    }

    override fun close() {
        subReaders.forEach { runCatching { it.close() } }
    }
}
