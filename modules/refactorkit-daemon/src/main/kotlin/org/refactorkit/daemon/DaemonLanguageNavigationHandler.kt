package org.refactorkit.daemon

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.refactorkit.clojure.ClojureLspSemanticClient
import org.refactorkit.clojure.ClojureToolchain
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.cpp.CLanguageStandards
import org.refactorkit.cpp.CppSemanticClient
import org.refactorkit.cpp.CppToolchain
import org.refactorkit.csharp.CSharpLspSemanticClient
import org.refactorkit.csharp.CSharpToolchain
import org.refactorkit.go.GoToolchain
import org.refactorkit.go.GoplsSemanticClient
import org.refactorkit.python.PyrightSemanticClient
import org.refactorkit.python.PythonToolchain
import org.refactorkit.rust.RustAnalyzerSemanticClient
import org.refactorkit.rust.RustToolchain
import org.refactorkit.scala.ScalaMetalsSemanticClient
import org.refactorkit.scala.ScalaToolchain
import org.refactorkit.swift.SourceKitLspSemanticClient
import org.refactorkit.swift.SwiftToolchain
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Unified read-only JSON-RPC handler for `language.definition` (F12) and
 * `language.references` (Shift+F12) across RefactorKit's LSP-backed language
 * adapters (Rust, Python, C/C++, Objective-C/C++, Go, Scala, Swift, C#, Clojure).
 *
 * All returned locations are confined to the active saved workspace root by
 * `StdioLspClient` and enriched with a bounded single-line source preview.
 */
internal object DaemonLanguageNavigationHandler {
    private const val MAX_LSP_OPEN_FILES = 256
    private const val MAX_PREVIEW_CHARS = 200
    private const val MAX_PREVIEW_FILE_BYTES = 1_048_576L
    private val CLOJURE_EXTENSIONS = setOf(".clj", ".cljs", ".cljc", ".edn")

    private enum class NavigationKind { DEFINITION, REFERENCES }

    fun definition(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement =
        query(snapshot, params, NavigationKind.DEFINITION)

    fun references(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement =
        query(snapshot, params, NavigationKind.REFERENCES)

    private fun query(
        snapshot: ProjectSnapshot,
        params: JsonObject?,
        kind: NavigationKind,
    ): JsonElement {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val languageId = p.requiredString("languageId").trim().lowercase()
        val fileParam = p.requiredString("file")
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val includeDeclaration = p.booleanOrDefault("includeDeclaration", true)
        val target = findTrackedFile(snapshot, fileParam)
        val position = SourcePosition(line, character)

        val (provider, locations) = when (languageId) {
            "rust" -> "rust-analyzer" to queryRust(snapshot, target, position, kind, includeDeclaration)
            "python" -> "pyright-langserver" to queryPython(snapshot, target, position, kind, includeDeclaration)
            "cpp", "objc" -> {
                val explicitStandard = p.optionalValidStandard("standard")
                "clangd" to queryCppOrObjc(snapshot, target, position, explicitStandard, kind, includeDeclaration)
            }
            "go" -> "gopls" to queryGo(snapshot, target, position, kind, includeDeclaration)
            "scala" -> "metals" to queryScala(snapshot, target, position, kind, includeDeclaration)
            "swift" -> "sourcekit-lsp" to querySwift(snapshot, target, position, kind, includeDeclaration)
            "csharp" -> "csharp-ls" to queryCSharp(snapshot, target, position, kind, includeDeclaration)
            "clojure" -> "clojure-lsp" to queryClojure(snapshot, target, position, kind, includeDeclaration)
            else -> throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                "Unsupported languageId for navigation: $languageId",
            )
        }

        return buildJsonObject {
            put("languageId", languageId)
            put("provider", provider)
            put("locations", renderLocations(snapshot, locations))
        }
    }

    private fun queryRust(
        snapshot: ProjectSnapshot,
        target: SourceFile,
        position: SourcePosition,
        kind: NavigationKind,
        includeDeclaration: Boolean,
    ): List<SourceLocation> {
        val toolchain = RustToolchain.fromPathOrNull()
            ?: refuse("Rust toolchain is not installed on PATH.", "rust.toolchainUnavailable")
        if (toolchain.rustAnalyzerExecutable == null) {
            refuse("rust-analyzer is not installed on PATH.", "rust.rustAnalyzerUnavailable")
        }
        return RustAnalyzerSemanticClient.start(toolchain, snapshot.workspace.root).use { client ->
            val files = snapshot.trackedFiles.filter { it.languageId == "rust" }.take(MAX_LSP_OPEN_FILES)
            for (sf in files) client.openDocument(sf.path, sf.content)
            if (files.none { it.path == target.path }) client.openDocument(target.path, target.content)
            retryIfEmpty(attempts = 25, sleepMs = 300L) {
                if (kind == NavigationKind.DEFINITION) {
                    client.definition(target.path, position)
                } else {
                    client.references(target.path, position, includeDeclaration)
                }
            }
        }
    }

    private fun queryPython(
        snapshot: ProjectSnapshot,
        target: SourceFile,
        position: SourcePosition,
        kind: NavigationKind,
        includeDeclaration: Boolean,
    ): List<SourceLocation> {
        val toolchain = PythonToolchain.fromPathOrNull()
            ?: refuse("Python interpreter is not installed on PATH.", "python.toolchainUnavailable")
        val langServer = toolchain.pyrightLangServerExecutable
            ?: refuse("pyright-langserver is not installed on PATH.", "python.pyrightLangServerUnavailable")
        return PyrightSemanticClient.start(langServer, snapshot.workspace.root).use { client ->
            val files = snapshot.trackedFiles.filter { it.languageId == "python" }.take(MAX_LSP_OPEN_FILES)
            for (sf in files) client.openDocument(sf.path, sf.content)
            if (files.none { it.path == target.path }) client.openDocument(target.path, target.content)
            retryIfEmpty(attempts = 8, sleepMs = 200L) {
                if (kind == NavigationKind.DEFINITION) {
                    client.definition(target.path, position)
                } else {
                    client.references(target.path, position, includeDeclaration)
                }
            }
        }
    }

    private fun queryCppOrObjc(
        snapshot: ProjectSnapshot,
        target: SourceFile,
        position: SourcePosition,
        explicitStandard: String?,
        kind: NavigationKind,
        includeDeclaration: Boolean,
    ): List<SourceLocation> {
        val toolchain = CppToolchain.fromPathOrNull()
            ?: refuse("Clang C/C++ toolchain is not installed on PATH.", "cpp.toolchainUnavailable")
        if (toolchain.clangdExecutable == null) {
            refuse("clangd is not installed on PATH.", "cpp.clangdUnavailable")
        }
        val cFamilyFiles = snapshot.trackedFiles.filter(::isCFamilyFile).take(MAX_LSP_OPEN_FILES)
        val trackedPaths = (cFamilyFiles.map { it.path } + target.path).distinct()
        return CppSemanticClient.start(
            toolchain = toolchain,
            workspaceRoot = snapshot.workspace.root,
            trackedRelativePaths = trackedPaths,
            explicitStandard = explicitStandard,
        ).use { client ->
            for (sf in cFamilyFiles) client.openDocument(sf.path, sf.content)
            if (cFamilyFiles.none { it.path == target.path }) client.openDocument(target.path, target.content)
            retryIfEmpty(attempts = 20, sleepMs = 250L) {
                if (kind == NavigationKind.DEFINITION) {
                    client.definition(target.path, position)
                } else {
                    client.references(target.path, position, includeDeclaration)
                }
            }
        }
    }

    private fun queryGo(
        snapshot: ProjectSnapshot,
        target: SourceFile,
        position: SourcePosition,
        kind: NavigationKind,
        includeDeclaration: Boolean,
    ): List<SourceLocation> {
        val toolchain = GoToolchain.fromPathOrNull()
            ?: refuse("Go toolchain (go) is not installed on PATH.", "go.toolchainUnavailable")
        if (toolchain.goplsExecutable == null) {
            refuse("gopls is not installed on PATH.", "go.goplsUnavailable")
        }
        return GoplsSemanticClient.start(toolchain, snapshot.workspace.root).use { client ->
            val files = snapshot.trackedFiles.filter { it.languageId == "go" }.take(MAX_LSP_OPEN_FILES)
            for (sf in files) client.openDocument(sf.path, sf.content)
            if (files.none { it.path == target.path }) client.openDocument(target.path, target.content)
            retryIfEmpty(attempts = 10, sleepMs = 200L) {
                if (kind == NavigationKind.DEFINITION) {
                    client.definition(target.path, position)
                } else {
                    client.references(target.path, position, includeDeclaration)
                }
            }
        }
    }

    private fun queryScala(
        snapshot: ProjectSnapshot,
        target: SourceFile,
        position: SourcePosition,
        kind: NavigationKind,
        includeDeclaration: Boolean,
    ): List<SourceLocation> {
        val toolchain = ScalaToolchain.fromPathOrNull()
            ?: refuse("Scala toolchain (scalac) is not installed.", "scala.toolchainUnavailable")
        if (toolchain.metalsExecutable == null) {
            refuse("Metals language server is not installed.", "scala.metalsUnavailable")
        }
        return ScalaMetalsSemanticClient.start(toolchain, snapshot.workspace.root).use { client ->
            val files = snapshot.trackedFiles.filter { it.languageId == "scala" }.take(MAX_LSP_OPEN_FILES)
            for (sf in files) client.openDocument(sf.path, sf.content)
            if (files.none { it.path == target.path }) client.openDocument(target.path, target.content)
            retryIfEmpty(attempts = 12, sleepMs = 250L) {
                if (kind == NavigationKind.DEFINITION) {
                    client.definition(target.path, position)
                } else {
                    client.references(target.path, position, includeDeclaration)
                }
            }
        }
    }

    private fun querySwift(
        snapshot: ProjectSnapshot,
        target: SourceFile,
        position: SourcePosition,
        kind: NavigationKind,
        includeDeclaration: Boolean,
    ): List<SourceLocation> {
        val toolchain = SwiftToolchain.fromPathOrNull()
            ?: refuse("Swift toolchain (swiftc) is not installed.", "swift.toolchainUnavailable")
        if (toolchain.sourceKitLspExecutable == null) {
            refuse("sourcekit-lsp is not installed.", "swift.sourceKitLspUnavailable")
        }
        return SourceKitLspSemanticClient.start(toolchain, snapshot.workspace.root).use { client ->
            val files = snapshot.trackedFiles.filter { it.languageId == "swift" }.take(MAX_LSP_OPEN_FILES)
            for (sf in files) client.openDocument(sf.path, sf.content)
            if (files.none { it.path == target.path }) client.openDocument(target.path, target.content)
            retryIfEmpty(attempts = 8, sleepMs = 200L) {
                if (kind == NavigationKind.DEFINITION) {
                    client.definition(target.path, position)
                } else {
                    client.references(target.path, position, includeDeclaration)
                }
            }
        }
    }

    private fun queryCSharp(
        snapshot: ProjectSnapshot,
        target: SourceFile,
        position: SourcePosition,
        kind: NavigationKind,
        includeDeclaration: Boolean,
    ): List<SourceLocation> {
        val toolchain = CSharpToolchain.fromPathOrNull()
            ?: refuse(".NET SDK (dotnet) is not installed.", "csharp.toolchainUnavailable")
        if (toolchain.csharpLsExecutable == null) {
            refuse("csharp-ls is not installed.", "csharp.lspUnavailable")
        }
        return CSharpLspSemanticClient.start(toolchain, snapshot.workspace.root).use { client ->
            val files = snapshot.trackedFiles.filter { it.languageId == "csharp" }.take(MAX_LSP_OPEN_FILES)
            for (sf in files) client.openDocument(sf.path, sf.content)
            if (files.none { it.path == target.path }) client.openDocument(target.path, target.content)
            retryIfEmpty(attempts = 16, sleepMs = 250L) {
                if (kind == NavigationKind.DEFINITION) {
                    client.definition(target.path, position)
                } else {
                    client.references(target.path, position, includeDeclaration)
                }
            }
        }
    }

    private fun queryClojure(
        snapshot: ProjectSnapshot,
        target: SourceFile,
        position: SourcePosition,
        kind: NavigationKind,
        includeDeclaration: Boolean,
    ): List<SourceLocation> {
        val toolchain = ClojureToolchain.fromPathOrNull()
            ?: refuse("Clojure toolchain is not installed.", "clojure.toolchainUnavailable")
        if (toolchain.clojureLspExecutable == null) {
            refuse("clojure-lsp is not installed.", "clojure.lspUnavailable")
        }
        return ClojureLspSemanticClient.start(toolchain, snapshot.workspace.root).use { client ->
            val files = snapshot.trackedFiles
                .filter { sf -> sf.languageId == "clojure" || CLOJURE_EXTENSIONS.any { sf.path.toString().endsWith(it) } }
                .take(MAX_LSP_OPEN_FILES)
            for (sf in files) client.openDocument(sf.path, sf.content)
            if (files.none { it.path == target.path }) client.openDocument(target.path, target.content)
            retryIfEmpty(attempts = 10, sleepMs = 250L) {
                if (kind == NavigationKind.DEFINITION) {
                    client.definition(target.path, position)
                } else {
                    client.references(target.path, position, includeDeclaration)
                }
            }
        }
    }

    private fun retryIfEmpty(
        attempts: Int,
        sleepMs: Long,
        block: () -> List<SourceLocation>,
    ): List<SourceLocation> {
        var result: List<SourceLocation> = emptyList()
        for (attempt in 0 until attempts) {
            result = runCatching(block).getOrDefault(emptyList())
            if (result.isNotEmpty()) return result
            if (attempt + 1 < attempts) {
                Thread.sleep(sleepMs)
            }
        }
        return result
    }

    private fun renderLocations(
        snapshot: ProjectSnapshot,
        locations: List<SourceLocation>,
    ): JsonArray {
        val trackedByPath = snapshot.trackedFiles.associateBy { ProtocolPath.serialize(it.path) }
        val linesCache = HashMap<String, List<String>>()

        fun linePreview(fileKey: String, lineIndex: Int): String? {
            if (lineIndex < 0) return null
            val lines = linesCache.getOrPut(fileKey) {
                val tracked = trackedByPath[fileKey]
                if (tracked != null) {
                    tracked.content.lines()
                } else {
                    val candidate = snapshot.workspace.root.resolve(fileKey).normalize()
                    if (
                        candidate.startsWith(snapshot.workspace.root) &&
                        Files.isRegularFile(candidate) &&
                        runCatching { Files.size(candidate) <= MAX_PREVIEW_FILE_BYTES }.getOrDefault(false)
                    ) {
                        runCatching { Files.readString(candidate, StandardCharsets.UTF_8).lines() }
                            .getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                }
            }
            val raw = lines.getOrNull(lineIndex) ?: return null
            val sanitized = raw
                .replace(Regex("""[\u0000-\u001F\u007F]"""), " ")
                .trim()
            if (sanitized.isEmpty()) return null
            return if (sanitized.length > MAX_PREVIEW_CHARS) {
                sanitized.substring(0, MAX_PREVIEW_CHARS) + "…"
            } else {
                sanitized
            }
        }

        val uniqueSorted = locations
            .distinctBy { loc ->
                listOf(
                    ProtocolPath.serialize(loc.path),
                    loc.range.start.line,
                    loc.range.start.character,
                    loc.range.end.line,
                    loc.range.end.character,
                )
            }
            .sortedWith(
                compareBy<SourceLocation>(
                    { ProtocolPath.serialize(it.path) },
                    { it.range.start.line },
                    { it.range.start.character },
                ),
            )

        return buildJsonArray {
            for (loc in uniqueSorted) {
                val fileKey = ProtocolPath.serialize(loc.path)
                val preview = linePreview(fileKey, loc.range.start.line)
                add(buildJsonObject {
                    put("file", fileKey)
                    put("line", loc.range.start.line)
                    put("character", loc.range.start.character)
                    put("endLine", loc.range.end.line)
                    put("endCharacter", loc.range.end.character)
                    put("preview", preview?.let(::JsonPrimitive) ?: JsonNull)
                })
            }
        }
    }

    private fun isCFamilyFile(file: SourceFile): Boolean {
        val ext = CLanguageStandards.extensionOf(file.path)
        return file.languageId in setOf("c", "cpp", "objective-c", "objective-c++") ||
            ext in CLanguageStandards.C_EXTENSIONS ||
            ext in CLanguageStandards.CPP_EXTENSIONS ||
            ext in CLanguageStandards.OBJC_FAMILY_EXTENSIONS
    }

    private fun findTrackedFile(snapshot: ProjectSnapshot, rawPath: String): SourceFile {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.contains("\\") || trimmed.contains("\u0000")) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid workspace-relative file path: $rawPath")
        }
        val normalized = Path.of(trimmed).normalize()
        if (normalized.isAbsolute || normalized.startsWith("..")) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "File path escapes workspace: $rawPath")
        }
        val serialized = ProtocolPath.serialize(normalized)
        return snapshot.trackedFiles.firstOrNull { ProtocolPath.serialize(it.path) == serialized }
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.INVALID_PARAMS,
                "File not found in saved workspace snapshot: $serialized",
            )
    }

    private fun refuse(message: String, refusalCode: String): Nothing =
        throw JsonRpcException(
            JsonRpcErrorCodes.PLAN_REFUSED,
            message,
            buildJsonObject { put("refusalCode", refusalCode) },
        )

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

    private fun JsonObject.requiredString(key: String): String =
        stringOrNull(key) ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing required parameter: $key")

    private fun JsonObject.requiredNonNegativeInt(key: String): Int {
        val value = (this[key] as? JsonPrimitive)?.intOrNull
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing or invalid integer parameter: $key")
        if (value < 0) throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Parameter $key must be >= 0")
        return value
    }

    private fun JsonObject.booleanOrDefault(key: String, defaultValue: Boolean): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: defaultValue

    private fun JsonObject.optionalValidStandard(key: String): String? {
        val value = stringOrNull(key)?.trim()?.lowercase() ?: return null
        if (!CLanguageStandards.isValidStandard(value)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unsupported C/C++ standard: $value")
        }
        return value
    }
}
