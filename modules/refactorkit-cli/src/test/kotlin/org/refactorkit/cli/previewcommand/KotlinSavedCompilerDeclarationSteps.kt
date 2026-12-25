package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SymbolId
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.jvm.KotlinSavedCompilerDeclarations
import org.refactorkit.kotlin.KotlinAdapterRegistration
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerSymbolsResult
import org.refactorkit.mcp.McpSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KotlinSavedCompilerDeclarationSteps {
    private lateinit var workspace: Path
    private lateinit var compiler: JsonObject
    private lateinit var before: Map<Path, String>
    private val sourcePath = Path.of("src/main/kotlin/example/Names.kt")
    private lateinit var daemonSearch: JsonObject
    private lateinit var mcpSearch: JsonObject
    private lateinit var daemonDefinitions: List<JsonObject>
    private lateinit var mcpDefinitions: List<JsonObject>
    private lateinit var daemonStale: JsonObject
    private lateinit var mcpStale: String
    private lateinit var daemonOutline: JsonObject
    private lateinit var daemonOutlineRefusals: List<JsonObject>

    @Given("a saved Kotlin Maven file with two overloads and a verified compiler")
    fun fixture() {
        val selector = System.getenv("REFACTORKIT_MIXED_JVM_COMPILER")
        assumeTrue(!selector.isNullOrBlank(), "Set REFACTORKIT_MIXED_JVM_COMPILER to the verified Kotlin compiler configuration")
        compiler = Json.parseToJsonElement(Files.readString(Path.of(requireNotNull(selector)))).jsonObject
        workspace = Files.createTempDirectory("rk-kotlin-registered-declarations-")
        Files.writeString(workspace.resolve("pom.xml"), """
            <project><modelVersion>4.0.0</modelVersion><groupId>example</groupId>
            <artifactId>compiler-declarations</artifactId><version>1</version>
            <properties><maven.compiler.release>21</maven.compiler.release></properties>
            <build><plugins><plugin><groupId>org.jetbrains.kotlin</groupId><artifactId>kotlin-maven-plugin</artifactId>
            <version>2.0.21</version><configuration><jvmTarget>21</jvmTarget></configuration></plugin></plugins></build>
            </project>
        """.trimIndent())
        val file = workspace.resolve(sourcePath)
        Files.createDirectories(file.parent)
        Files.writeString(file, "package example\n/* 😀 */ fun findExact(value: Int) = value\n" +
            "fun findExact(value: String) = value\nfun outside() = 0\n")
        before = images()
    }

    @When("the daemon requests the outline of that saved Kotlin file")
    fun readOutline() {
        Files.writeString(workspace.resolve(sourcePath.resolveSibling("Peer.kt")), "package example\nfun peer() = 0\n")
        before = images()
        DaemonSession().use { daemon ->
            daemon.dispatch("project.open", buildJsonObject { put("root", workspace.toString()) })
            val started = daemon.dispatch("kotlin.semantic.start", compiler).jsonObject
            assertEquals(JsonPrimitive("started"), started["status"], started.toString())
            val authority = request(started.getValue("snapshotHash"), started.getValue("semanticLease"))
            val params = JsonObject(authority + mapOf(
                "file" to JsonPrimitive("src/main/kotlin/example/Names.kt"),
                "documentOutline" to JsonPrimitive(true),
            ))
            daemonOutlineRefusals = listOf(
                daemon.dispatch("kotlin.symbols", staleLease(params)).jsonObject,
                daemon.dispatch("kotlin.symbols", params, SemanticCancellationToken { true }).jsonObject,
            )
            daemonOutline = daemon.dispatch("kotlin.symbols", params).jsonObject
            assertEquals(started["snapshotHash"], daemonOutline["snapshotHash"])
            assertEquals(started["semanticLease"], daemonOutline["semanticLease"])
        }
    }

    @Then("the outline retains the compiler ranges and refuses cancelled or stale reads")
    fun verifyOutline() {
        assertEquals(JsonPrimitive("ready"), daemonOutline["status"], daemonOutline.toString())
        assertEquals(JsonPrimitive(KotlinCompilerDiagnostics.SYMBOL_BACKEND), daemonOutline["backend"])
        assertNotNull(daemonOutline["process"] as? JsonObject)
        val rows = symbols(daemonOutline)
        assertTrue(rows.all { it["file"] == JsonPrimitive("src/main/kotlin/example/Names.kt") })
        val functions = rows.filter { it["kind"] == JsonPrimitive("function") }
        assertEquals(listOf("findExact", "findExact", "outside"), functions.map { it.getValue("name").jsonPrimitive.content }.sorted())
        assertEquals(3, functions.map { it["id"] }.toSet().size)
        for (row in functions) {
            val name = row.getValue("name").jsonPrimitive.content
            val line = before.getValue(sourcePath).lines()[row.getValue("startLine").jsonPrimitive.content.toInt()]
            assertEquals(JsonPrimitive(line.indexOf(name)), row["startCharacter"])
        }
        for (refused in daemonOutlineRefusals) {
            assertEquals(JsonPrimitive("refused"), refused["status"])
            assertEquals(JsonPrimitive("kotlin.symbolsSessionStale"), refused.getValue("failure").jsonObject["code"])
            assertTrue(symbols(refused).isEmpty())
            assertEquals(JsonNull, refused["process"])
        }
    }

    @Then("the outline requires its own document capability before invoking the compiler")
    fun verifyOutlineAdmission() {
        val registration = KotlinAdapterRegistration.create()
        val snapshot = JavaProjectScanner().scan(workspace)
        val withoutOutline = registration.copy(descriptor = registration.descriptor.copy(
            capabilities = registration.descriptor.capabilities.filter { it.operation != "documentSymbols" },
        ))
        assertNull(KotlinSavedCompilerDeclarations.outline(
            LanguageAdapterRegistry(listOf(withoutOutline)), snapshot, sourcePath, SemanticCancellationToken.NONE,
        ))
        val result = assertIs<KotlinCompilerSymbolsResult.Refused>(
            assertNotNull(KotlinSavedCompilerDeclarations.outline(
                LanguageAdapterRegistry(listOf(registration)), snapshot, sourcePath, SemanticCancellationToken.NONE,
            )).compiler,
        )
        assertEquals("kotlin.toolchainNotConfigured", result.reason.code)
        assertNull(result.attestation.process)
        assertEquals(before, images())
        assertFalse(Files.exists(workspace.resolve(".refactorkit/transactions")))
    }

    @When("the daemon and MCP search and resolve its saved Kotlin declarations")
    fun read() {
        val root = buildJsonObject { put("root", workspace.toString()) }
        DaemonSession().use { daemon ->
            daemon.dispatch("project.open", root)
            val started = daemon.dispatch("kotlin.semantic.start", compiler).jsonObject
            assertEquals(JsonPrimitive("started"), started["status"], started.toString())
            val authority = request(started.getValue("snapshotHash"), started.getValue("semanticLease"))
            daemonSearch = daemon.dispatch("kotlin.symbols", searchParams(authority)).jsonObject
            daemonDefinitions = symbols(daemonSearch).map { symbol ->
                daemon.dispatch("kotlin.definition", definitionParams(authority, symbol)).jsonObject
            }
            daemonStale = daemon.dispatch("kotlin.symbols", searchParams(staleLease(authority))).jsonObject
        }
        McpSession().use { mcp ->
            fun tool(name: String, parameters: JsonObject): String {
                val reply = mcp.dispatch("tools/call", buildJsonObject {
                    put("name", name)
                    put("arguments", parameters)
                }).jsonObject
                assertEquals(JsonPrimitive(false), reply["isError"], reply.toString())
                return reply.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
            }
            tool("project_scan", root)
            val started = tool("kotlin_semantic_start", compiler)
            val match = requireNotNull(Regex("Semantic lease: (\\S+)\\. Snapshot: ([a-f0-9]{64})\\.").find(started)) { started }
            val authority = request(JsonPrimitive(match.groupValues[2]), JsonPrimitive(match.groupValues[1]))
            mcpSearch = Json.parseToJsonElement(tool("kotlin_symbols", searchParams(authority))).jsonObject
            mcpDefinitions = symbols(mcpSearch).map { symbol ->
                Json.parseToJsonElement(tool("kotlin_definition", definitionParams(authority, symbol))).jsonObject
            }
            mcpStale = tool("kotlin_symbols", searchParams(staleLease(authority)))
        }
    }

    @Then("both surfaces return compiler declarations at the same UTF-16 locations and refuse stale leases")
    fun verifyRead() {
        val daemonRows = symbols(daemonSearch)
        assertEquals(2, daemonRows.size, daemonSearch.toString())
        assertEquals(2, daemonRows.map { it["id"] }.toSet().size)
        assertEquals(daemonRows.toSet(), symbols(mcpSearch).toSet())
        val lines = before.getValue(sourcePath).lines()
        daemonRows.forEach { row ->
            assertEquals(JsonPrimitive("findExact"), row["name"])
            assertEquals(JsonPrimitive(sourcePath.toString().replace('\\', '/')), row["file"])
            val line = lines[row.getValue("startLine").jsonPrimitive.content.toInt()]
            assertEquals(JsonPrimitive(line.indexOf("findExact")), row["startCharacter"])
        }
        for (result in listOf(daemonSearch, mcpSearch) + daemonDefinitions + mcpDefinitions) {
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(JsonPrimitive(KotlinCompilerDiagnostics.SYMBOL_BACKEND), result["backend"])
            assertEquals(daemonSearch["snapshotHash"], result["snapshotHash"])
            assertNotNull(result["process"] as? JsonObject)
        }
        assertEquals(daemonRows.toSet(), daemonDefinitions.flatMap(::symbols).toSet())
        assertEquals(daemonRows.toSet(), mcpDefinitions.flatMap(::symbols).toSet())
        assertEquals(JsonPrimitive("refused"), daemonStale["status"])
        assertEquals(JsonPrimitive("kotlin.symbolsSessionStale"), daemonStale.getValue("failure").jsonObject["code"])
        assertTrue(symbols(daemonStale).isEmpty())
        assertTrue(mcpStale.startsWith("Refused [kotlin.symbolsSessionStale]:"), mcpStale)
    }

    @Then("an absent Kotlin declaration capability cannot run the compiler or modify saved sources")
    fun verifyAdmission() {
        val registration = KotlinAdapterRegistration.create()
        val snapshot = JavaProjectScanner().scan(workspace)
        val selectors = mapOf(
            "workspaceSymbols" to KotlinSavedCompilerDeclarations.Selection("findExact", sourcePath, null),
            "definition" to KotlinSavedCompilerDeclarations.Selection("", sourcePath,
                SymbolId(symbols(daemonSearch).first().getValue("id").jsonPrimitive.content)),
        )
        val full = LanguageAdapterRegistry(listOf(registration))
        for ((operation, selection) in selectors) {
            val omitted = registration.copy(descriptor = registration.descriptor.copy(
                capabilities = registration.descriptor.capabilities.filter { it.operation != operation },
            ))
            assertNull(KotlinSavedCompilerDeclarations.read(LanguageAdapterRegistry(listOf(omitted)), snapshot, selection))
            val result = assertIs<KotlinCompilerSymbolsResult.Refused>(
                assertNotNull(KotlinSavedCompilerDeclarations.read(full, snapshot, selection)).compiler,
            )
            assertEquals("kotlin.toolchainNotConfigured", result.reason.code)
            assertNull(result.attestation.process)
        }
        assertEquals(before, images())
        assertFalse(Files.exists(workspace.resolve(".refactorkit/transactions")))
    }

    private fun request(snapshot: kotlinx.serialization.json.JsonElement, lease: kotlinx.serialization.json.JsonElement) =
        buildJsonObject {
            put("requestId", "kotlin-declarations")
            put("expectedSnapshotHash", snapshot)
            put("semanticLease", lease)
        }

    private fun searchParams(authority: JsonObject) = JsonObject(authority + mapOf(
        "query" to JsonPrimitive("findExact"), "file" to JsonPrimitive("src/main/kotlin/example/Names.kt"),
    ))

    private fun definitionParams(authority: JsonObject, symbol: JsonObject) =
        JsonObject(authority + ("symbol" to symbol.getValue("id")))

    private fun staleLease(authority: JsonObject) =
        JsonObject(authority + ("semanticLease" to JsonPrimitive("stale")))

    private fun symbols(result: JsonObject) = result.getValue("symbols").jsonArray.map { it.jsonObject }

    private fun images(): Map<Path, String> = Files.walk(workspace).use { paths ->
        paths.filter(Files::isRegularFile).toList().associate { workspace.relativize(it) to Files.readString(it) }
    }

    @After
    fun closeFixture() {
        if (::workspace.isInitialized) {
            Files.walk(workspace).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
