package org.refactorkit.daemon

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.csharp.CSharpToolchain
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DaemonCSharpOperationsTest {
    @Test
    fun reportsCSharpCapabilitiesAndRunsLiveRoslynDiagnosticsOverDaemonRpc() {
        val toolchain = CSharpToolchain.fromPathOrNull() ?: return
        val session = DaemonSession()

        val caps = session.dispatch("csharp.capabilities", null).jsonObject
        assertTrue(caps.getValue("available").jsonPrimitive.boolean)
        val toolchains = caps.getValue("toolchains").jsonObject
        val dotnetVersion = toolchains.getValue("dotnet").jsonPrimitive.content
        assertTrue(dotnetVersion.isNotBlank(), "Unexpected dotnet version: $dotnetVersion")
        if (toolchain.csharpLsExecutable != null) {
            val csharpLs = toolchains.getValue("csharpLs").jsonPrimitive.content
            assertTrue(csharpLs.contains("csharp-ls"), "Unexpected csharp-ls version: $csharpLs")
        }

        val root = Files.createTempDirectory("refactorkit-daemon-csharp-ops-")
        try {
            Files.writeString(
                root.resolve("Helper.cs"),
                "namespace Demo;\npublic static class Helper { public static int Inc(int x) => x + 1; }\n",
            )
            Files.writeString(
                root.resolve("App.cs"),
                "namespace Demo;\npublic static class App { public static int V() => Helper.Inc(41); }\n",
            )
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

            val clean = session.dispatch("csharp.diagnostics", buildJsonObject {}).jsonObject
            assertTrue(clean.getValue("available").jsonPrimitive.boolean)
            assertEquals("roslyn", clean.getValue("provider").jsonPrimitive.content)
            assertEquals(0, clean.getValue("diagnostics").jsonArray.size)

            Files.writeString(
                root.resolve("App.cs"),
                "namespace Demo;\npublic static class App { public static int V() => \"broken\"; }\n",
            )
            session.dispatch("workspace.refresh", null)
            val broken = session.dispatch("csharp.diagnostics", buildJsonObject { put("file", "App.cs") }).jsonObject
            val diags = broken.getValue("diagnostics").jsonArray
            assertTrue(diags.isNotEmpty())
            assertEquals("csharp.CS0029", diags.first().jsonObject.getValue("code").jsonPrimitive.content)
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
