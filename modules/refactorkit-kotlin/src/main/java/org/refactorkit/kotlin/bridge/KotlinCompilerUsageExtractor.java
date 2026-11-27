package org.refactorkit.kotlin.bridge;

import kotlin.jvm.functions.Function1;
import org.jetbrains.kotlin.KtPsiSourceElement;
import org.jetbrains.kotlin.KtSourceElement;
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
import org.jetbrains.kotlin.com.intellij.psi.PsiElement;
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.kotlin.config.ApiVersion;
import org.jetbrains.kotlin.config.CommonConfigurationKeys;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.config.JVMConfigurationKeys;
import org.jetbrains.kotlin.config.JvmTarget;
import org.jetbrains.kotlin.config.LanguageVersion;
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl;
import org.jetbrains.kotlin.fir.FirElement;
import org.jetbrains.kotlin.fir.FirSession;
import org.jetbrains.kotlin.fir.declarations.FirFunction;
import org.jetbrains.kotlin.fir.declarations.FirProperty;
import org.jetbrains.kotlin.fir.declarations.FirReceiverParameter;
import org.jetbrains.kotlin.fir.declarations.FirRegularClass;
import org.jetbrains.kotlin.fir.declarations.FirResolvedImport;
import org.jetbrains.kotlin.fir.declarations.FirTypeParameter;
import org.jetbrains.kotlin.fir.expressions.FirDesugaredAssignmentValueReferenceExpression;
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall;
import org.jetbrains.kotlin.fir.expressions.FirFunctionCallOrigin;
import org.jetbrains.kotlin.fir.expressions.FirImplicitInvokeCall;
import org.jetbrains.kotlin.fir.expressions.FirIntegerLiteralOperatorCall;
import org.jetbrains.kotlin.fir.expressions.FirNamedArgumentExpression;
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier;
import org.jetbrains.kotlin.fir.expressions.FirQualifiedAccessExpression;
import org.jetbrains.kotlin.fir.expressions.FirVariableAssignment;
import org.jetbrains.kotlin.fir.expressions.impl.FirResolvedArgumentList;
import org.jetbrains.kotlin.fir.pipeline.FirResult;
import org.jetbrains.kotlin.fir.pipeline.ModuleCompilerAnalyzedOutput;
import org.jetbrains.kotlin.fir.scopes.jvm.SignatureUtilsKt;
import org.jetbrains.kotlin.fir.java.declarations.FirJavaField;
import org.jetbrains.kotlin.fir.references.FirResolvedCallableReference;
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference;
import org.jetbrains.kotlin.fir.references.FirReference;
import org.jetbrains.kotlin.fir.resolve.LookupTagUtilsKt;
import org.jetbrains.kotlin.fir.types.AbbreviatedTypeAttributeKt;
import org.jetbrains.kotlin.fir.types.ConeClassLikeType;
import org.jetbrains.kotlin.fir.types.ConeKotlinType;
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection;
import org.jetbrains.kotlin.fir.types.ConeTypeParameterType;
import org.jetbrains.kotlin.fir.types.ConeTypeProjection;
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef;
import org.jetbrains.kotlin.fir.types.FirTypeRef;
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirEnumEntrySymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirFieldSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirTypeAliasSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirTypeParameterSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol;
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid;
import org.jetbrains.kotlin.descriptors.Modality;
import org.jetbrains.kotlin.name.ClassId;
import org.jetbrains.kotlin.name.FqName;
import org.jetbrains.kotlin.name.Name;
import org.jetbrains.kotlin.load.java.JvmAbi;
import org.jetbrains.kotlin.lexer.KtTokens;
import org.jetbrains.kotlin.load.kotlin.JvmPackagePartSource;
import org.jetbrains.kotlin.resolve.jvm.JvmClassName;
import org.jetbrains.kotlin.serialization.deserialization.descriptors.DeserializedContainerSource;
import org.jetbrains.kotlin.psi.KtBinaryExpression;
import org.jetbrains.kotlin.psi.KtConstantExpression;
import org.jetbrains.kotlin.psi.KtExpression;
import org.jetbrains.kotlin.psi.KtParenthesizedExpression;
import org.jetbrains.kotlin.psi.KtBlockExpression;
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtClassOrObject;
import org.jetbrains.kotlin.psi.KtConstructor;
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression;
import org.jetbrains.kotlin.psi.KtEnumEntry;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtFunctionLiteral;
import org.jetbrains.kotlin.psi.KtImportDirective;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;
import org.jetbrains.kotlin.psi.KtNamedFunction;
import org.jetbrains.kotlin.psi.KtNullableType;
import org.jetbrains.kotlin.psi.KtObjectDeclaration;
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression;
import org.jetbrains.kotlin.psi.KtParameter;
import org.jetbrains.kotlin.psi.KtProperty;
import org.jetbrains.kotlin.psi.KtPropertyAccessor;
import org.jetbrains.kotlin.psi.KtQualifiedExpression;
import org.jetbrains.kotlin.psi.KtUnaryExpression;
import org.jetbrains.kotlin.psi.KtSimpleNameExpression;
import org.jetbrains.kotlin.psi.KtTypeReference;
import org.jetbrains.kotlin.psi.KtTypeParameter;
import org.jetbrains.kotlin.psi.KtUserType;
import org.jetbrains.kotlin.psi.KtValueArgument;
import org.jetbrains.org.objectweb.asm.ClassReader;
import org.jetbrains.org.objectweb.asm.ClassVisitor;
import org.jetbrains.org.objectweb.asm.FieldVisitor;
import org.jetbrains.org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/** K2 FIR extraction for compiler-resolved source function and type usages after successful compilation. */
final class KotlinCompilerUsageExtractor {
    private static final int MAX_USAGES = 2_000;
    private static final int MAX_SELECTION_CHARS = 512;
    private static final int MAX_TYPE_ARGUMENT_DEPTH = 64;
    private static final java.util.regex.Pattern LOCAL_NAME = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z_0-9]{0,127}");

    private KotlinCompilerUsageExtractor() {}

    static UsageProof extract(
        List<Path> sources,
        Path jdkHome,
        List<Path> classpath,
        String jvmTarget,
        List<KotlinCompilerSymbolExtractor.ExtractedSymbol> symbols
    ) {
        final Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> declarationTargets =
            new HashMap<String, KotlinCompilerSymbolExtractor.ExtractedSymbol>();
        final Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> typeTargets =
            new HashMap<String, KotlinCompilerSymbolExtractor.ExtractedSymbol>();
        for (KotlinCompilerSymbolExtractor.ExtractedSymbol symbol : symbols) {
            String key = declarationTargetKey(Paths.get(symbol.path()), symbol.startOffset(), symbol.kind());
            if (declarationTargets.put(key, symbol) != null) throw failure("kotlin.usageTargetCollision");
            if (!"FUNCTION".equals(symbol.kind()) && typeTargets.put(symbol.identity(), symbol) != null) {
                throw failure("kotlin.usageTargetCollision");
            }
        }
        Disposable disposable = Disposer.newDisposable("refactorkit-kotlin-usages");
        try {
            CompilerConfiguration configuration = new CompilerConfiguration();
            configuration.put(CommonConfigurationKeys.MODULE_NAME, "refactorkit-usages");
            configuration.put(CommonConfigurationKeys.USE_FIR, true);
            configuration.put(
                CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS,
                new LanguageVersionSettingsImpl(LanguageVersion.KOTLIN_2_0, ApiVersion.KOTLIN_2_0)
            );
            configuration.put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.Companion.getNONE());
            configuration.put(JVMConfigurationKeys.JDK_HOME, jdkHome.toFile());
            JvmTarget target = JvmTarget.fromString(jvmTarget);
            if (target == null) throw failure("kotlin.usageJvmTargetInvalid");
            configuration.put(JVMConfigurationKeys.JVM_TARGET, target);
            for (Path source : sources) {
                configuration.add(CLIConfigurationKeys.CONTENT_ROOTS, new KotlinSourceRoot(source.toString(), false, null));
            }
            List<java.io.File> classpathFiles = new ArrayList<java.io.File>();
            for (Path entry : classpath) classpathFiles.add(entry.toFile());
            JvmContentRootsKt.addJvmClasspathRoots(configuration, classpathFiles);
            JvmContentRootsKt.configureJdkClasspathRoots(configuration);

            KotlinCoreEnvironment environment = KotlinCoreEnvironment.createForProduction(
                disposable, configuration, EnvironmentConfigFiles.JVM_CONFIG_FILES
            );
            VfsBasedProjectEnvironment projectEnvironment = new VfsBasedProjectEnvironment(
                environment.getProject(),
                VirtualFileManager.getInstance().getFileSystem("file"),
                scope -> environment.createPackagePartProvider(scope)
            );
            FirKotlinToJvmBytecodeCompiler.FrontendContextForMultiChunkMode context =
                new FirKotlinToJvmBytecodeCompiler.FrontendContextForMultiChunkMode(
                    projectEnvironment, environment, configuration, environment.getProject()
                );
            FirResult result = FirKotlinToJvmBytecodeCompiler.INSTANCE.runFrontend(
                context,
                environment.getSourceFiles(),
                FirKotlinToJvmBytecodeCompiler.INSTANCE.createPendingReporter(MessageCollector.Companion.getNONE()),
                "refactorkit-usages",
                Collections.<String>emptyList()
            );
            if (result == null) throw failure("kotlin.usageFirResolutionFailed");
            if (Boolean.getBoolean("refactorkit.kotlin.captureLocalVariables")) {
                collectLocalTargets(environment.getSourceFiles(), sources, symbols, declarationTargets);
            }

            final List<ExtractedUsage> usages = new ArrayList<ExtractedUsage>();
            final CallableReferences callableReferences = new CallableReferences(environment.getSourceFiles());
            final Map<PsiElement, String> initializerArithmetic = Boolean.getBoolean("refactorkit.kotlin.captureInitializerExpressions")
                ? new HashMap<PsiElement, String>() : null;
            final Set<String> identities = new HashSet<String>();
            final String navigation = System.getProperty("refactorkit.kotlin.savedNavigation", "");
            final boolean captureHierarchy = "hierarchy".equals(navigation);
            final boolean captureImplementations = "implementations".equals(navigation);
            final boolean captureCalls = "calls".equals(navigation);
            final ExternalJavaFields externalFields = Boolean.getBoolean("refactorkit.kotlin.captureExternalJavaFields")
                ? new ExternalJavaFields(jdkHome, classpath) : null;
            final Map<FirTypeParameterSymbol, KotlinCompilerSymbolExtractor.ExtractedSymbol> typeParameters =
                new HashMap<FirTypeParameterSymbol, KotlinCompilerSymbolExtractor.ExtractedSymbol>();
            final Map<String, String> importAliases = new HashMap<String, String>();
            final boolean[] seenBoundedTypealias = { false };
            final FirSession usageSession = result.getOutputs().get(0).getSession();
            Map<PsiElement, Set<FirPropertySymbol>> readWriteProperties = new HashMap<PsiElement, Set<FirPropertySymbol>>();
            FirVisitorVoid declarationEvidenceVisitor = new FirVisitorVoid() {
                @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
                @Override public Object visitElement(FirElement element, Object ignored) {
                    visitElement(element);
                    return null;
                }
                @Override public void visitTypeParameter(FirTypeParameter parameter) {
                    collectTypeParameter(parameter, declarationTargets, typeParameters);
                    parameter.acceptChildren(this);
                }
                @Override public void visitVariableAssignment(FirVariableAssignment assignment) {
                    collectReadWriteProperty(assignment, readWriteProperties);
                    assignment.acceptChildren(this);
                }
                @Override public void visitResolvedImport(FirResolvedImport resolvedImport) {
                    collectImportAlias(resolvedImport, typeTargets, importAliases);
                    resolvedImport.acceptChildren(this);
                }
            };
            for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
                for (org.jetbrains.kotlin.fir.declarations.FirFile file : output.getFir()) file.accept(declarationEvidenceVisitor);
            }
            Set<FirReference> assignmentTargets = new HashSet<FirReference>();
            FirVisitorVoid visitor = new FirVisitorVoid() {
                @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
                @Override public Object visitElement(FirElement element, Object ignored) {
                    visitElement(element);
                    return null;
                }
                @Override public void visitRegularClass(FirRegularClass declaration) {
                    if (captureHierarchy || captureImplementations) {
                        collectTypeInheritance(declaration, usageSession, typeTargets, identities, usages, captureHierarchy);
                    }
                    declaration.acceptChildren(this);
                }
                @Override public void visitVariableAssignment(FirVariableAssignment assignment) {
                    FirReference reference = assignment.getLValue() instanceof FirQualifiedAccessExpression
                        ? ((FirQualifiedAccessExpression) assignment.getLValue()).getCalleeReference() : null;
                    boolean added = reference != null && assignmentTargets.add(reference);
                    try {
                        assignment.acceptChildren(this);
                    } finally {
                        if (added) assignmentTargets.remove(reference);
                    }
                }
                @Override public void visitResolvedNamedReference(FirResolvedNamedReference reference) {
                    callableReferences.record(reference, declarationTargets);
                    collectNamedReference(reference, declarationTargets, importAliases, identities, usages, externalFields,
                        assignmentTargets.contains(reference), readWriteProperties);
                    reference.acceptChildren(this);
                }
                @Override public void visitResolvedCallableReference(FirResolvedCallableReference reference) {
                    callableReferences.record(reference, declarationTargets);
                    reference.acceptChildren(this);
                }
                @Override public void visitFunctionCall(FirFunctionCall call) {
                    collectNamedArguments(call, declarationTargets, identities, usages);
                    collectImplicitFunctionBinding(call, declarationTargets, identities, usages);
                    if (captureCalls) collectCallSite(call, declarationTargets, identities, usages);
                    if (initializerArithmetic != null) collectInitializerArithmetic(call, initializerArithmetic);
                    call.acceptChildren(this);
                }
                @Override public void visitIntegerLiteralOperatorCall(FirIntegerLiteralOperatorCall call) {
                    if (initializerArithmetic != null) collectInitializerArithmetic(call, initializerArithmetic);
                    call.acceptChildren(this);
                }
                @Override public void visitTypeParameter(FirTypeParameter parameter) {
                    collectTypeParameter(parameter, declarationTargets, typeParameters);
                    parameter.acceptChildren(this);
                }
                @Override public void visitResolvedTypeRef(FirResolvedTypeRef typeRef) {
                    collectTypeReference(typeRef, typeTargets, typeParameters, importAliases, identities, usages, usageSession, seenBoundedTypealias);
                    typeRef.acceptChildren(this);
                }
                @Override public void visitResolvedQualifier(FirResolvedQualifier qualifier) {
                    collectQualifier(qualifier, declarationTargets, importAliases, identities, usages, usageSession, seenBoundedTypealias);
                    qualifier.acceptChildren(this);
                }
                @Override public void visitResolvedImport(FirResolvedImport resolvedImport) {
                    collectImport(resolvedImport, typeTargets, identities, usages);
                    resolvedImport.acceptChildren(this);
                }
            };
            for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
                for (org.jetbrains.kotlin.fir.declarations.FirFile file : output.getFir()) file.accept(visitor);
            }
            if (initializerArithmetic != null) {
                collectInitializerExpressions(environment.getSourceFiles(), initializerArithmetic, usages);
            }
            // A bounded typealias usage (a typealias that the callable identity depends on but whose
            // expansion chain is not excessive) makes the file unsupported: kotlin.usageTypeAliasUnsupported.
            // Excessive typealias traversal throws kotlin.usageTypeDepthLimitExceeded earlier.
            if (seenBoundedTypealias[0]) throw failure("kotlin.usageTypeAliasUnsupported");
            usages.sort(Comparator.comparing(ExtractedUsage::path)
                .thenComparingInt(ExtractedUsage::startOffset)
                .thenComparing(ExtractedUsage::targetIdentity));
            return new UsageProof(usages, callableReferences.evidence());
        } catch (KotlinCompilerSymbolExtractor.SymbolExtractionException problem) {
            throw problem;
        } catch (Throwable problem) {
            throw failure("kotlin.usageExtractionFailed");
        } finally {
            Disposer.dispose(disposable);
        }
    }

    private static void collectImplicitFunctionBinding(
        FirFunctionCall call,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Set<String> identities,
        List<ExtractedUsage> usages
    ) {
        if (!(call.getCalleeReference() instanceof FirResolvedNamedReference)) return;
        FirResolvedNamedReference reference = (FirResolvedNamedReference) call.getCalleeReference();
        if (!(reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol)) return;
        FirNamedFunctionSymbol function = (FirNamedFunctionSymbol) reference.getResolvedSymbol();
        KtSourceElement referenceSource = reference.getSource();
        PsiElement referencePsi = referenceSource instanceof KtPsiSourceElement
            ? ((KtPsiSourceElement) referenceSource).getPsi() : null;
        if (referencePsi instanceof KtSimpleNameExpression) {
            PsiElement identifier = ((KtSimpleNameExpression) referencePsi).getReferencedNameElement();
            if (identifier != null && (identifier.getText().equals(function.getName().asString()) ||
                referencePsi instanceof KtOperationReferenceExpression)) return;
        }
        KtSourceElement callSource = call.getSource();
        PsiElement usagePsi = callSource instanceof KtPsiSourceElement
            ? ((KtPsiSourceElement) callSource).getPsi() : referencePsi;
        if (usagePsi == null) return;
        addResolvedFunctionUsage(usagePsi, function, targets, identities, usages);
    }

    private static void collectLocalTargets(
        List<KtFile> files,
        List<Path> sources,
        List<KotlinCompilerSymbolExtractor.ExtractedSymbol> symbols,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets
    ) {
        for (KtFile file : files) {
            Path path = canonicalPath(file);
            int fileIndex = sources.indexOf(path);
            if (fileIndex < 0) throw failure("kotlin.usageTargetLocationUnavailable");
            List<KtProperty> locals = new ArrayList<>(PsiTreeUtil.findChildrenOfType(file, KtProperty.class));
            locals.sort(Comparator.comparingInt(property -> property.getTextRange().getStartOffset()));
            int ordinal = 0;
            for (KtProperty property : locals) {
                if (!property.isLocal() || property.hasDelegate() || !property.getAnnotationEntries().isEmpty()) continue;
                PsiElement block = property.getParent();
                if (!(block instanceof KtBlockExpression) || !(block.getParent() instanceof KtNamedFunction) ||
                    ((KtNamedFunction) block.getParent()).getBodyExpression() != block) continue;
                PsiElement identifier = property.getNameIdentifier();
                if (identifier == null || !LOCAL_NAME.matcher(identifier.getText()).matches()) continue;
                if (symbols.size() >= 500) throw failure("kotlin.symbolLimitExceeded");
                int start = identifier.getTextRange().getStartOffset();
                KotlinCompilerSymbolExtractor.ExtractedSymbol symbol = new KotlinCompilerSymbolExtractor.ExtractedSymbol(
                    "local:" + fileIndex + ":" + ordinal++, identifier.getText(), "VARIABLE", path.toString(),
                    "kotlinLocal", "", "", identifier.getText(), "PRIVATE", start, identifier.getTextRange().getEndOffset()
                );
                if (targets.put(declarationTargetKey(path, start, "VARIABLE"), symbol) != null) {
                    throw failure("kotlin.usageTargetCollision");
                }
                symbols.add(symbol);
            }
        }
    }

    private static void collectNamedArguments(
        FirFunctionCall call,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Set<String> identities,
        List<ExtractedUsage> usages
    ) {
        if (!(call.getArgumentList() instanceof FirResolvedArgumentList)) return;
        FirResolvedArgumentList arguments = (FirResolvedArgumentList) call.getArgumentList();
        for (org.jetbrains.kotlin.fir.expressions.FirExpression original :
                arguments.getOriginalArgumentList().getArguments()) {
            if (!(original instanceof FirNamedArgumentExpression)) continue;
            FirNamedArgumentExpression argument = (FirNamedArgumentExpression) original;
            org.jetbrains.kotlin.fir.declarations.FirValueParameter mapped = arguments.getMapping().get(argument);
            if (mapped == null) mapped = arguments.getMapping().get(argument.getExpression());
            if (mapped == null) throw failure("kotlin.usageNamedArgumentMappingUnavailable");
            KtSourceElement parameterSource = mapped.getSource();
            KtSourceElement argumentSource = argument.getSource();
            if (!(parameterSource instanceof KtPsiSourceElement) || !(argumentSource instanceof KtPsiSourceElement)) {
                continue;
            }
            PsiElement parameterPsi = ((KtPsiSourceElement) parameterSource).getPsi();
            KtParameter parameter = parameterPsi instanceof KtParameter
                ? (KtParameter) parameterPsi : parent(parameterPsi, KtParameter.class);
            PsiElement parameterIdentifier = parameter == null ? null : parameter.getNameIdentifier();
            if (parameter == null || parameterIdentifier == null) continue;
            KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(declarationTargetKey(
                canonicalPath(parameter.getContainingKtFile()), parameterIdentifier.getTextRange().getStartOffset(),
                "PARAMETER"
            ));
            if (target == null) continue;
            PsiElement argumentPsi = ((KtPsiSourceElement) argumentSource).getPsi();
            KtValueArgument valueArgument = argumentPsi instanceof KtValueArgument
                ? (KtValueArgument) argumentPsi : parent(argumentPsi, KtValueArgument.class);
            org.jetbrains.kotlin.psi.ValueArgumentName argumentName = valueArgument == null
                ? null : valueArgument.getArgumentName();
            PsiElement label = argumentName == null ? null : argumentName.getReferenceExpression().getReferencedNameElement();
            if (label == null || !label.getText().equals(target.name())) {
                throw failure("kotlin.usageNamedArgumentLocationUnavailable");
            }
            addUsage(label, target, identities, usages);
        }
    }

    private static void collectInitializerArithmetic(FirFunctionCall call, Map<PsiElement, String> arithmetic) {
        if (!(call.getSource() instanceof KtPsiSourceElement) ||
            !(call.getCalleeReference() instanceof FirResolvedNamedReference)) return;
        PsiElement psi = ((KtPsiSourceElement) call.getSource()).getPsi();
        if (!(psi instanceof KtBinaryExpression)) return;
        FirResolvedNamedReference reference = (FirResolvedNamedReference) call.getCalleeReference();
        if (!(reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol)) return;
        FirNamedFunctionSymbol symbol = (FirNamedFunctionSymbol) reference.getResolvedSymbol();
        ClassId owner = symbol.getCallableId().getClassId();
        if (owner == null || !owner.asSingleFqName().asString().equals("kotlin.Int")) return;
        String operation = ((KtBinaryExpression) psi).getOperationReference().getText();
        String name;
        switch (operation) {
            case "+": name = "plus"; break;
            case "-": name = "minus"; break;
            case "*": name = "times"; break;
            case "/": name = "div"; break;
            case "%": name = "rem"; break;
            default: return;
        }
        if (symbol.getName().asString().equals(name) && jvmDescriptor(symbol.getFir(), name).equals("(I)I")) {
            arithmetic.put(psi, operation);
        }
    }

    private static void collectInitializerExpressions(
        List<KtFile> files, Map<PsiElement, String> arithmetic, List<ExtractedUsage> usages
    ) {
        for (KtFile file : files) {
            Path path = canonicalPath(file);
            Set<String> ranges = new HashSet<String>();
            for (KtProperty property : PsiTreeUtil.collectElementsOfType(file, KtProperty.class)) {
                KtExpression initializer = property.getInitializer();
                if (!property.isLocal() || !(property.getParent() instanceof KtBlockExpression) || initializer == null) continue;
                int declaration = property.getTextRange().getStartOffset();
                for (KtExpression expression : PsiTreeUtil.collectElementsOfType(initializer, KtExpression.class)) {
                    if (PsiTreeUtil.getParentOfType(expression, KtProperty.class, true) != property) continue;
                    if (!(expression instanceof KtBinaryExpression) &&
                        !(expression instanceof KtCallExpression) &&
                        !(expression instanceof KtParenthesizedExpression) &&
                        !(expression instanceof KtNameReferenceExpression)) continue;
                    String selection = expression.getText();
                    if (selection.isEmpty() || selection.length() > 256 || selection.indexOf('\n') >= 0) continue;
                    int start = expression.getTextRange().getStartOffset();
                    int end = expression.getTextRange().getEndOffset();
                    if (!ranges.add(start + ":" + end)) continue;
                    PsiElement block = property.getParent();
                    boolean directLocal = !property.isVar() && property.getAnnotationEntries().isEmpty() &&
                        block.getParent() instanceof KtNamedFunction &&
                        ((KtNamedFunction) block.getParent()).getBodyExpression() == block;
                    boolean name = expression instanceof KtNameReferenceExpression;
                    boolean eager = directLocal && (name || literalIntAddition(expression, arithmetic)) &&
                        isEagerLeftOperand(expression, initializer, arithmetic);
                    if (name && !eager) continue;
                    if (usages.size() >= MAX_USAGES) throw failure("kotlin.usageLimitExceeded");
                    String kind = name ? "local-initializer-reference-v1:" : "local-initializer-expression-v1:";
                    String target = kind + (eager ? declaration : -1);
                    usages.add(new ExtractedUsage(path.toString(), target, selection, start, end));
                }
            }
        }
    }

    private static boolean literalIntAddition(KtExpression expression, Map<PsiElement, String> arithmetic) {
        if (!(expression instanceof KtBinaryExpression) || !"+".equals(arithmetic.get(expression))) return false;
        KtBinaryExpression binary = (KtBinaryExpression) expression;
        return decimalInt(binary.getLeft()) && decimalInt(binary.getRight()) &&
            expression.getText().matches("[0-9]+[ \t]*[+][ \t]*[0-9]+");
    }

    private static boolean decimalInt(KtExpression expression) {
        return expression instanceof KtConstantExpression && expression.getText().matches("0|[1-9][0-9]{0,9}");
    }

    private static boolean isEagerLeftOperand(
        KtExpression expression, KtExpression initializer, Map<PsiElement, String> arithmetic
    ) {
        PsiElement current = expression;
        while (current != initializer) {
            PsiElement parent = current.getParent();
            if (parent instanceof KtParenthesizedExpression && ((KtParenthesizedExpression) parent).getExpression() == current ||
                parent instanceof KtBinaryExpression && ((KtBinaryExpression) parent).getLeft() == current &&
                    arithmetic.containsKey(parent)) {
                current = parent;
            } else {
                return false;
            }
        }
        return true;
    }

    private static void collectCallSite(
        FirFunctionCall call,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Set<String> identities,
        List<ExtractedUsage> usages
    ) {
        if (call.getOrigin() != FirFunctionCallOrigin.Regular || call instanceof FirImplicitInvokeCall ||
            !(call.getCalleeReference() instanceof FirResolvedNamedReference)) return;
        FirResolvedNamedReference reference = (FirResolvedNamedReference) call.getCalleeReference();
        if (!(reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol) ||
            !(reference.getSource() instanceof KtPsiSourceElement) ||
            !(reference.getResolvedSymbol().getSource() instanceof KtPsiSourceElement)) return;
        PsiElement source = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(source instanceof KtNameReferenceExpression) || !(source.getParent() instanceof KtCallExpression)) return;
        KtCallExpression invocation = (KtCallExpression) source.getParent();
        if (invocation.getCalleeExpression() != source) return;

        PsiElement resolved = ((KtPsiSourceElement) reference.getResolvedSymbol().getSource()).getPsi();
        if (!(resolved instanceof KtNamedFunction)) return;
        KotlinCompilerSymbolExtractor.ExtractedSymbol callee = callFunction((KtNamedFunction) resolved, targets);
        PsiElement identifier = ((KtNameReferenceExpression) source).getReferencedNameElement();
        if (callee == null || identifier == null) return;

        KtNamedFunction declaration = enclosingCallFunction(invocation);
        if (declaration == null || declaration.getBodyExpression() == null ||
            !PsiTreeUtil.isAncestor(declaration.getBodyExpression(), invocation, false)) return;
        KotlinCompilerSymbolExtractor.ExtractedSymbol caller = callFunction(declaration, targets);
        if (caller == null) return;
        Path path = canonicalPath(declaration.getContainingKtFile());
        int start = identifier.getTextRange().getStartOffset();
        int end = identifier.getTextRange().getEndOffset();
        String key = "kotlin-direct-call-v1:" + caller.startOffset() + ":" + callee.identity();
        if (!identities.add(path + "\u0000" + start + "\u0000" + end + "\u0000" + key)) return;
        if (usages.size() >= MAX_USAGES) throw failure("kotlin.usageLimitExceeded");
        usages.add(new ExtractedUsage(path.toString(), key, identifier.getText(), start, end));
    }

    private static KtNamedFunction enclosingCallFunction(KtCallExpression invocation) {
        for (PsiElement element = invocation.getParent(); element != null; element = element.getParent()) {
            if (element instanceof KtNamedFunction) return (KtNamedFunction) element;
            if (element instanceof KtFunctionLiteral || element instanceof KtPropertyAccessor ||
                element instanceof KtClassOrObject || element instanceof KtFile) return null;
        }
        return null;
    }

    private static KotlinCompilerSymbolExtractor.ExtractedSymbol callFunction(
        KtNamedFunction function,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets
    ) {
        PsiElement name = function.getNameIdentifier();
        if (name == null || parent(function, KtBlockExpression.class) != null) return null;
        return targets.get(declarationTargetKey(
            canonicalPath(function.getContainingKtFile()), name.getTextRange().getStartOffset(), "FUNCTION"
        ));
    }

    private static void collectTypeInheritance(
        FirRegularClass declaration,
        FirSession session,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Set<String> identities,
        List<ExtractedUsage> usages,
        boolean includeHierarchy
    ) {
        ClassId childId = declaration.getSymbol().getClassId();
        if (childId.isLocal() || !(declaration.getSource() instanceof KtPsiSourceElement)) return;
        KotlinCompilerSymbolExtractor.ExtractedSymbol child = targets.get(binaryName(childId));
        if (child == null || !isHierarchyType(child)) return;
        if (!includeHierarchy) {
            Modality modality = declaration.getStatus().getModality();
            if (modality != Modality.FINAL && modality != Modality.OPEN) return;
            if (!("CLASS".equals(child.kind()) || "OBJECT".equals(child.kind()) || "ENUM".equals(child.kind()))) return;
        }
        for (FirTypeRef reference : declaration.getSuperTypeRefs()) {
            if (!(reference instanceof FirResolvedTypeRef)) throw failure("kotlin.implementationSupertypeUnavailable");
            ConeKotlinType type = ((FirResolvedTypeRef) reference).getType();
            if (!(type instanceof ConeClassLikeType)) throw failure("kotlin.implementationSupertypeUnavailable");
            ConeClassLikeType supertype = (ConeClassLikeType) type;
            ClassId parentId = supertype.getLookupTag().getClassId();
            KotlinCompilerSymbolExtractor.ExtractedSymbol parent = targets.get(binaryName(parentId));
            if (parent == null || !isHierarchyType(parent) || !includeHierarchy && !"INTERFACE".equals(parent.kind())) continue;
            FirClassLikeSymbol<?> symbol = LookupTagUtilsKt.toSymbol(supertype.getLookupTag(), session);
            if (!(symbol instanceof FirRegularClassSymbol) || !(symbol.getSource() instanceof KtPsiSourceElement)) {
                throw failure("kotlin.implementationSupertypeUnavailable");
            }
            PsiElement parentPsi = ((KtPsiSourceElement) symbol.getSource()).getPsi();
            if (!(parentPsi instanceof KtClassOrObject) || !parentId.equals(((KtClassOrObject) parentPsi).getClassId()) ||
                !canonicalPath(((KtClassOrObject) parentPsi).getContainingKtFile()).toString().equals(parent.path())) {
                throw failure("kotlin.implementationSupertypeUnavailable");
            }
            String key = "kotlin-type-inheritance-v1:" + parent.identity();
            if (!identities.add(key + "\u0000" + child.identity())) continue;
            if (usages.size() >= MAX_USAGES) throw failure("kotlin.usageLimitExceeded");
            usages.add(new ExtractedUsage(child.path(), key, child.selectionText(), child.startOffset(), child.endOffset()));
        }
    }

    private static boolean isHierarchyType(KotlinCompilerSymbolExtractor.ExtractedSymbol symbol) {
        switch (symbol.kind()) {
            case "CLASS":
            case "INTERFACE":
            case "OBJECT":
            case "ENUM":
            case "ANNOTATION":
                return true;
            default:
                return false;
        }
    }

    static final class UsageProof {
        final List<ExtractedUsage> usages;
        final List<ExtractedUsage> callableReferences;

        UsageProof(List<ExtractedUsage> usages, List<ExtractedUsage> callableReferences) {
            this.usages = usages;
            this.callableReferences = callableReferences;
        }
    }

    /** Keeps a separate, bounded result so ordinary symbol and usage queries keep their existing contract. */
    private static final class CallableReferences {
        private static final int MAX_SITES = 512;
        private static final String UNPROVEN = "unproven";
        private final Map<PsiElement, Set<String>> targetsBySite = new HashMap<>();
        private boolean complete = true;

        CallableReferences(List<KtFile> files) {
            for (KtFile file : files) {
                for (KtCallableReferenceExpression reference : PsiTreeUtil.findChildrenOfType(file, KtCallableReferenceExpression.class)) {
                    PsiElement name = reference.getCallableReference().getReferencedNameElement();
                    if (name == null || targetsBySite.size() == MAX_SITES) {
                        targetsBySite.clear();
                        complete = false;
                        return;
                    }
                    targetsBySite.put(name, new HashSet<>());
                }
            }
        }

        void record(FirResolvedNamedReference reference, Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets) {
            if (targetsBySite.isEmpty() || !(reference.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement psi = ((KtPsiSourceElement) reference.getSource()).getPsi();
            KtCallableReferenceExpression expression = psi instanceof KtCallableReferenceExpression
                ? (KtCallableReferenceExpression) psi : parent(psi, KtCallableReferenceExpression.class);
            if (expression == null) return;
            KtSimpleNameExpression callable = expression.getCallableReference();
            PsiElement name = callable.getReferencedNameElement();
            Set<String> identities = targetsBySite.get(name);
            if (identities == null || (psi != expression && psi != callable && psi != name) ||
                !reference.getName().asString().equals(callable.getReferencedName())) return;

            KtSourceElement source = reference.getResolvedSymbol().getSource();
            if (!(reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol) || !(source instanceof KtPsiSourceElement)) {
                identities.add(UNPROVEN);
                return;
            }
            PsiElement targetPsi = ((KtPsiSourceElement) source).getPsi();
            KtNamedFunction function = targetPsi instanceof KtNamedFunction
                ? (KtNamedFunction) targetPsi : parent(targetPsi, KtNamedFunction.class);
            PsiElement declarationName = function == null ? null : function.getNameIdentifier();
            KotlinCompilerSymbolExtractor.ExtractedSymbol target = declarationName == null ? null : targets.get(declarationTargetKey(
                canonicalPath(function.getContainingKtFile()), declarationName.getTextRange().getStartOffset(), "FUNCTION"
            ));
            identities.add(target == null ? UNPROVEN : target.identity());
        }

        List<ExtractedUsage> evidence() {
            if (!complete) return null;
            List<ExtractedUsage> result = new ArrayList<>();
            for (Map.Entry<PsiElement, Set<String>> site : targetsBySite.entrySet()) {
                PsiElement name = site.getKey();
                Set<String> identities = site.getValue();
                result.add(new ExtractedUsage(
                    canonicalPath((KtFile) name.getContainingFile()).toString(),
                    identities.size() == 1 ? identities.iterator().next() : UNPROVEN, name.getText(),
                    name.getTextRange().getStartOffset(), name.getTextRange().getEndOffset()
                ));
            }
            result.sort(Comparator.comparing(ExtractedUsage::path).thenComparingInt(ExtractedUsage::startOffset));
            return result;
        }
    }

    private static void collectNamedReference(
        FirResolvedNamedReference reference,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<String, String> importAliases,
        Set<String> identities,
        List<ExtractedUsage> usages,
        ExternalJavaFields externalFields,
        boolean assignmentTarget,
        Map<PsiElement, Set<FirPropertySymbol>> readWriteProperties
    ) {
        KtSourceElement usageSource = reference.getSource();
        KtSourceElement targetSource = reference.getResolvedSymbol().getSource();
        if (!(usageSource instanceof KtPsiSourceElement)) return;
        PsiElement usagePsi = ((KtPsiSourceElement) usageSource).getPsi();
        if (reference.getResolvedSymbol() instanceof FirFieldSymbol) {
            if (externalFields == null) throw failure("kotlin.usageExternalFieldUnsupported");
            externalFields.collect((FirFieldSymbol) reference.getResolvedSymbol(), usagePsi, identities, usages);
            return;
        }
        if (reference.getResolvedSymbol() instanceof FirEnumEntrySymbol) {
            throw failure("kotlin.usageExternalEnumEntryUnsupported");
        }
        if (!(usagePsi instanceof KtSimpleNameExpression)) {
            if (reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol) {
                addResolvedFunctionUsage(
                    usagePsi, (FirNamedFunctionSymbol) reference.getResolvedSymbol(), targets, identities, usages
                );
            }
            return;
        }
        if (!(targetSource instanceof KtPsiSourceElement)) {
            if (reference.getResolvedSymbol() instanceof FirConstructorSymbol) {
                ClassId classId = ((FirConstructorSymbol) reference.getResolvedSymbol()).getCallableId().getClassId();
                if (classId != null && !classId.isLocal()) {
                    String binaryIdentity = binaryName(classId);
                    String simpleName = binaryIdentity.substring(
                        Math.max(binaryIdentity.lastIndexOf('.'), binaryIdentity.lastIndexOf('$')) + 1
                    );
                    if (usagePsi.getText().equals(simpleName) ||
                        matchesAliasIdentity(usagePsi, externalTypeIdentity(binaryIdentity), importAliases)) {
                        addExternalUsage(usagePsi, binaryIdentity, identities, usages);
                    addExternalCallableUsage(
                        usagePsi,
                        binaryIdentity,
                        "<init>",
                        jvmDescriptor(((FirConstructorSymbol) reference.getResolvedSymbol()).getFir(), "<init>"),
                        identities,
                        usages
                    );
                    }
                }
            } else if (reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol) {
                addResolvedFunctionUsage(
                    usagePsi, (FirNamedFunctionSymbol) reference.getResolvedSymbol(), targets, identities, usages
                );
            } else if (reference.getResolvedSymbol() instanceof FirPropertySymbol) {
                FirPropertySymbol property = (FirPropertySymbol) reference.getResolvedSymbol();
                String owner = externalCallableOwner(
                    property.getCallableId().getClassId(), property.getFir().getContainerSource()
                );
                String propertyName = property.getName().asString();
                String getterName = JvmAbi.getterName(propertyName);
                if (owner != null && property.getFir().getGetter() == null) {
                    throw failure("kotlin.usageExternalFieldUnsupported");
                }
                if (owner != null && !usagePsi.getText().equals(propertyName)) {
                    throw failure("kotlin.usagePropertyAliasUnsupported");
                }
                if (owner != null) {
                    addExternalCallableUsage(
                        usagePsi,
                        owner,
                        getterName,
                        propertyGetterDescriptor(property.getFir()),
                        identities,
                        usages,
                        usagePsi instanceof KtSimpleNameExpression
                            ? mutablePropertyAccess((KtSimpleNameExpression) usagePsi, assignmentTarget)
                            : PropertyAccess.UNSUPPORTED
                    );
                }
            }
            return;
        }
        PsiElement targetPsi = ((KtPsiSourceElement) targetSource).getPsi();
        if (parent(usagePsi, KtCallableReferenceExpression.class) != null ||
            parent(usagePsi, KtImportDirective.class) != null) return;
        PsiElement targetIdentifier;
        KtFile targetFile;
        String targetKind;
        KtConstructor<?> sourceConstructor = reference.getResolvedSymbol() instanceof FirConstructorSymbol
            ? sourceConstructor(targetPsi) : null;
        if (sourceConstructor != null) {
            targetIdentifier = constructorIdentifier(sourceConstructor);
            targetFile = sourceConstructor.getContainingKtFile();
            targetKind = "CONSTRUCTOR";
        } else if (targetPsi instanceof KtNamedFunction) {
            KtNamedFunction function = (KtNamedFunction) targetPsi;
            if (parent(function, KtBlockExpression.class) != null) return;
            targetIdentifier = function.getNameIdentifier();
            targetFile = function.getContainingKtFile();
            targetKind = "FUNCTION";
        } else if (targetPsi instanceof KtProperty) {
            KtProperty property = (KtProperty) targetPsi;
            targetIdentifier = property.getNameIdentifier();
            if (property.isLocal() && targetIdentifier == null) return;
            targetFile = property.getContainingKtFile();
            targetKind = property.isLocal() ? "VARIABLE" : "PROPERTY";
        } else if (targetPsi instanceof KtParameter) {
            KtParameter parameter = (KtParameter) targetPsi;
            targetIdentifier = parameter.getNameIdentifier();
            targetFile = parameter.getContainingKtFile();
            if (reference.getResolvedSymbol() instanceof FirPropertySymbol) {
                targetKind = "PROPERTY";
            } else if (reference.getResolvedSymbol() instanceof FirValueParameterSymbol) {
                targetKind = "PARAMETER";
            } else {
                return;
            }
        } else {
            KtClassOrObject type = targetType(targetPsi);
            ClassId targetClassId = type == null ? null : type.getClassId();
            if (type == null || type instanceof KtEnumEntry || targetClassId == null || targetClassId.isLocal()) return;
            targetIdentifier = typeIdentifier(type);
            targetFile = type.getContainingKtFile();
            targetKind = typeKind(type);
        }
        if (targetIdentifier == null) throw failure("kotlin.usageTargetLocationUnavailable");
        Path targetPath = canonicalPath(targetFile);
        int targetOffset = targetIdentifier.getTextRange().getStartOffset();
        KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(declarationTargetKey(
            targetPath, targetOffset, targetKind
        ));
        if (target == null && targetPsi instanceof KtParameter &&
            !targets.containsKey(declarationTargetKey(targetPath, targetOffset, "PARAMETER")) &&
            !targets.containsKey(declarationTargetKey(targetPath, targetOffset, "PROPERTY"))) return;
        if (target == null && "VARIABLE".equals(targetKind)) return;
        if (target == null) throw failure("kotlin.usageTargetMissing");
        PsiElement usageIdentifier = ((KtSimpleNameExpression) usagePsi).getReferencedNameElement();
        if (usageIdentifier == null) throw failure("kotlin.usageLocationUnavailable");
        String resolvedSourceName = "CONSTRUCTOR".equals(target.kind())
            ? target.name() : reference.getName().asString();
        boolean constructorAlias = reference.getResolvedSymbol() instanceof FirConstructorSymbol &&
            matchesAliasIdentity(usageIdentifier, target.owner(), importAliases);
        if (!constructorAlias && (!usageIdentifier.getText().equals(resolvedSourceName) ||
            !matchesTargetName(usageIdentifier, target, importAliases))) {
            if (reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol && "FUNCTION".equals(target.kind())) {
                addUsage(usageIdentifier, target, identities, usages);
            } else if ("PROPERTY".equals(target.kind())) {
                throw failure("kotlin.usagePropertyAliasUnsupported");
            }
            return;
        }
        PropertyAccess access = PropertyAccess.NONE;
        KotlinCompilerSymbolExtractor.PlainPropertyKind propertyKind = target.plainPropertyKind();
        if (propertyKind == KotlinCompilerSymbolExtractor.PlainPropertyKind.MUTABLE_MEMBER ||
            propertyKind == KotlinCompilerSymbolExtractor.PlainPropertyKind.MUTABLE_CONSTRUCTOR ||
            propertyKind == KotlinCompilerSymbolExtractor.PlainPropertyKind.MUTABLE_TOP_LEVEL) {
            Set<FirPropertySymbol> proven = readWriteProperties.get(usagePsi);
            access = "I".equals(target.descriptor()) && proven != null && proven.size() == 1 &&
                proven.contains(reference.getResolvedSymbol()) ? PropertyAccess.READ_WRITE :
                mutablePropertyAccess((KtSimpleNameExpression) usagePsi, assignmentTarget);
        }
        addUsage(usageIdentifier, target, identities, usages, access);
    }

    private static PsiElement propertyExpression(KtSimpleNameExpression name) {
        PsiElement expression = name;
        PsiElement parent = expression.getParent();
        if (parent instanceof KtQualifiedExpression && ((KtQualifiedExpression) parent).getSelectorExpression() == expression) {
            expression = parent;
            parent = expression.getParent();
        }
        while (parent instanceof KtParenthesizedExpression && ((KtParenthesizedExpression) parent).getExpression() == expression) {
            expression = parent;
            parent = expression.getParent();
        }
        return expression;
    }

    private static void collectReadWriteProperty(
        FirVariableAssignment assignment, Map<PsiElement, Set<FirPropertySymbol>> readWriteProperties
    ) {
        if (!(assignment.getLValue() instanceof FirDesugaredAssignmentValueReferenceExpression) ||
            !(assignment.getRValue() instanceof FirFunctionCall)) return;
        FirDesugaredAssignmentValueReferenceExpression lvalue =
            (FirDesugaredAssignmentValueReferenceExpression) assignment.getLValue();
        if (!(lvalue.getExpressionRef().getValue() instanceof FirQualifiedAccessExpression)) return;
        FirReference reference = ((FirQualifiedAccessExpression) lvalue.getExpressionRef().getValue()).getCalleeReference();
        if (!(reference instanceof FirResolvedNamedReference) || !(reference.getSource() instanceof KtPsiSourceElement)) return;
        FirResolvedNamedReference bound = (FirResolvedNamedReference) reference;
        if (!(bound.getResolvedSymbol() instanceof FirPropertySymbol)) return;
        PsiElement name = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(name instanceof KtSimpleNameExpression)) return;
        PsiElement expression = propertyExpression((KtSimpleNameExpression) name);
        PsiElement parent = expression.getParent();
        String operator;
        if (parent instanceof KtBinaryExpression && ((KtBinaryExpression) parent).getLeft() == expression &&
            ((KtBinaryExpression) parent).getOperationToken() == KtTokens.PLUSEQ) {
            operator = "plus";
        } else if (parent instanceof KtUnaryExpression && ((KtUnaryExpression) parent).getBaseExpression() == expression) {
            KtUnaryExpression unary = (KtUnaryExpression) parent;
            if (unary.getOperationToken() == KtTokens.PLUSPLUS) operator = "inc";
            else if (unary.getOperationToken() == KtTokens.MINUSMINUS) operator = "dec";
            else return;
        } else {
            return;
        }
        FirReference callee = ((FirFunctionCall) assignment.getRValue()).getCalleeReference();
        if (isIntOperator(callee, operator, "plus".equals(operator) ? "(I)I" : "()I")) {
            readWriteProperties.computeIfAbsent(name, key -> new HashSet<FirPropertySymbol>())
                .add((FirPropertySymbol) bound.getResolvedSymbol());
        }
    }

    private static boolean isIntOperator(FirReference reference, String name, String descriptor) {
        if (!(reference instanceof FirResolvedNamedReference)) return false;
        FirResolvedNamedReference resolved = (FirResolvedNamedReference) reference;
        if (!(resolved.getResolvedSymbol() instanceof FirNamedFunctionSymbol)) return false;
        FirNamedFunctionSymbol symbol = (FirNamedFunctionSymbol) resolved.getResolvedSymbol();
        ClassId owner = symbol.getCallableId().getClassId();
        return owner != null && owner.asSingleFqName().asString().equals("kotlin.Int") &&
            symbol.getName().asString().equals(name) && jvmDescriptor(symbol.getFir(), name).equals(descriptor);
    }

    private static PropertyAccess mutablePropertyAccess(KtSimpleNameExpression name, boolean assignmentTarget) {
        PsiElement expression = propertyExpression(name);
        PsiElement parent = expression.getParent();
        if (parent instanceof KtBinaryExpression) {
            KtBinaryExpression binary = (KtBinaryExpression) parent;
            if (binary.getLeft() == expression && KtTokens.ALL_ASSIGNMENTS.contains(binary.getOperationToken())) {
                return binary.getOperationToken() == KtTokens.EQ && assignmentTarget
                    ? PropertyAccess.WRITE : PropertyAccess.UNSUPPORTED;
            }
        }
        if (parent instanceof KtUnaryExpression) {
            KtUnaryExpression unary = (KtUnaryExpression) parent;
            if (unary.getBaseExpression() == expression &&
                (unary.getOperationToken() == KtTokens.PLUSPLUS || unary.getOperationToken() == KtTokens.MINUSMINUS)) {
                return PropertyAccess.UNSUPPORTED;
            }
        }
        return assignmentTarget ? PropertyAccess.UNSUPPORTED : PropertyAccess.READ;
    }

    private static void addResolvedFunctionUsage(
        PsiElement usagePsi,
        FirNamedFunctionSymbol function,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Set<String> identities,
        List<ExtractedUsage> usages
    ) {
        PsiElement location = boundedUsageElement(usagePsi);
        if (location == null || !(location.getContainingFile() instanceof KtFile)) return;
        KtSourceElement targetSource = function.getSource();
        if (targetSource instanceof KtPsiSourceElement) {
            PsiElement targetPsi = ((KtPsiSourceElement) targetSource).getPsi();
            KtNamedFunction declaration = targetPsi instanceof KtNamedFunction
                ? (KtNamedFunction) targetPsi : parent(targetPsi, KtNamedFunction.class);
            if (declaration == null || parent(declaration, KtBlockExpression.class) != null) return;
            PsiElement identifier = declaration.getNameIdentifier();
            if (identifier == null) throw failure("kotlin.usageTargetLocationUnavailable");
            KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(declarationTargetKey(
                canonicalPath(declaration.getContainingKtFile()), identifier.getTextRange().getStartOffset(),
                "FUNCTION"
            ));
            if (target == null) throw failure("kotlin.usageTargetMissing");
            addUsage(location, target, identities, usages);
            return;
        }
        String owner = externalCallableOwner(function.getCallableId().getClassId(), function.getFir().getContainerSource());
        if (owner != null) {
            addExternalCallableUsage(
                location, owner, function.getName().asString(),
                jvmDescriptor(function.getFir(), function.getName().asString()), identities, usages
            );
        }
    }

    private static PsiElement boundedUsageElement(PsiElement candidate) {
        String text = candidate.getText();
        if (isBoundedSelection(text)) return candidate;
        KtSimpleNameExpression simpleName = PsiTreeUtil.findChildOfType(candidate, KtSimpleNameExpression.class);
        PsiElement identifier = simpleName == null ? null : simpleName.getReferencedNameElement();
        return identifier != null && isBoundedSelection(identifier.getText()) ? identifier : null;
    }

    private static boolean isBoundedSelection(String text) {
        return text != null && !text.isEmpty() && text.length() <= MAX_SELECTION_CHARS &&
            text.indexOf('\u0000') < 0 && text.indexOf('\r') < 0 && text.indexOf('\n') < 0;
    }

    private static void collectTypeParameter(
        FirTypeParameter parameter,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<FirTypeParameterSymbol, KotlinCompilerSymbolExtractor.ExtractedSymbol> typeParameters
    ) {
        KtSourceElement parameterSource = parameter.getSource();
        if (!(parameterSource instanceof KtPsiSourceElement)) return;
        PsiElement psi = ((KtPsiSourceElement) parameterSource).getPsi();
        KtTypeParameter declaration = psi instanceof KtTypeParameter ?
            (KtTypeParameter) psi : parent(psi, KtTypeParameter.class);
        PsiElement identifier = declaration == null ? null : declaration.getNameIdentifier();
        if (declaration == null || identifier == null) return;
        KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(declarationTargetKey(
            canonicalPath(declaration.getContainingKtFile()), identifier.getTextRange().getStartOffset(),
            "TYPE_PARAMETER"
        ));
        if (target != null && "TYPE_PARAMETER".equals(target.kind())) typeParameters.put(parameter.getSymbol(), target);
    }

    private static void collectTypeReference(
        FirResolvedTypeRef typeRef,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<FirTypeParameterSymbol, KotlinCompilerSymbolExtractor.ExtractedSymbol> typeParameters,
        Map<String, String> importAliases,
        Set<String> identities,
        List<ExtractedUsage> usages,
        FirSession session,
        boolean[] seenBoundedTypealias
    ) {
        KtSourceElement source = typeRef.getSource();
        if (!(source instanceof KtPsiSourceElement)) return;
        if (unsupportedTypeAlias(typeRef.getType(), session)) {
            // A bounded typealias usage (chain depth within the guard) makes the file unsupported;
            // the refusal is deferred so an excessive typealias traversal elsewhere in the same
            // callable can still report kotlin.usageTypeDepthLimitExceeded. Excessive traversal
            // already threw inside unsupportedTypeAlias.
            seenBoundedTypealias[0] = true;
        }
        KotlinCompilerSymbolExtractor.ExtractedSymbol target;
        String externalIdentity = null;
        if (typeRef.getType() instanceof ConeClassLikeType) {
            ClassId classId = ((ConeClassLikeType) typeRef.getType()).getLookupTag().getClassId();
            String binaryIdentity = binaryName(classId);
            target = targets.get(binaryIdentity);
            if (target == null) externalIdentity = binaryIdentity;
        } else if (typeRef.getType() instanceof ConeTypeParameterType) {
            target = typeParameters.get(((ConeTypeParameterType) typeRef.getType()).getLookupTag()
                .getTypeParameterSymbol());
        } else return;
        PsiElement typePsi = ((KtPsiSourceElement) source).getPsi();
        PsiElement identifier = typeIdentifier(typePsi);
        if (identifier == null) return;
        if (target != null) {
            if (!matchesTargetName(identifier, target, importAliases)) return;
            addUsage(identifier, target, identities, usages);
        } else if (externalIdentity != null &&
            (identifier.getText().equals(externalIdentity.substring(
                Math.max(externalIdentity.lastIndexOf('.'), externalIdentity.lastIndexOf('$')) + 1
            )) || matchesAliasIdentity(identifier, externalTypeIdentity(externalIdentity), importAliases))) {
            addExternalUsage(identifier, externalIdentity, identities, usages);
        }
    }

    private static boolean unsupportedTypeAlias(ConeKotlinType type, FirSession session) {
        return unsupportedTypeAlias(type, 0, session);
    }

    private static boolean unsupportedTypeAlias(ConeKotlinType type, int depth, FirSession session) {
        if (depth > MAX_TYPE_ARGUMENT_DEPTH) throw failure("kotlin.usageTypeDepthLimitExceeded");
        if (AbbreviatedTypeAttributeKt.isTypealiasExpansion(type)) {
            // A typealias usage is unsupported (kotlin.usageTypeAliasUnsupported) unless its
            // expansion chain traversal is excessive, in which case it refuses with
            // kotlin.usageTypeDepthLimitExceeded. Resolve the typealias symbol and walk its
            // declaration expansion chain to count the depth.
            ConeKotlinType aliasType = AbbreviatedTypeAttributeKt.getAbbreviatedType(type);
            if (aliasType instanceof ConeClassLikeType) {
                FirClassLikeSymbol<?> symbol = LookupTagUtilsKt.toSymbol(
                    ((ConeClassLikeType) aliasType).getLookupTag(), session);
                if (symbol instanceof FirTypeAliasSymbol) {
                    refuseTypeAliasDepth((FirTypeAliasSymbol) symbol, session);
                }
            }
            return true;
        }
        for (ConeTypeProjection argument : type.getTypeArguments()) {
            if (argument instanceof ConeKotlinTypeProjection &&
                unsupportedTypeAlias(((ConeKotlinTypeProjection) argument).getType(), depth + 1, session)) {
                return true;
            }
        }
        return false;
    }

    private static void refuseTypeAliasDepth(FirTypeAliasSymbol symbol, FirSession session) {
        // Walk the typealias DECLARATION expansion chain (T65 = T64 = ... = T0 = Double) counting
        // hops. Excessive typealias traversal (chain depth > the guard) refuses with
        // kotlin.usageTypeDepthLimitExceeded; otherwise the caller refuses the bounded typealias
        // usage with kotlin.usageTypeAliasUnsupported.
        FirTypeAliasSymbol current = symbol;
        int chainDepth = 0;
        while (current != null) {
            chainDepth++;
            if (chainDepth > MAX_TYPE_ARGUMENT_DEPTH) throw failure("kotlin.usageTypeDepthLimitExceeded");
            FirResolvedTypeRef ref = current.getResolvedExpandedTypeRef();
            if (ref == null) return;
            ConeKotlinType expanded = ref.getType();
            if (expanded == null) return;
            if (!AbbreviatedTypeAttributeKt.isTypealiasExpansion(expanded)) return;
            ConeKotlinType aliasType = AbbreviatedTypeAttributeKt.getAbbreviatedType(expanded);
            if (!(aliasType instanceof ConeClassLikeType)) return;
            FirClassLikeSymbol<?> next = LookupTagUtilsKt.toSymbol(
                ((ConeClassLikeType) aliasType).getLookupTag(), session);
            if (!(next instanceof FirTypeAliasSymbol)) return;
            current = (FirTypeAliasSymbol) next;
        }
    }

    private static void collectQualifier(
        FirResolvedQualifier qualifier,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<String, String> importAliases,
        Set<String> identities,
        List<ExtractedUsage> usages,
        FirSession session,
        boolean[] seenBoundedTypealias
    ) {
        KtSourceElement qualifierSource = qualifier.getSource();
        ClassId qualifierClassId = qualifier.getClassId();
        if (!(qualifierSource instanceof KtPsiSourceElement) || qualifierClassId == null ||
            qualifierClassId.isLocal()) return;
        PsiElement psi = ((KtPsiSourceElement) qualifierSource).getPsi();
        PsiElement identifier = typeIdentifier(psi);
        if (identifier == null) return;
        FirClassLikeSymbol<?> symbol = qualifier.getSymbol();
        if (symbol == null) return;
        if (symbol instanceof FirTypeAliasSymbol) {
            // A typealias qualifier is unsupported (kotlin.usageTypeAliasUnsupported) unless its
            // expansion chain traversal is excessive, in which case it refuses with
            // kotlin.usageTypeDepthLimitExceeded. Excessive traversal throws inside
            // refuseTypeAliasDepth; a bounded usage defers to usageTypeAliasUnsupported at the end.
            refuseTypeAliasDepth((FirTypeAliasSymbol) symbol, session);
            seenBoundedTypealias[0] = true;
        }
        KtSourceElement symbolSource = symbol.getSource();
        if (symbolSource instanceof KtPsiSourceElement) {
            KtClassOrObject type = targetType(((KtPsiSourceElement) symbolSource).getPsi());
            if (type == null) return;
            PsiElement targetIdentifier = typeIdentifier(type);
            if (targetIdentifier == null) throw failure("kotlin.usageTargetLocationUnavailable");
            KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(declarationTargetKey(
                canonicalPath(type.getContainingKtFile()), targetIdentifier.getTextRange().getStartOffset(),
                typeKind(type)
            ));
            if (target == null) throw failure("kotlin.usageTargetMissing");
            if (matchesTargetName(identifier, target, importAliases)) addUsage(identifier, target, identities, usages);
        } else {
            String binaryIdentity = binaryName(qualifierClassId);
            String simpleName = binaryIdentity.substring(
                Math.max(binaryIdentity.lastIndexOf('.'), binaryIdentity.lastIndexOf('$')) + 1
            );
            if (identifier.getText().equals(simpleName) ||
                matchesAliasIdentity(identifier, externalTypeIdentity(binaryIdentity), importAliases)) {
                addExternalUsage(identifier, binaryIdentity, identities, usages);
            }
        }
    }

    private static void collectImportAlias(
        FirResolvedImport resolvedImport,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<String, String> importAliases
    ) {
        Name alias = resolvedImport.getAliasName();
        KtSourceElement importSource = resolvedImport.getSource();
        FqName importedFqName = resolvedImport.getImportedFqName();
        if (resolvedImport.isAllUnder() || alias == null || importedFqName == null ||
            !(importSource instanceof KtPsiSourceElement)) return;
        Name importedName = resolvedImport.getImportedName();
        if (importedName == null) return;
        ClassId parent = resolvedImport.getResolvedParentClassId();
        ClassId classId = parent == null ? ClassId.topLevel(importedFqName) :
            parent.createNestedClassId(importedName);
        String binaryIdentity = binaryName(classId);
        KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(binaryIdentity);
        String targetIdentity = target == null ? externalTypeIdentity(binaryIdentity) : target.identity();
        PsiElement sourcePsi = ((KtPsiSourceElement) importSource).getPsi();
        KtImportDirective directive = sourcePsi instanceof KtImportDirective ?
            (KtImportDirective) sourcePsi : parent(sourcePsi, KtImportDirective.class);
        if (directive == null || !alias.asString().equals(directive.getAliasName())) {
            throw failure("kotlin.usageAliasLocationUnavailable");
        }
        String key = aliasKey(canonicalPath(directive.getContainingKtFile()), alias.asString());
        String previous = importAliases.put(key, targetIdentity);
        if (previous != null && !previous.equals(targetIdentity)) throw failure("kotlin.usageAliasCollision");
    }

    private static void collectImport(
        FirResolvedImport resolvedImport,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Set<String> identities,
        List<ExtractedUsage> usages
    ) {
        KtSourceElement importSource = resolvedImport.getSource();
        if (resolvedImport.isAllUnder() || !(importSource instanceof KtPsiSourceElement)) return;
        Name importedName = resolvedImport.getImportedName();
        FqName importedFqName = resolvedImport.getImportedFqName();
        if (importedName == null || importedFqName == null) return;
        ClassId parent = resolvedImport.getResolvedParentClassId();
        ClassId classId = parent == null ? ClassId.topLevel(importedFqName) :
            parent.createNestedClassId(importedName);
        String binaryIdentity = binaryName(classId);
        KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(binaryIdentity);
        PsiElement importPsi = ((KtPsiSourceElement) importSource).getPsi();
        PsiElement identifier = typeIdentifier(importPsi);
        if (identifier == null) return;
        if (target != null) {
            if (!identifier.getText().equals(target.name())) return;
            addUsage(identifier, target, identities, usages);
        } else if (identifier.getText().equals(importedName.asString())) {
            addExternalUsage(identifier, binaryIdentity, identities, usages);
        }
    }

    private static boolean matchesAliasIdentity(
        PsiElement identifier,
        String targetIdentity,
        Map<String, String> importAliases
    ) {
        if (!(identifier.getContainingFile() instanceof KtFile)) return false;
        return targetIdentity.equals(importAliases.get(aliasKey(
            canonicalPath((KtFile) identifier.getContainingFile()), identifier.getText()
        )));
    }

    private static String externalTypeIdentity(String binaryIdentity) {
        return "external-jvm-type-v1:" + binaryIdentity;
    }

    private static boolean matchesTargetName(
        PsiElement identifier,
        KotlinCompilerSymbolExtractor.ExtractedSymbol target,
        Map<String, String> importAliases
    ) {
        if (identifier.getText().equals(target.name())) return true;
        return matchesAliasIdentity(identifier, target.identity(), importAliases);
    }

    private static String aliasKey(Path path, String alias) {
        return path + "\u0000" + alias;
    }

    private static void addUsage(
        PsiElement identifier,
        KotlinCompilerSymbolExtractor.ExtractedSymbol target,
        Set<String> identities,
        List<ExtractedUsage> usages
    ) {
        addUsage(identifier, target, identities, usages, PropertyAccess.NONE);
    }

    private static void addUsage(
        PsiElement identifier,
        KotlinCompilerSymbolExtractor.ExtractedSymbol target,
        Set<String> identities,
        List<ExtractedUsage> usages,
        PropertyAccess access
    ) {
        if (!(identifier.getContainingFile() instanceof KtFile)) throw failure("kotlin.usageLocationUnavailable");
        Path path = canonicalPath((KtFile) identifier.getContainingFile());
        int start = identifier.getTextRange().getStartOffset();
        int end = identifier.getTextRange().getEndOffset();
        String identity = path + "\u0000" + start + "\u0000" + end + "\u0000" + target.identity();
        if (!identities.add(identity)) return;
        if (usages.size() >= MAX_USAGES) throw failure("kotlin.usageLimitExceeded");
        usages.add(new ExtractedUsage(path.toString(), target.identity(), identifier.getText(), start, end, access));
    }

    private static void addExternalUsage(
        PsiElement identifier,
        String jvmBinaryName,
        Set<String> identities,
        List<ExtractedUsage> usages
    ) {
        if (!(identifier.getContainingFile() instanceof KtFile)) throw failure("kotlin.usageLocationUnavailable");
        Path path = canonicalPath((KtFile) identifier.getContainingFile());
        int start = identifier.getTextRange().getStartOffset();
        int end = identifier.getTextRange().getEndOffset();
        String targetIdentity = "external-jvm-type-v1:" + jvmBinaryName;
        String identity = path + "\u0000" + start + "\u0000" + end + "\u0000" + targetIdentity;
        if (!identities.add(identity)) return;
        if (usages.size() >= MAX_USAGES) throw failure("kotlin.usageLimitExceeded");
        usages.add(new ExtractedUsage(path.toString(), targetIdentity, identifier.getText(), start, end));
    }

    private static String externalCallableOwner(ClassId classId, DeserializedContainerSource container) {
        if (classId != null) return classId.isLocal() ? null : binaryName(classId);
        if (!(container instanceof JvmPackagePartSource)) return null;
        JvmPackagePartSource packagePart = (JvmPackagePartSource) container;
        JvmClassName owner = packagePart.getFacadeClassName();
        if (owner == null) owner = packagePart.getClassName();
        return owner.getInternalName().replace('/', '.');
    }

    private static void addExternalCallableUsage(
        PsiElement identifier,
        String jvmOwner,
        String callableName,
        String jvmDescriptor,
        Set<String> identities,
        List<ExtractedUsage> usages
    ) {
        addExternalCallableUsage(identifier, jvmOwner, callableName, jvmDescriptor, identities, usages, PropertyAccess.NONE);
    }

    private static void addExternalCallableUsage(
        PsiElement identifier,
        String jvmOwner,
        String callableName,
        String jvmDescriptor,
        Set<String> identities,
        List<ExtractedUsage> usages,
        PropertyAccess propertyAccess
    ) {
        if (!(identifier.getContainingFile() instanceof KtFile)) throw failure("kotlin.usageLocationUnavailable");
        Path path = canonicalPath((KtFile) identifier.getContainingFile());
        int start = identifier.getTextRange().getStartOffset();
        int end = identifier.getTextRange().getEndOffset();
        String targetIdentity = "external-jvm-callable-v1:" + jvmOwner + "#" + callableName + jvmDescriptor;
        String identity = path + "\u0000" + start + "\u0000" + end + "\u0000" + targetIdentity;
        if (!identities.add(identity)) return;
        if (usages.size() >= MAX_USAGES) throw failure("kotlin.usageLimitExceeded");
        usages.add(new ExtractedUsage(path.toString(), targetIdentity, identifier.getText(), start, end, propertyAccess));
    }

    /** Proves a direct static Java field by joining its FIR owner/name to a unique class image. */
    private static final class ExternalJavaFields {
        private static final int MAX_OWNERS = 64;
        private static final int MAX_CLASS_BYTES = 16 * 1024 * 1024;
        private static final int MAX_FIELDS = 4096;
        private static final String REFUSAL = "kotlin.usageExternalFieldUnsupported";
        private final Path jdkHome;
        private final List<Path> classpath;
        private final Map<String, Map<String, String>> known = new HashMap<>();

        ExternalJavaFields(Path jdkHome, List<Path> classpath) {
            this.jdkHome = jdkHome;
            this.classpath = classpath;
        }

        void collect(FirFieldSymbol symbol, PsiElement usage, Set<String> identities, List<ExtractedUsage> usages) {
            ClassId classId = symbol.getCallableId().getClassId();
            if (!(symbol.getFir() instanceof FirJavaField) || classId == null || classId.isLocal() ||
                !(usage instanceof KtSimpleNameExpression)) throw failure(REFUSAL);
            PsiElement identifier = ((KtSimpleNameExpression) usage).getReferencedNameElement();
            String name = symbol.getCallableId().getCallableName().asString();
            String owner = binaryName(classId);
            if (identifier == null || !name.equals(identifier.getText()) ||
                !name.matches("[A-Za-z_][A-Za-z_0-9]*") || !(identifier.getContainingFile() instanceof KtFile)) {
                throw failure(REFUSAL);
            }
            final String descriptor;
            try {
                Map<String, String> fields = known.get(owner);
                if (fields == null) {
                    if (known.size() >= MAX_OWNERS) throw failure(REFUSAL);
                    fields = declaredFields(owner);
                    known.put(owner, fields);
                }
                descriptor = fields.get(name);
            } catch (IOException | IllegalArgumentException | FileSystemNotFoundException error) {
                throw failure(REFUSAL);
            }
            if (descriptor == null) throw failure(REFUSAL);
            Path path = canonicalPath((KtFile) identifier.getContainingFile());
            int start = identifier.getTextRange().getStartOffset();
            int end = identifier.getTextRange().getEndOffset();
            String target = "external-jvm-field-v1:" + owner + "#" + name + ":" + descriptor;
            if (!identities.add(path + "\u0000" + start + "\u0000" + end + "\u0000" + target)) return;
            if (usages.size() >= MAX_USAGES) throw failure("kotlin.usageLimitExceeded");
            usages.add(new ExtractedUsage(path.toString(), target, identifier.getText(), start, end));
        }

        private Map<String, String> declaredFields(String owner) throws IOException {
            if (!owner.matches("[A-Za-z_][A-Za-z_0-9]*(?:[.$][A-Za-z_][A-Za-z_0-9]*)*") ||
                !Paths.get(System.getProperty("java.home")).toRealPath().equals(jdkHome.toRealPath())) throw failure(REFUSAL);
            String internal = owner.replace('.', '/');
            String relative = internal + ".class";
            byte[] found = null;
            Path modules = FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules");
            try (Stream<Path> children = Files.list(modules)) {
                for (Path module : (Iterable<Path>) children::iterator) {
                    Path entry = module.resolve(relative);
                    if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                        if (found != null) throw failure(REFUSAL);
                        try (InputStream stream = Files.newInputStream(entry)) { found = readClass(stream); }
                    }
                }
            }
            for (Path root : classpath) {
                if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                    Path entry = root.resolve(relative);
                    if (Files.notExists(entry, LinkOption.NOFOLLOW_LINKS)) continue;
                    if (found != null || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) ||
                        !entry.toRealPath().startsWith(root.toRealPath())) throw failure(REFUSAL);
                    try (InputStream stream = Files.newInputStream(entry, LinkOption.NOFOLLOW_LINKS)) {
                        found = readClass(stream);
                    }
                } else if (Files.isRegularFile(root, LinkOption.NOFOLLOW_LINKS)) {
                    try (JarFile jar = new JarFile(root.toFile(), false)) {
                        String versionPrefix = "META-INF/versions/";
                        try (Stream<JarEntry> entries = jar.stream()) {
                            long visibleImages = entries.filter(item -> {
                                String name = item.getName();
                                if (relative.equals(name)) return true;
                                if (!name.startsWith(versionPrefix)) return false;
                                int separator = name.indexOf('/', versionPrefix.length());
                                if (separator >= 0 && relative.equals(name.substring(separator + 1))) throw failure(REFUSAL);
                                return false;
                            }).limit(2).count();
                            if (visibleImages > 1) throw failure(REFUSAL);
                        }
                        JarEntry entry = jar.getJarEntry(relative);
                        if (entry == null) continue;
                        if (found != null) throw failure(REFUSAL);
                        try (InputStream stream = jar.getInputStream(entry)) { found = readClass(stream); }
                    }
                } else throw failure(REFUSAL);
            }
            if (found == null) throw failure(REFUSAL);
            ClassReader reader = new ClassReader(found);
            if (!internal.equals(reader.getClassName())) throw failure(REFUSAL);
            Map<String, String> fields = new HashMap<>();
            Set<String> seen = new HashSet<>();
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                    if (seen.size() >= MAX_FIELDS) throw failure(REFUSAL);
                    if (!seen.add(name)) {
                        fields.remove(name);
                    } else if ((access & Opcodes.ACC_STATIC) != 0 && (access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_ENUM)) == 0) {
                        fields.put(name, descriptor);
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return fields;
        }

        private static byte[] readClass(InputStream stream) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = stream.read(buffer)) != -1) {
                if (bytes.size() + read > MAX_CLASS_BYTES) throw failure(REFUSAL);
                bytes.write(buffer, 0, read);
            }
            if (bytes.size() == 0) throw failure(REFUSAL);
            return bytes.toByteArray();
        }
    }

    private static String propertyGetterDescriptor(FirProperty property) {
        StringBuilder descriptor = new StringBuilder("(");
        property.getContextReceivers().forEach(receiver ->
            descriptor.append(jvmTypeDescriptor(receiver.getTypeRef()))
        );
        FirReceiverParameter extensionReceiver = property.getReceiverParameter();
        if (extensionReceiver != null) descriptor.append(jvmTypeDescriptor(extensionReceiver.getTypeRef()));
        return descriptor.append(')').append(jvmTypeDescriptor(property.getReturnTypeRef())).toString();
    }

    private static String jvmTypeDescriptor(FirTypeRef typeRef) {
        if (!(typeRef instanceof FirResolvedTypeRef)) throw failure("kotlin.usageCallableDescriptorUnavailable");
        Function1<FirTypeRef, ConeKotlinType> resolver = candidate ->
            candidate instanceof FirResolvedTypeRef ? ((FirResolvedTypeRef) candidate).getType() : null;
        String descriptor = SignatureUtilsKt.computeJvmDescriptorRepresentation(
            ((FirResolvedTypeRef) typeRef).getType(), resolver
        );
        if (descriptor == null || descriptor.isEmpty()) throw failure("kotlin.usageCallableDescriptorUnavailable");
        return descriptor.replace('.', '$');
    }

    private static String jvmDescriptor(FirFunction function, String jvmName) {
        Function1<FirTypeRef, ConeKotlinType> resolver = typeRef ->
            typeRef instanceof FirResolvedTypeRef ? ((FirResolvedTypeRef) typeRef).getType() : null;
        String signature = SignatureUtilsKt.computeJvmDescriptor(function, jvmName, true, resolver);
        if (signature != null) signature = signature.replace('.', '$');
        if (signature == null || !signature.startsWith(jvmName + "(")) {
            throw failure("kotlin.usageCallableDescriptorUnavailable");
        }
        String descriptor = signature.substring(jvmName.length());
        StringBuilder leadingReceivers = new StringBuilder();
        function.getContextReceivers().forEach(receiver ->
            leadingReceivers.append(jvmTypeDescriptor(receiver.getTypeRef()))
        );
        FirReceiverParameter extensionReceiver = function.getReceiverParameter();
        if (extensionReceiver != null) leadingReceivers.append(jvmTypeDescriptor(extensionReceiver.getTypeRef()));
        return leadingReceivers.length() == 0 ? descriptor :
            "(" + leadingReceivers + descriptor.substring(1);
    }

    private static KtConstructor<?> sourceConstructor(PsiElement source) {
        KtConstructor<?> constructor = source instanceof KtConstructor
            ? (KtConstructor<?>) source : parent(source, KtConstructor.class);
        if (constructor != null) return constructor;
        KtClass klass = source instanceof KtClass ? (KtClass) source : parent(source, KtClass.class);
        return klass == null ? null : klass.getPrimaryConstructor();
    }

    private static PsiElement constructorIdentifier(KtConstructor<?> constructor) {
        PsiElement keyword = constructor.getConstructorKeyword();
        if (keyword != null) return keyword;
        return constructor.getValueParameterList() == null
            ? null : constructor.getValueParameterList().getLeftParenthesis();
    }

    private static String typeKind(KtClassOrObject type) {
        if (!(type instanceof KtClass)) return "OBJECT";
        KtClass klass = (KtClass) type;
        if (klass.isAnnotation()) return "ANNOTATION";
        if (klass.isInterface()) return "INTERFACE";
        if (klass.isEnum()) return "ENUM";
        return "CLASS";
    }

    private static KtClassOrObject targetType(PsiElement target) {
        if (target instanceof KtClassOrObject) return (KtClassOrObject) target;
        if (target instanceof KtConstructor) return ((KtConstructor<?>) target).getContainingClassOrObject();
        return null;
    }

    private static PsiElement typeIdentifier(KtClassOrObject type) {
        PsiElement identifier = type.getNameIdentifier();
        if (identifier == null && type instanceof KtObjectDeclaration && ((KtObjectDeclaration) type).isCompanion()) {
            identifier = ((KtObjectDeclaration) type).getObjectKeyword();
        }
        return identifier;
    }

    private static PsiElement typeIdentifier(PsiElement source) {
        if (source instanceof KtNameReferenceExpression) {
            return ((KtNameReferenceExpression) source).getReferencedNameElement();
        }
        if (source instanceof KtTypeReference) {
            return typeIdentifier(((KtTypeReference) source).getTypeElement());
        }
        if (source instanceof KtNullableType) {
            return typeIdentifier(((KtNullableType) source).getInnerType());
        }
        if (source instanceof KtUserType) {
            KtSimpleNameExpression reference = ((KtUserType) source).getReferenceExpression();
            return reference == null ? null : reference.getReferencedNameElement();
        }
        if (source instanceof KtDotQualifiedExpression) {
            return typeIdentifier(((KtDotQualifiedExpression) source).getSelectorExpression());
        }
        if (source instanceof KtImportDirective) {
            return typeIdentifier(((KtImportDirective) source).getImportedReference());
        }
        return null;
    }

    private static String binaryName(ClassId classId) {
        StringBuilder result = new StringBuilder();
        if (!classId.getPackageFqName().isRoot()) result.append(classId.getPackageFqName().asString()).append('.');
        boolean first = true;
        for (Name segment : classId.getRelativeClassName().pathSegments()) {
            if (!first) result.append('$');
            result.append(segment.asString());
            first = false;
        }
        return result.toString();
    }

    private static Path canonicalPath(KtFile file) {
        try {
            return Paths.get(file.getVirtualFilePath()).toAbsolutePath().normalize().toRealPath();
        } catch (Exception problem) {
            throw failure("kotlin.usagePathInvalid");
        }
    }

    private static String declarationKey(Path path, int startOffset) {
        try {
            return path.toAbsolutePath().normalize().toRealPath() + "\u0000" + startOffset;
        } catch (Exception problem) {
            throw failure("kotlin.usagePathInvalid");
        }
    }

    private static String declarationTargetKey(Path path, int startOffset, String kind) {
        return declarationKey(path, startOffset) + "\u0000" + kind;
    }

    private static <T extends PsiElement> T parent(PsiElement start, Class<T> type) {
        PsiElement current = start.getParent();
        while (current != null) {
            if (type.isInstance(current)) return type.cast(current);
            current = current.getParent();
        }
        return null;
    }

    private static KotlinCompilerSymbolExtractor.SymbolExtractionException failure(String code) {
        return new KotlinCompilerSymbolExtractor.SymbolExtractionException(code);
    }

    enum PropertyAccess { NONE, READ, WRITE, READ_WRITE, UNSUPPORTED }

    static final class ExtractedUsage {
        private final String path;
        private final String targetIdentity;
        private final String selectionText;
        private final int startOffset;
        private final int endOffset;

        private final PropertyAccess propertyAccess;

        private ExtractedUsage(String path, String targetIdentity, String selectionText, int startOffset, int endOffset) {
            this(path, targetIdentity, selectionText, startOffset, endOffset, PropertyAccess.NONE);
        }

        private ExtractedUsage(
            String path, String targetIdentity, String selectionText, int startOffset, int endOffset, PropertyAccess propertyAccess
        ) {
            this.propertyAccess = propertyAccess;
            this.path = path;
            this.targetIdentity = targetIdentity;
            this.selectionText = selectionText;
            this.startOffset = startOffset;
            this.endOffset = endOffset;
        }

        String path() { return path; }
        String targetIdentity() { return targetIdentity; }
        String selectionText() { return selectionText; }
        int startOffset() { return startOffset; }
        int endOffset() { return endOffset; }
        PropertyAccess propertyAccess() { return propertyAccess; }
    }
}
