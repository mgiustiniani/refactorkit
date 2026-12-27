package org.refactorkit.daemon

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.refactorkit.core.JsonRpcException
import org.refactorkit.go.GoToolchain
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DaemonGoCapabilitiesAndOperationsTest {
    @Test
    fun reportsGoCapabilitiesHonestlyAndRefusesOrExecutesBasedOnInstalledToolchain() {
        val session = DaemonSession()
        val caps = session.dispatch("go.capabilities", null).jsonObject
        val adapters = caps.getValue("schema").jsonObject.getValue("adapters").jsonArray
        assertEquals("go", adapters.single().jsonObject.getValue("languageId").jsonPrimitive.content)

        val toolchain = GoToolchain.fromPathOrNull()
        if (toolchain == null) {
            assertFalse(caps.getValue("available").jsonPrimitive.boolean)
            val root = Files.createTempDirectory("refactorkit-daemon-go-absent-")
            try {
                Files.writeString(root.resolve("main.go"), "package main\nfunc main() {}\n")
                session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })
                val err = assertFailsWith<JsonRpcException> {
                    session.dispatch("go.diagnostics", buildJsonObject {})
                }
                assertTrue(err.message.orEmpty().contains("Go toolchain"))
            } finally {
                runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
            return
        }

        assertTrue(caps.getValue("available").jsonPrimitive.boolean)
        if (toolchain.gofmtExecutable == null || toolchain.goplsExecutable == null) return

        val root = Files.createTempDirectory("refactorkit-daemon-go-ops-")
        try {
            Files.writeString(root.resolve("go.mod"), "module example.com/sample\n\ngo 1.22\n")
            val helperSrc = "package sample\n\nfunc Compute(x int) int {\n\treturn x + 1\n}\n"
            val callerSrc = "package sample\n\nfunc Run(v int) int {\n\treturn Compute(v)\n}\n"
            Files.writeString(root.resolve("helper.go"), helperSrc)
            Files.writeString(root.resolve("caller.go"), callerSrc)
            session.dispatch("project.open", buildJsonObject { put("root", root.toString()) })

            val diag = session.dispatch("go.diagnostics", buildJsonObject {}).jsonObject
            assertTrue(diag.getValue("available").jsonPrimitive.boolean)
            assertEquals(0, diag.getValue("diagnostics").jsonArray.size)

            val preview = session.dispatch(
                "go.rename.preview",
                buildJsonObject {
                    put("file", "helper.go")
                    put("line", 2)
                    put("character", 5)
                    put("newName", "Calculate")
                },
            ).jsonObject
            assertEquals("PREVIEW", preview.getValue("status").jsonPrimitive.content)
            val planId = preview.getValue("planId").jsonPrimitive.content
            val applied = session.dispatch("refactor.apply", buildJsonObject { put("planId", planId) }).jsonObject
            assertEquals("applied", applied.getValue("status").jsonPrimitive.content)
            val txId = applied.getValue("transactionId").jsonPrimitive.content
            assertTrue(Files.readString(root.resolve("caller.go")).contains("Calculate(v)"))

            val rolledBack = session.dispatch("patch.rollback", buildJsonObject { put("transactionId", txId) }).jsonObject
            assertEquals("rolledBack", rolledBack.getValue("status").jsonPrimitive.content)
            assertEquals(callerSrc, Files.readString(root.resolve("caller.go")))
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
