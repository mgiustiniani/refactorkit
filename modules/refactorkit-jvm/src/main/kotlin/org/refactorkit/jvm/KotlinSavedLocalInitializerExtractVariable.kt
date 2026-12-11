package org.refactorkit.jvm

import org.refactorkit.core.AuthoritativeDiagnosticsEvaluation
import org.refactorkit.core.AuthoritativeDiagnosticsProvider
import org.refactorkit.core.AuthoritativeDiagnosticsScope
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
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path
import java.security.MessageDigest

/** Extracts K2-proven Int expressions into a saved local variable. */
object KotlinSavedLocalInitializerExtractVariable {
    const val PREVIEW_CAPABILITY = "kotlinSavedExtractVariableLocalInitializer"
    const val REBIND_CAPABILITY = "kotlinSavedExtractVariableLocalInitializerLeaseRebind"
    const val APPLY_CAPABILITY = "kotlinSavedExtractVariableLocalInitializerVerifiedApply"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedExtractVariableLocalInitializerToolchain"
    const val TEST_PREVIEW_CAPABILITY = "kotlinSavedTestExtractVariableLocalInitializer"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestExtractVariableLocalInitializerVerifiedApply"
    const val TEST_ROLLBACK_CAPABILITY = "kotlinSavedTestExtractVariableLocalInitializerRollbackDiagnostics"
    const val LEASE_KIND = "kotlin-saved-extract-variable-local-initializer-v1"
    const val TEST_EVIDENCE_ATTRIBUTE = "kotlinLocalInitializerTestSourceEvidence"
    const val STALE_CODE = "kotlin.extractVariableAuthorityStale"
    private val identifier = Regex("[A-Za-z_][A-Za-z0-9_]{0,63}")
    private val keywords = setOf(
        "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in",
        "interface", "is", "null", "object", "package", "return", "super", "this", "throw", "true",
        "try", "typealias", "typeof", "val", "var", "when", "while",
    )

    fun preview(
        context: JavaBoundContext,
        path: Path,
        range: SourceRange,
        newName: String,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<PatchPlan, DiagnosticsGate?> {
        val saved = context.snapshot
        fun refuse(code: String, message: String) = PatchPlan(
            operation = "extractVariable", status = PatchStatus.REFUSED, snapshotHash = saved.hash,
            confidence = 0.0, summary = message, affectedFiles = emptySet(), workspaceEdit = WorkspaceEdit(),
            refusalCode = "kotlin.extractVariable$code",
        ) to null
        fun unsupported() = refuse("SelectionUnsupported", "Select one complete expression in a saved Kotlin local initializer, return statement or call argument")
        fun unproven() = refuse("EvaluationOrderUnproven", "The compiler could not prove extraction preserves evaluation and binding")
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return unproven()
        val source = saved.files.singleOrNull { it.path == path && it.languageId == "kotlin" && path.toString().endsWith(".kt") }
            ?: return refuse("SavedSourceRequired", "Extract Variable requires a saved Kotlin source file")
        if (!identifier.matches(newName) || newName in keywords || newName.all { it == '_' }) {
            return refuse("InvalidName", "Extract Variable requires a plain Kotlin variable name")
        }
        val token = Regex("(?<![\\p{L}\\p{M}\\p{N}_])" + Regex.escape(newName) + "(?![\\p{L}\\p{M}\\p{N}_])")
        if (token.containsMatchIn(source.content)) return refuse("NameConflict", "The requested name already occurs in the Kotlin source")
        val start = runCatching { TextEdits.offsetOf(source.content, range.start) }.getOrElse { return unsupported() }
        val end = runCatching { TextEdits.offsetOf(source.content, range.end) }.getOrElse { return unsupported() }
        if (end <= start) return unsupported()
        val expression = source.content.substring(start, end)

        val binding = KotlinSavedLocalInitializerAuthority(context, path, toolchain, cancellation)
        val before = binding.previewEvidence(saved) ?: return unproven()
        val original = before.value ?: return unproven()
        val location = SourceLocation(path, range)
        val legacyProof = original.initializerExpressions.singleOrNull { !it.isEagerReference && it.location == location }
        val statementProof = original.pureIntExpressions.singleOrNull {
            it.location == location && it.insertionPoint != null
        }
        val proof = legacyProof?.takeIf { it.insertionPoint != null } ?: statementProof
            ?: if (legacyProof == null) return unsupported() else return unproven()
        val usesStatementProof = proof === statementProof
        val insertion = checkNotNull(proof.insertionPoint)
        val offset = TextEdits.offsetOf(source.content, insertion)
        val indent = source.content.substring(offset - insertion.character, offset)
        if (indent.any { it != ' ' && it != '\t' }) return unproven()
        val lineEnd = source.content.indexOf('\n', offset)
        val newline = if (lineEnd > 0 && source.content[lineEnd - 1] == '\r') "\r\n" else "\n"
        val declarationPrefix = "val $newName = "
        val inserted = "$declarationPrefix$expression$newline$indent"
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, listOf(
            TextEdit(SourceRange(insertion, insertion), inserted),
            TextEdit(range, newName),
        ))))
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val stagedText = staged.files.single { it.path == path }.content
        val projection = KotlinLocalBindingProjection(path, source.content, stagedText, listOf(
            KotlinLocalTextChange(offset, offset, inserted),
            KotlinLocalTextChange(start, end, newName),
        ))
        val namePosition = SourceLocation(path, TextEdits.rangeForOffset(stagedText, offset + "val ".length, newName.length))
        val initializer = SourceLocation(path, TextEdits.rangeForOffset(stagedText, offset + declarationPrefix.length, expression.length))
        val replacement = SourceLocation(path, TextEdits.rangeForOffset(stagedText, start + inserted.length, newName.length))
        fun verifiesExtraction(compiled: KotlinCompilerDiagnosticsResult.Available): Boolean {
            val created = compiled.symbols?.symbols?.singleOrNull {
                it.kind == Symbol.Kind.VARIABLE && it.name == newName && it.location == namePosition
            } ?: return false
            val initializerProofs = if (usesStatementProof) compiled.pureIntExpressions else compiled.initializerExpressions
            if (initializerProofs.singleOrNull { !it.isEagerReference && it.location == initializer }?.insertionPoint != insertion ||
                compiled.usages.singleOrNull { it.targetId == created.id }?.location != replacement
            ) return false
            return !usesStatementProof ||
                projection.preservesBindings(original, compiled, setOf(location), setOf(initializer), added = created.id)
        }

        val after = binding.previewEvidence(staged) ?: return unproven()
        val transformed = after.value ?: return unproven()
        if (!after.sameClasspath(before) || !verifiesExtraction(transformed)) return unproven()

        val (lease, gate) = binding.authorize(
            "extractVariable", LEASE_KIND, TOOLCHAIN_ATTRIBUTE, staged, edit, before,
            verifiesBefore = { compiler ->
                val expressions = if (usesStatementProof) compiler.pureIntExpressions else compiler.initializerExpressions
                expressions.singleOrNull { !it.isEagerReference && it.location == location } == proof &&
                    (!usesStatementProof || KotlinSavedMethodAuthority.sameCompilerEvidence(compiler, original))
            },
            verifiesAfter = ::verifiesExtraction,
            additionalAttributes = if (usesStatementProof && before.testEvidence == null) {
                KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, original.diagnostics.isEmpty())
            } else emptyMap(),
        )
        return PatchPlan(
            operation = "extractVariable", status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            summary = "Extract local Kotlin variable '$newName'.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
            diagnosticsBefore = original.diagnostics, diagnosticsAfterPreview = transformed.diagnostics,
            evidence = RefactoringEvidence.NATIVE_AST,
        ) to gate
    }
}

/** Keeps the same mixed-JVM snapshot and compiler proof bound through managed Apply. */
internal class KotlinSavedLocalInitializerAuthority(
    private val context: JavaBoundContext,
    private val path: Path,
    private val toolchain: KotlinSemanticToolchain,
    private val cancellation: SemanticCancellationToken,
    private val captureInitializerExpressions: Boolean = true,
    private val captureJavaBindings: Boolean = false,
    private val captureConsumerKotlin: Boolean = false,
) {
    private val testScope = MixedKotlinReadService.isOwnedTestSource(context.snapshot, path)

    data class ConsumerKotlin(
        val model: KotlinCompilerDiagnosticsResult.Available,
        val paths: Set<Path>,
    )

    data class Compilation(
        val value: KotlinCompilerDiagnosticsResult.Available?,
        val javaOutputHash: String?,
        val testEvidence: MixedKotlinJavaEvidence? = null,
        val java: List<JdtJavaSemanticAnalysisResult> = emptyList(),
        val localJavaPaths: Set<Path> = emptySet(),
        val downstreamScopes: List<KotlinSavedConstructorJavaCallers.DownstreamScope> = emptyList(),
        val consumerKotlin: List<ConsumerKotlin> = emptyList(),
    ) {
        val consumerKotlinPaths: Set<Path> get() = consumerKotlin.flatMap { it.paths }.toSet()

        fun sameClasspath(other: Compilation): Boolean =
            javaOutputHash == other.javaOutputHash && testEvidence == other.testEvidence &&
                downstreamScopes == other.downstreamScopes
    }

    private fun analyze(
        snapshot: ProjectSnapshot,
        token: SemanticCancellationToken,
        mainImageLease: KotlinTestSourceReads.MainImageLease? = null,
    ): Compilation {
        if (testScope) {
            context.authority.requireCurrent()
            val scope = MixedKotlinReadService.analyzeSavedTestRefactoringCandidate(
                context, snapshot, path, toolchain, token, captureInitializerExpressions, mainImageLease,
            )
            context.authority.requireCurrent()
            val bound = scope as? MixedKotlinReadResult.Available
            val compiler = (bound?.compiler as? KotlinCompilerDiagnosticsResult.Available)
                ?.takeIf { bound?.testMainClasses != null && isComplete(it) }
            val classpath = compiler?.attestation?.ephemeralClasspathHash?.takeIf(String::isNotBlank)
            return Compilation(compiler?.takeIf { classpath != null }, classpath, bound?.javaEvidence)
        }
        if (captureJavaBindings || captureConsumerKotlin) {
            context.authority.requireCurrent()
            KotlinDownstreamPublicTypeRename.compileConstructorCallers(
                context, snapshot, path, toolchain, token, captureConsumerKotlin,
            )?.let {
                context.authority.requireCurrent()
                return it
            }
        }
        val projected = KotlinSavedJvmCompiler.withoutOwnOutputs(snapshot, path.takeIf { captureJavaBindings })
        var jdt: JdtJavaSemanticAnalysisResult? = null
        val main = KotlinSavedJvmCompiler.evaluate(context, projected, path, toolchain, token,
            captureInitializerExpressions = captureInitializerExpressions,
        ) { adapter ->
            var javaQualified = false
            val result = adapter.compilerDiagnosticsWithOutput(projected) { kotlinOutput ->
                val analyzed = JdtJavaSemanticAnalyzer().analyze(projected, token, listOf(kotlinOutput))
                javaQualified = analyzed.warnings.isEmpty()
                if (captureJavaBindings && javaQualified) jdt = analyzed
            } as? KotlinCompilerDiagnosticsResult.Available
            result?.takeIf { javaQualified && it.attestation.snapshotHash == projected.hash && isComplete(it) }
        }
        val localPaths = if (jdt == null) emptySet() else
            KotlinSavedJvmCompiler.localJavaSnapshot(context, projected, path).files.map { it.path }.toSet()
        return Compilation(main.value, main.javaOutputHash, java = listOfNotNull(jdt), localJavaPaths = localPaths)
    }

    private fun isComplete(compiler: KotlinCompilerDiagnosticsResult.Available): Boolean =
        compiler.attestation.process != null && compiler.symbols != null && compiler.symbolFailure == null &&
            compiler.diagnostics.none { it.severity == Diagnostic.Severity.ERROR }

    fun <T> withPreviewEvidence(useEvidence: (KotlinSavedLocalInitializerAuthority, (ProjectSnapshot) -> Compilation?) -> T): T {
        val mainImage = if (testScope) KotlinTestSourceReads.MainImageLease() else null
        return mainImage.use { lease ->
            useEvidence(this) { candidate -> previewEvidence(candidate, lease) }
        }
    }

    fun previewEvidence(
        snapshot: ProjectSnapshot,
        mainImageLease: KotlinTestSourceReads.MainImageLease? = null,
    ) = try {
        analyze(snapshot, cancellation, mainImageLease)
    } catch (failure: JavaContextAuthorityException) {
        if (failure.code.startsWith("java.context.") || failure.code == "intelligence.cancelled") throw failure
        null
    }

    fun authorize(
        operation: String,
        leaseKind: String,
        toolchainAttribute: String,
        staged: ProjectSnapshot,
        edit: WorkspaceEdit,
        before: Compilation,
        verifiesBefore: (KotlinCompilerDiagnosticsResult.Available) -> Boolean,
        verifiesAfter: (KotlinCompilerDiagnosticsResult.Available) -> Boolean,
        additionalAttributes: Map<String, String> = emptyMap(),
        verifiedJavaChange: KotlinSavedConstructorJavaCallers.Review? = null,
        reuseTestMainImage: Boolean = false,
        verifiesConsumers: ((Boolean, Compilation) -> Boolean)? = null,
    ): Pair<OperationAuthorityLease, DiagnosticsGate> {
        val saved = context.snapshot
        val editHash = WorkspaceEditIdentity.sha256(edit)
        val cleanRollback = before.testEvidence != null && checkNotNull(before.value).diagnostics.isEmpty()
        val evidenceHash = MessageDigest.getInstance("SHA-256").digest(listOf(
            context.view.contextHash, saved.hash, staged.hash, toolchain.provenance.projectionHash,
            before.javaOutputHash.orEmpty(), editHash,
        ).let { fields -> verifiedJavaChange?.let { fields + it.afterOutputHash } ?: fields }.joinToString("\u0000").toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val lease = OperationAuthorityLease(
            kind = leaseKind, operation = operation, snapshotHash = saved.hash,
            evidenceHash = evidenceHash, workspaceEditSha256 = editHash,
            requiredClasspathEvidence = saved.classpathEvidence.distinctBy { it.path.normalize() to it.kind },
            attributes = mapOf(
                toolchainAttribute to toolchain.provenance.projectionHash,
                "javaContextHash" to context.view.contextHash,
                "javaContextSchemaVersion" to context.contextSchemaVersion,
            ) + additionalAttributes + (before.testEvidence?.let {
                mapOf(KotlinSavedLocalInitializerExtractVariable.TEST_EVIDENCE_ATTRIBUTE to it.protocolId) +
                    KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, cleanRollback)
            } ?: emptyMap()),
        )
        val changed = "kotlin.${operation}EvidenceChanged"
        fun evaluateCandidate(
            candidate: ProjectSnapshot,
            mainImage: KotlinTestSourceReads.MainImageLease? = null,
        ): AuthoritativeDiagnosticsEvaluation {
            val replay = analyze(candidate, SemanticCancellationToken.NONE, mainImage)
            val compiled = checkNotNull(replay.value) { "$changed: compiler evidence is incomplete" }
            val verified = when (candidate.hash) {
                saved.hash -> verifiesBefore(compiled) && (!cleanRollback || compiled.diagnostics.isEmpty())
                staged.hash -> verifiesAfter(compiled)
                else -> false
            }
            val isStaged = candidate.hash == staged.hash
            val consumers = verifiesConsumers?.invoke(isStaged, replay)
            val bindings = verifiedJavaChange?.matches(isStaged, replay)
                ?: consumers ?: replay.sameClasspath(before)
            check(verified && bindings && consumers != false) {
                "$changed: the Kotlin initializer differs from the reviewed evidence"
            }
            return AuthoritativeDiagnosticsEvaluation(candidate, compiled.diagnostics)
        }
        val evaluator = if (reuseTestMainImage && before.testEvidence != null && edit.affectedFiles() == setOf(path)) {
            object : AuthoritativeDiagnosticsProvider {
                override fun evaluate(candidate: ProjectSnapshot) = evaluateCandidate(candidate)

                override fun openEvaluationScope(): AuthoritativeDiagnosticsScope {
                    val mainImage = KotlinTestSourceReads.MainImageLease()
                    return AuthoritativeDiagnosticsScope(
                        AuthoritativeDiagnosticsProvider { candidate -> evaluateCandidate(candidate, mainImage) },
                        mainImage::close,
                    )
                }
            }
        } else AuthoritativeDiagnosticsProvider { candidate -> evaluateCandidate(candidate) }
        return lease to DiagnosticsGate.authoritative(leaseKind, evaluator)
    }
}
