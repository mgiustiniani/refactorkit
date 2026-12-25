package org.refactorkit.c

import kotlinx.serialization.json.*
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.ImmutableEditorOverlayDocument
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.ProtocolPath
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdits
import java.nio.file.Path

/** Additive discovery for the daemon's saved C symbol methods. */
object CSavedCompilerSymbolQueryDiscovery {
    fun features(method: String): Map<String, Boolean> {
        val (operation, scope) = when (method) {
            "symbol.search" -> CLanguageRegistration.workspaceSymbols to "cCapturedDeclarations"
            "symbol.definition" -> CLanguageRegistration.definition to "cCapturedFamily"
            "symbol.references" -> CLanguageRegistration.references to "cCapturedFamily"
            else -> return emptyMap()
        }
        if (!CLanguageRegistration.compilerReadDeclared(operation)) return emptyMap()
        return mapOf("cSavedCompilerSnapshotV1" to true, "cUtf16Columns" to true, scope to true)
    }
}

object CCompilerSymbolSearch {
    fun search(snapshot: ProjectSnapshot, params: JsonObject, discover: () -> ClangSemanticToolchain): JsonArray = wire {
        val query = params.stringInput("query").orEmpty()
        val limit = params.queryLimit()
        if (query.length > 512) invalidCCompilerRead("C search query exceeds its bounded profile")
        val request = params.bind(snapshot, CCompilerSearchSelection(query, limit))
        CLanguageRegistration.read(CLanguageRegistration.workspaceSymbols, request, discover).render()
    }
}

object CCompilerSymbolNavigation {
    fun definition(snapshot: ProjectSnapshot, params: JsonObject, discover: () -> ClangSemanticToolchain): JsonObject = wire {
        val result = CLanguageRegistration.read(CLanguageRegistration.definition, params.declarationRequest(snapshot), discover)
        checkNotNull(result).render()
    }

    fun references(snapshot: ProjectSnapshot, params: JsonObject, discover: () -> ClangSemanticToolchain): JsonArray = wire {
        val result = CLanguageRegistration.read(CLanguageRegistration.references, params.declarationRequest(snapshot), discover)
        checkNotNull(result).render()
    }

    private fun JsonObject.declarationRequest(snapshot: ProjectSnapshot): CCompilerSnapshotRead<CCompilerNavigationSelection> {
        val symbol = stringInput("symbol") ?: invalidCCompilerRead("C navigation requires symbol")
        if (!symbol.matches(Regex("c-decl:[0-9a-f]{64}"))) {
            invalidCCompilerRead("C navigation requires an opaque c-decl symbol ID returned by symbol.search")
        }
        val limit = queryLimit()
        val includeDeclaration = includeDeclaration()
        return bind(snapshot, CCompilerNavigationSelection(CCompilerNavigationTarget.Declaration(symbol), includeDeclaration) { limit })
    }
}

enum class CCompilerEditorQuery { WORKSPACE_SYMBOLS, DOCUMENT_SYMBOLS, DEFINITION, REFERENCES }

/** Editor protocol projection for the same saved C compiler reads used by the other launchers. */
object CCompilerEditorQueries {
    fun execute(
        root: Path,
        operation: CCompilerEditorQuery,
        params: JsonObject,
        documents: List<ImmutableEditorOverlayDocument>,
        discover: () -> ClangSemanticToolchain,
    ): JsonElement = wire {
        val snapshot = try {
            CProjectScanner().scan(root)
        } catch (failure: CProjectScanException) {
            refuseCCompilerRead(
                "c.sourceCapture.unavailable", "C editor input capture is unavailable",
                details = mapOf("sourceCaptureFailure" to failure.code.name),
            )
        }
        verifySavedDocuments(snapshot, documents)
        val values = JsonObject(params + ("expectedSnapshotHash" to
            (params["expectedSnapshotHash"] ?: JsonPrimitive(snapshot.hash))))
        if (operation == CCompilerEditorQuery.WORKSPACE_SYMBOLS) {
            return@wire CCompilerSymbolSearch.search(snapshot, values, discover)
        }
        val rawFile = values.stringInput("file") ?: invalidCCompilerRead("C editor query requires a file")
        val file = runCatching { Path.of(rawFile) }.getOrElse { invalidCCompilerRead("Invalid C editor file") }
        if (file.isAbsolute || file != file.normalize() || file.startsWith("..") || file.toString().isBlank()) {
            invalidCCompilerRead("C editor file must be workspace-relative")
        }
        val source = snapshot.files.singleOrNull { it.path == file && it.languageId == "c" }
            ?: refuseCCompilerRead("c.editor.fileUnavailable", "C editor file is not captured")
        if (operation == CCompilerEditorQuery.DOCUMENT_SYMBOLS) {
            return@wire CLanguageRegistration.read(CLanguageRegistration.documentSymbols, values.bind(snapshot, file), discover).render()
        }
        val line = values.coordinate("line")
        val character = values.coordinate("character")
        val position = runCatching {
            SourcePosition(line, character).also { TextEdits.offsetOf(source.content, it) }
        }.getOrElse { invalidCCompilerRead("C editor position is outside the captured source") }
        val target = CCompilerNavigationTarget.Cursor(file, position)
        val request = values.bind(snapshot, CCompilerNavigationSelection(target, values.includeDeclaration(), values::queryLimit))
        if (operation == CCompilerEditorQuery.REFERENCES) {
            CLanguageRegistration.read(CLanguageRegistration.references, request, discover)?.render() ?: JsonArray(emptyList())
        } else {
            CLanguageRegistration.read(CLanguageRegistration.definition, request, discover)?.render() ?: JsonNull
        }
    }

    private fun verifySavedDocuments(snapshot: ProjectSnapshot, documents: List<ImmutableEditorOverlayDocument>) {
        val editors = documents.filter { it.path.toString().substringAfterLast('.') in setOf("c", "h") }
        if (editors.isEmpty()) return
        val overlay = runCatching { ImmutableEditorOverlay.create(snapshot, editors, expectedLanguageId = "c") }
            .getOrElse { refuseCCompilerRead("c.editor.documentUnavailable", "Open C documents are outside the captured saved input") }
        if (overlay.providerSnapshot.hash != snapshot.hash) {
            refuseCCompilerRead("c.editor.unsavedUnsupported", "C queries require open C documents to match their captured saved contents")
        }
    }
}

private inline fun <Result> wire(action: () -> Result): Result = try {
    action()
} catch (failure: CCompilerReadFailure) {
    val code = when (failure.kind) {
        CCompilerReadFailureKind.INVALID_ARGUMENT -> JsonRpcErrorCodes.INVALID_PARAMS
        CCompilerReadFailureKind.UNAVAILABLE -> JsonRpcErrorCodes.PLAN_REFUSED
        CCompilerReadFailureKind.SNAPSHOT_CHANGED -> JsonRpcErrorCodes.SNAPSHOT_CHANGED
        CCompilerReadFailureKind.SYMBOL_NOT_FOUND -> JsonRpcErrorCodes.SYMBOL_NOT_FOUND
    }
    val data = failure.code?.let { refusal -> buildJsonObject {
        put("refusalCode", refusal)
        failure.details.forEach { (key, value) -> put(key, value) }
    } }
    throw JsonRpcException(code, failure.message.orEmpty(), data)
}

private fun JsonObject.stringInput(key: String): String? = get(key)?.let { value ->
    (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: invalidCCompilerRead("C query $key must be a string")
}

private fun JsonObject.coordinate(key: String): Int =
    (get(key) as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        ?: invalidCCompilerRead("C editor $key must be an integer")

private fun JsonObject.queryLimit(): Int {
    val value = if ("limit" !in this) 200 else (get("limit") as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        ?: invalidCCompilerRead("C query limit must be an integer")
    if (value !in 1..200) invalidCCompilerRead("C query limit must be in 1..200")
    return value
}

private fun JsonObject.includeDeclaration(): Boolean =
    if ("includeDeclaration" !in this) false else (get("includeDeclaration") as? JsonPrimitive)
        ?.takeIf { !it.isString }?.booleanOrNull ?: invalidCCompilerRead("includeDeclaration must be a boolean")

private fun <Selection> JsonObject.bind(snapshot: ProjectSnapshot, selection: Selection): CCompilerSnapshotRead<Selection> =
    CCompilerSnapshotRead(snapshot, stringInput("expectedSnapshotHash")
        ?: invalidCCompilerRead("C query requires expectedSnapshotHash"), selection)

private fun CCompilerDeclarations.render(): JsonArray = buildJsonArray {
    items.forEach { declaration ->
        add(buildJsonObject {
            put("id", declaration.id)
            declarationMetadata(declaration, evidence, "clang.c-declarations.v1", "declarations")
            location(declaration.file, declaration.range, evidence)
            queryTotal?.let { total -> put("queryTotal", total); put("queryTruncated", queryTruncated) }
        })
    }
}

private fun CCompilerDefinition.render(): JsonObject = buildJsonObject {
    put("id", declaration.id)
    put("requestedSymbolId", requestedSymbolId)
    declarationMetadata(declaration, evidence, "clang.c-navigation.v1", "captured-family")
    location(site.file, site.range, evidence)
    observations(site.translationUnits)
}

private fun CCompilerReferences.render(): JsonArray = buildJsonArray {
    items.forEach { site -> add(buildJsonObject {
        put("symbol", requestedSymbolId)
        declarationMetadata(declaration, evidence, "clang.c-navigation.v1", "captured-family")
        location(site.file, site.range, evidence)
        observations(site.translationUnits)
        put("queryTotal", total)
        put("queryTruncated", truncated)
    }) }
}

private fun JsonObjectBuilder.location(file: Path, range: SourceRange, evidence: CCompilerReadEvidence) {
    val sources = evidence.sources
    val sdkPath = sources.sdkPath(file)
    put("file", ProtocolPath.serialize(sdkPath ?: file))
    put("line", range.start.line + 1)
    put("character", range.start.character)
    put("endLine", range.end.line + 1)
    put("endCharacter", range.end.character)
    if (sources.sdkIdentity != null) {
        put("uri", (sdkPath ?: evidence.root.resolve(file)).toUri().toString())
        put("sourceOwnership", if (sdkPath == null) "WORKSPACE" else "SDK")
        put("readOnly", sdkPath != null)
        sources.sdkRecord(file)?.let { record -> put("sdk", buildJsonObject {
            put("root", record.root.toString())
            put("identity", record.identity)
            put("provenance", record.provenance)
            put("license", record.license)
        }) }
    }
}

private fun JsonObjectBuilder.observations(units: Set<Path>) {
    put("translationUnits", JsonArray(units.sortedBy { it.toString() }.map { JsonPrimitive(ProtocolPath.serialize(it)) }))
}

private fun JsonObjectBuilder.declarationMetadata(
    declaration: CCompilerDeclaration,
    evidence: CCompilerReadEvidence,
    provider: String,
    completeness: String,
) {
    put("name", declaration.name)
    put("kind", when (declaration.kind) {
        CCompilerDeclarationKind.FUNCTION -> Symbol.Kind.FUNCTION
        CCompilerDeclarationKind.PARAMETER -> Symbol.Kind.PARAMETER
        CCompilerDeclarationKind.VARIABLE -> Symbol.Kind.VARIABLE
        CCompilerDeclarationKind.STRUCT, CCompilerDeclarationKind.UNION -> Symbol.Kind.RECORD
        CCompilerDeclarationKind.ENUM -> Symbol.Kind.ENUM
        CCompilerDeclarationKind.TYPEDEF -> Symbol.Kind.TYPE_ALIAS
        CCompilerDeclarationKind.ENUMERATOR -> Symbol.Kind.CONSTANT
        CCompilerDeclarationKind.FIELD -> Symbol.Kind.FIELD
        CCompilerDeclarationKind.LABEL -> Symbol.Kind.UNKNOWN
    }.name)
    put("cKind", declaration.kind.name)
    put("languageId", "c")
    put("translationUnit", ProtocolPath.serialize(declaration.translationUnit))
    put("lookupSpace", declaration.lookupSpace.name)
    put("linkage", declaration.linkage.name)
    put("providerId", provider)
    put("evidence", "compiler")
    put("completeness", completeness)
    put("snapshotHash", evidence.snapshotHash)
    put("compilationContextHash", evidence.compilationContextHash)
    evidence.sources.sdkIdentity?.let { put("sdkInputsIdentity", it) }
    val provenance = evidence.toolchain.provenance
    put("compilerVersion", provenance.clangVersion)
    put("compilerSha256", provenance.evidence.single { it.role == "clang-executable" }.sha256)
    if (evidence.hasSupplementalBindings) {
        put("supplementalBindingProviderId", "clangd.symbolInfo.v22")
        put("clangdVersion", provenance.clangdVersion)
        put("clangdSha256", provenance.evidence.single { it.role == "clangd-executable" }.sha256)
    }
}
