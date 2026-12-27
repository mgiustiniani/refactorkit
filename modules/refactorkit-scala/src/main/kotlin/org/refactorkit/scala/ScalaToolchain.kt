package org.refactorkit.scala

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

data class ScalaToolchainVersions(
    val scalac: String?,
    val scala: String?,
    val sbt: String?,
    val metals: String?,
)

/**
 * Explicitly configured Scala toolchain (`scalac`, `scala`, `sbt`, `metals`).
 * Checks `PATH` plus portable Coursier user bin directories
 * (`${XDG_DATA_HOME:-$HOME/.local/share}/coursier/bin`) so Scala 3 & Metals
 * are discovered reliably even under a restricted daemon `PATH`.
 */
data class ScalaToolchain(
    val scalacExecutable: Path,
    val scalaExecutable: Path? = null,
    val sbtExecutable: Path? = null,
    val metalsExecutable: Path? = null,
) {
    init {
        validateExecutable("scalac", scalacExecutable)
        scalaExecutable?.let { validateExecutable("scala", it) }
        sbtExecutable?.let { validateExecutable("sbt", it) }
        metalsExecutable?.let { validateExecutable("metals", it) }
    }

    fun probeVersions(timeoutMs: Long = DEFAULT_TIMEOUT_MS): ScalaToolchainVersions = ScalaToolchainVersions(
        scalac = probeLine(scalacExecutable, listOf("-version"), timeoutMs),
        scala = scalaExecutable?.let { probeLine(it, listOf("-version"), timeoutMs) },
        sbt = sbtExecutable?.let { "sbt" },
        metals = metalsExecutable?.let { probeLine(it, listOf("--version"), timeoutMs) },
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
        val line = process.inputStream.readNBytes(MAX_VERSION_BYTES)
            .toString(StandardCharsets.UTF_8)
            .lineSequence()
            .firstOrNull { it.isNotBlank() && !it.startsWith("Checking available") }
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
        const val DEFAULT_TIMEOUT_MS: Long = 30_000L
        const val MAX_OUTPUT_BYTES: Int = 2 * 1024 * 1024
        const val MAX_SOURCE_BYTES: Int = 2 * 1024 * 1024
        private const val MAX_VERSION_BYTES: Int = 1024
        private val ALLOWED_ENV_KEYS = listOf("HOME", "PATH", "JAVA_HOME", "COURSIER_CACHE")

        fun fromPathOrNull(pathEnv: String? = System.getenv("PATH")): ScalaToolchain? {
            val scalac = findInPath("scalac", pathEnv) ?: return null
            val scala = findInPath("scala", pathEnv)
            val sbt = findInPath("sbt", pathEnv)
            val metals = findInPath("metals", pathEnv)
            return ScalaToolchain(
                scalacExecutable = scalac,
                scalaExecutable = scala,
                sbtExecutable = sbt,
                metalsExecutable = metals,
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
            val xdgData = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Path.of(it) }.getOrNull() }
                ?: System.getProperty("user.home")?.takeIf { it.isNotBlank() }
                    ?.let { runCatching { Path.of(it, ".local", "share") }.getOrNull() }
            if (xdgData != null && xdgData.isAbsolute) {
                dirs.add(xdgData.resolve("coursier/bin"))
            }
            System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let {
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
