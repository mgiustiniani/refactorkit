package org.refactorkit.clojure

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

data class ClojureToolchainVersions(
    val clojure: String?,
    val cljKondo: String?,
    val clojureLsp: String?,
)

/**
 * Explicitly configured Clojure toolchain (`clojure` + `clojure-tools-*.jar`,
 * optional `clj-kondo`, optional `clojure-lsp`). Discovers `clojure-tools.jar`
 * from the installed Clojure CLI so offline `*read-eval* false` syntax checks
 * run without downloading dependencies or writing into `$HOME`.
 */
data class ClojureToolchain(
    val clojureExecutable: Path? = null,
    val javaExecutable: Path? = null,
    val clojureToolsJar: Path? = null,
    val cljKondoExecutable: Path? = null,
    val clojureLspExecutable: Path? = null,
) {
    init {
        clojureExecutable?.let { validateExecutable("clojure", it) }
        javaExecutable?.let { validateExecutable("java", it) }
        clojureToolsJar?.let {
            require(it.isAbsolute && Files.isRegularFile(it)) {
                "clojure-tools jar must be an existing absolute file: $it"
            }
        }
        cljKondoExecutable?.let { validateExecutable("clj-kondo", it) }
        clojureLspExecutable?.let { validateExecutable("clojure-lsp", it) }
        require(cljKondoExecutable != null || (javaExecutable != null && clojureToolsJar != null)) {
            "ClojureToolchain requires either clj-kondo or (java + clojure-tools jar)"
        }
    }

    fun probeVersions(timeoutMs: Long = DEFAULT_TIMEOUT_MS): ClojureToolchainVersions = ClojureToolchainVersions(
        clojure = clojureExecutable?.let { probeLine(it, listOf("--version"), timeoutMs) },
        cljKondo = cljKondoExecutable?.let { probeLine(it, listOf("--version"), timeoutMs) },
        clojureLsp = clojureLspExecutable?.let { probeLine(it, listOf("--version"), timeoutMs) },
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
        private val ALLOWED_ENV_KEYS = listOf("HOME", "PATH", "JAVA_HOME")
        private val INSTALL_DIR_PATTERN = Regex("""^install_dir=(.+)$""")

        fun fromPathOrNull(pathEnv: String? = System.getenv("PATH")): ClojureToolchain? {
            val clojure = findInPath("clojure", pathEnv) ?: findInPath("clj", pathEnv)
            val cljKondo = findInPath("clj-kondo", pathEnv)
            val clojureLsp = findInPath("clojure-lsp", pathEnv)
            val java = findJava(pathEnv)
            val toolsJar = findClojureToolsJar(clojure)
            if (cljKondo == null && (java == null || toolsJar == null)) return null
            return ClojureToolchain(
                clojureExecutable = clojure,
                javaExecutable = java,
                clojureToolsJar = toolsJar,
                cljKondoExecutable = cljKondo,
                clojureLspExecutable = clojureLsp,
            )
        }

        private fun findJava(pathEnv: String?): Path? {
            val fromProp = System.getProperty("java.home")?.takeIf { it.isNotBlank() }
                ?.let { Path.of(it, "bin", "java").normalize() }
            if (fromProp != null && Files.isRegularFile(fromProp) && Files.isExecutable(fromProp)) return fromProp
            val fromEnv = System.getenv("JAVA_HOME")?.takeIf { it.isNotBlank() }
                ?.let { Path.of(it, "bin", "java").normalize() }
            if (fromEnv != null && Files.isRegularFile(fromEnv) && Files.isExecutable(fromEnv)) return fromEnv
            return findInPath("java", pathEnv)
        }

        private fun findClojureToolsJar(clojureScript: Path?): Path? {
            val candidateDirs = mutableListOf<Path>()
            if (clojureScript != null && Files.isRegularFile(clojureScript)) {
                val lines = runCatching { Files.readAllLines(clojureScript, StandardCharsets.UTF_8).take(40) }
                    .getOrDefault(emptyList())
                for (line in lines) {
                    val match = INSTALL_DIR_PATTERN.matchEntire(line.trim()) ?: continue
                    val rawDir = match.groupValues[1].trim().trim('"', '\'')
                    runCatching { Path.of(rawDir, "libexec") }.getOrNull()
                        ?.takeIf { it.isAbsolute }
                        ?.let(candidateDirs::add)
                }
            }
            candidateDirs.add(Path.of("/usr/share/clojure/libexec"))
            candidateDirs.add(Path.of("/usr/local/lib/clojure/libexec"))
            candidateDirs.add(Path.of("/opt/homebrew/Cellar/clojure"))
            for (dir in candidateDirs.distinct()) {
                if (!Files.isDirectory(dir)) continue
                val jar = runCatching {
                    Files.list(dir).use { stream ->
                        stream.filter {
                            Files.isRegularFile(it) &&
                                it.fileName.toString().startsWith("clojure-tools-") &&
                                it.fileName.toString().endsWith(".jar")
                        }.sorted().toList().lastOrNull()
                    }
                }.getOrNull()
                if (jar != null) return jar.normalize()
            }
            return null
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
                dirs.add(Path.of(it, ".local", "bin"))
                dirs.add(Path.of(it, "bin"))
            }
            dirs.add(Path.of("/usr/local/bin"))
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
