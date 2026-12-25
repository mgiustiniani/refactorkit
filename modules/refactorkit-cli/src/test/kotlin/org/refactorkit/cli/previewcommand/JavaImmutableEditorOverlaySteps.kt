package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.*
import kotlinx.serialization.json.*
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class JavaImmutableEditorOverlaySteps {
    private lateinit var root: Path
    private var session: DaemonSession? = null
    private lateinit var hash: String
    private lateinit var authority: JsonObject
    private lateinit var baseline: Map<String, String>
    private lateinit var response: JsonObject
    private lateinit var queryKind: String
    private var signatureCall: String? = null
    private lateinit var firstSignature: JsonObject
    private val runnerPath = "src/main/java/pkg/Runner.java"
    private val consumerPath = "src/main/java/pkg/Consumer.java"
    private val childPath = "src/main/java/pkg/Child.java"
    private val testPath = "src/test/java/pkg/TestConsumer.java"
    private val testSignatureResponses = mutableListOf<JsonObject>()
    private val dirtyRunner = "package pkg;\npublic class Runner { public static String pending() { return \"dirty\"; } }\n"
    private val dirtyConsumer = "package pkg;\npublic class Consumer { String result = Runner.pending(); }\n"
    private val navigationRunner = """
        package pkg;
        public class Runner {
            public static String pending() { return "dirty"; }
        }
    """.trimIndent() + "\n"
    private val navigationConsumer = """
        package pkg;
        public class Consumer {
            public String use() { return Runner.pending(); }
        }
    """.trimIndent() + "\n"
    private lateinit var navigationFixtures: Map<String, Pair<JsonObject, JsonObject>>
    private lateinit var firstDefinition: JsonObject
    private val definitionCompilerInputs = mutableSetOf<String>()
    private lateinit var cancelledDefinitionRequest: JsonObject
    private lateinit var expectedCancellationCode: String
    private data class GuardObservation(
        val kind: String, val legacy: JsonObject, val matching: JsonObject, val documentOnly: JsonObject, val overlayOnly: JsonObject,
        val staleVersion: JsonObject, val staleDigest: JsonObject, val staleOverlay: JsonObject,
        val replay: JsonObject, val incomplete: Throwable?, val invalidHash: Throwable?,
    )
    private val guardObservations = mutableListOf<GuardObservation>()
    private var guardSequence = 0
    private lateinit var completionContent: String
    private var completionPrefixStart = 0
    private var completionPrefixEnd = 0
    private var completionDigest = ""
    private val completionSamplesNanos = mutableListOf<Long>()
    @Given("saved Java sources and an explicit SDK context with two unsaved editor documents")
    fun fixture() = createFixture(includeTest = false)

    @Given("a saved Java TEST source and an explicit SDK context")
    fun testFixture() = createFixture(includeTest = true)

    @Given("saved Java sources with a generated source and an explicit SDK context")
    fun generatedFixture() {
        createFixture(includeTest = false, includeGenerated = true)
        val context = session!!.dispatch("project.context", buildJsonObject {
            put("expectedSnapshotHash", hash); put("sdkHome", System.getProperty("java.home"))
        }).jsonObject
        val sourceSets = context.getValue("modules").jsonArray.flatMap { it.jsonObject.getValue("sourceSets").jsonArray }
        assertTrue(sourceSets.any { set -> set.jsonObject.getValue("generatedSourceRoots").jsonArray.any {
            it.jsonPrimitive.content == "target/generated-sources/annotations"
        } }, context.toString())
    }

    private fun createFixture(includeTest: Boolean, includeGenerated: Boolean = false) {
        root = Files.createTempDirectory("rk-java-editor-overlay-")
        write("pom.xml", "<project><modelVersion>4.0.0</modelVersion><groupId>pkg</groupId><artifactId>app</artifactId><version>1</version><properties><maven.compiler.release>8</maven.compiler.release></properties></project>")
        write(runnerPath, "package pkg;\npublic class Runner { public static int existing() { return 1; } }\n")
        write(consumerPath, "package pkg;\npublic class Consumer { int result = Runner.existing(); }\n")
        write(childPath, "package pkg;\npublic class Child extends Runner {}\n")
        if (includeTest) write(testPath, "package pkg;\nclass TestConsumer {}\n")
        if (includeGenerated) write("target/generated-sources/annotations/generated/GeneratedGreeting.java",
            "package generated; public final class GeneratedGreeting {}\n")
        baseline = contents();session = DaemonSession();hash = session!!.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject.getValue("snapshotHash").jsonPrimitive.content
        val sdkHome = System.getProperty("java.home")
        val c = session!!.dispatch("project.context", buildJsonObject { put("expectedSnapshotHash", hash);put("sdkHome", sdkHome) }).jsonObject
        assertEquals("available", c.getValue("status").jsonPrimitive.content);authority = buildJsonObject { put("sdkHome", sdkHome);put("expectedContextHash", c.getValue("contextHash")) }
    }

    @When("Java TEST signature help queries complete and open calls with and without opt in")
    fun queryTestSignatures() {
        testSignatureResponses.clear()
        for ((arguments, version) in listOf("7, \"x\"" to 41, "7, " to 42)) {
            val line = "class TestConsumer { static int score(int count, String text) { return count; } int value = /* 😀 */ score($arguments); }"
            val content = "package pkg;\r\n$line\r\n"
            val position = line.indexOf(',', line.indexOf("score(7,")) + 1
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(content.toByteArray()).joinToString("") { "%02x".format(it) }
            for (optIn in listOf(false, true)) testSignatureResponses += session!!.dispatch("intelligence.query", buildJsonObject {
                put("requestId", "test-signature"); put("kind", "signatureHelp"); put("languageId", "java"); put("path", testPath)
                put("expectedSnapshotHash", hash); put("javaContext", authority)
                put("position", buildJsonObject { put("line", 1); put("character", position) })
                put("expectedDocumentVersion", version); put("expectedDocumentSha256", digest)
                if (optIn) put("javaOpenCallSignatureHelp", true)
                put("sourceAuthority", buildJsonObject { put("kind", "immutable-editor-overlay"); put("documents", buildJsonArray {
                    add(buildJsonObject { put("path", testPath); put("version", version); put("content", content) })
                }) })
            }).jsonObject
        }
    }

    @Then("complete TEST signatures agree and open TEST calls remain refused")
    fun verifyTestSignatures() {
        val (legacyComplete, optedComplete, legacyOpen, optedOpen) = testSignatureResponses
        assertEquals("ready", legacyComplete.getValue("status").jsonPrimitive.content, legacyComplete.toString())
        assertEquals(legacyComplete, optedComplete)
        assertFalse("openCallResolution" in optedComplete)
        assertEquals(1, optedComplete.getValue("activeParameter").jsonPrimitive.int)
        assertEquals("int score(int count, String text)", optedComplete.getValue("signatures").jsonArray.single().jsonObject.getValue("label").jsonPrimitive.content)
        for (result in listOf(legacyOpen, optedOpen)) {
            assertEquals("refused", result.getValue("status").jsonPrimitive.content)
            assertEquals("java.signatureHelp.bindingUnavailable", result.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
            assertFalse("signatures" in result)
        }
    }
    @When("Java {string} reads the immutable overlay after {string}")
    fun read(kind: String, event: String) {
        queryKind = kind
        if (kind == "completion" && event == "member prefix") {
            completionSamplesNanos.clear()
            repeat(5) {
                val started = System.nanoTime()
                val current = completionQuery()
                completionSamplesNanos += System.nanoTime() - started
                if (it == 0) response = current else assertEquals(response, current, "completion replay must be deterministic")
            }
            return
        }
        if (event != "current") query("hover", 30, dirtyRunner)
        response = query(kind, if (event == "older version") 29 else 30, dirtyRunner + if (event == "same version changed") "// changed without new version\n" else "")
    }

    @Then("Java completion returns the uniquely bound dirty static member with an exact UTF-16 replacement range")
    fun completionOutcome() {
        assertEquals("ready", response.getValue("status").jsonPrimitive.content, response.toString())
        assertEquals("completion", response.getValue("kind").jsonPrimitive.content)
        assertEquals("compiler", response.getValue("evidence").jsonPrimitive.content)
        assertEquals("java-jdt-bindings-v1", response.getValue("providerId").jsonPrimitive.content)
        assertTrue(response.getValue("incomplete").jsonPrimitive.boolean)
        val item = response.getValue("items").jsonArray.single().jsonObject
        assertEquals("pending", item.getValue("label").jsonPrimitive.content)
        assertEquals("method", item.getValue("symbolKind").jsonPrimitive.content)
        assertEquals("String pending()", item.getValue("detail").jsonPrimitive.content)
        assertEquals("pending", item.getValue("insertText").jsonPrimitive.content)
        val range = item.getValue("replacementRange").jsonObject
        val start = range.getValue("start").jsonObject
        val end = range.getValue("end").jsonObject
        assertEquals(1, start.getValue("line").jsonPrimitive.int)
        assertEquals(completionPrefixStart, start.getValue("character").jsonPrimitive.int)
        assertEquals(1, end.getValue("line").jsonPrimitive.int)
        assertEquals(completionPrefixEnd, end.getValue("character").jsonPrimitive.int)
        assertEquals(completionPrefixEnd - completionPrefixStart, 3)
        assertTrue(response.getValue("provenanceHash").jsonPrimitive.content.matches(Regex("[0-9a-f]{64}")))
        val source = response.getValue("sourceAuthority").jsonObject
        assertEquals(hash, source.getValue("baseSnapshotHash").jsonPrimitive.content)
        val documents = source.getValue("documents").jsonArray.map { it.jsonObject }
        val selected = documents.single { it.getValue("path").jsonPrimitive.content == consumerPath }
        assertEquals(42, selected.getValue("version").jsonPrimitive.int)
        assertEquals(completionDigest, selected.getValue("contentSha256").jsonPrimitive.content)
        assertEquals(setOf(runnerPath, consumerPath), documents.map { it.getValue("path").jsonPrimitive.content }.toSet())
        val queryMethod = session!!.dispatch("server.capabilities", buildJsonObject { }).jsonObject
            .getValue("methods").jsonArray.map { it.jsonObject }.single {
                it.getValue("name").jsonPrimitive.content == "intelligence.query"
            }
        assertEquals(true, queryMethod.getValue("features").jsonObject
        .getValue("javaImmutableEditorOverlayPublicStaticSourceMemberCompletion").jsonPrimitive.boolean)
        writeCompletionLatencyReport(response)
    }

    private fun writeCompletionLatencyReport(response: JsonObject) {
        val report = java.nio.file.Path.of(System.getProperty("user.dir"))
            .resolve("build/reports/qualification/java-member-completion-r001-latency.json")
        Files.createDirectories(report.parent)
        Files.writeString(report, buildJsonObject {
            put("scenario", "REQ-JAVA-EDITOR-OVERLAY-001#compiler-bound-java-static-member-completion-uses-dirty-peer-and-utf-16-range")
            put("jdk", System.getProperty("java.version"))
            put("os", System.getProperty("os.name"))
            put("fixture", "two Java MAIN sources, Maven release 8, one dirty peer, one direct public static member")
            put("sampleCount", completionSamplesNanos.size)
            put("latencyMillis", buildJsonArray {
                completionSamplesNanos.forEach { add(JsonPrimitive(it / 1_000_000.0)) }
            })
            put("response", response)
        }.toString())
    }

    private fun completionQuery(): JsonObject {
        val line = "public class Consumer { String result = /* 😀 */ Runner.pen; }"
        completionContent = "package pkg;\r\n$line\r\n"
        completionPrefixStart = line.indexOf("Runner.pen") + "Runner.".length
        completionPrefixEnd = completionPrefixStart + "pen".length
        completionDigest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(completionContent.toByteArray()).joinToString("") { "%02x".format(it) }
        return session!!.dispatch("intelligence.query", buildJsonObject {
            put("requestId", "java-completion")
            put("kind", "completion"); put("languageId", "java")
            put("path", consumerPath); put("expectedSnapshotHash", hash); put("javaContext", authority)
            put("expectedDocumentVersion", 42); put("expectedDocumentSha256", completionDigest)
            put("position", buildJsonObject { put("line", 1); put("character", completionPrefixEnd) })
            put("sourceAuthority", buildJsonObject {
                put("kind", "immutable-editor-overlay")
                put("documents", buildJsonArray {
                    add(buildJsonObject { put("path", runnerPath); put("version", 42); put("content", dirtyRunner.replace("\n", "\r\n")) })
                    add(buildJsonObject { put("path", consumerPath); put("version", 42); put("content", completionContent) })
                })
            })
        }).jsonObject
    }

    @When("ordinary Java {string} queries use optional editor authority guards")
    fun queryWithAuthorityGuards(queries: String) {
        guardObservations.clear()
        val reference = query("references", 30, dirtyRunner)
        val captured = reference.getValue("sourceAuthority").jsonObject
        val overlayHash = captured.getValue("overlayHash").jsonPrimitive.content
        val digest = captured.getValue("documents").jsonArray.map { it.jsonObject }
            .single { it.getValue("path").jsonPrimitive.content == consumerPath }.getValue("contentSha256").jsonPrimitive.content
        for (kind in queries.split(',')) {
            val legacy = guardQuery(kind)
            val exact = buildJsonObject { put("expectedDocumentVersion", 30); put("expectedDocumentSha256", digest); put("expectedOverlayHash", overlayHash) }
            val version = buildJsonObject { put("expectedDocumentVersion", 29); put("expectedDocumentSha256", digest) }
            val staleDigest = buildJsonObject { put("expectedDocumentVersion", 30); put("expectedDocumentSha256", "0".repeat(64)) }
            val staleOverlay = buildJsonObject { put("expectedOverlayHash", overlayHash) }
            val documentOnly = buildJsonObject { put("expectedDocumentVersion", 30); put("expectedDocumentSha256", digest) }
            guardObservations += GuardObservation(kind, legacy, guardQuery(kind, exact), guardQuery(kind, documentOnly), guardQuery(kind, staleOverlay),
                guardQuery(kind, version), guardQuery(kind, staleDigest), guardQuery(kind, staleOverlay, peerChanged = true),
                guardQuery(kind), runCatching { guardQuery(kind, buildJsonObject { put("expectedDocumentVersion", 30) }) }.exceptionOrNull(),
                runCatching { guardQuery(kind, buildJsonObject { put("expectedOverlayHash", "bad") }) }.exceptionOrNull())
        }
    }

    @Then("matching authority preserves legacy behavior and stale guards refuse without advancing history")
    fun verifyAuthorityGuards() {
        val methods = session!!.dispatch("server.capabilities", buildJsonObject {}).jsonObject.getValue("methods").jsonArray
        val features = methods.map { it.jsonObject }.single { it.getValue("name").jsonPrimitive.content == "intelligence.query" }.getValue("features").jsonObject
        for (item in guardObservations) {
            assertEquals(JsonObject(item.legacy - setOf("requestId", "cache")), JsonObject(item.matching - setOf("requestId", "cache")), item.kind)
            assertEquals(JsonObject(item.legacy - setOf("requestId", "cache")), JsonObject(item.documentOnly - setOf("requestId", "cache")), item.kind)
            assertEquals(JsonObject(item.legacy - setOf("requestId", "cache")), JsonObject(item.overlayOnly - setOf("requestId", "cache")), item.kind)
            assertEquals(item.legacy.getValue("status"), item.matching.getValue("status"), item.kind)
            assertEquals(item.legacy["sourceAuthority"], item.matching["sourceAuthority"], item.kind)
            assertEquals(item.legacy["error"], item.matching["error"], item.kind)
            for ((response, code) in listOf(item.staleVersion to "java.overlay.documentStale", item.staleDigest to "java.overlay.documentStale", item.staleOverlay to "java.overlay.hashStale")) {
                assertEquals("refused", response.getValue("status").jsonPrimitive.content, item.kind)
                assertEquals(code, response.getValue("error").jsonObject.getValue("code").jsonPrimitive.content, item.kind)
            }
            assertEquals(JsonObject(item.legacy - setOf("requestId", "cache")), JsonObject(item.replay - setOf("requestId", "cache")), item.kind)
            assertEquals(item.legacy.getValue("status"), item.replay.getValue("status"), item.kind)
            assertEquals(item.legacy["sourceAuthority"], item.replay["sourceAuthority"], item.kind)
            assertEquals(-32602, assertIs<org.refactorkit.core.JsonRpcException>(item.incomplete).code)
            assertEquals(-32602, assertIs<org.refactorkit.core.JsonRpcException>(item.invalidHash).code)
        }
        assertEquals(JsonPrimitive(true), features["javaImmutableEditorOverlayExpectedAuthority"])
    }

    private fun guardQuery(kind: String, extras: JsonObject = buildJsonObject {}, peerChanged: Boolean = false): JsonObject {
        val request = buildJsonObject {
            put("requestId", "guard-${guardSequence++}"); put("kind", kind); put("languageId", "java")
            put("expectedSnapshotHash", hash); put("javaContext", authority); put("path", consumerPath)
            put("position", buildJsonObject { put("line", 1); put("character", dirtyConsumer.lines()[1].indexOf("pending") + 1) })
            if (kind == "typeHierarchy") put("direction", "both")
            if (kind == "callHierarchy") put("direction", "incoming")
            put("sourceAuthority", buildJsonObject { put("kind", "immutable-editor-overlay"); put("documents", buildJsonArray {
                add(buildJsonObject { put("path", runnerPath); put("version", if (peerChanged) 31 else 30); put("content", dirtyRunner + if (peerChanged) "// changed peer\n" else "") })
                add(buildJsonObject { put("path", consumerPath); put("version", 30); put("content", dirtyConsumer) })
            }) })
        }
        return session!!.dispatch("intelligence.query", JsonObject(request + extras)).jsonObject
    }
    @Then("the Java overlay query reports {string} with exact document authority")
    fun outcome(expected: String) {
        if (expected != "ready") { assertEquals("refused", response.getValue("status").jsonPrimitive.content);assertEquals(expected, response.getValue("error").jsonObject.getValue("code").jsonPrimitive.content);return }
        assertEquals(expected, response.getValue("status").jsonPrimitive.content, response.toString())
        assertEquals(hash, response.getValue("snapshotHash").jsonPrimitive.content);assertEquals(authority.getValue("expectedContextHash"), response.getValue("contextHash"));assertNotEquals(hash, response.getValue("providerSnapshotHash").jsonPrimitive.content)
        val source = response.getValue("sourceAuthority").jsonObject;assertEquals("immutable-editor-overlay", source.getValue("kind").jsonPrimitive.content);assertEquals(hash, source.getValue("baseSnapshotHash").jsonPrimitive.content)
        assertEquals(2, source.getValue("documents").jsonArray.size);source.getValue("documents").jsonArray.forEach { assertEquals(30, it.jsonObject.getValue("version").jsonPrimitive.int) }
        when (queryKind) {
            "hover" -> assertTrue(response.getValue("contents").jsonArray.any { it.jsonObject.getValue("value").jsonPrimitive.content.contains("pending") }, response.toString())
            "definition" -> assertEquals(runnerPath, response.getValue("locations").jsonArray.single().jsonObject.getValue("path").jsonPrimitive.content)
            "references" -> assertTrue(response.getValue("references").jsonArray.any { it.jsonObject.getValue("path").jsonPrimitive.content == consumerPath })
            "documentSymbols" -> {
                assertTrue(response.getValue("items").jsonArray.any { it.toString().contains("pending") }, response.toString())
                val workspace = query("workspaceSymbols", 30, dirtyRunner);assertEquals("ready", workspace.getValue("status").jsonPrimitive.content);assertTrue(workspace.getValue("items").jsonArray.any { it.toString().contains("pending") })
            }
        }
        val replay = query(queryKind, 30, dirtyRunner);assertEquals(response.getValue("sourceAuthority"), replay.getValue("sourceAuthority"));assertEquals(response["provenanceHash"], replay["provenanceHash"])
    }
    @When("Java signature help reads the {string} in the immutable overlay")
    fun readSignature(call: String) {
        signatureCall = call
        response = signatureQuery(call, 41)
    }

    private fun signatureQuery(call: String, version: Long): JsonObject {
        val uniqueCalls = setOf("unique open", "unique open legacy", "invalid open", "unique unclosed", "unique complete", "broken peer", "legacy broken caller")
        val competingOverloads = call in setOf("ambiguous open", "string complete", "integer complete", "overloaded open")
        val runner = (if (call == "broken peer") """
            package pkg;
            public class Runner {
                public static int score(int count, String text) { return count; }
                /* public static int score(int count, Integer value) { return count; }
        """ else if (call in uniqueCalls) """
            package pkg;
            public class Runner {
                public static int score(int count, String text) { return count; }
            }
        """ else if (competingOverloads) """
            package pkg;
            public class Runner {
                public static int score(int count, String text) { return count; }
                public static int score(int count, Integer value) { return count; }
            }
        """ else """
            package pkg;
            public class Runner {
                public static int score(int count, String text) { return count; }
                public static int score(String text, int count) { return count; }
                public static int score(String text, Integer count) { return count; }
                public static int score(Integer count, String text) { return count; }
            }
        """).trimIndent().replace("\n", "\r\n")
        val arguments = when (call) {
            "first", "second", "stale" -> """7, /* comma , */ "x" """
            "overload" -> """"x", 7"""
            "incomplete" -> "7, "
            "ambiguous open" -> "7, "
            "unique open", "unique open legacy", "overloaded open", "unique unclosed", "broken peer", "legacy broken caller" -> "7, "
            "invalid open" -> "\"wrong\", "
            "unique complete" -> "7, \"x\""
            "string complete" -> "7, \"x\""
            "integer complete" -> "7, Integer.valueOf(2)"
            "ambiguous" -> "null, null"
            else -> error(call)
        }
        val line = when (call) {
            "unique unclosed" -> "public class Consumer { int result = /* 😀 */ Runner.score($arguments"
            "legacy broken caller" -> "public class Consumer { int result = /* 😀 */ Runner.score($arguments); /*"
            else -> "public class Consumer { int result = /* 😀 */ Runner.score($arguments); }"
        }
        val consumer = "package pkg;\r\n$line\r\n"
        val column = if (call in setOf("first", "stale")) line.indexOf("score(") + "score(".length
            else line.indexOf(',', line.indexOf("score(")) + 1
        if (call == "stale") query("hover", 42, dirtyRunner)
        return session!!.dispatch("intelligence.query", buildJsonObject {
            put("requestId", "java-signature")
            put("kind", "signatureHelp")
            if (call in uniqueCalls - setOf("unique open legacy", "legacy broken caller") || call == "overloaded open") put("javaOpenCallSignatureHelp", true)
            put("languageId", "java")
            put("path", consumerPath)
            put("expectedSnapshotHash", hash)
            put("javaContext", authority)
            put("position", buildJsonObject { put("line", 1); put("character", column) })
            put("sourceAuthority", buildJsonObject {
                put("kind", "immutable-editor-overlay")
                put("documents", buildJsonArray {
                    mapOf(runnerPath to runner, consumerPath to consumer).forEach { (path, content) ->
                        add(buildJsonObject { put("path", path); put("version", version); put("content", content) })
                    }
                })
            })
        }).jsonObject
    }

    @Then("Java signature help reports {string} for argument {string}")
    fun signatureOutcome(expected: String, active: String) {
        if (active == "none") {
            assertEquals("refused", response.getValue("status").jsonPrimitive.content)
            assertEquals(expected, response.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
            assertTrue("signatures" !in response)
            return
        }
        assertEquals("ready", response.getValue("status").jsonPrimitive.content, response.toString())
        assertEquals(hash, response.getValue("snapshotHash").jsonPrimitive.content)
        assertEquals(authority.getValue("expectedContextHash"), response.getValue("contextHash"))
        assertEquals("compiler", response.getValue("evidence").jsonPrimitive.content)
        if (signatureCall == "unique open") assertEquals("unique-synthetic-completion", response.getValue("openCallResolution").jsonPrimitive.content)
        assertEquals(0, response.getValue("activeSignature").jsonPrimitive.int)
        assertEquals(active.toInt(), response.getValue("activeParameter").jsonPrimitive.int)
        val signature = response.getValue("signatures").jsonArray.single().jsonObject
        val label = signature.getValue("label").jsonPrimitive.content
        assertEquals(expected, label)
        val spans = signature.getValue("parameters").jsonArray.map { it.jsonObject }
        assertEquals(expected.substringAfter('(').substringBefore(')').split(", "),
            spans.map { label.substring(it.getValue("labelStart").jsonPrimitive.int, it.getValue("labelEnd").jsonPrimitive.int) })
        val documents = response.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray
        assertEquals(setOf(runnerPath, consumerPath), documents.map { it.jsonObject.getValue("path").jsonPrimitive.content }.toSet())
        assertTrue(documents.all { it.jsonObject.getValue("version").jsonPrimitive.int == 41 })
        assertFalse(Files.exists(root.resolve("target")))
    }

    @When("Java signature help repeats a proven call after {string}")
    fun repeatSignature(change: String) {
        firstSignature = signatureQuery("second", 41)
        assertEquals("ready", firstSignature.getValue("status").jsonPrimitive.content, firstSignature.toString())
        response = when (change) {
            "no change" -> signatureQuery("second", 41)
            "a newer draft" -> signatureQuery("overload", 42)
            "a changed saved source" -> {
                val path = root.resolve(childPath)
                val timestamp = Files.getLastModifiedTime(path)
                val original = baseline.getValue(childPath)
                write(childPath, original.replace("class Child", "class Other"))
                Files.setLastModifiedTime(path, timestamp)
                try {
                    signatureQuery("second", 41)
                } finally {
                    write(childPath, original)
                    Files.setLastModifiedTime(path, timestamp)
                }
            }
            else -> error(change)
        }
    }

    @Then("the repeated Java signature query reports {string} with revalidated authority")
    fun repeatedSignatureOutcome(outcome: String) {
        when (outcome) {
            "same signature" -> assertEquals(firstSignature, response)
            "different overload" -> {
                assertEquals("ready", response.getValue("status").jsonPrimitive.content, response.toString())
                assertEquals(firstSignature["contextHash"], response["contextHash"])
                assertEquals(firstSignature["snapshotHash"], response["snapshotHash"])
                assertNotEquals(firstSignature["providerSnapshotHash"], response["providerSnapshotHash"])
                val signature = response.getValue("signatures").jsonArray.single().jsonObject
                assertEquals("int score(String text, int count)", signature.getValue("label").jsonPrimitive.content)
                val documents = response.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray
                assertTrue(documents.all { it.jsonObject.getValue("version").jsonPrimitive.int == 42 })
            }
            else -> signatureOutcome(outcome, "none")
        }
    }

    @When("I query Java types and calls through the immutable editor overlay")
    fun queryNavigationThroughOverlay() {
        navigationFixtures = linkedMapOf(
            "typeDefinition" to navigationQuery(
                "typeDefinition", consumerPath, 2, navigationConsumer.lines()[2].indexOf("Runner") + 1,
            ),
            "typeHierarchy" to navigationQuery(
                "typeHierarchy", runnerPath, 1, navigationRunner.lines()[1].indexOf("Runner") + 1, "both",
            ),
            "callHierarchyIncoming" to navigationQuery(
                "callHierarchy", runnerPath, 2, navigationRunner.lines()[2].indexOf("pending") + 1, "incoming",
            ),
            "callHierarchyOutgoing" to navigationQuery(
                "callHierarchy", consumerPath, 2, navigationConsumer.lines()[2].indexOf("use") + 1, "outgoing",
            ),
        )
    }
    @Then("all three navigation queries resolve dirty source relationships with overlay provenance")
    fun verifyNavigationOverlay() {
        val responses = navigationFixtures.mapValues { it.value.second }
        responses.values.forEach { value ->
            assertEquals("ready", value.getValue("status").jsonPrimitive.content, value.toString())
            assertEquals(hash, value.getValue("snapshotHash").jsonPrimitive.content)
            assertEquals(authority.getValue("expectedContextHash"), value.getValue("contextHash"))
            assertNotEquals(hash, value.getValue("providerSnapshotHash").jsonPrimitive.content)
            assertEquals("java-jdt-bindings-v1", value.getValue("providerId").jsonPrimitive.content)
            assertEquals("compiler", value.getValue("evidence").jsonPrimitive.content)
            assertTrue(value.getValue("provenanceHash").jsonPrimitive.content.matches(Regex("[0-9a-f]{64}")))
            val source = value.getValue("sourceAuthority").jsonObject
            assertEquals("immutable-editor-overlay", source.getValue("kind").jsonPrimitive.content)
            assertEquals(hash, source.getValue("baseSnapshotHash").jsonPrimitive.content)
            assertEquals(2, source.getValue("documents").jsonArray.size)
            source.getValue("documents").jsonArray.forEach { assertEquals(41, it.jsonObject.getValue("version").jsonPrimitive.int) }
        }
        val definition = responses.getValue("typeDefinition")
        assertEquals("pkg.Runner", definition.getValue("target").jsonObject.getValue("id").jsonPrimitive.content)
        val hierarchy = responses.getValue("typeHierarchy")
        assertEquals("workspace-source", hierarchy.getValue("scope").jsonPrimitive.content)
        assertTrue(hierarchy.getValue("items").jsonArray.any {
            it.jsonObject.getValue("relation").jsonPrimitive.content == "subtype" &&
                it.jsonObject.getValue("symbol").jsonObject.getValue("id").jsonPrimitive.content == "pkg.Child"
        })
        val incoming = responses.getValue("callHierarchyIncoming")
        assertEquals("workspace-direct-invocations", incoming.getValue("scope").jsonPrimitive.content)
        assertEquals("partial", incoming.getValue("completeness").jsonPrimitive.content)
        assertTrue(incoming.getValue("items").jsonArray.any {
            it.jsonObject.getValue("method").jsonObject.getValue("id").jsonPrimitive.content == "pkg.Consumer#use()" &&
                it.jsonObject.getValue("callSites").jsonArray.isNotEmpty()
        })
        val outgoing = responses.getValue("callHierarchyOutgoing")
        assertTrue(outgoing.getValue("items").jsonArray.any {
            it.jsonObject.getValue("method").jsonObject.getValue("id").jsonPrimitive.content == "pkg.Runner#pending()" &&
                it.jsonObject.getValue("callSites").jsonArray.isNotEmpty()
        })
        val capabilities = session!!.dispatch("server.capabilities", buildJsonObject { }).jsonObject
        val queryMethod = capabilities.getValue("methods").jsonArray.map { it.jsonObject }.single {
            it.getValue("name").jsonPrimitive.content == "intelligence.query"
        }
        val featureKeys = queryMethod.getValue("features").jsonObject
        setOf(
            "typeDefinitionAtPosition", "javaSavedSnapshotTypeDefinition", "javaImmutableEditorOverlayTypeDefinition",
            "typeHierarchyAtPosition", "javaSavedSnapshotTypeHierarchy", "javaImmutableEditorOverlayTypeHierarchy",
            "callHierarchyAtPosition", "javaSavedSnapshotCallHierarchy", "javaImmutableEditorOverlayCallHierarchy",
        ).forEach { assertEquals(true, featureKeys.getValue(it).jsonPrimitive.boolean, it) }
        val javaAdapter = capabilities.getValue("languageKernel").jsonObject.getValue("adapters").jsonArray
            .map { it.jsonObject }.single { it.getValue("languageId").jsonPrimitive.content == "java" }
        val operations = javaAdapter.getValue("capabilities").jsonArray.map {
            it.jsonObject.getValue("operation").jsonPrimitive.content
        }.toSet()
        assertTrue(operations.containsAll(setOf("typeDefinition", "typeHierarchy", "callHierarchy")))
        val fixturePath = Path.of(System.getProperty("user.dir")).resolve("build/reports/cucumber/java-semantic-navigation-overlay-fixtures.json")
        Files.createDirectories(fixturePath.parent)
        Files.writeString(fixturePath, buildJsonObject {
            navigationFixtures.forEach { (name, fixture) -> put(name, buildJsonObject {
                put("request", fixture.first); put("response", fixture.second)
            }) }
        }.toString())
    }
    @When("Java overlay {string} repeats after a saved source changes during navigation")
    fun repeatNavigationWithSavedDrift(kind: String) {
        val token = when (kind) {
            "typeDefinition" -> "Runner"
            "callHierarchy" -> "use"
            else -> "Runner"
        }
        val onConsumer = kind == "typeDefinition" || kind == "callHierarchy"
        val path = if (onConsumer) consumerPath else runnerPath
        val draft = if (onConsumer) navigationConsumer else navigationRunner
        val line = if (onConsumer) 2 else 1
        val character = draft.lines()[line].indexOf(token) + 1
        val direction = when (kind) {
            "typeHierarchy" -> "both"
            "callHierarchy" -> "outgoing"
            else -> null
        }
        val initial = navigationQuery(kind, path, line, character, direction).second
        assertEquals("ready", initial.getValue("status").jsonPrimitive.content, initial.toString())
        assertEquals("java-jdt-bindings-v1", initial.getValue("providerId").jsonPrimitive.content)

        var changed = false
        val changeDuringNavigation = SemanticCancellationToken {
            if (!changed && Thread.currentThread().stackTrace.any {
                    it.className == "org.refactorkit.java.JavaLanguageAdapter" && it.methodName == "semanticNavigation"
                }) {
                write(childPath, baseline.getValue(childPath) + "// external change during navigation\n")
                changed = true
            }
            false
        }
        response = navigationQuery(kind, path, line, character, direction, changeDuringNavigation).second
        assertTrue(changed, "The compiler navigation boundary was not reached")
    }

    @Then("Java overlay navigation refuses the changed capture without publishing results or writing files")
    fun navigationRefusesSavedDrift() {
        assertEquals("refused", response.getValue("status").jsonPrimitive.content, response.toString())
        assertEquals("java.context.snapshotStale", response.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
        assertFalse("target" in response || "items" in response || "sourceAuthority" in response)
        val externalEdit = childPath to (baseline.getValue(childPath) + "// external change during navigation\n")
        assertEquals(baseline + externalEdit, contents())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @When("I cancel a Java draft definition during SDK evidence reading for {string}")
    fun cancelDuringSdkEvidence(phase: String) {
        val overlayAnalysis = when (phase) {
            "context acquisition" -> false
            "overlay analysis" -> true
            else -> error("Unknown SDK evidence phase: $phase")
        }
        expectedCancellationCode = if (overlayAnalysis) "intelligence.cancelled" else "java.context.cancelled"
        var digestChecks = 0
        val cancellation = SemanticCancellationToken {
            if (digestChecks >= 8) true else {
                val stack = Thread.currentThread().stackTrace
                val readingEvidence = stack.any {
                    it.className == "org.refactorkit.java.JavaReleasePlatformAuthorityResolver" && it.methodName == "hashFile"
                }
                val checkingOverlayAnalysis = stack.any {
                    it.className == "org.refactorkit.java.JdtJavaAnalysisCache" && it.methodName == "get"
                }
                if (readingEvidence && checkingOverlayAnalysis == overlayAnalysis) digestChecks++
                digestChecks >= 8
            }
        }
        val (request, result) = navigationQuery(
            "definition", consumerPath, 2, navigationConsumer.lines()[2].indexOf("pending") + 1,
            cancellation = cancellation,
        )
        assertEquals(8, digestChecks, "The request must observe cancellation while reading SDK evidence")
        cancelledDefinitionRequest = request
        response = result
    }

    @When("I cancel a Java draft definition during the compiler SDK check {string}")
    fun cancelDuringCompilerSdkCheck(phase: String) {
        val afterAnalysis = when (phase) {
            "before analysis" -> false
            "after analysis" -> true
            else -> error("Unknown compiler SDK check: $phase")
        }
        val analyzerClass = "org.refactorkit.java.JdtJavaSemanticAnalyzer"
        var compilerStarted = false
        var digestChecks = 0
        val cancellation = SemanticCancellationToken {
            if (digestChecks >= 8) true else {
                val stack = Thread.currentThread().stackTrace
                val compilerFrames = stack.filter { it.className == analyzerClass }
                val insideSavedContext = stack.any { it.className == "org.refactorkit.java.JavaEffectiveProjectContextProvider" }
                if (!insideSavedContext && compilerFrames.any { it.methodName == "analyzeInternal" }) compilerStarted = true
                val readingSdkEvidence = stack.any {
                    it.className == "org.refactorkit.java.JavaReleasePlatformAuthorityResolver" && it.methodName == "hashFile"
                }
                if (!insideSavedContext && compilerFrames.isNotEmpty() && readingSdkEvidence &&
                    compilerStarted == afterAnalysis) digestChecks++
                digestChecks >= 8
            }
        }
        val (request, result) = navigationQuery(
            "definition", consumerPath, 2, navigationConsumer.lines()[2].indexOf("pending") + 1,
            cancellation = cancellation,
        )
        assertEquals(8, digestChecks, "The compiler must observe cancellation during the SDK check $phase")
        assertEquals(afterAnalysis, compilerStarted)
        expectedCancellationCode = "intelligence.cancelled"
        cancelledDefinitionRequest = request
        response = result
    }

    @Then("the definition refuses cancellation without a target and the same overlay can be retried")
    fun verifyCancelledDefinition() {
        assertEquals("refused", response.getValue("status").jsonPrimitive.content, response.toString())
        assertEquals(expectedCancellationCode, response.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
        assertFalse("locations" in response || "sourceAuthority" in response)
        val retry = session!!.dispatch("intelligence.query", cancelledDefinitionRequest).jsonObject
        assertEquals("ready", retry.getValue("status").jsonPrimitive.content, retry.toString())
        assertEquals(hash, retry.getValue("snapshotHash").jsonPrimitive.content)
        assertEquals(authority.getValue("expectedContextHash"), retry.getValue("contextHash"))
        val location = retry.getValue("locations").jsonArray.single().jsonObject
        assertEquals(runnerPath, location.getValue("path").jsonPrimitive.content)
        assertEquals(2, location.getValue("range").jsonObject.getValue("start").jsonObject.getValue("line").jsonPrimitive.int)
    }

    @When("I repeat an ordinary Java definition after {string}")
    fun repeatDefinition(change: String) {
        reopenSavedFixture()
        val observeCompiler = observeDefinitionCompiler()
        val (request, first) = navigationQuery(
            "definition", consumerPath, 2, navigationConsumer.lines()[2].indexOf("pending") + 1,
            cancellation = observeCompiler,
        )
        assertEquals("ready", first.getValue("status").jsonPrimitive.content, first.toString())
        assertEquals(setOf("saved", "overlay"), definitionCompilerInputs)
        firstDefinition = first
        definitionCompilerInputs.clear()
        fun repeat(input: JsonObject) = session!!.dispatch("intelligence.query", input, observeCompiler).jsonObject
        response = when (change) {
            "the same closed overlay" -> repeat(request)
            "a newer draft" -> {
                val captured = request.getValue("sourceAuthority").jsonObject
                val documents = captured.getValue("documents").jsonArray.map { value ->
                    val document = value.jsonObject
                    val content = document.getValue("content").jsonPrimitive.content
                    JsonObject(document + mapOf(
                        "version" to JsonPrimitive(42),
                        "content" to JsonPrimitive(if (document.getValue("path").jsonPrimitive.content == runnerPath) {
                            content.replace("public class Runner {\n", "public class Runner {\n\n")
                        } else content),
                    ))
                }
                repeat(JsonObject(request + ("sourceAuthority" to JsonObject(captured + ("documents" to JsonArray(documents))))))
            }
            "a changed saved source" -> withChangedSavedPeer { repeat(request) }
            else -> error("Unknown definition capture change: $change")
        }
    }

    @Then("the repeated definition and the compiler work reflect {string}")
    fun verifyRepeatedDefinition(change: String) {
        when (change) {
            "the same closed overlay" -> {
                assertEquals(firstDefinition, response)
                assertTrue(definitionCompilerInputs.isEmpty(), "Repeated definition compiled: $definitionCompilerInputs")
            }
            "a newer draft" -> {
                assertEquals("ready", response.getValue("status").jsonPrimitive.content, response.toString())
                assertEquals(firstDefinition["contextHash"], response["contextHash"])
                assertEquals(firstDefinition["snapshotHash"], response["snapshotHash"])
                assertNotEquals(firstDefinition["providerSnapshotHash"], response["providerSnapshotHash"])
                val location = response.getValue("locations").jsonArray.single().jsonObject
                assertEquals(runnerPath, location.getValue("path").jsonPrimitive.content)
                assertEquals(3, location.getValue("range").jsonObject.getValue("start").jsonObject.getValue("line").jsonPrimitive.int)
                assertEquals(setOf("overlay"), definitionCompilerInputs)
            }
            "a changed saved source" -> {
                assertEquals("refused", response.getValue("status").jsonPrimitive.content)
                assertEquals("java.context.snapshotStale", response.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
                assertFalse("locations" in response || "sourceAuthority" in response)
                assertTrue(definitionCompilerInputs.isEmpty())
            }
            else -> error("Unknown definition capture change: $change")
        }
    }

    @When("I request the first ordinary Java definition {string}")
    fun firstDefinitionAfterSynchronization(condition: String) {
        fun definition() = navigationQuery(
            "definition", consumerPath, 2, navigationConsumer.lines()[2].indexOf("pending") + 1,
            cancellation = observeDefinitionCompiler(),
        ).second
        response = when (condition) {
            "after project context acquisition" -> definition()
            "after reopening the workspace" -> {
                reopenSavedFixture()
                definition()
            }
            "after changing a saved source" -> withChangedSavedPeer(::definition)
            else -> error("Unknown synchronized context condition: $condition")
        }
    }

    @Then("the first definition applies the saved authority for {string}")
    fun verifyFirstDefinitionAfterSynchronization(condition: String) {
        if (condition == "after changing a saved source") {
            assertEquals("refused", response.getValue("status").jsonPrimitive.content, response.toString())
            assertEquals("java.context.snapshotStale", response.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
            assertFalse("locations" in response || "sourceAuthority" in response)
            assertTrue(definitionCompilerInputs.isEmpty())
        } else {
            assertEquals("ready", response.getValue("status").jsonPrimitive.content, response.toString())
            assertEquals(hash, response.getValue("snapshotHash").jsonPrimitive.content)
            assertEquals(authority.getValue("expectedContextHash"), response.getValue("contextHash"))
            val location = response.getValue("locations").jsonArray.single().jsonObject
            assertEquals(runnerPath, location.getValue("path").jsonPrimitive.content)
            assertEquals(2, location.getValue("range").jsonObject.getValue("start").jsonObject.getValue("line").jsonPrimitive.int)
            val expectedWork = if (condition == "after reopening the workspace") setOf("saved", "overlay") else setOf("overlay")
            assertEquals(expectedWork, definitionCompilerInputs)
        }
    }

    private fun reopenSavedFixture() {
        val reopened = session!!.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
        assertEquals(hash, reopened.getValue("snapshotHash").jsonPrimitive.content)
    }

    private fun observeDefinitionCompiler() = SemanticCancellationToken {
        val stack = Thread.currentThread().stackTrace
        if (stack.any { it.className == "org.refactorkit.java.JdtJavaSemanticAnalyzer" && it.methodName == "analyzeInternal" }) {
            val saved = stack.any { it.className == "org.refactorkit.java.JavaEffectiveProjectContextProvider" }
            definitionCompilerInputs += if (saved) "saved" else "overlay"
        }
        false
    }

    private fun <T> withChangedSavedPeer(request: () -> T): T {
        val original = baseline.getValue(childPath)
        val path = root.resolve(childPath)
        val modified = Files.getLastModifiedTime(path)
        return try {
            write(childPath, original.replace("class Child", "class Other"))
            Files.setLastModifiedTime(path, modified)
            request()
        } finally {
            write(childPath, original)
            Files.setLastModifiedTime(path, modified)
        }
    }

    @Then("Java overlay analysis leaves saved sources and transaction state unchanged") fun unchanged() {
        val refused = assertFailsWith<org.refactorkit.core.JsonRpcException> {
            session!!.dispatch("refactor.preview", buildJsonObject {
                put("operation", "renameClass");put("languageId", "java");put("symbol", "pkg.Runner");put("javaContext", authority);put("expectedSnapshotHash", hash)
                put("sourceAuthority", buildJsonObject { put("kind", "immutable-editor-overlay");put("documents", buildJsonArray { }) })
                put("arguments", buildJsonObject { put("newName", "Worker") })
            })
        }
        assertEquals("java.context.dirtyMutationUnsupported", refused.data?.jsonObject?.get("refusalCode")?.jsonPrimitive?.content)
        assertEquals(baseline, contents());assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }
    private fun query(kind: String, version: Long, runner: String): JsonObject = session!!.dispatch("intelligence.query", buildJsonObject {
        put("requestId", "overlay-$kind-$version");put("kind", kind);put("languageId", "java");put("expectedSnapshotHash", hash);put("javaContext", authority)
        put("path", if (kind == "documentSymbols" || kind == "workspaceSymbols") runnerPath else consumerPath)
        put("position", buildJsonObject { put("line", 1);put("character", dirtyConsumer.lines()[1].indexOf("pending") + 1) })
        put("sourceAuthority", buildJsonObject { put("kind", "immutable-editor-overlay");put("documents", buildJsonArray {
            add(buildJsonObject { put("path", runnerPath);put("version", version);put("content", runner) })
            add(buildJsonObject { put("path", consumerPath);put("version", version);put("content", dirtyConsumer) })
        }) })
    }).jsonObject
    private fun navigationQuery(
        kind: String,
        path: String,
        line: Int,
        character: Int,
        direction: String? = null,
        cancellation: SemanticCancellationToken = SemanticCancellationToken.NONE,
    ): Pair<JsonObject, JsonObject> {
        val request = buildJsonObject {
            put("requestId", "overlay-navigation-$kind-$direction-$line")
            put("kind", kind); put("languageId", "java"); put("expectedSnapshotHash", hash)
            put("javaContext", authority); put("path", path)
            put("position", buildJsonObject { put("line", line); put("character", character) })
            direction?.let { put("direction", it) }
            put("sourceAuthority", buildJsonObject { put("kind", "immutable-editor-overlay"); put("documents", buildJsonArray {
                add(buildJsonObject { put("path", runnerPath); put("version", 41); put("content", navigationRunner) })
                add(buildJsonObject { put("path", consumerPath); put("version", 41); put("content", navigationConsumer) })
            }) })
        }
        return request to session!!.dispatch("intelligence.query", request, cancellation).jsonObject
    }
    private fun write(path: String, text: String) { val file = root.resolve(path);Files.createDirectories(file.parent);Files.writeString(file, text) }
    private fun contents() = Files.walk(root).use { p -> p.filter { Files.isRegularFile(it) && (it.toString().endsWith(".java") || it.fileName.toString() == "pom.xml") }.toList().associate { root.relativize(it).toString() to Files.readString(it) } }
    @After fun close() { session?.close();if (::root.isInitialized) Files.walk(root).use { p -> p.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
}
