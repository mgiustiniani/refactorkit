package org.refactorkit.daemon

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Composes a bounded, workspace-confined in-memory overlay [ProjectSnapshot] from
 * optional `unsavedContent` and `unsavedOverlays` JSON-RPC parameters without
 * writing any dirty editor buffer to disk.
 */
internal object DaemonOverlaySnapshotComposer {
    private const val MAX_OVERLAY_FILES = 16
    private const val MAX_OVERLAY_FILE_BYTES = 2 * 1024 * 1024
    private const val MAX_TOTAL_OVERLAY_BYTES = 4 * 1024 * 1024

    data class ComposedOverlay(
        val snapshot: ProjectSnapshot,
        val hasOverlay: Boolean,
        val overlayPaths: Set<Path>,
    )

    fun compose(saved: ProjectSnapshot, params: JsonObject?): ComposedOverlay {
        if (params == null) return ComposedOverlay(saved, hasOverlay = false, overlayPaths = emptySet())

        val overlays = LinkedHashMap<Path, String>()
        var totalBytes = 0
        var count = 0

        val primaryUnsaved = (params["unsavedContent"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (primaryUnsaved != null) {
            val rawPrimaryFile = (params["file"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw JsonRpcException(
                    JsonRpcErrorCodes.INVALID_PARAMS,
                    "`unsavedContent` requires a `file` parameter.",
                )
            val normPath = normalizeSafeRelativePath(saved, rawPrimaryFile)
            val bytes = primaryUnsaved.toByteArray(StandardCharsets.UTF_8).size
            if (bytes > MAX_OVERLAY_FILE_BYTES) {
                throw JsonRpcException(
                    JsonRpcErrorCodes.INVALID_PARAMS,
                    "Unsaved editor buffer exceeds the 2 MiB overlay limit.",
                )
            }
            overlays[normPath] = primaryUnsaved
            totalBytes += bytes
            count += 1
        }

        val overlayArray = params["unsavedOverlays"] as? JsonArray
        if (overlayArray != null) {
            for (elem in overlayArray) {
                count += 1
                if (count > MAX_OVERLAY_FILES) {
                    throw JsonRpcException(
                        JsonRpcErrorCodes.INVALID_PARAMS,
                        "Too many unsaved overlays (max $MAX_OVERLAY_FILES).",
                    )
                }
                val obj = elem as? JsonObject
                    ?: throw JsonRpcException(
                        JsonRpcErrorCodes.INVALID_PARAMS,
                        "Invalid entry in `unsavedOverlays`.",
                    )
                val rawFile = (obj["file"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw JsonRpcException(
                        JsonRpcErrorCodes.INVALID_PARAMS,
                        "Missing `file` in `unsavedOverlays` entry.",
                    )
                val content = (obj["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw JsonRpcException(
                        JsonRpcErrorCodes.INVALID_PARAMS,
                        "Missing string `content` in `unsavedOverlays` entry.",
                    )
                val bytes = content.toByteArray(StandardCharsets.UTF_8).size
                if (bytes > MAX_OVERLAY_FILE_BYTES || totalBytes + bytes > MAX_TOTAL_OVERLAY_BYTES) {
                    throw JsonRpcException(
                        JsonRpcErrorCodes.INVALID_PARAMS,
                        "Unsaved editor overlays exceed the 4 MiB memory budget.",
                    )
                }
                val normPath = normalizeSafeRelativePath(saved, rawFile)
                if (normPath !in overlays) {
                    overlays[normPath] = content
                    totalBytes += bytes
                }
            }
        }

        if (overlays.isEmpty()) {
            return ComposedOverlay(saved, hasOverlay = false, overlayPaths = emptySet())
        }

        val matched = HashSet<Path>()
        val updatedFiles = saved.files.map { sf ->
            val norm = sf.path.normalize()
            val replacement = overlays[norm]
            if (replacement != null) {
                matched.add(norm)
                sf.copy(content = replacement)
            } else {
                sf
            }
        }
        val updatedAux = saved.auxiliaryFiles.map { sf ->
            val norm = sf.path.normalize()
            val replacement = overlays[norm]
            if (replacement != null) {
                matched.add(norm)
                sf.copy(content = replacement)
            } else {
                sf
            }
        }
        val extraDrafts = overlays.entries
            .filter { it.key !in matched }
            .map { (path, content) ->
                SourceFile(
                    path = path,
                    content = content,
                    languageId = inferLanguageId(path),
                )
            }

        val composedSnapshot = saved.copy(
            files = updatedFiles + extraDrafts,
            auxiliaryFiles = updatedAux,
        )
        return ComposedOverlay(
            snapshot = composedSnapshot,
            hasOverlay = true,
            overlayPaths = overlays.keys.toSet(),
        )
    }

    private fun normalizeSafeRelativePath(snapshot: ProjectSnapshot, rawPath: String): Path {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.contains("\\") || trimmed.contains("\u0000")) {
            throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                "Invalid workspace-relative overlay path: $rawPath",
            )
        }
        val normalized = Path.of(trimmed).normalize()
        if (normalized.isAbsolute || normalized.startsWith("..")) {
            throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                "Overlay path escapes workspace: $rawPath",
            )
        }
        val root = snapshot.workspace.root.toAbsolutePath().normalize()
        val resolved = root.resolve(normalized).normalize()
        if (!resolved.startsWith(root)) {
            throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                "Overlay path escapes workspace: $rawPath",
            )
        }
        var probe: Path? = resolved
        while (probe != null && probe != root && probe.startsWith(root)) {
            if (Files.exists(probe) && Files.isSymbolicLink(probe)) {
                throw JsonRpcException(
                    JsonRpcErrorCodes.INVALID_PARAMS,
                    "Refusing symbolic link overlay path: $rawPath",
                )
            }
            probe = probe.parent
        }
        return normalized
    }

    private fun inferLanguageId(path: Path): String {
        val name = path.fileName?.toString()?.lowercase().orEmpty()
        return when {
            name.endsWith(".java") -> "java"
            name.endsWith(".kt") || name.endsWith(".kts") -> "kotlin"
            name.endsWith(".rs") -> "rust"
            name.endsWith(".py") || name.endsWith(".pyi") -> "python"
            name.endsWith(".go") -> "go"
            name.endsWith(".ts") || name.endsWith(".tsx") || name.endsWith(".mts") || name.endsWith(".cts") -> "typescript"
            name.endsWith(".js") || name.endsWith(".jsx") || name.endsWith(".mjs") || name.endsWith(".cjs") -> "javascript"
            name.endsWith(".html") || name.endsWith(".htm") -> "html"
            name.endsWith(".css") || name.endsWith(".scss") -> "css"
            name.endsWith(".yml") || name.endsWith(".yaml") -> "yaml"
            name.endsWith(".properties") -> "properties"
            name.endsWith(".scala") || name.endsWith(".sc") -> "scala"
            name.endsWith(".swift") -> "swift"
            name.endsWith(".groovy") || name.endsWith(".gradle") -> "groovy"
            name.endsWith(".cs") || name.endsWith(".csx") -> "csharp"
            name.endsWith(".clj") || name.endsWith(".cljs") || name.endsWith(".cljc") || name.endsWith(".edn") -> "clojure"
            name.endsWith(".m") || name.endsWith(".mm") -> "objc"
            name.endsWith(".c") || name.endsWith(".h") || name.endsWith(".cpp") || name.endsWith(".hpp") ||
                name.endsWith(".cc") || name.endsWith(".cxx") || name.endsWith(".hxx") -> "cpp"
            else -> "text"
        }
    }
}
