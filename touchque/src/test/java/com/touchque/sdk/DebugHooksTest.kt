package com.touchque.sdk

import android.content.pm.ApplicationInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The test hooks do nothing unless the app is configured and debuggable (the flag configure() reads). */
class DebugHooksTest {
    @Test
    fun simulatedCallNeedsAConfiguredDebuggableApp() {
        assertFalse("configured, not debuggable", Touchque.debugHooksAllowed(configured = true, debuggable = false))
        assertTrue("configured and debuggable", Touchque.debugHooksAllowed(configured = true, debuggable = true))
        assertFalse("not configured, debuggable", Touchque.debugHooksAllowed(configured = false, debuggable = true))
        assertFalse("neither", Touchque.debugHooksAllowed(configured = false, debuggable = false))
    }

    @Test
    fun debuggableComesFromTheAppsFlags() {
        assertTrue(Touchque.isDebuggable(ApplicationInfo.FLAG_DEBUGGABLE))
        assertTrue(Touchque.isDebuggable(ApplicationInfo.FLAG_DEBUGGABLE or ApplicationInfo.FLAG_ALLOW_BACKUP))
        assertFalse(Touchque.isDebuggable(0))
        assertFalse(Touchque.isDebuggable(ApplicationInfo.FLAG_ALLOW_BACKUP or ApplicationInfo.FLAG_HAS_CODE))
    }

    @Test
    fun beforeConfigureTheHookDoesNothing() {
        assertFalse(Touchque.isConfigured)
        assertFalse(Touchque.debugSimulateCall("active"))
    }
}
