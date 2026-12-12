package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.lsp.LspSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LspNonJavaRoutingSteps {
    private val session = LspSession()
    private lateinit var root: Path
    private lateinit var java: Path
    private lateinit var client: Path
    private lateinit var editor: Path
    private lateinit var before: Map<Path, ByteArray>
    private lateinit var results: List<JsonElement>
    private var rename: Result<JsonElement>? = null

    @Given("a dirty {string} editor identifier and a Java class share the same spelling")
    fun prepare(language: String) {
        root = Files.createTempDirectory("rk-lsp-language-routing-")
        java = write("src/main/java/demo/Account.java", "package demo;\npublic class Account {}\n")
        client = write("src/main/java/demo/Use.java", "package demo;\nclass Use { Account value; }\n")
        editor = write("src/view.${if (language == "typescript") "ts" else "js"}", "const saved = 1;\n")
        before = listOf(java, client, editor).associateWith(Files::readAllBytes)
        session.dispatch("initialize", buildJsonObject { put("rootUri", root.toUri().toString()) })
        session.dispatch("textDocument/didOpen", buildJsonObject {
            put("textDocument", buildJsonObject {
                put("uri", editor.toUri().toString()); put("languageId", language); put("version", 1)
                put("text", "const Account = 7;\n")
            })
        })
    }

    @When("LSP resolves and renames the editor identifier")
    fun query() {
        val params = position(editor, 0, 7)
        results = listOf("definition", "references", "prepareRename").map {
            session.dispatch("textDocument/$it", params)
        }
        rename = runCatching { session.dispatch("textDocument/rename", buildJsonObject {
            params.forEach { (key, value) -> put(key, value) }; put("newName", "Customer")
        }) }
    }

    @Then("LSP refuses Java routing and preserves Java navigation and source bytes")
    fun verify() {
        assertEquals(JsonNull, results[0]); assertEquals(JsonArray(emptyList()), results[1]); assertEquals(JsonNull, results[2])
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, assertIs<JsonRpcException>(rename?.exceptionOrNull()).code)
        val javaDefinition = session.dispatch("textDocument/definition", position(client, 1, 13)).jsonObject
        assertEquals(java.toUri().toString(), javaDefinition.getValue("uri").jsonPrimitive.content)
        val references = session.dispatch("textDocument/references", position(client, 1, 13)).jsonArray
        assertTrue(references.any { it.jsonObject.getValue("uri").jsonPrimitive.content == client.toUri().toString() })
        before.forEach { (path, bytes) -> assertTrue(Files.readAllBytes(path).contentEquals(bytes)) }
        assertTrue(!Files.exists(root.resolve(".refactorkit/transactions")))
    }

    private fun write(path: String, text: String): Path = root.resolve(path).also {
        Files.createDirectories(it.parent); Files.writeString(it, text)
    }

    private fun position(path: Path, line: Int, character: Int) = buildJsonObject {
        put("textDocument", buildJsonObject { put("uri", path.toUri().toString()) })
        put("position", buildJsonObject { put("line", line); put("character", character) })
    }

    @After fun close() { if (::root.isInitialized) root.toFile().deleteRecursively() }
}
