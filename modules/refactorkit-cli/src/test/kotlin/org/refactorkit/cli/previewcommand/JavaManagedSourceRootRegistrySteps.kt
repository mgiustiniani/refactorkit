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
import org.refactorkit.cli.RefactorKitCli
import org.refactorkit.core.FileEdit
import org.refactorkit.core.JournalState
import org.refactorkit.core.MutationAuthority
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.core.TransactionLog
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.java.recipe.RecipeDefinition
import org.refactorkit.java.recipe.RecipeEngine
import org.refactorkit.java.recipe.RecipeResult
import org.refactorkit.java.recipe.StepDef
import org.refactorkit.jvm.JvmLanguageAdapters
import org.refactorkit.mcp.McpSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class JavaManagedSourceRootRegistrySteps {
    private lateinit var root: Path
    private lateinit var original: Map<Path, ByteArray>
    private val sourceRoot = Path.of("source/src/main/java")
    private val targetRoot = Path.of("target/src/main/java")
    private val operation = "moveSourceRoot"
    private val selection = mapOf("from" to "source/src/main/java", "to" to "target/src/main/java")
    private val journal by lazy { TransactionLog(root.resolve(".refactorkit/transactions")) }

    @Given("a Maven reactor has two Java files under one root and an empty destination module")
    fun createWorkspace() {
        root = Files.createTempDirectory("rk-managed-source-root-")
        write("pom.xml", """
            <project><modelVersion>4.0.0</modelVersion><groupId>example</groupId>
            <artifactId>reactor</artifactId><version>1</version><packaging>pom</packaging>
            <properties><maven.compiler.release>21</maven.compiler.release></properties>
            <modules><module>source</module><module>target</module></modules></project>
        """.trimIndent())
        listOf("source", "target").forEach { module ->
            write("$module/pom.xml", """
                <project><modelVersion>4.0.0</modelVersion>
                <parent><groupId>example</groupId><artifactId>reactor</artifactId><version>1</version></parent>
                <artifactId>$module</artifactId></project>
            """.trimIndent())
        }
        write("$sourceRoot/example/shared/Counter.java",
            "package example.shared;\npublic record Counter(int value) {}\n")
        write("$sourceRoot/example/shared/CounterFactory.java",
            "package example.shared;\npublic class CounterFactory { Counter create() { return new Counter(1); } }\n")
        original = projectFiles()
    }

    @When("the CLI, daemon, MCP and a recipe preview and apply the Java source-root move")
    fun exerciseManagedCallers() {
        val registry = JvmLanguageAdapters.javaRegistry(JavaLanguageAdapter())
        val capability = registry.descriptors().single().capabilities.single { it.operation == operation }
        assertEquals(MutationAuthority.MANAGED_STABLE, capability.mutationAuthority)
        val snapshot = JavaProjectScanner().scan(root)
        val plan = registry.applyRefactoring("java", RefactoringRequest(operation, arguments = selection, snapshot = snapshot))
        assertEquals(PatchStatus.PREVIEW, plan.status, plan.summary)
        assertEquals(RefactoringEvidence.STRUCTURAL, plan.evidence)
        assertTrue(plan.requiresUserApproval)
        val renames = original.keys.filter { it.startsWith(sourceRoot) }
            .map { FileEdit.Rename(it, targetRoot.resolve(sourceRoot.relativize(it))) }.toSet()
        assertEquals(2, renames.size)
        assertEquals(renames, plan.workspaceEdit.edits.toSet())
        assertReadOnlyPreview(0)

        val command = listOf("java", "move-source-root", "--from", selection.getValue("from"), "--to", selection.getValue("to"))
        cli(command + "--preview")
        assertReadOnlyPreview(0)
        cli(command + "--apply")
        cli(listOf("patch", "rollback", verifyApplied(renames)))
        assertReadOnlyPreview(1)

        DaemonSession().use { daemon ->
            daemon.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
            val preview = daemon.dispatch("refactor.preview", moveRequest()).jsonObject
            assertEquals("PREVIEW", preview.field("status"))
            assertEquals(renames, preview.getValue("structuredDiff").jsonArray.map { item ->
                val edit = item.jsonObject
                assertEquals("renameFile", edit.field("type"))
                FileEdit.Rename(Path.of(edit.field("path")), Path.of(edit.field("newPath")))
            }.toSet())
            assertReadOnlyPreview(1)
            val apply = daemon.dispatch("refactor.apply", buildJsonObject { put("planId", preview.field("planId")) }).jsonObject
            assertEquals("applied", apply.field("status"))
            val transactionId = verifyApplied(renames)
            assertEquals(transactionId, apply.field("transactionId"))
            val rolled = daemon.dispatch("patch.rollback", buildJsonObject { put("transactionId", transactionId) }).jsonObject
            assertEquals("rolledBack", rolled.field("status"))
        }
        assertReadOnlyPreview(2)

        McpSession().use { mcp ->
            tool(mcp, "project_scan", buildJsonObject { put("root", root.toString()) })
            val preview = tool(mcp, "preview_refactoring", moveRequest())
            assertTrue(preview.contains("Status   : PREVIEW"), preview)
            assertTrue(preview.contains("Evidence : STRUCTURAL"), preview)
            val planId = preview.lineSequence().single { it.startsWith("Plan ID") }.substringAfter(':').trim()
            assertReadOnlyPreview(2)
            val apply = tool(mcp, "apply_refactoring", buildJsonObject { put("planId", planId) })
            val transactionId = verifyApplied(renames)
            assertTrue(apply.contains("Transaction ID: $transactionId"), apply)
            val rolled = tool(mcp, "rollback_refactoring", buildJsonObject { put("transactionId", transactionId) })
            assertEquals("Rolled back transaction $transactionId.", rolled)
        }
        assertReadOnlyPreview(3)

        val recipe = RecipeDefinition("java.relocate-root", "Relocate source root", steps = listOf(StepDef(operation, selection)))
        val engine = RecipeEngine()
        val staged = assertIs<RecipeResult.Preview>(engine.run(recipe, emptyMap(), root))
        assertEquals(renames, staged.stepPlans.single().plan?.workspaceEdit?.edits?.toSet())
        assertReadOnlyPreview(3)
        val applied = assertIs<RecipeResult.Applied>(engine.run(recipe, emptyMap(), root, dryRun = false))
        val transactionId = verifyApplied(renames, "recipe:${recipe.id}")
        assertEquals(transactionId, applied.transactionIds.single())
        cli(listOf("patch", "rollback", transactionId))
    }

    @Then("each managed transaction rolls back the move and restores the original reactor bytes")
    fun verifyRestoration() {
        assertReadOnlyPreview(4)
        assertEquals(mapOf(operation to 3, "recipe:java.relocate-root" to 1),
            journal.listRecordsReadOnly().groupingBy { it.operation }.eachCount())
    }

    @After
    fun cleanup() {
        if (::root.isInitialized) {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private fun assertReadOnlyPreview(remainingRecords: Int) {
        assertProjectFiles(original)
        val records = journal.listRecordsReadOnly()
        assertEquals(remainingRecords, records.size)
        assertTrue(records.all { it.state == JournalState.ROLLED_BACK }, records.toString())
    }

    private fun verifyApplied(renames: Set<FileEdit.Rename>, expectedOperation: String = operation): String {
        val translated = renames.associate { it.path to it.newPath }
        assertProjectFiles(original.mapKeys { (path, _) -> translated[path] ?: path })
        val transaction = journal.listRecordsReadOnly().single { it.state == JournalState.APPLIED }
        assertEquals(expectedOperation, transaction.operation)
        assertEquals(renames, transaction.forwardEdit.edits.toSet())
        return transaction.transaction.id.value
    }

    private fun projectFiles(): Map<Path, ByteArray> = Files.walk(root).use { paths ->
        paths.iterator().asSequence().filter(Files::isRegularFile)
            .filterNot { it.startsWith(root.resolve(".refactorkit")) }
            .associate { root.relativize(it) to Files.readAllBytes(it) }
    }

    private fun assertProjectFiles(expected: Map<Path, ByteArray>) {
        val actual = projectFiles()
        assertEquals(expected.keys, actual.keys)
        expected.forEach { (path, bytes) -> assertContentEquals(bytes, actual.getValue(path), path.toString()) }
    }

    private fun cli(command: List<String>) {
        assertEquals(0, RefactorKitCli().run(command + listOf("--root", root.toString())), command.toString())
    }

    private fun moveRequest() = buildJsonObject {
        put("operation", operation)
        put("arguments", buildJsonObject { selection.forEach { (key, value) -> put(key, value) } })
    }

    private fun tool(mcp: McpSession, name: String, arguments: JsonObject): String {
        val result = mcp.dispatch("tools/call", buildJsonObject {
            put("name", name)
            put("arguments", arguments)
        }).jsonObject
        assertTrue(result["isError"]?.jsonPrimitive?.content != "true", result.toString())
        return result.getValue("content").jsonArray.single().jsonObject.field("text")
    }

    private fun JsonObject.field(name: String) = getValue(name).jsonPrimitive.content

    private fun write(path: String, text: String) {
        val target = root.resolve(path)
        Files.createDirectories(target.parent)
        Files.writeString(target, text)
    }
}
