package org.refactorkit.cpp

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

data class CppToolchainVersions(
    val clang: String?,
    val clangxx: String?,
    val clangd: String?,
    val clangFormat: String?,
)

/**
 * Explicitly configured Clang C/C++ toolchain (`clang`, `clang++`, `clangd`,
 * `clang-format`). Preserves only minimal `HOME` and `PATH` environment variables
 * so compiler invocations never inherit untrusted project build overrides.
 */
data class CppToolchain(
    val clangExecutable: Path,
    val clangxxExecutable: Path,
    val clangdExecutable: Path? = null,
    val clangFormatExecutable: Path? = null,
) {
    init {
        validateExecutable("clang", clangExecutable)
        validateExecutable("clang++", clangxxExecutable)
        clangdExecutable?.let { validateExecutable("clangd", it) }
        clangFormatExecutable?.let { validateExecutable("clang-format", it) }
    }

    fun compilerFor(family: CppDialectFamily): Path = when (family) {
        CppDialectFamily.C, CppDialectFamily.OBJC -> clangExecutable
        CppDialectFamily.CPP, CppDialectFamily.OBJCXX -> clangxxExecutable
    }

    fun probeVersions(timeoutMs: Long = DEFAULT_TIMEOUT_MS): CppToolchainVersions = CppToolchainVersions(
        clang = probeLine(clangExecutable, "--version", timeoutMs),
        clangxx = probeLine(clangxxExecutable, "--version", timeoutMs),
        clangd = clangdExecutable?.let { probeLine(it, "--version", timeoutMs) },
        clangFormat = clangFormatExecutable?.let { probeLine(it, "--version", timeoutMs) },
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
        const val MAX_OUTPUT_BYTES: Int = 2 * 1024 * 1024
        const val MAX_SOURCE_BYTES: Int = 2 * 1024 * 1024
        private const val MAX_VERSION_BYTES: Int = 512
        private val ALLOWED_ENV_KEYS = listOf("HOME", "PATH")

        fun fromPathOrNull(pathEnv: String? = System.getenv("PATH")): CppToolchain? {
            val clang = findInPath("clang", pathEnv) ?: return null
            val clangxx = findInPath("clang++", pathEnv) ?: return null
            val clangd = findInPath("clangd", pathEnv)
            val clangFormat = findInPath("clang-format", pathEnv)
            return CppToolchain(
                clangExecutable = clang,
                clangxxExecutable = clangxx,
                clangdExecutable = clangd,
                clangFormatExecutable = clangFormat,
            )
        }

        private fun findInPath(name: String, pathEnv: String?): Path? {
            val dirs = mutableListOf<Path>()
            if (!pathEnv.isNullOrBlank()) {
                val separator = System.getProperty("path.separator") ?: ":"
                for (entry in pathEnv.split(separator)) {
                    if (entry.isBlank()) continue
                    val base = runCatching { Path.of(entry) }.getOrNull() ?: continue
                    if (base.isAbsolute) dirs.add(base)
                }
            }
            for (fallback in listOf("/usr/bin", "/usr/local/bin")) {
                dirs.add(Path.of(fallback))
            }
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
