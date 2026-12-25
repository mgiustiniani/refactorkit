package org.refactorkit.cli.previewcommand

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.jvm.KotlinEvaluatedWorkspaceReads
import org.refactorkit.jvm.KotlinSavedDiagnostics
import org.refactorkit.kotlin.KotlinAdapterRegistration
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinLanguageAdapter
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class KotlinSavedDiagnosticsChecks(private val path: String, private val errorLine: Int) {
    private lateinit var authority: JsonObject
    private lateinit var bound: JsonObject
    private lateinit var plain: JsonObject
    private lateinit var refusals: Map<String, JsonObject>

    fun query(daemon: DaemonSession, authority: JsonObject) {
        this.authority = authority
        val params = JsonObject(authority + buildJsonObject {
            put("requestId", "bound-kotlin-diagnostics")
            put("path", path)
        })
        fun diagnostics(request: JsonObject, cancellation: SemanticCancellationToken = SemanticCancellationToken.NONE) =
            daemon.dispatch("kotlin.diagnostics", request, cancellation).jsonObject

        bound = diagnostics(params)
        plain = diagnostics(JsonObject(params - "javaContext" - "path" +
            ("requestId" to JsonPrimitive("plain-kotlin-diagnostics"))))
        val javaContext = params.getValue("javaContext").jsonObject
        refusals = mapOf(
            "kotlin.diagnosticsSnapshotStale" to diagnostics(JsonObject(params +
                ("expectedSnapshotHash" to JsonPrimitive("0".repeat(64))))),
            "kotlin.diagnosticsSessionStale" to diagnostics(JsonObject(params + ("semanticLease" to JsonPrimitive("stale")))),
            "java.context.contextStale" to diagnostics(JsonObject(params + ("javaContext" to JsonObject(javaContext +
                ("expectedContextHash" to JsonPrimitive("0".repeat(64))))))),
            "java.context.cancelled" to diagnostics(params, SemanticCancellationToken { true }),
        )
    }

    fun verify() {
        assertEquals(JsonPrimitive("ready"), bound["status"], bound.toString())
        assertEquals(JsonPrimitive("bound-kotlin-diagnostics"), bound["requestId"])
        assertEquals(JsonPrimitive("saved-source-classes"), bound["javaEvidence"])
        assertEquals(authority.getValue("javaContext").jsonObject["expectedContextHash"], bound["contextHash"])
        assertNotNull(bound["process"] as? JsonObject)
        val report = bound.getValue("diagnostics").jsonArray.map { it.jsonObject }
        val error = report.single { it["severity"] == JsonPrimitive("error") }
        assertEquals(JsonPrimitive(path), error["file"])
        assertEquals(JsonPrimitive(errorLine), error["line"])
        assertEquals(JsonPrimitive("line-only"), error["locationPrecision"])
        assertTrue(error.getValue("message").jsonPrimitive.content.contains("Return type mismatch"))
        assertNull(error["character"])

        assertEquals(JsonPrimitive("plain-kotlin-diagnostics"), plain["requestId"])
        assertNull(plain["contextHash"])
        assertEquals(JsonPrimitive("ready"), plain["status"], plain.toString())
        assertNotNull(plain["process"] as? JsonObject)
        val plainReport = plain.getValue("diagnostics").jsonArray.map { it.jsonObject }
        assertTrue(plainReport.contains(error), plain.toString())
        for (result in listOf(bound, plain)) {
            assertEquals(JsonPrimitive(KotlinCompilerDiagnostics.BACKEND), result["backend"])
            assertEquals(authority["expectedSnapshotHash"], result["snapshotHash"])
            assertEquals(authority["semanticLease"], result["semanticLease"])
        }
        for ((code, refused) in refusals) {
            assertEquals(JsonPrimitive("refused"), refused["status"], refused.toString())
            assertEquals(JsonPrimitive(code), refused.getValue("failure").jsonObject["code"])
            assertTrue(refused.getValue("diagnostics").jsonArray.isEmpty())
            assertNull(refused["process"])
        }
    }

    fun verifyRegistration(root: Path, compiler: JsonObject) {
        val registration = KotlinEvaluatedWorkspaceReads.registration(
            KotlinLanguageAdapter(), evaluatedKotlinToolchain(root, compiler),
        )
        val capability = assertNotNull(registration.descriptor.capabilities.singleOrNull { it.operation == "diagnostics" },
            "The evaluated Kotlin registry does not declare saved compiler diagnostics")
        assertEquals(SemanticEvidenceKind.COMPILER, capability.evidence)
        assertEquals(MutationAuthority.NONE, capability.mutationAuthority)
        val plain = KotlinAdapterRegistration.create()
        val relative = Path.of(path)
        fun withoutDiagnostics(registered: org.refactorkit.core.RegisteredLanguageAdapter) =
            LanguageAdapterRegistry(listOf(registered.copy(descriptor = registered.descriptor.copy(
                capabilities = registered.descriptor.capabilities.filter { it.operation != "diagnostics" },
            ))))

        assertNotNull(KotlinSavedDiagnostics.admit(LanguageAdapterRegistry(listOf(plain))))
        assertNull(KotlinSavedDiagnostics.admit(withoutDiagnostics(plain)))
        assertNotNull(KotlinEvaluatedWorkspaceReads.diagnostics(LanguageAdapterRegistry(listOf(registration)), relative))
        val outlineOnly = withoutDiagnostics(registration)
        assertNull(KotlinEvaluatedWorkspaceReads.diagnostics(outlineOnly, relative))
        assertNotNull(KotlinEvaluatedWorkspaceReads.documentOutline(outlineOnly, relative))
    }
}
