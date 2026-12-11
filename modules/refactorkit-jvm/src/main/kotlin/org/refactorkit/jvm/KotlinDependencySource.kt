package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.BuildSourceRootOwnership
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceRange
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdits
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaDependencySourceDeclarations
import org.refactorkit.java.JavaDependencySourceResult
import org.refactorkit.java.JavaDependencySources
import org.refactorkit.java.JavaEffectiveProjectContextProvider
import org.refactorkit.java.JavaPlatformSourceResult
import org.refactorkit.java.JavaPlatformSources
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.kotlin.KotlinCompilerDiagnostics
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinCompilerPropertyAccess
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinJvmBuildModelProjector
import org.refactorkit.kotlin.KotlinSemanticToolchain
import java.nio.file.Path

object KotlinDependencySource {
    data class Definition(
        val source: JavaDependencySourceResult,
        val range: SourceRange? = null,
        val declarationName: String? = null,
    )

    private val plainName = Regex("[A-Za-z_][A-Za-z_0-9]*")

    fun find(
        context: JavaBoundContext,
        cursor: SourceLocation,
        overlay: ImmutableEditorOverlay?,
        toolchain: KotlinSemanticToolchain,
        expectedAssociationHash: String?,
        cancellation: SemanticCancellationToken,
        includeJava: Boolean,
        includeProperties: Boolean,
        expressionType: KotlinCompilerDiagnosticsResult.Available? = null,
    ): Definition {
        fun refused(code: String, message: String) = Definition(JavaDependencySourceResult.Refused(code, message))
        fun unqualified() = refused("kotlin.dependencySourceBindingUnavailable",
            "K2 did not prove a unique external Kotlin JVM declaration at the cursor")
        fun scopeUnavailable() = refused("kotlin.dependencySourceScopeUnavailable",
            "The selected Kotlin file has no qualified Maven or Gradle compile scope")
        val snapshot = context.snapshot
        val projected = snapshot.buildModels.singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.status == BuildModelStatus.AVAILABLE
        } ?: return scopeUnavailable()
        val owner = snapshot.owningBuildSourceRoots(cursor.path).singleOrNull {
            it.providerId == projected.providerId && !it.generated
        } ?: return scopeUnavailable()
        val provider = owner.module.attributes["baseModelProvider"]
        if (provider !in setOf("maven-effective-v1", "gradle-effective-v1")) return scopeUnavailable()
        val module = snapshot.buildModels.singleOrNull { it.providerId == provider && it.status == BuildModelStatus.AVAILABLE }
            ?.modules?.singleOrNull { it.id == owner.module.attributes["baseModuleId"] } ?: return scopeUnavailable()
        val sourceSet = module.sourceSets.singleOrNull { it.id == owner.sourceSet.id } ?: return scopeUnavailable()
        val environment = context.view.environments[
            JavaEffectiveProjectContextProvider.key(requireNotNull(provider), module.id, sourceSet.id)
        ] ?: return scopeUnavailable()
        val attachmentSetId = if (provider == "maven-effective-v1" && sourceSet.kind == SourceSetKind.CUSTOM) {
            sourceSet.attributes["visibility"]?.takeIf { it == "main" || it == "test" } ?: return scopeUnavailable()
        } else sourceSet.id
        val baseOwner = BuildSourceRootOwnership(provider, BuildModelStatus.AVAILABLE, module, sourceSet, owner.root, false)

        val binding = if (expressionType != null) {
            val compiler = provedCompiler(expressionType) ?: return unqualified()
            val ownerBinaryName = compiler.typeDefinitionBinaryOwner ?: return unqualified()
            Selection(typeIdentity(ownerBinaryName))
        } else {
            val evidence = if (overlay == null) MixedKotlinReadService.analyze(context, cursor.path, toolchain, cancellation,
                javaDependencyNavigation = includeJava)
                else MixedKotlinReadService.analyzeDraft(context, overlay.providerSnapshot, cursor.path, toolchain, cancellation,
                    javaDependencyNavigation = includeJava, testEditorDocuments = overlay.documents.map { it.path }.toSet())
            if (evidence is MixedKotlinReadResult.Refused) return refused(evidence.code, evidence.message)
            val compiler = provedCompiler((evidence as MixedKotlinReadResult.Available).compiler) ?: return unqualified()
            cursorBinding(compiler, cursor, includeProperties) {
                (overlay?.providerSnapshot ?: snapshot).files.singleOrNull { it.path == cursor.path }?.content
            } ?: return unqualified()
        }
        val (identity, propertyName, writes) = binding

        val reader = JavaDependencySources()
        fun read(hash: String?) = reader.readKotlinAttachment(context, baseOwner, attachmentSetId, environment.classpathEntries,
            identity, hash, overlay?.overlayHash, cancellation, includeJava)
        val first = read(expectedAssociationHash)
        if (first !is JavaDependencySourceResult.Available) return Definition(first)
        val association = first.association
        if (association.sourceEntry.endsWith(".java")) {
            if (propertyName != null) return unqualified()
            val result = JavaDependencySourceDeclarations().resolveBound(context, baseOwner, first, cancellation) {
                read(association.associationHash)
            }
            return Definition(result.source, result.declaration?.nameRange)
        }
        if (identity.kind == JdtJavaJvmIdentityKind.FIELD) return unqualified()
        val text = requireNotNull(first.content)
        val path = Path.of("dependency-source").resolve(association.sourceEntry)
        // The source declaration must come from this entry. The attested JAR can supply
        // symbols from its other files, including declarations absent from the source archive.
        val external = environment.classpathEntries.filter { entry ->
            val absolute = snapshot.workspace.root.resolve(entry).normalize()
            absolute == association.binaryPath || !absolute.startsWith(snapshot.workspace.root)
        }
        val replayModel = projected.copy(modules = listOf(owner.module.copy(sourceSets = listOf(owner.sourceSet.copy(
            sourceRoots = listOf(path.parent), generatedSourceRoots = emptyList(),
            classpathEntries = external, moduleDependencies = emptyList(),
        )))))
        val replaySnapshot = snapshot.copy(files = listOf(SourceFile(path, text, "kotlin")), auxiliaryFiles = emptyList(),
            buildModels = listOf(replayModel))
        val result = provedCompiler(KotlinCompilerDiagnostics(toolchain).withCancellation(cancellation).analyze(replaySnapshot))
        val matchedProperty = if (propertyName != null && result != null) {
            propertyDeclaration(result, identity, path, propertyName, writes)
        } else null
        val range = if (propertyName == null) result?.let { matchDeclaration(it, identity, path) }
            else matchedProperty?.first
        val after = read(association.associationHash)
        if (after !is JavaDependencySourceResult.Available) return Definition(after)
        val exact = range != null && runCatching {
            val modifiers = matchedProperty?.second
            reader.binaryDeclaresIdentity(after.association, modifiers) &&
                (!writes || propertyName != null && reader.binaryDeclaresIdentity(
                    after.association.copy(identity = setter(identity, propertyName)), modifiers))
        }.getOrDefault(false)
        if (!exact) {
            return refused("kotlin.dependencySourceDeclarationMismatch",
                "The attached Kotlin file does not prove the exact declaration of the bound binary")
        }
        return Definition(after, range, propertyName)
    }

    private data class Selection(val identity: JdtJavaJvmIdentity, val propertyName: String? = null, val writes: Boolean = false)

    private fun typeIdentity(owner: String) =
        JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L" + owner.replace('.', '/') + ";")

    fun findPlatformType(
        context: JavaBoundContext, cursor: SourceLocation, overlay: ImmutableEditorOverlay?,
        compiler: KotlinCompilerDiagnosticsResult.Available, cancellation: SemanticCancellationToken,
    ): JavaPlatformSourceResult {
        val scopeUnavailable = JavaPlatformSourceResult.Refused("java.platformSources.ownerAmbiguous",
            "The Kotlin file has no unique evaluated compile scope")
        val owner = context.snapshot.owningBuildSourceRoots(cursor.path).singleOrNull {
            it.providerId == KotlinJvmBuildModelProjector.PROVIDER_ID && it.modelStatus == BuildModelStatus.AVAILABLE && !it.generated
        } ?: return scopeUnavailable
        val provider = owner.module.attributes["baseModelProvider"]
            ?.takeIf { it in setOf("gradle-effective-v1", "maven-effective-v1") } ?: return scopeUnavailable
        val module = context.snapshot.buildModels.singleOrNull { it.providerId == provider && it.status == BuildModelStatus.AVAILABLE }
            ?.modules?.singleOrNull { it.id == owner.module.attributes["baseModuleId"] } ?: return scopeUnavailable
        val sourceSet = module.sourceSets.singleOrNull { it.id == owner.sourceSet.id } ?: return scopeUnavailable
        val binary = provedCompiler(compiler)?.typeDefinitionBinaryOwner
            ?: return JavaPlatformSourceResult.Unavailable("java.platformSources.binaryOriginUnavailable",
                "The Kotlin compiler did not qualify an exact Java type")
        return JavaPlatformSources().readKotlinType(
            context, BuildSourceRootOwnership(provider, BuildModelStatus.AVAILABLE, module, sourceSet, owner.root, false),
            typeIdentity(binary), overlay?.overlayHash, cancellation,
        )
    }

    private fun cursorBinding(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        cursor: SourceLocation,
        includeProperties: Boolean,
        selectionText: () -> String?,
    ): Selection? {
        fun selected(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        if (compiler.usages.any { selected(it.location) }) return null
        val callables = compiler.externalCallableUsages.filter { selected(it.location) }
        val property = callables.singleOrNull()?.takeIf {
            includeProperties && it.propertyAccess in setOf(KotlinCompilerPropertyAccess.READ,
                KotlinCompilerPropertyAccess.WRITE, KotlinCompilerPropertyAccess.READ_WRITE)
        }
        if (callables.any { it.propertyAccess != null } && property == null) return null
        val propertyName = property?.let { use ->
            val content = selectionText() ?: return null
            content.substring(TextEdits.offsetOf(content, use.location.range.start),
                TextEdits.offsetOf(content, use.location.range.end)).takeIf(plainName::matches) ?: return null
        }
        val members = callables
            .map { JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, it.jvmOwner, it.callableName, it.jvmDescriptor) }
        val fields = compiler.externalFieldUsages.filter { selected(it.location) }
            .map { JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.FIELD, it.jvmOwner, it.fieldName, it.jvmDescriptor) }
        val member = (members + fields).distinct()
        val types = compiler.externalTypeUsages.filter { selected(it.location) }.map { it.jvmBinaryName }.distinct()
        val identity = if (member.size == 1 && types.all { member[0].memberName == "<init>" && it == member[0].ownerBinaryName }) {
            member.single()
        } else if (member.isEmpty() && types.size == 1) {
            typeIdentity(types.single())
        } else return null

        return Selection(identity, propertyName,
            property?.propertyAccess in setOf(KotlinCompilerPropertyAccess.WRITE, KotlinCompilerPropertyAccess.READ_WRITE))
    }

    private fun propertyDeclaration(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        getter: JdtJavaJvmIdentity,
        path: Path,
        name: String,
        writes: Boolean,
    ): Pair<SourceRange, Int>? {
        if (getter.memberName != accessorName(name, setter = false)) return null
        return compiler.symbols?.symbols.orEmpty().mapNotNull { symbol ->
            if (symbol.kind != Symbol.Kind.PROPERTY || symbol.location.path != path || symbol.name != name) return@mapNotNull null
            val declaration = compiler.declarations[symbol.id] ?: return@mapNotNull null
            val kind = declaration.plainPropertyKind ?: return@mapNotNull null
            if (declaration.visibility != KotlinDeclarationVisibility.PUBLIC || declaration.jvmOwner != getter.ownerBinaryName ||
                declaration.jvmName != name || getter.descriptor != "()${declaration.jvmDescriptor}" ||
                (writes && !kind.isMutable)
            ) return@mapNotNull null
            symbol.location.range to (if (kind.isTopLevel) 0x0009 else 0x0001)
        }.singleOrNull()
    }

    private fun setter(getter: JdtJavaJvmIdentity, name: String): JdtJavaJvmIdentity =
        getter.copy(memberName = accessorName(name, setter = true), descriptor = "(${getter.descriptor.removePrefix("()")})V")

    private fun accessorName(name: String, setter: Boolean): String {
        // Kotlin's standard JVM ABI uses the whole is-prefixed name for the getter and strips is for the setter.
        val isPrefixed = name.startsWith("is") && name.getOrNull(2)?.let { it !in 'a'..'z' } == true
        return if (isPrefixed) {
            if (setter) "set" + name.substring(2) else name
        } else {
            (if (setter) "set" else "get") + name.replaceFirstChar(Char::uppercaseChar)
        }
    }

    private fun provedCompiler(result: KotlinCompilerDiagnosticsResult): KotlinCompilerDiagnosticsResult.Available? =
        (result as? KotlinCompilerDiagnosticsResult.Available)?.takeIf {
            it.attestation.process != null && it.symbolFailure == null && it.diagnostics.none { diagnostic ->
                diagnostic.severity == Diagnostic.Severity.ERROR
            }
        }

    private fun matchDeclaration(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        identity: JdtJavaJvmIdentity,
        path: Path,
    ): SourceRange? {
        val symbols = compiler.symbols?.symbols.orEmpty().filter { it.location.path == path }
        fun publicType() = symbols.singleOrNull { symbol ->
            val declaration = compiler.declarations[symbol.id]
            declaration?.jvmIdentity == identity.ownerBinaryName && declaration.visibility == KotlinDeclarationVisibility.PUBLIC
        }
        if (identity.kind == JdtJavaJvmIdentityKind.TYPE) return publicType()?.location?.range
        val callable = symbols.singleOrNull { symbol ->
            val declaration = compiler.declarations[symbol.id]
            symbol.kind in setOf(Symbol.Kind.FUNCTION, Symbol.Kind.CONSTRUCTOR) &&
                declaration?.visibility == KotlinDeclarationVisibility.PUBLIC && declaration.jvmOwner == identity.ownerBinaryName &&
                declaration.jvmName == identity.memberName && declaration.jvmDescriptor == identity.descriptor
        } ?: return null
        return if (callable.kind == Symbol.Kind.CONSTRUCTOR) publicType()?.location?.range else callable.location.range
    }
}
