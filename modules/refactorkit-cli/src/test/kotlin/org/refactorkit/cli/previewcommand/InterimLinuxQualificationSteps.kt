package org.refactorkit.cli.previewcommand

import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import io.cucumber.gherkin.GherkinParser
import io.cucumber.tagexpressions.TagExpressionParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Operational workflow fixture: parses actual YAML and executes only its scope preflight. */
class InterimLinuxQualificationSteps {
    private lateinit var event: String
    private lateinit var target: String
    private lateinit var repository: Path
    private lateinit var ci: Map<*, *>
    private lateinit var release: Map<*, *>
    private var admitted = true
    private var selected: List<String> = emptyList()
    private lateinit var sourceInventory: CStorySourceGateInventory
    private var publicationDraft: Boolean? = null
    private var publicationLatest: String? = null

    @When("the repository workflow evaluates release publication visibility")
    fun publicationVisibility() {
        val publication = steps(mapping(mapping(release["jobs"])["publish"]))
            .single { it["uses"] == "softprops/action-gh-release@v2" }
        val value = mapping(publication["with"])["draft"]
        publicationDraft = if (value is Boolean) value else Expression(requireNotNull(value).toString()).evaluate() as Boolean
        publicationLatest = Expression(requireNotNull(mapping(publication["with"])["make_latest"]).toString()).evaluate().toString()
    }

    @Then("the release publication visibility is {string}")
    fun publicationDisposition(expected: String) {
        require(expected in setOf("draft", "existing public policy"))
        assertEquals(expected == "draft", publicationDraft,
            "Publication visibility for $target; binding does not grant independent download/review approval")
        assertEquals(if (expected == "draft") "false" else "true", publicationLatest,
            "An unreviewed draft must not be requested as the latest public release")
    }

    @When("source regression inventories the admitted C Stories")
    fun inventorySourceStories() {
        sourceInventory = CStorySourceGateInventory.capture(repository)
    }

    @Then("each admitted C feature has exactly one source runner")
    fun sourceRunnersCoverCStories() {
        assertTrue(sourceInventory.featureCount > 0)
        assertTrue(sourceInventory.runnerGaps.isEmpty(), sourceInventory.runnerGaps.joinToString("\n"))
    }

    @Then("the default source filter selects every admitted C scenario")
    fun defaultFilterAdmitsCStories() {
        assertTrue(sourceInventory.caseCount > 0)
        assertTrue(sourceInventory.filterGaps.isEmpty(), sourceInventory.filterGaps.joinToString("\n"))
        println("C source regression inventory: ${sourceInventory.featureCount} features, ${sourceInventory.caseCount} cases; complete runner and default-filter coverage")
    }

    @Then("CI runs each admitted C regression case once in each installation configuration")
    fun cliRegressionPartitions() {
        val jobs = mapping(ci["jobs"])
        val partitions = setOf("ci-c-rename", "ci-c-search")
        for (job in listOf("build", "cross-platform-runtime")) {
            val build = steps(mapping(jobs[job])).single { it["name"] == "Build and test" }
            assertEquals("bash scripts/ci-cli-regression.sh remainder", build["run"])
        }
        val dedicated = mapping(jobs["cli-c-regression"])
        val matrix = mapping(mapping(dedicated["strategy"])["matrix"])["include"] as List<*>
        val assignments = matrix.map {
            val entry = mapping(it)
            assertEquals("ubuntu-24.04", entry["os"])
            entry["partition"] to entry["installation"]
        }
        val expected = partitions.flatMap { partition -> listOf("installed", "clean").map { partition to it } }
        assertEquals(expected.size, assignments.size)
        assertEquals(expected.toSet(), assignments.toSet())
        val dedicatedSteps = steps(dedicated)
        val execute = dedicatedSteps.single { it["name"] == "Run C CLI regression partition" }
        assertEquals("bash scripts/ci-cli-regression.sh \"\$CI_REGRESSION_PARTITION\"", execute["run"])
        assertEquals("\${{ matrix.partition }}", mapping(execute["env"])["CI_REGRESSION_PARTITION"])
        for ((mode, name) in listOf(
            "installed" to "Install CLI to user home for boundary tests",
            "clean" to "Prepare CLI installation boundary for clean runner",
        )) {
            val install = dedicatedSteps.single { it["name"] == name }
            assertEquals("matrix.installation == '$mode'", install["if"])
            assertTrue(dedicatedSteps.indexOf(install) < dedicatedSteps.indexOf(execute))
        }

        val filter = Path.of("modules/refactorkit-cli/src/test/resources/cucumber-filter-tags.txt")
        val expressions = cliRegressionExpressions(filter, partitions)
        val default = TagExpressionParser.parse(Files.readString(repository.resolve(filter)).trim())
        val parser = GherkinParser.builder().includeSource(false).includeGherkinDocument(false).includePickles(true).build()
        val covered = mutableSetOf<String>()
        Files.list(repository.resolve("features")).use { features ->
            features.filter { it.fileName.toString().endsWith(".feature") }.forEach { feature ->
                val expectedPartition = when (feature.fileName.toString()) {
                    "c-semantic-rename-exact-selection.feature" -> "ci-c-rename"
                    "c-compiler-symbol-search.feature" -> "ci-c-search"
                    else -> "remainder"
                }
                parser.parse(feature).use { envelopes ->
                    envelopes.forEach { envelope ->
                        require(envelope.parseError.isEmpty) { envelope.parseError.toString() }
                        envelope.pickle.ifPresent { pickle ->
                            val tags = pickle.tags.map { it.name }
                            val matches = expressions.filterValues { it.evaluate(tags) }.keys
                            val expectedMatches = if (default.evaluate(tags)) setOf(expectedPartition) else emptySet()
                            assertEquals(expectedMatches, matches, "${feature.fileName}: ${pickle.name}")
                            covered += matches
                        }
                    }
                }
            }
        }
        assertEquals(expressions.keys, covered)
    }

    @Then("CI routes each qualified Java package-migration case to the remainder")
    fun cliRegressionIncludesQualifiedPackageMigrations() {
        val filter = Path.of("modules/refactorkit-cli/src/test/resources/cucumber-filter-tags.txt")
        val expressions = cliRegressionExpressions(filter, setOf("ci-c-rename", "ci-c-search"))
        val casesByScenario = mapOf(
            "direct-java-package-migration-is-managed-through-daemon-and-mcp" to 1,
            "move-package-preserves-unrelated-java-source-text" to 1,
            "move-package-preserves-qualified-value-bindings" to 1,
            "java-moves-validate-the-destination-package-before-retaining-a-plan" to 6,
            "move-package-preserves-named-module-directives" to 3,
            "move-package-refuses-new-compiler-errors-in-named-modules" to 4,
            "cli-recipe-binds-named-package-move-to-the-project-sdk" to 5,
        ).mapKeys { (scenario, _) -> "@REQ-JAVA-PACKAGE-MIGRATION-003#$scenario" }
        val checked = mutableMapOf<String, Int>()
        val parser = GherkinParser.builder().includeSource(false).includeGherkinDocument(false).includePickles(true).build()
        val feature = repository.resolve("features/java-package-migration-provider.feature")
        parser.parse(feature).use { envelopes ->
            envelopes.forEach { envelope ->
                require(envelope.parseError.isEmpty) { envelope.parseError.toString() }
                envelope.pickle.ifPresent { pickle ->
                    val tags = pickle.tags.map { it.name }
                    val qualified = tags.filter { it in casesByScenario }.singleOrNull()
                    val matches = expressions.filterValues { it.evaluate(tags) }.keys
                    val expected = if (qualified == null) emptySet() else setOf("remainder")
                    assertEquals(expected, matches, "${pickle.name} (${qualified ?: "without a qualified scenario tag"})")
                    if (qualified != null) checked.merge(qualified, 1, Int::plus)
                }
            }
        }
        assertEquals(casesByScenario, checked, "Qualified package-migration case inventory")
    }

    private fun cliRegressionExpressions(
        filter: Path,
        partitions: Set<String>,
    ): Map<String, io.cucumber.tagexpressions.Expression> {
        val root = Files.createTempDirectory("rk-ci-cli-partitions-")
        try {
            Files.createDirectories(root.resolve(filter).parent)
            Files.copy(repository.resolve(filter), root.resolve(filter))
            Files.writeString(root.resolve("gradlew"), "#!/bin/sh\nprintf '%s\\n' \"\$@\"\n")
            assertTrue(root.resolve("gradlew").toFile().setExecutable(true))
            return (listOf("remainder") + partitions).associateWith { partition ->
                val process = ProcessBuilder("bash", repository.resolve("scripts/ci-cli-regression.sh").toString(), partition)
                    .directory(root.toFile()).redirectOutput(root.resolve("arguments").toFile()).start()
                try {
                    assertTrue(process.waitFor(20, TimeUnit.SECONDS), "CLI regression selector did not finish")
                    assertEquals(0, process.exitValue())
                } finally {
                    if (process.isAlive) process.destroyForcibly().waitFor()
                }
                val args = Files.readAllLines(root.resolve("arguments"))
                assertTrue("--parallel" in args)
                if (partition == "remainder") {
                    assertEquals("build", args.last())
                    assertFalse("--tests" in args)
                } else {
                    assertEquals(
                        listOf(":modules:refactorkit-cli:test", "--tests", JavaPreviewCommandSurfaceCucumberTest::class.java.name),
                        args.takeLast(3),
                    )
                }
                assertFalse(args.any { it.startsWith("-Dcucumber.filter.tags=") })
                TagExpressionParser.parse(
                    args.single { it.startsWith("-Drefactorkit.cli.cucumber.filter.tags=") }.substringAfter('='),
                )
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Then("the packaged follow-up preserves every gate and the {string} candidate handoff")
    fun packagedFollowUp(candidate: String) {
        val jobs = mapping(ci["jobs"])
        val build = mapping(jobs["build"])
        val followUp = mapping(jobs["packaged-follow-up"])
        assertEquals(setOf("qualification-scope", "build"), (followUp["needs"] as List<*>).toSet())
        verifyBuild(build)
        verifyFollowUp(build, followUp)
        exerciseCandidate(repository, candidate)
    }

    private fun verifyBuild(build: Map<*, *>) {
        val outputs = mapping(build["outputs"])
        assertEquals("\${{ steps.candidate.outputs.sha256 }}", outputs["candidate_sha256"])
        assertEquals("\${{ steps.candidate.outputs.artifact_name }}", outputs["candidate_artifact"])
        val steps = steps(build)
        val bind = steps.single { it["name"] == "Bind CI candidate SHA-256" }
        assertEquals("candidate", bind["id"])
        val command = bind["run"].toString()
        listOf("sha256sum -c", "packaged-maven-module-rename/candidate/refactorkit-runtime.zip.sha256",
            "--verify-only", "--source-tree", "GITHUB_RUN_ATTEMPT").forEach { assertTrue(command.contains(it)) }
        val upload = steps.single { it["name"] == "Upload intermediate CI candidate" }
        val options = mapping(upload["with"])
        assertEquals("actions/upload-artifact@v4", upload["uses"])
        assertEquals("\${{ steps.candidate.outputs.artifact_name }}", options["name"])
        assertEquals("error", options["if-no-files-found"])
        assertTrue(options["path"].toString().contains("refactorkit-runtime.zip.sha256"))
        assertTrue(upload["if"] == null && upload["continue-on-error"] == null)
        assertTrue(steps.indexOf(upload) > steps.indexOf(bind))
    }

    private fun verifyFollowUp(build: Map<*, *>, followUp: Map<*, *>) {
        val steps = steps(followUp)
        val download = steps.single { it["name"] == "Download intermediate CI candidate" }
        assertEquals("actions/download-artifact@v4", download["uses"])
        assertEquals("\${{ needs.build.outputs.candidate_artifact }}", mapping(download["with"])["name"])
        val handoff = steps.single { it["name"] == "Verify and extract the CI candidate" }
        assertTrue(handoff["run"].toString().contains("scripts/prepare-ci-runtime-candidate.py"))
        assertEquals("\${{ needs.build.outputs.candidate_sha256 }}", mapping(handoff["env"])["CI_CANDIDATE_SHA256"])
        assertTrue(steps.indexOf(handoff) > steps.indexOf(download))
        val gates = listOf("Run packaged authoritative Java diagnostics qualification", "Run packaged real TypeScript qualification",
            "Run packaged real Kotlin qualification", "Run packaged K5 move-next qualification", "Run packaged kill-during-write recovery",
            "Run reference workspace budgets", "Generate SPDX SBOM", "Upload CLI runtime distribution")
        assertTrue(gates.all { name -> steps.count { it["name"] == name } == 1 })
        assertTrue(gates.all { name -> steps.indexOfFirst { it["name"] == name } > steps.indexOf(handoff) })
        assertTrue(gates.all { name -> steps.single { it["name"] == name }.let { it["if"] == null && it["continue-on-error"] == null } })
        assertTrue(gates.all { name -> steps(build).none { it["name"] == name } })
        assertTrue(gates.map { name -> steps.indexOfFirst { it["name"] == name } }.zipWithNext().all { (a, b) -> a < b })
        verifyGateCommands(steps)
        verifyCheck(steps, "Verify candidate after qualification", "Run reference workspace budgets", "Generate SPDX SBOM")
        verifyCheck(steps, "Verify candidate before final upload", "Generate SPDX SBOM", "Upload CLI runtime distribution")
    }

    private fun verifyGateCommands(steps: List<Map<*, *>>) {
        val commands = mapOf(
            "Run packaged authoritative Java diagnostics qualification" to "python3 scripts/smoke-packaged-java-authoritative-diagnostics.py --java-scope \"\$REFACTORKIT_JAVA_SMOKE_SCOPE\"",
            "Run packaged real TypeScript qualification" to "python3 scripts/smoke-packaged-typescript.py",
            "Run packaged real Kotlin qualification" to "python3 scripts/smoke-packaged-kotlin.py",
            "Run packaged K5 move-next qualification" to "python3 scripts/smoke-packaged-k5-move-next.py",
            "Run packaged kill-during-write recovery" to "python3 scripts/smoke-packaged-kill-recovery.py",
            "Run reference workspace budgets" to "scripts/benchmark-reference.sh modules/refactorkit-cli/build/package/refactorkit/bin/refactorkit",
        )
        commands.forEach { (name, command) -> assertEquals(command, steps.single { it["name"] == name }["run"]) }
        val java = steps.single { it["name"] == "Run packaged authoritative Java diagnostics qualification" }
        assertEquals("lts", mapping(java["env"])["REFACTORKIT_JAVA_SMOKE_SCOPE"])
        assertEquals("anchore/sbom-action@v0", steps.single { it["name"] == "Generate SPDX SBOM" }["uses"])
        val upload = steps.single { it["name"] == "Upload CLI runtime distribution" }
        assertEquals("actions/upload-artifact@v4", upload["uses"])
        assertEquals("error", mapping(upload["with"])["if-no-files-found"])
    }

    private fun verifyCheck(steps: List<Map<*, *>>, name: String, after: String, before: String) {
        val check = steps.single { it["name"] == name }
        assertTrue(check["run"].toString().contains("--verify-only"))
        assertFalse(check["run"].toString().contains("--source-tree"))
        assertEquals("\${{ needs.build.outputs.candidate_sha256 }}", mapping(check["env"])["CI_CANDIDATE_SHA256"])
        assertTrue(steps.indexOf(check) > steps.indexOfFirst { it["name"] == after })
        assertTrue(steps.indexOf(check) < steps.indexOfFirst { it["name"] == before })
    }

    private fun exerciseCandidate(repository: Path, candidate: String) {
        val log = Files.createTempFile("rk-ci-handoff-story-", ".log")
        try {
            val process = ProcessBuilder("python3", "scripts/ci-candidate-handoff-story-fixture.py", candidate)
                .directory(repository.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Candidate handoff fixture timed out")
                assertEquals(0, process.exitValue(), Files.readString(log))
            } finally {
                if (process.isAlive) process.destroyForcibly().waitFor()
            }
        } finally {
            Files.deleteIfExists(log)
        }
    }

    @Given("an interim qualification request uses {string} and {string}")
    fun request(event: String, target: String) {
        this.event = event; this.target = target
        repository = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve(".github/workflows/ci.yml")) }
        ci = yaml(Files.readString(repository.resolve(".github/workflows/ci.yml")))
        release = yaml(Files.readString(repository.resolve(".github/workflows/release.yml")))
    }

    @Then("the native K5 finalizer accepts current requirement bytes and rejects drift")
    fun verifyK5RequirementBinding() {
        val log = Files.createTempFile("rk-k5-requirement-", ".log")
        try {
            val process = ProcessBuilder("python3", "-B", "scripts/test-finalize-native-k5-completion.py")
                .directory(repository.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("K5 finalizer contract timed out")
            }
            assertEquals(0, process.exitValue(), Files.readString(log))
        } finally { Files.deleteIfExists(log) }
    }

    @When("the repository workflow selects its qualification jobs")
    fun select() {
        val jobs = mapping(if (event == "release") release["jobs"] else ci["jobs"])
        if (event != "release") {
            val gate = jobs["qualification-scope"] as? Map<*, *>
            if (gate != null) {
                val step = steps(gate).single()
                assertEquals("python", step["shell"])
                val process = ProcessBuilder("/usr/bin/python3", "-c", step["run"].toString()).apply {
                    environment()["QUALIFICATION_EVENT"] = event
                    environment()["QUALIFICATION_PLATFORM"] = if (event == "workflow_dispatch") target else ""
                    redirectErrorStream(true)
                }.start()
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    process.destroyForcibly(); process.waitFor(); error("Scope preflight did not terminate")
                }
                admitted = process.exitValue() == 0
            }
        }
        selected = if (!admitted) emptyList() else jobs.filterKeys { it != "qualification-scope" }.values.flatMap { value ->
            val job = mapping(value)
            val matrix = (job["strategy"] as? Map<*, *>)?.get("matrix") as? Map<*, *>
            if (matrix == null) listOf(job["runs-on"].toString()) else {
                val include = matrix["include"]
                val rows = if (include is String) Expression(include).evaluate() else include
                when (rows) {
                    is JsonArray -> rows.map { (it as JsonObject).getValue("os").let { os -> (os as JsonPrimitive).content } }
                    is List<*> -> rows.map { mapping(it)["os"].toString() }
                    else -> error("Unsupported workflow matrix: $rows")
                }
            }
        }
    }

    @Then("the workflow host disposition is {string}")
    fun disposition(expected: String) {
        when (expected) {
            "linux only" -> {
                assertTrue(admitted)
                assertTrue(selected.isNotEmpty())
                assertTrue(selected.all { it in setOf("ubuntu-latest", "ubuntu-24.04") }, "Non-Linux runners selected: $selected")
            }
            "refused" -> { assertFalse(admitted); assertTrue(selected.isEmpty()) }
            "stable matrix" -> assertEquals(setOf("ubuntu-latest", "windows-2022", "macos-15-intel", "macos-15"), selected.toSet())
            else -> error("Unexpected disposition: $expected")
        }
        val jobs = mapping(ci["jobs"])
        assertNotNull(jobs["qualification-scope"], "Unsupported dispatch needs a failing prerequisite")
        jobs.filterKeys { it != "qualification-scope" }.forEach { (name, value) ->
            val job = mapping(value)
            val needs = job["needs"].let { if (it is List<*>) it else listOf(it) }
            assertTrue("qualification-scope" in needs, "$name bypasses the scope prerequisite")
            assertFalse(job["if"].toString().contains("always()"), "$name bypasses a failed prerequisite")
            assertFalse(job["continue-on-error"] == true, "$name masks qualification failure")
        }
    }

    @Then("interim selection preserves native verification and historical release guards")
    fun qualificationGuards() {
        val jobs = mapping(ci["jobs"])
        val nativeFinalizers = mapOf(
            "maven-move-class-native" to "finalize-native-maven-move-class-authority.py",
            "k1-k2-shared-foundations-native" to "finalize-native-k1-k2-shared-foundations.py",
            "k5-move-next-native" to "finalize-native-k5-move-next.py",
            "k5-bounded-completion-native" to "finalize-native-k5-completion.py",
        )
        nativeFinalizers.forEach { (name, script) ->
            val job = mapping(jobs[name])
            val finalizer = steps(job).single { it["run"].toString().contains("\"scripts/$script\"") }
            assertFalse(finalizer["if"] == false)
            assertTrue(finalizer["run"].toString().contains("check=True"))
            assertTrue(steps(job).any { it["uses"] == "actions/upload-artifact@v4" && it["if"] == "always()" })
        }
        assertTrue(steps(mapping(jobs["cross-platform-runtime"])).any { it["name"] == "Verify native runtime archive" })
        val runtime = mapping(mapping(release["jobs"])["build-runtime"])
        val releaseSteps = steps(runtime)
        if (event == "release") verifyReleaseBuildJdk(jobs, releaseSteps)
        listOf("Verify 0.7.0 source version before building", "Requalify 0.7.0 through existing source and packaged gates").forEach { name ->
            assertEquals("github.ref_name == 'v0.7.0'", releaseSteps.single { it["name"] == name }["if"])
        }
        assertTrue(releaseSteps.any { it["uses"] == "actions/attest-build-provenance@v2" })
        assertTrue(releaseSteps.any { it["uses"] == "anchore/sbom-action@v0" })
        val publication = steps(mapping(mapping(release["jobs"])["publish"]))
            .single { it["uses"] == "softprops/action-gh-release@v2" }
        assertEquals("\${{ github.ref_name == 'v0.7.0' || startsWith(github.ref_name, 'v0.8.') }}", mapping(publication["with"])["draft"])
    }

    private fun verifyReleaseBuildJdk(ciJobs: Map<*, *>, releaseSteps: List<Map<*, *>>) {
        val releaseJdk = mapping(releaseSteps.single { it["name"] == "Set up JDK 21 build runtime" }["with"])
        assertEquals("temurin", releaseJdk["distribution"])
        val expectedVersion = when {
            target.startsWith("v0.8.") -> {
                val ciJdk = steps(mapping(ciJobs["cross-platform-runtime"]))
                    .single { it["name"] == "Set up exact JDK 21 build runtime" }
                requireNotNull(mapping(ciJdk["with"])["java-version"]).toString()
            }
            target == "v0.7.0" -> "21.0.11+10.0.LTS"
            else -> "21"
        }
        val actualVersion = Expression(requireNotNull(releaseJdk["java-version"]).toString()).evaluate()
        assertEquals(expectedVersion, actualVersion, "Release build JDK for $target")
    }

    @Then("the {string} evidence binds the checked out package version")
    fun nativeKotlinPackageVersion(job: String) {
        val step = steps(mapping(mapping(ci["jobs"])[job])).single {
            it["name"] == "Finalize fail-closed native receipt"
        }
        val finalizer = requireNotNull(step["run"]).toString()
        val flag = "--package-version-from-source"
        val selected = if (finalizer.contains("\"$flag\"")) flag else "legacy"
        val log = Files.createTempFile("rk-native-kotlin-version-", ".log")
        try {
            val process = ProcessBuilder(
                "python3", "-B", "scripts/native-kotlin-version-story-fixture.py", job, selected,
            ).directory(repository.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("Native Kotlin receipt fixture timed out for $job")
            }
            assertEquals(0, process.exitValue(), Files.readString(log))
        } finally {
            Files.deleteIfExists(log)
        }
    }

    @Then("the clean {string} build prepares the CLI installation tripwire before regression")
    fun cleanCliBoundary(jobName: String) {
        val forRelease = event == "release"
        val workflow = if (forRelease) release else ci
        val jobSteps = steps(mapping(mapping(workflow["jobs"])[jobName]))
        val setup = jobSteps.singleOrNull { it["name"] == "Prepare CLI installation boundary for clean runner" }
        val buildName = if (forRelease) "Clean v0.8 build and complete standard regression" else "Build and test"
        assertNotNull(setup, "The clean runner needs a CLI installation tripwire")
        assertTrue(jobSteps.indexOf(setup) < jobSteps.indexOf(jobSteps.single { it["name"] == buildName }))
        assertEquals("bash", setup["shell"])
        assertEquals(if (forRelease) "startsWith(github.ref_name, 'v0.8.')" else null, setup["if"])
        val script = "scripts/prepare-ci-cli-boundary.py"
        assertEquals("python3 $script --runner-home \"\$HOME\"", setup["run"])

        val runnerHome = Files.createTempDirectory("rk-clean-cli-boundary-")
        val log = runnerHome.resolve("prepare.log").toFile()
        try {
            fun prepare(): Int {
                val process = ProcessBuilder("python3", "-B", script, "--runner-home", runnerHome.toString())
                    .directory(repository.toFile()).redirectErrorStream(true).redirectOutput(log).start()
                if (!process.waitFor(20, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    error("Runner CLI boundary preparation timed out")
                }
                return process.exitValue()
            }
            val prepared = prepare()
            assertEquals(0, prepared, log.readText())
            val root = runnerHome.resolve(".local/share/refactorkit")
            val launcher = root.resolve("bin/refactorkit")
            assertTrue(Files.isRegularFile(launcher) && Files.isExecutable(launcher))
            assertEquals(listOf("bin", "bin/refactorkit"), Files.walk(root).use { paths ->
                paths.filter { it != root }.map { root.relativize(it).toString() }.sorted().toList()
            })
            val firstBytes = Files.readString(launcher)
            assertTrue(firstBytes.startsWith("#!/bin/sh\n") && firstBytes.endsWith("exit 97\n"))
            assertEquals(1, prepare(), "A second preparation must refuse the existing installation")
            assertEquals(firstBytes, Files.readString(launcher))
        } finally {
            runnerHome.toFile().deleteRecursively()
        }
    }

    @Then("the native Maven move-class receipt passes the {string} control")
    fun mavenMoveClassReceipt(control: String) {
        val test = when (control) {
            "exact tagged feature" -> "test_complete_revision_bound_receipt_passes"
            "historical feature" -> "test_historical_feature_receipt_passes"
            "wrong matrix identity" -> "test_matrix_cannot_select_the_other_reviewed_feature"
            "changed scenario bytes" -> "test_changed_feature_bytes_refuse_even_with_matching_matrix"
            else -> error("Unexpected Maven move-class receipt control $control")
        }
        val job = mapping(mapping(ci["jobs"])["maven-move-class-native"])
        val policy = steps(job).single { it["name"] == "Test native receipt finalizer" }
        val script = "scripts/test-finalize-native-maven-move-class-authority.py"
        assertTrue(policy["run"].toString().contains("\"$script\""))
        val log = Files.createTempFile("rk-maven-native-receipt-", ".log")
        try {
            val process = ProcessBuilder("python3", "-B", script, "NativeMavenMoveClassFinalizerTest.$test")
                .directory(repository.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("Maven move-class receipt fixture timed out")
            }
            assertEquals(0, process.exitValue(), Files.readString(log))
        } finally {
            Files.deleteIfExists(log)
        }
    }

    @When("the C qualification toolchain is prepared for workflow test tasks")
    fun prepareCQualificationToolchain() {
        val ciSteps = steps(mapping(mapping(ci["jobs"])["build"]))
        val ciSetup = ciSteps.single { it["name"] == "Prepare the pinned Clang 22.1.8 C qualification toolchain" }
        assertEquals("bash scripts/prepare-clang-qualification-toolchain.sh", ciSetup["run"])
        assertEquals("bash", ciSetup["shell"])
        assertEquals(null, ciSetup["if"])
        assertTrue(ciSteps.indexOf(ciSetup) < ciSteps.indexOf(ciSteps.single { it["name"] == "Build and test" }))

        val releaseSteps = steps(mapping(mapping(release["jobs"])["build-runtime"]))
        val releaseSetup = releaseSteps.single { it["name"] == "Prepare the pinned Clang 22.1.8 C qualification toolchain" }
        assertEquals("bash scripts/prepare-clang-qualification-toolchain.sh", releaseSetup["run"])
        assertEquals("startsWith(github.ref_name, 'v0.8.')", releaseSetup["if"])
        assertTrue(releaseSteps.indexOf(releaseSetup) < releaseSteps.indexOf(releaseSteps.single { it["name"] == "Clean build and test" }))
    }

    @Then("CI verifies the official LLVM 22.1.8 Linux archive and its tool identities")
    fun verifyPinnedToolchain() {
        val script = Files.readString(repository.resolve("scripts/prepare-clang-qualification-toolchain.sh"))
        listOf(
            "https://github.com/llvm/llvm-project/releases/download/llvmorg-22.1.8/LLVM-22.1.8-Linux-X64.tar.xz",
            "df0e1ecf16caf3489a272a5eea4eec9b0d82878f6477fa309504f918a0006384",
            "31a40dc31f3c15a47aa119aa148f339bf363d8f61202ddbdacbd3f24b71ba113",
            "aacb4651e1886b98c5413369fc1789f4ca2d4fa5b94fdf0de4f48c98a52d4324",
            "b60fe916a9d98bfd0f317a210f6a06dfde1217ebb0b605da697ef211208d3bcf",
            "a99d309f3cadea7fd7203ebec873bc165fc0c9ee0694ba4015c9902a5debf3a3",
            "sha256sum --check --strict",
            "-print-resource-dir",
            "\"\$clang\" --version --no-default-config",
            "\"\$clang\" -dumpmachine --no-default-config",
            "\"\$clang\" -print-resource-dir --no-default-config",
            "include/stddef.h",
            "LLVM-22.1.8-Linux-X64",
            "\${archive_root}/bin/clang-22",
            "\${archive_root}/bin/clangd",
            "\${archive_root}/bin/clang-format",
            "\${archive_root}/lib/libclang-cpp.so.22.1",
            "\${archive_root}/lib/clang/22",
            "include/llvm/Support/LICENSE.TXT",
            "rm -f \"\$archive\"",
            "GITHUB_ENV",
        ).forEach { assertTrue(script.contains(it), "Pinned toolchain setup is missing: $it") }
    }

    @Then("every C unit and CLI test task receives that toolchain explicitly")
    fun forwardToolchainToTests() {
        val property = "refactorkit.c.qualificationToolchain"
        val environment = "REFACTORKIT_C_QUALIFICATION_TOOLCHAIN"
        val gradle = Files.readString(repository.resolve("build.gradle.kts"))
        assertTrue(gradle.contains("tasks.withType<Test>().configureEach"), "Shared Gradle test configuration is missing")
        assertTrue(gradle.contains("project.path in setOf(\":modules:refactorkit-c\", \":modules:refactorkit-cli\")"))
        assertTrue(gradle.contains("project.providers.environmentVariable(\"$environment\")"), "The shared build does not read the CI qualification path")
        assertTrue(gradle.contains("systemProperty(\"$property\", it)"), "The shared build does not pass the qualification path to Test JVMs")
    }

    @Then("default C qualification retains native evidence in distinct task report directories")
    fun retainNativeEvidenceByDefault() {
        val selectors = mapOf(
            "compilerRuntimeEvidence" to "REFACTORKIT_C_COMPILER_RUNTIME_EVIDENCE",
            "formatterRuntimeEvidence" to "REFACTORKIT_C_FORMATTER_RUNTIME_EVIDENCE",
            "runtimeDiscoveryEvidence" to "REFACTORKIT_C_RUNTIME_DISCOVERY_EVIDENCE",
            "runtimeManifestEvidence" to "REFACTORKIT_C_RUNTIME_MANIFEST_EVIDENCE",
        )
        val taskReports = repository.resolve("modules/refactorkit-cli/build/reports/c-qualification/test")
        val destinations = selectors.map { (key, environmentKey) ->
            val actual = Path.of(assertNotNull(System.getProperty("refactorkit.c.$key"),
                "Default Gradle source tests did not provision $key")).toAbsolutePath().normalize()
            val configuredDestination = System.getenv(environmentKey)?.let(Path::of)?.toAbsolutePath()?.normalize()
            if (configuredDestination == null) assertEquals(taskReports, actual.parent, "Default native reports must belong to this task/module")
            else assertEquals(configuredDestination, actual, "An explicit native report selector must be retained")
            assertTrue(Files.isDirectory(actual), "Gradle did not create $actual before running the Story")
            actual
        }
        assertEquals(selectors.size, destinations.toSet().size, "Independent native consumers must not share their reports")
    }

    @Then("v0.8 release tests use the same qualified toolchain without changing v0.7 gates")
    fun preserveReleaseBoundary() {
        val releaseSteps = steps(mapping(mapping(release["jobs"])["build-runtime"]))
        val setup = releaseSteps.single { it["name"] == "Prepare the pinned Clang 22.1.8 C qualification toolchain" }
        assertEquals("startsWith(github.ref_name, 'v0.8.')", setup["if"])
        val genericBuild = releaseSteps.single { it["name"] == "Clean build and test" }
        assertEquals("\${{ github.ref_name != 'v0.7.0' && !startsWith(github.ref_name, 'v0.8.') }}", genericBuild["if"])
        assertEquals("\${{ matrix.gradle }} clean build --no-daemon", genericBuild["run"])
        val capture = releaseSteps.single { it["name"] == "Capture exact v0.8 source and native qualification inputs" }
        val currentBuild = releaseSteps.single { it["name"] == "Clean v0.8 build and complete standard regression" }
        assertEquals("startsWith(github.ref_name, 'v0.8.')", capture["if"])
        assertEquals("startsWith(github.ref_name, 'v0.8.')", currentBuild["if"])
        assertTrue(currentBuild["run"].toString().contains("clean build goldenTest --no-daemon --no-build-cache"))
        assertTrue(releaseSteps.indexOf(setup) < releaseSteps.indexOf(capture))
        assertTrue(releaseSteps.indexOf(capture) < releaseSteps.indexOf(currentBuild))
        val historicalBuild = releaseSteps.single { it["name"] == "Clean 0.7.0 build and complete standard regression" }
        assertEquals("github.ref_name == 'v0.7.0'", historicalBuild["if"])
        assertTrue(releaseSteps.indexOf(setup) < releaseSteps.indexOf(currentBuild))
    }

    // SnakeYAML is already on the runtime through the Java recipe module. No dependency is added.
    private fun yaml(text: String): Map<*, *> {
        val optionsClass = Class.forName("org.yaml.snakeyaml.LoaderOptions")
        val options = optionsClass.getConstructor().newInstance()
        val safe = Class.forName("org.yaml.snakeyaml.constructor.SafeConstructor")
            .getConstructor(optionsClass).newInstance(options)
        val yamlClass = Class.forName("org.yaml.snakeyaml.Yaml")
        val parser = yamlClass.getConstructor(Class.forName("org.yaml.snakeyaml.constructor.BaseConstructor")).newInstance(safe)
        return mapping(yamlClass.getMethod("load", String::class.java).invoke(parser, text))
    }

    private fun mapping(value: Any?): Map<*, *> = value as? Map<*, *> ?: error("Expected YAML object: $value")
    private fun steps(job: Map<*, *>): List<Map<*, *>> = (job["steps"] as List<*>).map(::mapping)

    /** Small independent evaluator for the actual matrix's documented expression subset. */
    private inner class Expression(raw: String) {
        private val body = raw.trim().removePrefix("\${{").removeSuffix("}}").trim()
        private val lexer = Regex("'[^']*'|\\|\\||&&|==|[(),]|[A-Za-z_][A-Za-z0-9_.]*")
        private val tokens = lexer.findAll(body).map { it.value }.toList()
        private var index = 0
        fun evaluate(): Any? {
            assertEquals(body.filterNot(Char::isWhitespace), tokens.joinToString("").filterNot(Char::isWhitespace))
            return disjunction().also { assertEquals(tokens.size, index, "Unconsumed workflow expression") }
        }
        private fun disjunction(): Any? {
            var left = conjunction()
            while (take("||")) { val right = conjunction(); left = if (truth(left)) left else right }
            return left
        }
        private fun conjunction(): Any? {
            var left = equality()
            while (take("&&")) { val right = equality(); left = if (truth(left)) right else left }
            return left
        }
        private fun equality(): Any? {
            val left = atom()
            return if (take("==")) left == atom() else left
        }
        private fun atom(): Any? {
            if (take("(")) return disjunction().also { expect(")") }
            val token = tokens.getOrNull(index++) ?: error("Incomplete workflow expression")
            if (token.startsWith("'")) return token.removeSurrounding("'")
            return when (token) {
                "github.event_name" -> event
                "github.ref_name" -> target
                "inputs.qualification_platform" -> if (event == "workflow_dispatch") target else ""
                "fromJSON" -> { expect("("); val json = disjunction(); expect(")"); Json.parseToJsonElement(json.toString()) }
                "startsWith" -> {
                    expect("("); val value = disjunction(); expect(","); val prefix = disjunction(); expect(")")
                    value.toString().startsWith(prefix.toString(), ignoreCase = true)
                }
                "contains" -> {
                    expect("("); val value = disjunction(); expect(","); val item = disjunction(); expect(")")
                    value.toString().contains(item.toString(), ignoreCase = true)
                }
                else -> error("Unsupported workflow expression token: $token")
            }
        }
        private fun truth(value: Any?): Boolean = value != null && value != false && value != ""
        private fun take(token: String): Boolean = if (tokens.getOrNull(index) == token) { index++; true } else false
        private fun expect(token: String) = assertTrue(take(token), "Expected '$token' in workflow expression")
    }
}

/** Read-only scheduling evidence from actual source suites and Cucumber's Gherkin/tag parsers. */
private data class CStorySourceGateInventory(
    val featureCount: Int,
    val caseCount: Int,
    val runnerGaps: List<String>,
    val filterGaps: List<String>,
) {
    companion object {
        fun capture(repository: Path): CStorySourceGateInventory {
            val features = Files.list(repository.resolve("features")).use { paths ->
                paths.filter { path ->
                    val name = path.fileName.toString()
                    name.endsWith(".feature") && (name.startsWith("c-") || name.startsWith("interim-"))
                }.sorted().toList()
            }
            val runnerResources = mutableMapOf<String, MutableList<Path>>()
            val resource = Regex("@SelectClasspathResource\\(\"([^\"]+)\"\\)")
            Files.list(repository.resolve("modules")).use { modules ->
                modules.forEach { module ->
                    val testSources = module.resolve("src/test")
                    if (Files.isDirectory(testSources)) Files.walk(testSources).use { paths ->
                        paths.filter { Files.isRegularFile(it) && it.fileName.toString().let { name ->
                            name.endsWith(".kt") || name.endsWith(".java")
                        } }.forEach { source ->
                            val text = Files.readString(source)
                            if ("@IncludeEngines(\"cucumber\")" in text) resource.findAll(text).forEach { match ->
                                runnerResources.getOrPut(match.groupValues[1]) { mutableListOf() }.add(repository.relativize(source))
                            }
                        }
                    }
                }
            }
            val runnerGaps = features.mapNotNull { feature ->
                val owners = runnerResources[feature.fileName.toString()].orEmpty()
                if (owners.size == 1) null else "${feature.fileName}: expected one source runner, found ${owners.size}: $owners"
            }
            // A module's default belongs to its own Test task. The LSP module
            // has no default tag restriction; CLI's allowlist must not govern it.
            val defaultFilters = runnerResources.values.flatten().map { it.subpath(0, 2) }.distinct().associateWith { module ->
                val file = repository.resolve(module).resolve("src/test/resources/cucumber-filter-tags.txt")
                TagExpressionParser.parse(if (Files.isRegularFile(file)) Files.readString(file).trim() else "")
            }
            val parser = GherkinParser.builder().includeSource(false).includeGherkinDocument(false).includePickles(true).build()
            val filterGaps = mutableListOf<String>()
            var caseCount = 0
            features.forEach { feature ->
                val owner = runnerResources[feature.fileName.toString()]?.singleOrNull()
                val expression = owner?.let { defaultFilters.getValue(it.subpath(0, 2)) }
                parser.parse(feature).use { envelopes -> envelopes.forEach { envelope ->
                    require(envelope.parseError.isEmpty) { "Invalid admitted feature $feature: ${envelope.parseError}" }
                    envelope.pickle.ifPresent { pickle ->
                        caseCount++
                        if (expression?.evaluate(pickle.tags.map { it.name }) == false) {
                            filterGaps += "${feature.fileName}:${pickle.name}: excluded by the default source filter"
                        }
                    }
                } }
            }
            return CStorySourceGateInventory(features.size, caseCount, runnerGaps, filterGaps)
        }
    }
}
