package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.ImmutableEditorOverlayDocument
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourcePosition
import org.refactorkit.treesitter.ExternalHoverProjection
import org.refactorkit.treesitter.ExternalLspAdapter
import org.refactorkit.treesitter.GenericProjectScanner
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ExternalLspOverlayConcurrencySteps {
    private lateinit var root: Path
    private lateinit var snapshot: ProjectSnapshot
    private var adapter: ExternalLspAdapter? = null
    private var providerPid: Long? = null
    private val pool = Executors.newFixedThreadPool(2)
    private val path = Path.of("sample.ts")
    private val saved = "export const value = 0;\n"
    private val outcomes = mutableListOf<Pair<ExternalHoverProjection, ExternalHoverProjection>>()

    @Given("a real TypeScript language server and two distinct captured overlays")
    fun prepare() {
        println("ExternalLspAdapter code source=${ExternalLspAdapter::class.java.protectionDomain.codeSource.location}")
        root = Files.createTempDirectory("rk-lsp-overlay-concurrency-")
        Files.writeString(root.resolve(path), saved)
        snapshot = GenericProjectScanner(mapOf("ts" to "typescript")).scan(root)
        var repository = Path.of("").toAbsolutePath()
        while (!Files.isRegularFile(repository.resolve("settings.gradle.kts"))) repository = requireNotNull(repository.parent)
        val packages = repository.resolve("qualification/typescript-toolchain/node_modules")
        val node = System.getenv("PATH").split(System.getProperty("path.separator"))
            .map { Path.of(it).resolve("node") }.first { Files.isRegularFile(it) && Files.isExecutable(it) }
        val options = buildJsonObject { put("tsserver", buildJsonObject { put("path", packages.resolve("typescript/lib/tsserver.js").toString()) }) }
        val provider = ExternalLspAdapter("typescript", listOf(node.toString(),
            packages.resolve("typescript-language-server/lib/cli.mjs").toString(), "--stdio"),
            initializationOptionsJson = options.toString(), requestTimeoutMillis = 20_000).also { adapter = it }
        provider.start(snapshot)
        assertTrue(provider.isRunning, provider.lastFailure.toString())
        providerPid = assertNotNull(provider.sessionProvenance).process.pid
    }

    @When("two callers repeatedly request hover for those overlays concurrently")
    fun queryConcurrently() {
        val provider = requireNotNull(adapter)
        repeat(8) { iteration ->
            val first = overlay(2L * iteration + 1, "number", "1")
            val second = overlay(2L * iteration + 2, "string", "\"x\"")
            val barrier = CyclicBarrier(3)
            val a = pool.submit<ExternalHoverProjection> { barrier.await(); provider.buildOverlayHover(snapshot, first, path, SourcePosition(0, 15)) }
            val b = pool.submit<ExternalHoverProjection> { barrier.await(); provider.buildOverlayHover(snapshot, second, path, SourcePosition(0, 15)) }
            barrier.await(10, TimeUnit.SECONDS)
            outcomes += a.get(45, TimeUnit.SECONDS) to b.get(45, TimeUnit.SECONDS)
            if (!provider.isRunning) return
        }
    }

    private fun overlay(version: Long, type: String, value: String) = ImmutableEditorOverlay.create(
        snapshot, listOf(ImmutableEditorOverlayDocument(path, version, "export const value: $type = $value;\n")), "typescript",
    )

    @Then("each hover reflects its own overlay and saved source bytes remain unchanged")
    fun verify() {
        outcomes.forEach { (number, string) ->
            assertTrue(assertIs<ExternalHoverProjection.Available>(number).sections.any { it.value.contains("value: number") }, number.toString())
            assertTrue(assertIs<ExternalHoverProjection.Available>(string).sections.any { it.value.contains("value: string") }, string.toString())
        }
        assertEquals(8, outcomes.size)
        assertEquals(saved, Files.readString(root.resolve(path)))
    }

    @After
    fun cleanup() {
        pool.shutdownNow()
        adapter?.close()
        providerPid?.let { assertTrue(!ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false)) }
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }
}
