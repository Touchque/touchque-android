package com.touchque.sdk.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The enrollment answer carries the device secret: https to any host; plain http only
 * in a debuggable build and only to this computer (localhost, 127.0.0.1, ::1, 10.0.2.2).
 * Scheme and host are compared and kept in lowercase.
 */
class BaseUrlTest {
    @Test
    fun httpsIsAllowedToAnyHostAndNormalized() {
        for (debuggable in listOf(false, true)) {
            assertEquals("https://api.touchque.com", normalizeBaseUrl("https://api.touchque.com", debuggable))
            assertEquals("https://api.touchque.com", normalizeBaseUrl("https://api.touchque.com/", debuggable))
            assertEquals("https://api.touchque.com", normalizeBaseUrl("HTTPS://API.TOUCHQUE.COM", debuggable))
            assertEquals("https://api.touchque.com", normalizeBaseUrl("Https://Api.Touchque.com:443/", debuggable))
            assertEquals("https://auth.example.com/Touchque", normalizeBaseUrl("https://Auth.Example.com/Touchque/", debuggable))
            assertEquals("https://10.0.2.2:8443", normalizeBaseUrl("https://10.0.2.2:8443", debuggable))
        }
    }

    @Test
    fun plainHttpOnlyToThisComputerInADebuggableBuild() {
        assertEquals("http://localhost:5001", normalizeBaseUrl("http://localhost:5001", debuggable = true))
        assertEquals("http://localhost:5001", normalizeBaseUrl("HTTP://LOCALHOST:5001/", debuggable = true))
        assertEquals("http://127.0.0.1:5001", normalizeBaseUrl("http://127.0.0.1:5001", debuggable = true))
        assertEquals("http://[::1]:5001", normalizeBaseUrl("http://[::1]:5001", debuggable = true))
        assertEquals("http://10.0.2.2:5001", normalizeBaseUrl("http://10.0.2.2:5001", debuggable = true))
        // Another computer on the network: use https (a tunnel), even while developing.
        assertNull(normalizeBaseUrl("http://192.168.1.20:5001", debuggable = true))
        assertNull(normalizeBaseUrl("http://api.touchque.com", debuggable = true))
        assertNull(normalizeBaseUrl("http://localhost.example.com", debuggable = true))
    }

    @Test
    fun noPlainHttpAtAllInAReleaseBuild() {
        for (url in listOf("http://localhost:5001", "http://127.0.0.1:5001", "http://[::1]:5001", "http://10.0.2.2:5001", "HTTP://LOCALHOST", "http://api.touchque.com")) {
            assertNull("any app on the phone can listen on localhost: $url", normalizeBaseUrl(url, debuggable = false))
        }
    }

    @Test
    fun otherSchemesAndNonsenseAreRefused() {
        for (url in listOf("api.touchque.com", "ftp://api.touchque.com", "wss://api.touchque.com", "ws://localhost:5001", "file:///etc/hosts", "", "https://")) {
            assertNull(url, normalizeBaseUrl(url, debuggable = true))
        }
    }

    @Test
    fun theSocketFollowsTheNormalizedAddress() {
        assertEquals("wss://api.touchque.com/socket.io/?EIO=4&transport=websocket", socketUrl("https://api.touchque.com"))
        assertEquals("wss://auth.example.com/touchque/socket.io/?EIO=4&transport=websocket", socketUrl("https://auth.example.com/touchque"))
        assertEquals("ws://10.0.2.2:5001/socket.io/?EIO=4&transport=websocket", socketUrl("http://10.0.2.2:5001"))
        assertEquals(
            "wss://api.touchque.com/socket.io/?EIO=4&transport=websocket",
            socketUrl(normalizeBaseUrl("HTTPS://API.TOUCHQUE.COM", debuggable = false)!!),
        )
        assertNull(socketUrl("ftp://api.touchque.com"))
        assertNull(socketUrl("HTTPS://api.touchque.com")) // never seen: configure() lowercases it first
    }
}
