package org.refactorkit.kotlin.bridge;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jetbrains.kotlin.KtPsiSourceElement;
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange;
import org.jetbrains.kotlin.com.intellij.psi.PsiElement;
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.kotlin.descriptors.ClassKind;
import org.jetbrains.kotlin.descriptors.Modality;
import org.jetbrains.kotlin.fir.FirElement;
import org.jetbrains.kotlin.fir.FirSession;
import org.jetbrains.kotlin.fir.declarations.FirFile;
import org.jetbrains.kotlin.fir.declarations.FirRegularClass;
import org.jetbrains.kotlin.fir.pipeline.FirResult;
import org.jetbrains.kotlin.fir.expressions.FirCallableReferenceAccess;
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier;
import org.jetbrains.kotlin.fir.references.FirResolvedCallableReference;
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference;
import org.jetbrains.kotlin.fir.pipeline.ModuleCompilerAnalyzedOutput;
import org.jetbrains.kotlin.fir.resolve.LookupTagUtilsKt;
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol;
import org.jetbrains.kotlin.fir.types.AbbreviatedTypeAttributeKt;
import org.jetbrains.kotlin.fir.types.ConeClassLikeType;
import org.jetbrains.kotlin.fir.types.ConeKotlinType;
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection;
import org.jetbrains.kotlin.fir.types.ConeTypeProjection;
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef;
import org.jetbrains.kotlin.fir.types.FirTypeRef;
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtClassBody;
import org.jetbrains.kotlin.psi.KtClassOrObject;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtFunctionType;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;
import org.jetbrains.kotlin.psi.KtNullableType;
import org.jetbrains.kotlin.psi.KtSuperTypeListEntry;
import org.jetbrains.kotlin.psi.KtTypeElement;
import org.jetbrains.kotlin.psi.KtTypeReference;
import org.jetbrains.kotlin.psi.KtUserType;

/** Projects strict same-script inheritance from the already-evaluated FIR frontend. */
final class KotlinStandaloneScriptTypeEvidence {
    private static final int MAX_RECORDS = 2_000;

    private KotlinStandaloneScriptTypeEvidence() {}

    private static Map<FirClassLikeSymbol<?>, Type> scriptTypes(FirResult result, KtFile script) {
        Map<FirClassLikeSymbol<?>, Type> types = new LinkedHashMap<>();
        for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
            FirVisitorVoid visitor = new FirVisitorVoid() {
                @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
                @Override public Object visitElement(FirElement element, Object ignored) {
                    visitElement(element);
                    return null;
                }
                @Override public void visitRegularClass(FirRegularClass declaration) {
                    if (types.size() > MAX_RECORDS || !(declaration.getSource() instanceof KtPsiSourceElement)) return;
                    PsiElement psi = ((KtPsiSourceElement) declaration.getSource()).getPsi();
                    if (!(psi instanceof KtClassOrObject) || !isScriptType((KtClassOrObject) psi, script)) return;
                    declaration.acceptChildren(this);
                    if (types.size() > MAX_RECORDS) return;
                    KtClassOrObject source = (KtClassOrObject) psi;
                    PsiElement name = source.getNameIdentifier();
                    if (name == null) return;
                    ClassKind classKind = declaration.getClassKind();
                    if (classKind != ClassKind.CLASS && classKind != ClassKind.INTERFACE && classKind != ClassKind.OBJECT) return;
                    Modality modality = declaration.getStatus().getModality();
                    String shape;
                    if (classKind == ClassKind.INTERFACE) shape = "interface";
                    else if (classKind == ClassKind.OBJECT) shape = "object";
                    else shape = modality == Modality.FINAL || modality == Modality.OPEN ? "concrete" : "abstract";
                    types.put(declaration.getSymbol(), new Type(declaration, output.getSession(), source, name.getTextRange(), shape));
                }
            };
            for (FirFile file : output.getFir()) file.accept(visitor);
        }
        return types.size() > MAX_RECORDS ? null : types;
    }

    static boolean isScriptType(KtClassOrObject declaration, KtFile script) {
        KtClassOrObject current = declaration;
        while (current.getParent() instanceof KtClassBody) {
            PsiElement owner = current.getParent().getParent();
            if (!(owner instanceof KtClassOrObject) || ((KtClassOrObject) owner).getNameIdentifier() == null) return false;
            current = (KtClassOrObject) owner;
        }
        return script.getScript().getDeclarations().contains(current);
    }

    static String collect(FirResult result, KtFile script, int cursor) {
        Map<FirClassLikeSymbol<?>, Type> types = scriptTypes(result, script);
        if (types == null) return null;
        StringBuilder rows = new StringBuilder();
        int count = types.size();
        boolean cursorInGraph = types.values().stream().anyMatch(type -> type.name.contains(cursor));
        for (Type child : types.values()) {
            rows.append("Y\t").append(offsets(child.name)).append('\t').append(child.shape).append('\n');
            for (FirTypeRef reference : child.declaration.getSuperTypeRefs()) {
                if (!(reference instanceof FirResolvedTypeRef)) throw new IllegalStateException("Unresolved script supertype");
                ConeKotlinType cone = ((FirResolvedTypeRef) reference).getType();
                Type parent = localType(cone, child.session, types);
                if (parent == null) continue;
                PsiElement use = referenceName(reference, child.source);
                if (use == null) throw new IllegalStateException("Missing script supertype token");
                if (++count > MAX_RECORDS) return null;
                cursorInGraph |= use.getTextRange().contains(cursor);
                rows.append("E\t").append(offsets(child.name)).append('\t').append(offsets(parent.name))
                    .append('\t').append(offsets(use.getTextRange())).append('\n');
            }
        }
        if (!cursorInGraph) {
            String anchor = typeUses(result, script, types, false, cursor);
            if (anchor == null) return null;
            rows.append(anchor);
        }
        return rows.toString();
    }

    static String definitions(FirResult result, KtFile script, boolean includeDeclarations) {
        Map<FirClassLikeSymbol<?>, Type> types = scriptTypes(result, script);
        return types == null ? null : typeUses(result, script, types, includeDeclarations, -1);
    }

    private static String typeUses(FirResult result, KtFile script, Map<FirClassLikeSymbol<?>, Type> types,
                                   boolean includeDeclarations, int cursor) {
        if (types.isEmpty()) return "";
        Set<String> rows = new LinkedHashSet<>();
        if (includeDeclarations) {
            for (Type type : types.values()) rows.add("Y\t" + offsets(type.name) + "\t" + type.shape + "\n");
        }
        for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
            FirVisitorVoid visitor = new FirVisitorVoid() {
                @Override public void visitElement(FirElement element) {
                    if (rows.size() <= MAX_RECORDS) element.acceptChildren(this);
                }
                @Override public Object visitElement(FirElement element, Object ignored) {
                    visitElement(element);
                    return null;
                }
                @Override public void visitResolvedQualifier(FirResolvedQualifier qualifier) {
                    Type target = types.get(qualifier.getSymbol());
                    if (target != null && qualifier.getSource() instanceof KtPsiSourceElement) {
                        PsiElement source = ((KtPsiSourceElement) qualifier.getSource()).getPsi();
                        PsiElement name = KotlinCompilerUsageExtractor.typeIdentifier(source);
                        if (name != null && name.getText().equals(target.source.getNameIdentifier().getText())) {
                            add(name, target);
                        }
                    }
                    visitElement(qualifier);
                }
                @Override public void visitResolvedTypeRef(FirResolvedTypeRef reference) {
                    if (reference.getSource() instanceof KtPsiSourceElement) {
                        PsiElement source = ((KtPsiSourceElement) reference.getSource()).getPsi();
                        if (source instanceof KtTypeReference) {
                            addType((KtTypeReference) source, reference.getType());
                        }
                    }
                    visitElement(reference);
                }
                @Override public void visitCallableReferenceAccess(FirCallableReferenceAccess access) {
                    if (access.getCalleeReference() instanceof FirResolvedCallableReference &&
                        ((FirResolvedCallableReference) access.getCalleeReference()).getResolvedSymbol() instanceof FirConstructorSymbol) {
                        FirResolvedCallableReference reference = (FirResolvedCallableReference) access.getCalleeReference();
                        FirConstructorSymbol constructor = (FirConstructorSymbol) reference.getResolvedSymbol();
                        PsiElement use = KotlinStandaloneScriptBridgeMain.callableReferenceName(access);
                        Type type = localType(constructor.getResolvedReturnType(), output.getSession(), types);
                        if (type != null && use != null && use.getText().equals(type.source.getNameIdentifier().getText())) {
                            if (!includeDeclarations) add(use, type);
                            else if (rows.size() <= MAX_RECORDS && script.equals(use.getContainingFile())) {
                                rows.add("R\t" + offsets(use.getTextRange()) + "\t" + offsets(type.name) + "\n");
                            }
                        }
                    }
                    visitElement(access);
                }
                @Override public void visitResolvedNamedReference(FirResolvedNamedReference reference) {
                    if (!(reference.getSource() instanceof KtPsiSourceElement) ||
                        !(reference.getResolvedSymbol() instanceof FirConstructorSymbol)) return;
                    PsiElement source = ((KtPsiSourceElement) reference.getSource()).getPsi();
                    if (!(source instanceof KtNameReferenceExpression) || !(source.getParent() instanceof KtCallExpression)) return;
                    KtCallExpression call = (KtCallExpression) source.getParent();
                    if (call.getCalleeExpression() != source) return;
                    FirConstructorSymbol constructor = (FirConstructorSymbol) reference.getResolvedSymbol();
                    Type type = localType(constructor.getResolvedReturnType(), output.getSession(), types);
                    if (type != null && source.getText().equals(type.source.getNameIdentifier().getText())) add(source, type);
                }
                private void addType(KtTypeReference source, ConeKotlinType resolved) {
                    if (rows.size() > MAX_RECORDS || !(resolved instanceof ConeClassLikeType) ||
                        AbbreviatedTypeAttributeKt.isTypealiasExpansion(resolved)) return;
                    KtTypeElement element = unwrappedType(source);
                    if (element instanceof KtUserType) {
                        KtUserType user = (KtUserType) element;
                        Type type = localType(resolved, output.getSession(), types);
                        PsiElement name = user.getReferenceExpression();
                        if (type != null && name != null && name.getText().equals(type.source.getNameIdentifier().getText())) {
                            add(name, type);
                        }
                        for (KtUserType qualifier = user.getQualifier(); qualifier != null; qualifier = qualifier.getQualifier()) {
                            if (!qualifier.getTypeArguments().isEmpty()) return;
                        }
                    } else if (element instanceof KtFunctionType) {
                        String className = ((ConeClassLikeType) resolved).getLookupTag().getClassId().asSingleFqName().asString();
                        if (!className.matches("kotlin\\.Function[0-9]+|kotlin\\.coroutines\\.SuspendFunction[0-9]+")) return;
                    } else return;
                    List<KtTypeReference> arguments = element.getTypeArgumentsAsTypes();
                    ConeTypeProjection[] projections = resolved.getTypeArguments();
                    if (arguments.size() != projections.length) return;
                    for (int i = 0; i < projections.length; i++) {
                        if (arguments.get(i) != null && projections[i] instanceof ConeKotlinTypeProjection) {
                            addType(arguments.get(i), ((ConeKotlinTypeProjection) projections[i]).getType());
                        }
                    }
                }
                private void add(PsiElement use, Type type) {
                    if (rows.size() > MAX_RECORDS || use == null || type == null || !script.equals(use.getContainingFile()) ||
                        cursor >= 0 && !use.getTextRange().contains(cursor)) return;
                    String kind = type.shape.equals("interface") || type.shape.equals("object") ? type.shape : "class";
                    rows.add("K\t" + offsets(use.getTextRange()) + "\t" + offsets(type.name) + "\t" + kind + "\n");
                }
            };
            for (FirFile file : output.getFir()) file.accept(visitor);
        }
        return rows.size() > MAX_RECORDS ? null : String.join("", rows);
    }

    private static Type localType(ConeKotlinType cone, FirSession session, Map<FirClassLikeSymbol<?>, Type> types) {
        if (!(cone instanceof ConeClassLikeType) || AbbreviatedTypeAttributeKt.isTypealiasExpansion(cone)) return null;
        FirClassLikeSymbol<?> symbol = LookupTagUtilsKt.toSymbol(((ConeClassLikeType) cone).getLookupTag(), session);
        return types.get(symbol);
    }

    private static PsiElement referenceName(FirTypeRef reference, KtClassOrObject declaration) {
        if (!(reference.getSource() instanceof KtPsiSourceElement)) return null;
        PsiElement psi = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(psi instanceof KtTypeReference)) return null;
        KtSuperTypeListEntry entry = PsiTreeUtil.getParentOfType(psi, KtSuperTypeListEntry.class);
        if (entry == null || entry.getTypeReference() != psi ||
            PsiTreeUtil.getParentOfType(entry, KtClassOrObject.class) != declaration) return null;
        return typeName((KtTypeReference) psi);
    }

    private static PsiElement typeName(KtTypeReference type) {
        KtTypeElement element = unwrappedType(type);
        return element instanceof KtUserType ? ((KtUserType) element).getReferenceExpression() : null;
    }

    private static KtTypeElement unwrappedType(KtTypeReference type) {
        KtTypeElement element = type.getTypeElement();
        return element instanceof KtNullableType ? ((KtNullableType) element).getInnerType() : element;
    }

    private static String offsets(TextRange range) {
        return range.getStartOffset() + "\t" + range.getEndOffset();
    }

    private static final class Type {
        final FirRegularClass declaration;
        final FirSession session;
        final KtClassOrObject source;
        final TextRange name;
        final String shape;

        Type(FirRegularClass declaration, FirSession session, KtClassOrObject source, TextRange name, String shape) {
            this.declaration = declaration;
            this.session = session;
            this.source = source;
            this.name = name;
            this.shape = shape;
        }
    }
}
