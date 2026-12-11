package org.refactorkit.java

import org.eclipse.jdt.core.ToolFactory
import org.eclipse.jdt.core.JavaCore
import org.eclipse.jdt.core.dom.AST
import org.eclipse.jdt.core.dom.ASTParser
import org.eclipse.jdt.core.dom.AbstractTypeDeclaration
import org.eclipse.jdt.core.dom.CompilationUnit
import org.eclipse.jdt.core.util.IClassFileReader
import org.eclipse.jdt.core.util.IRuntimeVisibleAnnotationsAttribute
import org.eclipse.jdt.core.util.IMethodInfo
import org.eclipse.jdt.core.util.IAnnotationComponentValue
import org.eclipse.jdt.core.util.ISignatureAttribute
import org.refactorkit.core.BuildSourceRootOwnership
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.owningBuildSourceRoots
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

data class JavaDependencySourceRequest(
    val context: JavaProjectContextRequest,
    val path: Path,
    val position: SourcePosition,
    val expectedAssociationHash: String? = null,
    val editorOverlayHash: String? = null,
) {
    init {
        require(context.sdkHome != null && context.expectedContextHash != null) { "Explicit SDK and context hash are required" }
        require(!path.isAbsolute && path.toString().isNotBlank() && !path.normalize().startsWith("..")) { "Saved source path must be workspace relative" }
        require(expectedAssociationHash == null || expectedAssociationHash.matches(Regex("[a-f0-9]{64}"))) { "Association hash must be SHA-256" }
        require(editorOverlayHash == null || editorOverlayHash.matches(Regex("[a-f0-9]{64}"))) { "Editor overlay hash must be SHA-256" }
    }
}

data class JavaDependencySourceAssociation(
    val associationHash: String,
    val resourceUri: String,
    val providerId: String,
    val moduleId: String,
    val sourceSetId: String,
    val binaryPath: Path,
    val binarySha256: String,
    val sourceArchivePath: Path,
    val sourceArchiveSha256: String,
    val sourceEntry: String,
    val sourceSha256: String,
    val identity: JdtJavaJvmIdentity,
    val provenanceKind: String,
    val componentId: String,
    val sourceFile: String,
)

sealed interface JavaDependencySourceResult {
    data class Available(val association: JavaDependencySourceAssociation, val content: String?) : JavaDependencySourceResult
    data class Unavailable(val code: String, val message: String) : JavaDependencySourceResult
    data class Ambiguous(val code: String, val message: String, val candidates: List<Path>) : JavaDependencySourceResult
    data class Refused(val code: String, val message: String) : JavaDependencySourceResult
}

/** Provider-owned, read-only navigation. No dependency resolution, extraction or source writes. */
class JavaDependencySources {
    fun read(request: JavaDependencySourceRequest, scan: () -> ProjectSnapshot,
             cancellation: SemanticCancellationToken): JavaBoundReadResult<JavaDependencySourceResult> =
        JavaBoundContext.read(request.context, scan, cancellation) { context ->
            readInContext(context, request, cancellation)
        }

    internal fun readInContext(context: JavaBoundContext, request: JavaDependencySourceRequest,
                               cancellation: SemanticCancellationToken): JavaDependencySourceResult = try {
        lookup(context, request, cancellation)
    } catch (failure: SourceFailure) {
        JavaDependencySourceResult.Refused(failure.code, failure.message.orEmpty())
    } catch (_: Exception) {
        JavaDependencySourceResult.Refused("java.sources.readUnavailable", "Dependency archive could not be read safely")
    }

    fun binaryDeclaresIdentity(association: JavaDependencySourceAssociation, sourceModifiers: Int? = null): Boolean {
        val bytes = archiveBytes(association.binaryPath)
        if (hash(bytes) != association.binarySha256) return false
        val identity = association.identity
        val classBytes = zipEntry(bytes, identity.ownerBinaryName.replace('.', '/') + ".class", 2 * 1024 * 1024, true) ?: return false
        val reader = ToolFactory.createDefaultClassFileReader(ByteArrayInputStream(classBytes), IClassFileReader.ALL_BUT_METHOD_BODIES) ?: return false
        if (String(reader.className) != identity.ownerBinaryName.replace('.', '/')) return false
        fun modifiersMatch(binaryModifiers: Int): Boolean {
            val mask = when (identity.kind) {
                JdtJavaJvmIdentityKind.TYPE -> 0x6200
                JdtJavaJvmIdentityKind.CALLABLE -> 0x000f
                JdtJavaJvmIdentityKind.FIELD -> 0x00df
            }
            return sourceModifiers == null || binaryModifiers and mask == sourceModifiers and mask
        }
        return when (identity.kind) {
            JdtJavaJvmIdentityKind.TYPE -> modifiersMatch(reader.accessFlags)
            JdtJavaJvmIdentityKind.CALLABLE -> reader.methodInfos.any { String(it.name) == identity.memberName && String(it.descriptor) == identity.descriptor && modifiersMatch(it.accessFlags) }
            JdtJavaJvmIdentityKind.FIELD -> reader.fieldInfos.any { String(it.name) == identity.memberName && String(it.descriptor) == identity.descriptor && modifiersMatch(it.accessFlags) }
        }
    }

    private fun lookup(context: JavaBoundContext, request: JavaDependencySourceRequest,
                       cancellation: SemanticCancellationToken): JavaDependencySourceResult {
        fun unavailable(code: String, message: String): JavaDependencySourceResult =
            if (request.expectedAssociationHash == null) JavaDependencySourceResult.Unavailable(code, message)
            else JavaDependencySourceResult.Refused("java.sources.associationStale", "Source association is no longer available; repeat lookup")
        val snapshot = context.snapshot
        val path = request.path.normalize()
        val file = snapshot.files.singleOrNull { it.path.normalize() == path && it.languageId == "java" }
            ?: return unavailable("java.sources.savedSourceRequired", "Lookup requires a saved Java source in this snapshot")
        val lines = file.content.split('\n')
        if (request.position.line !in lines.indices || request.position.character >= lines[request.position.line].length)
            return unavailable("java.sources.bindingUnavailable", "Cursor is outside a saved Java token")
        val owners = snapshot.owningJavaBuildSourceRoots(path)
        if (owners.size != 1) return JavaDependencySourceResult.Refused("java.sources.ownerAmbiguous", "Saved source has no unique provider/source-set owner")
        val owner = owners.single()
        val analysis = requireNotNull(context.view.analysis).analysis
        val identities = analysis.bindingUses.filter { use -> use.path.normalize() == path && !use.recovered &&
            use.sourceRange?.let { request.position >= it.start && request.position < it.end } == true }
            .mapNotNull { it.jvmIdentity }.distinct()
        // JDT emits the constructor call binding and its type token at the same cursor.
        // Prefer the actual resolved constructor only when the type identifies that same owner.
        val constructors = identities.filter { it.kind == JdtJavaJvmIdentityKind.CALLABLE && it.memberName == "<init>" }
        val bindings = if (constructors.size == 1 && identities.all { it == constructors.single() ||
            (it.kind == JdtJavaJvmIdentityKind.TYPE && it.ownerBinaryName == constructors.single().ownerBinaryName) }) constructors else identities
        if (bindings.size != 1) return unavailable("java.sources.bindingUnavailable", "Cursor has no unique resolved JVM identity")
        val identity = bindings.single()
        val environment = context.view.environments[JavaEffectiveProjectContextProvider.key(owner.providerId, owner.module.id, owner.sourceSet.id)]
            ?: return unavailable("java.sources.environmentUnavailable", "Source-set compile environment is unavailable")
        return readArchive(context, owner, owner.sourceSet.id, environment.compileClasspath.map { it.path }, identity,
            request.expectedAssociationHash, request.editorOverlayHash, cancellation, kotlin = false)
    }

    /** Selects an attached archive for a Kotlin JVM binding already attested by the caller. */
    fun readKotlinAttachment(
        context: JavaBoundContext,
        owner: BuildSourceRootOwnership,
        attachmentSourceSet: String,
        classpath: List<Path>,
        identity: JdtJavaJvmIdentity,
        expectedAssociationHash: String?,
        overlayHash: String?,
        cancellation: SemanticCancellationToken,
        includeJava: Boolean,
    ): JavaDependencySourceResult = try {
        readArchive(context, owner, attachmentSourceSet, classpath, identity,
            expectedAssociationHash, overlayHash, cancellation, kotlin = if (includeJava) null else true)
    } catch (failure: SourceFailure) {
        JavaDependencySourceResult.Refused(failure.code, failure.message.orEmpty())
    } catch (_: Exception) {
        JavaDependencySourceResult.Refused("java.sources.readUnavailable", "Dependency archive could not be read safely")
    }

    private fun readArchive(
        context: JavaBoundContext,
        owner: BuildSourceRootOwnership,
        attachmentSourceSet: String,
        classpath: List<Path>,
        identity: JdtJavaJvmIdentity,
        expectedAssociationHash: String?,
        overlayHash: String?,
        cancellation: SemanticCancellationToken,
        kotlin: Boolean?,
    ): JavaDependencySourceResult {
        fun unavailable(code: String, message: String): JavaDependencySourceResult =
            if (expectedAssociationHash == null) JavaDependencySourceResult.Unavailable(code, message)
            else JavaDependencySourceResult.Refused("java.sources.associationStale", "Source association is no longer available; repeat lookup")
        val snapshot = context.snapshot
        if (!identity.ownerBinaryName.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")))
            return unavailable("java.sources.binaryNameUnsupported", "Binary identity cannot name a safe class entry")
        val entry = identity.ownerBinaryName.replace('.', '/') + ".class"
        val binaries = binaryOrigins(snapshot.workspace.root, classpath, entry, cancellation)
        if (binaries.size > 1) return JavaDependencySourceResult.Ambiguous("java.sources.binaryAmbiguous",
            "Multiple scoped classpath entries contain the exact bound binary; no source was selected", binaries)
        val binary = binaries.singleOrNull()
            ?: return unavailable("java.sources.binaryUnavailable", "Binding has no qualified dependency JAR; workspace and SDK definitions use their existing navigation")
        if (!Files.isRegularFile(binary, NOFOLLOW_LINKS))
            return unavailable("java.sources.attachmentUnavailable", "Compiled directory has no qualified source attachment")
        val mapping = attachment(owner.providerId, owner.module.attributes + owner.sourceSet.attributes, attachmentSourceSet, binary)
            ?: return unavailable("java.sources.attachmentUnavailable", "Provider has no qualified source attachment for this exact binary")
        if (!Files.isRegularFile(mapping.path, NOFOLLOW_LINKS))
            return unavailable("java.sources.attachmentUnavailable", "Selected source archive is not locally materialized")
        val binaryBytes = archiveBytes(binary)
        val classBytes = zipEntry(binaryBytes, entry, 2 * 1024 * 1024, rejectMultiRelease = true)
            ?: return unavailable("java.sources.binaryUnavailable", "Exact binary class entry is unavailable")
        val reader = ToolFactory.createDefaultClassFileReader(ByteArrayInputStream(classBytes), IClassFileReader.CLASSFILE_ATTRIBUTES)
            ?: return unavailable("java.sources.classfileUnavailable", "Dependency classfile cannot be decoded")
        if (String(reader.className) != identity.ownerBinaryName.replace('.', '/'))
            fail("java.sources.classfileMismatch", "Classfile identity differs from its bound binary entry")
        val sourceFile = reader.sourceFileAttribute?.sourceFileName?.let(::String)
            ?: return unavailable("java.sources.sourceFileUnavailable", "Classfile has no SourceFile attribute")
        val extension = when (kotlin) {
            true -> "kt"
            false -> "java"
            null -> sourceFile.substringAfterLast('.').takeIf { it == "kt" || it == "java" }
                ?: return unavailable("java.sources.sourceFileUnsupported", "Classfile SourceFile is not a Java or Kotlin basename")
        }
        val kotlinSource = extension == "kt"
        if (!sourceFile.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]*\\.$extension")))
            return unavailable("java.sources.sourceFileUnsupported", "Classfile SourceFile is not a supported $extension basename")
        val sourceEntry = entry.substringBeforeLast('/', "").let { if (it.isEmpty()) sourceFile else "$it/$sourceFile" }
        val sourceArchive = archiveBytes(mapping.path)
        val sourceBytes = zipEntry(sourceArchive, sourceEntry, 128 * 1024)
            ?: return unavailable("java.sources.sourceEntryUnavailable", "Provider source archive does not contain the classfile SourceFile entry")
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(sourceBytes)).toString()
        if (!kotlinSource) {
            val unit = ASTParser.newParser(AST.getJLSLatest()).apply {
                setSource(text.toCharArray()); setKind(ASTParser.K_COMPILATION_UNIT)
                setCompilerOptions(mapOf(JavaCore.COMPILER_SOURCE to "25", JavaCore.COMPILER_COMPLIANCE to "25", JavaCore.COMPILER_CODEGEN_TARGET_PLATFORM to "25"))
            }
                .createAST(null) as CompilationUnit
            val expectedPackage = identity.ownerBinaryName.substringBeforeLast('.', "")
            val topName = identity.ownerBinaryName.substringAfterLast('.').substringBefore('$')
            if (unit.getPackage()?.name?.fullyQualifiedName.orEmpty() != expectedPackage ||
                unit.types().filterIsInstance<AbstractTypeDeclaration>().none { it.name.identifier == topName })
                return unavailable("java.sources.sourceIdentityMismatch", "Source entry does not declare the binary package and owning top-level type")
        }
        val binaryHash = hash(binaryBytes); val archiveHash = hash(sourceArchive); val sourceHash = hash(sourceBytes)
        val schema = if (kotlinSource) "kotlin-dependency-source-v1" else "java-dependency-source-v1"
        val associationFields = listOf(schema, snapshot.hash, context.view.contextHash,
            owner.providerId, owner.module.id, owner.sourceSet.id, binary.toString(), binaryHash,
            mapping.path.toString(), archiveHash, sourceEntry, sourceHash, identity.kind.name,
            identity.ownerBinaryName, identity.memberName, identity.descriptor, mapping.kind, mapping.componentId)
        val associationHash = hash((if (overlayHash == null) associationFields else
            associationFields + listOf("immutable-editor-overlay", overlayHash))
            .joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
        if (expectedAssociationHash != null && expectedAssociationHash != associationHash)
            return JavaDependencySourceResult.Refused("java.sources.associationStale", "Binary/source bytes or provenance changed; repeat lookup")
        checkCancelled(cancellation)
        val language = if (kotlinSource) "kotlin" else "java"
        val association = JavaDependencySourceAssociation(associationHash,
            "refactorkit-$language-source://$associationHash/" + URLEncoder.encode(sourceEntry, "UTF-8"),
            owner.providerId, owner.module.id, owner.sourceSet.id, binary, binaryHash, mapping.path,
            archiveHash, sourceEntry, sourceHash, identity, mapping.kind, mapping.componentId, sourceFile)
        return JavaDependencySourceResult.Available(association, if (kotlin != false || expectedAssociationHash != null) text else null)
    }

    private data class Attachment(val path: Path, val kind: String, val componentId: String)

    private fun attachment(provider: String, attributes: Map<String, String>,
                           sourceSet: String, binary: Path): Attachment? {
        if (provider == "gradle-effective-v1") {
            val count = attributes["java.sourceAttachment.count"]?.toIntOrNull() ?: return null
            if (count !in 0..4096) fail("java.sources.limitExceeded", "Gradle attachment provenance exceeds 4096 records")
            val mappings = (0 until count).mapNotNull { index ->
                val prefix = "java.sourceAttachment.$index"
                if (attributes["$prefix.binaryPath"] != binary.toString()) return@mapNotNull null
                Attachment(Path.of(requireNotNull(attributes["$prefix.sourcePath"])),
                    "GRADLE_RESOLVED_COMPONENT_SOURCES_VARIANT_AND_CLASSFILE_SOURCE_FILE", requireNotNull(attributes["$prefix.componentId"]))
            }.distinct()
            if (mappings.size > 1) fail("java.sources.attachmentAmbiguous", "Gradle component has multiple source artifacts; no attachment was selected")
            return mappings.singleOrNull()
        }
        if (provider != "maven-effective-v1") return null
        // Reuse the provider's selected fixed-version normal-JAR records; never resolve a second graph.
        val count = attributes["java.maven.selector.count"]?.toIntOrNull() ?: return null
        if (count !in 0..8192) fail("java.sources.limitExceeded", "Maven attachment provenance exceeds its record budget")
        val mappings = (0 until count).mapNotNull { index ->
            val prefix = "java.maven.selector.$index"
            fun field(name: String) = attributes["$prefix.$name"].orEmpty()
            if (field("sourceSet") != sourceSet || field("projection") != (if (sourceSet == "test") "TEST" else "COMPILE") || field("outcome") != "SELECTED" ||
                field("type") != "jar" || field("classifier").isNotEmpty()) return@mapNotNull null
            val group = field("groupId"); val artifact = field("artifactId"); val version = field("declaredVersion")
            if (!group.matches(Regex("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*")) ||
                !artifact.matches(Regex("[A-Za-z0-9_.-]+")) || !version.matches(Regex("[A-Za-z0-9_.-]+")) ||
                version.endsWith("-SNAPSHOT") || artifact in setOf(".", "..") || version in setOf(".", "..")) return@mapNotNull null
            val suffix = Path.of(group.replace('.', '/'), artifact, version, "$artifact-$version.jar")
            if (!binary.endsWith(suffix)) return@mapNotNull null
            Attachment(binary.resolveSibling("$artifact-$version-sources.jar"),
                "MAVEN_SELECTED_COORDINATE_AND_CLASSFILE_SOURCE_FILE", "$group:$artifact:$version")
        }.distinct()
        return mappings.singleOrNull()
    }

    internal fun binaryOrigins(root: Path, classpath: List<Path>, classEntry: String,
                               cancellation: SemanticCancellationToken): List<Path> {
        val paths = classpath.map { root.resolve(it).normalize() }.distinct()
        if (paths.size > 128) fail("java.sources.limitExceeded", "Dependency lookup exceeds 128 scoped classpath entries")
        return paths.filter { binary ->
            checkCancelled(cancellation)
            when {
                Files.isDirectory(binary, NOFOLLOW_LINKS) -> Files.isRegularFile(binary.resolve(classEntry), NOFOLLOW_LINKS)
                Files.isRegularFile(binary, NOFOLLOW_LINKS) && binary.fileName.toString().endsWith(".jar") -> hasClass(binary, classEntry)
                else -> false
            }
        }
    }

    private fun hasClass(path: Path, name: String): Boolean = ZipFile(path.toFile()).use { zip ->
        if (zip.size() > 32768) fail("java.sources.limitExceeded", "Dependency archive exceeds 32768 entries")
        val matches = zip.entries().asSequence().count { it.name == name }
        if (matches > 1) fail("java.sources.archiveAmbiguous", "Dependency archive contains duplicate class entries")
        matches == 1
    }

    private fun archiveBytes(path: Path): ByteArray {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > 32L * 1024 * 1024)
            fail("java.sources.limitExceeded", "Archive must be a regular file of at most 32 MiB")
        return Files.newInputStream(path, NOFOLLOW_LINKS).use { stream ->
            stream.readNBytes(32 * 1024 * 1024 + 1).also {
                if (it.size > 32 * 1024 * 1024) fail("java.sources.limitExceeded", "Archive grew beyond its byte budget")
            }
        }
    }

    private fun zipEntry(bytes: ByteArray, name: String, limit: Int, rejectMultiRelease: Boolean = false): ByteArray? {
        // Inspect the central directory in hasClass; bounded stream decoding rejects duplicate selected entries.
        var result: ByteArray? = null
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var count = 0
            var inflated = 0L
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++count > 32768) fail("java.sources.limitExceeded", "Archive exceeds 32768 entries")
                if (rejectMultiRelease && entry.name.startsWith("META-INF/versions/"))
                    fail("java.sources.multiReleaseUnsupported", "Multi-release binary source selection is not qualified")
                val selected = entry.name == name
                if (selected) {
                    if (result != null || entry.isDirectory) fail("java.sources.archiveAmbiguous", "Selected source/class entry is duplicated or is a directory")
                }
                val output = if (selected) ByteArrayOutputStream() else null
                while (true) {
                    val size = zip.read(buffer)
                    if (size < 0) break
                    inflated += size
                    if (inflated > 64L * 1024 * 1024) fail("java.sources.limitExceeded", "Archive exceeds the 64 MiB inflation budget")
                    if (output != null) {
                        if (output.size() + size > limit) fail("java.sources.limitExceeded", "Selected entry exceeds its byte budget")
                        output.write(buffer, 0, size)
                    }
                }
                if (output != null) result = output.toByteArray()
                zip.closeEntry()
            }
        }
        return result
    }

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun checkCancelled(token: SemanticCancellationToken) { if (token.isCancellationRequested()) fail("java.sources.cancelled", "Dependency source lookup was cancelled") }
    private class SourceFailure(val code: String, message: String) : RuntimeException(message)
    private fun fail(code: String, message: String): Nothing = throw SourceFailure(code, message)
}

data class JavaMethodBindingSignature(val descriptor: String, val modifiers: Int, val genericSignature: String?) {
    val isPublicStatic: Boolean get() = modifiers and 0x0009 == 0x0009
}

/** Reads the overload, access and generic evidence that can affect an exact JVM method binding. */
object JavaMethodBindingSignatures {
    /** Correlates a Kotlin declaration with the runnable method emitted in the same class. */
    fun kotlinLauncher(bytes: ByteArray, owner: String, sourceFile: String, declarationDescriptor: String): Boolean {
        val launcherDescriptor = "([Ljava/lang/String;)V"
        val ownerInternal = owner.replace('.', '/')
        val reader = ToolFactory.createDefaultClassFileReader(ByteArrayInputStream(bytes), IClassFileReader.ALL)
            ?: return false
        if (String(reader.className) != ownerInternal || reader.sourceFileAttribute?.sourceFileName?.let(::String) != sourceFile ||
            !java.lang.reflect.Modifier.isPublic(reader.accessFlags)) return false
        fun method(descriptor: String) = reader.methodInfos.singleOrNull {
            String(it.name) == "main" && String(it.descriptor) == descriptor &&
                java.lang.reflect.Modifier.isStatic(it.accessFlags) && it.codeAttribute != null
        }
        val launcher = method(launcherDescriptor)
            ?.takeIf { java.lang.reflect.Modifier.isPublic(it.accessFlags) } ?: return false
        if (declarationDescriptor == launcherDescriptor) return !launcher.isSynthetic
        if (declarationDescriptor != "()V" || method("()V") == null || !launcher.isSynthetic) return false
        val code = launcher.codeAttribute.bytecodes
        // The JVM wrapper must only invoke this declaration and return.
        if (code.size != 4 || code[0] != 0xb8.toByte() || code[3] != 0xb1.toByte()) return false
        val index = ((code[1].toInt() and 0xff) shl 8) or (code[2].toInt() and 0xff)
        val target = reader.constantPool.decodeEntry(index)
        return target.className?.let(::String) == ownerInternal &&
            target.methodName?.let(::String) == "main" && target.methodDescriptor?.let(::String) == "()V"
    }

    /** Reads public static methods declared by a public top-level class without loading it. */
    fun publicStaticDescriptors(
        bytes: ByteArray,
        owner: String,
        member: String,
        requireJavaSource: Boolean,
    ): Set<String>? {
        val reader = ToolFactory.createDefaultClassFileReader(ByteArrayInputStream(bytes), IClassFileReader.ALL_BUT_METHOD_BODIES)
            ?: return null
        if (String(reader.className) != owner.replace('.', '/')) return null
        if (!java.lang.reflect.Modifier.isPublic(reader.accessFlags)) return emptySet()
        if (requireJavaSource && reader.sourceFileAttribute?.sourceFileName?.let(::String)?.endsWith(".java") != true) {
            return emptySet()
        }
        return reader.methodInfos.asSequence().filter {
            val flags = it.accessFlags
            String(it.name) == member && flags and 0x1000 == 0 &&
                java.lang.reflect.Modifier.isPublic(flags) && java.lang.reflect.Modifier.isStatic(flags)
        }.map { String(it.descriptor) }.toSet()
    }

    fun read(bytes: ByteArray, owner: String, member: String): Set<JavaMethodBindingSignature>? {
        val reader = ToolFactory.createDefaultClassFileReader(ByteArrayInputStream(bytes), IClassFileReader.ALL_BUT_METHOD_BODIES)
            ?: return null
        if (String(reader.className) != owner.replace('.', '/')) return null
        return reader.methodInfos.filter { String(it.name) == member && it.accessFlags and 0x1000 == 0 }.map {
            JavaMethodBindingSignature(
                String(it.descriptor),
                it.accessFlags and 0x008f, // visibility, static and varargs
                it.attributes.filterIsInstance<ISignatureAttribute>().singleOrNull()?.let { signature -> String(signature.signature) },
            )
        }.toSet()
    }
}

private data class KotlinPackageMetadata(
    val packageName: String,
    val isFacade: Boolean,
    val metadata: Map<String, List<String>>,
)

private fun kotlinPackageMetadata(reader: IClassFileReader, owner: String): KotlinPackageMetadata? {
    val annotation = reader.attributes.filterIsInstance<IRuntimeVisibleAnnotationsAttribute>()
        .flatMap { it.annotations.toList() }.singleOrNull { String(it.typeName) == "Lkotlin/Metadata;" } ?: return null
    val components = annotation.components.associate { String(it.componentName) to it.componentValue }
    val kind = components["k"]?.constantValue?.integerValue
    if (components.size != annotation.components.size || kind !in setOf(2, 4, 5)) return null
    val isFacade = kind != 5
    if (isFacade && !java.lang.reflect.Modifier.isPublic(reader.accessFlags)) return null
    val packageName = components["pn"]?.constantValue?.utf8Value?.let(::String)?.takeIf(String::isNotEmpty)
        ?: owner.substringBeforeLast('.')

    fun scalar(value: IAnnotationComponentValue): String? = when (value.tag) {
        'I'.code -> value.constantValue?.let { "I${it.integerValue}" }
        's'.code -> value.constantValue?.utf8Value?.let { "s" + String(it) }
        else -> null
    }
    val metadata = components.mapValues { (_, value) ->
        if (value.tag == '['.code) {
            listOf("[") + value.annotationComponentValues.map { scalar(it) ?: return null }
        } else listOf(scalar(value) ?: return null)
    }
    return KotlinPackageMetadata(packageName, isFacade, metadata)
}

data class KotlinBinaryPropertyAccessors(
    val packageName: String,
    val isFacade: Boolean,
    val metadata: Map<String, List<String>>,
    val getters: Set<JavaMethodBindingSignature>,
    val setters: Set<JavaMethodBindingSignature>,
)

/** Reads file-facade evidence for the K2 property probe without loading dependency classes. */
object KotlinBinaryPropertyAccessorSignatures {
    private val JVM_PROPERTY_RECEIVER = Regex("""\[*([ZBCSIJFD]|L[^;()\[]+;)""")

    fun read(
        bytes: ByteArray,
        owner: String,
        getter: String,
        setter: String?,
        extension: Boolean,
    ): KotlinBinaryPropertyAccessors? {
        val reader = ToolFactory.createDefaultClassFileReader(ByteArrayInputStream(bytes), IClassFileReader.ALL_BUT_METHOD_BODIES)
            ?: return null
        if (String(reader.className) != owner.replace('.', '/')) return null
        val methods = reader.methodInfos.asSequence().filter {
            !it.isSynthetic && it.accessFlags and 0x0009 == 0x0009
        }.groupBy { String(it.name) }
        val candidates = methods[getter].orEmpty().filter {
            val descriptor = String(it.descriptor)
            val receiver = descriptor.substringAfter('(', "").substringBefore(')', "")
            val validReceiver = if (extension) JVM_PROPERTY_RECEIVER.matches(receiver) else receiver.isEmpty()
            validReceiver && descriptor.substringAfter(')', "") !in setOf("", "V")
        }
        if (candidates.isEmpty()) return null
        val facade = kotlinPackageMetadata(reader, owner) ?: return null
        fun signature(method: IMethodInfo) = JavaMethodBindingSignature(
            String(method.descriptor), method.accessFlags,
            method.attributes.filterIsInstance<ISignatureAttribute>().singleOrNull()?.let { String(it.signature) },
        )
        val setters = methods[setter].orEmpty().map(::signature).toSet()
        val getters = candidates.map(::signature).filter { candidate ->
            setter == null || setters.any { it.descriptor == candidate.descriptor.replace(")", "") + ")V" }
        }.toSet()
        if (getters.isEmpty()) return null
        return KotlinBinaryPropertyAccessors(facade.packageName, facade.isFacade, facade.metadata, getters, setters)
    }
}

data class JavaStaticFieldSignature(
    val descriptor: String,
    val accessFlags: Int,
    val genericSignature: String?,
    val constantValue: Any?,
)

/** Reads Java field binding evidence without loading or initializing the owner. */
object JavaStaticFieldSignatures {
    fun read(
        bytes: ByteArray,
        owner: String,
        name: String,
        requireJavaSource: Boolean,
    ): Set<JavaStaticFieldSignature>? {
        val reader = ToolFactory.createDefaultClassFileReader(ByteArrayInputStream(bytes), IClassFileReader.ALL_BUT_METHOD_BODIES)
            ?: return null
        if (String(reader.className) != owner.replace('.', '/')) return null
        if (!java.lang.reflect.Modifier.isPublic(reader.accessFlags)) return emptySet()
        if (requireJavaSource && reader.sourceFileAttribute?.sourceFileName?.let(::String)?.endsWith(".java") != true) {
            return emptySet()
        }
        val matching = reader.fieldInfos.filter { String(it.name) == name }
        if (matching.size > 1) return null
        val field = matching.singleOrNull() ?: return emptySet()
        val flags = field.accessFlags
        if (flags and 0x5000 != 0 || !java.lang.reflect.Modifier.isPublic(flags) ||
            !java.lang.reflect.Modifier.isStatic(flags)
        ) return emptySet()
        val constant = field.constantValueAttribute?.constantValue?.let {
            when (it.kind) {
                org.eclipse.jdt.core.util.IConstantPoolConstant.CONSTANT_Integer -> it.integerValue
                org.eclipse.jdt.core.util.IConstantPoolConstant.CONSTANT_Long -> it.longValue
                org.eclipse.jdt.core.util.IConstantPoolConstant.CONSTANT_Float -> it.floatValue.toRawBits()
                org.eclipse.jdt.core.util.IConstantPoolConstant.CONSTANT_Double -> it.doubleValue.toRawBits()
                org.eclipse.jdt.core.util.IConstantPoolConstant.CONSTANT_String -> it.stringValue
                else -> return null
            }
        }
        val signature = field.attributes.filterIsInstance<ISignatureAttribute>().singleOrNull()?.let { String(it.signature) }
        return setOf(JavaStaticFieldSignature(String(field.descriptor), flags, signature, constant))
    }
}

data class KotlinBinaryConstant(
    val packageName: String,
    val metadata: Map<String, List<String>>,
    val field: JavaStaticFieldSignature,
)

/** Finds constant fields of Kotlin facades. K2 still has to resolve the Kotlin declaration. */
object KotlinBinaryConstantSignatures {
    fun read(bytes: ByteArray, owner: String, name: String): KotlinBinaryConstant? {
        val field = JavaStaticFieldSignatures.read(bytes, owner, name, requireJavaSource = false)
            ?.singleOrNull()?.takeIf { it.constantValue != null && java.lang.reflect.Modifier.isFinal(it.accessFlags) }
            ?: return null
        val reader = ToolFactory.createDefaultClassFileReader(ByteArrayInputStream(bytes), IClassFileReader.CLASSFILE_ATTRIBUTES)
            ?: return null
        val facade = kotlinPackageMetadata(reader, owner)?.takeIf { it.isFacade } ?: return null
        return KotlinBinaryConstant(facade.packageName, facade.metadata, field)
    }
}

data class JavaClassBindingSignature(
    val accessFlags: Int,
    val superclass: String?,
    val interfaces: List<String>,
    val genericSignature: String?,
    val record: Boolean,
    val sealed: Boolean,
)

object JavaClassBindingSignatures {
    fun read(bytes: ByteArray, owner: String): JavaClassBindingSignature? {
        val reader = ToolFactory.createDefaultClassFileReader(ByteArrayInputStream(bytes), IClassFileReader.ALL_BUT_METHOD_BODIES)
            ?: return null
        if (String(reader.className) != owner.replace('.', '/')) return null
        return JavaClassBindingSignature(
            reader.accessFlags,
            reader.superclassName?.let(::String),
            reader.interfaceNames.map(::String),
            reader.attributes.filterIsInstance<ISignatureAttribute>().singleOrNull()?.let { String(it.signature) },
            reader.recordAttribute != null,
            reader.permittedSubclassesAttribute != null,
        )
    }
}

/** Reads the JVM class access flag and checks the declared binary identity without loading the class. */
object JavaClassVisibility {
    fun isPublic(bytes: ByteArray, binaryName: String): Boolean? {
        val reader = ToolFactory.createDefaultClassFileReader(ByteArrayInputStream(bytes), IClassFileReader.CLASSFILE_ATTRIBUTES)
            ?: return null
        if (String(reader.className) != binaryName.replace('.', '/')) return null
        return java.lang.reflect.Modifier.isPublic(reader.accessFlags)
    }
}
