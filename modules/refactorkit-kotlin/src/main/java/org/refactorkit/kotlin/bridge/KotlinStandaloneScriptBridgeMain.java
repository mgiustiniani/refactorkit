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
import org.jetbrains.kotlin.fir.pipeline.FirResult;
import org.jetbrains.kotlin.fir.pipeline.ModuleCompilerAnalyzedOutput;
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference;
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtNamedDeclaration;
import org.jetbrains.kotlin.psi.KtNamedFunction;
import org.jetbrains.kotlin.psi.KtParameter;
import org.jetbrains.kotlin.psi.KtProperty;
import org.jetbrains.kotlin.psi.KtPsiFactory;

/** One standalone script, with an explicitly constructed environment and a frontend-only entry point. */
public final class KotlinStandaloneScriptBridgeMain {
    private static final int MAX_DIAGNOSTICS = 500;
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
        if (args.length != 8 || !args[0].matches("[0-9a-f]{64}") || !"--".equals(args[2])) {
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
        if (!definition && !"diagnostics".equals(args[7])) throw new IllegalArgumentException("Invalid script query kind");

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
            if (definition && result != null && !reporter.getHasErrors()) {
                Set<String> bindings = new LinkedHashSet<>();
                FirVisitorVoid visitor = new FirVisitorVoid() {
                    @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
                    @Override public Object visitElement(FirElement element, Object ignored) {
                        visitElement(element);
                        return null;
                    }
                    @Override public void visitResolvedNamedReference(FirResolvedNamedReference reference) {
                        addBinding(reference, bindings);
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

    private static void addBinding(FirResolvedNamedReference reference, Set<String> bindings) {
        if (bindings.size() > MAX_BINDINGS ||
            !(reference.getSource() instanceof KtPsiSourceElement) ||
            !(reference.getResolvedSymbol().getSource() instanceof KtPsiSourceElement)) return;
        PsiElement target = ((KtPsiSourceElement) reference.getResolvedSymbol().getSource()).getPsi();
        if (!(target instanceof KtNamedFunction || target instanceof KtProperty || target instanceof KtParameter)) return;
        PsiElement use = ((KtPsiSourceElement) reference.getSource()).getPsi();
        PsiElement name = ((KtNamedDeclaration) target).getNameIdentifier();
        if (name == null || !use.getContainingFile().equals(target.getContainingFile()) ||
            !use.getText().equals(name.getText())) return;
        bindings.add("B\t" + offsets(use.getTextRange()) + "\t" + offsets(name.getTextRange()));
    }

    private static void diagnostic(StringBuilder response, String code, String severity, TextRange range, String message) {
        String limited = message.substring(0, Math.min(message.length(), MAX_MESSAGE));
        response.append("D\t").append(code).append('\t').append(severity).append('\t')
            .append(range == null ? "-1\t-1" : offsets(range)).append('\t')
            .append(Base64.getEncoder().encodeToString(limited.getBytes(StandardCharsets.UTF_8))).append('\n');
    }

    private static String offsets(TextRange range) {
        return range.getStartOffset() + "\t" + range.getEndOffset();
    }
}
