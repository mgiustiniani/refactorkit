package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JournalState
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.TransactionLog
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Reuses one saved-selection fixture for both directions of the bounded hierarchy move. */
class JavaHierarchyManagedSteps {
    private val sourcePath = "src/main/java/fixture/Hierarchy.java"
    private lateinit var owned: Path
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var session: DaemonSession
    private lateinit var before: Map<String, String?>
    private lateinit var snapshotHash: String
    private lateinit var context: JsonObject
    private lateinit var selection: JsonObject
    private lateinit var preview: JsonObject
    private lateinit var originalOwner: String

    @Given("^an available Java 8 Maven module contains one final int literal method on (a child of a direct superclass|an abstract parent with one final child)$")
    fun openFixture(owner: String) {
        owned = Files.createTempDirectory("rk-managed-java-hierarchy-")
        root = owned.resolve("workspace")
        source = root.resolve(sourcePath)
        Files.createDirectories(source.parent)
        Files.writeString(root.resolve("pom.xml"), """
            <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>
            <artifactId>managed-hierarchy</artifactId><version>1.0</version>
            <properties><maven.compiler.release>8</maven.compiler.release></properties></project>
        """.trimIndent() + "\n")
        originalOwner = if (owner == "a child of a direct superclass") "Child" else "Parent"
        val declaration = "protected final int value() {\n        return 42;\n    }\n"
        val parentMethod = if (originalOwner == "Parent") "    $declaration" else ""
        val childMethod = if (originalOwner == "Child") "    $declaration" else ""
        Files.writeString(source,
            "package fixture;\nabstract class Parent {\n$parentMethod}\n" +
                "final class Child extends Parent {\n    public int read() { return value(); }\n$childMethod}\n")
        before = workspaceImage()
        session = DaemonSession()
        snapshotHash = session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
            .jsonObject.getValue("snapshotHash").jsonPrimitive.content
        val sdk = Path.of(System.getProperty("java.home")).toRealPath().toString()
        val available = session.dispatch("project.context", buildJsonObject {
            put("sdkHome", sdk)
            put("expectedSnapshotHash", snapshotHash)
        }).jsonObject
        assertEquals("available", available.getValue("status").jsonPrimitive.content, available.toString())
        context = buildJsonObject {
            put("sdkHome", sdk)
            put("expectedContextHash", available.getValue("contextHash"))
        }
    }

    @When("^I request (pullUpMember|pushDownMember) for (fixture\\.(?:Child|Parent)#value) into (fixture\\.(?:Child|Parent)) from the saved method selection$")
    fun selectAndPreview(operation: String, symbol: String, target: String) {
        val lines = Files.readAllLines(source)
        val line = lines.indexOfFirst { "protected final int value()" in it }
        assertTrue(line >= 0)
        val result = session.dispatch("intelligence.query", buildJsonObject {
            put("requestId", "$operation-fixture")
            put("kind", "mutationSelection")
            put("languageId", "java")
            put("path", sourcePath)
            put("position", buildJsonObject {
                put("line", line)
                put("character", lines[line].indexOf("value") + 1)
            })
            put("expectedSnapshotHash", snapshotHash)
            put("javaContext", context)
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
        }).jsonObject
        assertEquals("ready", result.getValue("status").jsonPrimitive.content, result.toString())
        selection = result.getValue("selection").jsonObject
        assertEquals("method", selection.getValue("symbolKind").jsonPrimitive.content)
        assertEquals("$symbol()", selection.getValue("symbolId").jsonPrimitive.content)
        preview = preview(operation, target)
    }

    @Then("RefactorKit advertises a compiler-backed managed {word} preview that is read-only and hierarchy-proven")
    fun checkPreview(operation: String) {
        assertEquals("PREVIEW", preview.getValue("status").jsonPrimitive.content, preview.toString())
        assertEquals(operation, preview.getValue("operation").jsonPrimitive.content)
        assertEquals(snapshotHash, preview.getValue("snapshot").jsonObject.getValue("hash").jsonPrimitive.content)
        assertEquals(selection.getValue("selectorHash"), preview.getValue("selectionHash"))
        assertEquals(listOf(sourcePath), preview.getValue("affectedFiles").jsonArray.map { it.jsonPrimitive.content })
        assertNoErrors(preview, "diagnosticsAfterPreview")
        val refusal = assertFailsWith<JsonRpcException> {
            preview(operation, if (originalOwner == "Child") "fixture.MissingParent" else "fixture.Parent")
        }
        val code = if (originalOwner == "Child") "java.hierarchy.pullUp.targetUnavailable" else "java.hierarchy.pushDown.hierarchyUnsupported"
        assertEquals(code, refusal.data?.jsonObject?.get("refusalCode")?.jsonPrimitive?.content, refusal.message)
        assertEquals(before, workspaceImage())
        assertTrue(journal().listRecordsReadOnly().isEmpty())
        val adapter = session.dispatch("server.capabilities", JsonObject(emptyMap())).jsonObject
            .getValue("languageKernel").jsonObject.getValue("adapters").jsonArray.map { it.jsonObject }
            .single { it.getValue("languageId").jsonPrimitive.content == "java" }
        val capability = adapter.getValue("capabilities").jsonArray.map { it.jsonObject }
            .single { it.getValue("operation").jsonPrimitive.content == operation }
        assertEquals("stable", capability.getValue("stability").jsonPrimitive.content)
        assertEquals("managed-stable", capability.getValue("mutationAuthority").jsonPrimitive.content)
        assertEquals("compiler", capability.getValue("evidence").jsonPrimitive.content)
    }

    @And("applying and rolling back {word} restores every original source byte and path")
    fun restoreWorkspace(operation: String) {
        val applied = session.dispatch("refactor.apply", buildJsonObject {
            put("planId", preview.getValue("planId"))
            put("expectedSnapshotHash", snapshotHash)
            put("javaContext", context)
        }).jsonObject
        assertEquals("applied", applied.getValue("status").jsonPrimitive.content, applied.toString())
        assertNoErrors(applied, "diagnostics")
        val record = journal().listRecordsReadOnly().single()
        assertEquals(operation, record.operation)
        assertEquals(JournalState.APPLIED, record.state)
        val text = Files.readString(source)
        val method = "protected final int value()"
        assertEquals(1, text.lineSequence().count { method in it })
        assertTrue("return value();" in text)
        assertTrue("return 42;" in text)
        val childOffset = text.indexOf("final class Child")
        assertTrue(childOffset >= 0)
        assertEquals(originalOwner == "Parent", text.indexOf(method) > childOffset)
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler())
        assertEquals(0, compiler.run(null, null, null, "--release", "8", "-d", owned.resolve("classes").toString(), source.toString()))

        val rollback = session.dispatch("patch.rollback", buildJsonObject {
            put("transactionId", applied.getValue("transactionId"))
            put("expectedSnapshotHash", applied.getValue("snapshotHash"))
            put("javaContext", context)
        }).jsonObject
        assertEquals("rolledBack", rollback.getValue("status").jsonPrimitive.content, rollback.toString())
        assertEquals(before, workspaceImage())
        val restored = journal().listRecordsReadOnly().single()
        assertEquals(record.transaction.id, restored.transaction.id)
        assertEquals(JournalState.ROLLED_BACK, restored.state)
    }

    private fun preview(operation: String, target: String): JsonObject = session.dispatch("refactor.preview", buildJsonObject {
        put("operation", operation)
        put("languageId", "java")
        put("symbol", selection.getValue("symbolId"))
        put("javaSelection", selection)
        put("expectedSnapshotHash", snapshotHash)
        put("javaContext", context)
        put("arguments", buildJsonObject {
            put("file", sourcePath)
            put("targetType", target)
        })
    }).jsonObject

    private fun assertNoErrors(response: JsonObject, key: String) {
        assertTrue(response.getValue(key).jsonArray.none {
            it.jsonObject.getValue("severity").jsonPrimitive.content.equals("ERROR", ignoreCase = true)
        }, response.toString())
    }

    private fun journal() = TransactionLog(root.resolve(".refactorkit/transactions"))

    private fun workspaceImage(): Map<String, String?> = Files.walk(root).use { paths ->
        paths.filter { !root.relativize(it).startsWith(".refactorkit") }.toList().associate { path ->
            root.relativize(path).toString() to if (Files.isRegularFile(path)) Files.readString(path) else null
        }
    }

    @After
    fun closeFixture() {
        if (::session.isInitialized) session.close()
        if (::owned.isInitialized) Files.walk(owned).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}
