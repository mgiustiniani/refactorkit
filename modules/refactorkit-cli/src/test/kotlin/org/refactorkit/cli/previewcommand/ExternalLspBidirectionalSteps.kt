package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.CompletionTrigger
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.ImmutableEditorOverlayDocument
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.SnapshotQueryAuthorityException
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolResolution
import org.refactorkit.core.Workspace
import org.refactorkit.treesitter.ExternalHoverProjection
import org.refactorkit.treesitter.ExternalCompletionProjection
import org.refactorkit.treesitter.ExternalSignatureHelpProjection
import org.refactorkit.treesitter.ExternalSymbolProjection
import org.refactorkit.treesitter.ExternalLspAdapter
import org.refactorkit.treesitter.ExternalLspRequestOutcome
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ExternalLspBidirectionalSteps {
    private var blockedWriteOutcome: ExternalLspRequestOutcome? = null
    private var blockedWriteReturned = false
    private var blockedDocumentAccepted: Boolean? = null
    private var stopRaceAlive = false
    private var stopRaceLate = false
    private lateinit var root: Path
    private lateinit var snapshot: ProjectSnapshot
    private var adapter: ExternalLspAdapter? = null
    private var response: String? = null
    private var providerPid: Long? = null
    private var invalidMode: String? = null
    private var stalledPool: ExecutorService? = null
    private var stalledRequest: Future<String?>? = null
    private var marker: Path? = null
    private val queueMarkers = mutableListOf<Path>()
    private var releaseMarker: Path? = null
    private var openedMarker: Path? = null
    private var firstHover: Future<ExternalHoverProjection>? = null
    private var queuedHover: Future<ExternalHoverProjection>? = null
    private var budgetQuery: Future<Any>? = null
    private var queuedRequest: Future<Any?>? = null
    private var queuedAction: String? = null
    private var publicCancellationState: String? = null
    private var queuedSymbols: Future<ExternalSymbolProjection>? = null
    private var symbolCancellationPhase: String? = null
    private var queuedFailureCode: String? = null
    private val source = "export const /* 😀 */ value = 7;\n"
    private lateinit var definitionResult: SymbolResolution
    private var indexedSymbols: List<Symbol> = emptyList()
    private var restoredDefinition: SymbolResolution? = null
    private var restoredIndexedSymbol: Symbol? = null
    private var referenceState: String? = null
    private var mismatchedIndexMode: String? = null
    private var temporaryFiles: TemporarySourceList? = null

    @Given("a source-only external language server session with a saved document")
    fun start() = startSession(directRoot = false)

    @Given("a source-only external language server session with a bounded document notification")
    fun startWithBoundedNotification() = startSession(directRoot = false, timeoutMillis = 3_000)

    @Given("a direct-root external language server session with a saved document")
    fun startDirectRoot() = startSession(directRoot = true)

    @Given("a source-only external language server session with a second unopened source")
    fun startWithUnopenedPeer() = startSession(directRoot = false, includePeer = true)

    private fun startSession(directRoot: Boolean, includePeer: Boolean = false, timeoutMillis: Long = 15_000) {
        println("ExternalLspAdapter code source=${ExternalLspAdapter::class.java.protectionDomain.codeSource.location}")
        root = Files.createTempDirectory("rk-lsp-server-request-")
        Files.writeString(root.resolve("sample.ts"), source)
        val classpath = System.getProperty("java.class.path").replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\r", "\\r").replace("\n", "\\n")
        val arguments = root.resolve("provider.args")
        Files.writeString(arguments, "-classpath\n\"$classpath\"\n")
        val executable = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val java = Path.of(System.getProperty("java.home"), "bin", executable).toAbsolutePath().toString()
        val provider = ExternalLspAdapter("typescript", listOf(java, "@$arguments", ExternalLspServerRequestFixture::class.java.name),
            requestTimeoutMillis = timeoutMillis).also { adapter = it }
        val sources = mutableListOf(SourceFile(Path.of("sample.ts"), source, "typescript"))
        if (includePeer) {
            Files.writeString(root.resolve("peer.js"), "export const peer = 1;\n")
            sources += SourceFile(Path.of("peer.js"), "export const peer = 1;\n", "javascript")
        }
        snapshot = ProjectSnapshot(Workspace(root), emptyList(), sources)
        if (directRoot) provider.start(root.toUri().toString()) else provider.start(snapshot)
        assertTrue(provider.isRunning, provider.lastFailure.toString())
        providerPid = assertNotNull(provider.sessionProvenance).process.pid
    }

    @When("the server returns a definition link with {string}")
    fun definitionLink(shape: String) {
        val character = when (shape) {
            "contained selection" -> 0
            "missing selection" -> 1
            "selection outside target" -> 2
            "reversed selection" -> 3
            else -> error("unknown link shape")
        }
        val position = SourcePosition(0, character)
        definitionResult = requireNotNull(adapter).resolveSymbol(
            SourceLocation(root.resolve("sample.ts"), SourceRange(position, position)),
        )
    }

    @Then("the external definition result has {string}")
    fun definitionLinkResult(outcome: String) {
        assertEquals("value", source.substring(22, 27))
        if (outcome != "no symbol") assertEquals(root.resolve("sample.ts"), assertNotNull(definitionResult.symbol).location.path)
        when (outcome) {
            "exact symbol selection" -> assertEquals(
                SourceRange(SourcePosition(0, 22), SourcePosition(0, 27)),
                assertNotNull(definitionResult.symbol).location.range,
            )
            "legacy target range" -> assertEquals(
                SourceRange(SourcePosition(0, 0), SourcePosition(0, 32)),
                assertNotNull(definitionResult.symbol).location.range,
            )
            "no symbol" -> assertEquals(null, definitionResult.symbol)
            else -> error("unknown link result")
        }
    }

    @When("the server resolves a definition against {string}")
    fun indexedDefinition(index: String) {
        val provider = requireNotNull(adapter)
        assertNotNull(provider.sendRequest("workspace/symbol", buildJsonObject { put("query", "index:$index") }.toString()))
        indexedSymbols = provider.buildSymbols(snapshot).symbols
        assertEquals(if (index == "two exact symbols") 2 else 1, indexedSymbols.size)
        val position = SourcePosition(0, 0)
        val location = SourceLocation(root.resolve("sample.ts"), SourceRange(position, position))
        if (index == "target changed then restored") {
            assertTrue(provider.changeDocument(SourceFile(Path.of("sample.ts"), source.replace("value", "other"), "typescript"), 2))
        }
        definitionResult = provider.resolveSymbol(location)
        if (index == "target changed then restored") {
            assertTrue(provider.changeDocument(SourceFile(Path.of("sample.ts"), source, "typescript"), 3))
            restoredDefinition = provider.resolveSymbol(location)
        }
    }

    @When("the server resolves a definition after {string}")
    fun projectedDefinition(projection: String) {
        val provider = requireNotNull(adapter)
        val truncated = projection == "truncated two matches"
        val index = if (truncated) "two exact symbols" else "one exact symbol"
        assertNotNull(provider.sendRequest("workspace/symbol", buildJsonObject { put("query", "index:$index") }.toString()))
        val result = assertIs<ExternalSymbolProjection.Available>(provider.buildSymbolProjection(snapshot, 1))
        assertEquals(truncated, result.truncated)
        indexedSymbols = result.index.symbols
        assertEquals(1, indexedSymbols.size)
        val position = SourcePosition(0, 0)
        val location = SourceLocation(root.resolve("sample.ts"), SourceRange(position, position))
        definitionResult = provider.resolveSymbol(location)
        if (truncated) {
            assertNotNull(provider.sendRequest("workspace/symbol", buildJsonObject { put("query", "index:one exact symbol") }.toString()))
            val complete = assertIs<ExternalSymbolProjection.Available>(provider.buildSymbolProjection(snapshot, 1))
            assertTrue(!complete.truncated)
            restoredIndexedSymbol = complete.index.symbols.single()
            restoredDefinition = provider.resolveSymbol(location)
        }
    }

    @When("references are requested after the indexed documents are {string}")
    fun indexedReferences(state: String) {
        val provider = requireNotNull(adapter)
        val peer = SourceFile(Path.of("peer.ts"), "export const peer = 1;\n", "typescript")
        if (state.startsWith("peer ")) Files.writeString(root.resolve("peer.ts"), peer.content)
        if (state == "peer changed" || state == "peer closed") {
            snapshot = ProjectSnapshot(Workspace(root), emptyList(), snapshot.files + peer)
            restartForSnapshot()
            assertTrue(provider.openDocument(peer))
        }
        assertNotNull(provider.sendRequest("workspace/symbol", "{\"query\":\"index:one exact symbol\"}"))
        indexedSymbols = provider.buildSymbols(snapshot).symbols
        assertTrue(indexedSymbols.isNotEmpty())
        indexedSymbols = indexedSymbols.filter { it.location.path.fileName.toString() == "sample.ts" }
        assertEquals(1, indexedSymbols.size)
        if (state == "changed" || state == "changed and reset") {
            assertTrue(provider.changeDocument(SourceFile(Path.of("sample.ts"), source.replace("value", "other"), "typescript"), 2))
        }
        if (state == "changed and reset") {
            assertTrue(provider.changeDocument(SourceFile(Path.of("sample.ts"), source, "typescript"), 3))
        }
        when (state) {
            "peer added" -> assertTrue(provider.openDocument(peer))
            "peer changed" -> assertTrue(provider.changeDocument(peer.copy(content = "export const peer = 2;\n"), 2))
            "peer closed" -> assertTrue(provider.closeDocument(peer.path))
        }
        referenceState = state
    }

    @Then("the indexed reference query is {string}")
    fun indexedReferenceResult(outcome: String) {
        val provider = requireNotNull(adapter)
        val id = indexedSymbols.single().id
        if (outcome == "stale") {
            val failure = assertFailsWith<SnapshotQueryAuthorityException> { provider.findReferences(id) }
            assertEquals("semantic.referenceIndexStale", failure.refusalCode)
        } else {
            val refs = provider.findReferences(id)
            assertEquals(1, refs.size, referenceState)
            assertEquals(SourceRange(SourcePosition(0, 22), SourcePosition(0, 27)), refs.single().location.range)
        }
        val count = assertNotNull(provider.sendRequest("workspace/symbol", "{\"query\":\"reference-count\"}"))
        assertEquals(if (outcome == "stale") 0 else 1, Json.parseToJsonElement(count).jsonObject.getValue("result").jsonPrimitive.int)
    }

    @Then("the external server session is closed without changing the saved document")
    fun indexedReferenceCleanup() {
        requireNotNull(adapter).stop()
        assertEquals(source, Files.readString(root.resolve("sample.ts")))
        if (Files.exists(root.resolve("peer.ts"))) assertEquals("export const peer = 1;\n", Files.readString(root.resolve("peer.ts")))
        if (Files.exists(root.resolve("peer.js"))) assertEquals("export const peer = 1;\n", Files.readString(root.resolve("peer.js")))
        assertTrue(ProcessHandle.of(requireNotNull(providerPid)).isEmpty || !ProcessHandle.of(requireNotNull(providerPid)).get().isAlive)
    }

    @When("the server indexes {string} using {string}")
    fun indexAuthorityView(view: String, mode: String) {
        val provider = requireNotNull(adapter)
        when (view) {
            "foreign workspace" -> snapshot = ProjectSnapshot(Workspace(root.resolve("other-workspace")), emptyList(), snapshot.files)
            "untracked peer", "tracked peer", "changed tracked peer" -> {
                val peer = SourceFile(Path.of("peer.js"), "export const peer = 1;\n", "javascript")
                Files.writeString(root.resolve(peer.path), peer.content)
                if (view != "untracked peer") {
                    snapshot = ProjectSnapshot(Workspace(root), emptyList(), snapshot.files + peer)
                    restartForSnapshot()
                }
                assertTrue(provider.openDocument(peer))
                if (view == "changed tracked peer") assertTrue(provider.changeDocument(peer.copy(content = "export const peer = 2;\n"), 2))
            }
            "aliased snapshot" -> snapshot = ProjectSnapshot(Workspace(root), emptyList(), snapshot.files +
                SourceFile(root.resolve("sample.ts"), source, "typescript"))
            "one absolute path", "duplicate paths" -> {
                assertTrue(provider.openDocument(SourceFile(root.resolve("sample.ts"), source, "typescript")))
                if (view == "duplicate paths") assertTrue(provider.openDocument(SourceFile(Path.of("sample.ts"), source, "typescript")))
            }
            else -> error("unknown authority view")
        }
        assertNotNull(provider.sendRequest("workspace/symbol", "{\"query\":\"index:one exact symbol\"}"))
        mismatchedIndexMode = mode
    }

    @Then("the index authority result is {string}")
    fun indexAuthorityResult(outcome: String) {
        val provider = requireNotNull(adapter)
        if (outcome == "available") {
            val index = if (mismatchedIndexMode == "legacy index") provider.buildSymbols(snapshot)
                else assertIs<ExternalSymbolProjection.Available>(provider.buildSymbolProjection(snapshot, 20)).index
            assertEquals(1, index.symbols.size)
        } else {
            val code = if (outcome == "workspace refused") "semantic.snapshotWorkspaceMismatch" else "semantic.documentSnapshotStale"
            if (mismatchedIndexMode == "legacy index") {
                assertEquals(code, assertFailsWith<SnapshotQueryAuthorityException> { provider.buildSymbols(snapshot) }.refusalCode)
            } else {
                assertEquals(code, assertIs<ExternalSymbolProjection.Unavailable>(provider.buildSymbolProjection(snapshot, 20)).failure.code)
            }
        }
        val count = assertNotNull(provider.sendRequest("workspace/symbol", "{\"query\":\"symbol-count\"}"))
        assertEquals(if (outcome == "available") 1 else 0, Json.parseToJsonElement(count).jsonObject.getValue("result").jsonPrimitive.int)
    }

    @Then("the equivalent path result is {string}")
    fun equivalentPathResult(outcome: String) {
        val provider = requireNotNull(adapter)
        if (outcome == "one open") {
            val index = if (mismatchedIndexMode == "legacy index") provider.buildSymbols(snapshot)
                else assertIs<ExternalSymbolProjection.Available>(provider.buildSymbolProjection(snapshot, 20)).index
            assertEquals(1, index.symbols.size)
        } else {
            if (mismatchedIndexMode == "legacy index") {
                assertEquals("semantic.documentSnapshotStale", assertFailsWith<SnapshotQueryAuthorityException> {
                    provider.buildSymbols(snapshot)
                }.refusalCode)
            } else assertEquals("semantic.documentSnapshotStale", assertIs<ExternalSymbolProjection.Unavailable>(
                provider.buildSymbolProjection(snapshot, 20),
            ).failure.code)
        }
        val count = assertNotNull(provider.sendRequest("workspace/symbol", "{\"query\":\"open-count\"}"))
        assertEquals(if (outcome == "one open") 1 else 2, Json.parseToJsonElement(count).jsonObject.getValue("result").jsonPrimitive.int)
    }

    @When("the server indexes {string} against its original session using {string}")
    fun indexSessionView(view: String, mode: String) {
        if (view == "mutated list") {
            val originalHash = snapshot.hash
            val files = snapshot.files as MutableList<SourceFile>
            files[1] = files[1].copy(content = "export const peer = 2;\n")
            assertEquals(originalHash, snapshot.hash)
        }
        val files = when (view) {
            "unchanged", "mutated list", "changed model" -> snapshot.files
            "changed unopened" -> snapshot.files.map { if (it.path == Path.of("peer.js")) it.copy(content = "export const peer = 2;\n") else it }
            "added unopened" -> snapshot.files + SourceFile(Path.of("new.js"), "export const extra = 3;\n", "javascript")
            else -> error("unknown session view")
        }
        if (view == "changed model") snapshot = snapshot.copy(ignoredDirectories = snapshot.ignoredDirectories + "different-model")
        else if (view != "mutated list") snapshot = snapshot.copy(files = files)
        assertNotNull(requireNotNull(adapter).sendRequest("workspace/symbol", "{\"query\":\"index:one exact symbol\"}"))
        mismatchedIndexMode = mode
    }

    @Then("the session snapshot result is {string}")
    fun sessionSnapshotResult(outcome: String) {
        val provider = requireNotNull(adapter)
        if (outcome == "available") {
            val index = if (mismatchedIndexMode == "legacy index") provider.buildSymbols(snapshot)
                else assertIs<ExternalSymbolProjection.Available>(provider.buildSymbolProjection(snapshot, 20)).index
            assertEquals(1, index.symbols.size)
        } else if (mismatchedIndexMode == "legacy index") {
            assertEquals("semantic.sessionSnapshotStale", assertFailsWith<SnapshotQueryAuthorityException> {
                provider.buildSymbols(snapshot)
            }.refusalCode)
        } else assertEquals("semantic.sessionSnapshotStale", assertIs<ExternalSymbolProjection.Unavailable>(
            provider.buildSymbolProjection(snapshot, 20),
        ).failure.code)
        val count = assertNotNull(provider.sendRequest("workspace/symbol", "{\"query\":\"symbol-count\"}"))
        assertEquals(if (outcome == "available") 1 else 0, Json.parseToJsonElement(count).jsonObject.getValue("result").jsonPrimitive.int)
        temporaryFiles?.let { assertTrue(it.triggered, "the temporary mutation did not occur") }
    }

    @When("the snapshot source list changes temporarily during indexing using {string}")
    fun temporaryIndexMutation(mode: String) {
        installTemporarySourceList(1)
        assertNotNull(requireNotNull(adapter).sendRequest("workspace/symbol", "{\"query\":\"index:one exact symbol\"}"))
        mismatchedIndexMode = mode
    }

    @When("the session is stopped and the snapshot source list changes temporarily during startup")
    fun temporaryStartupMutation() {
        requireNotNull(adapter).stop()
        installTemporarySourceList(2)
    }

    private fun installTemporarySourceList(triggerPass: Int) {
        val original = snapshot.files.toList()
        val changed = original.map { if (it.path == Path.of("sample.ts")) it.copy(content = source.replace("value", "other")) else it }
        val racing = TemporarySourceList(original, changed, triggerPass)
        snapshot = snapshot.copy(files = racing)
        temporaryFiles = racing
        racing.arm()
    }

    @When("the session is stopped and the snapshot source list changes")
    fun stopAndMutateSnapshot() {
        requireNotNull(adapter).stop()
        val originalHash = snapshot.hash
        val files = snapshot.files as MutableList<SourceFile>
        files[1] = files[1].copy(content = "export const peer = 2;\n")
        assertEquals(originalHash, snapshot.hash)
    }

    @Then("a new source-only session refuses stale snapshot identity")
    fun refuseStaleStartup() {
        val provider = requireNotNull(adapter)
        assertEquals("semantic.sessionSnapshotStale", assertFailsWith<SnapshotQueryAuthorityException> {
            provider.start(snapshot)
        }.refusalCode)
        assertTrue(!provider.isRunning)
        temporaryFiles?.let { assertTrue(it.triggered, "the temporary mutation did not occur") }
    }

    @When("the server indexes a saved snapshot after its document was changed using {string}")
    fun indexMismatchedSnapshot(mode: String) {
        val provider = requireNotNull(adapter)
        assertTrue(provider.openDocument(SourceFile(Path.of("sample.ts"), source, "typescript")))
        assertTrue(provider.changeDocument(SourceFile(Path.of("sample.ts"), source.replace("value", "other"), "typescript"), 2))
        assertNotNull(provider.sendRequest("workspace/symbol", "{\"query\":\"index:one exact symbol\"}"))
        mismatchedIndexMode = mode
    }

    @When("the server indexes two saved documents with the later document changed using {string}")
    fun indexLaterMismatchedSnapshot(mode: String) {
        val provider = requireNotNull(adapter)
        val peer = SourceFile(Path.of("z-peer.ts"), "export const peer = 1;\n", "typescript")
        Files.writeString(root.resolve(peer.path), peer.content)
        snapshot = ProjectSnapshot(Workspace(root), emptyList(), snapshot.files + peer)
        restartForSnapshot()
        assertTrue(provider.openDocument(peer))
        assertTrue(provider.changeDocument(peer.copy(content = "export const peer = 2;\n"), 2))
        mismatchedIndexMode = mode
    }

    @Then("the mismatched snapshot index is refused without querying the server")
    fun indexMismatchedSnapshotRefused() {
        val provider = requireNotNull(adapter)
        when (mismatchedIndexMode) {
            "legacy index" -> assertEquals("semantic.documentSnapshotStale", assertFailsWith<SnapshotQueryAuthorityException> {
                provider.buildSymbols(snapshot)
            }.refusalCode)
            "bounded projection" -> assertEquals("semantic.documentSnapshotStale", assertIs<ExternalSymbolProjection.Unavailable>(
                provider.buildSymbolProjection(snapshot, 20),
            ).failure.code)
            else -> error("unknown index mode")
        }
        val count = assertNotNull(provider.sendRequest("workspace/symbol", "{\"query\":\"symbol-count\"}"))
        assertEquals(0, Json.parseToJsonElement(count).jsonObject.getValue("result").jsonPrimitive.int)
        if (Files.exists(root.resolve("z-peer.ts"))) {
            assertEquals("export const peer = 1;\n", Files.readString(root.resolve("z-peer.ts")))
        }
    }

    private fun restartForSnapshot() {
        val provider = requireNotNull(adapter)
        val previous = requireNotNull(providerPid)
        provider.stop()
        assertTrue(ProcessHandle.of(previous).isEmpty || !ProcessHandle.of(previous).get().isAlive)
        provider.start(snapshot)
        assertTrue(provider.isRunning, provider.lastFailure.toString())
        providerPid = assertNotNull(provider.sessionProvenance).process.pid
    }

    @Then("the indexed definition has {string}")
    fun indexedDefinitionResult(outcome: String) {
        val symbol = assertNotNull(definitionResult.symbol)
        when (outcome) {
            "selected indexed symbol" -> {
                assertEquals(indexedSymbols.single().id, symbol.id)
                assertEquals(Symbol.Kind.VARIABLE, symbol.kind)
            }
            "unclassified local target", "unclassified foreign target" -> {
                assertEquals(Symbol.Kind.UNKNOWN, symbol.kind)
                assertTrue(indexedSymbols.none { it.id == symbol.id })
                if (outcome == "unclassified foreign target") assertTrue(!symbol.location.path.startsWith(root))
                restoredDefinition?.let { assertEquals(assertNotNull(restoredIndexedSymbol).id, assertNotNull(it.symbol).id) }
            }
            "unclassified then restored" -> {
                assertEquals(Symbol.Kind.UNKNOWN, symbol.kind)
                val restored = assertNotNull(restoredDefinition?.symbol)
                assertEquals(indexedSymbols.single().id, restored.id)
                assertEquals(Symbol.Kind.VARIABLE, restored.kind)
                assertEquals(SourceRange(SourcePosition(0, 22), SourcePosition(0, 27)), restored.location.range)
            }
            else -> error("unknown indexed definition result")
        }
        assertEquals(SourceRange(SourcePosition(0, 22), SourcePosition(0, 27)), symbol.location.range)
    }

    @When("the server sends an unsupported request with {string} before its response")
    fun query(mode: String) {
        response = requireNotNull(adapter).sendRequest("workspace/symbol", buildJsonObject { put("query", mode) }.toString())
    }

    @Then("the client refuses the server request and receives both correlated responses")
    fun verifyResponses() {
        val first = Json.parseToJsonElement(assertNotNull(response)).jsonObject
        assertEquals("verified", first.getValue("result").jsonPrimitive.content)
        val second = assertNotNull(requireNotNull(adapter).sendRequest("workspace/symbol", "{\"query\":\"followup\"}"))
        assertEquals("followup", Json.parseToJsonElement(second).jsonObject.getValue("result").jsonPrimitive.content)
        assertTrue(requireNotNull(adapter).isRunning)
    }

    @When("the server sends {string} for a pending request")
    fun invalidFrame(mode: String) {
        invalidMode = mode
        query(mode)
    }

    @Then("the external client reports a protocol failure and terminates the provider")
    fun verifyProtocolFailure() {
        assertEquals(null, response)
        val failure = assertNotNull(requireNotNull(adapter).lastFailure)
        assertEquals("semantic.protocolFailure", failure.code)
        val expected = when (invalidMode) {
            "invalid server request ID" -> "LSP server request ID is invalid"
            "oversized server request ID" -> "LSP server request ID is too large"
            "conflicting response fields" -> "LSP response must contain exactly one result or error"
            else -> error("unknown invalid frame")
        }
        assertEquals(expected, failure.message)
        assertTrue(!requireNotNull(adapter).isRunning)
    }

    @When("the server stalls an active query and the session is stopped")
    fun stallQuery() {
        val signal = Files.createTempFile("rk-lsp-stalled-", ".marker").also { marker = it }
        Files.delete(signal)
        val pool = Executors.newSingleThreadExecutor().also { stalledPool = it }
        stalledRequest = pool.submit<String?> {
            requireNotNull(adapter).sendRequest("workspace/symbol", buildJsonObject {
                put("query", "stalled"); put("marker", signal.toString())
            }.toString())
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!Files.exists(signal) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(Files.exists(signal), "the provider did not receive the request")
    }

    @Then("the query ends and the provider terminates within the bounded stop interval")
    fun verifyStopped() {
        val provider = requireNotNull(adapter)
        val stopper = Thread { provider.stop() }.apply { start() }
        stopper.join(6_000)
        assertTrue(!stopper.isAlive, "stop did not finish within six seconds")
        assertEquals(null, requireNotNull(stalledRequest).get(2, TimeUnit.SECONDS))
        assertTrue(!provider.isRunning)
        assertEquals("semantic.sessionClosed", provider.lastFailure?.code)
    }

    @When("a second overlay query is cancelled while the first awaits the server")
    fun cancelQueuedOverlay() = startQueuedOverlay(15_000, true)

    @When("a second overlay query reaches its timeout while the first awaits the server")
    fun timeoutQueuedOverlay() = startQueuedOverlay(200, false)

    private fun startQueuedOverlay(timeoutMillis: Long, cancel: Boolean) {
        startStalledHover()
        val path = Path.of("sample.ts")
        val second = ImmutableEditorOverlay.create(snapshot, listOf(ImmutableEditorOverlayDocument(path, 8, source.trimEnd() + " // SECOND\n")), "typescript")
        val pool = requireNotNull(stalledPool)
        val cancelled = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        queuedHover = pool.submit<ExternalHoverProjection> {
            entered.countDown()
            requireNotNull(adapter).buildOverlayHover(snapshot, second, path, SourcePosition(0, 15), SemanticCancellationToken(cancelled::get), timeoutMillis)
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        if (cancel) cancelled.set(true)
    }

    @When("the server stalls an overlay hover and the session is stopped")
    fun startStalledHover() {
        val started = emptyMarker()
        val release = emptyMarker().also { releaseMarker = it }
        val opened = emptyMarker().also { openedMarker = it }
        val path = Path.of("sample.ts")
        val firstText = source.trimEnd() + " // wait:$started|$release|$opened\n"
        val first = ImmutableEditorOverlay.create(snapshot, listOf(ImmutableEditorOverlayDocument(path, 7, firstText)), "typescript")
        val pool = Executors.newFixedThreadPool(2).also { stalledPool = it }
        firstHover = pool.submit<ExternalHoverProjection> { requireNotNull(adapter).buildOverlayHover(snapshot, first, path, SourcePosition(0, 15)) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!Files.exists(started) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(Files.exists(started), "the first hover did not reach the provider")
    }

    @When("an overlay query is {string} behind a saved semantic query awaiting the server")
    fun queueBehindSavedQuery(action: String) {
        val pool = startStalledSavedQuery()
        val path = Path.of("sample.ts")
        val overlay = ImmutableEditorOverlay.create(snapshot, listOf(ImmutableEditorOverlayDocument(path, 8, source.trimEnd() + " // SECOND\n")), "typescript")
        val cancelled = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val timeout = if (action == "timed out") 200L else 15_000L
        queuedFailureCode = if (action == "timed out") "semantic.requestTimeout" else "semantic.requestCancelled"
        queuedHover = pool.submit<ExternalHoverProjection> {
            entered.countDown()
            requireNotNull(adapter).buildOverlayHover(snapshot, overlay, path, SourcePosition(0, 15), SemanticCancellationToken(cancelled::get), timeout)
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        if (action == "cancelled") {
            Thread.sleep(150)
            assertTrue(!requireNotNull(queuedHover).isDone)
            cancelled.set(true)
        }
    }

    private fun startStalledSavedQuery(): ExecutorService {
        val started = emptyMarker()
        val release = emptyMarker().also { releaseMarker = it }
        val opened = emptyMarker().also { openedMarker = it }
        val pool = Executors.newFixedThreadPool(2).also { stalledPool = it }
        stalledRequest = pool.submit<String?> {
            requireNotNull(adapter).sendRequest("workspace/symbol", buildJsonObject {
                put("query", "stalled-until-release"); put("started", started.toString())
                put("release", release.toString()); put("opened", opened.toString())
            }.toString())
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!Files.exists(started) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(Files.exists(started), "the saved query did not reach the provider")
        return pool
    }

    @When("the {string} overlay spends part of its budget waiting for a saved query")
    fun queryWithSharedBudget(kind: String) {
        val pool = startStalledSavedQuery()
        val path = Path.of("sample.ts")
        val overlay = ImmutableEditorOverlay.create(snapshot, listOf(ImmutableEditorOverlayDocument(path, 8, source.trimEnd() + " // DEADLINE\n")), "typescript")
        val entered = CountDownLatch(1)
        budgetQuery = pool.submit<Any> {
            entered.countDown()
            val provider = requireNotNull(adapter)
            when (kind) {
                "hover" -> provider.buildOverlayHover(snapshot, overlay, path, SourcePosition(0, 15), timeoutMillis = 750)
                "completion" -> provider.buildOverlayCompletion(snapshot, overlay, path, SourcePosition(0, 15), CompletionTrigger.INVOKED, null, 10, timeoutMillis = 750)
                "signature help" -> provider.buildOverlaySignatureHelp(snapshot, overlay, path, SourcePosition(0, 15), null, false, timeoutMillis = 750)
                "document symbols" -> provider.buildOverlayDocumentSymbolProjection(snapshot, overlay, path, 10, timeoutMillis = 750)
                else -> error("unknown query: $kind")
            }
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        Thread.sleep(400)
        assertTrue(!requireNotNull(budgetQuery).isDone)
        Files.writeString(requireNotNull(releaseMarker), "release")
        assertNotNull(requireNotNull(stalledRequest).get(5, TimeUnit.SECONDS))
    }

    @Then("the remaining budget bounds the provider request and reports a timeout")
    fun verifySharedBudgetTimeout() {
        val result = requireNotNull(budgetQuery).get(4, TimeUnit.SECONDS)
        val failure = when (result) {
            is ExternalHoverProjection.Unavailable -> result.failure
            is ExternalCompletionProjection.Unavailable -> result.failure
            is ExternalSignatureHelpProjection.Unavailable -> result.failure
            is ExternalSymbolProjection.Unavailable -> result.failure
            else -> error("expected a timed out query, got $result")
        }
        assertEquals("semantic.requestTimeout", failure.code)
        assertTrue(!requireNotNull(adapter).isRunning)
    }

    @When("an ordinary LSP query is {string} while an overlay query holds the session")
    fun queueOrdinaryRequest(action: String) {
        startStalledHover()
        queuedAction = action
        val cancelled = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val marker = requireNotNull(openedMarker)
        val params = buildJsonObject { put("query", "followup"); put("seen", marker.toString()) }.toString()
        val timeout = if (action == "timed out") 300L else 15_000L
        queuedRequest = requireNotNull(stalledPool).submit<Any?> {
            entered.countDown()
            val provider = requireNotNull(adapter)
            val token = SemanticCancellationToken(cancelled::get)
            val typed = provider.javaClass.methods.singleOrNull { it.name == "sendRequestOutcome" && it.parameterCount == 4 }
            if (typed == null) provider.sendRequest("workspace/symbol", params, timeout, token)
            else typed.invoke(provider, "workspace/symbol", params, timeout, token)
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        Thread.sleep(150)
        assertTrue(!requireNotNull(queuedRequest).isDone)
        if (action == "cancelled") cancelled.set(true)
        if (action == "released") Files.writeString(requireNotNull(releaseMarker), "release")
    }

    @Then("the queued query reports its own outcome without changing the active overlay")
    fun verifyQueuedRequestOutcome() {
        val action = requireNotNull(queuedAction)
        val result = assertNotNull(requireNotNull(queuedRequest).get(3, TimeUnit.SECONDS))
        if (action == "released") {
            assertEquals("Received", result.javaClass.simpleName)
            val response = result.javaClass.getMethod("getResponse").invoke(result) as String
            assertEquals("followup", Json.parseToJsonElement(response).jsonObject.getValue("result").jsonPrimitive.content)
            assertTrue(Files.exists(requireNotNull(openedMarker)))
        } else {
            assertEquals("Refused", result.javaClass.simpleName)
            val failure = result.javaClass.getMethod("getFailure").invoke(result) as org.refactorkit.treesitter.ExternalSemanticFailure
            assertEquals(if (action == "cancelled") "semantic.requestCancelled" else "semantic.requestTimeout", failure.code)
            assertTrue(!requireNotNull(firstHover).isDone)
            assertTrue(!Files.exists(requireNotNull(openedMarker)))
            assertEquals(null, requireNotNull(adapter).lastFailure)
            Files.writeString(requireNotNull(releaseMarker), "release")
        }
        assertIs<ExternalHoverProjection.Available>(requireNotNull(firstHover).get(5, TimeUnit.SECONDS))
        assertTrue(requireNotNull(adapter).isRunning)
        assertNotNull(requireNotNull(adapter).sendRequest("workspace/symbol", "{\"query\":\"followup\"}"))
        if (action == "released") verifyAdmittedRequestFailure()
    }

    private fun verifyAdmittedRequestFailure() {
        val provider = requireNotNull(adapter)
        val typed = provider.javaClass.methods.single { it.name == "sendRequestOutcome" && it.parameterCount == 4 }
        val result = typed.invoke(provider, "workspace/symbol", "{\"query\":\"conflicting response fields\"}", 5_000L, SemanticCancellationToken.NONE)
        assertEquals("Refused", result.javaClass.simpleName)
        val failure = result.javaClass.getMethod("getFailure").invoke(result) as org.refactorkit.treesitter.ExternalSemanticFailure
        assertEquals("semantic.protocolFailure", failure.code)
        assertTrue(!provider.isRunning)
    }

    @When("the saved symbol projection is {string} while an overlay query holds the session")
    fun queueSavedSymbols(action: String) {
        startStalledHover()
        queuedAction = action
        val entered = CountDownLatch(1)
        val timeout = if (action == "timed out") 300L else 5_000L
        queuedSymbols = requireNotNull(stalledPool).submit<ExternalSymbolProjection> {
            entered.countDown()
            requireNotNull(adapter).buildSymbolProjection(snapshot, 100, timeout)
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        Thread.sleep(150)
        assertTrue(!requireNotNull(queuedSymbols).isDone)
        if (action == "released") Files.writeString(requireNotNull(releaseMarker), "release")
    }

    @Then("the saved projection respects its budget without changing the active overlay")
    fun verifyQueuedSavedSymbols() {
        val projection = requireNotNull(queuedSymbols).get(3, TimeUnit.SECONDS)
        if (queuedAction == "timed out") {
            assertEquals("semantic.documentSymbolTimeout", assertIs<ExternalSymbolProjection.Unavailable>(projection).failure.code)
            assertTrue(!requireNotNull(firstHover).isDone)
            assertTrue(!Files.exists(requireNotNull(openedMarker)))
            assertEquals(null, requireNotNull(adapter).lastFailure)
            Files.writeString(requireNotNull(releaseMarker), "release")
        } else {
            assertIs<ExternalSymbolProjection.Available>(projection)
            assertTrue(Files.exists(requireNotNull(openedMarker)))
        }
        assertIs<ExternalHoverProjection.Available>(requireNotNull(firstHover).get(5, TimeUnit.SECONDS))
        assertTrue(requireNotNull(adapter).isRunning)
    }

    @When("the saved symbol projection is cancelled {string}")
    fun cancelSavedSymbols(phase: String) {
        symbolCancellationPhase = phase
        val signal = if (phase == "in flight") emptyMarker() else null
        val pool = if (phase == "in flight") {
            val provider = requireNotNull(adapter)
            assertNotNull(provider.sendRequest("workspace/symbol", buildJsonObject {
                put("query", "stall-next-symbol"); put("started", requireNotNull(signal).toString())
            }.toString()))
            Executors.newSingleThreadExecutor().also { stalledPool = it }
        } else {
            startStalledHover()
            requireNotNull(stalledPool)
        }
        val cancelled = AtomicBoolean(phase == "before queue")
        val entered = CountDownLatch(1)
        queuedSymbols = pool.submit<ExternalSymbolProjection> {
            entered.countDown()
            val provider = requireNotNull(adapter)
            val token = SemanticCancellationToken(cancelled::get)
            val cancellable = provider.javaClass.methods.singleOrNull { it.name == "buildSymbolProjection" && it.parameterCount == 4 }
            if (cancellable == null) provider.buildSymbolProjection(snapshot, 100, 5_000)
            else cancellable.invoke(provider, snapshot, 100, 5_000L, token) as ExternalSymbolProjection
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        if (phase == "in flight") {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!Files.exists(requireNotNull(signal)) && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(Files.exists(requireNotNull(signal)), "the symbol request did not reach the provider")
        } else if (phase == "in queue") {
            Thread.sleep(150)
            assertTrue(!requireNotNull(queuedSymbols).isDone)
        }
        cancelled.set(true)
    }

    @Then("cancellation refuses the projection with the correct session outcome")
    fun verifyCancelledSavedSymbols() {
        val result = assertIs<ExternalSymbolProjection.Unavailable>(requireNotNull(queuedSymbols).get(3, TimeUnit.SECONDS))
        if (symbolCancellationPhase == "in flight") {
            assertEquals("semantic.cancellationUnacknowledged", result.failure.code)
            assertTrue(!requireNotNull(adapter).isRunning)
        } else {
            assertEquals("semantic.requestCancelled", result.failure.code)
            assertTrue(!requireNotNull(firstHover).isDone)
            assertTrue(!Files.exists(requireNotNull(openedMarker)))
            assertEquals(null, requireNotNull(adapter).lastFailure)
            Files.writeString(requireNotNull(releaseMarker), "release")
            assertIs<ExternalHoverProjection.Available>(requireNotNull(firstHover).get(5, TimeUnit.SECONDS))
            assertTrue(requireNotNull(adapter).isRunning)
        }
    }

    @Then("the overlay is refused before the saved query finishes without opening its document")
    fun verifyOverlayBehindSavedQuery() {
        val result = assertIs<ExternalHoverProjection.Unavailable>(requireNotNull(queuedHover).get(2, TimeUnit.SECONDS))
        assertEquals(queuedFailureCode, result.failure.code)
        assertTrue(!requireNotNull(stalledRequest).isDone)
        assertTrue(!Files.exists(requireNotNull(openedMarker)))
        Files.writeString(requireNotNull(releaseMarker), "release")
        assertNotNull(requireNotNull(stalledRequest).get(5, TimeUnit.SECONDS))
    }

    @Then("the overlay query reports session closure and the provider terminates promptly")
    fun verifyOverlayStopped() {
        val provider = requireNotNull(adapter)
        val stopper = Thread { provider.stop() }.apply { start() }
        stopper.join(6_000)
        assertTrue(!stopper.isAlive, "stop did not finish within six seconds")
        val result = assertIs<ExternalHoverProjection.Unavailable>(requireNotNull(firstHover).get(2, TimeUnit.SECONDS))
        assertEquals("semantic.sessionClosed", result.failure.code)
        assertTrue(!provider.isRunning)
    }

    private fun emptyMarker(): Path = Files.createTempFile("rk-lsp-queue-", ".marker").also {
        Files.delete(it)
        queueMarkers.add(it)
    }

    @Then("the cancelled query returns without opening its document before the first finishes")
    fun verifyQueuedCancellation() = verifyQueuedRefusal("semantic.requestCancelled")

    @Then("the timed out query returns without opening its document before the first finishes")
    fun verifyQueuedTimeout() = verifyQueuedRefusal("semantic.requestTimeout")

    private fun verifyQueuedRefusal(code: String) {
        val cancelled = assertIs<ExternalHoverProjection.Unavailable>(requireNotNull(queuedHover).get(2, TimeUnit.SECONDS))
        assertEquals(code, cancelled.failure.code)
        assertTrue(!requireNotNull(firstHover).isDone)
        assertTrue(!Files.exists(requireNotNull(openedMarker)))
        Files.writeString(requireNotNull(releaseMarker), "release")
        assertIs<ExternalHoverProjection.Available>(requireNotNull(firstHover).get(5, TimeUnit.SECONDS))
    }

    @When("the server stops reading during a large request that is {string}")
    fun blockedRequestWrite(action: String) {
        val provider = requireNotNull(adapter)
        blockProviderInput(provider)
        val release = requireNotNull(releaseMarker)
        val pool = Executors.newSingleThreadExecutor { task -> Thread(task, "blocked-lsp-write-test").apply { isDaemon = true } }
        stalledPool = pool
        val cancelled = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val pending = pool.submit<ExternalLspRequestOutcome> {
            entered.countDown()
            provider.sendRequestOutcome("workspace/symbol", buildJsonObject { put("query", "x".repeat(1_000_000)) }.toString(),
                if (action == "cancelled") 10_000 else 300, SemanticCancellationToken(cancelled::get))
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        if (action == "cancelled") { Thread.sleep(200); cancelled.set(true) }
        try {
            blockedWriteOutcome = pending.get(4, TimeUnit.SECONDS)
            blockedWriteReturned = true
        } catch (_: TimeoutException) {
            Files.writeString(release, "release")
            try { pending.get(10, TimeUnit.SECONDS) } catch (_: Exception) {
                ProcessHandle.of(requireNotNull(providerPid)).ifPresent { it.destroyForcibly() }
            }
        }
    }

    private fun blockProviderInput(provider: ExternalLspAdapter) {
        val started = emptyMarker()
        val release = emptyMarker().also { releaseMarker = it }
        provider.sendNotification("test/blockInput", buildJsonObject {
            put("started", started.toString()); put("release", release.toString())
        }.toString())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!Files.exists(started) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(Files.exists(started), "provider did not stop reading")
    }

    @When("a provider close is paused before termination during a blocked public cancellation")
    fun closeDuringPublicCancellation() {
        val provider = requireNotNull(adapter)
        blockProviderInput(provider)
        val transportField = ExternalLspAdapter::class.java.getDeclaredField("publicCancellationTransport").apply { isAccessible = true }
        val transportRef = transportField.get(provider) as java.util.concurrent.atomic.AtomicReference<*>
        val transport = assertNotNull(transportRef.get())
        val managedField = transport.javaClass.getDeclaredField("process").apply { isAccessible = true }
        val managed = managedField.get(transport) as org.refactorkit.core.ManagedSemanticProcess
        println("ManagedSemanticProcess code source=${managed.javaClass.protectionDomain.codeSource.location}")
        val processField = managed.javaClass.getDeclaredField("process").apply { isAccessible = true }
        val gated = GatedTerminationProcess(processField.get(managed) as Process)
        processField.set(managed, gated)
        val marker = emptyMarker()
        val pool = Executors.newFixedThreadPool(2) { task -> Thread(task, "close-cancel-race-test").apply { isDaemon = true } }
        stalledPool = pool
        val closer = pool.submit { managed.close() }
        try {
            assertTrue(gated.entered.await(3, TimeUnit.SECONDS), "first close did not reach termination")
            val pending = pool.submit { provider.sendNotification("\$/cancelRequest", buildJsonObject {
                put("id", "x".repeat(1_000_000)); put("testMarker", marker.toString())
            }.toString()) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!lspWriterInFrame() && !pending.isDone && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(lspWriterInFrame(), "cancellation frame was not in flight")
            pending.get(3, TimeUnit.SECONDS)
            stopRaceAlive = ProcessHandle.of(requireNotNull(providerPid)).map(ProcessHandle::isAlive).orElse(false)
            Files.writeString(requireNotNull(releaseMarker), "release")
            val markerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (stopRaceAlive && !Files.exists(marker) && System.nanoTime() < markerDeadline) Thread.sleep(5)
            stopRaceLate = Files.exists(marker)
        } finally {
            Files.writeString(requireNotNull(releaseMarker), "release")
            gated.resume.countDown()
            closer.get(6, TimeUnit.SECONDS)
        }
    }

    @When("stop invalidates a session while its public cancellation frame is blocked")
    fun stopDuringPublicCancellation() {
        val provider = requireNotNull(adapter)
        blockProviderInput(provider)
        val transportField = ExternalLspAdapter::class.java.getDeclaredField("publicCancellationTransport").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val transportRef = transportField.get(provider) as java.util.concurrent.atomic.AtomicReference<Any?>
        val original = assertNotNull(transportRef.get())
        fun member(name: String): Any = original.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(original)
        val gate = GatedCancellationExecutor(member("executor") as ExecutorService)
        val constructor = original.javaClass.declaredConstructors.single().apply { isAccessible = true }
        transportRef.set(constructor.newInstance(member("process"), member("output"), gate))
        val marker = emptyMarker()
        val pool = Executors.newFixedThreadPool(2) { task -> Thread(task, "stop-cancel-race-test").apply { isDaemon = true } }
        stalledPool = pool
        val pending = pool.submit { provider.sendNotification("\$/cancelRequest", buildJsonObject {
            put("id", "x".repeat(1_000_000)); put("testMarker", marker.toString())
        }.toString()) }
        var stopper: Future<*>? = null
        try {
            assertTrue(gate.entered.await(3, TimeUnit.SECONDS), "cancellation did not reach its write wait")
            val writeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!lspWriterInFrame() && System.nanoTime() < writeDeadline) Thread.sleep(5)
            assertTrue(lspWriterInFrame(), "cancellation frame was not in flight")
            stopper = pool.submit { provider.stop() }
            val stopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (transportRef.get() != null && System.nanoTime() < stopDeadline) Thread.sleep(5)
            assertEquals(null, transportRef.get(), "stop did not invalidate the transport")
            gate.resume.countDown()
            pending.get(3, TimeUnit.SECONDS)
            stopRaceAlive = ProcessHandle.of(requireNotNull(providerPid)).map(ProcessHandle::isAlive).orElse(false)
        } finally {
            gate.resume.countDown()
            Files.writeString(requireNotNull(releaseMarker), "release")
            stopper?.get(6, TimeUnit.SECONDS)
        }
        stopRaceLate = Files.exists(marker)
    }

    @Then("the old provider cannot receive that cancellation after its caller returns")
    fun verifyStopDuringPublicCancellation() {
        assertTrue(!stopRaceLate, "old provider received the canceled frame after its caller returned")
        assertTrue(!stopRaceAlive, "old provider remained alive after cancellation returned")
        assertTrue(!requireNotNull(adapter).isRunning)
    }

    @When("a public cancellation notification is blocked with {string}")
    fun blockedPublicCancellation(state: String) {
        val provider = requireNotNull(adapter)
        publicCancellationState = state
        val pool = Executors.newFixedThreadPool(2) { task -> Thread(task, "blocked-lsp-public-cancel-test").apply { isDaemon = true } }
        stalledPool = pool
        if (state == "active request") {
            val started = emptyMarker()
            val release = emptyMarker().also { releaseMarker = it }
            queuedRequest = pool.submit<Any?> { provider.sendRequestOutcome("workspace/symbol", buildJsonObject {
                put("query", "public-cancel-blocked"); put("started", started.toString()); put("release", release.toString())
            }.toString(), 3_000) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!Files.exists(started) && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(Files.exists(started), "active request did not reach provider")
        } else blockProviderInput(provider)
        val pending = pool.submit { provider.sendNotification("\$/cancelRequest", buildJsonObject { put("id", "x".repeat(1_000_000)) }.toString()) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!publicCancellationInFrame() && !pending.isDone && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(publicCancellationInFrame(), "public cancellation frame was not in flight")
        try {
            pending.get(1_500, TimeUnit.MILLISECONDS)
            blockedWriteReturned = true
        } catch (_: TimeoutException) {
            Files.writeString(requireNotNull(releaseMarker), "release")
            try { pending.get(10, TimeUnit.SECONDS) } catch (_: Exception) {
                ProcessHandle.of(requireNotNull(providerPid)).ifPresent { it.destroyForcibly() }
            }
        }
    }

    @Then("the blocked public cancellation retires its provider without a result")
    fun verifyBlockedPublicCancellation() {
        assertTrue(blockedWriteReturned, "public cancellation ignored its write deadline")
        assertTrue(!requireNotNull(adapter).isRunning)
        assertTrue(!ProcessHandle.of(requireNotNull(providerPid)).map(ProcessHandle::isAlive).orElse(false))
        queuedRequest?.let { assertIs<ExternalLspRequestOutcome.Refused>(it.get(3, TimeUnit.SECONDS)) }
        val failure = assertNotNull(requireNotNull(adapter).lastFailure)
        if (publicCancellationState == "no request") assertEquals("semantic.requestTimeout", failure.code)
        else assertTrue(failure.code in setOf("semantic.requestTimeout", "semantic.protocolFailure", "semantic.sessionClosed"))
    }

    @And("a restarted session accepts a concurrent public cancellation")
    fun restartAndVerifyConcurrentCancellation() {
        val provider = requireNotNull(adapter)
        provider.start(snapshot)
        val restartedPid = assertNotNull(provider.sessionProvenance).process.pid
        assertTrue(restartedPid != providerPid)
        val started = emptyMarker()
        val pool = requireNotNull(stalledPool)
        val pending = pool.submit<ExternalLspRequestOutcome> { provider.sendRequestOutcome("workspace/symbol", buildJsonObject {
            put("query", "public-cancel-ack"); put("started", started.toString())
        }.toString(), 3_000) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        var publishedId: String? = null
        while (publishedId == null && System.nanoTime() < deadline) {
            if (Files.exists(started)) {
                val marker = Files.readString(started)
                // File creation can be visible before the peer finishes writing the ID.
                if (marker.endsWith('\n')) publishedId = marker.dropLast(1)
            }
            if (publishedId == null) Thread.sleep(5)
        }
        val id = assertNotNull(publishedId, "provider did not publish the active request ID")
        provider.sendNotification("\$/cancelRequest", "{\"id\":$id}")
        assertTrue("cancelled" in assertIs<ExternalLspRequestOutcome.Received>(pending.get(3, TimeUnit.SECONDS)).response)
        assertTrue(provider.isRunning)
        provider.stop()
        assertTrue(!ProcessHandle.of(restartedPid).map(ProcessHandle::isAlive).orElse(false))
    }

    @And("a delayed old cancellation cannot retire a restarted session")
    fun delayedCancellationCannotRetireRestart() {
        val provider = requireNotNull(adapter)
        provider.start(snapshot)
        val oldPid = assertNotNull(provider.sessionProvenance).process.pid
        blockProviderInput(provider)
        val field = ExternalLspAdapter::class.java.getDeclaredField("sessionQueue").apply { isAccessible = true }
        val lock = field.get(provider) as java.util.concurrent.locks.ReentrantLock
        val pool = requireNotNull(stalledPool)
        lock.lock()
        val pending: Future<*>
        val newPid: Long
        try {
            pending = pool.submit { provider.sendNotification("\$/cancelRequest", buildJsonObject { put("id", "x".repeat(1_000_000)) }.toString()) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (ProcessHandle.of(oldPid).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(!ProcessHandle.of(oldPid).map(ProcessHandle::isAlive).orElse(false), "old provider was not retired")
            assertTrue(!pending.isDone, "old cancellation did not wait for session authority")
            provider.stop()
            provider.start(snapshot)
            newPid = assertNotNull(provider.sessionProvenance).process.pid
            assertTrue(newPid != oldPid)
        } finally {
            lock.unlock()
        }
        pending.get(3, TimeUnit.SECONDS)
        assertTrue(provider.isRunning)
        assertEquals(newPid, assertNotNull(provider.sessionProvenance).process.pid)
        assertEquals(null, provider.lastFailure)
        val response = provider.sendRequestOutcome("workspace/symbol", "{\"query\":\"followup\"}", 2_000)
        assertTrue("followup" in assertIs<ExternalLspRequestOutcome.Received>(response).response)
        provider.stop()
        assertTrue(!ProcessHandle.of(newPid).map(ProcessHandle::isAlive).orElse(false))
    }

    @When("a generic notification is blocked and the session is {string}")
    fun blockedGenericNotification(action: String) {
        val provider = requireNotNull(adapter)
        blockProviderInput(provider)
        val pool = Executors.newFixedThreadPool(2) { task -> Thread(task, "blocked-lsp-generic-test").apply { isDaemon = true } }
        stalledPool = pool
        val pending = pool.submit { provider.sendNotification("test/payload", buildJsonObject { put("text", "x".repeat(1_000_000)) }.toString()) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!genericWriterInFrame() && !pending.isDone && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(genericWriterInFrame(), "generic notification was not in flight")
        val stopper = if (action == "stopped") pool.submit { provider.stop() } else null
        try {
            stopper?.get(6, TimeUnit.SECONDS)
            pending.get(6, TimeUnit.SECONDS)
            blockedWriteReturned = true
        } catch (_: TimeoutException) {
            Files.writeString(requireNotNull(releaseMarker), "release")
            try { pending.get(10, TimeUnit.SECONDS); stopper?.get(10, TimeUnit.SECONDS) } catch (_: Exception) {
                ProcessHandle.of(requireNotNull(providerPid)).ifPresent { it.destroyForcibly() }
            }
        }
    }

    @Then("the generic notification ends with {string} and the provider exits")
    fun verifyBlockedGenericNotification(failure: String) {
        assertTrue(blockedWriteReturned, "generic notification ignored its deadline or stop")
        assertEquals(failure, requireNotNull(adapter).lastFailure?.code)
        assertTrue(!requireNotNull(adapter).isRunning)
        assertTrue(!ProcessHandle.of(requireNotNull(providerPid)).map(ProcessHandle::isAlive).orElse(false))
    }

    @And("a restarted session completes the graceful shutdown request")
    fun restartAndVerifyShutdownRequest() {
        val provider = requireNotNull(adapter)
        provider.start(snapshot)
        val restartedPid = assertNotNull(provider.sessionProvenance).process.pid
        assertTrue(restartedPid != providerPid)
        val shutdownMarker = emptyMarker()
        provider.sendNotification("test/shutdownMarker", buildJsonObject { put("path", shutdownMarker.toString()) }.toString())
        val response = provider.sendRequestOutcome("workspace/symbol", "{\"query\":\"followup\"}", 2_000)
        assertTrue("followup" in assertIs<ExternalLspRequestOutcome.Received>(response).response)
        provider.stop()
        assertTrue(Files.exists(shutdownMarker), "provider did not receive shutdown request")
        assertTrue(!ProcessHandle.of(restartedPid).map(ProcessHandle::isAlive).orElse(false))
    }

    @When("cancellation arrives while a server reply blocks the output pipe")
    fun cancelDuringBlockedServerReply() {
        val provider = requireNotNull(adapter)
        val started = emptyMarker()
        val release = emptyMarker().also { releaseMarker = it }
        val cancelled = AtomicBoolean(false)
        val pool = Executors.newSingleThreadExecutor { task -> Thread(task, "blocked-reply-cancel-test").apply { isDaemon = true } }
        stalledPool = pool
        val pending = pool.submit<ExternalLspRequestOutcome> {
            provider.sendRequestOutcome("workspace/symbol", buildJsonObject {
                put("query", "blocked-server-reply"); put("started", started.toString()); put("release", release.toString())
            }.toString(), 10_000, SemanticCancellationToken(cancelled::get))
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while ((!Files.exists(started) || !lspReaderInFrame()) && !pending.isDone && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(Files.exists(started) && lspReaderInFrame(), "server reply was not blocked in the reader")
        cancelled.set(true)
        try {
            blockedWriteOutcome = pending.get(4, TimeUnit.SECONDS)
            blockedWriteReturned = true
        } catch (_: TimeoutException) {
            Files.writeString(release, "release")
            try { pending.get(10, TimeUnit.SECONDS) } catch (_: Exception) {
                ProcessHandle.of(requireNotNull(providerPid)).ifPresent { it.destroyForcibly() }
            }
        }
    }

    @When("the {string} overlay is {string} while document synchronization is blocked")
    fun blockedOverlaySynchronization(kind: String, action: String) {
        val provider = requireNotNull(adapter)
        blockProviderInput(provider)
        val path = Path.of("sample.ts")
        val overlay = ImmutableEditorOverlay.create(snapshot, listOf(
            ImmutableEditorOverlayDocument(path, 8, "// " + "x".repeat(500_000)),
        ), "typescript")
        val cancelled = AtomicBoolean(false)
        val token = SemanticCancellationToken(cancelled::get)
        val pool = Executors.newSingleThreadExecutor { task -> Thread(task, "blocked-overlay-sync-test").apply { isDaemon = true } }
        stalledPool = pool
        val pending = pool.submit<Any> {
            when (kind) {
                "hover" -> provider.buildOverlayHover(snapshot, overlay, path, SourcePosition(0, 3), token, 1_400)
                "completion" -> provider.buildOverlayCompletion(snapshot, overlay, path, SourcePosition(0, 3), CompletionTrigger.INVOKED, null, 10, token, 10_000)
                "signature help" -> provider.buildOverlaySignatureHelp(snapshot, overlay, path, SourcePosition(0, 3), null, false, token, 1_400)
                "document symbols" -> provider.buildOverlayDocumentSymbolProjection(snapshot, overlay, path, 10, token, 10_000)
                else -> error("unknown query: $kind")
            }
        }
        val started = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(900)
        while (!lspWriterInFrame() && !pending.isDone && System.nanoTime() < started) Thread.sleep(5)
        assertTrue(lspWriterInFrame(), "overlay document frame was not in flight")
        if (action == "cancelled") cancelled.set(true)
        try {
            budgetQuery = java.util.concurrent.CompletableFuture.completedFuture(pending.get(4, TimeUnit.SECONDS))
            blockedWriteReturned = true
        } catch (_: TimeoutException) {
            Files.writeString(requireNotNull(releaseMarker), "release")
            try { pending.get(10, TimeUnit.SECONDS) } catch (_: Exception) {
                ProcessHandle.of(requireNotNull(providerPid)).ifPresent { it.destroyForcibly() }
            }
        }
    }

    @Then("the overlay promptly refuses with {string} and retires the provider")
    fun verifyBlockedOverlaySynchronization(refusal: String) {
        assertTrue(blockedWriteReturned, "overlay synchronization ignored the query budget or cancellation")
        val failure = when (val result = requireNotNull(budgetQuery).get()) {
            is ExternalHoverProjection.Unavailable -> result.failure
            is ExternalCompletionProjection.Unavailable -> result.failure
            is ExternalSignatureHelpProjection.Unavailable -> result.failure
            is ExternalSymbolProjection.Unavailable -> result.failure
            else -> error("expected a refused query, got $result")
        }
        assertEquals(refusal, failure.code)
        assertTrue(!requireNotNull(adapter).isRunning)
        assertTrue(!ProcessHandle.of(requireNotNull(providerPid)).map(ProcessHandle::isAlive).orElse(false))
    }

    @When("the server stops reading during a large document {string}")
    fun blockedDocumentWrite(operation: String) {
        val provider = requireNotNull(adapter)
        val original = SourceFile(Path.of("sample.ts"), source, "typescript")
        if (operation == "change") assertTrue(provider.openDocument(original, 1))
        blockProviderInput(provider)
        val pool = Executors.newSingleThreadExecutor { task -> Thread(task, "blocked-lsp-document-test").apply { isDaemon = true } }
        stalledPool = pool
        val large = original.copy(content = "// " + "x".repeat(1_000_000))
        val pending = pool.submit<Boolean> {
            when (operation) {
                "open" -> provider.openDocument(large, 1)
                "change" -> provider.changeDocument(large, 2)
                else -> error("unknown document operation")
            }
        }
        try {
            blockedDocumentAccepted = pending.get(6, TimeUnit.SECONDS)
            blockedWriteReturned = true
        } catch (_: TimeoutException) {
            Files.writeString(requireNotNull(releaseMarker), "release")
            try { pending.get(10, TimeUnit.SECONDS) } catch (_: Exception) {
                ProcessHandle.of(requireNotNull(providerPid)).ifPresent { it.destroyForcibly() }
            }
        }
    }

    @Then("the document notification is refused and the provider exits")
    fun verifyBlockedDocumentWrite() {
        assertTrue(blockedWriteReturned, "blocked document write ignored its deadline")
        assertEquals(false, blockedDocumentAccepted)
        assertEquals("semantic.requestTimeout", requireNotNull(adapter).lastFailure?.code)
        assertTrue(!requireNotNull(adapter).isRunning)
        assertTrue(!ProcessHandle.of(requireNotNull(providerPid)).map(ProcessHandle::isAlive).orElse(false))
    }

    @Then("the request reports {string} and the provider exits without publishing a response")
    fun verifyBlockedRequestWrite(refusal: String) {
        assertTrue(blockedWriteReturned, "blocked transport write ignored timeout or cancellation")
        assertEquals(refusal, assertIs<ExternalLspRequestOutcome.Refused>(blockedWriteOutcome).failure.code)
        assertTrue(!requireNotNull(adapter).isRunning)
        assertTrue(!ProcessHandle.of(requireNotNull(providerPid)).map(ProcessHandle::isAlive).orElse(false))
    }

    @And("the external session can restart after the interrupted write")
    fun restartAfterBlockedWrite() {
        val provider = requireNotNull(adapter)
        provider.start(snapshot)
        val restartedPid = assertNotNull(provider.sessionProvenance).process.pid
        assertTrue(restartedPid != providerPid)
        val response = provider.sendRequestOutcome("workspace/symbol", "{\"query\":\"followup\"}", 2_000)
        assertTrue("followup" in assertIs<ExternalLspRequestOutcome.Received>(response).response)
        provider.stop()
        assertTrue(!ProcessHandle.of(restartedPid).map(ProcessHandle::isAlive).orElse(false))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (lspWriterAlive() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(!lspWriterAlive(), "provider write worker survived session cleanup")
    }

    private fun lspWriterAlive(): Boolean = Thread.getAllStackTraces().keys.any {
        it.isAlive && it.name == "refactorkit-lsp-write-typescript"
    }

    private fun lspWriterInFrame(): Boolean = Thread.getAllStackTraces().any { (thread, trace) ->
        thread.isAlive && thread.name == "refactorkit-lsp-write-typescript" && trace.any { it.methodName == "writeFrame" }
    }

    private fun lspReaderInFrame(): Boolean = Thread.getAllStackTraces().any { (thread, trace) ->
        thread.isAlive && thread.name == "refactorkit-lsp-read-typescript" && trace.any { it.methodName == "writeFrame" }
    }

    private fun genericWriterInFrame(): Boolean = Thread.getAllStackTraces().any { (thread, trace) ->
        thread.isAlive && thread.name in setOf("blocked-lsp-generic-test", "refactorkit-lsp-write-typescript") &&
            trace.any { it.methodName == "writeFrame" }
    }

    private fun publicCancellationInFrame(): Boolean = Thread.getAllStackTraces().any { (thread, trace) ->
        thread.isAlive && thread.name in setOf("blocked-lsp-public-cancel-test", "refactorkit-lsp-write-typescript") &&
            trace.any { it.methodName == "writeFrame" }
    }

    @And("the external session preserves saved source bytes")
    fun verifySource() = assertEquals(source, Files.readString(root.resolve("sample.ts")))

    @After
    fun cleanup() {
        releaseMarker?.let { Files.writeString(it, "release") }
        stalledPool?.shutdownNow()
        adapter?.close()
        providerPid?.let { assertTrue(!ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false)) }
        marker?.let { Files.deleteIfExists(it) }
        queueMarkers.forEach { Files.deleteIfExists(it) }
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }
}

private class TemporarySourceList(
    private val original: List<SourceFile>,
    private val changed: List<SourceFile>,
    private val triggerPass: Int,
) : AbstractList<SourceFile>() {
    private val backing = CopyOnWriteArrayList(original)
    private var armed = false
    private var passes = 0
    var triggered = false
        private set
    override val size: Int get() = backing.size
    override fun get(index: Int): SourceFile = backing[index]
    fun arm() { armed = true }
    override fun iterator(): Iterator<SourceFile> {
        if (armed && ++passes == triggerPass) {
            val changedSignal = CountDownLatch(1)
            val capturedSignal = CountDownLatch(1)
            val restoredSignal = CountDownLatch(1)
            val worker = Thread {
                try {
                    backing[0] = changed[0]
                    changedSignal.countDown()
                    check(capturedSignal.await(5, TimeUnit.SECONDS))
                } finally {
                    backing[0] = original[0]
                    restoredSignal.countDown()
                }
            }.apply { isDaemon = true; start() }
            check(changedSignal.await(5, TimeUnit.SECONDS))
            val observed = backing.iterator()
            capturedSignal.countDown()
            check(restoredSignal.await(5, TimeUnit.SECONDS))
            worker.join(5_000)
            check(!worker.isAlive && backing == original)
            triggered = true
            return observed
        }
        return backing.iterator()
    }
}

/** Small bidirectional protocol peer; the production client and framing are real. */
object ExternalLspServerRequestFixture {
    @JvmStatic fun main(args: Array<String>) {
        val input = System.`in`
        var currentText = ""
        var queueSignals = emptyList<String>()
        var stalledSymbol: Path? = null
        var indexMode: String? = null
        var referenceCount = 0
        var symbolCount = 0
        var openCount = 0
        var shutdownMarker: Path? = null
        var publicCancellationId: JsonElement? = null
        while (true) {
            val frame = readFrame(input) ?: return
            val method = frame["method"]?.jsonPrimitive?.content ?: continue
            val id = frame["id"]
            when (method) {
                "initialize" -> send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", buildJsonObject {
                    put("capabilities", buildJsonObject { put("workspaceSymbolProvider", true); put("hoverProvider", true); put("completionProvider", true); put("signatureHelpProvider", true); put("documentSymbolProvider", true) })
                }) })
                "test/blockInput" -> {
                    val params = frame.getValue("params").jsonObject
                    val started = Path.of(params.getValue("started").jsonPrimitive.content)
                    val release = Path.of(params.getValue("release").jsonPrimitive.content)
                    Files.writeString(started, "blocked")
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                    while (!Files.exists(release) && System.nanoTime() < deadline) Thread.sleep(10)
                }
                "test/shutdownMarker" -> shutdownMarker = Path.of(frame.getValue("params").jsonObject.getValue("path").jsonPrimitive.content)
                "textDocument/didOpen" -> {
                    openCount++
                    currentText = frame.getValue("params").jsonObject.getValue("textDocument").jsonObject.getValue("text").jsonPrimitive.content
                    if ("// wait:" in currentText) queueSignals = currentText.substringAfter("// wait:").trim().split('|')
                    if ("// SECOND" in currentText && queueSignals.size == 3) Files.writeString(Path.of(queueSignals[2]), "opened")
                }
                "textDocument/didChange" -> {
                    currentText = frame.getValue("params").jsonObject.getValue("contentChanges").jsonArray
                        .single().jsonObject.getValue("text").jsonPrimitive.content
                }
                "textDocument/definition" -> {
                    val params = frame.getValue("params").jsonObject
                    val uri = params.getValue("textDocument").jsonObject.getValue("uri")
                    val mode = params.getValue("position").jsonObject.getValue("character").jsonPrimitive.int
                    val target = range(0, 32)
                    val link = buildJsonObject {
                        if (indexMode == "same filename outside workspace") {
                            val foreign = Path.of(java.net.URI(uri.jsonPrimitive.content)).parent.parent.resolve("rk-other-owner/sample.ts")
                            put("targetUri", foreign.toUri().toString())
                        } else put("targetUri", uri)
                        put("targetRange", target)
                        when (mode) {
                            0 -> put("targetSelectionRange", range(22, 27))
                            2 -> put("targetSelectionRange", range(22, 40))
                            3 -> put("targetSelectionRange", range(27, 22))
                        }
                    }
                    send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", buildJsonArray { add(link) }) })
                }
                "textDocument/references" -> {
                    referenceCount++
                    val uri = frame.getValue("params").jsonObject.getValue("textDocument").jsonObject.getValue("uri")
                    send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", buildJsonArray {
                        add(buildJsonObject { put("uri", uri); put("range", range(22, 27)) })
                    }) })
                }
                "textDocument/hover", "textDocument/completion", "textDocument/signatureHelp", "textDocument/documentSymbol" -> {
                    if (method == "textDocument/documentSymbol") symbolCount++
                    if (method == "textDocument/documentSymbol" && stalledSymbol != null) {
                        Files.writeString(requireNotNull(stalledSymbol), "started")
                        stalledSymbol = null
                        continue
                    }
                    if (method == "textDocument/documentSymbol" && "// DEADLINE" !in currentText) {
                        if (queueSignals.size == 3) Files.writeString(Path.of(queueSignals[2]), "symbols")
                        val mode = indexMode
                        val result = buildJsonArray {
                            if (mode != null) {
                                val indexedRange = when (mode) {
                                    "one enclosing symbol" -> range(0, 32)
                                    "partially overlapping symbol" -> range(0, 24)
                                    else -> range(22, 27)
                                }
                                add(indexedSymbol("value", indexedRange))
                                if (mode == "two exact symbols") add(indexedSymbol("peer", indexedRange))
                            }
                        }
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", result) })
                        continue
                    }
                    if ("// DEADLINE" in currentText) {
                        val queryId = id!!
                        Thread {
                            Thread.sleep(550)
                            val result: JsonElement = when (method) {
                                "textDocument/hover" -> buildJsonObject { put("contents", "first") }
                                "textDocument/signatureHelp" -> buildJsonObject { put("signatures", buildJsonArray {}) }
                                else -> buildJsonArray {}
                            }
                            send(buildJsonObject { put("jsonrpc", "2.0"); put("id", queryId); put("result", result) })
                        }.apply { isDaemon = true; start() }
                        continue
                    }
                    val signals = queueSignals.toList()
                    check(signals.size == 3)
                    Files.writeString(Path.of(signals[0]), "started")
                    val hoverId = id!!
                    Thread {
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                        while (!Files.exists(Path.of(signals[1])) && System.nanoTime() < deadline) Thread.sleep(10)
                        if (Files.exists(Path.of(signals[1]))) send(buildJsonObject {
                            put("jsonrpc", "2.0"); put("id", hoverId); put("result", buildJsonObject { put("contents", "first") })
                        })
                    }.apply { isDaemon = true; start() }
                }
                "workspace/symbol" -> {
                    val mode = frame.getValue("params").jsonObject.getValue("query").jsonPrimitive.content
                    if (mode == "public-cancel-blocked" || mode == "public-cancel-ack") {
                        val params = frame.getValue("params").jsonObject
                        publicCancellationId = id!!
                        Files.writeString(Path.of(params.getValue("started").jsonPrimitive.content), "$id\n")
                        if (mode == "public-cancel-blocked") {
                            val release = Path.of(params.getValue("release").jsonPrimitive.content)
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                            while (!Files.exists(release) && System.nanoTime() < deadline) Thread.sleep(10)
                            if (Files.exists(release)) {
                                readFrame(input)
                                send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", "released") })
                            }
                        }
                        continue
                    }
                    if (mode == "blocked-server-reply") {
                        val params = frame.getValue("params").jsonObject
                        val started = Path.of(params.getValue("started").jsonPrimitive.content)
                        val release = Path.of(params.getValue("release").jsonPrimitive.content)
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", "x".repeat(500_000)); put("method", "workspace/configuration") })
                        Files.writeString(started, "sent")
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                        while (!Files.exists(release) && System.nanoTime() < deadline) Thread.sleep(10)
                        if (Files.exists(release)) {
                            readFrame(input)
                            send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", "released") })
                        }
                        continue
                    }
                    if (mode == "open-count") {
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", openCount) })
                        continue
                    }
                    if (mode == "symbol-count") {
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", symbolCount) })
                        continue
                    }
                    if (mode == "reference-count") {
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", referenceCount) })
                        continue
                    }
                    if (mode.startsWith("index:")) {
                        indexMode = mode.removePrefix("index:")
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", "configured") })
                        continue
                    }
                    if (mode == "stall-next-symbol") {
                        stalledSymbol = Path.of(frame.getValue("params").jsonObject.getValue("started").jsonPrimitive.content)
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", "configured") })
                        continue
                    }
                    frame.getValue("params").jsonObject["seen"]?.jsonPrimitive?.content?.let { Files.writeString(Path.of(it), "seen") }
                    if (mode == "stalled-until-release") {
                        val params = frame.getValue("params").jsonObject
                        val started = Path.of(params.getValue("started").jsonPrimitive.content)
                        val release = Path.of(params.getValue("release").jsonPrimitive.content)
                        queueSignals = listOf(started.toString(), release.toString(), params.getValue("opened").jsonPrimitive.content)
                        Files.writeString(started, "started")
                        val requestId = id!!
                        Thread {
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                            while (!Files.exists(release) && System.nanoTime() < deadline) Thread.sleep(10)
                            if (Files.exists(release)) send(buildJsonObject { put("jsonrpc", "2.0"); put("id", requestId); put("result", "released") })
                        }.apply { isDaemon = true; start() }
                        continue
                    }
                    if (mode == "stalled") {
                        Files.writeString(Path.of(frame.getValue("params").jsonObject.getValue("marker").jsonPrimitive.content), "started")
                        continue
                    }
                    if (mode == "conflicting response fields") {
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", "invalid"); put("error", buildJsonObject { put("code", -32603); put("message", "invalid") }) })
                        continue
                    }
                    if (mode == "invalid server request ID" || mode == "oversized server request ID") {
                        val serverId = if (mode == "invalid server request ID") buildJsonObject {}
                            else JsonPrimitive("x".repeat(ExternalLspAdapter.MAX_FRAME_BYTES - 60))
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", serverId); put("method", "x") })
                        continue
                    }
                    if (mode != "followup") {
                        val serverId = if (mode == "matching number") id!! else JsonPrimitive("server-😀")
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", serverId); put("method", "workspace/configuration"); put("params", buildJsonObject { put("items", buildJsonArray {}) }) })
                        val reply = readFrame(input) ?: return
                        check(reply["id"] == serverId && reply["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int == -32601)
                    }
                    send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", if (mode == "followup") "followup" else "verified") })
                }
                "\$/cancelRequest" -> {
                    frame.getValue("params").jsonObject["testMarker"]?.jsonPrimitive?.content?.let { Files.writeString(Path.of(it), "late") }
                    val cancelledId = frame.getValue("params").jsonObject["id"]
                    if (cancelledId == publicCancellationId && cancelledId != null) {
                        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", cancelledId); put("result", "cancelled") })
                        publicCancellationId = null
                    }
                }
                "shutdown" -> {
                    shutdownMarker?.let { Files.writeString(it, "shutdown") }
                    send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id!!); put("result", JsonNull) })
                }
                "exit" -> return
            }
        }
    }

    private fun range(start: Int, end: Int) = buildJsonObject {
        put("start", buildJsonObject { put("line", 0); put("character", start) })
        put("end", buildJsonObject { put("line", 0); put("character", end) })
    }

    private fun indexedSymbol(name: String, selection: JsonObject) = buildJsonObject {
        put("name", name); put("kind", 13); put("range", selection); put("selectionRange", selection)
    }

    private fun send(frame: JsonObject) {
        val bytes = frame.toString().toByteArray(Charsets.UTF_8)
        synchronized(System.out) {
            System.out.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
            System.out.write(bytes)
            System.out.flush()
        }
    }

    private fun readFrame(input: InputStream): JsonObject? {
        var length = -1
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
        }
        check(length >= 0)
        return Json.parseToJsonElement(input.readNBytes(length).toString(Charsets.UTF_8)).jsonObject
    }

    private fun readLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) return null
            if (value == '\n'.code) return bytes.toString(Charsets.US_ASCII).removeSuffix("\r")
            bytes.write(value)
        }
    }
}

private class GatedCancellationExecutor(private val delegate: ExecutorService) : ExecutorService by delegate {
    val entered = CountDownLatch(1)
    val resume = CountDownLatch(1)

    override fun submit(task: Runnable): Future<*> = gate(delegate.submit(task))
    override fun <T : Any?> submit(task: Callable<T>): Future<T> = gate(delegate.submit(task))

    private fun <T> gate(future: Future<T>): Future<T> = object : Future<T> by future {
        override fun get(timeout: Long, unit: TimeUnit): T {
            entered.countDown()
            check(resume.await(5, TimeUnit.SECONDS)) { "controlled write wait was not released" }
            return future.get(timeout, unit)
        }
    }
}

private class GatedTerminationProcess(private val delegate: Process) : Process() {
    val entered = CountDownLatch(1)
    val resume = CountDownLatch(1)
    private val firstHandle = AtomicBoolean(true)

    override fun toHandle(): ProcessHandle {
        if (firstHandle.compareAndSet(true, false)) {
            entered.countDown()
            check(resume.await(5, TimeUnit.SECONDS)) { "controlled termination was not released" }
        }
        return delegate.toHandle()
    }
    override fun getOutputStream() = delegate.outputStream
    override fun getInputStream() = delegate.inputStream
    override fun getErrorStream() = delegate.errorStream
    override fun waitFor() = delegate.waitFor()
    override fun waitFor(timeout: Long, unit: TimeUnit) = delegate.waitFor(timeout, unit)
    override fun exitValue() = delegate.exitValue()
    override fun destroy() = delegate.destroy()
    override fun destroyForcibly(): Process { delegate.destroyForcibly(); return this }
    override fun isAlive() = delegate.isAlive
}
