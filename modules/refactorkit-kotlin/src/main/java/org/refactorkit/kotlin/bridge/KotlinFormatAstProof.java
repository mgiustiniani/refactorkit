package org.refactorkit.kotlin.bridge;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jetbrains.kotlin.KtNodeTypes;
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys;
import org.jetbrains.kotlin.cli.common.messages.MessageCollector;
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import org.jetbrains.kotlin.com.intellij.lang.ASTNode;
import org.jetbrains.kotlin.com.intellij.openapi.Disposable;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.com.intellij.psi.TokenType;
import org.jetbrains.kotlin.com.intellij.psi.tree.IElementType;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.lexer.KtTokens;
import org.jetbrains.kotlin.psi.KtPsiFactory;

/** Isolated Kotlin parser worker. It compares syntax, tokens and exact comment/string content. */
public final class KotlinFormatAstProof {
    private KotlinFormatAstProof() {}

    public static void main(String[] args) throws Exception {
        boolean script = args.length > 0 && args[0].equals("--script");
        int option = script ? 1 : 0;
        boolean selection = args.length == option + 3 && args[option].equals("--selection");
        if (args.length != option && !selection) throw new IllegalArgumentException("Unexpected parser arguments");
        String extension = script ? ".kts" : ".kt";
        Disposable lifetime = Disposer.newDisposable();
        try {
            CompilerConfiguration configuration = new CompilerConfiguration();
            configuration.put(CLIConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.Companion.getNONE());
            KotlinCoreEnvironment environment = KotlinCoreEnvironment.createForProduction(
                lifetime, configuration, EnvironmentConfigFiles.JVM_CONFIG_FILES
            );
            KtPsiFactory parser = new KtPsiFactory(environment.getProject(), false);
            String beforeText = readSource("before" + extension);
            String document = "document" + extension;
            String afterText = readSource(document);
            List<Span> beforeTokens = selection ? new ArrayList<>() : null;
            List<Span> afterTokens = selection ? new ArrayList<>() : null;
            byte[] before = fingerprint(parser, "before" + extension, beforeText, beforeTokens);
            byte[] after = fingerprint(parser, document, afterText, afterTokens);
            if (!Arrays.equals(before, after)) throw new IllegalArgumentException("Kotlin syntax or exact content changed");
            if (selection) {
                String projected = projectSelection(beforeText, afterText, beforeTokens, afterTokens,
                    Integer.parseInt(args[option + 1]), Integer.parseInt(args[option + 2]));
                if (projected == null) {
                    System.out.println("selection-boundary-unavailable");
                    return;
                }
                if (!Arrays.equals(before, fingerprint(parser, document, projected, null))) {
                    System.out.println("selection-boundary-unavailable");
                    return;
                }
                Files.write(Paths.get(document), projected.getBytes(StandardCharsets.UTF_8));
            }
            System.out.println("verified");
        } finally {
            Disposer.dispose(lifetime);
        }
    }

    private static String readSource(String name) throws Exception {
        byte[] bytes = Files.readAllBytes(Paths.get(name));
        if (bytes.length > 524288) throw new IllegalArgumentException("Kotlin parser input exceeds limit");
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] fingerprint(KtPsiFactory parser, String name, String content, List<Span> tokens) throws Exception {
        ASTNode root = parser.createFile(name, content).getNode();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        hashNode(root, digest, tokens, 0);
        return digest.digest();
    }

    private static void hashNode(ASTNode node, MessageDigest digest, List<Span> tokens, int depth) {
        IElementType type = node.getElementType();
        if (depth > 256 || type == TokenType.ERROR_ELEMENT || type == TokenType.BAD_CHARACTER) {
            throw new IllegalArgumentException("Unexpected Kotlin syntax");
        }
        if (type == TokenType.WHITE_SPACE) return;
        digest.update((byte) 1);
        hashText(type.toString(), digest);
        ASTNode child = node.getFirstChildNode();
        if (type == KtNodeTypes.STRING_TEMPLATE || KtTokens.COMMENTS.contains(type) || child == null) {
            digest.update((byte) 2);
            hashText(node.getText(), digest);
            if (tokens != null && node.getTextLength() > 0) {
                int start = node.getStartOffset();
                tokens.add(new Span(start, start + node.getTextLength()));
            }
        } else {
            for (; child != null; child = child.getTreeNext()) hashNode(child, digest, tokens, depth + 1);
        }
        digest.update((byte) 3);
    }

    private static String projectSelection(String before, String after,
        List<Span> beforeTokens, List<Span> afterTokens, int firstLine, int lastLine) {
        if (firstLine < 0 || lastLine < firstLine || lastLine == Integer.MAX_VALUE) return null;
        int start = lineOffset(before, firstLine);
        int end = lineOffset(before, lastLine + 1);
        if (start >= end || beforeTokens.size() != afterTokens.size()) return null;

        // Equal fingerprints identify the same ordered tokens, including indivisible literals and comments.
        int first = 0;
        while (first < beforeTokens.size() && beforeTokens.get(first).end <= start) first++;
        int next = first;
        while (next < beforeTokens.size() && beforeTokens.get(next).start < end) next++;
        if (first == next) return before;
        int last = next - 1;
        Span originalFirst = beforeTokens.get(first);
        Span originalLast = beforeTokens.get(last);
        if (originalFirst.start < start || originalLast.end > end) return null;

        int targetStart = lineStart(after, afterTokens.get(first).start);
        int targetEnd = lineEnd(after, afterTokens.get(last).end);
        if ((first > 0 && afterTokens.get(first - 1).end > targetStart)
            || (next < afterTokens.size() && afterTokens.get(next).start < targetEnd)) return null;

        int originalStart = lineStart(before, originalFirst.start);
        int originalEnd = lineEnd(before, originalLast.end);
        return before.substring(0, originalStart) + after.substring(targetStart, targetEnd)
            + before.substring(originalEnd);
    }

    private static int lineOffset(String text, int line) {
        int start = 0;
        while (line-- > 0 && start < text.length()) {
            int newline = text.indexOf('\n', start);
            start = newline < 0 ? text.length() : newline + 1;
        }
        return start;
    }

    private static int lineStart(String text, int offset) {
        return text.lastIndexOf('\n', offset - 1) + 1;
    }

    private static int lineEnd(String text, int offset) {
        int newline = text.indexOf('\n', offset);
        return newline < 0 ? text.length() : newline;
    }

    private static final class Span {
        final int start;
        final int end;

        Span(int start, int end) {
            this.start = start;
            this.end = end;
        }
    }

    private static void hashText(String value, MessageDigest digest) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) (bytes.length >>> 24));
        digest.update((byte) (bytes.length >>> 16));
        digest.update((byte) (bytes.length >>> 8));
        digest.update((byte) bytes.length);
        digest.update(bytes);
    }
}
