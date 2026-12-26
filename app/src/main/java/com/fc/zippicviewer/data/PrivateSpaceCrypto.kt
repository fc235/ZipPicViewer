package com.fc.zippicviewer.data

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Salted iterative SHA-256 password hashing utility (pure JVM, testable without Android runtime).
 */
object PrivateSpaceCrypto {

    private const val SALT_BYTES = 16
    private const val ITERATIONS = 10_000

    fun hashPassword(password: String, saltHex: String = generateSaltHex()): Pair<String, String> {
        val digest = computeDigestHex(password, saltHex)
        return saltHex to digest
    }

    fun verifyPassword(password: String, saltHex: String, expectedHashHex: String): Boolean {
        if (saltHex.isBlank() || expectedHashHex.isBlank()) return false
        val actual = computeDigestHex(password, saltHex)
        return constantTimeEquals(actual, expectedHashHex)
    }

    fun generateSaltHex(): String {
        val bytes = ByteArray(SALT_BYTES)
        SecureRandom().nextBytes(bytes)
        return bytes.toHexString()
    }

    private fun computeDigestHex(password: String, saltHex: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        var current = "$saltHex:$password".toByteArray(Charsets.UTF_8)
        repeat(ITERATIONS) {
            md.reset()
            current = md.digest(current)
        }
        return current.toHexString()
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }

    private fun ByteArray.toHexString(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) {
            sb.append("%02x".format(b))
        }
        return sb.toString()
    }
}

/**
 * Detects N consecutive taps occurring within a sliding time window (e.g. 5 taps within 3 seconds).
 */
class SecretTapDetector(
    private val requiredTaps: Int = 5,
    private val windowMillis: Long = 3_000L
) {
    private val timestamps = ArrayDeque<Long>()

    fun recordTap(nowMillis: Long): Boolean {
        while (timestamps.isNotEmpty() && nowMillis - timestamps.first() > windowMillis) {
            timestamps.removeFirst()
        }
        timestamps.addLast(nowMillis)
        if (timestamps.size >= requiredTaps) {
            timestamps.clear()
            return true
        }
        return false
    }

    fun reset() {
        timestamps.clear()
    }
}

/**
 * Process-scoped unlock session state for the Private Space.
 * Stays unlocked while navigating inside the app (e.g. MainActivity <-> ViewerActivity),
 * and auto-locks only when the app exits or remains in background for >= 20 seconds.
 */
object PrivateSpaceSession {
    const val BACKGROUND_LOCK_TIMEOUT_MS: Long = 20_000L

    @Volatile
    var isUnlocked: Boolean = false
        private set

    @Volatile
    var isViewingPrivateSpace: Boolean = false

    @Volatile
    var isPickingSystemFiles: Boolean = false

    @Volatile
    private var backgroundedAtMillis: Long? = null

    fun unlock(enterView: Boolean = true) {
        isUnlocked = true
        backgroundedAtMillis = null
        if (enterView) {
            isViewingPrivateSpace = true
        }
    }

    fun lock() {
        isUnlocked = false
        isViewingPrivateSpace = false
        backgroundedAtMillis = null
    }

    fun onAppBackgrounded(nowMillis: Long) {
        if (isUnlocked && !isPickingSystemFiles && backgroundedAtMillis == null) {
            backgroundedAtMillis = nowMillis
        }
    }

    /**
     * Returns true if the session was auto-locked due to exceeding the background timeout.
     */
    fun onAppForegrounded(nowMillis: Long): Boolean {
        val bgAt = backgroundedAtMillis
        backgroundedAtMillis = null
        if (isUnlocked && bgAt != null && !isPickingSystemFiles) {
            if (nowMillis - bgAt >= BACKGROUND_LOCK_TIMEOUT_MS) {
                lock()
                return true
            }
        }
        return false
    }

    /**
     * Checks elapsed background time (safe to invoke in onResume as an extra guard).
     */
    fun checkTimeout(nowMillis: Long): Boolean {
        val bgAt = backgroundedAtMillis ?: return false
        if (isUnlocked && !isPickingSystemFiles && nowMillis - bgAt >= BACKGROUND_LOCK_TIMEOUT_MS) {
            lock()
            return true
        }
        return false
    }
}
