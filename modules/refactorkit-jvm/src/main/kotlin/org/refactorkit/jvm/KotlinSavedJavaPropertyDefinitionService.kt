package org.refactorkit.jvm

import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinJvmBuildModelIntegration
import org.refactorkit.kotlin.KotlinToolchainDiscoverer
import org.refactorkit.kotlin.KotlinToolchainDiscovery
import org.refactorkit.kotlin.KotlinToolchainRequest
import java.io.IOException
import java.security.MessageDigest

sealed interface KotlinSavedJavaPropertyDefinition {
    data class Ready(
        val declaration: KotlinSavedUpstreamProperty,
        val access: KotlinSavedPropertyAccess,
        val provenanceHash: String,
    ) : KotlinSavedJavaPropertyDefinition

    data class Refused(val code: String, val message: String) : KotlinSavedJavaPropertyDefinition
}

/** Join an exact saved Java invocation to the source property that generated its accessor. */
object KotlinSavedJavaPropertyDefinitionService {
    data class Local(
        val location: SourceLocation,
        val ownerBinaryName: String,
        val propertyName: String,
        val symbolId: String,
        val mutable: Boolean,
        val role: KotlinPublicJvmAccessorRole,
        val provenanceHash: String,
    )

    fun resolveLocal(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
    ): Local? {
        if (cancellation.isCancellationRequested()) return null
        val discovered = KotlinToolchainDiscoverer().discover(request) as? KotlinToolchainDiscovery.Available ?: return null
        val toolchain = discovered.toolchain
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return null
        val snapshot = KotlinJvmBuildModelIntegration.attach(context.snapshot, toolchain)
        val proof = KotlinSavedPublicJvmRename.withLocalJavaRenameScope(context, snapshot, cursor, toolchain, cancellation) { scoped, planner ->
            planner.savedPropertyAtJavaCall(snapshot, scoped, cursor)
        } ?: return null
        if (cancellation.isCancellationRequested()) return null
        val facts = listOf(context.view.contextHash, snapshot.hash, toolchain.provenance.projectionHash,
            cursor, proof.identity, proof.bindings)
        val provenance = MessageDigest.getInstance("SHA-256")
            .digest(facts.joinToString("\u0000").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return Local(proof.target.location, proof.identity.ownerBinaryName, proof.target.name, proof.target.id.value,
            proof.kind.isMutable, proof.role, provenance)
    }

    fun resolve(
        context: JavaBoundContext,
        cursor: SourceLocation,
        request: KotlinToolchainRequest,
        cancellation: SemanticCancellationToken,
    ): KotlinSavedJavaPropertyDefinition? {
        if (cancellation.isCancellationRequested()) return cancelled()
        val discovered = KotlinToolchainDiscoverer().discover(request) as? KotlinToolchainDiscovery.Available ?: return null
        val toolchain = discovered.toolchain
        if (context.view.sdk.none { it.platformHome == toolchain.jdkHome }) return null
        val snapshot = KotlinJvmBuildModelIntegration.attach(context.snapshot, toolchain)
        val result = try {
            KotlinDownstreamPublicTypeRename.propertyNavigation(
                context, cursor, KotlinDownstreamPublicTypeRename.PropertySelection.JAVA_ACCESS,
                toolchain, cancellation, snapshot,
            )
        } catch (_: IOException) {
            return unavailable()
        } catch (_: IllegalArgumentException) {
            return unavailable()
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        return when (result) {
            null -> null
            is KotlinDownstreamPublicTypeRename.PropertyNavigation.Refused -> {
                val code = when (result.failure.code) {
                    "kotlin.upstreamKotlinDefinitionAmbiguous" -> "java.definitionKotlinBinaryAmbiguous"
                    "kotlin.upstreamKotlinDefinitionStale" -> "java.definitionKotlinBinaryDrift"
                    else -> "java.definitionKotlinPropertyUnqualified"
                }
                KotlinSavedJavaPropertyDefinition.Refused(code, result.failure.message)
            }
            is KotlinDownstreamPublicTypeRename.PropertyNavigation.Ready -> {
                val use = result.uses.entries.singleOrNull { (location, _) ->
                    location.path == cursor.path && cursor.range.start >= location.range.start &&
                        cursor.range.start < location.range.end
                } ?: return unavailable()
                val facts = listOf(
                    context.view.contextHash, context.snapshot.hash, toolchain.provenance.projectionHash,
                    result.ownerCompilerSnapshotHash, result.compiler.attestation.snapshotHash,
                    result.compiler.attestation.buildProjectionHash, result.javaSnapshotHash,
                    result.property, use.key, use.value,
                )
                val provenance = MessageDigest.getInstance("SHA-256")
                    .digest(facts.joinToString("\u0000").toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                KotlinSavedJavaPropertyDefinition.Ready(result.property, use.value, provenance)
            }
        }
    }

    private fun unavailable() = KotlinSavedJavaPropertyDefinition.Refused(
        "java.definitionKotlinPropertyUnqualified", "No exact saved Kotlin property could be proven for this Java accessor",
    )

    private fun cancelled() = KotlinSavedJavaPropertyDefinition.Refused(
        "intelligence.cancelled", "Interactive semantic query was cancelled",
    )
}
