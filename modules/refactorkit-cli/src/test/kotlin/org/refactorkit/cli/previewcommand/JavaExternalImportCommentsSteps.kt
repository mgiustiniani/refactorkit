package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaExternalImportCommentsSteps {
    private var scenario: ImportScenario? = null

    @Given("a Maven Java MAIN target and unchanged source image are captured")
    fun openMavenTarget() { scenario = ImportScenario.open() }

    @When("the clipboard import sourceUrl is tested for null and invalid values")
    fun testClipboardSourceUrl() { requireNotNull(scenario).testSourceUrl() }

    @Then("null is retained in provenance and invalid sourceUrl values are refused without writes")
    fun verifyClipboardSourceUrl() { requireNotNull(scenario).verifySourceUrl() }

    @When("the {string} external source is previewed; managed Apply and rollback run only when eligible")
    fun exerciseImport(sourceShape: String) { requireNotNull(scenario).run(sourceShape) }

    @Then("comment-preservation discovery is accurate, emitted types retain source comments, and workspace bytes are safe")
    fun verifyImport() = requireNotNull(scenario).verify()

    @After fun closeScenario() { scenario?.close(); scenario = null }

    private class ImportScenario private constructor(private val root: Path) {
        private val session = DaemonSession()
        private val original = javaFilesAndPoms()
        private lateinit var expectedComments: Map<String, List<String>>
        private lateinit var paths: List<Path>
        private lateinit var previewDiff: String
        private lateinit var appliedImages: Map<String, String>
        private lateinit var transactionId: String
        private lateinit var rollback: JsonObject
        private var refusal: String? = null
        private var commentCapability = false
        private lateinit var sourcePackage: String
        private lateinit var sourceUrlBaseline: Map<String, String>
        private lateinit var sourceUrlPreview: JsonObject
        private var invalidSourceUrlErrorCode: Int? = null
        private var sourceUrlDiscarded = false

        fun run(sourceShape: String) {
            val source = source(sourceShape)
            commentCapability = importCapability()
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
            val preview = session.dispatch("java.importExternalClass", buildJsonObject {
                put("code", source.code)
                put("targetDirectory", "module/src/main/java/com/example")
                put("sourceKind", "clipboard")
                put("licensePolicy", "warn")
            }).jsonObject
            expectedComments = source.comments
            if (source.refused) {
                assertEquals("refused", preview.getValue("status").jsonPrimitive.content)
                refusal = preview.getValue("refusalReasons").jsonArray.first().jsonPrimitive.content
                assertEquals(original, javaFilesAndPoms())
                return
            }
            sourcePackage = preview.getValue("resolvedPackage").jsonPrimitive.content
            previewDiff = preview.getValue("renderedDiff").jsonPrimitive.content
            paths = preview.getValue("affectedFiles").jsonArray.map { row ->
                root.resolve(row.jsonObject.getValue("path").jsonPrimitive.content)
            }
            assertEquals("preview", preview.getValue("status").jsonPrimitive.content)
            assertEquals("MAIN", preview.getValue("sourceSet").jsonPrimitive.content)
            assertEquals("module", preview.getValue("resolvedModule").jsonPrimitive.content)
            assertEquals("com.example", sourcePackage)
            assertTrue(paths.all { !Files.exists(it) }, "preview must not write imported files")
            val applied = session.dispatch("refactor.apply", buildJsonObject {
                put("planId", preview.getValue("planId").jsonPrimitive.content)
            }).jsonObject
            transactionId = applied.getValue("transactionId").jsonPrimitive.content
            appliedImages = paths.associate { it.fileName.toString() to Files.readString(it) }
            assertTrue(compileImportedSources(paths), "managed Apply output must compile with the selected JDK")
            rollback = session.dispatch("patch.rollback", buildJsonObject { put("transactionId", transactionId) }).jsonObject
            assertFalse(paths.any(Files::exists))
            assertEquals(original, javaFilesAndPoms())
        }

        fun verify() {
            assertTrue(commentCapability, "daemon must advertise the exact comment-preservation guarantee")
            refusal?.let {
                assertTrue(it.contains("Leading comments could not be mapped safely"), it)
                assertEquals(original, javaFilesAndPoms())
                return
            }
            val requiredComments = expectedComments.values.flatten().distinct()
            requiredComments.forEach { comment ->
                assertTrue(previewDiff.contains(comment), "preview omitted source comment: $comment")
                assertTrue(appliedImages.values.any { comment in it }, "Apply omitted source comment: $comment")
            }
            expectedComments.forEach { (file, comments) ->
                val image = appliedImages.getValue(file)
                comments.forEach { comment -> assertTrue(comment in image, "$file omitted $comment") }
                assertTrue("package $sourcePackage;" in image, "$file must use the derived package")
            }
            assertEquals("true", rollback.getValue("rolledBack").jsonPrimitive.content)
        }

        fun testSourceUrl() {
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
            sourceUrlBaseline = javaFilesAndPoms()
            val invalidAttempt = runCatching { importWithSourceUrl(JsonPrimitive(17)) }
            invalidSourceUrlErrorCode = (invalidAttempt.exceptionOrNull() as? JsonRpcException)?.code
            invalidAttempt.getOrNull()?.get("planId")?.jsonPrimitive?.content?.let(::discardPlan)
            sourceUrlPreview = importWithSourceUrl(JsonNull)
        }

        fun verifySourceUrl() {
            assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, invalidSourceUrlErrorCode)
            assertEquals("preview", sourceUrlPreview.getValue("status").jsonPrimitive.content)
            assertEquals(JsonNull, sourceUrlPreview.getValue("provenance").jsonObject["sourceUrl"])
            assertTrue(sourceUrlPreview.getValue("warnings").jsonArray.any {
                it.jsonPrimitive.content.contains("sourceUrl=(none)")
            })
            val planId = sourceUrlPreview.getValue("planId").jsonPrimitive.content
            sourceUrlDiscarded = discardPlan(planId)
            assertTrue(sourceUrlDiscarded, "the null-URL preview must remain explicitly discardable")
            assertEquals(sourceUrlBaseline, javaFilesAndPoms(), "invalid input, preview, and discard must not write")
        }

        private fun importWithSourceUrl(sourceUrl: JsonElement): JsonObject = session.dispatch(
            "java.importExternalClass", buildJsonObject {
                put("code", "// MIT License\npublic final class Imported {}\n")
                put("targetDirectory", "module/src/main/java/com/example")
                put("sourceKind", "clipboard")
                put("sourceUrl", sourceUrl)
            },
        ).jsonObject

        private fun discardPlan(planId: String): Boolean = session.dispatch(
            "refactor.discard", buildJsonObject { put("planId", planId) },
        ).jsonObject.getValue("discarded").jsonPrimitive.boolean

        private fun importCapability(): Boolean = session.dispatch("server.capabilities", buildJsonObject { }).jsonObject
            .getValue("methods").jsonArray.map { it.jsonObject }.single {
                it.getValue("name").jsonPrimitive.content == "java.importExternalClass"
            }.getValue("features").jsonObject["preservesLeadingSourceComments"]?.jsonPrimitive?.booleanOrNull == true

        private fun compileImportedSources(sources: List<Path>): Boolean {
            val compiler = ToolProvider.getSystemJavaCompiler() ?: error("JDK compiler is required for this Story")
            val output = Files.createTempDirectory("rk-import-comment-classes-")
            return try {
                val arguments = listOf("--release", "21", "-proc:none", "-d", output.toString()) + sources.map(Path::toString)
                compiler.run(null, null, null, *arguments.toTypedArray()) == 0
            } finally { Files.walk(output).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
        }

        private data class Source(
            val code: String,
            val comments: Map<String, List<String>>,
            val refused: Boolean = false,
        )

        private fun source(shape: String): Source {
            val license = "/* MIT License */"
            val method = "public String value() { return \"ok\"; }"
            val apiDoc = "/** Imported API documentation. */"
            val peerDoc = "/** Peer API documentation. */"
            val imported = "public final class Imported { $method }"
            return when (shape) {
                "line-license-package" -> Source("// MIT License\npackage old.pkg;\n$imported\n", mapOf("Imported.java" to listOf("// MIT License")))
                "block-license-package" -> Source("$license\npackage old.pkg;\n$imported\n", mapOf("Imported.java" to listOf(license)))
                "type-javadoc-package" -> Source("$license\npackage old.pkg;\n$apiDoc\n$imported\n", mapOf("Imported.java" to listOf(license, apiDoc)))
                "line-license-default-package" -> Source("// MIT License\n$imported\n", mapOf("Imported.java" to listOf("// MIT License")))
                "multiple-public-types" -> Source("$license\npackage old.pkg;\n$apiDoc\n$imported\n$peerDoc\npublic final class Peer { $method }\n",
                    mapOf("Imported.java" to listOf(license, apiDoc), "Peer.java" to listOf(license, peerDoc)))
                "public-type-with-helper" -> Source("$license\npackage old.pkg;\n$apiDoc\npublic final class Imported { Helper helper; }\nclass Helper {}\n",
                    mapOf("Imported.java" to listOf(license, apiDoc)))
                "ambiguous-comment-refused" -> Source("/* MIT License\npublic final class Imported {}\n", emptyMap(), refused = true)
                else -> error("Unknown importer comment fixture: $shape")
            }
        }

        private fun javaFilesAndPoms(): Map<String, String> = Files.walk(root).use { files ->
            files.filter { Files.isRegularFile(it) && (it.fileName.toString() == "pom.xml" || it.toString().endsWith(".java")) }
                .toList().associate { root.relativize(it).toString().replace('\\', '/') to Files.readString(it) }
        }

        fun close() {
            session.close()
            Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }

        companion object {
            fun open(): ImportScenario {
                val root = Files.createTempDirectory("rk-java-import-comments-")
                val files = mapOf(
                    "pom.xml" to "<project><modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>root</artifactId><version>1</version><packaging>pom</packaging><modules><module>module</module></modules></project>",
                    "module/pom.xml" to "<project><modelVersion>4.0.0</modelVersion><parent><groupId>example</groupId><artifactId>root</artifactId><version>1</version><relativePath>../pom.xml</relativePath></parent><artifactId>module</artifactId><properties><maven.compiler.release>21</maven.compiler.release></properties></project>",
                    "module/src/main/java/com/example/App.java" to "package com.example; public final class App {}\n",
                )
                files.forEach { (path, content) ->
                    val target = root.resolve(path)
                    Files.createDirectories(target.parent); Files.writeString(target, content)
                }
                return ImportScenario(root)
            }
        }
    }

}
