package org.refactorkit.csharp

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

data class CSharpToolchainVersions(
    val dotnet: String?,
    val sdk: String?,
    val csharpLs: String?,
)

data class RoslynSdkLayout(
    val sdkVersion: String,
    val cscDll: Path,
    val referenceAssembliesDir: Path?,
)

/**
 * Explicitly configured C# / .NET toolchain (`dotnet`, Roslyn `csc.dll`, and
 * optional `csharp-ls`). Checks `PATH` plus portable `~/.dotnet/tools` and
 * `/usr/share/dotnet`, disables .NET telemetry, and forces English diagnostics
 * (`DOTNET_CLI_UI_LANGUAGE=en`, `LC_ALL=C`).
 */
data class CSharpToolchain(
    val dotnetExecutable: Path,
    val csharpLsExecutable: Path? = null,
    val roslynLayout: RoslynSdkLayout? = null,
) {
    init {
        validateExecutable("dotnet", dotnetExecutable)
        csharpLsExecutable?.let { validateExecutable("csharp-ls", it) }
    }

    fun probeVersions(timeoutMs: Long = DEFAULT_TIMEOUT_MS): CSharpToolchainVersions = CSharpToolchainVersions(
        dotnet = probeLine(dotnetExecutable, listOf("--version"), timeoutMs),
        sdk = roslynLayout?.sdkVersion,
        csharpLs = csharpLsExecutable?.let { probeLine(it, listOf("--version"), timeoutMs) },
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
        env["DOTNET_CLI_TELEMETRY_OPTOUT"] = "1"
        env["DOTNET_CLI_UI_LANGUAGE"] = "en"
        env["DOTNET_NOLOGO"] = "1"
        env["LC_ALL"] = "C"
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
            .firstOrNull { it.isNotBlank() }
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
        private val ALLOWED_ENV_KEYS = listOf("HOME", "PATH", "DOTNET_ROOT", "DOTNET_CLI_HOME")
        private val SDK_LINE_PATTERN = Regex("""^(\S+)\s+\[(.+)]\s*$""")

        fun fromPathOrNull(pathEnv: String? = System.getenv("PATH")): CSharpToolchain? {
            val dotnet = findInPath("dotnet", pathEnv) ?: return null
            val csharpLs = findInPath("csharp-ls", pathEnv)
            val roslyn = discoverRoslynLayout(dotnet)
            return CSharpToolchain(
                dotnetExecutable = dotnet,
                csharpLsExecutable = csharpLs,
                roslynLayout = roslyn,
            )
        }

        private fun discoverRoslynLayout(dotnet: Path): RoslynSdkLayout? {
            val builder = ProcessBuilder(dotnet.toString(), "--list-sdks")
            val env = builder.environment()
            env["DOTNET_CLI_TELEMETRY_OPTOUT"] = "1"
            env["DOTNET_CLI_UI_LANGUAGE"] = "en"
            env["LC_ALL"] = "C"
            builder.redirectErrorStream(true)
            val process = runCatching { builder.start() }.getOrNull() ?: return null
            if (!process.waitFor(10_000L, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                return null
            }
            if (process.exitValue() != 0) return null
            val output = process.inputStream.readNBytes(16_384).toString(StandardCharsets.UTF_8)
            val candidates = output.lineSequence()
                .mapNotNull { line -> SDK_LINE_PATTERN.matchEntire(line.trim()) }
                .mapNotNull { m ->
                    val version = m.groupValues[1]
                    val sdkBase = runCatching { Path.of(m.groupValues[2]) }.getOrNull() ?: return@mapNotNull null
                    val csc = sdkBase.resolve(version).resolve("Roslyn/bincore/csc.dll").normalize()
                    if (Files.isRegularFile(csc)) Triple(version, sdkBase, csc) else null
                }
                .toList()
            val chosen = candidates.lastOrNull() ?: return null
            val dotnetRoot = chosen.second.parent
            val refDir = dotnetRoot?.let { findReferenceAssembliesDir(it) }
            return RoslynSdkLayout(
                sdkVersion = chosen.first,
                cscDll = chosen.third,
                referenceAssembliesDir = refDir,
            )
        }

        private fun findReferenceAssembliesDir(dotnetRoot: Path): Path? {
            val packRoot = dotnetRoot.resolve("packs/Microsoft.NETCore.App.Ref")
            if (!Files.isDirectory(packRoot)) return null
            val versionDirs = runCatching {
                Files.list(packRoot).use { s -> s.filter(Files::isDirectory).sorted().toList() }
            }.getOrDefault(emptyList())
            for (verDir in versionDirs.asReversed()) {
                val refRoot = verDir.resolve("ref")
                if (!Files.isDirectory(refRoot)) continue
                val tfmDir = runCatching {
                    Files.list(refRoot).use { s -> s.filter(Files::isDirectory).sorted().toList() }
                }.getOrDefault(emptyList()).lastOrNull()
                if (tfmDir != null) return tfmDir.normalize()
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
            System.getenv("DOTNET_ROOT")?.takeIf { it.isNotBlank() }?.let {
                val base = runCatching { Path.of(it) }.getOrNull()
                if (base != null && base.isAbsolute) dirs.add(base)
            }
            System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let {
                dirs.add(Path.of(it, ".dotnet", "tools"))
                dirs.add(Path.of(it, ".dotnet"))
                dirs.add(Path.of(it, ".local", "bin"))
            }
            dirs.add(Path.of("/usr/share/dotnet"))
            dirs.add(Path.of("/usr/local/share/dotnet"))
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
