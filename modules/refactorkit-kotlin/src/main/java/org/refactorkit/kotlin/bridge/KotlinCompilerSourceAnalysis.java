package org.refactorkit.kotlin.bridge;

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
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileManager;
import org.jetbrains.kotlin.config.ApiVersion;
import org.jetbrains.kotlin.config.CommonConfigurationKeys;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.config.JVMConfigurationKeys;
import org.jetbrains.kotlin.config.JvmTarget;
import org.jetbrains.kotlin.config.LanguageVersion;
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl;
import org.jetbrains.kotlin.diagnostics.impl.BaseDiagnosticsCollector;
import org.jetbrains.kotlin.diagnostics.impl.PendingDiagnosticsCollectorWithSuppress;
import org.jetbrains.kotlin.fir.pipeline.FirResult;
import org.jetbrains.kotlin.psi.KtFile;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/** Owns the PSI and FIR for one source evidence pass inside the isolated compiler process. */
final class KotlinCompilerSourceAnalysis implements AutoCloseable {
    private static final String MODULE = "refactorkit-usages";

    private final Disposable disposable;
    private final List<KtFile> sourceFiles;
    private final FirResult fir;

    private KotlinCompilerSourceAnalysis(Disposable disposable, List<KtFile> sourceFiles, FirResult fir) {
        this.disposable = disposable;
        this.sourceFiles = sourceFiles;
        this.fir = fir;
    }

    static KotlinCompilerSourceAnalysis successfulCompilation(
        List<Path> sources, Path jdkHome, List<Path> classpath, String jvmTarget, Path friendPath
    ) {
        try {
            return open(sources, Collections.emptyList(), jdkHome, classpath, jvmTarget, friendPath, reporter -> reporter);
        } catch (KotlinCompilerSymbolExtractor.SymbolExtractionException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new KotlinCompilerSymbolExtractor.SymbolExtractionException("kotlin.symbolCallableFirResolutionFailed");
        }
    }

    static KotlinCompilerSourceAnalysis open(
        List<Path> sources, List<Path> javaSources, Path jdkHome, List<Path> classpath, String jvmTarget,
        Path friendPath, Function<PendingDiagnosticsCollectorWithSuppress, BaseDiagnosticsCollector> diagnostics
    ) {
        CompilerConfiguration configuration = configuration(sources, javaSources, jdkHome, classpath, jvmTarget);
        Disposable disposable = Disposer.newDisposable("refactorkit-kotlin-source-analysis");
        try {
            KotlinCoreEnvironment environment = KotlinCoreEnvironment.createForProduction(
                disposable, configuration, EnvironmentConfigFiles.JVM_CONFIG_FILES
            );
            VfsBasedProjectEnvironment projectEnvironment = new VfsBasedProjectEnvironment(
                environment.getProject(),
                VirtualFileManager.getInstance().getFileSystem("file"),
                environment::createPackagePartProvider
            );
            FirKotlinToJvmBytecodeCompiler.FrontendContextForMultiChunkMode context =
                new FirKotlinToJvmBytecodeCompiler.FrontendContextForMultiChunkMode(
                    projectEnvironment, environment, configuration, environment.getProject()
                );
            FirKotlinToJvmBytecodeCompiler compiler = FirKotlinToJvmBytecodeCompiler.INSTANCE;
            List<KtFile> files = environment.getSourceFiles();
            FirResult fir = compiler.runFrontend(
                context, files, diagnostics.apply(compiler.createPendingReporter(MessageCollector.Companion.getNONE())),
                MODULE, friendPath == null ? Collections.emptyList() : Collections.singletonList(friendPath.toString())
            );
            return new KotlinCompilerSourceAnalysis(disposable, files, fir);
        } catch (RuntimeException | Error failure) {
            try {
                Disposer.dispose(disposable);
            } catch (RuntimeException | Error disposalFailure) {
                failure.addSuppressed(disposalFailure);
            }
            throw failure;
        }
    }

    private static CompilerConfiguration configuration(
        List<Path> sources, List<Path> javaSources, Path jdkHome, List<Path> classpath, String jvmTarget
    ) {
        CompilerConfiguration configuration = new CompilerConfiguration();
        configuration.put(CommonConfigurationKeys.MODULE_NAME, MODULE);
        configuration.put(CommonConfigurationKeys.USE_FIR, true);
        configuration.put(CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
            new LanguageVersionSettingsImpl(LanguageVersion.KOTLIN_2_0, ApiVersion.KOTLIN_2_0));
        configuration.put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.Companion.getNONE());
        configuration.put(JVMConfigurationKeys.JDK_HOME, jdkHome.toFile());
        JvmTarget target = JvmTarget.fromString(jvmTarget);
        if (target == null) {
            throw new KotlinCompilerSymbolExtractor.SymbolExtractionException("kotlin.usageJvmTargetInvalid");
        }
        configuration.put(JVMConfigurationKeys.JVM_TARGET, target);
        for (Path source : sources) {
            configuration.add(CLIConfigurationKeys.CONTENT_ROOTS, new KotlinSourceRoot(source.toString(), false, null));
        }
        List<File> classpathFiles = new ArrayList<File>();
        for (Path entry : classpath) classpathFiles.add(entry.toFile());
        JvmContentRootsKt.addJvmClasspathRoots(configuration, classpathFiles);
        for (Path source : javaSources) JvmContentRootsKt.addJavaSourceRoot(configuration, source.toFile());
        JvmContentRootsKt.configureJdkClasspathRoots(configuration);
        return configuration;
    }

    List<KtFile> sourceFiles() { return sourceFiles; }
    FirResult fir() { return fir; }

    @Override public void close() { Disposer.dispose(disposable); }
}
