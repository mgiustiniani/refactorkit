package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GradleCreateModuleSteps {
    private val fixture = GradleCreateModuleFixture()

    @Given("a synchronized {word} Gradle composite workspace with one existing Java module")
    fun synchronize(dsl: String) = fixture.synchronize(dsl)

    @When("the daemon previews and applies Gradle module path {string}")
    fun previewAndApply(path: String) = fixture.previewAndApply(path)

    @Then("the stable Gradle module capability previews the exact {word} settings append and matching build script")
    fun inspect(dsl: String) = fixture.inspect(dsl)

    @Then("managed rollback restores every workspace byte and invalidates the synchronized Gradle model")
    fun verifyRollback() = fixture.verifyRollback()

    @After
    fun close() = fixture.close()
}

private class GradleCreateModuleFixture : AutoCloseable {
    private var sandbox: Path? = null
    private var session: GradleContextRpcSession? = null
    private lateinit var workspace: Path
    private lateinit var sdk: Path
    private lateinit var gradle: Path
    private lateinit var gradleHome: Path
    private lateinit var settings: String
    private lateinit var buildFile: String
    private lateinit var originals: Map<String, String>
    private lateinit var expected: Map<String, String>
    private lateinit var snapshot: String
    private lateinit var authority: JsonObject
    private lateinit var proposal: JsonObject
    private lateinit var applied: JsonObject

    fun synchronize(dsl: String) {
        val kotlinDsl = dsl == "Kotlin"
        val directory = Files.createTempDirectory("rk-gradle-create-module-").also { sandbox = it }
        workspace = Files.createDirectory(directory.resolve("workspace"))
        gradleHome = Files.createDirectory(directory.resolve("gradle-home"))
        sdk = Path.of(System.getenv("REFACTORKIT_JAVA_QUALIFICATION_SDK") ?: System.getProperty("java.home")).toRealPath()
        gradle = Path.of(requireNotNull(System.getenv("REFACTORKIT_GRADLE_EXECUTABLE"))).toRealPath()
        val settingsFileName = if (kotlinDsl) "settings.gradle.kts" else "settings.gradle"
        settings = "included/$settingsFileName"
        val fileName = if (kotlinDsl) "build.gradle.kts" else "build.gradle"
        buildFile = "included/services/catalog/$fileName"
        val javaPlugin = if (kotlinDsl) "plugins { id(\"java\") }\n" else "plugins { id 'java' }\n"
        val existingInclude = if (kotlinDsl) "include(\":app\")\n" else "include ':app'\n"
        val includedBuild = if (kotlinDsl) "includeBuild(\"included\")\n" else "includeBuild 'included'\n"
        originals = mapOf(
            settingsFileName to "rootProject.name = \"module-creation\"\n$includedBuild",
            settings to "rootProject.name = \"included-project\"\n$existingInclude",
            "included/app/$fileName" to javaPlugin,
            "included/app/src/main/java/fixture/App.java" to "package fixture; public final class App {}\n",
            "gradle.properties" to """
                org.gradle.jvmargs=-Xmx384m
                org.gradle.daemon=false
                org.gradle.java.installations.auto-detect=false
                org.gradle.java.installations.auto-download=false
                org.gradle.java.installations.paths=$sdk
            """.trimIndent() + "\n",
        )
        val appendedInclude = if (kotlinDsl) "include(\":services:catalog\")\n" else "include ':services:catalog'\n"
        expected = originals + mapOf(settings to (originals.getValue(settings) + appendedInclude), buildFile to javaPlugin)
        writeInputs(workspace, originals)
        session = newGradleContextRpcSession()
        val opened = rpc("project.open", buildJsonObject { put("root", workspace.toString()) })
        val synchronized = rpc("project.sync", buildJsonObject {
            put("buildSystem", "gradle")
            put("expectedSnapshotHash", opened.getValue("snapshotHash"))
            put("sdkHome", sdk.toString())
            put("gradleExecutable", gradle.toString())
            put("gradleUserHome", gradleHome.toString())
            put("allowBuildExecution", true)
        })
        assertEquals("synchronized", synchronized.string("status"), synchronized.toString())
        snapshot = synchronized.string("snapshotHash")
        val context = rpc("project.context.aggregate", buildJsonObject {
            put("sdkHome", sdk.toString())
            put("expectedSnapshotHash", snapshot)
        })
        assertEquals("available", context.string("status"), context.toString())
        assertEquals("java-project-context-v3", context.string("schemaVersion"))
        val provider = context.getValue("providers").jsonArray.map { it.jsonObject }
            .single { it.string("providerId") == "gradle-effective-v1" }
        assertEquals("available", provider.string("status"))
        assertEquals("offline-resolution", provider.string("networkAccess"))
        authority = buildJsonObject {
            put("sdkHome", sdk.toString())
            put("expectedContextHash", context.getValue("contextHash"))
            put("contextSchemaVersion", context.getValue("schemaVersion"))
        }
        assertEquals(originals, inputs())
    }

    fun previewAndApply(path: String) {
        fun request(includeAuthority: Boolean) = buildJsonObject {
            put("operation", "createGradleModule")
            put("languageId", "java")
            put("expectedSnapshotHash", snapshot)
            if (includeAuthority) put("javaContext", authority)
            put("arguments", buildJsonObject {
                put("buildRoot", "included")
                put("projectPath", path)
            })
        }
        val missing = assertFailsWith<JsonRpcException> { rpc("refactor.preview", request(false)) }
        assertEquals(JsonRpcErrorCodes.PLAN_REFUSED, missing.code)
        assertEquals("java.context.authorityRequired", missing.data?.jsonObject?.string("refusalCode"))
        proposal = rpc("refactor.preview", request(true))
        verifyPreview()
        assertEquals(originals, inputs())
        assertFalse(Files.exists(workspace.resolve(".refactorkit/transactions")))
        assertFalse(Files.exists(workspace.resolve("included/services")))
        applied = rpc("refactor.apply", buildJsonObject {
            put("planId", proposal.getValue("planId"))
            put("expectedSnapshotHash", snapshot)
            put("javaContext", authority)
        })
        assertEquals("applied", applied.string("status"), applied.toString())
    }

    fun inspect(dsl: String) {
        val capability = rpc("server.capabilities", buildJsonObject {}).getValue("methods").jsonArray
            .map { it.jsonObject }.single { it.string("name") == "java.createGradleModule" }
        assertEquals("stable", capability.string("stability"))
        val features = capability.getValue("features").jsonObject
        listOf("preview", "renderedDiff", "apply", "rollback", "canonicalNestedProjectPath", "settingsInferredDsl")
            .forEach { assertTrue(features.getValue(it).jsonPrimitive.boolean, it) }
        assertEquals(if (dsl == "Kotlin") "included/settings.gradle.kts" else "included/settings.gradle", settings)
        assertEquals(expected, inputs())
    }

    private fun verifyPreview() {
        assertEquals("PREVIEW", proposal.string("status"), proposal.toString())
        assertEquals("java.createGradleModule", proposal.string("operation"))
        assertEquals("STRUCTURAL", proposal.string("evidence"))
        assertEquals(setOf(settings, buildFile), proposal.getValue("affectedFiles").jsonArray
            .map { it.jsonPrimitive.content }.toSet())
        val diff = proposal.string("renderedDiff")
        assertTrue(diff.contains(expected.getValue(settings).lineSequence().filter(String::isNotBlank).last()), diff)
        assertTrue(diff.contains(expected.getValue(buildFile).trimEnd()), diff)
    }

    fun verifyRollback() {
        val current = rpc("project.context.aggregate", buildJsonObject {
            put("sdkHome", sdk.toString())
            put("expectedSnapshotHash", applied.getValue("snapshotHash"))
        })
        assertFalse(current["providers"]?.jsonArray.orEmpty().any {
            val provider = it.jsonObject
            provider.string("providerId") == "gradle-effective-v1" && provider.string("status") == "available"
        }, current.toString())
        buildIndependentCopy()
        val rollback = rpc("patch.rollback", buildJsonObject {
            put("transactionId", applied.getValue("transactionId"))
            put("expectedSnapshotHash", applied.getValue("snapshotHash"))
            put("javaContext", authority)
        })
        assertEquals("rolledBack", rollback.string("status"), rollback.toString())
        assertEquals(snapshot, rollback.string("snapshotHash"))
        assertEquals(originals, inputs())
        assertFalse(Files.exists(workspace.resolve("included/services")))
    }

    private fun buildIndependentCopy() {
        val directory = requireNotNull(sandbox)
        val copy = Files.createDirectory(directory.resolve("applied-copy"))
        val log = directory.resolve("gradle-build.log")
        writeInputs(copy, inputs())
        val process = ProcessBuilder(
            gradle.toString(), "--offline", "--no-daemon", "--no-watch-fs", "--max-workers=1", "--console=plain",
            "--gradle-user-home", gradleHome.toString(), "-Dorg.gradle.java.home=$sdk",
            ":included:app:compileJava", ":included:services:catalog:jar",
        ).directory(copy.toFile()).redirectErrorStream(true).redirectOutput(log.toFile())
            .apply { environment()["JAVA_HOME"] = sdk.toString() }.start()
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "Independent Gradle post-image build timed out")
            assertEquals(0, process.exitValue(), Files.readString(log).takeLast(4096))
        } finally {
            if (process.isAlive) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
                process.waitFor(10, TimeUnit.SECONDS)
            }
        }
        assertTrue(Files.isRegularFile(copy.resolve("included/app/build/classes/java/main/fixture/App.class")))
        assertTrue(Files.isRegularFile(copy.resolve("included/services/catalog/build/libs/catalog.jar")))
    }

    private fun inputs(): Map<String, String> = Files.walk(workspace).use { paths ->
        paths.filter { file ->
            Files.isRegularFile(file) && workspace.relativize(file).none {
                it.toString() in setOf(".gradle", ".refactorkit")
            }
        }.toList().associate { workspace.relativize(it).joinToString("/") to Files.readString(it) }
    }

    private fun writeInputs(root: Path, inputs: Map<String, String>) {
        inputs.forEach { (relative, text) ->
            val file = root.resolve(relative)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
    }

    private fun rpc(method: String, params: JsonObject): JsonObject =
        requireNotNull(session).dispatch(method, params).jsonObject

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    override fun close() {
        try {
            session?.close()
        } finally {
            sandbox?.let { directory ->
                Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }
    }
}
