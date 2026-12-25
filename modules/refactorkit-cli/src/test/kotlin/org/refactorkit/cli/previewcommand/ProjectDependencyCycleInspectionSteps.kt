package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.cli.RefactorKitCli
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.mcp.McpSession
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ProjectDependencyCycleInspectionSteps {
    private val session = DaemonSession()
    private lateinit var fixture: Path
    private lateinit var project: Path
    private lateinit var original: Map<Path, ByteArray>
    private lateinit var result: JsonObject
    private lateinit var snapshotHash: String
    private lateinit var providerId: String
    private var invalidRpcCode: Int? = null
    private var externalParent: Path? = null
    private var expectedParentContents: String? = null
    private var sharedArtifact: Path? = null
    private var expectedArtifactContents: ByteArray? = null

    @Given("an isolated build with {string} module dependencies")
    fun createBuild(graph: String) {
        fixture = Files.createTempDirectory("rk-dependency-cycles-")
        project = Files.createDirectory(fixture.resolve("project"))
        when (graph) {
            "main compile cycles" -> writeGradleBuild(mapOf(
                "api" to "implementation project(':service'); implementation project(':audit')",
                "service" to "compileOnly project(':api')",
                "audit" to "implementation project(':cache')",
                "cache" to "api project(':audit')",
                "adapter" to "api project(':api')",
                "detached" to "",
            ))
            "test return edge" -> writeGradleBuild(mapOf(
                "api" to "implementation project(':service')",
                "service" to "testImplementation project(':api')",
            ))
            "Maven reactor" -> writeMavenReactor()
            "Maven cached parent" -> writeMavenWithCachedParent()
            "Maven shared artifact" -> writeMavenWithSharedArtifact()
            "Maven cyclic reactor" -> writeMavenReactor(cyclic = true)
            "unexecuted Gradle build" -> {
                writeGradleBuild(mapOf("api" to "", "service" to "implementation project(':api')"))
                Files.writeString(
                    project.resolve("build.gradle"),
                    "file('unexpected-build-execution').text = 'executed'\n",
                    java.nio.file.StandardOpenOption.APPEND,
                )
            }
            else -> error("Unknown dependency graph: $graph")
        }
        original = projectInputBytes()
    }

    @When("the client inspects the opened project using {string} build model evidence")
    fun inspectOpenedProject(authority: String) {
        val opened = openProject()
        val openedHash = opened.getValue("snapshotHash").jsonPrimitive.content
        snapshotHash = openedHash
        if (externalParent != null || sharedArtifact != null) {
            inspectExternalMavenInput(authority, openedHash)
            return
        }
        providerId = when (authority) {
            "explicitly synced", "superseded snapshot" -> synchronizeGradle()
            "declarative Gradle" -> "gradle-declarative-v1"
            "effective Maven" -> "maven-effective-v1"
            "unknown provider" -> "unknown-build-provider"
            else -> error("Unknown build evidence: $authority")
        }

        val summary = session.dispatch("project.summary", null).jsonObject
        assertEquals(snapshotHash, summary.getValue("snapshotHash").jsonPrimitive.content)
        val model = summary.getValue("buildModels").jsonArray.map { it.jsonObject }
            .find { it.getValue("providerId").jsonPrimitive.content == providerId }
        val modelStatus = model?.getValue("status")?.jsonPrimitive?.content
        assertEquals(when (authority) {
            "declarative Gradle" -> "partial"
            "unknown provider" -> null
            else -> "available"
        }, modelStatus)
        val request = buildJsonObject {
            put("expectedSnapshotHash", if (authority == "superseded snapshot") {
                assertNotEquals(openedHash, snapshotHash)
                openedHash
            } else {
                snapshotHash
            })
            put("providerId", providerId)
        }
        result = session.dispatch("project.dependencyCycles", request).jsonObject
        assertEquals(result, session.dispatch("project.dependencyCycles", request).jsonObject)
    }

    @When("MCP and the daemon inspect the saved graph with {string} authority")
    fun inspectThroughBothTransports(authority: String) {
        McpSession().use { mcp ->
            val tools = mcp.dispatch("tools/list", null).jsonObject.getValue("tools").jsonArray.map { it.jsonObject }
            val inspection = tools.singleOrNull { it.getValue("name").jsonPrimitive.content == "project_dependency_cycles" }
            assertTrue(inspection != null, "MCP must advertise project_dependency_cycles")
            assertEquals("true", inspection.getValue("annotations").jsonObject.getValue("readOnlyHint").jsonPrimitive.content)
            assertEquals(
                setOf("expectedSnapshotHash", "providerId"),
                inspection.getValue("inputSchema").jsonObject.getValue("required").jsonArray
                    .map { it.jsonPrimitive.content }.toSet(),
            )
            val opened = openProject()
            val captured = opened.getValue("snapshotHash").jsonPrimitive.content
            val scanned = callMcp(mcp, "project_scan", buildJsonObject { put("root", project.toString()) })
            assertEquals("false", scanned.getValue("isError").jsonPrimitive.content)
            assertEquals(captured, mcpText(scanned).lineSequence().single { it.startsWith("Snapshot: ") }.substringAfter(": "))
            val request = savedInspectionRequest(authority, captured)
            val inspected = callMcp(mcp, "project_dependency_cycles", request)
            if (authority == "malformed") {
                val refused = assertFailsWith<JsonRpcException> {
                    session.dispatch("project.dependencyCycles", request)
                }
                assertEquals("true", inspected.getValue("isError").jsonPrimitive.content)
                val error = inspected.getValue("structuredContent").jsonObject.getValue("error").jsonObject
                assertEquals(refused.code.toString(), error.getValue("code").jsonPrimitive.content)
                assertEquals(refused.message, error.getValue("message").jsonPrimitive.content)
                invalidRpcCode = refused.code
            } else {
                assertEquals("false", inspected.getValue("isError").jsonPrimitive.content)
                result = session.dispatch("project.dependencyCycles", request).jsonObject
                assertEquals(result, Json.parseToJsonElement(mcpText(inspected)).jsonObject)
            }
        }
    }

    @When("the CLI and the daemon inspect the saved graph with {string} authority")
    fun inspectThroughCliAndDaemon(authority: String) {
        val captured = openProject().getValue("snapshotHash").jsonPrimitive.content
        val request = savedInspectionRequest(authority, captured)
        val args = buildList {
            addAll(listOf("dependency-cycles", project.toString(), "--provider", providerId))
            if (authority != "automatic") {
                addAll(listOf("--expected-snapshot-hash", request.getValue("expectedSnapshotHash").jsonPrimitive.content))
            }
        }
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val exit = synchronized(RefactorKitCli::class.java) {
            val previousOut = System.out
            val previousErr = System.err
            PrintStream(stdout, true, Charsets.UTF_8).use { output ->
                PrintStream(stderr, true, Charsets.UTF_8).use { error ->
                    try {
                        System.setOut(output)
                        System.setErr(error)
                        RefactorKitCli().run(args)
                    } finally {
                        System.setOut(previousOut)
                        System.setErr(previousErr)
                    }
                }
            }
        }
        val error = stderr.toString(Charsets.UTF_8)
        if (authority == "malformed") {
            val refused = assertFailsWith<JsonRpcException> {
                session.dispatch("project.dependencyCycles", request)
            }
            assertEquals(2, exit, error)
            assertTrue(error.contains(checkNotNull(refused.message)), error)
            assertEquals(0, stdout.size())
            invalidRpcCode = refused.code
        } else {
            result = session.dispatch("project.dependencyCycles", request).jsonObject
            val expectedExit = if (result.getValue("status").jsonPrimitive.content == "ready") 0 else 1
            assertEquals(expectedExit, exit, error)
            assertTrue(error.isBlank(), error)
            assertEquals(result, Json.parseToJsonElement(stdout.toString(Charsets.UTF_8)).jsonObject)
        }
    }

    private fun openProject(peer: DaemonSession = session): JsonObject = peer.dispatch("project.open", buildJsonObject {
        put("root", project.toString())
        put("resolveDependencies", false)
        if (externalParent != null || sharedArtifact != null) put("mavenRepository", fixture.resolve("repository").toString())
    }).jsonObject

    private fun inspectExternalMavenInput(authority: String, openedHash: String) {
        providerId = "maven-effective-v1"
        val request = buildJsonObject {
            put("providerId", providerId)
            put("expectedSnapshotHash", openedHash)
        }
        val before = session.dispatch("project.dependencyCycles", request).jsonObject
        assertEquals("ready", before.getValue("status").jsonPrimitive.content)
        assertTrue(before.getValue("cyclicModuleGroups").jsonArray.isEmpty())
        val watch = session.dispatch("workspace.watch.status", null).jsonObject
        assertEquals("active", watch.getValue("state").jsonPrimitive.content)
        assertEquals("false", watch.getValue("dirty").jsonPrimitive.content)

        val retained = when (authority) {
            "retained external input", "retained shared artifact" -> true
            "changed external parent" -> {
                val parent = checkNotNull(externalParent)
                val changed = Files.readString(parent).replace(">17<", ">21<")
                assertNotEquals(expectedParentContents, changed)
                Files.writeString(parent, changed)
                expectedParentContents = changed
                false
            }
            "removed external parent" -> {
                Files.delete(checkNotNull(externalParent))
                expectedParentContents = null
                false
            }
            "different same-size artifact" -> {
                val artifact = checkNotNull(sharedArtifact)
                val previous = Files.readAllBytes(artifact)
                val modified = Files.getLastModifiedTime(artifact)
                val changed = sharedJar("second")
                assertEquals(previous.size, changed.size)
                assertFalse(previous.contentEquals(changed))
                Files.write(artifact, changed)
                Files.setLastModifiedTime(artifact, modified)
                assertEquals(modified, Files.getLastModifiedTime(artifact))
                expectedArtifactContents = changed
                false
            }
            "removed shared artifact" -> {
                Files.delete(checkNotNull(sharedArtifact))
                expectedArtifactContents = null
                false
            }
            else -> error("Unknown external Maven authority: $authority")
        }

        result = session.dispatch("project.dependencyCycles", request).jsonObject
        val after = session.dispatch("workspace.watch.status", null).jsonObject
        assertEquals(watch.getValue("observedEvents"), after.getValue("observedEvents"))
        assertEquals("false", after.getValue("dirty").jsonPrimitive.content)
        assertEquals(result, session.dispatch("project.dependencyCycles", request).jsonObject)

        // A separate fresh session independently identifies the observed snapshot.
        snapshotHash = DaemonSession().use { openProject(it).getValue("snapshotHash").jsonPrimitive.content }
        if (retained) assertEquals(openedHash, snapshotHash)
        else assertNotEquals(openedHash, snapshotHash)
    }

    private fun savedInspectionRequest(authority: String, captured: String): JsonObject {
        providerId = when {
            authority == "unknown" -> "unknown-build-provider"
            Files.exists(project.resolve("pom.xml")) -> "maven-effective-v1"
            else -> "gradle-declarative-v1"
        }
        snapshotHash = if (authority == "build drift") {
            val pom = project.resolve("pom.xml")
            Files.writeString(pom, Files.readString(pom) + "\n")
            original = projectInputBytes()
            session.dispatch("workspace.refresh", null).jsonObject.getValue("snapshotHash").jsonPrimitive.content
                .also { assertNotEquals(captured, it) }
        } else {
            captured
        }

        return buildJsonObject {
            put("expectedSnapshotHash", if (authority == "malformed") "not-a-digest" else captured)
            put("providerId", providerId)
        }
    }

    @Then("both transports agree on {string} and preserve project files and transaction state")
    fun verifyTransportParity(outcome: String) {
        if (outcome == "invalid params") {
            assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, invalidRpcCode)
            verifyProjectPreserved()
        } else {
            verifyInspection(outcome)
        }
    }

    private fun callMcp(mcp: McpSession, tool: String, arguments: JsonObject): JsonObject =
        mcp.dispatch("tools/call", buildJsonObject {
            put("name", tool)
            put("arguments", arguments)
        }).jsonObject

    private fun mcpText(reply: JsonObject): String =
        reply.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content

    @Then("the inspection returns {string} and preserves project files and transaction state")
    fun verifyInspection(outcome: String) {
        val capability = session.dispatch("server.capabilities", null).jsonObject.getValue("methods").jsonArray
            .map { it.jsonObject }.single { it.getValue("name").jsonPrimitive.content == "project.dependencyCycles" }
        assertEquals("false", capability.getValue("writesWorkspace").jsonPrimitive.content)
        assertEquals("true", capability.getValue("features").jsonObject.getValue("readOnly").jsonPrimitive.content)
        assertEquals("1", result.getValue("schemaVersion").jsonPrimitive.content)
        assertEquals(snapshotHash, result.getValue("snapshotHash").jsonPrimitive.content)
        assertEquals(providerId, result.getValue("providerId").jsonPrimitive.content)
        assertEquals("main-compile", result.getValue("dependencyScope").jsonPrimitive.content)
        if (outcome.startsWith("architecture.")) {
            assertEquals("refused", result.getValue("status").jsonPrimitive.content)
            assertEquals(outcome, result.getValue("reason").jsonPrimitive.content)
            assertFalse("cyclicModuleGroups" in result)
            if (outcome == "architecture.buildModelPartial") {
                assertEquals("partial", result.getValue("buildModelStatus").jsonPrimitive.content)
            }
        } else {
            assertEquals("ready", result.getValue("status").jsonPrimitive.content)
            assertEquals("available", result.getValue("buildModelStatus").jsonPrimitive.content)
            val expected = if (outcome == "no cycles") emptyList() else outcome.split(';').map { it.split(',') }
            val groups = result.getValue("cyclicModuleGroups").jsonArray.map { group ->
                group.jsonArray.map { it.jsonPrimitive.content }
            }
            assertEquals(expected, groups)
        }
        verifyProjectPreserved()
    }

    private fun verifyProjectPreserved() {
        val after = projectInputBytes()
        assertEquals(original.keys, after.keys)
        original.forEach { (file, bytes) -> assertContentEquals(bytes, after.getValue(file), file.toString()) }
        assertFalse(Files.exists(project.resolve(".refactorkit/transactions")))
        externalParent?.let { parent ->
            val actual = if (Files.exists(parent)) Files.readString(parent) else null
            assertEquals(expectedParentContents, actual)
        }
        sharedArtifact?.let { artifact ->
            val expected = expectedArtifactContents
            if (expected == null) assertFalse(Files.exists(artifact))
            else assertContentEquals(expected, Files.readAllBytes(artifact))
        }
    }

    @After
    fun closeFixture() {
        session.close()
        if (::fixture.isInitialized) {
            Files.walk(fixture).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    private fun synchronizeGradle(): String {
        val executable = checkNotNull(System.getenv("REFACTORKIT_GRADLE_EXECUTABLE")
            ?: System.getenv("REFACTORKIT_GRADLE_9_8_1_EXECUTABLE")) {
            "Set REFACTORKIT_GRADLE_EXECUTABLE for evaluated module dependencies"
        }
        val sync = session.dispatch("project.sync", buildJsonObject {
            put("expectedSnapshotHash", snapshotHash)
            put("buildSystem", "gradle")
            put("gradleExecutable", executable)
            put("sdkHome", System.getProperty("java.home"))
            put("gradleUserHome", Files.createDirectory(fixture.resolve("gradle-home")).toString())
            put("allowBuildExecution", true)
        }).jsonObject
        assertEquals("synchronized", sync.getValue("status").jsonPrimitive.content, sync.toString())
        snapshotHash = sync.getValue("snapshotHash").jsonPrimitive.content
        return sync.getValue("providerId").jsonPrimitive.content.also { assertEquals("gradle-effective-v1", it) }
    }

    private fun writeGradleBuild(modules: Map<String, String>) {
        val includes = modules.keys.joinToString { "'$it'" }
        write("settings.gradle", "rootProject.name = 'dependency-inspection'\ninclude $includes\n")
        write("build.gradle", "subprojects { apply plugin: 'java-library' }\n")
        modules.forEach { (module, dependencies) ->
            write("$module/build.gradle", "dependencies { $dependencies }\n")
            writeJavaSource(module)
        }
    }

    private fun writeMavenWithCachedParent() {
        val coordinates = "<groupId>proof.external</groupId><artifactId>parent</artifactId><version>1</version>"
        write("pom.xml", """
            <project><modelVersion>4.0.0</modelVersion><parent>$coordinates<relativePath/></parent>
            <artifactId>app</artifactId></project>
        """.trimIndent())
        write("src/main/java/sample/Main.java", "package sample; public class Main {}\n")
        val parent = fixture.resolve("repository/proof/external/parent/1/parent-1.pom")
        Files.createDirectories(parent.parent)
        val contents = """
            <project><modelVersion>4.0.0</modelVersion>$coordinates<packaging>pom</packaging>
            <properties><maven.compiler.release>17</maven.compiler.release></properties></project>
        """.trimIndent()
        Files.writeString(parent, contents)
        externalParent = parent
        expectedParentContents = contents
    }

    private fun writeMavenWithSharedArtifact() {
        writeMavenReactor()
        val dependency = """
            <dependency><groupId>proof.external</groupId><artifactId>shared</artifactId>
            <version>1</version></dependency>
        """.trimIndent()
        for (module in listOf("api", "service")) {
            val pom = project.resolve("$module/pom.xml")
            val original = Files.readString(pom)
            val updated = if ("<dependencies>" in original) {
                original.replace("</dependencies>", "$dependency</dependencies>")
            } else {
                original.replace("</project>", "<dependencies>$dependency</dependencies></project>")
            }
            Files.writeString(pom, updated)
        }
        val cache = fixture.resolve("repository/proof/external/shared/1")
        Files.createDirectories(cache)
        Files.writeString(cache.resolve("shared-1.pom"), """
            <project><modelVersion>4.0.0</modelVersion><groupId>proof.external</groupId>
            <artifactId>shared</artifactId><version>1</version></project>
        """.trimIndent())
        val artifact = cache.resolve("shared-1.jar")
        val bytes = sharedJar("before")
        Files.write(artifact, bytes)
        sharedArtifact = artifact
        expectedArtifactContents = bytes
    }

    private fun sharedJar(content: String): ByteArray {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { archive ->
            val entry = ZipEntry("evidence.txt").apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                crc = CRC32().apply { update(bytes) }.value
                time = 0L
            }
            archive.putNextEntry(entry)
            archive.write(bytes)
            archive.closeEntry()
        }
        return buffer.toByteArray()
    }

    private fun writeMavenReactor(cyclic: Boolean = false) {
        val coordinates = "<groupId>sample</groupId><artifactId>parent</artifactId><version>1</version>"
        write("pom.xml", """
            <project><modelVersion>4.0.0</modelVersion>$coordinates<packaging>pom</packaging>
            <modules><module>api</module><module>service</module></modules></project>
        """.trimIndent())
        for (module in listOf("api", "service")) {
            val dependency = if (module == "api") "service" else "api"
            val dependencies = if (module == "api" && !cyclic) "" else """
                <dependencies><dependency><groupId>sample</groupId><artifactId>$dependency</artifactId>
                <version>1</version><scope>provided</scope></dependency></dependencies>
            """.trimIndent()
            write("$module/pom.xml", """
                <project><modelVersion>4.0.0</modelVersion><parent>$coordinates</parent>
                <artifactId>$module</artifactId>$dependencies</project>
            """.trimIndent())
            writeJavaSource(module)
        }
    }

    private fun writeJavaSource(module: String) {
        val name = module.replaceFirstChar(Char::uppercaseChar)
        write("$module/src/main/java/sample/$name.java", "package sample;\nclass $name {}\n")
    }

    private fun write(relative: String, text: String) {
        val file = project.resolve(relative)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    private fun projectInputBytes(): Map<Path, ByteArray> =
        Files.walk(project).use { paths ->
            paths.filter(Files::isRegularFile).iterator().asSequence()
                .filter { !project.relativize(it).startsWith(".gradle") }
                .associate { project.relativize(it) to Files.readAllBytes(it) }
        }
}
