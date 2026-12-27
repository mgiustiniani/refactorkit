package org.refactorkit.swift

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

data class SwiftToolchainVersions(
    val swift: String?,
    val swiftc: String?,
    val sourceKitLsp: Boolean,
)

/**
 * Explicitly configured Swift toolchain (`swiftc`, `swift`, `sourcekit-lsp`).
 * Checks `PATH` plus portable user/system Swift install directories without
 * inheriting untrusted project build environment overrides.
 */
data class SwiftToolchain(
    val swiftcExecutable: Path,
    val swiftExecutable: Path? = null,
    val sourceKitLspExecutable: Path? = null,
) {
    init {
        validateExecutable("swiftc", swiftcExecutable)
        swiftExecutable?.let { validateExecutable("swift", it) }
        sourceKitLspExecutable?.let { validateExecutable("sourcekit-lsp", it) }
    }

    fun probeVersions(timeoutMs: Long = DEFAULT_TIMEOUT_MS): SwiftToolchainVersions = SwiftToolchainVersions(
        swift = swiftExecutable?.let { probeLine(it, "--version", timeoutMs) },
        swiftc = probeLine(swiftcExecutable, "--version", timeoutMs),
        sourceKitLsp = sourceKitLspExecutable != null,
    )

    internal fun applyMinimalEnvironment(builder: ProcessBuilder) {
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
    }

    private fun probeLine(executable: Path, arg: String, timeoutMs: Long): String? {
        val builder = ProcessBuilder(executable.toString(), arg)
        applyMinimalEnvironment(builder)
        builder.redirectErrorStream(true)
        val process = runCatching { builder.start() }.getOrNull() ?: return null
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return null
        }
        if (process.exitValue() != 0) return null
        return process.inputStream.readNBytes(MAX_VERSION_BYTES)
            .toString(StandardCharsets.UTF_8)
            .lineSequence()
            .firstOrNull { it.isNotBlank() }
            ?.trim()
    }

    private fun validateExecutable(name: String, path: Path) {
        require(path.isAbsolute) { "$name executable must be an absolute path: $path" }
        require(Files.isRegularFile(path) && Files.isExecutable(path)) {
            "$name executable must be an existing regular executable file: $path"
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 20_000L
        const val MAX_OUTPUT_BYTES: Int = 2 * 1024 * 1024
        const val MAX_SOURCE_BYTES: Int = 2 * 1024 * 1024
        private const val MAX_VERSION_BYTES: Int = 512
        private val ALLOWED_ENV_KEYS = listOf("HOME", "PATH")

        fun fromPathOrNull(pathEnv: String? = System.getenv("PATH")): SwiftToolchain? {
            val swiftc = findInPath("swiftc", pathEnv) ?: return null
            val swift = findInPath("swift", pathEnv)
            val lsp = findInPath("sourcekit-lsp", pathEnv)
            return SwiftToolchain(
                swiftcExecutable = swiftc,
                swiftExecutable = swift,
                sourceKitLspExecutable = lsp,
            )
        }

        private fun findInPath(name: String, pathEnv: String?): Path? {
            val dirs = mutableListOf<Path>()
            if (!pathEnv.isNullOrBlank()) {
                val sep = System.getProperty("path.separator") ?: ":"
                for (entry in pathEnv.split(sep)) {
                    if (entry.isBlank()) continue
                    val base = runCatching { Path.of(entry) }.getOrNull() ?: continue
                    if (base.isAbsolute) dirs.add(base)
                }
            }
            System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let {
                dirs.add(Path.of(it, ".local", "share", "swift", "usr", "bin"))
                dirs.add(Path.of(it, ".local", "bin"))
            }
            dirs.add(Path.of("/opt/swift/usr/bin"))
            dirs.add(Path.of("/usr/bin"))
            for (base in dirs.distinct()) {
                val candidate = base.resolve(name)
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate.normalize()
                }
            }
            return null
        }
    }
}
