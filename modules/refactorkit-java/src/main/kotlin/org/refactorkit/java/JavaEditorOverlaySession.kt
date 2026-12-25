package org.refactorkit.java

import org.refactorkit.core.*
import java.nio.file.Path

enum class JavaEditorQueryKind { HOVER, DEFINITION, REFERENCES, DOCUMENT_SYMBOLS, WORKSPACE_SYMBOLS, MUTATION_SELECTION, DIAGNOSTICS, RENAME_TARGET_SELECTION, SIGNATURE_HELP, OPEN_CALL_SIGNATURE_HELP, ORDINARY_LOCAL_REFERENCES, COMPLETION }
data class JavaEditorQueryRequest(val kind: JavaEditorQueryKind, val path: Path, val position: SourcePosition,
                                 val limit: Int, val includeDeclaration: Boolean = true, val query: String = "",
                                 val selectLocalVariable: Boolean = false)
data class JavaEditorNavigationRequest(
    val kind: JavaJdtNavigationKind,
    val location: SourceLocation,
    val direction: String,
    val limit: Int,
)

data class JavaEditorNavigation(
    val projection: JavaJdtNavigationProjection,
    val cache: JdtJavaAnalysisCacheStatus,
)

sealed interface JavaEditorQueryPayload {
    data class Hover(val value: JavaJdtHoverProjection.Available) : JavaEditorQueryPayload
    data class Definition(val value: JavaJdtDefinitionProjection.Available) : JavaEditorQueryPayload
    data class SignatureHelp(val signature: SemanticSignature, val activeParameter: Int?, val provenanceHash: String) : JavaEditorQueryPayload
    data class OpenCallSignatureHelp(val signature: SemanticSignature, val activeParameter: Int, val provenanceHash: String) : JavaEditorQueryPayload
    data class Completion(val items: List<SemanticCompletionItem>, val incomplete: Boolean, val provenanceHash: String) : JavaEditorQueryPayload
    data class References(val value: JavaJdtReferencesProjection.Available) : JavaEditorQueryPayload
    data class Symbols(val values: List<Symbol>, val total: Int, val provenanceHash: String) : JavaEditorQueryPayload
    data class MutationSelection(val value:JavaEditorMutationSelection,val boundContext:JavaBoundContext) : JavaEditorQueryPayload
    data class Diagnostics(val values: List<Diagnostic>, val analyzedSourceCount: Int, val provenanceHash: String,
                           val providerId: String = JdtJavaAnalysisCache.PROVIDER_ID,
                           val backend: String = JdtJavaAnalysisCache.BACKEND) : JavaEditorQueryPayload
}
sealed interface JavaEditorQueryResult {
    data class Available(val context: JavaBoundContext, val overlay: ImmutableEditorOverlay,
                         val adapter: JavaLanguageAdapter, val payload: JavaEditorQueryPayload) : JavaEditorQueryResult
    data class Refused(val code: String, val message: String) : JavaEditorQueryResult
}

sealed interface JavaEditorReadResult<out T> {
    data class Available<T>(val context: JavaBoundContext, val overlay: ImmutableEditorOverlay, val value: T) : JavaEditorReadResult<T>
    data class Refused(val code: String, val message: String) : JavaEditorReadResult<Nothing>
}

/** Bounded application session. No transport owns version state or queries live workspace source text. */
class JavaEditorOverlaySession(private val projectContextReads: JavaProjectContextReadSession) {
    constructor() : this(JavaProjectContextReadSession())

    private data class Observation(val version: Long, val hash: String)
    private val observed = LinkedHashMap<Path, Observation>()
    private var root: Path? = null
    private var signatureBase: JavaSavedContextAnalysis? = null
    private var definitionCapture: DefinitionCapture? = null

    private data class SignatureCapture(val context: JavaProjectContextRequest, val overlayHash: String)
    private var confirmedSignature: SignatureCapture? = null

    /** One detached compiler capture, published only after the closed definition returns under current authority. */
    private data class DefinitionCapture(
        val saved: JavaSavedContextKey,
        val overlayHash: String,
        val analysis: JdtJavaSemanticAnalysisResult,
    ) {
        fun analysisFor(context: JavaBoundContext, overlay: ImmutableEditorOverlay, provider: ProjectSnapshot) =
            analysis.takeIf {
                saved.matches(context.snapshot, context.view.contextHash, context.contextSchemaVersion) &&
                    this.overlayHash == overlay.overlayHash && it.snapshotHash == provider.hash
            }
    }

    /** Forks only an already observed capture. All subsequent staging belongs to the fork. */
    fun forkSignatureRead(
        contextRequest: JavaProjectContextRequest, overlay: ImmutableEditorOverlay, path: Path,
    ): JavaEditorOverlaySession? {
        val capture = confirmedSignature ?: return null
        val base = signatureBase ?: return null
        if (capture.context != contextRequest || capture.overlayHash != overlay.overlayHash ||
            overlay.providerSnapshot.workspace.root != root || overlay.document(path) == null) return null
        val owner = overlay.providerSnapshot.owningJavaBuildSourceRoots(path).singleOrNull() ?: return null
        if (owner.sourceSet.kind != SourceSetKind.MAIN) return null
        val versions = observations(overlay)
        if (versions.any { (file, value) -> observed[file] != value }) return null
        return JavaEditorOverlaySession().also { isolated ->
            isolated.root = root
            isolated.signatureBase = base
            isolated.observed.putAll(versions)
        }
    }

    fun clear() {
        clearEditorHistory()
        projectContextReads.clear()
    }

    private fun clearEditorHistory() {
        observed.clear()
        root = null
        signatureBase = null
        confirmedSignature = null
        definitionCapture = null
    }

    /** Application callback stays inside staging of this exact closed overlay and shared version history. */
    fun <T> read(contextRequest: JavaProjectContextRequest, path: Path, expectedOverlayHash: String,
                 scan: () -> ProjectSnapshot, overlayFactory: (ProjectSnapshot) -> ImmutableEditorOverlay,
                 cancellation: SemanticCancellationToken,
                 query: (JavaBoundContext, ImmutableEditorOverlay, ProjectSnapshot) -> T): JavaEditorReadResult<T> {
        require(expectedOverlayHash.matches(Regex("[a-f0-9]{64}"))) { "Selected overlay hash must be SHA-256" }
        val acquired = JavaBoundContext.acquire(contextRequest, scan, cancellation)
        if (acquired is JavaBoundContextResolution.Refused) return JavaEditorReadResult.Refused(acquired.code, acquired.message)
        val context = (acquired as JavaBoundContextResolution.Available).context
        val overlay = overlayFactory(context.snapshot)
        return try {
            if (root != context.snapshot.workspace.root) clearEditorHistory()
            assertCurrent(overlay)
            if (overlay.document(path) == null) return JavaEditorReadResult.Refused("java.overlay.selectionMissing", "Selected path must be in the closed editor overlay")
            if (overlay.overlayHash != expectedOverlayHash) return JavaEditorReadResult.Refused("java.overlay.hashStale", "Closed editor documents differ from the selected overlay proof")
            acceptTransaction(emptyList(), overlay)
            val provider = AuthoritativeDiagnosticsEvaluation(overlay.providerSnapshot, emptyList()).snapshot
                .copy(semanticAnalysisAuthority = context.authority)
            val result = JavaLanguageAdapter().withDiagnosticsOverlay(provider) { staged ->
                context.authority.requireCurrent()
                val analysis = JdtJavaSemanticAnalyzer().analyze(staged, cancellation).copy(snapshotHash = provider.hash)
                val bound = JavaBoundContext.closedEditorContext(context, provider, analysis)
                query(bound, overlay, staged)
            }
            val drift = context.verifyAfterQuery(scan)
            if (drift != null) JavaEditorReadResult.Refused(drift.code, drift.message)
            else {
                assertCurrent(overlay)
                JavaEditorReadResult.Available(context, overlay, result)
            }
        } catch (failure: JavaContextAuthorityException) { JavaEditorReadResult.Refused(failure.code, failure.message.orEmpty()) }
        catch (_: JdtJavaAnalysisCancelledException) { JavaEditorReadResult.Refused("intelligence.cancelled", "Java editor read was cancelled") }
        catch (_: Exception) { JavaEditorReadResult.Refused("java.overlay.analysisUnavailable", "Closed Java editor analysis could not be completed") }
    }

    internal fun assertCurrent(overlay: ImmutableEditorOverlay) {
        if (root != null && root != overlay.providerSnapshot.workspace.root) throw JavaContextAuthorityException(
            "java.overlay.versionStale", "Editor history belongs to another workspace")
        if (overlay.documents.any { document -> observed[document.path]?.let { previous ->
                document.version < previous.version || document.version == previous.version &&
                    overlay.authority(document.path)?.contentSha256 != previous.hash
            } == true }) throw JavaContextAuthorityException("java.overlay.versionStale", "Editor authority is older than the observed version history")
    }

    internal fun acceptTransaction(previous: List<ImmutableEditorOverlayDocument>, overlay: ImmutableEditorOverlay) {
        assertCurrent(overlay)
        val current = overlay.documents.map { it.path }.toSet()
        if ((observed.keys + current).size > 5_000) throw JavaContextAuthorityException("java.overlay.limitExceeded", "Editor version history exceeds its bounded limit")
        previous.filter { it.path !in current }.forEach { observed.remove(it.path) }
        overlay.documents.forEach { observed[it.path] = Observation(it.version, requireNotNull(overlay.authority(it.path)).contentSha256) }
        root = overlay.providerSnapshot.workspace.root
    }

    fun query(contextRequest: JavaProjectContextRequest, request: JavaEditorQueryRequest,
              scan: () -> ProjectSnapshot, overlayFactory: (ProjectSnapshot) -> ImmutableEditorOverlay,
              cancellation: SemanticCancellationToken = SemanticCancellationToken.NONE): JavaEditorQueryResult =
        query(contextRequest, request, scan, overlayFactory, cancellation, null, null)

    fun query(contextRequest: JavaProjectContextRequest, request: JavaEditorQueryRequest,
              scan: () -> ProjectSnapshot, overlayFactory: (ProjectSnapshot) -> ImmutableEditorOverlay,
              cancellation: SemanticCancellationToken,
              checkOverlay: ((ImmutableEditorOverlay) -> JavaEditorQueryResult.Refused?)?,
              definitionFallback: ((JavaBoundContext, ImmutableEditorOverlay, SourceLocation) -> JavaJdtDefinitionProjection.Available?)?,
              attestReferences: ((JavaBoundContext, ImmutableEditorOverlay, SourceLocation) -> Unit)? = null,
              requiresDefinitionAttestation: (() -> Boolean)? = null,
    ): JavaEditorQueryResult {
        val result = queryCaptured(
            contextRequest, request.path, scan, overlayFactory, cancellation, checkOverlay, request.kind,
            useDefinitionCapture = request.kind == JavaEditorQueryKind.DEFINITION && definitionFallback == null,
        ) { context, overlay, providerSnapshot, staged, cache ->
            val adapter = JavaLanguageAdapter(cache)
            val location = SourceLocation(request.path, SourceRange(request.position, request.position))
            val payload = when (request.kind) {
                JavaEditorQueryKind.COMPLETION -> when (val completion = JavaEditorMemberCompletion.query(
                    staged, request.path, request.position, request.limit, overlay.providerSnapshot.hash,
                    overlay.overlayHash, context.view.contextHash, cancellation,
                )) {
                    is JavaEditorMemberCompletion.Available -> JavaEditorQueryPayload.Completion(
                        completion.items, incomplete = true, provenanceHash = completion.provenanceHash,
                    )
                    is JavaEditorMemberCompletion.Refused -> return@queryCaptured refused(
                        completion.code, completion.message,
                    )
                }
                JavaEditorQueryKind.DIAGNOSTICS -> {
                    val paths = providerSnapshot.files.filter { it.languageId == "java" }.map { it.path }.toSet()
                    val native = JavaNativeCompilerDiagnostics().capture(staged, providerSnapshot.hash, context.authority, cancellation)
                    val remaining = paths - native?.paths.orEmpty()
                    val legacy = if (remaining.isEmpty()) null else if (native == null) cache.get(providerSnapshot, cancellation) else {
                        val subset = staged.copy(files = staged.files.filter { it.languageId != "java" || it.path in remaining })
                        JdtJavaAnalysisCache(analyze = { candidate, token ->
                            context.authority.requireCurrent(token)
                            JdtJavaSemanticAnalyzer().analyze(subset, token).copy(snapshotHash = candidate.hash)
                        }).get(providerSnapshot, cancellation)
                    }
                    if (legacy != null && legacy.analysis.entryPointSources.map { it.path }.toSet() != remaining) return@queryCaptured refused(
                        "java.diagnostics.analysisIncomplete", "Compiler analysis did not cover every captured Java source")
                    val values = (native?.diagnostics.orEmpty() + legacy?.let {
                        adapter.compilerDiagnostics(providerSnapshot, it.analysis)
                    }.orEmpty()).distinct().sortedWith(compareBy<Diagnostic> { ProtocolPath.serialize(requireNotNull(it.location).path) }
                        .thenBy { it.location!!.range.start }.thenBy { it.code }.thenBy { it.message })
                    val bytes = values.sumOf { it.message.toByteArray(Charsets.UTF_8).size.toLong() +
                        ProtocolPath.serialize(requireNotNull(it.location).path).toByteArray(Charsets.UTF_8).size }
                    if (values.size > request.limit || bytes > ProtocolLimits.MAX_PREVIEW_DIAGNOSTIC_BYTES ||
                        values.any { it.message.length > ProtocolLimits.MAX_DIAGNOSTIC_MESSAGE_CHARS }) return@queryCaptured refused(
                        "java.diagnostics.limitExceeded", "Complete compiler errors exceed the requested diagnostic count or message budget")
                    if (cancellation.isCancellationRequested()) throw JdtJavaAnalysisCancelledException()
                    val provenance = if (native == null) requireNotNull(legacy).provenanceHash else java.security.MessageDigest.getInstance("SHA-256")
                        .digest("${providerSnapshot.hash}\n${native.provenanceHash}\n${legacy?.provenanceHash.orEmpty()}".toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }
                    JavaEditorQueryPayload.Diagnostics(values, paths.size, provenance,
                        if (native == null) JdtJavaAnalysisCache.PROVIDER_ID else if (legacy == null) "java-sdk-compiler-diagnostics-v1" else "java-sdk-and-jdt-compiler-diagnostics-v1",
                        if (native == null) JdtJavaAnalysisCache.BACKEND else native.backend + if (legacy == null) "" else "+${JdtJavaAnalysisCache.BACKEND}")
                }
                JavaEditorQueryKind.RENAME_TARGET_SELECTION ->
                    selectRenameTarget(context, overlay, providerSnapshot, staged, request, cancellation)
                JavaEditorQueryKind.MUTATION_SELECTION -> if (request.selectLocalVariable) {
                    val selection = JavaEditorLocalRename.select(staged, providerSnapshot.hash, context.view.contextHash, request.path, request.position)
                    JavaEditorQueryPayload.MutationSelection(JavaEditorMutationSelection.create(overlay, selection), context)
                } else {
                    val bound=JavaBoundContext.closedEditorContext(context,providerSnapshot,cache.get(providerSnapshot,cancellation).analysis)
                    val selection=JavaMutationSelectionService.select(bound,request.path,request.position)
                    JavaEditorQueryPayload.MutationSelection(JavaEditorMutationSelection.create(overlay,selection),bound)
                }
                JavaEditorQueryKind.SIGNATURE_HELP, JavaEditorQueryKind.OPEN_CALL_SIGNATURE_HELP -> JavaEditorSignatureHelp.query(
                    staged, providerSnapshot.hash, context.view.contextHash, request.path, request.position, cancellation,
                    request.kind == JavaEditorQueryKind.OPEN_CALL_SIGNATURE_HELP,
                )
                JavaEditorQueryKind.HOVER -> when (val value = adapter.semanticHover(providerSnapshot, location, cancellation)) {
                    is JavaJdtHoverProjection.Available -> JavaEditorQueryPayload.Hover(value)
                    is JavaJdtHoverProjection.Refused -> return@queryCaptured refused(value.diagnostic.code ?: "java.overlay.unavailable", value.diagnostic.message)
                }
                JavaEditorQueryKind.DEFINITION -> {
                    if (requiresDefinitionAttestation?.invoke() == true) {
                        val proven = definitionFallback?.invoke(context, overlay, location)
                            ?: return@queryCaptured refused(
                                "java.overlay.jvmStaticDefinitionUnavailable", "The mixed capture does not prove the Java definition target",
                            )
                        return@queryCaptured JavaEditorQueryResult.Available(
                            context, overlay, adapter, JavaEditorQueryPayload.Definition(proven),
                        )
                    }
                    val primary = adapter.semanticDefinition(providerSnapshot, location, cancellation)
                    val needsFallback = when (primary) {
                        is JavaJdtDefinitionProjection.Available -> primary.location == null
                        is JavaJdtDefinitionProjection.Refused -> primary.diagnostic.code == "java.definitionKotlinSourceUnqualified"
                    }
                    val fallback = if (needsFallback) definitionFallback?.invoke(context, overlay, location) else null
                    when (val value = fallback ?: primary) {
                        is JavaJdtDefinitionProjection.Available -> JavaEditorQueryPayload.Definition(value)
                        is JavaJdtDefinitionProjection.Refused -> return@queryCaptured refused(
                            value.diagnostic.code ?: "java.overlay.unavailable", value.diagnostic.message)
                    }
                }
                JavaEditorQueryKind.REFERENCES, JavaEditorQueryKind.ORDINARY_LOCAL_REFERENCES -> when (val value =
                    if (request.kind == JavaEditorQueryKind.ORDINARY_LOCAL_REFERENCES)
                        adapter.semanticOrdinaryLocalReferences(providerSnapshot, staged, location, request.includeDeclaration, request.limit, cancellation)
                    else adapter.semanticReferences(providerSnapshot, location, request.includeDeclaration, request.limit, cancellation)) {
                    is JavaJdtReferencesProjection.Available -> {
                        attestReferences?.invoke(context, overlay, location)
                        JavaEditorQueryPayload.References(value)
                    }
                    is JavaJdtReferencesProjection.Refused -> return@queryCaptured refused(value.diagnostic.code ?: "java.overlay.unavailable", value.diagnostic.message)
                }
                JavaEditorQueryKind.DOCUMENT_SYMBOLS, JavaEditorQueryKind.WORKSPACE_SYMBOLS -> {
                    val value = adapter.semanticDefinition(providerSnapshot, location, cancellation)
                    if (value is JavaJdtDefinitionProjection.Refused) return@queryCaptured refused(value.diagnostic.code ?: "java.overlay.unavailable", value.diagnostic.message)
                    value as JavaJdtDefinitionProjection.Available
                    val symbols = value.symbols.filter { symbol ->
                        (request.kind == JavaEditorQueryKind.WORKSPACE_SYMBOLS || symbol.location.path == request.path) &&
                            (request.query.isEmpty() || symbol.name.contains(request.query, true) || symbol.id.value.contains(request.query, true))
                    }.sortedWith(compareBy<Symbol> { ProtocolPath.serialize(it.location.path) }.thenBy { it.location.range.start.line }
                        .thenBy { it.location.range.start.character }.thenBy { it.id.value })
                    JavaEditorQueryPayload.Symbols(symbols.take(request.limit), symbols.size, value.provenanceHash)
                }
            }
            JavaEditorQueryResult.Available(context, overlay, adapter, payload)
        }
        return when (result) {
            is JavaEditorReadResult.Available -> result.value
            is JavaEditorReadResult.Refused -> refused(result.code, result.message)
        }
    }

    /** Computes navigation before the saved snapshot and captured documents are rechecked. */
    fun queryNavigation(
        contextRequest: JavaProjectContextRequest,
        request: JavaEditorNavigationRequest,
        scan: () -> ProjectSnapshot,
        overlayFactory: (ProjectSnapshot) -> ImmutableEditorOverlay,
        cancellation: SemanticCancellationToken,
        checkOverlay: ((ImmutableEditorOverlay) -> JavaEditorQueryResult.Refused?)?,
    ): JavaEditorReadResult<JavaEditorNavigation> =
        queryCaptured(contextRequest, request.location.path, scan, overlayFactory, cancellation, checkOverlay, null) { _, _, providerSnapshot, _, cache ->
            val adapter = JavaLanguageAdapter(cache)
            val projection = adapter.semanticEditorNavigation(
                providerSnapshot, request.kind, request.location, request.direction, request.limit, cancellation,
            )
            JavaEditorNavigation(projection, adapter.semanticCacheStatus())
        }

    private fun <T> queryCaptured(
        contextRequest: JavaProjectContextRequest,
        path: Path,
        scan: () -> ProjectSnapshot,
        overlayFactory: (ProjectSnapshot) -> ImmutableEditorOverlay,
        cancellation: SemanticCancellationToken,
        checkOverlay: ((ImmutableEditorOverlay) -> JavaEditorQueryResult.Refused?)?,
        kind: JavaEditorQueryKind?,
        useDefinitionCapture: Boolean = false,
        execute: (JavaBoundContext, ImmutableEditorOverlay, ProjectSnapshot, ProjectSnapshot, JdtJavaAnalysisCache) -> T,
    ): JavaEditorReadResult<T> {
        val signatureHelp = kind in setOf(JavaEditorQueryKind.SIGNATURE_HELP, JavaEditorQueryKind.OPEN_CALL_SIGNATURE_HELP)
        val priorDefinition = definitionCapture.takeIf { useDefinitionCapture }
        val savedAnalysis = when {
            signatureHelp -> signatureBase
            useDefinitionCapture -> projectContextReads.retainedAnalysis
            else -> null
        }
        val available = JavaBoundContext.acquire(contextRequest, scan, cancellation, savedAnalysis)
        if (available is JavaBoundContextResolution.Refused) {
            if (signatureHelp) {
                signatureBase = null
                confirmedSignature = null
            }
            if (useDefinitionCapture) definitionCapture = null
            return JavaEditorReadResult.Refused(available.code, available.message)
        }
        val context = (available as JavaBoundContextResolution.Available).context
        val overlay = overlayFactory(context.snapshot)
        if (overlay.document(path) == null) return JavaEditorReadResult.Refused("java.overlay.selectionMissing", "Query path must be present in the closed overlay")
        checkOverlay?.invoke(overlay)?.let { return JavaEditorReadResult.Refused(it.code, it.message) }
        if (kind == JavaEditorQueryKind.DIAGNOSTICS) diagnosticsContextRefusal(context, overlay)?.let {
            return JavaEditorReadResult.Refused(it.code, it.message)
        }
        val selectedRoot = context.snapshot.workspace.root
        if (root != selectedRoot) clearEditorHistory()
        root = selectedRoot
        val current = observations(overlay)
        if (current.any { (path, version) -> observed[path]?.let { previous ->
                version.version < previous.version || version.version == previous.version && version.hash != previous.hash
            } == true }) return JavaEditorReadResult.Refused("java.overlay.versionStale", "Editor document version or content identity is obsolete")
        if ((observed.keys + current.keys).size > 5_000) return JavaEditorReadResult.Refused("java.overlay.limitExceeded", "Editor version history exceeds the bounded project limit")
        observed.putAll(current)
        if (signatureHelp) signatureBase = JavaSavedContextAnalysis.capture(context.view, context.contextSchemaVersion)
        return try {
            val providerSnapshot = AuthoritativeDiagnosticsEvaluation(overlay.providerSnapshot, emptyList()).snapshot
                .copy(semanticAnalysisAuthority = context.authority)
            var analyzedDefinition: JdtJavaSemanticAnalysisResult? = null
            val result = JavaLanguageAdapter().withDiagnosticsOverlay(providerSnapshot) { staged ->
                val cache = JdtJavaAnalysisCache(analyze = { candidate, token ->
                    require(candidate.hash == providerSnapshot.hash)
                    val analysis = priorDefinition?.analysisFor(context, overlay, providerSnapshot) ?: run {
                        JdtJavaSemanticAnalyzer().analyze(staged, token).copy(snapshotHash = candidate.hash)
                    }
                    if (useDefinitionCapture) analyzedDefinition = analysis
                    analysis
                })
                execute(context, overlay, providerSnapshot, staged, cache)
            }
            val drift = context.verifyAfterQuery(scan, cancellation)
            if (drift != null) return JavaEditorReadResult.Refused(drift.code, drift.message)
            if (current.any { (path, value) -> observed[path] != value })
                return JavaEditorReadResult.Refused("java.overlay.versionStale", "Editor version changed during the query")
            if (signatureHelp) confirmedSignature = confirmSignatureCapture(contextRequest, context, overlay)
            if (useDefinitionCapture && result is JavaEditorQueryResult.Available) {
                val saved = projectContextReads.retain(context.view, context.contextSchemaVersion)
                val analysis = analyzedDefinition
                definitionCapture = if (saved != null && analysis != null &&
                    overlay.totalUtf8Bytes <= ProtocolLimits.MAX_EDITOR_OVERLAY_BYTES) {
                    DefinitionCapture(saved, overlay.overlayHash, analysis)
                } else null
            }
            JavaEditorReadResult.Available(context, overlay, result)
        } catch (failure: JavaContextAuthorityException) { JavaEditorReadResult.Refused(failure.code, failure.message.orEmpty()) }
        catch (_: JdtJavaAnalysisCancelledException) { JavaEditorReadResult.Refused("intelligence.cancelled", "Java editor query was cancelled") }
        catch (_: Exception) { JavaEditorReadResult.Refused("java.overlay.analysisUnavailable", "Closed Java editor analysis could not be completed") }
    }
    companion object {
        fun admitMutationSourceAuthority(mode: String?) {
            if (mode != null && mode != "saved-snapshot") throw JavaContextAuthorityException(
                "java.context.dirtyMutationUnsupported", "Java editor mutations require a qualified editor-mediated apply contract")
        }
    }
    private fun observations(overlay: ImmutableEditorOverlay): Map<Path, Observation> =
        overlay.documents.associate { document ->
            document.path to Observation(document.version, requireNotNull(overlay.authority(document.path)).contentSha256)
        }

    private fun confirmSignatureCapture(
        request: JavaProjectContextRequest, context: JavaBoundContext, overlay: ImmutableEditorOverlay,
    ): SignatureCapture? {
        val sdk = context.view.sdk.singleOrNull() ?: return null
        if (sdk.release != 21 || sdk.platformRelease != 21 || sdk.currentSystemModulesSha256 == null) return null
        val providers = context.view.buildModels.map { it.providerId }
        if (providers.isEmpty() || providers.any { it !in setOf("maven-effective-v1", "gradle-effective-v1") }) return null
        return SignatureCapture(request, overlay.overlayHash)
    }

    private fun selectRenameTarget(
        context: JavaBoundContext, overlay: ImmutableEditorOverlay, provider: ProjectSnapshot,
        staged: ProjectSnapshot, request: JavaEditorQueryRequest, cancellation: SemanticCancellationToken,
    ): JavaEditorQueryPayload.MutationSelection {
        var local: JavaMutationSelection? = null
        var observed = false
        val analysis = JdtJavaSemanticAnalyzer().analyzeWithBoundUnit(staged, cancellation, emptyList()) { file, unit ->
            if (file.path != request.path) return@analyzeWithBoundUnit
            if (JavaGeneratedSourcePolicy.reason(file) != null)
                throw JavaContextAuthorityException("java.selection.generatedSource", "Generated declarations cannot be mutation targets")
            observed = true
            local = JavaEditorLocalRename.selectFromBoundUnit(
                unit, file.content, provider.hash, context.view.contextHash, request.path, request.position,
            )
        }
        if (!observed) throw JavaContextAuthorityException("java.selection.notBound", "The captured Java unit was not analyzed")
        local?.let { return JavaEditorQueryPayload.MutationSelection(JavaEditorMutationSelection.create(overlay, it), context) }

        val bound = JavaBoundContext.closedEditorContext(context, provider, analysis.copy(snapshotHash = provider.hash))
        val selection = JavaMutationSelectionService.select(bound, request.path, request.position)
        if (selection.symbolKind !in renameTargetKinds)
            throw JavaContextAuthorityException("java.selection.operationIncompatible", "The selected symbol is outside editor rename scope")
        return JavaEditorQueryPayload.MutationSelection(JavaEditorMutationSelection.create(overlay, selection), bound)
    }

    private val renameTargetKinds = setOf(
        Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.ENUM, Symbol.Kind.RECORD, Symbol.Kind.ANNOTATION,
        Symbol.Kind.METHOD, Symbol.Kind.FIELD, Symbol.Kind.RECORD_COMPONENT,
    )

    private fun diagnosticsContextRefusal(context: JavaBoundContext, overlay: ImmutableEditorOverlay): JavaEditorQueryResult.Refused? {
        for (file in overlay.providerSnapshot.files.filter { it.languageId == "java" }) {
            val owner = context.snapshot.owningJavaBuildSourceRoots(file.path).singleOrNull()
                ?: return refused("java.diagnostics.sourceSetUnavailable", "Every captured Java source needs one authoritative source-set owner")
            val sourceSet = owner.sourceSet
            if (owner.modelStatus != BuildModelStatus.AVAILABLE || sourceSet.attributes["java.classpath.status"] == "unavailable") return refused(
                "java.context.classpathUnavailable", "Compiler diagnostics require the complete effective compile classpath")
            if (sourceSet.compilerOptionsAvailability != BuildFactAvailability.COMPLETE) return refused(
                sourceSet.compilerOptionsRefusalCode ?: "java.context.compilerOptionsUnavailable", "Compiler diagnostics require complete effective compiler options")
            if (sourceSet.sourceRootEvidence.map { it.path }.toSet() != sourceSet.sourceRoots.toSet() ||
                sourceSet.sourceRootEvidence.any { it.availability != BuildFactAvailability.COMPLETE }) return refused(
                "java.context.sourceRootProvenanceIncomplete", "Compiler diagnostics require complete captured source-root provenance")
        }
        return null
    }
    private fun refused(code: String, message: String) = JavaEditorQueryResult.Refused(code, message)
}
