package org.refactorkit.kotlin.bridge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import org.jetbrains.kotlin.KtPsiSourceElement;
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys;
import org.jetbrains.kotlin.cli.common.config.KotlinSourceRoot;
import org.jetbrains.kotlin.cli.common.messages.MessageCollector;
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles;
import org.jetbrains.kotlin.cli.jvm.compiler.FirKotlinToJvmBytecodeCompiler;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import org.jetbrains.kotlin.cli.jvm.compiler.VfsBasedProjectEnvironment;
import org.jetbrains.kotlin.cli.jvm.config.JvmContentRootsKt;
import org.jetbrains.kotlin.com.intellij.openapi.Disposable;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange;
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileManager;
import org.jetbrains.kotlin.com.intellij.psi.PsiElement;
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement;
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.kotlin.config.ApiVersion;
import org.jetbrains.kotlin.config.CommonConfigurationKeys;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.config.JVMConfigurationKeys;
import org.jetbrains.kotlin.config.JvmTarget;
import org.jetbrains.kotlin.config.LanguageVersion;
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl;
import org.jetbrains.kotlin.diagnostics.KtDiagnostic;
import org.jetbrains.kotlin.diagnostics.impl.PendingDiagnosticsCollectorWithSuppress;
import org.jetbrains.kotlin.diagnostics.rendering.RootDiagnosticRendererFactory;
import org.jetbrains.kotlin.fir.FirElement;
import org.jetbrains.kotlin.fir.declarations.FirFile;
import org.jetbrains.kotlin.fir.declarations.FirFunction;
import org.jetbrains.kotlin.fir.declarations.FirSimpleFunction;
import org.jetbrains.kotlin.fir.declarations.FirValueParameter;
import org.jetbrains.kotlin.fir.pipeline.FirResult;
import org.jetbrains.kotlin.fir.pipeline.ModuleCompilerAnalyzedOutput;
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference;
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol;
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtClassOrObject;
import org.jetbrains.kotlin.psi.KtDeclaration;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtLambdaExpression;
import org.jetbrains.kotlin.psi.KtNamedDeclaration;
import org.jetbrains.kotlin.psi.KtNamedFunction;
import org.jetbrains.kotlin.psi.KtParameter;
import org.jetbrains.kotlin.psi.KtProperty;
import org.jetbrains.kotlin.psi.KtPropertyAccessor;
import org.jetbrains.kotlin.psi.KtQualifiedExpression;
import org.jetbrains.kotlin.psi.KtPsiFactory;

/** One standalone script, with an explicitly constructed environment and a frontend-only entry point. */
public final class KotlinStandaloneScriptBridgeMain {
    private static final int MAX_DIAGNOSTICS = 500;
    private static final int MAX_SYMBOLS = 500;
    private static final int MAX_BINDINGS = 2_000;
    private static final int MAX_MESSAGE = 4_096;
    private static final int MAX_SOURCE_BYTES = 256 * 1024;

    private KotlinStandaloneScriptBridgeMain() {}

    public static void main(String[] args) {
        try {
            System.out.print(inspect(args));
        } catch (IOException | RuntimeException failure) {
            System.out.print("REFUSED\tkotlin.scriptAnalysisUnavailable\n");
        }
    }

    private static String inspect(String[] args) throws IOException {
        if ((args.length != 8 && args.length != 9) || !args[0].matches("[0-9a-f]{64}") || !"--".equals(args[2])) {
            throw new IllegalArgumentException("Invalid script worker request");
        }
        Path root = Paths.get(args[1]).toRealPath();
        Path script = Paths.get(args[3]);
        if (!script.startsWith(root) || !script.equals(script.toRealPath()) ||
            !Files.isRegularFile(script, LinkOption.NOFOLLOW_LINKS) || Files.size(script) > MAX_SOURCE_BYTES) {
            throw new IllegalArgumentException("Invalid script worker input");
        }
        String name = script.getFileName().toString();
        if (!name.endsWith(".kts") || name.endsWith(".gradle.kts") || name.endsWith(".main.kts")) {
            throw new IllegalArgumentException("Invalid standalone script name");
        }
        boolean definition = "definition".equals(args[7]);
        boolean hover = "hover".equals(args[7]);
        boolean includeTypes = "outlineTypes".equals(args[7]);
        boolean outline = includeTypes || "outline".equals(args[7]);
        boolean hierarchy = "callHierarchy".equals(args[7]);
        boolean typeNavigation = "typeHierarchy".equals(args[7]) || "implementations".equals(args[7]);
        boolean callSearch = hierarchy || "references".equals(args[7]);
        boolean assist = "completion".equals(args[7]) || "signatureHelp".equals(args[7]);
        if ((assist ? args.length != 9 : args.length != 8) ||
            (!definition && !hover && !outline && !assist && !callSearch && !typeNavigation && !"diagnostics".equals(args[7]))) {
            throw new IllegalArgumentException("Invalid script query kind");
        }

        Disposable disposable = Disposer.newDisposable();
        try {
            CompilerConfiguration configuration = new CompilerConfiguration();
            configuration.put(CommonConfigurationKeys.MODULE_NAME, "refactorkit-script");
            configuration.put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.Companion.getNONE());
            configuration.put(CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
                new LanguageVersionSettingsImpl(LanguageVersion.KOTLIN_2_0, ApiVersion.KOTLIN_2_0));
            configuration.put(JVMConfigurationKeys.JDK_HOME, Paths.get(args[4]).toFile());
            configuration.put(JVMConfigurationKeys.JVM_TARGET, JvmTarget.JVM_21);
            JvmContentRootsKt.addJvmClasspathRoots(configuration, Arrays.asList(Paths.get(args[5]).toFile(), Paths.get(args[6]).toFile()));
            JvmContentRootsKt.configureJdkClasspathRoots(configuration);

            KotlinCoreEnvironment parser = KotlinCoreEnvironment.createForProduction(
                disposable, configuration.copy(), EnvironmentConfigFiles.JVM_CONFIG_FILES);
            KtFile parsed = new KtPsiFactory(parser.getProject(), false).createFile(
                name, new String(Files.readAllBytes(script), StandardCharsets.UTF_8).replace("\r\n", "\n"));
            if (!parsed.isScript()) throw new IllegalArgumentException("Expected a Kotlin script");
            if (parsed.getFileAnnotationList() != null) return "REFUSED\tkotlin.scriptDirectiveUnsupported\n";

            StringBuilder response = new StringBuilder("READY\t").append(args[0]).append('\n');
            Collection<PsiErrorElement> syntax = PsiTreeUtil.collectElementsOfType(parsed, PsiErrorElement.class);
            if (!syntax.isEmpty()) {
                if (assist) return "REFUSED\t" + ("completion".equals(args[7]) ?
                    "kotlin.scriptCompletionUnavailable" : "kotlin.scriptSignatureHelpUnavailable") + "\n";
                if (syntax.size() > MAX_DIAGNOSTICS) return "REFUSED\tkotlin.scriptEvidenceLimit\n";
                syntax.forEach(error -> diagnostic(response, "SYNTAX", "ERROR", error.getTextRange(), error.getErrorDescription()));
                return response.toString();
            }

            configuration.add(CLIConfigurationKeys.CONTENT_ROOTS, new KotlinSourceRoot(script.toString(), false, null));
            KotlinCoreEnvironment environment = KotlinCoreEnvironment.createForProduction(
                disposable, configuration, EnvironmentConfigFiles.JVM_CONFIG_FILES);
            if (environment.getSourceFiles().size() != 1 || !environment.getSourceFiles().get(0).isScript()) {
                throw new IllegalStateException("Expected one script source");
            }
            VfsBasedProjectEnvironment project = new VfsBasedProjectEnvironment(environment.getProject(),
                VirtualFileManager.getInstance().getFileSystem("file"), scope -> environment.createPackagePartProvider(scope));
            FirKotlinToJvmBytecodeCompiler.FrontendContextForMultiChunkMode context = new FirKotlinToJvmBytecodeCompiler.FrontendContextForMultiChunkMode(
                project, environment, configuration, environment.getProject());
            FirKotlinToJvmBytecodeCompiler frontend = FirKotlinToJvmBytecodeCompiler.INSTANCE;
            if (assist) {
                int cursor = Integer.parseInt(args[8]);
                return KotlinStandaloneScriptAssist.inspect(args[0], environment.getSourceFiles().get(0), args[7], cursor, input -> {
                    PendingDiagnosticsCollectorWithSuppress trialReporter =
                        frontend.createPendingReporter(MessageCollector.Companion.getNONE());
                    FirResult trial = frontend.runFrontend(context, Collections.singletonList(input), trialReporter,
                        "refactorkit-script", Collections.emptyList());
                    return trialReporter.getHasErrors() ? null : trial;
                });
            }
            PendingDiagnosticsCollectorWithSuppress reporter = frontend.createPendingReporter(MessageCollector.Companion.getNONE());
            FirResult result = frontend.runFrontend(context, environment.getSourceFiles(), reporter, "refactorkit-script",
                Collections.emptyList());
            if (result == null && !reporter.getHasErrors()) throw new IllegalStateException("Script frontend unavailable");
            if (reporter.getDiagnostics().stream().mapToLong(d -> d.getTextRanges().size()).sum() > MAX_DIAGNOSTICS) {
                return "REFUSED\tkotlin.scriptEvidenceLimit\n";
            }
            for (KtDiagnostic d : reporter.getDiagnostics()) {
                String message = RootDiagnosticRendererFactory.INSTANCE.invoke(d).render(d);
                if (d.getTextRanges().isEmpty()) diagnostic(response, d.getFactoryName(), d.getSeverity().name(), null, message);
                for (TextRange range : d.getTextRanges()) {
                    diagnostic(response, d.getFactoryName(), d.getSeverity().name(), range, message);
                }
            }
            if (typeNavigation && result != null && !reporter.getHasErrors()) {
                String evidence;
                try {
                    evidence = KotlinStandaloneScriptTypeEvidence.collect(result, environment.getSourceFiles().get(0));
                } catch (IllegalStateException unavailable) {
                    return "REFUSED\tkotlin.scriptTypeEvidenceUnavailable\n";
                }
                if (evidence == null) return "REFUSED\tkotlin.scriptEvidenceLimit\n";
                response.append(evidence);
            }
            if (outline && result != null && !reporter.getHasErrors()) {
                outline(response, environment.getSourceFiles().get(0), includeTypes);
            }
            if (definition && result != null && !reporter.getHasErrors()) {
                String typeDefinitions = KotlinStandaloneScriptTypeEvidence.definitions(result, environment.getSourceFiles().get(0));
                if (typeDefinitions == null) return "REFUSED\tkotlin.scriptEvidenceLimit\n";
                response.append(typeDefinitions);
            }
            if ((definition || hover || callSearch) && result != null && !reporter.getHasErrors()) {
                Set<String> bindings = new LinkedHashSet<>();
                FirVisitorVoid visitor = new FirVisitorVoid() {
                    @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
                    @Override public Object visitElement(FirElement element, Object ignored) {
                        visitElement(element);
                        return null;
                    }
                    @Override public void visitSimpleFunction(FirSimpleFunction declaration) {
                        if (callSearch && bindings.size() <= MAX_BINDINGS && declaration.getSource() instanceof KtPsiSourceElement) {
                            PsiElement target = ((KtPsiSourceElement) declaration.getSource()).getPsi();
                            PsiElement name = scriptFunctionName(target);
                            if (name != null) bindings.add("N\t" + offsets(name.getTextRange()));
                        }
                        declaration.acceptChildren(this);
                    }
                    @Override public void visitResolvedNamedReference(FirResolvedNamedReference reference) {
                        addBinding(reference, bindings, hover, callSearch, hierarchy);
                    }
                };
                for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
                    for (FirFile file : output.getFir()) file.accept(visitor);
                }
                if (bindings.size() > MAX_BINDINGS) return "REFUSED\tkotlin.scriptEvidenceLimit\n";
                bindings.forEach(binding -> response.append(binding).append('\n'));
            }
            return response.toString();
        } finally {
            Disposer.dispose(disposable);
        }
    }

    private static void outline(StringBuilder response, KtFile file, boolean includeTypes) {
        int count = 0;
        for (KtDeclaration declaration : file.getScript().getDeclarations()) {
            String kind;
            if (declaration instanceof KtNamedFunction) kind = "function";
            else if (declaration instanceof KtProperty) kind = "property";
            else if (includeTypes && declaration instanceof KtClass &&
                !((KtClass) declaration).isEnum() && !((KtClass) declaration).isAnnotation()) {
                kind = ((KtClass) declaration).isInterface() ? "interface" : "class";
            } else continue;
            PsiElement name = ((KtNamedDeclaration) declaration).getNameIdentifier();
            if (name == null) continue;
            if (count++ == MAX_SYMBOLS) {
                response.append("T\n");
                return;
            }
            response.append("S\t").append(kind).append('\t').append(offsets(name.getTextRange())).append('\n');
        }
    }

    private static void addBinding(FirResolvedNamedReference reference, Set<String> bindings, boolean hover, boolean callSearch, boolean hierarchy) {
        if (bindings.size() > MAX_BINDINGS ||
            !(reference.getSource() instanceof KtPsiSourceElement) ||
            !(reference.getResolvedSymbol().getSource() instanceof KtPsiSourceElement)) return;
        PsiElement target = ((KtPsiSourceElement) reference.getResolvedSymbol().getSource()).getPsi();
        if (!(target instanceof KtNamedFunction || target instanceof KtProperty || target instanceof KtParameter)) return;
        PsiElement use = ((KtPsiSourceElement) reference.getSource()).getPsi();
        PsiElement name = ((KtNamedDeclaration) target).getNameIdentifier();
        if (name == null || !use.getContainingFile().equals(target.getContainingFile()) ||
            !use.getText().equals(name.getText())) return;
        if (callSearch && (scriptFunctionName(target) == null || !isDirectCall(use))) return;
        if (hover) {
            String signature = signature(reference, (KtNamedDeclaration) target, name.getText());
            if (signature != null && signature.length() <= MAX_MESSAGE) {
                bindings.add("H\t" + offsets(use.getTextRange()) + "\t" + offsets(name.getTextRange()) + "\t" + encode(signature));
            }
        } else {
            PsiElement caller = hierarchy ? scriptCallerName(use) : null;
            bindings.add("B\t" + offsets(use.getTextRange()) + "\t" + offsets(name.getTextRange()) +
                (caller == null ? "" : "\t" + offsets(caller.getTextRange())));
        }
    }

    private static PsiElement scriptFunctionName(PsiElement target) {
        if (!(target instanceof KtNamedFunction) || !(target.getContainingFile() instanceof KtFile)) return null;
        KtFile file = (KtFile) target.getContainingFile();
        if (file.getScript() == null || !file.getScript().getDeclarations().contains(target)) return null;
        return ((KtNamedFunction) target).getNameIdentifier();
    }

    private static PsiElement scriptCallerName(PsiElement use) {
        for (PsiElement parent = use.getParent(); parent != null; parent = parent.getParent()) {
            if (parent instanceof KtLambdaExpression || parent instanceof KtClassOrObject ||
                parent instanceof KtPropertyAccessor) return null;
            if (parent instanceof KtNamedFunction) {
                PsiElement body = ((KtNamedFunction) parent).getBodyExpression();
                return body != null && PsiTreeUtil.isAncestor(body, use, false) ? scriptFunctionName(parent) : null;
            }
        }
        return null;
    }

    private static boolean isDirectCall(PsiElement use) {
        if (!(use.getParent() instanceof KtCallExpression)) return false;
        KtCallExpression call = (KtCallExpression) use.getParent();
        return call.getCalleeExpression() == use && !(call.getParent() instanceof KtQualifiedExpression &&
            ((KtQualifiedExpression) call.getParent()).getSelectorExpression() == call);
    }

    private static String signature(FirResolvedNamedReference reference, KtNamedDeclaration target, String name) {
        if (!(reference.getResolvedSymbol() instanceof FirCallableSymbol)) return null;
        FirCallableSymbol<?> callable = (FirCallableSymbol<?>) reference.getResolvedSymbol();
        StringBuilder result = new StringBuilder();
        if (target instanceof KtNamedFunction && callable.getFir() instanceof FirFunction) {
            KtNamedFunction function = (KtNamedFunction) target;
            if (function.getReceiverTypeReference() != null || !function.getTypeParameters().isEmpty()) return null;
            result.append("fun ").append(name).append('(');
            boolean first = true;
            for (FirValueParameter parameter : ((FirFunction) callable.getFir()).getValueParameters()) {
                if (parameter.isVararg()) return null;
                if (!first) result.append(", ");
                first = false;
                result.append(parameter.getName().asString()).append(": ").append(parameter.getSymbol().getResolvedReturnType());
            }
            result.append(')');
        } else if (target instanceof KtProperty) {
            KtProperty property = (KtProperty) target;
            if (property.getReceiverTypeReference() != null) return null;
            result.append(property.isVar() ? "var " : "val ").append(name);
        } else if (target instanceof KtParameter) {
            result.append(name);
        } else {
            return null;
        }
        return result.append(": ").append(callable.getResolvedReturnType()).toString().replace('/', '.');
    }

    private static void diagnostic(StringBuilder response, String code, String severity, TextRange range, String message) {
        String limited = message.substring(0, Math.min(message.length(), MAX_MESSAGE));
        response.append("D\t").append(code).append('\t').append(severity).append('\t')
            .append(range == null ? "-1\t-1" : offsets(range)).append('\t')
            .append(encode(limited)).append('\n');
    }

    private static String encode(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String offsets(TextRange range) {
        return range.getStartOffset() + "\t" + range.getEndOffset();
    }
}
