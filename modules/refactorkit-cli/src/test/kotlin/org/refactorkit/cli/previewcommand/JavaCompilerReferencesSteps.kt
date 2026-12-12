package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.lsp.LspSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class JavaCompilerReferencesSteps {
    private val lsp = LspSession()
    private var workspace: Path? = null
    private lateinit var owner: Path
    private lateinit var caller: Path
    private lateinit var saved: Map<Path, String>
    private lateinit var draft: String
    private lateinit var references: JsonArray
    private var includeDeclaration = false

    @Given("a Java editor type use shares its spelling with local variables and another type")
    fun openProject() {
        val root = Files.createTempDirectory("rk-bound-references-").also { workspace = it }
        owner = write(root, "src/main/java/alpha/Account.java", "package alpha;\r\npublic class Account {}\r\n")
        val peer = write(root, "src/main/java/beta/Account.java", "package beta;\r\npublic class Account {}\r\n")
        caller = write(root, "src/main/java/other/Caller.java", "package other;\r\nimport alpha.Account;\r\nclass Caller { Account saved; }\r\n")
        saved = listOf(owner, peer, caller).associateWith(Files::readString)
        draft = "package other;\r\nimport alpha.Account;\r\nclass Caller { /* 😀 */ Account value; int f() { int Account = 1; return Account; } }\r\n"
        lsp.dispatch("initialize", buildJsonObject { put("rootUri", root.toUri().toString()) })
        lsp.dispatch("textDocument/didOpen", buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", caller.toUri().toString()); put("version", 1); put("text", draft) })
        })
    }

    @When("LSP requests Java references with declaration {string}")
    fun request(declaration: String) {
        includeDeclaration = declaration == "included"
        val character = draft.split("\r\n")[2].indexOf("Account")
        references = lsp.dispatch("textDocument/references", buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", caller.toUri().toString()) })
            put("position", point(2, character))
            put("context", buildJsonObject { put("includeDeclaration", includeDeclaration) })
        }).jsonArray
    }

    @Then("only the bound import and current editor type use are returned with the requested declaration")
    fun verify() {
        val expected = mutableSetOf(location(caller, 1, 13), location(caller, 2, draft.split("\r\n")[2].indexOf("Account")))
        if (includeDeclaration) expected += location(owner, 1, 13)
        assertEquals(expected, references.toSet())
        saved.forEach { (path, text) -> assertEquals(text, Files.readString(path)) }
        assertFalse(Files.exists(requireNotNull(workspace).resolve(".refactorkit/transactions")))
    }

    private fun write(root: Path, relative: String, text: String): Path = root.resolve(relative).also {
        Files.createDirectories(it.parent); Files.writeString(it, text)
    }

    private fun point(line: Int, character: Int) = buildJsonObject { put("line", line); put("character", character) }
    private fun location(path: Path, line: Int, character: Int) = buildJsonObject {
        put("uri", path.toUri().toString())
        put("range", buildJsonObject { put("start", point(line, character)); put("end", point(line, character + 7)) })
    }

    @After fun close() { workspace?.toFile()?.deleteRecursively() }
}
