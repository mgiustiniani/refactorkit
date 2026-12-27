package org.refactorkit.clojure

import kotlinx.serialization.json.Json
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
 * Clojure diagnostics powered by:
 * 1. `clj-kondo --lint ... --config '{:output {:format :json}}'` when installed.
 * 2. Otherwise, an isolated offline read-only `clojure.lang.LispReader` pass
 *    via `clojure-tools-*.jar` with `*read-eval*` strictly bound to `false`
 *    (never evaluates analysed forms or macro code).
 */
object ClojureDiagnostics {
    private const val ERR_PREFIX = "REFACTORKIT_CLJ_ERR\t"
    private val JSON = Json { ignoreUnknownKeys = true }

    private val SAFE_READER_SCRIPT = """
        (binding [*read-eval* false]
          (let [had-err (atom false)
                in-rdr (java.io.BufferedReader. (java.io.InputStreamReader. System/in "UTF-8"))]
            (doseq [raw (line-seq in-rdr)
                    :let [f (.trim raw)]
                    :when (not (.isEmpty f))]
              (with-open [r (clojure.lang.LineNumberingPushbackReader.
                              (java.io.InputStreamReader.
                                (java.io.FileInputStream. f) "UTF-8"))]
                (try
                  (loop []
                    (when (not= ::eof (read {:eof ::eof :read-cond :allow} r))
                      (recur)))
                  (catch Throwable e
                    (reset! had-err true)
                    (println (str "REFACTORKIT_CLJ_ERR\t"
                                  f "\t"
                                  (.getLineNumber r) "\t"
                                  (.getColumnNumber r) "\t"
                                  (.replace (or (.getMessage e) (str e)) "\n" " ")))))))
            (System/exit (if @had-err 1 0))))
    """.trimIndent()

    fun providerName(toolchain: ClojureToolchain): String =
        if (toolchain.cljKondoExecutable != null) "clj-kondo" else "clojure-lisp-reader"

    fun analyzeFiles(
        toolchain: ClojureToolchain,
        workspaceRoot: Path,
        relativePaths: List<Path>,
        timeoutMs: Long = ClojureToolchain.DEFAULT_TIMEOUT_MS,
    ): List<Diagnostic> {
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val absFiles = relativePaths.mapNotNull { rel ->
            val norm = rel.normalize()
            if (norm.isAbsolute || norm.startsWith("..")) return@mapNotNull null
            val abs = normalizedRoot.resolve(norm).normalize()
            if (abs.startsWith(normalizedRoot) && Files.isRegularFile(abs)) abs else null
        }
        if (absFiles.isEmpty()) return emptyList()

        return if (toolchain.cljKondoExecutable != null) {
            runCljKondo(toolchain, normalizedRoot, absFiles, timeoutMs)
        } else {
            runSafeLispReader(toolchain, normalizedRoot, absFiles, timeoutMs)
        }
    }

    private fun runCljKondo(
        toolchain: ClojureToolchain,
        normalizedRoot: Path,
        absFiles: List<Path>,
        timeoutMs: Long,
    ): List<Diagnostic> {
        val kondo = requireNotNull(toolchain.cljKondoExecutable)
        val args = buildList {
            add(kondo.toString())
            add("--lint")
            absFiles.forEach { add(it.toString()) }
            add("--config")
            add("{:output {:format :json}}")
        }
        val (exitCode, output) = runProcess(toolchain, normalizedRoot, args, timeoutMs)
            ?: return listOf(timeoutDiagnostic("clj-kondo", timeoutMs))
        val parsed = parseCljKondoJson(output, normalizedRoot)
        if (parsed.isEmpty() && exitCode !in setOf(0, 2, 3)) {
            return listOf(failedDiagnostic("clj-kondo", exitCode, output))
        }
        return parsed
    }

    private fun runSafeLispReader(
        toolchain: ClojureToolchain,
        normalizedRoot: Path,
        absFiles: List<Path>,
        timeoutMs: Long,
    ): List<Diagnostic> {
        val java = requireNotNull(toolchain.javaExecutable)
        val jar = requireNotNull(toolchain.clojureToolsJar)
        val args = listOf(
            java.toString(),
            "-cp",
            jar.toString(),
            "clojure.main",
            "-e",
            SAFE_READER_SCRIPT,
        )
        val stdinPayload = absFiles.joinToString("\n", postfix = "\n") { it.toString() }
        val (exitCode, output) = runProcess(toolchain, normalizedRoot, args, timeoutMs, stdinPayload)
            ?: return listOf(timeoutDiagnostic("clojure-lisp-reader", timeoutMs))
        val parsed = parseSafeReaderOutput(output, normalizedRoot)
        if (parsed.isEmpty() && exitCode != 0) {
            return listOf(failedDiagnostic("clojure-lisp-reader", exitCode, output))
        }
        return parsed
    }

    internal fun parseSafeReaderOutput(
        output: String,
        workspaceRoot: Path,
        lineProvider: (Path) -> List<String> = defaultLineProvider(workspaceRoot),
    ): List<Diagnostic> {
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val cache = mutableMapOf<Path, List<String>>()
        val diagnostics = mutableListOf<Diagnostic>()
        for (line in output.lineSequence()) {
            if (!line.startsWith(ERR_PREFIX)) continue
            val parts = line.removePrefix(ERR_PREFIX).split('\t', limit = 4)
            if (parts.size < 4) continue
            val relPath = toWorkspaceRelative(parts[0].trim(), normalizedRoot) ?: continue
            val oneBasedLine = parts[1].trim().toIntOrNull()?.coerceAtLeast(1) ?: 1
            val oneBasedCol = parts[2].trim().toIntOrNull()?.coerceAtLeast(1) ?: 1
            val message = parts[3].trim()
            val lines = cache.getOrPut(relPath) { lineProvider(relPath) }
            val zeroLine = (oneBasedLine - 1).coerceAtLeast(0)
            val lineText = lines.getOrNull(zeroLine).orEmpty()
            val zeroCol = (oneBasedCol - 1).coerceIn(0, lineText.length)
            val endCol = (zeroCol + 1).coerceAtMost(lineText.length.coerceAtLeast(zeroCol))
            diagnostics.add(
                Diagnostic(
                    message = message,
                    severity = Diagnostic.Severity.ERROR,
                    location = SourceLocation(
                        path = relPath,
                        range = SourceRange(SourcePosition(zeroLine, zeroCol), SourcePosition(zeroLine, endCol)),
                    ),
                    code = if (message.contains("EvalReader not allowed")) "clojure.readEvalRefused" else "clojure.syntax",
                    category = DiagnosticCategory.SYNTAX,
                    evidence = DiagnosticEvidence.STRUCTURAL,
                    locationPrecision = DiagnosticLocationPrecision.EXACT_RANGE,
                ),
            )
        }
        return diagnostics
    }

    internal fun parseCljKondoJson(
        output: String,
        workspaceRoot: Path,
        lineProvider: (Path) -> List<String> = defaultLineProvider(workspaceRoot),
    ): List<Diagnostic> {
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val rootObj = runCatching { JSON.parseToJsonElement(output.trim()).jsonObject }.getOrNull() ?: return emptyList()
        val findings = rootObj["findings"]?.jsonArray ?: return emptyList()
        val cache = mutableMapOf<Path, List<String>>()
        val diagnostics = mutableListOf<Diagnostic>()
        for (elem in findings) {
            val obj = runCatching { elem.jsonObject }.getOrNull() ?: continue
            val filename = obj["filename"]?.jsonPrimitive?.content ?: continue
            val relPath = toWorkspaceRelative(filename, normalizedRoot) ?: continue
            val row = obj["row"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(1) ?: 1
            val col = obj["col"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(1) ?: 1
            val endRow = obj["end-row"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(row) ?: row
            val endCol = obj["end-col"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(1)
            val level = obj["level"]?.jsonPrimitive?.content ?: "error"
            val type = obj["type"]?.jsonPrimitive?.content ?: "lint"
            val message = obj["message"]?.jsonPrimitive?.content ?: "Clojure lint finding"

            val lines = cache.getOrPut(relPath) { lineProvider(relPath) }
            val zeroLine = (row - 1).coerceAtLeast(0)
            val lineText = lines.getOrNull(zeroLine).orEmpty()
            val zeroCol = (col - 1).coerceIn(0, lineText.length)
            val zeroEndLine = (endRow - 1).coerceAtLeast(zeroLine)
            val endLineText = lines.getOrNull(zeroEndLine).orEmpty()
            val zeroEndCol = endCol?.let { (it - 1).coerceIn(0, endLineText.length) }
                ?: (zeroCol + 1).coerceAtMost(lineText.length.coerceAtLeast(zeroCol))

            diagnostics.add(
                Diagnostic(
                    message = message,
                    severity = when (level) {
                        "warning" -> Diagnostic.Severity.WARNING
                        "info" -> Diagnostic.Severity.INFO
                        else -> Diagnostic.Severity.ERROR
                    },
                    location = SourceLocation(
                        path = relPath,
                        range = SourceRange(SourcePosition(zeroLine, zeroCol), SourcePosition(zeroEndLine, zeroEndCol)),
                    ),
                    code = "clojure.$type",
                    category = if (type.contains("syntax")) DiagnosticCategory.SYNTAX else DiagnosticCategory.TYPE_RESOLUTION,
                    evidence = DiagnosticEvidence.STRUCTURAL,
                    locationPrecision = DiagnosticLocationPrecision.EXACT_RANGE,
                ),
            )
        }
        return diagnostics
    }

    private fun runProcess(
        toolchain: ClojureToolchain,
        normalizedRoot: Path,
        args: List<String>,
        timeoutMs: Long,
        stdinContent: String? = null,
    ): Pair<Int, String>? {
        val builder = ProcessBuilder(args)
        builder.directory(normalizedRoot.toFile())
        toolchain.applyMinimalEnvironment(builder)
        builder.redirectErrorStream(true)
        val process = builder.start()
        var outputBytes = ByteArray(0)
        val reader = Thread { outputBytes = readBounded(process.inputStream, ClojureToolchain.MAX_OUTPUT_BYTES) }
        reader.isDaemon = true
        reader.start()

        if (stdinContent != null) {
            runCatching {
                process.outputStream.use { out ->
                    out.write(stdinContent.toByteArray(StandardCharsets.UTF_8))
                }
            }
        } else {
            runCatching { process.outputStream.close() }
        }

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return null
        }
        reader.join(2_000)
        return process.exitValue() to outputBytes.toString(StandardCharsets.UTF_8)
    }

    private fun timeoutDiagnostic(tool: String, timeoutMs: Long) = Diagnostic(
        message = "$tool timed out after ${timeoutMs}ms",
        severity = Diagnostic.Severity.ERROR,
        code = "clojure.analysisTimeout",
        category = DiagnosticCategory.SAFETY,
        evidence = DiagnosticEvidence.STRUCTURAL,
        locationPrecision = DiagnosticLocationPrecision.NONE,
    )

    private fun failedDiagnostic(tool: String, exitCode: Int, output: String) = Diagnostic(
        message = output.trim().take(1_024).ifEmpty { "$tool exited with code $exitCode" },
        severity = Diagnostic.Severity.ERROR,
        code = "clojure.analysisFailed",
        category = DiagnosticCategory.SAFETY,
        evidence = DiagnosticEvidence.STRUCTURAL,
        locationPrecision = DiagnosticLocationPrecision.NONE,
    )

    private fun toWorkspaceRelative(rawPath: String, normalizedRoot: Path): Path? {
        val parsed = runCatching { Path.of(rawPath) }.getOrNull() ?: return null
        return if (parsed.isAbsolute) {
            val norm = parsed.normalize()
            if (norm.startsWith(normalizedRoot)) normalizedRoot.relativize(norm) else null
        } else {
            val norm = parsed.normalize()
            if (norm.startsWith("..")) null else norm
        }
    }

    private fun defaultLineProvider(workspaceRoot: Path): (Path) -> List<String> = { rel ->
        val abs = workspaceRoot.resolve(rel).normalize()
        if (abs.startsWith(workspaceRoot) && Files.isRegularFile(abs)) {
            runCatching { Files.readAllLines(abs, StandardCharsets.UTF_8) }.getOrDefault(emptyList())
        } else {
            emptyList()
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
