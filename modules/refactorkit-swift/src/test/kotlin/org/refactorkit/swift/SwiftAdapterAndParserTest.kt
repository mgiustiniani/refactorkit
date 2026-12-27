package org.refactorkit.swift

import org.refactorkit.core.Diagnostic
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SwiftAdapterAndParserTest {
    @Test
    fun parsesSwiftcDiagnosticsWithExactUtf16ColumnsPastEmoji() {
        val line = "let x: Int = /* 😀 */ \"oops\""
        val oneBasedByteCol = line.substring(0, line.indexOf("\"oops\"")).toByteArray().size + 1
        val output = "/tmp/swift-demo/Sources/App.swift:1:$oneBasedByteCol: error: cannot convert value of type 'String' to specified type 'Int'"
        val diags = SwiftCompilerDiagnostics.parseCompilerOutput(output, Path.of("/tmp/swift-demo")) { listOf(line) }
        assertEquals(1, diags.size)
        val err = diags.single()
        assertEquals(Path.of("Sources/App.swift"), err.location?.path)
        assertEquals(0, err.location?.range?.start?.line)
        assertEquals(line.indexOf("\"oops\""), err.location?.range?.start?.character)
        assertEquals(Diagnostic.Severity.ERROR, err.severity)
    }

    @Test
    fun publishesSwiftDescriptorAndRunsLiveTypecheckWhenInstalled() {
        val desc = SwiftLanguageAdapter.descriptor(hasSourceKitLsp = true)
        assertEquals("swift", desc.languageId)
        assertEquals(setOf("swift"), desc.extensions)

        val toolchain = SwiftToolchain.fromPathOrNull() ?: return
        val root = Files.createTempDirectory("refactorkit-swift-live-")
        try {
            Files.writeString(root.resolve("Calc.swift"), "func compute(_ x: Int) -> Int { return x + 1 }\n")
            val diags = SwiftCompilerDiagnostics.analyzeFiles(toolchain, root, listOf(Path.of("Calc.swift")))
            assertTrue(diags.none { it.severity == Diagnostic.Severity.ERROR })
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
