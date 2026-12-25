package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.JournalState
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.TransactionLog
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaSafeDeleteManagedApplyPolicy
import org.refactorkit.mcp.McpSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JavaDaemonMcpChangeSignatureRegistryDispatchSteps {
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var sdkHome: Path
    private lateinit var daemon: DaemonSession
    private lateinit var originalSource: ByteArray
    private lateinit var originalPom: ByteArray
    private lateinit var originalFiles: Map<Path, ByteArray>
    private lateinit var snapshotHash: String
    private lateinit var javaContext: JsonObject
    private lateinit var selectedOperation: String
    private lateinit var selectedSymbol: String
    private lateinit var operationArguments: Map<String, String>
    private lateinit var expectedAppliedText: String
    private var safeDeleteReview: Result<JsonElement>? = null
    private val transactionLog: TransactionLog by lazy {
        TransactionLog(root.resolve(".refactorkit/transactions"))
    }

    @Given("an isolated Maven workspace for registered Java Change Signature")
    fun createFixture() = createWorkspace(SOURCE, "signature")

    @Given("an isolated Maven workspace for registered make-static")
    fun createMakeStaticFixture() = createWorkspace(MAKE_STATIC_SOURCE, "make-static")

    @Given("an isolated Maven workspace for registered Java safe-delete")
    fun createSafeDeleteFixture() = createSafeDeleteWorkspace()

    @Given("an isolated Maven workspace for registered Java organize-imports")
    fun createOrganizeImportsFixture() = createWorkspace(ORGANIZE_IMPORTS_SOURCE, "organize-imports")

    @Given("an isolated Maven workspace for registered Java batch cleanup")
    fun createBatchCleanupFixture() = createWorkspace(
        BATCH_IMPORT_SOURCE,
        "batch-cleanup",
        mapOf(BATCH_FORMAT_PATH to BATCH_FORMAT_SOURCE),
    )

    @Given("an isolated Maven workspace for registered Java rename")
    fun createRenameFixture() = createWorkspace(RENAME_SOURCE, "rename")

    private fun createWorkspace(
        sourceContent: String,
        purpose: String,
        additionalSources: Map<String, String> = emptyMap(),
    ) {
        root = Files.createTempDirectory("rk-java-registered-$purpose-")
        val pom = """
            <project><modelVersion>4.0.0</modelVersion><groupId>com.acme</groupId><artifactId>registry-dispatch</artifactId><version>1.0</version>
              <properties><maven.compiler.release>8</maven.compiler.release></properties>
              <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId>
                <version>3.13.0</version><configuration><release>8</release><proc>none</proc></configuration>
              </plugin></plugins></build>
            </project>
        """.trimIndent() + "\n"
        Files.writeString(root.resolve("pom.xml"), pom)
        source = root.resolve("src/main/java/com/acme/Calculator.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, sourceContent)
        additionalSources.forEach { (relativePath, content) ->
            val additional = root.resolve(relativePath)
            Files.createDirectories(additional.parent)
            Files.writeString(additional, content)
        }
        originalSource = Files.readAllBytes(source)
        originalPom = Files.readAllBytes(root.resolve("pom.xml"))
        originalFiles = captureProjectFiles()

        openWorkspace()
    }

    private fun createSafeDeleteWorkspace() {
        root = Files.createTempDirectory("rk-java-registered-safe-delete-")
        val compilerPlugin = """
            <plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId><version>3.11.0</version>
              <configuration><release>17</release><proc>none</proc></configuration>
            </plugin>
        """.trimIndent()
        Files.writeString(root.resolve("pom.xml"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>fixtures</groupId><artifactId>orbit-reactor</artifactId><version>1.0.0</version><packaging>pom</packaging>
              <modules><module>app</module><module>sibling</module></modules>
              <build><plugins>$compilerPlugin</plugins></build>
            </project>
        """.trimIndent() + "\n")
        for (module in listOf("app", "sibling")) {
            val pom = root.resolve("$module/pom.xml")
            Files.createDirectories(pom.parent)
            Files.writeString(pom, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>fixtures</groupId><artifactId>orbit-reactor</artifactId><version>1.0.0</version><relativePath>../pom.xml</relativePath></parent>
                  <artifactId>$module</artifactId>
                </project>
            """.trimIndent() + "\n")
        }
        source = root.resolve("app/src/main/java/fixtures/orbit/Orphan.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, SAFE_DELETE_SOURCE)
        val sibling = root.resolve("sibling/src/main/java/fixtures/other/Unrelated.java")
        Files.createDirectories(sibling.parent)
        Files.writeString(sibling, "package fixtures.other;\n\nfinal class Unrelated {}\n")
        originalSource = Files.readAllBytes(source)
        originalPom = Files.readAllBytes(root.resolve("pom.xml"))
        originalFiles = captureProjectFiles()

        openWorkspace()
    }

    private fun openWorkspace() {
        sdkHome = Path.of(System.getenv("REFACTORKIT_JAVA_BATCH_SDK_HOME")
            ?.takeIf(String::isNotBlank) ?: System.getProperty("java.home")).toRealPath()

        daemon = DaemonSession()
        snapshotHash = daemon.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
            .jsonObject.getValue("snapshotHash").jsonPrimitive.content
        val contextView = daemon.dispatch("project.context", buildJsonObject {
            put("expectedSnapshotHash", snapshotHash)
            put("sdkHome", sdkHome.toString())
        }).jsonObject
        assertEquals("available", contextView.getValue("status").jsonPrimitive.content, contextView.toString())
        javaContext = buildJsonObject {
            put("sdkHome", sdkHome.toString())
            put("expectedContextHash", contextView.getValue("contextHash").jsonPrimitive.content)
            put("contextSchemaVersion", contextView.getValue("schemaVersion").jsonPrimitive.content)
        }
    }

    private fun captureProjectFiles(): Map<Path, ByteArray> = Files.walk(root).use { paths ->
        paths.iterator().asSequence()
            .filter(Files::isRegularFile)
            .filter { !it.startsWith(root.resolve(".refactorkit")) }
            .associate { root.relativize(it) to Files.readAllBytes(it) }
    }

    @When("daemon and MCP apply and roll back registered operation {string}")
    fun exerciseRegisteredMutation(operation: String) {
        configureOperation(operation)
        exerciseDaemon()
        exerciseMcp()
    }

    @When("daemon and MCP preview apply and roll back make-static through the registry")
    fun exerciseRegisteredMakeStatic() {
        configureOperation("makeStatic")
        exerciseDaemon()
        exerciseMcp()
    }

    @When("the daemon applies safe-delete through the registry and MCP refuses managed Apply by policy")
    fun exerciseRegisteredSafeDelete() {
        configureOperation("safeDelete")
        exerciseDaemon()
        exerciseMcpSafeDeletePreviewOnly()
    }

    @And("the safe-delete target is referenced by {string}")
    fun addSafeDeleteReference(location: String) {
        daemon.close()
        val pom = root.resolve("pom.xml")
        when (location) {
            "captured Maven POM" -> {
                val reference = "<properties><fixture.safeDeleteTarget>fixtures.orbit.Orphan</fixture.safeDeleteTarget></properties>"
                Files.writeString(pom, Files.readString(pom).replace("</project>", "$reference</project>"))
            }
            "bound Java source" -> Files.writeString(
                source.resolveSibling("Caller.java"),
                "package fixtures.orbit;\nfinal class Caller { Orphan orphan; }\n",
            )
            else -> error("Unknown safe-delete reference fixture: $location")
        }
        originalPom = Files.readAllBytes(pom)
        originalFiles = captureProjectFiles()
        openWorkspace()
    }

    @When("the daemon requests the existing managed safe-delete preview for review")
    fun previewReferencedSafeDelete() {
        configureOperation("safeDelete")
        safeDeleteReview = runCatching { requestSafeDeleteReview() }
    }

    @Then("safe-delete returns {string} without changing saved inputs or creating a journal")
    fun verifyReferencedSafeDelete(outcome: String) {
        val attempted = checkNotNull(safeDeleteReview)
        when (outcome) {
            "ineligible review" -> {
                val review = attempted.getOrThrow().jsonObject
                assertEquals("PREVIEW", review.getValue("status").jsonPrimitive.content)
                assertEquals("LEXICAL_FALLBACK", review.getValue("evidence").jsonPrimitive.content)
                assertEquals("INELIGIBLE", review.getValue("managedWriteEligibility").jsonPrimitive.content)
                assertTrue(review.getValue("summary").jsonPrimitive.content.startsWith("Review-only proposal: delete fixtures.orbit.Orphan"))
                assertTrue(review.getValue("warnings").jsonArray.any { it.jsonPrimitive.content.contains("Maven POM literal reference(s) at pom.xml:") })
                val edit = review.getValue("structuredDiff").jsonArray.single().jsonObject
                assertEquals("deleteFile", edit.getValue("type").jsonPrimitive.content)
                assertEquals("app/src/main/java/fixtures/orbit/Orphan.java", edit.getValue("path").jsonPrimitive.content)
                val analysis = review.getValue("referenceAnalysis").jsonObject
                assertEquals("incomplete", analysis.getValue("referenceClosure").jsonPrimitive.content)
                assertEquals("none", analysis.getValue("managedApplyAuthority").jsonPrimitive.content)
                assertEquals("false", analysis.getValue("completeProject").jsonPrimitive.content)
                assertOriginalProjectFiles()
                val refusal = assertFailsWith<JsonRpcException> {
                    daemon.dispatch("refactor.apply", buildJsonObject {
                        put("planId", review.getValue("planId"))
                        put("expectedSnapshotHash", snapshotHash)
                        put("javaContext", javaContext)
                    })
                }
                assertEquals(JsonRpcErrorCodes.PLAN_VALIDATION_FAILED, refusal.code)
                assertEquals(JavaSafeDeleteManagedApplyPolicy.REFUSAL_CODE,
                    refusal.data?.jsonObject?.getValue("refusalCode")?.jsonPrimitive?.content)
                val nextReview = requestSafeDeleteReview().jsonObject
                val discarded = daemon.dispatch("refactor.discard", buildJsonObject {
                    put("planId", nextReview.getValue("planId"))
                }).jsonObject
                assertEquals("true", discarded.getValue("discarded").jsonPrimitive.content)
            }
            "reference refusal" -> {
                val refusal = assertFailsWith<JsonRpcException> { attempted.getOrThrow() }
                assertEquals(JsonRpcErrorCodes.PLAN_REFUSED, refusal.code)
                assertTrue(refusal.message.contains("reference(s) found using JDT binding"), refusal.message)
                assertTrue(refusal.message.contains("Caller.java"), refusal.message)
            }
            else -> error("Unknown safe-delete outcome: $outcome")
        }
        assertOriginalProjectFiles()
        assertTrue(Files.notExists(root.resolve(".refactorkit/transactions")))
    }

    private fun requestSafeDeleteReview(): JsonElement = daemon.dispatch("refactor.preview", buildJsonObject {
        put("operation", selectedOperation)
        put("languageId", "java")
        put("symbol", selectedSymbol)
        put("arguments", previewArguments())
        put("expectedSnapshotHash", snapshotHash)
        put("javaContext", javaContext)
    })

    @Then("operation {string} has stable compiler-backed managed authority")
    fun verifyCapabilityAuthority(operation: String) {
        verifyCapability(operation, "COMPILER")
    }

    @Then("operation {string} has stable structural managed authority")
    fun verifyStructuralCapabilityAuthority(operation: String) {
        verifyCapability(operation, "STRUCTURAL_PARSE")
    }

    private fun verifyCapability(operation: String, evidence: String) {
        assertEquals(selectedOperation, operation)
        val capability = requireNotNull(JavaAdapterRegistration.capability(operation))
        assertEquals(CapabilityStability.STABLE, capability.stability)
        assertEquals(MutationAuthority.MANAGED_STABLE, capability.mutationAuthority)
        assertEquals(evidence, capability.evidence.name)
    }

    @And("daemon and MCP transactions restore exact source and POM bytes")
    @And("MCP refusal preserves the project and daemon rollback restores exact project bytes")
    fun verifyRestoration() {
        assertOriginalProjectFiles()
        val records = transactionLog.listRecordsReadOnly()
        val expectedTransactions = if (selectedOperation == "safeDelete") 1 else 2
        assertEquals(expectedTransactions, records.size, records.toString())
        assertTrue(records.all { it.operation == selectedOperation && it.state == JournalState.ROLLED_BACK }, records.toString())
    }

    @After
    fun cleanup() {
        if (::daemon.isInitialized) runCatching { daemon.close() }
        if (::root.isInitialized) runCatching {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private fun configureOperation(operation: String) {
        selectedOperation = operation
        val request = when (operation) {
            "renameClass" -> Triple(
                "com.acme.Calculator.NestedItem",
                mapOf("newName" to "NestedResult"),
                "class NestedResult",
            )
            "renameMember" -> Triple(
                "com.acme.Calculator#execute(java.lang.String)",
                mapOf("newName" to "transform"),
                "transform(String value)",
            )
            "makeStatic" -> Triple(
                "com.acme.Calculator#sum(int,int)",
                emptyMap<String, String>(),
                "private static int sum",
            )
            "safeDelete" -> Triple(
                "fixtures.orbit.Orphan",
                mapOf("force" to "false"),
                "<deleted>",
            )
            "organizeImports" -> Triple(
                "src/main/java/com/acme/Calculator.java",
                mapOf("file" to "src/main/java/com/acme/Calculator.java"),
                "import java.util.ArrayList;\nimport java.util.List;",
            )
            "batchCleanup" -> Triple("", emptyMap<String, String>(), "import java.util.List;")
            "changeSignature.renameParameter" -> Triple(
                "com.acme.Calculator#execute",
                mapOf("oldName" to "value", "newName" to "item"),
                "execute(String item)",
            )
            "changeSignature.changeParameterType" -> Triple(
                "com.acme.Calculator#sum",
                mapOf("name" to "first", "type" to "long"),
                "sum(long first, int second)",
            )
            "changeSignature.addParameter" -> Triple(
                "com.acme.Calculator#sum",
                mapOf("type" to "boolean", "name" to "flag", "default" to "false"),
                "boolean flag",
            )
            "changeSignature.reorderParameters" -> Triple(
                "com.acme.Calculator#sum",
                mapOf("order" to "second,first"),
                "sum(int second, int first)",
            )
            "changeSignature.removeParameter" -> Triple(
                "com.acme.Calculator#discard",
                mapOf("name" to "unused"),
                "discard(int first)",
            )
            else -> error("Unsupported registered operation: $operation")
        }
        selectedSymbol = request.first
        operationArguments = request.second
        expectedAppliedText = request.third
    }

    private fun exerciseDaemon() {
        val preview = daemon.dispatch("refactor.preview", buildJsonObject {
            put("operation", selectedOperation)
            put("languageId", "java")
            if (selectedSymbol.isNotEmpty()) put("symbol", selectedSymbol)
            put("arguments", previewArguments())
            put("expectedSnapshotHash", snapshotHash)
            put("javaContext", javaContext)
        }).jsonObject
        assertEquals("PREVIEW", preview.getValue("status").jsonPrimitive.content, preview.toString())
        assertEquals(selectedOperation, preview.getValue("operation").jsonPrimitive.content)
        assertContentEquals(originalSource, Files.readAllBytes(source))
        if (selectedOperation == "batchCleanup") assertOriginalProjectFiles()
        if (selectedOperation == "safeDelete") {
            val analysis = preview.getValue("referenceAnalysis").jsonObject
            assertEquals("complete", analysis.getValue("status").jsonPrimitive.content, analysis.toString())
            assertEquals("maven-reactor-complete", analysis.getValue("referenceClosure").jsonPrimitive.content)
            assertEquals("snapshot-bound", analysis.getValue("managedApplyAuthority").jsonPrimitive.content)
        }

        val applied = daemon.dispatch("refactor.apply", buildJsonObject {
            put("planId", preview.getValue("planId"))
            put("expectedSnapshotHash", snapshotHash)
            put("javaContext", javaContext)
        }).jsonObject
        assertEquals("applied", applied.getValue("status").jsonPrimitive.content, applied.toString())
        assertAppliedState()
        assertTrue(applied.getValue("diagnostics").jsonArray.none {
            it.jsonObject.getValue("severity").jsonPrimitive.content.equals("error", ignoreCase = true)
        }, applied.toString())

        val rolled = daemon.dispatch("patch.rollback", buildJsonObject {
            put("transactionId", applied.getValue("transactionId"))
            put("expectedSnapshotHash", applied.getValue("snapshotHash"))
            put("javaContext", javaContext)
        }).jsonObject
        assertEquals("rolledBack", rolled.getValue("status").jsonPrimitive.content, rolled.toString())
        assertOriginalProjectFiles()
    }

    private fun exerciseMcp() {
        McpSession().use { mcp ->
            mcpTool(mcp, "project_scan", buildJsonObject { put("root", root.toString()) })
            val context = Json.parseToJsonElement(mcpTool(mcp, "java_project_context", buildJsonObject {
                put("sdkHome", sdkHome.toString())
            })).jsonObject.getValue("javaContext").jsonObject
            val preview = mcpTool(mcp, "preview_refactoring", buildJsonObject {
                put("operation", selectedOperation)
                put("languageId", "java")
                if (selectedSymbol.isNotEmpty()) put("symbol", selectedSymbol)
                put("arguments", previewArguments())
                put("expectedSnapshotHash", context.getValue("expectedSnapshotHash"))
                put("javaContext", context)
            })
            assertTrue(preview.contains("Operation: $selectedOperation"), preview)
            assertTrue(preview.contains("Status   : PREVIEW"), preview)
            assertContentEquals(originalSource, Files.readAllBytes(source))
            if (selectedOperation == "batchCleanup") assertOriginalProjectFiles()
            val planId = preview.lineSequence().single { it.trimStart().startsWith("Plan ID") }
                .substringAfter(':').trim()

            val applied = mcpTool(mcp, "apply_refactoring", buildJsonObject {
                put("planId", planId)
                put("javaContext", context)
            })
            assertTrue(applied.startsWith("Applied successfully."), applied)
            assertAppliedState()
            val transactionId = applied.lineSequence().single { it.startsWith("Transaction ID:") }
                .substringAfter(':').trim()
            assertEquals("No diagnostics.", mcpTool(mcp, "diagnostics", buildJsonObject {
                put("languageId", "java")
                put("jdkHome", sdkHome.toString())
            }))

            val rolled = mcpTool(mcp, "rollback_refactoring", buildJsonObject {
                put("transactionId", transactionId)
                put("javaContext", context)
            })
            assertEquals("Rolled back transaction $transactionId.", rolled)
            assertOriginalProjectFiles()
        }
    }

    private fun exerciseMcpSafeDeletePreviewOnly() {
        McpSession().use { mcp ->
            mcpTool(mcp, "project_scan", buildJsonObject { put("root", root.toString()) })
            val context = Json.parseToJsonElement(mcpTool(mcp, "java_project_context", buildJsonObject {
                put("sdkHome", sdkHome.toString())
            })).jsonObject.getValue("javaContext").jsonObject
            val preview = mcpTool(mcp, "preview_refactoring", buildJsonObject {
                put("operation", selectedOperation)
                put("languageId", "java")
                put("symbol", selectedSymbol)
                put("arguments", operationArguments.toJson())
                put("expectedSnapshotHash", context.getValue("expectedSnapshotHash"))
                put("javaContext", context)
            })
            assertTrue(preview.contains("Operation: safeDelete"), preview)
            assertTrue(preview.contains("Status   : PREVIEW"), preview)
            assertContentEquals(originalSource, Files.readAllBytes(source))
            val planId = preview.lineSequence().single { it.trimStart().startsWith("Plan ID") }
                .substringAfter(':').trim()

            val refusal = assertFailsWith<JsonRpcException> {
                mcp.dispatch("tools/call", buildJsonObject {
                    put("name", "apply_refactoring")
                    put("arguments", buildJsonObject {
                        put("planId", planId)
                        put("javaContext", context)
                    })
                })
            }
            assertEquals(JsonRpcErrorCodes.PLAN_VALIDATION_FAILED, refusal.code)
            assertEquals(
                JavaSafeDeleteManagedApplyPolicy.REFUSAL_CODE,
                refusal.data?.jsonObject?.get("refusalCode")?.jsonPrimitive?.content,
                refusal.message,
            )
            assertOriginalProjectFiles()
        }
    }

    private fun mcpTool(mcp: McpSession, name: String, arguments: JsonObject): String {
        val result = mcp.dispatch("tools/call", buildJsonObject {
            put("name", name)
            put("arguments", arguments)
        }).jsonObject
        assertTrue(result["isError"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() != true, result.toString())
        return result.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
    }

    private fun Map<String, String>.toJson() = buildJsonObject {
        forEach { (key, value) -> put(key, value) }
    }

    private fun previewArguments() = if (selectedOperation == "batchCleanup") buildJsonObject {
        put("actions", buildJsonArray {
            add(cleanupAction("organizeImports", root.relativize(source).toString()))
            add(cleanupAction("formatFile", BATCH_FORMAT_PATH))
        })
    } else operationArguments.toJson()

    private fun cleanupAction(operation: String, file: String) = buildJsonObject {
        put("operation", operation)
        put("arguments", buildJsonObject { put("file", file) })
    }

    private fun assertAppliedState() {
        if (selectedOperation == "safeDelete") {
            assertTrue(Files.notExists(source), "safeDelete must remove the selected declaration file")
            val deletedPath = root.relativize(source).toString()
            val expectedPaths = originalFiles.keys.filterNot { it.toString() == deletedPath }.map(Path::toString).toSet()
            val actualPaths = captureProjectFiles().keys.map(Path::toString).toSet()
            assertEquals(expectedPaths, actualPaths, "safeDelete must remove only $deletedPath")
        } else {
            val updated = Files.readString(source)
            assertTrue(updated.contains(expectedAppliedText), updated)
            when (selectedOperation) {
                "renameClass" -> assertTrue(updated.contains("NestedResult item"), updated)
                "renameMember" -> assertTrue(updated.contains("return transform(\"value\")"), updated)
                "batchCleanup" -> assertBatchPostImage()
            }
        }
    }

    private fun assertBatchPostImage() {
        val expected = originalFiles + mapOf(
            root.relativize(source) to BATCH_IMPORT_SOURCE.replace("import java.util.Set;\n", "").toByteArray(),
            Path.of(BATCH_FORMAT_PATH) to (
                "package com.acme;\n\npublic class Neighbor {\n\tpublic int value() {\n\t\treturn 7;\n\t}\n}\n"
            ).toByteArray(),
        )
        val actual = captureProjectFiles()
        assertEquals(expected.keys, actual.keys)
        expected.forEach { (path, bytes) -> assertContentEquals(bytes, actual.getValue(path), path.toString()) }
    }

    private fun assertOriginalProjectFiles() {
        val current = captureProjectFiles()
        assertEquals(originalFiles.keys, current.keys, "Rollback must restore the exact project path set")
        originalFiles.forEach { (path, bytes) -> assertContentEquals(bytes, current.getValue(path), path.toString()) }
        assertContentEquals(originalSource, Files.readAllBytes(source))
        assertContentEquals(originalPom, Files.readAllBytes(root.resolve("pom.xml")))
    }

    companion object {
        private const val BATCH_FORMAT_PATH = "src/main/java/com/acme/Neighbor.java"
        private const val BATCH_FORMAT_SOURCE = "package com.acme;\npublic class Neighbor {public int value(){return 7;}}\n"
        private val BATCH_IMPORT_SOURCE = """
            package com.acme;

            import java.util.List;
            import java.util.Set;

            public class Calculator {
                private List<String> values;
            }
        """.trimIndent() + "\n"

        private val SOURCE = """
            package com.acme;
            public class Calculator {
                public String execute(String value) { return value; }
                private long sum(int first, int second) { return first + second; }
                private int discard(int first, int unused) { return first; }
                private long call() { return sum(1, 2) + discard(3, 4); }
            }
        """.trimIndent() + "\n"

        private val RENAME_SOURCE = """
            package com.acme;
            public class Calculator {
                public static class NestedItem {}
                private NestedItem item;
                public String execute(String value) { return value; }
                public String invoke() { return execute("value"); }
            }
        """.trimIndent() + "\n"

        private val MAKE_STATIC_SOURCE = """
            package com.acme;
            public class Calculator {
                private int sum(int left, int right) { return left + right; }
                public int calculate() { return sum(2, 3); }
            }
        """.trimIndent() + "\n"

        private val ORGANIZE_IMPORTS_SOURCE = """
            package com.acme;

            import java.util.List;
            import java.util.ArrayList;

            public class Calculator {
                private List<String> values = new ArrayList<>();
            }
        """.trimIndent() + "\n"

        private val SAFE_DELETE_SOURCE = """
            package fixtures.orbit;

            final class Orphan {
            }
        """.trimIndent() + "\n"
    }
}
