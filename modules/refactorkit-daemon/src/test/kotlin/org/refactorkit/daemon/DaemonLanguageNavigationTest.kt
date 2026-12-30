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
import org.refactorkit.groovy.GroovyToolchain
import org.refactorkit.python.PythonToolchain
import org.refactorkit.typescript.TypeScriptAutoToolchain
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

            // Test callHierarchy on ComputeSum in math.go (incoming from Run in app.go)
            val hierarchyRes = session.dispatch(
                "language.callHierarchy",
                buildJsonObject {
                    put("languageId", "go")
                    put("file", "math.go")
                    put("line", 2)
                    put("character", 7)
                    put("direction", "incoming")
                },
            ).jsonObject
            assertEquals("ComputeSum", hierarchyRes.getValue("target").jsonObject.getValue("name").jsonPrimitive.content)
            val incomingNames = hierarchyRes.getValue("incoming").jsonArray
                .map { it.jsonObject.getValue("node").jsonObject.getValue("name").jsonPrimitive.content }
            assertTrue("Run" in incomingNames, "Expected Run in incoming callHierarchy, got $incomingNames")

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

    @Test
    fun supportsGroovySemanticHierarchyEditorAssistAndWalRefactorings() {
        val toolchain = GroovyToolchain.fromPathOrNull()
        if (toolchain?.groovyExecutable == null) return

        val root = Files.createTempDirectory("refactorkit-nav-groovy-")
        try {
            val greeterSource = """
                package demo

                import java.util.Date
                import java.util.Collections

                interface Greeter {
                    String greet(String person)
                }

                class FriendlyGreeter implements Greeter {
                    String prefix = "Hello"

                    String greet(String person) {
                        return formatGreeting(person)
                    }

                    String formatGreeting(String target) {
                        return prefix + ", " + target
                    }
                }
            """.trimIndent() + "\n"
            Files.writeString(root.resolve("Greeter.groovy"), greeterSource)

            val session = DaemonSession()
            session.use {
                session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

                val docSyms = session.dispatch(
                    "language.documentSymbols",
                    buildJsonObject {
                        put("languageId", "groovy")
                        put("file", "Greeter.groovy")
                    },
                ).jsonObject
                assertEquals("groovy-ast", docSyms.getValue("provider").jsonPrimitive.content)
                val topNames = docSyms.getValue("symbols").jsonArray
                    .map { it.jsonObject.getValue("name").jsonPrimitive.content }
                assertTrue("Greeter" in topNames && "FriendlyGreeter" in topNames, "Got $topNames")

                val implRes = session.dispatch(
                    "language.implementation",
                    buildJsonObject {
                        put("languageId", "groovy")
                        put("file", "Greeter.groovy")
                        put("line", 5)
                        put("character", 12)
                    },
                ).jsonObject
                val implPreviews = implRes.getValue("locations").jsonArray
                    .mapNotNull { it.jsonObject["preview"]?.jsonPrimitive?.content }
                assertTrue(implPreviews.any { it.contains("FriendlyGreeter") }, "Expected FriendlyGreeter implementation, got $implPreviews")

                val callRes = session.dispatch(
                    "language.callHierarchy",
                    buildJsonObject {
                        put("languageId", "groovy")
                        put("file", "Greeter.groovy")
                        put("line", 16)
                        put("character", 14)
                    },
                ).jsonObject
                assertEquals("formatGreeting", callRes.getValue("target").jsonObject.getValue("name").jsonPrimitive.content)
                val callers = callRes.getValue("incoming").jsonArray
                    .map { it.jsonObject.getValue("node").jsonObject.getValue("name").jsonPrimitive.content }
                assertTrue("greet" in callers, "Expected greet as incoming caller, got $callers")

                val orgPreview = session.dispatch(
                    "language.organizeImports.preview",
                    buildJsonObject {
                        put("languageId", "groovy")
                        put("file", "Greeter.groovy")
                    },
                ).jsonObject
                assertEquals("PREVIEW", orgPreview.getValue("status").jsonPrimitive.content)
                assertTrue(orgPreview.getValue("renderedDiff").jsonPrimitive.content.contains("-import java.util.Date"))
                session.dispatch(
                    "refactor.discard",
                    buildJsonObject { put("planId", orgPreview.getValue("planId").jsonPrimitive.content) },
                )

                val renamePreview = session.dispatch(
                    "groovy.rename.preview",
                    buildJsonObject {
                        put("file", "Greeter.groovy")
                        put("line", 16)
                        put("character", 14)
                        put("newName", "buildGreeting")
                    },
                ).jsonObject
                assertEquals("PREVIEW", renamePreview.getValue("status").jsonPrimitive.content)
                val planId = renamePreview.getValue("planId").jsonPrimitive.content
                val applied = session.dispatch("refactor.apply", buildJsonObject { put("planId", planId) }).jsonObject
                val txId = applied.getValue("transactionId").jsonPrimitive.content
                assertTrue(Files.readString(root.resolve("Greeter.groovy")).contains("buildGreeting(person)"))

                session.dispatch("patch.rollback", buildJsonObject { put("transactionId", txId) })
                assertEquals(greeterSource, Files.readString(root.resolve("Greeter.groovy")))
            }
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun previewsAndAppliesPythonOrganizeImportsAndAstExtractWithRollback() {
        val toolchain = PythonToolchain.fromPathOrNull() ?: return

        val root = Files.createTempDirectory("refactorkit-refactor-python-")
        try {
            val original = "import sys\nimport math\n\ndef area(r: float) -> float:\n    return math.pi * (r * r)\n"
            Files.writeString(root.resolve("geom.py"), original)

            val session = DaemonSession()
            session.use {
                session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

                val orgPreview = session.dispatch(
                    "language.organizeImports.preview",
                    buildJsonObject {
                        put("languageId", "python")
                        put("file", "geom.py")
                    },
                ).jsonObject
                assertEquals("PREVIEW", orgPreview.getValue("status").jsonPrimitive.content)
                assertTrue(orgPreview.getValue("renderedDiff").jsonPrimitive.content.contains("-import sys"))
                session.dispatch(
                    "refactor.discard",
                    buildJsonObject { put("planId", orgPreview.getValue("planId").jsonPrimitive.content) },
                )

                // Extract `(r * r)` on line 4 cols 21..28 into local variable `radius_sq`
                val extPreview = session.dispatch(
                    "language.extract.preview",
                    buildJsonObject {
                        put("languageId", "python")
                        put("file", "geom.py")
                        put("startLine", 4)
                        put("startCharacter", 21)
                        put("endLine", 4)
                        put("endCharacter", 28)
                        put("kind", "variable")
                        put("newName", "radius_sq")
                    },
                ).jsonObject
                assertEquals("PREVIEW", extPreview.getValue("status").jsonPrimitive.content)
                val extPlanId = extPreview.getValue("planId").jsonPrimitive.content
                val applied = session.dispatch("refactor.apply", buildJsonObject { put("planId", extPlanId) }).jsonObject
                val txId = applied.getValue("transactionId").jsonPrimitive.content
                val updatedDisk = Files.readString(root.resolve("geom.py"))
                assertTrue(updatedDisk.contains("radius_sq = (r * r)"), "Got:\n$updatedDisk")

                session.dispatch("patch.rollback", buildJsonObject { put("transactionId", txId) })
                assertEquals(original, Files.readString(root.resolve("geom.py")))
            }
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun resolvesTypeScriptHierarchiesOverlaysAndWalRefactoringsIncludingFileRelocation() {
        val root = Files.createTempDirectory("refactorkit-ts-managed-")
        try {
            if (TypeScriptAutoToolchain.discover(root) == null) return

            Files.writeString(
                root.resolve("tsconfig.json"),
                """{"compilerOptions":{"target":"ES2022","module":"ESNext","moduleResolution":"Bundler","strict":true,"noEmit":true}}""",
            )
            Files.createDirectories(root.resolve("src"))
            val constantsSource = "export const BASE_OFFSET = 5;\nexport const UNUSED_TOKEN = 99;\n"
            val mathSource = """
                import { UNUSED_TOKEN, BASE_OFFSET } from "./constants";

                export interface Calculator {
                  compute(a: number, b: number): number;
                }

                export class StandardCalculator implements Calculator {
                  compute(a: number, b: number): number {
                    return a + b + BASE_OFFSET;
                  }
                }

                export function computeTotal(a: number, b: number): number {
                  return new StandardCalculator().compute(a, b);
                }
            """.trimIndent() + "\n"
            val appSource = """
                import { computeTotal } from "./math";

                export function runPipeline(seed: number): number {
                  return computeTotal(seed, seed * 2);
                }
            """.trimIndent() + "\n"

            Files.writeString(root.resolve("src/constants.ts"), constantsSource)
            Files.writeString(root.resolve("src/math.ts"), mathSource)
            Files.writeString(root.resolve("src/app.ts"), appSource)

            val session = DaemonSession()
            session.use {
                session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

                val caps = session.dispatch("typescript.capabilities", null).jsonObject
                assertTrue(caps.getValue("available").jsonPrimitive.content.toBoolean())

                // 1. Cross-file Definition & Implementation & Call Hierarchy
                val defRes = session.dispatch(
                    "language.definition",
                    buildJsonObject {
                        put("languageId", "typescript")
                        put("file", "src/app.ts")
                        put("line", 3)
                        put("character", 12)
                    },
                ).jsonObject
                assertEquals("typescript-language-service", defRes.getValue("provider").jsonPrimitive.content)
                assertTrue(
                    defRes.getValue("locations").jsonArray.any {
                        it.jsonObject.getValue("file").jsonPrimitive.content == "src/math.ts"
                    },
                )

                val implRes = session.dispatch(
                    "language.implementation",
                    buildJsonObject {
                        put("languageId", "typescript")
                        put("file", "src/math.ts")
                        put("line", 2)
                        put("character", 18)
                    },
                ).jsonObject
                assertTrue(
                    implRes.getValue("locations").jsonArray.any {
                        it.jsonObject.getValue("preview").jsonPrimitive.content.contains("StandardCalculator")
                    },
                )

                val callRes = session.dispatch(
                    "language.callHierarchy",
                    buildJsonObject {
                        put("languageId", "typescript")
                        put("file", "src/math.ts")
                        put("line", 12)
                        put("character", 18)
                        put("direction", "both")
                    },
                ).jsonObject
                assertEquals("computeTotal", callRes.getValue("target").jsonObject.getValue("name").jsonPrimitive.content)
                val incomingNames = callRes.getValue("incoming").jsonArray
                    .map { it.jsonObject.getValue("node").jsonObject.getValue("name").jsonPrimitive.content }
                assertTrue("runPipeline" in incomingNames, "Expected runPipeline in incoming calls, got $incomingNames")

                // 2. Unsaved buffer overlay Hover & Signature Help without modifying disk
                val draftApp = """
                    import { computeTotal } from "./math";

                    export function draftFormatter(total: number): string {
                      return String(total);
                    }

                    export function runPipeline(seed: number): number {
                      const label = draftFormatter(computeTotal(seed, seed * 2));
                      return label.length;
                    }
                """.trimIndent() + "\n"
                val hoverRes = session.dispatch(
                    "language.hover",
                    buildJsonObject {
                        put("languageId", "typescript")
                        put("file", "src/app.ts")
                        put("line", 7)
                        put("character", 18)
                        put("unsavedContent", draftApp)
                    },
                ).jsonObject
                val hoverMd = hoverRes.getValue("hover").jsonObject.getValue("markdown").jsonPrimitive.content
                assertTrue(hoverMd.contains("draftFormatter"), "Expected draftFormatter hover, got: $hoverMd")
                assertEquals(appSource, Files.readString(root.resolve("src/app.ts")))

                // 3. WAL Organize Imports (RemoveUnused) + Rollback
                val orgPreview = session.dispatch(
                    "language.organizeImports.preview",
                    buildJsonObject {
                        put("languageId", "typescript")
                        put("file", "src/math.ts")
                        put("mode", "RemoveUnused")
                    },
                ).jsonObject
                assertEquals("PREVIEW", orgPreview.getValue("status").jsonPrimitive.content)
                val orgApplied = session.dispatch(
                    "refactor.apply",
                    buildJsonObject { put("planId", orgPreview.getValue("planId").jsonPrimitive.content) },
                ).jsonObject
                val mathAfterOrg = Files.readString(root.resolve("src/math.ts"))
                assertTrue(!mathAfterOrg.contains("UNUSED_TOKEN") && mathAfterOrg.contains("BASE_OFFSET"))
                session.dispatch(
                    "patch.rollback",
                    buildJsonObject { put("transactionId", orgApplied.getValue("transactionId").jsonPrimitive.content) },
                )
                assertEquals(mathSource, Files.readString(root.resolve("src/math.ts")))

                // 4. WAL Extract Variable (`seed * 2` -> `doubledSeed`) + Rollback
                val extPreview = session.dispatch(
                    "language.extract.preview",
                    buildJsonObject {
                        put("languageId", "typescript")
                        put("file", "src/app.ts")
                        put("startLine", 3)
                        put("startCharacter", 28)
                        put("endLine", 3)
                        put("endCharacter", 36)
                        put("kind", "variable")
                        put("newName", "doubledSeed")
                    },
                ).jsonObject
                assertEquals("PREVIEW", extPreview.getValue("status").jsonPrimitive.content)
                val extApplied = session.dispatch(
                    "refactor.apply",
                    buildJsonObject { put("planId", extPreview.getValue("planId").jsonPrimitive.content) },
                ).jsonObject
                val appAfterExt = Files.readString(root.resolve("src/app.ts"))
                assertTrue(appAfterExt.contains("doubledSeed"), "Expected doubledSeed in:\n$appAfterExt")
                session.dispatch(
                    "patch.rollback",
                    buildJsonObject { put("transactionId", extApplied.getValue("transactionId").jsonPrimitive.content) },
                )
                assertEquals(appSource, Files.readString(root.resolve("src/app.ts")))

                // 5. WAL Cross-File Rename (`computeTotal` -> `calculateGrandTotal`) + Rollback
                val renPreview = session.dispatch(
                    "typescript.rename.preview",
                    buildJsonObject {
                        put("file", "src/math.ts")
                        put("line", 12)
                        put("character", 18)
                        put("newName", "calculateGrandTotal")
                    },
                ).jsonObject
                assertEquals("PREVIEW", renPreview.getValue("status").jsonPrimitive.content)
                val renApplied = session.dispatch(
                    "refactor.apply",
                    buildJsonObject { put("planId", renPreview.getValue("planId").jsonPrimitive.content) },
                ).jsonObject
                assertTrue(Files.readString(root.resolve("src/math.ts")).contains("export function calculateGrandTotal"))
                assertTrue(Files.readString(root.resolve("src/app.ts")).contains("calculateGrandTotal(seed"))
                session.dispatch(
                    "patch.rollback",
                    buildJsonObject { put("transactionId", renApplied.getValue("transactionId").jsonPrimitive.content) },
                )
                assertEquals(mathSource, Files.readString(root.resolve("src/math.ts")))
                assertEquals(appSource, Files.readString(root.resolve("src/app.ts")))

                // 6. WAL Source File Relocation (`src/math.ts` -> `src/core/math.ts`) + Rollback
                val relPreview = session.dispatch(
                    "typescript.relocate.preview",
                    buildJsonObject {
                        put("file", "src/math.ts")
                        put("targetFile", "src/core/math.ts")
                    },
                ).jsonObject
                assertEquals("PREVIEW", relPreview.getValue("status").jsonPrimitive.content)
                val relApplied = session.dispatch(
                    "refactor.apply",
                    buildJsonObject { put("planId", relPreview.getValue("planId").jsonPrimitive.content) },
                ).jsonObject
                assertTrue(!Files.exists(root.resolve("src/math.ts")))
                assertTrue(Files.isRegularFile(root.resolve("src/core/math.ts")))
                assertTrue(Files.readString(root.resolve("src/core/math.ts")).contains("../constants"))
                assertTrue(Files.readString(root.resolve("src/app.ts")).contains("./core/math"))
                val moveChange = relApplied.getValue("changedFiles").jsonArray
                    .map { it.jsonObject }
                    .first { it.getValue("change").jsonPrimitive.content == "move" }
                assertEquals("src/core/math.ts", moveChange.getValue("path").jsonPrimitive.content)
                assertEquals("src/math.ts", moveChange.getValue("previousPath").jsonPrimitive.content)

                val relRolledBack = session.dispatch(
                    "patch.rollback",
                    buildJsonObject { put("transactionId", relApplied.getValue("transactionId").jsonPrimitive.content) },
                ).jsonObject
                val rollbackMove = relRolledBack.getValue("changedFiles").jsonArray
                    .map { it.jsonObject }
                    .first { it.getValue("change").jsonPrimitive.content == "move" }
                assertEquals("src/math.ts", rollbackMove.getValue("path").jsonPrimitive.content)
                assertEquals("src/core/math.ts", rollbackMove.getValue("previousPath").jsonPrimitive.content)
                assertTrue(!Files.exists(root.resolve("src/core/math.ts")))
                assertEquals(mathSource, Files.readString(root.resolve("src/math.ts")))
                assertEquals(appSource, Files.readString(root.resolve("src/app.ts")))
            }
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun resolvesHtmlCssCssModulesAndTsxCrossFileNavigationAssistAndWalRefactorings() {
        val root = Files.createTempDirectory("refactorkit-web-daemon-e2e-")
        try {
            Files.createDirectories(root.resolve("styles"))
            Files.createDirectories(root.resolve("src"))

            val cssSource = """
                @import "./z.css";
                @import "./a.css";

                :root {
                  --brand-color: #2563eb;
                }

                .hero-cta {
                  color: var(--brand-color);
                }
            """.trimIndent() + "\n"

            val moduleCssSource = """
                .cardTitle {
                  font-weight: 700;
                }
            """.trimIndent() + "\n"

            val htmlSource = """
                <!DOCTYPE html>
                <html>
                  <head>
                    <link rel="stylesheet" href="./styles/app.css">
                  </head>
                  <body>
                    <button id="launch-btn" class="hero-cta">Launch</button>
                  </body>
                </html>
            """.trimIndent() + "\n"

            val tsxSource = """
                import styles from "./Card.module.css";
                export function Card() {
                  return <div className="hero-cta"><h3 className={styles.cardTitle}>Hello</h3></div>;
                }
            """.trimIndent() + "\n"

            Files.writeString(root.resolve("styles/a.css"), "/* a */\n")
            Files.writeString(root.resolve("styles/z.css"), "/* z */\n")
            Files.writeString(root.resolve("styles/app.css"), cssSource)
            Files.writeString(root.resolve("src/Card.module.css"), moduleCssSource)
            Files.writeString(root.resolve("index.html"), htmlSource)
            Files.writeString(root.resolve("src/Card.tsx"), tsxSource)

            DaemonSession().use { session ->
                session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

                val htmlCaps = session.dispatch("html.capabilities", buildJsonObject {}).jsonObject
                val cssCaps = session.dispatch("css.capabilities", buildJsonObject {}).jsonObject
                assertEquals(true, htmlCaps.getValue("available").jsonPrimitive.content.toBoolean())
                assertEquals(true, cssCaps.getValue("available").jsonPrimitive.content.toBoolean())

                // 1. Cross-file Definition from HTML class="hero-cta" -> styles/app.css
                val defRes = session.dispatch(
                    "language.definition",
                    buildJsonObject {
                        put("languageId", "html")
                        put("file", "index.html")
                        put("line", 6)
                        put("character", 38)
                    },
                ).jsonObject
                val defLocs = defRes.getValue("locations").jsonArray
                assertEquals(1, defLocs.size)
                assertEquals("styles/app.css", defLocs.single().jsonObject.getValue("file").jsonPrimitive.content)

                // 2. Unsaved CSS overlay completion inside HTML class="..." without modifying disk
                val compRes = session.dispatch(
                    "language.completion",
                    buildJsonObject {
                        put("languageId", "html")
                        put("file", "index.html")
                        put("line", 6)
                        put("character", 43)
                        put(
                            "unsavedOverlays",
                            kotlinx.serialization.json.buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("file", "styles/app.css")
                                        put("content", cssSource + "\n.draft-badge { padding: 4px; }\n")
                                    },
                                )
                            },
                        )
                    },
                ).jsonObject
                val labels = compRes.getValue("items").jsonArray.map { it.jsonObject.getValue("label").jsonPrimitive.content }
                assertTrue("draft-badge" in labels)
                assertEquals(cssSource, Files.readString(root.resolve("styles/app.css")))

                // 3. Cross-file WAL Rename `.hero-cta` -> `primary-cta` across styles/app.css, index.html, and src/Card.tsx
                val renamePreview = session.dispatch(
                    "css.rename.preview",
                    buildJsonObject {
                        put("file", "styles/app.css")
                        put("line", 7)
                        put("character", 3)
                        put("newName", "primary-cta")
                    },
                ).jsonObject
                assertEquals("PREVIEW", renamePreview.getValue("status").jsonPrimitive.content)
                val renameApplied = session.dispatch(
                    "refactor.apply",
                    buildJsonObject { put("planId", renamePreview.getValue("planId").jsonPrimitive.content) },
                ).jsonObject
                assertTrue(Files.readString(root.resolve("styles/app.css")).contains(".primary-cta"))
                assertTrue(Files.readString(root.resolve("index.html")).contains("class=\"primary-cta\""))
                assertTrue(Files.readString(root.resolve("src/Card.tsx")).contains("className=\"primary-cta\""))

                session.dispatch(
                    "patch.rollback",
                    buildJsonObject { put("transactionId", renameApplied.getValue("transactionId").jsonPrimitive.content) },
                )
                assertEquals(cssSource, Files.readString(root.resolve("styles/app.css")))
                assertEquals(htmlSource, Files.readString(root.resolve("index.html")))
                assertEquals(tsxSource, Files.readString(root.resolve("src/Card.tsx")))

                // 4. CSS Module WAL Rename `.cardTitle` -> `card-heading` (updates Card.module.css + Card.tsx)
                val modPreview = session.dispatch(
                    "css.rename.preview",
                    buildJsonObject {
                        put("file", "src/Card.module.css")
                        put("line", 0)
                        put("character", 3)
                        put("newName", "card-heading")
                    },
                ).jsonObject
                assertEquals("PREVIEW", modPreview.getValue("status").jsonPrimitive.content)
                val modApplied = session.dispatch(
                    "refactor.apply",
                    buildJsonObject { put("planId", modPreview.getValue("planId").jsonPrimitive.content) },
                ).jsonObject
                assertTrue(Files.readString(root.resolve("src/Card.module.css")).contains(".card-heading"))
                assertTrue(Files.readString(root.resolve("src/Card.tsx")).contains("styles[\"card-heading\"]"))

                session.dispatch(
                    "patch.rollback",
                    buildJsonObject { put("transactionId", modApplied.getValue("transactionId").jsonPrimitive.content) },
                )
                assertEquals(moduleCssSource, Files.readString(root.resolve("src/Card.module.css")))
                assertEquals(tsxSource, Files.readString(root.resolve("src/Card.tsx")))

                // 5. WAL Organize CSS @import + Extract CSS Custom Property + Rollback
                val orgPreview = session.dispatch(
                    "language.organizeImports.preview",
                    buildJsonObject {
                        put("languageId", "css")
                        put("file", "styles/app.css")
                    },
                ).jsonObject
                assertEquals("PREVIEW", orgPreview.getValue("status").jsonPrimitive.content)
                val orgApplied = session.dispatch(
                    "refactor.apply",
                    buildJsonObject { put("planId", orgPreview.getValue("planId").jsonPrimitive.content) },
                ).jsonObject
                val afterOrg = Files.readString(root.resolve("styles/app.css"))
                assertTrue(afterOrg.indexOf("./a.css") < afterOrg.indexOf("./z.css"))
                session.dispatch(
                    "patch.rollback",
                    buildJsonObject { put("transactionId", orgApplied.getValue("transactionId").jsonPrimitive.content) },
                )
                assertEquals(cssSource, Files.readString(root.resolve("styles/app.css")))
            }
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun resolvesEnterpriseSpringJakartaModelYamlPropertiesNavigationAndWalConfigRename() {
        val root = Files.createTempDirectory("refactorkit-enterprise-daemon-e2e-")
        try {
            Files.createDirectories(root.resolve("src/main/java/com/acme"))
            Files.createDirectories(root.resolve("src/main/resources"))

            val propsJava = """
                package com.acme;
                import org.springframework.boot.context.properties.ConfigurationProperties;

                @ConfigurationProperties(prefix = "app.orders")
                public class OrderProperties {
                    private int maxBatch;
                }
            """.trimIndent() + "\n"

            val controllerJava = """
                package com.acme;
                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.web.bind.annotation.*;

                @RestController
                @RequestMapping("/api/orders")
                public class OrderController {
                    @Value("${'$'}{app.orders.max-batch:25}")
                    private int maxBatch;

                    @GetMapping("/{id}")
                    public String findById(@PathVariable("id") String id) {
                        return id;
                    }
                }
            """.trimIndent() + "\n"

            val appYml = """
                server:
                  port: 8181
                app:
                  orders:
                    max-batch: 50
            """.trimIndent() + "\n"

            val appProps = """
                app.orders.max-batch=100
            """.trimIndent() + "\n"

            Files.writeString(root.resolve("src/main/java/com/acme/OrderProperties.java"), propsJava)
            Files.writeString(root.resolve("src/main/java/com/acme/OrderController.java"), controllerJava)
            Files.writeString(root.resolve("src/main/resources/application.yml"), appYml)
            Files.writeString(root.resolve("src/main/resources/application-prod.properties"), appProps)

            DaemonSession().use { session ->
                session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

                val inspect = session.dispatch("enterprise.inspect", buildJsonObject {}).jsonObject
                assertEquals(8181, inspect.getValue("serverPort").jsonPrimitive.content.toInt())
                val endpoints = inspect.getValue("endpoints").jsonArray
                assertEquals(1, endpoints.size)
                assertEquals("/api/orders/{id}", endpoints.single().jsonObject.getValue("fullPath").jsonPrimitive.content)

                // F12 Definition from application.yml `max-batch: 50` -> OrderProperties.java
                val defRes = session.dispatch(
                    "language.definition",
                    buildJsonObject {
                        put("languageId", "yaml")
                        put("file", "src/main/resources/application.yml")
                        put("line", 4)
                        put("character", 6)
                    },
                ).jsonObject
                val locs = defRes.getValue("locations").jsonArray
                assertEquals(1, locs.size)
                assertEquals(
                    "src/main/java/com/acme/OrderProperties.java",
                    locs.single().jsonObject.getValue("file").jsonPrimitive.content,
                )

                // WAL Cross-Language Config Rename (`app.orders.max-batch` -> `app.orders.batch-limit`) + Rollback
                val renPreview = session.dispatch(
                    "enterprise.config.rename.preview",
                    buildJsonObject {
                        put("key", "app.orders.max-batch")
                        put("newKey", "app.orders.batch-limit")
                    },
                ).jsonObject
                assertEquals("PREVIEW", renPreview.getValue("status").jsonPrimitive.content)

                val renApplied = session.dispatch(
                    "refactor.apply",
                    buildJsonObject { put("planId", renPreview.getValue("planId").jsonPrimitive.content) },
                ).jsonObject
                assertTrue(Files.readString(root.resolve("src/main/resources/application.yml")).contains("batch-limit: 50"))
                assertTrue(Files.readString(root.resolve("src/main/resources/application-prod.properties")).contains("app.orders.batch-limit=100"))
                assertTrue(Files.readString(root.resolve("src/main/java/com/acme/OrderController.java")).contains("@Value(\"${'$'}{app.orders.batch-limit:25}\")"))

                session.dispatch(
                    "patch.rollback",
                    buildJsonObject { put("transactionId", renApplied.getValue("transactionId").jsonPrimitive.content) },
                )
                assertEquals(appYml, Files.readString(root.resolve("src/main/resources/application.yml")))
                assertEquals(appProps, Files.readString(root.resolve("src/main/resources/application-prod.properties")))
                assertEquals(controllerJava, Files.readString(root.resolve("src/main/java/com/acme/OrderController.java")))
            }
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun executesPolyglotSafeDeleteInlineChangeSignatureDraftOverlaysAndJavaModernization() {
        val polyglotRoot = Files.createTempDirectory("refactorkit-polyglot-depth-e2e-")
        val javaRoot = Files.createTempDirectory("refactorkit-java-modernize-e2e-")
        try {
            val pySource = """
                def unused_helper(x: int) -> int:
                    return x + 1

                def used_helper(a: int, b: int) -> int:
                    return a * b

                def compute_total(qty: int) -> int:
                    tax_rate = 2 + 3
                    return used_helper(qty, tax_rate)
            """.trimIndent() + "\n"

            val cssSource = """
                :root {
                  --brand-gap: 12px;
                }
                .card {
                  padding: var(--brand-gap);
                }
            """.trimIndent() + "\n"

            Files.writeString(polyglotRoot.resolve("pricing.py"), pySource)
            Files.writeString(polyglotRoot.resolve("styles.css"), cssSource)

            DaemonSession().use { session ->
                session.dispatch("project.open", buildJsonObject { put("root", polyglotRoot.toString()) })

                // 1. Safe Delete refuses on `used_helper` (has active call site) and succeeds on `unused_helper`
                val refusedDelete = runCatching {
                    session.dispatch(
                        "language.safeDelete.preview",
                        buildJsonObject {
                            put("languageId", "python")
                            put("file", "pricing.py")
                            put("line", 3)
                            put("character", 5)
                        },
                    )
                }.exceptionOrNull()
                assertTrue(refusedDelete != null && refusedDelete.message.orEmpty().contains("active reference"))

                val safeDelPreview = session.dispatch(
                    "language.safeDelete.preview",
                    buildJsonObject {
                        put("languageId", "python")
                        put("file", "pricing.py")
                        put("line", 0)
                        put("character", 5)
                    },
                ).jsonObject
                assertEquals("PREVIEW", safeDelPreview.getValue("status").jsonPrimitive.content)

                // 2. Inline Python `tax_rate = 2 + 3` -> `(2 + 3)` and Inline CSS `--brand-gap` -> `12px`
                val inlinePy = session.dispatch(
                    "language.inline.preview",
                    buildJsonObject {
                        put("languageId", "python")
                        put("file", "pricing.py")
                        put("line", 7)
                        put("character", 6)
                    },
                ).jsonObject
                assertEquals("PREVIEW", inlinePy.getValue("status").jsonPrimitive.content)
                assertTrue(inlinePy.getValue("renderedDiff").jsonPrimitive.content.contains("used_helper(qty, (2 + 3))"))

                val inlineCss = session.dispatch(
                    "language.inline.preview",
                    buildJsonObject {
                        put("languageId", "css")
                        put("file", "styles.css")
                        put("line", 1)
                        put("character", 4)
                    },
                ).jsonObject
                assertEquals("PREVIEW", inlineCss.getValue("status").jsonPrimitive.content)
                assertTrue(inlineCss.getValue("renderedDiff").jsonPrimitive.content.contains("padding: 12px;"))

                // 3. Signature Inspect + Change Signature on `used_helper(a, b)` -> `(factor, a, offset = 10)`
                val sigInfo = session.dispatch(
                    "language.signature.inspect",
                    buildJsonObject {
                        put("languageId", "python")
                        put("file", "pricing.py")
                        put("line", 3)
                        put("character", 5)
                    },
                ).jsonObject
                assertEquals("used_helper", sigInfo.getValue("callableName").jsonPrimitive.content)
                assertEquals(2, sigInfo.getValue("parameters").jsonArray.size)

                val changeSig = session.dispatch(
                    "language.changeSignature.preview",
                    buildJsonObject {
                        put("languageId", "python")
                        put("file", "pricing.py")
                        put("line", 3)
                        put("character", 5)
                        put(
                            "parameters",
                            kotlinx.serialization.json.buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("originalIndex", 1)
                                        put("name", "factor")
                                        put("typeAnnotation", "int")
                                    },
                                )
                                add(
                                    buildJsonObject {
                                        put("originalIndex", 0)
                                        put("name", "a")
                                        put("typeAnnotation", "int")
                                    },
                                )
                                add(
                                    buildJsonObject {
                                        put("name", "offset")
                                        put("typeAnnotation", "int")
                                        put("defaultValue", "10")
                                    },
                                )
                            },
                        )
                    },
                ).jsonObject
                assertEquals("PREVIEW", changeSig.getValue("status").jsonPrimitive.content)
                val sigDiff = changeSig.getValue("renderedDiff").jsonPrimitive.content
                assertTrue(sigDiff.contains("def used_helper(factor: int, a: int, offset: int)"))
                assertTrue(sigDiff.contains("used_helper(tax_rate, qty, 10)"))

                // 4. Unsaved Editor Buffer Overlay Preview (zero disk writes, editor-draft authority + draftFileEdits)
                val draftCss = cssSource.replace("12px", "24px")
                val overlayPreview = session.dispatch(
                    "language.inline.preview",
                    buildJsonObject {
                        put("languageId", "css")
                        put("file", "styles.css")
                        put("line", 1)
                        put("character", 4)
                        put("unsavedContent", draftCss)
                    },
                ).jsonObject
                assertEquals("true", overlayPreview.getValue("isOverlayPreview").jsonPrimitive.content)
                assertEquals("editor-draft", overlayPreview.getValue("applyAuthority").jsonPrimitive.content)
                assertTrue(overlayPreview.getValue("renderedDiff").jsonPrimitive.content.contains("padding: 24px;"))
                assertTrue(overlayPreview.getValue("draftFileEdits").jsonArray.isNotEmpty())
                assertEquals(cssSource, Files.readString(polyglotRoot.resolve("styles.css")))
            }

            // 5. Lombok / Annotation Processor Audit + Java 8 -> JDK 21 Modernization WAL Apply & Rollback
            Files.createDirectories(javaRoot.resolve("src/main/java/com/acme"))
            val legacyJava = """
                package com.acme;
                import lombok.Data;
                import java.util.*;
                import java.util.stream.Collectors;

                @Data
                public class LegacyReport {
                    public String summarize(Object raw, List<String> names) {
                        Integer count = new Integer(42);
                        List<String> empty = Collections.emptyList();
                        List<String> copy = names.stream().collect(Collectors.toUnmodifiableList());
                        String first = names.get(0);
                        if (raw instanceof String) {
                            String text = (String) raw;
                            return String.format("item=%s,count=%d,first=%s", text, count, first);
                        }
                        return empty.toString() + copy.size();
                    }
                }
            """.trimIndent() + "\n"
            Files.writeString(
                javaRoot.resolve("pom.xml"),
                "<project><modelVersion>4.0.0</modelVersion><groupId>com.acme</groupId><artifactId>legacy</artifactId><version>1.0.0</version></project>\n",
            )
            Files.writeString(javaRoot.resolve("src/main/java/com/acme/LegacyReport.java"), legacyJava)

            DaemonSession().use { javaSession ->
                javaSession.dispatch("project.open", buildJsonObject { put("root", javaRoot.toString()) })

                val procAudit = javaSession.dispatch("java.annotationProcessors.inspect", buildJsonObject {}).jsonObject
                val processors = procAudit.getValue("processors").jsonArray
                assertTrue(processors.any { it.jsonObject.getValue("id").jsonPrimitive.content == "lombok" })
                assertTrue(procAudit.getValue("diagnostics").jsonArray.isNotEmpty())

                val modPreview = javaSession.dispatch(
                    "java.modernize.preview",
                    buildJsonObject {
                        put("file", "src/main/java/com/acme/LegacyReport.java")
                        put("targetJdk", 21)
                    },
                ).jsonObject
                assertEquals("PREVIEW", modPreview.getValue("status").jsonPrimitive.content)

                val modApplied = javaSession.dispatch(
                    "refactor.apply",
                    buildJsonObject { put("planId", modPreview.getValue("planId").jsonPrimitive.content) },
                ).jsonObject
                val modernized = Files.readString(javaRoot.resolve("src/main/java/com/acme/LegacyReport.java"))
                assertTrue(modernized.contains("Integer.valueOf(42)"))
                assertTrue(modernized.contains("List.of()"))
                assertTrue(modernized.contains(".toList()"))
                assertTrue(modernized.contains("names.getFirst()"))
                assertTrue(modernized.contains("if (raw instanceof String text)"))
                assertTrue(modernized.contains("\".formatted("))

                javaSession.dispatch(
                    "patch.rollback",
                    buildJsonObject { put("transactionId", modApplied.getValue("transactionId").jsonPrimitive.content) },
                )
                assertEquals(legacyJava, Files.readString(javaRoot.resolve("src/main/java/com/acme/LegacyReport.java")))
            }
        } finally {
            runCatching { Files.walk(polyglotRoot).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            runCatching { Files.walk(javaRoot).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test
    fun executesFullStackWebFrameworksVueSvelteAngularAndTailwindThroughDaemonSession() {
        val webRoot = Files.createTempDirectory("refactorkit-web-frameworks-daemon-")
        try {
            Files.createDirectories(webRoot.resolve("src"))
            val appCss = "@import \"tailwindcss\";\n@theme {\n  --color-brand: #4f46e5;\n}\n"
            val counterVue = """
                <script setup lang="ts">
                const count = ref(1);
                function increment() {
                  count.value += 1;
                }
                </script>
                <template>
                  <button class="flex hidden bg-brand" @click="increment">{{ count }}</button>
                </template>
            """.trimIndent() + "\n"
            val widgetSvelte = """
                <script lang="ts">
                let score = ${'$'}state(10);
                </script>
                <span class="p-4 bg-brand">{score}</span>
            """.trimIndent() + "\n"
            val cartTs = """
                export class CartComponent {
                  itemCount = signal(3);
                  addOne() {
                    this.itemCount.update((n) => n + 1);
                  }
                }
            """.trimIndent() + "\n"
            val cartHtml = """
                <section class="bg-brand text-white">
                  <span>{{ itemCount() }}</span>
                  <button (click)="addOne()">Add</button>
                </section>
            """.trimIndent() + "\n"

            Files.writeString(webRoot.resolve("src/app.css"), appCss)
            Files.writeString(webRoot.resolve("src/Counter.vue"), counterVue)
            Files.writeString(webRoot.resolve("src/Widget.svelte"), widgetSvelte)
            Files.writeString(webRoot.resolve("src/cart.component.ts"), cartTs)
            Files.writeString(webRoot.resolve("src/cart.component.html"), cartHtml)

            DaemonSession().use { session ->
                val htmlCaps = session.dispatch("html.capabilities", buildJsonObject {}).jsonObject
                assertEquals("true", htmlCaps.getValue("toolchains").jsonObject.getValue("vueSfc").jsonPrimitive.content)
                assertEquals("true", htmlCaps.getValue("toolchains").jsonObject.getValue("tailwindCss").jsonPrimitive.content)

                session.dispatch("project.open", buildJsonObject { put("root", webRoot.toString()) })

                // 1. Diagnostics on Counter.vue detects Tailwind `flex` + `hidden` conflict
                val vueDiags = session.dispatch(
                    "html.diagnostics",
                    buildJsonObject { put("file", "src/Counter.vue") },
                ).jsonObject.getValue("diagnostics").jsonArray
                assertTrue(vueDiags.any { it.jsonObject["code"]?.jsonPrimitive?.content == "tailwind.conflicting-utilities" })

                // 2. Hover on `bg-brand` in Widget.svelte returns Tailwind CSS `@theme` preview
                val twHover = session.dispatch(
                    "language.hover",
                    buildJsonObject {
                        put("languageId", "svelte")
                        put("file", "src/Widget.svelte")
                        put("line", 3)
                        put("character", 20)
                    },
                ).jsonObject
                val hoverMd = twHover.getValue("hover").jsonObject.getValue("markdown").jsonPrimitive.content
                assertTrue(hoverMd.contains("var(--color-brand)"))

                // 3. F12 Definition from Angular `cart.component.html` `itemCount()` -> `cart.component.ts`
                val ngDef = session.dispatch(
                    "language.definition",
                    buildJsonObject {
                        put("languageId", "html")
                        put("file", "src/cart.component.html")
                        put("line", 1)
                        put("character", 14)
                    },
                ).jsonObject.getValue("locations").jsonArray
                assertEquals("src/cart.component.ts", ngDef.single().jsonObject.getValue("file").jsonPrimitive.content)

                // 4. Draft overlay rename on Vue SFC (`unsavedContent`) produces `draftFileEdits` with zero disk writes
                val draftVue = counterVue.replace("ref(1)", "ref(99)")
                val vueOverlayRename = session.dispatch(
                    "html.rename.preview",
                    buildJsonObject {
                        put("file", "src/Counter.vue")
                        put("line", 7)
                        put("character", 63)
                        put("newName", "clickTotal")
                        put("unsavedContent", draftVue)
                    },
                ).jsonObject
                assertEquals("true", vueOverlayRename.getValue("isOverlayPreview").jsonPrimitive.content)
                assertTrue(vueOverlayRename.getValue("renderedDiff").jsonPrimitive.content.contains("const clickTotal = ref(99);"))
                assertTrue(vueOverlayRename.getValue("renderedDiff").jsonPrimitive.content.contains("{{ clickTotal }}"))
                assertEquals(counterVue, Files.readString(webRoot.resolve("src/Counter.vue")))

                // 5. Cross-file Angular WAL Rename (`itemCount` -> `totalItems` across `.component.html` & `.component.ts`) + Rollback
                val ngRenPreview = session.dispatch(
                    "html.rename.preview",
                    buildJsonObject {
                        put("file", "src/cart.component.html")
                        put("line", 1)
                        put("character", 14)
                        put("newName", "totalItems")
                    },
                ).jsonObject
                assertEquals("PREVIEW", ngRenPreview.getValue("status").jsonPrimitive.content)
                val ngApplied = session.dispatch(
                    "refactor.apply",
                    buildJsonObject { put("planId", ngRenPreview.getValue("planId").jsonPrimitive.content) },
                ).jsonObject
                assertTrue(Files.readString(webRoot.resolve("src/cart.component.ts")).contains("totalItems = signal(3);"))
                assertTrue(Files.readString(webRoot.resolve("src/cart.component.html")).contains("{{ totalItems() }}"))

                session.dispatch(
                    "patch.rollback",
                    buildJsonObject { put("transactionId", ngApplied.getValue("transactionId").jsonPrimitive.content) },
                )
                assertEquals(cartTs, Files.readString(webRoot.resolve("src/cart.component.ts")))
                assertEquals(cartHtml, Files.readString(webRoot.resolve("src/cart.component.html")))
            }
        } finally {
            runCatching { Files.walk(webRoot).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
