package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SnapshotQueryAuthorityException
import org.refactorkit.core.SymbolId
import org.refactorkit.core.Workspace
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.mcp.McpSession
import org.refactorkit.typescript.TypeScriptBuildModelIntegration
import org.refactorkit.typescript.TypeScriptProjectModelBuilder
import org.refactorkit.typescript.TypeScriptSemanticAdapter
import org.refactorkit.typescript.TypeScriptSemanticStart
import org.refactorkit.typescript.TypeScriptToolchainDiscoverer
import org.refactorkit.typescript.TypeScriptToolchainDiscovery
import org.refactorkit.typescript.TypeScriptToolchainRequest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TypeScriptSnapshotAuthoritySteps {
    private var workspace: Path? = null
    private var foreignWorkspace: Path? = null
    private var adapter: TypeScriptSemanticAdapter? = null
    private lateinit var snapshot: ProjectSnapshot
    private lateinit var stale: ProjectSnapshot
    private lateinit var foreign: ProjectSnapshot
    private var symbol: SymbolId? = null
    private lateinit var restartResult: TypeScriptSemanticStart

    @Given("a real {string} semantic session with a saved symbol and reference")
    fun prepare(language: String) {
        val root = Files.createTempDirectory("rk-ts-query-authority-").also { workspace = it }
        val foreignRoot = Files.createTempDirectory("rk-ts-query-foreign-").also { foreignWorkspace = it }
        val extension = if (language == "typescript") "ts" else "js"
        val path = Path.of("src/service.$extension")
        val content = "export function target() { return 1; }\nexport const used = target();\n"
        val config = """{"compilerOptions":{"allowJs":true,"checkJs":true},"include":["src/**/*"]}"""
        for (dir in listOf(root, foreignRoot)) {
            Files.createDirectories(dir.resolve("src"))
            Files.writeString(dir.resolve(path), content)
            Files.writeString(dir.resolve(if (language == "typescript") "tsconfig.json" else "jsconfig.json"), config)
        }
        val model = TypeScriptProjectModelBuilder().build(root)
        val node = System.getenv("PATH").split(System.getProperty("path.separator"))
            .map { Path.of(it).resolve("node") }.first { Files.isRegularFile(it) && Files.isExecutable(it) }
        var repository = Path.of("").toAbsolutePath()
        while (!Files.isRegularFile(repository.resolve("settings.gradle.kts"))) repository = requireNotNull(repository.parent)
        val packages = repository.resolve("qualification/typescript-toolchain/node_modules")
        val discovery = TypeScriptToolchainDiscoverer().discover(TypeScriptToolchainRequest(root,
            nodeExecutable = node, languageServerPackageRoot = packages.resolve("typescript-language-server"),
            typeScriptPackageRoot = packages.resolve("typescript")))
        val toolchain = assertIs<TypeScriptToolchainDiscovery.Available>(discovery, discovery.toString()).toolchain
        snapshot = TypeScriptBuildModelIntegration.attach(ProjectSnapshot(
            Workspace(root), emptyList(), listOf(SourceFile(path, content, language)),
        ))
        val session = TypeScriptSemanticAdapter(language, toolchain, model).also { adapter = it }
        assertIs<TypeScriptSemanticStart.Started>(session.start(snapshot))
        symbol = assertNotNull(session.searchSymbols(snapshot, "target").singleOrNull { it.name == "target" }).id
        assertTrue(session.findReferences(snapshot, requireNotNull(symbol)).isNotEmpty())
        stale = snapshot.copy(files = snapshot.files.map { it.copy(content = it.content.replace("target", "other")) })
        foreign = snapshot.copy(workspace = Workspace(foreignRoot))
        assertEquals(snapshot.hash, foreign.hash)
    }

    @When("snapshot queries use changed content or a different workspace with the same hash")
    fun query() {
        val session = requireNotNull(adapter)
        val selected = requireNotNull(symbol)
        for (invalid in listOf(foreign, stale)) {
            val failures = listOf(
                assertFailsWith<SnapshotQueryAuthorityException> { session.findReferences(invalid, selected) },
                assertFailsWith<SnapshotQueryAuthorityException> { session.findSymbol(invalid, selected) },
                assertFailsWith<SnapshotQueryAuthorityException> { session.searchSymbols(invalid, "target") },
            )
            assertTrue(failures.all { it.refusalCode == "typescript.snapshotQueryStale" })
            assertTransportRefusals(invalid, session, selected)
        }
        assertTrue(session.buildSymbols(foreign).symbols.isEmpty())
    }

    // Simulate a session/snapshot race without replacing the real language server.
    private fun assertTransportRefusals(invalid: ProjectSnapshot, session: TypeScriptSemanticAdapter, selected: SymbolId) {
        val language = snapshot.files.single().languageId
        val args = buildJsonObject { put("languageId", language); put("query", "target"); put("symbol", selected.value) }
        val operations = listOf("search", "definition", "references")
        val daemon = DaemonSession()
        val mcp = McpSession()
        daemon.dispatch("project.open", buildJsonObject { put("root", invalid.workspace.root.toString()) })
        for (transport in listOf(daemon, mcp)) {
            transport.javaClass.getDeclaredField("snapshot").apply { isAccessible = true }.set(transport, invalid)
            val field = transport.javaClass.getDeclaredField("semanticAdapters").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(transport) as MutableMap<String, TypeScriptSemanticAdapter>)[language] = session
        }
        try {
            for (operation in operations) {
                val failure = assertFailsWith<JsonRpcException> { daemon.dispatch("symbol.$operation", args) }
                assertEquals(JsonRpcErrorCodes.SNAPSHOT_CHANGED, failure.code)
                assertEquals("typescript.snapshotQueryStale", failure.data!!.jsonObject["refusalCode"]!!.jsonPrimitive.content)
                val result = mcp.dispatch("tools/call", buildJsonObject {
                    put("name", "symbol_$operation"); put("arguments", args)
                }).jsonObject
                assertEquals("true", result["isError"]!!.jsonPrimitive.content)
                val error = result["structuredContent"]!!.jsonObject["error"]!!.jsonObject
                assertEquals(JsonRpcErrorCodes.SNAPSHOT_CHANGED.toString(), error["code"]!!.jsonPrimitive.content)
                assertEquals("typescript.snapshotQueryStale", error["data"]!!.jsonObject["refusalCode"]!!.jsonPrimitive.content)
            }
        } finally {
            for (transport in listOf(daemon, mcp)) {
                val field = transport.javaClass.getDeclaredField("semanticAdapters").apply { isAccessible = true }
                (field.get(transport) as MutableMap<*, *>).clear()
            }
            daemon.close()
            mcp.close()
        }
    }

    @Then("the provider refuses every query and continues to resolve the original snapshot")
    fun verify() {
        val session = requireNotNull(adapter)
        assertEquals(symbol, assertNotNull(session.findSymbol(snapshot, requireNotNull(symbol))).id)
        assertTrue(session.findReferences(snapshot, requireNotNull(symbol)).isNotEmpty())
    }

    @When("the provider crashes and restart receives a different workspace with the same hash")
    fun crashAndRestartForeign() {
        val session = requireNotNull(adapter)
        val process = ProcessHandle.of(assertNotNull(session.sessionProvenance()).process.pid).orElseThrow()
        val descendants = process.descendants().use { it.toList() }
        try {
            assertTrue(process.destroyForcibly())
            process.onExit().get(5, TimeUnit.SECONDS)
        } finally {
            descendants.asReversed().forEach {
                if (it.isAlive) it.destroyForcibly()
                it.onExit().get(5, TimeUnit.SECONDS)
            }
        }
        restartResult = session.restart(foreign)
    }

    @Then("restart refuses the foreign workspace and recovers the original session")
    fun recoverOriginal() {
        val refused = assertIs<TypeScriptSemanticStart.Refused>(restartResult)
        assertTrue(refused.diagnostics.any { it.code == "typescript.restartSnapshotMismatch" })
        val session = requireNotNull(adapter)
        assertIs<TypeScriptSemanticStart.Started>(session.restart(snapshot))
        assertEquals(symbol, assertNotNull(session.findSymbol(snapshot, requireNotNull(symbol))).id)
    }

    @After
    fun close() {
        adapter?.close()
        workspace?.toFile()?.deleteRecursively()
        foreignWorkspace?.toFile()?.deleteRecursively()
    }
}
