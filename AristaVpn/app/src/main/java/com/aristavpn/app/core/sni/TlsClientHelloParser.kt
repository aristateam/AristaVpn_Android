package com.aristavpn.app.core.sni

sealed interface ClientHelloResult {
    data class Found(val serverName: String) : ClientHelloResult
    data object NoServerName : ClientHelloResult
    data object Incomplete : ClientHelloResult
    data object Invalid : ClientHelloResult
}

object TlsClientHelloParser {
    private const val MAX_INPUT_SIZE = 65536
    private const val TLS_HANDSHAKE = 22
    private const val CLIENT_HELLO = 1
    private const val SERVER_NAME_EXTENSION = 0
    private const val HOST_NAME_TYPE = 0

    fun parse(input: ByteArray): ClientHelloResult {
        if (input.isEmpty()) return ClientHelloResult.Incomplete
        if (input.size > MAX_INPUT_SIZE) return ClientHelloResult.Invalid

        val handshake = ArrayList<Byte>(input.size)
        var offset = 0
        var expectedHandshakeSize = -1

        while (offset < input.size) {
            if (input.size - offset < 5) return ClientHelloResult.Incomplete
            val contentType = input[offset].toInt() and 0xff
            val majorVersion = input[offset + 1].toInt() and 0xff
            val minorVersion = input[offset + 2].toInt() and 0xff
            val recordLength = readU16(input, offset + 3)
            if (contentType != TLS_HANDSHAKE || majorVersion != 3 || minorVersion > 4 || recordLength <= 0) {
                return ClientHelloResult.Invalid
            }
            if (recordLength > input.size - offset - 5) return ClientHelloResult.Incomplete

            for (index in offset + 5 until offset + 5 + recordLength) {
                handshake.add(input[index])
            }
            offset += 5 + recordLength

            if (handshake.size >= 4 && expectedHandshakeSize < 0) {
                if ((handshake[0].toInt() and 0xff) != CLIENT_HELLO) return ClientHelloResult.Invalid
                val bodyLength = readU24(handshake, 1)
                if (bodyLength < 34 || bodyLength > MAX_INPUT_SIZE - 4) return ClientHelloResult.Invalid
                expectedHandshakeSize = bodyLength + 4
            }

            if (expectedHandshakeSize >= 0 && handshake.size >= expectedHandshakeSize) {
                val message = ByteArray(expectedHandshakeSize) { handshake[it] }
                return parseClientHello(message)
            }
        }

        return ClientHelloResult.Incomplete
    }

    private fun parseClientHello(message: ByteArray): ClientHelloResult {
        var offset = 4
        if (message.size - offset < 34) return ClientHelloResult.Invalid
        offset += 34

        if (offset >= message.size) return ClientHelloResult.Invalid
        val sessionIdLength = message[offset++].toInt() and 0xff
        if (sessionIdLength > message.size - offset) return ClientHelloResult.Invalid
        offset += sessionIdLength

        if (message.size - offset < 2) return ClientHelloResult.Invalid
        val cipherLength = readU16(message, offset)
        offset += 2
        if (cipherLength < 2 || cipherLength % 2 != 0 || cipherLength > message.size - offset) {
            return ClientHelloResult.Invalid
        }
        offset += cipherLength

        if (offset >= message.size) return ClientHelloResult.Invalid
        val compressionLength = message[offset++].toInt() and 0xff
        if (compressionLength == 0 || compressionLength > message.size - offset) {
            return ClientHelloResult.Invalid
        }
        offset += compressionLength

        if (offset == message.size) return ClientHelloResult.NoServerName
        if (message.size - offset < 2) return ClientHelloResult.Invalid
        val extensionsLength = readU16(message, offset)
        offset += 2
        if (extensionsLength != message.size - offset) return ClientHelloResult.Invalid
        val extensionsEnd = offset + extensionsLength

        while (offset < extensionsEnd) {
            if (extensionsEnd - offset < 4) return ClientHelloResult.Invalid
            val extensionType = readU16(message, offset)
            val extensionLength = readU16(message, offset + 2)
            offset += 4
            if (extensionLength > extensionsEnd - offset) return ClientHelloResult.Invalid

            if (extensionType == SERVER_NAME_EXTENSION) {
                return parseServerNameExtension(message, offset, extensionLength)
            }
            offset += extensionLength
        }

        return ClientHelloResult.NoServerName
    }

    private fun parseServerNameExtension(
        message: ByteArray,
        offset: Int,
        length: Int
    ): ClientHelloResult {
        if (length < 2) return ClientHelloResult.Invalid
        val listLength = readU16(message, offset)
        if (listLength != length - 2) return ClientHelloResult.Invalid
        var cursor = offset + 2
        val end = offset + length

        while (cursor < end) {
            if (end - cursor < 3) return ClientHelloResult.Invalid
            val nameType = message[cursor].toInt() and 0xff
            val nameLength = readU16(message, cursor + 1)
            cursor += 3
            if (nameLength == 0 || nameLength > end - cursor) return ClientHelloResult.Invalid
            if (nameType == HOST_NAME_TYPE) {
                val nameBytes = message.copyOfRange(cursor, cursor + nameLength)
                val name = nameBytes.toString(Charsets.US_ASCII).lowercase()
                if (nameBytes.any { (it.toInt() and 0xff) !in 0x21..0x7e } ||
                    name.length > 253 ||
                    name.startsWith(".") ||
                    name.endsWith(".") ||
                    name.split('.').any { it.isEmpty() || it.length > 63 }
                ) {
                    return ClientHelloResult.Invalid
                }
                return ClientHelloResult.Found(name)
            }
            cursor += nameLength
        }

        return ClientHelloResult.NoServerName
    }

    private fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)

    private fun readU24(data: List<Byte>, offset: Int): Int =
        ((data[offset].toInt() and 0xff) shl 16) or
            ((data[offset + 1].toInt() and 0xff) shl 8) or
            (data[offset + 2].toInt() and 0xff)
}
