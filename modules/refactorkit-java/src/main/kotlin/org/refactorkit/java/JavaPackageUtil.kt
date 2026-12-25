package org.refactorkit.java

import org.eclipse.jdt.core.compiler.IScanner
import org.eclipse.jdt.core.compiler.ITerminalSymbols as Token
import org.eclipse.jdt.core.compiler.InvalidInputException
import java.nio.file.Path
import java.nio.file.Paths
import javax.lang.model.SourceVersion

internal sealed interface JavaPackageHeader {
    data object Absent : JavaPackageHeader
    data object Malformed : JavaPackageHeader
    data class Declared(
        val name: String,
        val startOfName: Int,
        val endOfName: Int,
        val endOfStatement: Int,
        val rawName: String,
    ) : JavaPackageHeader {
        val hasEmbeddedComments: Boolean get() = "/*" in rawName || "//" in rawName
        val hasUnicodeEscapes: Boolean get() = '\\' in rawName
    }
}

object JavaPackageUtil {
    /** Extracts the package name, or "" when the header has no readable declaration. */
    fun extractPackage(content: String): String =
        (readHeader(content) as? JavaPackageHeader.Declared)?.name.orEmpty()

    /** A nonempty package name under the supported relocation spelling rules. */
    internal fun isRelocationPackageName(packageName: String, sourceLevel: Int = 8): Boolean {
        // The reserved-name change within the supported source range is the Java 9 underscore.
        val namingRules = if (sourceLevel == 8) SourceVersion.RELEASE_8 else SourceVersion.RELEASE_9
        return SourceVersion.isName(packageName, namingRules) && packageName.split('.').all { segment ->
            (segment.first().isLetter() || segment.first() == '_' || segment.first() == '$') &&
                segment.all(JavaLexer::isIdentChar)
        }
    }

    /** Reads only the compilation unit header and retains offsets into the original source. */
    internal fun readHeader(content: String): JavaPackageHeader {
        val scanner = JavaLexer.compilationUnitScanner(content)
        try {
            when (tokenAfterAnnotations(scanner)) {
                Token.TokenNameERROR -> return JavaPackageHeader.Malformed
                Token.TokenNamepackage -> return readPackageName(content, scanner)
                else -> return JavaPackageHeader.Absent
            }
        } catch (_: InvalidInputException) {
            return JavaPackageHeader.Malformed
        }
    }

    private fun readPackageName(content: String, scanner: IScanner): JavaPackageHeader {
        if (!isPackageIdentifier(scanner.nextToken)) return JavaPackageHeader.Malformed
        val first = scanner.currentTokenStartPosition
        val name = StringBuilder(String(scanner.currentTokenSource))
        var end = scanner.currentTokenEndPosition + 1
        var token = scanner.nextToken
        while (token == Token.TokenNameDOT) {
            if (!isPackageIdentifier(scanner.nextToken)) return JavaPackageHeader.Malformed
            name.append('.').append(scanner.currentTokenSource)
            end = scanner.currentTokenEndPosition + 1
            token = scanner.nextToken
        }
        if (token != Token.TokenNameSEMICOLON) return JavaPackageHeader.Malformed
        return JavaPackageHeader.Declared(
            name.toString(), first, end, scanner.currentTokenEndPosition + 1, content.substring(first, end),
        )
    }

    private fun tokenAfterAnnotations(scanner: IScanner): Int {
        var token = scanner.nextToken
        while (token == Token.TokenNameAT) {
            token = scanner.nextToken
            if (token == Token.TokenNameinterface) return token
            if (!isPackageIdentifier(token)) return Token.TokenNameERROR
            token = scanner.nextToken
            while (token == Token.TokenNameDOT) {
                if (!isPackageIdentifier(scanner.nextToken)) return Token.TokenNameERROR
                token = scanner.nextToken
            }
            if (token == Token.TokenNameLPAREN) {
                var depth = 1
                while (depth > 0) {
                    when (scanner.nextToken) {
                        Token.TokenNameLPAREN -> depth++
                        Token.TokenNameRPAREN -> depth--
                        Token.TokenNameEOF, Token.TokenNameERROR -> return Token.TokenNameERROR
                    }
                }
                token = scanner.nextToken
            }
        }
        return token
    }

    private fun isPackageIdentifier(token: Int): Boolean = when (token) {
        Token.TokenNameIdentifier, Token.TokenNameUNDERSCORE, Token.TokenNameRestrictedIdentifierYield,
        Token.TokenNameRestrictedIdentifierrecord, Token.TokenNameRestrictedIdentifiersealed,
        Token.TokenNameRestrictedIdentifierpermits, Token.TokenNameRestrictedIdentifierWhen -> true
        else -> false
    }

    /** Converts a package name to a relative directory path. */
    fun packageToPath(pkg: String): Path =
        Paths.get(pkg.replace('.', '/'))

    /** Converts a relative source path (e.g. src/main/java/com/example/Foo.java) to a package name. */
    fun pathToPackage(filePath: Path, sourceRoot: Path): String {
        val relative = try {
            sourceRoot.relativize(filePath)
        } catch (_: IllegalArgumentException) {
            filePath
        }
        val parent = relative.parent ?: return ""
        return parent.toString().replace('/', '.').replace('\\', '.')
    }

    /** Returns the simple class name from a FQN (e.g. "UserManager" from "com.example.UserManager"). */
    fun simpleName(fqn: String): String = fqn.substringAfterLast('.')

    /** Returns the package part of a FQN (e.g. "com.example" from "com.example.UserManager"). */
    fun packageOf(fqn: String): String {
        val last = fqn.lastIndexOf('.')
        return if (last < 0) "" else fqn.substring(0, last)
    }

    /** Rebuilds a FQN from package + simple name. */
    fun fqn(pkg: String, simpleName: String): String =
        if (pkg.isEmpty()) simpleName else "$pkg.$simpleName"

    /**
     * Given a source file path relative to the workspace root and a list of known
     * source roots (also relative), returns the best-matching source root.
     */
    fun detectSourceRoot(filePath: Path, sourceRoots: List<Path>): Path? =
        sourceRoots.firstOrNull { filePath.startsWith(it) }
}
