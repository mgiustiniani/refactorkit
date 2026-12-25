package org.refactorkit.jvm

import org.refactorkit.core.LanguageAdapterDescriptor
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringPlan
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SymbolId
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.kotlin.KotlinAdapterRegistration
import org.refactorkit.kotlin.KotlinLanguageAdapter

/** Composes the JVM adapters owned by the caller's current session. */
object JvmLanguageAdapters {
    fun registry(java: JavaLanguageAdapter, kotlin: KotlinLanguageAdapter): LanguageAdapterRegistry =
        LanguageAdapterRegistry(listOf(JavaAdapterRegistration.create(java), KotlinAdapterRegistration.create(kotlin)))

    fun javaRegistry(java: JavaLanguageAdapter): LanguageAdapterRegistry =
        LanguageAdapterRegistry(listOf(JavaAdapterRegistration.create(java)))

    /** Apply one Java mutation through its declared capability and evidence authority. */
    fun applyJavaRefactoring(java: JavaLanguageAdapter, request: RefactoringRequest): RefactoringPlan =
        applyJavaRefactoring(javaRegistry(java), request)

    /** Apply Java work through the caller's session-composed adapter registry. */
    fun applyJavaRefactoring(
        registry: LanguageAdapterRegistry,
        request: RefactoringRequest,
    ): RefactoringPlan = registry.applyRefactoring(withDefaultJavaRoute(request))

    /** Admit the existing lease-free lexical rename preview using the same registered planner. */
    fun applyJavaRenamePreservingLexicalFallback(
        java: JavaLanguageAdapter,
        request: RefactoringRequest,
    ): RefactoringPlan = applyJavaRenamePreservingLexicalFallback(javaRegistry(java), request)

    /** Compatibility entry point for callers that already supply a composed registry. */
    @Suppress("UNUSED_PARAMETER")
    fun applyJavaRenamePreservingLexicalFallback(
        registry: LanguageAdapterRegistry,
        java: JavaLanguageAdapter,
        request: RefactoringRequest,
    ): RefactoringPlan = applyJavaRenamePreservingLexicalFallback(registry, request)

    fun applyJavaRenamePreservingLexicalFallback(
        registry: LanguageAdapterRegistry,
        request: RefactoringRequest,
    ): RefactoringPlan {
        val routed = withDefaultJavaRoute(request)
        if (routed.arguments["languageId"] == "java" && routed.operation in setOf("renameClass", "renameMember")) {
            return registry.previewRefactoringWithLexicalReview("java", routed)
        }
        return registry.applyRefactoring(routed)
    }

    /** Keep the Maven POM-only advisory without recomputing the adapter result. */
    fun previewJavaSafeDelete(
        java: JavaLanguageAdapter,
        snapshot: ProjectSnapshot,
        target: SymbolId,
        force: Boolean,
    ): RefactoringPlan {
        val registry = javaRegistry(java)
        val request = RefactoringRequest(
            operation = "safeDelete",
            symbolId = target,
            arguments = mapOf("languageId" to "java", "force" to force.toString()),
            snapshot = snapshot,
        )
        if (force) return registry.applyRefactoring(request)

        val preview = registry.previewRefactoringWithLexicalReview("java", request)
        return if (preview.status == PatchStatus.PREVIEW &&
            preview.evidence == RefactoringEvidence.LEXICAL_FALLBACK && preview.managedWriteEligible
        ) {
            registry.admitPreparedRefactoring("java", request, preview)
        } else preview
    }

    private fun withDefaultJavaRoute(request: RefactoringRequest): RefactoringRequest =
        if (request.arguments.containsKey("languageId")) request else request.copy(
            arguments = request.arguments + ("languageId" to "java"),
        )

    fun descriptors(
        java: JavaLanguageAdapter,
        kotlin: KotlinLanguageAdapter,
        projectJava: (LanguageAdapterDescriptor) -> LanguageAdapterDescriptor = { it },
    ): List<LanguageAdapterDescriptor> =
        registry(java, kotlin).descriptors().map { descriptor ->
            if (descriptor.languageId == java.languageId()) projectJava(descriptor) else descriptor
        }
}
