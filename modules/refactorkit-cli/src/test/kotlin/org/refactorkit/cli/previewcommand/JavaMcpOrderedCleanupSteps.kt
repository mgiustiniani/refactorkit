package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JournalState
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.TransactionLog
import org.refactorkit.mcp.McpSession
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaMcpOrderedCleanupSteps {
    private val sourcePath = "src/main/java/sample/Cleanup.java"
    private val preferencesPath = ".settings/org.eclipse.jdt.core.prefs"
    private val profilePath = "profiles/mcp.xml"
    private val profileName = "MCP cleanup"
    private val profileXml = """<profiles version="23"><profile kind="CodeFormatterProfile" name="$profileName" version="23">
        <setting id="org.eclipse.jdt.core.formatter.tabulation.char" value="space"/>
        <setting id="org.eclipse.jdt.core.formatter.tabulation.size" value="2"/>
        <setting id="org.eclipse.jdt.core.formatter.indentation.size" value="2"/>
        </profile></profiles>""".trimIndent()
    private val profileHash = MessageDigest.getInstance("SHA-256")
        .digest(listOf("java-formatter-profile-v1", profilePath, profileName, profileXml).joinToString("\u0000").toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val original = "package sample;\r\n\r\nimport java.util.List;\r\n\r\npublic class Cleanup{String result(){return \"😀\";}}\r\n"
    private val formatted = "package sample;\r\n\r\npublic class Cleanup {\r\n  String result() {\r\n    return \"😀\";\r\n  }\r\n}\r\n"
    private lateinit var expectedFiles: Map<String, String>
    private var workspace: Path? = null
    private var session: McpSession? = null
    private lateinit var context: JsonObject
    private lateinit var snapshot: String
    private lateinit var outcome: String

    @Given("a saved Java file with disordered imports and formatting for MCP cleanup")
    fun prepare() {
        val root = Files.createTempDirectory("refactorkit-mcp-cleanup-").also { workspace = it }
        expectedFiles = mapOf(
            sourcePath to original,
            "src/main/java/sample/Neighbor.java" to "package sample;\nclass Neighbor{}\n",
            "pom.xml" to "<project><modelVersion>4.0.0</modelVersion><groupId>sample</groupId><artifactId>cleanup</artifactId>" +
                "<version>1</version><properties><maven.compiler.release>17</maven.compiler.release></properties></project>\n",
            preferencesPath to "org.eclipse.jdt.core.formatter.tabulation.char=space\n" +
                "org.eclipse.jdt.core.formatter.tabulation.size=4\norg.eclipse.jdt.core.formatter.indentation.size=4\n",
        )
        expectedFiles.forEach { (name, contents) ->
            val file = root.resolve(name)
            Files.createDirectories(file.parent)
            Files.writeString(file, contents)
        }
        session = McpSession()
        val scan = call("project_scan", buildJsonObject { put("root", root.toString()) }).text()
        snapshot = scan.lineSequence().single { it.startsWith("Snapshot: ") }.substringAfter("Snapshot: ")
        val view = Json.parseToJsonElement(call("java_project_context", buildJsonObject {
            put("sdkHome", System.getProperty("java.home"))
        }).text()).jsonObject
        assertEquals("available", view.field("status"))
        context = view.getValue("javaContext").jsonObject
        assertEquals(snapshot, context.field("expectedSnapshotHash"))
    }

    @When("an MCP client requests ordered cleanup with {string}")
    fun cleanup(authority: String) {
        val root = requireNotNull(workspace)
        val workspaceStyle = authority == "changed workspace style"
        try {
            val result = call("preview_refactoring", buildJsonObject {
                put("languageId", "java")
                put("operation", "cleanupFile")
                put("expectedSnapshotHash", if (authority == "stale saved snapshot") "0".repeat(64) else snapshot)
                put("javaContext", context)
                put("arguments", buildJsonObject {
                    put("file", sourcePath)
                    if (authority == "inline unbound profile") {
                        put("formatterProfilePath", profilePath)
                        put("formatterProfileName", profileName)
                        put("formatterProfileXml", profileXml)
                    }
                })
                if (!workspaceStyle && authority != "inline unbound profile") put("formatterProfile", buildJsonObject {
                    put("path", profilePath)
                    put("profileName", profileName)
                    put("xml", profileXml)
                })
            })
            val preview = result.getValue("structuredContent").jsonObject
            assertEquals("cleanupFile", preview.field("operation"))
            assertEquals("PREVIEW", preview.field("status"))
            assertEquals("STRUCTURAL", preview.field("evidence"))
            assertEquals(snapshot, preview.field("snapshotHash"))
            assertEquals("false", preview.field("diffTruncated"))
            assertEquals(listOf(sourcePath), preview.getValue("affectedFiles").jsonArray.map { it.jsonPrimitive.content })
            val rendered = preview.field("renderedDiff")
            assertTrue(result.text().contains(rendered.trimEnd()), result.toString())
            assertTrue(rendered.contains("-import java.util.List;"), rendered)
            if (workspaceStyle) {
                assertFalse("formatterProfileSha256" in preview)
                assertTrue(rendered.contains("+    String result() {"), rendered)
            } else {
                assertEquals(profileHash, preview.field("formatterProfileSha256"))
                assertEquals(profilePath, preview.field("formatterProfilePath"))
                assertEquals(profileName, preview.field("formatterProfileName"))
                val lines = listOf("--- a/$sourcePath", "+++ b/$sourcePath", "@@ -3,3 +3,5 @@") +
                    original.lines().drop(2).dropLast(1).map { "-$it" } +
                    formatted.lines().drop(2).dropLast(1).map { "+$it" }
                assertEquals(lines.joinToString("\n", postfix = "\n"), rendered)
            }
            assertImages(expectedFiles)
            assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
            if (workspaceStyle) {
                val changed = expectedFiles.getValue(preferencesPath).replace("size=4", "size=8")
                Files.writeString(root.resolve(preferencesPath), changed)
                expectedFiles += preferencesPath to changed
            }
            val apply = call("apply_refactoring", buildJsonObject {
                put("planId", preview.getValue("planId"))
                put("javaContext", context)
                when (authority) {
                    "matching approval" -> put("formatterProfileSha256", profileHash)
                    "changed approval" -> put("formatterProfileSha256", "0".repeat(64))
                }
            }).text()
            val transaction = apply.lineSequence().single { it.startsWith("Transaction ID: ") }.substringAfter("Transaction ID: ")
            assertImages(expectedFiles + (sourcePath to formatted))
            assertEquals("Rolled back transaction $transaction.", call("rollback_refactoring", buildJsonObject {
                put("transactionId", transaction)
                put("javaContext", context)
            }).text())
            outcome = "applied and rolled back"
        } catch (failure: JsonRpcException) {
            outcome = failure.data?.jsonObject?.get("refusalCode")?.jsonPrimitive?.content
                ?: if (failure.code == JsonRpcErrorCodes.INVALID_PARAMS && failure.message.orEmpty().contains("requires only arguments.file")) {
                    "invalid parameters"
                } else "rpc.${failure.code}: ${failure.message}"
        }
    }

    @Then("MCP reports {string} and preserves the exact saved workspace")
    fun assertOutcome(expected: String) {
        assertEquals(expected, outcome)
        assertImages(expectedFiles)
        val root = requireNotNull(workspace)
        assertFalse(Files.exists(root.resolve(profilePath)))
        val journal = root.resolve(".refactorkit/transactions")
        if (expected == "applied and rolled back") {
            val record = TransactionLog(journal).listRecordsReadOnly().single()
            assertEquals("cleanupFile", record.operation)
            assertEquals(JournalState.ROLLED_BACK, record.state)
        } else assertFalse(Files.exists(journal))
        val tools = requireNotNull(session).dispatch("tools/list", buildJsonObject {}).jsonObject.getValue("tools").jsonArray
        val preview = tools.map { it.jsonObject }.single { it.field("name") == "preview_refactoring" }.getValue("inputSchema").jsonObject
            .getValue("properties").jsonObject
        assertTrue(preview.getValue("operation").jsonObject.field("description").contains("cleanupFile"))
        assertEquals("object", preview.getValue("formatterProfile").jsonObject.field("type"))
        val apply = tools.map { it.jsonObject }.single { it.field("name") == "apply_refactoring" }.getValue("inputSchema").jsonObject
            .getValue("properties").jsonObject
        assertEquals("string", apply.getValue("formatterProfileSha256").jsonObject.field("type"))
    }

    private fun call(tool: String, arguments: JsonObject): JsonObject {
        val result = requireNotNull(session).dispatch("tools/call", buildJsonObject {
            put("name", tool)
            put("arguments", arguments)
        }).jsonObject
        if (result["isError"]?.jsonPrimitive?.content == "true") {
            val failure = result.getValue("structuredContent").jsonObject.getValue("error").jsonObject
            throw JsonRpcException(failure.field("code").toInt(), failure.field("message"), failure["data"])
        }
        return result
    }

    private fun JsonObject.field(name: String): String = getValue(name).jsonPrimitive.content
    private fun JsonObject.text(): String = getValue("content").jsonArray.single().jsonObject.field("text")

    private fun assertImages(expected: Map<String, String>) {
        expected.forEach { (name, contents) -> assertEquals(contents, Files.readString(requireNotNull(workspace).resolve(name)), name) }
    }

    @After
    fun close() {
        session?.close()
        workspace?.let { root -> Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        } }
    }
}
