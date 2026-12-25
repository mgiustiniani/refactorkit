package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.lsp.LspSession
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaLspOrderedCleanupSteps {
    private val sourcePath = "src/main/java/sample/Cleanup.java"
    private val preferencesPath = ".settings/org.eclipse.jdt.core.prefs"
    private val profilePath = "profiles/lsp.xml"
    private val profileName = "Ordered LSP cleanup"
    private val profileXml = """<profiles version="23"><profile kind="CodeFormatterProfile" name="$profileName" version="23">
        <setting id="org.eclipse.jdt.core.formatter.tabulation.char" value="space"/>
        <setting id="org.eclipse.jdt.core.formatter.tabulation.size" value="2"/>
        <setting id="org.eclipse.jdt.core.formatter.indentation.size" value="2"/>
        </profile></profiles>""".trimIndent()
    private val profileHash = MessageDigest.getInstance("SHA-256")
        .digest(listOf("java-formatter-profile-v1", profilePath, profileName, profileXml).joinToString("\u0000").toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val original = "package sample;\r\n\r\nimport java.util.List;\r\n\r\npublic class Cleanup{String result(){return \"😀\";}}"
    private val openVersion = 17
    private var workspace: Path? = null
    private var lsp: LspSession? = null
    private lateinit var expectedFiles: Map<String, String>
    private lateinit var capabilities: JsonObject
    private lateinit var uri: String
    private lateinit var snapshot: String
    private lateinit var outcome: String
    private var documentChanges = false

    @Given("a saved Java cleanup fixture for an LSP client with {string} document changes")
    fun prepare(client: String) {
        val root = Files.createTempDirectory("rk-lsp-ordered-cleanup-").also { workspace = it }
        documentChanges = client == "current"
        expectedFiles = linkedMapOf(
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
        uri = root.resolve(sourcePath).toUri().toString()
        snapshot = JavaProjectScanner().scan(root).hash
        val session = LspSession().also { lsp = it }
        capabilities = session.dispatch("initialize", buildJsonObject {
            put("rootUri", root.toUri().toString())
            put("capabilities", buildJsonObject {
                put("workspace", buildJsonObject {
                    put("workspaceEdit", buildJsonObject { put("documentChanges", documentChanges) })
                })
            })
        }).jsonObject.getValue("capabilities").jsonObject
        session.dispatch("textDocument/didOpen", buildJsonObject {
            put("textDocument", buildJsonObject {
                put("uri", uri)
                put("languageId", "java")
                put("version", openVersion)
                put("text", original)
            })
        })
    }

    @When("the LSP client requests ordered cleanup with {string}")
    fun request(authority: String) {
        val session = requireNotNull(lsp)
        val root = requireNotNull(workspace)
        val selected = authority == "selected profile"
        var version = openVersion
        if (authority == "unsaved target") {
            version += 1
            session.dispatch("textDocument/didChange", buildJsonObject {
                put("textDocument", buildJsonObject { put("uri", uri); put("version", version) })
                put("contentChanges", buildJsonArray {
                    add(buildJsonObject { put("text", original.replace("😀", "draft")) })
                })
            })
        }
        if (authority == "old saved snapshot") {
            val changed = expectedFiles.getValue(preferencesPath).replace("size=4", "size=8")
            Files.writeString(root.resolve(preferencesPath), changed)
            expectedFiles += preferencesPath to changed
        }
        try {
            val edit = session.dispatch("workspace/executeCommand", buildJsonObject {
                put("command", "refactorkit.cleanupFile")
                put("arguments", buildJsonArray {
                    add(buildJsonObject {
                        put("file", sourcePath)
                        put("expectedDocumentVersion", if (authority == "old document version") version - 1 else version)
                        put("expectedSnapshotHash", snapshot)
                        if (selected) {
                            put("sdkHome", System.getProperty("java.home"))
                            put("formatterProfile", buildJsonObject {
                                put("path", profilePath)
                                put("profileName", profileName)
                                put("xml", profileXml)
                            })
                        }
                    })
                })
            }).jsonObject
            assertEquals("cleanupFile", edit.field("operation"))
            assertEquals("PREVIEW", edit.field("status"))
            assertEquals("STRUCTURAL", edit.field("evidence"))
            assertEquals("client-managed", edit.field("refactorkitEditOwnership"))
            assertEquals("false", edit.field("refactorkitManagedApplyAvailable"))
            assertEquals("false", edit.field("refactorkitRollbackAvailable"))
            assertEquals("true", edit.field("refactorkitDocumentVersionsChecked"))
            assertEquals("true", edit.field("requiresUserApproval"))
            assertEquals("false", edit.field("diffTruncated"))
            assertEquals(snapshot, edit.field("snapshotHash"))
            assertFalse("planId" in edit || "refactorkitPlanId" in edit || "changes" in edit)
            if (selected) {
                assertEquals(profileHash, edit.field("formatterProfileSha256"))
                assertEquals(profilePath, edit.field("formatterProfilePath"))
                assertEquals(profileName, edit.field("formatterProfileName"))
                assertEquals(64, edit.field("contextHash").length)
            } else assertFalse("formatterProfileSha256" in edit)
            val change = edit.getValue("documentChanges").jsonArray.single().jsonObject
            val document = change.getValue("textDocument").jsonObject
            assertEquals(uri, document.field("uri"))
            assertEquals(version, document.field("version").toInt())
            val replacement = change.getValue("edits").jsonArray.single().jsonObject
            val range = replacement.getValue("range").jsonObject
            fun position(which: String): SourcePosition = range.getValue(which).jsonObject.let {
                SourcePosition(it.field("line").toInt(), it.field("character").toInt())
            }
            val netEdit = TextEdit(SourceRange(position("start"), position("end")), replacement.field("newText"))
            assertEquals(SourcePosition(0, 0), netEdit.range.start)
            assertEquals(SourcePosition(4, original.substringAfterLast('\n').length), netEdit.range.end)
            val indent = " ".repeat(if (selected) 2 else 4)
            val expected = "package sample;\r\n\r\npublic class Cleanup {\r\n${indent}String result() {\r\n" +
                "$indent${indent}return \"😀\";\r\n$indent}\r\n}"
            assertEquals(expected, TextEdits.apply(original, listOf(netEdit)))
            assertTrue(edit.field("renderedDiff").contains("-import java.util.List;"))
            assertTrue(edit.field("renderedDiff").contains("+${indent}String result() {"))
            outcome = "versioned client edit"
        } catch (failure: JsonRpcException) {
            outcome = failure.data?.jsonObject?.get("refusalCode")?.jsonPrimitive?.content
                ?: if (failure.code == JsonRpcErrorCodes.DOCUMENT_VERSION_MISMATCH &&
                    failure.message.orEmpty().contains("versioned documentChanges")
                ) "versioned changes unsupported" else "rpc.${failure.code}: ${failure.message}"
        }
    }

    @Then("LSP reports {string} and the server preserves the saved workspace")
    fun assertOutcome(expected: String) {
        assertEquals(expected, outcome)
        val commands = capabilities.getValue("executeCommandProvider").jsonObject.getValue("commands").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(documentChanges, "refactorkit.cleanupFile" in commands)
        val root = requireNotNull(workspace)
        expectedFiles.forEach { (name, text) -> assertEquals(text, Files.readString(root.resolve(name)), name) }
        assertFalse(Files.exists(root.resolve(profilePath)))
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    private fun JsonObject.field(name: String): String = getValue(name).jsonPrimitive.content

    @After
    fun close() {
        lsp?.dispatch("shutdown", null)
        workspace?.let { root -> Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        } }
    }
}
