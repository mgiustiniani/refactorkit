package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.Symbol
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaContextAuthorityException
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JdtJavaInvocationReceiverKind
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticAnalyzer
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinToolchainDiscoverer
import org.refactorkit.kotlin.KotlinToolchainDiscovery
import org.refactorkit.kotlin.KotlinToolchainRequest
import java.io.IOException

sealed interface KotlinSavedJavaJvmStaticDefinition {
    data class Ready(
        val location: SourceLocation,
        val identity: JdtJavaJvmIdentity,
        val bridgeIdentity: JdtJavaJvmIdentity,
        val provenanceHash: String,
    ) : KotlinSavedJavaJvmStaticDefinition

    data class Refused(val code: String, val message: String) : KotlinSavedJavaJvmStaticDefinition
}

/** Joins a saved Java call to the unique Kotlin declaration reached by its emitted static bridge. */
object KotlinSavedJavaJvmStaticDefinitionService {
    fun resolve(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
    ): KotlinSavedJavaJvmStaticDefinition? = resolve(context, cursor, request, cancellation, null)

    fun resolve(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        overlay: ImmutableEditorOverlay?,
    ): KotlinSavedJavaJvmStaticDefinition? {
        if (overlay != null && (overlay.baseSnapshotHash != context.snapshot.hash || overlay.document(cursor.path) == null)) {
            return overlayScopeUnavailable()
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val javaOwner = context.snapshot.owningBuildSourceRoots(cursor.path).singleOrNull {
            it.providerId in setOf("maven-effective-v1", "gradle-effective-v1") &&
                it.modelStatus == BuildModelStatus.AVAILABLE && it.sourceSet.kind == SourceSetKind.MAIN && !it.generated
        } ?: return null
        val discovered = KotlinToolchainDiscoverer().discover(request) as? KotlinToolchainDiscovery.Available ?: return null
        val toolchain = discovered.toolchain
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return null
        val kotlinMainSetIds = javaOwner.module.sourceSets.asSequence().filter { set ->
            set.id == javaOwner.sourceSet.id ||
                javaOwner.providerId == "maven-effective-v1" && set.kind == SourceSetKind.CUSTOM &&
                set.attributes["visibility"] == "main" && set.outputDirectories.isNotEmpty() &&
                set.outputDirectories.toSet() == javaOwner.sourceSet.outputDirectories.toSet()
        }.map { it.id }.toSet()
        val snapshot = KotlinJvmBuildModelIntegration.attach(context.snapshot, toolchain)
        val kotlinSources = snapshot.files.asSequence()
            .filter { it.languageId == "kotlin" && it.path.toString().endsWith(".kt") }
            .mapNotNull { file ->
                val owner = snapshot.owningBuildSourceRoots(file.path).singleOrNull {
                    it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && !it.generated &&
                        it.modelStatus == BuildModelStatus.AVAILABLE &&
                        it.module.attributes["baseModelProvider"] == javaOwner.providerId &&
                        it.module.attributes["baseModuleId"] == javaOwner.module.id &&
                        it.sourceSet.id in kotlinMainSetIds
                }
                owner?.sourceSet?.id?.let { it to file.path }
            }.distinctBy { it.first }.toList()
        val kotlinPath = kotlinSources.singleOrNull()?.second ?: return null
        val scoped = KotlinSavedPublicJvmRename.scopedMain(snapshot, kotlinPath) ?: return null
        if (scoped.files.none { it.path == cursor.path && it.languageId == "java" }) return null

        val scopedJava = scoped.files.filter { it.languageId == "java" }.map { it.path }.toSet()
        if (overlay != null && overlay.documents.any { it.path !in scopedJava }) return overlayScopeUnavailable()
        val javaSnapshot = if (overlay == null) scoped else scoped.copy(files = scoped.files.map { source ->
            overlay.document(source.path)?.let { source.copy(content = it.content) } ?: source
        })
        var javaBinding: JavaBridgeBinding? = null
        val evaluation = try {
            KotlinSavedJvmCompiler.evaluate(context, scoped, kotlinPath, toolchain, cancellation) { kotlin ->
                kotlin.compilerDiagnosticsWithOutput(scoped) { output ->
                    val analyzer = JdtJavaSemanticAnalyzer()
                    val analysis = if (overlay == null) analyzer.analyze(scoped, cancellation, listOf(output))
                    else JavaLanguageAdapter().withDiagnosticsOverlay(javaSnapshot) { staged ->
                        analyzer.analyze(staged, cancellation, listOf(output))
                    }
                    val use = analysis.invocations.singleOrNull {
                        it.path == cursor.path && cursor.range.start >= it.nameRange.start &&
                            cursor.range.start < it.nameRange.end && !it.methodBindingRecovered &&
                            it.receiverKind == JdtJavaInvocationReceiverKind.EXPLICIT &&
                            it.evidence == JdtJavaSemanticEvidence.JDT_BINDING
                    }
                    val identity = use?.methodJvmIdentity
                    if (use != null && identity?.kind == JdtJavaJvmIdentityKind.CALLABLE && identity.descriptor == "(I)I") {
                        val binding = analysis.bindingUses.singleOrNull {
                            it.path == use.path && it.sourceRange == use.nameRange && it.jvmIdentity == identity &&
                                it.bindingKey == use.methodBindingKey && !it.recovered &&
                                it.evidence == JdtJavaSemanticEvidence.JDT_BINDING
                        }
                        if (binding != null) javaBinding = JavaBridgeBinding(identity, binding.isKotlinBinaryOwner, binding.bindingKey)
                    }
                }
            }
        } catch (failure: JavaContextAuthorityException) {
            if (failure.code == "intelligence.cancelled") return cancelled()
            return null
        } catch (_: IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val compiler = evaluation.value as? KotlinCompilerDiagnosticsResult.Available ?: return null
        if (compiler.symbolFailure != null || compiler.attestation.process == null ||
            compiler.attestation.snapshotHash != scoped.hash || evaluation.javaOutputHash == null ||
            compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }
        ) return null
        val binding = javaBinding ?: return null
        val declarations = compiler.symbols?.symbols.orEmpty().mapNotNull { symbol ->
            if (symbol.kind != Symbol.Kind.FUNCTION) return@mapNotNull null
            val evidence = compiler.declarations[symbol.id] ?: return@mapNotNull null
            if (evidence.jvmStaticBridgeOwner != binding.bridge.ownerBinaryName ||
                evidence.jvmName != binding.bridge.memberName || evidence.jvmDescriptor != binding.bridge.descriptor ||
                !KotlinDraftAssist.isOwnedCompanionFunction(scoped, compiler, symbol, evidence, allowJvmStatic = true)
            ) return@mapNotNull null
            symbol.location to binding.bridge.copy(ownerBinaryName = evidence.jvmOwner)
        }
        if (declarations.isEmpty()) return null
        val (location, identity) = declarations.singleOrNull() ?: return ambiguous()
        if (KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(scoped, identity.ownerBinaryName) ||
            KotlinJavaPublicTypeRenamePlanner.hasCompetingClass(scoped, binding.bridge.ownerBinaryName)
        ) return ambiguous()
        if (!binding.kotlinBinary) return null
        val provenance = KotlinDraftAssist.hash(buildList {
            addAll(listOf(context.view.contextHash, context.snapshot.hash, scoped.hash, compiler.attestation.buildProjectionHash,
                toolchain.provenance.projectionHash, evaluation.javaOutputHash, binding.bindingKey, identity.toString(),
                binding.bridge.toString(), location.toString()))
            if (overlay != null) add(overlay.overlayHash)
        })
        return KotlinSavedJavaJvmStaticDefinition.Ready(location, identity, binding.bridge, provenance)
    }

    private data class JavaBridgeBinding(val bridge: JdtJavaJvmIdentity, val kotlinBinary: Boolean, val bindingKey: String)

    private fun overlayScopeUnavailable() = KotlinSavedJavaJvmStaticDefinition.Refused(
        "java.overlay.jvmStaticScopeUnavailable", "Every overlay document must belong to the selected evaluated Java MAIN source set",
    )

    private fun ambiguous() = KotlinSavedJavaJvmStaticDefinition.Refused(
        "java.definitionKotlinBinaryAmbiguous", "More than one binary origin can supply the Kotlin companion or its static bridge",
    )

    private fun cancelled() = KotlinSavedJavaJvmStaticDefinition.Refused(
        "intelligence.cancelled", "Interactive semantic query was cancelled",
    )
}
