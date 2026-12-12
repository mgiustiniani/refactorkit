package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.*
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.CapabilityStability
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.RegisteredLanguageAdapter
import org.refactorkit.core.SemanticEvidenceKind
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.lsp.LspSession
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LspJavaBindingSteps {
    private val roots = mutableListOf<Path>()
    private lateinit var bad: LspSession
    private lateinit var good: LspSession
    private lateinit var badParams: JsonObject
    private lateinit var goodParams: JsonObject
    private lateinit var goodTarget: Path
    private var goodStart = 0
    private lateinit var badTarget: Path
    private lateinit var badCaller: Path
    private lateinit var badDraft: String
    private lateinit var saved: Map<Path, ByteArray>
    private lateinit var badResults: List<JsonElement>
    private var badRename: Result<JsonElement>? = null
    private lateinit var badActions: JsonArray

    @Given("a Java cursor has an {string} and a same-named class exists")
    fun prepare(problem: String) {
        val badRoot = temporaryRoot()
        val classA = write(badRoot, "src/main/java/alpha/Account.java", "package alpha;\npublic class Account {}\n")
        badTarget = classA
        val files = mutableListOf(classA)
        if (problem == "ambiguous imports") files.add(write(badRoot, "src/main/java/beta/Account.java", "package beta;\npublic class Account {}\n"))
        val caller = write(badRoot, "src/main/java/other/Caller.java", "package other;\nimport alpha.Account;\nclass Caller { Account value; }\n")
        badCaller = caller
        files.add(caller)
        val imports = if (problem == "missing import") "" else "import alpha.Account;\nimport beta.Account;\n"
        val draft = "package other;\n${imports}class Caller { Account value; }\n"
        badDraft = draft
        bad = initialize(badRoot)
        bad.dispatch("textDocument/didOpen", buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", caller.toUri().toString()); put("version", 1); put("text", draft) })
        })
        badParams = position(caller, if (problem == "missing import") 1 else 3, 16)
        val goodRoot = temporaryRoot()
        goodTarget = write(goodRoot, "src/main/java/alpha/Account.java", "package alpha;\npublic class Account {}\n")
        val goodLine = "class Caller { /* 😀 */ Account value; }"
        goodStart = goodLine.indexOf("Account")
        val goodCaller = write(goodRoot, "src/main/java/alpha/Caller.java", "package alpha;\n$goodLine\n")
        files.addAll(listOf(goodTarget, goodCaller)); good = initialize(goodRoot); goodParams = position(goodCaller, 1, goodStart + 1)
        saved = files.associateWith(Files::readAllBytes)
    }

    @When("LSP requests navigation and rename at the unproven Java cursor")
    fun query() {
        badResults = listOf("definition", "references", "prepareRename").map { bad.dispatch("textDocument/$it", badParams) }
        badRename = runCatching { bad.dispatch("textDocument/rename", renameParams(badParams)) }
    }

    @When("LSP requests code actions at the unproven Java cursor")
    fun queryActions() { badActions = codeActions(bad, badParams) }

    @Then("only file-scoped actions remain while a bound control offers symbol actions")
    fun verifyActions() {
        assertEquals(listOf("source.organizeImports"), badActions.map { it.jsonObject.getValue("kind").jsonPrimitive.content })
        val bound = codeActions(good, goodParams)
        val rename = bound.single { it.jsonObject.getValue("kind").jsonPrimitive.content == "refactor.rename" }.jsonObject
        val args = rename.getValue("command").jsonObject.getValue("arguments").jsonArray.single().jsonObject
        assertEquals("alpha.Account", args.getValue("symbol").jsonPrimitive.content)
        changeBad(2, "package other;\nimport alpha.Account;\nclass Caller { Account value; }\n")
        assertTrue(codeActions(bad, position(badCaller, 2, 16)).any { it.jsonObject.getValue("kind").jsonPrimitive.content == "refactor.rename" })
        changeBad(3, badDraft)
        assertEquals(1, codeActions(bad, badParams).size)
        saved.forEach { (path, bytes) -> assertTrue(Files.readAllBytes(path).contentEquals(bytes)) }
        roots.forEach { assertTrue(!Files.exists(it.resolve(".refactorkit/transactions"))) }
    }

    @Then("LSP refuses that cursor and preserves a separately bound Java control")
    fun verify() {
        assertTrue(badResults.all { it == JsonNull }, badResults.toString())
        assertEquals(JsonRpcErrorCodes.INVALID_PARAMS, assertIs<JsonRpcException>(badRename?.exceptionOrNull()).code)
        val definition = good.dispatch("textDocument/definition", goodParams).jsonObject
        assertEquals(goodTarget.toUri().toString(), definition.getValue("uri").jsonPrimitive.content)
        val prepared = good.dispatch("textDocument/prepareRename", goodParams).jsonObject
        assertEquals("Account", prepared.getValue("placeholder").jsonPrimitive.content)
        assertEquals(goodStart, prepared.getValue("range").jsonObject.getValue("start").jsonObject.getValue("character").jsonPrimitive.int)
        assertEquals(goodStart + 7, prepared.getValue("range").jsonObject.getValue("end").jsonObject.getValue("character").jsonPrimitive.int)
        assertEquals("PREVIEW", good.dispatch("textDocument/rename", renameParams(goodParams)).jsonObject.getValue("status").jsonPrimitive.content)
        changeBad(2, "package other;\nimport alpha.Account;\nclass Caller { Account value; }\n")
        val rebound = bad.dispatch("textDocument/definition", position(badCaller, 2, 16)).jsonObject
        assertEquals(badTarget.toUri().toString(), rebound.getValue("uri").jsonPrimitive.content)
        changeBad(3, badDraft)
        assertEquals(JsonNull, bad.dispatch("textDocument/definition", badParams))
        verifyRegistryAdmission()
        saved.forEach { (path, bytes) -> assertTrue(Files.readAllBytes(path).contentEquals(bytes)) }
        roots.forEach { assertTrue(!Files.exists(it.resolve(".refactorkit/transactions"))) }
    }

    private fun changeBad(version: Int, text: String) {
        bad.dispatch("textDocument/didChange", buildJsonObject {
            put("textDocument", buildJsonObject { put("uri", badCaller.toUri().toString()); put("version", version) })
            put("contentChanges", buildJsonArray { add(buildJsonObject { put("text", text) }) })
        })
    }

    private fun verifyRegistryAdmission() {
        val original = JavaAdapterRegistration.create()
        fun registry(capabilities: List<org.refactorkit.core.LanguageCapability>) = LanguageAdapterRegistry(listOf(
            RegisteredLanguageAdapter(original.descriptor.copy(capabilities = capabilities), original.adapter),
        ))
        val capabilities = original.descriptor.capabilities
        assertNotNull(registry(capabilities).compilerPositionQueries("java", "definition"))
        assertNull(registry(capabilities.filterNot { it.operation == "definition" }).compilerPositionQueries("java", "definition"))
        assertNull(registry(capabilities.map { if (it.operation == "definition") it.copy(evidence = SemanticEvidenceKind.LEXICAL) else it })
            .compilerPositionQueries("java", "definition"))
        assertNull(registry(capabilities.map { if (it.operation == "definition") it.copy(stability = CapabilityStability.REFUSED) else it })
            .compilerPositionQueries("java", "definition"))
        assertNull(registry(capabilities).compilerPositionQueries("java", "renameClass"))
    }

    private fun temporaryRoot() = Files.createTempDirectory("rk-lsp-java-binding-").also(roots::add)
    private fun write(root: Path, path: String, text: String): Path = root.resolve(path).also {
        Files.createDirectories(it.parent); Files.writeString(it, text)
    }
    private fun initialize(root: Path) = LspSession().also { it.dispatch("initialize", buildJsonObject {
        put("rootUri", root.toUri().toString())
        put("capabilities", buildJsonObject { put("workspace", buildJsonObject {
            put("workspaceEdit", buildJsonObject { put("documentChanges", true) })
        }) })
    }) }
    private fun position(path: Path, line: Int, character: Int) = buildJsonObject {
        put("textDocument", buildJsonObject { put("uri", path.toUri().toString()) })
        put("position", buildJsonObject { put("line", line); put("character", character) })
    }
    private fun renameParams(position: JsonObject) = buildJsonObject {
        position.forEach { (key, value) -> put(key, value) }; put("newName", "Customer")
    }
    private fun codeActions(session: LspSession, position: JsonObject): JsonArray = session.dispatch("textDocument/codeAction", buildJsonObject {
        put("textDocument", position.getValue("textDocument"))
        put("range", buildJsonObject { put("start", position.getValue("position")); put("end", position.getValue("position")) })
        put("context", buildJsonObject { put("diagnostics", JsonArray(emptyList())) })
    }).jsonArray
    @After fun close() { roots.forEach { it.toFile().deleteRecursively() } }
}
