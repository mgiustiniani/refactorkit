package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class McpSnapshotContextSteps {
    private lateinit var surface: TypeScriptPackagedSurface
    private var root: Path? = null
    private lateinit var declaration: Path
    private lateinit var caller: Path
    private lateinit var pom: Path
    private lateinit var lateSettings: Path
    private val declarationText = "package example;\npublic class TargetAlpha {}\n"
    private val originalCaller =
        "package example;\nclass Caller { TargetAlpha value; Object api() { return java.util.List.of(\"api\"); } }\n"
    private val changedCaller = "package example;\nclass Caller { String value; }\n"
    private val settingsText = "rootProject.name = \"late\"\n"
    private lateinit var initialBundle: String
    private lateinit var initialDependencies: String
    private lateinit var resource: String
    private lateinit var bundle: String
    private lateinit var missing: String

    @Given("an MCP snapshot with a Java class and a saved caller")
    fun captureSnapshot() {
        val directory = Files.createTempDirectory("refactorkit-mcp-context-").also { root = it }
        val source = directory.resolve("src/main/java/example")
        Files.createDirectories(source)
        declaration = source.resolve("TargetAlpha.java")
        caller = source.resolve("Caller.java")
        Files.writeString(declaration, declarationText)
        Files.writeString(caller, originalCaller)
        pom = directory.resolve("pom.xml")
        Files.writeString(pom, """
            <project>
              <modelVersion>4.0.0</modelVersion><groupId>example</groupId><artifactId>app</artifactId><version>1</version>
              <properties><maven.compiler.source>8</maven.compiler.source><maven.compiler.target>8</maven.compiler.target></properties>
              <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId>
              <version>3.13.0</version></plugin></plugins></build>
            </project>
        """.trimIndent() + "\n")
        lateSettings = directory.resolve("settings.gradle.kts")
        val sdk = Path.of(System.getProperty("java.home"))
        val candidate = System.getenv("REFACTORKIT_ENTRYPOINT_CANDIDATE_ROOT")?.takeIf(String::isNotBlank)?.let(Path::of)
        surface = TypeScriptPackagedSurface(
            runtime = candidate ?: sdk,
            workspace = directory,
            sourceClasspath = if (candidate == null) requireNotNull(System.getProperty("refactorkit.mcp.test.classpath")) else null,
            sourceMcp = candidate == null,
            javaReleaseFallbackHome = sdk,
        )
        surface.dispatch("mcp", "initialize", buildJsonObject {
            put("protocolVersion", "2024-11-05")
            put("capabilities", buildJsonObject {})
            put("clientInfo", buildJsonObject { put("name", "snapshot-context-story"); put("version", "1") })
        })
        surface.notifyInitialized()
        scan()
        initialBundle = readBundle()
        initialDependencies = resource("project://dependencies")
    }

    @When("the saved caller changes after that snapshot")
    fun changeCaller() {
        Files.writeString(caller, changedCaller)
        Files.delete(pom)
        Files.writeString(lateSettings, settingsText)
        resource = resource("symbol://example.TargetAlpha")
        bundle = readBundle()
        missing = resource("symbol://example.Missing")
    }

    @Then("the symbol resource and context bundle retain the captured definition and reference")
    fun capturedResults() {
        assertContains(resource, "CLASS example.TargetAlpha")
        assertContains(resource, "Definition: src/main/java/example/TargetAlpha.java:2")
        assertContains(resource, "src/main/java/example/Caller.java:2")
        assertContains(bundle, "CLASS example.TargetAlpha at src/main/java/example/TargetAlpha.java:2")
        assertContains(bundle, "src/main/java/example/Caller.java:2")
    }

    @And("the bundle and build resources use the scanned descriptors and standalone Java SDK authority")
    fun capturedDescriptorsAndDiagnostics() {
        val diagnostic = tool("diagnostics", buildJsonObject {})
        assertContains(diagnostic, "requires an explicitly selected project SDK")
        assertEquals(diagnostic, resource("diagnostics://latest"))
        assertContains(bundle, diagnostic)
        assertContains(bundle, "Build files: pom.xml")
        assertContains(initialDependencies, "  - pom.xml")
        assertEquals(initialBundle, bundle)
        assertEquals(initialDependencies, resource("project://dependencies"))

        scan()
        val refreshed = readBundle()
        assertContains(refreshed, "Build files: settings.gradle.kts")
        assertFalse(refreshed.contains("src/main/java/example/Caller.java:2"))
        assertContains(resource("project://dependencies"), "  - settings.gradle.kts")
    }

    @And("MCP reports an unknown symbol while preserving the changed source")
    fun preservesSources() {
        assertEquals("Symbol not found: example.Missing", missing)
        assertEquals(declarationText, Files.readString(declaration))
        assertEquals(changedCaller, Files.readString(caller))
        assertEquals(settingsText, Files.readString(lateSettings))
        assertFalse(Files.exists(pom))
        assertFalse(Files.exists(requireNotNull(root).resolve(".refactorkit/transactions")))
    }

    private fun scan() = tool("project_scan", buildJsonObject { put("root", requireNotNull(root).toString()) })

    private fun readBundle() = tool("generate_context_bundle", buildJsonObject {
        put("query", "TargetAlpha")
        put("maxSymbols", "1")
    })

    private fun resource(uri: String): String = surface.dispatch("mcp", "resources/read", buildJsonObject { put("uri", uri) })
        .jsonObject["contents"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content

    private fun tool(name: String, arguments: JsonObject): String {
        val result = surface.dispatch("mcp", "tools/call", buildJsonObject {
            put("name", name)
            put("arguments", arguments)
        }).jsonObject
        assertFalse(result.getValue("isError").jsonPrimitive.content.toBoolean(), result.toString())
        return result.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
    }

    @After
    fun cleanup() {
        try {
            if (::surface.isInitialized) surface.close()
        } finally {
            root?.let(::deleteFixture)
        }
    }

    private fun deleteFixture(directory: Path) {
        Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(path: Path, failure: IOException?): FileVisitResult {
                if (failure != null) throw failure
                Files.delete(path)
                return FileVisitResult.CONTINUE
            }
        })
    }
}
