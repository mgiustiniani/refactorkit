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

class KotlinSavedMixedReadsSteps {
    private lateinit var temp: Path
    private lateinit var root: Path
    private lateinit var kotlinPath: String
    private lateinit var javaPath: String
    private var maven = false
    private lateinit var diagnostics: JsonObject
    private lateinit var definition: JsonObject
    private lateinit var contextHash: JsonPrimitive
    private lateinit var capabilities: JsonObject
    private lateinit var before: Map<Path, List<Byte>>

    private fun setting(name: String) = requireNotNull(System.getenv("REFACTORKIT_MIXED_JVM_$name"))

    @Given("a saved mixed JVM project with {string}")
    fun fixture(layout: String) {
        assumeTrue(listOf("FIXTURES", "MAVEN_REPOSITORY", "GRADLE", "COMPILER")
            .all { !System.getenv("REFACTORKIT_MIXED_JVM_$it").isNullOrBlank() },
            "Set the mixed JVM fixture, repository and compiler paths to run native qualification")
        temp = Files.createTempDirectory("rk-mixed-jvm-read-")
        root = Files.createDirectory(temp.resolve("project"))
        maven = layout.startsWith("Maven ")
        val folder = when (layout) {
            "Gradle mixed module" -> "gradle-single"
            "Gradle mixed multimodule" -> "gradle-multimodule-baseline"
            "Maven mixed reactor", "Maven saved Kotlin error" -> "maven-reactor-baseline"
            else -> error("Unknown mixed JVM layout: $layout")
        }
        val input = Path.of(setting("FIXTURES")).resolve(folder).resolve("project")
        Files.walk(input).use { paths ->
            paths.filter(::fixtureInput).forEach { path ->
                val target = root.resolve(input.relativize(path))
                Files.createDirectories(target.parent)
                Files.copy(path, target)
            }
        }
        kotlinPath = when {
            maven -> "app/src/main/kotlin/pkg/Greeter.kt"
            folder == "gradle-single" -> "src/main/kotlin/fixture/Greeter.kt"
            else -> "lib/src/main/kotlin/fixture/Greeter.kt"
        }
        javaPath = when {
            maven -> "app/src/main/java/pkg/Runner.java"
            folder == "gradle-single" -> "src/main/java/fixture/Main.java"
            else -> "lib/src/main/java/fixture/Helper.java"
        }
        if (layout == "Maven saved Kotlin error") {
            val kotlin = root.resolve(kotlinPath)
            Files.writeString(kotlin, Files.readString(kotlin) + "\nval broken: Int = \"wrong\"\n")
        }
        before = images()
    }

    @When("the daemon reads Kotlin definition and diagnostics with the active lease and Java context")
    fun analyze() {
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        DaemonSession().use { daemon ->
            fun call(method: String, params: JsonObject) = daemon.dispatch(method, params).jsonObject
            capabilities = call("server.capabilities", buildJsonObject {})
            val opened = call("project.open", buildJsonObject {
                put("root", root.toString())
                if (maven) put("mavenRepository", setting("MAVEN_REPOSITORY"))
            })
            if (!maven) {
                val gradleHome = Files.createDirectory(temp.resolve("gradle-home"))
                val sync = call("project.sync", buildJsonObject {
                    put("buildSystem", "gradle"); put("allowBuildExecution", true)
                    put("expectedSnapshotHash", opened.getValue("snapshotHash"))
                    put("gradleExecutable", setting("GRADLE")); put("gradleUserHome", gradleHome.toString())
                    put("sdkHome", compiler.getValue("jdkHome"))
                })
                assertEquals("synchronized", sync["status"]?.jsonPrimitive?.content, sync.toString())
            }
            val kotlin = call("kotlin.semantic.start", compiler)
            assertEquals("started", kotlin["status"]?.jsonPrimitive?.content, kotlin.toString())
            val context = call("project.context.aggregate", buildJsonObject {
                put("sdkHome", compiler.getValue("jdkHome"))
                put("expectedSnapshotHash", kotlin.getValue("snapshotHash"))
            })
            assertEquals("available", context["status"]?.jsonPrimitive?.content, context.toString())
            contextHash = context.getValue("contextHash").jsonPrimitive
            val authority = buildJsonObject {
                put("sdkHome", compiler.getValue("jdkHome")); put("expectedContextHash", contextHash)
                put("contextSchemaVersion", context.getValue("schemaVersion"))
            }
            val common = buildJsonObject {
                put("path", kotlinPath); put("expectedSnapshotHash", kotlin.getValue("snapshotHash"))
                put("semanticLease", kotlin.getValue("semanticLease")); put("javaContext", authority)
            }
            val lines = Files.readAllLines(root.resolve(kotlinPath))
            val line = lines.indexOfFirst { "fromJava" in it }
            val column = lines[line].indexOf("fromJava") + 1
            diagnostics = call("kotlin.diagnostics", JsonObject(common + ("requestId" to JsonPrimitive("mixed-diagnostics"))))
            definition = call("intelligence.query", JsonObject(common + buildJsonObject {
                put("requestId", "mixed-definition"); put("kind", "definition"); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("position", buildJsonObject { put("line", line); put("character", column) })
            }))
        }
    }

    @Then("mixed Kotlin reads report {string} and preserve the workspace sources and binaries")
    fun result(outcome: String) {
        val methods = capabilities.getValue("methods").jsonArray.map { it.jsonObject }
        for (name in listOf("kotlin.diagnostics", "intelligence.query")) {
            val method = methods.single { it["name"]?.jsonPrimitive?.content == name }
            assertEquals(JsonPrimitive(true), method.getValue("features").jsonObject["mixedJvmJavaContext"], name)
        }
        assertEquals("ready", diagnostics["status"]?.jsonPrimitive?.content, diagnostics.toString())
        assertEquals(contextHash, diagnostics["contextHash"])
        assertTrue(diagnostics["ephemeralClasspathHash"]?.jsonPrimitive?.content?.matches(Regex("[a-f0-9]{64}")) == true)
        val records = diagnostics.getValue("diagnostics").jsonArray.map { it.jsonObject }
        if (outcome == "exact Java method") {
            assertFalse(records.any { it["severity"]?.jsonPrimitive?.content == "error" }, diagnostics.toString())
            assertEquals("ready", definition["status"]?.jsonPrimitive?.content, definition.toString())
            assertEquals(contextHash, definition["contextHash"])
            val lines = Files.readAllLines(root.resolve(javaPath))
            val line = lines.indexOfFirst { "fromJava" in it }
            val column = lines[line].indexOf("fromJava")
            val expected = buildJsonObject {
                put("path", javaPath)
                put("range", buildJsonObject {
                    put("start", buildJsonObject { put("line", line); put("character", column) })
                    put("end", buildJsonObject { put("line", line); put("character", column + "fromJava".length) })
                })
            }
            assertEquals(expected, definition.getValue("locations").jsonArray.single())
        } else {
            assertEquals("refused", definition["status"]?.jsonPrimitive?.content, definition.toString())
            assertFalse("locations" in definition)
            assertTrue(records.isNotEmpty(), diagnostics.toString())
            assertTrue(records.all { it["file"]?.jsonPrimitive?.content == kotlinPath &&
                it["message"]?.jsonPrimitive?.content?.contains("Unresolved reference") == false }, diagnostics.toString())
            assertTrue(records.any { it["severity"]?.jsonPrimitive?.content == "error" }, diagnostics.toString())
        }
        assertEquals(before, images())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    private fun fixtureInput(path: Path) = Files.isRegularFile(path) && (
        path.fileName.toString() in setOf("pom.xml", "build.gradle", "settings.gradle") ||
            path.fileName.toString().substringAfterLast('.') in setOf("java", "kt", "class", "jar", "kotlin_module")
        )

    private fun images(): Map<Path, List<Byte>> = Files.walk(root).use { paths ->
        paths.filter(::fixtureInput).toList().associate { path ->
            root.relativize(path) to MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)).toList()
        }
    }

    @After
    fun cleanup() {
        if (::temp.isInitialized) temp.toFile().deleteRecursively()
    }
}
