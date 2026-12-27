package org.refactorkit.daemon

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DaemonRustPythonCapabilitiesTest {
    @Test
    fun reportsRustAndPythonCapabilitiesAndDetectedToolchains() {
        val session = DaemonSession()

        val rust = session.dispatch("rust.capabilities", null).jsonObject
        val rustAdapters = rust.getValue("schema").jsonObject.getValue("adapters").jsonArray
        assertEquals("rust", rustAdapters.single().jsonObject.getValue("languageId").jsonPrimitive.content)
        if (rust.getValue("available").jsonPrimitive.boolean) {
            assertTrue(rust.getValue("toolchains").jsonObject.getValue("rustc").jsonPrimitive.content.startsWith("rustc "))
        }

        val python = session.dispatch("python.capabilities", null).jsonObject
        val pythonAdapters = python.getValue("schema").jsonObject.getValue("adapters").jsonArray
        assertEquals("python", pythonAdapters.single().jsonObject.getValue("languageId").jsonPrimitive.content)
        if (python.getValue("available").jsonPrimitive.boolean) {
            assertTrue(Regex("""\d+\.\d+\.\d+""").matches(python.getValue("toolchains").jsonObject.getValue("python").jsonPrimitive.content))
        }
    }
}
