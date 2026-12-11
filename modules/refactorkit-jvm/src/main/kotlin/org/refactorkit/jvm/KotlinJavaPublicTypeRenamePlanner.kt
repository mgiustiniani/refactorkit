package org.refactorkit.jvm

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticCategory
import org.refactorkit.core.DiagnosticEvidence
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceRange
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceFile
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
import org.refactorkit.java.JdtJavaSemanticAnalyzer
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerPropertyAccess
import org.refactorkit.kotlin.KotlinCompilerSymbolsResult
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.kotlin.KotlinPlainPropertyKind
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.zip.ZipFile

/** First shared-JVM mutation row: a public top-level Kotlin type used by Java. */
class KotlinJavaPublicTypeRenamePlanner(
    private val kotlin: KotlinLanguageAdapter,
    private val java: JdtJavaSemanticAnalyzer = JdtJavaSemanticAnalyzer(),
) {
    /** Combined K2/JDT diagnostics gate for mixed plans produced by this planner. */
    fun diagnostics(snapshot: ProjectSnapshot): List<Diagnostic> = when (val evidence = analyzeMixed(snapshot)) {
        is MixedEvidence.Available -> evidence.kotlin.diagnostics + javaDiagnostics(evidence.java)
        is MixedEvidence.Refused -> listOf(Diagnostic(
            message = evidence.message,
            severity = Diagnostic.Severity.ERROR,
            code = evidence.code,
            evidence = DiagnosticEvidence.COMPILER,
            category = DiagnosticCategory.SAFETY,
        ))
    }

    fun preview(
        snapshot: ProjectSnapshot,
        symbolId: SymbolId,
        newName: String,
        acceptExternalConsumerRisk: Boolean = false,
    ): PatchPlan {
        if (!IDENTIFIER.matches(newName) || newName in KEYWORDS) return refused(
            snapshot, "jvm.renameTargetInvalid", "Shared JVM rename target is not a safe non-keyword JVM identifier",
        )
        if (snapshot.files.none { it.languageId == "java" }) return refused(
            snapshot, "jvm.renameMixedSnapshotRequired", "Shared JVM rename requires Java and Kotlin sources",
        )
        val symbols = when (val result = kotlin.compilerSymbols(snapshot)) {
            is KotlinCompilerSymbolsResult.Available -> result
            is KotlinCompilerSymbolsResult.Refused -> return refused(snapshot, result.reason.code ?: "jvm.renameEvidenceUnavailable", result.reason.message)
            is KotlinCompilerSymbolsResult.Error -> return refused(snapshot, result.failure.code ?: "jvm.renameEvidenceUnavailable", result.failure.message)
        }
        val target = symbols.index.symbols.singleOrNull { it.id == symbolId }
            ?: return refused(snapshot, "jvm.renameTargetMissing", "Kotlin target is absent from the attested declaration catalogue")
        val declaration = symbols.declarations[target.id]
            ?: return refused(snapshot, "jvm.renameIdentityUnavailable", "Kotlin target lacks JVM declaration evidence")
        val supportedType = target.kind in TYPE_KINDS && declaration.jvmIdentity == declaration.jvmOwner &&
            declaration.jvmDescriptor.isEmpty() && '$' !in declaration.jvmIdentity
        val supportedFunction = target.kind == Symbol.Kind.FUNCTION && '$' !in declaration.jvmOwner &&
            declaration.jvmDescriptor.startsWith("(") &&
            declaration.jvmIdentity == "${declaration.jvmOwner}#${target.name}${declaration.jvmDescriptor}"
        if (declaration.visibility != KotlinDeclarationVisibility.PUBLIC || (!supportedType && !supportedFunction)) {
            return refused(
                snapshot, "jvm.renamePublicDeclarationUnsupported",
                "Initial shared JVM rename requires a public top-level Kotlin type or one non-overloaded direct JVM function",
            )
        }
        if (!acceptExternalConsumerRisk) return refused(
            snapshot, "jvm.renameExternalConsumerApprovalRequired",
            "Public JVM rename requires explicit acceptance of unknown external-consumer risk",
        )
        if (newName == target.name) return refused(snapshot, "jvm.renameNoChange", "Shared JVM rename target is unchanged")
        if (symbols.index.symbols.any { it.id != target.id && it.name == newName }) return refused(
            snapshot, "jvm.renameConflict", "Shared JVM rename target collides with an existing Kotlin declaration",
        )
        if (snapshot.owningBuildSourceRoots(target.location.path).any { it.generated }) return refused(
            snapshot, "jvm.renameGeneratedSource", "Shared JVM rename target belongs to generated source",
        )
        dynamicRisk(snapshot, target.name)?.let { return refused(snapshot, "jvm.renameDynamicReference", it) }
        if (supportedFunction) {
            val callableReference = Regex("::\\s*${Regex.escape(target.name)}\\b")
            val unsupportedModifier = Regex("\\b(?:operator|infix|override)\\s+fun\\s+${Regex.escape(target.name)}\\b")
            if (snapshot.files.filter { it.languageId == "kotlin" }.any {
                    callableReference.containsMatchIn(it.content) || unsupportedModifier.containsMatchIn(it.content)
                }) return refused(
                snapshot, "jvm.renameReferenceCompletenessUnavailable",
                "Callable references or unsupported Kotlin function shapes prevent complete shared JVM rename",
            )
        }

        val beforeEvidence = analyzeMixed(snapshot)
        val before = when (beforeEvidence) {
            is MixedEvidence.Available -> beforeEvidence
            is MixedEvidence.Refused -> return refused(snapshot, beforeEvidence.code, beforeEvidence.message)
        }
        if (before.kotlin.diagnostics.any { it.severity == Diagnostic.Severity.ERROR } || before.java.warnings.isNotEmpty()) return refused(
            snapshot, "jvm.renameBaselineIncomplete", "Initial shared JVM rename requires a clean K2 and JDT baseline",
            before.kotlin.diagnostics + javaDiagnostics(before.java),
        )
        val javaUses = before.java.bindingUses.filter {
            if (supportedType) it.symbolQualifiedName == declaration.jvmIdentity
            else it.symbolQualifiedName?.startsWith("${declaration.jvmOwner}#${target.name}(") == true
        }
            .distinctBy { Triple(it.path.normalize(), it.sourceRange.start, it.sourceRange.end) }
        if (javaUses.isEmpty()) return refused(
            snapshot, "jvm.renameCrossLanguageReferenceMissing", "JDT found no Java binding use for the Kotlin binary identity",
        )
        val locations = (listOf(target.location) + symbols.usages.filter { it.targetId == target.id }.map { it.location } +
            javaUses.map { SourceLocation(it.path, it.sourceRange) })
            .distinct().sortedWith(compareBy({ it.path.toString() }, { it.range.start.line }, { it.range.start.character }))
        if (locations.any { snapshot.owningBuildSourceRoots(it.path).any { owner -> owner.generated } }) return refused(
            snapshot, "jvm.renameGeneratedSource", "Shared JVM rename reference belongs to generated source",
        )
        if (locations.any { location ->
                val source = snapshot.files.singleOrNull { it.path.normalize() == location.path.normalize() } ?: return@any true
                selectedText(source.content, location) != target.name
            }) return refused(snapshot, "jvm.renameRangeInvalid", "Shared JVM evidence contains an invalid exact token")

        val edit = renameEdit(locations, newName)
        val staged = runCatching { WorkspaceEditSimulator.apply(snapshot, edit) }.getOrElse {
            return refused(snapshot, "jvm.renamePreviewInvalid", it.message ?: "Shared JVM preview is invalid")
        }
        val afterEvidence = analyzeMixed(staged)
        val after = when (afterEvidence) {
            is MixedEvidence.Available -> afterEvidence
            is MixedEvidence.Refused -> return refused(snapshot, afterEvidence.code, afterEvidence.message)
        }
        val introduced = introducedDiagnostics(
            before.kotlin.diagnostics + javaDiagnostics(before.java),
            after.kotlin.diagnostics + javaDiagnostics(after.java),
        )
        if (introduced.isNotEmpty()) return refused(
            snapshot, "jvm.renameDiagnosticsRegression", "Shared JVM rename introduces ${introduced.size} compiler error(s)", introduced,
        )
        val renamedIdentity = if (supportedType) declaration.jvmIdentity.substringBeforeLast('.', "")
            .let { if (it.isEmpty()) newName else "$it.$newName" }
        else "${declaration.jvmOwner}#$newName("
        if (after.java.bindingUses.none {
                if (supportedType) it.symbolQualifiedName == renamedIdentity
                else it.symbolQualifiedName?.startsWith(renamedIdentity) == true
            }) return refused(
            snapshot, "jvm.renamePostImageIdentityMissing", "JDT did not resolve the renamed Kotlin binary identity in the staged snapshot",
        )
        return PatchPlan(
            operation = "renameSymbol", status = PatchStatus.PREVIEW, snapshotHash = snapshot.hash,
            confidence = 0.92, requiresUserApproval = true,
            summary = "Rename public Kotlin ${if (supportedType) "type" else "function"} '${target.name}' to '$newName' across ${locations.size} K2/JDT-proven token(s).",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit,
            diagnosticsBefore = before.kotlin.diagnostics + javaDiagnostics(before.java),
            diagnosticsAfterPreview = after.kotlin.diagnostics + javaDiagnostics(after.java),
            warnings = listOf("Public JVM API rename: unknown external consumers were explicitly accepted for this preview."),
            riskLevel = RiskLevel.HIGH, evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    internal data class SavedBindings(
        val declaration: SourceLocation,
        val kotlinUses: Set<SourceLocation>,
        val javaUses: Set<SourceLocation>,
        val constructorDescriptor: String?,
        val kotlinConstructors: Set<SourceLocation> = emptySet(),
        val javaConstructors: Set<SourceLocation> = emptySet(),
        val aliasedKotlinTypes: Set<SourceLocation> = emptySet(),
        val aliasedKotlinConstructors: Set<SourceLocation> = emptySet(),
        val kotlinHomonyms: Map<SourceLocation, SymbolId> = emptyMap(),
        val javaHomonyms: Map<SourceLocation, JdtJavaJvmIdentity> = emptyMap(),
        val preservedJavaCalls: Set<SourceLocation> = emptySet(),
    ) {
        val locations: Set<SourceLocation> get() = setOf(declaration) + kotlinUses + javaUses + kotlinConstructors + javaConstructors

        fun edit(newName: String): WorkspaceEdit = renameEdit(locations, newName)

        fun closes(snapshot: ProjectSnapshot, name: String): Boolean =
            snapshot.trackedFiles.flatMap { identifierOccurrences(it, name) }.toSet() == locations

        fun relocate(before: ProjectSnapshot, after: ProjectSnapshot, oldName: String, newName: String): SavedBindings {
            val old = before.files.associate { it.path to it.content }
            val updated = after.files.associate { it.path to it.content }
            val ordered = locations.groupBy { it.path }.mapValues { (_, uses) -> uses.sortedBy { it.range.start } }
            fun move(location: SourceLocation, edited: Boolean = true): SourceLocation {
                val index = ordered[location.path].orEmpty().binarySearchBy(location.range.start) { it.range.start }
                val preceding = if (index < 0) -index - 1 else index
                val source = old.getValue(location.path)
                val offset = TextEdits.offsetOf(source, location.range.start)
                val shift = preceding * (newName.length - oldName.length)
                val length = if (edited) newName.length else TextEdits.offsetOf(source, location.range.end) - offset
                return SourceLocation(location.path, TextEdits.rangeForOffset(updated.getValue(location.path), offset + shift, length))
            }
            return copy(
                declaration = move(declaration),
                kotlinUses = kotlinUses.map { move(it) }.toSet(),
                javaUses = javaUses.map { move(it) }.toSet(),
                kotlinConstructors = kotlinConstructors.map { move(it) }.toSet(),
                javaConstructors = javaConstructors.map { move(it) }.toSet(),
                aliasedKotlinTypes = aliasedKotlinTypes.map { move(it, edited = false) }.toSet(),
                aliasedKotlinConstructors = aliasedKotlinConstructors.map { move(it, edited = false) }.toSet(),
                kotlinHomonyms = kotlinHomonyms.mapKeys { move(it.key, edited = false) },
                javaHomonyms = javaHomonyms.mapKeys { move(it.key, edited = false) },
            )
        }
    }

    /**
     * Saved-cursor evidence for the closed, direct-call cell. An unmatched token in any
     * tracked input is a potential consumer, including sources outside the selected MAIN.
     */
    internal fun savedBindings(
        snapshot: ProjectSnapshot,
        scoped: ProjectSnapshot,
        identity: JdtJavaJvmIdentity,
    ): SavedBindings? {
        val evidence = freshMixed(scoped, identity.ownerBinaryName) ?: return null
        return savedBindings(snapshot, scoped, identity, evidence)
    }

    internal data class JavaFunctionSelection(
        val identity: JdtJavaJvmIdentity,
        val bindings: SavedBindings,
        val declarationKind: String,
    )

    internal fun savedFunctionAtJavaCall(
        snapshot: ProjectSnapshot,
        scoped: ProjectSnapshot,
        cursor: SourceLocation,
        includeOverloads: Boolean = false,
    ): JavaFunctionSelection? {
        val evidence = freshMixed(scoped) ?: return null
        fun selects(path: Path, range: SourceRange) =
            cursor.path == path && cursor.range.start >= range.start && cursor.range.start < range.end
        val identity = evidence.java.invocations.filter {
            !it.methodBindingRecovered && selects(it.path, it.nameRange)
        }.mapNotNull { it.methodJvmIdentity }.distinct().singleOrNull()?.takeIf {
            it.kind == JdtJavaJvmIdentityKind.CALLABLE && !it.memberName.startsWith("<")
        } ?: return null
        if (hasCompetingClass(scoped, identity.ownerBinaryName)) return null
        val ordinary = savedBindings(snapshot, scoped, identity, evidence)
        if (ordinary != null) return ordinary.takeIf { it.javaUses.any { use -> selects(use.path, use.range) } }
            ?.let { JavaFunctionSelection(identity, it, "top-level") }
        if (!includeOverloads) return null
        val target = evidence.kotlin.declarations.values.singleOrNull {
            it.jvmOwner == identity.ownerBinaryName && it.jvmName == identity.memberName && it.jvmDescriptor == identity.descriptor
        } ?: return null
        if (target.isTopLevelFunction && !target.hasExtensionReceiver && !target.isSuspendFunction) {
            val declaration = evidence.kotlin.symbols?.symbols.orEmpty().singleOrNull {
                it.kind == Symbol.Kind.FUNCTION && evidence.kotlin.declarations[it.id] == target
            } ?: return null
            val source = scoped.files.singleOrNull { it.path == declaration.location.path } ?: return null
            if (!plainPublicFunctionDeclaration(source.content, declaration, target, identity)) return null
            val location = evidence.java.bindingUses.filter {
                !it.recovered && !it.isImport && it.isKotlinBinaryOwner && it.jvmIdentity == identity &&
                    selects(it.path, it.sourceRange)
            }.map { SourceLocation(it.path, it.sourceRange) }.distinct().singleOrNull() ?: return null
            val callSource = scoped.files.singleOrNull { it.path == location.path } ?: return null
            if (!directFunctionCall(callSource.content, location, identity.memberName)) return null
            return JavaFunctionSelection(identity, SavedBindings(declaration.location, emptySet(), setOf(location), null), "top-level")
        }
        val extension = target.hasExtensionReceiver
        val overload = savedFunctionOverloadBindings(snapshot, scoped, identity, setOf(identity.memberName),
            extension, null, evidence, allowSuspend = target.isSuspendFunction) ?: return null
        if (overload.javaUses.none { selects(it.path, it.range) }) return null
        val kind = when {
            extension -> "top-level-extension"
            target.isTopLevelFunction -> "top-level"
            else -> "member"
        }
        return JavaFunctionSelection(identity, overload, kind)
    }

    internal fun savedTypeAtJavaReference(
        snapshot: ProjectSnapshot,
        scoped: ProjectSnapshot,
        cursor: SourceLocation,
    ): Pair<JdtJavaJvmIdentity, SavedBindings>? {
        val evidence = freshMixed(scoped) ?: return null
        fun selects(path: Path, range: SourceRange) =
            cursor.path == path && cursor.range.start >= range.start && cursor.range.start < range.end
        val types = evidence.java.bindingUses.filter {
            !it.recovered && it.isKotlinBinaryOwner && selects(it.path, it.sourceRange)
        }.mapNotNull { it.jvmIdentity?.takeIf { identity -> identity.kind == JdtJavaJvmIdentityKind.TYPE } }.distinct()
        val constructors = evidence.java.invocations.filter {
            !it.methodBindingRecovered && selects(it.path, it.nameRange)
        }.mapNotNull { it.methodJvmIdentity?.takeIf { identity -> identity.memberName == "<init>" } }.distinct()
        if (types.size > 1 || constructors.size > 1) return null
        val constructor = constructors.singleOrNull()
        val owner = constructor?.ownerBinaryName ?: types.singleOrNull()?.ownerBinaryName ?: return null
        if (types.any { it.ownerBinaryName != owner } || hasCompetingClass(scoped, owner)) return null
        val type = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
        val bindings = savedBindings(snapshot, scoped, type, evidence) ?: return null
        val proven = if (constructor == null) bindings.javaUses else {
            if (constructor.descriptor != bindings.constructorDescriptor) return null
            bindings.javaConstructors
        }
        if (proven.none { selects(it.path, it.range) }) return null
        return (constructor ?: type) to bindings
    }

    private fun savedBindings(
        snapshot: ProjectSnapshot,
        scoped: ProjectSnapshot,
        identity: JdtJavaJvmIdentity,
        evidence: MixedEvidence.Available,
    ): SavedBindings? {
        val type = identity.kind == JdtJavaJvmIdentityKind.TYPE
        val name = if (type) identity.ownerBinaryName.substringAfterLast('.') else identity.memberName
        val kind = if (type) Symbol.Kind.CLASS else Symbol.Kind.FUNCTION
        val symbols = evidence.kotlin.symbols?.symbols ?: return null
        val target = symbols.singleOrNull { it.kind == kind && it.name == name } ?: return null
        val declaration = evidence.kotlin.declarations[target.id] ?: return null
        if (declaration.visibility != KotlinDeclarationVisibility.PUBLIC || declaration.jvmOwner != identity.ownerBinaryName) return null
        if (type) {
            if (!declaration.isTopLevelDeclaration || declaration.jvmIdentity != identity.ownerBinaryName ||
                declaration.jvmDescriptor.isNotEmpty()
            ) return null
        }

        val constructors = if (type) symbols.filter {
            it.kind == Symbol.Kind.CONSTRUCTOR && evidence.kotlin.declarations[it.id]?.jvmOwner == identity.ownerBinaryName
        } else emptyList()
        val explicit = constructors.singleOrNull()
        val constructorDescriptor = when {
            !type -> null
            constructors.isEmpty() -> "()V"
            explicit != null && explicit.location.path == target.location.path -> {
                val binding = evidence.kotlin.declarations[explicit.id] ?: return null
                if (binding.visibility != KotlinDeclarationVisibility.PUBLIC || binding.jvmName != "<init>" ||
                    binding.jvmDescriptor !in setOf("()V", "(I)V")
                ) return null
                binding.jvmDescriptor
            }
            else -> return null
        }
        val sources = scoped.files.associate { it.path to it.content }
        val targetText = sources[target.location.path] ?: return null
        if (type) {
            val headerStart = declaration.declarationRange?.start ?: return null
            val header = targetText.substring(TextEdits.offsetOf(targetText, headerStart),
                TextEdits.offsetOf(targetText, target.location.range.start))
            if (!plainClassHeader.matches(header) || fileAnnotation.containsMatchIn(targetText)) return null
        } else if (!plainPublicFunctionDeclaration(targetText, target, declaration, identity)) return null

        fun kotlinUses(id: SymbolId) = evidence.kotlin.usages.filter { it.targetId == id }.map { it.location }.toSet()
        fun followsCall(location: SourceLocation, pattern: Regex): Boolean {
            val source = sources[location.path] ?: return false
            return pattern.matchAt(source, TextEdits.offsetOf(source, location.range.end)) != null
        }

        val kotlinUses = kotlinUses(target.id)
        val javaUses = evidence.java.bindingUses.filter {
            it.jvmIdentity == identity && it.isKotlinBinaryOwner && !it.recovered && (type || !it.isImport)
        }.map { SourceLocation(it.path, it.sourceRange) }.toSet()
        val bindings = if (constructorDescriptor == null) {
            directFunctionBindings(snapshot, target.location, kotlinUses, javaUses, name) ?: return null
        } else {
            val callPattern = if (constructorDescriptor == "()V") noArgumentCall else directCall
            val kotlinConstructors = if (explicit == null) kotlinUses.filter { followsCall(it, callPattern) }.toSet()
            else kotlinUses(explicit.id)
            val constructor = JdtJavaJvmIdentity(
                JdtJavaJvmIdentityKind.CALLABLE, identity.ownerBinaryName, "<init>", constructorDescriptor,
            )
            val javaConstructors = evidence.java.invocations.filter { !it.methodBindingRecovered && it.methodJvmIdentity == constructor }
                .map { SourceLocation(it.path, it.nameRange) }.toSet()
            if (kotlinConstructors.isEmpty() || javaConstructors.isEmpty() ||
                (kotlinConstructors + javaConstructors).any { !followsCall(it, callPattern) }
            ) return null
            val definedAliases = kotlinImportAliases(scoped, identity.ownerBinaryName, name, kotlinUses)
            fun isAlias(use: SourceLocation): Boolean {
                val alias = definedAliases[use.path] ?: return false
                return selectedText(sources.getValue(use.path), use) == alias.name
            }
            val kotlinTypes = kotlinUses - kotlinConstructors
            val aliasedTypes = kotlinTypes.filter(::isAlias).toSet()
            val aliasedConstructors = kotlinConstructors.filter(::isAlias).toSet()
            val aliasedBindings = (aliasedTypes + aliasedConstructors).groupBy { it.path }
            if (definedAliases.any { (path, alias) ->
                    val source = scoped.files.single { it.path == path }
                    identifierOccurrences(source, alias.name) != aliasedBindings[path].orEmpty().toSet() + alias.declaration
                }) return null
            SavedBindings(
                target.location, kotlinTypes - aliasedTypes, javaUses - javaConstructors,
                constructorDescriptor, kotlinConstructors - aliasedConstructors, javaConstructors,
                aliasedTypes, aliasedConstructors,
            )
        }
        if (type && (!bindings.closes(snapshot, name) || bindings.locations.any {
                selectedText(sources[it.path] ?: return null, it) != name
            })) return null
        return bindings
    }

    internal fun directFunctionBindings(
        snapshot: ProjectSnapshot,
        declaration: SourceLocation,
        kotlinUses: Set<SourceLocation>,
        javaUses: Set<SourceLocation>,
        name: String,
    ): SavedBindings? {
        if (kotlinUses.isEmpty() || javaUses.isEmpty()) return null
        val sources = snapshot.files.associate { it.path to it.content }
        if ((kotlinUses + javaUses).any { location ->
                val source = sources[location.path] ?: return null
                !directFunctionCall(source, location, name)
            }) return null
        return SavedBindings(declaration, kotlinUses, javaUses, null).takeIf { it.closes(snapshot, name) }
    }

    internal fun directFunctionCall(source: String, location: SourceLocation, name: String): Boolean =
        selectedText(source, location) == name &&
            directCall.matchAt(source, TextEdits.offsetOf(source, location.range.end)) != null

    internal fun plainPublicFunctionDeclaration(
        source: String, symbol: Symbol, declaration: KotlinCompilerDeclarationEvidence, identity: JdtJavaJvmIdentity,
        allowSuspend: Boolean = false,
    ): Boolean {
        if (declaration.visibility != KotlinDeclarationVisibility.PUBLIC || !declaration.isTopLevelFunction ||
            declaration.hasExtensionReceiver || !supportedSuspendShape(declaration, allowSuspend) || declaration.hasJvmNameEffect ||
            declaration.jvmOwner != identity.ownerBinaryName || declaration.jvmName != identity.memberName ||
            declaration.jvmDescriptor != identity.descriptor || fileAnnotation.containsMatchIn(source)
        ) return false
        val start = declaration.declarationRange?.start ?: return false
        val header = if (declaration.isSuspendFunction) publicSuspendHeader else plainPublicHeader
        return header.matches(source.substring(
            TextEdits.offsetOf(source, start), TextEdits.offsetOf(source, symbol.location.range.start),
        ))
    }

    internal fun savedFunctionOverloadBindings(
        snapshot: ProjectSnapshot,
        scoped: ProjectSnapshot,
        identity: JdtJavaJvmIdentity,
        names: Set<String>,
        extensionFunction: Boolean,
        fixedSourceName: String? = null,
        allowSuspend: Boolean = false,
    ): SavedBindings? {
        val evidence = freshMixed(scoped, identity.ownerBinaryName) ?: return null
        return savedFunctionOverloadBindings(
            snapshot, scoped, identity, names, extensionFunction, fixedSourceName, evidence, allowSuspend = allowSuspend,
        )
    }

    private fun savedFunctionOverloadBindings(
        snapshot: ProjectSnapshot,
        scoped: ProjectSnapshot,
        identity: JdtJavaJvmIdentity,
        names: Set<String>,
        extensionFunction: Boolean,
        fixedSourceName: String?,
        evidence: MixedEvidence.Available,
        parameterRename: Boolean = false,
        allowSuspend: Boolean = false,
    ): SavedBindings? {
        val compiler = evidence.kotlin
        val symbols = compiler.symbols?.symbols ?: return null
        val target = symbols.singleOrNull { symbol ->
            val declaration = compiler.declarations[symbol.id]
            symbol.kind == Symbol.Kind.FUNCTION && declaration?.jvmOwner == identity.ownerBinaryName &&
                declaration.jvmName == identity.memberName && declaration.jvmDescriptor == identity.descriptor
        } ?: return null
        val declaration = compiler.declarations.getValue(target.id)
        val source = scoped.files.singleOrNull { it.path == target.location.path }?.content ?: return null
        val fixedJvmName = if (fixedSourceName == null) null else {
            if (target.name != fixedSourceName) return null
            KotlinSavedPrivateRename.fixedJvmNameLocation(target, declaration, source, KotlinDeclarationVisibility.PUBLIC)
                ?: return null
        }
        if (fixedJvmName == null) when {
            extensionFunction ->
                if (!isOrdinaryPublicExtension(source, target, declaration, allowSuspend = parameterRename || allowSuspend)) return null
            declaration.isTopLevelFunction && (parameterRename || allowSuspend && declaration.isSuspendFunction) ->
                if (!plainPublicFunctionDeclaration(source, target, declaration, identity, allowSuspend = true)) return null
            else -> {
                val owner = symbols.singleOrNull {
                    it.kind == Symbol.Kind.CLASS && it.location.path == target.location.path &&
                        compiler.declarations[it.id]?.jvmIdentity == identity.ownerBinaryName
                } ?: return null
                if (!isOrdinaryPublicMember(
                        source, owner, compiler.declarations.getValue(owner.id), target, declaration,
                        allowSuspend = parameterRename || allowSuspend,
                    )
                ) return null
            }
        }

        val references = compiler.callableReferences ?: return null
        if (references.any { it.targetId == target.id }) return null
        val kotlinUses = compiler.usages.filter { it.targetId == target.id }.map { it.location }.toSet()
        val javaUses = evidence.java.bindingUses.filter {
            it.jvmIdentity == identity && it.isKotlinBinaryOwner && !it.recovered && !it.isImport
        }.map { SourceLocation(it.path, it.sourceRange) }.toSet()
        val javaCalls = evidence.java.invocations.filter { !it.methodBindingRecovered && it.methodJvmIdentity == identity }
            .map { SourceLocation(it.path, it.nameRange) }.toSet()
        val requireBothLanguages = !parameterRename && !(allowSuspend && declaration.isSuspendFunction)
        if ((requireBothLanguages && (kotlinUses.isEmpty() || javaUses.isEmpty())) || javaUses != javaCalls) return null
        val sources = scoped.files.associate { it.path to it.content }
        if ((kotlinUses + javaUses).any {
                val text = sources[it.path] ?: return null
                val sourceName = if (it in kotlinUses) fixedSourceName ?: identity.memberName else identity.memberName
                selectedText(text, it) != sourceName ||
                    directCall.matchAt(text, TextEdits.offsetOf(text, it.range.end)) == null
            }) return null

        val kotlinNames = (symbols.map { it.location to it.id } + compiler.usages.map { it.location to it.targetId } +
            references.mapNotNull { reference -> reference.targetId?.let { reference.location to it } })
            .groupBy({ it.first }, { it.second })
        val javaNames = (evidence.java.bindingUses.filter { !it.recovered }.mapNotNull { use ->
            use.jvmIdentity?.let { SourceLocation(use.path, use.sourceRange) to it }
        } + evidence.java.symbols.filter { !it.recovered }.mapNotNull { symbol ->
            symbol.jvmIdentity?.let { SourceLocation(symbol.path, symbol.sourceRange) to it }
        }).groupBy({ it.first }, { it.second })
        val editedJavaCalls = if (fixedSourceName == null && !parameterRename) javaUses else emptySet()
        val edited = kotlinUses + (if (parameterRename) javaUses else editedJavaCalls) + target.location
        val kotlinHomonyms = mutableMapOf<SourceLocation, SymbolId>()
        val javaHomonyms = mutableMapOf<SourceLocation, JdtJavaJvmIdentity>()
        val occurrences = snapshot.trackedFiles.flatMap { file -> names.flatMap { identifierOccurrences(file, it) } }.toSet()
        if (!occurrences.containsAll(edited)) return null
        for (location in occurrences - edited - setOfNotNull(fixedJvmName)) {
            when {
                location in kotlinNames -> {
                    val binding = kotlinNames.getValue(location).distinct().singleOrNull() ?: return null
                    if (binding == target.id) return null
                    kotlinHomonyms[location] = binding
                }
                location in javaNames -> {
                    val binding = javaNames.getValue(location).distinct().singleOrNull() ?: return null
                    if (binding == identity) return null
                    javaHomonyms[location] = binding
                }
                else -> return null
            }
        }
        return SavedBindings(target.location, kotlinUses, editedJavaCalls, null, kotlinHomonyms = kotlinHomonyms,
            javaHomonyms = javaHomonyms, preservedJavaCalls = javaUses - editedJavaCalls)
    }

    internal data class SavedParameterBindings(
        val target: SymbolId,
        val bindings: Map<String, Map<SourceLocation, Set<SymbolId>>>,
        val callable: SavedBindings,
    ) {
        fun locations(name: String): Set<SourceLocation> =
            bindings.getValue(name).filterValues { it == setOf(target) }.keys

        fun relocate(oldName: String, newName: String, move: (SourceLocation) -> SourceLocation): SavedParameterBindings {
            val old = bindings.getValue(oldName)
            return copy(
                bindings = mapOf(
                    oldName to old.filterValues { it != setOf(target) }.mapKeys { move(it.key) },
                    newName to old.filterValues { it == setOf(target) }.mapKeys { move(it.key) },
                ),
                callable = callable.copy(
                    declaration = move(callable.declaration),
                    kotlinUses = callable.kotlinUses.map(move).toSet(),
                    kotlinHomonyms = callable.kotlinHomonyms.mapKeys { move(it.key) },
                ),
            )
        }
    }

    internal fun savedParameterBindings(
        snapshot: ProjectSnapshot, scoped: ProjectSnapshot, identity: JdtJavaJvmIdentity, parameterId: SymbolId,
        parameterName: String, names: Set<String>, owner: Symbol, ownerEvidence: KotlinCompilerDeclarationEvidence,
    ): SavedParameterBindings? {
        val evidence = freshMixed(scoped, identity.ownerBinaryName) ?: return null
        val compiler = evidence.kotlin
        val parameter = compiler.symbols?.symbols?.singleOrNull {
            it.id == parameterId && it.kind == Symbol.Kind.PARAMETER && it.name == parameterName
        } ?: return null
        val declaration = compiler.declarations[parameter.id] ?: return null
        if (declaration.visibility != KotlinDeclarationVisibility.PUBLIC || declaration.jvmOwner != identity.ownerBinaryName ||
            declaration.jvmName != identity.memberName || declaration.jvmDescriptor.substringBeforeLast('@') != identity.descriptor
        ) return null
        val calls = (if (owner.kind == Symbol.Kind.CONSTRUCTOR) {
            savedConstructorParameterBindings(snapshot, scoped, identity, owner.id, parameter, evidence)
        } else savedFunctionOverloadBindings(snapshot, scoped, identity, setOf(owner.name, identity.memberName),
            extensionFunction = ownerEvidence.hasExtensionReceiver,
            fixedSourceName = owner.name.takeIf { ownerEvidence.hasJvmNameEffect },
            evidence = evidence, parameterRename = true,
        )) ?: return null
        val bindings = names.associateWith { name ->
            KotlinSavedPrivateRename.bindings(scoped, compiler, name, null,
                normalizedParameter = null, includeCallableReferences = true) ?: return null
        }
        val parameterBindings = bindings.getValue(parameterName).filterValues { it == setOf(parameter.id) }.keys
        if (parameter.location !in parameterBindings || compiler.usages.filter { it.targetId == parameter.id }
                .map { it.location }.toSet() != parameterBindings - parameter.location) return null
        return SavedParameterBindings(parameter.id, bindings, calls)
    }

    private fun savedConstructorParameterBindings(
        snapshot: ProjectSnapshot,
        scoped: ProjectSnapshot,
        identity: JdtJavaJvmIdentity,
        constructorId: SymbolId,
        parameter: Symbol,
        evidence: MixedEvidence.Available,
    ): SavedBindings? {
        val compiler = evidence.kotlin
        val symbols = compiler.symbols?.symbols ?: return null
        val constructor = symbols.singleOrNull { it.id == constructorId && it.kind == Symbol.Kind.CONSTRUCTOR }
            ?: return null
        val type = symbols.singleOrNull {
            it.kind == Symbol.Kind.CLASS && compiler.declarations[it.id]?.jvmOwner == identity.ownerBinaryName
        } ?: return null
        val typeEvidence = compiler.declarations.getValue(type.id)
        val constructorEvidence = compiler.declarations.getValue(constructor.id)
        if (!typeEvidence.isTopLevelDeclaration || typeEvidence.visibility != KotlinDeclarationVisibility.PUBLIC ||
            typeEvidence.isDataClass || typeEvidence.isValueClass || typeEvidence.isSealedClass ||
            constructorEvidence.visibility != KotlinDeclarationVisibility.PUBLIC ||
            constructorEvidence.jvmName != "<init>" || constructorEvidence.jvmDescriptor != identity.descriptor ||
            constructor.location.path != type.location.path || parameter.location.path != type.location.path ||
            symbols.any { it.kind == Symbol.Kind.PROPERTY && it.location == parameter.location }
        ) return null
        val sources = scoped.files.associate { it.path to it.content }
        val text = sources[type.location.path] ?: return null
        val typeStart = typeEvidence.declarationRange?.start ?: return null
        if (fileAnnotation.containsMatchIn(text) || !finalClassHeader.matches(text.substring(
                TextEdits.offsetOf(text, typeStart), TextEdits.offsetOf(text, type.location.range.start),
            ))
        ) return null

        val references = compiler.callableReferences ?: return null
        if (references.any { it.targetId in setOf(type.id, constructorId) } ||
            evidence.java.methodReferences.any { it.methodJvmIdentity == identity }
        ) return null

        val constructorCalls = compiler.usages.filter { it.targetId == constructorId }.map { it.location }.toSet()
        if (constructorCalls.any { call ->
                val source = sources[call.path] ?: return null
                val name = selectedText(source, call)
                (name != type.name && (name != "this" || call.path != type.location.path)) ||
                    directCall.matchAt(source, TextEdits.offsetOf(source, call.range.end)) == null
            }
        ) return null
        val javaCalls = evidence.java.invocations.filter {
            it.methodJvmIdentity == identity && !it.methodBindingRecovered
        }.map { SourceLocation(it.path, it.nameRange) }.toSet()

        // Close over the class name in tracked inputs and retain the resolved overload at each other site.
        val constructorIds = symbols.filter {
            it.kind == Symbol.Kind.CONSTRUCTOR && compiler.declarations[it.id]?.jvmOwner == identity.ownerBinaryName
        }.map { it.id }.toSet()
        val kotlinBindings = (symbols.map { it.location to it.id } + compiler.usages.map { it.location to it.targetId } +
            references.mapNotNull { reference -> reference.targetId?.let { reference.location to it } })
            .groupBy({ it.first }, { it.second })
        val javaBindings = (evidence.java.bindingUses.filter { !it.recovered }.mapNotNull { use ->
            use.jvmIdentity?.let { SourceLocation(use.path, use.sourceRange) to it }
        } + evidence.java.invocations.filter { !it.methodBindingRecovered }.mapNotNull { call ->
            call.methodJvmIdentity?.let { SourceLocation(call.path, call.nameRange) to it }
        } + evidence.java.symbols.filter { !it.recovered }.mapNotNull { symbol ->
            symbol.jvmIdentity?.let { SourceLocation(symbol.path, symbol.sourceRange) to it }
        }).groupBy({ it.first }, { it.second })
        val kotlinHomonyms = mutableMapOf<SourceLocation, SymbolId>()
        val javaHomonyms = mutableMapOf<SourceLocation, JdtJavaJvmIdentity>()
        val otherDelegations = compiler.usages.filter {
            it.targetId in constructorIds && it.location.path == type.location.path && selectedText(text, it.location) == "this"
        }.map { it.location }
        val occurrences = snapshot.trackedFiles.flatMap { identifierOccurrences(it, type.name) }.toSet() + otherDelegations
        for (location in occurrences - constructorCalls - javaCalls) {
            val kotlin = kotlinBindings[location]?.distinct()
            val java = javaBindings[location]?.distinct()
            if (kotlin != null && java == null) {
                val primaryBinding = kotlin.singleOrNull()
                    ?: kotlin.singleOrNull { it in constructorIds }?.takeIf { kotlin.size == 2 && type.id in kotlin }
                    ?: return null
                kotlinHomonyms[location] = primaryBinding
            } else if (java != null && kotlin == null) {
                val primaryBinding = java.singleOrNull() ?: java.singleOrNull { candidate ->
                    candidate.memberName == "<init>" && java.all { it == candidate ||
                        it.kind == JdtJavaJvmIdentityKind.TYPE && it.ownerBinaryName == candidate.ownerBinaryName }
                } ?: return null
                javaHomonyms[location] = primaryBinding
            } else return null
        }
        return SavedBindings(constructor.location, constructorCalls, emptySet(), null,
            kotlinHomonyms = kotlinHomonyms, javaHomonyms = javaHomonyms, preservedJavaCalls = javaCalls)
    }

    private fun isOrdinaryPublicExtension(
        source: String,
        target: Symbol,
        declaration: KotlinCompilerDeclarationEvidence,
        allowSuspend: Boolean,
    ): Boolean {
        if (declaration.visibility != KotlinDeclarationVisibility.PUBLIC || !declaration.isTopLevelFunction ||
            !declaration.hasExtensionReceiver || !supportedSuspendShape(declaration, allowSuspend) ||
            declaration.hasJvmNameEffect || declaration.jvmName != target.name ||
            declaration.bodyRange == null || fileAnnotation.containsMatchIn(source)
        ) return false
        val receiver = publicExtensionReceiver(declaration.jvmDescriptor, declaration.isSuspendFunction) ?: return false
        val range = declaration.declarationRange ?: return false
        val start = TextEdits.offsetOf(source, range.start)
        val nameStart = TextEdits.offsetOf(source, target.location.range.start)
        val nameEnd = TextEdits.offsetOf(source, target.location.range.end)
        val header = if (declaration.isSuspendFunction) publicSuspendExtensionHeader else publicExtensionHeader
        return start <= nameStart && header.matchEntire(source.substring(start, nameStart))?.groups?.get(1)?.value == receiver &&
            publicExtensionParameter.matchesAt(source, nameEnd)
    }

    internal fun isOrdinaryPublicMember(
        source: String,
        owner: Symbol,
        ownerDeclaration: KotlinCompilerDeclarationEvidence,
        target: Symbol,
        declaration: KotlinCompilerDeclarationEvidence,
        allowSuspend: Boolean,
    ): Boolean {
        if (!ownerDeclaration.isTopLevelDeclaration || ownerDeclaration.isDataClass || ownerDeclaration.isValueClass ||
            ownerDeclaration.isSealedClass || declaration.visibility != KotlinDeclarationVisibility.PUBLIC ||
            declaration.isTopLevelFunction || declaration.isCompanion || declaration.isHierarchyMember ||
            declaration.hasExternalHierarchyBoundary || declaration.hasExtensionReceiver ||
            !supportedSuspendShape(declaration, allowSuspend) ||
            declaration.hasJvmNameEffect || declaration.jvmName != target.name || declaration.bodyRange == null ||
            fileAnnotation.containsMatchIn(source)
        ) return false
        val ownerRange = ownerDeclaration.declarationRange ?: return false
        val member = declaration.declarationRange ?: return false
        if (member.start <= owner.location.range.end || member.end >= ownerRange.end) return false
        fun header(start: SourceLocation, from: SourcePosition): String =
            source.substring(TextEdits.offsetOf(source, from), TextEdits.offsetOf(source, start.range.start))
        val memberHeader = if (declaration.isSuspendFunction) publicSuspendHeader else publicFinalFunctionHeader
        return finalClassHeader.matches(header(owner.location, ownerRange.start)) &&
            memberHeader.matches(header(target.location, member.start))
    }

    private fun supportedSuspendShape(declaration: KotlinCompilerDeclarationEvidence, allowed: Boolean): Boolean =
        !declaration.isSuspendFunction || (allowed &&
            declaration.jvmDescriptor.endsWith("Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"))

    internal data class SavedPropertyBindings(
        val declaration: SourceLocation,
        val kotlinAccesses: Map<SourceLocation, KotlinCompilerPropertyAccess>,
        val javaAccesses: Map<SourceLocation, KotlinPublicJvmAccessorRole>,
        val kotlinHomonyms: Map<SourceLocation, SymbolId>,
        val javaHomonyms: Map<SourceLocation, JdtJavaJvmIdentity>,
    ) {
        fun replacements(newName: String, accessors: List<KotlinPublicJvmAccessorBinding>): Map<SourceLocation, String> {
            val byRole = accessors.associateBy { it.role }
            return (kotlinAccesses.keys + declaration).associateWith { newName } +
                javaAccesses.mapValues { (_, role) -> byRole.getValue(role).newMemberName }
        }

        fun edit(replacements: Map<SourceLocation, String>): WorkspaceEdit = WorkspaceEdit(
            replacements.entries.groupBy { it.key.path }.toSortedMap(compareBy { it.toString() }).map { (path, edits) ->
                FileEdit.Modify(path, edits.sortedBy { it.key.range.start }.map { (location, replacement) ->
                    TextEdit(location.range, replacement)
                })
            },
        )

        fun relocate(
            before: ProjectSnapshot, after: ProjectSnapshot, replacements: Map<SourceLocation, String>,
        ): SavedPropertyBindings {
            val old = before.files.associate { it.path to it.content }
            val updated = after.files.associate { it.path to it.content }
            val edits = replacements.entries.groupBy { it.key.path }
            fun move(location: SourceLocation): SourceLocation {
                val source = old.getValue(location.path)
                val offset = TextEdits.offsetOf(source, location.range.start)
                val originalLength = TextEdits.offsetOf(source, location.range.end) - offset
                val shift = edits[location.path].orEmpty().filter { it.key.range.start < location.range.start }
                    .sumOf { (range, text) ->
                        text.length - (TextEdits.offsetOf(source, range.range.end) - TextEdits.offsetOf(source, range.range.start))
                    }
                return SourceLocation(location.path, TextEdits.rangeForOffset(updated.getValue(location.path),
                    offset + shift, replacements[location]?.length ?: originalLength))
            }
            return copy(
                declaration = move(declaration),
                kotlinAccesses = kotlinAccesses.mapKeys { move(it.key) },
                javaAccesses = javaAccesses.mapKeys { move(it.key) },
                kotlinHomonyms = kotlinHomonyms.mapKeys { move(it.key) },
                javaHomonyms = javaHomonyms.mapKeys { move(it.key) },
            )
        }
    }

    internal data class JavaPropertySelection(
        val target: Symbol,
        val identity: JdtJavaJvmIdentity,
        val kind: KotlinPlainPropertyKind,
        val role: KotlinPublicJvmAccessorRole,
        val bindings: SavedPropertyBindings,
    )

    internal fun savedPropertyAtJavaCall(
        snapshot: ProjectSnapshot,
        scoped: ProjectSnapshot,
        cursor: SourceLocation,
    ): JavaPropertySelection? {
        val evidence = freshMixed(scoped) ?: return null
        val call = evidence.java.invocations.filter {
            !it.methodBindingRecovered && it.path == cursor.path &&
                cursor.range.start >= it.nameRange.start && cursor.range.start < it.nameRange.end
        }.singleOrNull() ?: return null
        val identity = call.methodJvmIdentity ?: return null
        val role = KotlinPublicJvmAccessorRole.entries.singleOrNull {
            identity.kind == JdtJavaJvmIdentityKind.CALLABLE &&
                identity.descriptor == it.descriptor && identity.memberName.startsWith(it.prefix)
        } ?: return null
        val owner = identity.ownerBinaryName
        if (hasCompetingClass(scoped, owner)) return null
        val target = evidence.kotlin.symbols?.symbols?.singleOrNull { symbol ->
            val declaration = evidence.kotlin.declarations[symbol.id]
            symbol.kind == Symbol.Kind.PROPERTY && KotlinSavedPublicJvmRename.supportsPropertyName(symbol.name) &&
                declaration?.jvmOwner == owner && declaration.jvmName == symbol.name &&
                declaration.jvmDescriptor == "I" && declaration.plainPropertyKind?.isTopLevel == true &&
                (role == KotlinPublicJvmAccessorRole.GETTER || declaration.plainPropertyKind?.isMutable == true) &&
                identity.memberName == role.prefix + symbol.name.replaceFirstChar(Char::uppercaseChar)
        } ?: return null
        val kind = evidence.kotlin.declarations[target.id]?.plainPropertyKind ?: return null
        val roles = if (kind.isMutable) KotlinPublicJvmAccessorRole.entries else listOf(KotlinPublicJvmAccessorRole.GETTER)
        val accessors = roles.map {
            JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, owner,
                it.prefix + target.name.replaceFirstChar(Char::uppercaseChar), it.descriptor)
        }
        val names = setOf(target.name) + accessors.map { it.memberName }
        val bindings = propertyBindings(snapshot, target.location.path, owner, target.name, kind, accessors, names,
            evidence.kotlin, evidence.java) ?: return null
        if (bindings.javaAccesses[SourceLocation(call.path, call.nameRange)] != role) return null
        return JavaPropertySelection(target, identity, kind, role, bindings)
    }

    internal fun savedPropertyBindings(
        snapshot: ProjectSnapshot, scoped: ProjectSnapshot, declarationPath: Path, owner: String, name: String,
        kind: KotlinPlainPropertyKind, accessors: List<JdtJavaJvmIdentity>, closedNames: Set<String>,
    ): SavedPropertyBindings? {
        val evidence = freshMixed(scoped, owner) ?: return null
        return propertyBindings(snapshot, declarationPath, owner, name, kind, accessors, closedNames, evidence.kotlin, evidence.java)
    }

    internal fun propertyDeclaration(
        snapshot: ProjectSnapshot,
        library: KotlinCompilerDiagnosticsResult.Available,
        declarationPath: Path,
        owner: String,
        name: String,
        kind: KotlinPlainPropertyKind,
    ): Symbol? {
        val symbols = library.symbols?.symbols ?: return null
        val target = symbols.singleOrNull {
            val declaration = library.declarations[it.id]
            it.kind == Symbol.Kind.PROPERTY && it.location.path == declarationPath && it.name == name &&
                declaration?.jvmOwner == owner && declaration.jvmName == name && declaration.jvmDescriptor == "I" &&
                declaration.visibility == KotlinDeclarationVisibility.PUBLIC && declaration.plainPropertyKind == kind
        } ?: return null
        val declarationEvidence = library.declarations.getValue(target.id)
        val source = snapshot.files.singleOrNull { it.path == declarationPath }?.content ?: return null
        val headerStart = declarationEvidence.declarationRange?.start ?: return null
        val header = source.substring(TextEdits.offsetOf(source, headerStart), TextEdits.offsetOf(source, target.location.range.start))
        if (!(if (kind.isMutable) plainPublicVarHeader else plainPublicValHeader).matches(header) ||
            fileAnnotation.containsMatchIn(source)
        ) return null
        return target
    }

    internal fun propertyBindings(
        snapshot: ProjectSnapshot, declarationPath: Path, owner: String, name: String,
        kind: KotlinPlainPropertyKind, accessors: List<JdtJavaJvmIdentity>, closedNames: Set<String>,
        library: KotlinCompilerDiagnosticsResult.Available, java: JdtJavaSemanticAnalysisResult,
        consumer: KotlinCompilerDiagnosticsResult.Available? = null,
    ): SavedPropertyBindings? {
        if (java.warnings.isNotEmpty()) return null
        val symbols = library.symbols?.symbols ?: return null
        val target = propertyDeclaration(snapshot, library, declarationPath, owner, name, kind) ?: return null
        val callableReferences = (library.callableReferences ?: return null) +
            (if (consumer == null) emptyList() else consumer.callableReferences ?: return null)
        val kotlinUsages = library.usages + consumer?.usages.orEmpty()
        val kotlinUses = kotlinUsages.groupBy { it.location }
        val kotlinNames = ((symbols + consumer?.symbols?.symbols.orEmpty()).map { it.location to it.id } +
            kotlinUsages.map { it.location to it.targetId }).groupBy({ it.first }, { it.second })
        val getter = accessors.singleOrNull { it.descriptor == KotlinPublicJvmAccessorRole.GETTER.descriptor } ?: return null
        val externalProperty = consumer?.externalCallableUsages.orEmpty().filter { usage ->
            usage.propertyAccess != null && usage.jvmOwner == getter.ownerBinaryName &&
                usage.callableName == getter.memberName && usage.jvmDescriptor == getter.descriptor
        }.groupBy { it.location }
        val javaBindings = java.bindingUses
        val javaNames = (javaBindings.filter { !it.recovered }.mapNotNull { use ->
            use.jvmIdentity?.let { SourceLocation(use.path, use.sourceRange) to it }
        } + java.symbols.filter { !it.recovered }.mapNotNull { symbol ->
            symbol.jvmIdentity?.let { SourceLocation(symbol.path, symbol.sourceRange) to it }
        }).groupBy({ it.first }, { it.second })
        val javaCalls = java.invocations.filter { !it.methodBindingRecovered }
            .groupBy { SourceLocation(it.path, it.nameRange) }
        val accessorUses = javaBindings.filter { !it.recovered && !it.isImport && it.isKotlinBinaryOwner && it.jvmIdentity in accessors }
            .map { SourceLocation(it.path, it.sourceRange) to it.jvmIdentity }.toSet()
        val accesses = mutableMapOf<SourceLocation, KotlinCompilerPropertyAccess>()
        val javaAccesses = mutableMapOf<SourceLocation, KotlinPublicJvmAccessorRole>()
        val kotlinHomonyms = mutableMapOf<SourceLocation, SymbolId>()
        val javaHomonyms = mutableMapOf<SourceLocation, JdtJavaJvmIdentity>()
        for (tracked in snapshot.trackedFiles) {
            for (token in closedNames.flatMap { identifierOccurrences(tracked, it) }) {
                when (tracked.languageId) {
                    "kotlin" -> {
                        val external = externalProperty[token]
                        if (external != null) {
                            if (token in kotlinNames || selectedText(tracked.content, token) != name ||
                                callableReferences.any { it.location == token }
                            ) return null
                            val access = external.singleOrNull()?.propertyAccess ?: return null
                            if (access != KotlinCompilerPropertyAccess.READ && (access != KotlinCompilerPropertyAccess.WRITE || !kind.isMutable)) return null
                            accesses[token] = access
                            continue
                        }
                        val binding = kotlinNames[token]?.distinct()?.singleOrNull() ?: return null
                        if (binding != target.id) {
                            kotlinHomonyms[token] = binding
                        } else if (token != target.location) {
                            if (callableReferences.any { it.targetId == target.id || it.location == token }) return null
                            val use = kotlinUses[token]?.singleOrNull { it.targetId == target.id } ?: return null
                            val access = if (kind.isMutable) use.propertyAccess else KotlinCompilerPropertyAccess.READ
                            if (access != KotlinCompilerPropertyAccess.READ && access != KotlinCompilerPropertyAccess.WRITE) return null
                            accesses[token] = access
                        }
                    }
                    "java" -> {
                        val binding = javaNames[token]?.distinct()?.singleOrNull() ?: return null
                        if (binding !in accessors) {
                            javaHomonyms[token] = binding
                        } else {
                            if ((token to binding) !in accessorUses ||
                                javaCalls[token]?.singleOrNull()?.methodJvmIdentity != binding
                            ) return null
                            javaAccesses[token] = KotlinPublicJvmAccessorRole.entries.single { it.descriptor == binding.descriptor }
                        }
                    }
                    else -> return null
                }
            }
        }
        val expectedRoles = accessors.map { accessor ->
            KotlinPublicJvmAccessorRole.entries.single { it.descriptor == accessor.descriptor }
        }.toSet()
        if (accesses.isEmpty() || javaAccesses.values.toSet() != expectedRoles ||
            callableReferences.any { it.targetId == target.id }
        ) return null
        if (consumer != null) {
            val expectedAccesses = if (kind.isMutable) {
                setOf(KotlinCompilerPropertyAccess.READ, KotlinCompilerPropertyAccess.WRITE)
            } else setOf(KotlinCompilerPropertyAccess.READ)
            if (externalProperty.keys.mapNotNull(accesses::get).toSet() != expectedAccesses ||
                externalProperty.keys.any { it !in accesses }
            ) return null
        }
        return SavedPropertyBindings(target.location, accesses, javaAccesses, kotlinHomonyms, javaHomonyms)
    }

    private fun freshMixed(scoped: ProjectSnapshot, owner: String? = null): MixedEvidence.Available? {
        if (owner != null && hasCompetingClass(scoped, owner)) return null
        val evidence = analyzeMixed(scoped) { consume ->
            kotlin.compilerDiagnosticsWithOutput(scoped) { output ->
                if (owner == null || Files.isRegularFile(output.resolve(owner.replace('.', '/') + ".class"))) consume(output)
            }
        } as? MixedEvidence.Available ?: return null
        if (evidence.kotlin.attestation.process == null ||
            evidence.kotlin.diagnostics.any { it.severity == Diagnostic.Severity.ERROR } ||
            evidence.java.warnings.isNotEmpty()
        ) return null

        return evidence
    }

    private data class ImportAlias(val name: String, val declaration: SourceLocation)

    private fun kotlinImportAliases(
        snapshot: ProjectSnapshot,
        owner: String,
        name: String,
        typeUses: Set<SourceLocation>,
    ): Map<Path, ImportAlias> {
        val aliasedImport = Regex(
            """(?m)^[ \t]*import[ \t]+(${Regex.escape(owner)})[ \t]+as[ \t]+([A-Za-z_][A-Za-z0-9_]*)[ \t]*;?[ \t]*(?://[^\r\n]*)?$""",
        )
        return snapshot.files.filter { it.languageId == "kotlin" }.mapNotNull { source ->
            val declaration = aliasedImport.findAll(source.content).singleOrNull() ?: return@mapNotNull null
            val importEnd = checkNotNull(declaration.groups[1]).range.last + 1
            val imported = SourceLocation(source.path, TextEdits.rangeForOffset(source.content, importEnd - name.length, name.length))
            if (imported !in typeUses) return@mapNotNull null
            val alias = checkNotNull(declaration.groups[2])
            val location = SourceLocation(source.path, TextEdits.rangeForOffset(source.content, alias.range.first, alias.value.length))
            source.path to ImportAlias(alias.value, location)
        }.toMap()
    }

    private fun analyzeMixed(
        snapshot: ProjectSnapshot,
        compile: ((Path) -> Unit) -> KotlinCompilerDiagnosticsResult = { output -> kotlin.compilerDiagnosticsWithOutput(snapshot, output) },
    ): MixedEvidence {
        var javaEvidence: JdtJavaSemanticAnalysisResult? = null
        val kotlinResult = compile { output ->
            javaEvidence = java.analyze(snapshot, additionalClasspathEntries = listOf(output))
        }
        return when (kotlinResult) {
            is KotlinCompilerDiagnosticsResult.Available -> kotlinResult.symbolFailure?.let { failure ->
                MixedEvidence.Refused(
                    failure.code ?: "jvm.renameKotlinUsageEvidenceUnavailable", failure.message,
                )
            } ?: javaEvidence?.let { MixedEvidence.Available(kotlinResult, it) }
                ?: MixedEvidence.Refused("jvm.renameBinaryEvidenceUnavailable", "Kotlin compilation did not publish complete JVM binary evidence")
            is KotlinCompilerDiagnosticsResult.Refused -> MixedEvidence.Refused(
                kotlinResult.reason.code ?: "jvm.renameEvidenceUnavailable", kotlinResult.reason.message,
            )
            is KotlinCompilerDiagnosticsResult.Error -> MixedEvidence.Refused(
                kotlinResult.failure.code ?: "jvm.renameEvidenceUnavailable", kotlinResult.failure.message,
            )
        }
    }

    private fun javaDiagnostics(result: JdtJavaSemanticAnalysisResult) = result.warnings.map { warning ->
        Diagnostic(
            message = warning.message,
            severity = Diagnostic.Severity.ERROR,
            location = SourceLocation(warning.path, warning.sourceRange),
            code = "java.jdt.${warning.problemId}",
            evidence = DiagnosticEvidence.COMPILER,
            category = DiagnosticCategory.TYPE_RESOLUTION,
        )
    }

    private fun introducedDiagnostics(before: List<Diagnostic>, after: List<Diagnostic>): List<Diagnostic> {
        val baseline = before.filter { it.severity == Diagnostic.Severity.ERROR }.map(::diagnosticKey).toSet()
        return after.filter { it.severity == Diagnostic.Severity.ERROR && diagnosticKey(it) !in baseline }
    }

    private fun diagnosticKey(diagnostic: Diagnostic) = listOf(
        diagnostic.code.orEmpty(), diagnostic.location?.path?.toString().orEmpty(),
        diagnostic.location?.range?.toString().orEmpty(), diagnostic.message,
    )

    private fun dynamicRisk(snapshot: ProjectSnapshot, oldName: String): String? {
        val quoted = Regex("[\\\"'][^\\\"'\\n]*\\b${Regex.escape(oldName)}\\b[^\\\"'\\n]*[\\\"']")
        return if (snapshot.files.any { it.languageId in setOf("java", "kotlin") && quoted.containsMatchIn(it.content) }) {
            "Quoted reflection, serialization, framework or configuration name candidate prevents shared JVM rename"
        } else null
    }

    private fun selectedText(content: String, location: SourceLocation): String {
        val range = location.range
        val lines = content.split('\n')
        if (range.start.line != range.end.line || range.start.line !in lines.indices) return ""
        val line = lines[range.start.line]
        if (range.start.character !in 0..line.length || range.end.character !in 0..line.length) return ""
        return line.substring(range.start.character, range.end.character)
    }

    private fun refused(
        snapshot: ProjectSnapshot,
        code: String,
        message: String,
        diagnostics: List<Diagnostic> = emptyList(),
    ) = PatchPlan(
        operation = "renameSymbol", status = PatchStatus.REFUSED, snapshotHash = snapshot.hash,
        confidence = 0.0, requiresUserApproval = false, summary = message,
        affectedFiles = emptySet(), workspaceEdit = WorkspaceEdit(), diagnosticsAfterPreview = diagnostics,
        warnings = listOf(message), riskLevel = RiskLevel.HIGH, evidence = RefactoringEvidence.NATIVE_AST,
        refusalCode = code,
    )

    private sealed interface MixedEvidence {
        data class Available(
            val kotlin: KotlinCompilerDiagnosticsResult.Available,
            val java: JdtJavaSemanticAnalysisResult,
        ) : MixedEvidence
        data class Refused(val code: String, val message: String) : MixedEvidence
    }

    companion object {
        internal fun hasCompetingClass(snapshot: ProjectSnapshot, owner: String): Boolean {
            val facade = owner.replace('.', '/') + ".class"
            val classpath = snapshot.buildModels.flatMap { model ->
                model.modules.flatMap { module -> module.sourceSets.flatMap { it.classpathEntries } }
            }.distinct()
            return classpath.any { entry ->
                val path = snapshot.workspace.root.resolve(entry)
                when {
                    Files.isDirectory(path) -> Files.exists(path.resolve(facade))
                    Files.isRegularFile(path) -> JarFile(path.toFile(), false, ZipFile.OPEN_READ, Runtime.Version.parse("21")).use {
                        it.getJarEntry(facade) != null
                    }
                    else -> false
                }
            }
        }

        private fun identifierOccurrences(source: SourceFile, name: String): Set<SourceLocation> {
            val token = Regex("(?<![\\p{L}\\p{M}\\p{N}_])${Regex.escape(name)}(?![\\p{L}\\p{M}\\p{N}_])")
            return token.findAll(source.content).map {
                SourceLocation(source.path, TextEdits.rangeForOffset(source.content, it.range.first, name.length))
            }.toSet()
        }

        private fun renameEdit(locations: Collection<SourceLocation>, newName: String) =
            WorkspaceEdit(locations.groupBy { it.path.normalize() }.toSortedMap(compareBy { it.toString() }).map { (path, ranges) ->
                FileEdit.Modify(path, ranges.sortedBy { it.range.start }.map { TextEdit(it.range, newName) })
            })

        private val finalClassHeader = Regex("""(?:public\s+)?(?:final\s+)?class\s+""")
        private val publicFinalFunctionHeader =
            Regex("""(?:public\s+)?(?:final\s+)?fun\s+(?:/\*(?:[^*]++|\*(?!/))*+\*/\s*)*""")

        private val publicSuspendHeader =
            Regex("""(?:(?:public|final)\s+)*suspend\s+(?:(?:public|final)\s+)*fun\s+(?:/\*(?:[^*]++|\*(?!/))*+\*/\s*)*""")

        internal fun containsSavedName(snapshot: ProjectSnapshot, name: String): Boolean =
            snapshot.trackedFiles.any { identifierOccurrences(it, name).isNotEmpty() }

        private val plainPublicHeader = Regex("""(?:public\s+)?fun\s+""")
        private val plainPublicValHeader = Regex("""(?:public\s+)?val\s+""")
        private val plainPublicVarHeader = Regex("""(?:public\s+)?var\s+""")
        private val plainClassHeader = Regex("""(?:public\s+)?class\s+""")
        internal const val STRING_INT_EXTENSION_DESCRIPTOR = "(Ljava/lang/String;I)I"
        private val publicExtensionHeader = Regex("""(?:public\s+)?fun\s+(?:kotlin\.)?(String)\s*\.\s*""")
        private val publicSuspendExtensionHeader =
            Regex("""(?:public\s+)?suspend\s+(?:public\s+)?fun\s+(?:kotlin\.)?(String|Int)\s*\.\s*""")

        internal fun publicExtensionReceiver(descriptor: String, isSuspend: Boolean): String? =
            if (isSuspend) when (descriptor) {
                "(Ljava/lang/String;ILkotlin/coroutines/Continuation;)Ljava/lang/Object;" -> "String"
                "(IILkotlin/coroutines/Continuation;)Ljava/lang/Object;" -> "Int"
                else -> null
            } else "String".takeIf { descriptor == STRING_INT_EXTENSION_DESCRIPTOR }
        private val publicExtensionParameter = Regex("""\s*\(\s*[A-Za-z_][A-Za-z_0-9]*\s*:\s*(?:kotlin\.)?Int\s*\)""")
        private val fileAnnotation = Regex("""@\s*file\s*:""")
        private val noArgumentCall = Regex("""\s*\(\s*\)""")
        private val directCall = Regex("""\s*\(""")
        private val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]{0,511}")
        private val TYPE_KINDS = setOf(
            Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.OBJECT, Symbol.Kind.ENUM, Symbol.Kind.ANNOTATION,
        )
        private val KEYWORDS = setOf(
            "class", "object", "interface", "fun", "val", "var", "when", "is", "in", "as", "private",
            "public", "internal", "protected", "return", "package", "import", "typealias",
        )
    }
}
