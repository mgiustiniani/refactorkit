package org.refactorkit.java

import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringPlan
import org.refactorkit.core.RefactoringRequest
import java.nio.file.Path

/** Shared Java Extract Method preview for managed callers and editor clients. */
object JavaExtractMethodPreview {
    fun preview(
        registry: LanguageAdapterRegistry,
        snapshot: ProjectSnapshot,
        file: Path,
        startLine: Int,
        endLine: Int,
        methodName: String,
    ): RefactoringPlan = registry.previewRefactoringWithLexicalReview(
        "java",
        RefactoringRequest(
            operation = "extractMethod",
            arguments = mapOf(
                "file" to file.toString(),
                "startLine" to startLine.toString(),
                "endLine" to endLine.toString(),
                "methodName" to methodName,
            ),
            snapshot = snapshot,
        ),
    )
}
