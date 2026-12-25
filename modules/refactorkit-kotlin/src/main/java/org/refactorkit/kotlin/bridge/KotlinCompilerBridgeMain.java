package org.refactorkit.kotlin.bridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity;
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation;
import org.jetbrains.kotlin.cli.common.messages.MessageRenderer;
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler;

/** Minimal isolated entry point for the explicitly supplied Kotlin compiler. */
public final class KotlinCompilerBridgeMain {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern MODULE_NAME = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
    private static final long MAX_XML_BYTES = 6L * 1024L * 1024L;
    private static final String FRIEND_PATH = "-Xfriend-paths=";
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
            String exitName;
            try (PrintStream output = new PrintStream(bounded, false, "UTF-8")) {
                exitName = CompilerInvocation.run(output, compilerArguments);
            }
            byte[] diagnosticXml = bounded.toByteArray();
            String xmlBase64 = Base64.getEncoder().encodeToString(diagnosticXml);
            String symbolPayload = "\"symbolsComplete\":false,\"symbolFailure\":\"kotlin.symbolCompilationFailed\"";
            if ("OK".equals(exitName)) {
                try (KotlinCompilerSourceAnalysis analysis = KotlinCompilerSourceAnalysis.successfulCompilation(
                    inputs.sources, inputs.jdkHome, inputs.classpath, inputs.jvmTarget, inputs.friendPath
                )) {
                    java.util.Map<String, KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature> signatures =
                        KotlinCompilerCallableSignatureExtractor.extract(analysis.fir());
                    java.util.List<KotlinCompilerSymbolExtractor.ExtractedSymbol> symbols =
                        KotlinCompilerSymbolExtractor.extract(analysis.sourceFiles(), inputs.outputDirectory, signatures);
                    symbolPayload = renderSymbols(
                        symbols,
                        KotlinCompilerSymbolExtractor.verifiedJvmStaticBridgeOwners(symbols, inputs.outputDirectory),
                        Boolean.getBoolean("refactorkit.kotlin.captureDeclarationsOnly") ? null :
                            KotlinCompilerUsageExtractor.extract(
                                analysis, inputs.sources, inputs.jdkHome, inputs.classpath, inputs.friendPath, symbols
                            )
                    );
                } catch (KotlinCompilerSymbolExtractor.SymbolExtractionException failure) {
                    symbolPayload = "\"symbolsComplete\":false,\"symbolFailure\":\"" + escape(failure.getMessage()) + "\"";
                } catch (Throwable failure) {
                    symbolPayload = "\"symbolsComplete\":false,\"symbolFailure\":\"kotlin.symbolExtractionFailed\"";
                }
            }
            if ("COMPILATION_ERROR".equals(exitName) &&
                "signatureHelp".equals(System.getProperty("refactorkit.kotlin.savedNavigation"))) {
                String diagnostics = new String(diagnosticXml, java.nio.charset.StandardCharsets.UTF_8);
                boolean javaAmbiguity = diagnostics.contains("[OVERLOAD_RESOLUTION_AMBIGUITY]");
                try {
                    boolean incompleteKotlin = diagnostics.contains(KotlinCompilerUsageExtractor.ARGUMENT_LABEL_PROBE);
                    if (!incompleteKotlin && (javaAmbiguity || diagnostics.contains("[NONE_APPLICABLE]"))) {
                        for (Path input : inputs.sources) {
                            String content = new String(Files.readAllBytes(input), java.nio.charset.StandardCharsets.UTF_8);
                            if (!content.contains(KotlinCompilerUsageExtractor.ARGUMENT_LABEL_PROBE)) continue;
                            incompleteKotlin = true;
                            break;
                        }
                    }
                    if (javaAmbiguity || incompleteKotlin) {
                        KotlinCompilerUsageExtractor.FailedCallEvidence calls = KotlinCompilerUsageExtractor.failedCallEvidence(
                            inputs.sources, inputs.javaSources, inputs.jdkHome, inputs.classpath, inputs.jvmTarget,
                            inputs.friendPath, javaAmbiguity, incompleteKotlin);
                        StringBuilder evidence = new StringBuilder();
                        renderAmbiguousJavaCalls(evidence, calls.javaCalls);
                        renderIncompleteKotlinCalls(evidence, calls.kotlinCalls);
                        symbolPayload += evidence;
                    }
                } catch (Exception ignored) {
                    // The existing diagnostic and compiler failure remain authoritative.
                }
            }
            byte[] response = ("{\"schema\":1,\"complete\":true,\"snapshotHash\":\"" + args[0] +
                "\",\"exitCode\":\"" + escape(exitName) + "\",\"xmlBase64\":\"" + xmlBase64 + "\"," +
                symbolPayload + "}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            System.out.write(response, 0, response.length);
        } catch (IllegalArgumentException failure) {
            fail("kotlin.bridgeArgumentsInvalid");
        } catch (OutputLimitException failure) {
            fail("kotlin.compilerOutputLimit");
        } catch (Throwable failure) {
            fail("kotlin.compilerBridgeFailed");
        }
    }

    private static final class CompilerInvocation {
        private static String run(PrintStream output, String[] arguments) {
            return new K2JVMCompiler().exec(output, XML_WITH_RANGES, arguments).name();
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
    }

    private static BridgeInputs validateCompilerArguments(Path overlay, String[] arguments) throws IOException {
        if (arguments.length == 0 || arguments.length > 4096) throw new IllegalArgumentException();
        Set<String> seen = new HashSet<>();
        java.util.List<Path> sources = new java.util.ArrayList<Path>();
        Path outputDirectory = null;
        java.util.List<Path> javaSources = new java.util.ArrayList<>();
        Path jdkHome = null;
        java.util.List<Path> classpath = Collections.emptyList();
        Path friendPath = null;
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
            } else if (value.startsWith(FRIEND_PATH)) {
                if (!seen.add(FRIEND_PATH)) throw new IllegalArgumentException();
                String path = value.substring(FRIEND_PATH.length());
                java.util.List<Path> validated = validateClasspath(path);
                if (validated.size() != 1 || !Paths.get(path).equals(validated.get(0))) throw new IllegalArgumentException();
                friendPath = validated.get(0);
            } else if (FLAG_OPTIONS.contains(value)) {
                if (!seen.add(value)) throw new IllegalArgumentException();
            } else if (value.startsWith("-")) {
                throw new IllegalArgumentException();
            } else {
                Path source = requireInsideOverlay(overlay, Paths.get(value), true);
                String fileName = source.getFileName().toString();
                if (fileName.endsWith(".kt")) {
                    sources.add(source);
                } else if (!fileName.endsWith(".java") || javaSources.size() >= MAX_JAVA_SOURCE_FILES ||
                    !seen.add("java-source:" + source)) {
                    throw new IllegalArgumentException();
                } else {
                    javaSources.add(source);
                }
            }
        }
        if (!javaSources.isEmpty() && !seen.contains(NAMED_DIAGNOSTICS)) throw new IllegalArgumentException();
        if (sources.isEmpty() || outputDirectory == null || !seen.contains("-d") || !seen.contains("-jdk-home") ||
            !seen.contains("-jvm-target") || !seen.contains("-language-version") ||
            !seen.contains("-api-version") || !seen.contains("-no-stdlib") || !seen.contains("-no-reflect")) {
            throw new IllegalArgumentException();
        }
        if (jdkHome == null || jvmTarget == null || !"2.0".equals(languageVersion) || !"2.0".equals(apiVersion)) {
            throw new IllegalArgumentException();
        }
        if (friendPath != null && !classpath.contains(friendPath)) throw new IllegalArgumentException();
        return new BridgeInputs(
            Collections.unmodifiableList(sources), Collections.unmodifiableList(javaSources), outputDirectory, jdkHome,
            Collections.unmodifiableList(classpath), jvmTarget, friendPath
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
                .append(",\"mutableDelegatedProperty\":").append(symbol.isMutableDelegatedProperty())
                .append(",\"plainPropertyKind\":\"").append(symbol.plainPropertyKind().name()).append('"')
                .append(",\"jvmNameEffect\":").append(symbol.hasJvmNameEffect())
                .append(",\"externalHierarchyBoundary\":").append(symbol.hasExternalHierarchyBoundary())
                .append(",\"startOffset\":").append(symbol.startOffset())
                .append(",\"endOffset\":").append(symbol.endOffset());
            if (symbol.isMangledInternalMember()) json.append(",\"mangledInternalMember\":true");
            if (symbol.hasStandardLazyDelegate()) json.append(",\"standardLazyDelegate\":true");
            if (symbol.getIntegerExpressionParameterReads() >= 0) {
                json.append(",\"integerExpressionParameterReads\":").append(symbol.getIntegerExpressionParameterReads());
            }
            if (symbol.parameterSyntax() != null) {
                json.append(",\"parameterSyntax\":").append(java.util.Arrays.toString(symbol.parameterSyntax()));
            }
            if (symbol.inferredIntegerReturnType() != null) {
                json.append(",\"inferredIntegerReturnType\":\"").append(symbol.inferredIntegerReturnType()).append('"');
            }
            if (symbol.blockReturnValues() != null) {
                json.append(",\"blockReturnValues\":[");
                for (int site = 0; site < symbol.blockReturnValues().size(); site++) {
                    if (site > 0) json.append(',');
                    json.append(java.util.Arrays.toString(symbol.blockReturnValues().get(site)));
                }
                json.append(']');
            }
            if (symbol.safeDeleteEndOffset() >= 0) {
                json.append(",\"safeDeleteEndOffset\":").append(symbol.safeDeleteEndOffset());
            }
            if (symbol.safeDeleteExtensionHeaderOffset() >= 0) {
                json.append(",\"safeDeleteExtensionHeaderOffset\":").append(symbol.safeDeleteExtensionHeaderOffset());
            }
            if (symbol.safeDeleteKDocOffsets() != null) {
                json.append(",\"safeDeleteKDocOffsets\":").append(java.util.Arrays.toString(symbol.safeDeleteKDocOffsets()));
            }
            if (symbol.isSafeDeleteMemberProperty()) json.append(",\"safeDeleteMemberProperty\":true");
            if (symbol.hasSafeDeleteConstantInitializer()) json.append(",\"safeDeleteConstantInitializer\":true");
            if (symbol.isTopLevelConstant()) json.append(",\"topLevelConstant\":true");
            String bridgeOwner = jvmStaticBridgeOwners.get(symbol.identity());
            if (bridgeOwner != null) json.append(",\"jvmStaticBridgeOwner\":\"").append(escape(bridgeOwner)).append('"');
            json.append('}');
        }
        json.append(']');
        if (proof == null) return json.append(",\"usagesComplete\":false").toString();
        json.append(",\"usagesComplete\":true,\"usages\":");
        renderUsages(json, proof.usages);
        renderSourceRanges(json, "ordinaryComments", proof.ordinaryComments);
        renderSourceRanges(json, "importDirectives", proof.importDirectives);
        if (proof.callableReferences != null) {
            json.append(",\"callableReferences\":");
            renderUsages(json, proof.callableReferences);
        }
        if (proof.inferredTypeHints != null) {
            json.append(",\"inferredTypeHints\":[");
            for (int index = 0; index < proof.inferredTypeHints.size(); index++) {
                if (index > 0) json.append(',');
                KotlinCompilerUsageExtractor.InferredTypeHint hint = proof.inferredTypeHints.get(index);
                json.append("{\"start\":").append(hint.start).append(",\"end\":").append(hint.end)
                    .append(",\"name\":\"").append(escape(hint.name))
                    .append("\",\"type\":\"").append(escape(hint.type)).append("\"}");
            }
            json.append(']');
        }
        if (proof.signatureCalls != null) {
            json.append(",\"signatureCalls\":[");
            for (int index = 0; index < proof.signatureCalls.size(); index++) {
                if (index > 0) json.append(',');
                KotlinCompilerUsageExtractor.SignatureCall call = proof.signatureCalls.get(index);
                json.append("{\"path\":\"").append(escape(call.path))
                    .append("\",\"identity\":\"").append(escape(call.identity))
                    .append("\",\"label\":\"").append(escape(call.label))
                    .append("\",\"start\":").append(call.start).append(",\"end\":").append(call.end)
                    .append(",\"parenthesizedEnd\":").append(call.parenthesizedEnd)
                    .append(",\"lambdaStart\":").append(call.lambdaStart)
                    .append(",\"variadicParameter\":").append(call.variadicParameter)
                    .append(",\"arguments\":");
                renderOffsets(json, call.arguments);
                if (!call.parameterHints.isEmpty()) {
                    json.append(",\"parameterHints\":");
                    renderOffsets(json, call.parameterHints);
                }
                if (!call.javaBinaryParameterNames.isEmpty()) {
                    json.append(",\"javaBinaryParameterNames\":[");
                    for (int parameter = 0; parameter < call.javaBinaryParameterNames.size(); parameter++) {
                        if (parameter > 0) json.append(',');
                        json.append('"').append(escape(call.javaBinaryParameterNames.get(parameter))).append('"');
                    }
                    json.append(']');
                }
                if (call.trailingPositionalSlot != null) {
                    json.append(",\"trailingPositionalSlot\":");
                    json.append('[').append(call.trailingPositionalSlot[0]).append(',')
                        .append(call.trailingPositionalSlot[1]).append(']');
                }
                json.append(",\"parameters\":");
                renderOffsets(json, call.parameters);
                if (call.origin == KotlinCompilerUsageExtractor.SignatureOrigin.KOTLIN_SOURCE) {
                    json.append(",\"kotlinSourceCallee\":").append(java.util.Arrays.toString(call.calleeRange));
                }
                if (call.origin == KotlinCompilerUsageExtractor.SignatureOrigin.KOTLIN_BINARY) {
                    json.append(",\"kotlinBinaryCallee\":").append(java.util.Arrays.toString(call.calleeRange));
                    if (call.kotlinBinaryContinuation >= 0) {
                        json.append(",\"kotlinBinaryContinuation\":").append(call.kotlinBinaryContinuation);
                    }
                }
                if (call.origin == KotlinCompilerUsageExtractor.SignatureOrigin.JAVA) {
                    json.append(",\"javaCallee\":").append(java.util.Arrays.toString(call.calleeRange));
                    if (!call.javaContinuation.neutralOrdinals.isEmpty()) {
                        json.append(",\"javaContinuationOrdinals\":").append(call.javaContinuation.neutralOrdinals);
                    }
                    if (!call.javaContinuation.probes.isEmpty()) {
                        json.append(",\"javaContinuationProbes\":");
                        renderJavaContinuationProbes(json, call.javaContinuation.probes);
                    }
                }
                json.append('}');
            }
            json.append(']');
        }
        if (proof.declarationSignatures != null) {
            json.append(",\"declarationSignatures\":{");
            boolean first = true;
            for (java.util.Map.Entry<String, String> signature : proof.declarationSignatures.entrySet()) {
                if (!first) json.append(',');
                first = false;
                json.append('"').append(escape(signature.getKey())).append("\":\"")
                    .append(escape(signature.getValue())).append('"');
            }
            json.append('}');
        }
        if (proof.valueHover != null) {
            KotlinCompilerUsageExtractor.ValueHover hover = proof.valueHover;
            json.append(",\"valueHover\":{\"start\":").append(hover.start)
                .append(",\"end\":").append(hover.end)
                .append(",\"name\":\"").append(escape(hover.name))
                .append("\",\"prefix\":\"").append(hover.prefix)
                .append("\",\"type\":\"").append(escape(hover.type))
                .append("\",\"kind\":\"").append(hover.kind).append("\"}");
        }
        if (proof.typeDefinitionTarget != null) {
            json.append(",\"typeDefinitionTarget\":\"").append(escape(proof.typeDefinitionTarget)).append('"');
        }
        if (proof.typeAliasDefinition != null) {
            KotlinCompilerUsageExtractor.TypeAliasDefinition alias = proof.typeAliasDefinition;
            json.append(",\"typeAliasDefinition\":{\"path\":\"").append(escape(alias.path))
                .append("\",\"name\":\"").append(escape(alias.name)).append("\",\"start\":").append(alias.start)
                .append(",\"end\":").append(alias.end).append(",\"useName\":\"").append(escape(alias.useName))
                .append("\",\"useStart\":").append(alias.useStart).append(",\"useEnd\":").append(alias.useEnd)
                .append(",\"filePrivate\":").append(alias.filePrivate).append('}');
        }
        if (proof.typeAliasReferences != null) {
            json.append(",\"typeAliasReferences\":");
            renderTypeAliasLocations(json, proof.typeAliasReferences);
        }
        if (proof.typeAliasBindings != null) {
            json.append(",\"typeAliasBindings\":[");
            for (int index = 0; index < proof.typeAliasBindings.size(); index++) {
                if (index > 0) json.append(',');
                KotlinCompilerUsageExtractor.TypeAliasBinding binding = proof.typeAliasBindings.get(index);
                KotlinCompilerUsageExtractor.TypeAliasDefinition alias = binding.declaration;
                json.append("{\"path\":\"").append(escape(alias.path))
                    .append("\",\"name\":\"").append(escape(alias.name)).append("\",\"start\":").append(alias.start)
                    .append(",\"end\":").append(alias.end).append(",\"deleteStart\":").append(alias.deleteStart)
                    .append(",\"deleteEnd\":").append(alias.deleteEnd).append(",\"references\":");
                renderTypeAliasLocations(json, binding.references);
                json.append('}');
            }
            json.append(']');
        }
        renderCompletionCandidates(json, "receiverCandidates", proof.receiverCandidates);
        renderCompletionCandidates(json, "lexicalFunctions", proof.lexicalFunctions);
        if (proof.lexicalCall != null) {
            KotlinCompilerUsageExtractor.LexicalCall call = proof.lexicalCall;
            json.append(",\"lexicalCall\":{\"start\":").append(call.start).append(",\"end\":").append(call.end)
                .append(",\"name\":\"").append(escape(call.name)).append("\",\"label\":\"")
                .append(escape(call.label)).append("\"}");
        }
        if (proof.lexicalCandidates != null) {
            json.append(",\"lexicalCandidates\":[");
            for (int index = 0; index < proof.lexicalCandidates.size(); index++) {
                if (index > 0) json.append(',');
                json.append('"').append(escape(proof.lexicalCandidates.get(index))).append('"');
            }
            json.append(']');
        }
        return json.toString();
    }

    private static void renderTypeAliasLocations(StringBuilder json, List<KotlinCompilerUsageExtractor.TypeAliasReference> rows) {
        json.append('[');
        for (int index = 0; index < rows.size(); index++) {
            if (index > 0) json.append(',');
            KotlinCompilerUsageExtractor.TypeAliasReference reference = rows.get(index);
            json.append("{\"path\":\"").append(escape(reference.path))
                .append("\",\"name\":\"").append(escape(reference.name)).append("\",\"start\":")
                .append(reference.start).append(",\"end\":").append(reference.end).append('}');
        }
        json.append(']');
    }

    private static void renderCompletionCandidates(
        StringBuilder json, String key, java.util.List<KotlinCompilerUsageExtractor.ReceiverCandidate> candidates
    ) {
        if (candidates == null) return;
        json.append(",\"").append(key).append("\":[");
        for (int index = 0; index < candidates.size(); index++) {
            if (index > 0) json.append(',');
            KotlinCompilerUsageExtractor.ReceiverCandidate candidate = candidates.get(index);
            json.append("{\"name\":\"").append(escape(candidate.name)).append("\",\"property\":")
                .append(candidate.property).append(",\"argumentTypes\":[");
            for (int parameter = 0; parameter < candidate.argumentTypes.size(); parameter++) {
                if (parameter > 0) json.append(',');
                json.append('"').append(escape(candidate.argumentTypes.get(parameter))).append('"');
            }
            json.append("]}");
        }
        json.append(']');
    }

    private static void renderIncompleteKotlinCalls(
        StringBuilder json, java.util.List<KotlinCompilerUsageExtractor.IncompleteKotlinCall> calls
    ) {
        if (calls.isEmpty()) return;
        json.append(",\"incompleteKotlinCalls\":[");
        for (int index = 0; index < calls.size(); index++) {
            if (index > 0) json.append(',');
            KotlinCompilerUsageExtractor.IncompleteKotlinCall call = calls.get(index);
            json.append("{\"path\":\"").append(escape(call.path)).append("\",\"start\":").append(call.start)
                .append(",\"candidates\":[");
            for (int candidateIndex = 0; candidateIndex < call.candidates.size(); candidateIndex++) {
                if (candidateIndex > 0) json.append(',');
                KotlinCompilerUsageExtractor.IncompleteKotlinCandidate candidate = call.candidates.get(candidateIndex);
                json.append("{\"identity\":\"").append(escape(candidate.identity)).append("\",\"parameters\":[");
                for (int ordinal = 0; ordinal < candidate.parameters.size(); ordinal++) {
                    if (ordinal > 0) json.append(',');
                    json.append('"').append(escape(candidate.parameters.get(ordinal))).append('"');
                }
                json.append("],\"occupied\":").append(candidate.occupied).append(",\"required\":").append(candidate.required)
                    .append(",\"variadic\":").append(candidate.variadic).append('}');
            }
            json.append("]}");
        }
        json.append(']');
    }

    private static void renderAmbiguousJavaCalls(
        StringBuilder json, java.util.List<KotlinCompilerUsageExtractor.AmbiguousJavaCall> calls
    ) {
        if (calls.isEmpty()) return;
        json.append(",\"ambiguousJavaCalls\":[");
        for (int index = 0; index < calls.size(); index++) {
            if (index > 0) json.append(',');
            KotlinCompilerUsageExtractor.AmbiguousJavaCall call = calls.get(index);
            json.append("{\"path\":\"").append(escape(call.path))
                .append("\",\"argumentStart\":").append(call.argumentStart)
                .append(",\"argumentEnd\":").append(call.argumentEnd)
                .append(",\"probes\":");
            renderJavaContinuationProbes(json, call.probes);
            json.append('}');
        }
        json.append(']');
    }

    private static void renderJavaContinuationProbes(
        StringBuilder json, java.util.List<KotlinCompilerUsageExtractor.JavaContinuationProbe> probes
    ) {
        json.append('[');
        for (int index = 0; index < probes.size(); index++) {
            if (index > 0) json.append(',');
            KotlinCompilerUsageExtractor.JavaContinuationProbe probe = probes.get(index);
            json.append("{\"ordinal\":").append(probe.ordinal)
                .append(",\"type\":\"").append(escape(probe.type))
                .append("\",\"identity\":\"").append(escape(probe.identity)).append("\"}");
        }
        json.append(']');
    }

    private static void renderOffsets(StringBuilder json, java.util.List<int[]> rows) {
        json.append('[');
        for (int index = 0; index < rows.size(); index++) {
            if (index > 0) json.append(',');
            json.append(java.util.Arrays.toString(rows.get(index)));
        }
        json.append(']');
    }

    private static void renderSourceRanges(StringBuilder json, String key, java.util.Map<String, java.util.List<int[]>> ranges) {
        if (ranges == null) return;
        json.append(",\"").append(key).append("\":{");
        boolean separated = false;
        for (java.util.Map.Entry<String, java.util.List<int[]>> file : ranges.entrySet()) {
            if (separated) json.append(',');
            json.append('"').append(escape(file.getKey())).append("\":[");
            for (int index = 0; index < file.getValue().size(); index++) {
                if (index > 0) json.append(',');
                json.append(java.util.Arrays.toString(file.getValue().get(index)));
            }
            json.append(']');
            separated = true;
        }
        json.append('}');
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
                .append(",\"propertyAccess\":\"").append(usage.propertyAccess().name()).append('"');
            if (usage.objectMemberAlias()) json.append(",\"objectMemberAlias\":true");
            if (usage.kotlinImportName() != null) {
                json.append(",\"kotlinImportName\":\"").append(escape(usage.kotlinImportName()))
                    .append("\",\"kotlinImportHasReceiver\":").append(usage.kotlinImportHasReceiver());
            }
            if (usage.directExternalCall() != null) {
                int[] call = usage.directExternalCall();
                json.append(",\"directExternalCall\":[").append(call[0]).append(',')
                    .append(call[1]).append(',').append(call[2]).append(']');
            }
            renderIntegerCall(json, "integerInlineCall", usage.integerInlineCall());
            renderIntegerCall(json, "parameterReorderCall", usage.parameterReorderCall());
            if (usage.constructorPropertyOperand() != null) {
                json.append(",\"constructorPropertyOperand\":").append(java.util.Arrays.toString(usage.constructorPropertyOperand()));
            }
            if (usage.constructorPropertyUpdate() != null) {
                json.append(",\"constructorPropertyUpdate\":").append(java.util.Arrays.toString(usage.constructorPropertyUpdate()));
            }
            json.append('}');
        }
        json.append(']');
    }

    private static void renderIntegerCall(StringBuilder json, String key, int[][] call) {
        if (call == null) return;
        json.append(",\"").append(key).append("\":[");
        int[] bounds = call[0];
        if (bounds.length == 1) json.append(bounds[0]);
        else json.append(java.util.Arrays.toString(bounds));
        for (int argument = 1; argument < call.length; argument++) {
            int[] proof = call[argument];
            json.append(",[").append(proof[0]);
            for (int field = 1; field < proof.length; field++) json.append(',').append(proof[field]);
            json.append(']');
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
        private final java.util.List<Path> javaSources;
        private final Path outputDirectory;
        private final Path jdkHome;
        private final java.util.List<Path> classpath;
        private final String jvmTarget;
        private final Path friendPath;

        private BridgeInputs(
            java.util.List<Path> sources,
            java.util.List<Path> javaSources,
            Path outputDirectory,
            Path jdkHome,
            java.util.List<Path> classpath,
            String jvmTarget,
            Path friendPath
        ) {
            this.sources = sources;
            this.javaSources = javaSources;
            this.outputDirectory = outputDirectory;
            this.jdkHome = jdkHome;
            this.classpath = classpath;
            this.jvmTarget = jvmTarget;
            this.friendPath = friendPath;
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
