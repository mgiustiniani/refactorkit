package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.BuildSourceSet
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.java.JavaGradleContextSession
import org.refactorkit.java.GradleJavaSyncRequest
import org.refactorkit.java.GradleJavaSyncResult
import org.refactorkit.java.JavaProjectScanner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JavaGradleKotlinOwnershipSteps {
    private lateinit var fixture: Path
    private lateinit var root: Path
    private lateinit var main: BuildSourceSet
    private lateinit var expectedInputs: Map<Path, String>
    private lateinit var daemon: DaemonSession
    private lateinit var contextParams: JsonObject

    @Given("an evaluated Gradle compiler fixture is {string}")
    fun setUp(kind: String) {
        fixture = Files.createTempDirectory("rk-gradle-kotlin-ownership-")
        root = Files.createDirectory(fixture.resolve("workspace"))
        val input = Path.of(requireNotNull(System.getenv("REFACTORKIT_IDE_KOTLIN_GRADLE_FIXTURE")))
        val sources = when (kind) {
            "Java Kotlin" -> listOf("settings.gradle", "build.gradle", "src/main/java/fixture/Main.java", "src/main/kotlin/fixture/Greeter.kt")
                .associateWith { Files.readString(input.resolve(it)) }
            "custom Kotlin debug roots" -> mapOf(
                "settings.gradle" to Files.readString(input.resolve("settings.gradle")),
                "build.gradle" to Files.readString(input.resolve("build.gradle")) + """
                    kotlin.sourceSets.named('main') { kotlin.setSrcDirs(['src/main/kotlin', 'app-code/kotlin']) }
                    kotlin.sourceSets.named('test') { kotlin.setSrcDirs(['spec-code/kotlin']) }
                """.trimIndent().let { "\n$it" } + "\n",
                "src/main/java/fixture/Main.java" to Files.readString(input.resolve("src/main/java/fixture/Main.java")),
                "app-code/kotlin/fixture/Greeter.kt" to Files.readString(input.resolve("src/main/kotlin/fixture/Greeter.kt")),
                "spec-code/kotlin/fixture/SampleTest.kt" to "package fixture; fun testFixture() = 42\n",
            )
            "Java only" -> mapOf(
                "settings.gradle" to "rootProject.name = 'java-only'\n",
                "build.gradle" to "plugins { id 'java' }\njava { toolchain { languageVersion = JavaLanguageVersion.of(21) } }\n",
                "src/main/java/fixture/Main.java" to "package fixture; public final class Main {}\n",
            )
            else -> error(kind)
        }
        expectedInputs = sources.mapKeys { (name, _) -> root.resolve(name) }
        expectedInputs.forEach { (path, value) ->
            Files.createDirectories(path.parent)
            Files.writeString(path, value)
        }
    }

    @When("the explicit Gradle model synchronizes the compiler fixture")
    fun synchronize() {
        val sdk = Path.of(requireNotNull(System.getenv("REFACTORKIT_IDE_KOTLIN_GRADLE_JDK")))
        val executable = Path.of(requireNotNull(System.getenv("REFACTORKIT_IDE_KOTLIN_GRADLE_EXECUTABLE")))
        val scanner = JavaProjectScanner()
        val snapshot = scanner.scan(root)
        val result = JavaGradleContextSession().synchronize(
            GradleJavaSyncRequest(snapshot.hash, sdk, executable, allowBuildExecution = true,
                gradleUserHome = Files.createDirectory(fixture.resolve("gradle-home"))),
            { scanner.scan(root) }, SemanticCancellationToken.NONE,
        )
        main = assertIs<GradleJavaSyncResult.Available>(result).model.modules.single().sourceSets.single { it.id == "main" }
    }

    @Then("the Gradle source set reports {string} and keeps its Java source ownership")
    fun verify(outcome: String) {
        assertTrue(Path.of("src/main/java") in main.sourceRoots)
        assertFalse(Path.of("src/main/kotlin") in main.sourceRoots)
        assertTrue(main.languageFacets.any { it.languageId == "java" })
        when (outcome) {
            "owned Kotlin compiler inputs" -> {
                val compiler = assertNotNull(main.languageFacets.singleOrNull { it.languageId == "kotlin" })
                assertEquals("jvm", compiler.platformId)
                assertEquals("21", compiler.targetVersion)
                assertEquals("21", compiler.targetRuntimeVersion)
                assertEquals(":compileKotlin", main.attributes["kotlin.compileTaskPath"])
                assertEquals("mixed-jvm", main.attributes["kotlin.moduleName"])
                assertEquals("build/classes/kotlin/main", main.attributes["kotlin.outputDirectory"])
                val count = assertNotNull(main.attributes["kotlin.sourceRoot.count"]).toInt()
                assertEquals(setOf("src/main/kotlin", "src/main/java"), (0 until count)
                    .map { main.attributes["kotlin.sourceRoot.$it"] }.toSet())
            }
            "Java compiler inputs only" -> {
                assertFalse(main.languageFacets.any { it.languageId == "kotlin" })
                assertFalse(main.attributes.keys.any { it.startsWith("kotlin.") })
            }
            else -> error(outcome)
        }
        expectedInputs.forEach { (path, bytes) -> assertEquals(bytes, Files.readString(path), path.toString()) }
    }

    @When("the daemon explicitly synchronizes the Gradle compiler fixture")
    fun synchronizeDaemon() {
        daemon = DaemonSession()
        val sdk = requireNotNull(System.getenv("REFACTORKIT_IDE_KOTLIN_GRADLE_JDK"))
        val executable = requireNotNull(System.getenv("REFACTORKIT_IDE_KOTLIN_GRADLE_EXECUTABLE"))
        val opened = daemon.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
        val synced = daemon.dispatch("project.sync", buildJsonObject {
            put("buildSystem", "gradle")
            put("expectedSnapshotHash", opened.getValue("snapshotHash"))
            put("sdkHome", sdk)
            put("gradleExecutable", executable)
            put("gradleUserHome", Files.createDirectory(fixture.resolve("gradle-home")).toString())
            put("allowBuildExecution", true)
        }).jsonObject
        assertEquals("synchronized", synced.getValue("status").jsonPrimitive.content, synced.toString())
        contextParams = buildJsonObject {
            put("expectedSnapshotHash", synced.getValue("snapshotHash"))
            put("sdkHome", sdk)
        }
    }

    @Then("the opted-in Gradle context exposes {string} without changing Java source-set ownership")
    fun verifyDebugContext(outcome: String) {
        val methods = daemon.dispatch("server.capabilities", null).jsonObject.getValue("methods").jsonArray.map { it.jsonObject }
        val aggregate = "project.context.aggregate"
        val v7 = "project.context.v7"
        for (method in listOf(aggregate, v7)) {
            val features = methods.single { it.getValue("name").jsonPrimitive.content == method }.getValue("features").jsonObject
            assertEquals("true", features.getValue("gradleKotlinSourceOwnership").jsonPrimitive.content)
        }
        val option = "includeGradleKotlinSourceOwnership"
        val field = "kotlinSourceOwnership"
        val legacy = daemon.dispatch(aggregate, contextParams).jsonObject
        val optedIn = daemon.dispatch(aggregate, buildJsonObject {
            contextParams.forEach { (key, value) -> put(key, value) }
            put(option, true)
        }).jsonObject
        assertEquals("available", legacy.getValue("status").jsonPrimitive.content, legacy.toString())
        assertEquals("available", optedIn.getValue("status").jsonPrimitive.content, optedIn.toString())
        val module = optedIn.getValue("modules").jsonArray.single().jsonObject
        val sourceSets = module.getValue("sourceSets").jsonArray.map { it.jsonObject }.associateBy { it.getValue("id").jsonPrimitive.content }
        val legacySets = legacy.getValue("modules").jsonArray.single().jsonObject.getValue("sourceSets").jsonArray.map { it.jsonObject }
        assertEquals(legacySets, sourceSets.values.map { JsonObject(it - field) })
        assertEquals(legacy.getValue("contextHash"), optedIn.getValue("contextHash"))
        when (outcome) {
            "MAIN and TEST ownership" -> {
                for ((id, expectedRoots) in mapOf(
                    "main" to setOf("src/main/kotlin", "app-code/kotlin"),
                    "test" to setOf("spec-code/kotlin"),
                )) {
                    val row = sourceSets.getValue(id)
                    val proof = row.getValue(field).jsonObject
                    assertEquals("complete", proof.getValue("availability").jsonPrimitive.content)
                    assertEquals("gradle-evaluated-kotlin-source-directory-set", proof.getValue("origin").jsonPrimitive.content)
                    assertEquals("org.jetbrains.kotlin.jvm", proof.getValue("pluginId").jsonPrimitive.content)
                    assertEquals(if (id == "main") ":compileKotlin" else ":compileTestKotlin", proof.getValue("compileTaskPath").jsonPrimitive.content)
                    assertEquals("build/classes/kotlin/$id", proof.getValue("outputDirectory").jsonPrimitive.content)
                    assertEquals(expectedRoots, proof.getValue("sourceRoots").jsonArray.map { it.jsonPrimitive.content }.toSet())
                    val javaRoots = row.getValue("sourceRoots").jsonArray.map { it.jsonPrimitive.content }.toSet()
                    assertTrue("src/$id/java" in javaRoots)
                    assertTrue(javaRoots.intersect(expectedRoots).isEmpty())
                    val selected = daemon.dispatch(v7, buildJsonObject {
                        contextParams.forEach { (key, value) -> put(key, value) }
                        put("providerId", module.getValue("providerId"))
                        put("moduleId", module.getValue("id"))
                        put("sourceSetId", id)
                        put(option, true)
                    }).jsonObject
                    assertEquals("available", selected.getValue("status").jsonPrimitive.content, selected.toString())
                    val selectedSet = selected.getValue("modules").jsonArray.single().jsonObject.getValue("sourceSets").jsonArray
                        .map { it.jsonObject }.single { it.getValue("id").jsonPrimitive.content == id }
                    assertEquals(proof, selectedSet.getValue(field))
                }
            }
            "no Kotlin ownership" -> assertTrue(sourceSets.values.none { field in it })
            else -> error(outcome)
        }
        expectedInputs.forEach { (path, bytes) -> assertEquals(bytes, Files.readString(path), path.toString()) }
        assertFalse(Files.exists(root.resolve("build/classes")))
    }

    @After
    fun close() {
        if (::daemon.isInitialized) daemon.close()
        if (::fixture.isInitialized) fixture.toFile().deleteRecursively()
    }
}
