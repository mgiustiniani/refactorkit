package org.refactorkit.c

import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.CodeSelection
import org.refactorkit.core.LanguageAdapter
import org.refactorkit.core.LanguageAdapterDescriptor
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.LanguageCapability
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringDescriptor
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.RegisteredLanguageAdapter
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.SnapshotReadCapability
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdit
import java.nio.file.Path

internal enum class CManagedRefactoringOperation(
    val requestName: String,
    minimumEvidence: SemanticEvidenceKind,
    planName: String = requestName,
) {
    RENAME_SYMBOL("renameSymbol", SemanticEvidenceKind.STRUCTURAL_PARSE),
    RENAME_PREFIX("renamePrefix", SemanticEvidenceKind.STRUCTURAL_PARSE, planName = "renameCSymbolPrefix"),
    MOVE_SOURCE("moveSource", SemanticEvidenceKind.STRUCTURAL_PARSE),
    FORMAT_FILE("formatFile", SemanticEvidenceKind.STRUCTURAL_PARSE),
    ORGANIZE_INCLUDES("organizeIncludes", SemanticEvidenceKind.STRUCTURAL_PARSE),
    SAFE_DELETE("safeDelete", SemanticEvidenceKind.COMPILER),
    CHANGE_SIGNATURE("changeSignature", SemanticEvidenceKind.COMPILER),
    REORDER_PARAMETERS("reorderParameters", SemanticEvidenceKind.COMPILER),
    ADD_PARAMETER("addParameter", SemanticEvidenceKind.COMPILER),
    EXTRACT_EXPRESSION("extractExpression", SemanticEvidenceKind.COMPILER),
    EXTRACT_STATEMENTS("extractStatements", SemanticEvidenceKind.COMPILER),
    INLINE_FUNCTION("inlineFunction", SemanticEvidenceKind.COMPILER),
    INLINE_LOCAL_VARIABLE("inlineLocalVariable", SemanticEvidenceKind.COMPILER),
    RELOCATE_COMPONENT("relocateComponent", SemanticEvidenceKind.STRUCTURAL_PARSE);

    val capability = LanguageCapability(
        operation = planName,
        stability = CapabilityStability.EXPERIMENTAL,
        evidence = minimumEvidence,
        mutationAuthority = MutationAuthority.MANAGED_CONDITIONAL,
    )

    companion object {
        private val byRequestName = entries.associateBy(CManagedRefactoringOperation::requestName)
        private val byPlanName = entries.associateBy { it.capability.operation }

        fun forRequest(name: String): CManagedRefactoringOperation? = byRequestName[name]

        fun forPlan(name: String): CManagedRefactoringOperation = checkNotNull(byPlanName[name]) {
            "The C refactoring adapter received an unregistered operation: $name"
        }
    }
}

/** Registers C providers in the scope that owns their native tools and sources. */
internal object CLanguageRegistration {
    val workspaceSymbols = compilerRead("workspaceSymbols", Adapter::workspaceSymbols)
    val documentSymbols = compilerRead("documentSymbols", Adapter::documentSymbols)
    val definition = compilerRead("definition", Adapter::definition)
    val references = compilerRead("references", Adapter::references)

    private val refactorings = descriptor(CManagedRefactoringOperation.entries.map(CManagedRefactoringOperation::capability))
    private val reads = descriptor(listOf(workspaceSymbols, documentSymbols, definition, references).map { capability ->
        LanguageCapability(capability.operation, CapabilityStability.EXPERIMENTAL, capability.evidence)
    })

    fun compilerReadDeclared(capability: SnapshotReadCapability<Adapter, *, *>): Boolean =
        reads.capabilities.any { declaration ->
            declaration.operation == capability.operation &&
                declaration.evidence == SemanticEvidenceKind.COMPILER && declaration.evidence == capability.evidence &&
                declaration.mutationAuthority == MutationAuthority.NONE &&
                declaration.stability != CapabilityStability.REFUSED && declaration.stability != CapabilityStability.NOT_APPLICABLE
        }

    private fun descriptor(capabilities: List<LanguageCapability>) = LanguageAdapterDescriptor(
        languageId = "c",
        extensions = setOf("c", "h"),
        backend = "clang",
        capabilities = capabilities,
    )

    fun managedRefactorings(
        prepare: (ProjectSnapshot, CManagedRefactoringOperation, Map<String, String>) -> PatchPlan,
    ): RegisteredLanguageAdapter = RegisteredLanguageAdapter(refactorings, Adapter(prepare = prepare))

    fun <Input, Output> read(
        capability: SnapshotReadCapability<Adapter, Input, Output>,
        input: Input,
        discover: () -> ClangSemanticToolchain,
    ): Output {
        val registry = LanguageAdapterRegistry(listOf(RegisteredLanguageAdapter(reads, Adapter(queries = CCompilerReadQueries(discover)))))
        val query = checkNotNull(registry.scopedSnapshotRead("c", capability)) {
            "The native C provider does not declare '${capability.operation}'"
        }
        return query(input)
    }

    private fun <Input, Output> compilerRead(operation: String, query: (Adapter, Input) -> Output) =
        SnapshotReadCapability(operation, SemanticEvidenceKind.COMPILER, Adapter::class.java, query)

    internal class Adapter(
        private val prepare: ((ProjectSnapshot, CManagedRefactoringOperation, Map<String, String>) -> PatchPlan)? = null,
        private val queries: CCompilerReadQueries? = null,
    ) : LanguageAdapter {
        override fun languageId() = "c"

        override fun applyRefactoring(request: RefactoringRequest): PatchPlan =
            checkNotNull(prepare)(request.snapshot, CManagedRefactoringOperation.forPlan(request.operation), request.arguments)

        override fun availableRefactorings(selection: CodeSelection): List<RefactoringDescriptor> =
            if (prepare == null) emptyList() else CManagedRefactoringOperation.entries.map { operation ->
                RefactoringDescriptor(
                    id = operation.capability.operation,
                    label = operation.requestName,
                    riskLevel = RiskLevel.HIGH,
                    capability = operation.capability,
                )
            }

        override fun parse(file: SourceFile) = requiresReadProvider()
        override fun buildSymbols(project: ProjectSnapshot) = requiresReadProvider()
        override fun resolveSymbol(location: SourceLocation) = requiresReadProvider()
        override fun findReferences(symbolId: SymbolId) = requiresReadProvider()
        override fun diagnostics(project: ProjectSnapshot) = requiresReadProvider()
        override fun formatEdits(edits: List<TextEdit>): List<TextEdit> = edits

        fun workspaceSymbols(request: CCompilerSnapshotRead<CCompilerSearchSelection>) = checkNotNull(queries).search(request)
        fun documentSymbols(request: CCompilerSnapshotRead<Path>) = checkNotNull(queries).documentSymbols(request)
        fun definition(request: CCompilerSnapshotRead<CCompilerNavigationSelection>) = checkNotNull(queries).definition(request)
        fun references(request: CCompilerSnapshotRead<CCompilerNavigationSelection>) = checkNotNull(queries).references(request)

        private fun requiresReadProvider(): Nothing =
            throw UnsupportedOperationException("C compiler queries require a captured snapshot and declared read capability")
    }
}
