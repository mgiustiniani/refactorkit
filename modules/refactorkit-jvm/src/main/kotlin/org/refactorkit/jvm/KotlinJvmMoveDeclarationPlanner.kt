package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticCategory
import org.refactorkit.core.DiagnosticEvidence
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.SymbolIndex
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JdtJavaFunctionalInterfaceBinding
import org.refactorkit.java.JdtJavaInvocationReceiverKind
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticAnalysisResult
import org.refactorkit.java.JdtJavaSemanticBindingUse
import org.refactorkit.java.JdtJavaSemanticAnalyzer
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerSymbolsResult
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinLanguageAdapter
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

/** Bounded K5 whole-file type/function package move with fail-closed standalone companion refusal. */
class KotlinJvmMoveDeclarationPlanner private constructor(
    private val kotlin: KotlinLanguageAdapter?,
    private val java: JdtJavaSemanticAnalyzer,
    private val graph: ((ProjectSnapshot) -> KotlinDownstreamPublicTypeRename.MoveGraphImage?)?,
    private val graphClasspath: List<Path>?,
) {
    constructor(kotlin: KotlinLanguageAdapter, java: JdtJavaSemanticAnalyzer = JdtJavaSemanticAnalyzer()) :
        this(kotlin, java, null, null)

    internal constructor(
        classpath: List<Path>,
        graph: (ProjectSnapshot) -> KotlinDownstreamPublicTypeRename.MoveGraphImage?,
    ) : this(null, JdtJavaSemanticAnalyzer(), graph, classpath)
    fun diagnostics(snapshot: ProjectSnapshot): List<Diagnostic> = when (val evidence = analyzeMixed(snapshot)) {
        is MixedEvidence.Available -> evidence.kotlin.diagnostics + javaDiagnostics(evidence.java)
        is MixedEvidence.Refused -> listOf(failure(evidence.code, evidence.message))
    }

    fun preview(
        snapshot: ProjectSnapshot,
        symbolId: SymbolId,
        targetPackage: String,
        acceptExternalConsumerRisk: Boolean = false,
        managedFunctionMove: Boolean = false,
        managedTypeMove: Boolean = false,
    ): PatchPlan {
        if (!PACKAGE.matches(targetPackage) || targetPackage.split('.').any { it in KEYWORDS }) return refused(
            snapshot, "kotlin.moveTargetPackageInvalid", "Kotlin move target package is invalid",
        )
        if (!acceptExternalConsumerRisk) return refused(
            snapshot, "kotlin.moveExternalConsumerApprovalRequired",
            "Public Kotlin/JVM move requires explicit acceptance of unknown external-consumer risk",
        )
        val graphEvidence = if (graph == null) null else when (val evidence = analyzeMixed(snapshot)) {
            is MixedEvidence.Available -> evidence
            is MixedEvidence.Refused -> return refused(snapshot, evidence.code, evidence.message)
        }
        val catalogue = if (graphEvidence != null) {
            val compiler = graphEvidence.kotlin
            KotlinCompilerSymbolsResult.Available(
                checkNotNull(compiler.symbols), compiler.attestation, compiler.usages,
                compiler.externalTypeUsages, compiler.externalCallableUsages, compiler.declarations,
            )
        } else when (val result = checkNotNull(kotlin).compilerSymbols(snapshot)) {
            is KotlinCompilerSymbolsResult.Available -> result
            is KotlinCompilerSymbolsResult.Refused -> return refused(
                snapshot, result.reason.code ?: "kotlin.moveEvidenceUnavailable", result.reason.message,
            )
            is KotlinCompilerSymbolsResult.Error -> return refused(
                snapshot, result.failure.code ?: "kotlin.moveEvidenceUnavailable", result.failure.message,
            )
        }
        val target = catalogue.index.symbols.singleOrNull { it.id == symbolId }
            ?: return refused(snapshot, "kotlin.moveTargetMissing", "Kotlin move target is absent from the compiler catalogue")
        val declaration = catalogue.declarations[target.id]
            ?: return refused(snapshot, "kotlin.moveIdentityUnavailable", "Kotlin move target lacks JVM identity evidence")
        val source = snapshot.file(target.location.path) ?: return refused(
            snapshot, "kotlin.moveDeclarationFileMissing", "Kotlin declaration file is absent from the snapshot",
        )
        val sourceFileName = source.path.fileName?.toString() ?: return refused(
            snapshot, "kotlin.moveDeclarationFileMissing", "Kotlin declaration path has no source filename",
        )
        if (target.kind == Symbol.Kind.OBJECT && declaration.isCompanion) return refused(
            snapshot, "kotlin.moveCompanionStandaloneUnsupported",
            "A companion object cannot be moved independently of its enclosing top-level declaration",
        )
        val isTopLevelType = isPublicTopLevelType(target, declaration)
        val isTopLevelFunctionIdentity = target.kind == Symbol.Kind.FUNCTION && declaration.isTopLevelFunction &&
            declaration.visibility == KotlinDeclarationVisibility.PUBLIC && declaration.jvmOwner.isNotBlank() &&
            declaration.jvmName == target.name && declaration.jvmDescriptor.startsWith("(") &&
            declaration.jvmIdentity == "${declaration.jvmOwner}#${declaration.jvmName}${declaration.jvmDescriptor}"
        if (isTopLevelFunctionIdentity && !declaration.isMovePlainFunction) return refused(
            snapshot, "kotlin.moveFunctionShapeUnsupported",
            "Top-level function move excludes extension, suspend, default, generic, context, annotation, and modifier-dependent shapes",
        )
        if (!managedFunctionMove && isTopLevelFunctionIdentity && declaration.containsCallableReference) return refused(
            snapshot, "kotlin.moveFunctionCallableReferenceUnsupported",
            "Top-level function move requires compiler-PSI proof that the moved declaration contains no callable reference",
        )
        val isTopLevelFunction = isTopLevelFunctionIdentity && declaration.isMovePlainFunction
        if (!isTopLevelType && !isTopLevelFunction) return refused(
            snapshot, "kotlin.moveDeclarationUnsupported",
            "Kotlin move supports qualified public top-level JVM types and one bounded top-level function shape",
        )
        val oldPackage = if (isTopLevelType) declaration.jvmIdentity.substringBeforeLast('.', "")
        else declaration.jvmOwner.substringBeforeLast('.', "")
        if (oldPackage.isEmpty()) return refused(
            snapshot, "kotlin.moveDefaultPackageUnsupported", "Initial Kotlin move does not support the default package",
        )
        if (oldPackage == targetPackage) return refused(
            snapshot, "kotlin.moveNoChange", "Kotlin move source and target packages are identical",
        )
        if (isTopLevelFunction && !boundedTopLevelFunction(source, target, declaration, oldPackage)) return refused(
            snapshot, "kotlin.moveFunctionShapeUnsupported",
            "Top-level function move requires one plain public file-facade function without extension, suspend, default, overload, or JVM-name adaptation",
        )
        if (isTopLevelFunction && catalogue.index.symbols.count { symbol ->
                val evidence = catalogue.declarations[symbol.id]
                symbol.kind == Symbol.Kind.FUNCTION && symbol.name == target.name &&
                    evidence != null && evidence.isTopLevelFunction &&
                    evidence.jvmOwner.substringBeforeLast('.', "") == oldPackage
            } != 1) return refused(
            snapshot, "kotlin.moveFunctionShapeUnsupported",
            "Top-level function move does not support same-package overload families across one or more files",
        )
        val fileDeclarations = supportedFileDeclarations(catalogue, source, target, declaration)
            ?: return refused(
                snapshot, "kotlin.moveFileShapeUnsupported",
                "Kotlin move requires one public target plus only compiler-proven private top-level helpers",
            )
        if (!managedTypeMove && (!isTopLevelFunction || !managedFunctionMove) &&
            fileDeclarations.any { it.evidence.containsCallableReference }
        ) return refused(
            snapshot,
            if (isTopLevelFunction) "kotlin.moveFunctionCallableReferenceUnsupported"
            else "kotlin.moveCallableReferenceUnsupported",
            "Kotlin move requires compiler-PSI proof that every moved top-level declaration contains no callable reference",
        )
        if (isTopLevelFunction && !managedFunctionMove && catalogue.index.symbols.any { symbol ->
                symbol.location.path.normalize() != source.path.normalize() &&
                    catalogue.declarations[symbol.id]?.containsCallableReference == true
            }) return refused(
            snapshot, "kotlin.moveFunctionCallableReferenceUnsupported",
            "Top-level function move refuses Kotlin callable-reference consumers outside the moved file",
        )
        if (isTopLevelFunction && fileDeclarations.count {
                it.symbol.kind == Symbol.Kind.FUNCTION && it.symbol.name == target.name
            } != 1) return refused(
            snapshot, "kotlin.moveFunctionShapeUnsupported",
            "Top-level function move does not support overload families, including private same-name siblings",
        )
        if (isTopLevelFunction && catalogue.index.symbols.any { symbol ->
                val evidence = catalogue.declarations[symbol.id]
                symbol.kind == Symbol.Kind.FUNCTION && symbol.name == target.name &&
                    evidence != null && evidence.isTopLevelFunction &&
                    evidence.jvmOwner.substringBeforeLast('.', "") == targetPackage
            }) return refused(
            snapshot, "kotlin.moveDestinationOverloadUnsupported",
            "Top-level function move would create a same-name overload family in the destination package",
        )
        val allFileDeclarations = catalogue.index.symbols
            .filter { it.location.path.normalize() == source.path.normalize() }
            .map { symbol -> symbol to (catalogue.declarations[symbol.id] ?: return refused(
                snapshot, "kotlin.moveIdentityUnavailable",
                "Kotlin move source file has a declaration without exact JVM identity evidence",
            )) }
        if (allFileDeclarations.isEmpty() ||
            allFileDeclarations.any { !it.second.jvmIdentity.startsWith("$oldPackage.") }) return refused(
            snapshot, "kotlin.moveFileShapeUnsupported",
            "Kotlin move requires package-qualified JVM identity for every declaration in the source file",
        )
        val movedTypeIdentities = allFileDeclarations.filter { it.first.kind in TYPE_KINDS }
            .associate { (_, evidence) ->
                evidence.jvmIdentity to "$targetPackage.${evidence.jvmIdentity.removePrefix("$oldPackage.")}"
            }
        val movedFileIdentities = allFileDeclarations.associate { (_, evidence) ->
            val oldIdentity = evidence.jvmIdentity
            val ownerRelocated = "$targetPackage.${oldIdentity.removePrefix("$oldPackage.")}"
            oldIdentity to movedTypeIdentities.entries.fold(ownerRelocated) { relocated, (oldType, newType) ->
                relocated.replace(
                    "L${oldType.replace('.', '/')};",
                    "L${newType.replace('.', '/')};",
                )
            }
        }
        val publicDeclarations = fileDeclarations.filter {
            it.evidence.visibility == KotlinDeclarationVisibility.PUBLIC
        }
        val movedIdentities = publicDeclarations.associate { declarationInFile ->
            val oldIdentity = declarationInFile.evidence.jvmIdentity
            oldIdentity to movedFileIdentities.getValue(oldIdentity)
        }
        val movedSourceIdentities = publicDeclarations.associate { declarationInFile ->
            declarationInFile.evidence.jvmIdentity to if (isTopLevelFunction) {
                "$targetPackage.${declarationInFile.symbol.name}"
            } else {
                movedIdentities.getValue(declarationInFile.evidence.jvmIdentity)
            }
        }
        if (dynamicRisk(snapshot, publicDeclarations.map { it.symbol.name }.toSet())) return refused(
            snapshot, "kotlin.moveDynamicOrFrameworkReference",
            "Quoted reflection, serialization or framework evidence prevents the bounded Kotlin move row",
        )
        val ownership = snapshot.owningBuildSourceRoots(source.path)
        val ownedRoots = ownership.map { it.root.normalize() }.distinct()
        if (ownership.isEmpty() || ownedRoots.size != 1 ||
            ownership.any { it.generated || it.modelStatus != BuildModelStatus.AVAILABLE }) return refused(
            snapshot, "kotlin.moveSourceOwnershipUnavailable",
            "Kotlin move requires one authoritative non-generated source-root path",
        )
        val destination = ownedRoots.single().resolve(targetPackage.replace('.', '/')).resolve(sourceFileName).normalize()
        val newIdentity = movedIdentities.getValue(declaration.jvmIdentity)
        if (destination == source.path.normalize() || snapshot.files.any { it.path.normalize() == destination } ||
            Files.exists(snapshot.workspace.root.resolve(destination)) ||
            catalogue.declarations.values.any {
                it.jvmIdentity in movedFileIdentities.values && it.jvmIdentity !in movedFileIdentities.keys
            }) return refused(
            snapshot, "kotlin.moveDestinationConflict", "Kotlin move destination already exists",
        )

        val sourcePackageEdit = packageEdit(source, oldPackage, targetPackage)
            ?: return refused(
                snapshot, "kotlin.movePackageDeclarationInvalid", "Kotlin package declaration is not exact",
            )
        val before = graphEvidence ?: when (val evidence = analyzeMixed(snapshot)) {
            is MixedEvidence.Available -> evidence
            is MixedEvidence.Refused -> return refused(snapshot, evidence.code, evidence.message)
        }
        if (before.kotlin.symbolFailure != null || before.kotlin.diagnostics.any { it.severity == Diagnostic.Severity.ERROR } ||
            before.java.warnings.isNotEmpty()) return refused(
            snapshot, "kotlin.moveBaselineIncomplete", "Kotlin move requires complete clean K2/JDT evidence",
            before.kotlin.diagnostics + javaDiagnostics(before.java),
        )
        if (managedTypeMove) {
            val destinations = movedTypeIdentities.values.toSet()
            if (before.java.symbols.any { symbol ->
                    val identity = symbol.jvmIdentity
                    identity?.kind == JdtJavaJvmIdentityKind.TYPE && identity.ownerBinaryName in destinations
                }
            ) return refused(snapshot, "kotlin.moveDestinationConflict", "A saved Java source defines the destination Kotlin type")
            for (identity in destinations) when (destinationFacadeEvidence(snapshot, identity)) {
                DestinationFacadeEvidence.ABSENT -> Unit
                DestinationFacadeEvidence.PRESENT -> return refused(
                    snapshot, "kotlin.moveDestinationConflict", "A dependency already defines the destination Kotlin type",
                )
                DestinationFacadeEvidence.UNAVAILABLE -> return refused(
                    snapshot, "kotlin.moveDestinationEvidenceUnavailable", "The destination Kotlin type cannot be verified against dependencies",
                )
            }
        }
        if (isTopLevelFunction) when (destinationFacadeEvidence(
            snapshot, "$targetPackage.${declaration.jvmOwner.substringAfterLast('.')}",
        )) {
            DestinationFacadeEvidence.ABSENT -> Unit
            DestinationFacadeEvidence.PRESENT -> return refused(
                snapshot, "kotlin.moveDestinationConflict",
                "Top-level function move would collide with a dependency JVM file facade",
            )
            DestinationFacadeEvidence.UNAVAILABLE -> return refused(
                snapshot, "kotlin.moveDestinationEvidenceUnavailable",
                "Top-level function move cannot prove dependency-facade absence in the destination package",
            )
        }
        if (isTopLevelFunction) when (destinationCallableEvidence(snapshot, source, targetPackage, target.name)) {
            DestinationCallableEvidence.ABSENT -> Unit
            DestinationCallableEvidence.PRESENT -> return refused(
                snapshot, "kotlin.moveDestinationOverloadUnsupported",
                "Top-level function move would collide with a dependency callable in the destination package",
            )
            DestinationCallableEvidence.UNAVAILABLE -> return refused(
                snapshot, "kotlin.moveDestinationEvidenceUnavailable",
                "Top-level function move cannot prove dependency-callable absence in the destination package",
            )
        }
        val originalPackageSurvives by lazy {
            catalogue.index.symbols.any { symbol ->
                symbol.location.path.normalize() != source.path.normalize() &&
                    catalogue.declarations[symbol.id]?.jvmOwner?.substringBeforeLast('.', "") == oldPackage
            } || before.java.symbols.any { it.jvmIdentity?.ownerBinaryName?.substringBeforeLast('.', "") == oldPackage } ||
                classpathContainsPackage(snapshot, oldPackage)
        }

        val survivingClassifiers = mutableMapOf<String, Boolean>()
        fun originalClassifierSurvives(name: String): Boolean = survivingClassifiers.getOrPut(name) {
            catalogue.index.symbols.any { symbol ->
                symbol.kind in TYPE_KINDS && symbol.location.path.normalize() != source.path.normalize() &&
                    catalogue.declarations[symbol.id]?.jvmIdentity == name
            } || before.java.symbols.any { it.jvmIdentity?.let { identity ->
                identity.kind == JdtJavaJvmIdentityKind.TYPE && identity.ownerBinaryName == name
            } == true } || destinationFacadeEvidence(snapshot, name) != DestinationFacadeEvidence.ABSENT
        }

        val sourceDirectives = before.kotlin.importDirectives?.let { it[source.path.normalize()].orEmpty() }
        val javaImports = if (managedTypeMove) before.java.bindingUses
            .filter { it.isImport && !it.recovered }
            .groupBy({ it.path.normalize() }, { it.sourceRange.start })
            .mapValues { (_, positions) -> positions.toSet() }
        else emptyMap()
        val sourceReferences = if (managedTypeMove) {
            val fileTypes = fileDeclarations.mapNotNull { (symbol, evidence) ->
                movedTypeIdentities[evidence.jvmIdentity]?.takeIf { symbol.kind in TYPE_KINDS }
                    ?.let { evidence.jvmIdentity to it }
            }.toMap()
            val sourceUses = before.kotlin.usages.mapNotNull { usage ->
                if (usage.location.path.normalize() != source.path.normalize()) return@mapNotNull null
                val identity = before.kotlin.declarations[usage.targetId]?.jvmIdentity ?: return@mapNotNull null
                val owner = identity.substringBefore("#<init>(")
                if (owner in fileTypes) ConsumerUse(owner, usage.location) else null
            }
            val edits = managedTypeConsumerEdits(
                source, sourceUses, fileTypes, oldPackage, sourceDirectives, emptySet(),
                { originalPackageSurvives }, movingSource = true,
            ) ?: return refused(snapshot, "kotlin.moveOutboundEvidenceIncomplete", "Cannot project a Kotlin type reference in the moved file")
            KotlinFunctionConsumer(edits)
        } else if (isTopLevelFunction && managedFunctionMove) {
            val directives = sourceDirectives ?: return refused(snapshot, "kotlin.moveOutboundEvidenceIncomplete", "Kotlin move requires parser-proven import ranges")
            movedFunctionFileEdits(source, before.kotlin, fileDeclarations, directives, oldPackage, targetPackage,
                { originalPackageSurvives }, ::originalClassifierSurvives)
                ?: return refused(snapshot, "kotlin.moveOutboundEvidenceIncomplete", "Cannot project a Kotlin reference in the moved file")
        } else KotlinFunctionConsumer(emptyList())
        val retainedImports = if (isTopLevelFunction && managedFunctionMove || managedTypeMove) {
            originalPackageImports(
                source, before.kotlin, catalogue.index.symbols, sourceDirectives.orEmpty(),
                sourcePackageEdit.range.end, oldPackage,
            ) ?: return refused(snapshot, "kotlin.moveOutboundEvidenceIncomplete", "Cannot insert imports in the moved Kotlin file")
        } else SourcePackageImports()
        val sourceEdits = listOf(sourcePackageEdit) + sourceReferences.edits + listOfNotNull(retainedImports.edit)
        val sourceProjection = BindingProjection(source.content, sourceEdits)
        val expectedOutboundBindings = if (isTopLevelFunction) {
            outboundBindings(before.kotlin, source.path, movedFileIdentities, sourceProjection, sourceReferences.oldImports)
                ?: return refused(
                    snapshot, "kotlin.moveOutboundEvidenceIncomplete",
                    "Top-level function move requires exact outbound K2 binding evidence for the moved file",
                )
        } else emptyMap()
        val relocatedSourceImports = projectRelocatedImports(sourceReferences.oldImports, sourceProjection, targetPackage)
            ?: return refused(snapshot, "kotlin.moveOutboundEvidenceIncomplete", "Cannot project an import in the moved file")
        val callableReferenceRefusal = if (managedTypeMove) "kotlin.moveCallableReferenceUnsupported"
            else "kotlin.moveFunctionCallableReferenceUnsupported"
        val kotlinReferences = if (isTopLevelFunction && managedFunctionMove || managedTypeMove) {
            val references = kotlinCallableReferenceBindings(before.kotlin) ?: return refused(
                snapshot, callableReferenceRefusal,
                "Kotlin move requires complete compiler callable-reference evidence",
            )
            val movingNames = publicDeclarations.map { it.symbol.name }.toSet()
            if (references.any { (location, identity) ->
                    identity == null && (location.path == source.path.normalize() ||
                        referenceName(snapshot, location)?.removeSurrounding("`").let { it == null || it in movingNames })
                }
            ) return refused(snapshot, callableReferenceRefusal,
                "Kotlin move cannot verify a callable reference in the moved file or to the selected name")
            references
        } else emptyMap()
        val publicById = publicDeclarations.associateBy { it.symbol.id }
        val oldCallable = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner,
            declaration.jvmName, declaration.jvmDescriptor)
        val newCallable = oldCallable.copy(ownerBinaryName = newIdentity.substringBefore('#'))
        if (isTopLevelFunction && !managedFunctionMove &&
            (before.java.bindingUses.any { it.jvmIdentity == oldCallable } ||
                before.java.references.any { it.jvmIdentity == oldCallable })
        ) return refused(snapshot, "kotlin.moveFunctionJavaConsumerUnsupported",
            "Direct Java callers require the managed Kotlin move route")
        val javaFunction = if (isTopLevelFunction && managedFunctionMove) {
            javaFunctionMove(snapshot, before.java, oldCallable, newCallable) ?: return refused(
                snapshot, "kotlin.moveFunctionJavaConsumerUnsupported",
                "Top-level function move requires exact Java invocations or non-serializable static method references",
            )
        } else JavaFunctionMove(emptyMap(), emptyMap())
        val javaUses = if (isTopLevelFunction) emptyList() else before.java.bindingUses.filter {
            it.symbolQualifiedName in movedIdentities.keys
        }
        val ordinaryConsumerUses = catalogue.usages.filter {
            it.targetId in publicById.keys && it.location.path.normalize() != source.path.normalize()
        }.map { usage ->
            ConsumerUse(publicById.getValue(usage.targetId).evidence.jvmIdentity, usage.location)
        } + javaUses.map { usage ->
            ConsumerUse(usage.symbolQualifiedName!!, SourceLocation(usage.path, usage.sourceRange))
        }
        val callableConsumerUses = kotlinReferences.mapNotNull { (location, identity) ->
            val targetIdentity = if (managedTypeMove && identity?.contains("#<init>(") == true)
                identity.substringBefore('#') else identity
            targetIdentity?.takeIf { it in movedIdentities && location.path != source.path.normalize() }
                ?.let { ConsumerUse(it, location) }
        }
        val constructorConsumers = if (managedTypeMove) catalogue.usages.mapNotNull { usage ->
            val identity = catalogue.declarations[usage.targetId]?.jvmIdentity ?: return@mapNotNull null
            val owner = identity.substringBefore("#<init>(")
            if (owner == identity || owner !in movedIdentities ||
                usage.location.path.normalize() == source.path.normalize()) return@mapNotNull null
            ConsumerUse(owner, usage.location)
        } else emptyList()
        val downstreamConsumers = if (graph == null) emptyList() else {
            before.kotlin.externalTypeUsages.map { it.jvmBinaryName to it.location } +
                before.kotlin.externalCallableUsages.filter { it.callableName == "<init>" }.map { it.jvmOwner to it.location }
        }.mapNotNull { (owner, location) ->
            owner.takeIf { it in movedIdentities && location.path.normalize() != source.path.normalize() }
                ?.let { ConsumerUse(it, location) }
        }
        val consumerUses = (ordinaryConsumerUses + callableConsumerUses + constructorConsumers + downstreamConsumers).distinct()
        val staticImportEdits = if (managedTypeMove) javaStaticTypeImportEdits(snapshot, before.java, movedTypeIdentities, oldPackage, targetPackage)
            else emptyMap()
        val usePaths = consumerUses.map { it.location.path.normalize() }.toSet() + javaFunction.edits.keys + staticImportEdits.keys
        val oldCallableName = "$oldPackage.${target.name}"
        val newCallableName = movedSourceIdentities[declaration.jvmIdentity]
        val importOnlyConsumers = if (managedFunctionMove && isTopLevelFunction && newCallableName != null) {
            before.kotlin.importDirectives.orEmpty().mapNotNull { (path, directives) ->
                if (path == source.path.normalize() || path in usePaths) return@mapNotNull null
                val file = snapshot.file(path) ?: return@mapNotNull null
                functionImportOnlyEdits(file, directives, oldCallableName, newCallableName,
                    { originalPackageSurvives }, ::originalClassifierSurvives)?.let { path to it }
            }.toMap()
        } else emptyMap()
        val obsoleteTypeImportPaths = if (managedTypeMove && !originalPackageSurvives) snapshot.files.mapNotNull { file ->
            val path = file.path.normalize()
            if (path == source.path.normalize() || path in usePaths) return@mapNotNull null
            val directives = before.kotlin.importDirectives?.let { it[path].orEmpty() }
            path.takeIf { verifiedTypeImports(file, "$oldPackage.*", directives, javaImports[path].orEmpty()).isNotEmpty() }
        } else emptyList()
        val consumerPaths = usePaths + importOnlyConsumers.keys + obsoleteTypeImportPaths
        val usesByPath = consumerUses.groupBy { it.location.path.normalize() }
        if (consumerPaths.any { path -> snapshot.owningBuildSourceRoots(path).any { it.generated } }) return refused(
            snapshot, "kotlin.moveGeneratedReference", "Kotlin move consumer belongs to generated source",
        )
        if ((isTopLevelFunction || managedTypeMove) && consumerPaths.any { path ->
                val roots = snapshot.owningBuildSourceRoots(path)
                roots.isEmpty() || roots.map { it.root.normalize() }.distinct().size != 1 ||
                    roots.any { it.generated || it.modelStatus != BuildModelStatus.AVAILABLE }
            }) return refused(
            snapshot, "kotlin.moveFunctionConsumerOwnershipUnavailable",
            "Top-level function move requires one authoritative non-generated source root for every consumer",
        )

        val edits = mutableListOf<FileEdit>()
        edits += FileEdit.Modify(source.path, sourceEdits)
        val kotlinConsumerBindings = mutableMapOf<Path, KotlinConsumerBindings>()
        for (path in consumerPaths.sortedBy { it.toString() }) {
            val consumer = snapshot.file(path) ?: return refused(
                snapshot, "kotlin.moveReferenceFileMissing", "Kotlin move consumer is absent from the snapshot",
            )
            val pathUses = usesByPath[path].orEmpty()
            val kotlinFunction = importOnlyConsumers[path] ?: if (isTopLevelFunction && path !in javaFunction.edits) {
                topLevelFunctionConsumerEdits(
                    consumer, pathUses,
                    oldCallableName, checkNotNull(newCallableName), target.name,
                    managedFunctionMove,
                    before.kotlin.importDirectives?.let { it[path].orEmpty() },
                ) { originalPackageSurvives }
            } else null
            val consumerEdits = when {
                path in javaFunction.edits -> javaFunction.edits.getValue(path)
                isTopLevelFunction -> kotlinFunction?.edits
                managedTypeMove -> managedTypeConsumerEdits(
                    consumer, pathUses, movedIdentities, oldPackage,
                    before.kotlin.importDirectives?.let { it[path].orEmpty() },
                    javaImports[path].orEmpty(), { originalPackageSurvives },
                )?.plus(staticImportEdits[path].orEmpty())?.distinct()?.takeIf { it.isNotEmpty() }
                publicDeclarations.size == 1 -> consumerEdits(
                    consumer, pathUses.map { it.location }, oldPackage,
                    declaration.jvmIdentity, newIdentity, target.name,
                )
                else -> publicSiblingConsumerEdits(
                    consumer, pathUses, movedIdentities, oldPackage,
                )
            } ?: return refused(
                snapshot,
                when {
                    isTopLevelFunction -> "kotlin.moveFunctionConsumerShapeUnsupported"
                    publicDeclarations.size == 1 -> "kotlin.moveImportShapeUnsupported"
                    else -> "kotlin.movePublicSiblingImportUnsupported"
                },
                when {
                    isTopLevelFunction -> "Top-level function move requires compiler-proven uses with a supported import, same-package call, or fully qualified call"
                    publicDeclarations.size == 1 -> "Kotlin move requires an exact import, same-package use, or fully-qualified compiler-proven target"
                    else -> "Additional public file types require exact explicit/aliased, package-star, same-package, or fully-qualified consumers"
                },
            )
            if (managedFunctionMove && kotlinFunction != null) {
                val projection = BindingProjection(consumer.content, consumerEdits)
                val bindings = outboundBindings(
                    before.kotlin, path, movedFileIdentities, projection, kotlinFunction.oldImports,
                ) ?: return refused(snapshot, "kotlin.moveFunctionConsumerBindingChanged",
                    "Top-level function move cannot verify the bindings of the Kotlin caller")
                val relocatedImports = projectRelocatedImports(kotlinFunction.oldImports, projection, targetPackage)
                    ?: return refused(
                        snapshot, "kotlin.moveFunctionConsumerBindingChanged", "Cannot project the Kotlin import name",
                    )
                val importProofs = relocatedImports + listOfNotNull(kotlinFunction.insertedImport?.let { importEdit ->
                    val importedName = checkNotNull(newCallableName)
                    val tokenOffset = TextEdits.offsetOf(consumer.content, importEdit.range.start) +
                        importEdit.newText.indexOf(importedName) + importedName.length - target.name.length
                    CallableImport(
                        TextEdits.rangeForOffset(TextEdits.apply(consumer.content, consumerEdits), tokenOffset, target.name.length),
                        importedName,
                    )
                })
                kotlinConsumerBindings[path] = KotlinConsumerBindings(bindings, importProofs)
            }
            edits += FileEdit.Modify(path, consumerEdits)
        }
        val expectedKotlinReferences = if (isTopLevelFunction && managedFunctionMove || managedTypeMove) {
            val projections = edits.filterIsInstance<FileEdit.Modify>().associate { edit ->
                edit.path.normalize() to BindingProjection(snapshot.file(edit.path)!!.content, edit.textEdits)
            }
            kotlinReferences.map { (location, identity) ->
                val projection = projections[location.path]
                val range = if (projection == null) location.range else projection.project(location.range)
                    ?: return refused(snapshot, callableReferenceRefusal,
                        "A callable-reference token overlaps a package or import edit")
                val relocatedPath = if (location.path == source.path.normalize()) destination else location.path
                SourceLocation(relocatedPath, range) to (identity?.let { movedFileIdentities[it] ?: it })
            }.toMap()
        } else emptyMap()
        edits += FileEdit.Rename(source.path, destination)
        val workspaceEdit = WorkspaceEdit(edits)
        val staged = runCatching { WorkspaceEditSimulator.apply(snapshot, workspaceEdit) }.getOrElse {
            return refused(snapshot, "kotlin.movePreviewInvalid", it.message ?: "Kotlin move preview is invalid")
        }
        val after = when (val evidence = analyzeMixed(staged)) {
            is MixedEvidence.Available -> evidence
            is MixedEvidence.Refused -> return refused(snapshot, evidence.code, evidence.message)
        }
        val introduced = introducedDiagnostics(
            before.kotlin.diagnostics + javaDiagnostics(before.java),
            after.kotlin.diagnostics + javaDiagnostics(after.java),
        )
        if (introduced.isNotEmpty()) return refused(
            snapshot, "kotlin.moveDiagnosticsRegression",
            "Kotlin move introduces ${introduced.size} compiler error(s)", introduced,
        )
        val stagedOutboundBindings = if (isTopLevelFunction) {
            outboundBindings(after.kotlin, destination, callableImports = relocatedSourceImports + retainedImports.ranges,
                introducedTypeImports = retainedImports.ranges)
                ?: return refused(
                    snapshot, "kotlin.moveOutboundEvidenceIncomplete",
                    "Staged top-level function move lacks exact outbound K2 binding evidence",
                )
        } else emptyMap()
        if (stagedOutboundBindings != expectedOutboundBindings) return refused(
            snapshot, "kotlin.moveOutboundBindingChanged",
            "Staged top-level function move changes an outbound semantic binding",
        )
        if (kotlinConsumerBindings.any { (path, proof) ->
                outboundBindings(after.kotlin, path, callableImports = proof.callableImports) != proof.bindings
            }
        ) {
            return refused(snapshot, "kotlin.moveFunctionConsumerBindingChanged",
                "The staged Kotlin caller changes a compiler-proven binding")
        }
        if (managedTypeMove && !preservesManagedTypeBindings(
                snapshot, staged, source.path, destination, before, after, edits, movedFileIdentities, movedTypeIdentities,
            )
        ) return refused(
            snapshot, "kotlin.moveTypeBindingChanged", "Staged Kotlin type move changes a compiler-proven binding",
        )
        val stagedDeclaration = after.kotlin.declarations.entries.singleOrNull { it.value.jvmIdentity == newIdentity }
        val stagedPublicIds = after.kotlin.declarations.filterValues {
            it.jvmIdentity in movedIdentities.values
        }.keys
        val expectedMovedIdentities = movedFileIdentities.values.toSet()
        val stagedIdentities = after.kotlin.declarations.values.map { it.jvmIdentity }.toSet()
        val stagedKotlinUseCount = after.kotlin.usages.count {
            it.targetId in stagedPublicIds && it.location.path.normalize() != destination
        }
        val expectedKotlinUseCount = ordinaryConsumerUses.count { it.location.path.toString().endsWith(".kt") }
        val stagedJavaUseCount = after.java.bindingUses.count { it.symbolQualifiedName in movedIdentities.values }
        val stagedJavaBindings = javaFunction.edits.keys.associateWith { path -> javaCallableBindings(after.java, path) }
        val javaFunctionBindingsComplete = stagedJavaBindings == javaFunction.expectedBindings &&
            (!isTopLevelFunction || after.java.bindingUses.none { use ->
                use.jvmIdentity == oldCallable ||
                    use.jvmIdentity == newCallable && use.path.normalize() !in javaFunction.edits
            })
        val kotlinUsesComplete = if (isTopLevelFunction) {
            stagedKotlinUseCount == expectedKotlinUseCount
        } else {
            stagedKotlinUseCount >= expectedKotlinUseCount
        }
        if ((isTopLevelFunction && managedFunctionMove || managedTypeMove) &&
            kotlinCallableReferenceBindings(after.kotlin) != expectedKotlinReferences
        ) return refused(snapshot, callableReferenceRefusal,
            "The staged package move changed a compiler-proven Kotlin callable reference")
        if (stagedDeclaration == null || stagedPublicIds.size != publicDeclarations.size ||
            !stagedIdentities.containsAll(expectedMovedIdentities) || !kotlinUsesComplete ||
            !javaFunctionBindingsComplete || stagedJavaUseCount < javaUses.size) return refused(
            snapshot, "kotlin.movePostImageIdentityMissing",
            "Staged K2/JDT evidence does not resolve every moved JVM identity use",
        )
        return PatchPlan(
            operation = "moveDeclaration", status = PatchStatus.PREVIEW, snapshotHash = snapshot.hash,
            confidence = 0.91, requiresUserApproval = true,
            summary = if (isTopLevelFunction) {
                "Move public top-level Kotlin function '${target.name}' from '$oldPackage' to '$targetPackage' across ${consumerPaths.size} compiler-proven consumer file(s)."
            } else {
                "Move ${publicDeclarations.size} public Kotlin type(s) led by '${target.name}' from '$oldPackage' to '$targetPackage' across ${consumerPaths.size} compiler-proven consumer file(s)."
            },
            affectedFiles = workspaceEdit.affectedFiles(), workspaceEdit = workspaceEdit,
            diagnosticsBefore = before.kotlin.diagnostics + javaDiagnostics(before.java),
            diagnosticsAfterPreview = after.kotlin.diagnostics + javaDiagnostics(after.java),
            warnings = listOf("Public JVM package move: unknown external consumers were explicitly accepted for this preview."),
            riskLevel = RiskLevel.HIGH, evidence = RefactoringEvidence.NATIVE_AST,
        )
    }

    private data class JavaFunctionMove(
        val edits: Map<Path, List<TextEdit>>,
        val expectedBindings: Map<Path, Map<SourceRange, JavaCallableBinding>>,
    )

    private data class JavaCallableBinding(
        val identity: JdtJavaJvmIdentity,
        val functionalInterface: JdtJavaFunctionalInterfaceBinding? = null,
    )

    private fun preservesManagedTypeBindings(
        snapshot: ProjectSnapshot,
        staged: ProjectSnapshot,
        source: Path,
        destination: Path,
        before: MixedEvidence.Available,
        after: MixedEvidence.Available,
        edits: List<FileEdit>,
        jvmIdentities: Map<String, String>,
        types: Map<String, String>,
    ): Boolean {
        val textEdits = edits.filterIsInstance<FileEdit.Modify>().associate { it.path.normalize() to it.textEdits }
        for (original in snapshot.files) {
            val path = original.path.normalize()
            val stagedFile = staged.file(if (path == source.normalize()) destination else path) ?: return false
            val projection = textEdits[path]?.let { BindingProjection(original.content, it) }
            when (original.languageId) {
                "kotlin" -> {
                    val expected = outboundBindings(
                        before.kotlin, path, jvmIdentities, projection, ignoreImportsIn = original, relocatedTypes = types,
                    )
                        ?: return false
                    val observed = outboundBindings(after.kotlin, stagedFile.path, ignoreImportsIn = stagedFile)
                    if (expected != observed) return false
                }
                "java" -> {
                    val expected = javaTypeMoveBindings(before.java, original, projection, types) ?: return false
                    if (expected != javaTypeMoveBindings(after.java, stagedFile, null, emptyMap())) return false
                }
            }
        }
        return true
    }

    private fun javaTypeMoveBindings(
        analysis: JdtJavaSemanticAnalysisResult,
        source: SourceFile,
        projection: BindingProjection?,
        types: Map<String, String>,
    ): Map<Pair<SourceRange, JdtJavaJvmIdentity>, Int>? {
        val path = source.path.normalize()
        val uses = analysis.bindingUses.filter { it.path.normalize() == path && !it.recovered }
        val imports = verifiedJavaStaticImports(source, uses).map { it.binding }
        val bindings = (uses.filterNot { it.isImport } + imports)
            .mapNotNull { use -> use.jvmIdentity?.let { use.sourceRange to it } } +
            analysis.invocations.filter { it.path.normalize() == path && !it.methodBindingRecovered }
                .mapNotNull { call -> call.methodJvmIdentity?.let { call.nameRange to it } } +
            analysis.methodReferences.filter { it.path.normalize() == path && !it.recovered }
                .mapNotNull { reference -> reference.methodJvmIdentity?.let { reference.sourceRange to it } }
        return bindings.map { (range, identity) ->
            val projected = if (projection == null) range else projection.project(range, allowContainedEdits = true) ?: return null
            projected to identity.copy(
                ownerBinaryName = types[identity.ownerBinaryName] ?: identity.ownerBinaryName,
                descriptor = relocateDescriptorTypes(identity.descriptor, types),
            )
        }.groupingBy { it }.eachCount()
    }

    private data class JavaStaticImport(val owner: String, val start: Int, val binding: JdtJavaSemanticBindingUse)

    private fun verifiedJavaStaticImports(source: SourceFile, uses: List<JdtJavaSemanticBindingUse>): List<JavaStaticImport> {
        val selectors = uses.filter { it.isImport && !it.recovered }.associateBy {
            TextEdits.offsetOf(source.content, it.sourceRange.end)
        }
        if (selectors.isEmpty()) return emptyList()
        return JAVA_STATIC_IMPORT.findAll(source.content).mapNotNull { directive ->
            val name = directive.groups[1]!!
            val binding = selectors[name.range.last + 1] ?: return@mapNotNull null
            val owner = if (directive.groups[2] == null) name.value.substringBeforeLast('.') else name.value
            JavaStaticImport(owner, name.range.first, binding)
        }.toList()
    }

    private fun javaStaticTypeImportEdits(
        snapshot: ProjectSnapshot,
        analysis: JdtJavaSemanticAnalysisResult,
        types: Map<String, String>,
        oldPackage: String,
        targetPackage: String,
    ): Map<Path, List<TextEdit>> {
        val owners = types.keys.map { it.replace('$', '.') }.toSet()
        return analysis.bindingUses.filter { it.isImport && !it.recovered }.groupBy { it.path.normalize() }
            .mapNotNull { (path, uses) ->
                val source = snapshot.file(path) ?: return@mapNotNull null
                val edits = verifiedJavaStaticImports(source, uses).filter { it.owner in owners }
                    .map { offsetEdit(source.content, it.start, it.start + oldPackage.length, targetPackage) }
                    .distinct()
                if (edits.isEmpty()) null else path to edits
            }.toMap()
    }

    private fun relocateDescriptorTypes(descriptor: String, types: Map<String, String>): String =
        types.entries.fold(descriptor) { value, (old, new) ->
            value.replace("L${old.replace('.', '/')};", "L${new.replace('.', '/')};")
        }

    private fun javaCallableBindings(analysis: JdtJavaSemanticAnalysisResult, path: Path) =
        (analysis.invocations.filter { it.path.normalize() == path && !it.methodBindingRecovered }.mapNotNull { invocation ->
            invocation.methodJvmIdentity?.let { invocation.nameRange to JavaCallableBinding(it) }
        } + analysis.methodReferences.filter { it.path.normalize() == path && !it.recovered }.mapNotNull { reference ->
            val target = reference.staticTarget ?: return@mapNotNull null
            val identity = reference.methodJvmIdentity ?: return@mapNotNull null
            target.nameRange to JavaCallableBinding(identity, target.functionalInterface)
        }).toMap()

    private fun javaFunctionMove(
        snapshot: ProjectSnapshot,
        java: JdtJavaSemanticAnalysisResult,
        old: JdtJavaJvmIdentity,
        new: JdtJavaJvmIdentity,
    ): JavaFunctionMove? {
        val calls = java.invocations.filter { it.methodJvmIdentity == old }
        val references = java.methodReferences.filter { it.methodJvmIdentity == old }
        val uses = java.bindingUses.filter { it.jvmIdentity == old }
        if (uses.any { it.recovered || !it.isKotlinBinaryOwner } ||
            calls.any { it.methodBindingRecovered || it.receiverKind == JdtJavaInvocationReceiverKind.SUPER } ||
            references.any { it.recovered || it.staticTarget == null }
        ) return null
        val callSites = (calls.map { SourceLocation(it.path.normalize(), it.nameRange) } +
            references.map { SourceLocation(it.path.normalize(), it.staticTarget!!.nameRange) }).toSet()
        if (uses.filterNot { it.isImport }.map { SourceLocation(it.path.normalize(), it.sourceRange) }.toSet() != callSites) return null

        val edits = mutableMapOf<Path, List<TextEdit>>()
        val expected = mutableMapOf<Path, Map<SourceRange, JavaCallableBinding>>()
        val ownerName = old.ownerBinaryName.substringAfterLast('.')
        val ownerType = JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, old.ownerBinaryName, "",
            "L${old.ownerBinaryName.replace('.', '/')};")
        for (path in uses.map { it.path.normalize() }.toSet()) {
            val source = snapshot.file(path)?.takeIf { it.languageId == "java" } ?: return null
            val pathCalls = calls.filter { it.path.normalize() == path }
            val pathUses = uses.filter { it.path.normalize() == path }
            val typeUses = java.bindingUses.filter {
                it.path.normalize() == path && it.jvmIdentity == ownerType && !it.recovered && it.isKotlinBinaryOwner
            }
            val staticImports = pathUses.filter { it.isImport }
            val typeImports = typeUses.filter { it.isImport }
            if (staticImports.size > 1 || typeImports.size > 1) return null
            val fileEdits = mutableListOf<TextEdit>()
            val provenReceivers = mutableSetOf<SourceRange>()
            fun qualifierEdit(range: SourceRange, suffix: String): TextEdit? {
                val end = TextEdits.offsetOf(source.content, range.start) - suffix.length
                val start = end - old.ownerBinaryName.length
                if (start < 0 || source.content.substring(start, end) != old.ownerBinaryName ||
                    source.content.substring(end, end + suffix.length) != suffix ||
                    source.content.getOrNull(start - 1)?.let { it.isJvmIdentifierPart() || it == '.' } == true
                ) return null
                return offsetEdit(source.content, start, end, new.ownerBinaryName)
            }
            for (use in staticImports) {
                fileEdits += qualifierEdit(use.sourceRange, ".") ?: return null
            }
            for (use in typeImports) {
                val end = TextEdits.offsetOf(source.content, use.sourceRange.end)
                val start = end - old.ownerBinaryName.length
                if (start < 0 || source.content.substring(start, end) != old.ownerBinaryName ||
                    source.content.getOrNull(start - 1)?.isWhitespace() != true
                ) return null
                fileEdits += offsetEdit(source.content, start, end, new.ownerBinaryName)
            }
            if (pathCalls.any { it.receiverKind == JdtJavaInvocationReceiverKind.IMPLICIT } && staticImports.size != 1) return null
            val qualifiedSites = pathCalls.filter { it.receiverKind == JdtJavaInvocationReceiverKind.EXPLICIT }
                .map { it.nameRange to "." } + references.filter { it.path.normalize() == path }
                .map { it.staticTarget!!.nameRange to "::" }
            for ((range, operator) in qualifiedSites) {
                val suffix = ownerName + operator
                val end = TextEdits.offsetOf(source.content, range.start)
                val start = end - suffix.length
                if (start < 0 || source.content.substring(start, end) != suffix) return null
                val receiver = TextEdits.rangeForOffset(source.content, start, ownerName.length)
                if (typeUses.none { !it.isImport && it.sourceRange == receiver }) return null
                provenReceivers += receiver
                val edit = qualifierEdit(range, operator)
                if (edit != null) fileEdits += edit else if (typeImports.size != 1) return null
            }
            if (fileEdits.isEmpty() || typeUses.any { !it.isImport && it.sourceRange !in provenReceivers }) return null
            val projection = BindingProjection(source.content, fileEdits)
            val projectedBindings = javaCallableBindings(java, path).map { (range, binding) ->
                (projection.project(range) ?: return null) to if (binding.identity == old) binding.copy(identity = new) else binding
            }.toMap()
            edits[path] = fileEdits
            expected[path] = projectedBindings
        }
        return JavaFunctionMove(edits, expected)
    }

    private fun analyzeMixed(snapshot: ProjectSnapshot): MixedEvidence {
        if (graph != null) {
            return graph.invoke(snapshot)?.let { mixedGraphEvidence(snapshot, it) } ?: MixedEvidence.Refused(
                "kotlin.moveDownstreamEvidenceUnavailable",
                "Kotlin move requires clean compiler evidence for the evaluated production and test compile scopes",
            )
        }
        var javaEvidence: JdtJavaSemanticAnalysisResult? = null
        val kotlinResult = checkNotNull(kotlin).compilerDiagnosticsWithOutput(snapshot) { output ->
            javaEvidence = java.analyze(snapshot, additionalClasspathEntries = listOf(output))
        }
        return when (kotlinResult) {
            is KotlinCompilerDiagnosticsResult.Available -> kotlinResult.symbolFailure?.let {
                MixedEvidence.Refused(it.code ?: "kotlin.moveKotlinEvidenceUnavailable", it.message)
            } ?: javaEvidence?.let { MixedEvidence.Available(kotlinResult, it) }
                ?: MixedEvidence.Refused("kotlin.moveBinaryEvidenceUnavailable", "Kotlin move lacks JVM binary evidence")
            is KotlinCompilerDiagnosticsResult.Refused -> MixedEvidence.Refused(
                kotlinResult.reason.code ?: "kotlin.moveEvidenceUnavailable", kotlinResult.reason.message,
            )
            is KotlinCompilerDiagnosticsResult.Error -> MixedEvidence.Refused(
                kotlinResult.failure.code ?: "kotlin.moveEvidenceUnavailable", kotlinResult.failure.message,
            )
        }
    }

    private fun packageEdit(source: SourceFile, oldPackage: String, targetPackage: String): TextEdit? {
        // Kotlin package declarations may carry a trailing line comment (e.g. "// note") that
        // must be preserved byte for byte; only the package token is replaced. The Java form
        // keeps the existing semicolon-terminated exact match.
        val terminator = if (source.languageId == "kotlin") "(?:[ \\t]*;|[ \\t]*//.*$|[ \\t]*$)" else "[ \\t]*;[ \\t]*$"
        val match = Regex(
            "(?m)^[ \\t]*package[ \\t]+(${Regex.escape(oldPackage)})$terminator",
        ).findAll(source.content).toList().singleOrNull() ?: return null
        val range = match.groups[1]!!.range
        return offsetEdit(source.content, range.first, range.last + 1, targetPackage)
    }

    private fun mixedGraphEvidence(
        snapshot: ProjectSnapshot,
        image: KotlinDownstreamPublicTypeRename.MoveGraphImage,
    ): MixedEvidence.Available? {
        val catalogues = image.catalogues
        val first = catalogues.firstOrNull() ?: return null
        if (catalogues.any { it.symbols == null || it.importDirectives == null || it.callableReferences == null }) return null
        val symbols = catalogues.flatMap { checkNotNull(it.symbols).symbols }
        if (symbols.size != symbols.map { it.id }.toSet().size) return null
        val kotlinEvidence = first.copy(
            symbols = SymbolIndex(symbols),
            diagnostics = catalogues.flatMap { it.diagnostics },
            usages = catalogues.flatMap { it.usages },
            externalTypeUsages = catalogues.flatMap { it.externalTypeUsages },
            externalCallableUsages = catalogues.flatMap { it.externalCallableUsages },
            declarations = catalogues.flatMap { it.declarations.entries }.associate { it.key to it.value },
            callableReferences = catalogues.flatMap { checkNotNull(it.callableReferences) },
            importDirectives = catalogues.flatMap { checkNotNull(it.importDirectives).entries }.associate { it.key to it.value },
        )
        val javaEvidence = JdtJavaSemanticAnalysisResult(
            symbols = image.java.flatMap { it.symbols },
            references = image.java.flatMap { it.references },
            warnings = image.java.flatMap { it.warnings },
            bindingUses = image.java.flatMap { it.bindingUses },
            invocations = image.java.flatMap { it.invocations },
            methodReferences = image.java.flatMap { it.methodReferences },
            snapshotHash = snapshot.hash,
        )
        return MixedEvidence.Available(kotlinEvidence, javaEvidence)
    }

    private fun verifiedTypeImports(
        source: SourceFile,
        name: String,
        kotlinDirectives: List<IntRange>?,
        javaImports: Set<SourcePosition>,
    ): List<MatchResult> = when (source.languageId) {
        "kotlin" -> if (kotlinDirectives == null) emptyList()
            else functionImportMatches(source, name, kotlinDirectives, allowAlias = true)
        "java" -> functionImportMatches(source, name, null).filter { match ->
            val lastName = name.removeSuffix(".*").substringAfterLast('.')
            val trailingStar = if (name.endsWith(".*")) 2 else 0
            val offset = match.groups[2]!!.range.last + 1 - trailingStar - lastName.length
            TextEdits.positionForOffset(source.content, offset) in javaImports
        }
        else -> emptyList()
    }

    private fun managedTypeConsumerEdits(
        source: SourceFile,
        uses: List<ConsumerUse>,
        movedIdentities: Map<String, String>,
        oldPackage: String,
        kotlinDirectives: List<IntRange>?,
        javaImports: Set<SourcePosition>,
        originalPackageSurvives: () -> Boolean,
        movingSource: Boolean = false,
    ): List<TextEdit>? {
        if (source.languageId !in setOf("kotlin", "java") ||
            source.languageId == "kotlin" && kotlinDirectives == null) return null
        fun imports(name: String) = verifiedTypeImports(source, name, kotlinDirectives, javaImports)
        val wildcard = imports("$oldPackage.*").singleOrNull()
        val edits = mutableListOf<TextEdit>()
        val importsToAdd = sortedSetOf<String>()
        for ((identity, sites) in uses.groupBy { it.oldIdentity }) {
            val destination = movedIdentities.getValue(identity)
            val name = identity.substringAfterLast('.')
            val explicit = imports(identity)
            edits += explicit.map { match ->
                val start = match.groups[2]!!.range.first
                offsetEdit(source.content, start, start + oldPackage.length, destination.substringBeforeLast('.'))
            }
            var unqualified = false
            for (site in sites) {
                val range = site.location.range
                val start = TextEdits.offsetOf(source.content, range.start)
                val end = TextEdits.offsetOf(source.content, range.end)
                if (explicit.any { start in it.range }) continue
                val nameStart = end - name.length
                val qualified = if (nameStart >= start && source.content.regionMatches(nameStart, name, 0, name.length)) {
                    qualifiedPackageStart(source.content, nameStart, "$oldPackage.")
                } else null
                if (qualified == null) unqualified = true
                else edits += offsetEdit(source.content, qualified, qualified + oldPackage.length, destination.substringBeforeLast('.'))
            }
            if (!movingSource && unqualified && explicit.isEmpty()) importsToAdd += destination
        }

        val newline = if ("\r\n" in source.content) "\r\n" else "\n"
        val semicolon = if (source.languageId == "java") ";" else ""
        val importLines = importsToAdd.joinToString(newline) { "import $it$semicolon" }
        if (wildcard != null && !originalPackageSurvives()) {
            val directive = wildcard.groups[1]!!.range
            edits += offsetEdit(source.content, directive.first, directive.last + 1, importLines)
        } else if (importsToAdd.isNotEmpty()) {
            if (wildcard != null) {
                val afterDirective = wildcard.range.last + 1
                if (!source.content.startsWith(newline, afterDirective)) return null
                val offset = afterDirective + newline.length
                edits += offsetEdit(source.content, offset, offset, importLines + newline)
            } else {
                val first = importsToAdd.first()
                val anchor = samePackageImportEdit(source, oldPackage, first, first.substringAfterLast('.'), kotlinDirectives)
                    ?: return null
                edits += anchor.copy(newText = importLines + newline)
            }
        }
        return edits.distinct()
    }

    private fun publicSiblingConsumerEdits(
        source: SourceFile,
        uses: List<ConsumerUse>,
        movedIdentities: Map<String, String>,
        oldPackage: String,
    ): List<TextEdit>? {
        val oldIdentities = uses.map { it.oldIdentity }.distinct().sorted()
        val explicit = oldIdentities.mapNotNull { oldIdentity ->
            exactImportEdit(source, oldIdentity, movedIdentities.getValue(oldIdentity))
        }
        if (explicit.size == oldIdentities.size) return explicit
        if (explicit.isNotEmpty()) return null
        if (oldIdentities.all { it in source.content }) {
            val qualified = mutableListOf<TextEdit>()
            for (oldIdentity in oldIdentities) {
                qualified += qualifiedUseEdits(
                    source, uses.filter { it.oldIdentity == oldIdentity }.map { it.location },
                    oldIdentity, movedIdentities.getValue(oldIdentity), oldIdentity.substringAfterLast('.'),
                ) ?: return null
            }
            return qualified
        }
        if (oldIdentities.any { it in source.content }) return null
        val terminator = if (source.languageId == "java") "\\s*;" else ""
        val stars = Regex(
            "(?m)^[ \\t]*import\\s+${Regex.escape(oldPackage)}\\.\\*$terminator[ \\t]*$",
        ).findAll(source.content).toList()
        val samePackage = exactPackage(source) == oldPackage
        if ((!samePackage && stars.size != 1) || (samePackage && stars.isNotEmpty())) return null
        val anchor = if (samePackage) packageLine(source) ?: return null else stars.single()
        val newline = if ("\r\n" in source.content) "\r\n" else "\n"
        var insertionOffset = anchor.range.last + 1
        if (source.content.startsWith(newline, insertionOffset)) insertionOffset += newline.length
        val semicolon = if (source.languageId == "java") ";" else ""
        val imports = oldIdentities.map { movedIdentities.getValue(it) }.sorted()
            .joinToString(separator = newline, postfix = newline) { "import $it$semicolon" }
        return listOf(offsetEdit(source.content, insertionOffset, insertionOffset, imports))
    }

    private fun topLevelFunctionConsumerEdits(
        source: SourceFile,
        uses: List<ConsumerUse>,
        oldSourceIdentity: String,
        newSourceIdentity: String,
        simpleName: String,
        managedFunctionMove: Boolean,
        importDirectives: List<IntRange>?,
        originalPackageSurvives: () -> Boolean,
    ): KotlinFunctionConsumer? {
        if (source.languageId != "kotlin" || uses.isEmpty()) return null
        if (managedFunctionMove && importDirectives == null) return null
        if (!managedFunctionMove && Regex("::\\s*${Regex.escape(simpleName)}\\b").containsMatchIn(source.content)) return null
        val oldPackage = oldSourceIdentity.substringBeforeLast('.')
        val wildcardImports = functionImportMatches(source, "$oldPackage.*", importDirectives.takeIf { managedFunctionMove })
        if (wildcardImports.size > 1 || !managedFunctionMove && wildcardImports.isNotEmpty()) return null
        val wildcard = wildcardImports.singleOrNull()
        val tokenOffsets = uses.map { use ->
            val start = runCatching { TextEdits.offsetOf(source.content, use.location.range.start) }.getOrNull()
                ?: return null
            val end = runCatching { TextEdits.offsetOf(source.content, use.location.range.end) }.getOrNull()
                ?: return null
            if (start !in 0..end || end > source.content.length ||
                source.content.substring(start, end) != simpleName) return null
            start
        }.distinct()
        val imports = functionImportMatches(source, oldSourceIdentity, importDirectives.takeIf { managedFunctionMove },
            trailingComment = managedFunctionMove)
        if (imports.size > 1 || !managedFunctionMove && imports.size != 1) return null
        val importStart = imports.singleOrNull()?.groups?.get(2)?.range?.first
        val oldPrefix = "$oldPackage."
        val newPackage = newSourceIdentity.substringBeforeLast('.')
        val qualifiedStarts = if (managedFunctionMove) tokenOffsets.mapNotNull {
            qualifiedPackageStart(source.content, it, oldPrefix)
        } else emptyList()
        val knownOccurrences = (qualifiedStarts + listOfNotNull(importStart)).sorted()
        if (occurrenceOffsets(source.content, oldSourceIdentity) != knownOccurrences) return null

        val qualifiedEdits = qualifiedStarts.map { start ->
            offsetEdit(source.content, start, start + oldPackage.length, newPackage)
        }
        val preserveWildcard = wildcard != null && originalPackageSurvives()
        val qualifiedOnly = qualifiedStarts.size == tokenOffsets.size
        val wildcardRemoval = if (wildcard != null && !preserveWildcard && (importStart != null || qualifiedOnly)) {
            val directive = wildcard.groups[1]!!.range
            listOf(offsetEdit(source.content, directive.first, directive.last + 1, ""))
        } else emptyList()
        if (importStart != null) {
            if (!managedFunctionMove) return KotlinFunctionConsumer(
                listOf(offsetEdit(source.content, importStart, importStart + oldSourceIdentity.length, newSourceIdentity)),
            )
            val importEdit = offsetEdit(source.content, importStart, importStart + oldPackage.length, newPackage)
            val nameRange = TextEdits.rangeForOffset(source.content, importStart + oldPrefix.length, simpleName.length)
            return KotlinFunctionConsumer(qualifiedEdits + wildcardRemoval + importEdit, oldImports = listOf(CallableImport(nameRange, oldSourceIdentity)))
        }
        if (qualifiedOnly) return KotlinFunctionConsumer(qualifiedEdits + wildcardRemoval)
        val insertedImport = if (wildcard != null) {
            if (preserveWildcard) {
                val newline = if ("\r\n" in source.content) "\r\n" else "\n"
                val afterDirective = wildcard.range.last + 1
                if (!source.content.startsWith(newline, afterDirective)) return null
                val offset = afterDirective + newline.length
                offsetEdit(source.content, offset, offset, "import $newSourceIdentity$newline")
            } else {
                val imported = wildcard.groups[2]!!.range
                offsetEdit(source.content, imported.first, imported.last + 1, newSourceIdentity)
            }
        } else samePackageImportEdit(source, oldPackage, newSourceIdentity, simpleName, importDirectives) ?: return null
        return KotlinFunctionConsumer(qualifiedEdits + insertedImport, insertedImport = insertedImport)
    }

    private fun functionImportMatches(
        source: SourceFile,
        importedName: String,
        importDirectives: List<IntRange>?,
        allowAlias: Boolean = false,
        trailingComment: Boolean = true,
    ): List<MatchResult> {
        val alias = if (allowAlias) "(?:[ \t]+as[ \t]+(?:[A-Za-z_][A-Za-z0-9_]*|`[^`\r\n]+`))?" else ""
        val comment = if (trailingComment) "(?:[ \t]*//[^\\r\\n]*)?" else ""
        return Regex("(?m)^[ \t]*(import[ \t]+(${Regex.escape(importedName)})$alias(?:[ \t]*;)?)$comment[ \t]*$")
            .findAll(source.content).filter { isImportDirective(it, importDirectives) }.toList()
    }

    private fun qualifiedPackageStart(content: String, tokenStart: Int, packagePrefix: String): Int? {
        val start = tokenStart - packagePrefix.length
        return start.takeIf { it >= 0 && content.startsWith(packagePrefix, it) && content.getOrNull(it - 1) != '.' }
    }

    private fun projectRelocatedImports(
        imports: List<CallableImport>,
        projection: BindingProjection,
        targetPackage: String,
    ): List<CallableImport>? = imports.map { imported ->
        CallableImport(projection.project(imported.range) ?: return null, "$targetPackage.${imported.name.substringAfterLast('.')}")
    }

    private fun movedFunctionFileEdits(
        source: SourceFile,
        kotlin: KotlinCompilerDiagnosticsResult.Available,
        declarations: List<FileDeclaration>,
        importDirectives: List<IntRange>,
        oldPackage: String,
        targetPackage: String,
        originalPackageSurvives: () -> Boolean,
        originalClassifierSurvives: (String) -> Boolean,
    ): KotlinFunctionConsumer? {
        val imports = declarations.map { it.symbol.name }.distinct().map { name ->
            relocateFunctionImports(source, importDirectives, oldPackage, targetPackage, name, originalClassifierSurvives)
        }
        val movingNames = declarations.associate { it.symbol.id to it.symbol.name }
        val prefix = "$oldPackage."
        val qualified = kotlin.usages.mapNotNull { use ->
            if (use.location.path.normalize() != source.path.normalize()) return@mapNotNull null
            val name = movingNames[use.targetId] ?: return@mapNotNull null
            val tokenStart = runCatching { TextEdits.offsetOf(source.content, use.location.range.start) }.getOrNull()
                ?: return null
            if (referenceNameInSource(source, use.location.range) != name) return@mapNotNull null
            val start = qualifiedPackageStart(source.content, tokenStart, prefix) ?: return@mapNotNull null
            offsetEdit(source.content, start, start + oldPackage.length, targetPackage)
        }.distinct()
        val wildcardRemovals = obsoleteFunctionWildcards(source, importDirectives, oldPackage, originalPackageSurvives)
        return KotlinFunctionConsumer(wildcardRemovals + imports.flatMap { it.edits } + qualified,
            oldImports = imports.flatMap { it.oldImports })
    }

    private fun originalPackageImports(
        source: SourceFile,
        kotlin: KotlinCompilerDiagnosticsResult.Available,
        symbols: List<Symbol>,
        importDirectives: List<IntRange>,
        packageNameEnd: SourcePosition,
        oldPackage: String,
    ): SourcePackageImports? {
        if (functionImportMatches(source, "$oldPackage.*", importDirectives).isNotEmpty()) return SourcePackageImports()
        val sourcePath = source.path.normalize()
        val declarations = symbols.filter { symbol ->
            val evidence = kotlin.declarations[symbol.id]
            symbol.location.path.normalize() != sourcePath && evidence?.isTopLevelDeclaration == true &&
                evidence.visibility != KotlinDeclarationVisibility.PRIVATE &&
                evidence.jvmOwner.substringBeforeLast('.') == oldPackage &&
                (symbol.kind in TYPE_KINDS || symbol.kind in setOf(Symbol.Kind.FUNCTION, Symbol.Kind.PROPERTY, Symbol.Kind.CONSTANT))
        }.associateBy { it.id }
        val typePrefix = "$oldPackage."
        val names = linkedSetOf<String>()
        fun remember(location: SourceLocation, name: String, hasReceiver: Boolean = false) {
            if (location.path.normalize() != sourcePath || !KOTLIN_IMPORT_NAME.matches(name) || name in KEYWORDS) return
            val start = runCatching { TextEdits.offsetOf(source.content, location.range.start) }.getOrNull() ?: return
            if (importDirectives.any { start in it } || referenceNameInSource(source, location.range) != name) return
            if (qualifiedPackageStart(source.content, start, typePrefix) != null) return
            var previous = start - 1
            while (previous >= 0 && source.content[previous].isWhitespace()) previous--
            if (!hasReceiver && source.content.getOrNull(previous) == '.') return
            names += name
        }
        kotlin.usages.forEach { use ->
            val symbol = declarations[use.targetId] ?: return@forEach
            remember(use.location, symbol.name, kotlin.declarations[use.targetId]?.hasExtensionReceiver == true)
        }
        kotlin.callableReferences.orEmpty().forEach { reference ->
            val symbol = declarations[reference.targetId]
            if (symbol != null) remember(reference.location, symbol.name)
            reference.binaryFunction?.let { binary ->
                val importName = binary.kotlinImportName ?: return@let
                if (importName.substringBeforeLast('.') == oldPackage) {
                    remember(reference.location, importName.substringAfterLast('.'), binary.kotlinImportHasReceiver)
                }
            }
        }
        kotlin.externalTypeUsages.forEach { use ->
            if (use.jvmBinaryName.substringBeforeLast('.') == oldPackage && '$' !in use.jvmBinaryName) {
                remember(use.location, use.jvmBinaryName.substringAfterLast('.'))
            }
        }
        kotlin.externalCallableUsages.forEach { use ->
            val importName = use.kotlinImportName ?: return@forEach
            if (importName.substringBeforeLast('.') == oldPackage) {
                remember(use.location, importName.substringAfterLast('.'), use.kotlinImportHasReceiver)
            }
        }
        val missing = names.sorted().map { "$oldPackage.$it" }
            .filter { functionImportMatches(source, it, importDirectives).isEmpty() }
        if (missing.isEmpty()) return SourcePackageImports()

        val packageEnd = TextEdits.offsetOf(source.content, packageNameEnd)
        val lineEnd = source.content.indexOf('\n', packageEnd)
        if (lineEnd < 0 ||
            !PACKAGE_LINE_TAIL.matches(source.content.substring(packageEnd, lineEnd).removeSuffix("\r"))) return null
        val newline = if (source.content.getOrNull(lineEnd - 1) == '\r') "\r\n" else "\n"
        val insertion = offsetEdit(source.content, lineEnd + 1, lineEnd + 1,
            missing.joinToString(newline, postfix = newline) { "import $it" })
        val ranges = missing.mapIndexed { index, name ->
            val first = "import ".length + oldPackage.length + 1
            val line = packageNameEnd.line + 1 + index
            CallableImport(SourceRange(SourcePosition(line, first), SourcePosition(line, "import ".length + name.length)), name)
        }
        return SourcePackageImports(insertion, ranges)
    }

    private fun functionImportOnlyEdits(
        source: SourceFile,
        importDirectives: List<IntRange>,
        oldName: String,
        newName: String,
        originalPackageSurvives: () -> Boolean,
        originalClassifierSurvives: (String) -> Boolean,
    ): KotlinFunctionConsumer? {
        val oldPackage = oldName.substringBeforeLast('.')
        val imports = relocateFunctionImports(source, importDirectives, oldPackage,
            newName.substringBeforeLast('.'), oldName.substringAfterLast('.'), originalClassifierSurvives)
        val removals = obsoleteFunctionWildcards(source, importDirectives, oldPackage, originalPackageSurvives)
        return imports.copy(edits = removals + imports.edits).takeIf { it.edits.isNotEmpty() }
    }

    private fun obsoleteFunctionWildcards(
        source: SourceFile,
        importDirectives: List<IntRange>,
        oldPackage: String,
        originalPackageSurvives: () -> Boolean,
    ): List<TextEdit> {
        val wildcards = functionImportMatches(source, "$oldPackage.*", importDirectives)
        if (wildcards.isEmpty() || originalPackageSurvives()) return emptyList()
        return wildcards.map { match ->
            val directive = match.groups[1]!!.range
            offsetEdit(source.content, directive.first, directive.last + 1, "")
        }
    }

    private fun relocateFunctionImports(
        source: SourceFile,
        importDirectives: List<IntRange>,
        oldPackage: String,
        newPackage: String,
        simpleName: String,
        originalClassifierSurvives: (String) -> Boolean,
    ): KotlinFunctionConsumer {
        val oldName = "$oldPackage.$simpleName"
        val explicit = functionImportMatches(source, oldName, importDirectives, allowAlias = true)
        val relocated = explicit.takeIf { it.isNotEmpty() && !originalClassifierSurvives(oldName) }.orEmpty()
        val replacements = relocated.map { match ->
            val start = match.groups[2]!!.range.first
            offsetEdit(source.content, start, start + oldPackage.length, newPackage)
        }
        val imports = relocated.map { match ->
            val end = match.groups[2]!!.range.last + 1
            CallableImport(TextEdits.rangeForOffset(source.content, end - simpleName.length, simpleName.length), oldName)
        }
        return KotlinFunctionConsumer(replacements, oldImports = imports)
    }

    private fun exactImportEdit(source: SourceFile, oldIdentity: String, newIdentity: String): TextEdit? {
        val terminator = if (source.languageId == "java") "\\s*;" else ""
        val explicit = Regex(
            "(?m)^[ \\t]*import\\s+(${Regex.escape(oldIdentity)})$terminator[ \\t]*$",
        ).findAll(source.content).toList()
        val aliased = if (source.languageId == "kotlin") Regex(
            "(?m)^[ \\t]*import\\s+(${Regex.escape(oldIdentity)})\\s+as\\s+" +
                "[A-Za-z_][A-Za-z0-9_]*[ \\t]*$",
        ).findAll(source.content).toList() else emptyList()
        val matches = explicit + aliased
        if (matches.size != 1) return null
        val range = matches.single().groups[1]!!.range
        if (occurrenceOffsets(source.content, oldIdentity) != listOf(range.first)) return null
        return offsetEdit(source.content, range.first, range.last + 1, newIdentity)
    }

    private fun consumerEdits(
        source: SourceFile,
        locations: List<SourceLocation>,
        oldPackage: String,
        oldIdentity: String,
        newIdentity: String,
        simpleName: String,
    ): List<TextEdit>? {
        val terminator = if (source.languageId == "java") "\\s*;" else ""
        val explicit = Regex(
            "(?m)^[ \\t]*import\\s+(${Regex.escape(oldIdentity)})$terminator[ \\t]*$",
        ).findAll(source.content).toList()
        if (explicit.size == 1) {
            val range = explicit.single().groups[1]!!.range
            if (occurrenceOffsets(source.content, oldIdentity) != listOf(range.first)) return null
            return listOf(offsetEdit(source.content, range.first, range.last + 1, newIdentity))
        }
        if (explicit.isNotEmpty()) return null
        val aliased = if (source.languageId == "kotlin") Regex(
            "(?m)^[ \\t]*import\\s+(${Regex.escape(oldIdentity)})\\s+as\\s+" +
                "[A-Za-z_][A-Za-z0-9_]*[ \\t]*$",
        ).findAll(source.content).toList() else emptyList()
        if (aliased.size == 1) {
            val range = aliased.single().groups[1]!!.range
            if (occurrenceOffsets(source.content, oldIdentity) != listOf(range.first)) return null
            return listOf(offsetEdit(source.content, range.first, range.last + 1, newIdentity))
        }
        if (aliased.isNotEmpty()) return null
        val star = Regex(
            "(?m)^[ \\t]*import\\s+${Regex.escape(oldPackage)}\\.\\*$terminator[ \\t]*$",
        ).findAll(source.content).toList()
        if (star.size == 1) {
            if (oldIdentity in source.content) return null
            val newline = if ("\r\n" in source.content) "\r\n" else "\n"
            var insertionOffset = star.single().range.last + 1
            if (source.content.startsWith(newline, insertionOffset)) insertionOffset += newline.length
            val semicolon = if (source.languageId == "java") ";" else ""
            return listOf(offsetEdit(
                source.content, insertionOffset, insertionOffset,
                "import $newIdentity$semicolon$newline",
            ))
        }
        if (star.isNotEmpty()) return null
        if (oldIdentity in source.content) return qualifiedUseEdits(
            source, locations, oldIdentity, newIdentity, simpleName,
        )
        return samePackageImportEdit(source, oldPackage, newIdentity, simpleName)?.let(::listOf)
    }

    private fun isImportDirective(match: MatchResult, importDirectives: List<IntRange>?): Boolean {
        val keyword = match.range.first + match.value.indexOf("import")
        return importDirectives == null || importDirectives.any { it.first == keyword }
    }

    private fun samePackageImportEdit(
        source: SourceFile,
        oldPackage: String,
        newIdentity: String,
        simpleName: String,
        importDirectives: List<IntRange>? = null,
    ): TextEdit? {
        if (exactPackage(source) != oldPackage) return null
        val unsafeImport = Regex(
            "(?m)^[ \\t]*import\\s+(?:static\\s+)?(?:${Regex.escape(oldPackage)}\\.\\*|" +
                "[A-Za-z_][A-Za-z0-9_.]*\\.${Regex.escape(simpleName)})(?:\\s+as\\s+\\w+)?[ \\t]*;?[ \\t]*$",
        )
        if (unsafeImport.findAll(source.content).any { isImportDirective(it, importDirectives) }) return null
        val packageMatch = packageLine(source) ?: return null
        val newline = if ("\r\n" in source.content) "\r\n" else "\n"
        var insertionOffset = packageMatch.range.last + 1
        if (source.content.startsWith(newline, insertionOffset)) insertionOffset += newline.length
        val semicolon = if (source.languageId == "java") ";" else ""
        return offsetEdit(
            source.content, insertionOffset, insertionOffset,
            "import $newIdentity$semicolon$newline",
        )
    }

    private fun qualifiedUseEdits(
        source: SourceFile,
        locations: List<SourceLocation>,
        oldIdentity: String,
        newIdentity: String,
        simpleName: String,
    ): List<TextEdit>? {
        val prefixLength = oldIdentity.length - simpleName.length
        val ranges = locations.map { location ->
            val tokenStart = runCatching { TextEdits.offsetOf(source.content, location.range.start) }.getOrNull()
                ?: return null
            val tokenEnd = runCatching { TextEdits.offsetOf(source.content, location.range.end) }.getOrNull()
                ?: return null
            val start = tokenStart - prefixLength
            if (start < 0 || tokenEnd <= tokenStart ||
                source.content.substring(tokenStart, tokenEnd) != simpleName ||
                source.content.substring(start, tokenEnd) != oldIdentity) return null
            start until tokenEnd
        }.distinctBy { it.first to it.last }.sortedBy { it.first }
        if (ranges.isEmpty() || occurrenceOffsets(source.content, oldIdentity) != ranges.map { it.first }) return null
        return ranges.map { range ->
            offsetEdit(source.content, range.first, range.last + 1 - simpleName.length, newIdentity.dropLast(simpleName.length))
        }
    }

    private fun occurrenceOffsets(content: String, value: String): List<Int> {
        val offsets = mutableListOf<Int>()
        var next = content.indexOf(value)
        while (next >= 0) {
            val before = content.getOrNull(next - 1)
            val after = content.getOrNull(next + value.length)
            if (before?.isJvmIdentifierPart() != true && after?.isJvmIdentifierPart() != true) offsets += next
            next = content.indexOf(value, next + value.length)
        }
        return offsets
    }

    private fun Char.isJvmIdentifierPart(): Boolean = isLetterOrDigit() || this == '_' || this == '$'

    private fun exactPackage(source: SourceFile): String? = packageLine(source)?.groups?.get(1)?.value

    private fun packageLine(source: SourceFile): MatchResult? {
        val terminator = if (source.languageId == "java") "[ \\t]*;" else "[ \\t]*;?"
        val matches = Regex(
            "(?m)^[ \\t]*package[ \\t]+([A-Za-z_][A-Za-z0-9_.]*)$terminator[ \\t]*$",
        ).findAll(source.content).toList()
        return matches.singleOrNull()
    }

    private fun moveClasspathArchives(snapshot: ProjectSnapshot): List<Path>? {
        val classpath = graphClasspath ?: snapshot.buildModels.singleOrNull {
            it.providerId == "kotlin-jvm-projection-v1"
        }?.modules?.flatMap { it.sourceSets }?.flatMap { it.classpathEntries } ?: return null
        return classpath.distinct().map { configured ->
            val path = if (configured.isAbsolute) configured.normalize()
                else snapshot.workspace.root.resolve(configured).normalize()
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path) ||
                !path.fileName.toString().endsWith(".jar", ignoreCase = true)) return null
            path
        }
    }

    private fun classpathContainsPackage(snapshot: ProjectSnapshot, packageName: String): Boolean = runCatching {
        val archives = moveClasspathArchives(snapshot) ?: return true
        val prefix = "${packageName.replace('.', '/')}/"
        archives.any { path ->
            JarFile(path.toFile(), false).use { jar ->
                jar.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".class") }.any { entry ->
                    val classPath = if (entry.name.startsWith("META-INF/versions/")) {
                        entry.name.removePrefix("META-INF/versions/").substringAfter('/', "")
                    } else entry.name
                    classPath.startsWith(prefix) && classPath.lastIndexOf('/') == prefix.length - 1
                }
            }
        }
    }.getOrDefault(true)

    private fun destinationFacadeEvidence(
        snapshot: ProjectSnapshot,
        jvmOwner: String,
    ): DestinationFacadeEvidence = runCatching {
        val classEntry = "${jvmOwner.replace('.', '/')}.class"
        val archives = moveClasspathArchives(snapshot) ?: return DestinationFacadeEvidence.UNAVAILABLE
        for (path in archives) {
            JarFile(path.toFile(), false).use { jar ->
                if (jar.getJarEntry(classEntry) != null || jar.entries().asSequence().any { entry ->
                        !entry.isDirectory && entry.name.startsWith("META-INF/versions/") &&
                            entry.name.endsWith("/$classEntry")
                    }) return DestinationFacadeEvidence.PRESENT
            }
        }
        DestinationFacadeEvidence.ABSENT
    }.getOrElse { DestinationFacadeEvidence.UNAVAILABLE }

    private fun destinationCallableEvidence(
        snapshot: ProjectSnapshot,
        source: SourceFile,
        targetPackage: String,
        callableName: String,
    ): DestinationCallableEvidence {
        val parent = source.path.parent ?: return DestinationCallableEvidence.UNAVAILABLE
        val occupied = snapshot.trackedFiles.map { it.path.normalize() }.toSet()
        val probePath = (0..16).asSequence()
            .map { suffix ->
                val marker = if (suffix == 0) "" else "_$suffix"
                parent.resolve("__RefactorKitDestinationProbe$marker.kt").normalize()
            }
            .firstOrNull { it !in occupied } ?: return DestinationCallableEvidence.UNAVAILABLE
        val probe = SourceFile(
            probePath,
            "package __refactorkit_destination_probe\nimport $targetPackage.$callableName\n",
            "kotlin",
        )
        val unresolvedNames = (targetPackage.split('.') + callableName).toSet()
        return when (val result = checkNotNull(kotlin).compilerDiagnostics(snapshot.copy(files = snapshot.files + probe))) {
            is KotlinCompilerDiagnosticsResult.Available -> {
                val errors = result.diagnostics.filter { it.severity == Diagnostic.Severity.ERROR }
                val absent = errors.size == 1 && errors.single().let { diagnostic ->
                    diagnostic.location?.path?.normalize() == probePath && unresolvedNames.any { unresolved ->
                        diagnostic.message == "Unresolved reference '$unresolved'."
                    }
                }
                when {
                    errors.isEmpty() -> DestinationCallableEvidence.PRESENT
                    absent -> DestinationCallableEvidence.ABSENT
                    else -> DestinationCallableEvidence.UNAVAILABLE
                }
            }
            is KotlinCompilerDiagnosticsResult.Error,
            is KotlinCompilerDiagnosticsResult.Refused -> DestinationCallableEvidence.UNAVAILABLE
        }
    }

    private fun kotlinCallableReferenceBindings(
        result: KotlinCompilerDiagnosticsResult.Available,
    ): Map<SourceLocation, String?>? {
        val bindings = mutableMapOf<SourceLocation, String?>()
        for (reference in result.callableReferences ?: return null) {
            val location = reference.location.copy(path = reference.location.path.normalize())
            if (location in bindings) return null
            val target = reference.targetId?.let { result.declarations[it]?.jvmIdentity ?: return null }
            bindings[location] = target ?: reference.binaryFunction?.let { binary ->
                val identity = "${binary.jvmOwner}#${binary.callableName}${binary.jvmDescriptor}"
                if (graph != null && result.declarations.values.any { it.jvmIdentity == identity }) identity
                else "external-reference:$identity:${binary.kotlinImportName}"
            }
        }
        return bindings
    }

    private fun referenceName(snapshot: ProjectSnapshot, location: SourceLocation): String? {
        val source = snapshot.file(location.path) ?: return null
        return referenceNameInSource(source, location.range)
    }

    private fun referenceNameInSource(source: SourceFile, range: SourceRange): String? =
        runCatching {
            val start = TextEdits.offsetOf(source.content, range.start)
            val end = TextEdits.offsetOf(source.content, range.end)
            source.content.substring(start, end)
        }.getOrNull()

    private fun outboundBindings(
        result: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        relocation: Map<String, String> = emptyMap(),
        projection: BindingProjection? = null,
        callableImports: List<CallableImport> = emptyList(),
        introducedTypeImports: List<CallableImport> = emptyList(),
        ignoreImportsIn: SourceFile? = null,
        relocatedTypes: Map<String, String> = emptyMap(),
    ): Map<String, Int>? {
        val normalizedPath = path.normalize()
        val directives = if (ignoreImportsIn == null) emptyList() else {
            (result.importDirectives ?: return null)[normalizedPath].orEmpty()
        }
        fun isCode(location: SourceLocation): Boolean {
            if (location.path.normalize() != normalizedPath) return false
            if (ignoreImportsIn == null) return true
            val offset = TextEdits.offsetOf(ignoreImportsIn.content, location.range.start)
            return directives.none { offset in it }
        }
        val bindings = mutableListOf<String>()
        for (usage in result.usages.filter { isCode(it.location) }) {
            val identity = result.declarations[usage.targetId]?.jvmIdentity ?: return null
            if (introducedTypeImports.any { usage.location.range == it.range && identity == it.name }) continue
            val location = bindingLocation(usage.location, projection) ?: return null
            bindings += "$location:source:${relocation[identity] ?: relocateDescriptorTypes(identity, relocatedTypes)}"
        }
        result.externalTypeUsages.filter { isCode(it.location) }.forEach { usage ->
            // The bridge may report the callable import token in its external type inventory.
            if (callableImports.any { usage.location.range == it.range && usage.jvmBinaryName == it.name }) {
                return@forEach
            }
            if (usage.jvmBinaryName.isBlank()) return null
            val location = bindingLocation(usage.location, projection) ?: return null
            bindings += "$location:external-type:${relocatedTypes[usage.jvmBinaryName] ?: usage.jvmBinaryName}"
        }
        result.externalCallableUsages.filter { isCode(it.location) }.forEach { usage ->
            if (usage.jvmOwner.isBlank() || usage.callableName.isBlank() || usage.jvmDescriptor.isBlank()) return null
            val location = bindingLocation(usage.location, projection) ?: return null
            val owner = relocatedTypes[usage.jvmOwner] ?: usage.jvmOwner
            val descriptor = relocateDescriptorTypes(usage.jvmDescriptor, relocatedTypes)
            bindings += "$location:external-callable:$owner#${usage.callableName}$descriptor:" + usage.kotlinImportName.orEmpty()
        }
        return bindings.groupingBy { it }.eachCount()
    }

    private fun bindingLocation(location: SourceLocation, projection: BindingProjection?): String? {
        val range = if (projection == null) location.range else projection.project(location.range) ?: return null
        return with(range) { "${start.line}:${start.character}-${end.line}:${end.character}" }
    }

    private fun dynamicRisk(snapshot: ProjectSnapshot, simpleNames: Set<String>): Boolean {
        val quotedNames = simpleNames.map { simpleName ->
            Regex("[\\\"'][^\\\"'\\n]*\\b${Regex.escape(simpleName)}\\b[^\\\"'\\n]*[\\\"']")
        }
        val frameworkAnnotation = Regex("@(Entity|Table|JsonTypeName|JsonSubTypes|Component|Service|Repository|Controller)\\b")
        return snapshot.files.any { file ->
            file.languageId in setOf("java", "kotlin") &&
                (quotedNames.any { it.containsMatchIn(file.content) } || frameworkAnnotation.containsMatchIn(file.content))
        }
    }

    private fun boundedTopLevelFunction(
        source: SourceFile,
        target: Symbol,
        evidence: KotlinCompilerDeclarationEvidence,
        oldPackage: String,
    ): Boolean {
        val fileName = source.path.fileName?.toString() ?: return false
        if (source.languageId != "kotlin" || !fileName.endsWith(".kt")) return false
        if (evidence.jvmOwner.substringBeforeLast('.', "") != oldPackage ||
            evidence.jvmOwner.substringAfterLast('.').isBlank() || '$' in evidence.jvmOwner ||
            evidence.jvmName != target.name || evidence.jvmDescriptor.isBlank() ||
            !evidence.jvmDescriptor.startsWith("(")) return false
        return evidence.isTopLevelFunction && evidence.isMovePlainFunction
    }

    private fun supportedFileDeclarations(
        catalogue: KotlinCompilerSymbolsResult.Available,
        source: SourceFile,
        target: Symbol,
        targetEvidence: KotlinCompilerDeclarationEvidence,
    ): List<FileDeclaration>? {
        val semantic = catalogue.index.symbols.filter { it.location.path.normalize() == source.path.normalize() }
            .mapNotNull { symbol ->
                val evidence = catalogue.declarations[symbol.id] ?: return@mapNotNull null
                if (evidence.isTopLevelDeclaration) symbol to evidence else null
            }
        val targetIsFunction = target.kind == Symbol.Kind.FUNCTION
        if (targetEvidence.sourceTopLevelDeclarationCount <= 0 ||
            semantic.size != targetEvidence.sourceTopLevelDeclarationCount ||
            semantic.none { it.first.id == target.id } ||
            semantic.filterNot { it.first.id == target.id }.any { (symbol, evidence) ->
                evidence.visibility != KotlinDeclarationVisibility.PRIVATE &&
                    !(targetIsFunction.not() && evidence.visibility == KotlinDeclarationVisibility.PUBLIC &&
                        symbol.kind in TYPE_KINDS)
            }) return null
        return semantic.map { FileDeclaration(it.first, it.second) }
    }

    private fun offsetEdit(content: String, start: Int, end: Int, replacement: String) = TextEdit(
        SourceRange(TextEdits.positionForOffset(content, start), TextEdits.positionForOffset(content, end)), replacement,
    )

    private fun ProjectSnapshot.file(path: Path): SourceFile? = files.singleOrNull { it.path.normalize() == path.normalize() }

    private fun javaDiagnostics(result: JdtJavaSemanticAnalysisResult) = result.warnings.map { warning ->
        Diagnostic(
            message = warning.message, severity = Diagnostic.Severity.ERROR,
            location = SourceLocation(warning.path, warning.sourceRange), code = "java.jdt.${warning.problemId}",
            evidence = DiagnosticEvidence.COMPILER, category = DiagnosticCategory.TYPE_RESOLUTION,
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

    private fun failure(code: String, message: String) = Diagnostic(
        message = message, severity = Diagnostic.Severity.ERROR, code = code,
        evidence = DiagnosticEvidence.COMPILER, category = DiagnosticCategory.SAFETY,
    )

    private fun refused(
        snapshot: ProjectSnapshot,
        code: String,
        message: String,
        diagnostics: List<Diagnostic> = emptyList(),
    ) = PatchPlan(
        operation = "moveDeclaration", status = PatchStatus.REFUSED, snapshotHash = snapshot.hash,
        confidence = 0.0, requiresUserApproval = false, summary = message, affectedFiles = emptySet(),
        workspaceEdit = WorkspaceEdit(), diagnosticsAfterPreview = diagnostics, warnings = listOf(message),
        riskLevel = RiskLevel.HIGH, evidence = RefactoringEvidence.NATIVE_AST, refusalCode = code,
    )

    private class BindingProjection(
        private val beforeContent: String,
        edits: List<TextEdit>,
    ) {
        constructor(content: String, edit: TextEdit) : this(content, listOf(edit))

        private val changes = edits.map { edit ->
            val start = TextEdits.offsetOf(beforeContent, edit.range.start)
            val end = TextEdits.offsetOf(beforeContent, edit.range.end)
            Triple(start, end, edit.newText.length - (end - start))
        }
        private val afterContent = TextEdits.apply(beforeContent, edits)

        fun project(range: SourceRange, allowContainedEdits: Boolean = false): SourceRange? = runCatching {
            val start = TextEdits.offsetOf(beforeContent, range.start)
            val end = TextEdits.offsetOf(beforeContent, range.end)
            val inside = changes.filter { (from, to, _) -> start < to && end > from }
            if (inside.any { (from, to, _) -> !allowContainedEdits || from < start || to > end }) return null
            val delta = changes.filter { (_, to, _) -> start >= to }.sumOf { it.third }
            TextEdits.rangeForOffset(afterContent, start + delta, end - start + inside.sumOf { it.third })
        }.getOrNull()
    }

    private data class FileDeclaration(
        val symbol: Symbol,
        val evidence: KotlinCompilerDeclarationEvidence,
    )

    private data class CallableImport(val range: SourceRange, val name: String)

    private data class SourcePackageImports(
        val edit: TextEdit? = null,
        val ranges: List<CallableImport> = emptyList(),
    )

    private data class KotlinFunctionConsumer(
        val edits: List<TextEdit>,
        val oldImports: List<CallableImport> = emptyList(),
        val insertedImport: TextEdit? = null,
    )

    private data class KotlinConsumerBindings(
        val bindings: Map<String, Int>,
        val callableImports: List<CallableImport>,
    )

    private data class ConsumerUse(
        val oldIdentity: String,
        val location: SourceLocation,
    )

    private enum class DestinationCallableEvidence { ABSENT, PRESENT, UNAVAILABLE }
    private enum class DestinationFacadeEvidence { ABSENT, PRESENT, UNAVAILABLE }

    private sealed interface MixedEvidence {
        data class Available(
            val kotlin: KotlinCompilerDiagnosticsResult.Available,
            val java: JdtJavaSemanticAnalysisResult,
        ) : MixedEvidence
        data class Refused(val code: String, val message: String) : MixedEvidence
    }

    companion object {
        private val JAVA_STATIC_IMPORT = Regex(
            "(?m)^[ \\t]*import[ \\t]+static[ \\t]+((?:[A-Za-z_][A-Za-z0-9_]*\\.)+[A-Za-z_][A-Za-z0-9_]*)(\\.\\*)?[ \\t]*;",
        )
        private val KOTLIN_IMPORT_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
        private val PACKAGE_LINE_TAIL = Regex("[ \t]*(?:;[ \t]*)?(?://.*)?")
        private val PACKAGE = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*){0,127}")
        internal fun isPublicTopLevelType(symbol: Symbol, evidence: KotlinCompilerDeclarationEvidence): Boolean =
            symbol.kind in TYPE_KINDS && evidence.isTopLevelDeclaration &&
                evidence.visibility == KotlinDeclarationVisibility.PUBLIC &&
                evidence.jvmIdentity == evidence.jvmOwner && evidence.jvmDescriptor.isEmpty() &&
                '$' !in evidence.jvmIdentity

        private val TYPE_KINDS = setOf(
            Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.OBJECT, Symbol.Kind.ENUM, Symbol.Kind.ANNOTATION,
        )
        private val KEYWORDS = setOf(
            "class", "object", "interface", "fun", "val", "var", "when", "is", "in", "as", "private",
            "public", "internal", "protected", "return", "package", "import", "typealias",
        )
    }
}
