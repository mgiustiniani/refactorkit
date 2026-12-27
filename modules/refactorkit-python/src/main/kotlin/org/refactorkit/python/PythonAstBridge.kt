package org.refactorkit.python

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import org.refactorkit.core.Diagnostic
import org.refactorkit.core.RefactoringEvidence
import org.refactorkit.core.SourceLocation
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Symbol
import org.refactorkit.core.SymbolId
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.TimeUnit

data class PythonAstAnalysis(
    val symbols: List<Symbol>,
    val diagnostics: List<Diagnostic>,
)

/**
 * Isolated stdlib `ast` bridge. Runs `python3 -I -S -B -c <script>` and feeds
 * UTF-8 source strictly on stdin without importing, compiling to bytecode, or
 * executing the analysed module.
 */
object PythonAstBridge {
    private val json = Json { ignoreUnknownKeys = true }

    private const val AST_SCRIPT = """
import ast, json, sys

def utf16_col(line_text, byte_col):
    if byte_col <= 0:
        return 0
    raw = line_text.encode("utf-8")
    prefix = raw[:byte_col].decode("utf-8", errors="ignore")
    return len(prefix.encode("utf-16-le")) // 2

def utf16_col_from_char(line_text, char_col):
    if char_col <= 0:
        return 0
    return len(line_text[:char_col].encode("utf-16-le")) // 2

def make_range(lines, lineno, col, end_lineno, end_col):
    s_line = max(0, (lineno or 1) - 1)
    e_line = max(s_line, (end_lineno or lineno or 1) - 1)
    s_text = lines[s_line] if s_line < len(lines) else ""
    e_text = lines[e_line] if e_line < len(lines) else s_text
    s_col = utf16_col(s_text, col or 0)
    e_col = utf16_col(e_text, end_col if end_col is not None else (col or 0))
    if e_line == s_line and e_col < s_col:
        e_col = s_col
    return s_line, s_col, e_line, e_col

def make_syntax_range(lines, lineno, offset, end_lineno, end_offset):
    s_line = max(0, (lineno or 1) - 1)
    e_line = max(s_line, (end_lineno or lineno or 1) - 1)
    s_text = lines[s_line] if s_line < len(lines) else ""
    e_text = lines[e_line] if e_line < len(lines) else s_text
    s_char = max(0, (offset or 1) - 1)
    e_char = max(0, (end_offset or offset or 1) - 1)
    s_col = utf16_col_from_char(s_text, s_char)
    e_col = utf16_col_from_char(e_text, e_char)
    if e_line == s_line and e_col < s_col:
        e_col = s_col
    return s_line, s_col, e_line, e_col

source = sys.stdin.buffer.read().decode("utf-8")
lines = source.splitlines()
try:
    tree = ast.parse(source)
except SyntaxError as exc:
    s_line, s_col, e_line, e_col = make_syntax_range(lines, exc.lineno, exc.offset, exc.end_lineno, exc.end_offset)
    sys.stdout.write(json.dumps({
        "ok": False,
        "diagnostic": {
            "code": "python.syntaxError",
            "message": exc.msg or "Syntax error",
            "startLine": s_line,
            "startCharacter": s_col,
            "endLine": e_line,
            "endCharacter": e_col,
        },
    }))
    sys.exit(0)

symbols = []

def emit(name, kind, scope, node):
    s_line, s_col, e_line, e_col = make_range(lines, node.lineno, node.col_offset, getattr(node, "end_lineno", node.lineno), getattr(node, "end_col_offset", node.col_offset))
    qualified = f"{scope}.{name}" if scope else name
    symbols.append({
        "id": qualified,
        "name": name,
        "kind": kind,
        "startLine": s_line,
        "startCharacter": s_col,
        "endLine": e_line,
        "endCharacter": e_col,
    })

def emit_params(args, scope):
    params = list(getattr(args, "posonlyargs", ())) + list(args.args) + list(args.kwonlyargs)
    if args.vararg is not None:
        params.append(args.vararg)
    if args.kwarg is not None:
        params.append(args.kwarg)
    for arg in params:
        emit(arg.arg, "PARAMETER", scope, arg)

def walk_body(body, scope, inside_class):
    for node in body:
        if isinstance(node, ast.ClassDef):
            emit(node.name, "CLASS", scope, node)
            next_scope = f"{scope}.{node.name}" if scope else node.name
            walk_body(node.body, next_scope, True)
        elif isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            kind = "METHOD" if inside_class else "FUNCTION"
            emit(node.name, kind, scope, node)
            next_scope = f"{scope}.{node.name}" if scope else node.name
            emit_params(node.args, next_scope)
            walk_body(node.body, next_scope, False)
        elif isinstance(node, ast.Assign):
            for target in node.targets:
                if isinstance(target, ast.Name):
                    emit(target.id, "FIELD" if inside_class else "VARIABLE", scope, target)
        elif isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
            emit(node.target.id, "FIELD" if inside_class else "VARIABLE", scope, node.target)

walk_body(tree.body, "", False)
sys.stdout.write(json.dumps({"ok": True, "symbols": symbols}))
"""

    fun analyze(
        toolchain: PythonToolchain,
        path: Path,
        content: String,
        timeoutMs: Long = PythonToolchain.DEFAULT_TIMEOUT_MS,
    ): PythonAstAnalysis {
        val sourceBytes = content.toByteArray(StandardCharsets.UTF_8)
        if (sourceBytes.size > PythonToolchain.MAX_SOURCE_BYTES) {
            return PythonAstAnalysis(
                symbols = emptyList(),
                diagnostics = listOf(
                    Diagnostic(
                        message = "Python source exceeds ${PythonToolchain.MAX_SOURCE_BYTES} byte limit",
                        severity = Diagnostic.Severity.ERROR,
                        code = "python.sourceLimitExceeded",
                    ),
                ),
            )
        }
        val builder = ProcessBuilder(
            toolchain.executable.toString(),
            "-I",
            "-S",
            "-B",
            "-c",
            AST_SCRIPT,
        )
        builder.environment().clear()
        val process = builder.start()
        var stdoutBytes = ByteArray(0)
        var stderrBytes = ByteArray(0)
        val outThread = Thread { stdoutBytes = readBounded(process.inputStream, PythonToolchain.MAX_OUTPUT_BYTES) }
        val errThread = Thread { stderrBytes = readBounded(process.errorStream, PythonToolchain.MAX_OUTPUT_BYTES) }
        outThread.isDaemon = true
        errThread.isDaemon = true
        outThread.start()
        errThread.start()

        try {
            process.outputStream.use { it.write(sourceBytes) }
        } catch (_: Exception) {
            // Process may have exited early; inspect exit code below.
        }

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return PythonAstAnalysis(
                symbols = emptyList(),
                diagnostics = listOf(
                    Diagnostic(
                        message = "Python AST analysis timed out after ${timeoutMs}ms",
                        severity = Diagnostic.Severity.ERROR,
                        code = "python.analysisTimeout",
                    ),
                ),
            )
        }
        outThread.join(2_000)
        errThread.join(2_000)
        if (process.exitValue() != 0) {
            val detail = stderrBytes.toString(StandardCharsets.UTF_8).trim().take(1_024)
            return PythonAstAnalysis(
                symbols = emptyList(),
                diagnostics = listOf(
                    Diagnostic(
                        message = detail.ifEmpty { "Python AST helper exited with code ${process.exitValue()}" },
                        severity = Diagnostic.Severity.ERROR,
                        code = "python.analysisFailed",
                    ),
                ),
            )
        }
        val payload = json.parseToJsonElement(stdoutBytes.toString(StandardCharsets.UTF_8)).jsonObject
        return decodePayload(path, payload)
    }

    private fun decodePayload(path: Path, payload: JsonObject): PythonAstAnalysis {
        if (!payload.getValue("ok").jsonPrimitive.boolean) {
            val diag = payload.getValue("diagnostic").jsonObject
            val range = SourceRange(
                SourcePosition(diag.getValue("startLine").jsonPrimitive.int, diag.getValue("startCharacter").jsonPrimitive.int),
                SourcePosition(diag.getValue("endLine").jsonPrimitive.int, diag.getValue("endCharacter").jsonPrimitive.int),
            )
            return PythonAstAnalysis(
                symbols = emptyList(),
                diagnostics = listOf(
                    Diagnostic(
                        message = diag.getValue("message").jsonPrimitive.content,
                        severity = Diagnostic.Severity.ERROR,
                        location = SourceLocation(path, range),
                        code = diag.getValue("code").jsonPrimitive.content,
                    ),
                ),
            )
        }
        val modulePrefix = path.toString().replace('\\', '/').removeSuffix(".py").replace('/', '.')
        val symbols = payload.getValue("symbols").jsonArray.map { entry ->
            val obj = entry.jsonObject
            val qualified = obj.getValue("id").jsonPrimitive.content
            val range = SourceRange(
                SourcePosition(obj.getValue("startLine").jsonPrimitive.int, obj.getValue("startCharacter").jsonPrimitive.int),
                SourcePosition(obj.getValue("endLine").jsonPrimitive.int, obj.getValue("endCharacter").jsonPrimitive.int),
            )
            Symbol(
                id = SymbolId("$modulePrefix#$qualified"),
                name = obj.getValue("name").jsonPrimitive.content,
                kind = Symbol.Kind.valueOf(obj.getValue("kind").jsonPrimitive.content),
                location = SourceLocation(path, range),
                languageId = PythonLanguageAdapter.LANGUAGE_ID,
            )
        }
        return PythonAstAnalysis(symbols = symbols, diagnostics = emptyList())
    }

    private fun readBounded(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8_192)
        var total = 0
        while (total < maxBytes) {
            val read = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (read <= 0) break
            out.write(buf, 0, read)
            total += read
        }
        return out.toByteArray()
    }
}
