package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.core.*
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaProjectScanner
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

class RegistrySemanticQuerySteps {
    private lateinit var root: Path
    private lateinit var snapshot: ProjectSnapshot
    private lateinit var index: WorkspaceIndex
    private lateinit var authority: SemanticDocumentAuthority
    private lateinit var selected: SemanticQueryProvider
    private lateinit var accepted: QueryAdapter
    private lateinit var registry: LanguageAdapterRegistry
    private lateinit var cancellation: AtomicBoolean
    private lateinit var cancelledOutcome: SemanticQueryResponse
    private lateinit var cancellationPhase: String
    private val source = "class Example {}\n"

    @Given("a registry contains typed query providers with distinct declarations")
    fun prepare() {
        println("Registry implementation source=${LanguageAdapterRegistry::class.java.protectionDomain.codeSource.location}")
        root = Files.createTempDirectory("rk-registry-query-")
        val sourcePath = root.resolve("src/main/java/Example.java")
        Files.createDirectories(sourcePath.parent)
        Files.writeString(sourcePath, source)
        snapshot = JavaProjectScanner().scan(root)
        index = WorkspaceIndex.create(snapshot)
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray()).joinToString("") { "%02x".format(it) }
        authority = SemanticDocumentAuthority(Path.of("src/main/java/Example.java"), SemanticDocumentMode.SAVED_SNAPSHOT, digest)
        accepted = QueryAdapter()
        registry = registry(accepted, CapabilityStability.EXPERIMENTAL, SemanticEvidenceKind.COMPILER)
    }

    @When("a caller selects a semantic query route and attempts an unrelated operation")
    fun selectAndProbe() {
        val method = LanguageAdapterRegistry::class.java.methods.singleOrNull {
            it.name == "scopedSemanticQueryProvider" && it.parameterTypes.contentEquals(
                arrayOf(String::class.java, SemanticQueryKind::class.java),
            )
        }
        assertNotNull(method, "registry does not expose a scoped typed semantic provider")
        fun lookup(registry: LanguageAdapterRegistry, language: String, kind: SemanticQueryKind) =
            method.invoke(registry, language, kind) as? SemanticQueryProvider
        selected = assertNotNull(lookup(registry, "java", SemanticQueryKind.HOVER))
        assertNull(lookup(registry, "java", SemanticQueryKind.COMPLETION))
        assertNull(lookup(registry, "kotlin", SemanticQueryKind.HOVER))
        assertNull(lookup(registry(QueryAdapter(), CapabilityStability.REFUSED, SemanticEvidenceKind.COMPILER), "java", SemanticQueryKind.HOVER))
        assertNull(lookup(registry(QueryAdapter(), CapabilityStability.EXPERIMENTAL, SemanticEvidenceKind.LANGUAGE_SERVER), "java", SemanticQueryKind.HOVER))
        assertNull(lookup(registry(QueryAdapter("other"), CapabilityStability.EXPERIMENTAL, SemanticEvidenceKind.COMPILER), "java", SemanticQueryKind.HOVER))
        val completion = envelope(SemanticQueryRequest.Completion(SourcePosition(0, 0)))
        val refused = assertIs<SemanticQueryResponse.Refused>(selected.query(snapshot, index, completion))
        assertEquals("semantic.queryCapabilityMismatch", refused.code)
        assertEquals(0, accepted.calls)
        val owned = QueryAdapter()
        val withProvenance = ProvenancedAdapter(owned, "a".repeat(64))
        val route = assertIs<ProvenancedSemanticQueryProvider>(lookup(
            registry(withProvenance, CapabilityStability.EXPERIMENTAL, SemanticEvidenceKind.COMPILER), "java", SemanticQueryKind.HOVER,
        ))
        val execution = route.executeWithProvenance(snapshot, index, envelope(SemanticQueryRequest.Hover(SourcePosition(0, 0))))
        assertIs<SemanticQueryResponse.Hover>(execution.response)
        assertEquals("a".repeat(64), execution.provenanceHash)
        assertEquals(1, owned.calls)
        val invalid = ProvenancedAdapter(QueryAdapter(), "invalid")
        val invalidRoute = assertIs<ProvenancedSemanticQueryProvider>(lookup(
            registry(invalid, CapabilityStability.EXPERIMENTAL, SemanticEvidenceKind.COMPILER), "java", SemanticQueryKind.HOVER,
        ))
        val rejected = invalidRoute.executeWithProvenance(snapshot, index, envelope(SemanticQueryRequest.Hover(SourcePosition(0, 0))))
        assertEquals("semantic.providerAuthorityMismatch", assertIs<SemanticQueryResponse.Refused>(rejected.response).code)
        assertNull(rejected.provenanceHash)
    }

    @Then("the registry admits only declared evidence and preserves provider authority and workspace bytes")
    fun verify() {
        assertEquals(setOf(SemanticQueryKind.HOVER), selected.capabilities().map { it.kind }.toSet())
        val result = assertIs<SemanticQueryResponse.Hover>(selected.query(snapshot, index, envelope(SemanticQueryRequest.Hover(SourcePosition(0, 0)))))
        assertEquals("controlled-query", result.attestation.providerId)
        assertEquals(authority, result.attestation.document)
        assertEquals(snapshot.hash, result.attestation.snapshotHash)
        assertEquals(1, accepted.calls)
        val cancelled = selected.query(snapshot, index, envelope(SemanticQueryRequest.Hover(SourcePosition(0, 0))), SemanticCancellationToken { true })
        assertEquals("semantic.requestCancelled", assertIs<SemanticQueryResponse.Refused>(cancelled).code)
        assertEquals(1, accepted.calls)
        accepted.wrongSnapshot = true
        val forged = assertIs<SemanticQueryResponse.Refused>(selected.query(snapshot, index, envelope(SemanticQueryRequest.Hover(SourcePosition(0, 0)))))
        assertEquals("semantic.providerAuthorityMismatch", forged.code)
        assertEquals(2, accepted.calls)
        accepted.wrongSnapshot = false
        accepted.withdrawDuringQuery = true
        val late = assertIs<SemanticQueryResponse.Refused>(selected.query(snapshot, index, envelope(SemanticQueryRequest.Hover(SourcePosition(0, 0)))))
        assertEquals("semantic.providerAuthorityMismatch", late.code)
        assertEquals(3, accepted.calls)
        val withdrawn = assertIs<SemanticQueryResponse.Refused>(selected.query(snapshot, index, envelope(SemanticQueryRequest.Hover(SourcePosition(0, 0)))))
        assertEquals("semantic.providerAuthorityMismatch", withdrawn.code)
        accepted.enabled = true
        accepted.providerId = "changed-provider"
        val changed = assertIs<SemanticQueryResponse.Refused>(selected.query(snapshot, index, envelope(SemanticQueryRequest.Hover(SourcePosition(0, 0)))))
        assertEquals("semantic.providerAuthorityMismatch", changed.code)
        assertEquals(3, accepted.calls)
        selected.close()
        assertFalse(accepted.closed, "registry must not close the owning adapter")
        assertEquals(source, Files.readString(root.resolve(authority.path)))
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @When("the typed semantic request is cancelled {string}")
    fun cancel(phase: String) {
        cancellationPhase = phase
        cancellation = AtomicBoolean(phase == "before dispatch")
        accepted.cancelAfterResponse = if (phase == "before dispatch") null else cancellation
        accepted.forcedRefusal = phase == "after provider refusal"
        selected = assertNotNull(registry.scopedSemanticQueryProvider("java", SemanticQueryKind.HOVER))
        cancelledOutcome = selected.query(snapshot, index, envelope(SemanticQueryRequest.Hover(SourcePosition(0, 0))),
            SemanticCancellationToken(cancellation::get))
    }

    @Then("cancellation preserves the expected refusal and the provider session and workspace")
    fun verifyCancellation() {
        val expected = if (cancellationPhase == "after provider refusal") "controlled.refusal" else "semantic.requestCancelled"
        assertEquals(expected, assertIs<SemanticQueryResponse.Refused>(cancelledOutcome).code)
        assertEquals(if (cancellationPhase == "before dispatch") 0 else 1, accepted.calls)
        cancellation.set(false)
        accepted.cancelAfterResponse = null
        accepted.forcedRefusal = false
        assertIs<SemanticQueryResponse.Hover>(selected.query(snapshot, index, envelope(SemanticQueryRequest.Hover(SourcePosition(0, 0)))))
        if (cancellationPhase == "after provider result") verifyCancelledProvenance()
        assertFalse(accepted.closed)
        assertEquals(source, Files.readString(root.resolve(authority.path)))
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    private fun verifyCancelledProvenance() {
        val flag = AtomicBoolean(false)
        val provider = QueryAdapter().apply { cancelAfterResponse = flag }
        val route = assertNotNull(registry(ProvenancedAdapter(provider, "a".repeat(64)),
            CapabilityStability.EXPERIMENTAL, SemanticEvidenceKind.COMPILER)
            .scopedSemanticQueryProvider("java", SemanticQueryKind.HOVER))
        val result = route.executeWithProvenance(snapshot, index, envelope(SemanticQueryRequest.Hover(SourcePosition(0, 0))),
            SemanticCancellationToken(flag::get))
        assertEquals("semantic.requestCancelled", assertIs<SemanticQueryResponse.Refused>(result.response).code)
        assertNull(result.provenanceHash)
    }

    private fun envelope(query: SemanticQueryRequest) = SemanticQueryEnvelope("query-1", snapshot.hash, index.generation, authority, query = query)

    private fun registry(adapter: LanguageAdapter, stability: CapabilityStability, evidence: SemanticEvidenceKind): LanguageAdapterRegistry {
        val descriptor = JavaAdapterRegistration.create().descriptor.copy(backend = "controlled", capabilities = listOf(LanguageCapability("hover", stability, evidence)))
        return LanguageAdapterRegistry(listOf(RegisteredLanguageAdapter(descriptor, adapter)))
    }

    @After
    fun close() { if (::root.isInitialized) root.toFile().deleteRecursively() }

    private class QueryAdapter(override val languageId: String = "java") : LanguageAdapter by JavaAdapterRegistration.create().adapter, SemanticQueryProvider {
        var calls = 0
        var closed = false
        var wrongSnapshot = false
        var enabled = true
        var withdrawDuringQuery = false
        var cancelAfterResponse: AtomicBoolean? = null
        var forcedRefusal = false
        override var providerId = "controlled-query"
        override fun capabilities() = if (!enabled) emptySet() else setOf(
            SemanticProviderCapability(SemanticQueryKind.HOVER, SemanticEvidenceKind.COMPILER, WorkspaceIndexCompleteness.SEMANTIC),
            SemanticProviderCapability(SemanticQueryKind.COMPLETION, SemanticEvidenceKind.COMPILER, WorkspaceIndexCompleteness.SEMANTIC),
        )
        override fun query(snapshot: ProjectSnapshot, index: WorkspaceIndex, envelope: SemanticQueryEnvelope, cancellation: SemanticCancellationToken): SemanticQueryResponse {
            calls++
            if (cancellation.isCancellationRequested()) return SemanticQueryResponse.Refused(
                envelope.requestId, envelope.query.kind, "semantic.requestCancelled", "cancelled", index.snapshotHash, index.generation,
            )
            if (forcedRefusal) {
                cancelAfterResponse?.set(true)
                return SemanticQueryResponse.Refused(envelope.requestId, envelope.query.kind, "controlled.refusal", "refused", index.snapshotHash, index.generation)
            }
            val attestation = SemanticQueryAttestation(providerId, "controlled", SemanticEvidenceKind.COMPILER,
                WorkspaceIndexCompleteness.SEMANTIC, if (wrongSnapshot) "f".repeat(64) else index.snapshotHash,
                index.generation, envelope.document)
            if (withdrawDuringQuery) { enabled = false; withdrawDuringQuery = false }
            cancelAfterResponse?.set(true)
            return SemanticQueryResponse.Hover(envelope.requestId, null, emptyList(), attestation)
        }
        override fun close() { closed = true }
    }

    private class ProvenancedAdapter(
        private val delegate: QueryAdapter, private val provenance: String,
    ) : LanguageAdapter by delegate, ProvenancedSemanticQueryProvider {
        override val languageId: String get() = delegate.languageId
        override val providerId: String get() = delegate.providerId
        override fun capabilities() = delegate.capabilities()
        override fun query(snapshot: ProjectSnapshot, index: WorkspaceIndex, envelope: SemanticQueryEnvelope, cancellation: SemanticCancellationToken) =
            delegate.query(snapshot, index, envelope, cancellation)
        override fun executeWithProvenance(snapshot: ProjectSnapshot, index: WorkspaceIndex, envelope: SemanticQueryEnvelope, cancellation: SemanticCancellationToken) =
            SemanticQueryExecution(query(snapshot, index, envelope, cancellation), provenance)
    }
}
