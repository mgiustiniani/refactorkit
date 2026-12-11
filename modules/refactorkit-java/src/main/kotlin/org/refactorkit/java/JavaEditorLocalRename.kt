package org.refactorkit.java

import org.eclipse.jdt.core.dom.ASTVisitor
import org.eclipse.jdt.core.dom.Block
import org.eclipse.jdt.core.dom.IVariableBinding
import org.eclipse.jdt.core.dom.MethodDeclaration
import org.eclipse.jdt.core.dom.SimpleName
import org.eclipse.jdt.core.dom.VariableDeclarationFragment
import org.eclipse.jdt.core.dom.VariableDeclarationStatement
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.Symbol
import org.refactorkit.core.TextEdit
import org.refactorkit.core.TextEdits
import org.refactorkit.core.WorkspaceEdit
import org.refactorkit.core.WorkspaceEditSimulator
import java.nio.file.Path
import javax.lang.model.SourceVersion

/** Proves the complete lexical binding on the closed Java editor view before proposing edits. */
internal object JavaEditorLocalRename {
    const val OPERATION = "renameLocalVariable"

    fun select(
        snapshot: ProjectSnapshot, providerHash: String, contextHash: String, path: Path, point: SourcePosition,
    ): JavaMutationSelection {
        val content = source(snapshot, path)
        val offset = runCatching { TextEdits.offsetOf(content, point) }.getOrNull()
            ?: refuse("selectionUnavailable", "The cursor is outside the captured Java document")
        val local = bindingAt(snapshot, path, offset)
            ?: refuse("selectionUnavailable", "The cursor must select an ordinary compiler-bound local variable")
        val declaration = SourceLocation(path, TextEdits.rangeForOffset(content, local.declaration, local.name.length))
        val digest = editorPlanSha256(content)
        val provenance = editorPlanSha256(listOf(contextHash, providerHash, local.key, local.occurrences).joinToString("\u0000"))
        val selector = editorPlanSha256(listOf(provenance, path, point, digest).joinToString("\u0000"))
        return JavaMutationSelection(providerHash, contextHash, path, point, local.key, Symbol.Kind.VARIABLE,
            local.key, declaration, digest, provenance, selector)
    }

    fun preview(snapshot: ProjectSnapshot, selection: JavaMutationSelection, newName: String?): PatchPlan {
        val replacement = newName?.takeIf { SourceVersion.isIdentifier(it) && !SourceVersion.isKeyword(it) }
            ?: refuse("invalidName", "A valid Java identifier is required")
        val path = selection.path
        val content = source(snapshot, path)
        val offset = TextEdits.offsetOf(content, selection.declaration.range.start)
        val original = bindingAt(snapshot, path, offset)?.takeIf { it.key == selection.bindingKey }
            ?: refuse("selectionUnavailable", "The selected local binding could not be re-established")
        if (replacement == original.name) refuse("invalidName", "The new name must differ from the current local name")
        val edits = original.occurrences.map { start -> TextEdit(TextEdits.rangeForOffset(content, start, original.name.length), replacement) }
        val edit = WorkspaceEdit(listOf(FileEdit.Modify(path, edits)))
        val candidate = WorkspaceEditSimulator.apply(snapshot, edit)
        verifyRename(candidate, path, original, replacement)
        return PatchPlan(operation = OPERATION, status = PatchStatus.PREVIEW, snapshotHash = snapshot.hash,
            confidence = 1.0, requiresUserApproval = true, summary = "Rename local ${original.name} to $replacement",
            affectedFiles = setOf(path), workspaceEdit = edit, riskLevel = RiskLevel.LOW,
            evidence = RefactoringEvidence.JDT_BINDING, managedWriteEligible = false)
    }

    private fun verifyRename(candidate: ProjectSnapshot, path: Path, original: LocalBinding, replacement: String) {
        val delta = replacement.length - original.name.length
        val expected = original.occurrences.mapIndexed { index, offset -> offset + delta * index }
        val newDeclaration = expected[original.occurrences.indexOf(original.declaration)]
        val rebound = bindingAt(candidate, path, newDeclaration)
        if (rebound?.declaration != newDeclaration || rebound.name != replacement || rebound.occurrences != expected) {
            refuse("capture", "The proposed name does not preserve the exact declaration and reference bindings")
        }
    }

    private fun bindingAt(snapshot: ProjectSnapshot, path: Path, offset: Int): LocalBinding? {
        val result = JdtJavaSemanticAnalyzer().withBoundCompilationUnit(snapshot, path) { unit, _ ->
            if (unit.problems.any { it.isError }) return@withBoundCompilationUnit null
            val names = mutableListOf<SimpleName>()
            unit.accept(object : ASTVisitor() {
                override fun visit(node: SimpleName): Boolean { names += node; return true }
            })
            val selected = names.singleOrNull { offset in it.startPosition until it.startPosition + it.length }
            val key = selected?.localKey() ?: return@withBoundCompilationUnit null
            val matches = names.filter { it.localKey() == key }
            val declaration = matches.singleOrNull { it.isOrdinaryLocalDeclaration() } ?: return@withBoundCompilationUnit null
            if (matches.any { it.identifier != declaration.identifier || it.length != declaration.identifier.length })
                return@withBoundCompilationUnit null
            LocalBinding(key, declaration.identifier, declaration.startPosition, matches.map { it.startPosition }.sorted())
        }
        return (result as? JdtBoundCompilationUnitResolution.Available)?.value
    }

    private fun SimpleName.localKey(): String? {
        val binding = (resolveBinding() as? IVariableBinding)?.takeUnless { it.isRecovered } ?: return null
        return binding.variableDeclaration.takeUnless { it.isRecovered || it.isField || it.isParameter }
            ?.key?.takeIf(String::isNotBlank)
    }

    private fun SimpleName.isOrdinaryLocalDeclaration(): Boolean {
        val fragment = parent as? VariableDeclarationFragment ?: return false
        val statement = fragment.parent as? VariableDeclarationStatement ?: return false
        val block = statement.parent as? Block ?: return false
        val method = block.parent as? MethodDeclaration ?: return false
        return fragment.name === this && method.body === block && !method.isConstructor
    }

    private fun source(snapshot: ProjectSnapshot, path: Path): String =
        snapshot.files.singleOrNull { it.path == path && it.languageId == "java" && JavaGeneratedSourcePolicy.reason(it) == null }
            ?.content ?: refuse("selectionUnavailable", "The selected Java source is missing or generated")

    private fun refuse(code: String, message: String): Nothing =
        throw JavaContextAuthorityException("java.renameLocalVariable.$code", message)

    private data class LocalBinding(val key: String, val name: String, val declaration: Int, val occurrences: List<Int>)
}
