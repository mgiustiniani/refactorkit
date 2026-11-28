package org.refactorkit.kotlin.bridge;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.jetbrains.kotlin.KtPsiSourceElement;
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange;
import org.jetbrains.kotlin.com.intellij.psi.PsiElement;
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement;
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.kotlin.fir.FirElement;
import org.jetbrains.kotlin.fir.declarations.FirFile;
import org.jetbrains.kotlin.fir.declarations.FirFunction;
import org.jetbrains.kotlin.fir.declarations.FirValueParameter;
import org.jetbrains.kotlin.fir.pipeline.FirResult;
import org.jetbrains.kotlin.fir.pipeline.ModuleCompilerAnalyzedOutput;
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference;
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol;
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid;
import org.jetbrains.kotlin.lexer.KtTokens;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtDeclaration;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;
import org.jetbrains.kotlin.psi.KtNamedFunction;
import org.jetbrains.kotlin.psi.KtProperty;
import org.jetbrains.kotlin.psi.KtPsiFactory;
import org.jetbrains.kotlin.psi.KtQualifiedExpression;
import org.jetbrains.kotlin.psi.KtValueArgument;
import org.jetbrains.kotlin.psi.KtValueArgumentList;

/** Matches exact PSI call sites to local FIR bindings, including completion trials. */
final class KotlinStandaloneScriptAssist {
    private static final int MAX_COMPLETION_TRIALS = 8;
    private static final int MAX_LABEL_LENGTH = 4096;
    private static final int MAX_PARAMETERS = 64;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z_0-9]{0,127}");

    private KotlinStandaloneScriptAssist() {}

    static String inspect(String contextHash, KtFile file, String kind, int cursor, Function<KtFile, FirResult> analyze) {
        if ("completion".equals(kind)) return complete(contextHash, file, cursor, analyze);
        return signatureHelp(contextHash, file, cursor, analyze);
    }

    private static String complete(String contextHash, KtFile file, int cursor, Function<KtFile, FirResult> analyze) {
        PsiElement at = cursor > 0 ? file.findElementAt(cursor - 1) : null;
        KtNameReferenceExpression reference = PsiTreeUtil.getParentOfType(at, KtNameReferenceExpression.class, false);
        if (reference == null || reference.getTextRange().getEndOffset() != cursor || !identifier(reference.getText())) {
            return "REFUSED\tkotlin.scriptCompletionUnavailable\n";
        }
        PsiElement parent = reference.getParent();
        boolean bare = parent instanceof KtProperty && ((KtProperty) parent).getInitializer() == reference;
        KtCallExpression call = parent instanceof KtCallExpression ? (KtCallExpression) parent : null;
        if (!bare && (call == null || call.getCalleeExpression() != reference || !positionalCall(call))) {
            return "REFUSED\tkotlin.scriptCompletionUnavailable\n";
        }
        Set<String> candidates = new LinkedHashSet<>();
        for (KtDeclaration declaration : file.getScript().getDeclarations()) {
            if (!(declaration instanceof KtNamedFunction)) continue;
            KtNamedFunction function = (KtNamedFunction) declaration;
            String name = function.getName();
            if (identifier(name) && name.startsWith(reference.getText()) &&
                (!bare || function.getValueParameters().isEmpty())) {
                candidates.add(name);
                if (candidates.size() == MAX_COMPLETION_TRIALS) break;
            }
        }
        String text = file.getText();
        int start = reference.getTextOffset();
        int count = bare ? 0 : call.getValueArguments().size();
        StringBuilder response = ready(contextHash);
        KtPsiFactory factory = new KtPsiFactory(file.getProject(), false);
        for (String candidate : candidates) {
            String replacement = bare ? candidate + "()" : candidate;
            KtFile trial = factory.createPhysicalFile(file.getName(), text.substring(0, start) + replacement + text.substring(cursor));
            if (PsiTreeUtil.findChildOfType(trial, PsiErrorElement.class) != null) continue;
            Binding binding = binding(analyze.apply(trial), new TextRange(start, start + candidate.length()), count);
            if (binding != null) {
                response.append("C\t").append(start).append('\t').append(cursor)
                    .append('\t').append(candidate).append('\t').append(encode(binding.label))
                    .append('\t').append(replacement).append('\n');
            }
        }
        return response.toString();
    }

    private static String signatureHelp(String contextHash, KtFile file, int cursor, Function<KtFile, FirResult> analyze) {
        String unavailable = "REFUSED\tkotlin.scriptSignatureHelpUnavailable\n";
        PsiElement at = cursor < file.getTextLength() ? file.findElementAt(cursor) : null;
        for (PsiElement parent = at; parent != null; parent = parent.getParent()) {
            if (!(parent instanceof KtValueArgumentList)) continue;
            KtValueArgumentList arguments = (KtValueArgumentList) parent;
            if (!(arguments.getParent() instanceof KtCallExpression) || arguments.getLeftParenthesis() == null ||
                arguments.getRightParenthesis() == null || cursor < arguments.getLeftParenthesis().getTextRange().getEndOffset() ||
                cursor > arguments.getRightParenthesis().getTextOffset()) continue;
            KtCallExpression call = (KtCallExpression) arguments.getParent();
            if (!positionalCall(call) || !(call.getCalleeExpression() instanceof KtNameReferenceExpression)) return unavailable;
            int active = 0;
            for (PsiElement child = arguments.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child.getNode().getElementType() == KtTokens.COMMA && child.getTextRange().getEndOffset() <= cursor) active++;
            }
            int count = call.getValueArguments().size();
            if (count > 0 && active >= count) return unavailable;
            Binding binding = binding(analyze.apply(file), call.getCalleeExpression().getTextRange(), count);
            if (binding == null) return unavailable;
            StringBuilder response = ready(contextHash).append("P\t").append(count == 0 ? -1 : active)
                .append('\t').append(encode(binding.label));
            for (TextRange range : binding.parameters) {
                response.append('\t').append(range.getStartOffset()).append('\t').append(range.getEndOffset());
            }
            return response.append('\n').toString();
        }
        return unavailable;
    }

    private static boolean positionalCall(KtCallExpression call) {
        if (!call.getLambdaArguments().isEmpty() || !call.getTypeArguments().isEmpty() ||
            call.getValueArgumentList() == null || call.getValueArgumentList().getTrailingComma() != null ||
            call.getParent() instanceof KtQualifiedExpression &&
                ((KtQualifiedExpression) call.getParent()).getSelectorExpression() == call) return false;
        for (KtValueArgument argument : call.getValueArguments()) {
            if (argument.isNamed() || argument.isSpread() || argument.getArgumentExpression() == null) return false;
        }
        return true;
    }

    private static Binding binding(FirResult result, TextRange range, int argumentCount) {
        if (result == null) return null;
        Set<KtNamedFunction> targets = new LinkedHashSet<>();
        List<FirFunction> declarations = new ArrayList<>();
        FirVisitorVoid visitor = new FirVisitorVoid() {
            @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
            @Override public Object visitElement(FirElement element, Object ignored) {
                visitElement(element);
                return null;
            }
            @Override public void visitResolvedNamedReference(FirResolvedNamedReference reference) {
                if (!(reference.getSource() instanceof KtPsiSourceElement) ||
                    !(reference.getResolvedSymbol().getSource() instanceof KtPsiSourceElement) ||
                    !(reference.getResolvedSymbol() instanceof FirFunctionSymbol)) return;
                PsiElement use = ((KtPsiSourceElement) reference.getSource()).getPsi();
                PsiElement target = ((KtPsiSourceElement) reference.getResolvedSymbol().getSource()).getPsi();
                if (!use.getTextRange().equals(range) || !(target instanceof KtNamedFunction)) return;
                KtNamedFunction function = (KtNamedFunction) target;
                if (!(use.getContainingFile() instanceof KtFile) || !use.getContainingFile().equals(target.getContainingFile()) ||
                    !((KtFile) use.getContainingFile()).getScript().getDeclarations().contains(function) ||
                    !use.getText().equals(function.getName())) return;
                if (targets.add(function)) declarations.add(((FirFunctionSymbol<?>) reference.getResolvedSymbol()).getFir());
            }
        };
        for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
            for (FirFile file : output.getFir()) file.accept(visitor);
        }
        if (targets.size() != 1) return null;
        KtNamedFunction target = targets.iterator().next();
        FirFunction declaration = declarations.get(0);
        if (target.getReceiverTypeReference() != null || !target.getTypeParameters().isEmpty() ||
            declaration.getValueParameters().size() != argumentCount || argumentCount > MAX_PARAMETERS ||
            !identifier(target.getName())) return null;

        StringBuilder label = new StringBuilder("fun ").append(target.getName()).append('(');
        List<TextRange> parameters = new ArrayList<>();
        for (FirValueParameter parameter : declaration.getValueParameters()) {
            String name = parameter.getName().asString();
            if (parameter.isVararg() || !identifier(name)) return null;
            if (!parameters.isEmpty()) label.append(", ");
            int start = label.length();
            label.append(name).append(": ").append(parameter.getSymbol().getResolvedReturnType().toString().replace('/', '.'));
            parameters.add(new TextRange(start, label.length()));
        }
        label.append("): ").append(declaration.getSymbol().getResolvedReturnType().toString().replace('/', '.'));
        return label.length() <= MAX_LABEL_LENGTH ? new Binding(label.toString(), parameters) : null;
    }

    private static boolean identifier(String text) {
        return text != null && IDENTIFIER.matcher(text).matches();
    }

    private static String encode(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static StringBuilder ready(String contextHash) {
        return new StringBuilder("READY\t").append(contextHash).append('\n');
    }

    private static final class Binding {
        final String label;
        final List<TextRange> parameters;

        Binding(String label, List<TextRange> parameters) {
            this.label = label;
            this.parameters = parameters;
        }
    }
}
