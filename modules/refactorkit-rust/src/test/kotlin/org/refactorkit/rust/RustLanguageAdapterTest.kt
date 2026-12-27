package org.refactorkit.rust

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticLocationPrecision
import org.refactorkit.core.FileEdit
import org.refactorkit.core.LanguageCapabilityProtocol
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.SourceFile
import org.refactorkit.core.Workspace
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RustLanguageAdapterTest {
    private val toolchain: RustToolchain by lazy {
        assertNotNull(RustToolchain.fromPathOrNull(), "rustc must be installed to run RustLanguageAdapterTest")
    }

    @Test
    fun reportsRealTypeErrorWithExactUtf16RangePastSupplementaryEmoji() {
        val source = "pub fn demo() -> i32 { let _s = \"😀\"; \"not_an_int\" }\n"
        val file = SourceFile(Path.of("src/lib.rs"), source, "rust")
        val adapter = RustLanguageAdapter(toolchain)

        val result = adapter.parse(file)
        val err = result.diagnostics.firstOrNull { it.severity == Diagnostic.Severity.ERROR }
        assertNotNull(err, "expected real rustc type error, got: ${result.diagnostics}")
        assertEquals("E0308", err.code)
        assertEquals(DiagnosticLocationPrecision.EXACT_RANGE, err.locationPrecision)
        val loc = assertNotNull(err.location)
        assertEquals(0, loc.range.start.line)
        // UTF-16 offset of `"not_an_int"` past `😀` (surrogate pair = 2 UTF-16 code units).
        val expectedStart = source.indexOf("\"not_an_int\"")
        assertEquals(expectedStart, loc.range.start.character)
    }

    @Test
    fun cleanLibraryProducesNoErrors() {
        val source = "pub fn add(a: i32, b: i32) -> i32 { a + b }\n"
        val file = SourceFile(Path.of("src/lib.rs"), source, "rust")
        val adapter = RustLanguageAdapter(toolchain)

        val diagnostics = adapter.parse(file).diagnostics
        assertTrue(diagnostics.none { it.severity == Diagnostic.Severity.ERROR }, "unexpected errors: $diagnostics")
    }

    @Test
    fun previewsRealRustfmtFormattingAndRefusesSemanticMutationsWithoutAnalyzer() {
        assertNotNull(toolchain.rustfmtExecutable, "rustfmt must be installed for formatting preview test")
        val unformatted = "pub fn   add(a:i32,b:i32)->i32{a+b}\n"
        val file = SourceFile(Path.of("src/lib.rs"), unformatted, "rust")
        val snapshot = ProjectSnapshot(workspace = Workspace(Path.of(".")), modules = emptyList(), files = listOf(file))
        val adapter = RustLanguageAdapter(toolchain)

        val formatPlan = adapter.applyRefactoring(
            RefactoringRequest(operation = "formatFile", snapshot = snapshot, arguments = mapOf("file" to "src/lib.rs")),
        )
        assertEquals(PatchStatus.PREVIEW, formatPlan.status)
        assertEquals(setOf(Path.of("src/lib.rs")), formatPlan.affectedFiles)
        val edit = formatPlan.workspaceEdit.edits.single() as FileEdit.Modify
        assertEquals("pub fn add(a: i32, b: i32) -> i32 {\n    a + b\n}\n", edit.textEdits.single().newText)

        // Already formatted -> zero edits.
        val formattedFile = SourceFile(Path.of("src/lib.rs"), edit.textEdits.single().newText, "rust")
        val cleanSnap = ProjectSnapshot(workspace = Workspace(Path.of(".")), modules = emptyList(), files = listOf(formattedFile))
        val cleanPlan = adapter.applyRefactoring(
            RefactoringRequest(operation = "formatFile", snapshot = cleanSnap, arguments = mapOf("file" to "src/lib.rs")),
        )
        assertEquals(PatchStatus.PREVIEW, cleanPlan.status)
        assertTrue(cleanPlan.affectedFiles.isEmpty())

        // Semantic mutation refuses honestly whether or not rust-analyzer is present on the host.
        val renamePlan = adapter.applyRefactoring(RefactoringRequest(operation = "renameSymbol", snapshot = snapshot))
        assertEquals(PatchStatus.REFUSED, renamePlan.status)
        val expectedRefusal = if (toolchain.rustAnalyzerExecutable == null) {
            "rust.rustAnalyzerUnavailable"
        } else {
            "rust.operationUnsupported"
        }
        assertEquals(expectedRefusal, renamePlan.refusalCode)
    }

    @Test
    fun probesVersionsPublishesHonestCapabilitiesAndValidatesPaths() {
        val versions = toolchain.probeVersions()
        assertNotNull(versions.rustc)
        assertTrue(versions.rustc.startsWith("rustc "))

        val rendered = LanguageCapabilityProtocol.render(listOf(RustLanguageAdapter.descriptor(hasRustfmt = true)))
        val adapterJson = rendered.getValue("adapters").jsonArray.single().jsonObject
        assertEquals("rust", adapterJson.getValue("languageId").jsonPrimitive.content)
        val byOp = adapterJson.getValue("capabilities").jsonArray
            .map { it.jsonObject }
            .associateBy { it.getValue("operation").jsonPrimitive.content }
        assertEquals("compiler", byOp.getValue("diagnostics").getValue("evidence").jsonPrimitive.content)
        assertEquals("proposal-only", byOp.getValue("formatFile").getValue("mutationAuthority").jsonPrimitive.content)
        assertEquals("refused", byOp.getValue("renameSymbol").getValue("stability").jsonPrimitive.content)

        assertFailsWith<IllegalArgumentException> { RustToolchain(Path.of("rustc")) }
        assertFailsWith<IllegalArgumentException> { RustToolchain(Path.of("/nonexistent/refactorkit-rustc")) }
    }
}
