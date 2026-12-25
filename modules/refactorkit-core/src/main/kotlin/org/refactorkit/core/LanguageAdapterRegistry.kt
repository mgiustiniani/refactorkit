package org.refactorkit.core

import java.nio.file.Path
import java.util.Collections

/** Language-neutral evidence vocabulary for adapter capability negotiation. */
enum class SemanticEvidenceKind {
    COMPILER,
    LANGUAGE_SERVER,
    NATIVE_AST,
    STRUCTURAL_PARSE,
    LEXICAL,
    NONE,
}

enum class CapabilityStability {
    STABLE,
    EXPERIMENTAL,
    STRUCTURAL,
    REFUSED,
    NOT_APPLICABLE,
}

enum class MutationAuthority {
    MANAGED_STABLE,
    PROPOSAL_ONLY,
    NONE,
    /** A preview can proceed, with writes subject to the operation's captured apply gate. */
    MANAGED_CONDITIONAL,
}

enum class DiagnosticSnapshotMode {
    SAVED_DISK,
    IMMUTABLE_EDITOR_OVERLAY,
}

enum class DiagnosticRangeCapability {
    EXACT_UTF16_OR_EXPLICIT_PARTIAL,
}

enum class AdapterExecutionMode {
    IN_PROCESS,
    EXTERNAL_PROCESS,
}

data class LanguageAdapterResourceLimits(
    val requestTimeoutMillis: Long? = null,
    val maxInputBytes: Long? = null,
    val maxOutputBytes: Long? = null,
    val maxProcesses: Int? = null,
) {
    init {
        require(requestTimeoutMillis == null || requestTimeoutMillis in 1..300_000)
        require(maxInputBytes == null || maxInputBytes in 1..4L * 1024L * 1024L * 1024L)
        require(maxOutputBytes == null || maxOutputBytes in 1..4L * 1024L * 1024L * 1024L)
        require(maxProcesses == null || maxProcesses in 1..64)
    }
}

data class LanguageAdapterRuntime(
    val executionMode: AdapterExecutionMode = AdapterExecutionMode.IN_PROCESS,
    val supportsTimeout: Boolean = false,
    val supportsCancellation: Boolean = false,
    val usesWorkspaceOverlay: Boolean = false,
    val recordsProcessProvenance: Boolean = false,
    val limits: LanguageAdapterResourceLimits = LanguageAdapterResourceLimits(),
) {
    init {
        require(executionMode == AdapterExecutionMode.EXTERNAL_PROCESS || !recordsProcessProvenance) {
            "in-process adapters cannot claim process provenance"
        }
        require(!usesWorkspaceOverlay || executionMode == AdapterExecutionMode.EXTERNAL_PROCESS) {
            "workspace overlays are an external-process boundary"
        }
        require(!supportsTimeout || limits.requestTimeoutMillis != null) {
            "timeout support requires a declared request timeout"
        }
    }
}

data class LanguageCapability(
    val operation: String,
    val stability: CapabilityStability,
    val evidence: SemanticEvidenceKind,
    val mutationAuthority: MutationAuthority = MutationAuthority.NONE,
    val backend: String? = null,
    val runtime: LanguageAdapterRuntime? = null,
    val extensions: Set<String>? = null,
    val diagnosticSnapshotModes: Set<DiagnosticSnapshotMode>? = null,
    val diagnosticRangeCapability: DiagnosticRangeCapability? = null,
) {
    init {
        require(operation.isNotBlank()) { "language capability operation must not be blank" }
        require(backend == null || backend.isNotBlank()) { "capability backend must not be blank" }
        require(extensions == null || extensions.isNotEmpty() && extensions.all { EXTENSION.matches(it) }) {
            "capability extensions must be lowercase and omit the dot"
        }
        require(mutationAuthority != MutationAuthority.MANAGED_STABLE || stability == CapabilityStability.STABLE) {
            "managed stable authority requires STABLE capability"
        }
        require(mutationAuthority != MutationAuthority.MANAGED_CONDITIONAL || stability == CapabilityStability.EXPERIMENTAL) {
            "conditional managed authority requires EXPERIMENTAL capability"
        }
        require(!mutationAuthority.requiresManagedEvidence() || evidence !in setOf(
            SemanticEvidenceKind.LEXICAL,
            SemanticEvidenceKind.NONE,
        )) {
            if (mutationAuthority == MutationAuthority.MANAGED_STABLE) "lexical/no evidence cannot receive managed stable authority"
            else "lexical/no evidence cannot receive conditional managed authority"
        }
        require(diagnosticSnapshotModes == null || operation == "diagnostics" && diagnosticSnapshotModes.isNotEmpty()) {
            "diagnostic snapshot modes apply only to diagnostics capabilities"
        }
        require(diagnosticRangeCapability == null || operation == "diagnostics") {
            "diagnostic range capability applies only to diagnostics operations"
        }
    }

    companion object {
        private val EXTENSION = Regex("[a-z0-9][a-z0-9+_-]{0,15}")
    }
}

private fun MutationAuthority.requiresManagedEvidence(): Boolean =
    this == MutationAuthority.MANAGED_STABLE || this == MutationAuthority.MANAGED_CONDITIONAL

data class LanguageAdapterDescriptor(
    val languageId: String,
    val extensions: Set<String>,
    val backend: String,
    val capabilities: List<LanguageCapability>,
    val runtime: LanguageAdapterRuntime = LanguageAdapterRuntime(),
) {
    init {
        require(LANGUAGE_ID.matches(languageId)) { "language ID must be canonical lowercase kebab-case" }
        require(backend.isNotBlank()) { "language adapter backend must not be blank" }
        require(extensions.isNotEmpty()) { "language adapter must declare at least one extension" }
        require(extensions.all { EXTENSION.matches(it) }) { "extensions must be lowercase and omit the dot" }
        require(capabilities.map(LanguageCapability::operation).distinct().size == capabilities.size) {
            "language capability operations must be unique"
        }
    }

    companion object {
        private val LANGUAGE_ID = Regex("[a-z][a-z0-9-]{0,63}")
        private val EXTENSION = Regex("[a-z0-9][a-z0-9+_-]{0,15}")
    }
}

data class RegisteredLanguageAdapter(
    val descriptor: LanguageAdapterDescriptor,
    val adapter: LanguageAdapter,
) {
    init {
        require(adapter.languageId() == descriptor.languageId) {
            "adapter language ID does not match its descriptor"
        }
    }
}

/** Detach declarations from caller-owned collections before they become authority. */
private fun RegisteredLanguageAdapter.snapshotDeclaration(): RegisteredLanguageAdapter {
    val capabilities = descriptor.capabilities.map { capability ->
        if (capability.extensions == null && capability.diagnosticSnapshotModes == null) capability
        else capability.copy(
            extensions = capability.extensions?.let(::immutableSet),
            diagnosticSnapshotModes = capability.diagnosticSnapshotModes?.let(::immutableSet),
        )
    }
    val snapshot = descriptor.copy(
        extensions = immutableSet(descriptor.extensions),
        capabilities = Collections.unmodifiableList(capabilities),
    )
    return RegisteredLanguageAdapter(snapshot, adapter)
}

private fun <T> immutableSet(values: Set<T>): Set<T> =
    Collections.unmodifiableSet(LinkedHashSet(values))

/** Snapshot-scoped symbol queries implemented only by adapters that own these reads. */
interface SnapshotSymbolQueries {
    fun searchSymbols(project: ProjectSnapshot, query: String): List<Symbol>
    fun findSymbol(project: ProjectSnapshot, symbolId: SymbolId): Symbol?
    fun findReferences(project: ProjectSnapshot, symbolId: SymbolId): List<Reference>
}

/** A single typed read whose result retains the provider's source evidence. */
class SnapshotReadCapability<Adapter : LanguageAdapter, Input, Output>(
    val operation: String,
    val evidence: SemanticEvidenceKind,
    private val adapterType: Class<Adapter>,
    private val query: (Adapter, Input) -> Output,
) {
    init {
        require(operation.isNotBlank() && evidence != SemanticEvidenceKind.NONE)
    }

    internal fun bind(adapter: LanguageAdapter): ((Input) -> Output)? {
        if (!adapterType.isInstance(adapter)) return null
        val matched = adapterType.cast(adapter)
        return { input -> query(matched, input) }
    }
}

private fun LanguageCapability.admitsRead(): Boolean =
    stability != CapabilityStability.REFUSED && stability != CapabilityStability.NOT_APPLICABLE &&
        evidence != SemanticEvidenceKind.NONE

/** Restricts an operation-specific lookup to the capability that admitted it. */
private class ScopedSnapshotSymbolQueries(
    private val delegate: SnapshotSymbolQueries,
    private val operation: String,
) : SnapshotSymbolQueries {
    override fun searchSymbols(project: ProjectSnapshot, query: String): List<Symbol> {
        requireOperation("snapshotSymbolSearch")
        return delegate.searchSymbols(project, query)
    }

    override fun findSymbol(project: ProjectSnapshot, symbolId: SymbolId): Symbol? {
        requireOperation("definition")
        return delegate.findSymbol(project, symbolId)
    }

    override fun findReferences(project: ProjectSnapshot, symbolId: SymbolId): List<Reference> {
        requireOperation("references")
        return delegate.findReferences(project, symbolId)
    }

    private fun requireOperation(requested: String) {
        if (operation != requested) throw UnsupportedOperationException(
            "Symbol provider admitted for '$operation' cannot perform '$requested'",
        )
    }
}

/** A snapshot-scoped query cannot use the current provider session. */
class SnapshotQueryAuthorityException(
    val refusalCode: String,
    message: String,
) : IllegalStateException(message)

/** Cursor resolution in the exact snapshot owned by the caller. */
interface SnapshotPositionQueries {
    fun resolveSymbol(project: ProjectSnapshot, location: SourceLocation): SymbolResolution
}

/** A compiler-bound symbol and the selected name range in the querying document. */
data class CompilerBoundPosition(val symbol: Symbol, val selected: SourceLocation)

/** Optional strict cursor selection; unlike the legacy position query, it has no lexical fallback. */
interface SnapshotCompilerPositionQueries {
    fun resolveCompilerPosition(project: ProjectSnapshot, location: SourceLocation): CompilerBoundPosition?
}

/** References to an already selected compiler-bound symbol; null means evidence is unavailable. */
interface SnapshotCompilerReferencesQueries {
    fun findCompilerReferences(project: ProjectSnapshot, symbol: Symbol, includeDeclaration: Boolean): List<Reference>?
}

sealed interface LanguageRoute {
    data class Resolved(val registration: RegisteredLanguageAdapter) : LanguageRoute
    data class Refused(val diagnostic: Diagnostic) : LanguageRoute
}

/**
 * Deterministic mixed-language router. Language IDs are authoritative for scanned
 * files; extensions are used only when routing a path without a SourceFile.
 */
class LanguageAdapterRegistry(registrations: Collection<RegisteredLanguageAdapter>) {
    private val byLanguage: Map<String, RegisteredLanguageAdapter>
    private val byExtension: Map<String, RegisteredLanguageAdapter>

    init {
        require(registrations.size <= MAX_ADAPTERS) { "language adapter registry exceeds bounded size" }
        val snapshot = registrations.map(RegisteredLanguageAdapter::snapshotDeclaration)
        val languages = snapshot.groupBy { it.descriptor.languageId }
        require(languages.none { it.value.size > 1 }) { "language adapter IDs must be unique" }
        val extensions = snapshot.flatMap { registration ->
            registration.descriptor.extensions.map { it to registration }
        }.groupBy(Pair<String, RegisteredLanguageAdapter>::first)
        require(extensions.none { it.value.size > 1 }) { "language extension ownership must be unambiguous" }
        byLanguage = snapshot.associateBy { it.descriptor.languageId }.toSortedMap()
        byExtension = extensions.mapValues { it.value.single().second }.toSortedMap()
    }

    fun descriptors(): List<LanguageAdapterDescriptor> = byLanguage.values.map(RegisteredLanguageAdapter::descriptor)

    fun withAdapters(additional: Collection<RegisteredLanguageAdapter>): LanguageAdapterRegistry =
        LanguageAdapterRegistry(byLanguage.values + additional)

    /** Binds one declared read without fabricating a workspace index or discarding native evidence. */
    fun <Adapter : LanguageAdapter, Input, Output> scopedSnapshotRead(
        languageId: String,
        capability: SnapshotReadCapability<Adapter, Input, Output>,
    ): ((Input) -> Output)? {
        val registration = byLanguage[languageId] ?: return null
        val declaration = registration.descriptor.capabilities.singleOrNull { it.operation == capability.operation } ?: return null
        if (!declaration.admitsRead() || declaration.mutationAuthority != MutationAuthority.NONE ||
            declaration.evidence != capability.evidence
        ) return null
        return capability.bind(registration.adapter)
    }

    /** Returns a borrowed, operation-scoped typed provider only when declarations agree. */
    fun scopedSemanticQueryProvider(languageId: String, kind: SemanticQueryKind): ProvenancedSemanticQueryProvider? {
        val registration = byLanguage[languageId] ?: return null
        val operation = kind.adapterOperation()
        val declaration = registration.descriptor.capabilities.singleOrNull { it.operation == operation } ?: return null
        if (!declaration.admitsRead()) return null
        val provider = registration.adapter as? SemanticQueryProvider ?: return null
        if (provider.languageId != languageId || provider.providerId.isBlank()) return null
        val capability = provider.capabilities().singleOrNull { it.kind == kind } ?: return null
        if (capability.evidence != declaration.evidence) return null
        return ScopedSemanticQueryProvider(provider, capability, declaration.backend ?: registration.descriptor.backend)
    }

    fun symbolQueries(languageId: String): SnapshotSymbolQueries? =
        byLanguage[languageId]?.adapter as? SnapshotSymbolQueries

    fun symbolQueries(languageId: String, operation: String): SnapshotSymbolQueries? =
        if (operation in setOf("definition", "references", "snapshotSymbolSearch"))
            admittedRead(languageId, operation)?.adapter as? SnapshotSymbolQueries
        else null

    /** Restrict calls through this view to the operation admitted by the registry. */
    fun scopedSymbolQueries(languageId: String, operation: String): SnapshotSymbolQueries? {
        val provider = symbolQueries(languageId, operation) ?: return null
        return ScopedSnapshotSymbolQueries(provider, operation)
    }

    fun definitionLookup(languageId: String): SnapshotDefinitionLookup? =
        admittedRead(languageId, "definition")?.adapter as? SnapshotDefinitionLookup

    fun snapshotIndex(languageId: String, snapshot: ProjectSnapshot): SymbolIndex? =
        admittedRead(languageId, "snapshotSymbols")?.adapter?.buildSymbols(snapshot)

    fun positionQueries(languageId: String): SnapshotPositionQueries? =
        positionQueries(languageId, "definition")

    fun positionQueries(languageId: String, operation: String): SnapshotPositionQueries? =
        if (operation in setOf("definition", "references"))
            admittedRead(languageId, operation)?.adapter as? SnapshotPositionQueries
        else null

    fun compilerPositionQueries(languageId: String, operation: String): SnapshotCompilerPositionQueries? {
        if (operation !in setOf("definition", "references")) return null
        val registration = admittedRead(languageId, operation) ?: return null
        val capability = registration.descriptor.capabilities.single { it.operation == operation }
        return if (capability.evidence == SemanticEvidenceKind.COMPILER)
            registration.adapter as? SnapshotCompilerPositionQueries else null
    }

    fun compilerReferencesQueries(languageId: String): SnapshotCompilerReferencesQueries? {
        val registration = admittedRead(languageId, "references") ?: return null
        val capability = registration.descriptor.capabilities.single { it.operation == "references" }
        return if (capability.evidence == SemanticEvidenceKind.COMPILER)
            registration.adapter as? SnapshotCompilerReferencesQueries else null
    }

    private fun admittedRead(languageId: String, operation: String): RegisteredLanguageAdapter? {
        if (operation !in setOf("definition", "references", "snapshotSymbols", "snapshotSymbolSearch")) return null
        val registration = byLanguage[languageId] ?: return null
        val capability = registration.descriptor.capabilities.singleOrNull { it.operation == operation } ?: return null
        if (!capability.admitsRead()) return null
        return registration
    }

    fun route(file: SourceFile): LanguageRoute = route(file.languageId)

    fun route(languageId: String): LanguageRoute = byLanguage[languageId]
        ?.let(LanguageRoute::Resolved)
        ?: refused("language.unsupported", "No adapter is registered for language '$languageId'")

    fun route(path: Path): LanguageRoute {
        val extension = path.fileName?.toString()?.substringAfterLast('.', missingDelimiterValue = "")?.lowercase().orEmpty()
        return byExtension[extension]?.let(LanguageRoute::Resolved)
            ?: refused("language.unsupported", "No adapter is registered for extension '${extension.ifBlank { "<none>" }}'")
    }

    fun route(request: RefactoringRequest): LanguageRoute {
        request.arguments["languageId"]?.let { requested ->
            return byLanguage[requested]?.let(LanguageRoute::Resolved)
                ?: refused("language.unsupported", "No adapter is registered for language '$requested'")
        }
        request.selection?.location?.path?.let { selectedPath ->
            request.snapshot.files.singleOrNull { it.path == selectedPath }?.let { return route(it) }
            return route(selectedPath)
        }
        request.symbolId?.let { symbolId ->
            val owners = byLanguage.values.filter { registration ->
                registration.adapter.buildSymbols(request.snapshot).symbols.any { it.id == symbolId }
            }
            return when (owners.size) {
                1 -> LanguageRoute.Resolved(owners.single())
                0 -> refused("language.symbolUnresolved", "No registered adapter owns symbol '${symbolId.value}'")
                else -> refused("language.symbolAmbiguous", "Multiple language adapters own symbol '${symbolId.value}'")
            }
        }
        return refused("language.routeMissing", "Refactoring request has no language, selection, or symbol routing evidence")
    }

    fun buildSymbols(snapshot: ProjectSnapshot): SymbolIndex = SymbolIndex(
        byLanguage.values.flatMap { it.adapter.buildSymbols(snapshot).symbols }
            .distinctBy { Triple(it.languageId, it.id, it.location) }
            .sortedWith(compareBy({ it.languageId }, { it.id.value }, { it.location.path.toString() })),
    )

    fun diagnostics(snapshot: ProjectSnapshot): List<Diagnostic> = byLanguage.values
        .flatMap { it.adapter.diagnostics(snapshot) }
        .sortedWith(compareBy({ it.location?.path?.toString().orEmpty() }, { it.code.orEmpty() }, { it.message }))

    fun applyRefactoring(request: RefactoringRequest): RefactoringPlan =
        applyRoutedRefactoring(route(request), request)

    /** Use the caller's explicit language without adding routing fields to operation arguments. */
    fun applyRefactoring(languageId: String, request: RefactoringRequest): RefactoringPlan =
        applyRoutedRefactoring(route(languageId), request)

    /**
     * Checks a preview prepared by an operation-specific language service against the same
     * capability and evidence as ordinary dispatch. It does not invoke the planner again.
     */
    fun admitPreparedRefactoring(
        languageId: String,
        request: RefactoringRequest,
        preview: RefactoringPlan,
    ): RefactoringPlan = previewRefactoring(languageId, request) { preview }

    /**
     * Selects the capability before invoking an operation-specific planner with typed inputs.
     * The preview then passes the same identity and evidence checks as adapter dispatch.
     */
    fun previewRefactoring(
        languageId: String,
        request: RefactoringRequest,
        prepare: () -> RefactoringPlan,
    ): RefactoringPlan = applyRoutedRefactoring(route(languageId), request, prepare)

    /**
     * Keeps a lease-free lexical preview for review after normal capability and plan identity validation.
     * The preview retains lexical evidence, which the Patch Engine refuses for managed Apply.
     */
    fun previewRefactoringWithLexicalReview(languageId: String, request: RefactoringRequest): RefactoringPlan =
        applyRoutedRefactoring(route(languageId), request, allowLexicalReview = true)

    private fun applyRoutedRefactoring(
        route: LanguageRoute,
        request: RefactoringRequest,
        prepare: (() -> RefactoringPlan)? = null,
        allowLexicalReview: Boolean = false,
    ): RefactoringPlan = when (route) {
        is LanguageRoute.Resolved -> {
            val capability = route.registration.descriptor.capabilities.singleOrNull { it.operation == request.operation }
            if (capability == null || capability.stability in setOf(
                    CapabilityStability.REFUSED,
                    CapabilityStability.NOT_APPLICABLE,
                )) refusedPlan(request, "language.operationUnsupported", "Operation '${request.operation}' is not available for ${route.registration.descriptor.languageId}")
            else if (capability.mutationAuthority == MutationAuthority.NONE) {
                refusedPlan(
                    request,
                    "language.mutationAuthorityUnavailable",
                    "Operation '${request.operation}' has no declared mutation authority",
                ).copy(managedWriteEligible = false)
            } else {
                val plan = prepare?.invoke() ?: route.registration.adapter.applyRefactoring(request)
                if (plan.status != PatchStatus.REFUSED && (plan.status != PatchStatus.PREVIEW ||
                        plan.operation != request.operation || plan.snapshotHash != request.snapshot.hash)) {
                    refusedPlan(
                        request,
                        "language.planIdentityMismatch",
                        "Adapter returned a non-preview plan or a different operation or snapshot",
                    ).copy(managedWriteEligible = false)
                } else if (plan.status != PatchStatus.REFUSED && capability.mutationAuthority.requiresManagedEvidence() &&
                    !evidenceSatisfies(capability.evidence, plan.evidence) &&
                    !(allowLexicalReview && capability.mutationAuthority == MutationAuthority.MANAGED_STABLE &&
                        plan.evidence == RefactoringEvidence.LEXICAL_FALLBACK && plan.authorityLease == null)) {
                    val authority = if (capability.mutationAuthority == MutationAuthority.MANAGED_STABLE) "stable" else "conditional"
                    refusedPlan(
                        request,
                        "language.evidenceInsufficient",
                        "Adapter evidence '${plan.evidence}' does not satisfy $authority '${capability.evidence}' authority",
                    )
                } else if (capability.mutationAuthority == MutationAuthority.PROPOSAL_ONLY &&
                    plan.status == PatchStatus.PREVIEW) {
                    plan.copy(managedWriteEligible = false)
                } else plan
            }
        }
        is LanguageRoute.Refused -> refusedPlan(
            request,
            route.diagnostic.code ?: "language.routeRefused",
            route.diagnostic.message,
        )
    }

    private fun evidenceSatisfies(required: SemanticEvidenceKind, actual: RefactoringEvidence): Boolean = when (required) {
        SemanticEvidenceKind.COMPILER -> actual in setOf(
            RefactoringEvidence.JDT_BINDING,
            RefactoringEvidence.COMPILER_PROVEN,
        )
        SemanticEvidenceKind.LANGUAGE_SERVER -> actual == RefactoringEvidence.LANGUAGE_SERVER
        SemanticEvidenceKind.NATIVE_AST -> actual in setOf(
            RefactoringEvidence.JDT_BINDING,
            RefactoringEvidence.NATIVE_AST,
        )
        SemanticEvidenceKind.STRUCTURAL_PARSE -> actual != RefactoringEvidence.LEXICAL_FALLBACK
        SemanticEvidenceKind.LEXICAL -> actual == RefactoringEvidence.LEXICAL_FALLBACK
        SemanticEvidenceKind.NONE -> false
    }

    private fun refused(code: String, message: String) = LanguageRoute.Refused(Diagnostic(
        message = message,
        severity = Diagnostic.Severity.ERROR,
        code = code,
        evidence = DiagnosticEvidence.STRUCTURAL,
        category = DiagnosticCategory.PROJECT_STRUCTURE,
    ))

    private fun refusedPlan(request: RefactoringRequest, code: String, message: String) = PatchPlan(
        operation = request.operation,
        status = PatchStatus.REFUSED,
        snapshotHash = request.snapshot.hash,
        confidence = 0.0,
        requiresUserApproval = false,
        summary = message,
        affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(),
        warnings = listOf(message),
        riskLevel = RiskLevel.HIGH,
        evidence = RefactoringEvidence.STRUCTURAL,
        refusalCode = code,
    )

    companion object {
        const val MAX_ADAPTERS = 64
    }
}
