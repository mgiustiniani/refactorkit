package org.refactorkit.rust

import org.refactorkit.core.Diagnostic
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RustCargoWorkspaceTest {
    private val toolchain: RustToolchain by lazy {
        assertNotNull(RustToolchain.fromPathOrNull(), "rustc/cargo must be installed")
    }

    @Test
    fun inspectsRealCargoMetadataAndReportsTypeErrorsWithUtf16Ranges() {
        val tempRoot = Files.createTempDirectory("refactorkit-cargo-ws-")
        try {
            Files.createDirectories(tempRoot.resolve("src"))
            Files.writeString(
                tempRoot.resolve("Cargo.toml"),
                """
                [package]
                name = "sample_crate"
                version = "0.1.0"
                edition = "2021"
                """.trimIndent() + "\n",
            )
            val libSource = "pub fn value() -> i32 { let _s = \"😀\"; \"bad\" }\n"
            Files.writeString(tempRoot.resolve("src/lib.rs"), libSource)

            val metadata = RustCargoWorkspace.inspect(toolchain, tempRoot)
            val available = assertIs<CargoMetadataResult.Available>(metadata)
            assertEquals(1, available.model.packages.size)
            val pkg = available.model.packages.single()
            assertEquals("sample_crate", pkg.name)
            assertEquals("2021", pkg.edition)
            assertTrue(pkg.targets.any { it.name == "sample_crate" && "lib" in it.kinds })

            val diagnostics = RustCargoWorkspace.check(toolchain, tempRoot)
            val err = diagnostics.firstOrNull { it.severity == Diagnostic.Severity.ERROR && it.code == "E0308" }
            assertNotNull(err, "expected E0308 from cargo check, got: $diagnostics")
            val loc = assertNotNull(err.location)
            assertEquals(Path.of("src/lib.rs"), loc.path)
            assertEquals(0, loc.range.start.line)
            assertEquals(libSource.indexOf("\"bad\""), loc.range.start.character)

            // Fix and confirm clean check.
            Files.writeString(tempRoot.resolve("src/lib.rs"), "pub fn value() -> i32 { 42 }\n")
            val clean = RustCargoWorkspace.check(toolchain, tempRoot)
            assertTrue(clean.none { it.severity == Diagnostic.Severity.ERROR }, "expected clean check, got: $clean")
        } finally {
            runCatching {
                Files.walk(tempRoot)
                    .sorted(Comparator.reverseOrder())
                    .forEach(Files::deleteIfExists)
            }
        }
    }

    @Test
    fun refusesMissingCargoManifest() {
        val tempRoot = Files.createTempDirectory("refactorkit-no-cargo-")
        try {
            val result = RustCargoWorkspace.inspect(toolchain, tempRoot)
            val refused = assertIs<CargoMetadataResult.Refused>(result)
            assertEquals("rust.cargoManifestMissing", refused.diagnostic.code)
        } finally {
            Files.deleteIfExists(tempRoot)
        }
    }
}
