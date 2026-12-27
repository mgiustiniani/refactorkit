package org.refactorkit.cpp

import java.nio.file.Path

enum class CppDialectFamily(val languageId: String, val clangMode: String) {
    C("c", "c"),
    CPP("cpp", "c++"),
    OBJC("objective-c", "objective-c"),
    OBJCXX("objective-c++", "objective-c++"),
}

/**
 * Authoritative C (C89..C23) and C++ (C++98..C++26) standard catalogue and
 * file-extension classifier. Supports both legacy standards (C89/C90, C99,
 * C++98/C++03) and modern standards (C23, C++20/23/26 and C++20 module units).
 */
object CLanguageStandards {
    val C_STANDARDS: List<String> = listOf(
        "c89", "c90", "iso9899:1990", "gnu89", "gnu90",
        "c99", "iso9899:1999", "gnu99",
        "c11", "iso9899:2011", "gnu11",
        "c17", "c18", "iso9899:2017", "gnu17", "gnu18",
        "c23", "c2x", "gnu23", "gnu2x",
    )

    val CPP_STANDARDS: List<String> = listOf(
        "c++98", "gnu++98",
        "c++03", "gnu++03",
        "c++11", "gnu++11",
        "c++14", "gnu++14",
        "c++17", "gnu++17",
        "c++20", "gnu++20",
        "c++23", "gnu++23",
        "c++26", "c++2c", "gnu++26", "gnu++2c",
    )

    val ALL_STANDARDS: Set<String> = (C_STANDARDS + CPP_STANDARDS).toSet()

    val C_EXTENSIONS: Set<String> = setOf("c", "h")

    val CPP_SOURCE_EXTENSIONS: Set<String> = setOf(
        "cc", "cpp", "cxx", "c++", "ixx", "cppm", "ccm", "cxxm",
    )

    val CPP_HEADER_EXTENSIONS: Set<String> = setOf(
        "hh", "hpp", "hxx", "h++", "ipp", "tpp",
    )

    val CPP_EXTENSIONS: Set<String> = CPP_SOURCE_EXTENSIONS + CPP_HEADER_EXTENSIONS

    val OBJC_EXTENSIONS: Set<String> = setOf("m")
    val OBJCXX_EXTENSIONS: Set<String> = setOf("mm")
    val OBJC_FAMILY_EXTENSIONS: Set<String> = OBJC_EXTENSIONS + OBJCXX_EXTENSIONS

    const val DEFAULT_C_STANDARD: String = "c17"
    const val DEFAULT_CPP_STANDARD: String = "c++20"

    fun isValidStandard(standard: String): Boolean = standard.lowercase() in ALL_STANDARDS

    fun isCStandard(standard: String): Boolean = standard.lowercase() in C_STANDARDS

    fun isCppStandard(standard: String): Boolean = standard.lowercase() in CPP_STANDARDS

    fun familyForStandard(standard: String): CppDialectFamily {
        val normalized = standard.lowercase()
        return when {
            normalized in C_STANDARDS -> CppDialectFamily.C
            normalized in CPP_STANDARDS -> CppDialectFamily.CPP
            else -> throw IllegalArgumentException(
                "Unsupported C/C++ standard '$standard'. Supported C: ${C_STANDARDS.joinToString()}; C++: ${CPP_STANDARDS.joinToString()}",
            )
        }
    }

    fun isCppModuleUnit(path: Path): Boolean =
        extensionOf(path) in setOf("ixx", "cppm", "ccm", "cxxm")

    fun isHeader(path: Path): Boolean {
        val ext = extensionOf(path)
        return ext == "h" || ext in CPP_HEADER_EXTENSIONS
    }

    fun familyForPath(path: Path, explicitStandard: String? = null): CppDialectFamily {
        val fileName = path.fileName?.toString().orEmpty()
        val ext = extensionOf(path)
        if (fileName.endsWith(".M") || ext in OBJCXX_EXTENSIONS) return CppDialectFamily.OBJCXX
        if (ext in OBJC_EXTENSIONS) return CppDialectFamily.OBJC
        if (!explicitStandard.isNullOrBlank()) {
            return familyForStandard(explicitStandard.trim())
        }
        // Case-sensitive `.C` is traditional Unix C++ source.
        if (fileName.endsWith(".C")) return CppDialectFamily.CPP
        return when {
            ext in CPP_EXTENSIONS -> CppDialectFamily.CPP
            ext in C_EXTENSIONS -> CppDialectFamily.C
            else -> CppDialectFamily.CPP
        }
    }

    fun resolveStandard(path: Path, explicitStandard: String? = null): Pair<CppDialectFamily, String> {
        val pathFamily = familyForPath(path)
        if (!explicitStandard.isNullOrBlank()) {
            val std = explicitStandard.trim().lowercase()
            val stdFamily = familyForStandard(std)
            val effectiveFamily = when (pathFamily) {
                CppDialectFamily.OBJC, CppDialectFamily.OBJCXX -> pathFamily
                else -> stdFamily
            }
            return effectiveFamily to std
        }
        val std = when {
            pathFamily == CppDialectFamily.C || pathFamily == CppDialectFamily.OBJC -> DEFAULT_C_STANDARD
            isCppModuleUnit(path) -> "c++20"
            else -> DEFAULT_CPP_STANDARD
        }
        return pathFamily to std
    }

    fun objcRuntimeFlags(family: CppDialectFamily): List<String> = when (family) {
        CppDialectFamily.OBJC, CppDialectFamily.OBJCXX -> {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            if (os.contains("mac") || os.contains("darwin")) {
                listOf("-fobjc-arc")
            } else {
                listOf("-fobjc-runtime=gnustep-2.0", "-fobjc-arc")
            }
        }
        else -> emptyList()
    }

    fun extensionOf(path: Path): String {
        val name = path.fileName?.toString().orEmpty()
        val dot = name.lastIndexOf('.')
        return if (dot >= 0 && dot + 1 < name.length) name.substring(dot + 1).lowercase() else ""
    }
}
