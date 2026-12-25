package org.refactorkit.java

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.ProtocolLimits
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.WorkspaceIndex
import java.nio.file.Path

/** Opt-in saved workspaceSymbols profile. The aggregate query keeps its existing authority. */
object JavaSavedWorkspaceSymbolsProtocol {
    const val FEATURE = "javaSavedWorkspaceSymbolsV1"
    const val CONTENT_SHA256_FEATURE = "javaSavedWorkspaceSymbolsContentSha256"
    const val EVALUATED_GRADLE_FEATURE = "javaSavedWorkspaceSymbolsEvaluatedGradleV1"
    const val SELECTOR = "javaSavedWorkspaceSymbols"
    private const val KIND = "workspaceSymbols"

    fun registered(): Boolean = JavaAdapterRegistration.savedWorkspaceSymbolsRead
        .let { it.evidence == SemanticEvidenceKind.COMPILER && it.mutationAuthority == MutationAuthority.NONE &&
            it.stability != CapabilityStability.REFUSED && it.stability != CapabilityStability.NOT_APPLICABLE }

    fun query(
        params: JsonObject,
        base: JavaProjectContextRequest,
        scan: () -> ProjectSnapshot,
        cancellation: SemanticCancellationToken,
        index: WorkspaceIndex,
    ): JsonObject {
        val request = parse(params, base)
        fun response() = buildJsonObject {
            put("schemaVersion", 1)
            put("requestId", request.id)
            put("kind", KIND)
            put("snapshotHash", index.snapshotHash)
            put("indexGeneration", index.generation)
        }
        fun refused(code: String, message: String) = buildJsonObject {
            response().forEach { (key, value) -> put(key, value) }
            put("status", "refused")
            put("error", buildJsonObject { put("code", code); put("message", message) })
        }

        if (base.expectedSnapshotHash != index.snapshotHash) return refused(
            "intelligence.snapshotStale", "Expected workspace index snapshot is stale",
        )
        if (request.generation != index.generation) return refused(
            "intelligence.indexStale", "Expected workspace index generation is stale",
        )
        val supportedScope = when (request.scope.providerId) {
            JavaSavedWorkspaceSymbols.MAVEN_PROVIDER -> base.contextSchemaVersion in setOf("java-project-context-v2", "java-project-context-v3")
            JavaSavedWorkspaceSymbols.GRADLE_PROVIDER -> base.contextSchemaVersion == "java-project-context-v3"
            else -> false
        }
        if (request.sourceAuthority != "saved-snapshot" || !supportedScope) {
            val supportedBuild = if (base.contextSchemaVersion == "java-project-context-v3") "Maven or evaluated Gradle" else "Maven"
            return refused("java.savedWorkspaceSymbols.scopeUnsupported",
                "Supported scope is an explicit saved $supportedBuild MAIN or TEST SDK context")
        }

        val scoped = base.copy(
            providerId = request.scope.providerId,
            moduleId = request.scope.moduleId,
            sourceSetId = request.scope.sourceSetId,
            requiredFacts = base.requiredFacts + JavaProjectContextFact.COMPILER_OPTIONS,
        )
        return try {
            val result = JavaBoundContext.read(scoped, scan, cancellation) { context ->
                JavaSavedWorkspaceSymbols.query(context, request.scope, request.query, request.limit, cancellation)
            }
            JavaSavedWorkspaceSymbols.requireActive(cancellation)
            when (result) {
                is JavaBoundReadResult.Refused -> refused(result.code, result.message)
                is JavaBoundReadResult.Available -> {
                    val paths = result.value.items.map { it.path }.toSet()
                    val digests = index.sources.asSequence().filter { it.path in paths && it.languageId == "java" }
                        .associate { it.path to it.contentSha256 }
                    if (digests.size != paths.size) return refused(
                        "java.savedWorkspaceSymbols.sourceUnavailable", "The captured index does not attest every result document",
                    )
                    val ready = render(response(), request.scope, result.context, result.value, digests)
                    if (ready.toString().toByteArray(Charsets.UTF_8).size > JavaEntryPointQueryProtocol.PAYLOAD_MAX_BYTES) {
                        refused("java.savedWorkspaceSymbols.responseLimit", "The scoped symbol response exceeds its UTF-8 payload budget")
                    } else ready
                }
            }
        } catch (_: JdtJavaAnalysisCancelledException) {
            refused("intelligence.cancelled", "Saved Java symbol search was cancelled")
        } catch (_: JdtJavaAnalysisLimitException) {
            refused("java.savedWorkspaceSymbols.analysisLimit", "The captured Java analysis exceeds its bounds")
        }
    }

    private data class Request(
        val id: String,
        val generation: Long,
        val scope: JavaSavedSymbolScope,
        val sourceAuthority: String,
        val query: String,
        val limit: Int,
    )

    private fun parse(params: JsonObject, base: JavaProjectContextRequest): Request {
        require(params.keys.all { it in setOf("requestId", "kind", "languageId", "expectedSnapshotHash",
            "expectedIndexGeneration", "sourceAuthority", "javaContext", SELECTOR, "query", "limit", "priority",
        ) }) { "Unknown saved Java symbol query field" }
        require(text(params, "kind") == KIND && text(params, "languageId") == "java") {
            "Saved Java symbol search requires Java workspaceSymbols"
        }
        val id = text(params, "requestId")
        require(id.isNotBlank() && id.length <= ProtocolLimits.MAX_DIAGNOSTICS_REQUEST_ID_CHARS) { "Invalid requestId" }
        require(base.sdkHome != null && base.expectedContextHash != null &&
            "contextSchemaVersion" in params.getValue("javaContext").let { it as JsonObject }) {
            "Saved Java symbol search requires an explicit SDK context schema"
        }
        val generation = (params["expectedIndexGeneration"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull
        require(generation != null && generation >= 1) { "expectedIndexGeneration must be a positive integer" }
        val source = params["sourceAuthority"] as? JsonObject ?: throw IllegalArgumentException("sourceAuthority is required")
        val kind = text(source, "kind")
        require(kind != "saved-snapshot" || source.keys == setOf("kind")) { "Saved sourceAuthority requires only its kind" }
        val selector = params[SELECTOR] as? JsonObject ?: throw IllegalArgumentException("A saved Java source scope is required")
        require(selector.keys == setOf("providerId", "moduleId", "sourceSetId")) {
            "Saved Java source scope requires exact provider, module and source-set IDs"
        }
        fun scopeId(key: String) = text(selector, key).also {
            require(it.isNotBlank() && it.length <= 1_024) { "Invalid source scope ID" }
        }
        val scope = JavaSavedSymbolScope(scopeId("providerId"), scopeId("moduleId"), scopeId("sourceSetId"))
        val query = params["query"]?.let { text(params, "query") }.orEmpty()
        require(query.length <= ProtocolLimits.MAX_INTELLIGENCE_QUERY_CHARS) { "Java symbol query is too long" }
        val limit = params["limit"]?.let {
            (it as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.intOrNull
                ?: throw IllegalArgumentException("Symbol limit must be an integer")
        } ?: 100
        require(limit in 1..ProtocolLimits.MAX_SYMBOL_RESULTS) { "Symbol limit is outside the supported range" }
        require(params["priority"] == null || text(params, "priority") in setOf("interactive", "normal", "background")) {
            "Invalid query priority"
        }
        return Request(id, generation, scope, kind, query, limit)
    }

    private fun text(params: JsonObject, key: String): String {
        val value = params[key] as? JsonPrimitive
        require(value != null && value.isString && '\u0000' !in value.content) { "$key must be a string" }
        return value.content
    }

    private fun render(
        common: JsonObject,
        scope: JavaSavedSymbolScope,
        context: JavaBoundContext,
        value: JavaSavedSymbolSelection,
        digests: Map<Path, String>,
    ): JsonObject = buildJsonObject {
        common.forEach { (key, field) -> put(key, field) }
        put("status", "ready")
        put("contextHash", context.view.contextHash)
        put("contextSchemaVersion", context.contextSchemaVersion)
        put("platformIdentities", JsonArray(context.view.sdk.map { JsonPrimitive(it.identitySha256) }))
        put("sourceAuthority", buildJsonObject {
            put("kind", "saved-snapshot")
            put(SELECTOR, buildJsonObject {
                put("providerId", scope.providerId)
                put("moduleId", scope.moduleId)
                put("sourceSetId", scope.sourceSetId)
                put("sourceSetKind", value.kind.name.lowercase())
                put("scopeAnalysisComplete", true)
                put("provenanceHash", value.provenanceHash)
            })
        })
        put("coverage", "declarations")
        put("missingProviderLanguages", JsonArray(emptyList()))
        put("total", value.total)
        put("returned", value.items.size)
        put("truncated", value.total > value.items.size)
        put("items", buildJsonArray {
            value.items.forEach { symbol -> add(buildJsonObject {
                put("id", symbol.qualifiedName)
                put("name", symbol.simpleName)
                put("symbolKind", symbol.kind.name.lowercase().replace('_', '-'))
                put("languageId", "java")
                put("providerId", JdtJavaAnalysisCache.PROVIDER_ID)
                put("backend", JdtJavaAnalysisCache.BACKEND)
                put("evidence", "compiler")
                put("completeness", "semantic")
                put("provenanceHash", value.provenanceHash)
                put("contentSha256", digests.getValue(symbol.path))
                put("location", buildJsonObject {
                    put("path", ProtocolPath.serialize(symbol.path))
                    put("range", buildJsonObject {
                        put("start", position(symbol.sourceRange.start))
                        put("end", position(symbol.sourceRange.end))
                    })
                })
            }) }
        })
    }

    private fun position(value: SourcePosition) = buildJsonObject {
        put("line", value.line)
        put("character", value.character)
    }
}
