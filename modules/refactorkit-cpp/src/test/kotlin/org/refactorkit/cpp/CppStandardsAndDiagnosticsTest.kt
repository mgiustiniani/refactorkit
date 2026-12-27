package org.refactorkit.cpp

import org.refactorkit.core.Diagnostic
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CppStandardsAndDiagnosticsTest {
    @Test
    fun classifiesLegacyAndModernExtensionsAndStandards() {
        assertEquals(CppDialectFamily.C, CLanguageStandards.familyForPath(Path.of("legacy.c")))
        assertEquals(CppDialectFamily.C, CLanguageStandards.familyForPath(Path.of("api.h")))
        assertEquals(CppDialectFamily.CPP, CLanguageStandards.familyForPath(Path.of("mod.cppm")))
        assertEquals(CppDialectFamily.CPP, CLanguageStandards.familyForPath(Path.of("iface.ixx")))
        assertEquals(CppDialectFamily.CPP, CLanguageStandards.familyForPath(Path.of("impl.ipp")))
        assertEquals(CppDialectFamily.CPP, CLanguageStandards.familyForPath(Path.of("legacy.C")))
        assertTrue(CLanguageStandards.isCppModuleUnit(Path.of("math.cppm")))
        assertTrue(CLanguageStandards.isValidStandard("c89"))
        assertTrue(CLanguageStandards.isValidStandard("c23"))
        assertTrue(CLanguageStandards.isValidStandard("c++98"))
        assertTrue(CLanguageStandards.isValidStandard("c++26"))
        assertFalse(CLanguageStandards.isValidStandard("c++999"))
    }

    @Test
    fun validatesLegacyC89ModernC23LegacyCpp98AndModernCpp20To26WithRealClang() {
        val toolchain = CppToolchain.fromPathOrNull() ?: return
        val root = Files.createTempDirectory("refactorkit-cpp-standards-")
        try {
            // 1. Legacy C89: ANSI C89 passes under c89, while C23 nullptr fails under c89 and passes under c23.
            Files.writeString(root.resolve("legacy89.c"), "int add(int a, int b) {\n    return a + b;\n}\n")
            Files.writeString(root.resolve("modern23.c"), "constexpr int BASE = 7;\nvoid *empty_ptr(void) { return nullptr; }\n")

            val c89Ok = CppCompilerDiagnostics.analyzeFile(toolchain, root, Path.of("legacy89.c"), standard = "c89")
            assertTrue(c89Ok.none { it.severity == Diagnostic.Severity.ERROR }, "Expected clean C89 compile: $c89Ok")

            val c23UnderC89 = CppCompilerDiagnostics.analyzeFile(toolchain, root, Path.of("modern23.c"), standard = "c89")
            assertTrue(c23UnderC89.any { it.severity == Diagnostic.Severity.ERROR }, "C23 syntax must fail under c89")

            val c23Ok = CppCompilerDiagnostics.analyzeFile(toolchain, root, Path.of("modern23.c"), standard = "c23")
            assertTrue(c23Ok.none { it.severity == Diagnostic.Severity.ERROR }, "Expected clean C23 compile: $c23Ok")

            // 2. Legacy C++98 vs Modern C++20/C++23/C++26
            Files.writeString(
                root.resolve("legacy98.cpp"),
                "namespace legacy {\nint square(int x) { return x * x; }\n}\n",
            )
            Files.writeString(
                root.resolve("modern20.hpp"),
                "#pragma once\nnamespace modern {\ntemplate <typename T> concept Integral = requires(T a) { a + 1; };\ntemplate <Integral T> T inc(T x) { return x + 1; }\n}\n",
            )
            Files.writeString(
                root.resolve("modern23.cpp"),
                "consteval int pick(int x) { if consteval { return x + 1; } else { return x; } }\n",
            )
            Files.writeString(
                root.resolve("modern26.cpp"),
                "int use_placeholder() { int _ = 1; int _ = 2; return 0; }\n",
            )

            assertTrue(
                CppCompilerDiagnostics.analyzeFile(toolchain, root, Path.of("legacy98.cpp"), standard = "c++98")
                    .none { it.severity == Diagnostic.Severity.ERROR },
            )
            assertTrue(
                CppCompilerDiagnostics.analyzeFile(toolchain, root, Path.of("modern20.hpp"), standard = "c++98")
                    .any { it.severity == Diagnostic.Severity.ERROR },
                "C++20 concept must fail under c++98",
            )
            assertTrue(
                CppCompilerDiagnostics.analyzeFile(toolchain, root, Path.of("modern20.hpp"), standard = "c++20")
                    .none { it.severity == Diagnostic.Severity.ERROR },
            )
            assertTrue(
                CppCompilerDiagnostics.analyzeFile(toolchain, root, Path.of("modern23.cpp"), standard = "c++23")
                    .none { it.severity == Diagnostic.Severity.ERROR },
            )
            assertTrue(
                CppCompilerDiagnostics.analyzeFile(toolchain, root, Path.of("modern26.cpp"), standard = "c++26")
                    .none { it.severity == Diagnostic.Severity.ERROR },
            )

            // 3. UTF-16 column accuracy past a 4-byte emoji (😀 = 2 UTF-16 code units)
            val utfLine = "int x = /* 😀 */ missing_sym;"
            Files.writeString(root.resolve("utf16.cpp"), "$utfLine\n")
            val utfDiags = CppCompilerDiagnostics.analyzeFile(toolchain, root, Path.of("utf16.cpp"), standard = "c++20")
            val err = utfDiags.first { it.severity == Diagnostic.Severity.ERROR }
            assertEquals(utfLine.indexOf("missing_sym"), err.location?.range?.start?.character)
        } finally {
            runCatching { Files.walk(root).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
