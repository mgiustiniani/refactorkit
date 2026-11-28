package org.refactorkit.kotlin.bridge;

import java.util.LinkedHashMap;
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
import org.jetbrains.kotlin.fir.pipeline.ModuleCompilerAnalyzedOutput;
import org.jetbrains.kotlin.fir.resolve.LookupTagUtilsKt;
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol;
import org.jetbrains.kotlin.fir.types.AbbreviatedTypeAttributeKt;
import org.jetbrains.kotlin.fir.types.ConeClassLikeType;
import org.jetbrains.kotlin.fir.types.ConeKotlinType;
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef;
import org.jetbrains.kotlin.fir.types.FirTypeRef;
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtSuperTypeListEntry;
import org.jetbrains.kotlin.psi.KtTypeReference;
import org.jetbrains.kotlin.psi.KtUserType;

/** Projects strict same-script inheritance from the already-evaluated FIR frontend. */
final class KotlinStandaloneScriptTypeEvidence {
    private static final int MAX_RECORDS = 2_000;

    private KotlinStandaloneScriptTypeEvidence() {}

    static String collect(FirResult result, KtFile script) {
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
        if (types.size() > MAX_RECORDS) return null;
        StringBuilder rows = new StringBuilder();
        int count = types.size();
        for (Type child : types.values()) {
            rows.append("Y\t").append(offsets(child.name)).append('\t').append(child.shape).append('\n');
            for (FirTypeRef reference : child.declaration.getSuperTypeRefs()) {
                if (!(reference instanceof FirResolvedTypeRef)) throw new IllegalStateException("Unresolved script supertype");
                ConeKotlinType cone = ((FirResolvedTypeRef) reference).getType();
                if (!(cone instanceof ConeClassLikeType) || AbbreviatedTypeAttributeKt.isTypealiasExpansion(cone)) continue;
                FirClassLikeSymbol<?> symbol = LookupTagUtilsKt.toSymbol(((ConeClassLikeType) cone).getLookupTag(), child.session);
                Type parent = types.get(symbol);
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

    private static PsiElement referenceName(FirTypeRef reference, KtClass declaration) {
        if (!(reference.getSource() instanceof KtPsiSourceElement)) return null;
        PsiElement psi = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(psi instanceof KtTypeReference)) return null;
        KtSuperTypeListEntry entry = PsiTreeUtil.getParentOfType(psi, KtSuperTypeListEntry.class);
        if (entry == null || entry.getTypeReference() != psi ||
            PsiTreeUtil.getParentOfType(entry, KtClass.class) != declaration) return null;
        KtTypeReference type = (KtTypeReference) psi;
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
