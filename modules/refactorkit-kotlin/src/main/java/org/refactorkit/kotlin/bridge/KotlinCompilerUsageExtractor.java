package org.refactorkit.kotlin.bridge;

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
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange;
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileManager;
import org.jetbrains.kotlin.com.intellij.psi.PsiElement;
import org.jetbrains.kotlin.com.intellij.psi.PsiComment;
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
import org.jetbrains.kotlin.fir.declarations.FirCallableDeclaration;
import org.jetbrains.kotlin.fir.declarations.FirFunction;
import org.jetbrains.kotlin.fir.ClassMembersKt;
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin;
import org.jetbrains.kotlin.fir.declarations.FirSimpleFunction;
import org.jetbrains.kotlin.fir.declarations.FirProperty;
import org.jetbrains.kotlin.fir.declarations.FirVariable;
import org.jetbrains.kotlin.fir.declarations.FirReceiverParameter;
import org.jetbrains.kotlin.fir.declarations.FirRegularClass;
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase;
import org.jetbrains.kotlin.fir.declarations.FirResolvedImport;
import org.jetbrains.kotlin.fir.resolve.providers.FirSymbolProvider;
import org.jetbrains.kotlin.fir.resolve.providers.FirSymbolProviderKt;
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol;
import org.jetbrains.kotlin.fir.declarations.FirTypeParameter;
import org.jetbrains.kotlin.fir.declarations.FirTypeParameterRef;
import org.jetbrains.kotlin.fir.expressions.FirDesugaredAssignmentValueReferenceExpression;
import org.jetbrains.kotlin.fir.declarations.FirValueParameter;
import org.jetbrains.kotlin.fir.expressions.FirComponentCall;
import org.jetbrains.kotlin.fir.expressions.FirExpression;
import org.jetbrains.kotlin.fir.expressions.FirReturnExpression;
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression;
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression;
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression;
import org.jetbrains.kotlin.fir.expressions.FirWrappedArgumentExpression;
import org.jetbrains.kotlin.fir.expressions.FirCall;
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess;
import org.jetbrains.kotlin.fir.expressions.FirDelegatedConstructorCall;
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall;
import org.jetbrains.kotlin.fir.expressions.FirGetClassCall;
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
import org.jetbrains.kotlin.fir.java.declarations.FirJavaField;
import org.jetbrains.kotlin.fir.declarations.synthetic.FirSyntheticProperty;
import org.jetbrains.kotlin.fir.references.FirResolvedCallableReference;
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference;
import org.jetbrains.kotlin.fir.diagnostics.FirDiagnosticHolder;
import org.jetbrains.kotlin.AbstractKtSourceElement;
import org.jetbrains.kotlin.diagnostics.DiagnosticContext;
import org.jetbrains.kotlin.diagnostics.KtDiagnostic;
import org.jetbrains.kotlin.diagnostics.impl.BaseDiagnosticsCollector;
import org.jetbrains.kotlin.diagnostics.impl.PendingDiagnosticsCollectorWithSuppress;
import org.jetbrains.kotlin.fir.resolve.calls.AbstractCallCandidate;
import org.jetbrains.kotlin.fir.resolve.calls.AbstractCandidate;
import org.jetbrains.kotlin.fir.resolve.diagnostics.ConeAmbiguityError;
import org.jetbrains.kotlin.fir.resolve.diagnostics.ConeDiagnosticWithCandidates;
import org.jetbrains.kotlin.resolve.calls.tower.CandidateApplicability;
import org.jetbrains.kotlin.fir.references.FirReference;
import org.jetbrains.kotlin.fir.resolve.LookupTagUtilsKt;
import org.jetbrains.kotlin.fir.types.AbbreviatedTypeAttributeKt;
import org.jetbrains.kotlin.fir.types.ArrayUtilsKt;
import org.jetbrains.kotlin.fir.types.ConeClassLikeType;
import org.jetbrains.kotlin.fir.types.ConeDefinitelyNotNullType;
import org.jetbrains.kotlin.fir.types.ConeFlexibleType;
import org.jetbrains.kotlin.fir.types.ConeKotlinType;
import org.jetbrains.kotlin.fir.types.ConeNullability;
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection;
import org.jetbrains.kotlin.fir.types.ProjectionKind;
import org.jetbrains.kotlin.fir.types.ConeTypeParameterType;
import org.jetbrains.kotlin.fir.types.ConeTypeProjection;
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef;
import org.jetbrains.kotlin.fir.types.FirTypeRef;
import org.jetbrains.kotlin.fir.types.FunctionalTypeUtilsKt;
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol;
import org.jetbrains.kotlin.fir.declarations.FirConstructor;
import org.jetbrains.kotlin.fir.declarations.FirTypeAlias;
import org.jetbrains.kotlin.psi.KtTypeAlias;
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol;
import org.jetbrains.kotlin.fir.scopes.impl.TypeAliasConstructorsSubstitutingScopeKt;
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirEnumEntrySymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirFieldSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirSyntheticPropertyAccessorSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirSyntheticPropertySymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol;
import org.jetbrains.kotlin.fir.resolve.ScopeSession;
import org.jetbrains.kotlin.fir.resolve.ScopeUtilsKt;
import org.jetbrains.kotlin.fir.resolve.calls.FirSyntheticPropertiesScope;
import org.jetbrains.kotlin.fir.resolve.transformers.ReturnTypeCalculatorForFullBodyResolve;
import org.jetbrains.kotlin.fir.scopes.CallableCopyTypeCalculator;
import org.jetbrains.kotlin.fir.scopes.FirContainingNamesAwareScope;
import org.jetbrains.kotlin.fir.scopes.FirScope;
import org.jetbrains.kotlin.fir.scopes.FirTypeScope;
import kotlin.Unit;
import org.jetbrains.kotlin.fir.expressions.FirAnnotation;
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression;
import org.jetbrains.kotlin.fir.java.declarations.FirJavaMethod;
import org.jetbrains.kotlin.fir.java.declarations.FirJavaConstructor;
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirTypeAliasSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirTypeParameterSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirValueParameterSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirVariableSymbol;
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid;
import org.jetbrains.kotlin.descriptors.ClassKind;
import org.jetbrains.kotlin.descriptors.Modality;
import org.jetbrains.kotlin.name.CallableId;
import org.jetbrains.kotlin.name.ClassId;
import org.jetbrains.kotlin.name.FqName;
import org.jetbrains.kotlin.name.Name;
import org.jetbrains.kotlin.load.java.JvmAbi;
import org.jetbrains.kotlin.lexer.KtTokens;
import org.jetbrains.kotlin.load.kotlin.JvmPackagePartSource;
import org.jetbrains.kotlin.load.kotlin.KotlinJvmBinarySourceElement;
import org.jetbrains.kotlin.load.kotlin.KotlinJvmBinaryClass;
import org.jetbrains.kotlin.resolve.jvm.JvmClassName;
import org.jetbrains.kotlin.serialization.deserialization.descriptors.DeserializedContainerSource;
import org.jetbrains.kotlin.psi.KtBinaryExpression;
import org.jetbrains.kotlin.psi.KtConstantExpression;
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration;
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry;
import org.jetbrains.kotlin.psi.KtElement;
import org.jetbrains.kotlin.psi.KtExpression;
import org.jetbrains.kotlin.psi.KtParenthesizedExpression;
import org.jetbrains.kotlin.psi.KtBlockExpression;
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtClassLiteralExpression;
import org.jetbrains.kotlin.psi.KtClassOrObject;
import org.jetbrains.kotlin.psi.KtConstructorDelegationCall;
import org.jetbrains.kotlin.psi.KtConstructor;
import org.jetbrains.kotlin.psi.KtDeclaration;
import org.jetbrains.kotlin.psi.KtDeclarationWithBody;
import org.jetbrains.kotlin.psi.KtNamedDeclaration;
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression;
import org.jetbrains.kotlin.psi.KtWhenExpression;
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
import org.jetbrains.kotlin.psi.KtParameterList;
import org.jetbrains.kotlin.psi.KtProperty;
import org.jetbrains.kotlin.psi.KtPropertyAccessor;
import org.jetbrains.kotlin.psi.KtReturnExpression;
import org.jetbrains.kotlin.psi.KtQualifiedExpression;
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression;
import org.jetbrains.kotlin.psi.KtUnaryExpression;
import org.jetbrains.kotlin.psi.KtSimpleNameExpression;
import org.jetbrains.kotlin.psi.KtTypeProjection;
import org.jetbrains.kotlin.psi.KtTypeReference;
import org.jetbrains.kotlin.psi.KtTypeParameter;
import org.jetbrains.kotlin.psi.KtTypeParameterListOwner;
import org.jetbrains.kotlin.psi.KtUserType;
import org.jetbrains.kotlin.psi.KtLambdaArgument;
import org.jetbrains.kotlin.psi.KtLambdaExpression;
import org.jetbrains.kotlin.psi.KtValueArgument;
import org.jetbrains.kotlin.psi.KtValueArgumentList;
import org.jetbrains.org.objectweb.asm.ClassReader;
import org.jetbrains.org.objectweb.asm.ClassVisitor;
import org.jetbrains.org.objectweb.asm.FieldVisitor;
import org.jetbrains.org.objectweb.asm.Opcodes;
import org.jetbrains.org.objectweb.asm.Type;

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
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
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
        Path friendPath,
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
            ResolvedFir analysis = resolveFir(disposable, sources, Collections.emptyList(), jdkHome, classpath, jvmTarget, friendPath, false);
            KotlinCoreEnvironment environment = analysis.environment;
            FirResult result = analysis.result;
            if (result == null) throw failure("kotlin.usageFirResolutionFailed");
            if (Boolean.getBoolean("refactorkit.kotlin.captureLocalVariables")) {
                collectLocalTargets(environment.getSourceFiles(), sources, symbols, declarationTargets);
            }

            final List<ExtractedUsage> usages = new ArrayList<ExtractedUsage>();
            final CallableReferences callableReferences = new CallableReferences(environment.getSourceFiles(), friendPath);
            final Map<PsiElement, String> initializerArithmetic = Boolean.getBoolean("refactorkit.kotlin.captureInitializerExpressions")
                ? new HashMap<PsiElement, String>() : null;
            final Set<String> identities = new HashSet<String>();
            final String navigation = System.getProperty("refactorkit.kotlin.savedNavigation", "");
            final boolean captureHierarchy = "hierarchy".equals(navigation);
            final boolean captureImplementations = "implementations".equals(navigation);
            final boolean captureCalls = "calls".equals(navigation);
            final List<SignatureCall> signatures = "signatureHelp".equals(navigation) ? new ArrayList<>() : null;
            final String signaturePath = System.getProperty("refactorkit.kotlin.signaturePath");
            final int signatureFocus = Integer.getInteger("refactorkit.kotlin.signatureFocus", -1);
            final List<SignatureCall> focusedSignatures = signatureFocus >= 0 ? new ArrayList<>() : null;
            final boolean parameterHintsOnly = Boolean.getBoolean("refactorkit.kotlin.parameterHintsOnly");
            int jarCount = Integer.getInteger("refactorkit.kotlin.parameterHintDependencyCount", 0);
            final JavaBinaryParameterNames javaBinaryParameters = parameterHintsOnly && jarCount > 0 && jarCount <= classpath.size()
                ? JavaBinaryParameterNames.create(classpath, jarCount) : null;
            final int hintStart = Integer.getInteger("refactorkit.kotlin.parameterHintStart", -1);
            final int hintEnd = Integer.getInteger("refactorkit.kotlin.parameterHintEnd", -1);
            final TextRange hintWindow = hintStart >= 0 && hintEnd >= hintStart ? new TextRange(hintStart, hintEnd) : null;
            final InferredTypeHints inferredTypeHints = parameterHintsOnly && hintWindow != null
                ? new InferredTypeHints(signaturePath, hintWindow) : null;
            final List<SignatureCall> binarySignatures = signatures == null || parameterHintsOnly ? null : new ArrayList<>();
            final Map<String, String> declarationSignatures = signatures == null || parameterHintsOnly
                ? null : new LinkedHashMap<>();
            final ValueHoverCapture valueHover = ValueHoverCapture.requested(environment.getSourceFiles(), result.getOutputs().get(0).getSession());
            final boolean sourceOutline = Boolean.getBoolean("refactorkit.kotlin.sourceOutline");
            final boolean javaDependencyNavigation = Boolean.getBoolean("refactorkit.kotlin.javaDependencyNavigation");
            final boolean captureImportBindings = Boolean.getBoolean("refactorkit.kotlin.captureImportBindings");
            final ExternalJavaFields externalFields = Boolean.getBoolean("refactorkit.kotlin.captureExternalJavaFields")
                ? new ExternalJavaFields(jdkHome, classpath, javaDependencyNavigation, captureImportBindings) : null;
            final Map<FirTypeParameterSymbol, KotlinCompilerSymbolExtractor.ExtractedSymbol> typeParameters =
                new HashMap<FirTypeParameterSymbol, KotlinCompilerSymbolExtractor.ExtractedSymbol>();
            final Map<String, String> importAliases = new HashMap<String, String>();
            final boolean propertyNavigation = Boolean.getBoolean("refactorkit.kotlin.propertyNavigation");
            final boolean objectAliasNavigation = Boolean.getBoolean("refactorkit.kotlin.objectAliasNavigation");
            final Map<String, FqName> topLevelImportAliases =
                sourceOutline || propertyNavigation || captureImportBindings || valueHover != null ? new HashMap<>() : null;
            final boolean[] seenBoundedTypealias = { false };
            boolean allowFunctionTypeAliases = Boolean.getBoolean("refactorkit.kotlin.allowFunctionTypeAliases");
            final FirSession usageSession = result.getOutputs().get(0).getSession();
            final ScopeSession usageScopes = result.getOutputs().get(0).getScopeSession();
            final FirSymbolProvider importProvider = topLevelImportAliases == null ? null :
                FirSymbolProviderKt.getSymbolProvider(usageSession);
            Map<PsiElement, Set<FirPropertySymbol>> readWriteProperties = new HashMap<PsiElement, Set<FirPropertySymbol>>();
            Map<PsiElement, Set<FirPropertySymbol>> assignmentCallReads = new HashMap<>();
            Map<PsiElement, int[]> propertyUpdates = initializerArithmetic == null ? null : new HashMap<>();
            Map<String, int[][]> inlineCalls = new HashMap<>();
            Map<String, int[][]> reorderCalls = initializerArithmetic == null ? null : new HashMap<>();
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
                    collectReadWriteProperty(assignment, readWriteProperties, propertyUpdates, captureImportBindings,
                        declarationTargets, identities, usages);
                    assignment.acceptChildren(this);
                }
                @Override public void visitFunctionCall(FirFunctionCall call) {
                    if (captureImportBindings) {
                        collectAssignmentCallRead(call, declarationTargets, identities, usages, assignmentCallReads);
                    }
                    call.acceptChildren(this);
                }
                @Override public void visitResolvedImport(FirResolvedImport resolvedImport) {
                    if (valueHover != null) valueHover.typeAliasImport(resolvedImport, usageSession);
                    collectImportAlias(resolvedImport, typeTargets, importAliases, topLevelImportAliases,
                        signatures != null ? usageSession : null, identities, usages);
                    if (valueHover != null) valueHover.importAlias(resolvedImport, usageSession, usageScopes);
                    resolvedImport.acceptChildren(this);
                }
            };
            for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
                for (org.jetbrains.kotlin.fir.declarations.FirFile file : output.getFir()) file.accept(declarationEvidenceVisitor);
            }
            Set<FirReference> assignmentTargets = new HashSet<FirReference>();
            Map<KtReturnExpression, Set<PsiElement>> returnTargets = initializerArithmetic == null ? null : new HashMap<>();
            FirVisitorVoid visitor = new FirVisitorVoid() {
                @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
                @Override public Object visitElement(FirElement element, Object ignored) {
                    visitElement(element);
                    return null;
                }
                @Override public void visitReturnExpression(FirReturnExpression expression) {
                    if (returnTargets != null && expression.getSource() instanceof KtPsiSourceElement &&
                        ((KtPsiSourceElement) expression.getSource()).getPsi() instanceof KtReturnExpression &&
                        expression.getTarget().getLabeledElement().getSource() instanceof KtPsiSourceElement) {
                        KtReturnExpression source = (KtReturnExpression) ((KtPsiSourceElement) expression.getSource()).getPsi();
                        PsiElement target = ((KtPsiSourceElement) expression.getTarget().getLabeledElement().getSource()).getPsi();
                        returnTargets.computeIfAbsent(source, ignored -> new HashSet<>()).add(target);
                    }
                    expression.acceptChildren(this);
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
                @Override public void visitProperty(FirProperty property) {
                    if (valueHover != null) valueHover.declaration(property);
                    if (inferredTypeHints != null) inferredTypeHints.collect(property);
                    property.acceptChildren(this);
                }
                @Override public void visitValueParameter(FirValueParameter parameter) {
                    if (valueHover != null) valueHover.declaration(parameter);
                    if (inferredTypeHints != null) inferredTypeHints.collect(parameter);
                    parameter.acceptChildren(this);
                }
                @Override public void visitResolvedNamedReference(FirResolvedNamedReference reference) {
                    if (sourceOutline && (reference.getResolvedSymbol() instanceof FirFieldSymbol ||
                        reference.getResolvedSymbol() instanceof FirEnumEntrySymbol)) {
                        // Only Kotlin declarations represented in the catalogue can produce outline references.
                        reference.acceptChildren(this);
                        return;
                    }
                    boolean completionField = false;
                    if (valueHover != null) {
                        valueHover.reference(reference);
                        completionField = valueHover.javaFieldCompletion(reference);
                    }
                    callableReferences.record(reference, declarationTargets, topLevelImportAliases);
                    if (valueHover != null) valueHover.typeAliasConstructorReference(reference, topLevelImportAliases);
                    boolean objectAlias = valueHover != null && valueHover.provesObjectMemberAlias(reference);
                    // Cursor assistance can use alias bindings even when the source declaration is unavailable.
                    boolean skipAliasProperty = objectAlias && reference.getResolvedSymbol() instanceof FirPropertySymbol &&
                        (!objectAliasNavigation || !(reference.getResolvedSymbol().getSource() instanceof KtPsiSourceElement));
                    if (!skipAliasProperty && (!completionField || externalFields != null)) {
                        collectNamedReference(reference, declarationTargets, importAliases, topLevelImportAliases, identities, usages,
                            externalFields, javaDependencyNavigation, assignmentTargets.contains(reference), readWriteProperties,
                            assignmentCallReads, objectAliasNavigation && objectAlias, propertyUpdates, friendPath);
                    }
                    reference.acceptChildren(this);
                }
                @Override public void visitResolvedCallableReference(FirResolvedCallableReference reference) {
                    callableReferences.record(reference, declarationTargets, topLevelImportAliases);
                    if (valueHover != null) valueHover.typeAliasConstructorReference(reference, topLevelImportAliases);
                    reference.acceptChildren(this);
                }
                @Override public void visitSimpleFunction(FirSimpleFunction function) {
                    if (inferredTypeHints != null) inferredTypeHints.collect(function);
                    if (returnTargets != null) collectInferredIntegerReturn(function, declarationTargets);
                    if (valueHover != null) valueHover.lexicalFunction(function);
                    if (declarationSignatures != null && declarationSignatures.size() < 512) {
                        collectDeclarationSignature(function, declarationTargets, declarationSignatures, signaturePath);
                    }
                    function.acceptChildren(this);
                }
                @Override public void visitImplicitInvokeCall(FirImplicitInvokeCall call) {
                    if (reorderCalls != null) collectImmediateConstructorInvocation(call, declarationTargets, reorderCalls, identities, usages);
                    call.acceptChildren(this);
                }
                @Override public void visitDelegatedConstructorCall(FirDelegatedConstructorCall call) {
                    if (reorderCalls != null) collectConstructorDelegation(call, declarationTargets, reorderCalls, identities, usages);
                    call.acceptChildren(this);
                }
                @Override public void visitPropertyAccessExpression(FirPropertyAccessExpression access) {
                    if (valueHover != null) valueHover.typeDefinition(access, access.getConeTypeOrNull(), 0, usageSession, typeTargets);
                    access.acceptChildren(this);
                }
                @Override public void visitSmartCastExpression(FirSmartCastExpression cast) {
                    if (valueHover != null && cast.getOriginalExpression() instanceof FirQualifiedAccessExpression) {
                        valueHover.typeDefinition((FirQualifiedAccessExpression) cast.getOriginalExpression(),
                            cast.isStable() ? cast.getConeTypeOrNull() : null, 1, usageSession, typeTargets);
                    }
                    cast.acceptChildren(this);
                }
                @Override public void visitFunctionCall(FirFunctionCall call) {
                    if (valueHover != null) {
                        valueHover.typeDefinition(call, call.getConeTypeOrNull(), 0, usageSession, typeTargets);
                        valueHover.receiverCatalogue(call, usageSession, usageScopes);
                        valueHover.lexicalCall(call);
                        valueHover.typeAliasConstructor(call, topLevelImportAliases);
                    }
                    collectNamedArguments(call, declarationTargets, identities, usages);
                    collectIntegerCalls(call, declarationTargets, inlineCalls, reorderCalls);
                    if (!objectAliasNavigation || valueHover == null ||
                        !(call.getCalleeReference() instanceof FirResolvedNamedReference) ||
                        !valueHover.provesObjectMemberAlias((FirResolvedNamedReference) call.getCalleeReference())) {
                        collectImplicitFunctionBinding(call, declarationTargets, identities, usages);
                    }
                    if (captureCalls) collectCallSite(call, declarationTargets, identities, usages);
                    if (signatures != null && (signatures.size() < 512 ||
                            (focusedSignatures != null && focusedSignatures.size() < 512))) {
                        SignatureCall signature = signatureCall(
                            call, declarationTargets, typeTargets, identities, usages, usageSession, usageScopes, friendPath,
                            signaturePath, parameterHintsOnly, javaBinaryParameters, hintWindow, signatureFocus, signatures.size() >= 512);
                        if (signature != null) {
                            if (signature.focused && focusedSignatures != null && focusedSignatures.size() < 512) {
                                focusedSignatures.add(signature);
                            } else if (signature.origin == SignatureOrigin.KOTLIN_BINARY && !parameterHintsOnly) {
                                if (binarySignatures != null && binarySignatures.size() < 512) binarySignatures.add(signature);
                            } else if (signatures.size() < 512) {
                                signatures.add(signature);
                            }
                        }
                    }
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
                @Override public void visitTypeAlias(FirTypeAlias alias) {
                    if (signatures != null) collectConstructorAlias(alias, typeTargets, identities, usages);
                    if (valueHover != null) valueHover.typeAliasDeclaration(alias);
                    alias.acceptChildren(this);
                }
                @Override public void visitResolvedTypeRef(FirResolvedTypeRef typeRef) {
                    if (valueHover != null) valueHover.typeAliasUse(typeRef, usageSession, importAliases);
                    collectTypeReference(typeRef, typeTargets, typeParameters, importAliases, identities, usages,
                        usageSession, seenBoundedTypealias, signatures != null, allowFunctionTypeAliases);
                    if (captureImportBindings && typeRef.getSource() instanceof KtPsiSourceElement) {
                        collectImportTypeArguments(typeRef.getType(), ((KtPsiSourceElement) typeRef.getSource()).getPsi(),
                            typeTargets, importAliases, identities, usages, 0);
                    }
                    typeRef.acceptChildren(this);
                }
                @Override public void visitResolvedQualifier(FirResolvedQualifier qualifier) {
                    collectQualifier(qualifier, declarationTargets, importAliases, identities, usages, usageSession, seenBoundedTypealias);
                    qualifier.acceptChildren(this);
                }
                @Override public void visitResolvedImport(FirResolvedImport resolvedImport) {
                    if (!propertyNavigation ||
                        !collectPropertyImport(resolvedImport, importProvider, declarationTargets, identities, usages)) {
                        collectImport(resolvedImport, typeTargets, identities, usages);
                    }
                    resolvedImport.acceptChildren(this);
                }
            };
            for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
                for (org.jetbrains.kotlin.fir.declarations.FirFile file : output.getFir()) file.accept(visitor);
            }
            if (returnTargets != null) {
                collectBlockReturnValues(environment.getSourceFiles(), declarationTargets, returnTargets);
            }
            if (initializerArithmetic != null) {
                collectInitializerExpressions(environment.getSourceFiles(), initializerArithmetic, usages);
                collectPureIntExpressions(initializerArithmetic, usages);
            }
            // A bounded typealias usage (a typealias that the callable identity depends on but whose
            // expansion chain is not excessive) makes the file unsupported: kotlin.usageTypeAliasUnsupported.
            // Excessive typealias traversal throws kotlin.usageTypeDepthLimitExceeded earlier.
            TypeAliasDefinition alias = valueHover == null || valueHover.typeAliasAmbiguous
                ? null : valueHover.selectedTypeAlias;
            if (seenBoundedTypealias[0] && alias == null && (valueHover == null || !valueHover.captureTypeAliasBindings)) {
                throw failure("kotlin.usageTypeAliasUnsupported");
            }
            if (propertyNavigation) callableReferences.appendPropertyUsages(symbols, identities, usages);
            for (ExtractedUsage usage : usages) {
                int[][] proof = inlineCalls.get(usage.inlineCallKey());
                if (proof != null && proof.length > 1) usage.integerInlineCall = proof;
                int[][] reordered = reorderCalls == null ? null : reorderCalls.get(usage.inlineCallKey());
                if (reordered != null && reordered.length > 0) usage.parameterReorderCall = reordered;
            }
            usages.sort(Comparator.comparing(ExtractedUsage::path)
                .thenComparingInt(ExtractedUsage::startOffset)
                .thenComparing(ExtractedUsage::targetIdentity));
            if (focusedSignatures != null && !focusedSignatures.isEmpty()) {
                int available = Math.min(512 - focusedSignatures.size(), signatures.size());
                focusedSignatures.addAll(signatures.subList(0, available));
                signatures.clear();
                signatures.addAll(focusedSignatures);
            }
            if (binarySignatures != null) {
                int available = Math.min(512 - signatures.size(), binarySignatures.size());
                signatures.addAll(binarySignatures.subList(0, available));
            }
            Map<String, List<int[]>> ordinaryComments = Boolean.getBoolean("refactorkit.kotlin.ordinaryCommentRanges")
                ? ordinaryCommentRanges(environment.getSourceFiles()) : null;
            return new UsageProof(usages, callableReferences.evidence(), signatures, declarationSignatures, ordinaryComments,
                importDirectiveRanges(environment.getSourceFiles()),
                valueHover == null ? null : valueHover.uniqueHover(),
                valueHover == null || valueHover.typeDefinitionAmbiguous ? null : valueHover.typeDefinitionTarget, alias,
                alias == null ? null : valueHover.selectedTypeAliasReferences(),
                valueHover == null ? null : valueHover.typeAliasBindings(),
                valueHover == null ? null : valueHover.receiverCandidates,
                valueHover == null ? null : valueHover.lexicalNames(),
                valueHover == null ? null : valueHover.lexicalFunctionCandidates(),
                valueHover == null ? null : valueHover.uniqueLexicalCall(),
                inferredTypeHints == null ? null : inferredTypeHints.items());
        } catch (KotlinCompilerSymbolExtractor.SymbolExtractionException problem) {
            throw problem;
        } catch (Throwable problem) {
            throw failure("kotlin.usageExtractionFailed");
        } finally {
            Disposer.dispose(disposable);
        }
    }

    private static ResolvedFir resolveFir(
        Disposable disposable, List<Path> sources, List<Path> javaSources, Path jdkHome,
        List<Path> classpath, String jvmTarget, Path friendPath, boolean retainErrors
    ) {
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
        for (Path source : javaSources) JvmContentRootsKt.addJavaSourceRoot(configuration, source.toFile());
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
        PendingDiagnosticsCollectorWithSuppress diagnostics =
            FirKotlinToJvmBytecodeCompiler.INSTANCE.createPendingReporter(MessageCollector.Companion.getNONE());
        FirResult result = FirKotlinToJvmBytecodeCompiler.INSTANCE.runFrontend(
            context,
            environment.getSourceFiles(),
            retainErrors ? new FrontendEvidenceDiagnostics(diagnostics) : diagnostics,
            "refactorkit-usages",
            friendPath == null ? Collections.emptyList() : Collections.singletonList(friendPath.toString())
        );
        return new ResolvedFir(environment, result);
    }

    private static final class ResolvedFir {
        final KotlinCoreEnvironment environment;
        final FirResult result;

        ResolvedFir(KotlinCoreEnvironment environment, FirResult result) {
            this.environment = environment;
            this.result = result;
        }
    }

    /** Keeps FIR for candidate discovery after the ordinary compiler has reported an error. */
    private static final class FrontendEvidenceDiagnostics extends BaseDiagnosticsCollector {
        private final PendingDiagnosticsCollectorWithSuppress diagnostics;

        FrontendEvidenceDiagnostics(PendingDiagnosticsCollectorWithSuppress diagnostics) { this.diagnostics = diagnostics; }

        @Override public boolean getHasErrors() { return false; }
        @Override public List<KtDiagnostic> getDiagnostics() { return diagnostics.getDiagnostics(); }
        @Override public Map<String, List<KtDiagnostic>> getDiagnosticsByFilePath() { return diagnostics.getDiagnosticsByFilePath(); }
        @Override public kotlin.jvm.functions.Function2<Boolean, String, Unit> getRawReport() { return diagnostics.getRawReport(); }
        @Override public void report(KtDiagnostic diagnostic, DiagnosticContext context) { diagnostics.report(diagnostic, context); }
        @Override public void checkAndCommitReportsOn(AbstractKtSourceElement element, DiagnosticContext context) {
            diagnostics.checkAndCommitReportsOn(element, context);
        }
    }

    static final String ARGUMENT_LABEL_PROBE = "__refactorkitArgumentLabel";

    static final class IncompleteKotlinCall {
        final String path;
        final int start;
        final List<IncompleteKotlinCandidate> candidates;

        IncompleteKotlinCall(String path, int start, List<IncompleteKotlinCandidate> candidates) {
            this.path = path;
            this.start = start;
            this.candidates = candidates;
        }
    }

    static final class IncompleteKotlinCandidate {
        final String identity;
        final List<String> parameters;
        final Set<Integer> occupied;
        final Set<Integer> required;
        final int variadic;

        IncompleteKotlinCandidate(String identity, List<String> parameters, Set<Integer> occupied,
                                  Set<Integer> required, int variadic) {
            this.identity = identity;
            this.parameters = parameters;
            this.occupied = occupied;
            this.required = required;
            this.variadic = variadic;
        }
    }

    static final class FailedCallEvidence {
        final List<AmbiguousJavaCall> javaCalls = new ArrayList<>();
        final List<IncompleteKotlinCall> kotlinCalls = new ArrayList<>();
    }

    static FailedCallEvidence failedCallEvidence(
        List<Path> sources, List<Path> javaSources, Path jdkHome, List<Path> classpath, String jvmTarget,
        Path friendPath, boolean javaAmbiguity, boolean incompleteKotlin
    ) {
        Disposable disposable = Disposer.newDisposable("refactorkit-kotlin-signature-candidates");
        FailedCallEvidence evidence = new FailedCallEvidence();
        try {
            FirResult result = resolveFir(disposable, sources, javaSources, jdkHome, classpath, jvmTarget, friendPath, true).result;
            if (result == null || result.getOutputs().size() != 1) return evidence;
            ModuleCompilerAnalyzedOutput output = result.getOutputs().get(0);
            FirVisitorVoid visitor = new FirVisitorVoid() {
                @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
                @Override public Object visitElement(FirElement element, Object ignored) {
                    visitElement(element);
                    return null;
                }
                @Override public void visitFunctionCall(FirFunctionCall call) {
                    if (javaAmbiguity && evidence.javaCalls.size() < 512) {
                        AmbiguousJavaCall ambiguity = ambiguousJavaCall(call, output.getSession(), output.getScopeSession());
                        if (ambiguity != null) evidence.javaCalls.add(ambiguity);
                    }
                    if (incompleteKotlin && evidence.kotlinCalls.size() < 8) {
                        IncompleteKotlinCall incomplete = incompleteKotlinCall(call);
                        if (incomplete != null) evidence.kotlinCalls.add(incomplete);
                    }
                    call.acceptChildren(this);
                }
            };
            for (org.jetbrains.kotlin.fir.declarations.FirFile file : output.getFir()) file.accept(visitor);
            return evidence;
        } finally {
            Disposer.dispose(disposable);
        }
    }

    private static IncompleteKotlinCall incompleteKotlinCall(FirFunctionCall call) {
        if (call.getOrigin() != FirFunctionCallOrigin.Regular || call instanceof FirImplicitInvokeCall ||
            !(call.getCalleeReference() instanceof FirDiagnosticHolder)) return null;
        FirDiagnosticHolder reference = (FirDiagnosticHolder) call.getCalleeReference();
        if (!(reference.getDiagnostic() instanceof ConeDiagnosticWithCandidates) ||
            !(reference.getSource() instanceof KtPsiSourceElement)) return null;
        PsiElement name = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(name instanceof KtNameReferenceExpression) || !(name.getParent() instanceof KtCallExpression)) return null;
        KtCallExpression invocation = (KtCallExpression) name.getParent();
        if (invocation.getCalleeExpression() != name || !invocation.getLambdaArguments().isEmpty()) return null;
        List<KtValueArgument> arguments = invocation.getValueArguments();
        if (arguments.size() > 32) return null;
        KtValueArgument hole = null;
        for (KtValueArgument argument : arguments) {
            if (argument.getSpreadElement() != null) return null;
            if (argument.getArgumentName() == null ||
                !ARGUMENT_LABEL_PROBE.equals(argument.getArgumentName().getAsName().asString())) continue;
            if (hole != null) return null;
            hole = argument;
        }
        if (hole == null) return null;

        Collection<AbstractCandidate> candidates = ((ConeDiagnosticWithCandidates) reference.getDiagnostic()).getCandidates();
        if (candidates.size() > 4) return null;
        List<IncompleteKotlinCandidate> proven = new ArrayList<>();
        for (AbstractCandidate candidate : candidates) {
            IncompleteKotlinCandidate evidence = incompleteKotlinCandidate(candidate, arguments, hole);
            if (evidence != null && proven.stream().noneMatch(prior -> prior.identity.equals(evidence.identity))) proven.add(evidence);
        }
        return proven.isEmpty() ? null : new IncompleteKotlinCall(canonicalPath(invocation.getContainingKtFile()).toString(),
            hole.getTextRange().getStartOffset(), proven);
    }

    private static IncompleteKotlinCandidate incompleteKotlinCandidate(
        AbstractCandidate candidate, List<KtValueArgument> arguments, KtValueArgument hole
    ) {
        if (!(candidate instanceof AbstractCallCandidate) || !(candidate.getSymbol() instanceof FirFunctionSymbol)) return null;
        AbstractCallCandidate mapped = (AbstractCallCandidate) candidate;
        if (!mapped.getArgumentMappingInitialized()) return null;
        FirFunctionSymbol<?> function = (FirFunctionSymbol<?>) candidate.getSymbol();
        SignatureDeclaration declaration = kotlinBinarySignatureDeclaration(function);
        if (declaration == null) return null;
        List<FirValueParameter> parameters = function.getFir().getValueParameters();
        Set<Integer> occupied = new java.util.TreeSet<>();
        Set<KtValueArgument> supplied = new HashSet<>();
        for (Map.Entry<FirExpression, FirValueParameter> entry : mapped.getArgumentMapping().entrySet()) {
            KtValueArgument argument = signatureArgument(entry.getKey(), arguments);
            if (argument == hole) continue;
            if (argument == null || !supplied.add(argument)) return null;
            int ordinal = parameters.indexOf(entry.getValue());
            if (ordinal < 0 || !occupied.add(ordinal)) return null;
        }
        if (supplied.size() != arguments.size() - 1) return null;

        List<String> names = new ArrayList<>();
        Set<Integer> required = new java.util.TreeSet<>();
        for (int index = 0; index < parameters.size(); index++) {
            FirValueParameter parameter = parameters.get(index);
            names.add(parameter.getName().asString());
            if (!parameter.isVararg() && parameter.getDefaultValue() == null) required.add(index);
        }
        return new IncompleteKotlinCandidate(declaration.identity, names, occupied, required, declaration.variadicParameter);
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
            // The import proof already records the exact callee of a direct call, including an alias.
            boolean directImportCall = Boolean.getBoolean("refactorkit.kotlin.captureImportBindings") &&
                referencePsi.getParent() instanceof KtCallExpression &&
                ((KtCallExpression) referencePsi.getParent()).getCalleeExpression() == referencePsi;
            if (identifier != null && (identifier.getText().equals(function.getName().asString()) ||
                referencePsi instanceof KtOperationReferenceExpression || directImportCall)) return;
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
                boolean functionLocal = block instanceof KtBlockExpression && block.getParent() instanceof KtNamedFunction &&
                    ((KtNamedFunction) block.getParent()).getBodyExpression() == block;
                boolean whenSubject = block instanceof KtWhenExpression &&
                    ((KtWhenExpression) block).getSubjectVariable() == property;
                if (!functionLocal && !whenSubject) continue;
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
        FirCall call,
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
            KtValueArgument valueArgument = argumentPsi(argument);
            FirValueParameter mapped = arguments.getMapping().get(argument);
            if (mapped == null) mapped = arguments.getMapping().get(argument.getExpression());
            if (mapped == null && valueArgument != null) mapped = mappedVarargParameter(arguments, valueArgument);
            if (mapped == null) throw failure("kotlin.usageNamedArgumentMappingUnavailable");
            KtSourceElement parameterSource = mapped.getSource();
            if (!(parameterSource instanceof KtPsiSourceElement) || valueArgument == null) continue;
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
            org.jetbrains.kotlin.psi.ValueArgumentName argumentName = valueArgument.getArgumentName();
            PsiElement label = argumentName == null ? null : argumentName.getReferenceExpression().getReferencedNameElement();
            if (label == null || !label.getText().equals(target.name())) {
                throw failure("kotlin.usageNamedArgumentLocationUnavailable");
            }
            addUsage(label, target, identities, usages);
        }
    }

    private static FirValueParameter mappedVarargParameter(FirResolvedArgumentList arguments, KtValueArgument source) {
        FirValueParameter target = null;
        List<KtValueArgument> expected = Collections.singletonList(source);
        for (Map.Entry<FirExpression, FirValueParameter> mapping : arguments.getMapping().entrySet()) {
            if (!(mapping.getKey() instanceof FirVarargArgumentsExpression)) continue;
            FirVarargArgumentsExpression vararg = (FirVarargArgumentsExpression) mapping.getKey();
            if (vararg.getArguments().stream().noneMatch(element -> signatureArgument(element, expected) == source)) continue;
            if (target != null) throw failure("kotlin.usageNamedArgumentMappingUnavailable");
            target = mapping.getValue();
        }
        return target;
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

    private static void collectPureIntExpressions(Map<PsiElement, String> arithmetic, List<ExtractedUsage> usages) {
        Set<KtExpression> expressions = new HashSet<>();
        for (PsiElement expression : arithmetic.keySet()) {
            KtExpression current = (KtExpression) expression;
            if (current.getTextLength() > 256 || !pureIntArithmetic(current, arithmetic)) continue;
            while (current.getTextLength() <= 256 && current.getText().matches("[0-9+*() \t-]+")) {
                expressions.add(current);
                if (expressions.size() + usages.size() > MAX_USAGES) return;
                if (!(current.getParent() instanceof KtParenthesizedExpression)) break;
                current = (KtParenthesizedExpression) current.getParent();
            }
        }
        for (KtExpression expression : expressions) {
            int declaration = containingStatementInsertion(expression);
            if (expression.getParent() instanceof KtProperty) {
                KtProperty property = (KtProperty) expression.getParent();
                PsiElement block = property.getParent();
                if (property.getInitializer() == expression && property.isLocal() && !property.isVar() &&
                    property.getAnnotationEntries().isEmpty() && block instanceof KtBlockExpression &&
                    block.getParent() instanceof KtNamedFunction &&
                    ((KtNamedFunction) block.getParent()).getBodyExpression() == block) {
                    declaration = property.getTextRange().getStartOffset();
                }
            }
            usages.add(new ExtractedUsage(canonicalPath(expression.getContainingKtFile()).toString(),
                "pure-int-expression-v1:" + declaration, expression.getText(),
                expression.getTextRange().getStartOffset(), expression.getTextRange().getEndOffset()));
        }
    }

    private static int containingStatementInsertion(KtExpression expression) {
        PsiElement statement = expression;
        boolean inArgument = false;
        while (statement.getParent() != null && !(statement.getParent() instanceof KtBlockExpression)) {
            if (statement instanceof KtDeclaration || statement instanceof KtLambdaExpression) return -1;
            inArgument |= statement instanceof KtValueArgument;
            statement = statement.getParent();
        }
        PsiElement block = statement.getParent();
        if (!(block instanceof KtBlockExpression) || !(block.getParent() instanceof KtNamedFunction) ||
            ((KtNamedFunction) block.getParent()).getBodyExpression() != block) return -1;
        boolean directCall = statement instanceof KtCallExpression || statement instanceof KtQualifiedExpression &&
            ((KtQualifiedExpression) statement).getSelectorExpression() instanceof KtCallExpression;
        return statement instanceof KtReturnExpression || (inArgument && directCall)
            ? statement.getTextRange().getStartOffset() : -1;
    }

    private static boolean pureIntArithmetic(KtExpression expression, Map<PsiElement, String> arithmetic) {
        if (expression instanceof KtParenthesizedExpression) {
            return pureIntArithmetic(((KtParenthesizedExpression) expression).getExpression(), arithmetic);
        }
        if (expression instanceof KtBinaryExpression) {
            String operation = arithmetic.get(expression);
            if (!"+".equals(operation) && !"-".equals(operation) && !"*".equals(operation)) return false;
            KtBinaryExpression binary = (KtBinaryExpression) expression;
            return pureIntArithmetic(binary.getLeft(), arithmetic) && pureIntArithmetic(binary.getRight(), arithmetic);
        }
        if (!decimalInt(expression)) return false;
        return Long.parseLong(expression.getText()) <= Integer.MAX_VALUE;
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

    private static SignatureCall signatureCall(
        FirFunctionCall call, Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> identityTargets,
        Set<String> usageIdentities, List<ExtractedUsage> usages, FirSession session, ScopeSession scopeSession, Path friendPath,
        String signaturePath, boolean parameterHintsOnly, JavaBinaryParameterNames javaBinaryParameters,
        TextRange hintWindow, int signatureFocus, boolean focusOnly
    ) {
        if (call.getOrigin() != FirFunctionCallOrigin.Regular || call instanceof FirImplicitInvokeCall ||
            !(call.getArgumentList() instanceof FirResolvedArgumentList) ||
            !(call.getCalleeReference() instanceof FirResolvedNamedReference)) return null;
        FirResolvedNamedReference reference = (FirResolvedNamedReference) call.getCalleeReference();
        if (!(reference.getResolvedSymbol() instanceof FirFunctionSymbol) ||
            !(reference.getSource() instanceof KtPsiSourceElement)) return null;
        PsiElement source = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(source instanceof KtNameReferenceExpression) || !(source.getParent() instanceof KtCallExpression)) return null;
        KtCallExpression invocation = (KtCallExpression) source.getParent();
        if (!inSignatureDocument(invocation, signaturePath)) {
            return null;
        }
        TextRange invocationRange = invocation.getTextRange();
        if (hintWindow != null && !hintWindow.intersectsStrict(invocationRange)) return null;
        boolean focused = signatureFocus >= invocationRange.getStartOffset() &&
            signatureFocus <= invocationRange.getEndOffset();
        if (focusOnly && !focused) return null;
        KtValueArgumentList list = invocation.getValueArgumentList();
        if (invocation.getCalleeExpression() != source ||
            (list != null && (list.getLeftParenthesis() == null || list.getRightParenthesis() == null)) ||
            invocation.getLambdaArguments().size() > 1) return null;
        KtLambdaArgument trailing = invocation.getLambdaArguments().isEmpty() ? null : invocation.getLambdaArguments().get(0);
        KtLambdaExpression lambda = trailing == null ? null : trailing.getLambdaExpression();
        if ((list == null && trailing == null) || (trailing != null && lambda == null)) return null;
        List<KtValueArgument> sourceArguments = new ArrayList<>();
        if (list != null) sourceArguments.addAll(list.getArguments());
        if (trailing != null) sourceArguments.add(trailing);
        if (sourceArguments.size() > 64) return null;
        FirFunctionSymbol<?> function = (FirFunctionSymbol<?>) reference.getResolvedSymbol();
        SignatureDeclaration declaration = signatureDeclaration(function, targets, friendPath);
        if (declaration == null || (declaration.origin == SignatureOrigin.JAVA && trailing != null)) return null;
        boolean captureHints = parameterHintsOnly || declaration.origin == SignatureOrigin.KOTLIN_SOURCE;
        FirResolvedArgumentList resolved = (FirResolvedArgumentList) call.getArgumentList();
        List<FirValueParameter> firParameters = function.getFir().getValueParameters();
        if (firParameters.size() != declaration.parameters.size() || firParameters.size() > 32) return null;
        Map<KtValueArgument, Integer> ordinals = new HashMap<>();
        for (Map.Entry<FirExpression, FirValueParameter> mapping : resolved.getMapping().entrySet()) {
            FirValueParameter parameter = mapping.getValue();
            int ordinal = firParameters.indexOf(parameter);
            if (ordinal < 0 || firParameters.get(ordinal).isVararg() != (ordinal == declaration.variadicParameter)) return null;
            FirExpression argument = mapping.getKey();
            List<FirExpression> expressions = argument instanceof FirVarargArgumentsExpression
                ? ((FirVarargArgumentsExpression) argument).getArguments() : Collections.singletonList(argument);
            if (argument instanceof FirVarargArgumentsExpression && ordinal != declaration.variadicParameter) return null;
            for (FirExpression expression : expressions) {
                KtValueArgument psi = signatureArgument(expression, sourceArguments);
                if (psi == null || ordinals.put(psi, ordinal) != null) return null;
            }
        }

        List<int[]> arguments = new ArrayList<>();
        List<int[]> parameterHints = new ArrayList<>();
        for (KtValueArgument argument : sourceArguments) {
            Integer ordinal = ordinals.get(argument);
            if (ordinal == null) return null;
            if (captureHints && argument != trailing &&
                ordinal != declaration.variadicParameter && !argument.isNamed() && argument.getSpreadElement() == null) {
                KtExpression expression = argument.getArgumentExpression();
                if (expression != null && (declaration.origin == SignatureOrigin.JAVA ||
                    !namesArgument(expression, firParameters.get(ordinal).getName().asString()))) {
                    int start = expression.getTextRange().getStartOffset();
                    if (hintWindow == null || (start >= hintWindow.getStartOffset() && start < hintWindow.getEndOffset())) {
                        parameterHints.add(new int[] { arguments.size(), start });
                    }
                }
            }
            arguments.add(new int[] {
                argument.getTextRange().getStartOffset(), argument.getTextRange().getEndOffset(), ordinal
            });
        }
        if (arguments.size() != ordinals.size()) return null;

        List<int[]> labels = new ArrayList<>();
        String label = signatureLabel(declaration, labels);
        if (label.length() > 1024) return null;
        int start = list == null ? trailing.getTextRange().getStartOffset() : list.getLeftParenthesis().getTextRange().getEndOffset();
        int parenthesizedEnd = list == null ? -1 : list.getRightParenthesis().getTextRange().getStartOffset();
        int end = trailing == null ? parenthesizedEnd : trailing.getTextRange().getEndOffset();
        int lambdaStart = lambda == null ? -1 : lambda.getTextRange().getStartOffset();
        int[] trailingPositionalSlot = trailingPositionalSlot(list, ordinals, firParameters, declaration.variadicParameter, trailing != null);
        if (declaration.origin == SignatureOrigin.KOTLIN_SOURCE && declaration.constructor) {
            collectConstructorSignatureNamedArguments(declaration.identity, firParameters, ordinals,
                identityTargets, usageIdentities, usages);
        }
        if (parameterHintsOnly && parameterHints.isEmpty()) return null;
        List<String> binaryNames = javaBinaryParameters != null && declaration.origin == SignatureOrigin.JAVA
            ? javaBinaryParameters.forCallable(declaration.identity) : Collections.emptyList();
        return new SignatureCall(
            canonicalPath(invocation.getContainingKtFile()).toString(), declaration.identity, label,
            start, end, parenthesizedEnd, lambdaStart, declaration.variadicParameter, trailingPositionalSlot, arguments, parameterHints, labels,
            new int[] { source.getTextRange().getStartOffset(), source.getTextRange().getEndOffset() },
            declaration.origin, binaryNames,
            declaration.origin == SignatureOrigin.JAVA && !parameterHintsOnly ?
                javaContinuation(call, function, resolved, session, scopeSession) : JavaContinuation.EMPTY,
            declaration.origin == SignatureOrigin.KOTLIN_BINARY && !parameterHintsOnly ?
                kotlinBinaryContinuation(call, invocation, function, resolved, sourceArguments, session, scopeSession) : -1,
            focused
        );
    }

    static boolean namesArgument(KtExpression expression, String parameterName) {
        while (expression instanceof KtParenthesizedExpression) {
            expression = ((KtParenthesizedExpression) expression).getExpression();
        }
        if (expression instanceof KtQualifiedExpression) {
            expression = ((KtQualifiedExpression) expression).getSelectorExpression();
        }
        return expression instanceof KtNameReferenceExpression &&
            ((KtNameReferenceExpression) expression).getReferencedName().equals(parameterName);
    }

    private static void collectConstructorSignatureNamedArguments(
        String constructorIdentity, List<FirValueParameter> parameters, Map<KtValueArgument, Integer> ordinals,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> identityTargets,
        Set<String> usageIdentities, List<ExtractedUsage> usages
    ) {
        int separator = constructorIdentity.lastIndexOf("#<init>");
        if (separator < 0) return;
        String family = constructorIdentity.substring(0, separator) + "#parameter:" +
            constructorIdentity.substring(separator + 1) + "@";
        // A generic alias can synthesize parameters without source PSI. The resolved call
        // still supplies the original constructor identity and exact argument ordinal.
        for (Map.Entry<KtValueArgument, Integer> entry : ordinals.entrySet()) {
            org.jetbrains.kotlin.psi.ValueArgumentName argumentName = entry.getKey().getArgumentName();
            if (argumentName == null) continue;
            int ordinal = entry.getValue();
            KotlinCompilerSymbolExtractor.ExtractedSymbol target = identityTargets.get(family + ordinal);
            if (target == null || !"PARAMETER".equals(target.kind()) ||
                !parameters.get(ordinal).getName().equals(argumentName.getAsName()) ||
                !target.name().equals(argumentName.getAsName().asString())) continue;
            PsiElement label = argumentName.getReferenceExpression().getReferencedNameElement();
            if (label != null) addUsage(label, target, usageIdentities, usages);
        }
    }

    static final class ValueHover {
        final int start;
        final int end;
        final String name;
        final String prefix;
        final String type;
        final String kind;

        ValueHover(int start, int end, String name, String prefix, String type, String kind) {
            this.start = start;
            this.end = end;
            this.name = name;
            this.prefix = prefix;
            this.type = type;
            this.kind = kind;
        }

        boolean sameTokenAndType(ValueHover other) {
            return start == other.start && end == other.end && name.equals(other.name) &&
                prefix.equals(other.prefix) && type.equals(other.type) && kind.equals(other.kind);
        }
    }

    static final class ReceiverCandidate {
        final String name;
        final boolean property;
        final List<String> argumentTypes;

        ReceiverCandidate(String name, boolean property, List<String> argumentTypes) {
            this.name = name;
            this.property = property;
            this.argumentTypes = argumentTypes;
        }
    }

    static final class LexicalCall {
        final int start;
        final int end;
        final String name;
        final String label;

        LexicalCall(PsiElement callee, String name, String label) {
            this.start = callee.getTextRange().getStartOffset();
            this.end = callee.getTextRange().getEndOffset();
            this.name = name;
            this.label = label;
        }

        boolean sameSignature(LexicalCall other) {
            return start == other.start && end == other.end && name.equals(other.name) && label.equals(other.label);
        }
    }

    private static final class ValueHoverCapture {
        private static final Set<String> SIMPLE_ARGUMENT_TYPES = new HashSet<>(java.util.Arrays.asList(
            "Boolean", "Byte", "Char", "Double", "Float", "Int", "Long", "Short", "String"
        ));
        private final String path;
        private final int offset;
        private ValueHover selection;
        private final boolean captureTypeDefinition = Boolean.getBoolean("refactorkit.kotlin.captureTypeDefinition");
        private final boolean captureTypeAliasBindings = Boolean.getBoolean("refactorkit.kotlin.captureTypeAliasBindings");
        private final boolean captureTypeAliasReferences = captureTypeAliasBindings ||
            Boolean.getBoolean("refactorkit.kotlin.captureTypeAliasReferences");
        private final Map<String, TypeAliasDefinition> aliasDeclarations = new HashMap<>();
        private final boolean captureTypeAlias = captureTypeAliasReferences ||
            Boolean.getBoolean("refactorkit.kotlin.captureTypeAliasDefinition");
        private final Map<String, Map<String, TypeAliasReference>> aliasSites = new HashMap<>();
        private int aliasSiteCount;
        private TypeAliasDefinition selectedTypeAlias;
        private boolean typeAliasAmbiguous;
        private int typeDefinitionRank = -1;
        private String typeDefinitionTarget;
        private boolean typeDefinitionAmbiguous;
        private boolean ambiguous;
        private final String receiverPrefix;
        private final String lexicalPrefix;
        private final KtFile lexicalFile;
        private final Map<KtFile, Map<String, CallableId>> aliasesByFile = new HashMap<>();
        private final Map<String, Integer> lexicalCandidates = new HashMap<>();
        private final Set<String> importedValues = new HashSet<>();
        private final Set<FqName> importedPackages = new HashSet<>();
        private final Map<String, Map<List<String>, Integer>> lexicalFunctions = new HashMap<>();
        private LexicalCall selectedCall;
        private boolean ambiguousCall;
        private List<ReceiverCandidate> receiverCandidates;

        private ValueHoverCapture(String path, int offset, List<KtFile> files, FirSession session) {
            this.path = path;
            this.offset = offset;
            this.receiverPrefix = System.getProperty("refactorkit.kotlin.receiverCompletionPrefix");
            this.lexicalPrefix = System.getProperty("refactorkit.kotlin.lexicalCompletionPrefix");
            this.lexicalFile = lexicalPrefix == null ? null :
                files.stream().filter(file -> path.equals(file.getVirtualFilePath())).findFirst().orElse(null);
            if (lexicalFile != null) {
                for (KtImportDirective directive : lexicalFile.getImportDirectives()) {
                    FqName qualified = directive.getImportedFqName();
                    if (qualified == null || directive.getAliasName() != null) continue;
                    if (directive.isAllUnder()) {
                        importedPackages.add(qualified);
                    } else {
                        importedValues.add(qualified.asString());
                        addLexicalCandidate(qualified.shortName().asString(), Integer.MAX_VALUE);
                        if (qualified.shortName().asString().startsWith(lexicalPrefix)) {
                            FirSymbolProvider provider = FirSymbolProviderKt.getSymbolProvider(session);
                            for (FirNamedFunctionSymbol symbol : provider.getTopLevelFunctionSymbols(qualified.parent(), qualified.shortName())) {
                                if (isKotlinLibraryFunction(symbol.getFir())) {
                                    addLexicalFunction(qualified.shortName().asString(), symbol.getFir(), Integer.MAX_VALUE);
                                }
                            }
                        }
                    }
                }
            }
        }

        static ValueHoverCapture requested(List<KtFile> files, FirSession session) {
            String path = System.getProperty("refactorkit.kotlin.valueHoverPath");
            int offset = Integer.getInteger("refactorkit.kotlin.valueHoverOffset", -1);
            if (path != null && offset >= 0) return new ValueHoverCapture(path, offset, files, session);
            if (Boolean.getBoolean("refactorkit.kotlin.captureTypeAliasBindings")) {
                return new ValueHoverCapture("", -1, files, session);
            }
            return null;
        }

        private void typeAliasConstructor(FirFunctionCall call, Map<String, FqName> importAliases) {
            if (!captureTypeAlias || call.getOrigin() != FirFunctionCallOrigin.Regular ||
                !(call.getCalleeReference() instanceof FirResolvedNamedReference)) return;
            FirResolvedNamedReference reference = (FirResolvedNamedReference) call.getCalleeReference();
            if (!(reference.getResolvedSymbol() instanceof FirConstructorSymbol) ||
                !(reference.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement source = ((KtPsiSourceElement) reference.getSource()).getPsi();
            if (!(source instanceof KtNameReferenceExpression) ||
                !(source.getParent() instanceof KtCallExpression) ||
                ((KtCallExpression) source.getParent()).getCalleeExpression() != source) return;
            recordTypeAliasConstructor((FirConstructorSymbol) reference.getResolvedSymbol(),
                (KtNameReferenceExpression) source, importAliases);
        }

        private void typeAliasConstructorReference(FirResolvedNamedReference reference, Map<String, FqName> importAliases) {
            if (!captureTypeAlias || !(reference.getResolvedSymbol() instanceof FirConstructorSymbol) ||
                !(reference.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement source = ((KtPsiSourceElement) reference.getSource()).getPsi();
            KtCallableReferenceExpression expression = source instanceof KtCallableReferenceExpression
                ? (KtCallableReferenceExpression) source : parent(source, KtCallableReferenceExpression.class);
            if (expression == null) return;
            KtSimpleNameExpression callable = expression.getCallableReference();
            if (source != expression && source != callable && source != callable.getReferencedNameElement()) return;
            recordTypeAliasConstructor((FirConstructorSymbol) reference.getResolvedSymbol(), callable, importAliases);
        }

        private void recordTypeAliasConstructor(
            FirConstructorSymbol constructor, KtSimpleNameExpression callable, Map<String, FqName> importAliases
        ) {
            FirTypeAliasSymbol alias = TypeAliasConstructorsSubstitutingScopeKt.getTypeAliasForConstructor(constructor);
            if (alias == null || !(callable.getContainingFile() instanceof KtFile)) return;
            PsiElement use = callable.getReferencedNameElement();
            if (!captureTypeAliasReferences && !selectsTypeAliasToken(use)) return;
            ClassId id = alias.getClassId();
            String key = KotlinCompilerUsageExtractor.aliasKey(
                canonicalPath((KtFile) callable.getContainingFile()), callable.getReferencedName());
            if (use.getText().equals(id.getShortClassName().asString()) ||
                id.asSingleFqName().equals(importAliases.get(key))) {
                recordTypeAlias(use, alias.getFir(), false);
            }
        }

        private void typeAliasUse(FirResolvedTypeRef typeRef, FirSession session, Map<String, String> importAliases) {
            if (!captureTypeAlias || !(typeRef.getSource() instanceof KtPsiSourceElement)) return;
            typeAliasType(typeRef.getType(), ((KtPsiSourceElement) typeRef.getSource()).getPsi(), session, importAliases, 0);
        }

        private void typeAliasType(ConeKotlinType resolved, PsiElement syntax, FirSession session,
                                  Map<String, String> importAliases, int depth) {
            if (syntax == null || depth >= MAX_TYPE_ARGUMENT_DEPTH) return;
            PsiElement use = typeIdentifier(syntax);
            ConeKotlinType abbreviated = AbbreviatedTypeAttributeKt.getAbbreviatedType(resolved);
            ConeKotlinType candidate = abbreviated != null ? abbreviated : resolved;
            if (use != null && (captureTypeAliasReferences || selectsTypeAliasToken(use)) &&
                candidate instanceof ConeClassLikeType) {
                ConeClassLikeType alias = (ConeClassLikeType) candidate;
                FirClassLikeSymbol<?> symbol = LookupTagUtilsKt.toSymbol(alias.getLookupTag(), session);
                ClassId id = alias.getLookupTag().getClassId();
                if (symbol instanceof FirTypeAliasSymbol &&
                    (use.getText().equals(id.getShortClassName().asString()) ||
                        matchesAliasIdentity(use, externalTypeIdentity(binaryName(id)), importAliases))) {
                    recordTypeAlias(use, ((FirTypeAliasSymbol) symbol).getFir(), false);
                }
            }
            if (!captureTypeAliasReferences) return;
            PsiElement element = syntax instanceof KtTypeReference ? ((KtTypeReference) syntax).getTypeElement() : syntax;
            if (element instanceof KtNullableType) element = ((KtNullableType) element).getInnerType();
            if (!(element instanceof KtUserType)) return;
            List<KtTypeProjection> arguments = ((KtUserType) element).getTypeArguments();
            ConeTypeProjection[] types = candidate.getTypeArguments();
            if (arguments.size() != types.length) return;
            for (int index = 0; index < types.length; index++) {
                if (types[index] instanceof ConeKotlinTypeProjection) typeAliasType(
                    ((ConeKotlinTypeProjection) types[index]).getType(), arguments.get(index).getTypeReference(),
                    session, importAliases, depth + 1
                );
            }
        }

        private void typeAliasImport(FirResolvedImport imported, FirSession session) {
            if (!captureTypeAliasReferences || imported.isAllUnder() || imported.getImportedFqName() == null ||
                imported.getResolvedParentClassId() != null || !(imported.getSource() instanceof KtPsiSourceElement)) return;
            FirClassLikeSymbol<?> symbol = FirSymbolProviderKt.getSymbolProvider(session)
                .getClassLikeSymbolByClassId(ClassId.topLevel(imported.getImportedFqName()));
            if (!(symbol instanceof FirTypeAliasSymbol)) return;
            PsiElement use = typeIdentifier(((KtPsiSourceElement) imported.getSource()).getPsi());
            if (use != null && use.getText().equals(imported.getImportedFqName().shortName().asString())) {
                recordTypeAlias(use, ((FirTypeAliasSymbol) symbol).getFir(), false);
            }
        }

        private void typeAliasDeclaration(FirTypeAlias declaration) {
            if (!captureTypeAlias || !(declaration.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement source = ((KtPsiSourceElement) declaration.getSource()).getPsi();
            if (!(source instanceof KtTypeAlias)) return;
            PsiElement identifier = ((KtTypeAlias) source).getNameIdentifier();
            if (identifier != null && (captureTypeAliasBindings || selectsTypeAliasToken(identifier))) recordTypeAlias(identifier, declaration, true);
        }

        private boolean selectsTypeAliasToken(PsiElement token) {
            return token != null && token.getContainingFile() instanceof KtFile &&
                path.equals(canonicalPath((KtFile) token.getContainingFile()).toString()) &&
                offset >= token.getTextRange().getStartOffset() && offset < token.getTextRange().getEndOffset();
        }

        private void recordTypeAlias(PsiElement use, FirTypeAlias declaration, boolean atDeclaration) {
            if (!(declaration.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement source = ((KtPsiSourceElement) declaration.getSource()).getPsi();
            if (!(source instanceof KtTypeAlias) || !(source.getParent() instanceof KtFile)) return;
            PsiElement name = ((KtTypeAlias) source).getNameIdentifier();
            if (name == null || !signatureIdentifier(name.getText()) || !signatureIdentifier(use.getText())) return;
            TypeAliasDefinition proof = new TypeAliasDefinition(
                canonicalPath((KtFile) source.getParent()).toString(), name.getText(), name.getTextRange().getStartOffset(),
                name.getTextRange().getEndOffset(), use.getText(), use.getTextRange().getStartOffset(),
                use.getTextRange().getEndOffset(),
                org.jetbrains.kotlin.descriptors.Visibilities.INSTANCE.isPrivate(declaration.getStatus().getVisibility())
            );
            if (captureTypeAliasBindings && atDeclaration) {
                KtTypeAlias syntax = (KtTypeAlias) source;
                PsiElement modifiers = syntax.getModifierList();
                if (proof.filePrivate && modifiers != null && "private".equals(modifiers.getText()) &&
                    syntax.getTypeReference() != null) {
                    int start = modifiers.getTextRange().getStartOffset();
                    PsiElement doc = syntax.getDocComment();
                    int syntaxStart = syntax.getTextRange().getStartOffset();
                    if (doc != null && doc.getTextRange().getStartOffset() >= syntaxStart &&
                        doc.getTextRange().getEndOffset() <= start &&
                        syntax.getText().substring(doc.getTextRange().getEndOffset() - syntaxStart, start - syntaxStart)
                            .chars().allMatch(Character::isWhitespace)) {
                        start = doc.getTextRange().getStartOffset();
                    }
                    proof.deleteStart = start;
                    proof.deleteEnd = KotlinCompilerSymbolExtractor.deletionEnd(syntax);
                }
                if (aliasDeclarations.putIfAbsent(aliasKey(proof), proof) == null && aliasDeclarations.size() > 10_000) {
                    throw failure("kotlin.usageTypeAliasDeclarationLimitExceeded");
                }
            }
            if (captureTypeAliasReferences && !atDeclaration) {
                String usePath = canonicalPath((KtFile) use.getContainingFile()).toString();
                TypeAliasReference reference = new TypeAliasReference(usePath, proof.useName, proof.useStart, proof.useEnd);
                String site = usePath + ":" + reference.start + ":" + reference.end;
                if (aliasSites.computeIfAbsent(aliasKey(proof), unused -> new HashMap<>()).putIfAbsent(site, reference) == null &&
                    ++aliasSiteCount > 10_000) throw failure("kotlin.usageTypeAliasReferenceLimitExceeded");
            }
            if (!selectsTypeAliasToken(use)) return;
            if (selectedTypeAlias == null) selectedTypeAlias = proof;
            else if (!selectedTypeAlias.path.equals(proof.path) || selectedTypeAlias.start != proof.start ||
                selectedTypeAlias.end != proof.end || selectedTypeAlias.useStart != proof.useStart ||
                selectedTypeAlias.useEnd != proof.useEnd) typeAliasAmbiguous = true;
        }

        private static String aliasKey(TypeAliasDefinition alias) {
            return alias.path + ":" + alias.start + ":" + alias.end;
        }

        private List<TypeAliasReference> selectedTypeAliasReferences() {
            if (!captureTypeAliasReferences) return null;
            return new ArrayList<>(aliasSites.getOrDefault(aliasKey(selectedTypeAlias), Collections.emptyMap()).values());
        }

        private List<TypeAliasBinding> typeAliasBindings() {
            if (!captureTypeAliasBindings) return null;
            List<TypeAliasBinding> result = new ArrayList<>();
            for (Map.Entry<String, TypeAliasDefinition> row : aliasDeclarations.entrySet()) {
                result.add(new TypeAliasBinding(row.getValue(),
                    new ArrayList<>(aliasSites.getOrDefault(row.getKey(), Collections.emptyMap()).values())));
            }
            return result;
        }

        private void addLexicalCandidate(String name, int rank) {
            if (name != null && name.startsWith(lexicalPrefix) && signatureIdentifier(name)) {
                lexicalCandidates.merge(name, rank, Math::min);
            }
        }

        private boolean inLexicalScope(PsiElement scope) {
            return scope != null && scope.getContainingFile() == lexicalFile &&
                scope.getTextRange().containsOffset(offset);
        }

        private int lexicalRank(KtNamedDeclaration declaration) {
            if (lexicalFile == null) return -1;
            String name = declaration.getName();
            if (name == null || !name.startsWith(lexicalPrefix) || !signatureIdentifier(name)) return -1;
            int rank;
            if (declaration.getParent() instanceof KtFile) {
                KtFile file = (KtFile) declaration.getContainingFile();
                FqName owner = file.getPackageFqName();
                if (file == lexicalFile && declaration instanceof KtProperty &&
                    declaration.getTextRange().containsOffset(offset)) return -1;
                if (file != lexicalFile && (declaration.hasModifier(KtTokens.PRIVATE_KEYWORD) ||
                    !(owner.equals(lexicalFile.getPackageFqName()) || importedPackages.contains(owner) ||
                        importedValues.contains(owner.child(Name.identifier(name)).asString())))) return -1;
                rank = file == lexicalFile ? Integer.MAX_VALUE - 2 : Integer.MAX_VALUE - 1;
            } else {
                PsiElement scope;
                if (declaration instanceof KtProperty && ((KtProperty) declaration).isLocal()) {
                    if (declaration.getTextRange().getEndOffset() > offset) return -1;
                    scope = parent(declaration, KtBlockExpression.class);
                } else if (declaration instanceof KtNamedFunction && declaration.getParent() instanceof KtBlockExpression) {
                    PsiElement nameToken = declaration.getNameIdentifier();
                    if (nameToken == null || nameToken.getTextRange().getEndOffset() > offset) return -1;
                    scope = declaration.getParent();
                } else if (declaration instanceof KtParameter && !((KtParameter) declaration).hasValOrVar()) {
                    KtDeclarationWithBody owner = parent(declaration, KtDeclarationWithBody.class);
                    scope = owner == null ? null : owner.getBodyExpression();
                } else {
                    scope = parent(declaration, KtClassOrObject.class);
                }
                if (!inLexicalScope(scope) || (declaration instanceof KtProperty &&
                    declaration.getTextRange().containsOffset(offset))) return -1;
                rank = scope.getTextRange().getLength();
            }
            return rank;
        }

        void lexicalFunction(FirSimpleFunction function) {
            if (lexicalFile == null || !(function.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement source = ((KtPsiSourceElement) function.getSource()).getPsi();
            if (!(source instanceof KtNamedFunction)) return;
            KtNamedFunction declaration = (KtNamedFunction) source;
            int rank = lexicalRank(declaration);
            if (rank >= 0) addLexicalFunction(declaration.getName(), function, rank);
        }

        private void addLexicalFunction(String name, FirSimpleFunction function, int rank) {
            if (!signatureIdentifier(name)) return;
            List<String> argumentTypes = probeArgumentTypes(function);
            if (argumentTypes != null) {
                lexicalFunctions.computeIfAbsent(name, key -> new LinkedHashMap<>()).merge(argumentTypes, rank, Math::min);
            }
        }

        List<ReceiverCandidate> lexicalFunctionCandidates() {
            if (lexicalFile == null) return null;
            List<ReceiverCandidate> candidates = new ArrayList<>();
            lexicalFunctions.keySet().stream().sorted(Comparator.<String>comparingInt(name ->
                    Collections.min(lexicalFunctions.get(name).values())).thenComparing(Comparator.naturalOrder()))
                .forEach(name -> lexicalFunctions.get(name).keySet().forEach(argumentTypes -> {
                    if (candidates.size() < 32) candidates.add(new ReceiverCandidate(name, false, argumentTypes));
                }));
            return candidates;
        }

        void importAlias(FirResolvedImport declaration, FirSession session, ScopeSession scopes) {
            Name importedName = declaration.getImportedName();
            if (declaration.getAliasName() == null || importedName == null ||
                declaration.getImportedFqName() == null || declaration.isAllUnder() ||
                !(declaration.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement source = ((KtPsiSourceElement) declaration.getSource()).getPsi();
            if (!(source.getContainingFile() instanceof KtFile)) return;
            KtFile file = (KtFile) source.getContainingFile();
            String alias = declaration.getAliasName().asString();
            if (!signatureIdentifier(alias)) return;
            boolean candidate = lexicalFile == file && alias.startsWith(lexicalPrefix);
            Map<String, CallableId> aliases = aliasesByFile.computeIfAbsent(file, key -> new HashMap<>());

            FirSymbolProvider provider = FirSymbolProviderKt.getSymbolProvider(session);
            ClassId owner = declaration.getResolvedParentClassId();
            if (owner == null) {
                FqName pkg = declaration.getImportedFqName().parent();
                aliases.put(alias, new CallableId(pkg, importedName));
                if (!candidate) return;
                for (FirPropertySymbol property : provider.getTopLevelPropertySymbols(pkg, importedName)) {
                    if (isKotlinDeclaration(property.getFir())) addLexicalCandidate(alias, Integer.MAX_VALUE);
                }
                for (FirNamedFunctionSymbol function : provider.getTopLevelFunctionSymbols(pkg, importedName)) {
                    addLexicalFunction(alias, function.getFir(), Integer.MAX_VALUE);
                }
                return;
            }

            FirClassLikeSymbol<?> symbol = provider.getClassLikeSymbolByClassId(owner);
            if (!(symbol instanceof FirRegularClassSymbol)) return;
            FirRegularClass objectDeclaration = ((FirRegularClassSymbol) symbol).getFir();
            if (objectDeclaration.getClassKind() != ClassKind.OBJECT) return;
            CallableId binding = new CallableId(owner, importedName);
            aliases.put(alias, binding);
            if (!candidate) return;
            FirScope scope = objectDeclaration.getScopeProvider()
                .getUseSiteMemberScope(objectDeclaration, session, scopes, FirResolvePhase.BODY_RESOLVE);
            scope.processPropertiesByName(importedName, property -> {
                if (property instanceof FirPropertySymbol && binding.equals(property.getCallableId()) &&
                    isKotlinDeclaration(((FirPropertySymbol) property).getFir())) {
                    addLexicalCandidate(alias, Integer.MAX_VALUE);
                }
                return Unit.INSTANCE;
            });
            scope.processFunctionsByName(importedName, function -> {
                if (binding.equals(function.getCallableId())) addLexicalFunction(alias, function.getFir(), Integer.MAX_VALUE);
                return Unit.INSTANCE;
            });
        }

        private boolean provesObjectMemberAlias(FirResolvedNamedReference reference) {
            if (!(reference.getSource() instanceof KtPsiSourceElement)) return false;
            CallableId binding;
            if (reference.getResolvedSymbol() instanceof FirPropertySymbol &&
                !(reference.getResolvedSymbol() instanceof FirSyntheticPropertySymbol)) {
                FirPropertySymbol property = (FirPropertySymbol) reference.getResolvedSymbol();
                if (!isKotlinDeclaration(property.getFir())) return false;
                binding = property.getCallableId();
            } else if (reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol) {
                binding = ((FirNamedFunctionSymbol) reference.getResolvedSymbol()).getCallableId();
            } else return false;
            PsiElement token = ((KtPsiSourceElement) reference.getSource()).getPsi();
            return binding.getClassId() != null && token instanceof KtNameReferenceExpression &&
                resolvesImportAlias(token, binding);
        }

        private boolean matchesSourceName(PsiElement token, String declaredName, CallableId binding) {
            return declaredName.equals(token.getText()) || resolvesImportAlias(token, binding);
        }

        private boolean resolvesImportAlias(PsiElement token, CallableId binding) {
            Map<String, CallableId> aliases = aliasesByFile.get(token.getContainingFile());
            return aliases != null && binding.equals(aliases.get(token.getText()));
        }

        void lexicalCall(FirFunctionCall call) {
            if (lexicalFile == null || ambiguousCall || call.getExplicitReceiver() != null ||
                !(call.getCalleeReference() instanceof FirResolvedNamedReference) ||
                !(call.getArgumentList() instanceof FirResolvedArgumentList)) return;
            FirResolvedNamedReference reference = (FirResolvedNamedReference) call.getCalleeReference();
            if (!(reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol) ||
                !(reference.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement source = ((KtPsiSourceElement) reference.getSource()).getPsi();
            if (!(source instanceof KtNameReferenceExpression) || !selected(source) ||
                !(source.getParent() instanceof KtCallExpression) || ((KtCallExpression) source.getParent()).getCalleeExpression() != source) return;
            FirNamedFunctionSymbol symbol = (FirNamedFunctionSymbol) reference.getResolvedSymbol();
            String name = source.getText();
            if (!signatureIdentifier(name) || !name.startsWith(lexicalPrefix) ||
                !matchesSourceName(source, symbol.getName().asString(), symbol.getCallableId())) return;
            SignatureDeclaration declaration;
            FirNamedFunctionSymbol original = originalSubstitutionFunction(symbol);
            if (original != null && original.getSource() instanceof KtPsiSourceElement &&
                ((KtPsiSourceElement) original.getSource()).getPsi() instanceof KtNamedFunction) {
                KtNamedFunction function = (KtNamedFunction) ((KtPsiSourceElement) original.getSource()).getPsi();
                String returnType = renderSignatureType(symbol.getFir().getReturnTypeRef(), null);
                if (returnType == null) return;
                declaration = original == symbol
                    ? kotlinSignatureDeclaration(name, name, function.getValueParameters(), function, symbol.getFir(), returnType, false)
                    : kotlinFirSignatureDeclaration(name, name, symbol.getFir(), SignatureOrigin.KOTLIN_SOURCE, false);
            } else {
                declaration = kotlinBinarySignatureDeclaration(symbol);
                if (declaration != null && !name.equals(symbol.getName().asString())) {
                    declaration = kotlinFirSignatureDeclaration(declaration.identity, name, symbol.getFir(),
                        SignatureOrigin.KOTLIN_BINARY, false);
                }
            }
            if (declaration == null) return;
            String label = (symbol.getFir().getStatus().isSuspend() ? "suspend " : "") +
                signatureLabel(declaration, new ArrayList<>());
            if (label.length() > 1024 || label.chars().anyMatch(Character::isISOControl)) return;
            LexicalCall evidence = new LexicalCall(source, name, label);
            if (selectedCall == null) selectedCall = evidence;
            else if (!selectedCall.sameSignature(evidence)) ambiguousCall = true;
        }

        LexicalCall uniqueLexicalCall() {
            return ambiguousCall ? null : selectedCall;
        }

        List<String> lexicalNames() {
            if (lexicalFile == null) return null;
            return lexicalCandidates.entrySet().stream()
                .sorted(Map.Entry.<String,Integer>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                .limit(32).map(Map.Entry::getKey).collect(java.util.stream.Collectors.toList());
        }

        void receiverCatalogue(FirFunctionCall call, FirSession session, ScopeSession scopes) {
            if (receiverPrefix == null || receiverCandidates != null || call.getExplicitReceiver() == null ||
                !(call.getCalleeReference() instanceof FirResolvedNamedReference)) return;
            FirResolvedNamedReference reference = (FirResolvedNamedReference) call.getCalleeReference();
            if (!"let".equals(reference.getName().asString()) || !(reference.getSource() instanceof KtPsiSourceElement) ||
                !(reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol) ||
                !"kotlin.let".equals(((FirNamedFunctionSymbol) reference.getResolvedSymbol()).getCallableId().asSingleFqName().asString())) return;
            PsiElement element = ((KtPsiSourceElement) reference.getSource()).getPsi();
            FirExpression receiver = call.getExplicitReceiver();
            FirRegularClass javaType = javaClassLiteralAtCursor(receiver);
            if (javaType == null && !selected(element)) return;
            FirScope scope = javaType == null
                ? kotlinReceiverScope(receiver, session, scopes)
                : javaType.getScopeProvider().getStaticCallableMemberScope(javaType, session, scopes);
            if (!(scope instanceof FirContainingNamesAwareScope)) return;
            FirSyntheticPropertiesScope synthetics = javaType == null && scope instanceof FirTypeScope &&
                receiver.getConeTypeOrNull() != null
                ? FirSyntheticPropertiesScope.Companion.createIfSyntheticNamesProviderIsDefined(
                    session, receiver.getConeTypeOrNull(), (FirTypeScope) scope,
                    ReturnTypeCalculatorForFullBodyResolve.Companion.getDefault(), false)
                : null;
            Set<Name> callableNames = new HashSet<>(((FirContainingNamesAwareScope) scope).getCallableNames());
            if (synthetics != null) callableNames.addAll(synthetics.getCallableNames());
            List<Name> names = new ArrayList<>(callableNames);
            names.sort(Comparator.comparing(Name::asString));
            receiverCandidates = new ArrayList<>();
            for (Name name : names) {
                if (receiverCandidates.size() >= 32) break;
                if (!signatureIdentifier(name.asString()) || !name.asString().startsWith(receiverPrefix)) continue;
                scope.processPropertiesByName(name, symbol -> {
                    boolean supported;
                    if (symbol instanceof FirFieldSymbol) {
                        FirFieldSymbol field = (FirFieldSymbol) symbol;
                        supported = isJavaField(field) && field.getFir().getStatus().isStatic() == (javaType != null);
                    } else {
                        supported = javaType == null && symbol instanceof FirPropertySymbol &&
                            !(symbol instanceof FirSyntheticPropertySymbol) &&
                            isKotlinDeclaration(((FirPropertySymbol) symbol).getFir());
                    }
                    if (supported) addReceiverProperty(name);
                    return Unit.INSTANCE;
                });
                if (synthetics != null) synthetics.processPropertiesByName(name, symbol -> {
                    if (symbol instanceof FirSyntheticPropertySymbol && hasJavaGetter((FirSyntheticPropertySymbol) symbol)) {
                        addReceiverProperty(name);
                    }
                    return Unit.INSTANCE;
                });
                scope.processFunctionsByName(name, symbol -> {
                    if (receiverCandidates.size() >= 32) return Unit.INSTANCE;
                    FirSimpleFunction function = symbol.getFir();
                    if (function.getStatus().isSuspend() || function.getReceiverParameter() != null ||
                        (javaType != null && (!function.getStatus().isStatic() || javaSignatureDeclaration(symbol) == null))) {
                        return Unit.INSTANCE;
                    }
                    List<String> argumentTypes = probeArgumentTypes(function);
                    if (argumentTypes == null) return Unit.INSTANCE;
                    if (receiverCandidates.stream().noneMatch(row -> !row.property && row.name.equals(name.asString()) &&
                        row.argumentTypes.equals(argumentTypes))) {
                        receiverCandidates.add(new ReceiverCandidate(name.asString(), false, argumentTypes));
                    }
                    return Unit.INSTANCE;
                });
            }
        }

        private void addReceiverProperty(Name name) {
            if (receiverCandidates.size() < 32 &&
                receiverCandidates.stream().noneMatch(row -> row.property && row.name.equals(name.asString()))) {
                receiverCandidates.add(new ReceiverCandidate(name.asString(), true, Collections.emptyList()));
            }
        }

        private static boolean hasJavaGetter(FirSyntheticPropertySymbol property) {
            FirSimpleFunction getter = javaSyntheticAccessor(property.getGetterSymbol());
            return getter != null && !getter.getStatus().isStatic();
        }

        private FirRegularClass javaClassLiteralAtCursor(FirExpression receiver) {
            if (!(receiver instanceof FirGetClassCall) || !(receiver.getSource() instanceof KtPsiSourceElement)) return null;
            PsiElement element = ((KtPsiSourceElement) receiver.getSource()).getPsi();
            if (!(element instanceof KtClassLiteralExpression) || !selected(((KtClassLiteralExpression) element).findColonColon())) {
                return null;
            }
            FirExpression argument = ((FirGetClassCall) receiver).getArgument();
            if (!(argument instanceof FirResolvedQualifier)) return null;
            FirClassLikeSymbol<?> symbol = ((FirResolvedQualifier) argument).getSymbol();
            if (!(symbol instanceof FirRegularClassSymbol)) return null;
            FirRegularClass type = ((FirRegularClassSymbol) symbol).getFir();
            return type.getOrigin() instanceof FirDeclarationOrigin.Java ? type : null;
        }

        private static List<String> probeArgumentTypes(FirSimpleFunction function) {
            List<FirValueParameter> parameters = function.getValueParameters();
            if (parameters.size() > 8) return null;
            int required = parameters.size();
            while (required > 0 && (parameters.get(required - 1).getDefaultValue() != null ||
                parameters.get(required - 1).isVararg())) required--;
            SignatureDeclaration java = javaSignatureDeclaration(function.getSymbol());
            List<String> types = new ArrayList<>();
            for (int index = 0; index < required; index++) {
                // Java platform types have flexible Kotlin bounds. Use the JVM
                // signature to choose a concrete argument before verifying the call.
                String type = java == null
                    ? renderSignatureType(parameters.get(index).getReturnTypeRef(), null)
                    : java.parameters.get(index);
                types.add(SIMPLE_ARGUMENT_TYPES.contains(type) ? type : "");
            }
            return types;
        }

        private boolean selected(PsiElement element) {
            return element != null && element.getContainingFile() instanceof KtFile &&
                element.getTextRange().getStartOffset() <= offset && offset < element.getTextRange().getEndOffset() &&
                path.equals(((KtFile) element.getContainingFile()).getVirtualFilePath());
        }

        void typeDefinition(
            FirQualifiedAccessExpression access, ConeKotlinType type, int rank, FirSession session,
            Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets
        ) {
            if (!captureTypeDefinition || rank < typeDefinitionRank ||
                !(access.getCalleeReference() instanceof FirResolvedNamedReference)) return;
            KtSourceElement source = access.getCalleeReference().getSource();
            if (!(source instanceof KtPsiSourceElement)) return;
            PsiElement element = ((KtPsiSourceElement) source).getPsi();
            if (!(element instanceof KtNameReferenceExpression) ||
                !selected(((KtNameReferenceExpression) element).getReferencedNameElement()) ||
                parent(element, KtCallableReferenceExpression.class) != null) return;
            String target = typeDeclarationIdentity(type, session, targets);
            if (rank > typeDefinitionRank) {
                typeDefinitionRank = rank;
                typeDefinitionTarget = target;
                typeDefinitionAmbiguous = false;
            } else if (!Objects.equals(typeDefinitionTarget, target)) {
                typeDefinitionAmbiguous = true;
            }
        }

        private static String typeDeclarationIdentity(
            ConeKotlinType type, FirSession session, Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets
        ) {
            ConeKotlinType lower = type instanceof ConeFlexibleType ? ((ConeFlexibleType) type).getLowerBound() : type;
            ConeKotlinType upper = type instanceof ConeFlexibleType ? ((ConeFlexibleType) type).getUpperBound() : type;
            if (!(lower instanceof ConeClassLikeType) || !(upper instanceof ConeClassLikeType)) return null;
            ConeClassLikeType nominal = (ConeClassLikeType) lower;
            ClassId id = nominal.getLookupTag().getClassId();
            if (id.isLocal() || !id.equals(((ConeClassLikeType) upper).getLookupTag().getClassId())) return null;
            String binary = binaryName(id);
            FirClassLikeSymbol<?> symbol = LookupTagUtilsKt.toSymbol(nominal.getLookupTag(), session);
            if (!(symbol instanceof FirRegularClassSymbol)) return null;
            FirDeclarationOrigin origin = symbol.getFir().getOrigin();
            if (origin instanceof FirDeclarationOrigin.Library || origin instanceof FirDeclarationOrigin.Java) {
                return "binary:" + binary;
            }
            KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(binary);
            if (target == null || !isHierarchyType(target) || !(symbol.getSource() instanceof KtPsiSourceElement)) return null;
            PsiElement psi = ((KtPsiSourceElement) symbol.getSource()).getPsi();
            if (!(psi instanceof KtClassOrObject)) return null;
            KtClassOrObject declaration = (KtClassOrObject) psi;
            return id.equals(declaration.getClassId()) &&
                canonicalPath(declaration.getContainingKtFile()).toString().equals(target.path()) ? binary : null;
        }

        void declaration(FirVariable variable) {
            if (!(variable.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement source = ((KtPsiSourceElement) variable.getSource()).getPsi();
            if (source instanceof KtProperty || source instanceof KtParameter) {
                KtNamedDeclaration declaration = (KtNamedDeclaration) source;
                int rank = lexicalRank(declaration);
                if (rank >= 0) addLexicalCandidate(declaration.getName(), rank);
                record(declaration.getNameIdentifier(), variable);
            }
        }

        void reference(FirResolvedNamedReference reference) {
            if (!(reference.getResolvedSymbol() instanceof FirVariableSymbol<?>)) return;
            FirVariableSymbol<?> symbol = (FirVariableSymbol<?>) reference.getResolvedSymbol();
            if (!(symbol instanceof FirPropertySymbol || symbol instanceof FirValueParameterSymbol) ||
                !(reference.getSource() instanceof KtPsiSourceElement)) return;
            FirVariable variable = symbol.getFir();
            if (symbol instanceof FirSyntheticPropertySymbol) {
                if (receiverPrefix == null || !hasJavaGetter((FirSyntheticPropertySymbol) symbol)) return;
            } else if (!isKotlinDeclaration(variable)) return;
            PsiElement usage = ((KtPsiSourceElement) reference.getSource()).getPsi();
            if (!(usage instanceof KtNameReferenceExpression) ||
                parent(usage, KtImportDirective.class) != null ||
                parent(usage, KtCallableReferenceExpression.class) != null) return;
            record(((KtNameReferenceExpression) usage).getReferencedNameElement(), variable);
        }

        private static boolean isJavaField(FirFieldSymbol field) {
            ClassId owner = field.getCallableId().getClassId();
            return field.getFir() instanceof FirJavaField &&
                owner != null && !owner.isLocal();
        }

        boolean javaFieldCompletion(FirResolvedNamedReference reference) {
            if (receiverPrefix == null || !(reference.getResolvedSymbol() instanceof FirFieldSymbol) ||
                !(reference.getSource() instanceof KtPsiSourceElement)) return false;
            FirFieldSymbol field = (FirFieldSymbol) reference.getResolvedSymbol();
            if (!isJavaField(field)) return false;
            PsiElement source = ((KtPsiSourceElement) reference.getSource()).getPsi();
            if (!(source instanceof KtNameReferenceExpression)) return false;
            PsiElement identifier = ((KtNameReferenceExpression) source).getReferencedNameElement();
            if (!selected(identifier) || !field.getName().asString().equals(identifier.getText()) ||
                !identifier.getText().startsWith(receiverPrefix)) return false;
            // Completion uses the resolved token and type. Field navigation separately
            // requires class-file identity when external field analysis is enabled.
            record(identifier, field.getFir());
            return true;
        }

        private static boolean isKotlinDeclaration(FirVariable variable) {
            // The original declaration proves the origin. The substituted variable
            // still supplies the type displayed at the use of a generic member.
            FirVariable original = variable;
            for (int depth = 0; ClassMembersKt.isSubstitutionOverride(original); depth++) {
                if (depth >= 8) return false;
                original = ClassMembersKt.getOriginalForSubstitutionOverrideAttr(original);
                if (original == null) return false;
            }
            if (original.getSource() instanceof KtPsiSourceElement) {
                PsiElement source = ((KtPsiSourceElement) original.getSource()).getPsi();
                return source instanceof KtProperty || source instanceof KtParameter;
            }
            DeserializedContainerSource container = original.getContainerSource();
            return original.getOrigin() instanceof FirDeclarationOrigin.Library &&
                (container instanceof JvmPackagePartSource || container instanceof KotlinJvmBinarySourceElement);
        }

        private void record(PsiElement identifier, FirVariable variable) {
            if (ambiguous || !selected(identifier)) return;
            int start = identifier.getTextRange().getStartOffset();
            int end = identifier.getTextRange().getEndOffset();
            String name = identifier.getText();
            if (!signatureIdentifier(name) ||
                !matchesSourceName(identifier, variable.getName().asString(), variable.getSymbol().getCallableId())) return;
            FirTypeRef returnType = variable.getReturnTypeRef();
            boolean javaValue = variable instanceof FirJavaField || variable instanceof FirSyntheticProperty;
            String type = javaValue ? renderJavaValueType(returnType) : renderSignatureType(returnType, null);
            if (type == null || type.length() > 1024) return;
            String prefix;
            String kind;
            if (variable instanceof FirValueParameter) {
                PsiElement source = variable.getSource() instanceof KtPsiSourceElement
                    ? ((KtPsiSourceElement) variable.getSource()).getPsi() : null;
                KtParameter parameter = source instanceof KtParameter ? (KtParameter) source : null;
                prefix = parameter != null && parameter.hasValOrVar() ? (parameter.isMutable() ? "var" : "val") : "";
                kind = prefix.isEmpty() ? "PARAMETER" : "PROPERTY";
            } else {
                prefix = variable.isVar() ? "var" : "val";
                kind = variable instanceof FirProperty && ((FirProperty) variable).isLocal() ? "VARIABLE" : "PROPERTY";
            }
            ValueHover next = new ValueHover(start, end, name, prefix, type, kind);
            if (selection == null) selection = next;
            else if (!selection.sameTokenAndType(next)) ambiguous = true;
        }

        private static String renderJavaValueType(FirTypeRef ref) {
            if (!(ref instanceof FirResolvedTypeRef)) return null;
            ConeKotlinType type = ((FirResolvedTypeRef) ref).getType();
            if (!(type instanceof ConeFlexibleType)) return renderSignatureType(type, 0, null);
            ConeFlexibleType platform = (ConeFlexibleType) type;
            String lower = renderSignatureType(platform.getLowerBound(), 0, null);
            String upper = renderSignatureType(platform.getUpperBound(), 0, null);
            if (lower == null || upper == null) return null;
            if (lower.equals(upper)) return lower;
            return (lower + "?").equals(upper) ? lower + "!" : null;
        }

        ValueHover uniqueHover() {
            return ambiguous ? null : selection;
        }
    }

    static final class InferredTypeHint {
        final int start;
        final int end;
        final String name;
        final String type;

        InferredTypeHint(int start, int end, String name, String type) {
            this.start = start;
            this.end = end;
            this.name = name;
            this.type = type;
        }
    }

    /** Source-level declaration types, limited to the requested document window. */
    static final class InferredTypeHints {
        private static final int LIMIT = 200;
        private final String path;
        private final TextRange window;
        private final NavigableMap<Integer, InferredTypeHint> hints = new TreeMap<>();

        InferredTypeHints(String path, TextRange window) {
            this.path = path;
            this.window = window;
        }

        void collect(FirProperty declaration) {
            if (!(declaration.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement element = ((KtPsiSourceElement) declaration.getSource()).getPsi();
            if (element instanceof KtDestructuringDeclarationEntry) {
                collectComponent((KtDestructuringDeclarationEntry) element, declaration);
                return;
            }
            if (!(element instanceof KtProperty)) return;
            KtProperty source = (KtProperty) element;
            PsiElement identifier = source.getNameIdentifier();
            if (identifier == null || !inSignatureDocument(source, path) || source.getTypeReference() != null ||
                source.getInitializer() == null || source.hasDelegate() || source.getReceiverTypeReference() != null) return;
            collectName(identifier, declaration.getName().asString(), declaration.getReturnTypeRef());
        }

        private void collectComponent(KtDestructuringDeclarationEntry entry, FirProperty declaration) {
            PsiElement identifier = entry.getNameIdentifier();
            if (identifier == null || !inSignatureDocument(entry, path) || entry.getTypeReference() != null ||
                !(entry.getParent() instanceof KtDestructuringDeclaration) ||
                !(declaration.getInitializer() instanceof FirComponentCall)) return;
            KtDestructuringDeclaration group = (KtDestructuringDeclaration) entry.getParent();
            int ordinal = group.getEntries().indexOf(entry) + 1;
            FirComponentCall component = (FirComponentCall) declaration.getInitializer();
            if (ordinal <= 0 || component.getComponentIndex() != ordinal ||
                !(component.getCalleeReference() instanceof FirResolvedNamedReference)) return;
            FirResolvedNamedReference binding = (FirResolvedNamedReference) component.getCalleeReference();
            if (!(binding.getResolvedSymbol() instanceof FirFunctionSymbol) ||
                !binding.getName().asString().equals("component" + ordinal)) return;
            collectName(identifier, declaration.getName().asString(), declaration.getReturnTypeRef());
        }

        void collect(FirValueParameter declaration) {
            if (!(declaration.getSource() instanceof KtPsiSourceElement) ||
                !(declaration.getSymbol().getContainingFunctionSymbol() instanceof FirAnonymousFunctionSymbol)) return;
            PsiElement element = ((KtPsiSourceElement) declaration.getSource()).getPsi();
            if (!(element instanceof KtParameter)) return;
            KtParameter parameter = (KtParameter) element;
            PsiElement owner = parameter.getOwnerFunction();
            PsiElement identifier = parameter.getNameIdentifier();
            if (!(owner instanceof KtFunctionLiteral) || identifier == null || !inSignatureDocument(parameter, path) ||
                parameter.getTypeReference() != null || parameter.getDestructuringDeclaration() != null) return;
            KtFunctionLiteral literal = (KtFunctionLiteral) owner;
            if (!literal.hasParameterSpecification() || !literal.getValueParameters().contains(parameter)) return;

            FirAnonymousFunctionSymbol symbol = (FirAnonymousFunctionSymbol) declaration.getSymbol().getContainingFunctionSymbol();
            if (!(symbol.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement resolved = ((KtPsiSourceElement) symbol.getSource()).getPsi();
            if (!literal.equals(resolved) && !(resolved instanceof KtLambdaExpression &&
                literal.equals(((KtLambdaExpression) resolved).getFunctionLiteral()))) return;
            collectName(identifier, declaration.getName().asString(), declaration.getReturnTypeRef());
        }

        private void collectName(PsiElement identifier, String semanticName, FirTypeRef type) {
            String name = identifier.getText();
            if (!"_".equals(name) && name.length() <= 128 && signatureIdentifier(name) && name.equals(semanticName)) {
                collect(identifier, type);
            }
        }

        void collect(FirSimpleFunction declaration) {
            if (!(declaration.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement element = ((KtPsiSourceElement) declaration.getSource()).getPsi();
            if (!(element instanceof KtNamedFunction)) return;
            KtNamedFunction source = (KtNamedFunction) element;
            if (!inSignatureDocument(source, path) || source.getNameIdentifier() == null ||
                source.getTypeReference() != null || source.getEqualsToken() == null || source.getBodyExpression() == null) return;
            KtParameterList parameters = source.getValueParameterList();
            PsiElement closing = parameters == null ? null : parameters.getRightParenthesis();
            if (closing != null) collect(closing, declaration.getReturnTypeRef());
        }

        private void collect(PsiElement anchor, FirTypeRef returnType) {
            int start = anchor.getTextRange().getStartOffset();
            int end = anchor.getTextRange().getEndOffset();
            if (end < window.getStartOffset() || end >= window.getEndOffset() ||
                (hints.size() >= LIMIT && end > hints.lastKey())) return;
            String name = anchor.getText();
            String type = ValueHoverCapture.renderJavaValueType(returnType);
            if (type == null || type.length() > 256) return;
            InferredTypeHint previous = hints.get(end);
            if (previous == null) {
                hints.put(end, new InferredTypeHint(start, end, name, type));
                if (hints.size() > LIMIT) hints.pollLastEntry();
            } else if (previous.start != start || !previous.type.equals(type)) {
                hints.put(end, new InferredTypeHint(start, end, name, ""));
            }
        }

        List<InferredTypeHint> items() {
            List<InferredTypeHint> result = new ArrayList<>();
            for (InferredTypeHint hint : hints.values()) {
                if (!hint.type.isEmpty()) result.add(hint);
            }
            return result;
        }
    }

    private static boolean inSignatureDocument(KtElement element, String signaturePath) {
        return signaturePath == null || signaturePath.equals(element.getContainingKtFile().getVirtualFilePath());
    }

    private static void collectDeclarationSignature(
        FirSimpleFunction function, Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<String, String> signatures, String signaturePath
    ) {
        if (!(function.getSource() instanceof KtPsiSourceElement) || !function.getContextReceivers().isEmpty()) return;
        PsiElement psi = ((KtPsiSourceElement) function.getSource()).getPsi();
        if (!(psi instanceof KtNamedFunction)) return;
        KtNamedFunction source = (KtNamedFunction) psi;
        if (!inSignatureDocument(source, signaturePath)) return;
        KotlinCompilerSymbolExtractor.ExtractedSymbol target = callFunction(source, targets);
        if (target == null || source.getNameIdentifier() == null) return;
        String name = source.getNameIdentifier().getText();
        if (source.getReceiverTypeReference() != null) {
            name = source.getReceiverTypeReference().getText().replaceAll("\\s+", " ") + "." + name;
        }
        String returnType;
        if (source.getTypeReference() != null) {
            returnType = source.getTypeReference().getText().replaceAll("\\s+", " ");
        } else {
            SignatureGenerics generics = signatureGenerics(name, function, false);
            returnType = generics == null ? null : renderSignatureType(function.getReturnTypeRef(), generics.typeScope);
        }
        if (returnType == null) return;
        SignatureDeclaration declaration = kotlinSignatureDeclaration(
            target.identity(), name, source.getValueParameters(), source, function, returnType, false
        );
        if (declaration == null) return;
        String label = (function.getStatus().isSuspend() ? "suspend " : "") + signatureLabel(declaration, new ArrayList<>());
        if (label.length() <= 1024 && label.chars().noneMatch(Character::isISOControl)) signatures.put(target.identity(), label);
    }

    private static String signatureLabel(SignatureDeclaration declaration, List<int[]> labels) {
        StringBuilder label = new StringBuilder(declaration.constructor ? "constructor " : "fun ")
            .append(declaration.name).append('(');
        for (String parameter : declaration.parameters) {
            if (!labels.isEmpty()) label.append(", ");
            int labelStart = label.length();
            label.append(parameter);
            labels.add(new int[] {labelStart, label.length()});
        }
        label.append(')');
        if (declaration.returnType != null) label.append(": ").append(declaration.returnType);
        if (!declaration.constraints.isEmpty()) label.append(" where ").append(String.join(", ", declaration.constraints));
        return label.toString();
    }

    private static int[] trailingPositionalSlot(
        KtValueArgumentList list, Map<KtValueArgument, Integer> ordinals, List<FirValueParameter> parameters,
        int variadic, boolean hasTrailingLambda
    ) {
        if (list == null || list.getTrailingComma() == null) return null;
        List<KtValueArgument> arguments = list.getArguments();
        if (arguments.isEmpty() || arguments.stream().anyMatch(argument -> argument.getArgumentName() != null)) return null;
        Integer last = ordinals.get(arguments.get(arguments.size() - 1));
        if (last == null) return null;
        int next = last + 1;
        if (variadic >= 0 && (last == variadic || next == variadic)) {
            next = variadic;
        } else if (hasTrailingLambda || next >= parameters.size() || parameters.get(next).getDefaultValue() == null) {
            return null;
        }
        return new int[] { list.getTrailingComma().getTextRange().getEndOffset(), next };
    }

    private static boolean isContinuationArgument(FirExpression expression) {
        if (expression instanceof FirWrappedArgumentExpression) {
            return isContinuationArgument(((FirWrappedArgumentExpression) expression).getExpression());
        }
        if (!(expression instanceof FirFunctionCall)) return false;
        FirFunctionCall placeholder = (FirFunctionCall) expression;
        if (!(placeholder.getCalleeReference() instanceof FirResolvedNamedReference) ||
            !placeholder.getArgumentList().getArguments().isEmpty()) return false;
        FirResolvedNamedReference reference = (FirResolvedNamedReference) placeholder.getCalleeReference();
        return reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol &&
            ((FirNamedFunctionSymbol) reference.getResolvedSymbol()).getCallableId().asSingleFqName().asString()
                .equals("kotlin.TODO");
    }

    private static AmbiguousJavaCall ambiguousJavaCall(FirFunctionCall call, FirSession session, ScopeSession scopes) {
        if (call.getOrigin() != FirFunctionCallOrigin.Regular || call instanceof FirImplicitInvokeCall ||
            !(call.getCalleeReference() instanceof FirDiagnosticHolder)) return null;
        FirDiagnosticHolder reference = (FirDiagnosticHolder) call.getCalleeReference();
        if (!(reference.getDiagnostic() instanceof ConeAmbiguityError) ||
            !(reference.getSource() instanceof KtPsiSourceElement)) return null;
        ConeAmbiguityError ambiguity = (ConeAmbiguityError) reference.getDiagnostic();
        Collection<AbstractCandidate> candidates = ambiguity.getCandidates();
        if (ambiguity.getApplicability() != CandidateApplicability.RESOLVED ||
            candidates.size() < 2 || candidates.size() > 4) return null;
        PsiElement name = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(name instanceof KtNameReferenceExpression) || !(name.getParent() instanceof KtCallExpression)) return null;
        KtCallExpression invocation = (KtCallExpression) name.getParent();
        KtValueArgumentList list = invocation.getValueArgumentList();
        if (invocation.getCalleeExpression() != name || list == null || list.getLeftParenthesis() == null ||
            list.getRightParenthesis() == null || !invocation.getLambdaArguments().isEmpty()) return null;
        List<KtValueArgument> arguments = list.getArguments();
        if (arguments.isEmpty() || arguments.size() > 32 ||
            arguments.stream().anyMatch(argument -> argument.getArgumentName() != null || argument.getSpreadElement() != null)) return null;

        KtValueArgument gap = null;
        List<JavaContinuationProbe> probes = new ArrayList<>();
        for (AbstractCandidate candidate : candidates) {
            if (!(candidate instanceof AbstractCallCandidate) || !(candidate.getSymbol() instanceof FirFunctionSymbol) ||
                candidate.getApplicability() != CandidateApplicability.RESOLVED) return null;
            FirFunctionSymbol<?> function = (FirFunctionSymbol<?>) candidate.getSymbol();
            SignatureDeclaration declaration = javaSignatureDeclaration(function);
            if (declaration == null || declaration.variadicParameter != -1 ||
                declaration.parameters.size() != arguments.size()) return null;
            FirScope scope = declaration.constructor ? constructorScope(function.getCallableId().getClassId(), session, scopes) :
                receiverCallableScope(call.getExplicitReceiver(), candidate.getDispatchReceiver(), function,
                    session, scopes, function.getFir().getStatus().isStatic());
            if (scope == null) return null;

            AbstractCallCandidate mapped = (AbstractCallCandidate) candidate;
            if (!mapped.getArgumentMappingInitialized() || mapped.getArgumentMapping().size() != arguments.size()) return null;
            List<FirValueParameter> parameters = function.getFir().getValueParameters();
            JavaContinuationProbe probe = null;
            for (Map.Entry<FirExpression, FirValueParameter> entry : mapped.getArgumentMapping().entrySet()) {
                KtValueArgument source = signatureArgument(entry.getKey(), arguments);
                int ordinal = parameters.indexOf(entry.getValue());
                if (source == null || ordinal < 0 || arguments.get(ordinal) != source) return null;
                if (!isContinuationArgument(entry.getKey())) continue;
                if (probe != null || (gap != null && gap != source)) return null;
                String type = declaration.parameters.get(ordinal);
                if (!isContinuationProbeType(type)) return null;
                gap = source;
                probe = new JavaContinuationProbe(ordinal, type, declaration.identity);
            }
            if (probe == null) return null;
            probes.add(probe);
        }
        if (gap == null || probes.stream().map(probe -> probe.identity).distinct().count() != probes.size()) return null;
        return new AmbiguousJavaCall(canonicalPath(invocation.getContainingKtFile()).toString(),
            gap.getTextRange().getStartOffset(), gap.getTextRange().getEndOffset(), probes);
    }

    private static int kotlinBinaryContinuation(
        FirFunctionCall call, KtCallExpression invocation, FirFunctionSymbol<?> function, FirResolvedArgumentList arguments,
        List<KtValueArgument> sourceArguments, FirSession session, ScopeSession scopes
    ) {
        boolean constructor = function instanceof FirConstructorSymbol;
        if (!constructor && !(function instanceof FirNamedFunctionSymbol)) return -1;
        boolean extension = function.getFir().getReceiverParameter() != null;
        List<FirValueParameter> parameters = function.getFir().getValueParameters();
        int ordinal = -1;
        Name name = null;
        for (Map.Entry<FirExpression, FirValueParameter> mapping : arguments.getMapping().entrySet()) {
            if (!isContinuationArgument(mapping.getKey())) continue;
            if (ordinal >= 0 || mapping.getValue().isVararg()) return -1;
            KtValueArgument psi = signatureArgument(mapping.getKey(), sourceArguments);
            if (psi == null || psi instanceof KtLambdaArgument) return -1;
            ordinal = parameters.indexOf(mapping.getValue());
            name = psi.getArgumentName() == null ? null : psi.getArgumentName().getAsName();
            if (ordinal < 0 || (name != null && !mapping.getValue().getName().equals(name))) return -1;
        }
        if (ordinal < 0 || (name == null && sourceArguments.stream().anyMatch(
            argument -> argument.getArgumentName() != null || argument instanceof KtLambdaArgument))) return -1;

        List<FirFunctionSymbol<?>> overloads = new ArrayList<>();
        if (constructor) {
            Name sourceName = calleeName(invocation);
            ClassId classId = function.getCallableId().getClassId();
            if (classId == null || sourceName == null) return -1;
            Name className = classId.getShortClassName();
            if (classId.isNestedClass() || !selectsKotlinLibraryPackage(invocation, classId.getPackageFqName(), className)
                || !hasUnshadowedTopLevelCall(invocation, sourceName.asString())) return -1;
            FirSymbolProvider provider = FirSymbolProviderKt.getSymbolProvider(session);
            if (!provider.getTopLevelFunctionSymbols(classId.getPackageFqName(), className).isEmpty()
                || !provider.getTopLevelPropertySymbols(classId.getPackageFqName(), className).isEmpty()) return -1;
            FirScope scope = constructorScope(classId, session, scopes, true);
            if (scope == null) return -1;
            scope.processDeclaredConstructors(candidate -> {
                overloads.add(candidate);
                return Unit.INSTANCE;
            });
        } else if (function.getCallableId().getClassId() == null) {
            FqName pkg = function.getCallableId().getPackageName();
            FirSymbolProvider provider = FirSymbolProviderKt.getSymbolProvider(session);
            if (extension) {
                if (!selectsImportedLibraryExtension(call, invocation, pkg, function.getName(), session, scopes)
                    || !provider.getTopLevelPropertySymbols(pkg, function.getName()).isEmpty()) return -1;
            } else {
                if (!selectsKotlinLibraryPackage(invocation, pkg, function.getName())) return -1;
                Name sourceName = calleeName(invocation);
                if (name == null && (sourceName == null ||
                    (!hasExactPackageQualifier(invocation, pkg) &&
                        !hasUnshadowedTopLevelCall(invocation, sourceName.asString())) ||
                    !provider.getTopLevelPropertySymbols(pkg, function.getName()).isEmpty() ||
                    provider.getClassLikeSymbolByClassId(new ClassId(pkg, function.getName())) != null)) return -1;
            }
            overloads.addAll(provider.getTopLevelFunctionSymbols(pkg, function.getName()));
        } else {
            Name sourceName = calleeName(invocation);
            if (extension || (name == null && (sourceName == null ||
                !hasUnshadowedTopLevelCall(invocation, sourceName.asString())))) return -1;
            FirExpression receiver = call.getExplicitReceiver();
            FirExpression dispatch = call.getDispatchReceiver();
            FirScope scope = receiver != null && !(receiver instanceof FirResolvedQualifier) && dispatch != null &&
                !function.getFir().getStatus().isStatic()
                ? kotlinReceiverScope(dispatch, session, scopes)
                : receiverCallableScope(receiver, dispatch, function, session, scopes, function.getFir().getStatus().isStatic());
            if (scope == null) return -1;
            if (name == null && hasPropertiesNamed(scope, function.getName())) return -1;
            scope.processFunctionsByName(function.getName(), candidate -> {
                overloads.add(candidate);
                return Unit.INSTANCE;
            });
        }
        // Nothing can select a more specific overload. A positional gap requires a unique callable;
        // a named gap can also distinguish overloads by the parameter name.
        FirFunctionSymbol<?> declaration = continuationDeclaration(function);
        if (name == null) {
            return overloads.size() == 1 && continuationDeclaration(overloads.get(0)) == declaration ? ordinal : -1;
        }
        boolean selected = false;
        for (FirFunctionSymbol<?> candidate : overloads) {
            if (continuationDeclaration(candidate) == declaration) {
                if (selected) return -1;
                selected = true;
                continue;
            }
            for (FirValueParameter parameter : candidate.getFir().getValueParameters()) {
                if (parameter.getName().equals(name)) return -1;
            }
        }
        return selected ? ordinal : -1;
    }

    private static FirFunctionSymbol<?> continuationDeclaration(FirFunctionSymbol<?> symbol) {
        FirNamedFunctionSymbol original = symbol instanceof FirNamedFunctionSymbol
            ? kotlinLibraryDeclaration((FirNamedFunctionSymbol) symbol) : null;
        return original == null ? symbol : original;
    }

    private static boolean hasExactPackageQualifier(KtCallExpression call, FqName pkg) {
        return !pkg.isRoot() && call.getParent() instanceof KtDotQualifiedExpression &&
            ((KtDotQualifiedExpression) call.getParent()).getSelectorExpression() == call &&
            pkg.asString().equals(((KtDotQualifiedExpression) call.getParent()).getReceiverExpression().getText());
    }

    private static boolean selectsKotlinLibraryPackage(KtCallExpression call, FqName pkg, Name name) {
        if (call.getParent() instanceof KtDotQualifiedExpression &&
            ((KtDotQualifiedExpression) call.getParent()).getSelectorExpression() == call) {
            return hasExactPackageQualifier(call, pkg);
        }
        return explicitlyImportsLibraryCallable(call, pkg, name);
    }

    private static boolean selectsImportedLibraryExtension(
        FirFunctionCall call, KtCallExpression invocation, FqName pkg, Name name, FirSession session, ScopeSession scopes
    ) {
        if (!(invocation.getParent() instanceof KtQualifiedExpression)
            || ((KtQualifiedExpression) invocation.getParent()).getSelectorExpression() != invocation
            || !(invocation.getCalleeExpression() instanceof KtNameReferenceExpression)
            || !explicitlyImportsLibraryCallable(invocation, pkg, name)) return false;
        String sourceName = ((KtNameReferenceExpression) invocation.getCalleeExpression()).getReferencedName();

        if (!hasUnshadowedTopLevelCall(invocation, sourceName)) return false;

        FirExpression receiver = call.getExtensionReceiver();
        FirScope scope = receiver == null ? null : kotlinReceiverScope(receiver, session, scopes);
        if (scope == null) return false;
        Name lookup = Name.identifier(sourceName);
        List<FirFunctionSymbol<?>> members = new ArrayList<>();
        scope.processFunctionsByName(lookup, candidate -> {
            members.add(candidate);
            return Unit.INSTANCE;
        });
        return members.isEmpty() && !hasPropertiesNamed(scope, lookup);
    }

    private static boolean hasPropertiesNamed(FirScope scope, Name name) {
        List<FirCallableSymbol<?>> members = new ArrayList<>();
        scope.processPropertiesByName(name, candidate -> {
            members.add(candidate);
            return Unit.INSTANCE;
        });
        return !members.isEmpty();
    }

    private static Name calleeName(KtCallExpression invocation) {
        return invocation.getCalleeExpression() instanceof KtNameReferenceExpression
            ? ((KtNameReferenceExpression) invocation.getCalleeExpression()).getReferencedNameAsName()
            : null;
    }

    private static boolean hasUnshadowedTopLevelCall(KtCallExpression invocation, String sourceName) {
        // Receiver members and scoped extensions take priority over an explicit import.
        // This context has no implicit receiver. Refuse visible names that might shadow the import.
        PsiElement owner = invocation.getParent();
        while (!(owner instanceof KtDeclaration) && !(owner instanceof KtFile)) {
            if (owner instanceof KtLambdaExpression) return false;
            owner = owner.getParent();
        }
        if (!(owner instanceof KtNamedFunction)) return false;
        KtNamedFunction function = (KtNamedFunction) owner;
        if (!function.isTopLevel() || function.getReceiverTypeReference() != null || !function.getContextReceivers().isEmpty()
            || sourceName.equals(function.getName())) return false;
        for (KtNamedDeclaration declaration : PsiTreeUtil.findChildrenOfType(function, KtNamedDeclaration.class)) {
            if (sourceName.equals(declaration.getName())) return false;
        }

        return true;
    }

    private static boolean explicitlyImportsLibraryCallable(KtCallExpression call, FqName pkg, Name name) {
        if (!(call.getCalleeExpression() instanceof KtNameReferenceExpression)) return false;
        String callee = ((KtNameReferenceExpression) call.getCalleeExpression()).getReferencedName();
        FqName explicit = null;
        for (KtImportDirective directive : call.getContainingKtFile().getImportDirectives()) {
            FqName imported = directive.getImportedFqName();
            if (directive.isAllUnder() || imported == null || imported.isRoot()) continue;
            String alias = directive.getAliasName();
            if (!callee.equals(alias == null ? imported.shortName().asString() : alias)) continue;
            if (explicit != null) return false;
            explicit = imported;
        }
        return pkg.child(name).equals(explicit);
    }

    private static boolean isContinuationProbeType(String type) {
        return type.matches("Boolean|Byte|Char|Short|Int|Long|Float|Double|String|CharSequence");
    }

    private static JavaContinuation javaContinuation(
        FirFunctionCall call, FirFunctionSymbol<?> function, FirResolvedArgumentList arguments,
        FirSession session, ScopeSession scopeSession
    ) {
        List<FirValueParameter> parameters = function.getFir().getValueParameters();
        List<Integer> ordinals = new ArrayList<>();
        for (Map.Entry<FirExpression, FirValueParameter> mapping : arguments.getMapping().entrySet()) {
            FirExpression expression = mapping.getKey();
            boolean temporary = expression instanceof FirVarargArgumentsExpression
                ? ((FirVarargArgumentsExpression) expression).getArguments().stream().anyMatch(KotlinCompilerUsageExtractor::isContinuationArgument)
                : isContinuationArgument(expression);
            int ordinal = parameters.indexOf(mapping.getValue());
            if (temporary && ordinal >= 0 && !ordinals.contains(ordinal)) ordinals.add(ordinal);
        }
        if (ordinals.isEmpty()) return JavaContinuation.EMPTY;

        boolean isStatic = function.getFir().getStatus().isStatic();
        boolean constructor = function instanceof FirConstructorSymbol;
        FirScope scope = constructor
            ? constructorScope(function.getCallableId().getClassId(), session, scopeSession)
            : receiverCallableScope(call.getExplicitReceiver(), call.getDispatchReceiver(), function, session, scopeSession, isStatic);
        if (scope == null) return JavaContinuation.EMPTY;

        List<FirFunctionSymbol<?>> overloads = new ArrayList<>();
        if (constructor) {
            scope.processDeclaredConstructors(candidate -> {
                overloads.add(candidate);
                return Unit.INSTANCE;
            });
        } else {
            scope.processFunctionsByName(function.getName(), candidate -> {
                overloads.add(candidate);
                return Unit.INSTANCE;
            });
        }

        // A temporary Nothing value is neutral only where all alternatives have the same slot.
        List<Integer> neutralOrdinals = new ArrayList<>(ordinals);
        Map<String, JavaContinuationProbe> probes = new LinkedHashMap<>();
        String jvmName = constructor ? "<init>" : function.getName().asString();
        String selectedDescriptor = jvmDescriptor(function.getFir(), jvmName);
        boolean selectedPresent = false;
        for (FirFunctionSymbol<?> candidate : overloads) {
            FirFunction declaration = candidate.getFir();
            List<FirValueParameter> slots = declaration.getValueParameters();
            SignatureDeclaration signature = javaSignatureDeclaration(candidate);
            if (declaration.getStatus().isStatic() != isStatic || slots.size() != parameters.size() ||
                signature == null) return JavaContinuation.EMPTY;
            neutralOrdinals.removeIf(ordinal -> !sameContinuationSlot(parameters.get(ordinal), slots.get(ordinal)));
            for (int ordinal : ordinals) {
                String type = signature.parameters.get(ordinal);
                if (isContinuationProbeType(type)) {
                    probes.putIfAbsent(ordinal + ":" + signature.identity, new JavaContinuationProbe(ordinal, type, signature.identity));
                }
            }
            if (candidate.getCallableId().equals(function.getCallableId()) &&
                jvmDescriptor(declaration, jvmName).equals(selectedDescriptor)) selectedPresent = true;
        }
        if (!selectedPresent) return JavaContinuation.EMPTY;
        neutralOrdinals.sort(Integer::compare);
        List<JavaContinuationProbe> typed = new ArrayList<>();
        if (probes.size() <= 64) {
            for (JavaContinuationProbe probe : probes.values()) {
                if (!neutralOrdinals.contains(probe.ordinal)) typed.add(probe);
            }
        }
        return new JavaContinuation(neutralOrdinals, typed);
    }

    private static boolean sameContinuationSlot(FirValueParameter left, FirValueParameter right) {
        return left.isVararg() == right.isVararg() && left.getReturnTypeRef() instanceof FirResolvedTypeRef &&
            right.getReturnTypeRef() instanceof FirResolvedTypeRef &&
            ((FirResolvedTypeRef) left.getReturnTypeRef()).getType().equals(((FirResolvedTypeRef) right.getReturnTypeRef()).getType());
    }

    private static FirScope constructorScope(ClassId classId, FirSession session, ScopeSession scopes) {
        return constructorScope(classId, session, scopes, false);
    }

    private static FirScope constructorScope(ClassId classId, FirSession session, ScopeSession scopes, boolean generics) {
        if (classId == null || classId.isLocal()) return null;
        FirClassLikeSymbol<?> symbol = FirSymbolProviderKt.getSymbolProvider(session).getClassLikeSymbolByClassId(classId);
        if (!(symbol instanceof FirRegularClassSymbol)) return null;
        FirRegularClass type = ((FirRegularClassSymbol) symbol).getFir();
        if (!generics && !type.getTypeParameters().isEmpty()) return null;
        return type.getScopeProvider().getUseSiteMemberScope(type, session, scopes, FirResolvePhase.BODY_RESOLVE);
    }

    static FirScope kotlinReceiverScope(FirExpression receiver, FirSession session, ScopeSession scopes) {
        ConeKotlinType type = receiver.getConeTypeOrNull();
        if (type instanceof ConeClassLikeType && type.getTypeArguments().length > 0) {
            return ScopeUtilsKt.scope(type, session, scopes, CallableCopyTypeCalculator.DoNothing.INSTANCE, FirResolvePhase.BODY_RESOLVE);
        }
        return instanceCallableScope(type, session, scopes);
    }

    private static FirScope receiverCallableScope(
        FirExpression receiver, FirExpression dispatch, FirFunctionSymbol<?> function,
        FirSession session, ScopeSession scopes, boolean isStatic
    ) {
        if (receiver == null) return null;
        if (isStatic) {
            if (!(receiver instanceof FirResolvedQualifier)) return null;
            FirResolvedQualifier qualifier = (FirResolvedQualifier) receiver;
            if (!(qualifier.getSymbol() instanceof FirRegularClassSymbol) ||
                !Objects.equals(qualifier.getClassId(), function.getCallableId().getClassId())) return null;
            FirRegularClass type = ((FirRegularClassSymbol) qualifier.getSymbol()).getFir();
            return type.getScopeProvider().getStaticCallableMemberScope(type, session, scopes);
        }
        if (receiver instanceof FirResolvedQualifier) return null;
        return dispatch == null ? null : instanceCallableScope(dispatch.getConeTypeOrNull(), session, scopes);
    }

    private static FirScope instanceCallableScope(ConeKotlinType resolved, FirSession session, ScopeSession scopes) {
        ConeClassLikeType lower = classLikeType(resolved instanceof ConeFlexibleType ?
            ((ConeFlexibleType) resolved).getLowerBound() : resolved);
        ConeClassLikeType upper = classLikeType(resolved instanceof ConeFlexibleType ?
            ((ConeFlexibleType) resolved).getUpperBound() : resolved);
        if (lower == null || upper == null || !lower.getLookupTag().getClassId().equals(upper.getLookupTag().getClassId())) {
            return null;
        }
        FirClassLikeSymbol<?> symbol = FirSymbolProviderKt.getSymbolProvider(session)
            .getClassLikeSymbolByClassId(lower.getLookupTag().getClassId());
        if (!(symbol instanceof FirRegularClassSymbol)) return null;
        FirRegularClass type = ((FirRegularClassSymbol) symbol).getFir();
        return type.getScopeProvider().getUseSiteMemberScope(type, session, scopes, FirResolvePhase.BODY_RESOLVE);
    }

    private static ConeClassLikeType classLikeType(ConeKotlinType type) {
        if (!(type instanceof ConeClassLikeType) || type.getTypeArguments().length != 0) return null;
        return (ConeClassLikeType) type;
    }

    private static SignatureDeclaration signatureDeclaration(
        FirFunctionSymbol<?> symbol, Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets, Path friendPath
    ) {
        FirFunctionSymbol<?> original = symbol instanceof FirNamedFunctionSymbol
            ? originalSubstitutionFunction((FirNamedFunctionSymbol) symbol) : symbol;
        if (symbol instanceof FirConstructorSymbol) {
            FirConstructor expanded = TypeAliasConstructorsSubstitutingScopeKt.getOriginalConstructorIfTypeAlias(
                ((FirConstructorSymbol) symbol).getFir());
            if (expanded != null) original = expanded.getSymbol();
        }
        if (original == null || !(original.getSource() instanceof KtPsiSourceElement)) {
            SignatureDeclaration java = javaSignatureDeclaration(symbol);
            return java != null ? java : kotlinBinarySignatureDeclaration(symbol, friendPath);
        }
        PsiElement declaration = ((KtPsiSourceElement) original.getSource()).getPsi();
        if (symbol instanceof FirConstructorSymbol) {
            KtConstructor<?> constructor = sourceConstructor(declaration);
            if (constructor == null) return null;
            KtClassOrObject owner = constructor.getContainingClassOrObject();
            PsiElement identifier = constructorIdentifier(constructor);
            if (!(owner instanceof KtClass) || owner.hasModifier(KtTokens.VALUE_KEYWORD) ||
                owner.getNameIdentifier() == null || identifier == null ||
                !Objects.equals(owner.getClassId(), original.getCallableId().getClassId())) return null;
            KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(declarationTargetKey(
                canonicalPath(constructor.getContainingKtFile()), identifier.getTextRange().getStartOffset(), "CONSTRUCTOR"
            ));
            if (target == null) return null;
            return kotlinSignatureDeclaration(target.identity(), owner.getNameIdentifier().getText(),
                constructor.getValueParameters(), owner, symbol.getFir(), null, true);
        }
        if (!(symbol instanceof FirNamedFunctionSymbol) || !(declaration instanceof KtNamedFunction)) return null;
        KtNamedFunction function = (KtNamedFunction) declaration;
        KotlinCompilerSymbolExtractor.ExtractedSymbol target = callFunction(function, targets);
        if (target == null || function.getNameIdentifier() == null) return null;
        if (original != symbol) {
            return kotlinFirSignatureDeclaration(target.identity(), function.getNameIdentifier().getText(),
                symbol.getFir(), SignatureOrigin.KOTLIN_SOURCE, false);
        }
        String returnType = function.getTypeReference() == null ? null :
            function.getTypeReference().getText().replaceAll("\\s+", " ");
        return kotlinSignatureDeclaration(target.identity(), function.getNameIdentifier().getText(),
            function.getValueParameters(), function, symbol.getFir(), returnType, false);
    }

    private static SignatureDeclaration kotlinSignatureDeclaration(
        String identity, String name, List<KtParameter> parameters, KtTypeParameterListOwner source,
        FirFunction function, String returnType, boolean constructor
    ) {
        List<FirValueParameter> resolved = function.getValueParameters();
        if (parameters.size() != resolved.size() || parameters.size() > 32) return null;
        SignatureGenerics generics = signatureGenerics(name, function, constructor);
        if (generics == null) {
            // The compiler has already verified this source binding. Preserve its declared
            // spelling when the FIR renderer cannot express the type parameter list.
            generics = sourceSignatureGenerics(name, source, constructor);
        }
        List<String> labels = new ArrayList<>();
        int variadic = -1;
        for (int i = 0; i < parameters.size(); i++) {
            KtParameter parameter = parameters.get(i);
            if (parameter.getNameIdentifier() == null || parameter.getTypeReference() == null ||
                !resolved.get(i).getName().asString().equals(parameter.getName())) return null;
            if (parameter.isVarArg()) variadic = i;
            labels.add((parameter.isVarArg() ? "vararg " : "") + parameter.getNameIdentifier().getText() + ": "
                + parameter.getTypeReference().getText().replaceAll("\\s+", " ")
                + (parameter.hasDefaultValue() ? " = …" : ""));
        }
        return new SignatureDeclaration(identity, generics.displayName, labels, returnType, variadic,
            SignatureOrigin.KOTLIN_SOURCE, constructor, generics.constraints);
    }

    private static SignatureGenerics sourceSignatureGenerics(String name, KtTypeParameterListOwner source, boolean constructor) {
        if (source.getTypeParameterList() == null) {
            return new SignatureGenerics(name, Collections.emptyList(), Collections.emptySet());
        }
        String parameters = source.getTypeParameterList().getText().replaceAll("\\s+", " ");
        List<String> constraints = new ArrayList<>();
        source.getTypeConstraints().forEach(constraint -> constraints.add(constraint.getText().replaceAll("\\s+", " ")));
        String displayName = constructor ? name + parameters : parameters + " " + name;
        return new SignatureGenerics(displayName, constraints, Collections.emptySet());
    }

    private static SignatureDeclaration javaSignatureDeclaration(FirFunctionSymbol<?> symbol) {
        FirFunction function = symbol.getFir();
        if (!(function instanceof FirJavaMethod || function instanceof FirJavaConstructor ||
            function.getOrigin() instanceof FirDeclarationOrigin.Enhancement) ||
            !function.getTypeParameters().isEmpty()) return null;
        boolean constructor = symbol instanceof FirConstructorSymbol;
        if (!(constructor || symbol instanceof FirNamedFunctionSymbol)) return null;
        ClassId classId = symbol.getCallableId().getClassId();
        String owner = externalCallableOwner(classId, function.getContainerSource());
        if (owner == null || (constructor && classId == null)) return null;
        String name = constructor ? classId.getShortClassName().asString() : symbol.getName().asString();
        String jvmName = constructor ? "<init>" : name;
        String descriptor = jvmDescriptor(function, jvmName);
        Type[] types = Type.getArgumentTypes(descriptor);
        List<FirValueParameter> parameters = function.getValueParameters();
        if (types.length != parameters.size() || types.length > 32) return null;
        List<String> labels = new ArrayList<>();
        int variadic = -1;
        for (int i = 0; i < types.length; i++) {
            Type type = types[i];
            boolean vararg = parameters.get(i).isVararg();
            if (vararg) {
                if (type.getSort() != Type.ARRAY || i != types.length - 1) return null;
                variadic = i;
                type = Type.getType(type.getDescriptor().substring(1));
            }
            String label = javaSignatureType(type);
            if (label == null) return null;
            labels.add(vararg ? "vararg " + label : label);
        }
        Type result = Type.getReturnType(descriptor);
        if (constructor && result.getSort() != Type.VOID) return null;
        String returnType = constructor ? null : result.getSort() == Type.VOID ? "Unit" : javaSignatureType(result);
        if (!constructor && returnType == null) return null;
        return new SignatureDeclaration(owner + "#" + jvmName + descriptor, name, labels, returnType, variadic, SignatureOrigin.JAVA, constructor);
    }

    private static SignatureDeclaration kotlinBinarySignatureDeclaration(FirFunctionSymbol<?> symbol) {
        return kotlinBinarySignatureDeclaration(symbol, null);
    }

    private static SignatureDeclaration kotlinBinarySignatureDeclaration(FirFunctionSymbol<?> symbol, Path friendPath) {
        boolean constructor = symbol instanceof FirConstructorSymbol;
        if (!constructor && !(symbol instanceof FirNamedFunctionSymbol)) return null;
        FirFunction function = symbol.getFir();
        FirFunctionSymbol<?> declaration = constructor ? symbol : kotlinLibraryDeclaration((FirNamedFunctionSymbol) symbol);
        if (declaration == null || !isKotlinLibraryFunction(declaration.getFir()) ||
            !function.getStatus().getHasStableParameterNames() ||
            !function.getContextReceivers().isEmpty() ||
            (constructor && function.getStatus().isInner())) return null;
        FirFunction original = declaration.getFir();
        DeserializedContainerSource container = original.getContainerSource();
        ClassId classId = declaration.getCallableId().getClassId();
        if (constructor && classId == null) return null;
        String name = constructor ? classId.getShortClassName().asString() : symbol.getName().asString();
        String jvmName = constructor ? "<init>" : name;
        String owner = externalCallableOwner(classId, container);
        if (owner == null || !signatureIdentifier(name)) return null;
        String descriptor = jvmDescriptor(original, jvmName);
        jvmName = friendJvmMemberName(friendPath, declaration, owner, jvmName, descriptor);
        if (jvmName == null) return null;
        int receiverCount = function.getReceiverParameter() == null ? 0 : 1;
        boolean suspend = function.getStatus().isSuspend();
        Type[] jvmParameters = Type.getArgumentTypes(descriptor);
        List<FirValueParameter> parameters = function.getValueParameters();
        int sourceParameterCount = parameters.size() + receiverCount;
        if (parameters.size() > 32 || jvmParameters.length != sourceParameterCount + (suspend ? 1 : 0)) return null;
        if (suspend && (!"Lkotlin/coroutines/Continuation;".equals(jvmParameters[sourceParameterCount].getDescriptor())
            || !"Ljava/lang/Object;".equals(Type.getReturnType(descriptor).getDescriptor()))) return null;
        return kotlinFirSignatureDeclaration(owner + "#" + jvmName + descriptor, name, function,
            SignatureOrigin.KOTLIN_BINARY, constructor);
    }

    private static SignatureDeclaration kotlinFirSignatureDeclaration(
        String identity, String name, FirFunction function, SignatureOrigin origin, boolean constructor
    ) {
        SignatureGenerics generics = signatureGenerics(name, function, constructor);
        if (generics == null) return null;
        List<FirValueParameter> parameters = function.getValueParameters();
        if (parameters.size() > 32) return null;
        List<String> labels = new ArrayList<>();
        int variadic = -1;
        for (int index = 0; index < parameters.size(); index++) {
            FirValueParameter parameter = parameters.get(index);
            String parameterName = parameter.getName().asString();
            if (!signatureIdentifier(parameterName)) return null;
            String type;
            if (parameter.isVararg()) {
                if (variadic >= 0 || !(parameter.getReturnTypeRef() instanceof FirResolvedTypeRef)) return null;
                variadic = index;
                ConeKotlinType arrayType = ((FirResolvedTypeRef) parameter.getReturnTypeRef()).getType();
                type = renderSignatureType(ArrayUtilsKt.varargElementType(arrayType), 0, generics.typeScope);
            } else {
                type = renderSignatureType(parameter.getReturnTypeRef(), generics.typeScope);
            }
            if (type == null) return null;
            labels.add((parameter.isVararg() ? "vararg " : "") + parameterName + ": " + type +
                (parameter.getDefaultValue() != null ? " = …" : ""));
        }
        String returnType = constructor ? null : renderSignatureType(function.getReturnTypeRef(), generics.typeScope);
        if (!constructor && returnType == null) return null;
        return new SignatureDeclaration(identity, generics.displayName, labels, returnType,
            variadic, origin, constructor, generics.constraints);
    }

    private static final class SignatureGenerics {
        final String displayName;
        final List<String> constraints;
        final Set<FirTypeParameterSymbol> typeScope;

        SignatureGenerics(String displayName, List<String> constraints, Set<FirTypeParameterSymbol> typeScope) {
            this.displayName = displayName;
            this.constraints = constraints;
            this.typeScope = typeScope;
        }
    }

    private static SignatureGenerics signatureGenerics(String name, FirFunction function, boolean constructor) {
        List<FirTypeParameterRef> typeParameters = function.getTypeParameters();
        if (typeParameters.size() > 8) return null;
        Set<FirTypeParameterSymbol> typeScope = new HashSet<>();
        for (FirTypeParameterRef parameter : typeParameters) {
            if (!typeScope.add(parameter.getSymbol())) return null;
        }
        List<String> typeLabels = new ArrayList<>();
        List<String> constraints = new ArrayList<>();
        Set<String> typeNames = new HashSet<>();
        for (FirTypeParameterRef reference : typeParameters) {
            FirTypeParameter parameter = reference.getSymbol().getFir();
            String parameterName = parameter.getName().asString();
            if (!signatureIdentifier(parameterName) || !typeNames.add(parameterName) || parameter.getBounds().size() > 8) return null;
            List<String> bounds = new ArrayList<>();
            for (FirTypeRef bound : parameter.getBounds()) {
                if (!(bound instanceof FirResolvedTypeRef)) return null;
                ConeKotlinType type = ((FirResolvedTypeRef) bound).getType();
                if (isImplicitTypeParameterBound(type)) continue;
                String rendered = renderSignatureType(type, 0, typeScope);
                if (rendered == null) return null;
                bounds.add(rendered);
            }
            String prefix = parameter.isReified() ? "reified " : "";
            typeLabels.add(prefix + parameterName + (bounds.size() == 1 ? " : " + bounds.get(0) : ""));
            if (bounds.size() > 1) {
                for (String bound : bounds) constraints.add(parameterName + " : " + bound);
            }
        }
        String displayName = name;
        if (!typeLabels.isEmpty()) {
            String generics = "<" + String.join(", ", typeLabels) + ">";
            displayName = constructor ? name + generics : generics + " " + name;
        }
        return new SignatureGenerics(displayName, constraints, typeScope);
    }

    private static boolean isImplicitTypeParameterBound(ConeKotlinType type) {
        return type instanceof ConeClassLikeType && type.getNullability() == ConeNullability.NULLABLE &&
            ((ConeClassLikeType) type).getLookupTag().getClassId().asSingleFqName().asString().equals("kotlin.Any");
    }

    private static boolean signatureIdentifier(String name) {
        return !name.isEmpty() && name.codePoints().allMatch(character -> character != '$' &&
            !Character.isIdentifierIgnorable(character) && Character.isUnicodeIdentifierPart(character)) &&
            (name.charAt(0) == '_' || Character.isUnicodeIdentifierStart(name.codePointAt(0)));
    }

    private static String renderSignatureType(FirTypeRef ref, Set<FirTypeParameterSymbol> typeScope) {
        if (!(ref instanceof FirResolvedTypeRef)) return null;
        return renderSignatureType(((FirResolvedTypeRef) ref).getType(), 0, typeScope);
    }

    private static String renderSignatureType(ConeKotlinType type, int depth, Set<FirTypeParameterSymbol> typeScope) {
        if (type == null || depth > 4) return null;
        if (type instanceof ConeTypeParameterType) {
            FirTypeParameterSymbol parameter = ((ConeTypeParameterType) type).getLookupTag().getTypeParameterSymbol();
            if (typeScope != null && !typeScope.contains(parameter)) return null;
            String name = parameter.getName().asString();
            return signatureIdentifier(name) ? name + (type.getNullability() == ConeNullability.NULLABLE ? "?" : "") : null;
        }
        if (type instanceof ConeDefinitelyNotNullType) {
            ConeKotlinType original = ((ConeDefinitelyNotNullType) type).getOriginal();
            if (!(original instanceof ConeTypeParameterType)) return null;
            FirTypeParameterSymbol parameter = ((ConeTypeParameterType) original).getLookupTag().getTypeParameterSymbol();
            return (typeScope == null || typeScope.contains(parameter)) && signatureIdentifier(parameter.getName().asString())
                ? parameter.getName().asString() + " & Any" : null;
        }
        if (!(type instanceof ConeClassLikeType) || type.getNullability() == ConeNullability.UNKNOWN) return null;
        ClassId classId = ((ConeClassLikeType) type).getLookupTag().getClassId();
        if (classId.isLocal() || !signatureIdentifier(classId.getShortClassName().asString())) return null;
        String name = classId.getShortClassName().asString();
        ConeTypeProjection[] arguments = type.getTypeArguments();
        if (arguments.length > 8) return null;
        if (arguments.length > 0) {
            List<String> rendered = new ArrayList<>();
            for (ConeTypeProjection projection : arguments) {
                switch (projection.getKind()) {
                    case STAR: rendered.add("*"); break;
                    case IN: case OUT: case INVARIANT:
                        if (!(projection instanceof ConeKotlinTypeProjection)) return null;
                        String argument = renderSignatureType(((ConeKotlinTypeProjection) projection).getType(), depth + 1, typeScope);
                        if (argument == null) return null;
                        rendered.add((projection.getKind() == ProjectionKind.IN ? "in " :
                            projection.getKind() == ProjectionKind.OUT ? "out " : "") + argument);
                        break;
                    default: return null;
                }
            }
            name += "<" + String.join(", ", rendered) + ">";
        }
        return name + (type.getNullability() == ConeNullability.NULLABLE ? "?" : "");
    }

    private static String javaSignatureType(Type type) {
        switch (type.getSort()) {
            case Type.BOOLEAN: return "Boolean";
            case Type.CHAR: return "Char";
            case Type.BYTE: return "Byte";
            case Type.SHORT: return "Short";
            case Type.INT: return "Int";
            case Type.FLOAT: return "Float";
            case Type.LONG: return "Long";
            case Type.DOUBLE: return "Double";
            case Type.OBJECT:
                switch (type.getInternalName()) {
                    case "java/lang/String": return "String";
                    case "java/lang/CharSequence": return "CharSequence";
                    default: return null;
                }
            case Type.ARRAY:
                String element = javaSignatureType(type.getElementType());
                if (element == null) return null;
                String array = type.getElementType().getSort() == Type.OBJECT ? "Array<" + element + ">" : element + "Array";
                for (int i = 1; i < type.getDimensions(); i++) array = "Array<" + array + ">";
                return array;
            default: return null;
        }
    }

    enum SignatureOrigin { KOTLIN_SOURCE, JAVA, KOTLIN_BINARY }

    private static final class SignatureDeclaration {
        final String identity;
        final String name;
        final List<String> parameters;
        final String returnType;
        final int variadicParameter;
        final SignatureOrigin origin;
        final boolean constructor;
        final List<String> constraints;

        SignatureDeclaration(String identity, String name, List<String> parameters, String returnType,
                             int variadicParameter, SignatureOrigin origin, boolean constructor) {
            this(identity, name, parameters, returnType, variadicParameter, origin, constructor, Collections.emptyList());
        }

        SignatureDeclaration(String identity, String name, List<String> parameters, String returnType,
                             int variadicParameter, SignatureOrigin origin, boolean constructor, List<String> constraints) {
            this.identity = identity;
            this.name = name;
            this.parameters = parameters;
            this.returnType = returnType;
            this.variadicParameter = variadicParameter;
            this.origin = origin;
            this.constructor = constructor;
            this.constraints = constraints;
        }
    }

    private static KtValueArgument argumentPsi(FirExpression expression) {
        if (!(expression.getSource() instanceof KtPsiSourceElement)) return null;
        PsiElement psi = ((KtPsiSourceElement) expression.getSource()).getPsi();
        return psi instanceof KtValueArgument ? (KtValueArgument) psi : parent(psi, KtValueArgument.class);
    }

    static KtValueArgument signatureArgument(FirExpression expression, List<KtValueArgument> sourceArguments) {
        KtValueArgument argument = argumentPsi(expression);
        if (sourceArguments.contains(argument)) return argument;
        return expression instanceof FirWrappedArgumentExpression
            ? signatureArgument(((FirWrappedArgumentExpression) expression).getExpression(), sourceArguments) : null;
    }

    private static void collectIntegerCalls(
        FirFunctionCall call,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<String, int[][]> inlineCalls,
        Map<String, int[][]> reorderCalls
    ) {
        if (call.getOrigin() != FirFunctionCallOrigin.Regular || call instanceof FirImplicitInvokeCall ||
            !(call.getCalleeReference() instanceof FirResolvedNamedReference)) return;
        FirResolvedNamedReference reference = (FirResolvedNamedReference) call.getCalleeReference();
        if (!(reference.getResolvedSymbol() instanceof FirFunctionSymbol<?>) ||
            !(reference.getResolvedSymbol().getSource() instanceof KtPsiSourceElement) ||
            !(reference.getSource() instanceof KtPsiSourceElement)) return;
        FirFunctionSymbol<?> symbol = (FirFunctionSymbol<?>) reference.getResolvedSymbol();
        PsiElement resolved = ((KtPsiSourceElement) symbol.getSource()).getPsi();
        KotlinCompilerSymbolExtractor.ExtractedSymbol function;
        List<KtParameter> sourceParameters;
        boolean constructor = symbol instanceof FirConstructorSymbol;
        boolean member = false;
        if (constructor) {
            KtConstructor<?> primary = sourceConstructor(resolved);
            if (primary == null || !KotlinCompilerSymbolExtractor.privateTopLevelConstructor(primary) ||
                !Objects.equals(primary.getContainingClassOrObject().getClassId(), symbol.getCallableId().getClassId())) return;
            PsiElement identifier = constructorIdentifier(primary);
            if (identifier == null) return;
            function = targets.get(declarationTargetKey(canonicalPath(primary.getContainingKtFile()),
                identifier.getTextRange().getStartOffset(), "CONSTRUCTOR"));
            sourceParameters = primary.getValueParameters();
        } else {
            if (!(symbol instanceof FirNamedFunctionSymbol) || !(resolved instanceof KtNamedFunction)) return;
            KtNamedFunction namedFunction = (KtNamedFunction) resolved;
            member = KotlinCompilerSymbolExtractor.privateMemberSignature(namedFunction) ||
                KotlinCompilerSymbolExtractor.publicFinalMemberSignature(namedFunction);
            function = callFunction(namedFunction, targets);
            sourceParameters = namedFunction.getValueParameters();
        }
        if (function == null) return;
        boolean canInline = !constructor && !function.isSuspendFunction() &&
            inlineCalls.size() < 512 && function.getIntegerExpressionParameterReads() >= 0;
        // A JVM receiver and a suspend continuation are absent from FIR value argument ordinals.
        boolean extension = function.hasExtensionReceiver();
        boolean receiverFunction = member || extension;
        int maxJvmParameters = extension ? 17 : 16;
        String suffix = function.isSuspendFunction()
            ? "Lkotlin/coroutines/Continuation;\\)Ljava/lang/Object;"
            : "\\)(?:[ZBCSIJFDV]|Ljava/lang/(?:String|Integer|Long);)";
        boolean topLevelFunction = function.isTopLevelFunction() &&
            ("PRIVATE".equalsIgnoreCase(function.visibility()) || "PUBLIC".equalsIgnoreCase(function.visibility()));
        boolean canReorder = reorderCalls != null && reorderCalls.size() < 512 &&
            (constructor || member || topLevelFunction) &&
            function.descriptor().matches("\\((?:[ZBCSIJFD]|Ljava/lang/String;){1," + maxJvmParameters + "}" + suffix);
        boolean parameterless = reorderCalls != null && reorderCalls.size() < 512 &&
            (member || topLevelFunction) &&
            sourceParameters.isEmpty() && function.descriptor().matches("\\(" + (extension ? "(?:I|Ljava/lang/String;)" : "") + suffix);
        if (!canInline && !canReorder && !parameterless) return;

        PsiElement source = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(source instanceof KtNameReferenceExpression) || !(source.getParent() instanceof KtCallExpression)) return;
        KtCallExpression invocation = (KtCallExpression) source.getParent();
        KtValueArgumentList list = invocation.getValueArgumentList();
        if (invocation.getCalleeExpression() != source || invocation.getTypeArgumentList() != null ||
            !invocation.getLambdaArguments().isEmpty() || list == null ||
            list.getLeftParenthesis() == null || list.getRightParenthesis() == null ||
            invocation.getTextLength() > 2048) return;
        int callStart = receiverFunction ? invocation.getTextRange().getStartOffset() : -1;
        boolean safeCall = false;
        if (invocation.getParent() instanceof KtQualifiedExpression &&
            ((KtQualifiedExpression) invocation.getParent()).getSelectorExpression() == invocation) {
            if (!receiverFunction || (!canReorder && !parameterless)) return;
            canInline = false;
            safeCall = invocation.getParent() instanceof KtSafeQualifiedExpression;
            callStart = invocation.getParent() instanceof KtDotQualifiedExpression || safeCall
                ? invocation.getParent().getTextRange().getStartOffset() : -1;
        }
        PsiElement identifier = ((KtNameReferenceExpression) source).getReferencedNameElement();
        if (!function.name().equals(identifier.getText())) return;
        if (parameterless) {
            if (list.getArguments().isEmpty() && call.getArgumentList().getArguments().isEmpty()) {
                String key = inlineCallKey(canonicalPath((KtFile) invocation.getContainingFile()).toString(),
                    identifier.getTextRange().getStartOffset(), function.identity());
                mergeIntegerCall(reorderCalls, key, new int[][] { reorderCallBounds(invocation, callStart, safeCall) });
            }
            return;
        }
        if (!(call.getArgumentList() instanceof FirResolvedArgumentList)) return;
        collectIntegerArguments((FirResolvedArgumentList) call.getArgumentList(), symbol, function, sourceParameters,
            invocation, identifier, list, canInline, canReorder, callStart, safeCall, inlineCalls, reorderCalls);
    }

    private static void collectImmediateConstructorInvocation(
        FirImplicitInvokeCall call,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<String, int[][]> reorderCalls,
        Set<String> identities,
        List<ExtractedUsage> usages
    ) {
        if (reorderCalls.size() >= 512 || !(call.getSource() instanceof KtPsiSourceElement) ||
            !(call.getCalleeReference() instanceof FirResolvedNamedReference) ||
            !(call.getArgumentList() instanceof FirResolvedArgumentList) ||
            !(call.getDispatchReceiver() instanceof FirCallableReferenceAccess)) return;
        FirBasedSymbol<?> invoked = ((FirResolvedNamedReference) call.getCalleeReference()).getResolvedSymbol();
        if (!(invoked instanceof FirNamedFunctionSymbol)) return;
        CallableId invoke = ((FirNamedFunctionSymbol) invoked).getCallableId();
        ClassId functionClass = invoke.getClassId();
        if (!"invoke".equals(invoke.getCallableName().asString()) || functionClass == null ||
            !functionClass.asSingleFqName().asString().matches("kotlin([.]reflect)?[.]K?Function[0-9]+")) return;

        FirCallableReferenceAccess receiver = (FirCallableReferenceAccess) call.getDispatchReceiver();
        if (!(receiver.getCalleeReference() instanceof FirResolvedCallableReference)) return;
        FirBasedSymbol<?> targetSymbol = ((FirResolvedCallableReference) receiver.getCalleeReference()).getResolvedSymbol();
        if (!(targetSymbol instanceof FirConstructorSymbol) || !(targetSymbol.getSource() instanceof KtPsiSourceElement)) return;
        FirConstructorSymbol symbol = (FirConstructorSymbol) targetSymbol;
        KtConstructor<?> constructor = sourceConstructor(((KtPsiSourceElement) symbol.getSource()).getPsi());
        if (constructor == null || !KotlinCompilerSymbolExtractor.privateTopLevelConstructor(constructor) ||
            !Objects.equals(constructor.getContainingClassOrObject().getClassId(), symbol.getCallableId().getClassId())) return;

        PsiElement source = ((KtPsiSourceElement) call.getSource()).getPsi();
        if (!(source instanceof KtCallExpression) || source.getTextLength() > 2048) return;
        KtCallExpression invocation = (KtCallExpression) source;
        KtValueArgumentList arguments = invocation.getValueArgumentList();
        KtExpression callee = invocation.getCalleeExpression();
        if (!(callee instanceof KtParenthesizedExpression) || arguments == null ||
            arguments.getLeftParenthesis() == null || arguments.getRightParenthesis() == null ||
            invocation.getTypeArgumentList() != null || !invocation.getLambdaArguments().isEmpty()) return;
        while (callee instanceof KtParenthesizedExpression) callee = ((KtParenthesizedExpression) callee).getExpression();
        if (!(callee instanceof KtCallableReferenceExpression) || !(receiver.getSource() instanceof KtPsiSourceElement) ||
            ((KtPsiSourceElement) receiver.getSource()).getPsi() != callee) return;
        KtCallableReferenceExpression reference = (KtCallableReferenceExpression) callee;
        if (reference.getReceiverExpression() != null ||
            !Objects.equals(constructor.getContainingClassOrObject().getName(), reference.getCallableReference().getReferencedName())) return;
        PsiElement identifier = reference.getCallableReference().getReferencedNameElement();
        PsiElement declaration = constructorIdentifier(constructor);
        if (identifier == null || declaration == null) return;
        KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(declarationTargetKey(
            canonicalPath(constructor.getContainingKtFile()), declaration.getTextRange().getStartOffset(), "CONSTRUCTOR"));
        if (target == null || !target.descriptor().matches("\\((?:[ZBCSIJFD]|Ljava/lang/String;){1,16}\\)V")) return;

        List<FirValueParameter> parameters = ((FirNamedFunctionSymbol) invoked).getFir().getValueParameters();
        List<KtValueArgument> sourceArguments = arguments.getArguments();
        Map<FirExpression, FirValueParameter> resolved = ((FirResolvedArgumentList) call.getArgumentList()).getMapping();
        int count = constructor.getValueParameters().size();
        if (count != parameters.size() || count != sourceArguments.size() || count != resolved.size()) return;
        int[][] proof = new int[count + 1][];
        proof[0] = new int[] { invocation.getTextRange().getEndOffset() };
        for (Map.Entry<FirExpression, FirValueParameter> binding : resolved.entrySet()) {
            int ordinal = parameters.indexOf(binding.getValue());
            if (ordinal < 0 || proof[ordinal + 1] != null) return;
            KtValueArgument argument = signatureArgument(binding.getKey(), sourceArguments);
            if (argument != sourceArguments.get(ordinal) || argument.getArgumentName() != null ||
                argument.getSpreadElement() != null || argument.getArgumentExpression() == null) return;
            KtExpression expression = argument.getArgumentExpression();
            proof[ordinal + 1] = new int[] { expression.getTextRange().getStartOffset(), expression.getTextRange().getEndOffset(), ordinal, -1, 0 };
        }
        String key = inlineCallKey(canonicalPath(invocation.getContainingKtFile()).toString(),
            identifier.getTextRange().getStartOffset(), target.identity());
        mergeIntegerCall(reorderCalls, key, proof);
        addUsage(identifier, target, identities, usages);
    }

    private static void collectConstructorDelegation(
        FirDelegatedConstructorCall call,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<String, int[][]> reorderCalls,
        Set<String> identities,
        List<ExtractedUsage> usages
    ) {
        if (!call.isThis() || !(call.getCalleeReference() instanceof FirResolvedNamedReference) ||
            !(call.getSource() instanceof KtPsiSourceElement)) return;
        FirResolvedNamedReference reference = (FirResolvedNamedReference) call.getCalleeReference();
        if (!(reference.getResolvedSymbol() instanceof FirConstructorSymbol) ||
            !(reference.getResolvedSymbol().getSource() instanceof KtPsiSourceElement)) return;
        FirConstructorSymbol symbol = (FirConstructorSymbol) reference.getResolvedSymbol();
        KtConstructor<?> constructor = sourceConstructor(((KtPsiSourceElement) symbol.getSource()).getPsi());
        PsiElement psi = ((KtPsiSourceElement) call.getSource()).getPsi();
        KtConstructorDelegationCall invocation = psi instanceof KtConstructorDelegationCall
            ? (KtConstructorDelegationCall) psi : parent(psi, KtConstructorDelegationCall.class);
        if (constructor == null || invocation == null || !invocation.isCallToThis() || invocation.isImplicit() ||
            !Objects.equals(constructor.getContainingClassOrObject().getClassId(), symbol.getCallableId().getClassId())) return;
        PsiElement name = constructorIdentifier(constructor);
        PsiElement identifier = invocation.getCalleeExpression();
        if (name == null || identifier == null || !"this".equals(identifier.getText())) return;
        KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(declarationTargetKey(
            canonicalPath(constructor.getContainingKtFile()), name.getTextRange().getStartOffset(), "CONSTRUCTOR"));
        if (target == null) return;
        addUsage(identifier, target, identities, usages);
        KtValueArgumentList list = invocation.getValueArgumentList();
        if (list == null || list.getLeftParenthesis() == null || list.getRightParenthesis() == null ||
            !(call.getArgumentList() instanceof FirResolvedArgumentList)) return;
        collectNamedArguments(call, targets, identities, usages);
        if (!KotlinCompilerSymbolExtractor.privateTopLevelConstructor(constructor) || reorderCalls.size() >= 512 ||
            invocation.getTextLength() > 2048) return;
        collectIntegerArguments((FirResolvedArgumentList) call.getArgumentList(), symbol, target, constructor.getValueParameters(),
            invocation, identifier, list, false, true, -1, false, Collections.emptyMap(), reorderCalls);
    }

    private static int[] reorderCallBounds(PsiElement invocation, int callStart, boolean safeCall) {
        int end = invocation.getTextRange().getEndOffset();
        if (callStart < 0 || end - callStart > 2048) return new int[] { end };
        return safeCall ? new int[] { end, callStart, 1 } : new int[] { end, callStart };
    }

    private static void collectIntegerArguments(
        FirResolvedArgumentList resolved,
        FirFunctionSymbol<?> symbol,
        KotlinCompilerSymbolExtractor.ExtractedSymbol function,
        List<KtParameter> sourceParameters,
        PsiElement invocation,
        PsiElement identifier,
        KtValueArgumentList list,
        boolean canInline,
        boolean canReorder,
        int callStart,
        boolean safeCall,
        Map<String, int[][]> inlineCalls,
        Map<String, int[][]> reorderCalls
    ) {
        List<FirValueParameter> parameters = symbol.getFir().getValueParameters();
        List<KtValueArgument> arguments = list.getArguments();
        canInline &= parameters.size() == arguments.size() && !arguments.isEmpty();
        canReorder &= !parameters.isEmpty() && parameters.size() <= 16 && arguments.size() <= parameters.size();
        if (!canInline && !canReorder) return;
        for (FirValueParameter parameter : parameters) {
            if (!(parameter.getReturnTypeRef() instanceof FirResolvedTypeRef)) return;
            ConeKotlinType type = ((FirResolvedTypeRef) parameter.getReturnTypeRef()).getType();
            if (!(type instanceof ConeClassLikeType)) return;
            String parameterType = ((ConeClassLikeType) type).getLookupTag().getClassId().asSingleFqName().asString();
            if (!"kotlin.Int".equals(parameterType)) {
                if (!canReorder || !parameterType.matches("kotlin[.](Boolean|Byte|Char|Short|Long|Float|Double|String)")) return;
                canInline = false;
            }
        }
        Map<KtValueArgument, Integer> ordinals = new HashMap<>();
        Set<KtValueArgument> localReads = new HashSet<>();
        Set<Integer> supplied = new HashSet<>();
        for (Map.Entry<FirExpression, FirValueParameter> binding :
                resolved.getMapping().entrySet()) {
            KtValueArgument argument = signatureArgument(binding.getKey(), arguments);
            int ordinal = parameters.indexOf(binding.getValue());
            if (argument == null || ordinal < 0 || !supplied.add(ordinal) || ordinals.put(argument, ordinal) != null) return;
            if (canReorder && plainLocalRead(binding.getKey(), argument.getArgumentExpression())) localReads.add(argument);
        }
        if (ordinals.size() != arguments.size()) return;
        int[][] proof = new int[arguments.size() + 1][];
        int[][] reorderProof = canReorder ? new int[proof.length][] : null;
        proof[0] = new int[] { invocation.getTextRange().getEndOffset() };
        if (canReorder) reorderProof[0] = reorderCallBounds(invocation, callStart, safeCall);
        for (int index = 0; index < arguments.size(); index++) {
            KtValueArgument argument = arguments.get(index);
            KtExpression expression = argument.getArgumentExpression();
            if (expression == null || argument.getSpreadElement() != null) return;
            int ordinal = ordinals.get(argument);
            int start = expression.getTextRange().getStartOffset();
            int end = expression.getTextRange().getEndOffset();
            proof[index + 1] = new int[] { start, end, ordinal };
            if (canReorder) {
                org.jetbrains.kotlin.psi.ValueArgumentName name = argument.getArgumentName();
                int labelOffset = -1;
                if (name != null) {
                    PsiElement label = name.getReferenceExpression().getReferencedNameElement();
                    if (!parameters.get(ordinal).getName().asString().equals(label.getText())) return;
                    labelOffset = label.getTextRange().getStartOffset();
                }
                KtParameter parameter = sourceParameters.get(ordinal);
                boolean discardable = localReads.contains(argument) || parameter.getTypeReference() != null &&
                    KotlinCompilerSymbolExtractor.nonThrowingSignatureConstant(parameter.getTypeReference().getText(), expression);
                reorderProof[index + 1] = new int[] { start, end, ordinal, labelOffset, discardable ? 1 : 0 };
            }
        }
        String key = inlineCallKey(canonicalPath((KtFile) invocation.getContainingFile()).toString(),
            identifier.getTextRange().getStartOffset(), function.identity());
        if (canReorder) mergeIntegerCall(reorderCalls, key, reorderProof);
        if (!canInline) return;
        for (org.jetbrains.kotlin.com.intellij.psi.PsiComment comment :
                PsiTreeUtil.findChildrenOfType(invocation, org.jetbrains.kotlin.com.intellij.psi.PsiComment.class)) {
            if (arguments.stream().noneMatch(argument -> argument.getArgumentExpression().getTextRange()
                    .contains(comment.getTextRange()))) return;
        }
        mergeIntegerCall(inlineCalls, key, proof);
    }

    private static boolean plainLocalRead(FirExpression boundArgument, KtExpression expression) {
        if (!(expression instanceof KtNameReferenceExpression)) return false;
        while (boundArgument instanceof FirWrappedArgumentExpression) {
            boundArgument = ((FirWrappedArgumentExpression) boundArgument).getExpression();
        }
        if (!(boundArgument instanceof FirPropertyAccessExpression)) return false;
        FirPropertyAccessExpression access = (FirPropertyAccessExpression) boundArgument;
        if (!(access.getCalleeReference() instanceof FirResolvedNamedReference)) return false;
        FirBasedSymbol<?> symbol = ((FirResolvedNamedReference) access.getCalleeReference()).getResolvedSymbol();
        if (!(symbol.getSource() instanceof KtPsiSourceElement)) return false;
        PsiElement declaration = ((KtPsiSourceElement) symbol.getSource()).getPsi();
        if (!(declaration instanceof KtProperty)) return false;
        KtProperty property = (KtProperty) declaration;
        return property.isLocal() && !property.isVar() && !property.hasDelegate() && property.getInitializer() != null;
    }

    private static void mergeIntegerCall(Map<String, int[][]> calls, String key, int[][] proof) {
        calls.merge(key, proof, (previous, current) ->
            java.util.Arrays.deepEquals(previous, current) ? previous : new int[0][]);
    }

    private static String inlineCallKey(String path, int start, String identity) {
        return path + "\u0000" + start + "\u0000" + identity;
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

    private static void collectInferredIntegerReturn(
        FirSimpleFunction function,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets
    ) {
        if (!(function.getSource() instanceof KtPsiSourceElement) ||
            !(function.getReturnTypeRef() instanceof FirResolvedTypeRef)) return;
        PsiElement source = ((KtPsiSourceElement) function.getSource()).getPsi();
        if (!(source instanceof KtNamedFunction)) return;
        KtNamedFunction declaration = (KtNamedFunction) source;
        if (declaration.getTypeReference() != null || declaration.hasBlockBody() ||
            declaration.getBodyExpression() == null) return;
        KotlinCompilerSymbolExtractor.ExtractedSymbol symbol = callFunction(declaration, targets);
        if (symbol == null) return;
        ConeKotlinType type = ((FirResolvedTypeRef) function.getReturnTypeRef()).getType();
        if (!(type instanceof ConeClassLikeType) || type.getNullability() == ConeNullability.UNKNOWN) return;
        String name = ((ConeClassLikeType) type).getLookupTag().getClassId().asSingleFqName().asString();
        boolean privateFunction = "PRIVATE".equalsIgnoreCase(symbol.visibility());
        boolean publicTopLevel = publicNumericReturnTarget(declaration, symbol);
        if ((privateFunction || publicTopLevel) && ("kotlin.Int".equals(name) || "kotlin.Long".equals(name))) {
            symbol.setInferredIntegerReturnType(name.substring("kotlin.".length()) +
                (type.getNullability() == ConeNullability.NULLABLE ? "?" : ""));
        }
    }

    private static boolean publicNumericReturnTarget(
        KtNamedFunction function, KotlinCompilerSymbolExtractor.ExtractedSymbol symbol
    ) {
        if (!"PUBLIC".equalsIgnoreCase(symbol.visibility())) return false;
        if (!symbol.isTopLevelFunction()) {
            return KotlinCompilerSymbolExtractor.publicFinalMemberSignature(function);
        }
        KtTypeReference receiver = function.getReceiverTypeReference();
        if (!symbol.hasExtensionReceiver()) return receiver == null;
        return !symbol.isSuspendFunction() && receiver != null && receiver.getText().matches("(?:kotlin\\.)?(?:String|Int)");
    }

    private static void collectBlockReturnValues(
        List<KtFile> files,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<KtReturnExpression, Set<PsiElement>> returnTargets
    ) {
        for (KtFile file : files) {
            for (KtNamedFunction function : PsiTreeUtil.findChildrenOfType(file, KtNamedFunction.class)) {
                if (!(function.getBodyExpression() instanceof KtBlockExpression)) continue;
                KotlinCompilerSymbolExtractor.ExtractedSymbol symbol = callFunction(function, targets);
                if (symbol == null) continue;
                KtTypeReference result = function.getTypeReference();
                boolean publicTopLevel = publicNumericReturnTarget(function, symbol) &&
                    result != null && result.getText().matches("(?:Int|Long)[?]?") &&
                    (symbol.isSuspendFunction() || symbol.descriptor().matches(".*\\)(?:[IJ]|Ljava/lang/(?:Integer|Long);)"));
                if (!"PRIVATE".equalsIgnoreCase(symbol.visibility()) && !publicTopLevel) continue;
                if (symbol.isSuspendFunction()) {
                    if (result == null || !result.getText().matches("(?:Int|Long)[?]?")) continue;
                } else if (!symbol.descriptor().matches(".*\\)(?:[IJ]|Ljava/lang/(?:Integer|Long);)")) continue;
                List<int[]> values = blockReturnValues(function, returnTargets);
                if (values != null) symbol.setBlockReturnValues(values);
            }
        }
    }

    private static List<int[]> blockReturnValues(
        KtNamedFunction function, Map<KtReturnExpression, Set<PsiElement>> returnTargets
    ) {
        Collection<KtReturnExpression> sites = PsiTreeUtil.findChildrenOfType(function.getBodyExpression(), KtReturnExpression.class);
        if (sites.size() > 512) return null;
        List<int[]> values = new ArrayList<>();
        for (KtReturnExpression site : sites) {
            Set<PsiElement> targets = returnTargets.get(site);
            if (targets == null || targets.size() != 1) return null;
            if (!targets.contains(function)) continue;
            KtExpression value = site.getReturnedExpression();
            if (value == null || value.getTextLength() == 0) return null;
            values.add(new int[] { value.getTextRange().getStartOffset(), value.getTextRange().getEndOffset() });
        }
        values.sort(Comparator.comparingInt(value -> value[0]));
        return values;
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

    private static Map<String, List<int[]>> ordinaryCommentRanges(List<KtFile> files) {
        Map<String, List<int[]>> result = new LinkedHashMap<>();
        int count = 0;
        for (KtFile file : files) {
            List<int[]> ranges = new ArrayList<>();
            for (PsiComment comment : PsiTreeUtil.findChildrenOfType(file, PsiComment.class)) {
                if (comment.getTokenType() != KtTokens.EOL_COMMENT && comment.getTokenType() != KtTokens.BLOCK_COMMENT) continue;
                if (++count > 4096) return null;
                ranges.add(new int[] { comment.getTextRange().getStartOffset(), comment.getTextRange().getEndOffset() });
            }
            if (!ranges.isEmpty()) {
                ranges.sort(Comparator.comparingInt(range -> range[0]));
                result.put(canonicalPath(file).toString(), ranges);
            }
        }
        return result;
    }

    private static Map<String, List<int[]>> importDirectiveRanges(List<KtFile> files) {
        Map<String, List<int[]>> result = new LinkedHashMap<>();
        int count = 0;
        for (KtFile file : files) {
            List<int[]> ranges = new ArrayList<>();
            for (KtImportDirective directive : file.getImportDirectives()) {
                if (++count > 4096) return null;
                ranges.add(new int[] { directive.getTextRange().getStartOffset(), directive.getTextRange().getEndOffset() });
            }
            if (!ranges.isEmpty()) result.put(canonicalPath(file).toString(), ranges);
        }
        return result;
    }

    static final class TypeAliasDefinition {
        final String path, name, useName;
        final int start, end, useStart, useEnd;
        final boolean filePrivate;
        int deleteStart = -1, deleteEnd = -1;

        TypeAliasDefinition(String path, String name, int start, int end, String useName, int useStart, int useEnd, boolean filePrivate) {
            this.path = path;
            this.name = name;
            this.start = start;
            this.end = end;
            this.useName = useName;
            this.useStart = useStart;
            this.useEnd = useEnd;
            this.filePrivate = filePrivate;
        }
    }

    static final class TypeAliasReference {
        final String path, name;
        final int start, end;

        TypeAliasReference(String path, String name, int start, int end) {
            this.path = path;
            this.name = name;
            this.start = start;
            this.end = end;
        }
    }

    static final class TypeAliasBinding {
        final TypeAliasDefinition declaration;
        final List<TypeAliasReference> references;

        TypeAliasBinding(TypeAliasDefinition declaration, List<TypeAliasReference> references) {
            this.declaration = declaration;
            this.references = references;
        }
    }

    static final class UsageProof {
        final List<ExtractedUsage> usages;
        final List<ExtractedUsage> callableReferences;
        final Map<String, List<int[]>> ordinaryComments;
        final Map<String, List<int[]>> importDirectives;

        final List<SignatureCall> signatureCalls;
        final Map<String, String> declarationSignatures;
        final ValueHover valueHover;
        final String typeDefinitionTarget;
        final TypeAliasDefinition typeAliasDefinition;
        final List<TypeAliasReference> typeAliasReferences;
        final List<TypeAliasBinding> typeAliasBindings;
        final List<ReceiverCandidate> receiverCandidates;
        final List<String> lexicalCandidates;
        final List<ReceiverCandidate> lexicalFunctions;
        final LexicalCall lexicalCall;
        final List<InferredTypeHint> inferredTypeHints;

        UsageProof(List<ExtractedUsage> usages, List<ExtractedUsage> callableReferences, List<SignatureCall> signatureCalls,
                   Map<String, String> declarationSignatures, Map<String, List<int[]>> ordinaryComments,
                   Map<String, List<int[]>> importDirectives, ValueHover valueHover, String typeDefinitionTarget, TypeAliasDefinition typeAliasDefinition, List<TypeAliasReference> typeAliasReferences,
                   List<TypeAliasBinding> typeAliasBindings, List<ReceiverCandidate> receiverCandidates,
                   List<String> lexicalCandidates, List<ReceiverCandidate> lexicalFunctions, LexicalCall lexicalCall,
                   List<InferredTypeHint> inferredTypeHints) {
            this.usages = usages;
            this.callableReferences = callableReferences;
            this.ordinaryComments = ordinaryComments;
            this.importDirectives = importDirectives;
            this.signatureCalls = signatureCalls;
            this.declarationSignatures = declarationSignatures;
            this.valueHover = valueHover;
            this.typeDefinitionTarget = typeDefinitionTarget;
            this.typeAliasDefinition = typeAliasDefinition;
            this.typeAliasReferences = typeAliasReferences;
            this.typeAliasBindings = typeAliasBindings;
            this.receiverCandidates = receiverCandidates;
            this.lexicalCandidates = lexicalCandidates;
            this.lexicalFunctions = lexicalFunctions;
            this.lexicalCall = lexicalCall;
            this.inferredTypeHints = inferredTypeHints;
        }
    }

    static final class AmbiguousJavaCall {
        final String path;
        final int argumentStart;
        final int argumentEnd;
        final List<JavaContinuationProbe> probes;

        AmbiguousJavaCall(String path, int argumentStart, int argumentEnd, List<JavaContinuationProbe> probes) {
            this.path = path;
            this.argumentStart = argumentStart;
            this.argumentEnd = argumentEnd;
            this.probes = probes;
        }
    }

    static final class JavaContinuationProbe {
        final int ordinal;
        final String type;
        final String identity;

        JavaContinuationProbe(int ordinal, String type, String identity) {
            this.ordinal = ordinal;
            this.type = type;
            this.identity = identity;
        }
    }

    static final class JavaContinuation {
        static final JavaContinuation EMPTY = new JavaContinuation(Collections.emptyList(), Collections.emptyList());
        final List<Integer> neutralOrdinals;
        final List<JavaContinuationProbe> probes;

        JavaContinuation(List<Integer> neutralOrdinals, List<JavaContinuationProbe> probes) {
            this.neutralOrdinals = neutralOrdinals;
            this.probes = probes;
        }
    }

    static final class SignatureCall {
        final String path;
        final String identity;
        final String label;
        final int start;
        final int end;
        final int parenthesizedEnd;
        final int lambdaStart;
        final int variadicParameter;
        final int[] trailingPositionalSlot;
        final List<int[]> arguments;
        final List<int[]> parameterHints;
        final List<int[]> parameters;
        final int[] calleeRange;
        final SignatureOrigin origin;
        final List<String> javaBinaryParameterNames;
        final JavaContinuation javaContinuation;
        final int kotlinBinaryContinuation;
        final boolean focused;

        SignatureCall(
            String path, String identity, String label, int start, int end, int parenthesizedEnd, int lambdaStart, int variadicParameter, int[] trailingPositionalSlot,
            List<int[]> arguments, List<int[]> parameterHints, List<int[]> parameters, int[] calleeRange, SignatureOrigin origin,
            List<String> javaBinaryParameterNames, JavaContinuation javaContinuation, int kotlinBinaryContinuation, boolean focused
        ) {
            this.path = path;
            this.identity = identity;
            this.label = label;
            this.start = start;
            this.end = end;
            this.parenthesizedEnd = parenthesizedEnd;
            this.lambdaStart = lambdaStart;
            this.variadicParameter = variadicParameter;
            this.trailingPositionalSlot = trailingPositionalSlot;
            this.arguments = arguments;
            this.parameterHints = parameterHints;
            this.parameters = parameters;
            this.calleeRange = calleeRange;
            this.origin = origin;
            this.javaBinaryParameterNames = javaBinaryParameterNames;
            this.javaContinuation = javaContinuation;
            this.kotlinBinaryContinuation = kotlinBinaryContinuation;
            this.focused = focused;
        }
    }

    /** Keeps a separate, bounded result so ordinary symbol and usage queries keep their existing contract. */
    private static final class CallableReferences {
        private static final int MAX_SITES = 512;
        private static final String UNPROVEN = "unproven";
        private final Map<PsiElement, Set<String>> targetsBySite = new HashMap<>();
        private final boolean captureBinaryFunctions = Boolean.getBoolean("refactorkit.kotlin.captureBinaryCallableReferences");
        private final Map<String, BinaryKotlinImport> binaryImports = new HashMap<>();
        private final Path friendPath;
        private boolean complete = true;

        CallableReferences(List<KtFile> files, Path friendPath) {
            this.friendPath = friendPath;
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

        void record(
            FirResolvedNamedReference reference, Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
            Map<String, FqName> topLevelImportAliases
        ) {
            if (targetsBySite.isEmpty() || !(reference.getSource() instanceof KtPsiSourceElement)) return;
            PsiElement psi = ((KtPsiSourceElement) reference.getSource()).getPsi();
            KtCallableReferenceExpression expression = psi instanceof KtCallableReferenceExpression
                ? (KtCallableReferenceExpression) psi : parent(psi, KtCallableReferenceExpression.class);
            if (expression == null) return;
            KtSimpleNameExpression callable = expression.getCallableReference();
            PsiElement name = callable.getReferencedNameElement();
            Set<String> identities = targetsBySite.get(name);
            if (identities == null || (psi != expression && psi != callable && psi != name)) return;

            KtSourceElement source = reference.getResolvedSymbol().getSource();
            if (captureBinaryFunctions && friendPath != null && !(source instanceof KtPsiSourceElement)) {
                identities.add(friendCallable(reference.getResolvedSymbol(), callable.getReferencedName()));
                return;
            }
            if (topLevelImportAliases != null && reference.getResolvedSymbol() instanceof FirPropertySymbol) {
                FirPropertySymbol property = (FirPropertySymbol) reference.getResolvedSymbol();
                if (property.getName().asString().equals(callable.getReferencedName()) ||
                    matchesPropertyImportAlias(callable, property, topLevelImportAliases)) {
                    KotlinCompilerSymbolExtractor.ExtractedSymbol target = referenceProperty(source, targets);
                    identities.add(target == null ? UNPROVEN : target.identity());
                }
                return;
            }
            if (reference.getResolvedSymbol() instanceof FirConstructorSymbol && source instanceof KtPsiSourceElement) {
                FirConstructorSymbol constructor = (FirConstructorSymbol) reference.getResolvedSymbol();
                KtConstructor<?> declaration = sourceConstructor(((KtPsiSourceElement) source).getPsi());
                KtClassOrObject owner = declaration == null ? null : declaration.getContainingClassOrObject();
                PsiElement identifier = declaration == null ? null : constructorIdentifier(declaration);
                if (owner == null || identifier == null || !Objects.equals(owner.getClassId(), constructor.getCallableId().getClassId()) ||
                    !Objects.equals(owner.getName(), callable.getReferencedName())) return;
                KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(declarationTargetKey(
                    canonicalPath(declaration.getContainingKtFile()), identifier.getTextRange().getStartOffset(), "CONSTRUCTOR"
                ));
                identities.add(target == null ? UNPROVEN : target.identity());
                return;
            }
            if (captureBinaryFunctions && !(source instanceof KtPsiSourceElement) &&
                reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol) {
                identities.add(binaryFunction((FirNamedFunctionSymbol) reference.getResolvedSymbol(), callable));
                return;
            }
            if (!reference.getName().asString().equals(callable.getReferencedName())) return;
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

        private String friendCallable(FirBasedSymbol<?> symbol, String sourceName) {
            if (symbol instanceof FirPropertySymbol) {
                FirPropertySymbol property = (FirPropertySymbol) symbol;
                FirProperty declaration = property.getFir();
                if (property.getCallableId().getClassId() != null || !sourceName.equals(property.getName().asString()) ||
                    !(declaration.getOrigin() instanceof FirDeclarationOrigin.Library) ||
                    declaration.getGetter() == null || hasJvmName(declaration.getGetter())) return UNPROVEN;
                String owner = externalCallableOwner(null, declaration.getContainerSource());
                return friendMember(owner, declaration.getContainerSource(), JvmAbi.getterName(sourceName),
                    KotlinJvmDescriptors.propertyGetter(declaration));
            }

            boolean constructor = symbol instanceof FirConstructorSymbol;
            FirFunctionSymbol<?> function = constructor ? (FirConstructorSymbol) symbol :
                symbol instanceof FirNamedFunctionSymbol ? kotlinLibraryDeclaration((FirNamedFunctionSymbol) symbol) : null;
            if (function == null || !isKotlinLibraryFunction(function.getFir()) ||
                function.getFir().getStatus().isSuspend() || hasJvmName(function.getFir())) return UNPROVEN;
            ClassId classId = function.getCallableId().getClassId();
            String declaredName = constructor && classId != null ? classId.getShortClassName().asString() :
                function.getCallableId().getCallableName().asString();
            if (!sourceName.equals(declaredName)) return UNPROVEN;
            String name = constructor ? "<init>" : declaredName;
            String signature = KotlinJvmDescriptors.method(function.getFir(), name);
            if (signature == null || !signature.startsWith(name + "(")) return UNPROVEN;
            String descriptor = signature.substring(name.length());
            DeserializedContainerSource container = function.getFir().getContainerSource();
            String owner = externalCallableOwner(classId, container);
            if (owner == null) return UNPROVEN;
            if (!constructor && classId != null &&
                function.getFir().getStatus().getVisibility() == org.jetbrains.kotlin.descriptors.Visibilities.Internal.INSTANCE) {
                name = KotlinInternalFunctionSignatures.fromFriend(friendPath, owner, name, descriptor);
                if (name == null) return UNPROVEN;
            }
            return friendMember(owner, container, name, descriptor);
        }

        private static String friendMember(String owner, DeserializedContainerSource container, String name, String descriptor) {
            KotlinJvmBinaryClass image = container instanceof KotlinJvmBinarySourceElement
                ? ((KotlinJvmBinarySourceElement) container).getBinaryClass()
                : container instanceof JvmPackagePartSource ? ((JvmPackagePartSource) container).getKnownJvmBinaryClass() : null;
            if (owner == null || descriptor == null || image == null || !owner.equals(binaryName(image.getClassId())) ||
                !hasBinaryMethod(image, name, descriptor)) return UNPROVEN;
            return "external-jvm-callable-v1:" + owner + "#" + name + descriptor;
        }

        private String binaryFunction(FirNamedFunctionSymbol symbol, KtSimpleNameExpression callable) {
            FirNamedFunctionSymbol library = kotlinLibraryDeclaration(symbol);
            if (library == null) return UNPROVEN;
            FirSimpleFunction function = library.getFir();
            if (!(function.getContainerSource() instanceof JvmPackagePartSource) ||
                function.getStatus().isInline() || function.getStatus().isSuspend() || hasJvmName(function)) return UNPROVEN;
            String owner = externalCallableOwner(library.getCallableId().getClassId(), function.getContainerSource());
            if (owner == null) return UNPROVEN;
            BinaryKotlinImport importBinding = binaryKotlinImport(library.getCallableId(), function, owner);
            if (importBinding == null) return UNPROVEN;

            String member = library.getName().asString();
            String sourceName = callable.getReferencedName();
            if (!member.equals(sourceName) && ((KtFile) callable.getContainingFile()).getImportDirectives().stream()
                .filter(directive -> sourceName.equals(directive.getAliasName()) && directive.getImportedFqName() != null &&
                    importBinding.name.equals(directive.getImportedFqName().asString())).count() != 1) return UNPROVEN;
            KotlinJvmBinaryClass image = ((JvmPackagePartSource) function.getContainerSource()).getKnownJvmBinaryClass();
            if (image == null || !owner.equals(binaryName(image.getClassId()))) return UNPROVEN;
            String signature = KotlinJvmDescriptors.method(function, member);
            if (signature == null || !signature.startsWith(member + "(") ||
                !hasBinaryMethod(image, member, signature.substring(member.length()))) return UNPROVEN;
            String identity = "external-jvm-callable-v1:" + owner + "#" + signature;
            binaryImports.put(identity, importBinding);
            return identity;
        }

        private static KotlinCompilerSymbolExtractor.ExtractedSymbol referenceProperty(
            KtSourceElement source, Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets
        ) {
            if (!(source instanceof KtPsiSourceElement)) return null;
            PsiElement psi = ((KtPsiSourceElement) source).getPsi();
            PsiElement name;
            if (psi instanceof KtProperty) {
                name = ((KtProperty) psi).getNameIdentifier();
            } else if (psi instanceof KtParameter) {
                name = ((KtParameter) psi).getNameIdentifier();
            } else return null;
            if (name == null || !(psi.getContainingFile() instanceof KtFile)) return null;
            return targets.get(declarationTargetKey(canonicalPath((KtFile) psi.getContainingFile()),
                name.getTextRange().getStartOffset(), "PROPERTY"));
        }

        void appendPropertyUsages(List<KotlinCompilerSymbolExtractor.ExtractedSymbol> symbols,
                                  Set<String> identities, List<ExtractedUsage> usages) {
            if (!complete || targetsBySite.isEmpty()) return;
            Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> properties = new HashMap<>();
            for (KotlinCompilerSymbolExtractor.ExtractedSymbol symbol : symbols) {
                if ("PROPERTY".equals(symbol.kind())) properties.put(symbol.identity(), symbol);
            }
            for (Map.Entry<PsiElement, Set<String>> site : targetsBySite.entrySet()) {
                Set<String> targets = site.getValue();
                if (targets.size() != 1) continue;
                KotlinCompilerSymbolExtractor.ExtractedSymbol property = properties.get(targets.iterator().next());
                if (property != null) addUsage(site.getKey(), property, identities, usages, PropertyAccess.CALLABLE_REFERENCE);
            }
        }

        List<ExtractedUsage> evidence() {
            if (!complete) return null;
            List<ExtractedUsage> result = new ArrayList<>();
            for (Map.Entry<PsiElement, Set<String>> site : targetsBySite.entrySet()) {
                PsiElement name = site.getKey();
                Set<String> identities = site.getValue();
                String identity = identities.size() == 1 ? identities.iterator().next() : UNPROVEN;
                ExtractedUsage usage = new ExtractedUsage(
                    canonicalPath((KtFile) name.getContainingFile()).toString(),
                    identity, name.getText(), name.getTextRange().getStartOffset(), name.getTextRange().getEndOffset()
                );
                usage.binaryKotlinImport = binaryImports.get(identity);
                result.add(usage);
            }
            result.sort(Comparator.comparing(ExtractedUsage::path).thenComparingInt(ExtractedUsage::startOffset));
            return result;
        }
    }

    private static void collectNamedReference(
        FirResolvedNamedReference reference,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<String, String> importAliases,
        Map<String, FqName> topLevelImportAliases,
        Set<String> identities,
        List<ExtractedUsage> usages,
        ExternalJavaFields externalFields,
        boolean javaDependencyNavigation,
        boolean assignmentTarget,
        Map<PsiElement, Set<FirPropertySymbol>> readWriteProperties,
        Map<PsiElement, Set<FirPropertySymbol>> assignmentCallReads,
        boolean objectMemberAlias,
        Map<PsiElement, int[]> propertyUpdates,
        Path friendPath
    ) {
        KtSourceElement usageSource = reference.getSource();
        KtSourceElement targetSource = reference.getResolvedSymbol().getSource();
        if (!(usageSource instanceof KtPsiSourceElement)) return;
        PsiElement usagePsi = ((KtPsiSourceElement) usageSource).getPsi();
        if (javaDependencyNavigation && reference.getResolvedSymbol() instanceof FirSyntheticPropertySymbol) {
            addJavaSyntheticAccessorUsage((FirSyntheticPropertySymbol) reference.getResolvedSymbol(), usagePsi,
                assignmentTarget, identities, usages);
            return;
        }
        if (reference.getResolvedSymbol() instanceof FirFieldSymbol) {
            if (externalFields == null) throw failure("kotlin.usageExternalFieldUnsupported");
            externalFields.collect((FirFieldSymbol) reference.getResolvedSymbol(), usagePsi, identities, usages);
            return;
        }
        if (reference.getResolvedSymbol() instanceof FirEnumEntrySymbol) {
            FirEnumEntrySymbol entry = (FirEnumEntrySymbol) reference.getResolvedSymbol();
            ClassId owner = entry.getCallableId().getClassId();
            if (topLevelImportAliases != null && owner != null &&
                "kotlin.LazyThreadSafetyMode".equals(owner.asSingleFqName().asString())) return;
            throw failure("kotlin.usageExternalEnumEntryUnsupported");
        }
        if (!(usagePsi instanceof KtSimpleNameExpression)) {
            if (reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol) {
                addResolvedFunctionUsage(
                    usagePsi, (FirNamedFunctionSymbol) reference.getResolvedSymbol(), targets, identities, usages, friendPath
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
                    usagePsi, (FirNamedFunctionSymbol) reference.getResolvedSymbol(), targets, identities, usages, friendPath
                );
            } else if (reference.getResolvedSymbol() instanceof FirPropertySymbol) {
                FirPropertySymbol property = (FirPropertySymbol) reference.getResolvedSymbol();
                String owner = externalCallableOwner(
                    property.getCallableId().getClassId(), property.getFir().getContainerSource()
                );
                String propertyName = property.getName().asString();
                if (owner != null && property.getCallableId().getClassId() == null &&
                    property.getFir().getStatus().isConst() && externalFields != null &&
                    Boolean.getBoolean("refactorkit.kotlin.captureImportBindings")) {
                    if (!(usagePsi instanceof KtSimpleNameExpression) ||
                        !usagePsi.getText().equals(propertyName) &&
                        !matchesPropertyImportAlias(usagePsi, property, topLevelImportAliases)) {
                        throw failure("kotlin.usageExternalFieldUnsupported");
                    }
                    PsiElement identifier = ((KtSimpleNameExpression) usagePsi).getReferencedNameElement();
                    externalFields.collectBoundField(owner, propertyName, identifier, identities, usages);
                    return;
                }
                String getterName = JvmAbi.getterName(propertyName);
                if (owner != null && property.getFir().getGetter() == null) {
                    throw failure("kotlin.usageExternalFieldUnsupported");
                }
                if (owner != null && !usagePsi.getText().equals(propertyName)) {
                    // An import from a dependency has no declaration in this source set.
                    if (!matchesPropertyImportAlias(usagePsi, property, topLevelImportAliases)) {
                        throw failure("kotlin.usagePropertyAliasUnsupported");
                    }
                    if (!Boolean.getBoolean("refactorkit.kotlin.captureImportBindings")) return;
                }
                if (owner != null) {
                    String descriptor = requirePropertyGetterDescriptor(property.getFir());
                    boolean customAccessor = hasJvmName(property.getFir().getGetter()) || hasJvmName(property.getFir().getSetter());
                    PropertyAccess access = PropertyAccess.UNSUPPORTED;
                    if (!customAccessor && usagePsi instanceof KtSimpleNameExpression) {
                        access = extensionPropertyAccess(property, (KtSimpleNameExpression) usagePsi,
                            assignmentTarget, readWriteProperties, assignmentCallReads);
                    }
                    BinaryKotlinImport importBinding = customAccessor ? null : binaryKotlinImport(
                        property.getCallableId(), property.getFir(), owner
                    );
                    addExternalCallableUsage(usagePsi, owner, getterName, descriptor, identities, usages, access, importBinding);
                }
            }
            return;
        }
        PsiElement targetPsi = ((KtPsiSourceElement) targetSource).getPsi();
        if (parent(usagePsi, KtCallableReferenceExpression.class) != null ||
            parent(usagePsi, KtImportDirective.class) != null ||
            KotlinCompilerSymbolExtractor.hasLocalOrAnonymousOwner(targetPsi)) return;
        PsiElement targetIdentifier;
        KtFile targetFile;
        String targetKind;
        KtConstructor<?> sourceConstructor = reference.getResolvedSymbol() instanceof FirConstructorSymbol
            ? sourceConstructor(targetPsi) : null;
        if (sourceConstructor == null && Boolean.getBoolean("refactorkit.kotlin.captureImportBindings") &&
            reference.getResolvedSymbol() instanceof FirConstructorSymbol && targetPsi instanceof KtClass) {
            FirConstructorSymbol symbol = (FirConstructorSymbol) reference.getResolvedSymbol();
            ClassId owner = symbol.getCallableId().getClassId();
            KtClass type = (KtClass) targetPsi;
            // An implicit constructor has a JVM identity but no source constructor symbol to join.
            if (owner != null && !owner.isLocal() && owner.equals(type.getClassId()) &&
                usagePsi.getText().equals(type.getName())) {
                addExternalCallableUsage(usagePsi, binaryName(owner), "<init>", jvmDescriptor(symbol.getFir(), "<init>"),
                    identities, usages);
            }
        }
        KtClassOrObject constructorType = sourceConstructor == null ? null : sourceConstructor.getContainingClassOrObject();
        boolean constructorUsesType = constructorType instanceof KtClass &&
            (constructorType.hasModifier(KtTokens.VALUE_KEYWORD) ||
                ((KtClass) constructorType).isAnnotation() && Boolean.getBoolean("refactorkit.kotlin.sourceOutline"));
        if (constructorUsesType) {
            ClassId sourceClass = constructorType.getClassId();
            ClassId resolvedClass = ((FirConstructorSymbol) reference.getResolvedSymbol()).getCallableId().getClassId();
            if (sourceClass == null || sourceClass.isLocal() || !sourceClass.equals(resolvedClass) ||
                sourceConstructor != ((KtClass) constructorType).getPrimaryConstructor()) {
                throw failure("kotlin.usageTargetMissing");
            }
            // These source constructors do not have an ordinary matching JVM constructor.
            targetIdentifier = typeIdentifier(constructorType);
            targetFile = constructorType.getContainingKtFile();
            targetKind = typeKind(constructorType);
        } else if (sourceConstructor != null) {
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
        if (target == null && ("VARIABLE".equals(targetKind) ||
            targetPsi instanceof KtProperty && (Boolean.getBoolean("refactorkit.kotlin.sourceOutline") ||
                ((KtProperty) targetPsi).hasDelegate() && Boolean.getBoolean("refactorkit.kotlin.propertyNavigation")))) return;
        if (target == null) throw failure("kotlin.usageTargetMissing");
        PsiElement usageIdentifier = ((KtSimpleNameExpression) usagePsi).getReferencedNameElement();
        if (usageIdentifier == null) throw failure("kotlin.usageLocationUnavailable");
        String resolvedSourceName = constructorUsesType || "CONSTRUCTOR".equals(target.kind())
            ? target.name() : reference.getName().asString();
        boolean constructorAlias = reference.getResolvedSymbol() instanceof FirConstructorSymbol &&
            matchesAliasIdentity(usageIdentifier, target.owner(), importAliases);
        boolean propertyAlias = "PROPERTY".equals(target.kind()) && target.isTopLevelDeclaration() &&
            reference.getResolvedSymbol() instanceof FirPropertySymbol &&
            matchesPropertyImportAlias(usagePsi, (FirPropertySymbol) reference.getResolvedSymbol(), topLevelImportAliases);
        if (!constructorAlias && !propertyAlias && !objectMemberAlias && (!identifierName(usageIdentifier).equals(resolvedSourceName) ||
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
        if (target.hasExtensionReceiver() && "PROPERTY".equals(target.kind())) {
            access = extensionPropertyAccess((FirPropertySymbol) reference.getResolvedSymbol(),
                (KtSimpleNameExpression) usagePsi, assignmentTarget, readWriteProperties,
                assignmentCallReads);
        } else if (target.isMutableDelegatedProperty() || propertyKind == KotlinCompilerSymbolExtractor.PlainPropertyKind.MUTABLE_MEMBER ||
            propertyKind == KotlinCompilerSymbolExtractor.PlainPropertyKind.MUTABLE_CONSTRUCTOR ||
            propertyKind == KotlinCompilerSymbolExtractor.PlainPropertyKind.MUTABLE_TOP_LEVEL) {
            Set<FirPropertySymbol> proven = readWriteProperties.get(usagePsi);
            access = "I".equals(target.descriptor()) && proven != null && proven.size() == 1 &&
                proven.contains(reference.getResolvedSymbol()) ? PropertyAccess.READ_WRITE :
                mutablePropertyAccess((KtSimpleNameExpression) usagePsi, assignmentTarget);
        }
        int[] signatureOperand = null;
        if (Boolean.getBoolean("refactorkit.kotlin.captureInitializerExpressions") &&
            (propertyKind == KotlinCompilerSymbolExtractor.PlainPropertyKind.CONSTRUCTOR ||
             propertyKind == KotlinCompilerSymbolExtractor.PlainPropertyKind.MUTABLE_CONSTRUCTOR)) {
            signatureOperand = constructorPropertyOperand((KtSimpleNameExpression) usagePsi, access);
        }
        int[] compound = propertyUpdates != null &&
            propertyKind == KotlinCompilerSymbolExtractor.PlainPropertyKind.MUTABLE_CONSTRUCTOR &&
            access == PropertyAccess.READ_WRITE ? propertyUpdates.get(usagePsi) : null;
        addUsage(usageIdentifier, target, identities, usages, access, objectMemberAlias, signatureOperand, compound);
    }

    private static int[] constructorPropertyOperand(KtSimpleNameExpression name, PropertyAccess access) {
        PsiElement parent = name.getParent();
        if (parent instanceof org.jetbrains.kotlin.psi.KtSimpleNameStringTemplateEntry ||
            (parent instanceof KtQualifiedExpression && !(parent instanceof KtDotQualifiedExpression) &&
             ((KtQualifiedExpression) parent).getSelectorExpression() == name)) return null;
        PsiElement expression = propertyExpression(name);
        if (access == PropertyAccess.WRITE) {
            if (!(expression.getParent() instanceof KtBinaryExpression)) return null;
            expression = ((KtBinaryExpression) expression.getParent()).getRight();
        } else if (access != PropertyAccess.NONE && access != PropertyAccess.READ) return null;
        return expression == null ? null :
            new int[] {expression.getTextRange().getStartOffset(), expression.getTextRange().getEndOffset()};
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
        FirVariableAssignment assignment, Map<PsiElement, Set<FirPropertySymbol>> readWriteProperties,
        Map<PsiElement, int[]> propertyUpdates, boolean captureImportBindings,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets, Set<String> identities, List<ExtractedUsage> usages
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
        FirPropertySymbol property = (FirPropertySymbol) bound.getResolvedSymbol();
        boolean extensionImport = captureImportBindings && property.getFir().getReceiverParameter() != null &&
            property.getCallableId().getClassId() == null;
        PsiElement name = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(name instanceof KtSimpleNameExpression)) return;
        PsiElement expression = propertyExpression((KtSimpleNameExpression) name);
        PsiElement parent = expression.getParent();
        String operator = null;
        KtBinaryExpression binary = parent instanceof KtBinaryExpression &&
            ((KtBinaryExpression) parent).getLeft() == expression ? (KtBinaryExpression) parent : null;
        if (binary != null) {
            if (binary.getOperationToken() == KtTokens.PLUSEQ) operator = "plus";
            else if (propertyUpdates != null || extensionImport) {
                if (binary.getOperationToken() == KtTokens.MINUSEQ) operator = "minus";
                else if (binary.getOperationToken() == KtTokens.MULTEQ) operator = "times";
                else if (binary.getOperationToken() == KtTokens.DIVEQ) operator = "div";
                else if (binary.getOperationToken() == KtTokens.PERCEQ) operator = "rem";
            }
        } else if (parent instanceof KtUnaryExpression && ((KtUnaryExpression) parent).getBaseExpression() == expression) {
            KtUnaryExpression unary = (KtUnaryExpression) parent;
            if (unary.getOperationToken() == KtTokens.PLUSPLUS) operator = "inc";
            else if (unary.getOperationToken() == KtTokens.MINUSMINUS) operator = "dec";
        }
        FirReference callee = ((FirFunctionCall) assignment.getRValue()).getCalleeReference();
        if (operator == null) return;
        boolean builtIn = isIntOperator(callee, operator, binary == null ? "()I" : "(I)I");
        if (!builtIn) {
            if (!extensionImport || !property.getFir().isVar() || property.getFir().getSetter() == null ||
                !recordImportOperator(callee, operator, binary == null ? 0 : 1, false,
                    name, targets, identities, usages)) return;
        }
        readWriteProperties.computeIfAbsent(name, key -> new HashSet<FirPropertySymbol>())
            .add(property);
        if (!builtIn || propertyUpdates == null || (binary != null && binary.getRight() == null)) return;
        PsiElement selector = name.getParent();
        PsiElement receiver = null;
        if (selector instanceof KtQualifiedExpression && ((KtQualifiedExpression) selector).getSelectorExpression() == name) {
            if (!(selector instanceof KtDotQualifiedExpression) || expression != selector) return;
            receiver = ((KtDotQualifiedExpression) selector).getReceiverExpression();
        } else if (expression != name) return;
        PsiElement operatorToken = binary == null ? ((KtUnaryExpression) parent).getOperationReference() :
            binary.getOperationReference();
        PsiElement right = binary == null ? null : binary.getRight();
        int[] proof = new int[] {
            expression.getTextRange().getStartOffset(),
            operatorToken.getTextRange().getStartOffset(), operatorToken.getTextRange().getEndOffset(),
            right == null ? -1 : right.getTextRange().getStartOffset(),
            parent.getTextRange().getEndOffset(),
            receiver == null ? -1 : receiver.getTextRange().getEndOffset()
        };
        propertyUpdates.merge(name, proof, (old, current) -> java.util.Arrays.equals(old, current) ? old : new int[0]);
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

    private static void addJavaSyntheticAccessorUsage(
        FirSyntheticPropertySymbol property, PsiElement usage, boolean assignmentTarget,
        Set<String> identities, List<ExtractedUsage> usages
    ) {
        if (!(usage instanceof KtSimpleNameExpression) ||
            parent(usage, KtCallableReferenceExpression.class) != null ||
            parent(usage, KtImportDirective.class) != null) return;
        KtSimpleNameExpression name = (KtSimpleNameExpression) usage;
        PsiElement token = name.getReferencedNameElement();
        if (token == null || !property.getName().asString().equals(token.getText())) return;
        PropertyAccess access = mutablePropertyAccess(name, assignmentTarget);
        if (access != PropertyAccess.READ && access != PropertyAccess.WRITE) return;
        FirSyntheticPropertyAccessorSymbol accessor = access == PropertyAccess.WRITE
            ? property.getSetterSymbol() : property.getGetterSymbol();
        FirSimpleFunction function = javaSyntheticAccessor(accessor);
        if (function == null) return;
        String owner = externalCallableOwner(function.getSymbol().getCallableId().getClassId(), function.getContainerSource());
        if (owner == null) return;
        String method = function.getName().asString();
        addExternalCallableUsage(token, owner, method, jvmDescriptor(function, method), identities, usages);
    }

    private static FirSimpleFunction javaSyntheticAccessor(FirSyntheticPropertyAccessorSymbol accessor) {
        if (accessor == null) return null;
        FirSimpleFunction function = accessor.getDelegateFunctionSymbol().getFir();
        for (int depth = 0; ClassMembersKt.isSubstitutionOverride(function); depth++) {
            if (depth == 16) return null;
            function = ClassMembersKt.getOriginalForSubstitutionOverrideAttr(function);
            if (function == null) return null;
        }
        if (!(function instanceof FirJavaMethod || function.getOrigin() instanceof FirDeclarationOrigin.Enhancement) ||
            ClassMembersKt.isIntersectionOverride(function)) return null;
        return function;
    }

    private static void collectAssignmentCallRead(
        FirFunctionCall call, Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Set<String> identities, List<ExtractedUsage> usages, Map<PsiElement, Set<FirPropertySymbol>> assignmentCallReads
    ) {
        if (!(call.getSource() instanceof KtPsiSourceElement) ||
            !(call.getCalleeReference() instanceof FirResolvedNamedReference) ||
            !(call.getExplicitReceiver() instanceof FirPropertyAccessExpression) ||
            call.getArgumentList().getArguments().size() != 1) return;
        PsiElement expression = ((KtPsiSourceElement) call.getSource()).getPsi();
        if (!(expression instanceof KtBinaryExpression)) return;
        KtBinaryExpression operation = (KtBinaryExpression) expression;
        String operator = assignmentMethod(operation);
        if (operator == null) return;

        FirPropertyAccessExpression receiver = (FirPropertyAccessExpression) call.getExplicitReceiver();
        if (receiver != call.getDispatchReceiver() && receiver != call.getExtensionReceiver()) return;
        if (!(receiver.getCalleeReference() instanceof FirResolvedNamedReference)) return;
        FirResolvedNamedReference reference = (FirResolvedNamedReference) receiver.getCalleeReference();
        if (!(reference.getResolvedSymbol() instanceof FirPropertySymbol) ||
            !(reference.getSource() instanceof KtPsiSourceElement)) return;
        FirPropertySymbol property = (FirPropertySymbol) reference.getResolvedSymbol();
        PsiElement name = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(name instanceof KtSimpleNameExpression) || propertyExpression((KtSimpleNameExpression) name) != operation.getLeft() ||
            property.getFir().getReceiverParameter() == null || property.getCallableId().getClassId() != null ||
            !(property.getSource() instanceof KtPsiSourceElement ||
                property.getFir().getContainerSource() instanceof JvmPackagePartSource)) return;

        if (recordImportOperator(call.getCalleeReference(), operator, 1, true, name, targets, identities, usages)) {
            assignmentCallReads.computeIfAbsent(name, key -> new HashSet<>()).add(property);
        }
    }

    private static boolean recordImportOperator(
        FirReference reference, String operator, int arity, boolean returnsUnit, PsiElement propertyName,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets, Set<String> identities, List<ExtractedUsage> usages
    ) {
        if (!(reference instanceof FirResolvedNamedReference)) return false;
        FirResolvedNamedReference callee = (FirResolvedNamedReference) reference;
        if (!(callee.getResolvedSymbol() instanceof FirNamedFunctionSymbol)) return false;
        FirNamedFunctionSymbol method = (FirNamedFunctionSymbol) callee.getResolvedSymbol();
        if (!operator.equals(method.getName().asString()) || !method.getFir().getStatus().isOperator() ||
            method.getFir().getValueParameters().size() != arity ||
            jvmDescriptor(method.getFir(), operator).endsWith(")V") != returnsUnit ||
            !hasImportOperatorBinaryMethod(method, operator)) return false;
        // The property occurrence identifies this operator even when the update uses a prefix.
        int before = usages.size();
        addResolvedFunctionUsage(propertyName, method, targets, identities, usages);
        return usages.size() == before + 1;
    }

    private static String assignmentMethod(KtBinaryExpression operation) {
        if (operation.getOperationToken() == KtTokens.PLUSEQ) return "plusAssign";
        if (operation.getOperationToken() == KtTokens.MINUSEQ) return "minusAssign";
        if (operation.getOperationToken() == KtTokens.MULTEQ) return "timesAssign";
        if (operation.getOperationToken() == KtTokens.DIVEQ) return "divAssign";
        if (operation.getOperationToken() == KtTokens.PERCEQ) return "remAssign";
        return null;
    }

    private static boolean hasImportOperatorBinaryMethod(FirNamedFunctionSymbol method, String name) {
        if (method.getSource() instanceof KtPsiSourceElement) {
            return ((KtPsiSourceElement) method.getSource()).getPsi() instanceof KtNamedFunction;
        }
        FirNamedFunctionSymbol declaration = kotlinLibraryDeclaration(method);
        if (declaration == null) return false;
        DeserializedContainerSource container = declaration.getFir().getContainerSource();
        KotlinJvmBinaryClass image = container instanceof KotlinJvmBinarySourceElement
            ? ((KotlinJvmBinarySourceElement) container).getBinaryClass()
            : ((JvmPackagePartSource) container).getKnownJvmBinaryClass();
        if (image == null) return false;
        return hasBinaryMethod(image, name, jvmDescriptor(declaration.getFir(), name));
    }

    private static boolean hasBinaryMethod(KotlinJvmBinaryClass image, String name, String descriptor) {
        int[] matches = {0};
        image.visitMembers(new KotlinJvmBinaryClass.MemberVisitor() {
            @Override public KotlinJvmBinaryClass.MethodAnnotationVisitor visitMethod(Name methodName, String methodDescriptor) {
                if (methodName.asString().equals(name) && methodDescriptor.equals(descriptor)) matches[0]++;
                return null;
            }
            @Override public KotlinJvmBinaryClass.AnnotationVisitor visitField(Name fieldName, String descriptor, Object value) {
                return null;
            }
        }, null);
        return matches[0] == 1;
    }

    private static PropertyAccess extensionPropertyAccess(
        FirPropertySymbol property, KtSimpleNameExpression name, boolean assignmentTarget,
        Map<PsiElement, Set<FirPropertySymbol>> readWriteProperties,
        Map<PsiElement, Set<FirPropertySymbol>> assignmentCallReads
    ) {
        if (!assignmentTarget && java.util.Collections.singleton(property).equals(assignmentCallReads.get(name))) {
            return PropertyAccess.READ;
        }
        if (Boolean.getBoolean("refactorkit.kotlin.captureImportBindings") &&
            property.getFir().getReceiverParameter() != null && property.getCallableId().getClassId() == null &&
            property.getFir().isVar() && property.getFir().getSetter() != null &&
            java.util.Collections.singleton(property).equals(readWriteProperties.get(name))) {
            return PropertyAccess.READ_WRITE;
        }
        return mutablePropertyAccess(name, assignmentTarget);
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
        addResolvedFunctionUsage(usagePsi, function, targets, identities, usages, null);
    }

    private static void addResolvedFunctionUsage(
        PsiElement usagePsi,
        FirNamedFunctionSymbol function,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Set<String> identities,
        List<ExtractedUsage> usages,
        Path friendPath
    ) {
        PsiElement location = boundedUsageElement(usagePsi);
        if (location == null || !(location.getContainingFile() instanceof KtFile)) return;
        KtSourceElement targetSource = function.getSource();
        if (targetSource instanceof KtPsiSourceElement) {
            PsiElement targetPsi = ((KtPsiSourceElement) targetSource).getPsi();
            KtNamedFunction declaration = targetPsi instanceof KtNamedFunction
                ? (KtNamedFunction) targetPsi : parent(targetPsi, KtNamedFunction.class);
            if (declaration == null || parent(declaration, KtBlockExpression.class) != null ||
                KotlinCompilerSymbolExtractor.hasLocalOrAnonymousOwner(declaration)) return;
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
        FirNamedFunctionSymbol library = kotlinLibraryDeclaration(function);
        FirNamedFunctionSymbol binary = library == null ? function : library;
        String owner = externalCallableOwner(binary.getCallableId().getClassId(), binary.getFir().getContainerSource());
        if (owner != null) {
            String name = binary.getName().asString();
            String descriptor = jvmDescriptor(binary.getFir(), name);
            String memberName = library == null ? name : friendJvmMemberName(friendPath, library, owner, name, descriptor);
            if (memberName == null) throw failure("kotlin.usageTargetMissing");
            BinaryKotlinImport importBinding = library == null ? null :
                binaryKotlinImport(library.getCallableId(), library.getFir(), owner);
            if (library != null && hasJvmName(library.getFir())) {
                String namedMember = importBinding != null &&
                    Boolean.getBoolean("refactorkit.kotlin.captureInitializerExpressions")
                    ? binaryJvmName(library.getFir(), owner, descriptor) : null;
                if (namedMember == null) importBinding = null;
                else memberName = namedMember;
            }
            boolean binaryMember = library != null && library.getFir().getContainerSource() instanceof KotlinJvmBinarySourceElement &&
                library.getFir().getDispatchReceiverType() != null && library.getFir().getReceiverParameter() == null;
            addExternalCallableUsage(location, owner, memberName, descriptor, identities, usages, PropertyAccess.NONE,
                importBinding, binaryMember);
        }
    }

    private static String friendJvmMemberName(
        Path friendPath, FirFunctionSymbol<?> declaration, String owner, String name, String descriptor
    ) {
        if (friendPath != null && declaration instanceof FirNamedFunctionSymbol && declaration.getCallableId().getClassId() != null &&
            declaration.getFir().getStatus().getVisibility() == org.jetbrains.kotlin.descriptors.Visibilities.Internal.INSTANCE) {
            return KotlinInternalFunctionSignatures.fromFriend(friendPath, owner, name, descriptor);
        }
        return name;
    }

    private static final class BinaryKotlinImport {
        final String name;
        final boolean hasReceiver;

        BinaryKotlinImport(String name, boolean hasReceiver) {
            this.name = name;
            this.hasReceiver = hasReceiver;
        }
    }

    private static BinaryKotlinImport binaryKotlinImport(CallableId id, FirCallableDeclaration declaration, String owner) {
        if (id.getClassId() != null || !(declaration.getOrigin() instanceof FirDeclarationOrigin.Library) ||
            !(declaration.getContainerSource() instanceof JvmPackagePartSource)) return null;
        String packageName = id.getPackageName().asString();
        int ownerPackageEnd = owner.lastIndexOf('.');
        if (ownerPackageEnd < 0 || !packageName.equals(owner.substring(0, ownerPackageEnd))) return null;
        String importName = id.asSingleFqName().asString();
        return importName.length() <= 2048 && BINARY_KOTLIN_IMPORT_NAME.matcher(importName).matches()
            ? new BinaryKotlinImport(importName, declaration.getReceiverParameter() != null) : null;
    }

    private static final java.util.regex.Pattern BINARY_KOTLIN_IMPORT_NAME =
        java.util.regex.Pattern.compile(KotlinJvmNames.IMPORT_NAME);

    private static FirNamedFunctionSymbol kotlinLibraryDeclaration(FirNamedFunctionSymbol symbol) {
        FirNamedFunctionSymbol declaration = originalSubstitutionFunction(symbol);
        return declaration != null && isKotlinLibraryFunction(declaration.getFir()) ? declaration : null;
    }

    private static FirNamedFunctionSymbol originalSubstitutionFunction(FirNamedFunctionSymbol symbol) {
        FirSimpleFunction declaration = symbol.getFir();
        for (int depth = 0; ClassMembersKt.isSubstitutionOverride(declaration); depth++) {
            if (depth == 16) return null;
            declaration = ClassMembersKt.getOriginalForSubstitutionOverrideAttr(declaration);
            if (declaration == null) return null;
        }
        return ClassMembersKt.isIntersectionOverride(declaration) ? null : declaration.getSymbol();
    }

    private static boolean isKotlinLibraryFunction(FirFunction declaration) {
        DeserializedContainerSource container = declaration.getContainerSource();
        return declaration.getOrigin() instanceof FirDeclarationOrigin.Library &&
            (container instanceof JvmPackagePartSource || container instanceof KotlinJvmBinarySourceElement);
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

    private static void collectConstructorAlias(
        FirTypeAlias alias, Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Set<String> identities, List<ExtractedUsage> usages
    ) {
        KtSourceElement source = alias.getSource();
        if (!(source instanceof KtPsiSourceElement)) return;
        PsiElement psi = ((KtPsiSourceElement) source).getPsi();
        if (!(psi instanceof KtTypeAlias)) return;
        PsiElement identifier = ((KtTypeAlias) psi).getNameIdentifier();
        KotlinCompilerSymbolExtractor.ExtractedSymbol target = expandedConstructorType(alias.getSymbol(), targets);
        if (identifier != null && target != null) addUsage(identifier, target, identities, usages);
    }

    private static KotlinCompilerSymbolExtractor.ExtractedSymbol expandedConstructorType(
        FirTypeAliasSymbol alias, Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets
    ) {
        FirResolvedTypeRef expanded = alias.getResolvedExpandedTypeRef();
        if (expanded == null || !(expanded.getType() instanceof ConeClassLikeType)) return null;
        ClassId classId = ((ConeClassLikeType) expanded.getType()).getLookupTag().getClassId();
        return targets.get(binaryName(classId));
    }

    private static void collectTypeReference(
        FirResolvedTypeRef typeRef,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<FirTypeParameterSymbol, KotlinCompilerSymbolExtractor.ExtractedSymbol> typeParameters,
        Map<String, String> importAliases,
        Set<String> identities,
        List<ExtractedUsage> usages,
        FirSession session,
        boolean[] seenBoundedTypealias,
        boolean signatureAnalysis,
        boolean allowFunctionTypeAliases
    ) {
        KtSourceElement source = typeRef.getSource();
        if (!(source instanceof KtPsiSourceElement)) return;
        if (unsupportedTypeAlias(typeRef.getType(), 0, session, allowFunctionTypeAliases)) {
            // A bounded typealias usage (chain depth within the guard) makes the file unsupported;
            // the refusal is deferred so an excessive typealias traversal elsewhere in the same
            // callable can still report kotlin.usageTypeDepthLimitExceeded. Excessive traversal
            // already threw inside unsupportedTypeAlias.
            if (!signatureAnalysis) seenBoundedTypealias[0] = true;
        }
        KotlinCompilerSymbolExtractor.ExtractedSymbol target;
        String externalIdentity = null;
        if (typeRef.getType() instanceof ConeClassLikeType) {
            ClassId classId = ((ConeClassLikeType) typeRef.getType()).getLookupTag().getClassId();
            if (classId.isLocal()) return;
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
            ConeKotlinType abbreviation = AbbreviatedTypeAttributeKt.getAbbreviatedType(typeRef.getType());
            boolean alias = signatureAnalysis && abbreviation instanceof ConeClassLikeType &&
                identifier.getText().equals(((ConeClassLikeType) abbreviation).getLookupTag().getClassId()
                    .getShortClassName().asString());
            if (!alias && !matchesTargetName(identifier, target, importAliases)) return;
            addUsage(identifier, target, identities, usages);
        } else if (externalIdentity != null &&
            (identifier.getText().equals(externalIdentity.substring(
                Math.max(externalIdentity.lastIndexOf('.'), externalIdentity.lastIndexOf('$')) + 1
            )) || matchesAliasIdentity(identifier, externalTypeIdentity(externalIdentity), importAliases))) {
            addExternalUsage(identifier, externalIdentity, identities, usages);
        }
    }

    private static void collectImportTypeArguments(
        ConeKotlinType resolved,
        PsiElement syntax,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Map<String, String> importAliases,
        Set<String> identities,
        List<ExtractedUsage> usages,
        int depth
    ) {
        if (depth >= MAX_TYPE_ARGUMENT_DEPTH) return;
        PsiElement element = syntax instanceof KtTypeReference ? ((KtTypeReference) syntax).getTypeElement() : syntax;
        if (element instanceof KtNullableType) element = ((KtNullableType) element).getInnerType();
        if (!(element instanceof KtUserType)) return;
        List<KtTypeProjection> arguments = ((KtUserType) element).getTypeArguments();
        ConeTypeProjection[] types = resolved.getTypeArguments();
        if (arguments.size() != types.length) return;
        for (int index = 0; index < types.length; index++) {
            KtTypeReference argument = arguments.get(index).getTypeReference();
            if (argument == null || !(types[index] instanceof ConeKotlinTypeProjection)) continue;
            ConeKotlinType type = ((ConeKotlinTypeProjection) types[index]).getType();
            if (type instanceof ConeClassLikeType) {
                ClassId classId = ((ConeClassLikeType) type).getLookupTag().getClassId();
                PsiElement name = typeIdentifier(argument);
                if (!classId.isLocal() && name != null) {
                    String owner = binaryName(classId);
                    KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(owner);
                    if (target != null && matchesTargetName(name, target, importAliases)) {
                        addUsage(name, target, identities, usages);
                    } else if (target == null && (name.getText().equals(classId.getShortClassName().asString()) ||
                        matchesAliasIdentity(name, externalTypeIdentity(owner), importAliases))) {
                        addExternalUsage(name, owner, identities, usages);
                    }
                }
            }
            collectImportTypeArguments(type, argument, targets, importAliases, identities, usages, depth + 1);
        }
    }

    private static boolean unsupportedTypeAlias(
        ConeKotlinType type, int depth, FirSession session, boolean allowFunctionTypeAliases
    ) {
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
            // A function type alias affects callable types through expansion. It does not name
            // a Kotlin function. Keep scanning the arguments for aliases to nominal types.
            if (!allowFunctionTypeAliases || !(FunctionalTypeUtilsKt.isBasicFunctionType(type, session) ||
                    FunctionalTypeUtilsKt.isSuspendOrKSuspendFunctionType(type, session))) return true;
        }
        for (ConeTypeProjection argument : type.getTypeArguments()) {
            if (argument instanceof ConeKotlinTypeProjection && unsupportedTypeAlias(
                ((ConeKotlinTypeProjection) argument).getType(), depth + 1, session, allowFunctionTypeAliases)) {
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
        Map<String, String> importAliases,
        Map<String, FqName> topLevelImportAliases,
        FirSession signatureSession,
        Set<String> identities,
        List<ExtractedUsage> usages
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
        if (target == null && signatureSession != null) {
            FirClassLikeSymbol<?> imported = FirSymbolProviderKt.getSymbolProvider(signatureSession).getClassLikeSymbolByClassId(classId);
            if (imported instanceof FirTypeAliasSymbol) {
                FirTypeAliasSymbol importedAlias = (FirTypeAliasSymbol) imported;
                refuseTypeAliasDepth(importedAlias, signatureSession);
                target = expandedConstructorType(importedAlias, targets);
            }
        }
        String targetIdentity = target == null ? externalTypeIdentity(binaryIdentity) : target.identity();
        PsiElement sourcePsi = ((KtPsiSourceElement) importSource).getPsi();
        KtImportDirective directive = sourcePsi instanceof KtImportDirective ?
            (KtImportDirective) sourcePsi : parent(sourcePsi, KtImportDirective.class);
        if (directive == null || !alias.asString().equals(directive.getAliasName())) {
            throw failure("kotlin.usageAliasLocationUnavailable");
        }
        if (signatureSession != null && target != null && directive.getAlias() != null) {
            PsiElement identifier = directive.getAlias().getNameIdentifier();
            if (identifier != null) addUsage(identifier, target, identities, usages);
        }
        String key = aliasKey(canonicalPath(directive.getContainingKtFile()), alias.asString());
        String previous = importAliases.put(key, targetIdentity);
        if (previous != null && !previous.equals(targetIdentity)) throw failure("kotlin.usageAliasCollision");
        if (topLevelImportAliases != null && parent == null) topLevelImportAliases.put(key, importedFqName);
    }

    private static boolean collectPropertyImport(
        FirResolvedImport resolvedImport,
        FirSymbolProvider provider,
        Map<String, KotlinCompilerSymbolExtractor.ExtractedSymbol> targets,
        Set<String> identities,
        List<ExtractedUsage> usages
    ) {
        FqName qualified = resolvedImport.getImportedFqName();
        Name name = resolvedImport.getImportedName();
        if (resolvedImport.isAllUnder() || qualified == null || name == null ||
            resolvedImport.getResolvedParentClassId() != null ||
            !(resolvedImport.getSource() instanceof KtPsiSourceElement)) return false;
        if (provider.getClassLikeSymbolByClassId(ClassId.topLevel(qualified)) != null) return false;
        List<FirCallableSymbol<?>> candidates = provider.getTopLevelCallableSymbols(qualified.parent(), name);
        if (candidates.size() != 1 || !(candidates.get(0) instanceof FirPropertySymbol)) return false;
        FirPropertySymbol property = (FirPropertySymbol) candidates.get(0);
        if (!qualified.equals(property.getCallableId().asSingleFqName()) ||
            !(property.getFir().getSource() instanceof KtPsiSourceElement)) return false;
        PsiElement source = ((KtPsiSourceElement) property.getFir().getSource()).getPsi();
        if (!(source instanceof KtProperty)) return false;
        KtProperty declaration = (KtProperty) source;
        PsiElement propertyName = declaration.getNameIdentifier();
        if (propertyName == null) return false;
        String key = declarationTargetKey(canonicalPath(declaration.getContainingKtFile()),
            propertyName.getTextRange().getStartOffset(), "PROPERTY");
        KotlinCompilerSymbolExtractor.ExtractedSymbol target = targets.get(key);
        if (target == null || !target.isTopLevelDeclaration()) return false;
        PsiElement importSource = ((KtPsiSourceElement) resolvedImport.getSource()).getPsi();
        KtImportDirective directive = importSource instanceof KtImportDirective ?
            (KtImportDirective) importSource : parent(importSource, KtImportDirective.class);
        if (directive == null) return false;
        PsiElement original = typeIdentifier(directive);
        if (original == null || !original.getText().equals(target.name())) return false;
        addUsage(original, target, identities, usages, PropertyAccess.IMPORT);
        if (directive.getAlias() != null) {
            PsiElement alias = directive.getAlias().getNameIdentifier();
            Name resolvedAlias = resolvedImport.getAliasName();
            if (alias != null && resolvedAlias != null && resolvedAlias.asString().equals(directive.getAliasName())) {
                addUsage(alias, target, identities, usages, PropertyAccess.IMPORT);
            }
        }
        return true;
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

    private static boolean matchesPropertyImportAlias(
        PsiElement usage, FirPropertySymbol property, Map<String, FqName> topLevelImportAliases
    ) {
        if (topLevelImportAliases == null || property.getCallableId().getClassId() != null ||
            !(usage instanceof KtSimpleNameExpression) || !(usage.getContainingFile() instanceof KtFile)) return false;
        String alias = ((KtSimpleNameExpression) usage).getReferencedName();
        String key = aliasKey(canonicalPath((KtFile) usage.getContainingFile()), alias);
        return property.getCallableId().asSingleFqName().equals(topLevelImportAliases.get(key));
    }

    private static boolean matchesAliasIdentity(
        PsiElement identifier,
        String targetIdentity,
        Map<String, String> importAliases
    ) {
        if (!(identifier.getContainingFile() instanceof KtFile)) return false;
        return targetIdentity.equals(importAliases.get(aliasKey(
            canonicalPath((KtFile) identifier.getContainingFile()), identifierName(identifier)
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
        if (identifierName(identifier).equals(target.name())) return true;
        return matchesAliasIdentity(identifier, target.identity(), importAliases);
    }

    private static String identifierName(PsiElement identifier) {
        String text = identifier.getText();
        if (Boolean.getBoolean("refactorkit.kotlin.sourceOutline") && text.length() > 2 &&
            text.charAt(0) == '`' && text.charAt(text.length() - 1) == '`') {
            return text.substring(1, text.length() - 1);
        }
        return text;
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
        addUsage(identifier, target, identities, usages, access, false);
    }

    private static void addUsage(
        PsiElement identifier,
        KotlinCompilerSymbolExtractor.ExtractedSymbol target,
        Set<String> identities,
        List<ExtractedUsage> usages,
        PropertyAccess access,
        boolean objectMemberAlias
    ) {
        addUsage(identifier, target, identities, usages, access, objectMemberAlias, null, null);
    }

    private static void addUsage(
        PsiElement identifier,
        KotlinCompilerSymbolExtractor.ExtractedSymbol target,
        Set<String> identities,
        List<ExtractedUsage> usages,
        PropertyAccess access,
        boolean objectMemberAlias,
        int[] constructorPropertyOperand,
        int[] constructorPropertyUpdate
    ) {
        if (Boolean.getBoolean("refactorkit.kotlin.sourceOutline") &&
            (identifier.getNode() == null || identifier.getNode().getElementType() != KtTokens.IDENTIFIER)) return;
        if (!(identifier.getContainingFile() instanceof KtFile)) throw failure("kotlin.usageLocationUnavailable");
        Path path = canonicalPath((KtFile) identifier.getContainingFile());
        int start = identifier.getTextRange().getStartOffset();
        int end = identifier.getTextRange().getEndOffset();
        String identity = path + "\u0000" + start + "\u0000" + end + "\u0000" + target.identity();
        if (!identities.add(identity)) return;
        if (usages.size() >= MAX_USAGES) throw failure("kotlin.usageLimitExceeded");
        ExtractedUsage usage = new ExtractedUsage(path.toString(), target.identity(), identifier.getText(), start, end, access, objectMemberAlias);
        usage.constructorPropertyOperand = constructorPropertyOperand;
        if (constructorPropertyUpdate != null && constructorPropertyUpdate.length == 6) {
            usage.constructorPropertyUpdate = constructorPropertyUpdate;
        }
        usages.add(usage);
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
        addExternalCallableUsage(identifier, jvmOwner, callableName, jvmDescriptor, identities, usages, propertyAccess, null);
    }

    private static void addExternalCallableUsage(
        PsiElement identifier,
        String jvmOwner,
        String callableName,
        String jvmDescriptor,
        Set<String> identities,
        List<ExtractedUsage> usages,
        PropertyAccess propertyAccess,
        BinaryKotlinImport importBinding
    ) {
        addExternalCallableUsage(identifier, jvmOwner, callableName, jvmDescriptor, identities, usages, propertyAccess,
            importBinding, false);
    }

    private static void addExternalCallableUsage(
        PsiElement identifier,
        String jvmOwner,
        String callableName,
        String jvmDescriptor,
        Set<String> identities,
        List<ExtractedUsage> usages,
        PropertyAccess propertyAccess,
        BinaryKotlinImport importBinding,
        boolean binaryMember
    ) {
        if (!(identifier.getContainingFile() instanceof KtFile)) throw failure("kotlin.usageLocationUnavailable");
        Path path = canonicalPath((KtFile) identifier.getContainingFile());
        int start = identifier.getTextRange().getStartOffset();
        int end = identifier.getTextRange().getEndOffset();
        String targetIdentity = "external-jvm-callable-v1:" + jvmOwner + "#" + callableName + jvmDescriptor;
        String identity = path + "\u0000" + start + "\u0000" + end + "\u0000" + targetIdentity;
        if (!identities.add(identity)) return;
        if (usages.size() >= MAX_USAGES) throw failure("kotlin.usageLimitExceeded");
        ExtractedUsage usage = new ExtractedUsage(path.toString(), targetIdentity, identifier.getText(), start, end, propertyAccess);
        usage.binaryKotlinImport = importBinding;
        PsiElement callee = identifier instanceof KtNameReferenceExpression ? identifier : identifier.getParent();
        if (Boolean.getBoolean("refactorkit.kotlin.captureInitializerExpressions") &&
            propertyAccess == PropertyAccess.NONE && (importBinding != null || binaryMember) &&
            callee instanceof KtNameReferenceExpression && callee.getParent() instanceof KtCallExpression) {
            KtCallExpression call = (KtCallExpression) callee.getParent();
            KtValueArgumentList arguments = call.getValueArgumentList();
            PsiElement parent = call.getParent();
            boolean qualified = parent instanceof KtQualifiedExpression &&
                ((KtQualifiedExpression) parent).getSelectorExpression() == call;
            PsiElement invocation = qualified ? parent : call;
            if ((binaryMember || qualified == importBinding.hasReceiver) && call.getCalleeExpression() == callee &&
                call.getTypeArgumentList() == null && call.getLambdaArguments().isEmpty() && arguments != null &&
                arguments.getRightParenthesis() != null && invocation.getTextLength() <= 2048) {
                usage.directExternalCall = new int[] { invocation.getTextRange().getStartOffset(),
                    invocation.getTextRange().getEndOffset(), invocation instanceof KtSafeQualifiedExpression ? 1 : 0 };
            }
        }
        usages.add(usage);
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

        private final boolean allowInstanceFields;

        private final boolean captureImportBindings;

        ExternalJavaFields(Path jdkHome, List<Path> classpath, boolean allowInstanceFields, boolean captureImportBindings) {
            this.jdkHome = jdkHome;
            this.classpath = classpath;
            this.allowInstanceFields = allowInstanceFields;
            this.captureImportBindings = captureImportBindings;
        }

        void collect(FirFieldSymbol symbol, PsiElement usage, Set<String> identities, List<ExtractedUsage> usages) {
            ClassId classId = symbol.getCallableId().getClassId();
            if (!(symbol.getFir() instanceof FirJavaField) || classId == null || classId.isLocal() ||
                !(usage instanceof KtSimpleNameExpression)) throw failure(REFUSAL);
            PsiElement identifier = ((KtSimpleNameExpression) usage).getReferencedNameElement();
            String name = symbol.getCallableId().getCallableName().asString();
            String owner = binaryName(classId);
            if (identifier == null || !name.matches("[A-Za-z_][A-Za-z_0-9]*") ||
                !(identifier.getContainingFile() instanceof KtFile)) {
                throw failure(REFUSAL);
            }
            KtFile file = (KtFile) identifier.getContainingFile();
            if (!name.equals(identifier.getText()) && (!captureImportBindings ||
                !hasFieldAlias(file, identifier.getText(), owner, name))) throw failure(REFUSAL);
            collectBoundField(owner, name, identifier, identities, usages);
        }

        void collectBoundField(String owner, String name, PsiElement identifier,
            Set<String> identities, List<ExtractedUsage> usages) {
            if (identifier == null || !(identifier.getContainingFile() instanceof KtFile)) throw failure(REFUSAL);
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

        private static boolean hasFieldAlias(KtFile file, String alias, String owner, String name) {
            String importedField = owner.replace('$', '.') + "." + name;
            return file.getImportDirectives().stream().filter(directive -> alias.equals(directive.getAliasName()))
                .filter(directive -> !directive.isAllUnder() && directive.getImportedFqName() != null &&
                    importedField.equals(directive.getImportedFqName().asString())).count() == 1;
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
                                if (captureImportBindings || !name.startsWith(versionPrefix)) return false;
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
                    } else if ((allowInstanceFields || (access & Opcodes.ACC_STATIC) != 0)
                        && (access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_ENUM)) == 0) {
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

    static boolean hasJvmName(FirCallableDeclaration declaration) {
        return declaration != null && declaration.getAnnotations().stream().anyMatch(KotlinCompilerUsageExtractor::isJvmName);
    }

    private static boolean isJvmName(FirAnnotation annotation) {
        FirTypeRef ref = annotation.getAnnotationTypeRef();
        return ref instanceof FirResolvedTypeRef
            && ((FirResolvedTypeRef) ref).getType() instanceof ConeClassLikeType
            && "kotlin.jvm.JvmName".equals(((ConeClassLikeType) ((FirResolvedTypeRef) ref).getType())
                .getLookupTag().getClassId().asSingleFqName().asString());
    }

    private static String binaryJvmName(FirSimpleFunction function, String owner, String descriptor) {
        if (!(function.getContainerSource() instanceof JvmPackagePartSource)) return null;
        KotlinJvmBinaryClass image = ((JvmPackagePartSource) function.getContainerSource()).getKnownJvmBinaryClass();
        if (image == null || !owner.equals(binaryName(image.getClassId()))) return null;
        List<FirAnnotation> annotations = function.getAnnotations().stream()
            .filter(KotlinCompilerUsageExtractor::isJvmName).collect(java.util.stream.Collectors.toList());
        if (annotations.size() != 1) return null;
        FirExpression argument = annotations.get(0).getArgumentMapping().getMapping().get(Name.identifier("name"));
        if (!(argument instanceof FirLiteralExpression)) return null;
        Object literal = ((FirLiteralExpression) argument).getValue();
        if (!(literal instanceof String) || !((String) literal).matches(KotlinJvmNames.RAW_MEMBER_NAME)) return null;
        String member = (String) literal;
        return hasBinaryMethod(image, member, descriptor) ? member : null;
    }

    private static String requirePropertyGetterDescriptor(FirProperty property) {
        String descriptor = KotlinJvmDescriptors.propertyGetter(property);
        if (descriptor == null) throw failure("kotlin.usageCallableDescriptorUnavailable");
        return descriptor;
    }

    private static String jvmDescriptor(FirFunction function, String jvmName) {
        String signature = KotlinJvmDescriptors.method(function, jvmName);
        if (signature == null || !signature.startsWith(jvmName + "(")) {
            throw failure("kotlin.usageCallableDescriptorUnavailable");
        }
        return signature.substring(jvmName.length());
    }

    private static KtConstructor<?> sourceConstructor(PsiElement source) {
        KtConstructor<?> constructor = source instanceof KtConstructor
            ? (KtConstructor<?>) source : parent(source, KtConstructor.class);
        if (constructor != null) return constructor;
        KtClassOrObject owner = source instanceof KtClassOrObject
            ? (KtClassOrObject) source : parent(source, KtClassOrObject.class);
        return owner instanceof KtClass ? ((KtClass) owner).getPrimaryConstructor() : null;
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

    static PsiElement typeIdentifier(PsiElement source) {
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

    enum PropertyAccess { NONE, READ, WRITE, READ_WRITE, UNSUPPORTED, IMPORT, CALLABLE_REFERENCE }

    static final class ExtractedUsage {
        private final String path;
        private final String targetIdentity;
        private final String selectionText;
        private final int startOffset;
        private final int endOffset;

        private final PropertyAccess propertyAccess;
        private final boolean objectMemberAlias;
        private int[][] integerInlineCall;
        private int[][] parameterReorderCall;
        private int[] constructorPropertyOperand;
        private int[] constructorPropertyUpdate;
        private BinaryKotlinImport binaryKotlinImport;
        private int[] directExternalCall;

        int[] directExternalCall() { return directExternalCall; }

        String kotlinImportName() { return binaryKotlinImport == null ? null : binaryKotlinImport.name; }
        boolean kotlinImportHasReceiver() { return binaryKotlinImport != null && binaryKotlinImport.hasReceiver; }

        private ExtractedUsage(String path, String targetIdentity, String selectionText, int startOffset, int endOffset) {
            this(path, targetIdentity, selectionText, startOffset, endOffset, PropertyAccess.NONE);
        }

        private ExtractedUsage(
            String path, String targetIdentity, String selectionText, int startOffset, int endOffset, PropertyAccess propertyAccess
        ) {
            this(path, targetIdentity, selectionText, startOffset, endOffset, propertyAccess, false);
        }

        private ExtractedUsage(
            String path, String targetIdentity, String selectionText, int startOffset, int endOffset,
            PropertyAccess propertyAccess, boolean objectMemberAlias
        ) {
            this.propertyAccess = propertyAccess;
            this.objectMemberAlias = objectMemberAlias;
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
        boolean objectMemberAlias() { return objectMemberAlias; }
        int[][] integerInlineCall() { return integerInlineCall; }
        int[][] parameterReorderCall() { return parameterReorderCall; }
        int[] constructorPropertyOperand() { return constructorPropertyOperand; }
        int[] constructorPropertyUpdate() { return constructorPropertyUpdate; }
        String inlineCallKey() { return KotlinCompilerUsageExtractor.inlineCallKey(path, startOffset, targetIdentity); }
    }
}
