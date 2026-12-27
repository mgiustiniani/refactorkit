package org.refactorkit.groovy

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
 * Compiler-backed Groovy diagnostics powered by `groovyc` compiled into an
 * isolated temporary class output directory (never mutating the workspace).
 * Converts Groovy's 1-based Unicode code-point columns into 0-based UTF-16
 * code units.
 */
object GroovyCompilerDiagnostics {
    // Format B (single-line syntax error): `/path/Bad.groovy: 2: Missing ')' @ line 2, column 24.`
    private val SINGLE_LINE_ERROR = Regex("""^(.+?\.g(?:roovy|radle)):\s*(\d+):\s*(.+?)\s+@\s+line\s+(\d+),\s*column\s+(\d+)\.\s*$""")

    // Format A (two-line semantic/type-checking error):
    //   `/path/Sample.groovy: 6: [Static type checking] - Cannot assign ...`
    //   ` @ line 6, column 25.`
    private val HEADER_LINE_ERROR = Regex("""^(.+?\.g(?:roovy|radle)):\s*(\d+):\s*(.+)$""")
    private val LOCATION_LINE = Regex("""^@\s+line\s+(\d+),\s*column\s+(\d+)\.\s*$""")

    fun analyzeFiles(
        toolchain: GroovyToolchain,
        workspaceRoot: Path,
        relativePaths: List<Path>,
        timeoutMs: Long = GroovyToolchain.DEFAULT_TIMEOUT_MS,
    ): List<Diagnostic> {
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val absFiles = relativePaths.mapNotNull { rel ->
            val norm = rel.normalize()
            if (norm.isAbsolute || norm.startsWith("..")) return@mapNotNull null
            val abs = normalizedRoot.resolve(norm).normalize()
            if (abs.startsWith(normalizedRoot) && Files.isRegularFile(abs)) abs else null
        }
        if (absFiles.isEmpty()) return emptyList()

        val tempOut = Files.createTempDirectory("refactorkit-groovyc-out-")
        try {
            val args = buildList {
                add(toolchain.groovycExecutable.toString())
                add("--encoding")
                add("UTF-8")
                add("-d")
                add(tempOut.toString())
                absFiles.forEach { add(it.toString()) }
            }
            val builder = ProcessBuilder(args)
            builder.directory(normalizedRoot.toFile())
            toolchain.applyMinimalEnvironment(builder)
            builder.redirectErrorStream(true)
            val process = builder.start()
            var outputBytes = ByteArray(0)
            val reader = Thread { outputBytes = readBounded(process.inputStream, GroovyToolchain.MAX_OUTPUT_BYTES) }
            reader.isDaemon = true
            reader.start()

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return listOf(
                    Diagnostic(
                        message = "groovyc timed out after ${timeoutMs}ms",
                        severity = Diagnostic.Severity.ERROR,
                        code = "groovy.compilerTimeout",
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
                val detail = output.trim().take(1_024).ifEmpty { "groovyc exited with code ${process.exitValue()}" }
                return listOf(
                    Diagnostic(
                        message = detail,
                        severity = Diagnostic.Severity.ERROR,
                        code = "groovy.compilerFailed",
                        category = DiagnosticCategory.SAFETY,
                        evidence = DiagnosticEvidence.COMPILER,
                        locationPrecision = DiagnosticLocationPrecision.NONE,
                    ),
                )
            }
            return parsed
        } finally {
            runCatching {
                Files.walk(tempOut).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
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
        val rawLines = output.lines()
        var idx = 0
        while (idx < rawLines.size) {
            val trimmed = rawLines[idx].trim()
            val single = SINGLE_LINE_ERROR.matchEntire(trimmed)
            if (single != null) {
                val rawPath = single.groupValues[1].trim()
                val lineNum = single.groupValues[4].toIntOrNull()?.coerceAtLeast(1)
                    ?: single.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val colNum = single.groupValues[5].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val message = single.groupValues[3].trim()
                addDiagnostic(diagnostics, normalizedRoot, cache, lineProvider, rawPath, lineNum, colNum, message, "groovy.syntax")
                idx++
                continue
            }
            val header = HEADER_LINE_ERROR.matchEntire(trimmed)
            if (header != null) {
                val rawPath = header.groupValues[1].trim()
                var lineNum = header.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val message = header.groupValues[3].trim()
                var colNum = 1
                if (idx + 1 < rawLines.size) {
                    val locMatch = LOCATION_LINE.matchEntire(rawLines[idx + 1].trim())
                    if (locMatch != null) {
                        lineNum = locMatch.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: lineNum
                        colNum = locMatch.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
                        idx++
                    }
                }
                val code = if (message.startsWith("[Static type checking]")) "groovy.staticTypeChecking" else "groovy.compiler"
                addDiagnostic(diagnostics, normalizedRoot, cache, lineProvider, rawPath, lineNum, colNum, message, code)
            }
            idx++
        }
        return diagnostics
    }

    private fun addDiagnostic(
        out: MutableList<Diagnostic>,
        normalizedRoot: Path,
        cache: MutableMap<Path, List<String>>,
        lineProvider: (Path) -> List<String>,
        rawPath: String,
        oneBasedLine: Int,
        oneBasedCodePointCol: Int,
        message: String,
        code: String,
    ) {
        val parsedPath = runCatching { Path.of(rawPath) }.getOrNull() ?: return
        val relPath = if (parsedPath.isAbsolute) {
            val norm = parsedPath.normalize()
            if (norm.startsWith(normalizedRoot)) normalizedRoot.relativize(norm) else return
        } else {
            val norm = parsedPath.normalize()
            if (norm.startsWith("..")) return else norm
        }
        val lines = cache.getOrPut(relPath) { lineProvider(relPath) }
        val zeroLine = (oneBasedLine - 1).coerceAtLeast(0)
        val lineText = lines.getOrNull(zeroLine).orEmpty()
        val utf16Col = utf16ColumnFromOneBasedCodePoint(lineText, oneBasedCodePointCol)
        val endCol = (utf16Col + 1).coerceAtMost(lineText.length.coerceAtLeast(utf16Col))

        out.add(
            Diagnostic(
                message = message,
                severity = Diagnostic.Severity.ERROR,
                location = SourceLocation(
                    path = relPath,
                    range = SourceRange(SourcePosition(zeroLine, utf16Col), SourcePosition(zeroLine, endCol)),
                ),
                code = code,
                category = DiagnosticCategory.TYPE_RESOLUTION,
                evidence = DiagnosticEvidence.COMPILER,
                locationPrecision = DiagnosticLocationPrecision.EXACT_RANGE,
            ),
        )
    }

    internal fun utf16ColumnFromOneBasedCodePoint(lineText: String, oneBasedCodePointCol: Int): Int {
        if (oneBasedCodePointCol <= 1 || lineText.isEmpty()) return 0
        val totalCodePoints = lineText.codePointCount(0, lineText.length)
        val targetCodePoints = (oneBasedCodePointCol - 1).coerceIn(0, totalCodePoints)
        return lineText.offsetByCodePoints(0, targetCodePoints)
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
