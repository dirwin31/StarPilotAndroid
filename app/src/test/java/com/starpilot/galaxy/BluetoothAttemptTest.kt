package com.starpilot.galaxy

import com.starpilot.galaxy.BluetoothAttempt.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothAttemptTest {
    private val attempt = BluetoothAttempt()

    @Test fun repeatedTapsKeepTheHandshakeUntilCleared() {
        assertFalse(attempt.keepOnTap())
        assertEquals(Action.CONNECT, attempt.begin(automatic = false, permitted = true))
        repeat(3) { assertTrue(attempt.keepOnTap()) }
        attempt.clear()
        assertFalse(attempt.keepOnTap())
    }

    @Test fun tappingDuringAutomaticConnectionStopsFallback() {
        assertEquals(Action.CONNECT, attempt.begin(automatic = true, permitted = true))
        assertTrue(attempt.automatic)
        assertTrue(attempt.keepOnTap())
        assertFalse(attempt.automatic)
    }

    @Test fun missingPermissionOnlyPromptsOnManualSelection() {
        assertEquals(Action.FALLBACK, attempt.begin(automatic = true, permitted = false))
        assertFalse(attempt.keepOnTap())
        assertEquals(Action.REQUEST_PERMISSION, attempt.begin(automatic = false, permitted = false))
        assertFalse(attempt.keepOnTap())
        assertEquals(Action.CONNECT, attempt.begin(automatic = false, permitted = true))
    }
}
