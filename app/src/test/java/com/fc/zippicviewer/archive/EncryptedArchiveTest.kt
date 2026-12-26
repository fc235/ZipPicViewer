package com.fc.zippicviewer.archive

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Random

class EncryptedArchiveTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun aes256EncryptedZipPromptsValidatesAndDecrypts() {
        val rng = Random(777L)
        val img1 = ByteArray(14_000).also { rng.nextBytes(it) }
        val img2 = ByteArray(19_000).also { rng.nextBytes(it) }
        val secret = "Pass#2026!"

        val zipFile = File(tempFolder.root, "secret_aes.zip")
        ZipFile(zipFile, secret.toCharArray()).use { zf ->
            zf.addStream(ByteArrayInputStream(img1), aesParams("01.jpg"))
            zf.addStream(ByteArrayInputStream(img2), aesParams("sub/02.png"))
        }

        // A seekable stream must still hand encrypted entries back to zip4j.
        val stream = zipFile.inputStream()
        assertEquals(null, ArchiveRepository.tryOpenDirect(stream, zipFile.name, null))
        assertFalse(stream.channel.isOpen)

        // 1. No password -> prompts password
        try {
            ArchiveRepository.openLocalFiles(
                files = listOf(zipFile),
                baseName = zipFile.name,
                displayName = zipFile.name,
                kind = SplitKind.SINGLE,
                password = null
            )
            fail("Expected ArchivePasswordRequiredException when password missing")
        } catch (e: ArchivePasswordRequiredException) {
            assertFalse(e.isWrongPassword)
        }

        // 2. Wrong password -> signals wrong password
        try {
            ArchiveRepository.openLocalFiles(
                files = listOf(zipFile),
                baseName = zipFile.name,
                displayName = zipFile.name,
                kind = SplitKind.SINGLE,
                password = "wrong_password"
            )
            fail("Expected ArchivePasswordRequiredException when password is wrong")
        } catch (e: ArchivePasswordRequiredException) {
            assertTrue(e.isWrongPassword)
        }

        // 3. Correct password -> decrypts all entries identically
        ArchiveRepository.openLocalFiles(
            files = listOf(zipFile),
            baseName = zipFile.name,
            displayName = zipFile.name,
            kind = SplitKind.SINGLE,
            password = secret
        ).use { reader ->
            val images = reader.listImages()
            assertEquals(2, images.size)
            assertArrayEquals(img1, reader.readEntryBytes(images.first { it.name == "01.jpg" }))
            assertArrayEquals(img2, reader.readEntryBytes(images.first { it.name == "02.png" }))
        }
    }

    @Test
    fun zipCryptoEncryptedZipDecryptsCorrectly() {
        val rng = Random(888L)
        val img1 = ByteArray(12_000).also { rng.nextBytes(it) }
        val secret = "legacy123"

        val zipFile = File(tempFolder.root, "secret_standard.zip")
        val params = ZipParameters().apply {
            fileNameInZip = "cover.webp"
            isEncryptFiles = true
            encryptionMethod = EncryptionMethod.ZIP_STANDARD
        }
        ZipFile(zipFile, secret.toCharArray()).use { zf ->
            zf.addStream(ByteArrayInputStream(img1), params)
        }

        try {
            ArchiveRepository.openLocalFiles(
                files = listOf(zipFile),
                baseName = zipFile.name,
                displayName = zipFile.name,
                kind = SplitKind.SINGLE,
                password = "bad"
            )
            fail("Expected wrong password exception")
        } catch (e: ArchivePasswordRequiredException) {
            assertTrue(e.isWrongPassword)
        }

        ArchiveRepository.openLocalFiles(
            files = listOf(zipFile),
            baseName = zipFile.name,
            displayName = zipFile.name,
            kind = SplitKind.SINGLE,
            password = secret
        ).use { reader ->
            val images = reader.listImages()
            assertEquals(1, images.size)
            assertArrayEquals(img1, reader.readEntryBytes(images[0]))
        }
    }

    @Test
    fun encryptedClassicSplitZipZ01AndZipDecryptsEvenWithHashedCacheNames() {
        val rng = Random(999L)
        val img1 = ByteArray(90_000).also { rng.nextBytes(it) }
        val img2 = ByteArray(90_000).also { rng.nextBytes(it) }
        val secret = "splitSecret!9"

        val srcDir = tempFolder.newFolder("src_imgs")
        val f1 = File(srcDir, "a.jpg").apply { writeBytes(img1) }
        val f2 = File(srcDir, "b.jpg").apply { writeBytes(img2) }

        val splitDir = tempFolder.newFolder("enc_zsplit")
        val zipOut = File(splitDir, "locked.zip")
        val params = ZipParameters().apply {
            isEncryptFiles = true
            encryptionMethod = EncryptionMethod.AES
            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
            compressionMethod = CompressionMethod.STORE
        }
        ZipFile(zipOut, secret.toCharArray()).use { zf ->
            zf.createSplitZipFile(listOf(f1, f2), params, true, 65_536L)
        }

        val splitFiles = splitDir.listFiles()!!.toList()
        assertTrue("Expected >= 2 split files", splitFiles.size >= 2)
        val resolved = SplitVolumeHelper.resolveSelection(splitFiles) { it.name }

        // Simulate Android SAF cache where cached files have hashed names different from orderedNames
        val cacheDir = tempFolder.newFolder("hashed_cache")
        val hashedFiles = resolved.orderedItems.mapIndexed { idx, file ->
            File(cacheDir, "hash_${idx}.part").apply { writeBytes(file.readBytes()) }
        }

        // Wrong password should fail with isWrongPassword=true
        try {
            ArchiveRepository.openLocalFiles(
                files = hashedFiles,
                baseName = resolved.displayName,
                displayName = resolved.displayName,
                kind = resolved.kind,
                orderedNames = resolved.orderedNames,
                password = "nope"
            )
            fail("Expected wrong password on encrypted split zip")
        } catch (e: ArchivePasswordRequiredException) {
            assertTrue(e.isWrongPassword)
        }

        // Correct password should decrypt seamlessly
        ArchiveRepository.openLocalFiles(
            files = hashedFiles,
            baseName = resolved.displayName,
            displayName = resolved.displayName,
            kind = resolved.kind,
            orderedNames = resolved.orderedNames,
            password = secret
        ).use { reader ->
            val images = reader.listImages()
            assertEquals(2, images.size)
            assertArrayEquals(img1, reader.readEntryBytes(images.first { it.name == "a.jpg" }))
            assertArrayEquals(img2, reader.readEntryBytes(images.first { it.name == "b.jpg" }))
        }
    }

    @Test
    fun encryptedNumericSplitZip001DecryptsCorrectly() {
        val rng = Random(555L)
        val img1 = ByteArray(25_000).also { rng.nextBytes(it) }
        val secret = "numSplit42"

        val origin = File(tempFolder.root, "num_enc.zip")
        ZipFile(origin, secret.toCharArray()).use { zf ->
            zf.addStream(ByteArrayInputStream(img1), aesParams("page1.jpg"))
        }

        val data = origin.readBytes()
        val partDir = tempFolder.newFolder("num_enc_parts")
        val parts = ArrayList<File>()
        var offset = 0
        var idx = 1
        while (offset < data.size) {
            val end = (offset + 9_000).coerceAtMost(data.size)
            val part = File(partDir, "secret.zip.%03d".format(idx))
            part.writeBytes(data.copyOfRange(offset, end))
            parts.add(part)
            offset = end
            idx++
        }
        assertTrue(parts.size >= 3)

        val resolved = SplitVolumeHelper.resolveSelection(parts) { it.name }
        ArchiveRepository.openLocalFiles(
            files = resolved.orderedItems,
            baseName = resolved.displayName,
            displayName = resolved.displayName,
            kind = resolved.kind,
            orderedNames = resolved.orderedNames,
            password = secret
        ).use { reader ->
            val images = reader.listImages()
            assertEquals(1, images.size)
            assertArrayEquals(img1, reader.readEntryBytes(images[0]))
        }
    }

    @Test
    fun passwordBookAutoTriesAndUnlocksEncryptedZipBeforePrompting() {
        val rng = Random(666L)
        val img1 = ByteArray(10_000).also { rng.nextBytes(it) }
        val secret = "commonPwd#88"

        val zipFile = File(tempFolder.root, "book_test.zip")
        ZipFile(zipFile, secret.toCharArray()).use { zf ->
            zf.addStream(ByteArrayInputStream(img1), aesParams("001.jpg"))
        }

        // 1. Password book has matching password among candidates -> auto-unlocks
        val res = ArchiveRepository.openLocalSelectionAuto(
            files = listOf(zipFile),
            passwordBook = listOf("wrong1", "123456", secret, "wrong2")
        )
        res.reader.use { reader ->
            assertTrue(res.matchedFromPasswordBook)
            assertEquals(secret, res.matchedPassword)
            assertEquals(1, reader.listImages().size)
            assertArrayEquals(img1, reader.readEntryBytes(reader.listImages()[0]))
        }

        // 2. Password book has no matching password -> prompts manual password with clear message
        try {
            ArchiveRepository.openLocalSelectionAuto(
                files = listOf(zipFile),
                passwordBook = listOf("wrongA", "wrongB")
            )
            fail("Expected ArchivePasswordRequiredException after exhausting password book")
        } catch (e: ArchivePasswordRequiredException) {
            assertFalse(e.isWrongPassword)
            assertTrue(e.message.orEmpty().contains("密码本"))
        }
    }

    private fun aesParams(entryName: String): ZipParameters {
        return ZipParameters().apply {
            fileNameInZip = entryName
            isEncryptFiles = true
            encryptionMethod = EncryptionMethod.AES
            aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
        }
    }
}
