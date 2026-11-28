package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.refactorkit.daemon.DaemonSession
import org.refactorkit.core.ImmutableEditorOverlay
import org.refactorkit.core.ImmutableEditorOverlayDocument
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class KotlinStandaloneScriptSteps {
    private lateinit var root: Path
    private lateinit var toolchain: JsonObject
    private lateinit var valid: String
    private lateinit var broken: String
    private lateinit var ready: JsonObject
    private lateinit var definition: JsonObject
    private lateinit var diagnostics: JsonObject
    private lateinit var directive: JsonObject
    private lateinit var stale: JsonObject
    private lateinit var draftReads: Map<String, JsonObject>
    private lateinit var draftText: String
    private lateinit var invalidDraft: String

    @Given("a saved standalone Kotlin script with local overloads and a body sentinel")
    fun savedScript() {
        val compiler = System.getenv("REFACTORKIT_KOTLIN_DRAFT_COMPILER")
        assumeTrue(!compiler.isNullOrBlank(), "Set the qualified standalone compiler configuration file")
        toolchain = Json.parseToJsonElement(Files.readString(Path.of(compiler!!))).jsonObject
        root = Files.createTempDirectory("refactorkit-standalone-script-story-")
        val sentinel = root.resolve("body-executed").toUri().toASCIIString()
        valid = """
            fun answer(value: Int): Int = value + 1
            fun answer(value: String): Int = value.length
            val seed: Int = 41
            val result: Int = /* 😀 */ answer(seed)
            if (result == 42) java.nio.file.Files.writeString(java.nio.file.Path.of(java.net.URI.create("$sentinel")), "unexpected")
        """.trimIndent() + "\n"
        broken = valid.replace("answer(seed)", "missingAnswer(seed)")
        Files.writeString(root.resolve("Demo.kts"), valid)
        Files.writeString(root.resolve("Broken.kts"), broken)
        Files.writeString(root.resolve("Directive.kts"), "@file:DependsOn(\"example.invalid:unavailable:0\")\nval seed = 41\n")
    }

    @When("the daemon reads standalone Kotlin script diagnostics and definitions")
    fun queryScript() {
        DaemonSession().use { daemon ->
            val snapshot = daemon.dispatch("project.open", buildJsonObject {
                put("root", root.toString())
                put("resolveDependencies", false)
            }).jsonObject.getValue("snapshotHash")
            fun request(path: String, kind: String, position: JsonObject? = null, digest: String? = null) =
                daemon.dispatch("kotlin.script.query", buildJsonObject {
                    put("requestId", "$path-$kind")
                    put("kind", kind); put("path", path); put("host", "standalone")
                    put("expectedSnapshotHash", snapshot)
                    put("sourceAuthority", buildJsonObject {
                        put("kind", "saved-snapshot"); put("path", path)
                        put("contentSha256", digest ?: hash(Files.readString(root.resolve(path))))
                    })
                    put("toolchain", toolchain)
                    position?.let { put("position", it) }
                }).jsonObject
            ready = request("Demo.kts", "diagnostics")
            val call = valid.lineSequence().elementAt(3).indexOf("answer")
            definition = request("Demo.kts", "definition", position(3, call))
            diagnostics = request("Broken.kts", "diagnostics")
            directive = request("Directive.kts", "diagnostics")
            stale = request("Demo.kts", "diagnostics", digest = "0".repeat(64))
        }
    }

    @Then("the script reads attest exact saved ranges without evaluating the body")
    fun attestScript() {
        assertEquals(JsonPrimitive("ready"), ready["status"], ready.toString())
        assertEquals(JsonPrimitive("k2-psi-frontend-only"), ready["analysisMode"])
        assertEquals(0, ready.getValue("diagnostics").jsonArray.size)
        assertEquals(JsonPrimitive("ready"), definition["status"], definition.toString())
        assertEquals(ready["scriptContextHash"], definition["scriptContextHash"])
        assertEquals(JsonPrimitive(hash(valid)), definition["sourceAuthority"]?.jsonObject?.get("contentSha256"))
        assertEquals(buildJsonObject { put("Demo.kts", hash(valid)) }, definition["definitionContentSha256"])
        assertEquals(buildJsonObject {
            put("path", "Demo.kts")
            put("range", buildJsonObject { put("start", position(0, 4)); put("end", position(0, 10)) })
        }, definition.getValue("locations").jsonArray.single())
        assertEquals(JsonPrimitive("ready"), diagnostics["status"], diagnostics.toString())
        assertNotEquals(ready["scriptContextHash"], diagnostics["scriptContextHash"])
        val error = diagnostics.getValue("diagnostics").jsonArray.map { it.jsonObject }
            .single { it["code"] == JsonPrimitive("UNRESOLVED_REFERENCE") }
        val start = broken.lineSequence().elementAt(3).indexOf("missingAnswer")
        assertEquals(buildJsonObject {
            put("start", position(3, start)); put("end", position(3, start + "missingAnswer".length))
        }, error["range"])
        assertEquals(JsonPrimitive("kotlin.scriptDirectiveUnsupported"), directive["error"]?.jsonObject?.get("code"))
        assertEquals(JsonPrimitive("kotlin.scriptAuthorityStale"), stale["error"]?.jsonObject?.get("code"))
        assertEquals(valid, Files.readString(root.resolve("Demo.kts")))
        assertEquals(broken, Files.readString(root.resolve("Broken.kts")))
        assertFalse(Files.exists(root.resolve("body-executed")))
        Files.walk(root).use { paths ->
            assertFalse(paths.anyMatch { it.fileName.toString().endsWith(".class") || it.fileName.toString() == "transactions" })
        }
    }

    @When("the daemon reads one immutable standalone Kotlin script draft")
    fun readDraft() = readDraftAndSaved(outlineAndHover = false)

    @When("the daemon outlines and explains standalone Kotlin script bindings")
    fun readOutlineAndHover() = readDraftAndSaved(outlineAndHover = true)

    private fun readDraftAndSaved(outlineAndHover: Boolean) {
        draftText = valid.replace("fun answer(value: String)", "\n\nfun answer(value: String)").replace("answer(seed)", "answer(\"x\")")
        if (outlineAndHover) draftText = draftText.replace("val seed", "val onlyInDraft = 0\nval seed")
        invalidDraft = draftText.replace("answer(\"x\")", "unresolvedDraft(\"x\")")
        DaemonSession().use { daemon ->
            val snapshot = daemon.dispatch("project.open", buildJsonObject {
                put("root", root.toString()); put("resolveDependencies", false)
            }).jsonObject.getValue("snapshotHash")
            val path = "Demo.kts"
            fun query(kind: String, text: String, version: Long, point: JsonObject? = null,
                overrides: Map<String, JsonPrimitive> = emptyMap()): JsonObject {
                val request = buildJsonObject {
                    put("requestId", "$kind-$version"); put("kind", kind); put("path", path); put("host", "standalone")
                    put("expectedSnapshotHash", snapshot); put("toolchain", toolchain)
                    put("expectedBaseContentSha256", hash(valid)); put("expectedDocumentVersion", version)
                    put("expectedDocumentSha256", hash(text))
                    put("expectedOverlayHash", ImmutableEditorOverlay.computeHash(listOf(
                        ImmutableEditorOverlayDocument(Path.of(path), version, text),
                    )))
                    put("sourceAuthority", buildJsonObject {
                        put("kind", "immutable-editor-overlay")
                        put("documents", buildJsonArray { add(buildJsonObject {
                            put("path", path); put("version", version); put("content", text)
                        }) })
                    })
                    point?.let { put("position", it) }
                }
                return daemon.dispatch("kotlin.script.query", JsonObject(request + overrides)).jsonObject
            }
            fun savedQuery(kind: String, point: JsonObject? = null) = daemon.dispatch("kotlin.script.query", buildJsonObject {
                put("requestId", "saved-$kind"); put("kind", kind); put("path", path); put("host", "standalone")
                put("expectedSnapshotHash", snapshot); put("toolchain", toolchain)
                point?.let { put("position", it) }
                put("sourceAuthority", buildJsonObject {
                    put("kind", "saved-snapshot"); put("path", path); put("contentSha256", hash(valid))
                })
            }).jsonObject
            val savedPosition = position(3, valid.lineSequence().elementAt(3).indexOf("answer"))
            if (outlineAndHover) {
                val call = position(6, draftText.lineSequence().elementAt(6).indexOf("answer"))
                draftReads = mapOf(
                    "saved-outline" to savedQuery("outline"),
                    "saved-hover" to savedQuery("hover", savedPosition),
                    "draft-outline" to query("outline", draftText, 12),
                    "draft-hover" to query("hover", draftText, 12, call),
                    "broken-hover" to query("hover", invalidDraft, 13, call),
                    "stale-outline" to query("outline", draftText, 12,
                        overrides = mapOf("expectedDocumentVersion" to JsonPrimitive(13))),
                )
                return
            }
            val column = draftText.lineSequence().elementAt(5).indexOf("answer")
            val original = savedQuery("definition", savedPosition)
            draftReads = mapOf(
                "saved" to original,
                "draft" to query("definition", draftText, 12, position(5, column)),
                "clean" to query("diagnostics", draftText, 12),
                "broken" to query("diagnostics", invalidDraft, 13),
                "base" to query("diagnostics", draftText, 12, overrides = mapOf("expectedBaseContentSha256" to JsonPrimitive("0".repeat(64)))),
                "version" to query("diagnostics", draftText, 12, overrides = mapOf("expectedDocumentVersion" to JsonPrimitive(13))),
                "content" to query("diagnostics", draftText, 12, overrides = mapOf("expectedDocumentSha256" to JsonPrimitive(hash(valid)))),
                "overlay" to query("diagnostics", draftText, 12, overrides = mapOf("expectedOverlayHash" to JsonPrimitive("0".repeat(64)))),
            )
        }
    }

    @Then("the draft explains its own ranges and preserves the saved script")
    fun attestDraft() {
        fun ready(key: String): JsonObject = draftReads.getValue(key).also {
            assertEquals(JsonPrimitive("ready"), it["status"], it.toString())
        }
        val saved = ready("saved")
        val draft = ready("draft")
        val clean = ready("clean")
        val broken = ready("broken")
        fun destination(result: JsonObject) = result.getValue("locations").jsonArray.single().jsonObject["range"]
        fun nameRange(line: Int) = buildJsonObject { put("start", position(line, 4)); put("end", position(line, 10)) }
        assertEquals(nameRange(0), destination(saved))
        assertEquals(nameRange(3), destination(draft))
        assertEquals(buildJsonObject { put("Demo.kts", hash(draftText)) }, draft["definitionContentSha256"])
        assertEquals(draft["scriptContextHash"], clean["scriptContextHash"])
        assertNotEquals(draft["scriptContextHash"], saved["scriptContextHash"])
        assertNotEquals(draft["scriptContextHash"], broken["scriptContextHash"])
        val authority = draft.getValue("sourceAuthority").jsonObject
        assertEquals(JsonPrimitive("immutable-editor-overlay"), authority["kind"])
        assertEquals(draft["snapshotHash"], authority["baseSnapshotHash"])
        assertEquals(JsonPrimitive(hash(valid)), authority["baseContentSha256"])
        assertEquals(JsonPrimitive(ImmutableEditorOverlay.computeHash(listOf(
            ImmutableEditorOverlayDocument(Path.of("Demo.kts"), 12, draftText),
        ))), authority["overlayHash"])
        assertEquals(buildJsonObject { put("path", "Demo.kts"); put("version", 12); put("contentSha256", hash(draftText)) },
            authority.getValue("documents").jsonArray.single())
        assertEquals(0, clean.getValue("diagnostics").jsonArray.size)
        val error = broken.getValue("diagnostics").jsonArray.map { it.jsonObject }
            .single { it["code"] == JsonPrimitive("UNRESOLVED_REFERENCE") }
        val column = invalidDraft.lineSequence().elementAt(5).indexOf("unresolvedDraft")
        assertEquals(buildJsonObject {
            put("start", position(5, column)); put("end", position(5, column + "unresolvedDraft".length))
        }, error["range"])
        for ((key, code) in listOf("base" to "kotlin.scriptAuthorityStale", "version" to "kotlin.scriptOverlayStale",
            "content" to "kotlin.scriptOverlayStale", "overlay" to "kotlin.scriptOverlayStale")) {
            val result = draftReads.getValue(key)
            assertEquals(JsonPrimitive("refused"), result["status"])
            assertEquals(JsonPrimitive(code), result["error"]?.jsonObject?.get("code"))
            assertFalse("locations" in result || "diagnostics" in result)
        }
        assertEquals(valid, Files.readString(root.resolve("Demo.kts")))
        assertFalse(Files.exists(root.resolve("body-executed")))
        Files.walk(root).use { paths ->
            assertFalse(paths.anyMatch { it.fileName.toString().endsWith(".class") || it.fileName.toString() == "transactions" })
        }
    }

    @Then("the outline and hover attest the selected script bytes without evaluation")
    fun attestOutlineAndHover() {
        fun ready(key: String) = draftReads.getValue(key).also {
            assertEquals(JsonPrimitive("ready"), it["status"], it.toString())
        }
        for ((key, text, version) in listOf(Triple("saved", valid, 0), Triple("draft", draftText, 12))) {
            val outline = ready("$key-outline")
            val hover = ready("$key-hover")
            assertEquals(outline["scriptContextHash"], hover["scriptContextHash"])
            assertEquals(outline["sourceAuthority"], hover["sourceAuthority"])
            assertEquals(JsonPrimitive(false), outline["truncated"])
            val symbols = outline.getValue("symbols").jsonArray.map { it.jsonObject }
            val expected = if (version == 0) listOf("answer", "answer", "seed", "result")
                else listOf("answer", "answer", "onlyInDraft", "seed", "result")
            assertEquals(expected.map(::JsonPrimitive), symbols.map { it.getValue("name") })
            val line = if (version == 0) 3 else 6
            val column = text.lineSequence().elementAt(line).indexOf("answer")
            val type = if (version == 0) "Int" else "String"
            assertEquals(buildJsonObject {
                put("text", "fun answer(value: kotlin.$type): kotlin.Int")
                put("range", buildJsonObject { put("start", position(line, column)); put("end", position(line, column + 6)) })
            }, hover["hover"])
        }
        for ((key, code) in listOf("broken-hover" to "kotlin.scriptHoverUnavailable", "stale-outline" to "kotlin.scriptOverlayStale")) {
            val result = draftReads.getValue(key)
            assertEquals(JsonPrimitive("refused"), result["status"])
            assertEquals(JsonPrimitive(code), result["error"]?.jsonObject?.get("code"))
            assertFalse("hover" in result || "symbols" in result)
        }
        assertEquals(valid, Files.readString(root.resolve("Demo.kts")))
        assertFalse(Files.exists(root.resolve("body-executed")))
        Files.walk(root).use { paths ->
            assertFalse(paths.anyMatch { it.fileName.toString().endsWith(".class") || it.fileName.toString() == "transactions" })
        }
    }

    @When("the daemon completes and describes local standalone script calls")
    fun readCallAssist() {
        val completed = valid.replace("val seed: Int = 41", """
            fun render(value: Int, add: Int): Int = value + add
            fun render(text: String, count: Int): Int = text.length * count
            val seed: Int = 41
        """.trimIndent()).replace("answer(seed)", "render(seed, 1)")
        valid = completed
        val prefixScript = completed.replace("render(seed, 1)", "ren(seed, 1)")
        Files.writeString(root.resolve("Demo.kts"), completed)
        Files.writeString(root.resolve("Completion.kts"), prefixScript)
        DaemonSession().use { daemon ->
            val snapshot = daemon.dispatch("project.open", buildJsonObject {
                put("root", root.toString()); put("resolveDependencies", false)
            }).jsonObject.getValue("snapshotHash")
            fun assist(kind: String, path: String, base: String, draft: String? = null, stale: Boolean = false): JsonObject {
                val line = (draft ?: base).lineSequence().elementAt(5)
                val column = if (kind == "completion") line.indexOf("ren") + 3 else line.lastIndexOf('1')
                return daemon.dispatch("kotlin.script.query", buildJsonObject {
                    put("requestId", "$kind-${draft != null}-$stale"); put("kind", kind); put("host", "standalone"); put("path", path)
                    put("expectedSnapshotHash", snapshot); put("toolchain", toolchain); put("position", position(5, column))
                    if (draft != null) {
                        val buffer = ImmutableEditorOverlayDocument(Path.of(path), 12, draft)
                        put("expectedBaseContentSha256", hash(base)); put("expectedDocumentSha256", hash(draft))
                        put("expectedDocumentVersion", if (stale) 13 else 12)
                        put("expectedOverlayHash", ImmutableEditorOverlay.computeHash(listOf(buffer)))
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "immutable-editor-overlay")
                            put("documents", buildJsonArray { add(buildJsonObject {
                                put("path", path); put("version", 12); put("content", draft)
                            }) })
                        })
                    } else {
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "saved-snapshot"); put("path", path); put("contentSha256", hash(base))
                        })
                    }
                }).jsonObject
            }
            val prefixDraft = prefixScript.replace("ren(seed, 1)", "ren(\"x\", 1)")
            val completedDraft = completed.replace("render(seed, 1)", "render(\"x\", 1)")
            draftReads = mapOf(
                "completion-saved" to assist("completion", "Completion.kts", prefixScript),
                "completion-draft" to assist("completion", "Completion.kts", prefixScript, prefixDraft),
                "stale" to assist("completion", "Completion.kts", prefixScript, prefixDraft, stale = true),
                "signature-saved" to assist("signatureHelp", "Demo.kts", completed),
                "signature-draft" to assist("signatureHelp", "Demo.kts", completed, completedDraft),
            )
        }
    }

    @Then("script assist attests the selected overload and buffer without evaluation")
    fun attestCallAssist() {
        fun ready(key: String) = draftReads.getValue(key).also {
            assertEquals(JsonPrimitive("ready"), it["status"], it.toString())
        }
        for ((mode, params) in listOf(
            "saved" to listOf("value: kotlin.Int", "add: kotlin.Int"),
            "draft" to listOf("text: kotlin.String", "count: kotlin.Int"),
        )) {
            val expected = "fun render(${params.joinToString(", ")}): kotlin.Int"
            val completion = ready("completion-$mode")
            val item = completion.getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(true), completion["incomplete"])
            assertEquals(JsonPrimitive("render"), item["insertText"])
            assertEquals(JsonPrimitive(expected), item["detail"])
            val signature = ready("signature-$mode")
            assertEquals(JsonPrimitive(1), signature["activeParameter"])
            val selected = signature.getValue("signatures").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(expected), selected["label"])
            assertEquals(params, selected.getValue("parameters").jsonArray.map { parameter ->
                val bounds = parameter.jsonObject
                expected.substring(bounds.getValue("labelStart").toString().toInt(), bounds.getValue("labelEnd").toString().toInt())
            })
        }
        assertEquals(JsonPrimitive("kotlin.scriptOverlayStale"), draftReads["stale"]?.get("error")?.jsonObject?.get("code"))
        assertEquals(valid, Files.readString(root.resolve("Demo.kts")))
        assertFalse(Files.exists(root.resolve("body-executed")))
    }

    @When("the daemon finds usages of a standalone script overload")
    fun readScriptUsages() {
        val path = "Demo.kts"
        valid += """
            val second = answer(21)
            val other = answer("x")
            val alias: (Int) -> Int = ::answer
            fun unused(): Int = 0
        """.trimIndent() + "\n"
        Files.writeString(root.resolve(path), valid)
        Files.writeString(root.resolve("Peer.kts"), "fun answer(value: Int) = value\nval decoy = answer(41)\n")
        draftText = valid.replace("answer(21)", "answer(\"y\")")
        DaemonSession().use { daemon ->
            val snapshot = daemon.dispatch("project.open", buildJsonObject {
                put("root", root.toString()); put("resolveDependencies", false)
            }).jsonObject.getValue("snapshotHash")
            fun query(point: JsonObject, includeDeclaration: Boolean, draft: Boolean = false, limit: Int = 100) =
                daemon.dispatch("kotlin.script.query", buildJsonObject {
                    put("requestId", "script-refs-$draft-$includeDeclaration-$limit")
                    put("kind", "references"); put("path", path); put("host", "standalone")
                    put("expectedSnapshotHash", snapshot); put("toolchain", toolchain); put("position", point)
                    put("includeDeclaration", includeDeclaration); put("limit", limit)
                    if (draft) {
                        val document = ImmutableEditorOverlayDocument(Path.of(path), 12, draftText)
                        put("expectedBaseContentSha256", hash(valid)); put("expectedDocumentVersion", 12)
                        put("expectedDocumentSha256", hash(draftText))
                        put("expectedOverlayHash", ImmutableEditorOverlay.computeHash(listOf(document)))
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "immutable-editor-overlay")
                            put("documents", buildJsonArray { add(buildJsonObject {
                                put("path", path); put("version", 12); put("content", draftText)
                            }) })
                        })
                    } else {
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "saved-snapshot"); put("path", path); put("contentSha256", hash(valid))
                        })
                    }
                }).jsonObject
            val call = position(3, valid.lineSequence().elementAt(3).indexOf("answer"))
            draftReads = mapOf(
                "saved" to query(position(0, 4), false),
                "draft" to query(call, true, draft = true),
                "capped" to query(call, false, limit = 1),
                "empty" to query(position(8, 4), false),
                "callable-reference" to query(position(7, valid.lineSequence().elementAt(7).indexOf("answer")), false),
            )
        }
    }

    @Then("script usages attest only direct same-script calls without evaluation")
    fun attestScriptUsages() {
        fun ready(key: String) = draftReads.getValue(key).also {
            assertEquals(JsonPrimitive("ready"), it["status"], it.toString())
            assertEquals(JsonPrimitive("same-script-kotlin-direct-calls"), it["coverage"])
            assertEquals(JsonPrimitive(false), it["complete"])
        }
        val saved = ready("saved")
        val draft = ready("draft")
        val capped = ready("capped")
        val empty = ready("empty")
        fun reference(row: Int, source: String) = buildJsonObject {
            val column = source.lineSequence().elementAt(row).indexOf("answer")
            put("path", "Demo.kts")
            put("range", buildJsonObject { put("start", position(row, column)); put("end", position(row, column + 6)) })
        }
        assertEquals(listOf(reference(3, valid), reference(5, valid)), saved.getValue("references").jsonArray.map { it.jsonObject })
        assertEquals(listOf(reference(0, draftText), reference(3, draftText)), draft.getValue("references").jsonArray.map { it.jsonObject })
        assertEquals(buildJsonObject { put("Demo.kts", hash(valid)) }, saved["referenceContentSha256"])
        assertEquals(buildJsonObject { put("Demo.kts", hash(draftText)) }, draft["referenceContentSha256"])
        assertEquals(JsonPrimitive(2), capped["total"])
        assertEquals(JsonPrimitive(1), capped["returned"])
        assertEquals(JsonPrimitive(true), capped["truncated"])
        assertEquals(buildJsonObject {}, empty["referenceContentSha256"])
        assertEquals(0, empty.getValue("references").jsonArray.size)
        assertEquals(JsonPrimitive("kotlin.scriptReferencesUnavailable"),
            draftReads["callable-reference"]?.get("error")?.jsonObject?.get("code"))
        assertEquals(valid, Files.readString(root.resolve("Demo.kts")))
        assertFalse(Files.exists(root.resolve("body-executed")))
    }

    @When("the daemon reads incoming and outgoing script calls")
    fun readScriptCallHierarchy() {
        val path = "Demo.kts"
        valid = valid.replace("value + 1", "helper(value) + helper(1)") + """
            fun helper(value: Int): Int = value
            fun entry(): Int = /* 😀 */ answer(41) + answer(21) + answer("x")
            fun second(): Int = answer(3)
            fun opaque(): () -> Int = { answer(5) }
        """.trimIndent() + "\n"
        draftText = valid.replace("answer(21)", "answer(\"y\")")
        Files.writeString(root.resolve(path), valid)
        DaemonSession().use { daemon ->
            val snapshot = daemon.dispatch("project.open", buildJsonObject {
                put("root", root.toString()); put("resolveDependencies", false)
            }).jsonObject.getValue("snapshotHash")
            fun query(direction: String, point: JsonObject, text: String? = null, limit: Int = 100) =
                daemon.dispatch("kotlin.script.query", buildJsonObject {
                    put("requestId", "$direction-${text != null}-$limit"); put("kind", "callHierarchy")
                    put("path", path); put("host", "standalone"); put("expectedSnapshotHash", snapshot)
                    put("toolchain", toolchain); put("position", point); put("direction", direction); put("limit", limit)
                    if (text == null) {
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "saved-snapshot"); put("path", path); put("contentSha256", hash(valid))
                        })
                    } else {
                        val document = ImmutableEditorOverlayDocument(Path.of(path), 12, text)
                        put("expectedBaseContentSha256", hash(valid)); put("expectedDocumentVersion", 12)
                        put("expectedDocumentSha256", hash(text)); put("expectedOverlayHash", ImmutableEditorOverlay.computeHash(listOf(document)))
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "immutable-editor-overlay")
                            put("documents", buildJsonArray { add(buildJsonObject {
                                put("path", path); put("version", 12); put("content", text)
                            }) })
                        })
                    }
                }).jsonObject
            val declaration = position(0, 4)
            val call = position(6, draftText.lineSequence().elementAt(6).indexOf("answer"))
            draftReads = mapOf(
                "saved-in" to query("incoming", declaration),
                "saved-out" to query("outgoing", declaration),
                "draft-in" to query("incoming", call, draftText),
                "draft-out" to query("outgoing", call, draftText),
                "truncated" to query("incoming", declaration, limit = 1),
            )
        }
    }

    @Then("script call hierarchy groups exact overload sites without evaluation")
    fun attestScriptCallHierarchy() {
        fun ready(key: String) = draftReads.getValue(key).also {
            assertEquals(JsonPrimitive("ready"), it["status"], it.toString())
            assertEquals(JsonPrimitive("same-script-kotlin-direct-calls"), it["scope"])
            assertEquals(JsonPrimitive(false), it["complete"])
        }
        for ((mode, text, entryCount) in listOf(Triple("saved", valid, 2), Triple("draft", draftText, 1))) {
            val incoming = ready("$mode-in")
            val outgoing = ready("$mode-out")
            assertEquals(incoming["root"], outgoing["root"])
            assertEquals(JsonPrimitive(hash(text)), incoming.getValue("root").jsonObject["contentSha256"])
            val callers = incoming.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(listOf(JsonPrimitive("entry"), JsonPrimitive("second")),
                callers.map { it.getValue("method").jsonObject.getValue("name") })
            assertEquals(listOf(entryCount, 1), callers.map { it.getValue("callSites").jsonArray.size })
            val sites = callers.first().getValue("callSites").jsonArray
            val first = sites.first().jsonObject
            val column = text.lineSequence().elementAt(6).indexOf("answer")
            assertEquals(buildJsonObject { put("start", position(6, column)); put("end", position(6, column + 6)) }, first["range"])
            assertEquals(JsonPrimitive(hash(text)), first["contentSha256"])
            val callee = outgoing.getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("helper"), callee.getValue("method").jsonObject["name"])
            assertEquals(2, callee.getValue("callSites").jsonArray.size)
        }
        val limited = ready("truncated")
        assertEquals(JsonPrimitive(false), limited["scopeComplete"])
        assertEquals(JsonPrimitive(2), limited["total"])
        assertEquals(JsonPrimitive(1), limited["returned"])
        assertEquals(valid, Files.readString(root.resolve("Demo.kts")))
        assertFalse(Files.exists(root.resolve("body-executed")))
    }

    @When("the daemon inspects inheritance in saved and draft scripts")
    fun readScriptTypes() {
        val path = "Demo.kts"
        valid += """
            interface Root
            interface Branch : /* 😀 */ Root
            class Leaf : Branch
            class Direct : Root
            abstract class Abstract : Root
            class Concrete : Abstract()
            interface Isolated
        """.trimIndent() + "\n"
        draftText = valid.replace("class Leaf : Branch", "class Leaf : Root")
        Files.writeString(root.resolve(path), valid)
        Files.writeString(root.resolve("Peer.kts"), "interface Root\nclass Peer : Root\n")
        DaemonSession().use { daemon ->
            val snapshot = daemon.dispatch("project.open", buildJsonObject {
                put("root", root.toString()); put("resolveDependencies", false)
            }).jsonObject.getValue("snapshotHash")
            fun query(kind: String, line: Int, token: String, text: String? = null, direction: String? = null) =
                daemon.dispatch("kotlin.script.query", buildJsonObject {
                    put("requestId", "$kind-$line-${text != null}"); put("kind", kind); put("path", path); put("host", "standalone")
                    put("expectedSnapshotHash", snapshot); put("toolchain", toolchain)
                    put("position", position(line, (text ?: valid).lineSequence().elementAt(line).indexOf(token)))
                    direction?.let { put("direction", it) }
                    if (text == null) {
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "saved-snapshot"); put("path", path); put("contentSha256", hash(valid))
                        })
                    } else {
                        val document = ImmutableEditorOverlayDocument(Path.of(path), 12, text)
                        put("expectedBaseContentSha256", hash(valid)); put("expectedDocumentVersion", 12)
                        put("expectedDocumentSha256", hash(text)); put("expectedOverlayHash", ImmutableEditorOverlay.computeHash(listOf(document)))
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "immutable-editor-overlay")
                            put("documents", buildJsonArray { add(buildJsonObject {
                                put("path", path); put("version", 12); put("content", text)
                            }) })
                        })
                    }
                }).jsonObject
            draftReads = mapOf(
                "implementations-saved" to query("implementations", 6, "Root"),
                "implementations-draft" to query("implementations", 5, "Root", draftText),
                "hierarchy-saved" to query("typeHierarchy", 6, "Branch"),
                "hierarchy-draft" to query("typeHierarchy", 6, "Branch", draftText),
                "class-supers" to query("typeHierarchy", 10, "Concrete", direction = "supertypes"),
                "empty" to query("implementations", 11, "Isolated"),
                "class-refused" to query("implementations", 9, "Abstract"),
            )
        }
    }

    @Then("type navigation attests scoped inheritance without evaluation")
    fun attestScriptTypes() {
        fun related(key: String, expected: List<Pair<String, String>>, text: String = valid) {
            val result = draftReads.getValue(key)
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(JsonPrimitive(false), result["complete"])
            assertEquals(JsonPrimitive(true), result["scopeComplete"])
            assertEquals(JsonPrimitive(hash(text)), result.getValue("root").jsonObject["contentSha256"])
            assertEquals(expected, result.getValue("items").jsonArray.map {
                val item = it.jsonObject
                val symbol = item.getValue("symbol").jsonObject
                assertEquals(JsonPrimitive(hash(text)), symbol["contentSha256"])
                assertEquals(JsonPrimitive("Demo.kts"), symbol.getValue("location").jsonObject["path"])
                item.getValue("relation").toString().trim('"') to symbol.getValue("name").toString().trim('"')
            })
        }
        related("implementations-saved", listOf("concreteType" to "Direct"))
        related("implementations-draft", listOf("concreteType" to "Leaf", "concreteType" to "Direct"), draftText)
        related("hierarchy-saved", listOf("supertype" to "Root", "subtype" to "Leaf"))
        related("hierarchy-draft", listOf("supertype" to "Root"), draftText)
        related("class-supers", listOf("supertype" to "Root", "supertype" to "Abstract"))
        related("empty", emptyList())
        assertEquals(JsonPrimitive("kotlin.scriptImplementationsUnavailable"),
            draftReads["class-refused"]?.get("error")?.jsonObject?.get("code"))
        assertEquals(valid, Files.readString(root.resolve("Demo.kts")))
        assertFalse(Files.exists(root.resolve("body-executed")))
    }

    @When("the daemon outlines and locates types in saved and draft scripts")
    fun readScriptTypeDefinition() {
        val path = "Demo.kts"
        valid += """
            interface Root
            class /* 😀 */ Local(val n: Int) : Root
            val item: Local = /* 😀 */ Local(7)
            val external: java.io.Serializable? = null
        """.trimIndent() + "\n"
        draftText = valid.replace("class /*", "\n\nclass /*")
            .replace("n: Int", "n: String").replace("Local(7)", "Local(\"7\")")
        Files.writeString(root.resolve(path), valid)
        DaemonSession().use { daemon ->
            val snapshot = daemon.dispatch("project.open", buildJsonObject {
                put("root", root.toString()); put("resolveDependencies", false)
            }).jsonObject.getValue("snapshotHash")
            fun query(kind: String, point: JsonObject? = null, text: String? = null, includeTypes: Boolean? = null) =
                daemon.dispatch("kotlin.script.query", buildJsonObject {
                    put("requestId", "$kind-${text != null}-$includeTypes"); put("kind", kind); put("path", path); put("host", "standalone")
                    put("expectedSnapshotHash", snapshot); put("toolchain", toolchain)
                    point?.let { put("position", it) }
                    includeTypes?.let { put("includeTypes", it) }
                    if (text == null) {
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "saved-snapshot"); put("path", path); put("contentSha256", hash(valid))
                        })
                    } else {
                        val document = ImmutableEditorOverlayDocument(Path.of(path), 12, text)
                        put("expectedBaseContentSha256", hash(valid)); put("expectedDocumentVersion", 12)
                        put("expectedDocumentSha256", hash(text)); put("expectedOverlayHash", ImmutableEditorOverlay.computeHash(listOf(document)))
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "immutable-editor-overlay")
                            put("documents", buildJsonArray { add(buildJsonObject {
                                put("path", path); put("version", 12); put("content", text)
                            }) })
                        })
                    }
                }).jsonObject
            fun token(text: String, row: Int, word: String, last: Boolean = false): JsonObject {
                val line = text.lineSequence().elementAt(row)
                return position(row, if (last) line.lastIndexOf(word) else line.indexOf(word))
            }
            draftReads = mapOf(
                "without-types" to query("outline"),
                "saved-outline" to query("outline", includeTypes = true),
                "draft-outline" to query("outline", text = draftText, includeTypes = true),
                "supertype" to query("definition", token(valid, 6, "Root")),
                "type" to query("definition", token(valid, 7, "Local")),
                "saved-constructor" to query("definition", token(valid, 7, "Local", last = true)),
                "draft-constructor" to query("definition", token(draftText, 9, "Local", last = true), draftText),
                "legacy-function" to query("definition", token(valid, 3, "answer")),
                "external" to query("definition", token(valid, 8, "Serializable")),
            )
        }
    }

    @Then("the script type reads attest exact declaration ranges without evaluation")
    fun attestScriptTypeDefinition() {
        fun ready(key: String) = draftReads.getValue(key).also {
            assertEquals(JsonPrimitive("ready"), it["status"], it.toString())
        }
        fun declaration(text: String, row: Int, name: String) = buildJsonObject {
            val start = text.lineSequence().elementAt(row).indexOf(name)
            put("start", position(row, start)); put("end", position(row, start + name.length))
        }
        for ((mode, text, row) in listOf(Triple("saved", valid, 6), Triple("draft", draftText, 8))) {
            val symbols = ready("$mode-outline").getValue("symbols").jsonArray.map { it.jsonObject }
            assertEquals(listOf(JsonPrimitive("Root"), JsonPrimitive("Local")),
                symbols.filter { it["kind"] in listOf(JsonPrimitive("interface"), JsonPrimitive("class")) }.map { it["name"] })
            assertEquals(declaration(text, row, "Local"), symbols.single { it["kind"] == JsonPrimitive("class") }["range"])
            val definition = ready("$mode-constructor")
            assertEquals(JsonPrimitive("class"), definition["definitionTargetKind"])
            assertEquals(declaration(text, row, "Local"), definition.getValue("locations").jsonArray.single().jsonObject["range"])
            assertEquals(buildJsonObject { put("Demo.kts", hash(text)) }, definition["definitionContentSha256"])
        }
        assertEquals(JsonPrimitive("interface"), ready("supertype")["definitionTargetKind"])
        assertEquals(ready("saved-constructor")["locations"], ready("type")["locations"])
        assertFalse("definitionTargetKind" in ready("legacy-function"))
        assertFalse(ready("without-types").getValue("symbols").jsonArray.any {
            it.jsonObject["kind"] in listOf(JsonPrimitive("class"), JsonPrimitive("interface"))
        })
        assertEquals(JsonPrimitive("kotlin.scriptDefinitionUnavailable"),
            draftReads["external"]?.get("error")?.jsonObject?.get("code"))
        assertEquals(valid, Files.readString(root.resolve("Demo.kts")))
        assertFalse(Files.exists(root.resolve("body-executed")))
    }

    @After
    fun cleanup() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }

    private fun position(line: Int, character: Int) = buildJsonObject {
        put("line", line); put("character", character)
    }

    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
