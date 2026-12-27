package org.refactorkit.daemon

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.groovy.GroovyToolchain
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DaemonGroovyOperationsTest {
    @Test
    fun reportsGroovyCapabilitiesAndRunsLiveGroovycDiagnosticsOverDaemonRpc() {
        val toolchain = GroovyToolchain.fromPathOrNull() ?: return
        val session = DaemonSession()

        val caps = session.dispatch("groovy.capabilities", null).jsonObject
        assertTrue(caps.getValue("available").jsonPrimitive.boolean)
        val groovycVersion = caps.getValue("toolchains").jsonObject.getValue("groovyc").jsonPrimitive.content
        assertTrue(groovycVersion.contains("Groovy compiler version"), "Unexpected groovyc version: $groovycVersion")

        val root = Files.createTempDirectory("refactorkit-daemon-groovy-ops-")
        try {
            Files.writeString(
                root.resolve("Helper.groovy"),
                "import groovy.transform.CompileStatic\n@CompileStatic\nclass Helper { static int inc(int x) { x + 1 } }\n",
            )
            Files.writeString(
                root.resolve("App.groovy"),
                "import groovy.transform.CompileStatic\n@CompileStatic\nclass App { static int v() { Helper.inc(41) } }\n",
            )
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

            val clean = session.dispatch("groovy.diagnostics", buildJsonObject {}).jsonObject
            assertTrue(clean.getValue("available").jsonPrimitive.boolean)
            assertEquals("groovyc", clean.getValue("provider").jsonPrimitive.content)
            assertEquals(0, clean.getValue("diagnostics").jsonArray.size)

            Files.writeString(
                root.resolve("App.groovy"),
                "import groovy.transform.CompileStatic\n@CompileStatic\nclass App { static int v() { \"broken\" } }\n",
            )
            session.dispatch("workspace.refresh", null)
            val broken = session.dispatch("groovy.diagnostics", buildJsonObject { put("file", "App.groovy") }).jsonObject
            assertTrue(broken.getValue("diagnostics").jsonArray.isNotEmpty())
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
