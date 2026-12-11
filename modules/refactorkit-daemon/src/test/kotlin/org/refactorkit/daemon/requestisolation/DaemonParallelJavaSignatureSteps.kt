package org.refactorkit.daemon.requestisolation

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DaemonParallelJavaSignatureSteps {
    private lateinit var root: Path
    private lateinit var opened: JsonObject
    private lateinit var context: JsonObject
    private lateinit var initial: JsonObject
    private lateinit var results: List<JsonObject>
    private val daemon = DaemonSession()
    private val caller = "src/main/java/example/Caller.java"
    private val target = "src/main/java/example/Target.java"
    private val savedCaller = "package example;\r\nclass Caller { int use() { return Target.saved(); } }\r\n"
    private val savedTarget = "package example;\r\nclass Target { static int saved() { return 0; } }\r\n"
    private val draftTarget = """
        package example;
        class Target {
            static int score(int count, String text) { return count; }
            static int score(String text, int count) { return count; }
        }
    """.trimIndent().replace("\n", "\r\n")

    @Given("a Maven Java 21 daemon session and two captured documents")
    fun open() {
        root = Files.createTempDirectory("rk-parallel-java-signature-")
        Files.createDirectories(root.resolve(caller).parent)
        Files.writeString(root.resolve(caller), savedCaller)
        Files.writeString(root.resolve(target), savedTarget)
        Files.writeString(root.resolve("pom.xml"), """
            <project><modelVersion>4.0.0</modelVersion><groupId>example</groupId>
            <artifactId>example</artifactId><version>1</version>
            <properties><maven.compiler.release>21</maven.compiler.release></properties></project>
        """.trimIndent())
        opened = daemon.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
        val sdk = System.getProperty("java.home")
        val established = daemon.dispatch("project.context", buildJsonObject {
            put("sdkHome", sdk)
            put("expectedSnapshotHash", opened.getValue("snapshotHash"))
        }).jsonObject
        assertEquals(JsonPrimitive("available"), established["status"], established.toString())
        context = buildJsonObject {
            put("sdkHome", sdk)
            put("expectedContextHash", established.getValue("contextHash"))
        }
        assertNull(daemon.prepareParallelRead(query("cold", 4, true), true))
        initial = daemon.dispatch("intelligence.query", query("confirm", 4, false)).jsonObject
        assertEquals(JsonPrimitive("ready"), initial["status"], initial.toString())
    }

    @When("two signature reads pin the confirmed Java capture")
    fun preparePair() {
        val first = assertNotNull(daemon.prepareParallelRead(query("first", 4, true), true))
        val second = assertNotNull(daemon.prepareParallelRead(query("second", 4, true, secondArgument = true), false))
        val worker = Executors.newFixedThreadPool(2)
        try {
            val one = worker.submit(Callable { first.execute(SemanticCancellationToken.NONE).jsonObject })
            val two = worker.submit(Callable { second.execute(SemanticCancellationToken.NONE).jsonObject })
            results = listOf(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS))
        } finally {
            worker.shutdownNow()
        }
    }

    @Then("the prepared reads bind each cursor with the same authority")
    fun verifyPair() {
        results.forEachIndexed { index, result ->
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(JsonPrimitive(index), result["activeParameter"])
            listOf("snapshotHash", "indexGeneration", "contextHash", "sourceAuthority", "signatures").forEach {
                assertEquals(initial[it], result[it], it)
            }
        }
    }

    @And("a changed capture goes through serial admission")
    fun verifyNewCapture() {
        val changed = query("newer", 5, true)
        assertNull(daemon.prepareParallelRead(changed, true))
        val updated = daemon.dispatch("intelligence.query", changed).jsonObject
        assertEquals(JsonPrimitive("ready"), updated["status"], updated.toString())
        assertNotNull(daemon.prepareParallelRead(changed, true))
        val stale = query("stale", 4, true)
        assertNull(daemon.prepareParallelRead(stale, true))
        assertEquals(JsonPrimitive("java.overlay.versionStale"),
            daemon.dispatch("intelligence.query", stale).jsonObject["error"]?.jsonObject?.get("code"))
        assertEquals(savedCaller, Files.readString(root.resolve(caller)))
        assertEquals(savedTarget, Files.readString(root.resolve(target)))
        assertFalse(Files.exists(root.resolve("target")))
    }

    private fun query(id: String, version: Long, parallel: Boolean, secondArgument: Boolean = false): JsonObject {
        val args = if (version == 4L) """7, "x"""" else """"x", 7"""
        val line = "class Caller { int use() { return /* 😀 */ Target.score($args); } }"
        val callerDraft = "package example;\r\n$line\r\n"
        val character = if (secondArgument) line.indexOf(',') + 1 else line.indexOf("score(") + "score(".length
        return buildJsonObject {
            put("requestId", id)
            put("kind", "signatureHelp")
            put("languageId", "java")
            put("parallelJavaSignatureHelp", parallel)
            put("path", caller)
            put("expectedSnapshotHash", opened.getValue("snapshotHash"))
            put("expectedIndexGeneration", opened.getValue("indexGeneration"))
            put("javaContext", context)
            put("position", buildJsonObject { put("line", 1); put("character", character) })
            put("sourceAuthority", buildJsonObject {
                put("kind", "immutable-editor-overlay")
                put("documents", buildJsonArray {
                    mapOf(caller to callerDraft, target to draftTarget).forEach { (path, content) ->
                        add(buildJsonObject { put("path", path); put("version", version); put("content", content) })
                    }
                })
            })
        }
    }

    @After
    fun close() {
        daemon.close()
        if (::root.isInitialized) Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}
