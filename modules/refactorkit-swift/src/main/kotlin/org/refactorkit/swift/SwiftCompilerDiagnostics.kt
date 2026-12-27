package org.refactorkit.swift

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
 * Compiler-backed Swift diagnostics powered by `swiftc -typecheck` (never
 * writes object files to the analysed workspace). Converts Swift's 1-based
 * UTF-8 byte columns into 0-based UTF-16 code units.
 */
object SwiftCompilerDiagnostics {
    private val SWIFT_DIAG_LINE = Regex("""^(.+?\.swift):(\d+):(\d+):\s+(error|warning|note):\s+(.+)$""")

    fun analyzeFiles(
        toolchain: SwiftToolchain,
        workspaceRoot: Path,
        relativePaths: List<Path>,
        timeoutMs: Long = SwiftToolchain.DEFAULT_TIMEOUT_MS,
    ): List<Diagnostic> {
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val absFiles = relativePaths.mapNotNull { rel ->
            val norm = rel.normalize()
            if (norm.isAbsolute || norm.startsWith("..")) return@mapNotNull null
            val abs = normalizedRoot.resolve(norm).normalize()
            if (abs.startsWith(normalizedRoot) && Files.isRegularFile(abs)) abs else null
        }
        if (absFiles.isEmpty()) return emptyList()

        val args = buildList {
            add(toolchain.swiftcExecutable.toString())
            add("-typecheck")
            absFiles.forEach { add(it.toString()) }
        }
        val builder = ProcessBuilder(args)
        builder.directory(normalizedRoot.toFile())
        toolchain.applyMinimalEnvironment(builder)
        builder.redirectErrorStream(true)
        val process = builder.start()
        var outputBytes = ByteArray(0)
        val reader = Thread { outputBytes = readBounded(process.inputStream, SwiftToolchain.MAX_OUTPUT_BYTES) }
        reader.isDaemon = true
        reader.start()

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return listOf(
                Diagnostic(
                    message = "swiftc timed out after ${timeoutMs}ms",
                    severity = Diagnostic.Severity.ERROR,
                    code = "swift.compilerTimeout",
                    category = DiagnosticCategory.SAFETY,
                    evidence = DiagnosticEvidence.COMPILER,
                    locationPrecision = DiagnosticLocationPrecision.NONE,
                ),
            )
        }
        reader.join(2_000)
        val output = outputBytes.toString(StandardCharsets.UTF_8)
        val parsed = parseCompilerOutput(output, normalizedRoot)
        if (parsed.isEmpty() && process.exitValue() != 0) {
            val detail = output.trim().take(1_024).ifEmpty { "swiftc exited with code ${process.exitValue()}" }
            return listOf(
                Diagnostic(
                    message = detail,
                    severity = Diagnostic.Severity.ERROR,
                    code = "swift.compilerFailed",
                    category = DiagnosticCategory.SAFETY,
                    evidence = DiagnosticEvidence.COMPILER,
                    locationPrecision = DiagnosticLocationPrecision.NONE,
                ),
            )
        }
        return parsed
    }

    internal fun parseCompilerOutput(
        output: String,
        workspaceRoot: Path,
        lineProvider: (Path) -> List<String> = { rel ->
            val abs = workspaceRoot.resolve(rel).normalize()
            if (abs.startsWith(workspaceRoot) && Files.isRegularFile(abs)) {
                runCatching { Files.readAllLines(abs, StandardCharsets.UTF_8) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        },
    ): List<Diagnostic> {
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val cache = mutableMapOf<Path, List<String>>()
        val diagnostics = mutableListOf<Diagnostic>()
        for (rawLine in output.lineSequence()) {
            val match = SWIFT_DIAG_LINE.matchEntire(rawLine.trim()) ?: continue
            val rawPath = match.groupValues[1].trim()
            val lineNum = match.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val byteCol = match.groupValues[3].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val sevText = match.groupValues[4]
            val message = match.groupValues[5].trim()
            if (sevText == "note") continue

            val parsedPath = runCatching { Path.of(rawPath) }.getOrNull() ?: continue
            val relPath = if (parsedPath.isAbsolute) {
                val norm = parsedPath.normalize()
                if (norm.startsWith(normalizedRoot)) normalizedRoot.relativize(norm) else continue
            } else {
                val norm = parsedPath.normalize()
                if (norm.startsWith("..")) continue else norm
            }
            val lines = cache.getOrPut(relPath) { lineProvider(relPath) }
            val zeroLine = (lineNum - 1).coerceAtLeast(0)
            val lineText = lines.getOrNull(zeroLine).orEmpty()
            val utf16Col = utf16ColumnFromOneBasedByte(lineText, byteCol)
            val endCol = (utf16Col + 1).coerceAtMost(lineText.length.coerceAtLeast(utf16Col))

            diagnostics.add(
                Diagnostic(
                    message = message,
                    severity = if (sevText == "warning") Diagnostic.Severity.WARNING else Diagnostic.Severity.ERROR,
                    location = SourceLocation(
                        path = relPath,
                        range = SourceRange(SourcePosition(zeroLine, utf16Col), SourcePosition(zeroLine, endCol)),
                    ),
                    code = "swift.compiler",
                    category = DiagnosticCategory.TYPE_RESOLUTION,
                    evidence = DiagnosticEvidence.COMPILER,
                    locationPrecision = DiagnosticLocationPrecision.EXACT_RANGE,
                ),
            )
        }
        return diagnostics
    }

    internal fun utf16ColumnFromOneBasedByte(lineText: String, oneBasedByteCol: Int): Int {
        if (oneBasedByteCol <= 1 || lineText.isEmpty()) return 0
        val targetBytes = (oneBasedByteCol - 1).coerceAtLeast(0)
        val raw = lineText.toByteArray(StandardCharsets.UTF_8)
        val clamped = targetBytes.coerceAtMost(raw.size)
        return String(raw, 0, clamped, StandardCharsets.UTF_8).length
    }

    private fun readBounded(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            val allowed = minOf(read, limit - total)
            if (allowed > 0) {
                out.write(buf, 0, allowed)
                total += allowed
            }
            if (total >= limit) break
        }
        return out.toByteArray()
    }
}
