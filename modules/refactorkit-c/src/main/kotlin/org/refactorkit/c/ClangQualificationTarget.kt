package org.refactorkit.c

/**
 * Explicitly admitted Clang reference versions for compiler-bound C operations.
 * Updating this set requires an explicit product decision and native test evidence.
 */
object ClangQualificationTarget {
    const val PREVIOUS_REFERENCE_VERSION = "22.1.8"
    const val REFERENCE_VERSION = "23.1.5"

    val QUALIFIED_VERSIONS: Set<String> = setOf(
        PREVIOUS_REFERENCE_VERSION,
        REFERENCE_VERSION,
    )

    fun isQualified(version: String?): Boolean = version != null && version in QUALIFIED_VERSIONS
}
