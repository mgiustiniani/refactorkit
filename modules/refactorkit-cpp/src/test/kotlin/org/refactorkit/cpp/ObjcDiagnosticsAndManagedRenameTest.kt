package org.refactorkit.cpp

import org.refactorkit.core.ApplyAuthorization
import org.refactorkit.core.ApplyResult
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.PatchEngine
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.Workspace
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ObjcDiagnosticsAndManagedRenameTest {
    @Test
    fun compilesObjcArcAndObjcxxBridgeAndRenamesAcrossFilesWithWalRollback() {
        val toolchain = CppToolchain.fromPathOrNull()
        if (toolchain?.clangdExecutable == null) return

        val root = Files.createTempDirectory("refactorkit-objc-managed-")
        try {
            val headerSrc = """
                #pragma once
                @protocol Calculable
                - (int)compute:(int)x;
                @end
                __attribute__((objc_root_class))
                @interface Calc <Calculable>
                - (int)compute:(int)x;
                @end
            """.trimIndent() + "\n"
            val objcSrc = """
                #import "Calc.h"
                @implementation Calc
                - (int)compute:(int)x { return x + 1; }
                @end
                int objc_entry(Calc * _Nullable c) { return [c compute:41]; }
            """.trimIndent() + "\n"
            val objcxxSrc = """
                #import "Calc.h"
                namespace bridge {
                int call_calc(Calc * _Nullable c) { return [c compute:41]; }
                }
            """.trimIndent() + "\n"
            Files.writeString(root.resolve("Calc.h"), headerSrc)
            Files.writeString(root.resolve("Calc.m"), objcSrc)
            Files.writeString(root.resolve("Bridge.mm"), objcxxSrc)

            val objcDiags = CppCompilerDiagnostics.analyzeFile(toolchain, root, Path.of("Calc.m"))
            assertTrue(objcDiags.none { it.severity == Diagnostic.Severity.ERROR }, "ObjC errors: $objcDiags")
            val objcxxDiags = CppCompilerDiagnostics.analyzeFile(toolchain, root, Path.of("Bridge.mm"))
            assertTrue(objcxxDiags.none { it.severity == Diagnostic.Severity.ERROR }, "ObjC++ errors: $objcxxDiags")

            val snapshot = ProjectSnapshot(
                workspace = Workspace(root),
                modules = emptyList(),
                files = listOf(
                    SourceFile(Path.of("Calc.h"), headerSrc, "c"),
                    SourceFile(Path.of("Calc.m"), objcSrc, "objective-c"),
                    SourceFile(Path.of("Bridge.mm"), objcxxSrc, "objective-c++"),
                ),
            )
            val engine = PatchEngine(root)

            // Rename Objective-C class `Calc` -> `Calculator` across .h, .m, and .mm
            val plan = CppSemanticClient.start(
                toolchain = toolchain,
                workspaceRoot = root,
                trackedRelativePaths = listOf(Path.of("Calc.h"), Path.of("Calc.m"), Path.of("Bridge.mm")),
            ).use { client ->
                client.openDocument(Path.of("Calc.m"), objcSrc)
                client.openDocument(Path.of("Bridge.mm"), objcxxSrc)
                var candidate: PatchPlan? = null
                for (attempt in 0 until 25) {
                    val p = client.previewRename(snapshot, Path.of("Calc.m"), SourcePosition(1, 17), "Calculator")
                    candidate = p
                    if (p.status == PatchStatus.PREVIEW && Path.of("Calc.h") in p.affectedFiles) break
                    Thread.sleep(250)
                }
                requireNotNull(candidate)
            }
            assertEquals(PatchStatus.PREVIEW, plan.status)
            assertTrue(
                Path.of("Calc.h") in plan.affectedFiles && Path.of("Calc.m") in plan.affectedFiles,
                "Expected Calc.h and Calc.m in affectedFiles, got ${plan.affectedFiles}",
            )

            val applied = assertIs<ApplyResult.Applied>(
                CppManagedRefactoringService.apply(engine, plan, snapshot, ApplyAuthorization.explicit("library"), toolchain),
            )
            assertTrue(Files.readString(root.resolve("Calc.h")).contains("@interface Calculator"))
            assertTrue(Files.readString(root.resolve("Calc.m")).contains("@implementation Calculator"))

            assertIs<ApplyResult.Applied>(CppManagedRefactoringService.rollback(engine, applied.transaction))
            assertEquals(headerSrc, Files.readString(root.resolve("Calc.h")))
            assertEquals(objcSrc, Files.readString(root.resolve("Calc.m")))
            assertEquals(objcxxSrc, Files.readString(root.resolve("Bridge.mm")))
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
