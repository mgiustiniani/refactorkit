package org.refactorkit.cpp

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
 * Compiler-backed C (C89..C23) and C++ (C++98..C++26) diagnostics powered by
 * `clang` / `clang++ -fsyntax-only`. Never writes to the analysed workspace.
 * Converts Clang's 1-based UTF-8 byte columns into 0-based UTF-16 code units.
 */
object CppCompilerDiagnostics {
    private val DIAG_LINE = Regex("""^(.+?):(\d+):(\d+):\s+(fatal error|error|warning|note):\s+(.+?)(?:\s+\[([^\]]+)\])?$""")

    fun analyzeFile(
        toolchain: CppToolchain,
        workspaceRoot: Path,
        relativePath: Path,
        standard: String? = null,
        includeDirs: List<Path> = emptyList(),
        timeoutMs: Long = CppToolchain.DEFAULT_TIMEOUT_MS,
    ): List<Diagnostic> {
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val normalizedRel = relativePath.normalize()
        require(!normalizedRel.isAbsolute && !normalizedRel.startsWith("..")) {
            "Refusing to analyze path outside workspace: $relativePath"
        }
        val targetFile = normalizedRoot.resolve(normalizedRel).normalize()
        require(targetFile.startsWith(normalizedRoot) && Files.isRegularFile(targetFile)) {
            "Source file not found in workspace: $normalizedRel"
        }
        val (family, resolvedStd) = CLanguageStandards.resolveStandard(normalizedRel, standard)
        val compiler = toolchain.compilerFor(family)
        val modeFlag = when {
            CLanguageStandards.isHeader(normalizedRel) && family == CppDialectFamily.CPP -> "c++-header"
            CLanguageStandards.isHeader(normalizedRel) && family == CppDialectFamily.C -> "c-header"
            else -> family.clangMode
        }

        val args = mutableListOf(
            compiler.toString(),
            "-x",
            modeFlag,
            "-std=$resolvedStd",
        )
        args.addAll(CLanguageStandards.objcRuntimeFlags(family))
        args.addAll(
            listOf(
                "-fsyntax-only",
                "-fno-color-diagnostics",
                "-fno-caret-diagnostics",
                "-fdiagnostics-show-option",
                "-I",
                normalizedRoot.toString(),
            ),
        )
        val includeSubdir = normalizedRoot.resolve("include")
        if (Files.isDirectory(includeSubdir)) {
            args.add("-I")
            args.add(includeSubdir.toString())
        }
        val srcSubdir = normalizedRoot.resolve("src")
        if (Files.isDirectory(srcSubdir)) {
            args.add("-I")
            args.add(srcSubdir.toString())
        }
        for (dir in includeDirs) {
            val resolved = normalizedRoot.resolve(dir).normalize()
            if (resolved.startsWith(normalizedRoot) && Files.isDirectory(resolved)) {
                args.add("-I")
                args.add(resolved.toString())
            }
        }
        args.add(targetFile.toString())

        val builder = ProcessBuilder(args)
        builder.directory(normalizedRoot.toFile())
        toolchain.applyMinimalEnvironment(builder)
        val process = builder.start()
        var stderrBytes = ByteArray(0)
        val outThread = Thread { readBounded(process.inputStream, CppToolchain.MAX_OUTPUT_BYTES) }
        val errThread = Thread { stderrBytes = readBounded(process.errorStream, CppToolchain.MAX_OUTPUT_BYTES) }
        outThread.isDaemon = true
        errThread.isDaemon = true
        outThread.start()
        errThread.start()

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return listOf(
                Diagnostic(
                    message = "${compiler.fileName} analysis timed out after ${timeoutMs}ms",
                    severity = Diagnostic.Severity.ERROR,
                    code = "cpp.compilerTimeout",
                    category = DiagnosticCategory.SAFETY,
                    evidence = DiagnosticEvidence.COMPILER,
                    locationPrecision = DiagnosticLocationPrecision.NONE,
                ),
            )
        }
        outThread.join(2_000)
        errThread.join(2_000)

        val stderr = stderrBytes.toString(StandardCharsets.UTF_8)
        val fileLinesCache = mutableMapOf<Path, List<String>>()
        val diagnostics = mutableListOf<Diagnostic>()
        for (rawLine in stderr.lineSequence()) {
            val match = DIAG_LINE.matchEntire(rawLine.trim()) ?: continue
            val rawFile = match.groupValues[1]
            val lineNum = match.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val byteCol = match.groupValues[3].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val sevText = match.groupValues[4]
            val message = match.groupValues[5].trim()
            val option = match.groupValues[6].takeIf { it.isNotBlank() }

            val severity = when (sevText) {
                "fatal error", "error" -> Diagnostic.Severity.ERROR
                "warning" -> Diagnostic.Severity.WARNING
                else -> Diagnostic.Severity.INFO
            }
            if (severity == Diagnostic.Severity.INFO) continue

            val diagPath = runCatching { Path.of(rawFile).toAbsolutePath().normalize() }.getOrNull()
            val relDiagPath = if (diagPath != null && diagPath.startsWith(normalizedRoot)) {
                normalizedRoot.relativize(diagPath)
            } else {
                normalizedRel
            }
            val absForLines = normalizedRoot.resolve(relDiagPath).normalize()
            val lines = fileLinesCache.getOrPut(absForLines) {
                if (Files.isRegularFile(absForLines)) {
                    runCatching { Files.readAllLines(absForLines, StandardCharsets.UTF_8) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
            }
            val zeroLine = (lineNum - 1).coerceAtLeast(0)
            val lineText = lines.getOrNull(zeroLine).orEmpty()
            val utf16Col = utf16ColumnFromOneBasedByte(lineText, byteCol)
            val endCol = (utf16Col + 1).coerceAtMost(lineText.length.coerceAtLeast(utf16Col))

            diagnostics.add(
                Diagnostic(
                    message = message,
                    severity = severity,
                    location = SourceLocation(
                        path = relDiagPath,
                        range = SourceRange(
                            start = SourcePosition(zeroLine, utf16Col),
                            end = SourcePosition(zeroLine, endCol),
                        ),
                    ),
                    code = option ?: "${family.languageId}.clang",
                    category = DiagnosticCategory.SYNTAX,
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
        val prefix = String(raw, 0, clamped, StandardCharsets.UTF_8)
        return prefix.length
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
