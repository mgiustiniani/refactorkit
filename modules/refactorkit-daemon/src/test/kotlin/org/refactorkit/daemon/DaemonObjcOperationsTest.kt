package org.refactorkit.daemon

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.cpp.CppToolchain
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DaemonObjcOperationsTest {
    @Test
    fun objcCapabilitiesAndDiagnosticsWorkLiveOverDaemonRpc() {
        val toolchain = CppToolchain.fromPathOrNull() ?: return
        val session = DaemonSession()
        val caps = session.dispatch("objc.capabilities", null).jsonObject
        assertTrue(caps.getValue("available").jsonPrimitive.boolean)
        val adapters = caps.getValue("schema").jsonObject.getValue("adapters").jsonArray
        assertEquals("objective-c", adapters.single().jsonObject.getValue("languageId").jsonPrimitive.content)

        val root = Files.createTempDirectory("refactorkit-daemon-objc-ops-")
        try {
            Files.writeString(
                root.resolve("Widget.m"),
                "__attribute__((objc_root_class))\n@interface Widget\n- (int)val;\n@end\n@implementation Widget\n- (int)val { return 7; }\n@end\n",
            )
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
            val diags = session.dispatch("objc.diagnostics", buildJsonObject { put("file", "Widget.m") }).jsonObject
            assertTrue(diags.getValue("available").jsonPrimitive.boolean)
            assertEquals(0, diags.getValue("diagnostics").jsonArray.size)
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
