package org.refactorkit.daemon

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcException
import org.refactorkit.swift.SwiftToolchain
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DaemonSwiftCapabilitiesAndOperationsTest {
    @Test
    fun reportsSwiftCapabilitiesHonestlyBasedOnInstalledToolchain() {
        val session = DaemonSession()
        val caps = session.dispatch("swift.capabilities", null).jsonObject
        val adapters = caps.getValue("schema").jsonObject.getValue("adapters").jsonArray
        assertEquals("swift", adapters.single().jsonObject.getValue("languageId").jsonPrimitive.content)

        if (SwiftToolchain.fromPathOrNull() == null) {
            assertFalse(caps.getValue("available").jsonPrimitive.boolean)
            val root = Files.createTempDirectory("refactorkit-daemon-swift-absent-")
            try {
                Files.writeString(root.resolve("Main.swift"), "let x = 1\n")
                session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
                val err = assertFailsWith<JsonRpcException> {
                    session.dispatch("swift.diagnostics", buildJsonObject {})
                }
                assertTrue(err.message.orEmpty().contains("Swift toolchain"))
            } finally {
                runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        } else {
            assertTrue(caps.getValue("available").jsonPrimitive.boolean)
        }
    }
}
