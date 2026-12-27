package org.refactorkit.go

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
 * Offline compiler-backed Go diagnostics powered by `go vet ./...` (which runs
 * full Go type checking + vet analyzers with `GOPROXY=off`).
 * Converts Go's 1-based UTF-8 byte columns into 0-based UTF-16 code units.
 */
object GoCompilerDiagnostics {
    private val GO_DIAG_LINE = Regex("""^(.+?\.go):(\d+)(?::(\d+))?:\s+(.+)$""")

    fun analyzeWorkspace(
        toolchain: GoToolchain,
        workspaceRoot: Path,
        timeoutMs: Long = GoToolchain.DEFAULT_TIMEOUT_MS,
    ): List<Diagnostic> {
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        require(Files.isDirectory(normalizedRoot)) { "Workspace root is not a directory: $normalizedRoot" }

        val args = listOf(toolchain.goExecutable.toString(), "vet", "./...")
        val builder = ProcessBuilder(args)
        builder.directory(normalizedRoot.toFile())
        toolchain.applyMinimalEnvironment(builder)
        val process = builder.start()
        var stdoutBytes = ByteArray(0)
        var stderrBytes = ByteArray(0)
        val outThread = Thread { stdoutBytes = readBounded(process.inputStream, GoToolchain.MAX_OUTPUT_BYTES) }
        val errThread = Thread { stderrBytes = readBounded(process.errorStream, GoToolchain.MAX_OUTPUT_BYTES) }
        outThread.isDaemon = true
        errThread.isDaemon = true
        outThread.start()
        errThread.start()

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return listOf(
                Diagnostic(
                    message = "go vet timed out after ${timeoutMs}ms",
                    severity = Diagnostic.Severity.ERROR,
                    code = "go.vetTimeout",
                    category = DiagnosticCategory.SAFETY,
                    evidence = DiagnosticEvidence.COMPILER,
                    locationPrecision = DiagnosticLocationPrecision.NONE,
                ),
            )
        }
        outThread.join(2_000)
        errThread.join(2_000)
        val combined = buildString {
            append(stdoutBytes.toString(StandardCharsets.UTF_8))
            append('\n')
            append(stderrBytes.toString(StandardCharsets.UTF_8))
        }
        val parsed = parseCompilerOutput(combined, normalizedRoot)
        if (parsed.isEmpty() && process.exitValue() != 0) {
            val detail = combined.trim().take(1_024).ifEmpty { "go vet exited with code ${process.exitValue()}" }
            return listOf(
                Diagnostic(
                    message = detail,
                    severity = Diagnostic.Severity.ERROR,
                    code = "go.vetFailed",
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
        val cache = mutableMapOf<Path, List<String>>()
        val diagnostics = mutableListOf<Diagnostic>()
        for (rawLine in output.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val match = GO_DIAG_LINE.matchEntire(trimmed) ?: continue
            val rawPath = match.groupValues[1].removePrefix("./")
            val lineNum = match.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val byteCol = match.groupValues[3].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val message = match.groupValues[4].trim()

            val parsedPath = runCatching { Path.of(rawPath) }.getOrNull() ?: continue
            val relPath = if (parsedPath.isAbsolute) {
                val norm = parsedPath.normalize()
                if (norm.startsWith(workspaceRoot)) workspaceRoot.relativize(norm) else continue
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
                    severity = Diagnostic.Severity.ERROR,
                    location = SourceLocation(
                        path = relPath,
                        range = SourceRange(
                            start = SourcePosition(zeroLine, utf16Col),
                            end = SourcePosition(zeroLine, endCol),
                        ),
                    ),
                    code = "go.compiler",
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
