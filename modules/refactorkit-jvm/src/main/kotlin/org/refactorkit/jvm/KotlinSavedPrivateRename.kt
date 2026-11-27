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
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerPropertyAccess
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinPlainPropertyKind
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path
import java.security.MessageDigest

enum class KotlinSavedPublicJvmTargetKind(val protocolId: String) { FUNCTION("function"), TYPE("type") }

sealed interface KotlinSavedPrivateRenameResult {
    data class Ready(
        val plan: PatchPlan,
        val diagnosticsGate: DiagnosticsGate,
        val editedTokens: Int,
        val testJavaEvidence: MixedKotlinJavaEvidence?,
        val publicJvmTargetKind: KotlinSavedPublicJvmTargetKind? = null,
        val privatePropertyKind: KotlinPlainPropertyKind? = null,
        val provenReadWriteTokenCount: Int = 0,
    ) : KotlinSavedPrivateRenameResult
    data class Refused(val code: String, val message: String) : KotlinSavedPrivateRenameResult
}

/** Snapshot-bound managed rename of file-private Kotlin declarations and their lexical bindings. */
object KotlinSavedPrivateRename {
    const val PUBLIC_JVM_TYPE_CAPABILITY = "kotlinSavedPublicJvmTypeCursorRename"
    const val PUBLIC_JVM_TYPE_APPLY_CAPABILITY = "kotlinSavedPublicJvmTypeRenameVerifiedApply"
    const val PUBLIC_JVM_CAPABILITY = "kotlinSavedPublicJvmFunctionCursorRename"
    const val PUBLIC_JVM_APPLY_CAPABILITY = "kotlinSavedPublicJvmFunctionRenameVerifiedApply"
    const val CAPABILITY = "kotlinSavedPrivateCursorRename"
    const val TEST_CAPABILITY = "kotlinSavedTestPrivateCursorRename"
    const val TEST_APPLY_CAPABILITY = "kotlinSavedTestPrivateRenameVerifiedApply"
    const val LOCAL_VARIABLE_CAPABILITY = "kotlinSavedLocalVariableCursorRename"
    const val PARAMETER_CAPABILITY = "kotlinSavedParameterCursorRename"
    const val TEST_PARAMETER_CAPABILITY = "kotlinSavedTestParameterCursorRename"
    const val TEST_LOCAL_VARIABLE_CAPABILITY = "kotlinSavedTestLocalVariableCursorRename"
    const val PROPERTY_CAPABILITY = "kotlinSavedPrivateTopLevelPropertyCursorRename"
    const val TEST_PROPERTY_CAPABILITY = "kotlinSavedTestPrivateTopLevelPropertyCursorRename"
    const val READ_WRITE_PROPERTY_CAPABILITY = "kotlinSavedPrivateTopLevelReadWritePropertyCursorRename"
    const val TEST_READ_WRITE_PROPERTY_CAPABILITY = "kotlinSavedTestPrivateTopLevelReadWritePropertyCursorRename"
    const val MEMBER_PROPERTY_CAPABILITY = "kotlinSavedPrivateMemberPropertyCursorRename"
    const val TEST_MEMBER_PROPERTY_CAPABILITY = "kotlinSavedTestPrivateMemberPropertyCursorRename"
    const val READ_WRITE_PROPERTY_APPLY_CAPABILITY = "kotlinSavedPrivateTopLevelReadWritePropertyRenameVerifiedApply"
    const val TEST_READ_WRITE_PROPERTY_APPLY_CAPABILITY = "kotlinSavedTestPrivateTopLevelReadWritePropertyRenameVerifiedApply"
    const val MEMBER_PROPERTY_APPLY_CAPABILITY = "kotlinSavedPrivateMemberPropertyRenameVerifiedApply"
    const val TEST_MEMBER_PROPERTY_APPLY_CAPABILITY = "kotlinSavedTestPrivateMemberPropertyRenameVerifiedApply"
    const val REBIND_CAPABILITY = "kotlinSavedPrivateRenameLeaseRebind"
    const val TOOLCHAIN_ATTRIBUTE = "kotlinSavedPrivateRenameToolchain"
    private const val GATE = "kotlin-saved-private-function-rename-v1"
    private const val OPERATION = "renameSymbol"
    private val identifier = Regex("[A-Za-z_][A-Za-z0-9_]{0,127}")
    private val plainPrivateHeader = Regex("""private\s+fun\s+""")
    private val fileAnnotation = Regex("""@\s*file\s*:""")
    private val directCall = Regex("""\s*\(""")
    private val keywords = setOf(
        "_", "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface",
        "is", "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias",
        "typeof", "val", "var", "when", "while",
    )

    fun preview(
        context: JavaBoundContext,
        path: Path,
        cursor: SourcePosition,
        newName: String,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        acceptExternalConsumerRisk: Boolean = false,
    ): KotlinSavedPrivateRenameResult {
        val before = context.snapshot
        val text = kotlinSource(before, path) ?: return unsupported()
        val line = text.splitToSequence('\n').drop(cursor.line).firstOrNull()?.removeSuffix("\r") ?: return unsupported()
        if (cursor.character >= line.length) return unsupported()
        if (!identifier.matches(newName) || newName in keywords) return refused(
            "kotlin.renameTargetInvalid", "Choose a non-keyword Kotlin identifier",
        )
        val catalogue = compile(context, before, path, toolchain, cancellation) ?: return unavailable()
        val testScope = catalogue.testScope
        val indexed = selectedSymbol(catalogue.compiler, path, cursor, allowPublicConstructor = testScope == null)
        val captureLocalVariables = indexed == null
        val compiler = if (captureLocalVariables) {
            compile(context, before, path, toolchain, cancellation, captureLocalVariables = true)?.compiler ?: return unavailable()
        } else catalogue.compiler
        val selection = indexed ?: selectedSymbol(compiler, path, cursor)
        val mainClass = selection?.kind == Symbol.Kind.CLASS && testScope == null
        if (selection == null || (!mainClass && selection.kind !in setOf(
                Symbol.Kind.FUNCTION, Symbol.Kind.PARAMETER, Symbol.Kind.VARIABLE, Symbol.Kind.PROPERTY,
            ))
        ) {
            return if (testScope == null) unsupported() else refused(
                "kotlin.renameTestTargetUnsupported",
                "Select a private top-level function or property, a value parameter, a simple local val or var, or a proven reference in saved Kotlin TEST",
            )
        }
        val evidence = compiler.declarations[selection.id] ?: return unavailable()
        val publicJvmTarget = when (selection.kind) {
            Symbol.Kind.CLASS -> evidence.isTopLevelDeclaration
            Symbol.Kind.FUNCTION -> evidence.isTopLevelFunction
            else -> false
        }
        if (testScope == null && publicJvmTarget && evidence.visibility == KotlinDeclarationVisibility.PUBLIC) {
            return KotlinSavedPublicJvmRename.preview(
                context, selection, evidence, newName, acceptExternalConsumerRisk, toolchain, cancellation,
            )
        }
        if (selection.kind == Symbol.Kind.CLASS) return unsupported()
        if (evidence.visibility != KotlinDeclarationVisibility.PRIVATE) return refused(
            "kotlin.renameVisibilityUnsupported", "Saved-cursor rename requires a file-private Kotlin declaration or a supported lexical binding",
        )
        if (selection.location.path != path || before.owningBuildSourceRoots(path).any { it.generated }) return unsupported()
        val propertyKind = if (selection.kind == Symbol.Kind.PROPERTY) {
            evidence.plainPropertyKind?.takeIf { it !in setOf(KotlinPlainPropertyKind.CONSTRUCTOR, KotlinPlainPropertyKind.MUTABLE_CONSTRUCTOR) &&
                evidence.jvmName == selection.name &&
                !fileAnnotation.containsMatchIn(text) } ?: return refused(
                "kotlin.renamePropertyUnsupported", "Select a private Kotlin val or var at top level or in a class body, with an initializer and implicit accessors",
            )
        } else null
        if (selection.kind != Symbol.Kind.VARIABLE && propertyKind == null) {
            val function = if (selection.kind == Symbol.Kind.FUNCTION) selection else {
                declaringFunction(compiler, selection, evidence) ?: return unsupported()
            }
            val functionEvidence = compiler.declarations[function.id] ?: return unavailable()
            if (!plainFunction(function, functionEvidence, text)) return unsupported()
            if (selection.kind == Symbol.Kind.PARAMETER) {
                val callableReference = Regex("::\\s*${Regex.escape(function.name)}\\b")
                val functionToken = token(function.name)
                if (before.trackedFiles.any { source ->
                    if (isKotlinSource(source.languageId, source.path)) callableReference.containsMatchIn(source.content)
                    else functionToken.containsMatchIn(source.content)
                }) return incomplete()
            }
        }
        val bindingPath = path.takeIf { testScope != null || propertyKind != null }
        val oldName = selection.name
        if (oldName == newName) return refused("kotlin.renameNoChange", "Kotlin rename target is unchanged")
        val newToken = token(newName)
        val oldToken = token(oldName)
        val nameCollision = if (bindingPath != null) newToken.containsMatchIn(text)
        else before.trackedFiles.any { newToken.containsMatchIn(it.content) }
        if (nameCollision) return refused("kotlin.renameConflict", "The new Kotlin name already occurs in an input of the rename scope")
        if (before.trackedFiles.any { !isKotlinSource(it.languageId, it.path) && oldToken.containsMatchIn(it.content) }) {
            return refused("kotlin.renameCrossLanguageIncomplete", "A tracked input outside Kotlin contains a potential consumer")
        }
        val oldBindings = bindings(before, compiler, oldName, bindingPath) ?: return incomplete()
        val locations = oldBindings.filterValues { it == selection.id }.keys
        val usages = locations - selection.location
        if (selection.location !in locations || usages.any { it.path != path } ||
            (selection.kind == Symbol.Kind.FUNCTION && usages.any { !isDirectCall(it, path, text) })
        ) return incomplete()

        val propertyAccesses = propertyKind?.let { kind ->
            propertyAccessesForRename(compiler, selection.id, kind)?.takeIf { it.keys == usages } ?: return incomplete()
        }
        val sorted = locations.sortedBy { it.range.start }
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, sorted.map { TextEdit(it.range, newName) })))
        val staged = WorkspaceEditSimulator.apply(before, edit)
        val stagedText = checkNotNull(kotlinSource(staged, path))
        val edits = sorted.map { TextEdits.offsetOf(text, it.range.start) }
        fun moved(location: SourceLocation, length: Int): SourceLocation {
            if (location.path != path) return location
            val offset = TextEdits.offsetOf(text, location.range.start)
            val index = edits.binarySearch(offset)
            val preceding = if (index >= 0) index else -index - 1
            return SourceLocation(path, TextEdits.rangeForOffset(stagedText, offset + preceding * (newName.length - oldName.length), length))
        }

        val after = compile(context, staged, path, toolchain, cancellation, captureLocalVariables)
            ?.takeIf { it.testScope == testScope }?.compiler ?: return unavailable()
        val renamedLocation = moved(selection.location, newName.length)
        val renamed = after.symbols?.symbols?.singleOrNull {
            it.kind == selection.kind && it.name == newName && it.location == renamedLocation
        } ?: return incomplete()
        val renamedEvidence = after.declarations[renamed.id] ?: return incomplete()
        val changesJvmName = selection.kind == Symbol.Kind.FUNCTION || propertyKind != null
        val expectedJvmName = if (changesJvmName) newName else evidence.jvmName
        if (renamedEvidence.visibility != evidence.visibility || renamedEvidence.jvmName != expectedJvmName ||
            evidence.jvmOwner != renamedEvidence.jvmOwner || evidence.jvmDescriptor != renamedEvidence.jvmDescriptor ||
            evidence.plainPropertyKind != renamedEvidence.plainPropertyKind ||
            (!changesJvmName && renamed.id != selection.id)
        ) return incomplete()
        val expectedOld = oldBindings.filterValues { it != selection.id }.mapKeys { moved(it.key, oldName.length) }
        val expectedNew = sorted.associate { moved(it, newName.length) to renamed.id }
        val stagedAccesses = propertyAccesses?.mapKeys { moved(it.key, newName.length) }
        if (bindings(staged, after, oldName, bindingPath) != expectedOld ||
            bindings(staged, after, newName, bindingPath) != expectedNew ||
            (propertyKind != null && propertyAccessesForRename(after, renamed.id, propertyKind) != stagedAccesses)
        ) return incomplete()

        val editHash = WorkspaceEditIdentity.sha256(edit)
        val evidenceHash = sha256(listOfNotNull(
            context.view.contextHash, before.hash, staged.hash, selection.id.value, editHash, testScope?.mainClasspathHash,
        ))
        val lease = OperationAuthorityLease(
            kind = GATE, operation = OPERATION, snapshotHash = before.hash, evidenceHash = evidenceHash,
            workspaceEditSha256 = editHash, requiredClasspathEvidence = before.classpathEvidence.distinctBy { it.path.normalize() to it.kind },
            attributes = mapOf(
                "javaContextHash" to context.view.contextHash,
                "javaContextSchemaVersion" to context.contextSchemaVersion,
                TOOLCHAIN_ATTRIBUTE to toolchain.provenance.projectionHash,
            ) + (if (testScope != null || propertyKind != null) KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(before) else emptyMap()),
        )
        val gate = DiagnosticsGate.authoritative(GATE, AuthoritativeDiagnosticsProvider { candidate ->
            context.authority.requireCurrent()
            val replay = compile(context, candidate, path, toolchain, SemanticCancellationToken.NONE, captureLocalVariables)
                ?.takeIf { it.testScope == testScope }?.compiler
            val proven = replay != null && when (candidate.hash) {
                before.hash -> bindings(candidate, replay, oldName, bindingPath) == oldBindings &&
                    bindings(candidate, replay, newName, bindingPath) == emptyMap<SourceLocation, SymbolId>() &&
                    (propertyKind == null || propertyAccessesForRename(replay, selection.id, propertyKind) == propertyAccesses)
                staged.hash -> bindings(candidate, replay, oldName, bindingPath) == expectedOld &&
                    bindings(candidate, replay, newName, bindingPath) == expectedNew &&
                    (propertyKind == null || propertyAccessesForRename(replay, renamed.id, propertyKind) == stagedAccesses)
                else -> false
            }
            context.authority.requireCurrent()
            // Missing binding proof is an authority failure. It cannot be treated
            // as a baseline diagnostic that the same staged diagnostic may cancel.
            check(proven) { "kotlin.renameEvidenceChanged: Kotlin rename bindings no longer match the preview" }
            AuthoritativeDiagnosticsEvaluation(candidate, emptyList())
        })
        return KotlinSavedPrivateRenameResult.Ready(PatchPlan(
            operation = OPERATION, status = PatchStatus.PREVIEW, snapshotHash = before.hash, confidence = 1.0,
            requiresUserApproval = true, summary = "Rename private Kotlin ${selection.kind.name.lowercase()} '$oldName' to '$newName' across ${sorted.size} proven tokens.",
            workspaceEdit = edit, affectedFiles = edit.affectedFiles(), riskLevel = RiskLevel.MEDIUM,
            evidence = RefactoringEvidence.NATIVE_AST, authorityLease = lease,
        ), gate, sorted.size, testScope?.javaEvidence, privatePropertyKind = propertyKind,
            provenReadWriteTokenCount = propertyAccesses?.values?.count { it == KotlinCompilerPropertyAccess.READ_WRITE } ?: 0,
        )
    }

    private data class TestScope(val javaEvidence: MixedKotlinJavaEvidence, val mainClasspathHash: String)
    private data class Compilation(val compiler: KotlinCompilerDiagnosticsResult.Available, val testScope: TestScope?)

    private fun compile(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        path: Path,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        captureLocalVariables: Boolean = false,
    ): Compilation? {
        if (snapshot.workspace != context.snapshot.workspace || snapshot.buildModels != context.snapshot.buildModels ||
            snapshot.classpathEvidence != context.snapshot.classpathEvidence
        ) return null
        val result = MixedKotlinReadService.analyzeDraft(context, snapshot, path, toolchain, cancellation,
            captureLocalVariables, testEditorDocuments = setOf(path),
        ) as? MixedKotlinReadResult.Available ?: return null
        val compiler = result.compiler as? KotlinCompilerDiagnosticsResult.Available ?: return null
        if (compiler.attestation.process == null || compiler.symbols == null || compiler.symbolFailure != null ||
            compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
        ) return null
        val testScope = if (result.testMainClasses == null) null else {
            val classpath = compiler.attestation.ephemeralClasspathHash.takeIf(String::isNotBlank) ?: return null
            TestScope(result.javaEvidence, classpath)
        }
        return Compilation(compiler, testScope)
    }

    private fun selectedSymbol(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        point: SourcePosition,
        allowPublicConstructor: Boolean = false,
    ): Symbol? {
        fun matches(location: SourceLocation) = location.path == path && point >= location.range.start && point < location.range.end
        val symbols = compiler.symbols?.symbols.orEmpty()
        val byId = symbols.associateBy { it.id }
        fun usageTarget(id: SymbolId): SymbolId {
            val constructor = byId[id]?.takeIf { allowPublicConstructor && it.kind == Symbol.Kind.CONSTRUCTOR } ?: return id
            val evidence = compiler.declarations[id]?.takeIf {
                it.visibility == KotlinDeclarationVisibility.PUBLIC && it.jvmName == "<init>" && it.jvmDescriptor in setOf("()V", "(I)V")
            } ?: return id
            return symbols.singleOrNull { candidate ->
                val type = compiler.declarations[candidate.id]
                candidate.kind == Symbol.Kind.CLASS && candidate.location.path == constructor.location.path &&
                    type?.visibility == KotlinDeclarationVisibility.PUBLIC && type.isTopLevelDeclaration && type.jvmIdentity == evidence.jvmOwner
            }?.id ?: id
        }
        val matches = symbols.filter { matches(it.location) }.map { it.id } +
            compiler.usages.filter { matches(it.location) }.map { usageTarget(it.targetId) }
        return matches.distinct().singleOrNull()?.let(byId::get)
    }

    private fun propertyAccessesForRename(
        compiler: KotlinCompilerDiagnosticsResult.Available, id: SymbolId, kind: KotlinPlainPropertyKind,
    ): Map<SourceLocation, KotlinCompilerPropertyAccess>? {
        val callableReferences = compiler.callableReferences ?: return null
        if (compiler.declarations[id]?.plainPropertyKind != kind ||
            callableReferences.any { it.targetId == id }
        ) return null
        val accesses = mutableMapOf<SourceLocation, KotlinCompilerPropertyAccess>()
        for (usage in compiler.usages.filter { it.targetId == id }) {
            val access = if (kind.isMutable) usage.propertyAccess else KotlinCompilerPropertyAccess.READ
            when (access) {
                KotlinCompilerPropertyAccess.READ, KotlinCompilerPropertyAccess.WRITE -> Unit
                KotlinCompilerPropertyAccess.READ_WRITE -> if (kind != KotlinPlainPropertyKind.MUTABLE_TOP_LEVEL) return null
                else -> return null
            }
            if (accesses.put(usage.location, access) != null) return null
        }
        return accesses.takeIf { callableReferences.none { it.targetId == null && it.location in accesses } }
    }

    private fun declaringFunction(
        compiler: KotlinCompilerDiagnosticsResult.Available, parameter: Symbol, evidence: KotlinCompilerDeclarationEvidence,
    ): Symbol? = compiler.symbols?.symbols?.singleOrNull { function ->
        val declaration = compiler.declarations[function.id]
        function.kind == Symbol.Kind.FUNCTION && function.location.path == parameter.location.path &&
            declaration?.jvmOwner == evidence.jvmOwner && declaration.jvmName == evidence.jvmName &&
            declaration.jvmDescriptor == evidence.jvmDescriptor.substringBeforeLast('@')
    }

    internal fun plainFunction(symbol: Symbol, evidence: KotlinCompilerDeclarationEvidence, text: String): Boolean {
        if (!identifier.matches(symbol.name) || !evidence.isTopLevelFunction || evidence.hasExtensionReceiver ||
            evidence.isSuspendFunction || evidence.hasJvmNameEffect || evidence.jvmName != symbol.name || fileAnnotation.containsMatchIn(text)
        ) return false
        val declaration = evidence.declarationRange ?: return false
        val start = TextEdits.offsetOf(text, declaration.start)
        val name = TextEdits.offsetOf(text, symbol.location.range.start)
        return start <= name && plainPrivateHeader.matches(text.substring(start, name))
    }

    private fun bindings(
        snapshot: ProjectSnapshot, compiler: KotlinCompilerDiagnosticsResult.Available, name: String, bindingPath: Path?,
    ): Map<SourceLocation, SymbolId>? {
        val known = (compiler.symbols?.symbols.orEmpty().filter { it.name == name }.map { it.location to it.id } +
            compiler.usages.map { it.location to it.targetId }).groupBy({ it.first }, { it.second })
        val token = token(name)
        val result = mutableMapOf<SourceLocation, SymbolId>()
        // A proven file-private top-level declaration cannot have a Kotlin consumer outside its own file.
        for (source in snapshot.files.filter { isKotlinSource(it.languageId, it.path) &&
            (bindingPath == null || it.path == bindingPath) }) {
            for (match in token.findAll(source.content)) {
                val location = SourceLocation(source.path, TextEdits.rangeForOffset(source.content, match.range.first, name.length))
                result[location] = known[location]?.distinct()?.singleOrNull() ?: return null
            }
        }
        return result
    }

    private fun isDirectCall(location: SourceLocation, path: Path, text: String): Boolean =
        location.path == path && directCall.matchAt(text, TextEdits.offsetOf(text, location.range.end)) != null

    private fun kotlinSource(snapshot: ProjectSnapshot, path: Path): String? =
        snapshot.files.singleOrNull { it.path == path && isKotlinSource(it.languageId, path) }?.content

    private fun isKotlinSource(languageId: String, path: Path) = languageId == "kotlin" && path.toString().endsWith(".kt")

    private fun token(name: String) = Regex("(?<![\\p{L}\\p{M}\\p{N}_])${Regex.escape(name)}(?![\\p{L}\\p{M}\\p{N}_])")

    private fun sha256(parts: List<String>) = MessageDigest.getInstance("SHA-256")
        .digest(parts.joinToString("\u0000").toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun incomplete() = refused("kotlin.renameReferenceCompletenessUnavailable", "A Kotlin name occurrence or binding could not be proven")
    private fun unavailable() = refused("kotlin.renameEvidenceUnavailable", "An error-free compiler result with bound Kotlin declarations is required")
    private fun unsupported() = refused("kotlin.renameCursorUnsupported", "Select a file-private top-level Kotlin function or property, a value parameter, a simple local val or var, or a proven reference in the same saved file")
    private fun refused(code: String, message: String) = KotlinSavedPrivateRenameResult.Refused(code, message)
}
