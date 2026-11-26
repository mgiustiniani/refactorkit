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
import org.refactorkit.core.WorkspaceEditIdentity
import org.refactorkit.core.WorkspaceEditSimulator
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path
import java.security.MessageDigest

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
        val targetKind = when (target.kind) {
            Symbol.Kind.CLASS -> if (declaration.isTopLevelDeclaration && '$' !in declaration.jvmOwner &&
                declaration.jvmIdentity == declaration.jvmOwner && declaration.jvmDescriptor.isEmpty()
            ) KotlinSavedPublicJvmTargetKind.TYPE else return incomplete()
            Symbol.Kind.FUNCTION -> if (declaration.isTopLevelFunction && !declaration.hasExtensionReceiver &&
                !declaration.isSuspendFunction && !declaration.hasJvmNameEffect && declaration.jvmName == target.name &&
                declaration.jvmDescriptor.startsWith("(")
            ) KotlinSavedPublicJvmTargetKind.FUNCTION else return incomplete()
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
        val identity = when (targetKind) {
            KotlinSavedPublicJvmTargetKind.TYPE -> typeIdentity(declaration.jvmOwner)
            KotlinSavedPublicJvmTargetKind.FUNCTION ->
                JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner, target.name, declaration.jvmDescriptor)
        }
        if (targetKind == KotlinSavedPublicJvmTargetKind.TYPE && hasWildcardImports(saved, identity.ownerBinaryName)) {
            return KotlinSavedPrivateRenameResult.Refused(
                "jvm.renameImportShapeUnsupported",
                "Public Kotlin type rename requires an explicit import when a consumer imports from the renamed type package",
            )
        }
        fun prove(snapshot: ProjectSnapshot, member: JdtJavaJvmIdentity, token: SemanticCancellationToken):
            KotlinJavaPublicTypeRenamePlanner.SavedBindings? {
            val scoped = scopedMain(snapshot, path) ?: return KotlinDownstreamPublicTypeRename.prove(
                context, snapshot, path, member, toolchain, token,
            )?.bindings?.takeIf { it.closes(snapshot, member.ownerBinaryName.substringAfterLast('.')) }
            // K2 can bootstrap Java from source, but the rename catalogue needs stable binary JVM bindings.
            return KotlinSavedJvmCompiler.evaluate(context, scoped, path, toolchain, token) { adapter ->
                KotlinJavaPublicTypeRenamePlanner(adapter).savedBindings(snapshot, scoped, member)
            }.value
        }

        val before = prove(saved, identity, cancellation)?.takeIf { it.declaration == target.location } ?: return incomplete()
        val edit = before.edit(newName)
        val staged = WorkspaceEditSimulator.apply(saved, edit)
        val renamedIdentity = when (targetKind) {
            KotlinSavedPublicJvmTargetKind.TYPE ->
                typeIdentity(identity.ownerBinaryName.substringBeforeLast('.', "").let { if (it.isEmpty()) newName else "$it.$newName" })
            KotlinSavedPublicJvmTargetKind.FUNCTION -> identity.copy(memberName = newName)
        }
        val expected = before.relocate(saved, staged, target.name, newName)
        if (prove(staged, renamedIdentity, cancellation) != expected) return incomplete()
        if (cancellation.isCancellationRequested()) return KotlinSavedPrivateRenameResult.Refused(
            "intelligence.cancelled", "Saved Kotlin rename was cancelled",
        )
        context.authority.requireCurrent()

        val editHash = WorkspaceEditIdentity.sha256(edit)
        val evidenceHash = MessageDigest.getInstance("SHA-256").digest(
            listOf(context.view.contextHash, saved.hash, staged.hash, identity.toString(), editHash,
                toolchain.provenance.projectionHash).joinToString("\u0000").toByteArray(Charsets.UTF_8),
        ).joinToString("") { "%02x".format(it) }
        val lease = OperationAuthorityLease(
            kind = GATE, operation = OPERATION, snapshotHash = saved.hash, evidenceHash = evidenceHash,
            workspaceEditSha256 = editHash, requiredClasspathEvidence = saved.classpathEvidence.distinctBy { it.path.normalize() to it.kind },
            attributes = mapOf(
                "javaContextHash" to context.view.contextHash,
                "javaContextSchemaVersion" to context.contextSchemaVersion,
                KotlinSavedPrivateRename.TOOLCHAIN_ATTRIBUTE to toolchain.provenance.projectionHash,
            ) + KotlinVerifiedRollbackDiagnostics.cleanPreimageAttributes(saved),
        )
        val gate = DiagnosticsGate.authoritative(GATE, AuthoritativeDiagnosticsProvider { snapshot ->
            context.authority.requireCurrent()
            val proven = when (snapshot.hash) {
                saved.hash -> prove(snapshot, identity, SemanticCancellationToken.NONE) == before
                staged.hash -> prove(snapshot, renamedIdentity, SemanticCancellationToken.NONE) == expected
                else -> false
            }
            check(proven) { "kotlin.renameEvidenceChanged: Kotlin and Java JVM bindings no longer match the preview" }
            context.authority.requireCurrent()
            AuthoritativeDiagnosticsEvaluation(snapshot, emptyList())
        })
        return KotlinSavedPrivateRenameResult.Ready(PatchPlan(
            operation = OPERATION, status = PatchStatus.PREVIEW, snapshotHash = saved.hash, confidence = 1.0,
            requiresUserApproval = true,
            summary = "Rename public Kotlin JVM ${targetKind.protocolId} '${target.name}' to '$newName' across ${before.locations.size} proven tokens.",
            affectedFiles = edit.affectedFiles(), workspaceEdit = edit,
            warnings = listOf("Public JVM API rename: unknown external consumers were explicitly accepted for this preview."),
            riskLevel = RiskLevel.HIGH, evidence = RefactoringEvidence.NATIVE_AST, authorityLease = lease,
        ), gate, before.locations.size, null, publicJvmTargetKind = targetKind)
    }

    private fun scopedMain(snapshot: ProjectSnapshot, path: Path): ProjectSnapshot? {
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
