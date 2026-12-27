package org.refactorkit.python

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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

data class PyrightAnalysisResult(
    val pyrightVersion: String?,
    val filesAnalyzed: Int,
    val diagnostics: List<Diagnostic>,
)

/**
 * Type-checked Python diagnostics powered by `pyright --outputjson`.
 *
 * Read-only: never modifies workspace files or executes analysed Python code.
 * Emits exact 0-based UTF-16 ranges and rule identifiers (e.g.
 * `reportArgumentType`, `reportUndefinedVariable`).
 */
object PyrightDiagnostics {
    private val json = Json { ignoreUnknownKeys = true }
    private val allowedEnvKeys = listOf("HOME", "PATH", "NODE_PATH")

    fun analyzeWorkspace(
        pyrightExecutable: Path,
        workspaceRoot: Path,
        pythonExecutable: Path? = null,
        timeoutMs: Long = 30_000L,
    ): PyrightAnalysisResult {
        require(pyrightExecutable.isAbsolute && Files.isRegularFile(pyrightExecutable) && Files.isExecutable(pyrightExecutable)) {
            "pyright executable must be an existing absolute regular executable file: $pyrightExecutable"
        }
        val root = workspaceRoot.toAbsolutePath().normalize()
        val args = mutableListOf(pyrightExecutable.toString(), "--outputjson")
        if (pythonExecutable != null) {
            require(pythonExecutable.isAbsolute && Files.isRegularFile(pythonExecutable)) {
                "python executable must be an existing absolute regular file: $pythonExecutable"
            }
            args += "--pythonpath"
            args += pythonExecutable.toString()
        }
        args += root.toString()

        val builder = ProcessBuilder(args)
        builder.directory(root.toFile())
        val inherited = System.getenv()
        val env = builder.environment()
        env.clear()
        for (key in allowedEnvKeys) {
            val value = inherited[key]
            if (!value.isNullOrBlank()) env[key] = value
        }
        env["PYTHONNOUSERSITE"] = "1"

        val process = builder.start()
        var stdoutBytes = ByteArray(0)
        var stderrBytes = ByteArray(0)
        val outThread = Thread { stdoutBytes = readBounded(process.inputStream, MAX_OUTPUT_BYTES) }
        val errThread = Thread { stderrBytes = readBounded(process.errorStream, MAX_OUTPUT_BYTES) }
        outThread.isDaemon = true
        errThread.isDaemon = true
        outThread.start()
        errThread.start()

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return PyrightAnalysisResult(
                pyrightVersion = null,
                filesAnalyzed = 0,
                diagnostics = listOf(
                    Diagnostic(
                        message = "pyright analysis timed out after ${timeoutMs}ms",
                        severity = Diagnostic.Severity.ERROR,
                        code = "python.pyrightTimeout",
                        evidence = DiagnosticEvidence.COMPILER,
                        category = DiagnosticCategory.SAFETY,
                    ),
                ),
            )
        }
        outThread.join(2_000)
        errThread.join(2_000)

        val stdoutText = stdoutBytes.toString(StandardCharsets.UTF_8)
        // pyright exits 1 when type errors are reported; only treat non-JSON output as failure.
        return decodeOutput(root, stdoutText, stderrBytes.toString(StandardCharsets.UTF_8), process.exitValue())
    }

    internal fun decodeOutput(
        workspaceRoot: Path,
        stdout: String,
        stderr: String,
        exitCode: Int,
    ): PyrightAnalysisResult {
        val obj = runCatching { json.parseToJsonElement(stdout).jsonObject }.getOrElse {
            val detail = stderr.trim().take(1_024).ifEmpty { "pyright exited with code $exitCode and non-JSON output" }
            return PyrightAnalysisResult(
                pyrightVersion = null,
                filesAnalyzed = 0,
                diagnostics = listOf(
                    Diagnostic(
                        message = detail,
                        severity = Diagnostic.Severity.ERROR,
                        code = "python.pyrightFailed",
                        evidence = DiagnosticEvidence.COMPILER,
                        category = DiagnosticCategory.SAFETY,
                    ),
                ),
            )
        }
        val version = obj["version"]?.jsonPrimitive?.content
        val filesAnalyzed = (obj["summary"] as? JsonObject)?.get("filesAnalyzed")?.jsonPrimitive?.intOrNull ?: 0
        val rawDiags = (obj["generalDiagnostics"] as? JsonArray).orEmpty()
        val diagnostics = rawDiags.mapNotNull { entry ->
            val d = entry as? JsonObject ?: return@mapNotNull null
            val message = d["message"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val severity = when (d["severity"]?.jsonPrimitive?.content) {
                "error" -> Diagnostic.Severity.ERROR
                "warning" -> Diagnostic.Severity.WARNING
                else -> Diagnostic.Severity.INFO
            }
            val rule = d["rule"]?.jsonPrimitive?.content ?: "python.pyright"
            val filePath = d["file"]?.jsonPrimitive?.content?.let { raw ->
                val abs = Path.of(raw).normalize()
                if (abs.startsWith(workspaceRoot)) workspaceRoot.relativize(abs) else abs
            }
            val rangeObj = d["range"] as? JsonObject
            val startObj = rangeObj?.get("start") as? JsonObject
            val endObj = rangeObj?.get("end") as? JsonObject
            val location = if (filePath != null && startObj != null && endObj != null) {
                val sLine = (startObj["line"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)
                val sChar = (startObj["character"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)
                val eLine = (endObj["line"]?.jsonPrimitive?.intOrNull ?: sLine).coerceAtLeast(sLine)
                val eCharRaw = (endObj["character"]?.jsonPrimitive?.intOrNull ?: sChar).coerceAtLeast(0)
                val eChar = if (eLine == sLine && eCharRaw < sChar) sChar else eCharRaw
                SourceLocation(filePath, SourceRange(SourcePosition(sLine, sChar), SourcePosition(eLine, eChar)))
            } else {
                null
            }
            Diagnostic(
                message = message,
                severity = severity,
                location = location,
                code = rule,
                evidence = DiagnosticEvidence.COMPILER,
                category = DiagnosticCategory.TYPE_RESOLUTION,
                locationPrecision = if (location != null) DiagnosticLocationPrecision.EXACT_RANGE else DiagnosticLocationPrecision.NONE,
            )
        }
        return PyrightAnalysisResult(
            pyrightVersion = version,
            filesAnalyzed = filesAnalyzed,
            diagnostics = diagnostics,
        )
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

    private const val MAX_OUTPUT_BYTES: Int = 4 * 1024 * 1024
}
