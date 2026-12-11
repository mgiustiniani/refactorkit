package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.core.SourceLocation
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinToolchainDiscoverer
import org.refactorkit.kotlin.KotlinToolchainDiscovery
import org.refactorkit.kotlin.KotlinToolchainRequest
import java.nio.file.Path
import java.security.MessageDigest

object KotlinSavedJavaRenameDefinitionService {
    enum class Target(val local: Boolean = false, val type: Boolean = false) {
        FUNCTION, TYPE(type = true), LOCAL_TYPE(local = true, type = true), LOCAL_FUNCTION(local = true),
    }
    data class Ready(
        val location: SourceLocation,
        val identity: JdtJavaJvmIdentity,
        val scope: KotlinDownstreamMainReferenceScope?,
        val provenanceHash: String,
        val declarationKind: String,
    )
    data class References(
        val declaration: SourceLocation,
        val identity: JdtJavaJvmIdentity,
        val uses: List<SourceLocation>,
        val scopes: List<KotlinDownstreamReferenceGraphScope>,
        val provenanceHash: String,
        val sourceNames: Map<SourceLocation, String>,
    )

    fun resolveTransitiveFunction(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        includeJavaMethodReferences: Boolean = false,
        includeNamedFunctions: Boolean = false,
        overlay: ImmutableEditorOverlay? = null,
    ): KotlinUpstreamDefinition? {
        val discovered = KotlinToolchainDiscoverer().discover(request) as? KotlinToolchainDiscovery.Available ?: return null
        val toolchain = discovered.toolchain
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return null
        if (overlay != null && (!includeJavaMethodReferences || !owningJavaMain(context, overlay, cursor.path))) return null
        val snapshot = KotlinJvmBuildModelIntegration.attach(overlay?.providerSnapshot ?: context.snapshot, toolchain)
        return KotlinDownstreamPublicTypeRename.transitiveFunctionDefinition(
            context, snapshot, cursor, toolchain, cancellation, includeJavaMethodReferences,
            includeNamedFunctions = includeNamedFunctions, overlay = overlay,
        )
    }

    fun downstreamFunctionReferences(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        includeAliases: Boolean,
        includeCallableReferences: Boolean = false,
        includeJavaMethodReferences: Boolean = false,
        overlay: ImmutableEditorOverlay? = null,
    ): References? {
        val discovered = KotlinToolchainDiscoverer().discover(request) as? KotlinToolchainDiscovery.Available ?: return null
        val toolchain = discovered.toolchain
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return null
        if (overlay != null && (!includeJavaMethodReferences || !owningJavaMain(context, overlay, cursor.path))) return null
        val snapshot = KotlinJvmBuildModelIntegration.attach(overlay?.providerSnapshot ?: context.snapshot, toolchain)
        val graph = KotlinDownstreamPublicTypeRename.graphFunctionReferencesFromCall(
            context, snapshot, cursor, toolchain, cancellation, overlay, includeAliases = includeAliases,
            includeCallableReferences = includeCallableReferences,
            includeJavaMethodReferences = includeJavaMethodReferences,
        ) ?: return null
        return References(graph.declaration, graph.identity, graph.uses.toList(), graph.scopes,
            KotlinDraftAssist.hash(listOf(context.view.contextHash, snapshot.hash,
                toolchain.provenance.projectionHash, graph.identity.toString(), cursor.toString())), graph.sourceNames)
    }

    private fun owningJavaMain(context: JavaBoundContext, overlay: ImmutableEditorOverlay, path: Path): Boolean {
        fun owner(source: Path) = context.snapshot.owningBuildSourceRoots(source).singleOrNull {
            it.providerId in setOf("maven-effective-v1", "gradle-effective-v1") &&
                it.modelStatus == BuildModelStatus.AVAILABLE && it.sourceSet.kind == SourceSetKind.MAIN && !it.generated
        }
        val anchor = owner(path) ?: return false
        return overlay.document(path) != null && overlay.documents.all { document ->
            when {
                document.path.toString().endsWith(".kt") -> true // The compiler graph must own this document.
                document.path.toString().endsWith(".java") -> owner(document.path)?.let { companion ->
                    companion.providerId == anchor.providerId && companion.module.id == anchor.module.id &&
                        companion.sourceSet.id == anchor.sourceSet.id
                } == true
                else -> false
            }
        }
    }

    fun resolve(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
        target: Target,
        includeOverloads: Boolean = false,
    ): Ready? {
        val discovered = KotlinToolchainDiscoverer().discover(request) as? KotlinToolchainDiscovery.Available ?: return null
        val toolchain = discovered.toolchain
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return null
        val snapshot = KotlinJvmBuildModelIntegration.attach(context.snapshot, toolchain)
        var declarationKind = "top-level"
        val (identity, bindings, scope) = when (target) {
            Target.FUNCTION -> {
                val function = KotlinDownstreamPublicTypeRename.javaFunctionAtCall(context, snapshot, cursor, toolchain, cancellation)
                    ?: return null
                val declaration = function.declaration
                val evidence = function.evidence ?: return null
                Triple(JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner, declaration.jvmName,
                    declaration.jvmDescriptor), evidence.bindings, evidence.scope)
            }
            Target.TYPE -> {
                val type = KotlinDownstreamPublicTypeRename.javaTypeAtReference(context, snapshot, cursor, toolchain, cancellation)
                    ?: return null
                Triple(type.identity, type.evidence.bindings, type.evidence.scope)
            }
            Target.LOCAL_TYPE -> {
                val (identity, bindings) = KotlinSavedPublicJvmRename.localTypeAtJavaReference(
                    context, snapshot, cursor, toolchain, cancellation,
                ) ?: return null
                Triple(identity, bindings, null)
            }
            Target.LOCAL_FUNCTION -> {
                val function = KotlinSavedPublicJvmRename.withLocalJavaRenameScope(
                    context, snapshot, cursor, toolchain, cancellation, allowFunctionTypeAliases = true,
                ) { scoped, planner ->
                    planner.savedFunctionAtJavaCall(snapshot, scoped, cursor, includeOverloads)
                } ?: return null
                declarationKind = function.declarationKind
                Triple(function.identity, function.bindings, null)
            }
        }
        if (cancellation.isCancellationRequested()) return null
        val provenance = listOf(context.view.contextHash, snapshot.hash, toolchain.provenance.projectionHash,
            cursor, identity, bindings, scope, declarationKind).joinToString("\u0000").toByteArray(Charsets.UTF_8)
        val hash = MessageDigest.getInstance("SHA-256").digest(provenance).joinToString("") { "%02x".format(it) }
        return Ready(bindings.declaration, identity, scope, hash, declarationKind)
    }
}
