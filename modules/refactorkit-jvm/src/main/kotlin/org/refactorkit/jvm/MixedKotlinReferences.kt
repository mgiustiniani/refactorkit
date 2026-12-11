package org.refactorkit.jvm

import org.refactorkit.core.BuildModelStatus
import org.refactorkit.core.DependencyScope
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdits
import org.refactorkit.core.owningBuildSourceRoots
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaContextClasspathEntry
import org.refactorkit.java.JavaEffectiveProjectContextProvider
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.kotlin.KotlinPlainPropertyKind
import org.refactorkit.kotlin.KotlinCompilerPropertyAccess
import org.refactorkit.kotlin.KotlinSemanticToolchain
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.jar.JarFile
import java.util.zip.ZipFile

data class KotlinReferenceBinaries(
    val providerId: String,
    val moduleId: String,
    val outputDirectories: Set<Path>,
    val mainArtifact: Path?,
    val classes: Map<String, String>,
)

data class MixedKotlinReferenceResult(
    val declaration: SourceLocation,
    val uses: List<SourceLocation>,
    val sameModuleKotlinTestsAnalyzed: Boolean,
    val downstreamMainScope: KotlinDownstreamMainReferenceScope? = null,
    val property: KotlinSavedUpstreamProperty? = null,
    val propertyAccesses: Map<SourceLocation, KotlinSavedPropertyAccess> = emptyMap(),
    val refusal: KotlinUpstreamDefinition.Refused? = null,
    val objectAliasPropertyAccesses: Map<SourceLocation, KotlinCompilerPropertyAccess>? = null,
    val downstreamMainScopes: List<KotlinDownstreamReferenceGraphScope> = emptyList(),
    val testMainDeclarationAnalyzed: Boolean = false,
    val typeAliasReferences: Boolean = false,
    val downstreamFunctionIdentity: JdtJavaJvmIdentity? = null,
    val sourceNames: Map<SourceLocation, String> = emptyMap(),
)

/** Reuse only compiler-resolved locations and require binary origin before adding a Java consumer. */
object MixedKotlinReferences {
    private const val MAX_CLASSES = 512
    private const val MAX_CLASS_BYTES = 2 * 1024 * 1024
    private const val MAX_OUTPUT_BYTES = 32 * 1024 * 1024L
    private const val MAX_CLASSPATH = 128
    private const val MAX_JAR_ENTRIES = 50_000
    private val JVM_BINARY_NAME = Regex("[A-Za-z_$][A-Za-z_0-9$]*(\\.[A-Za-z_$][A-Za-z_0-9$]*)*")

    fun findFromDownstreamKotlinCall(
        context: JavaBoundContext,
        cursor: SourceLocation,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeAliases: Boolean,
        includeCallableReferences: Boolean = false,
        includeJavaMethodReferences: Boolean = false,
    ): Pair<MixedKotlinReadResult.Available, MixedKotlinReferenceResult>? {
        if (MixedKotlinReadService.isOwnedTestSource(context.snapshot, cursor.path)) return null
        val proof = KotlinDownstreamPublicTypeRename.graphFunctionReferencesFromCall(
            context, context.snapshot, cursor, toolchain, cancellation, includeAliases = includeAliases,
            includeCallableReferences = includeCallableReferences,
            includeJavaMethodReferences = includeJavaMethodReferences,
        ) ?: return null
        val compiler = proof.callerCompiler ?: return null
        return MixedKotlinReadResult.Available(compiler, emptySet(), null, MixedKotlinJavaEvidence.NO_JAVA_SOURCES) to
            MixedKotlinReferenceResult(
                proof.declaration, proof.uses.toList(), sameModuleKotlinTestsAnalyzed = false,
                downstreamMainScopes = proof.scopes, downstreamFunctionIdentity = proof.identity,
                sourceNames = proof.sourceNames,
            )
    }

    fun fingerprints(output: Path): Map<String, String> = runCatching {
        var total = 0L
        Files.walk(output).use { paths ->
            val files = paths.filter { it.fileName.toString().endsWith(".class") }.limit(MAX_CLASSES + 1L).toList()
            require(files.size <= MAX_CLASSES)
            files.associate { file ->
                require(Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath() == file)
                val size = Files.size(file)
                total += size
                require(size in 1..MAX_CLASS_BYTES.toLong() && total <= MAX_OUTPUT_BYTES)
                ProtocolPath.serialize(output.relativize(file)) to Files.newInputStream(file, NOFOLLOW_LINKS).use(::hashClass)
            }
        }
    }.getOrDefault(emptyMap())

    fun find(
        context: JavaBoundContext,
        cursor: SourceLocation,
        evidence: MixedKotlinReadResult.Available,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        toolchain: KotlinSemanticToolchain,
        cancellation: SemanticCancellationToken,
        includeAliases: Boolean = false,
        includeCallableReferences: Boolean = false,
        includeJavaMethodReferences: Boolean = false,
    ): MixedKotlinReferenceResult? {
        if (compiler.symbolFailure != null || compiler.diagnostics.any { it.severity == Diagnostic.Severity.ERROR }) return null
        compiler.typeAliasDefinition?.let { alias ->
            val uses = alias.references ?: return null
            val paths = (listOf(cursor.path, alias.location.path) + uses.map { it.path }).toSet()
            if (MixedKotlinReadService.draftScopeRefusal(context.snapshot, cursor.path, paths) != null) return null
            return MixedKotlinReferenceResult(alias.location, uses, false, typeAliasReferences = true)
        }
        fun contains(location: SourceLocation) = location.path == cursor.path &&
            cursor.range.start >= location.range.start && cursor.range.start < location.range.end
        val selectedUses = compiler.usages.filter { contains(it.location) }.map { it.targetId }.toSet()
        val target = compiler.symbols?.symbols.orEmpty().singleOrNull { it.id in selectedUses || contains(it.location) }
            ?: return evidence.testMainReferences
        val targetUses = compiler.usages.filter {
            it.targetId == target.id && it.propertyAccess != KotlinCompilerPropertyAccess.IMPORT
        }
        val kotlinUses = targetUses.map { it.location }
        if (target.kind == Symbol.Kind.PROPERTY && targetUses.any { it.objectMemberAlias } &&
            compiler.declarations[target.id]?.plainPropertyKind == KotlinPlainPropertyKind.MUTABLE_MEMBER
        ) {
            val accesses = buildMap {
                for (use in targetUses) {
                    when (val access = use.propertyAccess) {
                        KotlinCompilerPropertyAccess.READ, KotlinCompilerPropertyAccess.WRITE,
                        KotlinCompilerPropertyAccess.READ_WRITE -> put(use.location, access)
                        else -> Unit
                    }
                }
            }
            return MixedKotlinReferenceResult(target.location, kotlinUses.distinct(),
                sameModuleKotlinTestsAnalyzed = false, objectAliasPropertyAccesses = accesses)
        }
        if (evidence.testMainClasses != null) {
            val declaration = compiler.declarations[target.id]
            val property = target.kind == Symbol.Kind.PROPERTY &&
                (declaration?.isDelegatedProperty == true || declaration?.plainPropertyKind != null)
            if (target.kind != Symbol.Kind.FUNCTION && !property) return null
            return MixedKotlinReferenceResult(target.location, kotlinUses.distinct(), sameModuleKotlinTestsAnalyzed = false)
        }
        if (target.kind == Symbol.Kind.PROPERTY && contains(target.location)) {
            when (val property = KotlinDownstreamPublicTypeRename.propertyNavigation(
                context, cursor, KotlinDownstreamPublicTypeRename.PropertySelection.DECLARATION, toolchain, cancellation,
            )) {
                is KotlinDownstreamPublicTypeRename.PropertyNavigation.Ready -> return MixedKotlinReferenceResult(
                    property.property.location, property.uses.keys.toList(), false, property.property.scope,
                    property.property, property.uses,
                )
                is KotlinDownstreamPublicTypeRename.PropertyNavigation.Refused -> return MixedKotlinReferenceResult(
                    target.location, emptyList(), false, refusal = property.failure,
                )
                null -> Unit
            }
        }
        val javaUses = javaConsumers(context, target, compiler, evidence.kotlinBinaries, cancellation)
        val tests = testConsumers(target, compiler, evidence.testReferenceEvidence)
        val declaration = compiler.declarations[target.id]
        if (target.kind == Symbol.Kind.FUNCTION && contains(target.location) && declaration != null &&
            declaration.isTopLevelFunction && declaration.visibility == KotlinDeclarationVisibility.PUBLIC &&
            !declaration.hasExtensionReceiver && !declaration.isSuspendFunction && !declaration.hasJvmNameEffect &&
            declaration.jvmOwner.isNotEmpty() && declaration.jvmName == target.name && declaration.jvmDescriptor.startsWith('(')
        ) {
            val identity = JdtJavaJvmIdentity(
                JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner, declaration.jvmName, declaration.jvmDescriptor,
            )
            val function = KotlinDownstreamPublicTypeRename.graphFunctionReferences(
                context, target.location.path, identity, toolchain, cancellation, includeAliases, includeCallableReferences, includeJavaMethodReferences,
            )?.takeIf { it.declaration == target.location }
            if (function != null) {
                val sources = context.snapshot.files.associate { it.path to it.content }
                val planner = KotlinJavaPublicTypeRenamePlanner(KotlinLanguageAdapter())
                val local = (kotlinUses + javaUses + tests.orEmpty()).filter {
                    val source = sources[it.path] ?: return@filter false
                    planner.directFunctionCall(source, it, identity.memberName)
                }
                return MixedKotlinReferenceResult(target.location, (local + function.uses).distinct(), tests != null,
                    downstreamMainScopes = function.scopes, downstreamFunctionIdentity = identity,
                    sourceNames = function.sourceNames)
            }
        }
        val typeIdentity = declaration?.takeIf {
            target.kind == Symbol.Kind.CLASS && contains(target.location) && it.isTopLevelDeclaration &&
                it.visibility == KotlinDeclarationVisibility.PUBLIC && it.jvmIdentity == it.jvmOwner
        }?.let { declaration ->
            val owner = declaration.jvmOwner
            JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, owner, "", "L${owner.replace('.', '/')};")
        }
        val graph = typeIdentity?.let {
            KotlinDownstreamPublicTypeRename.graphTypeReferences(context, target.location.path, it, toolchain, cancellation)
                ?.takeIf { proof -> proof.declaration == target.location }
        }
        val downstream = if (graph == null) typeIdentity?.let {
            KotlinDownstreamPublicTypeRename.prove(context, context.snapshot, target.location.path, it, toolchain, cancellation)
                ?.takeIf { proof -> proof.bindings.declaration == target.location }
        } else null
        val dependentUses = graph?.uses ?: downstream?.bindings?.locations.orEmpty()
        return MixedKotlinReferenceResult(
            target.location,
            (kotlinUses + javaUses + tests.orEmpty() + dependentUses.filterNot { it == target.location }).distinct(),
            tests != null,
            downstream?.scope,
            downstreamMainScopes = graph?.scopes.orEmpty(),
        )
    }

    internal fun fromOwnedTest(
        declaration: SourceLocation,
        production: KotlinCompilerDiagnosticsResult.Available,
        tests: KotlinTestReferenceEvidence,
    ): MixedKotlinReferenceResult? {
        val symbols = production.symbols?.symbols ?: return null
        val target = symbols.singleOrNull { it.location == declaration && it.kind != Symbol.Kind.CONSTRUCTOR }
            ?: return null
        val binding = production.declarations[target.id] ?: return null
        val testUses = testConsumers(target, production, tests) ?: return null
        val ids = if (target.kind == Symbol.Kind.CLASS) {
            symbols.filter { symbol ->
                symbol.kind == Symbol.Kind.CONSTRUCTOR &&
                    production.declarations[symbol.id]?.jvmOwner == binding.jvmOwner
            }.mapTo(mutableSetOf(target.id)) { it.id }
        } else setOf(target.id)
        val mainUses = production.usages.filter {
            it.targetId in ids && it.propertyAccess != KotlinCompilerPropertyAccess.IMPORT
        }.map { it.location }
        val callableReferences = production.callableReferences.orEmpty().filter {
            it.targetId in ids
        }.map { it.location }
        return MixedKotlinReferenceResult(declaration, (mainUses + callableReferences + testUses).distinct(),
            sameModuleKotlinTestsAnalyzed = true, testMainDeclarationAnalyzed = true)
    }

    private fun testConsumers(
        target: Symbol,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        evidence: KotlinTestReferenceEvidence?,
    ): List<SourceLocation>? {
        evidence ?: return null
        val declaration = compiler.declarations[target.id] ?: return null
        if (declaration.jvmOwner !in evidence.mainKotlinClasses) return null
        val internalFriend = declaration.visibility == KotlinDeclarationVisibility.INTERNAL && evidence.usesMainFriend
        if (!internalFriend && declaration.visibility != KotlinDeclarationVisibility.PUBLIC) return null
        val owner = declaration.jvmOwner
        fun calls(name: String, descriptor: String) = evidence.calls.filter {
            it.jvmOwner == owner && it.callableName == name && it.jvmDescriptor == descriptor
        }.map { it.location }
        return when (target.kind) {
            Symbol.Kind.FUNCTION -> if (declaration.jvmName.isNotEmpty() && declaration.jvmDescriptor.isNotEmpty()) {
                calls(declaration.jvmName, declaration.jvmDescriptor)
            } else null
            Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.OBJECT ->
                if (internalFriend && declaration.jvmIdentity == owner && !declaration.isValueClass) {
                    val types = evidence.types.filter { it.jvmBinaryName == owner }.map { it.location }
                    val constructors = evidence.calls.filter { it.jvmOwner == owner && it.callableName == "<init>" }
                        .map { it.location }
                    (types + constructors).distinct()
                } else null
            Symbol.Kind.PROPERTY -> if (internalFriend && declaration.plainPropertyKind == KotlinPlainPropertyKind.TOP_LEVEL) {
                calls(KotlinTestSourceReads.topLevelGetterName(target.name), "()${declaration.jvmDescriptor}")
            } else null
            else -> null
        }
    }

    private fun javaConsumers(
        context: JavaBoundContext,
        target: Symbol,
        compiler: KotlinCompilerDiagnosticsResult.Available,
        binaries: KotlinReferenceBinaries?,
        cancellation: SemanticCancellationToken,
    ): List<SourceLocation> {
        if (binaries == null) return emptyList()
        val declaration = compiler.declarations[target.id] ?: return emptyList()
        if (!JVM_BINARY_NAME.matches(declaration.jvmOwner)) return emptyList()
        val classEntry = declaration.jvmOwner.replace('.', '/') + ".class"
        val expected = binaries.classes[classEntry] ?: return emptyList()
        val identity = when (target.kind) {
            Symbol.Kind.FUNCTION, Symbol.Kind.CONSTRUCTOR -> {
                if (declaration.jvmName.isEmpty() || declaration.jvmDescriptor.isEmpty()) return emptyList()
                JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner, declaration.jvmName, declaration.jvmDescriptor)
            }
            Symbol.Kind.CLASS, Symbol.Kind.OBJECT, Symbol.Kind.INTERFACE, Symbol.Kind.ENUM, Symbol.Kind.ANNOTATION ->
                JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.TYPE, declaration.jvmOwner, "", "L${classEntry.removeSuffix(".class")};")
            else -> return emptyList()
        }
        val snapshot = context.snapshot
        val sources = snapshot.files.filter { it.languageId == "java" }.associateBy { it.path }
        val qualified = mutableMapOf<String, Boolean>()
        return buildList {
            for (use in context.view.analysis?.analysis?.bindingUses.orEmpty()) {
                if (cancellation.isCancellationRequested()) return emptyList()
                if (use.jvmIdentity != identity || !use.isKotlinBinaryOwner || use.isImport || use.recovered ||
                    use.evidence != JdtJavaSemanticEvidence.JDT_BINDING
                ) continue
                val source = sources[use.path] ?: continue
                val owner = snapshot.owningBuildSourceRoots(use.path).singleOrNull {
                    it.providerId == binaries.providerId && it.modelStatus == BuildModelStatus.AVAILABLE &&
                        it.sourceSet.kind == SourceSetKind.MAIN && !it.generated
                } ?: continue
                val key = JavaEffectiveProjectContextProvider.key(owner.providerId, owner.module.id, owner.sourceSet.id)
                if (!qualified.getOrPut(key) {
                        val environment = context.view.environments[key]
                        environment != null && sameClass(context, environment.compileClasspath, owner.module.id, binaries, classEntry, expected)
                    }
                ) continue
                val exact = runCatching {
                    val start = TextEdits.offsetOf(source.content, use.sourceRange.start)
                    val end = TextEdits.offsetOf(source.content, use.sourceRange.end)
                    source.content.substring(start, end) == use.simpleName
                }.getOrDefault(false)
                if (exact) add(SourceLocation(use.path, use.sourceRange))
            }
        }
    }

    private fun sameClass(
        context: JavaBoundContext,
        entries: List<JavaContextClasspathEntry>,
        observerModule: String,
        binaries: KotlinReferenceBinaries,
        classEntry: String,
        expected: String,
    ): Boolean = runCatching {
        val workspace = context.snapshot.workspace.root
        val classpath = entries.distinctBy { workspace.resolve(it.path).normalize() }
        if (classpath.size > MAX_CLASSPATH) return false
        val candidates = classpath.mapNotNull { entry ->
            val root = workspace.resolve(entry.path).normalize()
            val hash = classHash(root, classEntry) ?: return@mapNotNull null
            entry to hash
        }
        val (entry, hash) = candidates.singleOrNull() ?: return false
        val root = workspace.resolve(entry.path).normalize()
        entry.moduleId == binaries.moduleId &&
            (observerModule == binaries.moduleId || entry.dependencyScope == DependencyScope.COMPILE) &&
            (root in binaries.outputDirectories || root == binaries.mainArtifact) && hash == expected
    }.getOrDefault(false)

    internal fun classHash(root: Path, name: String): String? {
        if (!Files.exists(root, NOFOLLOW_LINKS)) return null
        require(!Files.isSymbolicLink(root))
        if (Files.isDirectory(root, NOFOLLOW_LINKS)) {
            val file = root.resolve(name)
            if (!Files.exists(file, NOFOLLOW_LINKS)) return null
            require(Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath() == file)
            return Files.newInputStream(file, NOFOLLOW_LINKS).use(::hashClass)
        }
        require(Files.isRegularFile(root, NOFOLLOW_LINKS) && root.fileName.toString().endsWith(".jar", ignoreCase = true))
        return JarFile(root.toFile(), false, ZipFile.OPEN_READ, Runtime.Version.parse("21")).use { jar ->
            val entry = jar.getJarEntry(name) ?: return null
            require(root.toRealPath() == root && !jar.isMultiRelease && jar.size() <= MAX_JAR_ENTRIES)
            require(jar.entries().asSequence().count { it.name == name } == 1)
            jar.getInputStream(entry).use(::hashClass)
        }
    }

    private fun hashClass(input: InputStream): String {
        val bytes = input.readNBytes(MAX_CLASS_BYTES + 1)
        require(bytes.isNotEmpty() && bytes.size <= MAX_CLASS_BYTES)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
