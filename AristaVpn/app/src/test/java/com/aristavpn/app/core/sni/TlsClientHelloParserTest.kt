package com.aristavpn.app.core.sni

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TlsClientHelloParserTest {
    @Test
    fun parsesServerNameFromClientHello() {
        assertEquals(ClientHelloResult.Found("example.com"), TlsClientHelloParser.parse(clientHello("example.com")))
    }

    @Test
    fun acceptsHandshakeSplitAcrossTlsRecords() {
        val hello = clientHello("example.com")
        val split = (hello.size - 5) / 2
        val records = tlsRecord(hello.copyOfRange(5, 5 + split)) +
            tlsRecord(hello.copyOfRange(5 + split, hello.size))
        assertEquals(ClientHelloResult.Found("example.com"), TlsClientHelloParser.parse(records))
    }

    @Test
    fun reportsIncompleteRecord() {
        assertEquals(ClientHelloResult.Incomplete, TlsClientHelloParser.parse(byteArrayOf(22, 3, 1, 0)))
    }

    @Test
    fun rejectsNonHandshakeRecord() {
        assertEquals(ClientHelloResult.Invalid, TlsClientHelloParser.parse(byteArrayOf(23, 3, 3, 0, 1, 0)))
    }

    @Test
    fun reportsMissingServerName() {
        assertEquals(ClientHelloResult.NoServerName, TlsClientHelloParser.parse(clientHello(null)))
    }

    private fun clientHello(serverName: String?): ByteArray {
        val extensions = serverName?.toByteArray(Charsets.US_ASCII)?.let { name ->
            val listLength = name.size + 3
            val extensionLength = listLength + 2
            byteArrayOf(
                0, 0,
                (extensionLength ushr 8).toByte(), extensionLength.toByte(),
                (listLength ushr 8).toByte(), listLength.toByte(),
                0, (name.size ushr 8).toByte(), name.size.toByte()
            ) + name
        } ?: byteArrayOf()
        val body = byteArrayOf(3, 3) + ByteArray(32) + byteArrayOf(
            0, 0, 2, 0x13, 1, 1, 0
        ) + if (extensions.isEmpty()) byteArrayOf() else {
            byteArrayOf((extensions.size ushr 8).toByte(), extensions.size.toByte()) + extensions
        }
        val handshake = byteArrayOf(
            1, (body.size ushr 16).toByte(), (body.size ushr 8).toByte(), body.size.toByte()
        ) + body
        return tlsRecord(handshake)
    }

    private fun tlsRecord(payload: ByteArray): ByteArray =
        byteArrayOf(22, 3, 1, (payload.size ushr 8).toByte(), payload.size.toByte()) + payload
}
