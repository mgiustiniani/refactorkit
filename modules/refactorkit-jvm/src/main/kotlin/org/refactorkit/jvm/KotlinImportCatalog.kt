package org.refactorkit.jvm

import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import org.refactorkit.core.TextEdits
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaClassBindingSignatures
import org.refactorkit.java.JavaClassVisibility
import org.refactorkit.java.JavaMethodBindingSignatures
import org.refactorkit.java.JavaStaticFieldSignatures
import org.refactorkit.java.KotlinBinaryPropertyAccessorSignatures
import org.refactorkit.java.KotlinBinaryConstantSignatures
import org.refactorkit.java.JdtJavaJvmIdentity
import org.refactorkit.java.JdtJavaJvmIdentityKind
import org.refactorkit.java.JdtJavaSemanticEvidence
import org.refactorkit.java.JdtJavaSemanticSymbolKind
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import org.refactorkit.kotlin.KotlinDeclarationVisibility
import org.refactorkit.kotlin.KotlinCompilerDeclarationEvidence
import java.io.InputStream
import java.lang.module.ModuleDescriptor
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.zip.ZipFile

data class KotlinJavaImportQuery(val name: String, val kind: JdtJavaJvmIdentityKind)

data class KotlinPropertyImportQuery(val name: String, val writable: Boolean, val extension: Boolean)

internal enum class KotlinImportKind { FUNCTION, EXTENSION, PROPERTY, EXTENSION_PROPERTY }

internal data class KotlinImportQuery(
    val name: String,
    val kind: KotlinImportKind,
    val writable: Boolean = false,
)

internal data class KotlinImportCandidate(
    val qualifiedName: String,
    val kotlinSymbol: SymbolId? = null,
    val kotlinSourcePath: Path? = null,
    val verifiedConstructors: Set<String>? = null,
)

internal sealed interface KotlinImportCandidateResult {
    data class Unique(val candidate: KotlinImportCandidate) : KotlinImportCandidateResult
    data object Ambiguous : KotlinImportCandidateResult
    data object Unavailable : KotlinImportCandidateResult
}

/** Candidate inventory rooted in the same inputs used for the unresolved K2 diagnostic. */
internal object KotlinImportCatalog {
    private const val MAX_SOURCE_CHARACTERS = 16L * 1024 * 1024
    private const val MAX_ENTRIES = 500_000
    private const val MAX_NAME_OCCURRENCES = 128
    private const val MAX_CLASS_BYTES = 2 * 1024 * 1024
    const val NEUTRAL_TYPE = "kotlin.Any"
    private val qualifiedJvmType = Regex("[A-Za-z_][A-Za-z_0-9]*(?:\\.[A-Za-z_][A-Za-z_0-9]*)+")
    private val javaTypes = setOf(JdtJavaSemanticSymbolKind.CLASS, JdtJavaSemanticSymbolKind.INTERFACE,
        JdtJavaSemanticSymbolKind.ENUM, JdtJavaSemanticSymbolKind.RECORD, JdtJavaSemanticSymbolKind.ANNOTATION)
    private val kotlinTypes = setOf(Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.ENUM,
        Symbol.Kind.OBJECT, Symbol.Kind.ANNOTATION)

    fun find(
        project: ProjectSnapshot,
        path: Path,
        offset: Int,
        name: String,
        context: JavaBoundContext,
        scope: KotlinImportCompileScope,
        companionDraftPaths: Set<Path>,
        cancellation: SemanticCancellationToken,
        upstreamTypes: Map<String, Boolean> = emptyMap(),
        neutralCompile: () -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinImportCandidateResult {
        val testMainTypes = scope.testMainTypes
        val binaries = binaryMatches(context, scope.externalClasspath, name, cancellation,
            publicOnly = testMainTypes != null || upstreamTypes.isNotEmpty())
            ?: return KotlinImportCandidateResult.Unavailable
        val mainMatches = (testMainTypes.orEmpty() + upstreamTypes).filterKeys { it.substringAfterLast('.') == name }
        val binaryCount = binaries.matches + mainMatches.size
        if (binaryCount > 1) return KotlinImportCandidateResult.Ambiguous

        val java = scope.capturedJavaTypes?.filterKeys { it.substringAfterLast('.') == name }
            ?.map { (binary, public) -> KotlinImportCandidate(binary).takeIf { public } }
            ?: context.view.analysis?.analysis?.symbols.orEmpty().filter {
                it.path in scope.javaPaths && it.simpleName == name && it.ownerQualifiedName == null && it.kind in javaTypes
            }.map {
                it.takeIf { it.evidence == JdtJavaSemanticEvidence.JDT_BINDING && !it.recovered }?.jvmIdentity
                    ?.takeIf { it.kind == JdtJavaJvmIdentityKind.TYPE && qualifiedJvmType.matches(it.ownerBinaryName) }
                    ?.let { KotlinImportCandidate(it.ownerBinaryName) }
            }
        if (java.size + binaryCount > 1) return KotlinImportCandidateResult.Ambiguous

        val kotlin = when (val matches = kotlinMatches(project, scope, path, offset, name, cancellation, neutralCompile)) {
            is KotlinImportCandidateResult.Unique -> matches.candidate
            KotlinImportCandidateResult.Ambiguous -> return matches
            KotlinImportCandidateResult.Unavailable -> return matches
            null -> null
        }
        if (kotlin != null && (java.isNotEmpty() || binaryCount > 0)) return KotlinImportCandidateResult.Ambiguous
        val mainCandidate = mainMatches.entries.singleOrNull()?.takeIf { it.value }?.let { KotlinImportCandidate(it.key) }
        val candidate = kotlin?.takeIf {
            testMainTypes == null || it.kotlinSourcePath?.let(companionDraftPaths::contains) == true
        } ?: if (java.isNotEmpty()) {
            java.single()
        } else binaries.candidate ?: mainCandidate
        return candidate?.let(KotlinImportCandidateResult::Unique) ?: KotlinImportCandidateResult.Unavailable
    }

    private fun kotlinMatches(
        project: ProjectSnapshot,
        scope: KotlinImportCompileScope,
        path: Path,
        offset: Int,
        name: String,
        cancellation: SemanticCancellationToken,
        neutralCompile: () -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinImportCandidateResult? {
        // Text identifies positions that need evidence. A declaration or use at each
        // position must be accounted for by K2 before accepting another origin.
        val sameName = Regex("(?<![\\p{L}\\p{N}_\\$])" + name + "(?![\\p{L}\\p{N}_\\$])")
        val occurrences = linkedSetOf<Pair<Path, SourcePosition>>()
        var characters = 0L
        val selected = project.files.single { it.path == path }
        val selectedLine = TextEdits.positionForOffset(selected.content, offset).line
        for (file in project.files.filter { it.path in scope.kotlinPaths }) {
            characters += file.content.length
            if (characters > MAX_SOURCE_CHARACTERS || cancellation.isCancellationRequested()) return KotlinImportCandidateResult.Unavailable
            for (match in sameName.findAll(file.content)) {
                if (file.path == path && match.range.first == offset) continue
                val position = TextEdits.positionForOffset(file.content, match.range.first)
                val compilerPosition = if (file.path == path && position.line == selectedLine && match.range.first > offset) {
                    position.copy(character = position.character + NEUTRAL_TYPE.length - name.length)
                } else position
                occurrences += file.path to compilerPosition
                if (occurrences.size > MAX_NAME_OCCURRENCES) return KotlinImportCandidateResult.Unavailable
            }
        }
        if (occurrences.isEmpty()) return null
        val neutral = neutralCompile() ?: return KotlinImportCandidateResult.Unavailable
        val declarations = neutral.symbols?.symbols.orEmpty().filter {
            it.name == name && it.kind in kotlinTypes && (it.location.path to it.location.range.start) in occurrences
        }
        if (declarations.size > 1) return KotlinImportCandidateResult.Ambiguous
        val accounted = buildSet {
            declarations.forEach { add(it.location.path to it.location.range.start) }
            neutral.usages.forEach { add(it.location.path to it.location.range.start) }
            neutral.externalTypeUsages.forEach { add(it.location.path to it.location.range.start) }
        }
        if (!accounted.containsAll(occurrences)) return KotlinImportCandidateResult.Unavailable
        val declaration = declarations.singleOrNull() ?: return null
        val evidence = neutral.declarations[declaration.id] ?: return KotlinImportCandidateResult.Unavailable
        if (!evidence.isTopLevelDeclaration ||
            evidence.visibility !in setOf(KotlinDeclarationVisibility.PUBLIC, KotlinDeclarationVisibility.INTERNAL) ||
            !qualifiedJvmType.matches(evidence.jvmOwner)) return KotlinImportCandidateResult.Unavailable
        return KotlinImportCandidateResult.Unique(KotlinImportCandidate(evidence.jvmOwner, declaration.id, declaration.location.path))
    }

    private fun hasIsPrefix(name: String): Boolean =
        name.startsWith("is") && name.getOrNull(2)?.let { it !in 'a'..'z' } == true

    private fun propertyGetterName(name: String): String =
        if (hasIsPrefix(name)) name else "get" + name.replaceFirstChar(Char::uppercaseChar)

    private fun propertySetterName(name: String): String =
        "set" + if (hasIsPrefix(name)) name.drop(2) else name.replaceFirstChar(Char::uppercaseChar)

    fun constantField(declaration: KotlinCompilerDeclarationEvidence): JdtJavaJvmIdentity? {
        if (!declaration.isTopLevelConstant || declaration.jvmDescriptor.isEmpty() ||
            !qualifiedJvmType.matches(declaration.jvmOwner)
        ) return null
        return JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.FIELD, declaration.jvmOwner,
            declaration.jvmName, declaration.jvmDescriptor)
    }

    fun propertyGetter(
        name: String,
        declaration: KotlinCompilerDeclarationEvidence,
    ): JdtJavaJvmIdentity? {
        if (!qualifiedJvmType.matches(declaration.jvmOwner) || declaration.jvmDescriptor.isEmpty()) return null
        val descriptor = when {
            declaration.hasExtensionReceiver && declaration.isTopLevelDeclaration -> declaration.jvmDescriptor
            declaration.plainPropertyKind?.isTopLevel == true -> "()${declaration.jvmDescriptor}"
            else -> return null
        }
        return JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, declaration.jvmOwner, propertyGetterName(name), descriptor)
    }

    fun importableMembers(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        query: KotlinImportQuery,
        includeInternal: Boolean = false,
    ): Map<String, Set<JdtJavaJvmIdentity>> {
        fun visible(visibility: KotlinDeclarationVisibility) =
            visibility == KotlinDeclarationVisibility.PUBLIC ||
                includeInternal && visibility == KotlinDeclarationVisibility.INTERNAL

        val symbols = compiler.symbols?.symbols.orEmpty()
        if (query.kind in setOf(KotlinImportKind.PROPERTY, KotlinImportKind.EXTENSION_PROPERTY)) {
            val extension = query.kind == KotlinImportKind.EXTENSION_PROPERTY
            return symbols.asSequence().filter { it.kind == Symbol.Kind.PROPERTY && it.name == query.name }
                .mapNotNull { symbol ->
                    val declaration = compiler.declarations[symbol.id]?.takeIf { visible(it.visibility) }
                        ?: return@mapNotNull null
                    if (declaration.hasExtensionReceiver != extension ||
                        (query.writable && !extension && declaration.plainPropertyKind?.isMutable != true)
                    ) return@mapNotNull null
                    val binding = (if (declaration.isTopLevelConstant) constantField(declaration)
                        else propertyGetter(symbol.name, declaration)) ?: return@mapNotNull null
                    val pkg = binding.ownerBinaryName.substringBeforeLast('.')
                    "$pkg.${symbol.name}" to binding
                }.groupBy({ it.first }, { it.second }).mapValues { (_, identities) -> identities.toSet() }
        }
        val typesByOwner = symbols.filter {
            it.kind in setOf(Symbol.Kind.CLASS, Symbol.Kind.INTERFACE, Symbol.Kind.OBJECT, Symbol.Kind.ENUM, Symbol.Kind.ANNOTATION)
        }.mapNotNull { symbol ->
            val owner = compiler.declarations[symbol.id]?.jvmOwner ?: return@mapNotNull null
            (symbol.location.path to owner) to symbol
        }.groupBy({ it.first }, { it.second })

        fun objectQualifier(function: Symbol, binaryOwner: String): String? {
            val qualifier = binaryOwner.replace('$', '.')
            if (!qualifiedJvmType.matches(qualifier)) return null
            var child = function.location.range
            var owner = binaryOwner
            while (true) {
                val symbol = typesByOwner[function.location.path to owner]?.singleOrNull() ?: return null
                if (owner == binaryOwner && symbol.kind != Symbol.Kind.OBJECT) return null
                val declaration = compiler.declarations.getValue(symbol.id)
                val range = declaration.declarationRange ?: return null
                if (!visible(declaration.visibility) || child.start < range.start || child.end > range.end ||
                    owner.substringAfterLast('.').substringAfterLast('$') != symbol.name
                ) return null
                val parent = owner.substringBeforeLast('$', "")
                if (parent.isEmpty()) return qualifier.takeIf { declaration.isTopLevelDeclaration }
                child = range
                owner = parent
            }
        }

        return symbols.asSequence().filter { it.kind == Symbol.Kind.FUNCTION && it.name == query.name }
            .mapNotNull { symbol ->
                val declaration = compiler.declarations[symbol.id] ?: return@mapNotNull null
                if (declaration.hasExtensionReceiver != (query.kind == KotlinImportKind.EXTENSION) || declaration.jvmName != query.name ||
                    declaration.jvmDescriptor.isEmpty() || !visible(declaration.visibility)
                ) return@mapNotNull null

                val owner = declaration.jvmOwner
                val qualifier = if (declaration.isTopLevelFunction) {
                    owner.takeIf(qualifiedJvmType::matches)?.substringBeforeLast('.')
                } else objectQualifier(symbol, owner)
                if (qualifier == null) return@mapNotNull null
                "$qualifier.${query.name}" to
                    JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, owner, declaration.jvmName, declaration.jvmDescriptor)
            }
            .groupBy({ it.first }, { it.second }).mapValues { (_, identities) -> identities.toSet() }
    }

    fun mergeImportableMembers(
        catalogues: Iterable<Map<String, Set<JdtJavaJvmIdentity>>>,
    ): Map<String, Set<JdtJavaJvmIdentity>> = catalogues.flatMap { it.entries }
        .groupBy({ it.key }, { it.value }).mapValues { (_, bindings) -> bindings.flatten().toSet() }

    fun javaStaticMembers(
        archives: List<Path>,
        query: KotlinJavaImportQuery?,
        cancellation: SemanticCancellationToken,
    ): Map<String, Set<JdtJavaJvmIdentity>>? {
        if (query == null) return emptyMap()
        return runCatching {
            val inventory = StaticMemberInventory(query, cancellation, requireJavaSource = true)
            archives.forEach { inventory.archive(it, JarFile.baseVersion()) }
            inventory.bindings()
        }.getOrNull()
    }

    fun binaryStaticMembers(
        context: JavaBoundContext,
        classpath: List<Path>,
        query: KotlinJavaImportQuery?,
        cancellation: SemanticCancellationToken,
        kotlinProperty: KotlinImportQuery?,
    ): Map<String, Set<JdtJavaJvmIdentity>>? = runCatching {
        val release = sdkVersion(context)
        val inventory = StaticMemberInventory(query, cancellation, requireJavaSource = false, kotlinProperty = kotlinProperty)
        if (query != null) {
            val platform = context.view.sdk.map { it.platformHome }.distinct().single()
            scanJdkStaticMembers(platform, inventory)
        }
        val root = context.snapshot.workspace.root
        val archives = classpath.map { root.resolve(it).normalize() }.distinctBy { it.toRealPath() }
        check(archives.size <= 129)
        for (archive in archives) {
            check(Files.isRegularFile(archive, NOFOLLOW_LINKS) && archive.fileName.toString().endsWith(".jar", ignoreCase = true))
            inventory.archive(archive, release)
        }
        inventory.bindings()
    }.getOrNull()

    fun compiledExtensionProperties(
        archive: Path,
        query: KotlinImportQuery,
        cancellation: SemanticCancellationToken,
    ): Map<String, Set<JdtJavaJvmIdentity>>? = runCatching {
        val inventory = StaticMemberInventory(null, cancellation, requireJavaSource = false, kotlinProperty = query)
        inventory.archive(archive, JarFile.baseVersion())
        inventory.bindings()
    }.getOrNull()

    private fun scanJdkStaticMembers(platform: Path, inventory: StaticMemberInventory) {
        FileSystems.newFileSystem(URI.create("jrt:/"), mapOf("java.home" to platform.toString())).use { image ->
            Files.newDirectoryStream(image.getPath("/modules")).use { modules ->
                for (module in modules) {
                    val descriptor = Files.newInputStream(module.resolve("module-info.class")).use(ModuleDescriptor::read)
                    for (export in descriptor.exports().filterNot(ModuleDescriptor.Exports::isQualified)) {
                        val directory = module.resolve(export.source().replace('.', '/'))
                        if (!Files.isDirectory(directory)) continue
                        Files.newDirectoryStream(directory, "*.class").use { entries ->
                            for (entry in entries) {
                                inventory.inspect()
                                val owner = "${export.source()}.${entry.fileName.toString().removeSuffix(".class")}"
                                inventory.addClass(owner) { Files.newInputStream(entry) }
                            }
                        }
                    }
                }
            }
        }
    }

    private class StaticMemberInventory(
        private val query: KotlinJavaImportQuery?,
        private val cancellation: SemanticCancellationToken,
        private val requireJavaSource: Boolean,
        private val kotlinProperty: KotlinImportQuery? = null,
    ) {
        private val name = query?.name ?: checkNotNull(kotlinProperty).name
        private val extension = kotlinProperty?.kind == KotlinImportKind.EXTENSION_PROPERTY
        private val getter = kotlinProperty?.let { propertyGetterName(it.name) }
        private val setter = kotlinProperty?.takeIf { it.writable }?.let { propertySetterName(it.name) }
        private var inspected = 0
        private var bytesRead = 0L
        private val owners = hashSetOf<String>()
        private val competingOwners = hashSetOf<String>()
        private val candidates = linkedMapOf<String, Set<JdtJavaJvmIdentity>>()
        private val propertyCandidates = linkedMapOf<String, MutableSet<JdtJavaJvmIdentity>>()

        fun inspect() {
            check(++inspected <= MAX_ENTRIES && !cancellation.isCancellationRequested())
        }

        private fun readClass(open: () -> InputStream): ByteArray {
            val bytes = open().use { it.readNBytes(MAX_CLASS_BYTES + 1) }
            bytesRead += bytes.size
            check(bytes.size in 1..MAX_CLASS_BYTES && bytesRead <= 192L * 1024 * 1024)
            return bytes
        }

        private fun descriptors(bytes: ByteArray, owner: String): Set<String> {
            // The token check only avoids classfile parsing. The parser and K2 prove the binding.
            if (query == null || !String(bytes, Charsets.ISO_8859_1).contains(name)) return emptySet()
            if (query.kind == JdtJavaJvmIdentityKind.FIELD) {
                return requireNotNull(JavaStaticFieldSignatures.read(bytes, owner, name, requireJavaSource))
                    .mapTo(linkedSetOf()) { it.descriptor }
            }
            return requireNotNull(JavaMethodBindingSignatures.publicStaticDescriptors(bytes, owner, name, requireJavaSource))
        }

        fun addClass(
            owner: String,
            base: (() -> InputStream?)? = null,
            isArchive: Boolean = false,
            open: () -> InputStream,
        ) {
            if (!qualifiedJvmType.matches(owner)) return
            if (!owners.add(owner)) competingOwners.add(owner)
            val bytes = readClass(open)
            val selected = descriptors(bytes, owner)
            val baseBytes = base?.invoke()?.let { stream -> readClass { stream } }
            if (isArchive && getter != null && kotlinProperty != null) {
                fun accessors(image: ByteArray) =
                    if (String(image, Charsets.ISO_8859_1).contains(getter)) {
                        KotlinBinaryPropertyAccessorSignatures.read(image, owner, getter, setter, extension)
                    } else null
                val accessors = accessors(bytes)
                if (base != null) check(accessors == baseBytes?.let(::accessors))
                if (accessors?.isFacade == true && qualifiedJvmType.matches("${accessors.packageName}.Property")) {
                    val qualified = "${accessors.packageName}.${kotlinProperty.name}"
                    accessors.getters.mapTo(propertyCandidates.getOrPut(qualified, ::linkedSetOf)) {
                        JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.CALLABLE, owner, getter, it.descriptor)
                    }
                }
            }
            if (isArchive && !extension && kotlinProperty?.writable == false) {
                val constant = if (selected.isNotEmpty()) KotlinBinaryConstantSignatures.read(bytes, owner, name) else null
                if (base != null) check(constant == baseBytes?.let { KotlinBinaryConstantSignatures.read(it, owner, name) })
                if (constant != null && qualifiedJvmType.matches("${constant.packageName}.Property")) {
                    val qualified = "${constant.packageName}.$name"
                    propertyCandidates.getOrPut(qualified, ::linkedSetOf).add(
                        JdtJavaJvmIdentity(JdtJavaJvmIdentityKind.FIELD, owner, name, constant.field.descriptor),
                    )
                }
            }
            if (base != null) {
                val baseDescriptors = baseBytes?.let { descriptors(it, owner) }.orEmpty()
                // K2 can resolve against the base class even when the application JVM selects a versioned class.
                check(baseDescriptors == selected)
                if (selected.isNotEmpty()) {
                    val original = requireNotNull(baseBytes)
                    if (checkNotNull(query).kind == JdtJavaJvmIdentityKind.FIELD) {
                        val selectedFields = requireNotNull(JavaStaticFieldSignatures.read(bytes, owner, name, requireJavaSource))
                        val baseFields = requireNotNull(JavaStaticFieldSignatures.read(original, owner, name, requireJavaSource))
                        check(baseFields == selectedFields)
                    } else {
                        val selectedMethods = requireNotNull(JavaMethodBindingSignatures.read(bytes, owner, name))
                        val baseMethods = requireNotNull(JavaMethodBindingSignatures.read(original, owner, name))
                        check(baseMethods == selectedMethods)
                    }
                }
            }
            if (selected.isNotEmpty()) {
                candidates[owner] = selected.mapTo(linkedSetOf()) {
                    JdtJavaJvmIdentity(checkNotNull(query).kind, owner, name, it)
                }
            }
        }

        fun archive(path: Path, release: Runtime.Version) {
            visitArchiveClasses(path, release, ::inspect) { owner, base, open ->
                addClass(owner, base, isArchive = true, open = open)
            }
        }

        fun bindings(): Map<String, Set<JdtJavaJvmIdentity>> {
            check(candidates.keys.none(competingOwners::contains) && !cancellation.isCancellationRequested())
            check(propertyCandidates.values.flatten().none { it.ownerBinaryName in competingOwners })
            return mergeImportableMembers(listOf(candidates.mapKeys { (owner, _) -> "$owner.$name" }, propertyCandidates))
        }
    }

    private fun sdkVersion(context: JavaBoundContext): Runtime.Version =
        Runtime.Version.parse(context.view.sdk.map { it.platformRelease }.distinct().single().toString())

    private inline fun visitArchiveClasses(
        path: Path,
        release: Runtime.Version,
        inspect: () -> Unit,
        visit: (String, (() -> InputStream?)?, () -> InputStream) -> Unit,
    ) {
        JarFile(path.toFile(), false, ZipFile.OPEN_READ, release).use { jar ->
            check(jar.manifest?.mainAttributes?.getValue(Attributes.Name.CLASS_PATH).isNullOrBlank())
            val entries = hashSetOf<String>()
            for (entry in jar.entries().asSequence()) {
                inspect()
                if (!entry.isDirectory && entry.name.endsWith(".class")) check(entries.add(entry.name))
            }
            // ZipFile addresses the physical base entry without multi-release indirection.
            ZipFile(path.toFile()).use { baseJar ->
                jar.versionedStream().use { stream ->
                    for (entry in stream.iterator()) {
                        if (entry.isDirectory || !entry.name.endsWith(".class")) continue
                        val owner = entry.name.removeSuffix(".class").replace('/', '.')
                        if (!qualifiedJvmType.matches(owner)) continue
                        val base = if (entry.realName != entry.name) {
                            { baseJar.getEntry(entry.name)?.let(baseJar::getInputStream) }
                        } else null
                        visit(owner, base) { jar.getInputStream(entry) }
                    }
                }
            }
        }
    }

    private fun multiReleaseTypeCandidate(
        owner: String,
        base: () -> InputStream?,
        open: () -> InputStream,
    ): KotlinImportCandidate? {
        fun InputStream.readClass() = use { stream ->
            stream.readNBytes(MAX_CLASS_BYTES + 1).also { check(it.size in 1..MAX_CLASS_BYTES) }
        }
        val baseBytes = base()?.readClass() ?: return null
        val selectedBytes = open().readClass()
        val baseType = requireNotNull(JavaClassBindingSignatures.read(baseBytes, owner))
        if (baseType != JavaClassBindingSignatures.read(selectedBytes, owner) ||
            !java.lang.reflect.Modifier.isPublic(baseType.accessFlags)
        ) return null
        val baseConstructors = requireNotNull(JavaMethodBindingSignatures.read(baseBytes, owner, "<init>"))
        val selectedConstructors = requireNotNull(JavaMethodBindingSignatures.read(selectedBytes, owner, "<init>"))
        val verifiedConstructors = if (baseConstructors == selectedConstructors) {
            baseConstructors.filter { java.lang.reflect.Modifier.isPublic(it.modifiers) }.map { it.descriptor }.toSet()
        } else emptySet()
        return KotlinImportCandidate(owner, verifiedConstructors = verifiedConstructors)
    }

    fun topLevelClassVisibility(archives: List<Path>, cancellation: SemanticCancellationToken): Map<String, Boolean>? = runCatching {
        buildMap {
            for (archive in archives) {
                JarFile(archive.toFile(), false).use { jar ->
                    for (entry in jar.entries().asSequence()) {
                        check(!cancellation.isCancellationRequested())
                        val binary = entry.name.takeIf { it.endsWith(".class") }
                            ?.removeSuffix(".class")?.replace('/', '.')?.takeIf(qualifiedJvmType::matches) ?: continue
                        val visible = jar.getInputStream(entry).use { publicClass(it, binary) }
                        check(put(binary, visible) == null)
                    }
                }
            }
        }
    }.getOrNull()

    private fun publicClass(input: InputStream, binaryName: String): Boolean {
        val bytes = input.readNBytes(MAX_CLASS_BYTES + 1)
        check(bytes.size in 1..MAX_CLASS_BYTES)
        return requireNotNull(JavaClassVisibility.isPublic(bytes, binaryName))
    }

    private data class BinaryMatches(val matches: Int, val candidate: KotlinImportCandidate?)

    private fun binaryMatches(
        context: JavaBoundContext,
        dependencies: List<Path>,
        name: String,
        cancellation: SemanticCancellationToken,
        publicOnly: Boolean,
    ): BinaryMatches? = runCatching {
        val platform = context.view.sdk.map { it.platformHome }.distinct().single()
        val classFile = "$name.class"
        var matches = 0
        var candidate: KotlinImportCandidate? = null
        var inspected = 0
        fun checkBudget() {
            check(++inspected <= MAX_ENTRIES && !cancellation.isCancellationRequested())
        }
        FileSystems.newFileSystem(URI.create("jrt:/"), mapOf("java.home" to platform.toString())).use { image ->
            val modules = image.getPath("/modules")
            Files.walk(modules).use { entries ->
                val iterator = entries.iterator()
                while (iterator.hasNext() && matches < 2) {
                    val entry = iterator.next()
                    checkBudget()
                    val relative = modules.relativize(entry)
                    if (relative.nameCount < 3 || entry.fileName?.toString() != classFile) continue
                    val module = relative.getName(0).toString()
                    val binary = relative.subpath(1, relative.nameCount).joinToString(".").removeSuffix(".class")
                    if (!qualifiedJvmType.matches(binary)) continue
                    val descriptor = Files.newInputStream(modules.resolve("$module/module-info.class")).use(ModuleDescriptor::read)
                    if (descriptor.exports().any { !it.isQualified && it.source() == binary.substringBeforeLast('.') } &&
                        (!publicOnly || Files.newInputStream(entry).use { publicClass(it, binary) })
                    ) {
                        matches++
                        candidate = KotlinImportCandidate(binary)
                    }
                }
            }
        }
        if (matches > 1) return@runCatching BinaryMatches(matches, null)

        val root = context.snapshot.workspace.root.toAbsolutePath().normalize()
        val archives = dependencies.map { root.resolve(it).normalize() }.distinctBy { it.toRealPath() }
        check(archives.size <= 129)
        val release = sdkVersion(context)
        for (archive in archives) {
            check(!archive.startsWith(root) && Files.isRegularFile(archive, NOFOLLOW_LINKS) &&
                archive.fileName.toString().endsWith(".jar", ignoreCase = true))
            visitArchiveClasses(archive, release, ::checkBudget) { owner, base, open ->
                if (owner.substringAfterLast('.') != name) return@visitArchiveClasses
                if (++matches > 1) return@runCatching BinaryMatches(matches, null)
                candidate = if (base != null) multiReleaseTypeCandidate(owner, base, open)
                    else KotlinImportCandidate(owner).takeIf { !publicOnly || open().use { publicClass(it, owner) } }
            }
        }
        BinaryMatches(matches, candidate)
    }.getOrNull()
}
