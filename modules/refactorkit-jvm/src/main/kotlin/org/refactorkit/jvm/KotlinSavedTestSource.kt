package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.Symbol
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.security.MessageDigest

object KotlinSavedTestSource {
    const val METHOD = "kotlin.testSource"
    const val FEATURE = "savedJvmTestIdentity"
    const val JAVA_TEST_OUTPUTS_FEATURE = "mixedJavaTestOutputs"
    const val KOTLIN_TEST_DEPENDENCY_FEATURE = "javaCallsKotlinTestOutputs"
    const val RECIPROCAL_TEST_FEATURE = "reciprocalJavaKotlinTestOutputs"

    data class Identity(
        val providerId: String,
        val moduleId: String,
        val sourceSetId: String,
        val className: String,
        val methodName: String?,
        val methodDescriptor: String?,
    )

    data class Location(val source: SourceLocation, val contentSha256: String)

    sealed interface Result {
        data class Found(val classLocation: Location, val methodLocation: Location?) : Result
        data class Refused(val code: String, val message: String) : Result
    }

    private val qualifiedClass = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+")
    private val ordinaryMethod = Regex("[A-Za-z_][A-Za-z0-9_]*")

    fun find(
        context: JavaBoundContext,
        identity: Identity,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): Result {
        if (!qualifiedClass.matches(identity.className) || identity.methodName?.let(ordinaryMethod::matches) == false ||
            (identity.methodDescriptor != null && (identity.methodName == null || identity.methodDescriptor != "()V"))
        ) return Result.Refused("kotlin.testSourceIdentityUnsupported",
            "Use a package-qualified top-level JVM class and an ordinary zero-argument void method")
        val snapshot = context.snapshot
        val scope = snapshot.files.filter { source ->
            if (source.languageId != "kotlin" || !source.path.toString().endsWith(".kt")) return@filter false
            val owner = snapshot.owningBuildSourceRoots(source.path).singleOrNull {
                it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID &&
                    it.modelStatus == BuildModelStatus.AVAILABLE && !it.generated
            }
            owner != null && owner.module.attributes["baseModelProvider"] == identity.providerId &&
                owner.module.attributes["baseModuleId"] == identity.moduleId &&
                owner.sourceSet.id == identity.sourceSetId && MixedKotlinReadService.isOwnedTestSource(snapshot, source.path)
        }.associateBy { it.path }
        val anchor = scope.keys.minOrNull() ?: return Result.Refused(
            "kotlin.testSourceOwnerUnavailable", "The selected provider, module and source set have no qualified Kotlin TEST sources",
        )
        val analysis = MixedKotlinReadService.analyze(context, anchor, toolchain, cancellation, allowVerifiedJavaTestOutputs = true)
        if (analysis is MixedKotlinReadResult.Refused) return Result.Refused(analysis.code, analysis.message)
        val compiler = (analysis as MixedKotlinReadResult.Available).compiler
        val index = when (compiler) {
            is KotlinCompilerDiagnosticsResult.Available -> compiler.symbols ?: return unavailable()
            is KotlinCompilerDiagnosticsResult.Refused -> return Result.Refused(
                compiler.reason.code ?: "kotlin.testSourceUnavailable", compiler.reason.message,
            )
            is KotlinCompilerDiagnosticsResult.Error -> return Result.Refused(
                compiler.failure.code ?: "kotlin.testSourceUnavailable", compiler.failure.message,
            )
        }
        val declarations = compiler.declarations
        val classes = index.symbols.filter { symbol ->
            declarations[symbol.id]?.jvmIdentity == identity.className
        }
        if (classes.isEmpty()) return Result.Refused(
            "kotlin.testSourceClassNotFound", "The exact JVM class is absent from the compiler-proven Kotlin TEST declarations",
        )
        val owner = classes.singleOrNull()?.takeIf { symbol ->
            symbol.kind == Symbol.Kind.CLASS && declarations.getValue(symbol.id).isTopLevelDeclaration
        } ?: return unavailable()
        val source = scope[owner.location.path] ?: return unavailable()
        val digest = MessageDigest.getInstance("SHA-256").digest(source.content.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val classLocation = Location(owner.location, digest)
        val methodName = identity.methodName ?: return Result.Found(classLocation, null)
        val candidates = index.symbols.filter { symbol ->
            val declaration = declarations[symbol.id]
            symbol.kind == Symbol.Kind.FUNCTION && declaration != null &&
                declaration.jvmOwner == identity.className && declaration.jvmName == methodName &&
                (identity.methodDescriptor == null || declaration.jvmDescriptor == identity.methodDescriptor)
        }
        if (candidates.size > 1) return Result.Refused(
            "kotlin.testSourceMethodAmbiguous", "More than one JVM method has the reported name. Supply its JVM descriptor",
        )
        val method = candidates.singleOrNull() ?: return unavailable()
        val proof = declarations.getValue(method.id)
        if (method.location.path != source.path || proof.jvmDescriptor != "()V" ||
            proof.hasJvmNameEffect || proof.hasExtensionReceiver || proof.isSuspendFunction
        ) return unavailable()
        return Result.Found(classLocation, Location(method.location, digest))
    }

    private fun unavailable() = Result.Refused(
        "kotlin.testSourceUnavailable", "No exact compiler-proven Kotlin declaration matches the reported identity",
    )
}
