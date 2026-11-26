package org.refactorkit.jvm

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.SemanticCompletionItem
import org.refactorkit.core.SemanticSignature
import org.refactorkit.core.SemanticSignatureParameter
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.java.JavaBoundContext
import java.lang.module.ModuleDescriptor
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import java.nio.file.Path
import java.security.MessageDigest
import java.util.jar.JarFile

enum class KotlinDraftAssistKind { COMPLETION, HOVER, SIGNATURE_HELP, ADD_MISSING_IMPORT }

sealed interface KotlinDraftAssistPayload {
    data class AddMissingImport(val path: Path, val qualifiedName: String, val edit: TextEdit) : KotlinDraftAssistPayload
    data class Completion(val items: List<SemanticCompletionItem>) : KotlinDraftAssistPayload
    data class Hover(val range: SourceRange, val signature: String) : KotlinDraftAssistPayload
    data class SignatureHelp(val signature: SemanticSignature, val activeParameter: Int?) : KotlinDraftAssistPayload
}

sealed interface KotlinDraftAssistResult {
    data class Ready(val payload: KotlinDraftAssistPayload, val provenanceHash: String) : KotlinDraftAssistResult
    data class Refused(val code: String, val message: String) : KotlinDraftAssistResult
}

/** A small read-only Kotlin surface whose answers are validated by the compiler. */
object KotlinDraftAssist {
    const val PROVIDER_ID = "kotlin-k2-draft-assist-v1"
    private const val MAX_PROBES = 4
    private const val MAX_LINE_LENGTH = 4096
    private const val MAX_HEADER_LENGTH = 512
    private const val MAX_IMPORT_SOURCE_CHARACTERS = 16L * 1024 * 1024
    private const val MAX_IMPORT_CATALOG_ENTRIES = 500_000
    private const val MAX_IMPORT_CLASSPATH = 128
    private const val IDENTIFIER = "[A-Za-z_][A-Za-z_0-9]*"
    private const val TYPE = "[A-Za-z_][A-Za-z_0-9.]*\\??"
    private val argument = Regex("""(?:"[^"\\]*"|[+-]?\d{1,19}|true|false|null)""")
    private val call = Regex("""(?<![\w.@])($IDENTIFIER)[ \t]*\(([ \t]*(?:${argument.pattern}(?:[ \t]*,[ \t]*${argument.pattern}){0,7})?[ \t]*)\)""")
    private val openCall = Regex("""(?<![\w.@])($IDENTIFIER)[ \t]*\(([ \t]*(?:${argument.pattern}[ \t]*,[ \t]*){0,7})$""")
    private val receiverSlot = Regex("""(?<![\w.@])$IDENTIFIER\.($IDENTIFIER|)$""")
    private val identifier = Regex(IDENTIFIER)
    private val missingImportProperty = Regex("""[ 	]*(?:private[ 	]+)?(?:val|var)[ 	]+$IDENTIFIER[ 	]*:[ 	]*($IDENTIFIER)\??[ 	]*(?:=.*)?""")
    private val qualifiedJvmType = Regex("""$IDENTIFIER(?:\.$IDENTIFIER)+""")
    private val packageDirective = Regex("""package[ 	]+$IDENTIFIER(?:\.$IDENTIFIER)*[ 	]*""")
    private val parameter = Regex("""$IDENTIFIER[ \t]*:[ \t]*$TYPE""")
    private val header = Regex("""($IDENTIFIER)[ \t]*\(([ \t]*(?:${parameter.pattern}(?:[ \t]*,[ \t]*${parameter.pattern}){0,7})?[ \t]*)\)[ \t]*:[ \t]*($TYPE)(?=[ \t\r\n={;]|$)""")

    fun query(
        overlay: ImmutableEditorOverlay,
        kind: KotlinDraftAssistKind,
        path: Path,
        point: SourcePosition,
        limit: Int,
        contextHash: String,
        cancellation: SemanticCancellationToken,
        quickFixContext: JavaBoundContext? = null,
        analyze: (ProjectSnapshot) -> MixedKotlinReadResult,
    ): KotlinDraftAssistResult {
        val document = overlay.document(path) ?: return refused("kotlin.draftDocumentMissing", "The selected Kotlin buffer is required")
        val text = document.content
        val line = text.splitToSequence('\n').drop(point.line).firstOrNull()?.removeSuffix("\r")
            ?: return shapeUnavailable()
        if (line.length > MAX_LINE_LENGTH || point.character > line.length) return shapeUnavailable()
        val offset = runCatching { TextEdits.offsetOf(text, point) }.getOrNull() ?: return shapeUnavailable()
        if (offset > 0 && offset < text.length && text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()) {
            return shapeUnavailable()
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val proofs = mutableListOf<String>()
        fun compile(snapshot: ProjectSnapshot): KotlinCompilerDiagnosticsResult.Available? {
            if (cancellation.isCancellationRequested()) return null
            val result = (analyze(snapshot) as? MixedKotlinReadResult.Available)?.compiler
                as? KotlinCompilerDiagnosticsResult.Available ?: return null
            if (result.symbolFailure != null || result.diagnostics.any { it.severity == Diagnostic.Severity.ERROR } ||
                result.attestation.process == null
            ) return null
            proofs += listOf(result.attestation.snapshotHash, result.attestation.toolchainProjectionHash,
                result.attestation.buildProjectionHash, result.attestation.ephemeralClasspathHash).joinToString("\u0000")
            return result
        }
        val project = overlay.providerSnapshot
        val payload = when (kind) {
            KotlinDraftAssistKind.ADD_MISSING_IMPORT -> {
                try {
                    missingImport(project, path, point, line, offset, text, requireNotNull(quickFixContext), cancellation, analyze, ::compile)
                        ?: return if (cancellation.isCancellationRequested()) cancelled()
                        else refused("kotlin.missingImportUnavailable", "A single compiler-proven import cannot be proposed for this draft")
                } catch (refusal: MissingImportRefusal) {
                    return refused(refusal.code, refusal.message.orEmpty())
                }
            }
            KotlinDraftAssistKind.COMPLETION -> {
                val slot = call.findAll(line).singleOrNull { match ->
                    val name = requireNotNull(match.groups[1])
                    point.character == name.range.last + 1 && name.value.isNotEmpty()
                }
                val lineStart = offset - point.character
                if (slot == null) {
                    KotlinDraftAssistPayload.Completion(receiverCompletion(project, path, point, line, lineStart, text, limit, ::compile)
                        ?: return shapeUnavailable())
                } else {
                    val name = requireNotNull(slot.groups[1])
                    val repaired = text.replaceRange(lineStart + slot.range.first, lineStart + slot.range.last + 1, "kotlin.TODO()")
                    val catalogue = compile(withSource(project, path, repaired)) ?: return compilationUnavailable()
                    val functions = catalogue.symbols?.symbols.orEmpty().filter {
                        it.kind == Symbol.Kind.FUNCTION && it.name.startsWith(name.value) &&
                            it.location.path == path && it.name.matches(identifier)
                    }.groupBy(Symbol::name)
                    val replacement = SourceRange(SourcePosition(point.line, name.range.first), point)
                    val entries = buildList {
                        for ((candidate, declarations) in functions.toSortedMap().entries.take(minOf(limit, MAX_PROBES))) {
                            if (cancellation.isCancellationRequested()) return cancelled()
                            val changed = text.replaceRange(lineStart + name.range.first, offset, candidate)
                            val probed = withSource(project, path, changed)
                            val compiler = compile(probed) ?: continue
                            val range = SourceRange(replacement.start, SourcePosition(point.line, name.range.first + candidate.length))
                            val target = functionAt(compiler, path, range) ?: continue
                            if (declarations.none { it.id == target.id }) continue
                            val signature = signature(probed, target) ?: continue
                            add(SemanticCompletionItem(candidate, Symbol.Kind.FUNCTION, detail = signature.label,
                                insertText = candidate, replacementRange = replacement))
                        }
                    }
                    KotlinDraftAssistPayload.Completion(entries)
                }
            }
            KotlinDraftAssistKind.HOVER -> {
                val compiler = compile(project) ?: return compilationUnavailable()
                val usages = compiler.usages.filter { contains(it.location, path, point) }.distinct()
                if (usages.size > 1) return shapeUnavailable()
                val usage = usages.singleOrNull()
                val target = compiler.symbols?.symbols.orEmpty().singleOrNull {
                    it.kind == Symbol.Kind.FUNCTION &&
                        if (usage == null) contains(it.location, path, point) else it.id == usage.targetId
                }
                if (target == null) {
                    jvmHover(compiler, path, point) ?: return shapeUnavailable()
                } else {
                    val signature = signature(project, target) ?: return shapeUnavailable()
                    KotlinDraftAssistPayload.Hover(usage?.location?.range ?: target.location.range, signature.label)
                }
            }
            KotlinDraftAssistKind.SIGNATURE_HELP -> {
                val slot = call.findAll(line).singleOrNull { match ->
                    val args = requireNotNull(match.groups[2])
                    point.character in args.range.first..(args.range.last + 1)
                }
                val compiler = slot?.let { compile(project) }
                val closed = if (slot != null && compiler != null) closedSignature(project, path, point, slot, compiler) else null
                closed ?: openSignature(project, path, point, line, offset, text, ::compile)
                    ?: return if (cancellation.isCancellationRequested()) cancelled()
                    else if (slot != null && compiler == null) compilationUnavailable() else shapeUnavailable()
            }
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val hash = MessageDigest.getInstance("SHA-256").digest(
            (listOf(contextHash, overlay.baseSnapshotHash, overlay.overlayHash, kind.name, path.toString(), point.toString()) + proofs)
                .joinToString("\u0000").toByteArray(Charsets.UTF_8),
        ).joinToString("") { "%02x".format(it) }
        return KotlinDraftAssistResult.Ready(payload, hash)
    }

    private fun missingImport(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        line: String,
        offset: Int,
        text: String,
        context: JavaBoundContext,
        cancellation: SemanticCancellationToken,
        analyze: (ProjectSnapshot) -> MixedKotlinReadResult,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinDraftAssistPayload.AddMissingImport? {
        val type = missingImportProperty.matchEntire(line)?.groups?.get(1) ?: return null
        if (point.character !in type.range.first..(type.range.last + 1)) return null
        val headerEnd = text.indexOf('\n')
        if (headerEnd < 0 || !packageDirective.matches(text.substring(0, headerEnd).removeSuffix("\r"))) return null
        val start = SourcePosition(point.line, type.range.first)
        val observed = (analyze(project) as? MixedKotlinReadResult.Available)?.compiler
            as? KotlinCompilerDiagnosticsResult.Available ?: return null
        val error = observed.diagnostics.filter { it.severity == Diagnostic.Severity.ERROR }.singleOrNull() ?: return null
        val location = error.location ?: return null
        if (observed.attestation.process == null || error.code != "KOTLIN_UNRESOLVED_REFERENCE" ||
            location.path != path || location.range.start != start) return null

        val simpleName = type.value
        val typeOffset = offset - point.character + type.range.first
        val use = Regex("(?<![\\p{L}\\p{N}_\\$])" + simpleName + "(?![\\p{L}\\p{N}_\\$])")
        // An occurrence in other source can denote a declaration or competing import.
        // This narrow cell makes no uniqueness claim in that case.
        var inspectedCharacters = 0L
        for (file in project.files) {
            inspectedCharacters += file.content.length
            if (inspectedCharacters > MAX_IMPORT_SOURCE_CHARACTERS || cancellation.isCancellationRequested()) return null
            if (use.findAll(file.content).any { file.path != path || it.range.first != typeOffset }) {
                throw MissingImportRefusal("kotlin.missingImportAmbiguous", "The selected name also occurs elsewhere in the qualified sources")
            }
        }
        val candidates = missingImportPlatformCandidates(context, simpleName, cancellation) ?: return null
        if (candidates.size > 1) {
            throw MissingImportRefusal("kotlin.missingImportAmbiguous", "The selected name has multiple qualified JVM candidates")
        }
        val owner = candidates.singleOrNull()?.takeIf { it.exportedPlatformType }?.name ?: return null
        val eol = if (headerEnd > 0 && text[headerEnd - 1] == '\r') "\r\n" else "\n"
        val insertion = SourcePosition(1, 0)
        val edit = TextEdit(SourceRange(insertion, insertion), "${eol}import $owner$eol")
        val corrected = TextEdits.apply(text, listOf(edit))
        val qualified = text.replaceRange(typeOffset, typeOffset + simpleName.length, owner)
        val repaired = compile(withSource(project, path, corrected)) ?: return null
        val control = compile(withSource(project, path, qualified)) ?: return null
        val repairedLocation = SourcePosition(point.line + 2, type.range.first)
        val controlLocation = SourcePosition(point.line, type.range.first + owner.length - simpleName.length)
        fun binds(result: KotlinCompilerDiagnosticsResult.Available, location: SourcePosition) =
            result.externalTypeUsages.any { it.location.path == path && it.location.range.start == location && it.jvmBinaryName == owner }
        if (!binds(repaired, repairedLocation) || !binds(control, controlLocation)) return null
        // The qualified control resolves the same reference without changing import scope.
        val repairedTypes = repaired.externalTypeUsages.filterNot {
            it.location.path == path && it.location.range.start.line == 2 && it.jvmBinaryName == owner
        }
        if (repairedTypes.map { it.location.path to it.jvmBinaryName } != control.externalTypeUsages.map { it.location.path to it.jvmBinaryName } ||
            repaired.usages.map { it.location.path to it.targetId } != control.usages.map { it.location.path to it.targetId } ||
            repaired.externalCallableUsages.map { listOf(it.location.path, it.jvmOwner, it.callableName, it.jvmDescriptor) } !=
            control.externalCallableUsages.map { listOf(it.location.path, it.jvmOwner, it.callableName, it.jvmDescriptor) }
        ) return null
        return KotlinDraftAssistPayload.AddMissingImport(path, owner, edit)
    }

    private data class ImportCandidate(val name: String, val exportedPlatformType: Boolean)
    private class MissingImportRefusal(val code: String, message: String) : RuntimeException(message)

    private fun missingImportPlatformCandidates(
        context: JavaBoundContext,
        name: String,
        cancellation: SemanticCancellationToken,
    ): List<ImportCandidate>? = runCatching {
        val platform = context.view.sdk.map { it.platformHome }.distinct().single()
        val classFile = "$name.class"
        val candidates = mutableListOf<ImportCandidate>()
        var inspectedEntries = 0
        fun budget() {
            check(++inspectedEntries <= MAX_IMPORT_CATALOG_ENTRIES && !cancellation.isCancellationRequested())
        }
        FileSystems.newFileSystem(URI.create("jrt:/"), mapOf("java.home" to platform.toString())).use { image ->
            val modules = image.getPath("/modules")
            Files.walk(modules).use { entries ->
                val iterator = entries.iterator()
                while (iterator.hasNext() && candidates.size < 2) {
                    val entry = iterator.next()
                    budget()
                    val relative = modules.relativize(entry)
                    if (relative.nameCount < 3 || entry.fileName?.toString() != classFile) continue
                    val module = relative.getName(0).toString()
                    val binary = relative.subpath(1, relative.nameCount).joinToString(".").removeSuffix(".class")
                    if (!qualifiedJvmType.matches(binary)) continue
                    val descriptor = Files.newInputStream(modules.resolve("$module/module-info.class")).use(ModuleDescriptor::read)
                    val exported = descriptor.exports().any { !it.isQualified && it.source() == binary.substringBeforeLast('.') }
                    candidates += ImportCandidate(binary, exported)
                }
            }
        }
        if (candidates.size != 1) return@runCatching candidates
        val root = context.snapshot.workspace.root
        val models = context.view.buildModels
        val outputs = models.flatMap { it.modules }.flatMap { it.sourceSets }
            .flatMap { it.outputDirectories }.map { root.resolve(it).normalize() }.toSet()
        val dependencies = context.view.environments.values.flatMap { it.classpathEntries }
            .map { root.resolve(it).normalize() }.distinct().filterNot { it in outputs }
        check(dependencies.size <= MAX_IMPORT_CLASSPATH)
        for (dependency in dependencies) {
            check(Files.isRegularFile(dependency, LinkOption.NOFOLLOW_LINKS) && dependency.fileName.toString().endsWith(".jar"))
            JarFile(dependency.toFile(), false).use { archive ->
                val entries = archive.entries()
                while (entries.hasMoreElements()) {
                    budget()
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && entry.name.substringAfterLast('/') == classFile) {
                        candidates += ImportCandidate(entry.name, false)
                        return@runCatching candidates
                    }
                }
            }
        }
        candidates
    }.getOrNull()

    private fun closedSignature(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        slot: MatchResult,
        compiler: KotlinCompilerDiagnosticsResult.Available,
    ): KotlinDraftAssistPayload.SignatureHelp? {
        val name = requireNotNull(slot.groups[1])
        val args = requireNotNull(slot.groups[2])
        val range = SourceRange(SourcePosition(point.line, name.range.first), SourcePosition(point.line, name.range.last + 1))
        val target = functionAt(compiler, path, range) ?: return null
        val signature = signature(project, target) ?: return null
        val arguments = argument.findAll(args.value).toList()
        if (arguments.size != signature.parameters.size) return null
        val active = arguments.indexOfFirst { point.character <= args.range.first + it.range.last }
            .takeIf { it >= 0 } ?: arguments.lastIndex.takeIf { it >= 0 }
        return KotlinDraftAssistPayload.SignatureHelp(signature, active)
    }

    private fun openSignature(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        line: String,
        offset: Int,
        text: String,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): KotlinDraftAssistPayload.SignatureHelp? {
        val tail = line.substring(point.character).trim(' ', '\t')
        if (tail.isNotEmpty() && tail != ")") return null
        val end = offset + (line.length - point.character)
        val slot = openCall.find(line.substring(0, point.character)) ?: return null
        val name = requireNotNull(slot.groups[1])
        val precedingArguments = argument.findAll(slot.groupValues[2]).count()
        val repaired = withSource(project, path, text.replaceRange(offset - point.character + slot.range.first, end, "kotlin.TODO()"))
        val catalogue = compile(repaired) ?: return null
        // The inserted arguments prove a single continuation. Refuse a same-name overload instead
        // of letting speculative Nothing arguments select one branch on the user's behalf.
        val declaration = catalogue.symbols?.symbols.orEmpty().singleOrNull {
            it.kind == Symbol.Kind.FUNCTION && it.name == name.value
        } ?: return null
        val signature = signature(repaired, declaration) ?: return null
        val missing = signature.parameters.size - precedingArguments
        if (missing <= 0) return null
        val suffix = (1..missing).joinToString(", ") { "kotlin.TODO()" } + ")"
        val probe = withSource(project, path, text.replaceRange(offset, end, suffix))
        val compiler = compile(probe) ?: return null
        val range = SourceRange(SourcePosition(point.line, name.range.first), SourcePosition(point.line, name.range.last + 1))
        if (functionAt(compiler, path, range)?.id != declaration.id) return null
        return KotlinDraftAssistPayload.SignatureHelp(signature, precedingArguments)
    }

    private fun receiverCompletion(
        project: ProjectSnapshot,
        path: Path,
        point: SourcePosition,
        line: String,
        lineStart: Int,
        text: String,
        limit: Int,
        compile: (ProjectSnapshot) -> KotlinCompilerDiagnosticsResult.Available?,
    ): List<SemanticCompletionItem>? {
        if (point.character != line.length) return null
        val slot = receiverSlot.find(line) ?: return null
        val prefix = slot.groupValues[1]
        val start = line.length - prefix.length
        val endOffset = lineStart + line.length
        val repaired = withSource(project, path, text.replaceRange(lineStart + slot.range.first, endOffset, "kotlin.TODO()"))
        val catalogue = compile(repaired) ?: return null
        val candidates = catalogue.symbols?.symbols.orEmpty().asSequence()
            .filter { it.kind == Symbol.Kind.FUNCTION && it.name.startsWith(prefix) && it.name.matches(identifier) }
            .filter { signature(repaired, it)?.parameters?.isEmpty() == true }
            .groupBy(Symbol::name)
        val replacement = SourceRange(SourcePosition(point.line, start), point)
        return candidates.toSortedMap().entries.take(minOf(limit, MAX_PROBES)).mapNotNull { (name, declarations) ->
            val insertion = "$name()"
            val probe = withSource(project, path, text.replaceRange(lineStart + start, endOffset, insertion))
            val compiler = compile(probe) ?: return@mapNotNull null
            val range = SourceRange(replacement.start, SourcePosition(point.line, start + name.length))
            val bound = functionAt(compiler, path, range)?.takeIf { symbol -> declarations.any { it.id == symbol.id } }
                ?: return@mapNotNull null
            val signature = signature(probe, bound) ?: return@mapNotNull null
            SemanticCompletionItem(name, Symbol.Kind.FUNCTION, detail = signature.label, insertText = insertion, replacementRange = replacement)
        }
    }

    private fun jvmHover(
        compiler: KotlinCompilerDiagnosticsResult.Available,
        path: Path,
        point: SourcePosition,
    ): KotlinDraftAssistPayload.Hover? {
        val calls = compiler.externalCallableUsages.filter { contains(it.location, path, point) }.distinct()
        if (calls.isNotEmpty()) {
            val call = calls.singleOrNull()?.takeIf { it.jvmDescriptor.isNotBlank() } ?: return null
            return KotlinDraftAssistPayload.Hover(call.location.range, "${call.jvmOwner}#${call.callableName}${call.jvmDescriptor}")
        }
        val type = compiler.externalTypeUsages.filter { contains(it.location, path, point) }.distinct().singleOrNull()
            ?: return null
        return KotlinDraftAssistPayload.Hover(type.location.range, type.jvmBinaryName)
    }

    private fun withSource(snapshot: ProjectSnapshot, path: Path, content: String): ProjectSnapshot =
        snapshot.copy(files = snapshot.files.map { if (it.path == path) it.copy(content = content) else it })

    private fun contains(location: SourceLocation, path: Path, point: SourcePosition) =
        location.path == path && point >= location.range.start && point < location.range.end

    private fun functionAt(result: KotlinCompilerDiagnosticsResult.Available, path: Path, range: SourceRange): Symbol? {
        val target = result.usages.filter { it.location == SourceLocation(path, range) }.map { it.targetId }.distinct().singleOrNull()
            ?: return null
        return result.symbols?.symbols?.singleOrNull { it.id == target && it.kind == Symbol.Kind.FUNCTION }
    }

    private fun signature(snapshot: ProjectSnapshot, symbol: Symbol): SemanticSignature? {
        val text = snapshot.files.singleOrNull { it.path == symbol.location.path }?.content ?: return null
        val offset = TextEdits.offsetOf(text, symbol.location.range.start)
        val declaration = text.substring(offset, (offset + MAX_HEADER_LENGTH).coerceAtMost(text.length))
        val match = header.find(declaration)?.takeIf { it.range.first == 0 && it.groupValues[1] == symbol.name } ?: return null
        val parameters = parameter.findAll(match.groupValues[2]).map { it.value.trim() }.toList()
        val label = StringBuilder("fun ").append(symbol.name).append('(')
        val spans = parameters.mapIndexed { index, value ->
            if (index != 0) label.append(", ")
            val start = label.length
            label.append(value)
            SemanticSignatureParameter(start, label.length)
        }
        label.append("): ").append(match.groupValues[3])
        return SemanticSignature(label.toString(), parameters = spans)
    }

    private fun compilationUnavailable() = refused("kotlin.draftCompilationUnavailable", "The draft could not be proven by K2")
    private fun shapeUnavailable() = refused("kotlin.draftShapeUnsupported", "The selected position has no supported Kotlin function or positional call")
    private fun cancelled() = refused("intelligence.cancelled", "Interactive semantic query was cancelled")
    private fun refused(code: String, message: String) = KotlinDraftAssistResult.Refused(code, message)
}
