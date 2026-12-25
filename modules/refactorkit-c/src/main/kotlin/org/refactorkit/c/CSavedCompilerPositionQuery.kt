package org.refactorkit.c

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolLimits
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.WorkspaceIndex
import java.nio.file.Path

/** Read-only daemon projection of the saved C compiler cursor service. */
object CSavedCompilerPositionQuery {
    const val FEATURE = "cSavedCompilerPositionNavigationV1"
    const val PARALLEL_FEATURE = "parallelCSavedPosition"
    private const val PROVIDER = "clang.c-saved-position.v1"
    private val hashFormat = Regex("[0-9a-f]{64}")
    private val fields = setOf(
        "requestId", "kind", "languageId", "path", "position", "sourceAuthority",
        "expectedSnapshotHash", "expectedIndexGeneration", "priority", "limit",
        "includeDeclaration", "cSavedPosition", "clang", "clangd", "clangFormat", PARALLEL_FEATURE,
    )

    data class ParallelAuthority(val snapshotHash: String, val indexGeneration: Long)

    fun parallelAuthority(params: JsonObject): ParallelAuthority? {
        when (params[PARALLEL_FEATURE]) {
            null, JsonPrimitive(false) -> return null
            JsonPrimitive(true) -> Unit
            else -> invalid("$PARALLEL_FEATURE must be boolean")
        }
        if (params["languageId"] != JsonPrimitive("c") ||
            params["kind"] !in setOf(JsonPrimitive("definition"), JsonPrimitive("references")) ||
            params["cSavedPosition"] !is JsonObject ||
            params["sourceAuthority"] != JsonObject(mapOf("kind" to JsonPrimitive("saved-snapshot"))) ||
            !fields.containsAll(params.keys)
        ) invalid("$PARALLEL_FEATURE requires a saved C compiler cursor query")
        val generation = params.indexGeneration()
            ?: invalid("$PARALLEL_FEATURE requires a positive expectedIndexGeneration")
        return ParallelAuthority(params.requiredHash("expectedSnapshotHash"), generation)
    }

    fun registered(): Boolean =
        CLanguageRegistration.compilerReadDeclared(CLanguageRegistration.definition) &&
            CLanguageRegistration.compilerReadDeclared(CLanguageRegistration.references)

    fun execute(
        snapshot: ProjectSnapshot,
        index: WorkspaceIndex,
        params: JsonObject,
        cancellation: SemanticCancellationToken,
        discover: () -> ClangSemanticToolchain,
    ): JsonObject {
        val requestId = params.requiredText("requestId")
        val kind = params.requiredText("kind")
        if (requestId.isBlank() || requestId.length > ProtocolLimits.MAX_DIAGNOSTICS_REQUEST_ID_CHARS ||
            kind !in setOf("definition", "references") || params.requiredText("languageId") != "c" ||
            (params.keys - fields).isNotEmpty()
        ) invalid("C saved cursor queries require a bounded requestId, languageId c and definition or references")
        if ("priority" in params && params.requiredText("priority") !in setOf("interactive", "normal", "background")) {
            invalid("C cursor query priority is invalid")
        }
        val point = params["position"] as? JsonObject ?: invalid("C cursor query requires position")
        if (point.keys != setOf("line", "character")) invalid("C cursor position requires line and character")
        val position = SourcePosition(point.coordinate("line"), point.coordinate("character"))
        val file = try {
            ProtocolPath.parseRelative(params.requiredText("path"))
        } catch (_: IllegalArgumentException) {
            invalid("C cursor path must be workspace-relative")
        }
        val expected = params.requiredHash("expectedSnapshotHash")
        val binding = params["cSavedPosition"] as? JsonObject ?: invalid("C cursor query requires cSavedPosition")
        if (binding.keys != setOf("expectedSourceSha256")) invalid("C cursor query requires only expectedSourceSha256 in cSavedPosition")
        val expectedSource = binding.requiredHash("expectedSourceSha256")
        val expectedGeneration = params.indexGeneration()
        val limit = params["limit"]?.let {
            (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull?.takeIf { value -> value in 1..200 }
                ?: invalid("C cursor result limit must be in 1..200")
        } ?: 200
        val includeDeclaration = params["includeDeclaration"]?.let {
            when (it) {
                JsonPrimitive(true) -> true
                JsonPrimitive(false) -> false
                else -> invalid("includeDeclaration must be a boolean")
            }
        } ?: false

        val responseFields = buildJsonObject {
            put("schemaVersion", 1)
            put("requestId", requestId)
            put("kind", kind)
            put("snapshotHash", index.snapshotHash)
            put("indexGeneration", index.generation)
        }
        fun refused(code: String, message: String) = JsonObject(responseFields + buildJsonObject {
            put("status", "refused")
            put("error", buildJsonObject { put("code", code); put("message", message) })
        })
        try {
            requireCCursorActive(cancellation)
            if (params["sourceAuthority"] != JsonObject(mapOf("kind" to JsonPrimitive("saved-snapshot")))) {
                return refused("c.navigation.savedSnapshotRequired", "C compiler cursor queries require saved-snapshot authority")
            }
            if (expected != snapshot.hash || expected != index.snapshotHash) return refused("c.navigation.snapshotStale", "Expected C query snapshot is stale")
            if (expectedGeneration != null && expectedGeneration != index.generation) {
                return refused("intelligence.indexStale", "Expected workspace index generation is stale")
            }
            val selection = CCompilerNavigationSelection(
                CCompilerNavigationTarget.Cursor(file, position, expectedSource), includeDeclaration,
            ) { limit }
            val request = CCompilerSnapshotRead(snapshot, expected, selection, cancellation)
            val (symbol, items, evidence) = if (kind == "definition") {
                val definition = CLanguageRegistration.read(CLanguageRegistration.definition, request, discover)
                    ?: return refused("c.navigation.cursorUnavailable", "No unique captured C definition at the cursor")
                Triple(definition.requestedSymbolId, listOf(definition.site), definition.evidence)
            } else {
                val references = CLanguageRegistration.read(CLanguageRegistration.references, request, discover)
                    ?: return refused("c.navigation.cursorUnavailable", "No unique captured C declaration at the cursor")
                Triple(references.requestedSymbolId, references.items, references.evidence)
            }
            requireCCursorActive(cancellation)
            return JsonObject(responseFields + buildJsonObject {
                put("status", "ready")
                put("providerId", PROVIDER)
                put("evidence", "compiler")
                put("coverage", "captured-family")
                put("symbolId", symbol)
                put("compilationContextHash", evidence.compilationContextHash)
                put("sourceAuthority", buildJsonObject {
                    put("kind", "saved-snapshot")
                    put("path", ProtocolPath.serialize(file))
                    put("sha256", expectedSource)
                    put("position", position.render())
                })
                put("items", JsonArray(items.map(CCompilerNavigationSite::positionResult)))
            })
        } catch (failure: CCompilerReadFailure) {
            if (failure.kind == CCompilerReadFailureKind.INVALID_ARGUMENT) invalid(failure.message.orEmpty())
            return refused(failure.code ?: "c.navigation.cursorUnavailable", failure.message.orEmpty())
        }
    }

    private fun JsonObject.indexGeneration(): Long? = get("expectedIndexGeneration")?.let {
        (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull?.takeIf { value -> value > 0 }
            ?: invalid("expectedIndexGeneration must be a positive integer")
    }

    private fun JsonObject.requiredText(field: String): String =
        (get(field) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
            ?: invalid("C cursor query requires a string for $field")

    private fun JsonObject.requiredHash(field: String): String =
        requiredText(field).takeIf(hashFormat::matches) ?: invalid("C cursor $field must be a SHA-256 digest")

    private fun JsonObject.coordinate(field: String): Int =
        (get(field) as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull?.takeIf { it >= 0 }
            ?: invalid("C cursor $field must be a non-negative integer")

    private fun invalid(message: String): Nothing = throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, message)
}

private fun SourcePosition.render() = buildJsonObject {
    put("line", line)
    put("character", character)
}

private fun CCompilerNavigationSite.positionResult() = buildJsonObject {
    put("path", ProtocolPath.serialize(file))
    put("range", buildJsonObject {
        put("start", range.start.render())
        put("end", range.end.render())
    })
    put("translationUnits", JsonArray(translationUnits.sortedBy(Path::toString).map { JsonPrimitive(ProtocolPath.serialize(it)) }))
}
