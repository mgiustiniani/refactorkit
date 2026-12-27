package org.refactorkit.daemon

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.cpp.CppToolchain
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DaemonCppOperationsTest {
    @Test
    fun cppCapabilitiesDiagnosticsFormatAndManagedRenameWithRollbackWorkOverDaemonRpc() {
        val toolchain = CppToolchain.fromPathOrNull()
        if (toolchain?.clangFormatExecutable == null || toolchain.clangdExecutable == null) return

        val root = Files.createTempDirectory("refactorkit-daemon-cpp-ops-")
        try {
            Files.createDirectories(root.resolve("include"))
            Files.createDirectories(root.resolve("src"))
            val headerUnformatted = "#pragma once\nnamespace calc{int compute(int x);}\n"
            val implSrc = "#include \"math.hpp\"\nnamespace calc {\nint compute(int x) { return x + 1; }\n}\nint main() { return calc::compute(41); }\n"
            Files.writeString(root.resolve("include/math.hpp"), headerUnformatted)
            Files.writeString(root.resolve("src/main.cpp"), implSrc)

            val session = DaemonSession()

            // 1. Capabilities advertise both legacy and modern standards
            val caps = session.dispatch("cpp.capabilities", null).jsonObject
            assertTrue(caps.getValue("available").jsonPrimitive.boolean)
            val cStds = caps.getValue("standards").jsonObject.getValue("c").jsonArray.map { it.jsonPrimitive.content }
            val cppStds = caps.getValue("standards").jsonObject.getValue("cpp").jsonArray.map { it.jsonPrimitive.content }
            assertTrue("c89" in cStds && "c23" in cStds)
            assertTrue("c++98" in cppStds && "c++20" in cppStds && "c++23" in cppStds && "c++26" in cppStds)

            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

            // 2. Diagnostics under explicit standard (c++23 and legacy c++98)
            val diag23 = session.dispatch(
                "cpp.diagnostics",
                buildJsonObject {
                    put("file", "src/main.cpp")
                    put("standard", "c++23")
                },
            ).jsonObject
            assertTrue(diag23.getValue("available").jsonPrimitive.boolean)
            assertEquals("clang++", diag23.getValue("provider").jsonPrimitive.content)
            assertEquals(0, diag23.getValue("diagnostics").jsonArray.size)

            val diag98 = session.dispatch(
                "cpp.diagnostics",
                buildJsonObject {
                    put("file", "src/main.cpp")
                    put("standard", "c++98")
                },
            ).jsonObject
            assertEquals(0, diag98.getValue("diagnostics").jsonArray.size)

            // 3. cpp.format.preview -> refactor.apply
            val fmtPreview = session.dispatch(
                "cpp.format.preview",
                buildJsonObject {
                    put("file", "include/math.hpp")
                    put("standard", "c++20")
                },
            ).jsonObject
            assertEquals("PREVIEW", fmtPreview.getValue("status").jsonPrimitive.content)
            val fmtPlanId = fmtPreview.getValue("planId").jsonPrimitive.content
            val fmtApply = session.dispatch(
                "refactor.apply",
                buildJsonObject { put("planId", fmtPlanId) },
            ).jsonObject
            assertEquals("applied", fmtApply.getValue("status").jsonPrimitive.content)
            val formattedHeader = Files.readString(root.resolve("include/math.hpp"))
            assertTrue(formattedHeader.contains("namespace calc {"))

            // 4. cpp.rename.preview -> refactor.apply -> patch.rollback
            val headerLines = formattedHeader.lines()
            val computeLineIdx = headerLines.indexOfFirst { it.contains("compute") }
            val computeColIdx = headerLines[computeLineIdx].indexOf("compute")

            val renamePreview = session.dispatch(
                "cpp.rename.preview",
                buildJsonObject {
                    put("file", "include/math.hpp")
                    put("line", computeLineIdx)
                    put("character", computeColIdx)
                    put("newName", "calculate")
                    put("standard", "c++20")
                },
            ).jsonObject
            assertEquals("PREVIEW", renamePreview.getValue("status").jsonPrimitive.content)
            val affected = renamePreview.getValue("affectedFiles").jsonArray.map { it.jsonPrimitive.content }.toSet()
            assertEquals(setOf("include/math.hpp", "src/main.cpp"), affected)
            val renamePlanId = renamePreview.getValue("planId").jsonPrimitive.content

            val renameApply = session.dispatch(
                "refactor.apply",
                buildJsonObject { put("planId", renamePlanId) },
            ).jsonObject
            assertEquals("applied", renameApply.getValue("status").jsonPrimitive.content)
            val txId = renameApply.getValue("transactionId").jsonPrimitive.content
            assertTrue(Files.readString(root.resolve("include/math.hpp")).contains("calculate"))
            assertTrue(Files.readString(root.resolve("src/main.cpp")).contains("calc::calculate(41)"))

            val rollback = session.dispatch(
                "patch.rollback",
                buildJsonObject { put("transactionId", txId) },
            ).jsonObject
            assertEquals("rolledBack", rollback.getValue("status").jsonPrimitive.content)
            assertEquals(formattedHeader, Files.readString(root.resolve("include/math.hpp")))
            assertEquals(implSrc, Files.readString(root.resolve("src/main.cpp")))
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
