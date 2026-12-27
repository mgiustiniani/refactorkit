package org.refactorkit.rust

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

data class RustToolchainVersions(
    val rustc: String?,
    val cargo: String?,
    val rustfmt: String?,
    val rustAnalyzer: String?,
)

/**
 * Explicitly configured Rust toolchain binaries.
 *
 * Preserves only `HOME`, `RUSTUP_HOME`, `CARGO_HOME`, and `PATH` so `rustup`
 * shims can resolve the active installed toolchain without inheriting project
 * `RUSTFLAGS`, linker overrides, or arbitrary environment state.
 */
data class RustToolchain(
    val rustcExecutable: Path,
    val cargoExecutable: Path? = null,
    val rustfmtExecutable: Path? = null,
    val rustAnalyzerExecutable: Path? = null,
) {
    init {
        validateExecutable("rustc", rustcExecutable)
        cargoExecutable?.let { validateExecutable("cargo", it) }
        rustfmtExecutable?.let { validateExecutable("rustfmt", it) }
        rustAnalyzerExecutable?.let { validateExecutable("rust-analyzer", it) }
    }

    fun probeVersions(timeoutMs: Long = DEFAULT_TIMEOUT_MS): RustToolchainVersions = RustToolchainVersions(
        rustc = probeLine(rustcExecutable, "--version", timeoutMs),
        cargo = cargoExecutable?.let { probeLine(it, "--version", timeoutMs) },
        rustfmt = rustfmtExecutable?.let { probeLine(it, "--version", timeoutMs) },
        rustAnalyzer = rustAnalyzerExecutable?.let { probeLine(it, "--version", timeoutMs) },
    )

    internal fun applyMinimalEnvironment(builder: ProcessBuilder) {
        val inherited = System.getenv()
        val env = builder.environment()
        env.clear()
        for (key in ALLOWED_ENV_KEYS) {
            val value = inherited[key]
            if (!value.isNullOrBlank()) {
                env[key] = value
            }
        }
        if (env["HOME"].isNullOrBlank()) {
            System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { env["HOME"] = it }
        }
    }

    private fun probeLine(executable: Path, arg: String, timeoutMs: Long): String? {
        val builder = ProcessBuilder(executable.toString(), arg)
        applyMinimalEnvironment(builder)
        val process = runCatching { builder.start() }.getOrNull() ?: return null
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return null
        }
        if (process.exitValue() != 0) return null
        val line = process.inputStream.readNBytes(MAX_VERSION_BYTES)
            .toString(StandardCharsets.UTF_8)
            .lineSequence()
            .firstOrNull()
            ?.trim()
        return line?.takeIf { it.isNotEmpty() }
    }

    private fun validateExecutable(name: String, path: Path) {
        require(path.isAbsolute) { "$name executable must be an absolute path: $path" }
        require(Files.isRegularFile(path) && Files.isExecutable(path)) {
            "$name executable must be an existing regular executable file: $path"
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 15_000L
        const val MAX_OUTPUT_BYTES: Int = 1 * 1024 * 1024
        const val MAX_SOURCE_BYTES: Int = 2 * 1024 * 1024
        private const val MAX_VERSION_BYTES: Int = 512
        private val ALLOWED_ENV_KEYS = listOf("HOME", "RUSTUP_HOME", "CARGO_HOME", "PATH")

        fun fromPathOrNull(pathEnv: String? = System.getenv("PATH")): RustToolchain? {
            val rustc = findInPath("rustc", pathEnv) ?: return null
            val cargo = findInPath("cargo", pathEnv)
            val rustfmt = findInPath("rustfmt", pathEnv)
            // rust-analyzer on rustup systems may exist as a shim that fails until the component is installed.
            val analyzer = findInPath("rust-analyzer", pathEnv)?.takeIf { probeExists(it) }
            return RustToolchain(
                rustcExecutable = rustc,
                cargoExecutable = cargo,
                rustfmtExecutable = rustfmt,
                rustAnalyzerExecutable = analyzer,
            )
        }

        private fun findInPath(name: String, pathEnv: String?): Path? {
            val dirs = mutableListOf<Path>()
            if (!pathEnv.isNullOrBlank()) {
                val separator = System.getProperty("path.separator") ?: ":"
                for (dir in pathEnv.split(separator)) {
                    if (dir.isBlank()) continue
                    val base = runCatching { Path.of(dir) }.getOrNull() ?: continue
                    if (base.isAbsolute) dirs.add(base)
                }
            }
            val cargoHome = System.getenv("CARGO_HOME")?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Path.of(it, "bin") }.getOrNull() }
                ?: System.getProperty("user.home")?.takeIf { it.isNotBlank() }
                    ?.let { runCatching { Path.of(it, ".cargo", "bin") }.getOrNull() }
            if (cargoHome != null && cargoHome.isAbsolute) dirs.add(cargoHome)
            for (base in dirs) {
                val candidate = base.resolve(name)
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate.normalize()
                }
            }
            return null
        }

        private fun probeExists(executable: Path): Boolean {
            val builder = ProcessBuilder(executable.toString(), "--version")
            val inherited = System.getenv()
            val env = builder.environment()
            env.clear()
            for (key in ALLOWED_ENV_KEYS) {
                val value = inherited[key]
                if (!value.isNullOrBlank()) env[key] = value
            }
            if (env["HOME"].isNullOrBlank()) {
                System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { env["HOME"] = it }
            }
            builder.redirectErrorStream(true)
            val process = runCatching { builder.start() }.getOrNull() ?: return false
            val finished = process.waitFor(3_000L, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return false
            }
            return process.exitValue() == 0
        }
    }
}
