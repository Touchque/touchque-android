package com.touchque.sdk.internal

import android.content.Context
import android.content.ContextWrapper
import com.touchque.sdk.Fixtures
import okhttp3.CertificatePinner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** The SDK pins exactly the keys and hosts of fixtures/mobile-tls-pins.json, the list the iOS SDK pins too. */
class TlsPinsTest {
    private val fixture = Fixtures.json("mobile-tls-pins.json")
    private val fixturePins = fixture.getJSONArray("pins").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("spkiSha256") } }

    private fun list(key: String) = fixture.getJSONObject("hostExamples").getJSONArray(key).let { a -> (0 until a.length()).map { a.getString(it) } }

    @Test
    fun theCodePinsExactlyTheFixturesKeysAndHosts() {
        assertEquals(6, fixturePins.size)
        assertEquals(fixturePins.toSet(), TlsPins.pins.toSet())
        assertEquals("no key twice", TlsPins.pins.size, TlsPins.pins.toSet().size)
        val hosts = fixture.getJSONArray("hosts").let { a -> (0 until a.length()).map { a.getString(it) } }
        assertEquals(hosts, TlsPins.hosts)
    }

    @Test
    fun touchqueComAndEverySubdomainAtAnyDepthArePinned() {
        val pinner = TlsPins.pinner()
        for (host in list("pinned")) {
            assertEquals(host, fixturePins.toSet(), pinner.findMatchingPins(host).map { it.hash.base64() }.toSet())
        }
        for (host in list("notPinned")) {
            assertTrue("$host: the system's trust only", pinner.findMatchingPins(host).isEmpty())
        }
    }

    @Test
    fun theClientOfTheApiAndTheSocketPinsThem() {
        // Storage reads nothing until it is asked: a bare context is enough to build the client.
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val client = Api("https://api.touchque.com", Storage(context)).client
        assertEquals(TlsPins.pinner().pins, client.certificatePinner.pins)
        assertEquals(TlsPins.hosts.size * TlsPins.pins.size, client.certificatePinner.pins.size)
    }

    /** CA certificates of the JDK's trust store. */
    private fun roots(): List<X509Certificate> {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first().acceptedIssuers.toList()
    }

    private fun spki(cert: X509Certificate) = B64.encode(MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded))

    @Test
    fun aChainWithoutAPinnedKeyIsTlsPinMismatch() {
        val other = roots().first { spki(it) !in TlsPins.pins }
        val e = assertThrows(SSLPeerUnverifiedException::class.java) { TlsPins.pinner().check("api.touchque.com", listOf(other)) }
        assertTrue(TlsPins.isPinFailure(e))
        assertEquals("tls_pin_mismatch", connectionError(e).code)
        assertEquals("tls_pin_mismatch", connectionError(IOException("Canceled", e)).code)
        // Not a pin failure: no connection, or a certificate for another name.
        assertEquals("network", connectionError(IOException("Connection reset")).code)
        assertEquals("network", connectionError(SSLPeerUnverifiedException("Hostname api.touchque.com not verified")).code)
        assertFalse(TlsPins.isPinFailure(IOException("timeout")))
        // A host outside touchque.com has no pins: any chain the system trusts passes.
        TlsPins.pinner().check("api.example.com", listOf(other))
    }

    @Test
    fun aChainThroughAPinnedRootPasses() {
        // The roots the JDK has of the pinned ones (ISRG Root X1, X2, GTS Root R1, R4 are in every recent JDK).
        val pinned = roots().filter { spki(it) in TlsPins.pins }
        assertTrue("the JDK trusts some of the pinned roots", pinned.isNotEmpty())
        for (root in pinned) {
            assertEquals(spki(root), CertificatePinner.pin(root).removePrefix("sha256/"))
            TlsPins.pinner().check("api.touchque.com", listOf(root))
            TlsPins.pinner().check("eu.api.touchque.com", listOf(root))
        }
    }
}
