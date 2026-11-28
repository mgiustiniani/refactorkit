package org.refactorkit.kotlin.bridge;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.Map;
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
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference;
import org.jetbrains.kotlin.fir.pipeline.ModuleCompilerAnalyzedOutput;
import org.jetbrains.kotlin.fir.resolve.LookupTagUtilsKt;
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol;
import org.jetbrains.kotlin.fir.types.AbbreviatedTypeAttributeKt;
import org.jetbrains.kotlin.fir.types.ConeClassLikeType;
import org.jetbrains.kotlin.fir.types.ConeKotlinType;
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef;
import org.jetbrains.kotlin.fir.types.FirTypeRef;
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;
import org.jetbrains.kotlin.psi.KtQualifiedExpression;
import org.jetbrains.kotlin.psi.KtSuperTypeListEntry;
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
                    if (!(psi instanceof KtClass) || !script.getScript().getDeclarations().contains(psi)) return;
                    KtClass source = (KtClass) psi;
                    PsiElement name = source.getNameIdentifier();
                    if (name == null) return;
                    ClassKind classKind = declaration.getClassKind();
                    if (classKind != ClassKind.CLASS && classKind != ClassKind.INTERFACE) return;
                    Modality modality = declaration.getStatus().getModality();
                    String shape = classKind == ClassKind.INTERFACE ? "interface" :
                        modality == Modality.FINAL || modality == Modality.OPEN ? "concrete" : "abstract";
                    types.put(declaration.getSymbol(), new Type(declaration, output.getSession(), source, name.getTextRange(), shape));
                }
            };
            for (FirFile file : output.getFir()) file.accept(visitor);
        }
        return types.size() > MAX_RECORDS ? null : types;
    }

    static String collect(FirResult result, KtFile script) {
        Map<FirClassLikeSymbol<?>, Type> types = scriptTypes(result, script);
        if (types == null) return null;
        StringBuilder rows = new StringBuilder();
        int count = types.size();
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
                rows.append("E\t").append(offsets(child.name)).append('\t').append(offsets(parent.name))
                    .append('\t').append(offsets(use.getTextRange())).append('\n');
            }
        }
        return rows.toString();
    }

    static String definitions(FirResult result, KtFile script) {
        Map<FirClassLikeSymbol<?>, Type> types = scriptTypes(result, script);
        if (types == null) return null;
        if (types.isEmpty()) return "";
        Set<String> rows = new LinkedHashSet<>();
        for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
            FirVisitorVoid visitor = new FirVisitorVoid() {
                @Override public void visitElement(FirElement element) {
                    if (rows.size() <= MAX_RECORDS) element.acceptChildren(this);
                }
                @Override public Object visitElement(FirElement element, Object ignored) {
                    visitElement(element);
                    return null;
                }
                @Override public void visitResolvedTypeRef(FirResolvedTypeRef reference) {
                    if (reference.getSource() instanceof KtPsiSourceElement) {
                        PsiElement source = ((KtPsiSourceElement) reference.getSource()).getPsi();
                        if (source instanceof KtTypeReference) {
                            PsiElement name = typeName((KtTypeReference) source);
                            add(name, localType(reference.getType(), output.getSession(), types));
                        }
                    }
                    visitElement(reference);
                }
                @Override public void visitResolvedNamedReference(FirResolvedNamedReference reference) {
                    if (!(reference.getSource() instanceof KtPsiSourceElement) ||
                        !(reference.getResolvedSymbol() instanceof FirConstructorSymbol)) return;
                    PsiElement source = ((KtPsiSourceElement) reference.getSource()).getPsi();
                    if (!(source instanceof KtNameReferenceExpression) || !(source.getParent() instanceof KtCallExpression)) return;
                    KtCallExpression call = (KtCallExpression) source.getParent();
                    if (call.getCalleeExpression() != source || call.getParent() instanceof KtQualifiedExpression &&
                        ((KtQualifiedExpression) call.getParent()).getSelectorExpression() == call) return;
                    FirConstructorSymbol constructor = (FirConstructorSymbol) reference.getResolvedSymbol();
                    Type type = localType(constructor.getResolvedReturnType(), output.getSession(), types);
                    if (type != null && source.getText().equals(type.source.getNameIdentifier().getText())) add(source, type);
                }
                private void add(PsiElement use, Type type) {
                    if (rows.size() > MAX_RECORDS || use == null || type == null || !script.equals(use.getContainingFile())) return;
                    String kind = type.shape.equals("interface") ? "interface" : "class";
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

    private static PsiElement referenceName(FirTypeRef reference, KtClass declaration) {
        if (!(reference.getSource() instanceof KtPsiSourceElement)) return null;
        PsiElement psi = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(psi instanceof KtTypeReference)) return null;
        KtSuperTypeListEntry entry = PsiTreeUtil.getParentOfType(psi, KtSuperTypeListEntry.class);
        if (entry == null || entry.getTypeReference() != psi ||
            PsiTreeUtil.getParentOfType(entry, KtClass.class) != declaration) return null;
        return typeName((KtTypeReference) psi);
    }

    private static PsiElement typeName(KtTypeReference type) {
        return type.getTypeElement() instanceof KtUserType ? ((KtUserType) type.getTypeElement()).getReferenceExpression() : null;
    }

    private static String offsets(TextRange range) {
        return range.getStartOffset() + "\t" + range.getEndOffset();
    }

    private static final class Type {
        final FirRegularClass declaration;
        final FirSession session;
        final KtClass source;
        final TextRange name;
        final String shape;

        Type(FirRegularClass declaration, FirSession session, KtClass source, TextRange name, String shape) {
            this.declaration = declaration;
            this.session = session;
            this.source = source;
            this.name = name;
            this.shape = shape;
        }
    }
}
