package org.refactorkit.daemon

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.LanguageCapabilityProtocol
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.cpp.CLanguageStandards
import org.refactorkit.cpp.CppCompilerDiagnostics
import org.refactorkit.cpp.CppFormatter
import org.refactorkit.cpp.CppLanguageAdapter
import org.refactorkit.cpp.CppManagedRefactoringService
import org.refactorkit.cpp.CppSemanticClient
import org.refactorkit.cpp.CppToolchain
import org.refactorkit.cpp.ObjcLanguageAdapter
import java.nio.file.Path

/**
 * Additive JSON-RPC handlers for C++ (C++98..C++26) and multi-standard C
 * (C89..C23) capabilities, diagnostics, formatting preview, and managed
 * semantic rename (preview -> refactor.apply -> patch.rollback).
 */
internal object DaemonCppHandler {
    private val IDENTIFIER_PATTERN = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
    private const val MAX_LSP_OPEN_FILES = 256
    private const val CLANGD_RETRY_ATTEMPTS = 25
    private const val CLANGD_RETRY_SLEEP_MS = 250L

    fun cppCapabilities(): JsonElement {
        val toolchain = CppToolchain.fromPathOrNull()
        val versions = toolchain?.probeVersions()
        val descriptor = CppLanguageAdapter.descriptor(
            hasClangFormat = toolchain?.clangFormatExecutable != null,
            hasClangd = toolchain?.clangdExecutable != null,
        )
        return buildJsonObject {
            put("available", toolchain != null)
            put("schema", LanguageCapabilityProtocol.render(listOf(descriptor)))
            put("operations", buildJsonArray {
                add(JsonPrimitive("cpp.diagnostics"))
                if (toolchain?.clangFormatExecutable != null) add(JsonPrimitive("cpp.format.preview"))
                if (toolchain?.clangdExecutable != null) add(JsonPrimitive("cpp.rename.preview"))
            })
            put("standards", buildJsonObject {
                put("c", buildJsonArray { CLanguageStandards.C_STANDARDS.forEach { add(JsonPrimitive(it)) } })
                put("cpp", buildJsonArray { CLanguageStandards.CPP_STANDARDS.forEach { add(JsonPrimitive(it)) } })
            })
            put("extensions", buildJsonObject {
                put("c", buildJsonArray { CLanguageStandards.C_EXTENSIONS.sorted().forEach { add(JsonPrimitive(it)) } })
                put("cpp", buildJsonArray { CLanguageStandards.CPP_EXTENSIONS.sorted().forEach { add(JsonPrimitive(it)) } })
                put("objc", buildJsonArray { CLanguageStandards.OBJC_FAMILY_EXTENSIONS.sorted().forEach { add(JsonPrimitive(it)) } })
            })
            put("toolchains", buildJsonObject {
                put("clang", versions?.clang?.let(::JsonPrimitive) ?: JsonNull)
                put("clangxx", versions?.clangxx?.let(::JsonPrimitive) ?: JsonNull)
                put("clangd", versions?.clangd?.let(::JsonPrimitive) ?: JsonNull)
                put("clangFormat", versions?.clangFormat?.let(::JsonPrimitive) ?: JsonNull)
            })
        }
    }

    fun objcCapabilities(): JsonElement {
        val toolchain = CppToolchain.fromPathOrNull()
        val versions = toolchain?.probeVersions()
        val descriptor = ObjcLanguageAdapter.descriptor(
            hasClangFormat = toolchain?.clangFormatExecutable != null,
            hasClangd = toolchain?.clangdExecutable != null,
        )
        return buildJsonObject {
            put("available", toolchain != null)
            put("schema", LanguageCapabilityProtocol.render(listOf(descriptor)))
            put("operations", buildJsonArray {
                if (toolchain != null) add(JsonPrimitive("objc.diagnostics"))
                if (toolchain?.clangFormatExecutable != null) add(JsonPrimitive("objc.format.preview"))
                if (toolchain?.clangdExecutable != null) add(JsonPrimitive("objc.rename.preview"))
            })
            put("extensions", buildJsonArray {
                CLanguageStandards.OBJC_FAMILY_EXTENSIONS.sorted().forEach { add(JsonPrimitive(it)) }
            })
            put("toolchains", buildJsonObject {
                put("clang", versions?.clang?.let(::JsonPrimitive) ?: JsonNull)
                put("clangxx", versions?.clangxx?.let(::JsonPrimitive) ?: JsonNull)
                put("clangd", versions?.clangd?.let(::JsonPrimitive) ?: JsonNull)
                put("clangFormat", versions?.clangFormat?.let(::JsonPrimitive) ?: JsonNull)
            })
        }
    }

    fun cppDiagnostics(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement {
        val toolchain = CppToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Clang C/C++ toolchain (clang/clang++) is not installed on PATH.",
                buildJsonObject { put("refusalCode", "cpp.toolchainUnavailable") },
            )
        val requestedFile = params?.stringOrNull("file")
        val explicitStandard = params?.optionalValidStandard("standard")
        val root = snapshot.workspace.root
        val targets = if (requestedFile != null) {
            listOf(findTrackedFile(snapshot, requestedFile))
        } else {
            snapshot.trackedFiles.filter { isCOrCppFile(it) && !CLanguageStandards.isHeader(it.path) }
                .ifEmpty { snapshot.trackedFiles.filter { isCOrCppFile(it) } }
        }
        val diagnostics = targets.flatMap { source ->
            CppCompilerDiagnostics.analyzeFile(
                toolchain = toolchain,
                workspaceRoot = root,
                relativePath = source.path,
                standard = explicitStandard,
            )
        }
        val effectiveFamily = targets.firstOrNull()?.let {
            CLanguageStandards.familyForPath(it.path, explicitStandard)
        }
        return buildJsonObject {
            put("available", true)
            put("languageId", effectiveFamily?.languageId ?: "cpp")
            put("provider", if (effectiveFamily?.languageId == "c") "clang" else "clang++")
            put("standard", explicitStandard?.let(::JsonPrimitive) ?: JsonNull)
            put("diagnostics", renderDiagnostics(diagnostics))
        }
    }

    fun cppFormatPreview(snapshot: ProjectSnapshot, params: JsonObject?): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val fileParam = p.requiredString("file")
        val explicitStandard = p.optionalValidStandard("standard")
        val toolchain = CppToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Clang C/C++ toolchain is not installed on PATH.",
                buildJsonObject { put("refusalCode", "cpp.toolchainUnavailable") },
            )
        val source = findTrackedFile(snapshot, fileParam)
        val plan = CppFormatter.previewFormat(toolchain, snapshot, source)
        if (plan.status == PatchStatus.REFUSED) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                plan.summary,
                buildJsonObject { plan.refusalCode?.let { put("refusalCode", it) } },
            )
        }
        val gate = CppManagedRefactoringService.diagnosticsGate(toolchain, explicitStandard)
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = "cpp",
            providerName = "refactorkit-cpp",
            diagnosticsGate = gate,
        )
    }

    fun cppRenamePreview(snapshot: ProjectSnapshot, params: JsonObject?): DaemonRustPythonHandler.PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val fileParam = p.requiredString("file")
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val newName = p.requiredIdentifier("newName")
        val explicitStandard = p.optionalValidStandard("standard")
        val toolchain = CppToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Clang C/C++ toolchain is not installed on PATH.",
                buildJsonObject { put("refusalCode", "cpp.toolchainUnavailable") },
            )
        if (toolchain.clangdExecutable == null) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "clangd is not installed on PATH.",
                buildJsonObject { put("refusalCode", "cpp.clangdUnavailable") },
            )
        }
        val target = findTrackedFile(snapshot, fileParam)
        val root = snapshot.workspace.root
        val position = SourcePosition(line, character)
        val cFamilyFiles = snapshot.trackedFiles
            .filter { isCOrCppFile(it) }
            .take(MAX_LSP_OPEN_FILES)
        val trackedPaths = cFamilyFiles.map { it.path }
        val plan = CppSemanticClient.start(
            toolchain = toolchain,
            workspaceRoot = root,
            trackedRelativePaths = trackedPaths,
            explicitStandard = explicitStandard,
        ).use { client ->
            for (sf in cFamilyFiles) {
                client.openDocument(sf.path, sf.content)
            }
            if (cFamilyFiles.none { it.path == target.path }) {
                client.openDocument(target.path, target.content)
            }
            var attemptPlan: PatchPlan? = null
            for (attempt in 0 until CLANGD_RETRY_ATTEMPTS) {
                val candidate = client.previewRename(snapshot, target.path, position, newName)
                attemptPlan = candidate
                if (candidate.status == PatchStatus.PREVIEW && candidate.workspaceEdit.edits.isNotEmpty()) {
                    break
                }
                if (attempt + 1 < CLANGD_RETRY_ATTEMPTS) {
                    Thread.sleep(CLANGD_RETRY_SLEEP_MS)
                }
            }
            requireNotNull(attemptPlan)
        }
        if (plan.status == PatchStatus.REFUSED) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                plan.summary,
                buildJsonObject { plan.refusalCode?.let { put("refusalCode", it) } },
            )
        }
        val gate = CppManagedRefactoringService.diagnosticsGate(toolchain, explicitStandard)
        return DaemonRustPythonHandler.PreviewOutcome(
            plan = plan,
            languageId = "cpp",
            providerName = "refactorkit-cpp",
            diagnosticsGate = gate,
        )
    }

    private fun isCOrCppFile(file: SourceFile): Boolean {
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

    private fun renderDiagnostics(diagnostics: List<Diagnostic>): JsonArray = buildJsonArray {
        for (diag in diagnostics) {
            add(buildJsonObject {
                put("message", diag.message)
                put("severity", diag.severity.name)
                put("code", diag.code?.let(::JsonPrimitive) ?: JsonNull)
                val loc = diag.location
                if (loc != null) {
                    put("file", ProtocolPath.serialize(loc.path))
                    put("line", loc.range.start.line)
                    put("character", loc.range.start.character)
                    put("endLine", loc.range.end.line)
                    put("endCharacter", loc.range.end.character)
                } else {
                    put("file", JsonNull)
                    put("line", JsonNull)
                    put("character", JsonNull)
                    put("endLine", JsonNull)
                    put("endCharacter", JsonNull)
                }
            })
        }
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

    private fun JsonObject.requiredString(key: String): String =
        stringOrNull(key) ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing required parameter: $key")

    private fun JsonObject.optionalValidStandard(key: String): String? {
        val value = stringOrNull(key)?.trim()?.lowercase() ?: return null
        if (!CLanguageStandards.isValidStandard(value)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Unsupported C/C++ standard: $value")
        }
        return value
    }

    private fun JsonObject.requiredNonNegativeInt(key: String): Int {
        val value = (this[key] as? JsonPrimitive)?.intOrNull
            ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing or invalid integer parameter: $key")
        if (value < 0) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Parameter $key must be >= 0")
        }
        return value
    }

    private fun JsonObject.requiredIdentifier(key: String): String {
        val value = requiredString(key).trim()
        if (!IDENTIFIER_PATTERN.matches(value)) {
            throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Invalid identifier for $key: $value")
        }
        return value
    }
}
