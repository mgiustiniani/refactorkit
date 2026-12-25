package org.refactorkit.core

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream

sealed interface JsonRpcInputLine {
    data class Payload(val text: String) : JsonRpcInputLine
    data object OverLimit : JsonRpcInputLine
}

/** Bounds each request in UTF-8 bytes before decoding it. An over-limit line is drained in place. */
class JsonRpcNdjsonInput(input: InputStream) : Closeable {
    private val source = input.buffered()
    private var afterCarriageReturn = false

    fun readLine(): JsonRpcInputLine? {
        var next = source.read()
        if (afterCarriageReturn && next == '\n'.code) next = source.read()
        if (next < 0) return null

        val bytes = ByteArrayOutputStream()
        var overLimit = false
        while (next >= 0 && next != '\r'.code && next != '\n'.code) {
            if (bytes.size() < ProtocolLimits.MAX_REQUEST_BYTES) bytes.write(next)
            else overLimit = true
            next = source.read()
        }
        afterCarriageReturn = next == '\r'.code
        return if (overLimit) JsonRpcInputLine.OverLimit
        else JsonRpcInputLine.Payload(bytes.toString(Charsets.UTF_8.name()))
    }

    override fun close() = source.close()
}
