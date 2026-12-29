package org.refactorkit.python

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Explicitly configured Python interpreter (and optional `pyright` / `pyright-langserver`
 * executables) used for isolated stdlib `ast` parsing, type diagnostics, and semantic rename.
 * Never discovers project-local scripts or inherits project `PYTHONPATH`.
 */
data class PythonToolchain(
    val executable: Path,
    val pyrightExecutable: Path? = null,
    val pyrightLangServerExecutable: Path? = null,
    val ruffExecutable: Path? = null,
) {
    init {
        require(executable.isAbsolute) { "Python executable must be an absolute path: $executable" }
        require(Files.isRegularFile(executable) && Files.isExecutable(executable)) {
            "Python executable must be an existing regular executable file: $executable"
        }
        pyrightExecutable?.let {
            require(it.isAbsolute && Files.isRegularFile(it) && Files.isExecutable(it)) {
                "pyright executable must be an existing absolute regular executable file: $it"
            }
        }
        pyrightLangServerExecutable?.let {
            require(it.isAbsolute && Files.isRegularFile(it) && Files.isExecutable(it)) {
                "pyright-langserver executable must be an existing absolute regular executable file: $it"
            }
        }
        ruffExecutable?.let {
            require(it.isAbsolute && Files.isRegularFile(it) && Files.isExecutable(it)) {
                "ruff executable must be an existing absolute regular executable file: $it"
            }
        }
    }

    /**
     * Probes the interpreter's `sys.version_info` in isolated mode (`-I -S -B`)
     * with a cleared environment and bounded output. Returns `null` on failure
     * or timeout.
     */
    fun probeVersion(timeoutMs: Long = DEFAULT_TIMEOUT_MS): String? {
        val builder = ProcessBuilder(
            executable.toString(),
            "-I",
            "-S",
            "-B",
            "-c",
            "import sys; print('.'.join(map(str, sys.version_info[:3])))",
        )
        builder.environment().clear()
        val process = runCatching { builder.start() }.getOrNull() ?: return null
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return null
        }
        if (process.exitValue() != 0) return null
        val bytes = process.inputStream.readNBytes(MAX_VERSION_BYTES)
        val raw = bytes.toString(StandardCharsets.UTF_8).trim()
        return raw.takeIf { VERSION_PATTERN.matches(it) }
    }

    fun probePyrightVersion(timeoutMs: Long = DEFAULT_TIMEOUT_MS): String? {
        val pyright = pyrightExecutable ?: return null
        val builder = ProcessBuilder(pyright.toString(), "--version")
        val inherited = System.getenv()
        val env = builder.environment()
        env.clear()
        for (key in listOf("HOME", "PATH", "NODE_PATH")) {
            val value = inherited[key]
            if (!value.isNullOrBlank()) env[key] = value
        }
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

    fun probeRuffVersion(timeoutMs: Long = DEFAULT_TIMEOUT_MS): String? {
        val ruff = ruffExecutable ?: return null
        val builder = ProcessBuilder(ruff.toString(), "--version")
        builder.environment().clear()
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
            .firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 10_000L
        const val MAX_OUTPUT_BYTES: Int = 1 * 1024 * 1024
        const val MAX_SOURCE_BYTES: Int = 2 * 1024 * 1024
        private const val MAX_VERSION_BYTES: Int = 128
        private val VERSION_PATTERN = Regex("""\d+\.\d+\.\d+""")

        fun fromPathOrNull(pathEnv: String? = System.getenv("PATH")): PythonToolchain? {
            val python = findExecutable(listOf("python3", "python"), pathEnv, includeToolDir = false) ?: return null
            val pyright = findExecutable(listOf("pyright"), pathEnv, includeToolDir = true)
            val langServer = findExecutable(listOf("pyright-langserver"), pathEnv, includeToolDir = true)
            val ruff = findExecutable(listOf("ruff"), pathEnv, includeToolDir = true)
            return PythonToolchain(
                executable = python.toRealPath(),
                pyrightExecutable = pyright?.normalize(),
                pyrightLangServerExecutable = langServer?.normalize(),
                ruffExecutable = ruff?.normalize(),
            )
        }

        private fun findExecutable(names: List<String>, pathEnv: String?, includeToolDir: Boolean): Path? {
            val dirs = mutableListOf<Path>()
            if (!pathEnv.isNullOrBlank()) {
                val separator = System.getProperty("path.separator") ?: ":"
                for (entry in pathEnv.split(separator)) {
                    if (entry.isBlank()) continue
                    val base = runCatching { Path.of(entry) }.getOrNull() ?: continue
                    if (base.isAbsolute) dirs.add(base)
                }
            }
            if (includeToolDir) {
                val xdgData = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
                    ?.let { runCatching { Path.of(it) }.getOrNull() }
                    ?: System.getProperty("user.home")?.takeIf { it.isNotBlank() }
                        ?.let { runCatching { Path.of(it, ".local", "share") }.getOrNull() }
                if (xdgData != null && xdgData.isAbsolute) {
                    dirs.add(xdgData.resolve("refactorkit-tools/node_modules/.bin"))
                }
            }
            System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let {
                dirs.add(Path.of(it, ".local", "bin"))
            }
            dirs.add(Path.of("/usr/bin"))
            for (dir in dirs.distinct()) {
                for (name in names) {
                    val candidate = dir.resolve(name)
                    if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                        return candidate
                    }
                }
            }
            return null
        }
    }
}
