package org.refactorkit.daemon

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.clojure.ClojureToolchain
import org.refactorkit.core.JsonRpcException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DaemonClojureOperationsTest {
    @Test
    fun reportsClojureCapabilitiesAndRunsLiveDiagnosticsOverDaemonRpc() {
        val toolchain = ClojureToolchain.fromPathOrNull() ?: return
        val session = DaemonSession()

        val caps = session.dispatch("clojure.capabilities", null).jsonObject
        assertTrue(caps.getValue("available").jsonPrimitive.boolean)
        val clojureVersion = caps.getValue("toolchains").jsonObject.getValue("clojure").jsonPrimitive.content
        assertTrue(clojureVersion.contains("Clojure CLI version"), "Unexpected clojure version: $clojureVersion")

        val root = Files.createTempDirectory("refactorkit-daemon-clojure-ops-")
        try {
            Files.writeString(root.resolve("core.clj"), "(ns demo.core)\n(defn inc-one [x] (+ x 1))\n")
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

            val clean = session.dispatch("clojure.diagnostics", buildJsonObject {}).jsonObject
            assertTrue(clean.getValue("available").jsonPrimitive.boolean)
            assertEquals("clojure", clean.getValue("languageId").jsonPrimitive.content)
            assertEquals(0, clean.getValue("diagnostics").jsonArray.size)

            Files.writeString(root.resolve("core.clj"), "(ns demo.core)\n(defn inc-one [x] (+ x 1)\n")
            session.dispatch("workspace.refresh", null)
            val broken = session.dispatch("clojure.diagnostics", buildJsonObject { put("file", "core.clj") }).jsonObject
            assertTrue(broken.getValue("diagnostics").jsonArray.isNotEmpty())

            if (toolchain.clojureLspExecutable == null) {
                val ex = assertFailsWith<JsonRpcException> {
                    session.dispatch(
                        "clojure.rename.preview",
                        buildJsonObject {
                            put("file", "core.clj")
                            put("line", 1)
                            put("character", 6)
                            put("newName", "add-one")
                        },
                    )
                }
                assertTrue(ex.message.orEmpty().contains("clojure-lsp"))
            }
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
