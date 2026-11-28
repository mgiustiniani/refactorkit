package org.refactorkit.kotlin.bridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.jetbrains.kotlin.cli.common.ExitCode;
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity;
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation;
import org.jetbrains.kotlin.cli.common.messages.MessageRenderer;
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler;

/** Minimal isolated entry point for the explicitly supplied Kotlin compiler. */
public final class KotlinCompilerBridgeMain {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern MODULE_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
    private static final long MAX_XML_BYTES = 6L * 1024L * 1024L;
    private static final String NAMED_DIAGNOSTICS = "-Xrender-internal-diagnostic-names";
    private static final int MAX_JAVA_SOURCE_FILES = 256;
    private static final Set<String> VALUE_OPTIONS = immutableSet(
        "-language-version", "-api-version", "-jvm-target", "-module-name", "-jdk-home", "-classpath", "-d"
    );
    private static final Set<String> FLAG_OPTIONS = immutableSet("-no-stdlib", "-no-reflect", "-Xuse-k2", NAMED_DIAGNOSTICS);

    private KotlinCompilerBridgeMain() {}

    public static void main(String[] args) {
        try {
            if (args.length < 4 || !SHA256.matcher(args[0]).matches() || !"--".equals(args[2])) {
                fail("kotlin.bridgeArgumentsInvalid");
                return;
            }
            Path overlay = canonicalDirectory(Paths.get(args[1]));
            String[] compilerArguments = new String[args.length - 3];
            System.arraycopy(args, 3, compilerArguments, 0, compilerArguments.length);
            BridgeInputs inputs = validateCompilerArguments(overlay, compilerArguments);

            BoundedOutputStream bounded = new BoundedOutputStream(MAX_XML_BYTES);
            ExitCode exitCode;
            try (PrintStream output = new PrintStream(bounded, false, "UTF-8")) {
                exitCode = new K2JVMCompiler().exec(output, XML_WITH_RANGES, compilerArguments);
            }
            String xmlBase64 = Base64.getEncoder().encodeToString(bounded.toByteArray());
            String exitName = exitCode.name();
            String symbolPayload = "\"symbolsComplete\":false,\"symbolFailure\":\"kotlin.symbolCompilationFailed\"";
            if ("OK".equals(exitName)) {
                try {
                    java.util.Map<String, KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature> signatures =
                        KotlinCompilerCallableSignatureExtractor.extract(
                            inputs.sources, inputs.jdkHome, inputs.classpath, inputs.jvmTarget
                        );
                    java.util.List<KotlinCompilerSymbolExtractor.ExtractedSymbol> symbols =
                        KotlinCompilerSymbolExtractor.extract(inputs.sources, inputs.outputDirectory, signatures);
                    symbolPayload = renderSymbols(
                        symbols,
                        KotlinCompilerSymbolExtractor.verifiedJvmStaticBridgeOwners(symbols, inputs.outputDirectory),
                        KotlinCompilerUsageExtractor.extract(
                            inputs.sources, inputs.jdkHome, inputs.classpath, inputs.jvmTarget, symbols
                        )
                    );
                } catch (KotlinCompilerSymbolExtractor.SymbolExtractionException failure) {
                    symbolPayload = "\"symbolsComplete\":false,\"symbolFailure\":\"" + escape(failure.getMessage()) + "\"";
                } catch (Throwable failure) {
                    symbolPayload = "\"symbolsComplete\":false,\"symbolFailure\":\"kotlin.symbolExtractionFailed\"";
                }
            }
            System.out.print("{\"schema\":1,\"complete\":true,\"snapshotHash\":\"" + args[0] +
                "\",\"exitCode\":\"" + escape(exitName) + "\",\"xmlBase64\":\"" + xmlBase64 + "\"," +
                symbolPayload + "}");
        } catch (IllegalArgumentException failure) {
            fail("kotlin.bridgeArgumentsInvalid");
        } catch (OutputLimitException failure) {
            fail("kotlin.compilerOutputLimit");
        } catch (Throwable failure) {
            fail("kotlin.compilerBridgeFailed");
        }
    }

    // The compiler supplies range endpoints that its standard XML renderer omits.
    private static final MessageRenderer XML_WITH_RANGES = new MessageRenderer() {
        @Override public String renderPreamble() { return XML.renderPreamble(); }
        @Override public String renderConclusion() { return XML.renderConclusion(); }
        @Override public String getName() { return XML.getName(); }
        @Override public String renderUsage(String usage) { return XML.renderUsage(usage); }

        @Override
        public String render(CompilerMessageSeverity severity, String message, CompilerMessageSourceLocation location) {
            String rendered = XML.render(severity, message, location);
            if (location == null || location.getLineEnd() <= 0 || location.getColumnEnd() <= 0) return rendered;
            int tagEnd = rendered.indexOf('>');
            if (tagEnd < 0) return rendered;
            return rendered.substring(0, tagEnd) + " lineEnd=\"" + location.getLineEnd()
                + "\" columnEnd=\"" + location.getColumnEnd() + "\"" + rendered.substring(tagEnd);
        }
    };

    private static BridgeInputs validateCompilerArguments(Path overlay, String[] arguments) throws IOException {
        if (arguments.length == 0 || arguments.length > 4096) throw new IllegalArgumentException();
        Set<String> seen = new HashSet<>();
        java.util.List<Path> sources = new java.util.ArrayList<Path>();
        Path outputDirectory = null;
        int javaFiles = 0;
        Path jdkHome = null;
        java.util.List<Path> classpath = Collections.emptyList();
        String jvmTarget = null;
        String languageVersion = null;
        String apiVersion = null;
        for (int index = 0; index < arguments.length; index++) {
            String value = arguments[index];
            if (value.indexOf('\0') >= 0 || value.length() > 4096) throw new IllegalArgumentException();
            if (VALUE_OPTIONS.contains(value)) {
                if (!seen.add(value) || ++index >= arguments.length) throw new IllegalArgumentException();
                String optionValue = arguments[index];
                if (optionValue.indexOf('\0') >= 0 || optionValue.length() > 32768) throw new IllegalArgumentException();
                if ("-d".equals(value)) outputDirectory = requireInsideOverlay(overlay, Paths.get(optionValue), false);
                if ("-jdk-home".equals(value)) jdkHome = canonicalDirectory(Paths.get(optionValue));
                if ("-classpath".equals(value)) classpath = validateClasspath(optionValue);
                if ("-jvm-target".equals(value)) jvmTarget = optionValue;
                if ("-module-name".equals(value) && !MODULE_NAME.matcher(optionValue).matches()) {
                    throw new IllegalArgumentException();
                }
                if ("-language-version".equals(value)) languageVersion = optionValue;
                if ("-api-version".equals(value)) apiVersion = optionValue;
            } else if (FLAG_OPTIONS.contains(value)) {
                if (!seen.add(value)) throw new IllegalArgumentException();
            } else if (value.startsWith("-")) {
                throw new IllegalArgumentException();
            } else {
                Path source = requireInsideOverlay(overlay, Paths.get(value), true);
                String fileName = source.getFileName().toString();
                if (fileName.endsWith(".kt")) {
                    sources.add(source);
                } else if (!fileName.endsWith(".java") || ++javaFiles > MAX_JAVA_SOURCE_FILES ||
                    !seen.add("java-source:" + source)) {
                    throw new IllegalArgumentException();
                }
            }
        }
        if (javaFiles > 0 && !seen.contains(NAMED_DIAGNOSTICS)) throw new IllegalArgumentException();
        if (sources.isEmpty() || outputDirectory == null || !seen.contains("-d") || !seen.contains("-jdk-home") ||
            !seen.contains("-jvm-target") || !seen.contains("-language-version") ||
            !seen.contains("-api-version") || !seen.contains("-no-stdlib") || !seen.contains("-no-reflect")) {
            throw new IllegalArgumentException();
        }
        if (jdkHome == null || jvmTarget == null || !"2.0".equals(languageVersion) || !"2.0".equals(apiVersion)) {
            throw new IllegalArgumentException();
        }
        return new BridgeInputs(
            Collections.unmodifiableList(sources), outputDirectory, jdkHome,
            Collections.unmodifiableList(classpath), jvmTarget
        );
    }

    private static String renderSymbols(
        java.util.List<KotlinCompilerSymbolExtractor.ExtractedSymbol> symbols,
        java.util.Map<String, String> jvmStaticBridgeOwners,
        KotlinCompilerUsageExtractor.UsageProof proof
    ) {
        StringBuilder json = new StringBuilder("\"symbolsComplete\":true,\"symbols\":[");
        for (int index = 0; index < symbols.size(); index++) {
            if (index > 0) json.append(',');
            KotlinCompilerSymbolExtractor.ExtractedSymbol symbol = symbols.get(index);
            json.append("{\"identity\":\"").append(escape(symbol.identity()))
                .append("\",\"name\":\"").append(escape(symbol.name()))
                .append("\",\"kind\":\"").append(escape(symbol.kind()))
                .append("\",\"path\":\"").append(escape(symbol.path()))
                .append("\",\"owner\":\"").append(escape(symbol.owner()))
                .append("\",\"jvmName\":\"").append(escape(symbol.jvmName()))
                .append("\",\"descriptor\":\"").append(escape(symbol.descriptor()))
                .append("\",\"selectionText\":\"").append(escape(symbol.selectionText()))
                .append("\",\"visibility\":\"").append(escape(symbol.visibility()))
                .append("\",\"companion\":").append(symbol.isCompanion())
                .append(",\"topLevelFunction\":").append(symbol.isTopLevelFunction())
                .append(",\"movePlainFunction\":").append(symbol.isMovePlainFunction())
                .append(",\"containsCallableReference\":").append(symbol.containsCallableReference())
                .append(",\"overrideFamilyId\":\"").append(escape(symbol.overrideFamilyId()))
                .append("\",\"hierarchyMember\":").append(symbol.isHierarchyMember())
                .append(",\"topLevelDeclaration\":").append(symbol.isTopLevelDeclaration())
                .append(",\"sourceTopLevelDeclarationCount\":").append(symbol.sourceTopLevelDeclarationCount())
                .append(",\"declarationStartOffset\":").append(symbol.declarationStartOffset())
                .append(",\"declarationEndOffset\":").append(symbol.declarationEndOffset())
                .append(",\"bodyStartOffset\":").append(symbol.bodyStartOffset())
                .append(",\"bodyEndOffset\":").append(symbol.bodyEndOffset())
                .append(",\"simpleIntegerExpressionBody\":").append(symbol.isSimpleIntegerExpressionBody())
                .append(",\"extensionReceiver\":").append(symbol.hasExtensionReceiver())
                .append(",\"suspendFunction\":").append(symbol.isSuspendFunction())
                .append(",\"dataClass\":").append(symbol.isDataClass())
                .append(",\"sealedClass\":").append(symbol.isSealedClass())
                .append(",\"valueClass\":").append(symbol.isValueClass())
                .append(",\"delegatedProperty\":").append(symbol.isDelegatedProperty())
                .append(",\"plainPropertyKind\":\"").append(symbol.plainPropertyKind().name()).append('"')
                .append(",\"jvmNameEffect\":").append(symbol.hasJvmNameEffect())
                .append(",\"externalHierarchyBoundary\":").append(symbol.hasExternalHierarchyBoundary())
                .append(",\"startOffset\":").append(symbol.startOffset())
                .append(",\"endOffset\":").append(symbol.endOffset());
            String bridgeOwner = jvmStaticBridgeOwners.get(symbol.identity());
            if (bridgeOwner != null) json.append(",\"jvmStaticBridgeOwner\":\"").append(escape(bridgeOwner)).append('"');
            json.append('}');
        }
        json.append("],\"usagesComplete\":true,\"usages\":");
        renderUsages(json, proof.usages);
        if (proof.callableReferences != null) {
            json.append(",\"callableReferences\":");
            renderUsages(json, proof.callableReferences);
        }
        return json.toString();
    }

    private static void renderUsages(StringBuilder json, java.util.List<KotlinCompilerUsageExtractor.ExtractedUsage> usages) {
        json.append('[');
        for (int index = 0; index < usages.size(); index++) {
            if (index > 0) json.append(',');
            KotlinCompilerUsageExtractor.ExtractedUsage usage = usages.get(index);
            json.append("{\"path\":\"").append(escape(usage.path()))
                .append("\",\"targetIdentity\":\"").append(escape(usage.targetIdentity()))
                .append("\",\"selectionText\":\"").append(escape(usage.selectionText()))
                .append("\",\"startOffset\":").append(usage.startOffset())
                .append(",\"endOffset\":").append(usage.endOffset())
                .append(",\"propertyAccess\":\"").append(usage.propertyAccess().name()).append("\"}");
        }
        json.append(']');
    }

    private static java.util.List<Path> validateClasspath(String value) throws IOException {
        if (value.trim().isEmpty()) return Collections.emptyList();
        String[] entries = value.split(Pattern.quote(System.getProperty("path.separator")), -1);
        if (entries.length > 4096) throw new IllegalArgumentException();
        java.util.List<Path> validated = new java.util.ArrayList<Path>();
        for (String entry : entries) {
            if (entry.trim().isEmpty()) throw new IllegalArgumentException();
            Path path = Paths.get(entry).toAbsolutePath().normalize();
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path) ||
                !path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
                throw new IllegalArgumentException();
            }
            validated.add(path.toRealPath());
        }
        return validated;
    }

    private static Path canonicalDirectory(Path path) throws IOException {
        Path normalized = path.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalized) || Files.isSymbolicLink(normalized)) throw new IllegalArgumentException();
        return normalized.toRealPath();
    }

    private static Path requireInsideOverlay(Path overlay, Path path, boolean regularFile) throws IOException {
        Path normalized = path.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalized)) throw new IllegalArgumentException();
        if (regularFile && !Files.isRegularFile(normalized)) throw new IllegalArgumentException();
        if (!regularFile && !Files.isDirectory(normalized)) throw new IllegalArgumentException();
        Path canonical = normalized.toRealPath();
        if (!canonical.startsWith(overlay) || canonical.equals(overlay)) throw new IllegalArgumentException();
        return canonical;
    }

    private static Set<String> immutableSet(String... values) {
        return Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(values)));
    }

    private static void fail(String code) {
        System.out.print("{\"schema\":1,\"complete\":false,\"failure\":\"" + escape(code) + "\"}");
    }

    private static String escape(String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 16);
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '\\': escaped.append("\\\\"); break;
                case '"': escaped.append("\\\""); break;
                case '\b': escaped.append("\\b"); break;
                case '\f': escaped.append("\\f"); break;
                case '\n': escaped.append("\\n"); break;
                case '\r': escaped.append("\\r"); break;
                case '\t': escaped.append("\\t"); break;
                default:
                    if (character < 0x20) escaped.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) character));
                    else escaped.append(character);
            }
        }
        return escaped.toString();
    }

    private static final class BridgeInputs {
        private final java.util.List<Path> sources;
        private final Path outputDirectory;
        private final Path jdkHome;
        private final java.util.List<Path> classpath;
        private final String jvmTarget;

        private BridgeInputs(
            java.util.List<Path> sources,
            Path outputDirectory,
            Path jdkHome,
            java.util.List<Path> classpath,
            String jvmTarget
        ) {
            this.sources = sources;
            this.outputDirectory = outputDirectory;
            this.jdkHome = jdkHome;
            this.classpath = classpath;
            this.jvmTarget = jvmTarget;
        }
    }

    private static final class BoundedOutputStream extends OutputStream {
        private final long limit;
        private final ByteArrayOutputStream delegate = new ByteArrayOutputStream();

        private BoundedOutputStream(long limit) { this.limit = limit; }

        @Override public void write(int value) throws IOException {
            if ((long) delegate.size() + 1L > limit) throw new OutputLimitException();
            delegate.write(value);
        }

        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            if ((long) delegate.size() + length > limit) throw new OutputLimitException();
            delegate.write(bytes, offset, length);
        }

        private byte[] toByteArray() { return delegate.toByteArray(); }
    }

    private static final class OutputLimitException extends IOException {}
}
