package org.refactorkit.typescript

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.streams.asSequence

/**
 * Zero-configuration discovery of a safe external Node.js (>= 18) runtime and
 * TypeScript compiler package (`typescript/lib/typescript.js`) for managed
 * TypeScript / JavaScript editor assistance, hierarchical navigation, and
 * WAL-gated refactorings.
 *
 * Discovery inspects manifests and regular files without executing package
 * scripts, package managers, or untrusted workspace code.
 */
data class TypeScriptAutoToolchain(
    val nodeExecutable: Path,
    val typeScriptPackageRoot: Path,
    val compilerJs: Path,
    val tscEntrypoint: Path?,
    val nodeVersion: String,
    val typeScriptVersion: String,
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 25_000L
        const val MINIMUM_NODE_MAJOR = 18
        const val MINIMUM_TYPESCRIPT_MAJOR = 4

        val MANAGED_EXTENSIONS: Set<String> = setOf(
            "ts", "tsx", "mts", "cts",
            "js", "jsx", "mjs", "cjs",
        )

        private val JSON = Json { ignoreUnknownKeys = true }

        fun isManagedSourcePath(path: Path): Boolean {
            val name = path.fileName?.toString()?.lowercase() ?: return false
            val ext = name.substringAfterLast('.', "")
            return ext in MANAGED_EXTENSIONS
        }

        fun discover(workspaceRoot: Path? = null): TypeScriptAutoToolchain? {
            val node = discoverNodeExecutable() ?: return null
            val nodeVer = probeNodeVersion(node) ?: return null
            val nodeMajor = parseMajor(nodeVer.removePrefix("v")) ?: return null
            if (nodeMajor < MINIMUM_NODE_MAJOR) return null

            val tsPkg = discoverTypeScriptPackage(workspaceRoot) ?: return null
            return TypeScriptAutoToolchain(
                nodeExecutable = node,
                typeScriptPackageRoot = tsPkg.root,
                compilerJs = tsPkg.compilerJs,
                tscEntrypoint = tsPkg.tscEntrypoint,
                nodeVersion = nodeVer.removePrefix("v"),
                typeScriptVersion = tsPkg.version,
            )
        }

        private data class DiscoveredTsPackage(
            val root: Path,
            val compilerJs: Path,
            val tscEntrypoint: Path?,
            val version: String,
        )

        private fun discoverNodeExecutable(): Path? {
            val candidates = LinkedHashSet<Path>()
            System.getenv("REFACTORKIT_NODE_EXECUTABLE")
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Path.of(it) }.getOrNull() }
                ?.let(candidates::add)

            val pathEnv = System.getenv("PATH").orEmpty()
            for (entry in pathEnv.split(File.pathSeparator)) {
                if (entry.isBlank()) continue
                runCatching { Path.of(entry).resolve("node") }.getOrNull()?.let(candidates::add)
            }

            val home = System.getProperty("user.home")?.let { runCatching { Path.of(it) }.getOrNull() }
            if (home != null) {
                val piNodeRoot = home.resolve(".local/share/pi-node")
                if (Files.isDirectory(piNodeRoot)) {
                    runCatching {
                        Files.list(piNodeRoot).use { stream ->
                            stream.asSequence()
                                .sortedDescending()
                                .map { it.resolve("bin/node") }
                                .forEach(candidates::add)
                        }
                    }
                }
                candidates.add(home.resolve(".nvm/current/bin/node"))
                candidates.add(home.resolve(".volta/bin/node"))
            }

            candidates.add(Path.of("/usr/bin/node"))
            candidates.add(Path.of("/usr/sbin/node"))
            candidates.add(Path.of("/usr/local/bin/node"))
            candidates.add(Path.of("/opt/homebrew/bin/node"))

            return candidates.firstOrNull { candidate ->
                runCatching {
                    val real = candidate.toRealPath()
                    Files.isRegularFile(real) && Files.isExecutable(real)
                }.getOrDefault(false)
            }?.let { runCatching { it.toRealPath() }.getOrNull() }
        }

        private fun discoverTypeScriptPackage(workspaceRoot: Path?): DiscoveredTsPackage? {
            val roots = LinkedHashSet<Path>()
            System.getenv("REFACTORKIT_TYPESCRIPT_PACKAGE")
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Path.of(it) }.getOrNull() }
                ?.let(roots::add)

            if (workspaceRoot != null) {
                val normalizedWorkspace = workspaceRoot.toAbsolutePath().normalize()
                val wsTs = normalizedWorkspace.resolve("node_modules/typescript")
                if (Files.isDirectory(wsTs)) {
                    roots.add(wsTs)
                }
            }

            val home = System.getProperty("user.home")?.let { runCatching { Path.of(it) }.getOrNull() }
            if (home != null) {
                roots.add(home.resolve(".local/share/refactorkit-tools/node_modules/typescript"))
                roots.add(home.resolve(".local/share/pnpm/global/5/node_modules/typescript"))
            }

            roots.add(Path.of("/usr/lib/node_modules/typescript"))
            roots.add(Path.of("/usr/local/lib/node_modules/typescript"))
            roots.add(Path.of("/opt/homebrew/lib/node_modules/typescript"))

            for (candidate in roots) {
                val validated = validateTypeScriptPackage(candidate)
                if (validated != null) return validated
            }
            return null
        }

        private fun validateTypeScriptPackage(rawRoot: Path): DiscoveredTsPackage? = runCatching {
            if (!Files.exists(rawRoot)) return null
            val realRoot = rawRoot.toRealPath()
            if (!Files.isDirectory(realRoot, LinkOption.NOFOLLOW_LINKS)) return null

            val manifest = realRoot.resolve("package.json")
            if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) return null
            if (Files.size(manifest) > 512 * 1024) return null

            val parsed = JSON.parseToJsonElement(Files.readString(manifest, StandardCharsets.UTF_8)).jsonObject
            val pkgName = (parsed["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val version = (parsed["version"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (pkgName != "typescript") return null
            val major = parseMajor(version) ?: return null
            if (major < MINIMUM_TYPESCRIPT_MAJOR) return null

            val compilerJs = realRoot.resolve("lib/typescript.js").normalize()
            if (!compilerJs.startsWith(realRoot) || !Files.isRegularFile(compilerJs, LinkOption.NOFOLLOW_LINKS)) {
                return null
            }

            val tscCandidate = listOf(
                realRoot.resolve("bin/tsc").normalize(),
                realRoot.resolve("lib/tsc.js").normalize(),
            ).firstOrNull { it.startsWith(realRoot) && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }

            DiscoveredTsPackage(
                root = realRoot,
                compilerJs = compilerJs,
                tscEntrypoint = tscCandidate,
                version = version,
            )
        }.getOrNull()

        private fun probeNodeVersion(nodeExecutable: Path): String? = runCatching {
            val proc = ProcessBuilder(listOf(nodeExecutable.toString(), "--version"))
                .redirectErrorStream(true)
                .start()
            if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                return null
            }
            if (proc.exitValue() != 0) return null
            val out = String(proc.inputStream.readNBytes(256), StandardCharsets.UTF_8).trim()
            out.takeIf { it.startsWith("v") }
        }.getOrNull()

        private fun parseMajor(version: String): Int? =
            version.trim().substringBefore('.').toIntOrNull()
    }
}
