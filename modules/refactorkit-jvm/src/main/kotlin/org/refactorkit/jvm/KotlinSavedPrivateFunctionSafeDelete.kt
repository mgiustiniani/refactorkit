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
import org.refactorkit.core.SymbolId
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
    const val PROPERTY_PREVIEW_CAPABILITY = "kotlinSavedPrivatePropertySafeDelete"
    const val TYPE_ALIAS_PREVIEW_CAPABILITY = "kotlinSavedPrivateTypeAliasSafeDelete"
    const val TEST_TYPE_ALIAS_PREVIEW_CAPABILITY = "kotlinSavedTestPrivateTypeAliasSafeDelete"
    const val TYPE_ALIAS_TARGET_ATTRIBUTE = "kotlinSafeDeleteTypeAliasTarget"
    const val TEST_PROPERTY_PREVIEW_CAPABILITY = "kotlinSavedTestPrivatePropertySafeDelete"
    const val TEST_PREVIEW_CAPABILITY = "kotlinSavedTestPrivateFunctionSafeDelete"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestPrivateFunctionSafeDeleteVerifiedApply"
    const val TEST_ROLLBACK_CAPABILITY = "kotlinSavedTestPrivateFunctionSafeDeleteRollbackDiagnostics"
    const val TEST_EVIDENCE_ATTRIBUTE = "kotlinSafeDeleteTestSourceEvidence"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedPrivateFunctionSafeDeleteToolchain"
    const val LEASE_KIND = "kotlin-saved-private-function-safe-delete-v1"
    private val typeAliasHeader = Regex("""\btypealias(?:\s|/\*(?:[^*]|\*(?!/))*\*/)+([A-Za-z_][A-Za-z0-9_]{0,127})\b""")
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

        val cursorOffset = runCatching { TextEdits.offsetOf(source.content, cursor) }.getOrNull()
        val typeAliasMode = cursorOffset != null && typeAliasHeader.findAll(source.content).any {
            cursorOffset in checkNotNull(it.groups[1]).range
        }
        val testScope = MixedKotlinReadService.isOwnedTestSource(saved, path)
        fun analyze(snapshot: ProjectSnapshot, token: SemanticCancellationToken): Compilation {
            if (testScope) {
                context.authority.requireCurrent()
                val bound = MixedKotlinReadService.analyzeDraft(context, snapshot, path, toolchain, token,
                    testEditorDocuments = setOf(path), propertyNavigation = true, captureOrdinaryCommentRanges = true,
                    captureTypeAliasBindings = typeAliasMode,
                ) as? MixedKotlinReadResult.Available
                context.authority.requireCurrent()
                val compiler = (bound?.compiler as? KotlinCompilerDiagnosticsResult.Available)
                    ?.takeIf { bound?.testMainClasses != null && isComplete(it) }
                val classpath = compiler?.attestation?.ephemeralClasspathHash?.takeIf(String::isNotBlank)
                return Compilation(compiler?.takeIf { classpath != null }, classpath, bound?.javaEvidence)
            }
            val projected = KotlinSavedJvmCompiler.withoutOwnOutputs(snapshot)
            val main = KotlinSavedJvmCompiler.evaluate(context, projected, path, toolchain, token,
                propertyNavigation = true, captureOrdinaryCommentRanges = true,
                captureTypeAliasBindings = typeAliasMode,
            ) { adapter ->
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
        val cleanRollback = (testScope || typeAliasMode) && compiler.diagnostics.isEmpty()
        fun createPlan(
            name: String,
            kind: String,
            range: SourceRange,
            symbolId: SymbolId? = null,
            requiredFacadeOwner: String? = null,
        ): Pair<PatchPlan, DiagnosticsGate?> {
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
            if (requiredFacadeOwner != null && verified.declarations.values.none {
                    it.isTopLevelDeclaration && it.jvmOwner == requiredFacadeOwner
                }
            ) return refuse("kotlin.safeDeleteFacadeUnproven", "The file facade must remain after deleting this property")
            if (!after.sameClasspath(before) ||
                (symbolId != null && verified.declarations.containsKey(symbolId)) || bindings(verified) { it } != survivingBindings
            ) return incomplete()

            val editHash = WorkspaceEditIdentity.sha256(edit)
            val evidenceHash = MessageDigest.getInstance("SHA-256").digest(listOf(
                context.view.contextHash, saved.hash, staged.hash, symbolId?.value ?: "$path#$name", before.javaOutputHash.orEmpty(), editHash,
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
                    mapOf(TEST_EVIDENCE_ATTRIBUTE to it.protocolId)
                } ?: emptyMap()) + (if (testScope || typeAliasMode) {
                    KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved, cleanRollback)
                } else emptyMap()) + (if (typeAliasMode) mapOf(TYPE_ALIAS_TARGET_ATTRIBUTE to "typeAlias") else emptyMap()),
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
                summary = "Delete unused private Kotlin $kind '$name'.",
                affectedFiles = edit.affectedFiles(), workspaceEdit = edit, authorityLease = lease,
                diagnosticsBefore = compiler.diagnostics, diagnosticsAfterPreview = verified.diagnostics,
                evidence = RefactoringEvidence.NATIVE_AST,
            ) to gate
        }

        if (typeAliasMode) {
            val alias = compiler.typeAliasBindings.singleOrNull {
                it.location.path == path && cursor >= it.location.range.start && cursor < it.location.range.end
            }
            val declaration = alias?.deletionRange ?: return refuse("kotlin.safeDeleteSelectionUnavailable",
                "Select a file-private Kotlin type alias without annotations or extra modifiers")
            val start = TextEdits.offsetOf(source.content, declaration.start)
            val end = TextEdits.offsetOf(source.content, declaration.end)
            val comments = compiler.ordinaryComments[path].orEmpty()
            fun isSurviving(occurrence: IntRange): Boolean =
                (occurrence.first < start || occurrence.last >= end) && !insideOrdinaryComment(occurrence, comments)
            val name = Regex.escape(alias.name)
            val callableReference = Regex("::\\s*`?$name`?(?![\\p{L}\\p{M}\\p{N}_])")
            if (callableReference.findAll(source.content).any { isSurviving(it.range) }) {
                return refuse("kotlin.safeDeleteCallableReferenceUnsupported",
                    "The private Kotlin type alias has a surviving constructor reference")
            }
            if (alias.references.isNotEmpty()) return refuse("kotlin.safeDeleteTypeAliasReferencesExist",
                "The private Kotlin type alias has compiler-proven usages")
            val token = Regex("(?<![\\p{L}\\p{M}\\p{N}_])$name(?![\\p{L}\\p{M}\\p{N}_])")
            if (token.findAll(source.content).any { isSurviving(it.range) }) return incomplete()
            return createPlan(alias.name, "type alias", deletionRange(source.content, declaration))
        }
        val selected = compiler.symbols?.symbols.orEmpty().singleOrNull {
            it.kind in setOf(Symbol.Kind.FUNCTION, Symbol.Kind.PROPERTY) && it.location.path == path &&
                cursor >= it.location.range.start && cursor < it.location.range.end
        } ?: return refuse("kotlin.safeDeleteSelectionUnavailable", "Select a supported private Kotlin function or property")
        val declaration = compiler.declarations[selected.id] ?: return incomplete()
        val property = selected.kind == Symbol.Kind.PROPERTY
        val kind = if (property) "property" else "function"
        val compilerStart = declaration.declarationRange?.start ?: return incomplete()
        val comments = compiler.ordinaryComments[path].orEmpty()
        val declarationStart = startAfterLeadingComments(source.content, compilerStart, selected.location.range.start, comments)
        val documentation = declaration.safeDeleteKDoc?.takeIf {
            it.first == TextEdits.offsetOf(source.content, declarationStart)
        }
        val headerStart = documentation?.let {
            val nameStart = TextEdits.offsetOf(source.content, selected.location.range.start)
            var offset = it.last + 1
            while (offset < nameStart && source.content[offset].isWhitespace()) offset++
            TextEdits.rangeForOffset(source.content, offset, 0).start
        } ?: declarationStart
        val propertyKind = declaration.plainPropertyKind
        val supportedShape = when {
            property -> propertyKind?.isTopLevel == true ||
                declaration.isSafeDeleteMemberProperty &&
                KotlinSavedPrivateRename.plainMemberOwner(compiler, selected, declaration, source.content,
                    allowSafeDeleteOwner = true)
            !declaration.isTopLevelFunction ->
                KotlinSavedPrivateRename.plainMemberFunction(compiler, selected, declaration, source.content, headerStart,
                    allowSafeDeleteOwner = true)
            declaration.hasExtensionReceiver -> declaration.safeDeleteExtensionHeader == headerStart
            else -> KotlinSavedPrivateRename.plainFunction(selected, declaration, source.content, headerStart)
        }
        if (declaration.visibility != KotlinDeclarationVisibility.PRIVATE || !supportedShape) return refuse("kotlin.safeDeleteSelectionUnavailable", "Select a supported private Kotlin function or property")
        val declarationEnd = declaration.safeDeleteEnd ?: return incomplete()
        val declarationRange = SourceRange(declarationStart, declarationEnd)
        val range = deletionRange(source.content, declarationRange)

        fun removedWithFunction(location: SourceLocation): Boolean =
            !property && location.path == path && location.range.start >= declarationRange.start &&
                location.range.end <= declarationRange.end

        val callableReference = Regex("::\\s*`?(" + Regex.escape(selected.name) + ")`?(?![\\p{L}\\p{M}\\p{N}_])")
        fun ignoredMatch(matchPath: Path, occurrence: IntRange): Boolean =
            (matchPath == path && documentation != null && occurrence.first >= documentation.first &&
                occurrence.last <= documentation.last) ||
                insideOrdinaryComment(occurrence, compiler.ordinaryComments[matchPath].orEmpty())

        fun namedLocation(offset: Int) =
            SourceLocation(path, TextEdits.rangeForOffset(source.content, offset, selected.name.length))

        val callableReferences = compiler.callableReferences.orEmpty()
        val provenReferenceNames = mutableSetOf<SourceLocation>()
        for (reference in callableReferences) {
            val location = reference.location
            if (reference.targetId == selected.id && !removedWithFunction(location)) {
                return refuse("kotlin.safeDeleteCallableReferenceUnsupported",
                    "The private Kotlin $kind has a surviving compiler-proven callable reference")
            }
            if (location.path != path) continue
            val start = TextEdits.offsetOf(source.content, location.range.start)
            val end = TextEdits.offsetOf(source.content, location.range.end)
            val nameLocation = when (source.content.substring(start, end)) {
                selected.name -> location
                "`${selected.name}`" -> namedLocation(start + 1)
                else -> continue
            }
            if (reference.targetId == null) return refuse("kotlin.safeDeleteCallableReferenceUnsupported",
                "The provider cannot prove the binding of a same-named Kotlin callable reference")
            provenReferenceNames += nameLocation
        }
        if (callableReference.findAll(source.content).any { match ->
                !ignoredMatch(path, match.range) && namedLocation(match.groups[1]!!.range.first) !in provenReferenceNames
            }
        ) {
            return refuse("kotlin.safeDeleteCallableReferenceUnsupported", "The private Kotlin $kind has an unproven callable-reference occurrence")
        }
        val hasSurvivingUsage = compiler.usages.any { usage ->
            usage.targetId == selected.id && !removedWithFunction(usage.location)
        }
        if (hasSurvivingUsage) {
            return refuse(if (property) "kotlin.safeDeletePropertyReferencesExist" else "kotlin.safeDeleteReferencesExist",
                "The private Kotlin $kind has compiler-proven usages")
        }
        if (property && !declaration.hasSafeDeleteConstantInitializer) {
            return refuse("kotlin.safeDeleteInitializerUnproven", "The property initializer may affect execution")
        }
        if (!completeNames(saved, compiler, selected.name, path.takeIf { testScope }, cancellation,
                provenReferenceNames, ::ignoredMatch)
        ) return incomplete()

        return createPlan(selected.name, kind, range, selected.id,
            declaration.jvmOwner.takeIf { property && propertyKind?.isTopLevel == true })

    }

    private fun startAfterLeadingComments(
        text: String,
        declarationStart: SourcePosition,
        nameStart: SourcePosition,
        comments: List<IntRange>,
    ): SourcePosition {
        var offset = TextEdits.offsetOf(text, declarationStart)
        var index = comments.binarySearchBy(offset) { it.first }
        if (index < 0) return declarationStart
        val limit = TextEdits.offsetOf(text, nameStart)
        while (index < comments.size) {
            val comment = comments[index]
            if (comment.first != offset || comment.last >= limit) break
            offset = comment.last + 1
            while (offset < limit && text[offset].isWhitespace()) offset++
            index++
        }
        return TextEdits.rangeForOffset(text, offset, 0).start
    }

    private fun deletionRange(text: String, declaration: SourceRange): SourceRange {
        fun horizontalWhitespace(character: Char?) = character == ' ' || character == '\t'
        val start = TextEdits.offsetOf(text, declaration.start)
        val end = TextEdits.offsetOf(text, declaration.end)
        var following = end
        while (horizontalWhitespace(text.getOrNull(following))) following++
        if (text.getOrNull(following) == ';') {
            following++
            while (horizontalWhitespace(text.getOrNull(following))) following++
            return TextEdits.rangeForOffset(text, start, following - start)
        }
        var previous = start
        while (horizontalWhitespace(text.getOrNull(previous - 1))) previous--
        if (text.getOrNull(previous - 1) == ';') {
            previous--
            while (horizontalWhitespace(text.getOrNull(previous - 1))) previous--
            return TextEdits.rangeForOffset(text, previous, end - previous)
        }
        return declaration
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
        provenReferenceNames: Set<SourceLocation>,
        ignoredMatch: (Path, IntRange) -> Boolean,
    ): Boolean {
        val known = (compiler.symbols?.symbols.orEmpty().map { it.location } + compiler.usages.map { it.location } +
            provenReferenceNames).toSet()
        val token = Regex("(?<![\\p{L}\\p{M}\\p{N}_])" + Regex.escape(name) + "(?![\\p{L}\\p{M}\\p{N}_])")
        var inspected = 0L
        for (file in snapshot.trackedFiles) {
            // Other saved Kotlin source files cannot access the selected private declaration.
            if (testFile != null && file.path != testFile && file.languageId == "kotlin" && file.path.toString().endsWith(".kt")) continue
            inspected += file.content.length
            if (inspected > MAX_INSPECTED_CHARACTERS || cancellation.isCancellationRequested()) return false
            for (match in token.findAll(file.content)) {
                if (ignoredMatch(file.path, match.range)) continue
                val location = SourceLocation(file.path, TextEdits.rangeForOffset(file.content, match.range.first, name.length))
                if (location !in known) return false
            }
        }
        return true
    }

    private fun insideOrdinaryComment(occurrence: IntRange, comments: List<IntRange>): Boolean {
        val containing = comments.binarySearch { comment ->
            when {
                comment.last < occurrence.first -> -1
                comment.first > occurrence.first -> 1
                else -> 0
            }
        }
        return containing >= 0 && occurrence.last <= comments[containing].last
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
        compiler.typeAliasBindings.forEach { alias ->
            val identity = "${alias.location.path}#${alias.name}"
            addBound("typeAliasDeclaration", identity, alias.location)
            alias.references.forEach { addBound("typeAliasUsage", identity, it) }
        }
        compiler.callableReferences.orEmpty().forEach { reference ->
            reference.targetId?.let { addBound("callableReference", it.value, reference.location) }
        }
        compiler.externalTypeUsages.forEach { addBound("externalType", it.jvmBinaryName, it.location) }
        compiler.externalCallableUsages.forEach { addBound("externalCallable", "${it.jvmOwner}#${it.callableName}${it.jvmDescriptor}", it.location) }
    }
}
