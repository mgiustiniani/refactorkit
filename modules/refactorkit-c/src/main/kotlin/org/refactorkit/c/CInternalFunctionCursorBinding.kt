package org.refactorkit.c

import org.refactorkit.core.SourcePosition
import java.nio.file.Path

/** Reuses a compiler-certified ordinary family for a source-local cursor occurrence. */
internal object CInternalFunctionCursorBinding {
    fun resolve(
        capture: CBoundedTranslationUnitAsts,
        index: CCompilerDeclarationIndex,
        file: Path,
        position: SourcePosition,
        prototypeTags: CPrototypeTagNavigationFacts? = null,
    ): CCompilerNavigationFacts? {
        val unit = capture.asts.keys.singleOrNull { capture.logicalPaths[it] == file } ?: return null
        val source = capture.sources.getValue(unit)
        val token = CTokenizer().tokenize(source).singleOrNull {
            it.type == CTokenType.IDENTIFIER && it.line - 1 == position.line &&
                position.character >= it.column && position.character < it.column + it.text.length
        } ?: return null
        // Spelling restricts the candidate set. Only the captured native family identifies the occurrence.
        val declaration = index.declarations.singleOrNull {
            it.name == token.text && it.kind == CCompilerDeclarationKind.FUNCTION &&
                it.linkage == CCompilerLinkage.INTERNAL && it.translationUnit == file && it.file == file
        } ?: return null
        val result = CCompilerNavigationFactsDecoder.decode(
            capture.asts, capture.sources, declaration.id, capture.logicalPaths, prototypeTags,
        ) as? CCompilerNavigationReadout.Found ?: return null
        val family = result.facts
        val site = CCompilerNavigationSite(file, declaration.range, setOf(file))
        if (family.definitions.singleOrNull() != site || family.declarations.singleOrNull() != site ||
            family.references.any { it.file != file || it.translationUnits != setOf(file) } ||
            !family.hasOccurrenceAt(file, position)
        ) return null
        return family
    }
}
