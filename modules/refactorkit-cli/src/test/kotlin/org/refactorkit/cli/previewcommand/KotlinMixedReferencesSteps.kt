package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KotlinMixedReferencesSteps {
    private lateinit var scratch: Path
    private lateinit var workspace: Path
    private lateinit var kotlin: String
    private lateinit var before: Map<Path, List<Byte>>
    private lateinit var full: JsonObject
    private lateinit var limited: JsonObject
    private lateinit var contextHash: JsonPrimitive
    private lateinit var capability: JsonObject
    private var maven = false

    private fun setting(name: String) = requireNotNull(System.getenv("REFACTORKIT_KOTLIN_REFERENCES_$name"))

    @Given("a saved Kotlin reference reactor with {string}")
    fun fixture(layout: String) {
        assumeTrue(listOf("FIXTURES", "MAVEN_REPOSITORY", "GRADLE", "COMPILER")
            .all { !System.getenv("REFACTORKIT_KOTLIN_REFERENCES_$it").isNullOrBlank() },
            "Set the reference fixtures, toolchain and repository paths for this qualification")
        scratch = Files.createTempDirectory("rk-kotlin-reference-")
        workspace = Files.createDirectory(scratch.resolve("workspace"))
        maven = layout == "Maven reactor"
        val system = if (maven) "maven" else "gradle"
        val source = Path.of(setting("FIXTURES")).resolve("$system-reference-reactor/project")
        Files.walk(source).use { paths ->
            paths.filter(::tracked).forEach { file ->
                val target = workspace.resolve(source.relativize(file))
                Files.createDirectories(target.parent)
                Files.copy(file, target)
            }
        }
        kotlin = if (maven) "app/src/main/kotlin/pkg/Greeter.kt" else "lib/src/main/kotlin/fixture/Greeter.kt"
        if (layout == "Gradle stale producer") {
            val file = workspace.resolve(kotlin)
            val original = Files.readString(file)
            val changed = original.replace("-kotlin", "-changed")
            assertTrue(original != changed)
            Files.writeString(file, changed)
        }
        before = images()
    }

    @When("the daemon requests bounded references at the Kotlin declaration")
    fun query() {
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        DaemonSession().use { daemon ->
            fun call(method: String, params: JsonObject) = daemon.dispatch(method, params).jsonObject
            capability = call("server.capabilities", buildJsonObject {}).getValue("methods").jsonArray
                .map { it.jsonObject }.single { it["name"] == JsonPrimitive("intelligence.query") }
            val opened = call("project.open", buildJsonObject {
                put("root", workspace.toString())
                if (maven) put("mavenRepository", setting("MAVEN_REPOSITORY"))
            })
            if (!maven) {
                val sync = call("project.sync", buildJsonObject {
                    put("buildSystem", "gradle"); put("allowBuildExecution", true)
                    put("expectedSnapshotHash", opened.getValue("snapshotHash"))
                    put("gradleExecutable", setting("GRADLE"))
                    put("gradleUserHome", Files.createDirectory(scratch.resolve("gradle-home")).toString())
                    put("sdkHome", compiler.getValue("jdkHome"))
                })
                assertEquals(JsonPrimitive("synchronized"), sync["status"], sync.toString())
            }
            val started = call("kotlin.semantic.start", compiler)
            val context = call("project.context.aggregate", buildJsonObject {
                put("sdkHome", compiler.getValue("jdkHome")); put("expectedSnapshotHash", started.getValue("snapshotHash"))
            })
            assertEquals(JsonPrimitive("available"), context["status"], context.toString())
            contextHash = context.getValue("contextHash").jsonPrimitive
            val common = buildJsonObject {
                put("kind", "references"); put("languageId", "kotlin"); put("path", kotlin)
                put("position", location(kotlin, "fun message").getValue("range").jsonObject.getValue("start"))
                put("expectedSnapshotHash", started.getValue("snapshotHash")); put("semanticLease", started.getValue("semanticLease"))
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("javaContext", buildJsonObject {
                    put("sdkHome", compiler.getValue("jdkHome")); put("expectedContextHash", contextHash)
                    put("contextSchemaVersion", context.getValue("schemaVersion"))
                })
            }
            full = call("intelligence.query", JsonObject(common + buildJsonObject {
                put("requestId", "full"); put("includeDeclaration", false)
            }))
            limited = call("intelligence.query", JsonObject(common + buildJsonObject {
                put("requestId", "limited"); put("includeDeclaration", true); put("limit", 1)
            }))
        }
    }

    @Then("the references report {string} with exact UTF-16 ranges and no source changes")
    fun verify(coverage: String) {
        assertEquals(JsonPrimitive(true), capability.getValue("features").jsonObject["mixedJvmReferences"])
        val expected = buildList {
            add(location(kotlin, "fun localUse"))
            when (coverage.removeSuffix(" with content hashes")) {
                "Gradle Java and Kotlin" -> add(location("app/src/main/java/fixture/Main.java", "Greeter.message"))
                "Maven Java and Kotlin" -> {
                    add(location("app/src/main/java/pkg/Runner.java", "Greeter.message"))
                    add(location("consumer/src/main/java/other/Consumer.java", "Greeter.message"))
                }
                "Kotlin source set only" -> Unit
                else -> error("Unexpected coverage: $coverage")
            }
        }
        fun sorted(locations: List<JsonObject>) = locations.sortedWith(compareBy(
            { it.getValue("path").jsonPrimitive.content },
            { it.getValue("range").jsonObject.getValue("start").jsonObject.getValue("line").jsonPrimitive.content.toInt() },
        ))
        for (result in listOf(full, limited)) {
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(JsonPrimitive("partial"), result["completeness"])
            assertEquals(JsonPrimitive(false), result["complete"])
            assertEquals(contextHash, result["contextHash"])
        }
        assertEquals(sorted(expected), full.getValue("references").jsonArray.map { it.jsonObject })
        assertEquals(JsonPrimitive(expected.size), full["total"])
        assertEquals(JsonPrimitive(expected.size), full["returned"])
        assertEquals(JsonPrimitive(false), full["truncated"])
        assertEquals(sorted(expected + location(kotlin, "fun message")).take(1), limited.getValue("references").jsonArray.map { it.jsonObject })
        assertEquals(JsonPrimitive(expected.size + 1), limited["total"])
        assertEquals(JsonPrimitive(1), limited["returned"])
        assertEquals(JsonPrimitive(true), limited["truncated"])
        if (coverage.endsWith(" with content hashes")) {
            for (response in listOf(full, limited)) {
                val paths = response.getValue("references").jsonArray.map {
                    it.jsonObject.getValue("path").jsonPrimitive.content
                }.toSet()
                val expectedHashes = paths.associateWith { path ->
                    val bytes = before.getValue(Path.of(path))
                    JsonPrimitive(bytes.joinToString("") { "%02x".format(it) })
                }
                assertEquals(JsonObject(expectedHashes), response["referenceContentSha256"])
            }
            assertEquals(JsonPrimitive(true), capability.getValue("features").jsonObject["mixedJvmReferenceContentHashes"])
        }
        assertEquals(before, images())
        assertFalse(Files.exists(workspace.resolve(".refactorkit/transactions")))
    }

    private fun location(path: String, marker: String): JsonObject {
        val lines = Files.readAllLines(workspace.resolve(path))
        val line = lines.indexOfFirst { marker in it }
        require(line >= 0) { "Marker missing in reference fixture" }
        val column = lines[line].indexOf("message")
        require(column >= 0)
        return buildJsonObject {
            put("path", path)
            put("range", buildJsonObject {
                put("start", buildJsonObject { put("line", line); put("character", column) })
                put("end", buildJsonObject { put("line", line); put("character", column + "message".length) })
            })
        }
    }

    private fun tracked(path: Path) = Files.isRegularFile(path) && (
        path.fileName.toString() in setOf("pom.xml", "build.gradle", "settings.gradle") ||
            path.fileName.toString().substringAfterLast('.') in setOf("java", "kt", "class", "jar", "kotlin_module")
        )

    private fun images(): Map<Path, List<Byte>> = Files.walk(workspace).use { paths ->
        paths.filter(::tracked).toList().associate { path ->
            workspace.relativize(path) to MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)).toList()
        }
    }

    @After
    fun cleanup() {
        if (::scratch.isInitialized) scratch.toFile().deleteRecursively()
    }
}
