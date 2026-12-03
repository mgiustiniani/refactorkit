package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceFile
import org.refactorkit.core.Symbol
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JvmTestClassfile
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

object KotlinSavedTestSource {
    const val METHOD = "kotlin.testSource"
    const val FEATURE = "savedJvmTestIdentity"
    const val CURSOR_FEATURE = "savedJvmTestAtCursor"
    const val JUPITER_CURSOR_FEATURE = "savedJvmJupiterTestAtCursor"
    const val MIXED_CURSOR_FEATURE = "savedMixedJvmTestAtCursor"
    const val VALUE_SOURCE_CURSOR_FEATURE = "savedJvmJupiterValueSourceTestAtCursor"
    const val VALUE_SOURCE_IDENTITY_FEATURE = "savedJvmJupiterValueSourceTestIdentity"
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

    sealed interface LookupResult

    sealed interface Result : LookupResult {
        data class Found(
            val classLocation: Location, val methodLocation: Location?, val verifiedValueSource: Identity? = null,
        ) : Result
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
        val parameterized = identity.methodDescriptor?.let(JvmTestClassfile::supportsValueSourceDescriptor) == true
        if (!qualifiedClass.matches(identity.className) || identity.methodName?.let(ordinaryMethod::matches) == false ||
            (identity.methodDescriptor != null && (identity.methodName == null || (identity.methodDescriptor != "()V" && !parameterized)))
        ) return Result.Refused("kotlin.testSourceIdentityUnsupported",
            "Use a package-qualified top-level JVM class and a supported test method descriptor")
        val snapshot = context.snapshot
        val scope = snapshot.files.filter { source ->
            if (source.languageId != "kotlin" || !source.path.toString().endsWith(".kt")) return@filter false
            ownsTestSource(snapshot, source.path, identity.providerId, identity.moduleId, identity.sourceSetId)
        }.associateBy { it.path }
        val anchor = scope.keys.minOrNull() ?: return Result.Refused(
            "kotlin.testSourceOwnerUnavailable", "The selected provider, module and source set have no qualified Kotlin TEST sources",
        )
        if (parameterized) {
            var match: Result? = null
            val analysis = MixedKotlinReadService.analyzeSavedTestWithClassfiles(
                context, anchor, toolchain, cancellation,
            ) { output, compiled ->
                if (!cancellation.isCancellationRequested()) {
                    val found = findDeclaration(compiled, scope, identity)
                    match = if (found is Result.Found) {
                        val framework = testFramework(
                            output, identity.className, checkNotNull(identity.methodName), checkNotNull(identity.methodDescriptor),
                        )
                        if (framework == JvmTestClassfile.Framework.JUNIT_JUPITER) {
                            found.copy(verifiedValueSource = identity)
                        } else unavailable()
                    } else found
                }
            }
            if (analysis is MixedKotlinReadResult.Refused) return Result.Refused(analysis.code, analysis.message)
            return match ?: unavailable()
        }
        val analysis = MixedKotlinReadService.analyze(context, anchor, toolchain, cancellation, allowVerifiedJavaTestOutputs = true)
        if (analysis is MixedKotlinReadResult.Refused) return Result.Refused(analysis.code, analysis.message)
        val compiler = (analysis as MixedKotlinReadResult.Available).compiler
        return when (compiler) {
            is KotlinCompilerDiagnosticsResult.Available -> findDeclaration(compiler, scope, identity)
            is KotlinCompilerDiagnosticsResult.Refused -> Result.Refused(
                compiler.reason.code ?: "kotlin.testSourceUnavailable", compiler.reason.message,
            )
            is KotlinCompilerDiagnosticsResult.Error -> Result.Refused(
                compiler.failure.code ?: "kotlin.testSourceUnavailable", compiler.failure.message,
            )
        }
    }

    private fun findDeclaration(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        scope: Map<Path, SourceFile>,
        identity: Identity,
    ): Result {
        val index = compiler.symbols ?: return unavailable()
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
        val digest = contentDigest(source.content)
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
        if (method.location.path != source.path || proof.jvmDescriptor != (identity.methodDescriptor ?: "()V") ||
            proof.hasJvmNameEffect || proof.hasExtensionReceiver || proof.isSuspendFunction
        ) return unavailable()
        return Result.Found(classLocation, Location(method.location, digest))
    }

    data class SourceSelection(
        val providerId: String,
        val moduleId: String,
        val sourceSetId: String,
        val path: Path,
        val position: SourcePosition,
        val contentSha256: String,
    )

    sealed interface TargetResult : LookupResult {
        data class Found(
            val identity: Identity,
            val framework: JvmTestClassfile.Framework,
            val classLocation: Location,
            val methodLocation: Location,
        ) : TargetResult
        data class Refused(val code: String, val message: String) : TargetResult
    }

    /** Resolves a test only when the declaration and a supported JUnit test method share one K2 compilation. */
    fun findTarget(
        context: JavaBoundContext,
        selection: SourceSelection,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
    ): TargetResult {
        val snapshot = context.snapshot
        val path = selection.path
        val source = snapshot.files.singleOrNull { it.path == path && it.languageId == "kotlin" }
        if (source == null || !path.toString().endsWith(".kt") ||
            !ownsTestSource(snapshot, path, selection.providerId, selection.moduleId, selection.sourceSetId)
        ) return TargetResult.Refused("kotlin.testTargetOwnerUnavailable", "The saved Kotlin file does not belong to the selected TEST source set")

        val digest = contentDigest(source.content)
        if (digest != selection.contentSha256) {
            return TargetResult.Refused("kotlin.testTargetSourceStale", "The saved Kotlin test source changed")
        }
        var target: TargetResult.Found? = null
        val analysis = MixedKotlinReadService.analyzeSavedTestWithClassfiles(
            context, path, toolchain, cancellation,
        ) { output, compiled ->
            if (!cancellation.isCancellationRequested()) {
                target = matchTarget(selection, output, compiled, digest)
            }
        }
        if (analysis is MixedKotlinReadResult.Refused) return TargetResult.Refused(analysis.code, analysis.message)
        if ((analysis as MixedKotlinReadResult.Available).compiler !is KotlinCompilerDiagnosticsResult.Available) {
            return TargetResult.Refused("kotlin.testTargetUnavailable", "The compiler did not attest the saved Kotlin test")
        }
        return target ?: TargetResult.Refused(
            "kotlin.testTargetUnavailable",
            "The cursor does not select a verified ordinary JUnit test method",
        )
    }

    private fun matchTarget(
        selection: SourceSelection,
        output: Path,
        compiled: KotlinCompilerDiagnosticsResult.Available,
        digest: String,
    ): TargetResult.Found? {
        if (compiled.symbolFailure != null || compiled.attestation.process == null) return null
        val symbols = compiled.symbols?.symbols ?: return null
        val declarations = compiled.declarations
        val method = symbols.singleOrNull {
            it.kind == Symbol.Kind.FUNCTION && it.location.path == selection.path &&
                selection.position >= it.location.range.start && selection.position < it.location.range.end
        } ?: return null
        val proof = declarations[method.id] ?: return null
        val binaryName = proof.jvmOwner
        val methodName = proof.jvmName
        if (!qualifiedClass.matches(binaryName) || !ordinaryMethod.matches(methodName) ||
            proof.hasJvmNameEffect || proof.hasExtensionReceiver || proof.isSuspendFunction
        ) return null
        val owner = symbols.singleOrNull {
            it.kind == Symbol.Kind.CLASS && declarations[it.id]?.jvmIdentity == binaryName &&
                declarations[it.id]?.isTopLevelDeclaration == true && it.location.path == selection.path
        } ?: return null
        val framework = testFramework(output, binaryName, methodName, proof.jvmDescriptor) ?: return null
        val identity = Identity(selection.providerId, selection.moduleId, selection.sourceSetId, binaryName, methodName, proof.jvmDescriptor)
        return TargetResult.Found(identity, framework, Location(owner.location, digest), Location(method.location, digest))
    }

    private fun testFramework(
        output: Path, binaryName: String, methodName: String, descriptor: String,
    ): JvmTestClassfile.Framework? {
        val binary = output.resolve(binaryName.replace('.', '/') + ".class")
        if (!Files.isRegularFile(binary) || Files.size(binary) > 1024 * 1024) return null
        return JvmTestClassfile.testFramework(Files.readAllBytes(binary), binaryName, methodName, descriptor)
    }

    private fun ownsTestSource(
        snapshot: ProjectSnapshot,
        path: Path,
        providerId: String,
        moduleId: String,
        sourceSetId: String,
    ): Boolean {
        val owner = snapshot.owningBuildSourceRoots(path).singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID &&
                it.modelStatus == BuildModelStatus.AVAILABLE && !it.generated
        } ?: return false
        return owner.module.attributes["baseModelProvider"] == providerId &&
            owner.module.attributes["baseModuleId"] == moduleId &&
            owner.sourceSet.id == sourceSetId && MixedKotlinReadService.isOwnedTestSource(snapshot, path)
    }

    private fun contentDigest(content: String): String =
        MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun unavailable() = Result.Refused(
        "kotlin.testSourceUnavailable", "No exact compiler-proven Kotlin declaration matches the reported identity",
    )
}
