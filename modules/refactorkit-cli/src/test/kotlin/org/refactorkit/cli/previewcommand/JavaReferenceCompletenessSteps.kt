package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class JavaReferenceCompletenessSteps {
    private var workspace: Path? = null
    private lateinit var source: Path
    private lateinit var text: String
    private lateinit var opened: JsonObject
    private lateinit var authority: JsonObject
    private lateinit var session: DaemonSession
    private lateinit var result: JsonObject
    private lateinit var overlayResult: JsonObject

    @Given("a saved Java file contains a local, an external method, and workspace methods")
    fun prepare() {
        val root = Files.createTempDirectory("rk-reference-completeness-").also { workspace = it }
        source = root.resolve("src/main/java/example/Example.java")
        Files.createDirectories(source.parent)
        text = listOf(
            "package example;",
            "class Example {",
            " int calculate(int input) { int /* 😀 */ value = input; return value + value; }",
            " int call() { return calculate(1); }",
            " int length(String text) { return text.length(); }",
            " private int unused() { return 1; }",
            "}", "    ", "",
        ).joinToString("\r\n")
        Files.writeString(source, text)
        Files.writeString(root.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>probe</artifactId><version>1</version><properties><maven.compiler.release>21</maven.compiler.release></properties></project>")
        session = DaemonSession()
        opened = session.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
        val sdk = System.getProperty("java.home")
        val context = session.dispatch("project.context", buildJsonObject {
            put("expectedSnapshotHash", opened.getValue("snapshotHash")); put("sdkHome", sdk)
        }).jsonObject
        assertEquals("available", context.getValue("status").jsonPrimitive.content)
        authority = buildJsonObject { put("sdkHome", sdk); put("expectedContextHash", context.getValue("contextHash")) }
    }

    @When("the daemon requests references at the {string} Java cursor")
    fun request(selection: String) {
        val lines = text.split("\r\n")
        val (line, character) = when (selection) {
            "local declaration" -> 2 to lines[2].indexOf("value")
            "local read" -> 2 to lines[2].lastIndexOf("value")
            "external method" -> 4 to lines[4].indexOf("length()")
            "whitespace" -> 7 to 1
            "unused method" -> 5 to lines[5].indexOf("unused")
            else -> error("Unknown selection: $selection")
        }
        result = references("selected", line, character, false)
        overlayResult = references("selected-overlay", line, character, false, overlay = true)
    }

    @Then("reference completeness is {string} and the bound workspace control remains exact")
    fun verify(completeness: String) {
        assertCompletenessDiscovery()
        for (response in listOf(result, overlayResult)) {
            assertEquals("ready", response.getValue("status").jsonPrimitive.content, response.toString())
            assertEquals(completeness, response.getValue("completeness").jsonPrimitive.content)
            assertEquals(completeness == "semantic", response.getValue("complete").jsonPrimitive.boolean)
            assertEquals(0, response.getValue("total").jsonPrimitive.int)
        }
        val savedAuthority = result.getValue("sourceAuthority").jsonObject
        assertEquals("saved-snapshot", savedAuthority.getValue("kind").jsonPrimitive.content)
        assertEquals(digest(text), savedAuthority.getValue("contentSha256").jsonPrimitive.content)
        val overlayAuthority = overlayResult.getValue("sourceAuthority").jsonObject
        assertEquals("immutable-editor-overlay", overlayAuthority.getValue("kind").jsonPrimitive.content)
        val document = overlayAuthority.getValue("documents").jsonArray.single().jsonObject
        assertEquals(1, document.getValue("version").jsonPrimitive.int)
        assertEquals(digest(text.replace("return value + value;", "return value + value + 1;")), document.getValue("contentSha256").jsonPrimitive.content)
        val line = text.split("\r\n")[3]
        val control = references("control", 3, line.indexOf("calculate"), false)
        assertEquals("semantic", control.getValue("completeness").jsonPrimitive.content)
        assertEquals(true, control.getValue("complete").jsonPrimitive.boolean)
        assertEquals(1, control.getValue("references").jsonArray.size)
        val overlayControl = references("control-overlay", 3, line.indexOf("calculate"), false, overlay = true)
        assertEquals("semantic", overlayControl.getValue("completeness").jsonPrimitive.content)
        assertEquals(1, overlayControl.getValue("references").jsonArray.size)
        val unused = references("unused-declaration", 5, text.split("\r\n")[5].indexOf("unused"), true)
        assertEquals(true, unused.getValue("complete").jsonPrimitive.boolean)
        assertEquals(1, unused.getValue("references").jsonArray.size)
        assertEquals(text, Files.readString(source))
        assertFalse(Files.exists(requireNotNull(workspace).resolve(".refactorkit/transactions")))
    }

    private fun assertCompletenessDiscovery() {
        val capabilities = session.dispatch("server.capabilities", buildJsonObject {}).jsonObject
        val query = capabilities.getValue("methods").jsonArray.single {
            it.jsonObject.getValue("name").jsonPrimitive.content == "intelligence.query"
        }.jsonObject
        val features = query.getValue("features").jsonObject
        assertEquals(true, features.getValue("javaReferenceCompletenessRequiresSelectedSourceTarget").jsonPrimitive.boolean)
    }

    private fun references(id: String, line: Int, character: Int, include: Boolean, overlay: Boolean = false) = session.dispatch("intelligence.query", buildJsonObject {
        put("requestId", id); put("expectedSnapshotHash", opened.getValue("snapshotHash")); put("kind", "references")
        put("languageId", "java"); put("path", "src/main/java/example/Example.java"); put("includeDeclaration", include)
        put("position", buildJsonObject { put("line", line); put("character", character) })
        if (overlay) put("javaContext", authority)
        put("sourceAuthority", buildJsonObject {
            if (!overlay) put("kind", "saved-snapshot") else {
                put("kind", "immutable-editor-overlay")
                put("documents", buildJsonArray { add(buildJsonObject {
                    put("path", "src/main/java/example/Example.java"); put("version", 1)
                    put("content", text.replace("return value + value;", "return value + value + 1;"))
                }) })
            }
        })
    }).jsonObject

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    @After fun close() { if (::session.isInitialized) session.close(); workspace?.toFile()?.deleteRecursively() }
}
