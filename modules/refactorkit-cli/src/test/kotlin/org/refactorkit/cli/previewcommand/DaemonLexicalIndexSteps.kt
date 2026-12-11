package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DaemonLexicalIndexSteps {
    private val daemon = DaemonSession()
    private var workspace: Path? = null
    private lateinit var source: Path
    private lateinit var opened: JsonObject
    private lateinit var refreshed: JsonObject
    private lateinit var before: JsonObject
    private val original = "package demo;\nclass Before { int first; }\n"
    private val changed = "package demo;\nclass After { int second; }\n"

    @Given("a saved Java declaration is indexed by the daemon")
    fun prepare() {
        val root = Files.createTempDirectory("rk-daemon-index-").also { workspace = it }
        source = root.resolve("src/main/java/demo/Subject.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, original)
        opened = daemon.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
        before = query(opened.getValue("snapshotHash"), opened.getValue("indexGeneration"), "before")
        assertEquals("ready", before.getValue("status").jsonPrimitive.content)
        assertTrue(before.getValue("items").jsonArray.any { it.jsonObject["name"] == JsonPrimitive("Before") })
    }

    @When("the saved declaration changes and the workspace is refreshed")
    fun refresh() {
        Files.writeString(source, changed)
        refreshed = daemon.dispatch("workspace.refresh", null).jsonObject
    }

    @Then("the index replaces its declaration and rejects the previous snapshot")
    fun verify() {
        assertEquals("ready", refreshed.getValue("status").jsonPrimitive.content)
        val old = query(opened.getValue("snapshotHash"), opened.getValue("indexGeneration"), "stale")
        assertEquals("intelligence.snapshotStale", old.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
        val status = daemon.dispatch("index.status", null).jsonObject
        val current = query(status.getValue("snapshotHash"), status.getValue("generation"), "after")
        assertEquals("ready", current.getValue("status").jsonPrimitive.content)
        val names = current.getValue("items").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertTrue("After" in names && "Before" !in names)
        assertEquals(changed, Files.readString(source))
        assertTrue(!Files.exists(requireNotNull(workspace).resolve(".refactorkit/transactions")))
    }

    private fun query(hash: JsonElement, generation: JsonElement, request: String): JsonObject =
        daemon.dispatch("intelligence.query", buildJsonObject {
            put("requestId", request)
            put("expectedSnapshotHash", hash)
            put("expectedIndexGeneration", generation)
            put("kind", "workspaceSymbols")
            put("languageId", "java")
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
        }).jsonObject

    @After
    fun close() {
        daemon.close()
        workspace?.toFile()?.deleteRecursively()
    }
}
