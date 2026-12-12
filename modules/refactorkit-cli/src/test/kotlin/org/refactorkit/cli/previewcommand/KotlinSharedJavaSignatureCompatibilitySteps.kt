package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import io.cucumber.tagexpressions.TagExpressionParser
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcException
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KotlinSharedJavaSignatureCompatibilitySteps {
    private lateinit var root: Path
    private lateinit var session: DaemonSession
    private lateinit var snapshot: String
    private lateinit var generation: String
    private lateinit var original: Map<Path, ByteArray>
    private lateinit var refusals: List<String>

    @Given("a saved Java and Kotlin workspace for shared signature review")
    fun workspace() {
        root = Files.createTempDirectory("rk-shared-signature-")
        val java = root.resolve("src/main/java/pkg/PublicAccount.java")
        val kotlin = root.resolve("src/main/kotlin/pkg/Use.kt")
        Files.createDirectories(java.parent)
        Files.createDirectories(kotlin.parent)
        Files.writeString(java, "package pkg; public class PublicAccount { public String label(String s) { return s; } }\n")
        Files.writeString(kotlin, "package pkg\nfun use(a: PublicAccount) = a.label(\"x\")\n")
        original = listOf(java, kotlin).associateWith(Files::readAllBytes)
        session = DaemonSession()
        snapshot = session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
            .jsonObject.getValue("snapshotHash").jsonPrimitive.content
        generation = session.dispatch("index.status", null).jsonObject.getValue("generation").jsonPrimitive.content
    }

    @When("legacy and cursor-only Kotlin signature requests are reviewed without current authority")
    fun request() {
        fun preview(mixed: Boolean, lease: String?, symbol: String?): String {
            val error = assertFailsWith<JsonRpcException> {
                session.dispatch("refactor.preview", buildJsonObject {
                    put("operation", "changeSignature.addParameter")
                    put("languageId", "kotlin")
                    if (symbol != null) put("symbol", symbol)
                    if (lease != null) put("semanticLease", lease)
                    put("expectedSnapshotHash", snapshot)
                    put("expectedIndexGeneration", generation)
                    put("arguments", buildJsonObject {
                        put("type", "boolean"); put("name", "trusted"); put("default", "false")
                        put("includeKotlinCallers", mixed); put("acceptExternalConsumerRisk", true)
                    })
                })
            }
            return error.message
        }
        val symbol = "pkg.PublicAccount#label(java.lang.String)"
        refusals = listOf(preview(true, null, symbol), preview(true, "stale", symbol),
            preview(false, "stale", symbol), preview(true, "stale", null))
    }

    @Then("only the explicitly mixed Java-symbol request reaches the Kotlin authority guard and no files change")
    fun verify() {
        assertEquals("Missing required field: semanticLease", refusals[0])
        assertEquals("kotlin.changeSignatureSessionStale", refusals[1])
        assertEquals("Missing required field: kotlinChangeSignaturePosition", refusals[2])
        assertEquals("Missing required field: kotlinChangeSignaturePosition", refusals[3])
        original.forEach { (path, bytes) -> kotlin.test.assertContentEquals(bytes, Files.readAllBytes(path)) }
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @Then("the default CLI regression selects this shared JVM compatibility scenario")
    fun selectedByDefault() {
        val repository = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
        val filter = Files.readString(repository.resolve("modules/refactorkit-cli/src/test/resources/cucumber-filter-tags.txt"))
        val tags = listOf("@REQ-KOTLIN-JVM-JAVA-SIGNATURE-COMPAT-001",
            "@REQ-KOTLIN-JVM-JAVA-SIGNATURE-COMPAT-001#legacy-java-symbol-add-parameter-requires-current-kotlin-authority")
        assertTrue(TagExpressionParser.parse(filter.trim()).evaluate(tags), "Default regression excludes shared JVM compatibility")
    }

    @After
    fun close() {
        if (::session.isInitialized) session.close()
        if (::root.isInitialized) Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}
