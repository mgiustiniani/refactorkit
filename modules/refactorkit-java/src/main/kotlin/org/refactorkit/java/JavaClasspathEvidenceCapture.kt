package org.refactorkit.java

import org.refactorkit.core.ClasspathEvidence
import org.refactorkit.core.ClasspathEvidenceKind
import org.refactorkit.core.SemanticCancellationToken
import java.nio.file.Path

/** First evidence per normalized path and kind in one Java workspace capture. */
internal class JavaClasspathEvidenceCapture(
    private val workspaceRoot: Path,
    private val cancellation: SemanticCancellationToken,
) {
    private data class Input(val path: Path, val kind: ClasspathEvidenceKind)

    private val inputs = mutableMapOf<Input, ClasspathEvidence>()

    fun retain(evidence: List<ClasspathEvidence>) {
        evidence.forEach { entry ->
            inputs.putIfAbsent(Input(entry.path.normalize(), entry.kind), entry)
        }
    }

    fun capture(path: Path, kind: ClasspathEvidenceKind) {
        val input = Input(path.normalize(), kind)
        inputs.getOrPut(input) { ClasspathEvidence.capture(workspaceRoot, input.path, input.kind, cancellation) }
    }

    fun ordered(): List<ClasspathEvidence> =
        inputs.values.sortedWith(compareBy<ClasspathEvidence> { it.path.toString() }.thenBy { it.kind.name })
}
