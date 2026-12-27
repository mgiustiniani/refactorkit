package org.refactorkit.python

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Explicitly configured Python interpreter used for read-only stdlib `ast` parsing.
 * Never discovers project-local scripts or inherits project `PYTHONPATH`.
 */
data class PythonToolchain(val executable: Path) {
    init {
        require(executable.isAbsolute) { "Python executable must be an absolute path: $executable" }
        require(Files.isRegularFile(executable) && Files.isExecutable(executable)) {
            "Python executable must be an existing regular executable file: $executable"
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

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 10_000L
        const val MAX_OUTPUT_BYTES: Int = 1 * 1024 * 1024
        const val MAX_SOURCE_BYTES: Int = 2 * 1024 * 1024
        private const val MAX_VERSION_BYTES: Int = 128
        private val VERSION_PATTERN = Regex("""\d+\.\d+\.\d+""")

        fun fromPathOrNull(pathEnv: String? = System.getenv("PATH")): PythonToolchain? {
            val raw = pathEnv ?: return null
            val separator = System.getProperty("path.separator") ?: ":"
            for (dir in raw.split(separator)) {
                if (dir.isBlank()) continue
                val base = runCatching { Path.of(dir) }.getOrNull() ?: continue
                if (!base.isAbsolute) continue
                for (name in listOf("python3", "python")) {
                    val candidate = base.resolve(name)
                    if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                        return PythonToolchain(candidate.toRealPath())
                    }
                }
            }
            return null
        }
    }
}
