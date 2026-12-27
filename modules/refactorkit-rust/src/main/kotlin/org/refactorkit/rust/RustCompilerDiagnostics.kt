package org.refactorkit.rust

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticCategory
import org.refactorkit.core.DiagnosticEvidence
import org.refactorkit.core.DiagnosticLocationPrecision
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Compiler-backed single-file diagnostics using `rustc --error-format=json`.
 *
 * Writes metadata strictly inside an isolated temporary directory removed in
 * `finally`; never writes to the analysed workspace. Converts `rustc`'s
 * 1-based scalar-value columns into zero-based UTF-16 code-unit positions.
 */
object RustCompilerDiagnostics {
    private val json = Json { ignoreUnknownKeys = true }

    fun analyzeFile(
        toolchain: RustToolchain,
        logicalPath: Path,
        content: String,
        edition: String = DEFAULT_EDITION,
        timeoutMs: Long = RustToolchain.DEFAULT_TIMEOUT_MS,
    ): List<Diagnostic> {
        val sourceBytes = content.toByteArray(StandardCharsets.UTF_8)
        if (sourceBytes.size > RustToolchain.MAX_SOURCE_BYTES) {
            return listOf(
                Diagnostic(
                    message = "Rust source exceeds ${RustToolchain.MAX_SOURCE_BYTES} byte limit",
                    severity = Diagnostic.Severity.ERROR,
                    code = "rust.sourceLimitExceeded",
                    evidence = DiagnosticEvidence.COMPILER,
                    category = DiagnosticCategory.SAFETY,
                ),
            )
        }
        val tempDir = Files.createTempDirectory("refactorkit-rustc-diag-")
        return try {
            val outMeta = tempDir.resolve("librefactorkit_check.rmeta")
            val builder = ProcessBuilder(
                toolchain.rustcExecutable.toString(),
                "--error-format=json",
                "--json=diagnostic-short",
                "--emit=metadata",
                "--crate-type=lib",
                "--crate-name=refactorkit_check",
                "--edition=$edition",
                "-o",
                outMeta.toString(),
                "-",
            )
            toolchain.applyMinimalEnvironment(builder)
            val process = builder.start()
            var stdoutBytes = ByteArray(0)
            var stderrBytes = ByteArray(0)
            val outThread = Thread { stdoutBytes = readBounded(process.inputStream, RustToolchain.MAX_OUTPUT_BYTES) }
            val errThread = Thread { stderrBytes = readBounded(process.errorStream, RustToolchain.MAX_OUTPUT_BYTES) }
            outThread.isDaemon = true
            errThread.isDaemon = true
            outThread.start()
            errThread.start()

            try {
                process.outputStream.use { it.write(sourceBytes) }
            } catch (_: Exception) {
                // Process may exit early on compiler refusal; inspect exit and stderr below.
            }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return listOf(
                    Diagnostic(
                        message = "rustc analysis timed out after ${timeoutMs}ms",
                        severity = Diagnostic.Severity.ERROR,
                        code = "rust.analysisTimeout",
                        evidence = DiagnosticEvidence.COMPILER,
                        category = DiagnosticCategory.SAFETY,
                    ),
                )
            }
            outThread.join(2_000)
            errThread.join(2_000)
            // rustc emits JSON diagnostics on stderr when --error-format=json is used.
            val jsonText = stderrBytes.toString(StandardCharsets.UTF_8).ifBlank {
                stdoutBytes.toString(StandardCharsets.UTF_8)
            }
            decodeJsonLines(jsonText, logicalPath, content, process.exitValue())
        } finally {
            runCatching {
                Files.walk(tempDir)
                    .sorted(Comparator.reverseOrder())
                    .forEach(Files::deleteIfExists)
            }
        }
    }

    internal fun decodeJsonLines(
        output: String,
        logicalPath: Path,
        content: String,
        exitCode: Int,
    ): List<Diagnostic> {
        val lines = content.split('\n').map { it.trimEnd('\r') }
        val diagnostics = mutableListOf<Diagnostic>()
        for (rawLine in output.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) continue
            val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: continue
            val level = obj["level"]?.jsonPrimitive?.content ?: continue
            if (level == "failure-note") continue
            val message = obj["message"]?.jsonPrimitive?.content ?: continue
            val code = (obj["code"] as? JsonObject)?.get("code")?.jsonPrimitive?.content
            val severity = when (level) {
                "error", "error: internal compiler error" -> Diagnostic.Severity.ERROR
                "warning" -> Diagnostic.Severity.WARNING
                else -> Diagnostic.Severity.INFO
            }
            val primarySpan = (obj["spans"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.firstOrNull { it["is_primary"]?.jsonPrimitive?.booleanOrNull == true }
            val location = primarySpan?.let { toLocation(logicalPath, lines, it) }
            val precision = if (location != null) {
                DiagnosticLocationPrecision.EXACT_RANGE
            } else {
                DiagnosticLocationPrecision.NONE
            }
            diagnostics += Diagnostic(
                message = message,
                severity = severity,
                location = location,
                code = code ?: "rust.compiler.${level.replace(' ', '_')}",
                evidence = DiagnosticEvidence.COMPILER,
                category = when {
                    code?.startsWith("E0") == true -> DiagnosticCategory.TYPE_RESOLUTION
                    else -> DiagnosticCategory.SYNTAX
                },
                locationPrecision = precision,
            )
        }
        if (diagnostics.isEmpty() && exitCode != 0) {
            diagnostics += Diagnostic(
                message = output.trim().take(1_024).ifEmpty { "rustc exited with code $exitCode" },
                severity = Diagnostic.Severity.ERROR,
                code = "rust.compilerFailed",
                evidence = DiagnosticEvidence.COMPILER,
                category = DiagnosticCategory.SAFETY,
            )
        }
        return diagnostics
    }

    private fun toLocation(logicalPath: Path, lines: List<String>, span: JsonObject): SourceLocation? {
        val lineStart = span["line_start"]?.jsonPrimitive?.intOrNull ?: return null
        val colStart = span["column_start"]?.jsonPrimitive?.intOrNull ?: return null
        val lineEnd = span["line_end"]?.jsonPrimitive?.intOrNull ?: lineStart
        val colEnd = span["column_end"]?.jsonPrimitive?.intOrNull ?: colStart

        val sLine = (lineStart - 1).coerceAtLeast(0)
        val eLine = (lineEnd - 1).coerceAtLeast(sLine)
        val sText = lines.getOrElse(sLine) { "" }
        val eText = lines.getOrElse(eLine) { sText }
        val sChar = utf16ColumnFromRustScalarCol(sText, colStart)
        val eCharRaw = utf16ColumnFromRustScalarCol(eText, colEnd)
        val eChar = if (eLine == sLine && eCharRaw < sChar) sChar else eCharRaw
        return SourceLocation(
            path = logicalPath,
            range = SourceRange(SourcePosition(sLine, sChar), SourcePosition(eLine, eChar)),
        )
    }

    /**
     * Rust JSON diagnostic `column_start` / `column_end` are 1-based Unicode
     * scalar value (code point) indices. Convert to zero-based UTF-16 code units.
     */
    internal fun utf16ColumnFromRustScalarCol(lineText: String, oneBasedCol: Int): Int {
        val targetCodePoints = (oneBasedCol - 1).coerceAtLeast(0)
        var cpIndex = 0
        var utf16Index = 0
        while (utf16Index < lineText.length && cpIndex < targetCodePoints) {
            val cp = lineText.codePointAt(utf16Index)
            utf16Index += Character.charCount(cp)
            cpIndex += 1
        }
        return utf16Index
    }

    private fun readBounded(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8_192)
        var total = 0
        while (total < maxBytes) {
            val read = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (read <= 0) break
            out.write(buf, 0, read)
            total += read
        }
        return out.toByteArray()
    }

    const val DEFAULT_EDITION = "2021"
}
