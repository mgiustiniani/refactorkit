package org.refactorkit.jvm.inlinemethodrefusal

import io.cucumber.java.After
import io.cucumber.java.Scenario
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringRequest
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaProjectScanner
import org.refactorkit.jvm.refusals.KotlinJvmRefusalScenarioContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Story BDD glue for features/java-inline-method-refusal.feature
 * (REQ-JAVA-INLINE-METHOD-REFUSAL-001, row N-INLINE-METHOD of the approved J1 catalogue).
 * The feature is @implemented-and-validated against fresh Cucumber GREEN evidence (c90cd5fa).
 *
 * It drives the real production JavaLanguageAdapter.applyRefactoring with an inlineMethod
 * request on a minimal Java workspace and asserts that the DECLARED typed refusal code
 * java.inlineMethod.unsupported EQUALS the ACTUAL refusalCode the adapter returned. Production
 * JavaLanguageAdapter.applyRefactoring now has an explicit inlineMethod branch that fails
 * closed deterministically with the stable typed refusal code java.inlineMethod.unsupported,
 * an empty WorkspaceEdit, empty affected-file set, no approval, and no managed-write lease;
 * this is the GREEN state, so the suite passes (RED-to-GREEN complete).
 *
 * Scenario 3 proves the refusal leaves no persistent side effect by snapshotting the workspace
 * root content identity (SHA-256 per regular file) before the first preview and
 * asserting the set is byte-for-byte unchanged afterward (no WAL/transaction/lock/pending-plan
 * artifact and no file create/modify/delete). Observed declared-to-actual mappings are appended
 * to build/reports/cucumber/java-inline-method-refusal-codes.txt for reconciliation.
 *
 * Slice glue-shared-refusal-r002 (migration to shared refusal glue): the five Scenario 2
 * inspection/eligibility steps — the caller inspects the refusal plan, the refusal carries an
 * empty WorkspaceEdit, the refusal carries an empty affected-file set, the refusal grants no
 * approval, and the refusal grants no managed-write eligibility — moved verbatim into the
 * shared glue package org.refactorkit.jvm.refusals (KotlinJvmSharedRefusalSteps over the
 * KotlinJvmRefusalScenarioContext port). previewInlineMethod publishes the produced plan
 * into the injected scenario context, and the leaf plan field remains for the leaf Scenario 1
 * and Scenario 3 steps. Step semantics and the @After report/cleanup behavior are unchanged.
 */
class KotlinJvmInlineMethodRefusalSteps(private val context: KotlinJvmRefusalScenarioContext) {
    private val temporaryDirectories = mutableListOf<Path>()
    private lateinit var fixtureRoot: Path
    private lateinit var snapshot: ProjectSnapshot
    private var request: RefactoringRequest? = null
    private var plan: PatchPlan? = null
    private var workspaceBaseline: Map<Path, String>? = null
    private val observedRefusals = mutableListOf<ObservedRefusal>()
    private val refusalCode = "java.inlineMethod.unsupported"
    private var daemon: DaemonSession? = null
    private lateinit var savedPath: Path
    private lateinit var savedSource: String
    private lateinit var savedHash: String
    private lateinit var javaContext: JsonObject
    private lateinit var methodSelection: JsonObject

    @Given("a saved Maven fixture with a private static Java helper returning an integer expression")
    fun savedHelper() {
        fixtureRoot = temporaryDirectory("rk-jvm-inline-method-managed")
        fixtureRoot.resolve("pom.xml").writeText("""
            <project><modelVersion>4.0.0</modelVersion><groupId>fixture</groupId>
            <artifactId>inline-method</artifactId><version>1</version>
            <properties><maven.compiler.release>21</maven.compiler.release></properties></project>
        """.trimIndent())
        savedPath = Path.of("src/main/java/pkg/InlineFixture.java")
        savedSource = """
            package pkg;
            public final class InlineFixture {
              private static final int ANSWER = 42;
              public static int calculate() {
                int local = 42;
                return local + ANSWER;
              }
              private static int inlineValue() {
                return 40 + 2;
              }
              public static int calculateFromInlineMethod() {
                return inlineValue();
              }
            }
        """.trimIndent() + "\n"
        fixtureRoot.resolve(savedPath).apply { parent.createDirectories(); writeText(savedSource) }
        workspaceBaseline = snapshotWorkspaceContent(fixtureRoot)
        daemon = DaemonSession()
        savedHash = rpc("project.open", buildJsonObject { put("root", fixtureRoot.toString()) })
            .getValue("snapshotHash").jsonPrimitive.content
        val sdkHome = Path.of(System.getProperty("java.home")).toRealPath().toString()
        val context = rpc("project.context", buildJsonObject { put("sdkHome", sdkHome); put("expectedSnapshotHash", savedHash) })
        assertEquals("available", context.getValue("status").jsonPrimitive.content)
        javaContext = buildJsonObject { put("sdkHome", sdkHome); put("expectedContextHash", context.getValue("contextHash")) }
    }

    @When("the daemon resolves that Java helper at the saved method cursor")
    fun selectSavedHelper() {
        val line = savedSource.lineSequence().toList().indexOfFirst { it.contains("private static int inlineValue") }
        val selection = rpc("intelligence.query", buildJsonObject {
            put("requestId", "java-inline-method"); put("kind", "mutationSelection"); put("languageId", "java")
            put("path", savedPath.toString()); put("expectedSnapshotHash", savedHash); put("javaContext", javaContext)
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            put("position", buildJsonObject { put("line", line); put("character", 23) })
        })
        assertEquals("ready", selection.getValue("status").jsonPrimitive.content)
        methodSelection = selection.getValue("selection").jsonObject
        assertEquals("pkg.InlineFixture#inlineValue()", methodSelection.getValue("symbolId").jsonPrimitive.content)
    }

    @Then("Java Inline Method is advertised and the daemon applies and rolls back the bound call rewrite")
    fun verifyManagedHelper() {
        val catalogue = rpc("server.capabilities", buildJsonObject {})
        val contextCatalogue = catalogue.getValue("javaContextRefactoring").jsonObject
        assertTrue(contextCatalogue.getValue("operations").jsonArray.any { it.jsonPrimitive.content == "inlineMethod" },
            "Java project context omits inlineMethod")
        val capability = contextCatalogue.getValue("operationCapabilities").jsonArray.map { it.jsonObject }
            .single { it.getValue("operation").jsonPrimitive.content == "inlineMethod" }
        assertEquals("managed-stable", capability.getValue("mutationAuthority").jsonPrimitive.content)
        val plan = rpc("refactor.preview", buildJsonObject {
            put("operation", "inlineMethod"); put("languageId", "java"); put("expectedSnapshotHash", savedHash)
            put("javaContext", javaContext); put("javaSelection", methodSelection)
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
        })
        assertEquals("PREVIEW", plan.getValue("status").jsonPrimitive.content)
        assertEquals("JDT_BINDING", plan.getValue("evidence").jsonPrimitive.content)
        verifyNoWorkspaceMutation()
        val applied = rpc("refactor.apply", buildJsonObject {
            put("planId", plan.getValue("planId")); put("expectedSnapshotHash", savedHash); put("javaContext", javaContext)
        })
        assertEquals("applied", applied.getValue("status").jsonPrimitive.content)
        val changed = savedSource.replace("  private static int inlineValue() {\n    return 40 + 2;\n  }\n", "")
            .replace("return inlineValue();", "return (40 + 2);")
        assertEquals(changed, Files.readString(fixtureRoot.resolve(savedPath)))
        val rollback = rpc("patch.rollback", buildJsonObject {
            put("transactionId", applied.getValue("transactionId")); put("expectedSnapshotHash", applied.getValue("snapshotHash"))
            put("javaContext", javaContext)
        })
        assertEquals("rolledBack", rollback.getValue("status").jsonPrimitive.content)
        assertEquals(savedHash, rollback.getValue("snapshotHash").jsonPrimitive.content)
        assertEquals(savedSource, Files.readString(fixtureRoot.resolve(savedPath)))
        assertRegisteredDaemonInlineMethod()
    }

    private fun assertRegisteredDaemonInlineMethod() {
        val root = generateSequence(Path.of("").toAbsolutePath().normalize()) { it.parent }
            .first { Files.exists(it.resolve("settings.gradle.kts")) }
        val daemonSource = Files.readString(root.resolve(
            "modules/refactorkit-daemon/src/main/kotlin/org/refactorkit/daemon/DaemonSession.kt",
        ))
        val preview = daemonSource.substringAfter("private fun refactorPreview(")
        val javaInlineRoute = preview.substringAfter("\"inlineMethod\" -> {")
            .substringBefore("KotlinInlineMethodPlanner(")
        assertTrue("JvmLanguageAdapters.javaRegistry(adapter).applyRefactoring(" in javaInlineRoute,
            "The saved Java Inline Method preview must use registered compiler and mutation authority")
        assertTrue("languageId = \"java\"" in javaInlineRoute, "Inline Method must route with explicit Java authority")
    }

    private fun rpc(method: String, params: JsonObject): JsonObject = requireNotNull(daemon).dispatch(method, params).jsonObject

    // ---------------------------------------------------------- Scenario 1 Given

    @Given("^the Java adapter receives an inlineMethod refactoring request on a Java workspace$")
    fun javaAdapterReceivesInlineMethodRequest() {
        setupFixture()
        request = RefactoringRequest(
            operation = "inlineMethod",
            snapshot = snapshot,
        )
    }

    // -------------------------------------------------- Scenarios 2 & 3 Given

    @Given("^the Java adapter returns a REFUSED patch plan for an inlineMethod request$")
    fun javaAdapterReturnsRefusedPlan() {
        setupFixture()
        previewInlineMethod()
    }

    // ---------------------------------------------------------------- shared When

    @When("^the Java adapter previews the refactoring request$")
    fun javaAdapterPreviewsRequest() {
        previewInlineMethod()
    }

    @When("^the caller checks for persistent side effects$")
    fun callerChecksPersistentSideEffects() {
        // Never overwrite the baseline after the Given has already produced the refusal.
        verifyNoWorkspaceMutation()
    }

    // ------------------------------------------------------- Scenario 1 Thens

    @Then("^the adapter returns a REFUSED patch plan carrying the typed refusal code \"([^\"]+)\"$")
    fun adapterReturnsRefusedPlanWithCode(declaredCode: String) {
        val p = requireNotNull(plan)
        assertEquals(PatchStatus.REFUSED, p.status, p.toString())
        assertEquals(
            declaredCode, p.refusalCode,
            "declared refusal code '$declaredCode' did not equal the actual code '${p.refusalCode}'",
        )
        observedRefusals += ObservedRefusal(declaredCode, p.refusalCode, p.status)
    }

    @Then("^the refusal operation name is deterministically \"([^\"]+)\"$")
    fun refusalOperationNameIs(declaredOperation: String) {
        val p = requireNotNull(plan)
        assertEquals(declaredOperation, p.operation, p.toString())
    }

    @Then("^the refusal is deterministic for the same request and snapshot$")
    fun refusalIsDeterministic() {
        val first = requireNotNull(plan)
        previewInlineMethod()
        val second = requireNotNull(plan)
        // Deterministic contract: identical operation, status, refusal code, empty edit/affected
        // set, no approval, no authority lease. The PatchPlan id is a fresh random PlanId per
        // preview and is not part of the deterministic refusal contract.
        assertEquals(first.operation, second.operation, "operation must be deterministic")
        assertEquals(first.status, second.status, "status must be deterministic")
        assertEquals(first.refusalCode, second.refusalCode, "refusalCode must be deterministic")
        assertEquals(first.workspaceEdit, second.workspaceEdit, "workspaceEdit must be deterministic")
        assertEquals(first.affectedFiles, second.affectedFiles, "affectedFiles must be deterministic")
        assertEquals(first.requiresUserApproval, second.requiresUserApproval, "approval must be deterministic")
    }

    // ------------------------------------------------------- Scenario 3 Thens

    @Then("^the refusal leaves no pending actionable plan$")
    fun refusalLeavesNoPendingActionablePlan() {
        val p = requireNotNull(plan)
        assertEquals(PatchStatus.REFUSED, p.status, p.toString())
        assertTrue(!p.requiresUserApproval, "expected no pending actionable plan awaiting approval: ${p.toString()}")
    }

    @Then("^the refusal records no lock$")
    fun refusalRecordsNoLock() {
        val p = requireNotNull(plan)
        assertTrue(p.authorityLease == null, "expected no lock/authority lease on the refusal: ${p.toString()}")
        verifyNoWorkspaceMutation()
    }

    @Then("^the refusal records no WAL$")
    fun refusalRecordsNoWal() {
        verifyNoWorkspaceMutation()
    }

    @Then("^the refusal records no transaction entry$")
    fun refusalRecordsNoTransaction() {
        verifyNoWorkspaceMutation()
    }

    @Then("^the refusal mutates no file on disk$")
    fun refusalMutatesNoFileOnDisk() {
        verifyNoWorkspaceMutation()
    }

    // ------------------------------------------------------------------ helpers

    private fun setupFixture() {
        val root = temporaryDirectory("rk-jvm-inline-method-refusal")
        root.resolve("pom.xml").writeText("""
            <project>
              <modelVersion>4.0.0</modelVersion>
              <groupId>fixture</groupId><artifactId>java-refusal</artifactId><version>1</version>
              <properties><maven.compiler.release>21</maven.compiler.release></properties>
            </project>
        """.trimIndent())
        root.resolve("src/main/java/fixture/api/Calculator.java").apply {
            parent.createDirectories()
            writeText(
                "package fixture.api;\n" +
                    "public class Calculator {\n" +
                    "    public int add(int a, int b) { return a + b; }\n" +
                    "}\n",
            )
        }
        fixtureRoot = root
        snapshot = JavaProjectScanner().scan(root)
        workspaceBaseline = snapshotWorkspaceContent(root)
    }

    private fun previewInlineMethod() {
        val snap = snapshot
        val adapter = JavaLanguageAdapter()
        val req = request ?: RefactoringRequest(
            operation = "inlineMethod",
            snapshot = snap,
        )
        request = req
        plan = adapter.applyRefactoring(req)
        context.plan = plan
    }

    private fun snapshotWorkspaceContent(root: Path): Map<Path, String> {
        if (!Files.isDirectory(root)) return emptyMap()
        val files = Files.walk(root).use { stream ->
            stream.filter { path -> Files.isRegularFile(path) }.toList()
        }
        return files.associate { path -> path.normalize() to sha256(Files.readAllBytes(path)) }
    }

    private fun verifyNoWorkspaceMutation() {
        val baseline = requireNotNull(workspaceBaseline) { "persistent-side-effect baseline was not captured" }
        val current = snapshotWorkspaceContent(fixtureRoot)
        assertTrue(!Files.exists(fixtureRoot.resolve(".refactorkit")), "refusal must not create transaction/lock metadata")
        assertEquals(
            baseline, current,
            "expected no filesystem mutation on the workspace root after the refusal (no file " +
                "created, modified, or deleted; no WAL/transaction/lock/pending-plan artifact written): " +
                "${current - baseline}",
        )
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun temporaryDirectory(prefix: String): Path {
        val base = Path.of(System.getProperty("user.dir")).resolve("build/test-tmp").toAbsolutePath().normalize()
        Files.createDirectories(base)
        return Files.createTempDirectory(base, prefix).also(temporaryDirectories::add)
    }

    private fun deleteNoFollow(root: Path) {
        if (!root.exists()) return
        val paths = Files.walk(root).use { stream -> stream.toList() }
        paths.sortedByDescending(Path::getNameCount).forEach { path ->
            require(!Files.isSymbolicLink(path)) { "Temporary test cleanup refuses symbolic link: $path" }
            Files.delete(path)
        }
    }

    @After
    fun cleanup(scenario: Scenario) {
        daemon?.close()
        val reportDir = Path.of(System.getProperty("user.dir")).resolve("build/reports/cucumber")
        reportDir.createDirectories()
        val report = reportDir.resolve("java-inline-method-refusal-codes.txt")
        val lines = mutableListOf<String>()
        lines += "scenario:${scenario.name}"
        observedRefusals.forEach { lines += "  ${it.declaredCode} -> ${it.actualCode} (${it.status})" }
        plan?.let { lines += "  plan:${it.status} refusal=${it.refusalCode ?: "-"} operation=${it.operation}" }
        Files.write(report, lines, StandardOpenOption.CREATE, StandardOpenOption.APPEND)

        var cleanupFailure: Throwable? = null
        temporaryDirectories.asReversed().forEach { directory ->
            try {
                deleteNoFollow(directory)
            } catch (failure: Throwable) {
                cleanupFailure?.addSuppressed(failure) ?: run { cleanupFailure = failure }
            }
        }
        temporaryDirectories.clear()
        cleanupFailure?.let { throw it }
    }

    private data class ObservedRefusal(
        val declaredCode: String,
        val actualCode: String?,
        val status: PatchStatus,
    )
}
