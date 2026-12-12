package org.refactorkit.cli.previewcommand

import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import io.cucumber.tagexpressions.TagExpressionParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.refactorkit.cli.packagedmavenmodulerename.LauncherOracle
import org.refactorkit.cli.packagedmavenmodulerename.QualifiedLauncherOracles
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PackagedLauncherOracleSteps {
    private lateinit var historical: Map<String, LauncherOracle>
    private lateinit var selected: Map<String, LauncherOracle>

    @Given("the published 0.7 Maven rename launcher identities remain frozen")
    fun historicalOracle() {
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
        val resource = root.resolve(
            "modules/refactorkit-cli/src/packagedMavenModuleRenameQualificationTest/resources/" +
                "org/refactorkit/cli/packagedmavenmodulerename/qualification-oracle.json",
        )
        val values = Json.parseToJsonElement(Files.readString(resource)).jsonObject.getValue("launcherEntries").jsonObject
        historical = values.mapValues { (_, value) ->
            val entry = value.jsonObject
            LauncherOracle(
                entry.getValue("posixMode").jsonPrimitive.content,
                entry.getValue("sha256").jsonPrimitive.content,
            )
        }
        assertEquals(
            mapOf(
                "refactorkit" to "fa9cd72b54f269d76053da247665cb931ff39631d1ac38c7b55aaa0c9dcadef3",
                "refactorkit-daemon" to "21dcd303596607fd8287d30f0a674a925917856215f10dbb32c8e6e725262219",
                "refactorkit-mcp" to "6b9112d4d45d179d7dd81868834d4cbdea8f56f2cd34f78ec1c1b3cf670e99e4",
            ),
            historical.mapValues { it.value.sha256 },
        )
        assertEquals(historical, QualifiedLauncherOracles.select("0.7.0-SNAPSHOT", historical))
        assertEquals(historical, QualifiedLauncherOracles.select("0.7.0", historical))
    }

    @When("the Maven rename qualification selects launcher identities for version {string}")
    fun select(version: String) { selected = QualifiedLauncherOracles.select(version, historical) }

    @Then("it expects the independently recorded 0.8 launchers and refuses an unknown version")
    fun validateSelection() {
        val expected = mapOf(
            "refactorkit" to "a438949e5d2eac728e22c6d7591f634983c7c332e90b77700b9a4086e2caa1a6",
            "refactorkit-daemon" to "174b20f9d998cf6fd1da77ed7e261616a7a35507d35cef4e0eee2c62cb042355",
            "refactorkit-mcp" to "cf913e7de7abe6bd4eeafc78cbbb5fbdf66d9dac7e997b06d0245f90b992685c",
        )
        assertEquals(expected, selected.mapValues { it.value.sha256 })
        assertEquals(setOf("0755"), selected.values.map { it.posixMode }.toSet())
        assertFailsWith<IllegalArgumentException> { QualifiedLauncherOracles.select("0.9.0", historical) }
        assertFailsWith<IllegalArgumentException> { QualifiedLauncherOracles.select("0.8.0-SNAPSHOT", historical) }
    }

    @Then("the default CLI regression selects this launcher oracle scenario")
    fun selectedByDefault() {
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
        val filter = Files.readString(root.resolve("modules/refactorkit-cli/src/test/resources/cucumber-filter-tags.txt"))
        val tags = listOf("@REQ-C17-PACKAGED-LAUNCHER-ORACLE-001",
            "@REQ-C17-PACKAGED-LAUNCHER-ORACLE-001#select-versioned-packaged-launcher-identities")
        assertTrue(TagExpressionParser.parse(filter.trim()).evaluate(tags), "Default regression excludes the launcher oracle")
    }
}
