package org.refactorkit.jvm

import org.refactorkit.core.AuthoritativeDiagnosticsEvaluation
import org.refactorkit.core.AuthoritativeDiagnosticsProvider
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.FileEdit
import org.refactorkit.core.OperationAuthorityLease
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
import org.refactorkit.kotlin.KotlinCompilerPropertyAccess
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinPlainPropertyKind
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path
import java.security.MessageDigest

enum class KotlinPublicJvmAccessorRole(val protocolId: String, val prefix: String, val descriptor: String) {
    GETTER("getter", "get", "()I"), SETTER("setter", "set", "(I)V"),
}

data class KotlinPublicJvmAccessorBinding(
    val role: KotlinPublicJvmAccessorRole,
    val ownerBinaryName: String,
    val memberName: String,
    val newMemberName: String,
) {
    fun identity(staged: Boolean) = JdtJavaJvmIdentity(
        JdtJavaJvmIdentityKind.CALLABLE, ownerBinaryName, if (staged) newMemberName else memberName, role.descriptor,
    )
}

internal object KotlinSavedPublicJvmRename {
    private const val GATE = "kotlin-saved-public-jvm-rename-v1"
    private const val OPERATION = "renameSymbol"

    fun preview(
        context: JavaBoundContext,
        target: Symbol,
        declaration: KotlinCompilerDeclarationEvidence,
        newName: String,
        acceptedRisk: Boolean,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        propertyNavigation: Boolean = false,
        downstreamFunction: KotlinDownstreamPublicTypeRename.FunctionSelection? = null,
        consumerReference: SourceLocation? = null,
        consumerPropertyAccess: KotlinCompilerPropertyAccess? = null,
    ): KotlinSavedPrivateRenameResult {
        val memberFunction = target.kind == Symbol.Kind.FUNCTION && !declaration.isTopLevelFunction
        val extensionFunction = target.kind == Symbol.Kind.FUNCTION && declaration.isTopLevelFunction && declaration.hasExtensionReceiver
        val fixedJvmFunction = target.kind == Symbol.Kind.FUNCTION && declaration.hasJvmNameEffect
        val suspendFunction = target.kind == Symbol.Kind.FUNCTION && declaration.isSuspendFunction && !fixedJvmFunction
        val scopedOverloads = memberFunction || extensionFunction || fixedJvmFunction || suspendFunction
        val targetKind = when (target.kind) {
            Symbol.Kind.CLASS -> if (declaration.isTopLevelDeclaration && '$' !in declaration.jvmOwner &&
                declaration.jvmIdentity == declaration.jvmOwner && declaration.jvmDescriptor.isEmpty()
            ) KotlinSavedPublicJvmTargetKind.TYPE else return incomplete()
            Symbol.Kind.FUNCTION -> if (declaration.jvmDescriptor.startsWith("(") &&
                (fixedJvmFunction && declaration.isTopLevelFunction && !declaration.hasExtensionReceiver ||
                    !fixedJvmFunction && (!declaration.isSuspendFunction || suspendFunction) && declaration.jvmName == target.name &&
                    (!declaration.hasExtensionReceiver ||
                        extensionFunction && KotlinJavaPublicTypeRenamePlanner.publicExtensionReceiver(
                            declaration.jvmDescriptor, declaration.isSuspendFunction,
                        ) != null))
            ) KotlinSavedPublicJvmTargetKind.FUNCTION else return incomplete()
            Symbol.Kind.PROPERTY -> if (declaration.plainPropertyKind?.isTopLevel == true &&
                declaration.jvmDescriptor == "I" && declaration.jvmName == target.name
            ) KotlinSavedPublicJvmTargetKind.PROPERTY else return incomplete()
            else -> return incomplete()
        }
        if (!acceptedRisk) return KotlinSavedPrivateRenameResult.Refused(
            "jvm.renameExternalConsumerApprovalRequired",
            "Public JVM rename requires explicit acceptance of unknown external-consumer risk",
        )
        if (newName == target.name) return KotlinSavedPrivateRenameResult.Refused(
            "jvm.renameNoChange", "Shared JVM rename target is unchanged",
        )
        val saved = context.snapshot
        val path = target.location.path
        if (targetKind == KotlinSavedPublicJvmTargetKind.PROPERTY) {
            val kind = declaration.plainPropertyKind ?: return incomplete()
            return previewProperty(context, target, declaration.jvmOwner, kind, newName, toolchain, cancellation,
                propertyNavigation, consumerReference, consumerPropertyAccess)
        }
        val identity = when (targetKind) {
            KotlinSavedPublicJvmTargetKind.TYPE -> typeIdentity(declaration.jvmOwner)
            KotlinSavedPublicJvmTargetKind.FUNCTION ->
                JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner, declaration.jvmName, declaration.jvmDescriptor)
            KotlinSavedPublicJvmTargetKind.PROPERTY -> error("Property rename uses accessor bindings")
        }
        if (targetKind == KotlinSavedPublicJvmTargetKind.TYPE && hasWildcardImports(saved, identity.ownerBinaryName)) {
            return KotlinSavedPrivateRenameResult.Refused(
                "jvm.renameImportShapeUnsupported",
                "Public Kotlin type rename requires an explicit import when a consumer imports from the renamed type package",
            )
        }
        fun prove(snapshot: ProjectSnapshot, member: JdtJavaJvmIdentity, sourceName: String, token: SemanticCancellationToken):
            NonPropertyImage? {
            val scoped = scopedMain(snapshot, path, requireJavaSources = !suspendFunction)
            if (scoped == null) {
                if (scopedOverloads) return null
                return when (targetKind) {
                    KotlinSavedPublicJvmTargetKind.FUNCTION -> KotlinDownstreamPublicTypeRename
                        .proveFunction(context, snapshot, path, member, toolchain, token)
                        ?.let { NonPropertyImage(it.bindings, it.scope) }
                    else -> KotlinDownstreamPublicTypeRename.prove(context, snapshot, path, member, toolchain, token)
                        ?.bindings?.takeIf { it.closes(snapshot, member.ownerBinaryName.substringAfterLast('.')) }
                        ?.let { NonPropertyImage(it) }
                }
            }
            // K2 can bootstrap Java from source, but the rename catalogue needs stable binary JVM bindings.
            return KotlinSavedJvmCompiler.evaluate(
                context, scoped, path, toolchain, token, propertyNavigation = propertyNavigation,
                allowFunctionTypeAliases = targetKind == KotlinSavedPublicJvmTargetKind.FUNCTION,
            ) { adapter ->
                val planner = KotlinJavaPublicTypeRenamePlanner(adapter)
                if (scopedOverloads) planner.savedFunctionOverloadBindings(
                    snapshot, scoped, member, setOf(target.name, newName), extensionFunction,
                    fixedSourceName = sourceName.takeIf { fixedJvmFunction }, allowSuspend = suspendFunction,
                )
                else planner.savedBindings(snapshot, scoped, member)
            }.value?.let { NonPropertyImage(it) }
        }

        if (scopedOverloads && KotlinJavaPublicTypeRenamePlanner.containsSavedName(saved, newName)) {
            return KotlinSavedPrivateRenameResult.Refused(
                "jvm.renameConflict", "The new name already occurs in a saved input of the public JVM rename",
            )
        }
        val candidate = if (downstreamFunction == null) prove(saved, identity, target.name, cancellation)
        else downstreamFunction.evidence?.let { NonPropertyImage(it.bindings, it.scope) }
        val before = candidate?.takeIf { it.bindings.declaration == target.location } ?: return incomplete()
        if (consumerReference != null && before.bindings.locations.none { consumerReference.selects(it) }) return incomplete()
        val edit = before.bindings.edit(newName)
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val renamedIdentity = when (targetKind) {
            KotlinSavedPublicJvmTargetKind.TYPE ->
                typeIdentity(identity.ownerBinaryName.substringBeforeLast('.', "").let { if (it.isEmpty()) newName else "$it.$newName" })
            KotlinSavedPublicJvmTargetKind.FUNCTION -> if (fixedJvmFunction) identity else identity.copy(memberName = newName)
            KotlinSavedPublicJvmTargetKind.PROPERTY -> error("Property rename uses accessor bindings")
        }
        val expected = before.copy(bindings = before.bindings.relocate(saved, staged, target.name, newName))
        if (prove(staged, renamedIdentity, newName, cancellation) != expected) return incomplete()
        val prepared = PreparedRename(targetKind, staged, edit, before.bindings.locations.size, identity.toString(),
            downstreamScope = before.scope,
            memberFunction = memberFunction,
            fixedJvmFunction = fixedJvmFunction,
            extensionBindings = if (extensionFunction) KotlinExtensionRenameBindings(identity, renamedIdentity) else null,
        )
        return verifiedPlan(context, target, newName, prepared, toolchain, cancellation) { snapshot ->
            when (snapshot.hash) {
                saved.hash -> prove(snapshot, identity, target.name, SemanticCancellationToken.NONE) == before
                staged.hash -> prove(snapshot, renamedIdentity, newName, SemanticCancellationToken.NONE) == expected
                else -> false
            }
        }
    }

    fun previewParameter(
        context: JavaBoundContext, parameter: Symbol, owner: Symbol, declaration: KotlinCompilerDeclarationEvidence,
        newName: String, acceptedRisk: Boolean, toolchain: KotlinSemanticToolchain, cancellation: SemanticCancellationToken,
    ): KotlinSavedPrivateRenameResult {
        if (!acceptedRisk) return KotlinSavedPrivateRenameResult.Refused(
            "jvm.renameExternalConsumerApprovalRequired",
            "Public Kotlin parameter rename requires explicit acceptance of unknown external-consumer risk",
        )
        val oldName = parameter.name
        if (oldName == newName) return KotlinSavedPrivateRenameResult.Refused(
            "jvm.renameNoChange", "Public Kotlin parameter name is unchanged",
        )
        val saved = context.snapshot
        val path = owner.location.path
        val identity = JdtJavaJvmIdentity(
            JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner, declaration.jvmName, declaration.jvmDescriptor,
        )
        fun prove(snapshot: ProjectSnapshot, name: String, token: SemanticCancellationToken):
            KotlinJavaPublicTypeRenamePlanner.SavedParameterBindings? {
            val scoped = scopedMain(snapshot, path, requireJavaSources = false) ?: return null
            return KotlinSavedJvmCompiler.evaluate(
                context, scoped, path, toolchain, token,
                captureInitializerExpressions = owner.kind == Symbol.Kind.CONSTRUCTOR,
                allowFunctionTypeAliases = owner.kind == Symbol.Kind.FUNCTION,
            ) { adapter ->
                KotlinJavaPublicTypeRenamePlanner(adapter).savedParameterBindings(
                    snapshot, scoped, identity, parameter.id, name, setOf(oldName, newName), owner, declaration,
                )
            }.value
        }
        val before = prove(saved, oldName, cancellation) ?: return incomplete()
        if (before.bindings.getValue(newName).isNotEmpty()) return KotlinSavedPrivateRenameResult.Refused(
            "jvm.renameConflict", "The requested parameter name already occurs in the selected Kotlin source set",
        )
        val tokens = before.locations(oldName)
        val editsByPath = tokens.groupBy { it.path }.mapValues { (_, sites) -> sites.sortedBy { it.range.start } }
        val edit = WorkspaceEdit(editsByPath.map { (file, sites) ->
            FileEdit.Modify(file, sites.map { TextEdit(it.range, newName) })
        })
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val oldText = saved.files.associate { it.path to it.content }
        val stagedText = staged.files.associate { it.path to it.content }
        val expected = before.relocate(oldName, newName) { location ->
            val sites = editsByPath[location.path] ?: return@relocate location
            val index = sites.binarySearchBy(location.range.start) { it.range.start }
            val preceding = if (index < 0) -index - 1 else index
            val source = oldText.getValue(location.path)
            val offset = TextEdits.offsetOf(source, location.range.start)
            val length = if (location in tokens) newName.length else TextEdits.offsetOf(source, location.range.end) - offset
            SourceLocation(location.path, TextEdits.rangeForOffset(stagedText.getValue(location.path),
                offset + preceding * (newName.length - oldName.length), length))
        }
        if (prove(staged, newName, cancellation) != expected) return incomplete()
        val prepared = PreparedRename(KotlinSavedPublicJvmTargetKind.FUNCTION, staged, edit, tokens.size,
            parameter.id.value, parameterRename = true)
        return verifiedPlan(context, parameter, newName, prepared, toolchain, cancellation) { snapshot ->
            when (snapshot.hash) {
                saved.hash -> prove(snapshot, oldName, SemanticCancellationToken.NONE) == before
                staged.hash -> prove(snapshot, newName, SemanticCancellationToken.NONE) == expected
                else -> false
            }
        }
    }

    private data class NonPropertyImage(
        val bindings: KotlinJavaPublicTypeRenamePlanner.SavedBindings,
        val scope: KotlinDownstreamMainReferenceScope? = null,
    )

    private fun SourceLocation.selects(token: SourceLocation): Boolean =
        path == token.path && range.start >= token.range.start && range.start < token.range.end

    private val ordinaryPropertyName = Regex("[a-z][A-Za-z0-9]*")
    private val specialPropertyName = Regex("is[A-Z].*")

    internal fun supportsPropertyName(name: String) = ordinaryPropertyName.matches(name) && !specialPropertyName.matches(name)

    private fun previewProperty(
        context: JavaBoundContext, target: Symbol, owner: String, kind: KotlinPlainPropertyKind,
        newName: String, toolchain: KotlinSemanticToolchain, cancellation: SemanticCancellationToken,
        propertyNavigation: Boolean,
        consumerReference: SourceLocation?,
        consumerPropertyAccess: KotlinCompilerPropertyAccess?,
    ): KotlinSavedPrivateRenameResult {
        if (!supportsPropertyName(target.name) || !supportsPropertyName(newName)) return incomplete()
        val roles = if (kind.isMutable) KotlinPublicJvmAccessorRole.entries else listOf(KotlinPublicJvmAccessorRole.GETTER)
        val accessors = roles.map { role ->
            KotlinPublicJvmAccessorBinding(
                role, owner, role.prefix + target.name.replaceFirstChar(Char::uppercaseChar),
                role.prefix + newName.replaceFirstChar(Char::uppercaseChar),
            )
        }
        val names = setOf(target.name, newName) + accessors.flatMap { listOf(it.memberName, it.newMemberName) }
        fun prove(snapshot: ProjectSnapshot, staged: Boolean, token: SemanticCancellationToken): PropertyImage? {
            val path = target.location.path
            val name = if (staged) newName else target.name
            val identities = accessors.map { it.identity(staged) }
            val scoped = scopedMain(snapshot, path)
            if (scoped == null) {
                val downstream = KotlinDownstreamPublicTypeRename.proveProperty(
                    context, snapshot, path, owner, name, kind, identities, names, toolchain, token,
                ) ?: return null
                return PropertyImage(downstream.bindings, downstream.scope)
            }
            return KotlinSavedJvmCompiler.evaluate(
                context, scoped, path, toolchain, token, propertyNavigation = propertyNavigation,
            ) { adapter ->
                KotlinJavaPublicTypeRenamePlanner(adapter).savedPropertyBindings(
                    snapshot, scoped, path, owner, name, kind, identities, names,
                )
            }.value?.let { PropertyImage(it, null) }
        }
        val saved = context.snapshot
        val before = prove(saved, false, cancellation)?.takeIf { it.bindings.declaration == target.location } ?: return incomplete()
        if (consumerReference != null && (consumerPropertyAccess == null || before.bindings.kotlinAccesses.none { (use, access) ->
                consumerReference.selects(use) && access == consumerPropertyAccess
            })) return incomplete()
        val replacements = before.bindings.replacements(newName, accessors)
        val edit = before.bindings.edit(replacements)
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val expected = before.copy(bindings = before.bindings.relocate(saved, staged, replacements))
        if (prove(staged, true, cancellation) != expected) return incomplete()
        val prepared = PreparedRename(KotlinSavedPublicJvmTargetKind.PROPERTY, staged, edit, replacements.size,
            accessors.toString(), kind, accessors, before.scope)
        return verifiedPlan(context, target, newName, prepared, toolchain, cancellation) { snapshot ->
            when (snapshot.hash) {
                saved.hash -> prove(snapshot, false, SemanticCancellationToken.NONE) == before
                staged.hash -> prove(snapshot, true, SemanticCancellationToken.NONE) == expected
                else -> false
            }
        }
    }

    private data class PropertyImage(
        val bindings: KotlinJavaPublicTypeRenamePlanner.SavedPropertyBindings,
        val scope: KotlinDownstreamMainReferenceScope?,
    )

    private data class PreparedRename(
        val targetKind: KotlinSavedPublicJvmTargetKind,
        val staged: ProjectSnapshot,
        val edit: WorkspaceEdit,
        val tokenCount: Int,
        val evidenceKey: String,
        val propertyKind: KotlinPlainPropertyKind? = null,
        val accessors: List<KotlinPublicJvmAccessorBinding> = emptyList(),
        val downstreamScope: KotlinDownstreamMainReferenceScope? = null,
        val memberFunction: Boolean = false,
        val fixedJvmFunction: Boolean = false,
        val extensionBindings: KotlinExtensionRenameBindings? = null,
        val parameterRename: Boolean = false,
    )

    private fun verifiedPlan(
        context: JavaBoundContext, target: Symbol, newName: String, prepared: PreparedRename,
        toolchain: KotlinSemanticToolchain, cancellation: SemanticCancellationToken,
        recheck: (ProjectSnapshot) -> Boolean,
    ): KotlinSavedPrivateRenameResult {
        val saved = context.snapshot
        val edit = prepared.edit
        if (cancellation.isCancellationRequested()) return KotlinSavedPrivateRenameResult.Refused(
            "intelligence.cancelled", "Saved Kotlin rename was cancelled",
        )
        context.authority.requireCurrent()

        val editHash = WorkspaceEditIdentity.sha256(edit)
        val evidenceHash = MessageDigest.getInstance("SHA-256").digest(
            listOf(context.view.contextHash, saved.hash, prepared.staged.hash, prepared.evidenceKey, editHash,
                toolchain.provenance.projectionHash).joinToString("\u0000").toByteArray(Charsets.UTF_8),
        ).joinToString("") { "%02x".format(it) }
        val lease = OperationAuthorityLease(
            kind = GATE, operation = OPERATION, snapshotHash = saved.hash, evidenceHash = evidenceHash,
            workspaceEditSha256 = editHash, requiredClasspathEvidence = saved.classpathEvidence.distinctBy { it.path.normalize() to it.kind },
            attributes = mapOf(
                "javaContextHash" to context.view.contextHash,
                "javaContextSchemaVersion" to context.contextSchemaVersion,
                KotlinSavedPrivateRename.TOOLCHAIN_ATTRIBUTE to toolchain.provenance.projectionHash,
            ) + KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved) + prepared.downstreamScope?.let {
                mapOf(
                    "kotlinDownstreamMainScope.buildModelProviderId" to it.buildModelProviderId,
                    "kotlinDownstreamMainScope.ownerModuleId" to it.ownerModuleId,
                    "kotlinDownstreamMainScope.ownerSourceSetId" to it.ownerSourceSetId,
                    "kotlinDownstreamMainScope.consumerModuleId" to it.consumerModuleId,
                    "kotlinDownstreamMainScope.javaSourceSetId" to it.javaSourceSetId,
                    "kotlinDownstreamMainScope.kotlinSourceSetId" to it.kotlinSourceSetId,
                )
            }.orEmpty(),
        )
        val gate = DiagnosticsGate.authoritative(GATE, AuthoritativeDiagnosticsProvider { snapshot ->
            context.authority.requireCurrent()
            check(recheck(snapshot)) { "kotlin.renameEvidenceChanged: Kotlin and Java JVM bindings no longer match the preview" }
            context.authority.requireCurrent()
            AuthoritativeDiagnosticsEvaluation(snapshot, emptyList())
        })
        return KotlinSavedPrivateRenameResult.Ready(PatchPlan(
            operation = OPERATION, status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            requiresUserApproval = true,
            summary = "Rename public Kotlin JVM ${if (prepared.parameterRename) "parameter" else prepared.targetKind.protocolId} '${target.name}' to '$newName' across ${prepared.tokenCount} proven tokens.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit,
            warnings = listOf(if (prepared.fixedJvmFunction || prepared.parameterRename)
                "The JVM method signature is preserved. External Kotlin source callers may need to change."
            else "Public JVM API rename: unknown external consumers were explicitly accepted for this preview."),
            riskLevel = RiskLevel.HIGH, evidence = RefactoringEvidence.NATIVE_AST, authorityLease = lease,
        ), gate, prepared.tokenCount, null, publicJvmTargetKind = prepared.targetKind,
            privatePropertyKind = prepared.propertyKind, jvmAccessorBindings = prepared.accessors,
            memberFunction = prepared.memberFunction,
            extensionBindings = prepared.extensionBindings,
        )
    }

    internal fun localTypeAtJavaReference(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Pair<JdtJavaJvmIdentity, KotlinJavaPublicTypeRenamePlanner.SavedBindings>? =
        withLocalJavaRenameScope(context, snapshot, cursor, toolchain, cancellation) { scoped, planner ->
            planner.savedTypeAtJavaReference(snapshot, scoped, cursor)
                ?.takeUnless { (identity, _) -> hasWildcardImports(snapshot, identity.ownerBinaryName) }
        }

    internal fun <T> withLocalJavaRenameScope(
        context: JavaBoundContext,
        snapshot: ProjectSnapshot,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        allowFunctionTypeAliases: Boolean = false,
        action: (ProjectSnapshot, KotlinJavaPublicTypeRenamePlanner) -> T,
    ): T? {
        val java = snapshot.owningBuildSourceRoots(cursor.path).singleOrNull {
            it.providerId in setOf("maven-effective-v1", "gradle-effective-v1") &&
                it.sourceSet.kind == SourceSetKind.MAIN && it.modelStatus == BuildModelStatus.AVAILABLE && !it.generated
        } ?: return null
        val kotlin = snapshot.buildModels.singleOrNull { it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID }
            ?.modules?.singleOrNull {
                it.attributes["baseModelProvider"] == java.providerId && it.attributes["baseModuleId"] == java.module.id
            } ?: return null
        val (kotlinPath, scoped) = kotlin.sourceSets.mapNotNull { sourceSet ->
            val kotlinPath = snapshot.files.firstOrNull {
                it.languageId == "kotlin" && sourceSet.sourceRoots.any(it.path::startsWith)
            }?.path ?: return@mapNotNull null
            val scoped = scopedMain(snapshot, kotlinPath)?.takeIf { it.files.any { file -> file.path == cursor.path } }
                ?: return@mapNotNull null
            kotlinPath to scoped
        }.singleOrNull() ?: return null
        return KotlinSavedJvmCompiler.evaluate(
            context, scoped, kotlinPath, toolchain, cancellation, propertyNavigation = true,
            allowFunctionTypeAliases = allowFunctionTypeAliases,
        ) {
            action(scoped, KotlinJavaPublicTypeRenamePlanner(it))
        }.value
    }

    internal fun scopedMain(
        snapshot: ProjectSnapshot, path: Path, requireJavaSources: Boolean = true,
    ): ProjectSnapshot? {
        val owner = snapshot.owningBuildSourceRoots(path).singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.modelStatus == BuildModelStatus.AVAILABLE && !it.generated
        } ?: return null
        val provider = owner.module.attributes["baseModelProvider"]
        val moduleId = owner.module.attributes["baseModuleId"]
        val model = snapshot.buildModels.singleOrNull {
            it.providerId == provider && it.providerId in setOf("maven-effective-v1", "gradle-effective-v1") &&
                it.status == BuildModelStatus.AVAILABLE
        } ?: return null
        val module = model.modules.singleOrNull { it.id == moduleId } ?: return null
        val kotlin = module.sourceSets.singleOrNull { it.id == owner.sourceSet.id } ?: return null
        val java = when {
            kotlin.kind == SourceSetKind.MAIN -> kotlin
            model.providerId == "maven-effective-v1" && kotlin.kind == SourceSetKind.CUSTOM &&
                kotlin.attributes["visibility"] == "main" -> module.sourceSets.singleOrNull {
                    it.kind == SourceSetKind.MAIN && it.outputDirectories.isNotEmpty() &&
                        it.outputDirectories.toSet() == kotlin.outputDirectories.toSet()
                }
            else -> null
        } ?: return null

        val root = snapshot.workspace.root
        val outputs = (java.outputDirectories + kotlin.outputDirectories).map { root.resolve(it).normalize() }.toSet()
        val mainSets = listOf(java, kotlin).distinct().map { set ->
            set.copy(classpathEntries = set.classpathEntries.filterNot { root.resolve(it).normalize() in outputs })
        }
        val kotlinSet = owner.sourceSet.copy(classpathEntries = owner.sourceSet.classpathEntries.filterNot {
            root.resolve(it).normalize() in outputs
        })
        if ((mainSets + kotlinSet).any { set ->
                set.moduleDependencies.isNotEmpty() || set.classpathEntries.any { root.resolve(it).normalize().startsWith(root) }
            }) return null

        val sources = snapshot.files.filter { source ->
            when (source.languageId) {
                "java" -> java.sourceRoots.any(source.path::startsWith)
                "kotlin" -> kotlinSet.sourceRoots.any(source.path::startsWith)
                else -> false
            }
        }
        val javaSources = sources.filter { it.languageId == "java" }
        if ((requireJavaSources && javaSources.isEmpty()) || javaSources.size > 256 ||
            javaSources.any { it.path.fileName.toString() == "module-info.java" } ||
            sources.any { source -> snapshot.owningBuildSourceRoots(source.path).any { it.generated } }
        ) return null

        val kotlinModel = snapshot.buildModels.single { it.providerId == owner.providerId }
        return snapshot.copy(
            files = sources,
            buildModels = listOf(
                model.copy(modules = listOf(module.copy(sourceSets = mainSets))),
                kotlinModel.copy(modules = listOf(owner.module.copy(sourceSets = listOf(kotlinSet)))),
            ),
        )
    }

    private fun hasWildcardImports(snapshot: ProjectSnapshot, owner: String): Boolean {
        val packageName = owner.substringBeforeLast('.', "")
        val stars = listOf(owner, packageName).filter(String::isNotEmpty)
            .joinToString("|") { Regex.escape(it) + """[ \t]*\.[ \t]*\*""" }
        val import = Regex("""(?m)(?:^|;)[ \t]*import[ \t]+(?:static[ \t]+)?(?:$stars)""")
        return snapshot.files.any { it.languageId in setOf("kotlin", "java") && import.containsMatchIn(it.content) }
    }

    private fun typeIdentity(owner: String) =
        JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")

    private fun incomplete() = KotlinSavedPrivateRenameResult.Refused(
        "jvm.renameReferenceCompletenessUnavailable",
        "Shared JVM rename requires exact public Kotlin bindings within the evaluated MAIN module scope",
    )
}
