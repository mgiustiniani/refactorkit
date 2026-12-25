package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.core.JournalState
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.TransactionLog
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.mcp.McpSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class JavaInlineOperationsDaemonSteps {
    private lateinit var root: Path
    private lateinit var sourcePath: Path
    private lateinit var original: String
    private lateinit var source: String
    private lateinit var operation: String
    private lateinit var workspaceSnapshotHash: String
    private lateinit var contextAuthority: JsonObject
    private lateinit var sdkHome: String
    private var session: DaemonSession? = null
    private lateinit var preview: JsonObject
    private lateinit var applied: JsonObject
    private lateinit var rolledBack: JsonObject

    @Given("a clean Maven fixture with a local literal and a static final integer constant")
    fun createFixture() {
        root = Files.createTempDirectory("rk-java-inline-daemon-")
        Files.writeString(root.resolve("pom.xml"), """
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>fixture</groupId><artifactId>inline-daemon</artifactId><version>1</version>
              <properties><maven.compiler.release>21</maven.compiler.release></properties>
            </project>
        """.trimIndent() + "\n")
        sourcePath = Path.of("src/main/java/fixture/Calculator.java")
        original = """
            package fixture;
            public class Calculator {
                private static final int OFFSET = 7;
                public int add() {
                    int base = 7;
                    return base + base;
                }
                public int calculate(int input) { return input + OFFSET; }
            }
        """.trimIndent() + "\n"
        val file = root.resolve(sourcePath)
        Files.createDirectories(file.parent)
        Files.writeString(file, original)
        source = original
        sdkHome = Path.of(System.getProperty("java.home")).toRealPath().toString()
        session = DaemonSession()
        openJavaContext()
    }

    private fun openJavaContext() {
        val opened = session!!.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
        workspaceSnapshotHash = opened.getValue("snapshotHash").jsonPrimitive.content
        val context = session!!.dispatch("project.context", buildJsonObject {
            put("expectedSnapshotHash", workspaceSnapshotHash)
            put("sdkHome", sdkHome)
        }).jsonObject
        assertEquals("available", context.getValue("status").jsonPrimitive.content, context.toString())
        contextAuthority = buildJsonObject {
            put("sdkHome", sdkHome)
            put("expectedContextHash", context.getValue("contextHash").jsonPrimitive.content)
        }
    }

    @When("the daemon previews {word} for the selected {word} name {string}")
    fun preview(operation: String, selectedKind: String, name: String) {
        this.operation = operation
        assertTrue(operation in setOf("inlineVariable", "inlineConstant"))
        val capabilities = session!!.dispatch("server.capabilities", buildJsonObject { }).jsonObject
        val javaAdapter = capabilities.getValue("languageKernel").jsonObject.getValue("adapters").jsonArray
            .map { it.jsonObject }.single { it.getValue("languageId").jsonPrimitive.content == "java" }
        val methodCapability = javaAdapter.getValue("capabilities").jsonArray.map { it.jsonObject }
            .single { it.getValue("operation").jsonPrimitive.content == operation }
        assertEquals("stable", methodCapability.getValue("stability").jsonPrimitive.content)
        assertEquals("managed-stable", methodCapability.getValue("mutationAuthority").jsonPrimitive.content)
        val javaContextRefactoring = capabilities.getValue("javaContextRefactoring").jsonObject
        assertTrue(javaContextRefactoring.getValue("operations").jsonArray.any { it.jsonPrimitive.content == operation })
        val operationCapability = javaContextRefactoring.getValue("operationCapabilities").jsonArray
            .map { it.jsonObject }.single { it.getValue("operation").jsonPrimitive.content == operation }
        assertEquals("stable", operationCapability.getValue("stability").jsonPrimitive.content)
        assertEquals("managed-stable", operationCapability.getValue("mutationAuthority").jsonPrimitive.content)
        assertTrue(selectedKind == if (operation == "inlineVariable") "local" else "constant")

        preview = daemonPreview(operation, name)
        assertEquals("PREVIEW", preview.getValue("status").jsonPrimitive.content, preview.toString())
        assertEquals(operation, preview.getValue("operation").jsonPrimitive.content)
        assertEquals(original, Files.readString(root.resolve(sourcePath)), "Preview must leave source bytes unchanged")
    }

    private fun daemonPreview(operation: String, name: String): JsonObject =
        session!!.dispatch("refactor.preview", buildJsonObject {
            put("operation", operation)
            put("languageId", "java")
            put("expectedSnapshotHash", workspaceSnapshotHash)
            put("javaContext", contextAuthority)
            put("arguments", inlineArguments(name))
        }).jsonObject

    private fun inlineArguments(name: String) = buildJsonObject {
        put("file", sourcePath.toString())
        put("name", name)
    }

    @Then("{word} is advertised, applied, and rolled back through the daemon")
    fun applyAndRollback(operation: String) {
        assertEquals(this.operation, operation)
        applied = session!!.dispatch("refactor.apply", buildJsonObject {
            put("planId", preview.getValue("planId").jsonPrimitive.content)
            put("expectedSnapshotHash", workspaceSnapshotHash)
            put("javaContext", contextAuthority)
        }).jsonObject
        assertEquals("applied", applied.getValue("status").jsonPrimitive.content, applied.toString())
        source = when (operation) {
            "inlineVariable" -> original.replace("        int base = 7;\n", "").replace("return base + base;", "return 7 + 7;")
            "inlineConstant" -> original.replace("    private static final int OFFSET = 7;\n", "")
                .replace("return input + OFFSET;", "return input + 7;")
                .replace("return OFFSET + Calculator.OFFSET;", "return OFFSET + 7;")
            else -> error("Unexpected operation: $operation")
        }
        assertEquals(source, Files.readString(root.resolve(sourcePath)))
        assertTrue(applied.getValue("diagnostics").jsonArray.none {
            it.jsonObject.getValue("severity").jsonPrimitive.content.equals("ERROR", ignoreCase = true)
        })

        rolledBack = session!!.dispatch("patch.rollback", buildJsonObject {
            put("transactionId", applied.getValue("transactionId").jsonPrimitive.content)
            put("expectedSnapshotHash", applied.getValue("snapshotHash").jsonPrimitive.content)
            put("javaContext", contextAuthority)
        }).jsonObject
        assertEquals("rolledBack", rolledBack.getValue("status").jsonPrimitive.content, rolledBack.toString())
        assertEquals(original, Files.readString(root.resolve(sourcePath)), "Rollback must restore exact original source bytes")
    }

    @When("I preview apply and roll back inlineConstant for a bound private static final integer literal through daemon and MCP")
    fun applyConstantThroughBothSurfaces() {
        original = original.removeSuffix("}\n") + "\n" + """
            |    private static final class Nested {
            |        private int add(int OFFSET) {
            |            return OFFSET + Calculator.OFFSET;
            |        }
            |    }
            |
            |    private static String label() { return "OFFSET"; }
            |}
        """.trimMargin() + "\n"
        Files.writeString(root.resolve(sourcePath), original)
        openJavaContext()
        preview("inlineConstant", "constant", "OFFSET")
        assertTrue(transactions().isEmpty())
        applyAndRollback("inlineConstant")

        McpSession().use { mcp ->
            val context = mcpContext(mcp)
            val proposal = mcpPreviewConstant(mcp, context)
            assertTrue("Operation: inlineConstant" in proposal && "Status   : PREVIEW" in proposal, proposal)
            assertEquals(original, Files.readString(root.resolve(sourcePath)))
            assertEquals(1, transactions().size)
            val plan = Regex("(?m)^\\s*Plan ID\\s*:\\s*(\\S+)").find(proposal)?.groupValues?.get(1)
                ?: error("MCP preview did not provide a plan ID")
            val result = callMcp(mcp, "apply_refactoring", buildJsonObject {
                put("planId", plan)
                put("javaContext", context)
            })
            assertTrue(result.startsWith("Applied successfully."), result)
            val transaction = Regex("(?m)^Transaction ID:\\s*(\\S+)").find(result)?.groupValues?.get(1)
                ?: error("MCP Apply did not provide a transaction ID")
            assertEquals(source, Files.readString(root.resolve(sourcePath)))
            val diagnostics = callMcp(mcp, "diagnostics", buildJsonObject {
                put("languageId", "java")
                put("jdkHome", sdkHome)
            })
            assertEquals("No diagnostics.", diagnostics)
            val current = mcpContext(mcp)
            val rollbackContext = JsonObject(context + ("expectedSnapshotHash" to current.getValue("expectedSnapshotHash")))
            val restored = callMcp(mcp, "rollback_refactoring", buildJsonObject {
                put("transactionId", transaction)
                put("javaContext", rollbackContext)
            })
            assertTrue(restored.startsWith("Rolled back transaction"), restored)
            assertEquals(original, Files.readString(root.resolve(sourcePath)))
        }
    }

    @Then("inlineConstant is advertised as stable managed Java mutation and replaces only its bound literal reads")
    fun assertExactBoundReads() {
        assertEquals("JDT_BINDING", preview.getValue("evidence").jsonPrimitive.content)
        assertTrue("return OFFSET + 7;" in source)
        assertTrue("return input + 7;" in source)
        assertTrue("return \"OFFSET\";" in source)
        assertFalse("private static final int OFFSET" in source)
    }

    @And("non-literal or mutable fields refuse before managed writes while both surfaces restore exact source bytes")
    fun refuseUnsupportedConstants() {
        val before = transactions()
        assertEquals(2, before.size)
        assertTrue(before.all { it.operation == "inlineConstant" && it.state == JournalState.ROLLED_BACK })
        val variants = listOf(
            original.replace("int OFFSET = 7;", "int OFFSET = 6 + 1;") to "java.inlineConstant.initializerUnsupported",
            original.replace("private static final int OFFSET", "private static int OFFSET") to "java.inlineConstant.fieldNotSupported",
        )
        val file = root.resolve(sourcePath)
        McpSession().use { mcp ->
            for ((variant, code) in variants) {
                Files.writeString(file, variant)
                openJavaContext()
                val refusal = assertFailsWith<JsonRpcException> { daemonPreview("inlineConstant", "OFFSET") }
                assertEquals(code, refusal.data?.jsonObject?.get("refusalCode")?.jsonPrimitive?.content, refusal.message)
                val mcpRefusal = mcpPreviewConstant(mcp, mcpContext(mcp))
                assertTrue("Status   : REFUSED" in mcpRefusal && code in mcpRefusal, mcpRefusal)
                assertEquals(variant, Files.readString(file))
                assertEquals(before, transactions())
            }
        }
        Files.writeString(file, original)
    }

    private fun transactions() = TransactionLog(root.resolve(".refactorkit/transactions")).listRecordsReadOnly()

    private fun mcpContext(mcp: McpSession): JsonObject {
        callMcp(mcp, "project_scan", buildJsonObject { put("root", root.toString()) })
        val body = callMcp(mcp, "java_project_context", buildJsonObject { put("sdkHome", sdkHome) })
        return Json.parseToJsonElement(body).jsonObject.getValue("javaContext").jsonObject
    }

    private fun mcpPreviewConstant(mcp: McpSession, context: JsonObject) =
        callMcp(mcp, "preview_refactoring", buildJsonObject {
            put("operation", "inlineConstant")
            put("languageId", "java")
            put("expectedSnapshotHash", context.getValue("expectedSnapshotHash"))
            put("javaContext", context)
            put("arguments", inlineArguments("OFFSET"))
        })

    private fun callMcp(mcp: McpSession, name: String, arguments: JsonObject): String =
        mcp.dispatch("tools/call", buildJsonObject {
            put("name", name)
            put("arguments", arguments)
        }).jsonObject.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content

    @After
    fun close() {
        session?.close()
        if (::root.isInitialized) Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}
