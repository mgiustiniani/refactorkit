package org.refactorkit.csharp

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
 * Compiler-backed C# diagnostics powered by the .NET SDK's Roslyn compiler:
 * - Uses `dotnet build --no-restore --disable-build-servers` when a workspace
 *   already has a restored `.csproj` (`obj/project.assets.json` present).
 * - Otherwise invokes Roslyn `csc.dll` directly with an isolated response file
 *   against the installed `Microsoft.NETCore.App.Ref` reference assemblies
 *   (100% offline, never triggers NuGet restore or mutates the workspace).
 *
 * Roslyn natively emits 1-based UTF-16 code-unit columns.
 */
object CSharpCompilerDiagnostics {
    private val ROSLYN_DIAG_LINE =
        Regex("""^(.+?\.csx?)\((\d+),(\d+)(?:,(\d+),(\d+))?\):\s+(error|warning|info)\s+([A-Za-z0-9_]+):\s+(.+?)(?:\s+\[[^\]]+\])?\s*$""")

    fun analyzeFiles(
        toolchain: CSharpToolchain,
        workspaceRoot: Path,
        relativePaths: List<Path>,
        timeoutMs: Long = CSharpToolchain.DEFAULT_TIMEOUT_MS,
    ): List<Diagnostic> {
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val absFiles = relativePaths.mapNotNull { rel ->
            val norm = rel.normalize()
            if (norm.isAbsolute || norm.startsWith("..")) return@mapNotNull null
            val abs = normalizedRoot.resolve(norm).normalize()
            if (abs.startsWith(normalizedRoot) && Files.isRegularFile(abs)) abs else null
        }
        if (absFiles.isEmpty()) return emptyList()

        val restoredCsproj = findRestoredCsproj(normalizedRoot)
        if (restoredCsproj != null) {
            return runDotnetBuildNoRestore(toolchain, normalizedRoot, restoredCsproj, timeoutMs)
        }
        val roslyn = toolchain.roslynLayout
            ?: return listOf(
                Diagnostic(
                    message = "Roslyn compiler (csc.dll) not found in installed .NET SDKs and no restored .csproj exists.",
                    severity = Diagnostic.Severity.ERROR,
                    code = "csharp.compilerUnavailable",
                    category = DiagnosticCategory.SAFETY,
                    evidence = DiagnosticEvidence.COMPILER,
                    locationPrecision = DiagnosticLocationPrecision.NONE,
                ),
            )
        return runRoslynCsc(toolchain, roslyn, normalizedRoot, absFiles, timeoutMs)
    }

    private fun findRestoredCsproj(root: Path): Path? {
        val csprojs = runCatching {
            Files.list(root).use { s ->
                s.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".csproj") }
                    .sorted()
                    .toList()
            }
        }.getOrDefault(emptyList())
        return csprojs.firstOrNull { Files.isRegularFile(root.resolve("obj/project.assets.json")) }
    }

    private fun runDotnetBuildNoRestore(
        toolchain: CSharpToolchain,
        normalizedRoot: Path,
        csproj: Path,
        timeoutMs: Long,
    ): List<Diagnostic> {
        val args = listOf(
            toolchain.dotnetExecutable.toString(),
            "build",
            csproj.toString(),
            "--no-restore",
            "--disable-build-servers",
            "--nologo",
            "-v",
            "minimal",
        )
        return executeAndParse(toolchain, normalizedRoot, args, timeoutMs, "dotnet build")
    }

    private fun runRoslynCsc(
        toolchain: CSharpToolchain,
        roslyn: RoslynSdkLayout,
        normalizedRoot: Path,
        absFiles: List<Path>,
        timeoutMs: Long,
    ): List<Diagnostic> {
        val tempDir = Files.createTempDirectory("refactorkit-csc-out-")
        try {
            val rspFile = tempDir.resolve("compile.rsp")
            val rspLines = buildList {
                add("-nologo")
                add("-fullpaths")
                add("-utf8output")
                add("-t:library")
                add("-nullable:enable")
                add("-out:${tempDir.resolve("out.dll")}")
                val refDir = roslyn.referenceAssembliesDir
                if (refDir != null && Files.isDirectory(refDir)) {
                    Files.list(refDir).use { stream ->
                        stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".dll") }
                            .sorted()
                            .forEach { dll -> add("-r:${quoteRsp(dll.toString())}") }
                    }
                }
                for (file in absFiles) {
                    add(quoteRsp(file.toString()))
                }
            }
            Files.writeString(rspFile, rspLines.joinToString("\n"), StandardCharsets.UTF_8)
            val args = listOf(
                toolchain.dotnetExecutable.toString(),
                roslyn.cscDll.toString(),
                "@$rspFile",
            )
            return executeAndParse(toolchain, normalizedRoot, args, timeoutMs, "csc.dll")
        } finally {
            runCatching {
                Files.walk(tempDir).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    private fun executeAndParse(
        toolchain: CSharpToolchain,
        normalizedRoot: Path,
        args: List<String>,
        timeoutMs: Long,
        toolLabel: String,
    ): List<Diagnostic> {
        val builder = ProcessBuilder(args)
        builder.directory(normalizedRoot.toFile())
        toolchain.applyMinimalEnvironment(builder)
        builder.redirectErrorStream(true)
        val process = builder.start()
        var outputBytes = ByteArray(0)
        val reader = Thread { outputBytes = readBounded(process.inputStream, CSharpToolchain.MAX_OUTPUT_BYTES) }
        reader.isDaemon = true
        reader.start()

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return listOf(
                Diagnostic(
                    message = "$toolLabel timed out after ${timeoutMs}ms",
                    severity = Diagnostic.Severity.ERROR,
                    code = "csharp.compilerTimeout",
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
            val detail = output.trim().take(1_024).ifEmpty { "$toolLabel exited with code ${process.exitValue()}" }
            return listOf(
                Diagnostic(
                    message = detail,
                    severity = Diagnostic.Severity.ERROR,
                    code = "csharp.compilerFailed",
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
        val seen = mutableSetOf<String>()
        for (rawLine in output.lineSequence()) {
            val match = ROSLYN_DIAG_LINE.matchEntire(rawLine.trim()) ?: continue
            val rawPath = match.groupValues[1].trim()
            val startLine = match.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val startCol = match.groupValues[3].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val endLineOpt = match.groupValues[4].toIntOrNull()
            val endColOpt = match.groupValues[5].toIntOrNull()
            val sevText = match.groupValues[6]
            val diagCode = match.groupValues[7].trim()
            val message = match.groupValues[8].trim()

            val parsedPath = runCatching { Path.of(rawPath) }.getOrNull() ?: continue
            val relPath = if (parsedPath.isAbsolute) {
                val norm = parsedPath.normalize()
                if (norm.startsWith(normalizedRoot)) normalizedRoot.relativize(norm) else continue
            } else {
                val norm = parsedPath.normalize()
                if (norm.startsWith("..")) continue else norm
            }
            val dedupKey = "$relPath:$startLine:$startCol:$diagCode:$message"
            if (!seen.add(dedupKey)) continue

            val lines = cache.getOrPut(relPath) { lineProvider(relPath) }
            val zeroStartLine = (startLine - 1).coerceAtLeast(0)
            val lineText = lines.getOrNull(zeroStartLine).orEmpty()
            val zeroStartCol = (startCol - 1).coerceIn(0, lineText.length)
            val zeroEndLine = endLineOpt?.let { (it - 1).coerceAtLeast(zeroStartLine) } ?: zeroStartLine
            val zeroEndCol = if (endColOpt != null) {
                val endLineText = lines.getOrNull(zeroEndLine).orEmpty()
                (endColOpt - 1).coerceIn(0, endLineText.length)
            } else {
                (zeroStartCol + 1).coerceAtMost(lineText.length.coerceAtLeast(zeroStartCol))
            }

            diagnostics.add(
                Diagnostic(
                    message = message,
                    severity = when (sevText) {
                        "warning" -> Diagnostic.Severity.WARNING
                        "info" -> Diagnostic.Severity.INFO
                        else -> Diagnostic.Severity.ERROR
                    },
                    location = SourceLocation(
                        path = relPath,
                        range = SourceRange(SourcePosition(zeroStartLine, zeroStartCol), SourcePosition(zeroEndLine, zeroEndCol)),
                    ),
                    code = "csharp.$diagCode",
                    category = DiagnosticCategory.TYPE_RESOLUTION,
                    evidence = DiagnosticEvidence.COMPILER,
                    locationPrecision = DiagnosticLocationPrecision.EXACT_RANGE,
                ),
            )
        }
        return diagnostics
    }

    private fun quoteRsp(value: String): String =
        if (value.any { it.isWhitespace() || it == '"' }) "\"${value.replace("\"", "\\\"")}\"" else value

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
