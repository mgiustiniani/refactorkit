package org.refactorkit.jvm

import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinToolchainDiscoverer
import org.refactorkit.kotlin.KotlinToolchainDiscovery
import org.refactorkit.kotlin.KotlinToolchainRequest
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

    fun resolveTransitiveFunction(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
    ): KotlinUpstreamDefinition? {
        val discovered = KotlinToolchainDiscoverer().discover(request) as? KotlinToolchainDiscovery.Available ?: return null
        val toolchain = discovered.toolchain
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return null
        val snapshot = KotlinJvmBuildModelIntegration.attach(context.snapshot, toolchain)
        return KotlinDownstreamPublicTypeRename.transitiveFunctionDefinition(context, snapshot, cursor, toolchain, cancellation)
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
                val function = KotlinSavedPublicJvmRename.withLocalJavaRenameScope(context, snapshot, cursor, toolchain, cancellation) { scoped, planner ->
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
