package com.user.localagent.compute

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PcPairingDiscoveryTest {
    private val nonce = "a".repeat(64)
    private val certificate = "b".repeat(64)

    private fun reply(echo: String = nonce) = buildJsonObject {
        put("service", "ZipHapCompute")
        put("version", 1)
        put("nonce", echo)
        put("pairingAvailable", true)
        put("serverId", "d9e96187-4e9c-4806-be87-db2fef70b2ba")
        put("port", 18434)
        put("certificateSha256", certificate)
    }.toString()

    @Test fun manualPrivateAddressAcceptsOnlyTheMatchingPeerAndDiscoveryNonce() {
        val host = "100.71.22.15"
        val connection = pairingCandidate(reply(), host, nonce, host)?.connection
        assertEquals("https://$host:18434", connection?.endpoint)
        assertEquals(certificate, connection?.certificateSha256)
        assertNull(pairingCandidate(reply(), "100.71.22.16", nonce, host))
        assertNull(pairingCandidate(reply("c".repeat(64)), host, nonce, host))
        assertNull(pairingCandidate(reply(), "8.8.8.8", nonce, "8.8.8.8"))
    }

    @Test fun ordinaryDiscoveryStillAcceptsALocalReply() {
        assertNotNull(pairingCandidate(reply(), "192.168.0.19", nonce, null))
        assertNull(pairingCandidate("[]", "192.168.0.19", nonce, null))
    }
}
