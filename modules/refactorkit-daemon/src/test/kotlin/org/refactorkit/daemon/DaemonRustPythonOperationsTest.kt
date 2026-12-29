package org.refactorkit.daemon

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.python.PythonToolchain
import org.refactorkit.rust.RustToolchain
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DaemonRustPythonOperationsTest {
    @Test
    fun rustDiagnosticsFormatAndManagedRenameWithRollbackWorkOverDaemonRpc() {
        val toolchain = RustToolchain.fromPathOrNull()
        if (toolchain?.cargoExecutable == null || toolchain.rustfmtExecutable == null || toolchain.rustAnalyzerExecutable == null) {
            return
        }

        val root = Files.createTempDirectory("refactorkit-daemon-rust-ops-")
        try {
            Files.createDirectories(root.resolve("src"))
            Files.writeString(
                root.resolve("Cargo.toml"),
                """
                [package]
                name = "daemon_rust_sample"
                version = "0.1.0"
                edition = "2021"
                """.trimIndent() + "\n",
            )
            val helperUnformatted = "pub fn compute(x:i32)->i32{x+1}\n"
            val libSrc = "pub mod helper;\n\npub fn run(v: i32) -> i32 {\n    helper::compute(v)\n}\n"
            Files.writeString(root.resolve("src/helper.rs"), helperUnformatted)
            Files.writeString(root.resolve("src/lib.rs"), libSrc)

            val session = DaemonSession()
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

            // 1. Diagnostics
            val diagRes = session.dispatch("rust.diagnostics", buildJsonObject {}).jsonObject
            assertTrue(diagRes.getValue("available").jsonPrimitive.boolean)
            assertEquals("cargo-check", diagRes.getValue("provider").jsonPrimitive.content)

            // 2. rust.format.preview -> refactor.apply
            val fmtPreview = session.dispatch(
                "rust.format.preview",
                buildJsonObject { put("file", "src/helper.rs") },
            ).jsonObject
            val fmtPlanId = fmtPreview.getValue("planId").jsonPrimitive.content
            assertEquals("PREVIEW", fmtPreview.getValue("status").jsonPrimitive.content)
            assertTrue(fmtPreview.getValue("renderedDiff").jsonPrimitive.content.contains("x + 1"))

            val fmtApply = session.dispatch(
                "refactor.apply",
                buildJsonObject { put("planId", fmtPlanId) },
            ).jsonObject
            assertEquals("applied", fmtApply.getValue("status").jsonPrimitive.content)
            val formattedHelper = Files.readString(root.resolve("src/helper.rs"))
            assertTrue(formattedHelper.contains("pub fn compute(x: i32) -> i32"))

            // 3. rust.rename.preview -> refactor.apply -> patch.rollback
            val renamePreview = session.dispatch(
                "rust.rename.preview",
                buildJsonObject {
                    put("file", "src/helper.rs")
                    put("line", 0)
                    put("character", 7)
                    put("newName", "calculate")
                },
            ).jsonObject
            assertEquals("PREVIEW", renamePreview.getValue("status").jsonPrimitive.content)
            val affected = renamePreview.getValue("affectedFiles").jsonArray.map { it.jsonPrimitive.content }.toSet()
            assertEquals(setOf("src/helper.rs", "src/lib.rs"), affected)
            val renamePlanId = renamePreview.getValue("planId").jsonPrimitive.content

            val renameApply = session.dispatch(
                "refactor.apply",
                buildJsonObject { put("planId", renamePlanId) },
            ).jsonObject
            assertEquals("applied", renameApply.getValue("status").jsonPrimitive.content)
            val txId = renameApply.getValue("transactionId").jsonPrimitive.content
            assertTrue(Files.readString(root.resolve("src/helper.rs")).contains("pub fn calculate"))
            assertTrue(Files.readString(root.resolve("src/lib.rs")).contains("helper::calculate(v)"))

            val rollback = session.dispatch(
                "patch.rollback",
                buildJsonObject { put("transactionId", txId) },
            ).jsonObject
            assertEquals("rolledBack", rollback.getValue("status").jsonPrimitive.content)
            assertEquals(formattedHelper, Files.readString(root.resolve("src/helper.rs")))
            assertEquals(libSrc, Files.readString(root.resolve("src/lib.rs")))
        } finally {
            runCatching {
                Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    @Test
    fun pythonDiagnosticsAndManagedRenameWithRollbackWorkOverDaemonRpc() {
        val toolchain = PythonToolchain.fromPathOrNull()
        if (toolchain?.pyrightExecutable == null || toolchain.pyrightLangServerExecutable == null) {
            return
        }

        val root = Files.createTempDirectory("refactorkit-daemon-python-ops-")
        try {
            val helperUnformatted = "def compute( value:int )->int:\n    return value+1\n"
            val appSrc = "from helper import compute\n\nresult: int = compute(41)\n"
            Files.writeString(root.resolve("helper.py"), helperUnformatted)
            Files.writeString(root.resolve("app.py"), appSrc)

            val session = DaemonSession()
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

            // 1. Diagnostics
            val diagRes = session.dispatch("python.diagnostics", buildJsonObject {}).jsonObject
            assertTrue(diagRes.getValue("available").jsonPrimitive.boolean)
            assertEquals("pyright", diagRes.getValue("provider").jsonPrimitive.content)
            assertEquals(0, diagRes.getValue("diagnostics").jsonArray.size)

            // 1b. Optional live ruff formatting preview -> apply if ruff is installed
            val helperSrc = if (toolchain.ruffExecutable != null) {
                val fmtPreview = session.dispatch(
                    "python.format.preview",
                    buildJsonObject { put("file", "helper.py") },
                ).jsonObject
                assertEquals("PREVIEW", fmtPreview.getValue("status").jsonPrimitive.content)
                assertTrue(fmtPreview.getValue("renderedDiff").jsonPrimitive.content.contains("def compute(value: int) -> int:"))
                val fmtApply = session.dispatch(
                    "refactor.apply",
                    buildJsonObject { put("planId", fmtPreview.getValue("planId").jsonPrimitive.content) },
                ).jsonObject
                assertEquals("applied", fmtApply.getValue("status").jsonPrimitive.content)
                Files.readString(root.resolve("helper.py"))
            } else {
                helperUnformatted
            }

            // 2. python.rename.preview -> refactor.apply -> patch.rollback
            val renamePreview = session.dispatch(
                "python.rename.preview",
                buildJsonObject {
                    put("file", "helper.py")
                    put("line", 0)
                    put("character", 6)
                    put("newName", "calculate")
                },
            ).jsonObject
            assertEquals("PREVIEW", renamePreview.getValue("status").jsonPrimitive.content)
            val affected = renamePreview.getValue("affectedFiles").jsonArray.map { it.jsonPrimitive.content }.toSet()
            assertEquals(setOf("helper.py", "app.py"), affected)
            val planId = renamePreview.getValue("planId").jsonPrimitive.content

            val apply = session.dispatch(
                "refactor.apply",
                buildJsonObject { put("planId", planId) },
            ).jsonObject
            assertEquals("applied", apply.getValue("status").jsonPrimitive.content)
            val txId = apply.getValue("transactionId").jsonPrimitive.content
            assertTrue(Files.readString(root.resolve("helper.py")).contains("def calculate"))
            assertTrue(Files.readString(root.resolve("app.py")).contains("from helper import calculate"))

            val rollback = session.dispatch(
                "patch.rollback",
                buildJsonObject { put("transactionId", txId) },
            ).jsonObject
            assertEquals("rolledBack", rollback.getValue("status").jsonPrimitive.content)
            assertEquals(helperSrc, Files.readString(root.resolve("helper.py")))
            assertEquals(appSrc, Files.readString(root.resolve("app.py")))
        } finally {
            runCatching {
                Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }
}
