package org.refactorkit.groovy

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

data class GroovyToolchainVersions(
    val groovyc: String?,
    val groovy: String?,
)

/**
 * Explicitly configured Groovy toolchain (`groovyc`, `groovy`).
 * Checks `PATH` plus portable user/system directories and injects `HOME` / `JAVA_HOME`
 * fallbacks so `groovyc` works reliably even under a restricted daemon `PATH`.
 */
data class GroovyToolchain(
    val groovycExecutable: Path,
    val groovyExecutable: Path? = null,
) {
    init {
        validateExecutable("groovyc", groovycExecutable)
        groovyExecutable?.let { validateExecutable("groovy", it) }
    }

    fun probeVersions(timeoutMs: Long = DEFAULT_TIMEOUT_MS): GroovyToolchainVersions = GroovyToolchainVersions(
        groovyc = probeLine(groovycExecutable, listOf("--version"), timeoutMs),
        groovy = groovyExecutable?.let { probeLine(it, listOf("--version"), timeoutMs) },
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
        if (env["JAVA_HOME"].isNullOrBlank()) {
            System.getProperty("java.home")?.takeIf { it.isNotBlank() }?.let { env["JAVA_HOME"] = it }
        }
    }

    private fun probeLine(executable: Path, args: List<String>, timeoutMs: Long): String? {
        val builder = ProcessBuilder(listOf(executable.toString()) + args)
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
            .firstOrNull { it.isNotBlank() && !it.startsWith("Picked up ") }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun validateExecutable(name: String, path: Path) {
        require(path.isAbsolute) { "$name executable must be an absolute path: $path" }
        require(Files.isRegularFile(path) && Files.isExecutable(path)) {
            "$name executable must be an existing regular executable file: $path"
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 30_000L
        const val MAX_OUTPUT_BYTES: Int = 2 * 1024 * 1024
        const val MAX_SOURCE_BYTES: Int = 2 * 1024 * 1024
        private const val MAX_VERSION_BYTES: Int = 1024
        private val ALLOWED_ENV_KEYS = listOf("HOME", "PATH", "JAVA_HOME", "GROOVY_HOME")

        fun fromPathOrNull(pathEnv: String? = System.getenv("PATH")): GroovyToolchain? {
            val groovyc = findInPath("groovyc", pathEnv) ?: return null
            val groovy = findInPath("groovy", pathEnv)
            return GroovyToolchain(
                groovycExecutable = groovyc,
                groovyExecutable = groovy,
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
            System.getenv("GROOVY_HOME")?.takeIf { it.isNotBlank() }?.let {
                val base = runCatching { Path.of(it, "bin") }.getOrNull()
                if (base != null && base.isAbsolute) dirs.add(base)
            }
            System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let {
                dirs.add(Path.of(it, ".sdkman", "candidates", "groovy", "current", "bin"))
                dirs.add(Path.of(it, ".local", "bin"))
            }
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
