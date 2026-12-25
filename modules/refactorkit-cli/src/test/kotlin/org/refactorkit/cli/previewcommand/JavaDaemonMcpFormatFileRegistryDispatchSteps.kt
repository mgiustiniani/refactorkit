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
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.core.TransactionLog
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.mcp.McpSession
import java.nio.file.Files
import java.nio.file.Path

class JavaDaemonMcpFormatFileRegistryDispatchSteps {
    private lateinit var owned: Path
    private lateinit var root: Path
    private lateinit var source: Path
    private lateinit var originalTree: Map<String, String>
    private lateinit var daemon: DaemonSession
    private lateinit var mcp: McpSession
    private lateinit var daemonPreview: JsonObject
    private lateinit var daemonApply: JsonObject
    private lateinit var daemonRollback: JsonObject
    private lateinit var mcpPreview: String
    private lateinit var mcpApply: String
    private lateinit var mcpRollback: String
    private var daemonFormatted = ""
    private var mcpFormatted = ""

    @Given("an isolated Maven source is ready for daemon and MCP formatting")
    fun createWorkspace() {
        owned = Files.createTempDirectory("rk-java-daemon-mcp-format-file-")
        root = owned.resolve("project")
        Files.createDirectories(root)
        Files.writeString(root.resolve("pom.xml"), """
            <project><modelVersion>4.0.0</modelVersion><groupId>com.acme</groupId><artifactId>app</artifactId><version>1</version>
              <properties><maven.compiler.release>17</maven.compiler.release></properties>
            </project>
        """.trimIndent() + "\n")
        source = root.resolve("src/main/java/com/acme/Unformatted.java")
        Files.createDirectories(source.parent)
        Files.writeString(source, "package com.acme;\npublic class Unformatted{int value(){return 1;}}\n")
        originalTree = exactTree()

        daemon = DaemonSession()
        daemon.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
        mcp = McpSession()
        callMcp("project_scan", buildJsonObject { put("root", root.toString()) })
    }

    @When("daemon and MCP preview and apply the registered format-file operation")
    fun previewApplyAndRollback() {
        val relative = root.relativize(source).toString().replace('\\', '/')
        daemonPreview = daemon.dispatch("refactor.preview", buildJsonObject {
            put("operation", "formatFile")
            put("languageId", "java")
            put("expectedSnapshotHash", daemon.dispatch("project.summary", buildJsonObject { }).jsonObject
                .getValue("snapshotHash").jsonPrimitive.content)
            put("arguments", buildJsonObject { put("file", relative) })
        }).jsonObject
        mcpPreview = callMcp("preview_refactoring", buildJsonObject {
            put("operation", "formatFile")
            put("languageId", "java")
            put("arguments", buildJsonObject { put("file", relative) })
        })
        check(originalTree == exactTree()) { "Preview must not write workspace files" }

        daemonApply = daemon.dispatch("refactor.apply", buildJsonObject {
            put("planId", daemonPreview.getValue("planId").jsonPrimitive.content)
        }).jsonObject
        daemonFormatted = Files.readString(source)
        daemonRollback = daemon.dispatch("patch.rollback", buildJsonObject {
            put("transactionId", daemonApply.getValue("transactionId").jsonPrimitive.content)
        }).jsonObject
        check(originalTree == exactTree()) { "Daemon rollback must restore the exact source bytes" }

        val mcpPlanId = mcpPreview.lineSequence().single { it.startsWith("Plan ID") }
            .substringAfter(':').trim()
        mcpApply = callMcp("apply_refactoring", buildJsonObject { put("planId", mcpPlanId) })
        mcpFormatted = Files.readString(source)
        val mcpTransactionId = mcpApply.lineSequence().single { it.startsWith("Transaction ID:") }
            .substringAfter(':').trim()
        mcpRollback = callMcp("rollback_refactoring", buildJsonObject {
            put("transactionId", mcpTransactionId)
        })
        check(originalTree == exactTree()) { "MCP rollback must restore the exact source bytes" }
    }

    @Then("both surfaces return equivalent formatting plans and rollback restores exact source bytes")
    fun verifyContract() {
        val capability = JavaAdapterRegistration.create().descriptor.capabilities.single { it.operation == "formatFile" }
        check(capability.stability == CapabilityStability.STABLE)
        check(capability.evidence == SemanticEvidenceKind.STRUCTURAL_PARSE)
        check(capability.mutationAuthority == MutationAuthority.MANAGED_STABLE)

        val daemonJava = daemon.dispatch("server.capabilities", buildJsonObject { }).jsonObject
            .getValue("languageKernel").jsonObject.getValue("adapters").jsonArray.map { it.jsonObject }
            .single { it.getValue("languageId").jsonPrimitive.content == "java" }
        val daemonFormat = daemonJava.getValue("capabilities").jsonArray.map { it.jsonObject }
            .single { it.getValue("operation").jsonPrimitive.content == "formatFile" }
        check(daemonFormat.getValue("stability").jsonPrimitive.content == "stable")
        check(daemonFormat.getValue("mutationAuthority").jsonPrimitive.content == "managed-stable")
        val mcpJava = mcp.dispatch("initialize", buildJsonObject { }).jsonObject
            .getValue("refactorkitLanguageKernel").jsonObject.getValue("adapters").jsonArray.map { it.jsonObject }
            .single { it.getValue("languageId").jsonPrimitive.content == "java" }
        val mcpFormat = mcpJava.getValue("capabilities").jsonArray.map { it.jsonObject }
            .single { it.getValue("operation").jsonPrimitive.content == "formatFile" }
        check(mcpFormat.getValue("stability").jsonPrimitive.content == "stable")
        check(mcpFormat.getValue("mutationAuthority").jsonPrimitive.content == "managed-stable")

        check(daemonPreview.getValue("operation").jsonPrimitive.content == "formatFile") { daemonPreview.toString() }
        check(daemonPreview.getValue("status").jsonPrimitive.content == "PREVIEW") { daemonPreview.toString() }
        check(daemonPreview.getValue("affectedFiles").jsonArray.single().jsonPrimitive.content ==
            "src/main/java/com/acme/Unformatted.java") { daemonPreview.toString() }
        val diff = daemonPreview.getValue("renderedDiff").jsonPrimitive.content
        check("+public class Unformatted {" in diff) { diff }

        check("Operation: formatFile" in mcpPreview) { mcpPreview }
        check("Status   : PREVIEW" in mcpPreview) { mcpPreview }
        check("src/main/java/com/acme/Unformatted.java" in mcpPreview) { mcpPreview }
        check(daemonPreview.getValue("summary").jsonPrimitive.content in mcpPreview) { mcpPreview }
        check(daemonApply.getValue("status").jsonPrimitive.content == "applied") { daemonApply.toString() }
        check(daemonRollback.getValue("status").jsonPrimitive.content == "rolledBack") { daemonRollback.toString() }
        check(mcpApply.startsWith("Applied successfully.")) { mcpApply }
        check(mcpRollback.startsWith("Rolled back transaction ")) { mcpRollback }
        check(daemonFormatted == mcpFormatted) { "Daemon and MCP must produce the same formatted source" }
        check("public class Unformatted {" in daemonFormatted) { daemonFormatted }
        check(originalTree == exactTree()) { "Final rollback must restore the exact original path/byte tree" }
        check(TransactionLog(root.resolve(".refactorkit/transactions")).listRecords().size == 2)
        assertProductionRoutesThroughRegistry()
    }

    @After
    fun cleanup() {
        if (::daemon.isInitialized) daemon.close()
        if (::mcp.isInitialized) mcp.close()
        if (::owned.isInitialized) Files.walk(owned).use { paths ->
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    private fun callMcp(name: String, arguments: JsonObject): String {
        val response = mcp.dispatch("tools/call", buildJsonObject {
            put("name", name)
            put("arguments", arguments)
        }).jsonObject
        check(response["isError"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() != true) { response.toString() }
        return response.getValue("content").jsonArray.single().jsonObject
            .getValue("text").jsonPrimitive.content
    }

    private fun exactTree(): Map<String, String> = if (!::root.isInitialized) emptyMap() else Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) && !root.relativize(it).startsWith(".refactorkit") }
            .toList().associate { file ->
                root.relativize(file).toString().replace('\\', '/') to
                    java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(file))
            }
    }

    private fun assertProductionRoutesThroughRegistry() {
        val repository = generateSequence(Path.of("").toAbsolutePath().normalize()) { it.parent }
            .first { Files.exists(it.resolve("settings.gradle.kts")) }
        val daemonSource = Files.readString(repository.resolve(
            "modules/refactorkit-daemon/src/main/kotlin/org/refactorkit/daemon/DaemonSession.kt",
        ))
        val daemonFunction = daemonSource.indexOf("private fun refactorPreview")
        val daemonStart = daemonSource.indexOf("\"formatFile\" -> {", daemonFunction)
        val daemonEnd = daemonSource.indexOf("\"changeVisibility\" ->", daemonStart)
        check(daemonFunction >= 0 && daemonStart > daemonFunction && daemonEnd > daemonStart)
        val daemonBranch = daemonSource.substring(daemonStart, daemonEnd)
        check("JvmLanguageAdapters.applyJavaRefactoring" in daemonBranch) { daemonBranch }
        check("operationArgs + (\"file\" to file)" in daemonBranch) { daemonBranch }

        val mcpSource = Files.readString(repository.resolve(
            "modules/refactorkit-mcp/src/main/kotlin/org/refactorkit/mcp/McpSession.kt",
        ))
        val mcpFunction = mcpSource.indexOf("private fun toolPreviewRefactoring")
        val mcpStart = mcpSource.indexOf("\"formatFile\" -> {", mcpFunction)
        val mcpEnd = mcpSource.indexOf("\"safeDelete\" ->", mcpStart)
        check(mcpFunction >= 0 && mcpStart > mcpFunction && mcpEnd > mcpStart)
        val mcpBranch = mcpSource.substring(mcpStart, mcpEnd)
        check("JvmLanguageAdapters.applyJavaRefactoring" in mcpBranch) { mcpBranch }
        check("arguments = mapOf(\"file\" to file)" in mcpBranch) { mcpBranch }
    }
}
