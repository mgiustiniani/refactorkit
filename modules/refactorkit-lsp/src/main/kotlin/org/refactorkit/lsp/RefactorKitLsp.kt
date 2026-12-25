package org.refactorkit.lsp

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.JsonRpcRequest
import org.refactorkit.core.ProtocolLimits
import org.refactorkit.core.errorResponse
import org.refactorkit.core.isNotification
import org.refactorkit.core.successResponse
import java.io.InputStream
import java.io.OutputStream

/**
 * RefactorKit LSP server.
 *
 * Transport: JSON-RPC 2.0 with LSP Content-Length framing over stdio.
 */
fun main() {
    val session = LspSession()
    var running = true
    session.onExit = { running = false }

    System.err.println("RefactorKit LSP server ready")
    val input = System.`in`
    val output = System.out
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    session.onNotification = { method, params ->
        writeLspNotification(output, json, method, params)
    }

    while (running) {
        val message = try {
            readLspMessage(input) ?: break
        } catch (error: IllegalArgumentException) {
            writeLspMessage(output, json, errorResponse(
                JsonNull,
                JsonRpcErrorCodes.INVALID_REQUEST,
                error.message ?: "Invalid LSP frame",
            ))
            break
        }

        val request = try {
            json.decodeFromString<JsonRpcRequest>(message)
        } catch (e: Exception) {
            writeLspMessage(output, json, errorResponse(JsonNull, JsonRpcErrorCodes.PARSE_ERROR, "Parse error: ${e.message}"))
            continue
        }

        if (isNotification(request)) {
            if (request.method != "initialize") {
                runCatching { session.dispatch(request.method, request.params?.jsonObject) }
            }
            continue
        }

        val response = try {
            val params = request.params?.jsonObject
            val result = if (request.method == "initialize") {
                // The client's initialized notification publishes diagnostics after InitializeResult.
                session.initialize(params, publishInitialDiagnostics = false)
            } else {
                session.dispatch(request.method, params)
            }
            if (result is JsonNull) successResponse(request.id, JsonNull) else successResponse(request.id, result)
        } catch (e: JsonRpcException) {
            errorResponse(request.id, e)
        } catch (e: Exception) {
            errorResponse(request.id, JsonRpcErrorCodes.INTERNAL_ERROR, e.message ?: "Internal error")
        }

        writeLspMessage(output, json, response)
    }
}

private const val MAX_LSP_HEADER_BYTES = 8 * 1024
private const val HEADER_TERMINATOR = "\r\n\r\n"

private fun readLspMessage(input: InputStream): String? {
    val header = readLspHeader(input) ?: return null
    val lengths = header.removeSuffix(HEADER_TERMINATOR).splitToSequence("\r\n")
        .filter { it.startsWith("Content-Length:", ignoreCase = true) }
        .iterator()
    require(lengths.hasNext()) { "LSP header is missing Content-Length" }
    val length = lengths.next().substringAfter(':').trim(' ', '\t')
    require(!lengths.hasNext()) { "LSP header contains multiple Content-Length fields" }
    require(length.isNotEmpty() && length.all { it in '0'..'9' }) { "Invalid LSP Content-Length" }
    val contentLength = length.toIntOrNull()
    require(contentLength != null && contentLength <= ProtocolLimits.MAX_LSP_FRAME_BYTES) {
        "LSP frame exceeds ${ProtocolLimits.MAX_LSP_FRAME_BYTES} bytes"
    }
    val bytes = ByteArray(contentLength)
    var offset = 0
    while (offset < contentLength) {
        val read = input.read(bytes, offset, contentLength - offset)
        require(read >= 0) { "LSP input ended inside a frame body" }
        offset += read
    }
    return String(bytes, Charsets.UTF_8)
}

private fun readLspHeader(input: InputStream): String? {
    val header = StringBuilder()
    while (header.length < MAX_LSP_HEADER_BYTES) {
        val byte = input.read()
        if (byte < 0) {
            require(header.isEmpty()) { "LSP input ended inside a frame header" }
            return null
        }
        require(byte in 0..127) { "LSP frame headers must be ASCII" }
        header.append(byte.toChar())
        if (header.endsWith(HEADER_TERMINATOR)) return header.toString()
    }
    throw IllegalArgumentException("LSP frame header exceeds $MAX_LSP_HEADER_BYTES bytes")
}

private fun writeLspMessage(output: OutputStream, json: Json, response: org.refactorkit.core.JsonRpcResponse) {
    val encoded = json.encodeToString(response).toByteArray(Charsets.UTF_8)
    if (encoded.size <= ProtocolLimits.MAX_LSP_RESPONSE_BYTES) {
        writeRawLspMessage(output, encoded)
        return
    }

    val message = "LSP response exceeds ${ProtocolLimits.MAX_LSP_RESPONSE_BYTES} bytes"
    val error = errorResponse(response.id, JsonRpcErrorCodes.INTERNAL_ERROR, message)
    val bounded = json.encodeToString(error).toByteArray(Charsets.UTF_8)
    val safeError = if (bounded.size <= ProtocolLimits.MAX_LSP_RESPONSE_BYTES) {
        bounded
    } else {
        json.encodeToString(errorResponse(JsonNull, JsonRpcErrorCodes.INTERNAL_ERROR, message))
            .toByteArray(Charsets.UTF_8)
    }
    writeRawLspMessage(output, safeError)
}

@Serializable
private data class LspNotification(
    val method: String,
    val params: JsonElement,
    val jsonrpc: String = "2.0",
)

private fun writeLspNotification(output: OutputStream, json: Json, method: String, params: JsonElement) {
    val notification = LspNotification(method = method, params = params)
    val encoded = json.encodeToString(notification).toByteArray(Charsets.UTF_8)
    if (encoded.size <= ProtocolLimits.MAX_LSP_RESPONSE_BYTES) {
        writeRawLspMessage(output, encoded)
    } else {
        val warning = LspNotification(
            method = "window/logMessage",
            params = kotlinx.serialization.json.JsonObject(mapOf(
                "type" to kotlinx.serialization.json.JsonPrimitive(2),
                "message" to kotlinx.serialization.json.JsonPrimitive(
                    "RefactorKit omitted an oversized LSP notification",
                ),
            )),
        )
        writeRawLspMessage(output, json.encodeToString(warning).toByteArray(Charsets.UTF_8))
    }
}

private fun writeRawLspMessage(output: OutputStream, body: ByteArray) {
    require(body.size <= ProtocolLimits.MAX_LSP_RESPONSE_BYTES) {
        "LSP output frame exceeds ${ProtocolLimits.MAX_LSP_RESPONSE_BYTES} bytes"
    }
    val header = "Content-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.UTF_8)
    synchronized(output) {
        output.write(header)
        output.write(body)
        output.flush()
    }
}
