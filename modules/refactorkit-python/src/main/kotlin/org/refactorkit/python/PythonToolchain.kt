package org.refactorkit.python

import java.nio.file.Files
import java.nio.file.Path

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

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 10_000L
        const val MAX_OUTPUT_BYTES: Int = 1 * 1024 * 1024
        const val MAX_SOURCE_BYTES: Int = 2 * 1024 * 1024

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
