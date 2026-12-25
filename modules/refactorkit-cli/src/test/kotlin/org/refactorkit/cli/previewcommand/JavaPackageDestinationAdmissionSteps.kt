package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaPackageDestinationAdmissionSteps {
    private lateinit var scratch: Path
    private lateinit var root: Path
    private lateinit var daemon: DaemonSession
    private lateinit var sources: Map<String, String>
    private lateinit var context: JsonObject
    private lateinit var snapshot: String
    private lateinit var operations: List<String>
    private lateinit var destinationPath: String
    private lateinit var reviews: Map<String, Result<JsonObject>>

    @Given("a saved Java {string} destination fixture with {string} declarations")
    fun prepare(releaseText: String, layout: String) {
        val release = releaseText.toInt()
        val duplicate = layout == "duplicate"
        check(duplicate || layout == "single")
        scratch = Files.createTempDirectory("rk-package-destination-")
        root = Files.createDirectory(scratch.resolve("project"))
        val repository = Files.createDirectory(scratch.resolve("maven"))
        val sdk = System.getProperty("java.home")
        val companion = if (duplicate) " class Companion {}" else ""
        sources = buildMap {
            put("src/main/java/origin/Primary.java", "package origin; public class Primary {}$companion\n")
            if (duplicate) put(
                "src/main/java/target/Existing.java",
                "package target; public class Existing {} class Companion {}\n",
            )
            put("pom.xml", """
                <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId><artifactId>app</artifactId>
                  <version>1</version><properties><maven.compiler.release>$release</maven.compiler.release></properties>
                  <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId>
                    <artifactId>maven-compiler-plugin</artifactId><version>3.13.0</version></plugin></plugins></build>
                </project>
            """.trimIndent())
        }
        sources.forEach { (relative, content) ->
            val path = root.resolve(relative)
            Files.createDirectories(path.parent)
            Files.writeString(path, content)
        }
        daemon = DaemonSession()
        snapshot = rpc("project.open") {
            put("root", root.toString())
            put("mavenRepository", repository.toString())
        }.field("snapshotHash")
        val view = rpc("project.context") {
            put("expectedSnapshotHash", snapshot)
            put("sdkHome", sdk)
        }
        assertEquals("available", view.field("status"), view.toString())
        context = buildJsonObject {
            put("sdkHome", sdk)
            put("expectedContextHash", view.field("contextHash"))
            put("contextSchemaVersion", view.field("schemaVersion"))
        }
        operations = if (duplicate) listOf("movePackage") else listOf("moveClass", "movePackage")
    }

    @When("the registered Java moves review the destination package {string}")
    fun review(destination: String) {
        destinationPath = "src/main/java/${destination.replace('.', '/')}/Primary.java"
        reviews = operations.associateWith { operation ->
            runCatching {
                rpc("refactor.preview") {
                    put("operation", operation)
                    put("languageId", "java")
                    put("expectedSnapshotHash", snapshot)
                    put("javaContext", context)
                    if (operation == "moveClass") put("symbol", "origin.Primary")
                    put("arguments", buildJsonObject {
                        if (operation == "moveClass") put("targetPackage", destination)
                        else {
                            put("fromPackage", "origin")
                            put("toPackage", destination)
                        }
                    })
                }
            }
        }
    }

    @Then("destination admission returns {string} for the selected Java moves")
    fun verify(outcome: String) {
        for ((operation, review) in reviews) {
            if (outcome == "eligible") {
                val plan = review.getOrThrow()
                assertEquals("PREVIEW", plan.field("status"))
                assertTrue(plan.getValue("diagnosticsAfterPreview").jsonArray.none {
                    it.jsonObject.field("severity").equals("ERROR", ignoreCase = true)
                }, plan.toString())
                val renames = plan.getValue("structuredDiff").jsonArray.map { it.jsonObject }
                    .filter { it.field("type") == "renameFile" }
                    .map { it.field("path") to it.field("newPath") }
                assertEquals(listOf("src/main/java/origin/Primary.java" to destinationPath), renames)
                val discarded = rpc("refactor.discard") { put("planId", plan.field("planId")) }
                assertEquals("true", discarded.field("discarded"))
            } else {
                val code = when {
                    outcome == "type-conflict" -> "java.movePackage.targetTypeConflict"
                    operation == "moveClass" -> "java.moveClass.invalidTargetPackage"
                    else -> "java.movePackage.invalidPackageName"
                }
                val failure = review.exceptionOrNull() as? JsonRpcException
                    ?: error("$operation should refuse $code, received $review")
                assertEquals(JsonRpcErrorCodes.PLAN_REFUSED, failure.code)
                assertEquals(code, failure.data!!.jsonObject.field("refusalCode"))
            }
        }
    }

    @And("the destination reviews have preserved the saved tree and its journal boundary")
    fun verifyUnchanged() {
        val current = Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) && !root.relativize(it).startsWith(".refactorkit") }.toList()
                .associate { root.relativize(it).joinToString("/") to Files.readString(it) }
        }
        assertEquals(sources, current)
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    private fun rpc(method: String, parameters: JsonObjectBuilder.() -> Unit): JsonObject =
        daemon.dispatch(method, buildJsonObject(parameters)).jsonObject

    private fun JsonObject.field(key: String) = getValue(key).jsonPrimitive.content

    @After
    fun close() {
        if (::daemon.isInitialized) daemon.close()
        if (::scratch.isInitialized) Files.walk(scratch).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}
