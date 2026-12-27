package org.refactorkit.rust

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticCategory
import org.refactorkit.core.DiagnosticEvidence
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

data class CargoTarget(
    val name: String,
    val kinds: List<String>,
    val srcPath: Path,
    val edition: String,
)

data class CargoPackage(
    val name: String,
    val version: String,
    val edition: String,
    val manifestPath: Path,
    val targets: List<CargoTarget>,
)

data class CargoWorkspaceModel(
    val workspaceRoot: Path,
    val packages: List<CargoPackage>,
)

sealed interface CargoMetadataResult {
    data class Available(val model: CargoWorkspaceModel) : CargoMetadataResult
    data class Refused(val diagnostic: Diagnostic) : CargoMetadataResult
}

/**
 * Read-only Cargo workspace inspection (`cargo metadata --no-deps --offline`)
 * and compiler diagnostics (`cargo check --message-format=json --offline`).
 *
 * Uses `--offline` so analysis never performs implicit network fetches.
 */
object RustCargoWorkspace {
    private val json = Json { ignoreUnknownKeys = true }

    fun inspect(
        toolchain: RustToolchain,
        workspaceRoot: Path,
        timeoutMs: Long = RustToolchain.DEFAULT_TIMEOUT_MS,
    ): CargoMetadataResult {
        val cargo = toolchain.cargoExecutable
            ?: return refused("rust.cargoUnavailable", "cargo executable is not configured")
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val manifest = normalizedRoot.resolve("Cargo.toml")
        if (!Files.isRegularFile(manifest)) {
            return refused("rust.cargoManifestMissing", "No Cargo.toml found at $normalizedRoot")
        }
        val builder = ProcessBuilder(
            cargo.toString(),
            "metadata",
            "--no-deps",
            "--offline",
            "--format-version",
            "1",
            "--manifest-path",
            manifest.toString(),
        )
        builder.directory(normalizedRoot.toFile())
        toolchain.applyMinimalEnvironment(builder)
        val result = runProcess(builder, timeoutMs)
            ?: return refused("rust.cargoTimeout", "cargo metadata timed out after ${timeoutMs}ms")
        if (result.exitCode != 0) {
            return refused(
                "rust.cargoMetadataFailed",
                result.stderr.trim().take(1_024).ifEmpty { "cargo metadata exited with code ${result.exitCode}" },
            )
        }
        return decodeMetadata(result.stdout)
    }

    fun check(
        toolchain: RustToolchain,
        workspaceRoot: Path,
        timeoutMs: Long = 30_000L,
    ): List<Diagnostic> {
        val cargo = toolchain.cargoExecutable
            ?: return listOf(diagnostic("rust.cargoUnavailable", "cargo executable is not configured"))
        val normalizedRoot = workspaceRoot.toAbsolutePath().normalize()
        val manifest = normalizedRoot.resolve("Cargo.toml")
        if (!Files.isRegularFile(manifest)) {
            return listOf(diagnostic("rust.cargoManifestMissing", "No Cargo.toml found at $normalizedRoot"))
        }
        val builder = ProcessBuilder(
            cargo.toString(),
            "check",
            "--offline",
            "--all-targets",
            "--message-format=json-diagnostic-short",
            "--manifest-path",
            manifest.toString(),
        )
        builder.directory(normalizedRoot.toFile())
        toolchain.applyMinimalEnvironment(builder)
        val result = runProcess(builder, timeoutMs)
            ?: return listOf(diagnostic("rust.cargoTimeout", "cargo check timed out after ${timeoutMs}ms"))
        return decodeCargoCheckMessages(normalizedRoot, result.stdout, result.stderr, result.exitCode)
    }

    internal fun decodeMetadata(rawJson: String): CargoMetadataResult {
        val rootObj = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrElse {
            return refused("rust.cargoMetadataMalformed", "Failed to parse cargo metadata JSON: ${it.message}")
        }
        val wsRoot = rootObj["workspace_root"]?.jsonPrimitive?.content?.let(Path::of)?.normalize()
            ?: return refused("rust.cargoMetadataMalformed", "cargo metadata missing workspace_root")
        val packagesArray = rootObj["packages"] as? JsonArray
            ?: return refused("rust.cargoMetadataMalformed", "cargo metadata missing packages array")
        val packages = packagesArray.mapNotNull { entry ->
            val pkg = entry as? JsonObject ?: return@mapNotNull null
            val name = pkg["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val version = pkg["version"]?.jsonPrimitive?.content ?: "0.0.0"
            val edition = pkg["edition"]?.jsonPrimitive?.content ?: RustCompilerDiagnostics.DEFAULT_EDITION
            val manifestPath = pkg["manifest_path"]?.jsonPrimitive?.content?.let(Path::of)?.normalize()
                ?: return@mapNotNull null
            val targets = (pkg["targets"] as? JsonArray).orEmpty().mapNotNull { tEntry ->
                val tObj = tEntry as? JsonObject ?: return@mapNotNull null
                val tName = tObj["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val tSrc = tObj["src_path"]?.jsonPrimitive?.content?.let(Path::of)?.normalize() ?: return@mapNotNull null
                val tEdition = tObj["edition"]?.jsonPrimitive?.content ?: edition
                val kinds = (tObj["kind"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content }
                CargoTarget(name = tName, kinds = kinds, srcPath = tSrc, edition = tEdition)
            }
            CargoPackage(name = name, version = version, edition = edition, manifestPath = manifestPath, targets = targets)
        }
        return CargoMetadataResult.Available(CargoWorkspaceModel(workspaceRoot = wsRoot, packages = packages))
    }

    internal fun decodeCargoCheckMessages(
        workspaceRoot: Path,
        stdout: String,
        stderr: String,
        exitCode: Int,
    ): List<Diagnostic> {
        val diagnostics = mutableListOf<Diagnostic>()
        val fileCache = mutableMapOf<Path, String>()
        for (rawLine in stdout.lineSequence()) {
            val trimmed = rawLine.trim()
            if (!trimmed.startsWith("{")) continue
            val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: continue
            if (obj["reason"]?.jsonPrimitive?.content != "compiler-message") continue
            val messageObj = obj["message"] as? JsonObject ?: continue
            val primarySpan = (messageObj["spans"] as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.firstOrNull { it["is_primary"]?.jsonPrimitive?.content == "true" }
            val fileName = primarySpan?.get("file_name")?.jsonPrimitive?.content
            val logicalPath = fileName?.let(Path::of)?.normalize() ?: Path.of("Cargo.toml")
            val content = fileCache.getOrPut(logicalPath) {
                val abs = if (logicalPath.isAbsolute) logicalPath else workspaceRoot.resolve(logicalPath)
                if (Files.isRegularFile(abs)) runCatching { Files.readString(abs, StandardCharsets.UTF_8) }.getOrDefault("") else ""
            }
            diagnostics += RustCompilerDiagnostics.decodeJsonLines(messageObj.toString(), logicalPath, content, 0)
        }
        if (diagnostics.isEmpty() && exitCode != 0) {
            val detail = stderr.trim().take(1_024).ifEmpty { "cargo check exited with code $exitCode" }
            diagnostics += diagnostic("rust.cargoCheckFailed", detail)
        }
        return diagnostics
    }

    private data class ProcessOutput(val exitCode: Int, val stdout: String, val stderr: String)

    private fun runProcess(builder: ProcessBuilder, timeoutMs: Long): ProcessOutput? {
        val process = builder.start()
        var stdoutBytes = ByteArray(0)
        var stderrBytes = ByteArray(0)
        val outThread = Thread { stdoutBytes = readBounded(process.inputStream, RustToolchain.MAX_OUTPUT_BYTES * 2) }
        val errThread = Thread { stderrBytes = readBounded(process.errorStream, RustToolchain.MAX_OUTPUT_BYTES) }
        outThread.isDaemon = true
        errThread.isDaemon = true
        outThread.start()
        errThread.start()
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return null
        }
        outThread.join(2_000)
        errThread.join(2_000)
        return ProcessOutput(
            exitCode = process.exitValue(),
            stdout = stdoutBytes.toString(StandardCharsets.UTF_8),
            stderr = stderrBytes.toString(StandardCharsets.UTF_8),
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

    private fun refused(code: String, message: String) = CargoMetadataResult.Refused(diagnostic(code, message))

    private fun diagnostic(code: String, message: String) = Diagnostic(
        message = message,
        severity = Diagnostic.Severity.ERROR,
        code = code,
        evidence = DiagnosticEvidence.COMPILER,
        category = DiagnosticCategory.SAFETY,
    )
}
