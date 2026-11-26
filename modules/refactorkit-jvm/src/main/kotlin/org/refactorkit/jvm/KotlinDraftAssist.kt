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
import org.refactorkit.core.TextEdits
import org.refactorkit.kotlin.KotlinCompilerDiagnosticsResult
import java.nio.file.Path
import java.security.MessageDigest

enum class KotlinDraftAssistKind { COMPLETION, HOVER, SIGNATURE_HELP }

sealed interface KotlinDraftAssistPayload {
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
    private const val IDENTIFIER = "[A-Za-z_][A-Za-z_0-9]*"
    private const val TYPE = "[A-Za-z_][A-Za-z_0-9.]*\\??"
    private val argument = Regex("""(?:"[^"\\]*"|[+-]?\d{1,19}|true|false|null)""")
    private val call = Regex("""(?<![\w.@])($IDENTIFIER)[ \t]*\(([ \t]*(?:${argument.pattern}(?:[ \t]*,[ \t]*${argument.pattern}){0,7})?[ \t]*)\)""")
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
        analyze: (ProjectSnapshot) -> MixedKotlinReadResult,
    ): KotlinDraftAssistResult {
        val document = overlay.document(path) ?: return refused("kotlin.draftDocumentMissing", "The selected Kotlin buffer is required")
        val text = document.content
        val line = text.lineSequence().drop(point.line).firstOrNull()?.takeIf { it.length <= MAX_LINE_LENGTH }
            ?: return shapeUnavailable()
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
            KotlinDraftAssistKind.COMPLETION -> {
                val slot = call.findAll(line).singleOrNull { match ->
                    val name = requireNotNull(match.groups[1])
                    point.character == name.range.last + 1 && name.value.isNotEmpty()
                } ?: return shapeUnavailable()
                val lineStart = offset - point.character
                val name = requireNotNull(slot.groups[1])
                val repaired = text.replaceRange(lineStart + slot.range.first, lineStart + slot.range.last + 1, "kotlin.TODO()")
                val catalogue = compile(withSource(project, path, repaired)) ?: return compilationUnavailable()
                val functions = catalogue.symbols?.symbols.orEmpty().filter {
                    it.kind == Symbol.Kind.FUNCTION && it.name.startsWith(name.value) &&
                        it.location.path == path && it.name.matches(Regex(IDENTIFIER))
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
            KotlinDraftAssistKind.HOVER -> {
                val compiler = compile(project) ?: return compilationUnavailable()
                val usage = compiler.usages.filter { contains(it.location, path, point) }.distinct().singleOrNull()
                val target = compiler.symbols?.symbols.orEmpty().singleOrNull {
                    it.kind == Symbol.Kind.FUNCTION &&
                        if (usage == null) contains(it.location, path, point) else it.id == usage.targetId
                } ?: return shapeUnavailable()
                val signature = signature(project, target) ?: return shapeUnavailable()
                KotlinDraftAssistPayload.Hover(usage?.location?.range ?: target.location.range, signature.label)
            }
            KotlinDraftAssistKind.SIGNATURE_HELP -> {
                val slot = call.findAll(line).singleOrNull { match ->
                    val args = requireNotNull(match.groups[2])
                    point.character in args.range.first..(args.range.last + 1)
                } ?: return shapeUnavailable()
                val name = requireNotNull(slot.groups[1])
                val args = requireNotNull(slot.groups[2])
                val range = SourceRange(SourcePosition(point.line, name.range.first), SourcePosition(point.line, name.range.last + 1))
                val compiler = compile(project) ?: return compilationUnavailable()
                val target = functionAt(compiler, path, range) ?: return shapeUnavailable()
                val signature = signature(project, target) ?: return shapeUnavailable()
                val arguments = argument.findAll(args.value).toList()
                if (arguments.size != signature.parameters.size) return shapeUnavailable()
                val active = arguments.indexOfFirst { point.character <= args.range.first + it.range.last }
                    .takeIf { it >= 0 } ?: arguments.lastIndex.takeIf { it >= 0 }
                KotlinDraftAssistPayload.SignatureHelp(signature, active)
            }
        }
        if (cancellation.isCancellationRequested()) return cancelled()
        val hash = MessageDigest.getInstance("SHA-256").digest(
            (listOf(contextHash, overlay.baseSnapshotHash, overlay.overlayHash, kind.name, path.toString(), point.toString()) + proofs)
                .joinToString("\u0000").toByteArray(Charsets.UTF_8),
        ).joinToString("") { "%02x".format(it) }
        return KotlinDraftAssistResult.Ready(payload, hash)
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
