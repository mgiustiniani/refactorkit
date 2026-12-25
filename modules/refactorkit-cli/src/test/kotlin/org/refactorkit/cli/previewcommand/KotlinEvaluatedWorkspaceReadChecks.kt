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
import org.refactorkit.jvm.KotlinWorkspaceSymbols
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.kotlin.KotlinSemanticToolchain
import org.refactorkit.kotlin.KotlinToolchainDiscoverer
import org.refactorkit.kotlin.KotlinToolchainDiscovery
import org.refactorkit.kotlin.KotlinToolchainRequest
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class KotlinEvaluatedWorkspaceReadChecks(
    private val path: String,
    private val saved: String,
    private val provider: String,
    private val module: String,
) {
    private val digest = MessageDigest.getInstance("SHA-256").digest(saved.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    private lateinit var authority: JsonObject
    private lateinit var main: String
    private lateinit var symbols: JsonObject
    private lateinit var launchers: JsonObject
    private lateinit var selection: JsonObject
    private lateinit var refusals: List<Pair<String, JsonObject>>

    fun query(daemon: DaemonSession, authority: JsonObject) {
        this.authority = authority
        val javaContext = authority.getValue("javaContext").jsonObject
        val context = daemon.dispatch("project.context.aggregate", buildJsonObject {
            put("sdkHome", javaContext.getValue("sdkHome"))
            put("expectedSnapshotHash", authority.getValue("expectedSnapshotHash"))
        }).jsonObject
        assertEquals(javaContext["expectedContextHash"], context["contextHash"])
        val modelModule = rows(context, "modules").single {
            it["providerId"] == JsonPrimitive(provider) && it["id"] == JsonPrimitive(module)
        }
        main = rows(modelModule, "sourceSets").single { it["kind"] == JsonPrimitive("main") }
            .getValue("id").jsonPrimitive.content
        val search = JsonObject(authority + buildJsonObject {
            put("requestId", "evaluated-search")
            put("workspaceSymbols", true)
            put("query", "WoRkSpAcEmArKeR")
        })
        selection = buildJsonObject {
            put("path", path)
            put("contentSha256", digest)
            put("position", range("main").getValue("start"))
        }
        val launcher = JsonObject(authority + buildJsonObject {
            put("requestId", "evaluated-launcher")
            put("scope", buildJsonObject { put("providerId", provider); put("moduleId", module); put("sourceSetId", main) })
            put("sourceSelection", selection)
        })
        symbols = daemon.dispatch("kotlin.symbols", search).jsonObject
        launchers = daemon.dispatch("kotlin.entryPoints", launcher).jsonObject
        refusals = listOf(
            "symbols" to daemon.dispatch("kotlin.symbols",
                JsonObject(search + ("expectedSnapshotHash" to JsonPrimitive("0".repeat(64))))).jsonObject,
            "candidates" to daemon.dispatch("kotlin.entryPoints",
                JsonObject(launcher + ("expectedSnapshotHash" to JsonPrimitive("0".repeat(64))))).jsonObject,
        )
        val cancelled = daemon.dispatch("kotlin.entryPoints", launcher, SemanticCancellationToken { true }).jsonObject
        assertRefusal(cancelled, "candidates", "intelligence.cancelled")
    }

    fun verify() {
        for (result in listOf(symbols, launchers)) {
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(authority["expectedSnapshotHash"], result["snapshotHash"])
            assertEquals(authority["semanticLease"], result["semanticLease"])
            assertEquals(authority["expectedIndexGeneration"], result["indexGeneration"])
            assertEquals(authority.getValue("javaContext").jsonObject["expectedContextHash"], result["contextHash"])
            assertEquals(JsonPrimitive(1), result["total"])
        }
        val symbol = rows(symbols, "symbols").single()
        val launcher = rows(launchers, "candidates").single()
        assertEquals(JsonPrimitive("workspaceMarker"), symbol["name"])
        val pkg = saved.lineSequence().first().removePrefix("package ").trim().removeSuffix(";")
        assertEquals(JsonPrimitive("$pkg.LaunchKt"), launcher["binaryName"])
        assertEquals(JsonPrimitive("([Ljava/lang/String;)V"), launcher["descriptor"])
        assertEquals(JsonPrimitive(false), launchers["complete"])
        assertEquals(selection, launchers["sourceSelection"])
        val owner = symbol.getValue("sourceSet").jsonObject
        assertEquals(JsonPrimitive(provider), owner["buildModelProviderId"])
        assertEquals(JsonPrimitive(module), owner["moduleId"])
        assertEquals(JsonPrimitive("main"), owner["sourceSetKind"])
        assertEquals(owner, launcher["sourceSet"])
        assertEquals(JsonObject(owner + ("sourceSetId" to JsonPrimitive(main))), launchers["scope"])
        assertLocation(symbol, "workspaceMarker")
        assertLocation(launcher, "main")
        for ((key, refused) in refusals) assertRefusal(refused, key, "kotlin.workspaceSymbolsAuthorityStale")
    }

    fun verifyRegistration(root: Path, compiler: JsonObject) {
        val toolchain = evaluatedKotlinToolchain(root, compiler)
        val registration = KotlinEvaluatedWorkspaceReads.registration(KotlinLanguageAdapter(), toolchain)
        fun without(op: String) = LanguageAdapterRegistry(listOf(registration.copy(descriptor = registration.descriptor.copy(
            capabilities = registration.descriptor.capabilities.filter { it.operation != op },
        ))))
        val searchOnly = without(KotlinEvaluatedWorkspaceReads.jvmLaunchers.operation)
        val launcherOnly = without(KotlinEvaluatedWorkspaceReads.workspaceSymbols.operation)
        val scope = KotlinWorkspaceSymbols.SourceSet(provider, module, main, test = false)
        assertNull(KotlinEvaluatedWorkspaceReads.search(launcherOnly, "workspaceMarker", 10))
        assertNotNull(KotlinEvaluatedWorkspaceReads.search(searchOnly, "workspaceMarker", 10))
        assertNull(KotlinEvaluatedWorkspaceReads.launchers(searchOnly, scope, 10, null))
        assertNotNull(KotlinEvaluatedWorkspaceReads.launchers(launcherOnly, scope, 10, null))
    }

    private fun assertLocation(result: JsonObject, name: String) {
        assertEquals(JsonPrimitive(digest), result["contentSha256"])
        assertEquals(buildJsonObject { put("path", path); put("range", range(name)) }, result["location"])
    }

    private fun range(name: String): JsonObject {
        val line = saved.lines().indexOfFirst { "fun /* 😀 */ $name(" in it }
        val start = saved.lines()[line].indexOf("$name(")
        fun position(column: Int) = buildJsonObject { put("line", line); put("character", column) }
        return buildJsonObject { put("start", position(start)); put("end", position(start + name.length)) }
    }

    private fun assertRefusal(result: JsonObject, key: String, code: String) {
        assertEquals(JsonPrimitive("refused"), result["status"], result.toString())
        assertEquals(JsonPrimitive(code), result.getValue("failure").jsonObject["code"])
        assertTrue(rows(result, key).isEmpty())
    }

    private fun rows(result: JsonObject, key: String) = result.getValue(key).jsonArray.map { it.jsonObject }
}

internal fun evaluatedKotlinToolchain(root: Path, compiler: JsonObject): KotlinSemanticToolchain {
    fun path(key: String) = Path.of(compiler.getValue(key).jsonPrimitive.content)
    return assertIs<KotlinToolchainDiscovery.Available>(KotlinToolchainDiscoverer().discover(
        KotlinToolchainRequest(root, path("jdkHome"), path("compilerJar"),
            compiler.getValue("compilerClasspath").jsonArray.map { Path.of(it.jsonPrimitive.content) }),
    )).toolchain
}
