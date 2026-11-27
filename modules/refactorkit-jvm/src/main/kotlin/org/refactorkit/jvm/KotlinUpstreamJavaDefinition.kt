package org.refactorkit.jvm

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.SourceLocation
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaMethodBindingSignature
import org.refactorkit.java.JavaMethodBindingSignatures
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.zip.ZipFile

enum class KotlinUpstreamDefinitionOrigin(val protocolId: String) {
    JAVA_SOURCE("upstream-java-source"),
    KOTLIN_SOURCE("upstream-kotlin-source"),
}

enum class KotlinSavedPropertyAccess(val protocolId: String) {
    READ("read"), WRITE("write"),
}

data class KotlinSavedUpstreamProperty(
    val ownerBinaryName: String,
    val propertyName: String,
    val symbolId: String,
    val isMutable: Boolean,
    val location: SourceLocation,
    val scope: KotlinDownstreamMainReferenceScope,
)

sealed interface KotlinUpstreamDefinition {
    data class Available(
        val location: SourceLocation,
        val identity: JdtJavaJvmIdentity,
        val origin: KotlinUpstreamDefinitionOrigin = KotlinUpstreamDefinitionOrigin.JAVA_SOURCE,
        val mainDependencyScope: KotlinDownstreamMainReferenceScope? = null,
    ) : KotlinUpstreamDefinition
    data class Property(
        val declaration: KotlinSavedUpstreamProperty,
        val access: KotlinSavedPropertyAccess,
    ) : KotlinUpstreamDefinition
    data class Local(val location: SourceLocation) : KotlinUpstreamDefinition
    data class Refused(val code: String, val message: String) : KotlinUpstreamDefinition
}

internal object KotlinUpstreamJavaDefinition {
    const val NOT_APPLICABLE = "kotlin.upstreamDefinitionNotApplicable"
    private const val MAX_CLASS_BYTES = 2 * 1024 * 1024

    fun prove(
        context: JavaBoundContext,
        cursor: SourceLocation,
        compiler: KotlinCompilerDiagnosticsResult,
        javaJar: Path,
        sourcePaths: Set<Path>,
        localJavaPaths: Set<Path>,
        visibleOwnedOutputs: List<Path>,
    ): KotlinUpstreamDefinition {
        val compiled = compiler as? KotlinCompilerDiagnosticsResult.Available ?: return unavailable()
        if (compiled.attestation.process == null || compiled.symbolFailure != null ||
            compiled.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return unavailable()
        MixedKotlinReadService.definition(context, cursor, localJavaPaths, compiled)?.let {
            return KotlinUpstreamDefinition.Local(it)
        }
        val identity = compiled.externalCallableUsages.filter {
            it.location.path == cursor.path && cursor.range.start >= it.location.range.start &&
                cursor.range.start < it.location.range.end
        }.map { JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, it.jvmOwner, it.callableName, it.jvmDescriptor) }
            .distinct().singleOrNull() ?: return unavailable()
        val analysis = context.view.analysis?.analysis ?: return unavailable()
        val declarations = analysis.symbols.filter {
            it.path in sourcePaths && !it.recovered && it.evidence == JdtJavaSemanticEvidence.JDT_BINDING &&
                it.jvmIdentity == identity
        }.map { SourceLocation(it.path, it.sourceRange) }.distinct()
        if (declarations.size > 1) return ambiguous()
        val location = declarations.singleOrNull() ?: return unavailable()
        val classEntry = identity.ownerBinaryName.replace('.', '/') + ".class"
        try {
            val fresh = signatures(javaJar, classEntry, identity) ?: return unavailable()
            if (fresh.none { it.isPublicStatic && it.descriptor == identity.descriptor }) return unavailable()
            val warm = visibleOwnedOutputs.mapNotNull { signatures(it, classEntry, identity) }
            if (warm.size > 1) return ambiguous()
            if (warm.singleOrNull()?.let { it != fresh } == true) {
                return KotlinUpstreamDefinition.Refused("kotlin.upstreamDefinitionStale",
                    "The visible upstream binary disagrees with the saved Java method signatures")
            }
        } catch (_: Exception) {
            return unavailable()
        }
        return KotlinUpstreamDefinition.Available(location, identity)
    }

    internal fun signatures(path: Path, entry: String, identity: JdtJavaJvmIdentity): Set<JavaMethodBindingSignature>? {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return null
        require(path.toRealPath() == path && !Files.isSymbolicLink(path))
        val bytes = if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            val file = path.resolve(entry)
            if (!Files.exists(file, NOFOLLOW_LINKS)) return null
            require(Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath() == file)
            Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_CLASS_BYTES + 1) }
        } else {
            require(Files.isRegularFile(path, NOFOLLOW_LINKS) && path.fileName.toString().endsWith(".jar", true))
            JarFile(path.toFile(), false, ZipFile.OPEN_READ, Runtime.Version.parse("21")).use { jar ->
                val member = jar.getJarEntry(entry) ?: return null
                require(member.realName == entry)
                jar.getInputStream(member).use { it.readNBytes(MAX_CLASS_BYTES + 1) }
            }
        }
        require(bytes.size in 1..MAX_CLASS_BYTES)
        return requireNotNull(JavaMethodBindingSignatures.read(bytes, identity.ownerBinaryName, identity.memberName))
    }

    fun ambiguous() = KotlinUpstreamDefinition.Refused(
        "kotlin.upstreamDefinitionAmbiguous", "The visible upstream Java class has competing source or binary origins",
    )

    private fun unavailable() = KotlinUpstreamDefinition.Refused(
        "kotlin.upstreamDefinitionUnavailable", "No exact public static method could be verified in the declared upstream Java sources",
    )
}
