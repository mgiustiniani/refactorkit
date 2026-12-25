package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import org.refactorkit.cli.RefactorKitCli
import org.refactorkit.core.JournalState
import org.refactorkit.core.TransactionLog
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JavaCliOrderedCleanupSteps {
    private val sourcePath = "src/main/java/sample/Cleanup.java"
    private val preferencesPath = ".settings/org.eclipse.jdt.core.prefs"
    private val profilePath = "profiles/cli.xml"
    private val profileName = "CLI cleanup"
    private val profileXml = """<profiles version="23"><profile kind="CodeFormatterProfile" name="$profileName" version="23">
        <setting id="org.eclipse.jdt.core.formatter.tabulation.char" value="space"/>
        <setting id="org.eclipse.jdt.core.formatter.tabulation.size" value="2"/>
        <setting id="org.eclipse.jdt.core.formatter.indentation.size" value="2"/>
        </profile></profiles>""".trimIndent()
    private val profileHash = MessageDigest.getInstance("SHA-256")
        .digest(listOf("java-formatter-profile-v1", profilePath, profileName, profileXml).joinToString("\u0000").toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val original = "package sample;\r\n\r\nimport java.util.List;\r\n\r\npublic class Cleanup{String result(){return \"😀\";}}\r\n"
    private var workspace: Path? = null
    private lateinit var expectedFiles: Map<String, String>
    private var output = ""
    private var exitCode = -1

    @Given("a saved Java file with disordered imports and formatting for CLI cleanup")
    fun prepare() {
        val root = Files.createTempDirectory("rk-cli-ordered-cleanup-").also { workspace = it }
        expectedFiles = linkedMapOf(
            sourcePath to original,
            "src/main/java/sample/Neighbor.java" to "package sample;\nclass Neighbor{}\n",
            "pom.xml" to "<project><modelVersion>4.0.0</modelVersion><groupId>sample</groupId><artifactId>cleanup</artifactId>" +
                "<version>1</version><properties><maven.compiler.release>17</maven.compiler.release></properties></project>\n",
            preferencesPath to "org.eclipse.jdt.core.formatter.tabulation.char=space\n" +
                "org.eclipse.jdt.core.formatter.tabulation.size=4\norg.eclipse.jdt.core.formatter.indentation.size=4\n",
            profilePath to profileXml,
        )
        expectedFiles.forEach { (name, contents) ->
            val file = root.resolve(name)
            Files.createDirectories(file.parent)
            Files.writeString(file, contents)
        }
    }

    @When("the caller runs cleanup-file with {string}")
    fun cleanup(authority: String) {
        val root = requireNotNull(workspace)
        val command = listOf("cleanup-file", sourcePath)
        val selectProfile = authority !in setOf("workspace style", "changed workspace style")
        val profileArgs = if (selectProfile) {
            val path = if (authority == "outside profile path") "../outside.xml" else profilePath
            listOf("--formatter-profile", path, "--formatter-profile-name", profileName)
        } else emptyList()

        call(command + profileArgs + "--preview")
        if (authority == "outside profile path") return
        assertEquals(0, exitCode, output)
        assertTrue(output.contains("Operation: cleanupFile"), output)
        assertTrue(output.contains("Status: PREVIEW") && output.contains("Evidence: STRUCTURAL"), output)
        assertTrue(output.contains("-import java.util.List;"), output)
        assertTrue(output.contains("Formatter profile SHA-256: $profileHash") == selectProfile, output)
        val snapshot = field("Snapshot:")
        val indent = " ".repeat(if (selectProfile) 2 else 4)
        val formatted = "package sample;\r\n\r\npublic class Cleanup {\r\n${indent}String result() {\r\n" +
            "$indent${indent}return \"😀\";\r\n$indent}\r\n}\r\n"
        val diff = listOf("--- a/$sourcePath", "+++ b/$sourcePath", "@@ -3,3 +3,5 @@") +
            original.lines().drop(2).dropLast(1).map { "-$it" } +
            formatted.lines().drop(2).dropLast(1).map { "+$it" }
        assertTrue(output.contains(diff.joinToString("\n", postfix = "\n")), output)
        assertFiles(expectedFiles)
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))

        if (authority == "changed profile") replaceInput(profilePath, profileXml.replace("value=\"2\"", "value=\"6\""))
        if (authority == "changed workspace style") {
            replaceInput(preferencesPath, expectedFiles.getValue(preferencesPath).replace("size=4", "size=8"))
        }
        val approval = if (selectProfile && authority != "missing approval") listOf("--formatter-profile-sha256", profileHash) else emptyList()
        val snapshotArgs = if (authority == "changed profile") emptyList() else listOf("--expected-snapshot-hash", snapshot)
        call(command + profileArgs + "--apply" + approval + snapshotArgs)
        if (authority == "matching approval" || authority == "workspace style") {
            assertEquals(0, exitCode, output)
            val transaction = field("Applied. Transaction:")
            assertFiles(expectedFiles + (sourcePath to formatted))
            call(listOf("patch", "rollback", transaction))
            assertEquals(0, exitCode, output)
            assertTrue(output.contains("Rolled back transaction $transaction."), output)
        }
    }

    @Then("the CLI reports {string} and preserves the exact saved workspace")
    fun assertOutcome(expected: String) {
        val journal = requireNotNull(workspace).resolve(".refactorkit/transactions")
        when (expected) {
            "applied and rolled back" -> {
                assertEquals(0, exitCode, output)
                val record = TransactionLog(journal).listRecordsReadOnly().single()
                assertEquals("cleanupFile", record.operation)
                assertEquals(JournalState.ROLLED_BACK, record.state)
            }
            "invalid input" -> {
                assertEquals(2, exitCode, output)
                assertTrue(output.contains("Formatter profile path must be workspace-relative"), output)
            }
            else -> {
                assertEquals(1, exitCode, output)
                assertTrue(output.contains("[$expected]"), output)
            }
        }
        if (expected != "applied and rolled back") assertFalse(Files.exists(journal))
        assertFiles(expectedFiles)
    }

    private fun field(prefix: String): String = output.lineSequence().single { it.startsWith(prefix) }.removePrefix(prefix).trim()

    private fun replaceInput(name: String, contents: String) {
        Files.writeString(requireNotNull(workspace).resolve(name), contents)
        expectedFiles += name to contents
    }

    private fun assertFiles(expected: Map<String, String>) {
        expected.forEach { (name, contents) -> assertEquals(contents, Files.readString(requireNotNull(workspace).resolve(name)), name) }
    }

    private fun call(args: List<String>) {
        val originalOut = System.out
        val originalErr = System.err
        val bytes = ByteArrayOutputStream()
        PrintStream(bytes, true, Charsets.UTF_8).use { capture ->
            try {
                System.setOut(capture)
                System.setErr(capture)
                exitCode = RefactorKitCli().run(args + listOf("--root", requireNotNull(workspace).toString()))
            } finally {
                System.setOut(originalOut)
                System.setErr(originalErr)
            }
        }
        output = bytes.toString(Charsets.UTF_8)
    }

    @After
    fun close() {
        workspace?.let { root -> Files.walk(root).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        } }
    }
}
