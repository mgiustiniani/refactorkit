package org.refactorkit.daemon

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.scala.ScalaToolchain
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DaemonScalaOperationsTest {
    @Test
    fun reportsScalaCapabilitiesAndRunsLiveScalacDiagnosticsOverDaemonRpc() {
        val toolchain = ScalaToolchain.fromPathOrNull() ?: return
        val session = DaemonSession()

        val caps = session.dispatch("scala.capabilities", null).jsonObject
        assertTrue(caps.getValue("available").jsonPrimitive.boolean)
        val scalacVersion = caps.getValue("toolchains").jsonObject.getValue("scalac").jsonPrimitive.content
        assertTrue(scalacVersion.contains("Scala compiler version"), "Unexpected scalac version: $scalacVersion")

        val root = Files.createTempDirectory("refactorkit-daemon-scala-ops-")
        try {
            Files.writeString(root.resolve("Helper.scala"), "package demo\nobject Helper:\n  def inc(x: Int): Int = x + 1\n")
            Files.writeString(root.resolve("App.scala"), "package demo\nobject App:\n  val v: Int = Helper.inc(41)\n")
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

            val clean = session.dispatch("scala.diagnostics", buildJsonObject {}).jsonObject
            assertTrue(clean.getValue("available").jsonPrimitive.boolean)
            assertEquals("scalac", clean.getValue("provider").jsonPrimitive.content)
            assertEquals(0, clean.getValue("diagnostics").jsonArray.size)

            Files.writeString(root.resolve("App.scala"), "package demo\nobject App:\n  val v: Int = \"broken\"\n")
            session.dispatch("workspace.refresh", null)
            val broken = session.dispatch("scala.diagnostics", buildJsonObject { put("file", "App.scala") }).jsonObject
            assertTrue(broken.getValue("diagnostics").jsonArray.isNotEmpty())
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
