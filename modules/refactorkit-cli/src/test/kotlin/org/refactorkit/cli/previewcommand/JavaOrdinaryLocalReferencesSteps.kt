package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.core.*
import org.refactorkit.java.*
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class JavaOrdinaryLocalReferencesSteps {
    private var workspace: Path? = null
    private lateinit var source: Path
    private lateinit var testSource: Path
    private lateinit var text: String
    private lateinit var opened: JsonObject
    private lateinit var context: JsonObject
    private lateinit var session: DaemonSession
    private lateinit var requests: List<JsonObject>
    private lateinit var responses: List<JsonObject>
    private var row = 2
    private var mode = ""
    private var cursorKind = ""

    @Given("an SDK-bound Java project with a local variable and same-named decoys")
    fun prepare() {
        val root = Files.createTempDirectory("rk-local-references-").also { workspace = it }
        source = root.resolve("src/main/java/example/Example.java")
        Files.createDirectories(source.parent)
        text = listOf("package example;", "class Example { int value = 9;",
            " int run() { /* 😀 */ int value = 2; value = 3; return value + this.value; }",
            " int peer() { int value = 5; return value; }",
            " int parameter(int value) { return value; }",
            " int loop() { for (int value = 0; value < 2; value++) {} return 1; }",
            " Example(int value) { int local = value; }",
            " int empty() { int unusedLocal = 7; return 0; }", "}", "").joinToString("\r\n")
        Files.writeString(source, text)
        testSource = root.resolve("src/test/java/example/TestLocal.java")
        Files.createDirectories(testSource.parent)
        Files.writeString(testSource, "package example; class TestLocal { int run() { int value = 1; return value; } }\n")
        Files.writeString(source.parent.resolve("GeneratedLocal.java"),
            "// Generated\npackage example; class GeneratedLocal { int run() { int value = 1; return value; } }\n")
        Files.writeString(root.resolve("pom.xml"), "<project><modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>probe</artifactId><version>1</version><properties><maven.compiler.release>21</maven.compiler.release></properties></project>")
        session = DaemonSession()
        val capabilities = session.dispatch("server.capabilities", buildJsonObject {}).jsonObject
        val features = capabilities.getValue("methods").jsonArray.map { it.jsonObject }
            .single { it["name"]?.jsonPrimitive?.content == "intelligence.query" }.getValue("features").jsonObject
        assertEquals(true, features["javaOrdinaryLocalVariableReferences"]?.jsonPrimitive?.boolean)
        assertEquals(true, features["javaOrdinaryLocalVariableReferencesPreservesNonemptyPartial"]?.jsonPrimitive?.boolean)
        opened = session.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
        val sdk = System.getProperty("java.home")
        val result = session.dispatch("project.context", buildJsonObject {
            put("expectedSnapshotHash", opened.getValue("snapshotHash")); put("sdkHome", sdk)
        }).jsonObject
        assertEquals("available", result.getValue("status").jsonPrimitive.content)
        context = buildJsonObject { put("sdkHome", sdk); put("expectedContextHash", result.getValue("contextHash")) }
    }

    @When("the client requests ordinary local references from the {string} in the {string} view")
    fun request(cursor: String, authority: String) {
        mode = authority
        cursorKind = cursor
        val line = text.split("\r\n")[row]
        val positions = Regex("\\bvalue\\b").findAll(line).map { it.range.first }.toList()
        val column = when (cursor) { "declaration" -> positions[0]; "write" -> positions[1]; "read" -> positions[2]; else -> error(cursor) }
        requests = listOf(query(column, false), query(column, true), query(column, false, 1), query(column, false, optIn = false))
        responses = requests.map { session.dispatch("intelligence.query", it).jsonObject }
    }

    private fun query(column: Int, include: Boolean, limit: Int = 20, optIn: Boolean = true, line: Int = row) = buildJsonObject {
        put("requestId", "local-$column-$include-$limit-$optIn"); put("expectedSnapshotHash", opened.getValue("snapshotHash"))
        put("kind", "references"); put("languageId", "java"); put("path", "src/main/java/example/Example.java")
        put("position", buildJsonObject { put("line", line); put("character", column) })
        put("includeDeclaration", include); put("limit", limit); put("javaContext", context)
        if (optIn) put("javaOrdinaryLocalVariableReferences", true)
        put("sourceAuthority", buildJsonObject {
            if (mode == "saved") put("kind", "saved-snapshot") else {
                put("kind", "immutable-editor-overlay")
                put("documents", buildJsonArray { add(buildJsonObject {
                    put("path", "src/main/java/example/Example.java"); put("version", 1)
                    put("content", text.replace("value = 3", "value = 4"))
                }) })
            }
        })
    }

    @Then("only the bound local occurrences are returned and inputs remain unchanged")
    fun verify() {
        val line = text.split("\r\n")[row]
        val offsets = Regex("\\bvalue\\b").findAll(line).map { it.range.first }.toList()
        fun locations(indices: List<Int>) = buildJsonArray { indices.forEach { index -> add(buildJsonObject {
            put("path", "src/main/java/example/Example.java")
            put("range", buildJsonObject {
                put("start", buildJsonObject { put("line", row); put("character", offsets[index]) })
                put("end", buildJsonObject { put("line", row); put("character", offsets[index] + 5) })
            })
        }) } }
        for (index in 0..2) {
            val response = responses[index]
            assertEquals("ready", response["status"]?.jsonPrimitive?.content, response.toString())
            assertEquals(true, response["complete"]?.jsonPrimitive?.boolean, response.toString())
            assertEquals("semantic", response["completeness"]?.jsonPrimitive?.content)
            assertEquals(if (index == 1) 3 else 2, response["total"]?.jsonPrimitive?.int)
            assertEquals(index == 2, response["truncated"]?.jsonPrimitive?.boolean)
            assertEquals(locations(when (index) { 0 -> listOf(1, 2); 1 -> listOf(0, 1, 2); else -> listOf(1) }), response["references"])
        }
        assertEquals(false, responses[3]["complete"]?.jsonPrimitive?.boolean)
        assertEquals("partial", responses[3]["completeness"]?.jsonPrimitive?.content)
        if (cursorKind == "declaration") {
            val lines = text.split("\r\n")
            for ((line, column) in listOf(1 to lines[1].indexOf("Example"), 2 to lines[2].lastIndexOf("value"), 3 to lines[3].indexOf("peer"))) {
                val old = session.dispatch("intelligence.query", query(column, true, optIn = false, line = line)).jsonObject
                val opted = session.dispatch("intelligence.query", query(column, true, line = line)).jsonObject
                assertEquals(true, old["complete"]?.jsonPrimitive?.boolean, old.toString())
                assertEquals(old["references"], opted["references"], opted.toString())
                assertEquals(old["complete"], opted["complete"])
            }
            val unused = lines[7].indexOf("unusedLocal")
            for (include in listOf(false, true)) {
                val response = session.dispatch("intelligence.query", query(unused, include, line = 7)).jsonObject
                assertEquals(true, response["complete"]?.jsonPrimitive?.boolean, response.toString())
                assertEquals(if (include) 1 else 0, response["total"]?.jsonPrimitive?.int)
            }
            if (mode == "saved") verifyControlledPartial()
        }
        for (index in 4..6) {
            val sourceLine = text.split("\r\n")[index]
            val name = if (index == 6) "local" else "value"
            val response = session.dispatch("intelligence.query", query(sourceLine.indexOf(name), false, line = index)).jsonObject
            assertEquals(false, response["complete"]?.jsonPrimitive?.boolean, response.toString())
            assertEquals("partial", response["completeness"]?.jsonPrimitive?.content)
        }
        val missingContext = JsonObject(requests[0] - "javaContext")
        assertEquals(true, runCatching { session.dispatch("intelligence.query", missingContext) }.isFailure)
        val invalidOptIn = JsonObject(requests[0] + ("javaOrdinaryLocalVariableReferences" to JsonPrimitive("true")))
        assertEquals(true, runCatching { session.dispatch("intelligence.query", invalidOptIn) }.isFailure)
        val testPath = "src/test/java/example/TestLocal.java"
        val testText = Files.readString(testSource)
        for (testMode in listOf("saved", "overlay")) {
            val authority = if (testMode == "saved") buildJsonObject { put("kind", "saved-snapshot") } else buildJsonObject {
                put("kind", "immutable-editor-overlay"); put("documents", buildJsonArray { add(buildJsonObject {
                    put("path", testPath); put("version", 1); put("content", testText)
                }) })
            }
            val testRequest = JsonObject(requests[0] + mapOf("path" to JsonPrimitive(testPath), "sourceAuthority" to authority,
                "position" to buildJsonObject { put("line", 0); put("character", testText.indexOf("value")) }))
            val testResponse = session.dispatch("intelligence.query", testRequest).jsonObject
            assertEquals(false, testResponse["complete"]?.jsonPrimitive?.boolean, testResponse.toString())
            assertEquals("partial", testResponse["completeness"]?.jsonPrimitive?.content)
        }
        val generatedPath = "src/main/java/example/GeneratedLocal.java"
        val generatedText = Files.readString(source.parent.resolve("GeneratedLocal.java"))
        val generatedRequest = JsonObject(requests[0] + mapOf("path" to JsonPrimitive(generatedPath),
            "sourceAuthority" to buildJsonObject { put("kind", "saved-snapshot") },
            "position" to buildJsonObject { put("line", 1); put("character", generatedText.lines()[1].indexOf("value")) }))
        val generated = session.dispatch("intelligence.query", generatedRequest).jsonObject
        assertEquals(false, generated["complete"]?.jsonPrimitive?.boolean, generated.toString())
        assertEquals("partial", generated["completeness"]?.jsonPrimitive?.content)
        if (mode == "overlay") {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.replace("value = 3", "value = 4").toByteArray())
                .joinToString("") { "%02x".format(it) }
            val stale = JsonObject(requests[0] + mapOf("expectedDocumentVersion" to JsonPrimitive(0), "expectedDocumentSha256" to JsonPrimitive(digest)))
            val response = session.dispatch("intelligence.query", stale).jsonObject
            assertEquals("java.overlay.documentStale", response["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
        }
        assertEquals(text, Files.readString(source))
        assertFalse(Files.exists(requireNotNull(workspace).resolve(".refactorkit/transactions")))
    }

    private fun verifyControlledPartial() {
        val root = requireNotNull(workspace)
        val scanner = JavaProjectScanner()
        val snapshot = scanner.scan(root)
        val acquired = JavaBoundContext.acquire(JavaProjectContextRequest(snapshot.hash, Path.of(System.getProperty("java.home"))),
            scan = { scanner.scan(root) })
        val bound = (acquired as JavaBoundContextResolution.Available).context
        val real = (requireNotNull(bound.view.analysis) as JdtAuthoritativeJavaAnalysisResolution.Available).analysis
        val field = real.symbols.single { it.kind == JdtJavaSemanticSymbolKind.FIELD && it.simpleName == "value" }
        val column = text.split("\r\n")[row].indexOf("value")
        val range = SourceRange(SourcePosition(row, column), SourcePosition(row, column + 5))
        val first = field.copy(sourceRange = range)
        val second = first.copy(qualifiedName = first.qualifiedName + "Duplicate")
        val injected = JdtJavaSemanticAnalysisResult(real.symbols.filterNot { it == field } + listOf(first, second),
            real.references, real.warnings, snapshotHash = bound.snapshot.hash)
        val adapter = JavaLanguageAdapter(JdtJavaAnalysisCache(analyze = { _, _ -> injected }))
        val location = SourceLocation(Path.of("src/main/java/example/Example.java"), range)
        for (limit in listOf(20, 1)) {
            val legacy = adapter.semanticReferences(bound.snapshot, location, true, limit) as JavaJdtReferencesProjection.Available
            val opted = adapter.semanticOrdinaryLocalReferences(bound.snapshot, location, true, limit, SemanticCancellationToken.NONE)
                as JavaJdtReferencesProjection.Available
            assertEquals(false, legacy.complete)
            assertEquals(0, legacy.warningCount)
            assertEquals(true, legacy.total > 1)
            assertEquals(limit == 1, legacy.truncated)
            assertEquals(legacy, opted)
        }
    }

    @After fun close() { if (::session.isInitialized) session.close(); workspace?.toFile()?.deleteRecursively() }
}
