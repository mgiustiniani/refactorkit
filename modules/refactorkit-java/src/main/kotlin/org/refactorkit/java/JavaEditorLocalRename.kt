package org.refactorkit.java

import org.eclipse.jdt.core.compiler.IProblem
import org.eclipse.jdt.core.dom.ASTVisitor
import org.eclipse.jdt.core.dom.Block
import org.eclipse.jdt.core.dom.CompilationUnit
import org.eclipse.jdt.core.dom.IVariableBinding
import org.eclipse.jdt.core.dom.MethodDeclaration
import org.eclipse.jdt.core.dom.SimpleName
import org.eclipse.jdt.core.dom.VariableDeclarationFragment
import org.eclipse.jdt.core.dom.VariableDeclarationStatement
import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.Reference
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.RiskLevel
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceSetKind
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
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
        return selection(content, providerHash, contextHash, path, point, local)
    }

    /** Returns null for type and member candidates, leaving their existing selector authoritative. */
    fun selectFromBoundUnit(
        unit: CompilationUnit, content: String, providerHash: String, contextHash: String, path: Path, point: SourcePosition,
    ): JavaMutationSelection? {
        val offset = runCatching { TextEdits.offsetOf(content, point) }.getOrNull()
            ?: throw JavaContextAuthorityException("java.selection.notBound", "The cursor is outside the editor capture")
        // JDT can expose a best-effort binding for an ambiguous invocation.
        if (unit.problems.any { it.id in ambiguousBindings && offset in it.sourceStart..it.sourceEnd })
            throw JavaContextAuthorityException("java.selection.ambiguous", "JDT reports an ambiguous binding at the cursor")
        val names = namesIn(unit)
        val candidates = names.filter { offset in it.startPosition until it.startPosition + it.length }
        if (candidates.size > 1)
            throw JavaContextAuthorityException("java.selection.ambiguous", "The editor cursor selects multiple Java names")
        val binding = candidates.singleOrNull()?.resolveBinding()
        if (binding == null || binding.isRecovered)
            throw JavaContextAuthorityException("java.selection.notBound", "The cursor does not select an exact Java binding")
        if (binding !is IVariableBinding || binding.isField || binding.isRecordComponent) return null
        val local = bindingAt(unit, names, candidates.single())
            ?: throw JavaContextAuthorityException("java.selection.operationIncompatible", "The selected variable is outside ordinary local rename scope")
        return selection(content, providerHash, contextHash, path, point, local)
    }

    private fun selection(
        content: String, providerHash: String, contextHash: String, path: Path, point: SourcePosition, local: LocalBinding,
    ): JavaMutationSelection {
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
            val names = namesIn(unit)
            val selected = names.singleOrNull { offset in it.startPosition until it.startPosition + it.length }
            selected?.let { bindingAt(unit, names, it) }
        }
        return (result as? JdtBoundCompilationUnitResolution.Available)?.value
    }

    /** Reuses the same closed JDT binding proof as managed local rename, without producing edits. */
    fun references(snapshot: ProjectSnapshot, location: SourceLocation, includeDeclaration: Boolean): List<Reference>? {
        val file = snapshot.files.singleOrNull { it.path == location.path && it.languageId == "java" &&
            JavaGeneratedSourcePolicy.reason(it) == null } ?: return null
        if (!qualifiedReferenceOwner(snapshot, location.path)) return null
        val offset = runCatching { TextEdits.offsetOf(file.content, location.range.start) }.getOrNull() ?: return null
        val local = bindingAt(snapshot, location.path, offset) ?: return null
        return local.occurrences.filter { includeDeclaration || it != local.declaration }.map { start ->
            Reference(SymbolId(local.key), SourceLocation(location.path, TextEdits.rangeForOffset(file.content, start, local.name.length)))
        }
    }

    private fun qualifiedReferenceOwner(snapshot: ProjectSnapshot, path: Path): Boolean {
        val owner = snapshot.owningJavaBuildSourceRoots(path).singleOrNull() ?: return false
        if (owner.sourceSet.kind != SourceSetKind.MAIN || owner.generated) return false
        val attributes = owner.sourceSet.attributes
        val release = JavaProjectSourceLevelPolicy.resolve(attributes["java.release"], attributes["java.sourceLevel"])
            as? JavaProjectSourceLevelDecision.Supported ?: return false
        val authority = snapshot.semanticAnalysisAuthority as? JavaContextAuthority ?: return false
        return release.sourceLevel in setOf(17, 21) && authority.platforms[release.sourceLevel]?.platformRelease == 21
    }

    private fun namesIn(unit: CompilationUnit): List<SimpleName> {
        val names = mutableListOf<SimpleName>()
        unit.accept(object : ASTVisitor() {
            override fun visit(node: SimpleName): Boolean {
                names += node
                return true
            }
        })
        return names
    }

    private fun bindingAt(unit: CompilationUnit, names: List<SimpleName>, selected: SimpleName): LocalBinding? {
        if (unit.problems.any { it.isError }) return null
        val key = selected.localKey() ?: return null
        val matches = names.filter { it.localKey() == key }
        val declaration = matches.singleOrNull { it.isOrdinaryLocalDeclaration() } ?: return null
        if (matches.any { it.identifier != declaration.identifier || it.length != declaration.identifier.length }) return null
        return LocalBinding(key, declaration.identifier, declaration.startPosition, matches.map { it.startPosition }.sorted())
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

    private val ambiguousBindings = setOf(
        IProblem.AmbiguousType, IProblem.AmbiguousField, IProblem.AmbiguousMethod, IProblem.AmbiguousConstructor,
        IProblem.SuperclassAmbiguous, IProblem.InterfaceAmbiguous, IProblem.FieldTypeAmbiguous,
        IProblem.ArgumentTypeAmbiguous, IProblem.ExceptionTypeAmbiguous, IProblem.ReturnTypeAmbiguous,
        IProblem.ImportAmbiguous, IProblem.JavadocAmbiguousType, IProblem.JavadocAmbiguousField,
        IProblem.JavadocAmbiguousConstructor, IProblem.JavadocAmbiguousMethod, IProblem.JavadocAmbiguousMethodReference,
    )

    private data class LocalBinding(val key: String, val name: String, val declaration: Int, val occurrences: List<Int>)
}
