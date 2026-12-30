package org.refactorkit.daemon

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.LanguageCapabilityProtocol
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.python.PyrightDiagnostics
import org.refactorkit.python.PyrightSemanticClient
import org.refactorkit.python.PythonAstBridge
import org.refactorkit.python.PythonFormatter
import org.refactorkit.python.PythonLanguageAdapter
import org.refactorkit.python.PythonManagedRefactoringService
import org.refactorkit.python.PythonToolchain
import org.refactorkit.rust.RustAnalyzerSemanticClient
import org.refactorkit.rust.RustCargoWorkspace
import org.refactorkit.rust.RustCompilerDiagnostics
import org.refactorkit.rust.RustFormatter
import org.refactorkit.rust.RustLanguageAdapter
import org.refactorkit.rust.RustManagedRefactoringService
import org.refactorkit.rust.RustToolchain
import java.nio.file.Files
import java.nio.file.Path

/**
 * Additive JSON-RPC handlers for Rust and Python capabilities, diagnostics,
 * preview formatting, and managed semantic rename (preview -> refactor.apply -> patch.rollback).
 */
internal object DaemonRustPythonHandler {
    private val IDENTIFIER_PATTERN = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
    private const val MAX_LSP_OPEN_FILES = 256
    private const val RUST_ANALYZER_RETRY_ATTEMPTS = 30
    private const val RUST_ANALYZER_RETRY_SLEEP_MS = 350L

    data class PreviewOutcome(
        val plan: PatchPlan,
        val languageId: String,
        val providerName: String,
        val diagnosticsGate: DiagnosticsGate,
        val overlaySnapshot: ProjectSnapshot? = null,
    )

    fun rustCapabilities(): JsonElement {
        val toolchain = RustToolchain.fromPathOrNull()
        val versions = toolchain?.probeVersions()
        val descriptor = RustLanguageAdapter.descriptor(
            hasRustfmt = toolchain?.rustfmtExecutable != null,
        )
        return buildJsonObject {
            put("available", toolchain != null)
            put("schema", LanguageCapabilityProtocol.render(listOf(descriptor)))
            put("operations", buildJsonArray {
                add(JsonPrimitive("rust.diagnostics"))
                if (toolchain?.rustfmtExecutable != null) add(JsonPrimitive("rust.format.preview"))
                if (toolchain?.rustAnalyzerExecutable != null) add(JsonPrimitive("rust.rename.preview"))
            })
            put("toolchains", buildJsonObject {
                put("rustc", versions?.rustc?.let(::JsonPrimitive) ?: JsonNull)
                put("cargo", versions?.cargo?.let(::JsonPrimitive) ?: JsonNull)
                put("rustfmt", versions?.rustfmt?.let(::JsonPrimitive) ?: JsonNull)
                put("rustAnalyzer", versions?.rustAnalyzer?.let(::JsonPrimitive) ?: JsonNull)
            })
        }
    }

    fun pythonCapabilities(): JsonElement {
        val toolchain = PythonToolchain.fromPathOrNull()
        val pythonVersion = toolchain?.probeVersion()
        val pyrightVersion = toolchain?.probePyrightVersion()
        val ruffVersion = toolchain?.probeRuffVersion()
        val descriptor = PythonLanguageAdapter.descriptor()
        return buildJsonObject {
            put("available", toolchain != null)
            put("schema", LanguageCapabilityProtocol.render(listOf(descriptor)))
            put("operations", buildJsonArray {
                add(JsonPrimitive("python.diagnostics"))
                if (toolchain?.ruffExecutable != null) add(JsonPrimitive("python.format.preview"))
                if (toolchain?.pyrightLangServerExecutable != null) add(JsonPrimitive("python.rename.preview"))
            })
            put("toolchains", buildJsonObject {
                put("python", pythonVersion?.let(::JsonPrimitive) ?: JsonNull)
                put("pyright", pyrightVersion?.let(::JsonPrimitive) ?: JsonNull)
                put("pyrightLangServer", toolchain?.pyrightLangServerExecutable != null)
                put("ruff", ruffVersion?.let(::JsonPrimitive) ?: JsonNull)
            })
        }
    }

    fun rustDiagnostics(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement {
        val toolchain = RustToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Rust toolchain (rustc) is not installed on PATH.",
                buildJsonObject { put("refusalCode", "rust.toolchainUnavailable") },
            )
        val root = snapshot.workspace.root
        val requestedFile = params?.stringOrNull("file")
        val hasCargoManifest = Files.isRegularFile(root.resolve("Cargo.toml"))
        val (provider, diagnostics) = if (hasCargoManifest && toolchain.cargoExecutable != null) {
            "cargo-check" to RustCargoWorkspace.check(toolchain, root)
        } else if (requestedFile != null) {
            val source = findTrackedFile(snapshot, requestedFile)
            "rustc" to RustCompilerDiagnostics.analyzeFile(toolchain, source.path, source.content)
        } else {
            val rustFiles = snapshot.trackedFiles.filter { it.languageId == "rust" }
            "rustc" to rustFiles.flatMap { RustCompilerDiagnostics.analyzeFile(toolchain, it.path, it.content) }
        }
        return buildJsonObject {
            put("available", true)
            put("languageId", "rust")
            put("provider", provider)
            put("diagnostics", renderDiagnostics(diagnostics))
        }
    }

    fun rustFormatPreview(snapshot: ProjectSnapshot, params: JsonObject?): PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val fileParam = p.requiredString("file")
        val edition = p.stringOrNull("edition") ?: RustCompilerDiagnostics.DEFAULT_EDITION
        val toolchain = RustToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Rust toolchain (rustc/rustfmt) is not installed on PATH.",
                buildJsonObject { put("refusalCode", "rust.toolchainUnavailable") },
            )
        val source = findTrackedFile(snapshot, fileParam)
        val plan = RustFormatter.previewFormat(toolchain, snapshot, source, edition = edition)
        if (plan.status == PatchStatus.REFUSED) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                plan.summary,
                buildJsonObject { plan.refusalCode?.let { put("refusalCode", it) } },
            )
        }
        val gate = rustGateFor(toolchain, snapshot.workspace.root)
        return PreviewOutcome(plan, languageId = "rust", providerName = "refactorkit-rust", diagnosticsGate = gate)
    }

    fun rustRenamePreview(snapshot: ProjectSnapshot, params: JsonObject?): PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val fileParam = p.requiredString("file")
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val newName = p.requiredIdentifier("newName")
        val toolchain = RustToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Rust toolchain is not installed on PATH.",
                buildJsonObject { put("refusalCode", "rust.toolchainUnavailable") },
            )
        if (toolchain.rustAnalyzerExecutable == null) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "rust-analyzer is not installed on PATH.",
                buildJsonObject { put("refusalCode", "rust.rustAnalyzerUnavailable") },
            )
        }
        val target = findTrackedFile(snapshot, fileParam)
        val root = snapshot.workspace.root
        val position = SourcePosition(line, character)
        val plan = RustAnalyzerSemanticClient.start(toolchain, root).use { client ->
            val rustFiles = snapshot.trackedFiles
                .filter { it.languageId == "rust" }
                .take(MAX_LSP_OPEN_FILES)
            for (rf in rustFiles) {
                client.openDocument(rf.path, rf.content)
            }
            if (rustFiles.none { it.path == target.path }) {
                client.openDocument(target.path, target.content)
            }
            var attemptPlan: PatchPlan? = null
            for (attempt in 0 until RUST_ANALYZER_RETRY_ATTEMPTS) {
                val candidate = client.previewRename(snapshot, target.path, position, newName)
                attemptPlan = candidate
                if (candidate.status == PatchStatus.PREVIEW && candidate.workspaceEdit.edits.isNotEmpty()) {
                    break
                }
                if (attempt + 1 < RUST_ANALYZER_RETRY_ATTEMPTS) {
                    Thread.sleep(RUST_ANALYZER_RETRY_SLEEP_MS)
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
        val gate = rustGateFor(toolchain, root)
        return PreviewOutcome(plan, languageId = "rust", providerName = "refactorkit-rust", diagnosticsGate = gate)
    }

    fun pythonDiagnostics(snapshot: ProjectSnapshot, params: JsonObject?): JsonElement {
        val toolchain = PythonToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Python interpreter is not installed on PATH.",
                buildJsonObject { put("refusalCode", "python.toolchainUnavailable") },
            )
        val root = snapshot.workspace.root
        val requestedFile = params?.stringOrNull("file")
        val pyright = toolchain.pyrightExecutable
        if (pyright != null) {
            val report = PyrightDiagnostics.analyzeWorkspace(
                pyrightExecutable = pyright,
                workspaceRoot = root,
                pythonExecutable = toolchain.executable,
            )
            val filtered = if (requestedFile != null) {
                val normalized = ProtocolPath.serialize(findTrackedFile(snapshot, requestedFile).path)
                report.diagnostics.filter { diag ->
                    diag.location == null || ProtocolPath.serialize(diag.location!!.path) == normalized
                }
            } else {
                report.diagnostics
            }
            return buildJsonObject {
                put("available", true)
                put("languageId", "python")
                put("provider", "pyright")
                put("pyrightVersion", report.pyrightVersion?.let(::JsonPrimitive) ?: JsonNull)
                put("diagnostics", renderDiagnostics(filtered))
            }
        }
        val files = if (requestedFile != null) {
            listOf(findTrackedFile(snapshot, requestedFile))
        } else {
            snapshot.trackedFiles.filter { it.languageId == "python" }
        }
        val astDiagnostics = files.flatMap { PythonAstBridge.analyze(toolchain, it.path, it.content).diagnostics }
        return buildJsonObject {
            put("available", true)
            put("languageId", "python")
            put("provider", "python-ast")
            put("pyrightVersion", JsonNull)
            put("diagnostics", renderDiagnostics(astDiagnostics))
        }
    }

    fun pythonFormatPreview(snapshot: ProjectSnapshot, params: JsonObject?): PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val fileParam = p.requiredString("file")
        val toolchain = PythonToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Python interpreter is not installed on PATH.",
                buildJsonObject { put("refusalCode", "python.toolchainUnavailable") },
            )
        if (toolchain.ruffExecutable == null) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "ruff is not installed on PATH.",
                buildJsonObject { put("refusalCode", "python.ruffUnavailable") },
            )
        }
        val source = findTrackedFile(snapshot, fileParam)
        val plan = PythonFormatter.previewFormat(toolchain, snapshot, source) as PatchPlan
        if (plan.status == PatchStatus.REFUSED) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                plan.summary,
                buildJsonObject { plan.refusalCode?.let { put("refusalCode", it) } },
            )
        }
        val gate = toolchain.pyrightExecutable?.let {
            PythonManagedRefactoringService.diagnosticsGate(it, toolchain.executable)
        } ?: DiagnosticsGate.disabled("python-pyright-unavailable")
        return PreviewOutcome(plan, languageId = "python", providerName = "refactorkit-python", diagnosticsGate = gate)
    }

    fun pythonRenamePreview(snapshot: ProjectSnapshot, params: JsonObject?): PreviewOutcome {
        val p = params ?: throw JsonRpcException(JsonRpcErrorCodes.INVALID_PARAMS, "Missing params")
        val fileParam = p.requiredString("file")
        val line = p.requiredNonNegativeInt("line")
        val character = p.requiredNonNegativeInt("character")
        val newName = p.requiredIdentifier("newName")
        val toolchain = PythonToolchain.fromPathOrNull()
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "Python interpreter is not installed on PATH.",
                buildJsonObject { put("refusalCode", "python.toolchainUnavailable") },
            )
        val langServer = toolchain.pyrightLangServerExecutable
            ?: throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                "pyright-langserver is not installed on PATH.",
                buildJsonObject { put("refusalCode", "python.pyrightLangServerUnavailable") },
            )
        val target = findTrackedFile(snapshot, fileParam)
        val root = snapshot.workspace.root
        val position = SourcePosition(line, character)
        val plan = PyrightSemanticClient.start(langServer, root).use { client ->
            val pyFiles = snapshot.trackedFiles
                .filter { it.languageId == "python" }
                .take(MAX_LSP_OPEN_FILES)
            for (pf in pyFiles) {
                client.openDocument(pf.path, pf.content)
            }
            if (pyFiles.none { it.path == target.path }) {
                client.openDocument(target.path, target.content)
            }
            client.previewRename(snapshot, target.path, position, newName)
        }
        if (plan.status == PatchStatus.REFUSED) {
            throw JsonRpcException(
                JsonRpcErrorCodes.PLAN_REFUSED,
                plan.summary,
                buildJsonObject { plan.refusalCode?.let { put("refusalCode", it) } },
            )
        }
        val gate = toolchain.pyrightExecutable?.let {
            PythonManagedRefactoringService.diagnosticsGate(it, toolchain.executable)
        } ?: DiagnosticsGate.disabled("python-pyright-unavailable")
        return PreviewOutcome(plan, languageId = "python", providerName = "refactorkit-python", diagnosticsGate = gate)
    }

    private fun rustGateFor(toolchain: RustToolchain, root: Path): DiagnosticsGate =
        if (toolchain.cargoExecutable != null && Files.isRegularFile(root.resolve("Cargo.toml"))) {
            RustManagedRefactoringService.diagnosticsGate(toolchain)
        } else {
            DiagnosticsGate.disabled("rust-cargo-unavailable")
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
