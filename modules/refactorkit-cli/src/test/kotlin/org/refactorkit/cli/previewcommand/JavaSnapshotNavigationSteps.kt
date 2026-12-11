package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.cli.RefactorKitCli
import org.refactorkit.lsp.LspSession
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

class JavaSnapshotNavigationSteps {
    private val lsp = LspSession()
    private var workspace: Path? = null
    private lateinit var source: Path
    private lateinit var saved: String
    private lateinit var draft: String
    private lateinit var cliOutput: String
    private lateinit var definition: JsonObject
    private lateinit var references: JsonArray

    @Given("a Java method has one saved caller and one unsaved editor caller")
    fun openProject() {
        val root = Files.createTempDirectory("rk-position-authority-").also { workspace = it }
        source = root.resolve("src/main/java/example/Example.java")
        Files.createDirectories(source.parent)
        saved = listOf(
            "package example;",
            "public class Example {",
            "    int calculate(int value) { return value + 1; }",
            "    int call() { return calculate(41); }",
            "}", "",
        ).joinToString("\r\n")
        draft = saved.replace("    int call() { return calculate(41); }",
            "    int call() {\r\n        return /* 😀 */ calculate(42);\r\n    }")
        Files.writeString(source, saved)
        lsp.dispatch("initialize", buildJsonObject { put("rootUri", root.toUri().toString()) })
        lsp.dispatch("textDocument/didOpen", buildJsonObject {
            put("textDocument", buildJsonObject {
                put("uri", source.toUri().toString())
                put("version", 1)
                put("text", draft)
            })
        })
    }

    @When("CLI references and LSP navigation select the same signed Java method")
    fun navigate() {
        cliOutput = savedReferences()
        val editorPosition = buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", source.toUri().toString()) })
            put("position", point(4, 25))
            put("context", buildJsonObject { put("includeDeclaration", false) })
        }
        definition = lsp.dispatch("textDocument/definition", editorPosition).jsonObject
        references = lsp.dispatch("textDocument/references", editorPosition).jsonArray
    }

    @Then("CLI reports saved references and LSP reports exact editor ranges without writing sources")
    fun verifyAuthority() {
        assertEquals("src/main/java/example/Example.java:4", cliOutput.trim())
        assertEquals(location(2, 8), definition)
        assertEquals(JsonArray(listOf(location(4, 24))), references)
        assertEquals(saved, Files.readString(source))
    }

    private fun savedReferences(): String = synchronized(System::class.java) {
        val previous = System.out
        val output = ByteArrayOutputStream()
        PrintStream(output, true, Charsets.UTF_8).use { capture ->
            try {
                System.setOut(capture)
                val args = listOf("references", "--symbol", "example.Example#calculate(int)", requireNotNull(workspace).toString())
                assertEquals(0, RefactorKitCli().run(args))
            } finally {
                System.setOut(previous)
            }
        }
        output.toString(Charsets.UTF_8)
    }

    private fun location(line: Int, character: Int) = buildJsonObject {
        put("uri", source.toUri().toString())
        put("range", buildJsonObject {
            put("start", point(line, character))
            put("end", point(line, character + "calculate".length))
        })
    }

    private fun point(line: Int, character: Int) = buildJsonObject {
        put("line", line)
        put("character", character)
    }

    @After
    fun close() {
        workspace?.toFile()?.deleteRecursively()
    }
}
