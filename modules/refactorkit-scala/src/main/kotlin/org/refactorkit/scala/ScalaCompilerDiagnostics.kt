package org.refactorkit.scala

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
 * Compiler-backed Scala diagnostics powered by `scalac -color:never -d <tempOut>`.
 * Compiles strictly into an isolated temporary output directory removed in
 * `finally`; never writes to the analysed workspace. Parses both Scala 3
 * (`-- [E007] Type Mismatch Error: path:line:col --`) and Scala 2 diagnostic formats.
 */
object ScalaCompilerDiagnostics {
    private val SCALA3_HEADER = Regex("""^--\s*(?:\[(E\d+|W\d+)\]\s*)?(.+?)\s+(Error|Warning):\s+(.+?):(\d+):(\d+)\s*-*$""")
    private val SCALA2_LINE = Regex("""^(.+?\.scala):(\d+):\s*(error|warning):\s+(.+)$""")

    fun analyzeFiles(
        toolchain: ScalaToolchain,
        workspaceRoot: Path,
        relativePaths: List<Path>,
        timeoutMs: Long = ScalaToolchain.DEFAULT_TIMEOUT_MS,
    ): List<Diagnostic> {
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val absFiles = relativePaths.mapNotNull { rel ->
            val norm = rel.normalize()
            if (norm.isAbsolute || norm.startsWith("..")) return@mapNotNull null
            val abs = normalizedRoot.resolve(norm).normalize()
            if (abs.startsWith(normalizedRoot) && Files.isRegularFile(abs)) abs else null
        }
        if (absFiles.isEmpty()) return emptyList()

        val tempOut = Files.createTempDirectory("refactorkit-scala-out-")
        try {
            val args = buildList {
                add(toolchain.scalacExecutable.toString())
                add("-color:never")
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
            val reader = Thread { outputBytes = readBounded(process.inputStream, ScalaToolchain.MAX_OUTPUT_BYTES) }
            reader.isDaemon = true
            reader.start()

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return listOf(
                    Diagnostic(
                        message = "scalac timed out after ${timeoutMs}ms",
                        severity = Diagnostic.Severity.ERROR,
                        code = "scala.compilerTimeout",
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
                val detail = output.trim().take(1_024).ifEmpty { "scalac exited with code ${process.exitValue()}" }
                return listOf(
                    Diagnostic(
                        message = detail,
                        severity = Diagnostic.Severity.ERROR,
                        code = "scala.compilerFailed",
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

    internal fun parseCompilerOutput(output: String, workspaceRoot: Path): List<Diagnostic> {
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val lines = output.lines()
        val diagnostics = mutableListOf<Diagnostic>()
        var i = 0
        while (i < lines.size) {
            val raw = lines[i].trim()
            val s3 = SCALA3_HEADER.matchEntire(raw)
            if (s3 != null) {
                val code = s3.groupValues[1].takeIf { it.isNotBlank() }
                val title = s3.groupValues[2].trim()
                val sevText = s3.groupValues[3]
                val rawFile = s3.groupValues[4].trim()
                val lineNum = s3.groupValues[5].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val colZeroBased = s3.groupValues[6].toIntOrNull()?.coerceAtLeast(0) ?: 0

                val detailLines = mutableListOf<String>()
                var j = i + 1
                while (j < lines.size) {
                    val next = lines[j]
                    val nextTrim = next.trim()
                    if (nextTrim.startsWith("--") || nextTrim.endsWith("error found") || nextTrim.endsWith("errors found") ||
                        nextTrim.endsWith("warning found") || nextTrim.endsWith("warnings found")
                    ) {
                        break
                    }
                    if (next.contains("|")) {
                        val afterBar = next.substringAfter('|').trim()
                        if (afterBar.isNotEmpty() && !afterBar.all { it == '^' } && !nextTrim.first().isDigit() &&
                            !afterBar.startsWith("longer explanation")
                        ) {
                            detailLines.add(afterBar)
                        }
                    }
                    j++
                }
                val relPath = relativizeToRoot(rawFile, normalizedRoot)
                val severity = if (sevText == "Warning") Diagnostic.Severity.WARNING else Diagnostic.Severity.ERROR
                val message = if (detailLines.isNotEmpty()) "$title: ${detailLines.joinToString("; ")}" else title
                diagnostics.add(
                    Diagnostic(
                        message = message,
                        severity = severity,
                        location = relPath?.let {
                            SourceLocation(
                                path = it,
                                range = SourceRange(
                                    start = SourcePosition(lineNum - 1, colZeroBased),
                                    end = SourcePosition(lineNum - 1, colZeroBased + 1),
                                ),
                            )
                        },
                        code = code?.let { "scala.$it" } ?: "scala.compiler",
                        category = DiagnosticCategory.TYPE_RESOLUTION,
                        evidence = DiagnosticEvidence.COMPILER,
                        locationPrecision = if (relPath != null) DiagnosticLocationPrecision.EXACT_RANGE else DiagnosticLocationPrecision.NONE,
                    ),
                )
                i = j
                continue
            }

            val s2 = SCALA2_LINE.matchEntire(raw)
            if (s2 != null) {
                val rawFile = s2.groupValues[1].trim()
                val lineNum = s2.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val sevText = s2.groupValues[3]
                val message = s2.groupValues[4].trim()
                val relPath = relativizeToRoot(rawFile, normalizedRoot)
                diagnostics.add(
                    Diagnostic(
                        message = message,
                        severity = if (sevText == "warning") Diagnostic.Severity.WARNING else Diagnostic.Severity.ERROR,
                        location = relPath?.let {
                            SourceLocation(
                                path = it,
                                range = SourceRange(SourcePosition(lineNum - 1, 0), SourcePosition(lineNum - 1, 1)),
                            )
                        },
                        code = "scala.compiler",
                        category = DiagnosticCategory.TYPE_RESOLUTION,
                        evidence = DiagnosticEvidence.COMPILER,
                        locationPrecision = if (relPath != null) DiagnosticLocationPrecision.LINE_ONLY else DiagnosticLocationPrecision.NONE,
                    ),
                )
            }
            i++
        }
        return diagnostics
    }

    private fun relativizeToRoot(rawFile: String, normalizedRoot: Path): Path? {
        val parsed = runCatching { Path.of(rawFile) }.getOrNull() ?: return null
        return if (parsed.isAbsolute) {
            val norm = parsed.normalize()
            if (norm.startsWith(normalizedRoot)) normalizedRoot.relativize(norm) else null
        } else {
            val norm = parsed.normalize()
            if (norm.startsWith("..")) null else norm
        }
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
