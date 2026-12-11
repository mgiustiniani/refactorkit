package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SymbolIndex
import org.refactorkit.treesitter.GenericProjectScanner
import org.refactorkit.typescript.TypeScriptProjectModelBuilder
import org.refactorkit.typescript.TypeScriptBuildModelIntegration
import org.refactorkit.typescript.TypeScriptProjectModel
import org.refactorkit.typescript.TypeScriptSemanticAdapter
import org.refactorkit.typescript.TypeScriptSemanticClient
import org.refactorkit.typescript.CancellableTypeScriptSymbolClient
import org.refactorkit.typescript.TypeScriptClientSymbolProjection
import org.refactorkit.typescript.TypeScriptSemanticStart
import org.refactorkit.typescript.TypeScriptSemanticToolchain
import org.refactorkit.typescript.TypeScriptSymbolProjection
import org.refactorkit.typescript.TypeScriptToolchainDiscoverer
import org.refactorkit.typescript.TypeScriptToolchainDiscovery
import org.refactorkit.typescript.TypeScriptToolchainRequest
import java.nio.file.Files
import java.nio.file.Path
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TypeScriptSymbolCancellationSteps {
    private lateinit var root: Path
    private lateinit var snapshot: ProjectSnapshot
    private lateinit var adapter: TypeScriptSemanticAdapter
    private lateinit var toolchain: TypeScriptSemanticToolchain
    private lateinit var model: TypeScriptProjectModel
    private var providerPid: Long? = null
    private var result: TypeScriptSymbolProjection? = null
    private var publicationResult: TypeScriptSymbolProjection? = null
    private val checks = AtomicInteger()
    private val source = "export function savedValue(): number { return 7; }\n"
    private val config = "{\"compilerOptions\":{\"strict\":true},\"files\":[\"sample.ts\"]}\n"

    @Given("a real TypeScript semantic session with a saved symbol")
    fun start() {
        println("TypeScriptSemanticAdapter code source=${TypeScriptSemanticAdapter::class.java.protectionDomain.codeSource.location}")
        root = Files.createTempDirectory("rk-ts-symbol-cancel-")
        Files.writeString(root.resolve("sample.ts"), source)
        Files.writeString(root.resolve("tsconfig.json"), config)
        snapshot = TypeScriptBuildModelIntegration.attach(GenericProjectScanner(mapOf("ts" to "typescript")).scan(root))
        var repository = Path.of("").toAbsolutePath()
        while (!Files.isRegularFile(repository.resolve("settings.gradle.kts"))) repository = requireNotNull(repository.parent)
        val packages = repository.resolve("qualification/typescript-toolchain/node_modules")
        val node = System.getenv("PATH").split(System.getProperty("path.separator"))
            .map { Path.of(it).resolve("node") }.first { Files.isRegularFile(it) && Files.isExecutable(it) }
        val discovery = TypeScriptToolchainDiscoverer().discover(TypeScriptToolchainRequest(
            root, node, packages.resolve("typescript-language-server"), packages.resolve("typescript"),
        ))
        toolchain = assertIs<TypeScriptToolchainDiscovery.Available>(discovery).toolchain
        model = TypeScriptProjectModelBuilder().build(root)
        adapter = TypeScriptSemanticAdapter("typescript", toolchain, model)
        val outcome = adapter.start(snapshot)
        assertTrue(outcome is TypeScriptSemanticStart.Started, outcome.toString())
        val started = assertIs<TypeScriptSemanticStart.Started>(outcome)
        providerPid = assertNotNull(started.provenance).process.pid
    }

    @When("cancellation is observed at the provider boundary")
    fun cancel() {
        val token = SemanticCancellationToken { checks.incrementAndGet() >= 2 }
        val cancellable = adapter.javaClass.methods.singleOrNull { it.name == "symbolProjection" && it.parameterCount == 3 }
        result = if (cancellable == null) adapter.symbolProjection(snapshot, 100)
            else cancellable.invoke(adapter, snapshot, 100, token) as TypeScriptSymbolProjection
    }

    @When("the saved TypeScript symbol projection is requested after session start")
    fun requestSavedProjection() {
        result = adapter.symbolProjection(snapshot, 100)
    }

    @Then("the provider returns the saved symbol using its original model evidence")
    fun verifySavedProjection() {
        val projection = assertIs<TypeScriptSymbolProjection.Available>(result, result.toString())
        assertTrue(projection.index.symbols.any { it.name == "savedValue" })
        assertEquals(source, Files.readString(root.resolve("sample.ts")))
        assertEquals(config, Files.readString(root.resolve("tsconfig.json")))
    }

    @When("the saved TypeScript snapshot sources change without renewing their hash")
    fun mutateSnapshotSources() {
        val files = snapshot.files.toMutableList()
        snapshot = snapshot.copy(files = files)
        val oldHash = snapshot.hash
        val position = files.indexOfFirst { it.path.fileName.toString() == "sample.ts" }
        assertTrue(position >= 0)
        files[position] = files[position].copy(content = source.replace("savedValue", "changedVal"))
        assertEquals(oldHash, snapshot.hash)
        result = adapter.symbolProjection(snapshot, 100)
    }

    @Then("the TypeScript symbol projection refuses the stale session snapshot")
    fun verifyMutatedSnapshotRefusal() {
        assertEquals("semantic.sessionSnapshotStale", assertIs<TypeScriptSymbolProjection.Refused>(result).diagnostic.code)
        assertEquals(source, Files.readString(root.resolve("sample.ts")))
        assertEquals(config, Files.readString(root.resolve("tsconfig.json")))
    }

    @Then("TypeScript refuses the projection and the saved symbol remains available")
    fun verify() {
        assertEquals("semantic.requestCancelled", assertIs<TypeScriptSymbolProjection.Refused>(result).diagnostic.code)
        assertTrue(checks.get() >= 2)
        val valid = assertIs<TypeScriptSymbolProjection.Available>(adapter.symbolProjection(snapshot, 100))
        assertTrue(valid.index.symbols.any { it.name == "savedValue" })
        val staleChecks = AtomicInteger()
        val method = adapter.javaClass.methods.single { it.name == "symbolProjection" && it.parameterCount == 3 }
        val stale = method.invoke(adapter, snapshot.copy(files = emptyList()), 100, SemanticCancellationToken { staleChecks.incrementAndGet(); true })
        assertEquals("typescript.symbolIndexSessionStale", assertIs<TypeScriptSymbolProjection.Refused>(stale).diagnostic.code)
        assertEquals(0, staleChecks.get())
        assertEquals(source, Files.readString(root.resolve("sample.ts")))
        assertEquals(config, Files.readString(root.resolve("tsconfig.json")))
        Files.walk(root).use { paths ->
            assertEquals(setOf("sample.ts", "tsconfig.json"), paths.filter { Files.isRegularFile(it) }.map { root.relativize(it).toString() }.toList().toSet())
        }
        verifyLegacyClientRefusal()
    }

    private fun verifyLegacyClientRefusal() {
        var running = false
        val legacy = Proxy.newProxyInstance(TypeScriptSemanticClient::class.java.classLoader, arrayOf(TypeScriptSemanticClient::class.java)) { _, method, _ ->
            when (method.name) {
                "start" -> { running = true; null }
                "close" -> { running = false; null }
                "isRunning" -> running
                "getProvenance" -> null
                "supports" -> true
                else -> error("unexpected legacy client call: ${method.name}")
            }
        } as TypeScriptSemanticClient
        val oldAdapter = TypeScriptSemanticAdapter("typescript", toolchain, model, legacy)
        try {
            assertIs<TypeScriptSemanticStart.Started>(oldAdapter.start(snapshot))
            val method = oldAdapter.javaClass.methods.single { it.name == "symbolProjection" && it.parameterCount == 3 }
            val result = method.invoke(oldAdapter, snapshot, 100, SemanticCancellationToken { false })
            assertEquals("typescript.symbolCancellationUnavailable", assertIs<TypeScriptSymbolProjection.Refused>(result).diagnostic.code)
        } finally { oldAdapter.close() }
    }

    @When("cancellation is observed after the provider result")
    fun cancelBeforePublication() {
        var running = false
        val client = Proxy.newProxyInstance(TypeScriptSemanticClient::class.java.classLoader,
            arrayOf(TypeScriptSemanticClient::class.java, CancellableTypeScriptSymbolClient::class.java)) { _, method, _ ->
            when (method.name) {
                "start" -> { running = true; null }
                "close" -> { running = false; null }
                "isRunning" -> running
                "getProvenance" -> null
                "supports" -> true
                "buildCancellableSymbolProjection" -> TypeScriptClientSymbolProjection.Available(SymbolIndex(emptyList()), false)
                else -> error("unexpected client call: ${method.name}")
            }
        } as TypeScriptSemanticClient
        val subject = TypeScriptSemanticAdapter("typescript", toolchain, model, client)
        try {
            assertIs<TypeScriptSemanticStart.Started>(subject.start(snapshot))
            val method = subject.javaClass.methods.single { it.name == "symbolProjection" && it.parameterCount == 3 }
            publicationResult = method.invoke(subject, snapshot, 100, SemanticCancellationToken { checks.incrementAndGet() >= 3 }) as TypeScriptSymbolProjection
        } finally { subject.close() }
    }

    @Then("TypeScript refuses publication of the saved symbol index")
    fun verifyPublicationRefusal() {
        assertEquals("semantic.requestCancelled", assertIs<TypeScriptSymbolProjection.Refused>(publicationResult).diagnostic.code)
        assertTrue(checks.get() >= 3)
        assertEquals(source, Files.readString(root.resolve("sample.ts")))
        assertEquals(config, Files.readString(root.resolve("tsconfig.json")))
    }

    @After
    fun cleanup() {
        if (::adapter.isInitialized) adapter.close()
        providerPid?.let { assertTrue(!ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false)) }
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }
}
