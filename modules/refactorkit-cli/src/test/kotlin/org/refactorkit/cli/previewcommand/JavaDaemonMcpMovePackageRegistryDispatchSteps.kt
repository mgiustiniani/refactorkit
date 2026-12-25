package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.And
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
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.TransactionLog
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.mcp.McpSession
import java.nio.file.Files
import java.nio.file.Path

class JavaDaemonMcpMovePackageRegistryDispatchSteps {
    private lateinit var owned: Path
    private lateinit var root: Path
    private lateinit var sdk: Path
    private lateinit var baseline: Map<String, String>
    private lateinit var daemonContext: JsonObject
    private lateinit var daemonPreview: JsonObject
    private lateinit var daemonApplied: JsonObject
    private lateinit var daemonAppliedTree: Map<String, String>
    private lateinit var daemonRollback: JsonObject
    private lateinit var mcp: McpSession
    private lateinit var mcpContext: JsonObject
    private lateinit var mcpPreview: String
    private lateinit var mcpApplied: String
    private lateinit var mcpAppliedTree: Map<String, String>
    private lateinit var mcpRollback: String
    private lateinit var mcpAvailableRefactorings: String
    private var daemonStaleRefusal: JsonRpcException? = null
    private var transactionsBeforeFreshApply = -1
    private var transactionsAfterDaemonApply = -1
    private var transactionsAfterMcpApply = -1
    private var daemon: DaemonSession? = null

    @Given("an isolated two-module Java reactor for managed package-route qualification")
    fun createWorkspace() {
        owned = Files.createTempDirectory("rk-java-managed-move-package-")
        root = owned.resolve("reactor")
        sdk = Path.of(System.getProperty("java.home"))
        write("pom.xml", """
            <project><modelVersion>4.0.0</modelVersion><groupId>com.acme</groupId><artifactId>reactor</artifactId><version>1.0</version><packaging>pom</packaging>
              <properties><maven.compiler.release>8</maven.compiler.release></properties><modules><module>library</module><module>app</module></modules>
            </project>
        """.trimIndent() + "\n")
        write("library/pom.xml", """
            <project><modelVersion>4.0.0</modelVersion><parent><groupId>com.acme</groupId><artifactId>reactor</artifactId><version>1.0</version><relativePath>../pom.xml</relativePath></parent><artifactId>library</artifactId></project>
        """.trimIndent() + "\n")
        write("app/pom.xml", """
            <project><modelVersion>4.0.0</modelVersion><groupId>com.acme</groupId><artifactId>app</artifactId><version>1.0</version>
              <parent><groupId>com.acme</groupId><artifactId>reactor</artifactId><version>1.0</version><relativePath>../pom.xml</relativePath></parent>
              <dependencies><dependency><groupId>com.acme</groupId><artifactId>library</artifactId><version>1.0</version></dependency></dependencies>
            </project>
        """.trimIndent() + "\n")
        write("library/src/main/java/com/acme/old/PublicAdapter.java", "package com.acme.old;\npublic class PublicAdapter { PackageHelper helper; }\n")
        write("library/src/main/java/com/acme/old/PackageHelper.java", "package com.acme.old;\nclass PackageHelper {}\n")
        write("library/src/main/java/com/acme/old/package-info.java", "@Deprecated\npackage com.acme.old;\n")
        write("library/src/test/java/com/acme/old/AdapterTest.java", "package com.acme.old;\nclass AdapterTest { PublicAdapter value; }\n")
        write("library/src/main/java/com/acme/old/sub/Child.java", "package com.acme.old.sub;\nimport com.acme.old.PublicAdapter;\nclass Child { PublicAdapter value; String path = \"src/main/java/com/acme/old/PublicAdapter.java\"; String nested = \"com.acme.old.sub\"; }\n")
        write("app/src/main/java/com/acme/app/App.java", "package com.acme.app;\nimport com.acme.old.PublicAdapter;\nclass App { PublicAdapter value; String packageName = \"com.acme.old\"; }\n")
        write("library/target/generated-sources/annotations/com/acme/old/Generated.java", "package com.acme.old;\nclass Generated {}\n")
        baseline = exactTree()

        daemon = DaemonSession()
        val opened = daemon!!.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
        daemonContext = daemon!!.dispatch("project.context", buildJsonObject {
            put("expectedSnapshotHash", opened.getValue("snapshotHash").jsonPrimitive.content)
            put("sdkHome", sdk.toString())
        }).jsonObject
        check(daemonContext.getValue("status").jsonPrimitive.content == "available") { daemonContext.toString() }
        mcp = McpSession()
    }

    @When("daemon and MCP each preview apply and roll back the registered package move")
    fun exerciseBothSurfaces() {
        daemonPreview = previewDaemon()
        check(baseline == exactTree()) { "Daemon preview modified workspace files" }

        val app = root.resolve("app/src/main/java/com/acme/app/App.java")
        val originalApp = Files.readAllBytes(app)
        Files.writeString(app, String(originalApp, Charsets.UTF_8) + "// stale after preview\n")
        try {
            daemon!!.dispatch("refactor.apply", buildJsonObject {
                put("planId", daemonPreview.getValue("planId").jsonPrimitive.content)
                put("expectedSnapshotHash", daemonPreview.getValue("snapshot").jsonObject.getValue("hash").jsonPrimitive.content)
                put("javaContext", daemonContextFor(daemonContext))
            })
        } catch (failure: JsonRpcException) {
            daemonStaleRefusal = failure
        } finally {
            Files.write(app, originalApp)
        }
        transactionsBeforeFreshApply = transactionCount()
        check(daemonStaleRefusal?.data?.jsonObject?.get("refusalCode")?.jsonPrimitive?.content == "java.context.snapshotStale") {
            "Stale daemon plan was not refused: ${daemonStaleRefusal?.message}"
        }
        check(transactionsBeforeFreshApply == 0) { "Stale Apply created a transaction" }

        daemonPreview = previewDaemon()
        daemonApplied = daemon!!.dispatch("refactor.apply", buildJsonObject {
            put("planId", daemonPreview.getValue("planId").jsonPrimitive.content)
            put("expectedSnapshotHash", daemonPreview.getValue("snapshot").jsonObject.getValue("hash").jsonPrimitive.content)
            put("javaContext", daemonContextFor(daemonContext))
        }).jsonObject
        daemonAppliedTree = exactTree()
        transactionsAfterDaemonApply = transactionCount()
        val daemonHash = daemonApplied.getValue("snapshotHash").jsonPrimitive.content
        daemonRollback = daemon!!.dispatch("patch.rollback", buildJsonObject {
            put("transactionId", daemonApplied.getValue("transactionId").jsonPrimitive.content)
            put("expectedSnapshotHash", daemonHash)
            put("javaContext", daemonContextFor(daemonContext))
        }).jsonObject
        check(baseline == exactTree()) { "Daemon rollback did not restore exact paths and bytes" }

        callMcp("project_scan", buildJsonObject { put("root", root.toString()) })
        mcpContext = Json.parseToJsonElement(callMcp("java_project_context", buildJsonObject {
            put("sdkHome", sdk.toString())
        })).jsonObject.getValue("javaContext").jsonObject
        mcpPreview = callMcp("preview_refactoring", buildJsonObject {
            put("operation", "movePackage")
            put("languageId", "java")
            put("expectedSnapshotHash", mcpContext.getValue("expectedSnapshotHash"))
            put("javaContext", mcpContext)
            put("arguments", buildJsonObject {
                put("fromPackage", "com.acme.old")
                put("toPackage", "com.acme.migrated")
            })
        })
        check(baseline == exactTree()) { "MCP preview modified workspace files" }
        val planId = mcpPreview.lineSequence().single { it.trimStart().startsWith("Plan ID") }
            .substringAfter(':').trim()
        mcpApplied = callMcp("apply_refactoring", buildJsonObject {
            put("planId", planId)
            put("javaContext", mcpContext)
        })
        mcpAppliedTree = exactTree()
        transactionsAfterMcpApply = transactionCount()
        val transactionId = mcpApplied.lineSequence().single { it.startsWith("Transaction ID:") }
            .substringAfter(':').trim()
        val diagnostics = callMcp("diagnostics", buildJsonObject {
            put("languageId", "java")
            put("jdkHome", sdk.toString())
        })
        check(diagnostics == "No diagnostics.") { diagnostics }
        mcpRollback = callMcp("rollback_refactoring", buildJsonObject {
            put("transactionId", transactionId)
            put("javaContext", mcpContext)
        })
        check(baseline == exactTree()) { "MCP rollback did not restore exact paths and bytes" }
    }

    @Then("both surfaces preserve preview, exact package scope, generated sources, and rollback bytes")
    fun verifyBothSurfaces() {
        check(daemonPreview.getValue("status").jsonPrimitive.content == "PREVIEW") { daemonPreview.toString() }
        check(daemonPreview.getValue("operation").jsonPrimitive.content == "movePackage") { daemonPreview.toString() }
        check(daemonPreview.getValue("structuredDiff").jsonArray.count {
            it.jsonObject.getValue("type").jsonPrimitive.content == "renameFile"
        } == 4) { daemonPreview.toString() }
        check(daemonApplied.getValue("status").jsonPrimitive.content == "applied") { daemonApplied.toString() }
        check(daemonRollback.getValue("status").jsonPrimitive.content == "rolledBack") { daemonRollback.toString() }
        check(transactionsAfterDaemonApply == 1) { "Daemon Apply must create one managed transaction" }

        check("Operation: movePackage" in mcpPreview) { mcpPreview }
        check("Status   : PREVIEW" in mcpPreview) { mcpPreview }
        check(mcpApplied.startsWith("Applied successfully.")) { mcpApplied }
        check(transactionsAfterMcpApply == 2) { "Daemon and MCP must each commit one managed transaction" }
        check(mcpRollback.startsWith("Rolled back transaction ")) { mcpRollback }
        check(daemonAppliedTree == mcpAppliedTree) { "Daemon and MCP must produce the same managed workspace edit" }
        check("library/src/main/java/com/acme/migrated/PublicAdapter.java" in mcpAppliedTree)
        check("library/src/main/java/com/acme/migrated/PackageHelper.java" in mcpAppliedTree)
        check("library/src/main/java/com/acme/migrated/package-info.java" in mcpAppliedTree)
        check("library/src/test/java/com/acme/migrated/AdapterTest.java" in mcpAppliedTree)
        check("app/src/main/java/com/acme/app/App.java" in mcpAppliedTree)
        check("library/src/main/java/com/acme/old/sub/Child.java" in mcpAppliedTree)
        check("library/target/generated-sources/annotations/com/acme/old/Generated.java" in mcpAppliedTree)
        check("library/target/generated-sources/annotations/com/acme/migrated/Generated.java" !in mcpAppliedTree)
        check(baseline == exactTree()) { "Final rollback must restore original paths and bytes" }
    }

    @And("daemon and MCP advertise movePackage as stable and withhold arbitrary recipe execution")
    fun verifyDiscovery() {
        val daemonCapabilities = daemon!!.dispatch("server.capabilities", buildJsonObject { }).jsonObject
        val daemonJava = daemonCapabilities.getValue("languageKernel").jsonObject
            .getValue("adapters").jsonArray.map { it.jsonObject }
            .single { it.getValue("languageId").jsonPrimitive.content == "java" }
        val daemonMove = daemonJava.getValue("capabilities").jsonArray.map { it.jsonObject }
            .single { it.getValue("operation").jsonPrimitive.content == "movePackage" }
        check(daemonMove.getValue("stability").jsonPrimitive.content == "stable")
        check(daemonMove.getValue("mutationAuthority").jsonPrimitive.content == "managed-stable")
        val daemonOperations = daemonCapabilities.getValue("javaContextRefactoring").jsonObject
            .getValue("operations").jsonArray.map { it.jsonPrimitive.content }
        check("movePackage" in daemonOperations)
        check("recipe" !in daemonOperations)
        val wrongDaemonLanguage = try {
            daemon!!.dispatch("refactor.preview", buildJsonObject {
                put("operation", "movePackage")
                put("languageId", "kotlin")
                put("expectedSnapshotHash", daemonPreview.getValue("snapshot").jsonObject.getValue("hash"))
                put("javaContext", daemonContextFor(daemonContext))
                put("arguments", buildJsonObject {
                    put("fromPackage", "com.acme.old")
                    put("toPackage", "com.acme.migrated")
                })
            })
            null
        } catch (failure: JsonRpcException) {
            failure
        }
        check(wrongDaemonLanguage?.code == org.refactorkit.core.JsonRpcErrorCodes.INVALID_PARAMS) {
            "Daemon movePackage must reject a non-Java languageId"
        }

        val mcpInitialized = mcp.dispatch("initialize", buildJsonObject { }).jsonObject
        val mcpJava = mcpInitialized.getValue("refactorkitLanguageKernel").jsonObject
            .getValue("adapters").jsonArray.map { it.jsonObject }
            .single { it.getValue("languageId").jsonPrimitive.content == "java" }
        val mcpMove = mcpJava.getValue("capabilities").jsonArray.map { it.jsonObject }
            .single { it.getValue("operation").jsonPrimitive.content == "movePackage" }
        check(mcpMove.getValue("stability").jsonPrimitive.content == "stable")
        check(mcpMove.getValue("mutationAuthority").jsonPrimitive.content == "managed-stable")
        val tools = mcp.dispatch("tools/list", buildJsonObject { }).jsonObject
        val previewTool = tools.getValue("tools").jsonArray.map { it.jsonObject }
            .single { it.getValue("name").jsonPrimitive.content == "preview_refactoring" }
        val operationSchema = previewTool.getValue("inputSchema").jsonObject
            .getValue("properties").jsonObject.getValue("operation").jsonObject
        check("movePackage" in operationSchema.getValue("description").jsonPrimitive.content)
        mcpAvailableRefactorings = callMcp("available_refactorings", buildJsonObject {
            put("languageId", "java")
            put("symbol", "com.acme.old.PublicAdapter")
        })
        check("movePackage" in mcpAvailableRefactorings) { mcpAvailableRefactorings }
        check("recipe" !in mcpAvailableRefactorings) { mcpAvailableRefactorings }

        val wrongMcpLanguage = mcp.dispatch("tools/call", buildJsonObject {
            put("name", "preview_refactoring")
            put("arguments", buildJsonObject {
                put("operation", "movePackage")
                put("languageId", "kotlin")
                put("expectedSnapshotHash", mcpContext.getValue("expectedSnapshotHash"))
                put("javaContext", mcpContext)
                put("arguments", buildJsonObject {
                    put("fromPackage", "com.acme.old")
                    put("toPackage", "com.acme.migrated")
                })
            })
        }).jsonObject
        check(wrongMcpLanguage["isError"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true) {
            "MCP movePackage must reject a non-Java languageId"
        }

        val unsupported = mcp.dispatch("tools/call", buildJsonObject {
            put("name", "preview_refactoring")
            put("arguments", buildJsonObject {
                put("operation", "recipe")
                put("languageId", "java")
                put("expectedSnapshotHash", mcpContext.getValue("expectedSnapshotHash"))
                put("javaContext", mcpContext)
                put("arguments", buildJsonObject { })
            })
        }).jsonObject
        check(unsupported["isError"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true) {
            "Java arbitrary recipe execution must remain unavailable: $unsupported"
        }
    }

    private fun previewDaemon(): JsonObject {
        val opened = daemon!!.dispatch("project.open", buildJsonObject { put("root", root.toString()) }).jsonObject
        daemonContext = daemon!!.dispatch("project.context", buildJsonObject {
            put("expectedSnapshotHash", opened.getValue("snapshotHash").jsonPrimitive.content)
            put("sdkHome", sdk.toString())
        }).jsonObject
        check(daemonContext.getValue("status").jsonPrimitive.content == "available") { daemonContext.toString() }
        return daemon!!.dispatch("refactor.preview", buildJsonObject {
            put("operation", "movePackage")
            put("languageId", "java")
            put("expectedSnapshotHash", opened.getValue("snapshotHash"))
            put("javaContext", daemonContextFor(daemonContext))
            put("arguments", buildJsonObject {
                put("fromPackage", "com.acme.old")
                put("toPackage", "com.acme.migrated")
            })
        }).jsonObject
    }

    private fun daemonContextFor(authority: JsonObject) = buildJsonObject {
        put("sdkHome", sdk.toString())
        put("expectedContextHash", authority.getValue("contextHash").jsonPrimitive.content)
    }

    private fun callMcp(name: String, arguments: JsonObject): String {
        val result = mcp.dispatch("tools/call", buildJsonObject {
            put("name", name)
            put("arguments", arguments)
        }).jsonObject
        check(result["isError"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() != true) { result.toString() }
        return result.getValue("content").jsonArray.single().jsonObject
            .getValue("text").jsonPrimitive.content
    }

    private fun transactionCount(): Int = TransactionLog(root.resolve(".refactorkit/transactions")).listRecords().size

    private fun write(relative: String, text: String) {
        val file = root.resolve(relative)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    private fun exactTree(): Map<String, String> = Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) && !root.relativize(it).startsWith(".refactorkit") }
            .toList().associate { file ->
                root.relativize(file).toString().replace('\\', '/') to
                    java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(file))
            }
    }

    @After
    fun close() {
        daemon?.close()
        if (::mcp.isInitialized) mcp.close()
        if (::owned.isInitialized) Files.walk(owned).use { paths ->
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}
