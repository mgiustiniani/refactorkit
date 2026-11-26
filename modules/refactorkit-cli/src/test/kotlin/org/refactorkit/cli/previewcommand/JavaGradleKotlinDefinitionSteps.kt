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
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaGradleKotlinDefinitionSteps {
    private lateinit var fixture: Path
    private lateinit var root: Path
    private lateinit var gradleHome: Path
    private lateinit var before: Map<String, List<Byte>>
    private lateinit var result: JsonObject
    private lateinit var condition: String
    private lateinit var kotlinSession: JsonObject
    private var javaPath = "src/main/java/fixture/Main.java"
    private var kotlinPath = "src/main/kotlin/fixture/Greeter.kt"
    private var multimodule = false
    private val sdk by lazy { Path.of(requireNotNull(System.getenv("REFACTORKIT_IDE_KOTLIN_GRADLE_JDK"))) }
    private val gradle by lazy { Path.of(requireNotNull(System.getenv("REFACTORKIT_IDE_KOTLIN_GRADLE_EXECUTABLE"))) }

    @Given("the daemon advertises optional Kotlin definition tooling before opening a project")
    fun verifyCapabilityDiscovery() {
        DaemonSession().use { daemon ->
            val methods = daemon.dispatch("server.capabilities", buildJsonObject {}).jsonObject.getValue("methods").jsonArray
            val query = methods.map { it.jsonObject }.single { it.getValue("name").jsonPrimitive.content == "intelligence.query" }
            assertEquals(JsonPrimitive(true), query.getValue("features").jsonObject["kotlinDefinitionToolchain"])
        }
    }

    @Given("the saved Gradle JVM definition fixture is {string}")
    fun prepare(value: String) {
        multimodule = value.startsWith("multimodule ")
        condition = value.removePrefix("multimodule ")
        val fixtureVariable = if (multimodule) "REFACTORKIT_IDE_KOTLIN_GRADLE_MULTIMODULE_FIXTURE"
            else "REFACTORKIT_IDE_KOTLIN_GRADLE_FIXTURE"
        if (multimodule || condition == "independent Kotlin body") {
            val required = listOf("REFACTORKIT_IDE_KOTLIN_GRADLE_JDK", "REFACTORKIT_IDE_KOTLIN_GRADLE_EXECUTABLE",
                fixtureVariable, "REFACTORKIT_IDE_KOTLIN_DEFINITION_COMPILER")
            assumeTrue(required.all { !System.getenv(it).isNullOrBlank() },
                "Set the Kotlin Gradle fixture and toolchain paths to run native qualification")
        }
        fixture = Files.createTempDirectory("rk-gradle-jvm-definition-")
        root = Files.createDirectory(fixture.resolve("workspace"))
        gradleHome = Files.createDirectory(fixture.resolve("gradle-home"))
        val inputs = Path.of(requireNotNull(System.getenv(fixtureVariable)))
        val fixtureFiles = if (multimodule) {
            javaPath = "app/$javaPath"
            kotlinPath = "lib/$kotlinPath"
            listOf("settings.gradle", "app/build.gradle", "lib/build.gradle", "lib/src/main/java/fixture/Helper.java")
        } else listOf("settings.gradle", "build.gradle")
        for (name in fixtureFiles + listOf(javaPath, kotlinPath)) {
            val output = root.resolve(name)
            Files.createDirectories(output.parent)
            Files.copy(inputs.resolve(name), output)
        }
        if (condition == "independent Kotlin body") {
            val kotlin = root.resolve(kotlinPath)
            val body = Files.readString(kotlin)
            val independent = body.replace("Main.fromJava() + \"-kotlin\"", "\"java-kotlin\"")
            assertTrue(body != independent)
            Files.writeString(kotlin, independent)
        }
        val log = fixture.resolve("gradle.log")
        val runTask = if (multimodule) ":app:run" else ":run"
        val build = ProcessBuilder(gradle.toString(), "--offline", "--no-daemon", "--no-watch-fs", "--max-workers=1", "--console=plain", runTask)
            .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).apply {
                environment()["JAVA_HOME"] = sdk.toString()
                environment()["GRADLE_USER_HOME"] = gradleHome.toString()
            }.start()
        try {
            assertTrue(build.waitFor(100, TimeUnit.SECONDS), "Gradle fixture did not finish")
            assertEquals(0, build.exitValue(), Files.readString(log))
            assertTrue(Files.readAllLines(log).contains("java-kotlin"))
        } finally {
            if (build.isAlive) build.destroyForcibly()
        }
        val producer = if (multimodule) root.resolve("lib") else root
        val consumer = if (multimodule) root.resolve("app") else root
        val compiled = producer.resolve("build/classes/kotlin/main/fixture/Greeter.class")
        assertTrue(Files.isRegularFile(compiled))
        if (multimodule) assertTrue(Files.isRegularFile(producer.resolve("build/libs/lib.jar")))
        when (condition) {
            "stale bytecode" -> {
                val kotlin = root.resolve(kotlinPath)
                val old = Files.readString(kotlin)
                val changed = old.replace("-kotlin", "-changed")
                assertTrue(old != changed)
                Files.writeString(kotlin, changed)
            }
            "ambiguous binary" -> {
                JarOutputStream(Files.newOutputStream(consumer.resolve("shadow.jar"))).use { jar ->
                    jar.putNextEntry(JarEntry("fixture/Greeter.class"))
                    Files.copy(compiled, jar)
                    jar.closeEntry()
                }
                Files.writeString(consumer.resolve("build.gradle"), "\ndependencies { implementation files('shadow.jar') }\n",
                    java.nio.file.StandardOpenOption.APPEND)
            }
        }
    }

    @When("the daemon resolves the selected Java token with its bound context")
    fun query() {
        DaemonSession().use { daemon ->
            val sync = synchronize(daemon)
            val context = daemon.dispatch("project.context.aggregate", buildJsonObject {
                put("sdkHome", sdk.toString()); put("expectedSnapshotHash", sync.getValue("snapshotHash"))
            }).jsonObject
            assertEquals("available", context.getValue("status").jsonPrimitive.content, context.toString())
            before = scopedImages()
            val token = when (condition) {
                "Kotlin type" -> "Greeter"
                "Java control" -> "fromJava"
                else -> "message"
            }
            val lines = Files.readAllLines(root.resolve(javaPath))
            val line = lines.indexOfFirst { token in it }
            val character = lines[line].indexOf(token) + 1
            result = daemon.dispatch("intelligence.query", buildJsonObject {
                put("requestId", "gradle-jvm-definition"); put("kind", "definition"); put("languageId", "java")
                put("path", javaPath); put("expectedSnapshotHash", sync.getValue("snapshotHash"))
                put("position", buildJsonObject { put("line", line); put("character", character) })
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("javaContext", buildJsonObject {
                    put("sdkHome", sdk.toString()); put("expectedContextHash", context.getValue("contextHash"))
                    put("contextSchemaVersion", context.getValue("schemaVersion"))
                })
                if (condition != "missing compiler") {
                    val compiler = Path.of(requireNotNull(System.getenv("REFACTORKIT_IDE_KOTLIN_DEFINITION_COMPILER")))
                    put("kotlinDefinitionToolchain", Json.parseToJsonElement(Files.readString(compiler)))
                }
            }).jsonObject
        }
    }

    @Then("the definition returns {string} and preserves the saved workspace and binaries")
    fun verify(expected: String) {
        when (expected) {
            "exact Kotlin method" -> exact(kotlinPath, "message")
            "exact Kotlin object" -> exact(kotlinPath, "Greeter")
            "exact Java method" -> exact(javaPath, "fromJava")
            "compiled Kotlin drift" -> refused("java.definitionKotlinBinaryDrift")
            "Kotlin binary ambiguity" -> refused("java.definitionKotlinBinaryAmbiguous")
            "Kotlin authority required" -> refused("java.definitionKotlinSourceUnqualified")
            else -> error(expected)
        }
        assertEquals(before, scopedImages())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @When("the daemon requests saved Kotlin diagnostics for the synchronized Gradle project")
    fun diagnostics() {
        DaemonSession().use { daemon ->
            synchronize(daemon)
            before = scopedImages()
            val compiler = Path.of(requireNotNull(System.getenv("REFACTORKIT_IDE_KOTLIN_DEFINITION_COMPILER")))
            kotlinSession = daemon.dispatch("kotlin.semantic.start", Json.parseToJsonElement(Files.readString(compiler)).jsonObject).jsonObject
            assertEquals("started", kotlinSession.getValue("status").jsonPrimitive.content)
            result = daemon.dispatch("kotlin.diagnostics", buildJsonObject {
                put("requestId", "gradle-kotlin-diagnostics")
                put("expectedSnapshotHash", kotlinSession.getValue("snapshotHash"))
                put("semanticLease", kotlinSession.getValue("semanticLease"))
            }).jsonObject
        }
    }

    @Then("the Kotlin compiler attests the saved Gradle sources and preserves workspace and binaries")
    fun verifyDiagnostics() {
        assertEquals("ready", result.getValue("status").jsonPrimitive.content, result.toString())
        for (key in listOf("snapshotHash", "semanticLease", "toolchainProjectionHash", "buildProjectionHash")) {
            assertEquals(kotlinSession[key], result[key], key)
        }
        assertTrue(result.getValue("diagnostics").jsonArray.isEmpty(), result.toString())
        assertTrue(result.getValue("process").jsonObject.getValue("executableSha256").jsonPrimitive.content.isNotBlank())
        assertEquals(before, scopedImages())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    private fun synchronize(daemon: DaemonSession): JsonObject {
        val open = daemon.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
        val sync = daemon.dispatch("project.sync", buildJsonObject {
            put("buildSystem", "gradle"); put("allowBuildExecution", true)
            put("expectedSnapshotHash", open.getValue("snapshotHash"))
            put("gradleExecutable", gradle.toString()); put("gradleUserHome", gradleHome.toString())
            put("sdkHome", sdk.toString())
        }).jsonObject
        assertEquals("synchronized", sync.getValue("status").jsonPrimitive.content, sync.toString())
        return sync
    }

    private fun exact(path: String, token: String) {
        assertEquals("ready", result.getValue("status").jsonPrimitive.content, result.toString())
        val location = result.getValue("locations").jsonArray.single().jsonObject
        assertEquals(path, location.getValue("path").jsonPrimitive.content)
        val text = Files.readAllLines(root.resolve(path))
        val line = text.indexOfFirst { token in it }
        val character = text[line].indexOf(token)
        val expectedRange = buildJsonObject {
            put("start", buildJsonObject { put("line", line); put("character", character) })
            put("end", buildJsonObject { put("line", line); put("character", character + token.length) })
        }
        assertEquals(expectedRange, location.getValue("range"))
    }

    private fun refused(code: String) {
        assertEquals("refused", result.getValue("status").jsonPrimitive.content, result.toString())
        assertEquals(code, result.getValue("error").jsonObject.getValue("code").jsonPrimitive.content, result.toString())
        assertFalse("locations" in result)
    }

    private fun scopedImages(): Map<String, List<Byte>> = Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) }.filter { path ->
            val relative = root.relativize(path)
            val modulePath = if (multimodule && relative.nameCount > 1) relative.subpath(1, relative.nameCount)
                else relative
            modulePath.startsWith("src") || modulePath.startsWith("build/classes") ||
                modulePath.startsWith("build/libs") || modulePath.nameCount == 1
        }.toList().associate { path ->
            root.relativize(path).toString() to MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)).toList()
        }
    }

    @After
    fun cleanup() {
        if (::fixture.isInitialized) fixture.toFile().deleteRecursively()
    }
}
