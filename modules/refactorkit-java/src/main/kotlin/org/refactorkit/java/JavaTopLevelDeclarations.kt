package org.refactorkit.java

import org.eclipse.jdt.core.JavaCore
import org.eclipse.jdt.core.compiler.ITerminalSymbols as Token
import org.eclipse.jdt.core.compiler.InvalidInputException
import org.eclipse.jdt.core.dom.AST
import org.eclipse.jdt.core.dom.ASTParser
import org.eclipse.jdt.core.dom.AbstractTypeDeclaration
import org.eclipse.jdt.core.dom.CompilationUnit
import org.refactorkit.core.Symbol

/** Source declarations are lexical evidence. Changing a whole file requires a separate structural check. */
internal object JavaTopLevelDeclarations {
    data class Declaration(val name: String, val kind: Symbol.Kind, val offset: Int, val isPublic: Boolean)

    fun discover(content: String): List<Declaration> {
        val scanner = JavaLexer.compilationUnitScanner(content)
        val declarations = mutableListOf<Declaration>()
        var braces = 0
        var parentheses = 0
        var previous = Token.TokenNameEOF
        var waitingForName: Symbol.Kind? = null
        var isPublic = false
        while (true) {
            val token = try {
                scanner.nextToken
            } catch (_: InvalidInputException) {
                break
            }
            if (token == Token.TokenNameEOF || token == Token.TokenNameERROR) break
            if (braces == 0 && parentheses == 0) {
                if (token == Token.TokenNameIdentifier) {
                    waitingForName?.let { kind ->
                        val offset = scanner.currentTokenStartPosition
                        val name = content.substring(offset, scanner.currentTokenEndPosition + 1)
                        if ('\\' !in name) declarations += Declaration(name, kind, offset, isPublic)
                    }
                }
                waitingForName = if (previous == Token.TokenNameDOT) null else when (token) {
                    Token.TokenNameclass -> Symbol.Kind.CLASS
                    Token.TokenNameinterface -> if (previous == Token.TokenNameAT) Symbol.Kind.ANNOTATION else Symbol.Kind.INTERFACE
                    Token.TokenNameenum -> Symbol.Kind.ENUM
                    Token.TokenNameRestrictedIdentifierrecord -> Symbol.Kind.RECORD
                    Token.TokenNameIdentifier -> {
                        val start = scanner.currentTokenStartPosition
                        if (scanner.currentTokenEndPosition - start == 5 && content.startsWith("record", start)) Symbol.Kind.RECORD
                        else null
                    }
                    else -> null
                }
                when (token) {
                    Token.TokenNamepublic -> isPublic = true
                    Token.TokenNameSEMICOLON -> isPublic = false
                }
            }
            when (token) {
                Token.TokenNameLPAREN -> parentheses++
                Token.TokenNameRPAREN -> parentheses = (parentheses - 1).coerceAtLeast(0)
                Token.TokenNameLBRACE -> braces++
                Token.TokenNameRBRACE -> {
                    braces = (braces - 1).coerceAtLeast(0)
                    if (braces == 0 && parentheses == 0) isPublic = false
                }
            }
            previous = token
        }
        return declarations
    }

    fun ownsSourceFile(content: String, symbolFqn: String): Boolean {
        val options = mutableMapOf<String, String>()
        JavaCore.setComplianceOptions(JavaCore.VERSION_25, options)
        val unit = ASTParser.newParser(AST.getJLSLatest()).apply {
            setKind(ASTParser.K_COMPILATION_UNIT)
            setCompilerOptions(options)
            setResolveBindings(false)
            setSource(content.toCharArray())
        }.createAST(null) as CompilationUnit
        if (unit.problems.any { it.isError }) return false
        val type = unit.types().singleOrNull() as? AbstractTypeDeclaration ?: return false
        val packageName = unit.`package`?.name?.fullyQualifiedName.orEmpty()
        return JavaPackageUtil.fqn(packageName, type.name.identifier) == symbolFqn
    }
}
