package org.refactorkit.go

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

data class GoToolchainVersions(
    val go: String?,
    val gopls: String?,
)

/**
 * Explicitly configured Go toolchain (`go`, `gofmt`, `gopls`).
 * Forces `GOPROXY=off` and `GOTOOLCHAIN=local` so compiler/diagnostics invocations
 * never download modules or toolchains from the network.
 */
data class GoToolchain(
    val goExecutable: Path,
    val gofmtExecutable: Path? = null,
    val goplsExecutable: Path? = null,
) {
    init {
        validateExecutable("go", goExecutable)
        gofmtExecutable?.let { validateExecutable("gofmt", it) }
        goplsExecutable?.let { validateExecutable("gopls", it) }
    }

    fun probeVersions(timeoutMs: Long = DEFAULT_TIMEOUT_MS): GoToolchainVersions = GoToolchainVersions(
        go = probeLine(goExecutable, listOf("version"), timeoutMs),
        gopls = goplsExecutable?.let { probeLine(it, listOf("version"), timeoutMs) },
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
        env["GOPROXY"] = "off"
        env["GOTOOLCHAIN"] = "local"
    }

    private fun probeLine(executable: Path, args: List<String>, timeoutMs: Long): String? {
        val builder = ProcessBuilder(listOf(executable.toString()) + args)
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
        const val DEFAULT_TIMEOUT_MS: Long = 20_000L
        const val MAX_OUTPUT_BYTES: Int = 2 * 1024 * 1024
        const val MAX_SOURCE_BYTES: Int = 2 * 1024 * 1024
        private const val MAX_VERSION_BYTES: Int = 512
        private val ALLOWED_ENV_KEYS = listOf("HOME", "PATH", "GOROOT", "GOPATH", "GOMODCACHE", "GOCACHE")

        fun fromPathOrNull(pathEnv: String? = System.getenv("PATH")): GoToolchain? {
            val go = findInPath("go", pathEnv) ?: return null
            val gofmt = findInPath("gofmt", pathEnv)
            val gopls = findInPath("gopls", pathEnv)
            return GoToolchain(
                goExecutable = go,
                gofmtExecutable = gofmt,
                goplsExecutable = gopls,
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
            System.getenv("GOPATH")?.takeIf { it.isNotBlank() }?.let {
                runCatching { Path.of(it, "bin") }.getOrNull()?.takeIf(Path::isAbsolute)?.let(dirs::add)
            }
            System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let {
                dirs.add(Path.of(it, "go", "bin"))
            }
            dirs.add(Path.of("/usr/local/go/bin"))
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
