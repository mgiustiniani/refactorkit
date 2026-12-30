package org.refactorkit.daemon

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.cpp.CppToolchain
import org.refactorkit.go.GoToolchain
import org.refactorkit.python.PythonToolchain
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DaemonLanguageNavigationTest {
    @Test
    fun resolvesCrossFilePythonDefinitionAndReferencesViaPyrightLangserver() {
        val toolchain = PythonToolchain.fromPathOrNull()
        if (toolchain?.pyrightLangServerExecutable == null) return

        val root = Files.createTempDirectory("refactorkit-nav-python-")
        try {
            Files.writeString(
                root.resolve("math_utils.py"),
                "def compute_total(a: int, b: int) -> int:\n    return a + b\n",
            )
            Files.writeString(
                root.resolve("main.py"),
                "from math_utils import compute_total\n\nresult = compute_total(10, 32)\n",
            )
            val session = DaemonSession()
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

            val defRes = session.dispatch(
                "language.definition",
                buildJsonObject {
                    put("languageId", "python")
                    put("file", "main.py")
                    put("line", 2)
                    put("character", 12)
                },
            ).jsonObject
            assertEquals("python", defRes.getValue("languageId").jsonPrimitive.content)
            assertEquals("pyright-langserver", defRes.getValue("provider").jsonPrimitive.content)
            val defLocs = defRes.getValue("locations").jsonArray
            assertTrue(defLocs.isNotEmpty(), "Expected definition locations from pyright-langserver")
            val targetDef = defLocs.first { it.jsonObject.getValue("file").jsonPrimitive.content == "math_utils.py" }.jsonObject
            assertEquals(0, targetDef.getValue("line").jsonPrimitive.int)
            assertTrue(targetDef.getValue("preview").jsonPrimitive.content.contains("def compute_total"))

            val refRes = session.dispatch(
                "language.references",
                buildJsonObject {
                    put("languageId", "python")
                    put("file", "math_utils.py")
                    put("line", 0)
                    put("character", 6)
                },
            ).jsonObject
            val refFiles = refRes.getValue("locations").jsonArray
                .map { it.jsonObject.getValue("file").jsonPrimitive.content }
                .toSet()
            assertTrue("math_utils.py" in refFiles && "main.py" in refFiles, "Expected references across files, got $refFiles")
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun resolvesCrossFileGoDefinitionAndReferencesViaGopls() {
        val toolchain = GoToolchain.fromPathOrNull()
        if (toolchain?.goplsExecutable == null) return

        val root = Files.createTempDirectory("refactorkit-nav-go-")
        try {
            Files.writeString(root.resolve("go.mod"), "module example.com/navdemo\n\ngo 1.22\n")
            Files.writeString(
                root.resolve("math.go"),
                "package navdemo\n\nfunc ComputeSum(a int, b int) int {\n\treturn a + b\n}\n",
            )
            Files.writeString(
                root.resolve("app.go"),
                "package navdemo\n\nfunc Run() int {\n\treturn ComputeSum(20, 22)\n}\n",
            )
            val session = DaemonSession()
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

            val defRes = session.dispatch(
                "language.definition",
                buildJsonObject {
                    put("languageId", "go")
                    put("file", "app.go")
                    put("line", 3)
                    put("character", 10)
                },
            ).jsonObject
            assertEquals("gopls", defRes.getValue("provider").jsonPrimitive.content)
            val defLocs = defRes.getValue("locations").jsonArray
            assertTrue(defLocs.any { it.jsonObject.getValue("file").jsonPrimitive.content == "math.go" })

            val refRes = session.dispatch(
                "language.references",
                buildJsonObject {
                    put("languageId", "go")
                    put("file", "math.go")
                    put("line", 2)
                    put("character", 7)
                },
            ).jsonObject
            val refFiles = refRes.getValue("locations").jsonArray
                .map { it.jsonObject.getValue("file").jsonPrimitive.content }
                .toSet()
            assertEquals(setOf("app.go", "math.go"), refFiles)

            val docSyms = session.dispatch(
                "language.documentSymbols",
                buildJsonObject {
                    put("languageId", "go")
                    put("file", "math.go")
                },
            ).jsonObject
            assertEquals("gopls", docSyms.getValue("provider").jsonPrimitive.content)
            val docSymNames = docSyms.getValue("symbols").jsonArray
                .map { it.jsonObject.getValue("name").jsonPrimitive.content }
            assertTrue("ComputeSum" in docSymNames, "Expected ComputeSum in documentSymbols, got $docSymNames")

            val wsSyms = session.dispatch(
                "language.workspaceSymbols",
                buildJsonObject {
                    put("languageId", "go")
                    put("query", "ComputeSum")
                },
            ).jsonObject
            val wsSymNames = wsSyms.getValue("symbols").jsonArray
                .map { it.jsonObject.getValue("name").jsonPrimitive.content }
            assertTrue(wsSymNames.any { it.contains("ComputeSum") }, "Expected ComputeSum in workspaceSymbols, got $wsSymNames")

            // Test unsaved buffer overlay (`unsavedContent`): add `DraftMultiply` ONLY in memory!
            val savedDiskBefore = Files.readString(root.resolve("app.go"))
            val unsavedAppGo = """
                package navdemo

                // DraftMultiply multiplies two integers in an unsaved editor buffer.
                func DraftMultiply(left int, right int) int {
                    return left * right
                }

                func Run() int {
                    val := DraftMultiply(6, 7)
                    return ComputeSum(val, 0)
                }
            """.trimIndent() + "\n"

            val overlayOutline = session.dispatch(
                "language.documentSymbols",
                buildJsonObject {
                    put("languageId", "go")
                    put("file", "app.go")
                    put("unsavedContent", unsavedAppGo)
                },
            ).jsonObject
            val overlaySymNames = overlayOutline.getValue("symbols").jsonArray
                .map { it.jsonObject.getValue("name").jsonPrimitive.content }
            assertTrue("DraftMultiply" in overlaySymNames, "Expected unsaved DraftMultiply in outline, got $overlaySymNames")

            val hoverRes = session.dispatch(
                "language.hover",
                buildJsonObject {
                    put("languageId", "go")
                    put("file", "app.go")
                    put("line", 8)
                    put("character", 15)
                    put("unsavedContent", unsavedAppGo)
                },
            ).jsonObject
            val hoverMarkdown = hoverRes.getValue("hover").jsonObject.getValue("markdown").jsonPrimitive.content
            assertTrue(hoverMarkdown.contains("DraftMultiply"), "Expected DraftMultiply in hover, got $hoverMarkdown")

            val sigRes = session.dispatch(
                "language.signatureHelp",
                buildJsonObject {
                    put("languageId", "go")
                    put("file", "app.go")
                    put("line", 8)
                    put("character", 26)
                    put("triggerCharacter", "(")
                    put("unsavedContent", unsavedAppGo)
                },
            ).jsonObject
            val sigHelp = sigRes.getValue("signatureHelp").jsonObject
            val sigLabels = sigHelp.getValue("signatures").jsonArray
                .map { it.jsonObject.getValue("label").jsonPrimitive.content }
            assertTrue(sigLabels.any { it.contains("DraftMultiply") }, "Expected DraftMultiply signature, got $sigLabels")

            val compRes = session.dispatch(
                "language.completion",
                buildJsonObject {
                    put("languageId", "go")
                    put("file", "app.go")
                    put("line", 8)
                    put("character", 18)
                    put("unsavedContent", unsavedAppGo)
                },
            ).jsonObject
            val compLabels = compRes.getValue("items").jsonArray
                .map { it.jsonObject.getValue("label").jsonPrimitive.content }
            assertTrue(compLabels.any { it.startsWith("DraftMultiply") }, "Expected DraftMultiply completion, got $compLabels")

            // Verify saved file on disk was NEVER modified by unsaved overlay operations!
            assertEquals(savedDiskBefore, Files.readString(root.resolve("app.go")))
            session.close()
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun resolvesCppDefinitionAndRejectsUnsafePaths() {
        val toolchain = CppToolchain.fromPathOrNull()
        if (toolchain?.clangdExecutable == null) return

        val root = Files.createTempDirectory("refactorkit-nav-cpp-")
        try {
            Files.writeString(
                root.resolve("calc.hpp"),
                "#pragma once\nint multiply_values(int a, int b);\n",
            )
            Files.writeString(
                root.resolve("calc.cpp"),
                "#include \"calc.hpp\"\nint multiply_values(int a, int b) { return a * b; }\nint caller() { return multiply_values(6, 7); }\n",
            )
            val session = DaemonSession()
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

            val defRes = session.dispatch(
                "language.definition",
                buildJsonObject {
                    put("languageId", "cpp")
                    put("file", "calc.cpp")
                    put("line", 2)
                    put("character", 25)
                    put("standard", "c++20")
                },
            ).jsonObject
            assertEquals("clangd", defRes.getValue("provider").jsonPrimitive.content)
            val defLocs = defRes.getValue("locations").jsonArray
            assertTrue(defLocs.isNotEmpty())
            assertEquals("calc.cpp", defLocs.first().jsonObject.getValue("file").jsonPrimitive.content)
            assertEquals(1, defLocs.first().jsonObject.getValue("line").jsonPrimitive.int)

            val ex = assertFailsWith<JsonRpcException> {
                session.dispatch(
                    "language.definition",
                    buildJsonObject {
                        put("languageId", "cpp")
                        put("file", "../escape.cpp")
                        put("line", 0)
                        put("character", 0)
                    },
                )
            }
            assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, ex.code)
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
