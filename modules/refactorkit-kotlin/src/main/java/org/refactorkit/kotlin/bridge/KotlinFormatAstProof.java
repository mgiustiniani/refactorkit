package org.refactorkit.kotlin.bridge;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.Arrays;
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
        boolean script = args.length == 1 && args[0].equals("--script");
        if (args.length != 0 && !script) throw new IllegalArgumentException("Unexpected parser arguments");
        String extension = script ? ".kts" : ".kt";
        Disposable lifetime = Disposer.newDisposable();
        try {
            CompilerConfiguration configuration = new CompilerConfiguration();
            configuration.put(CLIConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.Companion.getNONE());
            KotlinCoreEnvironment environment = KotlinCoreEnvironment.createForProduction(
                lifetime, configuration, EnvironmentConfigFiles.JVM_CONFIG_FILES
            );
            KtPsiFactory parser = new KtPsiFactory(environment.getProject(), false);
            byte[] before = fingerprint(parser, "before" + extension);
            byte[] after = fingerprint(parser, "document" + extension);
            if (!Arrays.equals(before, after)) throw new IllegalArgumentException("Kotlin syntax or exact content changed");
            System.out.println("verified");
        } finally {
            Disposer.dispose(lifetime);
        }
    }

    private static byte[] fingerprint(KtPsiFactory parser, String name) throws Exception {
        byte[] bytes = Files.readAllBytes(Paths.get(name));
        if (bytes.length > 524288) throw new IllegalArgumentException("Kotlin parser input exceeds limit");
        ASTNode root = parser.createFile(name, new String(bytes, StandardCharsets.UTF_8)).getNode();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        hashNode(root, digest, 0);
        return digest.digest();
    }

    private static void hashNode(ASTNode node, MessageDigest digest, int depth) {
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
        } else {
            for (; child != null; child = child.getTreeNext()) hashNode(child, digest, depth + 1);
        }
        digest.update((byte) 3);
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
