package com.fc.zippicviewer.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateSpaceCryptoTest {

    @Test
    fun saltedPasswordHashVerifiesCorrectlyAndRejectsWrongPassword() {
        val (salt1, hash1) = PrivateSpaceCrypto.hashPassword("mySecret123")
        val (salt2, hash2) = PrivateSpaceCrypto.hashPassword("mySecret123")

        // Random salts ensure identical passwords produce distinct hashes
        assertNotEquals(salt1, salt2)
        assertNotEquals(hash1, hash2)

        assertTrue(PrivateSpaceCrypto.verifyPassword("mySecret123", salt1, hash1))
        assertTrue(PrivateSpaceCrypto.verifyPassword("mySecret123", salt2, hash2))
        assertFalse(PrivateSpaceCrypto.verifyPassword("mySecret124", salt1, hash1))
        assertFalse(PrivateSpaceCrypto.verifyPassword("", salt1, hash1))
        assertFalse(PrivateSpaceCrypto.verifyPassword("mySecret123", "", hash1))
    }

    @Test
    fun sessionLocksOnlyAfter20sInBackground() {
        PrivateSpaceSession.lock()
        assertFalse(PrivateSpaceSession.isUnlocked)
        assertFalse(PrivateSpaceSession.isViewingPrivateSpace)

        PrivateSpaceSession.unlock(enterView = true)
        assertTrue(PrivateSpaceSession.isUnlocked)
        assertTrue(PrivateSpaceSession.isViewingPrivateSpace)

        // Backgrounded for 19.9s -> must stay unlocked & stay in private space
        PrivateSpaceSession.onAppBackgrounded(1_000L)
        assertFalse(PrivateSpaceSession.onAppForegrounded(20_900L))
        assertTrue(PrivateSpaceSession.isUnlocked)
        assertTrue(PrivateSpaceSession.isViewingPrivateSpace)

        // Backgrounded for 20s+ -> must auto-lock and exit private space
        PrivateSpaceSession.onAppBackgrounded(30_000L)
        assertTrue(PrivateSpaceSession.onAppForegrounded(50_000L))
        assertFalse(PrivateSpaceSession.isUnlocked)
        assertFalse(PrivateSpaceSession.isViewingPrivateSpace)

        // System file picker should not trigger background lock even after 30s
        PrivateSpaceSession.unlock(enterView = true)
        PrivateSpaceSession.isPickingSystemFiles = true
        PrivateSpaceSession.onAppBackgrounded(60_000L)
        assertFalse(PrivateSpaceSession.onAppForegrounded(100_000L))
        assertTrue(PrivateSpaceSession.isUnlocked)
        PrivateSpaceSession.isPickingSystemFiles = false
        PrivateSpaceSession.lock()
    }

    @Test
    fun secretTapDetectorTriggersOnFiveTapsWithinThreeSeconds() {
        val detector = SecretTapDetector(requiredTaps = 5, windowMillis = 3_000L)

        // Slow taps outside 3s window should not trigger
        assertFalse(detector.recordTap(0L))
        assertFalse(detector.recordTap(1_000L))
        assertFalse(detector.recordTap(2_000L))
        assertFalse(detector.recordTap(3_500L)) // drops t=0L -> 3 taps in window
        assertFalse(detector.recordTap(4_500L)) // drops t=1000L -> 3 taps in window

        // 5 rapid taps within 3s window -> triggers on 5th tap and resets
        detector.reset()
        assertFalse(detector.recordTap(10_000L))
        assertFalse(detector.recordTap(10_400L))
        assertFalse(detector.recordTap(10_900L))
        assertFalse(detector.recordTap(11_500L))
        assertTrue(detector.recordTap(12_800L))

        // Immediately tapping once more should not re-trigger
        assertFalse(detector.recordTap(12_900L))
    }
}
