package org.refactorkit.cli.previewcommand

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.jvm.KotlinEvaluatedWorkspaceReads
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinLanguageAdapter
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class KotlinMixedSavedOutlineChecks(
    private val path: String,
    private val saved: String,
    private val digest: String,
) {
    private lateinit var authority: JsonObject
    private lateinit var ready: JsonObject
    private lateinit var refusals: Map<String, JsonObject>

    fun query(daemon: DaemonSession, authority: JsonObject) {
        this.authority = authority
        val params = JsonObject(authority + buildJsonObject {
            put("requestId", "mixed-saved-outline")
            put("file", path)
            put("contentSha256", digest)
        })
        ready = daemon.dispatch("kotlin.symbols", params).jsonObject
        val javaContext = params.getValue("javaContext").jsonObject
        refusals = mapOf(
            "kotlin.symbolsSnapshotStale" to daemon.dispatch("kotlin.symbols",
                JsonObject(params + ("contentSha256" to JsonPrimitive("0".repeat(64))))).jsonObject,
            "kotlin.symbolsSessionStale" to daemon.dispatch("kotlin.symbols",
                JsonObject(params + ("semanticLease" to JsonPrimitive("stale")))).jsonObject,
            "java.context.contextStale" to daemon.dispatch("kotlin.symbols", JsonObject(params + (
                "javaContext" to JsonObject(javaContext + ("expectedContextHash" to JsonPrimitive("0".repeat(64))))
            ))).jsonObject,
            "intelligence.cancelled" to daemon.dispatch(
                "kotlin.symbols", params, SemanticCancellationToken { true },
            ).jsonObject,
        )
    }

    fun verify() {
        assertEquals(JsonPrimitive("ready"), ready["status"], ready.toString())
        assertEquals(JsonPrimitive(KotlinCompilerDiagnostics.SYMBOL_BACKEND), ready["backend"])
        assertEquals(JsonPrimitive("saved-source-classes"), ready["javaEvidence"])
        assertEquals(authority["expectedSnapshotHash"], ready["snapshotHash"])
        assertEquals(authority["semanticLease"], ready["semanticLease"])
        assertEquals(authority.getValue("javaContext").jsonObject["expectedContextHash"], ready["contextHash"])
        assertNotNull(ready["process"] as? JsonObject)
        assertEquals(buildJsonObject {
            put("kind", "saved-snapshot"); put("path", path); put("contentSha256", digest)
        }, ready["sourceAuthority"])
        val rows = ready.getValue("symbols").jsonArray.map { it.jsonObject }
        assertTrue(rows.all { it["file"] == JsonPrimitive(path) })
        val symbol = rows.single { it["name"] == JsonPrimitive("outlineLabel") }
        val line = saved.lines().indexOfFirst { "fun /* 😀 */ outlineLabel" in it }
        val column = saved.lines()[line].indexOf("outlineLabel")
        assertEquals(JsonPrimitive(line), symbol["startLine"])
        assertEquals(JsonPrimitive(column), symbol["startCharacter"])
        assertEquals(JsonPrimitive(column + "outlineLabel".length), symbol["endCharacter"])
        for ((code, refused) in refusals) {
            assertEquals(JsonPrimitive("refused"), refused["status"], refused.toString())
            assertEquals(JsonPrimitive(code), refused.getValue("failure").jsonObject["code"])
            assertTrue(refused.getValue("symbols").jsonArray.isEmpty())
            assertNull(refused["process"])
        }
    }

    fun verifyRegistration(root: Path, compiler: JsonObject) {
        val registration = KotlinEvaluatedWorkspaceReads.registration(KotlinLanguageAdapter(), evaluatedKotlinToolchain(root, compiler))
        val withoutOutline = registration.copy(descriptor = registration.descriptor.copy(
            capabilities = registration.descriptor.capabilities.filter { it.operation != "documentSymbols" },
        ))
        val relative = Path.of(path)
        val read = KotlinEvaluatedWorkspaceReads.documentOutline(LanguageAdapterRegistry(listOf(registration)), relative)
        assertNotNull(read)
        val searchOnly = LanguageAdapterRegistry(listOf(withoutOutline))
        assertNull(KotlinEvaluatedWorkspaceReads.documentOutline(searchOnly, relative))
        assertNotNull(KotlinEvaluatedWorkspaceReads.search(searchOnly, "outlineLabel", 10))
    }
}
