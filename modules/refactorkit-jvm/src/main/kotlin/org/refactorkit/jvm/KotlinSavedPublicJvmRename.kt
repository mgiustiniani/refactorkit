package org.refactorkit.jvm

import org.refactorkit.core.AuthoritativeDiagnosticsEvaluation
import org.refactorkit.core.AuthoritativeDiagnosticsProvider
import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.OperationAuthorityLease
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.Symbol
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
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
    ): KotlinSavedPrivateRenameResult {
        val memberFunction = target.kind == Symbol.Kind.FUNCTION && !declaration.isTopLevelFunction
        val extensionFunction = target.kind == Symbol.Kind.FUNCTION && declaration.isTopLevelFunction && declaration.hasExtensionReceiver
        val scopedOverloads = memberFunction || extensionFunction
        val targetKind = when (target.kind) {
            Symbol.Kind.CLASS -> if (declaration.isTopLevelDeclaration && '$' !in declaration.jvmOwner &&
                declaration.jvmIdentity == declaration.jvmOwner && declaration.jvmDescriptor.isEmpty()
            ) KotlinSavedPublicJvmTargetKind.TYPE else return incomplete()
            Symbol.Kind.FUNCTION -> if ((!declaration.hasExtensionReceiver ||
                extensionFunction && declaration.jvmDescriptor == KotlinJavaPublicTypeRenamePlanner.STRING_INT_EXTENSION_DESCRIPTOR) &&
                !declaration.isSuspendFunction && !declaration.hasJvmNameEffect && declaration.jvmName == target.name &&
                declaration.jvmDescriptor.startsWith("(")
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
            return previewProperty(context, target, declaration.jvmOwner, kind, newName, toolchain, cancellation)
        }
        val identity = when (targetKind) {
            KotlinSavedPublicJvmTargetKind.TYPE -> typeIdentity(declaration.jvmOwner)
            KotlinSavedPublicJvmTargetKind.FUNCTION ->
                JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner, target.name, declaration.jvmDescriptor)
            KotlinSavedPublicJvmTargetKind.PROPERTY -> error("Property rename uses accessor bindings")
        }
        if (targetKind == KotlinSavedPublicJvmTargetKind.TYPE && hasWildcardImports(saved, identity.ownerBinaryName)) {
            return KotlinSavedPrivateRenameResult.Refused(
                "jvm.renameImportShapeUnsupported",
                "Public Kotlin type rename requires an explicit import when a consumer imports from the renamed type package",
            )
        }
        fun prove(snapshot: ProjectSnapshot, member: JdtJavaJvmIdentity, token: SemanticCancellationToken):
            KotlinJavaPublicTypeRenamePlanner.SavedBindings? {
            val scoped = scopedMain(snapshot, path)
            if (scoped == null) {
                if (scopedOverloads) return null
                return KotlinDownstreamPublicTypeRename.prove(context, snapshot, path, member, toolchain, token)
                    ?.bindings?.takeIf { it.closes(snapshot, member.ownerBinaryName.substringAfterLast('.')) }
            }
            // K2 can bootstrap Java from source, but the rename catalogue needs stable binary JVM bindings.
            return KotlinSavedJvmCompiler.evaluate(context, scoped, path, toolchain, token) { adapter ->
                val planner = KotlinJavaPublicTypeRenamePlanner(adapter)
                if (scopedOverloads) planner.savedFunctionOverloadBindings(
                    snapshot, scoped, member, setOf(target.name, newName), extensionFunction,
                )
                else planner.savedBindings(snapshot, scoped, member)
            }.value
        }

        if (scopedOverloads && KotlinJavaPublicTypeRenamePlanner.containsSavedName(saved, newName)) {
            return KotlinSavedPrivateRenameResult.Refused(
                "jvm.renameConflict", "The new name already occurs in a saved input of the public JVM rename",
            )
        }
        val before = prove(saved, identity, cancellation)?.takeIf { it.declaration == target.location } ?: return incomplete()
        val edit = before.edit(newName)
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val renamedIdentity = when (targetKind) {
            KotlinSavedPublicJvmTargetKind.TYPE ->
                typeIdentity(identity.ownerBinaryName.substringBeforeLast('.', "").let { if (it.isEmpty()) newName else "$it.$newName" })
            KotlinSavedPublicJvmTargetKind.FUNCTION -> identity.copy(memberName = newName)
            KotlinSavedPublicJvmTargetKind.PROPERTY -> error("Property rename uses accessor bindings")
        }
        val expected = before.relocate(saved, staged, target.name, newName)
        if (prove(staged, renamedIdentity, cancellation) != expected) return incomplete()
        val prepared = PreparedRename(targetKind, staged, edit, before.locations.size, identity.toString(),
            memberFunction = memberFunction,
            extensionBindings = if (extensionFunction) KotlinExtensionRenameBindings(identity, renamedIdentity) else null,
        )
        return verifiedPlan(context, target, newName, prepared, toolchain, cancellation) { snapshot ->
            when (snapshot.hash) {
                saved.hash -> prove(snapshot, identity, SemanticCancellationToken.NONE) == before
                staged.hash -> prove(snapshot, renamedIdentity, SemanticCancellationToken.NONE) == expected
                else -> false
            }
        }
    }

    private val ordinaryPropertyName = Regex("[a-z][A-Za-z0-9]*")
    private val specialPropertyName = Regex("is[A-Z].*")

    private fun previewProperty(
        context: JavaBoundContext, target: Symbol, owner: String, kind: KotlinPlainPropertyKind,
        newName: String, toolchain: KotlinSemanticToolchain, cancellation: SemanticCancellationToken,
    ): KotlinSavedPrivateRenameResult {
        if (listOf(target.name, newName).any { !ordinaryPropertyName.matches(it) || specialPropertyName.matches(it) }) return incomplete()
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
            return KotlinSavedJvmCompiler.evaluate(context, scoped, path, toolchain, token) { adapter ->
                KotlinJavaPublicTypeRenamePlanner(adapter).savedPropertyBindings(
                    snapshot, scoped, path, owner, name, kind, identities, names,
                )
            }.value?.let { PropertyImage(it, null) }
        }
        val saved = context.snapshot
        val before = prove(saved, false, cancellation)?.takeIf { it.bindings.declaration == target.location } ?: return incomplete()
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
        val extensionBindings: KotlinExtensionRenameBindings? = null,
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
            summary = "Rename public Kotlin JVM ${prepared.targetKind.protocolId} '${target.name}' to '$newName' across ${prepared.tokenCount} proven tokens.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit,
            warnings = listOf("Public JVM API rename: unknown external consumers were explicitly accepted for this preview."),
            riskLevel = RiskLevel.HIGH, evidence = RefactoringEvidence.NATIVE_AST, authorityLease = lease,
        ), gate, prepared.tokenCount, null, publicJvmTargetKind = prepared.targetKind,
            privatePropertyKind = prepared.propertyKind, jvmAccessorBindings = prepared.accessors,
            memberFunction = prepared.memberFunction,
            extensionBindings = prepared.extensionBindings,
        )
    }

    internal fun scopedMain(snapshot: ProjectSnapshot, path: Path): ProjectSnapshot? {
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
        if (javaSources.size !in 1..256 || javaSources.any { it.path.fileName.toString() == "module-info.java" } ||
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
