package com.orbising.orbis

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QrPairingTest {
    @Test
    fun `accepts a local relay pairing payload`() {
        val result = parsePairingQrPayload(
            """{"version":1,"relayUrl":"ws://192.168.0.103:8787","code":"Y9JD6NDP"}""",
        )

        assertEquals("ws://192.168.0.103:8787", result?.relayUrl)
        assertEquals("Y9JD6NDP", result?.code)
    }

    @Test
    fun `pairing ignores legacy LAN addresses`() {
        val key = Crypto.toBase64Url(ByteArray(32) { 1 })
        val qr = parsePairingQrV2("""{
            "v":2,"relayUrl":"wss://relay.example.com","code":"PAIR1234",
            "hostId":"host","hostName":"computer","hostPub":"$key","psk":"$key","exp":9999999999999,
            "lan":[{"host":"113.54.199.142","port":42130},{"host":"192.168.1.2","port":42130},
                   {"host":"bad/path","port":42130},{"host":"192.168.1.2","port":0}]
        }""")!!
        assertEquals("host", qr.hostId)
        assertEquals("wss://relay.example.com", qr.relayUrl)
        val restored = Json { ignoreUnknownKeys = true }.decodeFromString<HostIdentity>(
            """{"hostId":"host","hostPub":"$key","pskRoot":"$key","lanEndpoints":[{"host":"192.168.1.2","port":42130}]}""",
        )
        assertEquals(key, restored.pskRoot)
    }

    // 手动输入是粘贴整段载荷，常见尾随换行和首尾空格，必须与扫码等价。
    @Test
    fun `manually pasted payloads accept surrounding whitespace`() {
        val key = Crypto.toBase64Url(ByteArray(32) { 2 })
        val pasted = "\n  " + """{"v":2,"relayUrl":"wss://relay.example.com","code":"PAIR1234",
            "hostId":"host","hostName":"computer","hostPub":"$key","psk":"$key","exp":9999999999999}""" + "\n\n"
        assertEquals("PAIR1234", parsePairingQrV2(pasted)?.code)
        assertEquals("host", parsePairingQrV2(pasted)?.hostId)
    }

    @Test
    fun `rejects malformed or public cleartext pairing payloads`() {
        assertNull(parsePairingQrPayload("not-json"))
        assertNull(parsePairingQrPayload(
            """{"version":2,"relayUrl":"ws://192.168.0.103:8787","code":"Y9JD6NDP"}""",
        ))
        assertNull(parsePairingQrPayload(
            """{"version":1,"relayUrl":"ws://relay.example.com:8787","code":"Y9JD6NDP"}""",
        ))
        assertNull(parsePairingQrPayload(
            """{"version":1,"relayUrl":"ws://192.168.0.103:8787","code":"bad code"}""",
        ))
    }
}
