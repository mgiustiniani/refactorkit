package org.refactorkit.c

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClangQualificationTargetTest {
    @Test
    fun admitsOnlyExplicitlyQualifiedReferenceVersions() {
        assertEquals("23.1.5", ClangQualificationTarget.REFERENCE_VERSION)
        assertTrue(ClangQualificationTarget.isQualified("23.1.5"))
        assertTrue(ClangQualificationTarget.isQualified("22.1.8"))
        assertFalse(ClangQualificationTarget.isQualified("21.0.0"))
        assertFalse(ClangQualificationTarget.isQualified("23.1.4"))
        assertFalse(ClangQualificationTarget.isQualified("24.0.0"))
        assertFalse(ClangQualificationTarget.isQualified(null))
        assertFalse(ClangQualificationTarget.isQualified(""))
    }
}
