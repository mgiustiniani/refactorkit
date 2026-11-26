package org.refactorkit.jvm

import org.refactorkit.core.AuthoritativeDiagnosticsEvaluation
import org.refactorkit.core.AuthoritativeDiagnosticsProvider
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.OperationAuthorityLease
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.java.JdtJavaSemanticAnalyzer
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path
import java.security.MessageDigest

/** Deletes one saved declaration only when the compiler proves its local reference closure. */
object KotlinSavedPrivateFunctionSafeDelete {
    const val PREVIEW_CAPABILITY = "kotlinSavedPrivateFunctionSafeDelete"
    const val REBIND_CAPABILITY = "kotlinSavedPrivateFunctionSafeDeleteLeaseRebind"
    const val APPLY_CAPABILITY = "kotlinSavedPrivateFunctionSafeDeleteVerifiedApply"
    const val TEST_PREVIEW_CAPABILITY = "kotlinSavedTestPrivateFunctionSafeDelete"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestPrivateFunctionSafeDeleteVerifiedApply"
    const val TEST_ROLLBACK_CAPABILITY = "kotlinSavedTestPrivateFunctionSafeDeleteRollbackDiagnostics"
    const val TEST_EVIDENCE_ATTRIBUTE = "kotlinSafeDeleteTestSourceEvidence"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedPrivateFunctionSafeDeleteToolchain"
    const val LEASE_KIND = "kotlin-saved-private-function-safe-delete-v1"
    private const val MAX_INSPECTED_CHARACTERS = 16L * 1024 * 1024

    fun preview(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate?> {
        val saved = context.snapshot
        fun refuse(code: String, message: String) = PatchPlan(
            operation = "safeDelete", status = PatchStatus.REFUSED, snapshotHash = saved.hash,
            confidence = 0.0, summary = message, affectedFiles = emptySet(), workspaceEdit = WorkspaceEdit(),
            refusalCode = code,
        ) to null
        fun incomplete() = refuse("kotlin.safeDeleteReferenceCompletenessUnavailable",
            "Kotlin Safe Delete requires complete saved-source binding evidence")
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return incomplete()
        val source = saved.files.singleOrNull { it.path == path && it.languageId == "kotlin" && it.path.toString().endsWith(".kt") }
            ?: return refuse("kotlin.safeDeleteSavedSourceRequired", "Safe Delete requires a saved Kotlin source file")

        val testScope = MixedKotlinReadService.isOwnedTestSource(saved, path)
        fun analyze(snapshot: ProjectSnapshot, token: SemanticCancellationToken): Compilation {
            if (testScope) {
                context.authority.requireCurrent()
                val bound = MixedKotlinReadService.analyzeDraft(context, snapshot, path, toolchain, token,
                    testEditorDocuments = setOf(path),
                ) as? MixedKotlinReadResult.Available
                context.authority.requireCurrent()
                val compiler = (bound?.compiler as? KotlinCompilerDiagnosticsResult.Available)
                    ?.takeIf { bound?.testMainClasses != null && isComplete(it) }
                val classpath = compiler?.attestation?.ephemeralClasspathHash?.takeIf(String::isNotBlank)
                return Compilation(compiler?.takeIf { classpath != null }, classpath, bound?.javaEvidence)
            }
            val projected = KotlinSavedJvmCompiler.withoutOwnOutputs(snapshot)
            val main = KotlinSavedJvmCompiler.evaluate(context, projected, path, toolchain, token) { adapter ->
                var cleanJava = false
                val evidence = adapter.compilerDiagnosticsWithOutput(projected) { kotlinOutput ->
                    cleanJava = JdtJavaSemanticAnalyzer().analyze(projected, token, listOf(kotlinOutput)).warnings.isEmpty()
                } as? KotlinCompilerDiagnosticsResult.Available
                evidence?.takeIf {
                    cleanJava && it.attestation.snapshotHash == projected.hash && isComplete(it)
                }
            }
            return Compilation(main.value, main.javaOutputHash)
        }

        fun previewEvidence(snapshot: ProjectSnapshot) = try {
            analyze(snapshot, cancellation)
        } catch (failure: JavaContextAuthorityException) {
            if (failure.code.startsWith("java.context.") || failure.code == "intelligence.cancelled") throw failure
            null
        }
        val before = previewEvidence(saved) ?: return incomplete()
        val compiler = before.value ?: return incomplete()
        val cleanRollback = testScope && compiler.diagnostics.isEmpty()
        val selected = compiler.symbols?.symbols.orEmpty().singleOrNull {
            it.kind == Symbol.Kind.FUNCTION && it.location.path == path &&
                cursor >= it.location.range.start && cursor < it.location.range.end
        } ?: return refuse("kotlin.safeDeleteSelectionUnavailable", "Select a file-private top-level Kotlin function declaration")
        val declaration = compiler.declarations[selected.id] ?: return incomplete()
        if (declaration.visibility != KotlinDeclarationVisibility.PRIVATE ||
            !KotlinSavedPrivateRename.plainFunction(selected, declaration, source.content)
        ) return refuse("kotlin.safeDeleteSelectionUnavailable", "Select a plain file-private top-level Kotlin function")
        val range = declaration.declarationRange ?: return incomplete()

        val callableReference = Regex("::\\s*`?" + Regex.escape(selected.name) + "`?(?![\\p{L}\\p{M}\\p{N}_])")
        if (callableReference.containsMatchIn(source.content)) {
            return refuse("kotlin.safeDeleteCallableReferenceUnsupported", "The private Kotlin function has a callable-reference occurrence")
        }
        if (compiler.usages.any { it.targetId == selected.id }) {
            return refuse("kotlin.safeDeleteReferencesExist", "The private Kotlin function has compiler-proven usages")
        }
        if (!completeNames(saved, compiler, selected.name, path.takeIf { testScope }, cancellation)) return incomplete()

        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, listOf(TextEdit(range, "")))))
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val stagedText = staged.files.single { it.path == path }.content
        val removedStart = TextEdits.offsetOf(source.content, range.start)
        val removedEnd = TextEdits.offsetOf(source.content, range.end)
        fun survivor(location: SourceLocation): SourceLocation? {
            if (location.path != path) return location
            val start = TextEdits.offsetOf(source.content, location.range.start)
            val end = TextEdits.offsetOf(source.content, location.range.end)
            if (start >= removedStart && end <= removedEnd) return null
            if (end <= removedStart) return location
            check(start >= removedEnd) { "A compiler occurrence crosses the selected declaration" }
            val mappedStart = start - (removedEnd - removedStart)
            return SourceLocation(path, TextEdits.rangeForOffset(stagedText, mappedStart, end - start))
        }
        val originalBindings = bindings(compiler) { it }
        val survivingBindings = runCatching { bindings(compiler, ::survivor) }.getOrElse { return incomplete() }
        val after = previewEvidence(staged) ?: return incomplete()
        val verified = after.value ?: return incomplete()
        if (!after.sameClasspath(before) ||
            verified.declarations.containsKey(selected.id) || bindings(verified) { it } != survivingBindings
        ) return incomplete()

        val editHash = WorkspaceEditIdentity.sha256(edit)
        val evidenceHash = MessageDigest.getInstance("SHA-256").digest(listOf(
            context.view.contextHash, saved.hash, staged.hash, selected.id.value, before.javaOutputHash.orEmpty(), editHash,
        ).joinToString("\u0000").toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val lease = OperationAuthorityLease(
            kind = LEASE_KIND, operation = "safeDelete", snapshotHash = saved.hash,
            evidenceHash = evidenceHash, workspaceEditSha256 = editHash,
            requiredClasspathEvidence = saved.classpathEvidence.distinctBy { it.path.normalize() to it.kind },
            attributes = mapOf(
                TOOLCHAIN_ATTRIBUTE to toolchain.provenance.projectionHash,
                "javaContextHash" to context.view.contextHash,
                "javaContextSchemaVersion" to context.contextSchemaVersion,
            ) + (before.testJavaEvidence?.let {
                mapOf(TEST_EVIDENCE_ATTRIBUTE to it.protocolId) + KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, cleanRollback)
            } ?: emptyMap()),
        )
        val gate = DiagnosticsGate.authoritative(LEASE_KIND, AuthoritativeDiagnosticsProvider { candidate ->
            val expected = when (candidate.hash) {
                saved.hash -> originalBindings
                staged.hash -> survivingBindings
                else -> error("kotlin.safeDeleteEvidenceChanged: the workspace differs from the reviewed images")
            }
            val replay = analyze(candidate, SemanticCancellationToken.NONE)
            val observation = checkNotNull(replay.value) { "kotlin.safeDeleteEvidenceChanged: compiler evidence is incomplete" }
            check(replay.sameClasspath(before) && bindings(observation) { it } == expected &&
                (!cleanRollback || candidate.hash != saved.hash || observation.diagnostics.isEmpty())
            ) {
                "kotlin.safeDeleteEvidenceChanged: compiler evidence differs from the reviewed images"
            }
            AuthoritativeDiagnosticsEvaluation(candidate, observation.diagnostics)
        })
        return PatchPlan(
            operation = "safeDelete", status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            summary = "Delete unused file-private Kotlin function '${selected.name}'.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
            diagnosticsBefore = compiler.diagnostics, diagnosticsAfterPreview = verified.diagnostics,
            evidence = RefactoringEvidence.NATIVE_AST,
        ) to gate
    }

    private data class Compilation(
        val value: KotlinCompilerDiagnosticsResult.Available?,
        val javaOutputHash: String?,
        val testJavaEvidence: MixedKotlinJavaEvidence? = null,
    ) {
        fun sameClasspath(other: Compilation) =
            javaOutputHash == other.javaOutputHash && testJavaEvidence == other.testJavaEvidence
    }

    private fun isComplete(compiler: KotlinCompilerDiagnosticsResult.Available): Boolean =
        compiler.attestation.process != null && compiler.symbols != null && compiler.symbolFailure == null &&
            compiler.diagnostics.none { it.severity == Diagnostic.Severity.ERROR }

    private fun completeNames(
        snapshot: ProjectSnapshot,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        name: String,
        testFile: Path?,
        cancellation: SemanticCancellationToken,
    ): Boolean {
        val known = (compiler.symbols?.symbols.orEmpty().map { it.location } + compiler.usages.map { it.location }).toSet()
        val token = Regex("(?<![\\p{L}\\p{M}\\p{N}_])" + Regex.escape(name) + "(?![\\p{L}\\p{M}\\p{N}_])")
        var inspected = 0L
        for (file in snapshot.trackedFiles) {
            // Other saved Kotlin source files cannot call a top-level private declaration.
            if (testFile != null && file.path != testFile && file.languageId == "kotlin" && file.path.toString().endsWith(".kt")) continue
            inspected += file.content.length
            if (inspected > MAX_INSPECTED_CHARACTERS || cancellation.isCancellationRequested()) return false
            for (match in token.findAll(file.content)) {
                val location = SourceLocation(file.path, TextEdits.rangeForOffset(file.content, match.range.first, name.length))
                if (location !in known) return false
            }
        }
        return true
    }

    private data class Binding(val kind: String, val identity: String, val location: SourceLocation)

    private fun bindings(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        projectLocation: (SourceLocation) -> SourceLocation?,
    ): Set<Binding> = buildSet {
        fun addBound(kind: String, identity: String, location: SourceLocation) {
            projectLocation(location)?.let { add(Binding(kind, identity, it)) }
        }
        compiler.symbols?.symbols.orEmpty().forEach { addBound("declaration", it.id.value, it.location) }
        compiler.usages.forEach { addBound("source", it.targetId.value, it.location) }
        compiler.externalTypeUsages.forEach { addBound("externalType", it.jvmBinaryName, it.location) }
        compiler.externalCallableUsages.forEach { addBound("externalCallable", "${it.jvmOwner}#${it.callableName}${it.jvmDescriptor}", it.location) }
    }
}
