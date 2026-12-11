package org.refactorkit.kotlin.bridge;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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
import org.jetbrains.kotlin.fir.declarations.FirProperty;
import org.jetbrains.kotlin.fir.declarations.FirSimpleFunction;
import org.jetbrains.kotlin.fir.declarations.FirValueParameter;
import org.jetbrains.kotlin.fir.expressions.FirExpression;
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall;
import org.jetbrains.kotlin.fir.expressions.FirFunctionCallOrigin;
import org.jetbrains.kotlin.fir.expressions.FirVarargArgumentsExpression;
import org.jetbrains.kotlin.fir.expressions.impl.FirResolvedArgumentList;
import org.jetbrains.kotlin.fir.pipeline.FirResult;
import org.jetbrains.kotlin.fir.pipeline.ModuleCompilerAnalyzedOutput;
import org.jetbrains.kotlin.fir.scopes.FirContainingNamesAwareScope;
import org.jetbrains.kotlin.fir.scopes.FirScope;
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference;
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirNamedFunctionSymbol;
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol;
import org.jetbrains.kotlin.fir.types.ArrayUtilsKt;
import org.jetbrains.kotlin.fir.types.ConeKotlinType;
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid;
import org.jetbrains.kotlin.lexer.KtTokens;
import org.jetbrains.kotlin.psi.KtBinaryExpression;
import org.jetbrains.kotlin.psi.KtCallExpression;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtClassOrObject;
import org.jetbrains.kotlin.psi.KtConstructor;
import org.jetbrains.kotlin.psi.KtDeclaration;
import org.jetbrains.kotlin.psi.KtExpression;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtFunction;
import org.jetbrains.kotlin.psi.KtLambdaArgument;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;
import org.jetbrains.kotlin.psi.KtNamedDeclaration;
import org.jetbrains.kotlin.psi.KtNamedFunction;
import org.jetbrains.kotlin.psi.KtParameter;
import org.jetbrains.kotlin.psi.KtProperty;
import org.jetbrains.kotlin.psi.KtPsiFactory;
import org.jetbrains.kotlin.psi.KtQualifiedExpression;
import org.jetbrains.kotlin.psi.KtReturnExpression;
import org.jetbrains.kotlin.psi.KtValueArgument;
import org.jetbrains.kotlin.psi.KtValueArgumentList;
import org.jetbrains.kotlin.psi.KtValueArgumentName;

/** Matches exact PSI call sites to local FIR bindings, including completion trials. */
final class KotlinStandaloneScriptAssist {
    private static final int MAX_COMPLETION_TRIALS = 8;
    private static final int MAX_SIGNATURE_TRIALS = 8;
    private static final int MAX_LABEL_LENGTH = 4096;
    private static final int MAX_PARAMETERS = 64;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z_0-9]{0,127}");

    private KotlinStandaloneScriptAssist() {}

    static String inspect(String contextHash, KtFile file, String kind, int cursor,
                          Function<KtFile, FirResult> analyze) {
        if ("completion".equals(kind)) {
            PsiElement previous = cursor > 0 ? file.findElementAt(cursor - 1) : null;
            if (previous != null && previous.getTextRange().getEndOffset() == cursor &&
                (previous.getNode().getElementType() == KtTokens.DOT ||
                    previous.getNode().getElementType() == KtTokens.SAFE_ACCESS)) {
                String marker = "__refactorkit_completion_selector__";
                String text = file.getText();
                KtFile trial = new KtPsiFactory(file.getProject(), false).createPhysicalFile(file.getName(),
                    text.substring(0, cursor) + marker + text.substring(cursor));
                TextRange markerRange = new TextRange(cursor, cursor + marker.length());
                Set<String> names = receiverNames(trial, markerRange, analyze);
                if (names == null) return "REFUSED\tkotlin.scriptCompletionUnavailable\n";
                return complete(contextHash, trial, markerRange.getEndOffset(), analyze, names);
            }
            KtCallExpression emptyCall = emptyArgumentCall(file, cursor);
            if (emptyCall != null) {
                StringBuilder response = ready(contextHash);
                completeArgumentSlot(file, emptyCall, "", cursor, cursor, cursor, false, true, analyze,
                    response, new LinkedHashSet<>());
                return response.toString();
            }
            return complete(contextHash, file, cursor, analyze, null);
        }
        return signatureHelp(contextHash, file, cursor, analyze, "signatureHelpOverloads".equals(kind));
    }

    static void parameterHints(StringBuilder response, FirResult result, TextRange window) {
        Map<Integer, Set<String>> hints = new TreeMap<>();
        KotlinCompilerUsageExtractor.InferredTypeHints inferredTypes = new KotlinCompilerUsageExtractor.InferredTypeHints(null, window);
        FirVisitorVoid visitor = new FirVisitorVoid() {
            @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
            @Override public Object visitElement(FirElement element, Object ignored) {
                visitElement(element);
                return null;
            }
            @Override public void visitProperty(FirProperty property) {
                inferredTypes.collect(property);
                visitElement(property);
            }
            @Override public void visitSimpleFunction(FirSimpleFunction function) {
                inferredTypes.collect(function);
                visitElement(function);
            }
            @Override public void visitValueParameter(FirValueParameter parameter) {
                inferredTypes.collect(parameter);
                visitElement(parameter);
            }
            @Override public void visitFunctionCall(FirFunctionCall candidate) {
                if (candidate.getOrigin() == FirFunctionCallOrigin.Regular &&
                    candidate.getCalleeReference() instanceof FirResolvedNamedReference) {
                    FirResolvedNamedReference reference = (FirResolvedNamedReference) candidate.getCalleeReference();
                    KtCallExpression call = callPsi(reference);
                    if (call != null && window.intersectsStrict(call.getTextRange()) && localCallableName(reference, call) != null) {
                        KtValueArgumentList list = call.getValueArgumentList();
                        if (list != null && list.getRightParenthesis() != null && call.getValueArguments().size() <= MAX_PARAMETERS) {
                            Map<KtValueArgument, FirValueParameter> bound = mappedArguments(candidate, call.getValueArguments());
                            if (bound != null) {
                                for (KtValueArgument argument : list.getArguments()) {
                                    FirValueParameter parameter = bound.get(argument);
                                    KtExpression expression = argument.getArgumentExpression();
                                    if (parameter == null || expression == null || parameter.isVararg() ||
                                        argument.isNamed() || argument.getSpreadElement() != null) continue;
                                    int offset = expression.getTextRange().getStartOffset();
                                    String name = parameter.getName().asString();
                                    if (offset >= window.getStartOffset() && offset < window.getEndOffset() &&
                                        identifier(name) && !KotlinCompilerUsageExtractor.namesArgument(expression, name)) {
                                        hints.computeIfAbsent(offset, key -> new LinkedHashSet<>()).add(name);
                                    }
                                }
                            }
                        }
                    }
                }
                visitElement(candidate);
            }
        };
        for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
            for (FirFile file : output.getFir()) file.accept(visitor);
        }
        hints.entrySet().stream().filter(entry -> entry.getValue().size() == 1).limit(200).forEach(entry ->
            response.append("P\t").append(entry.getKey()).append('\t')
                .append(entry.getValue().iterator().next()).append('\n'));
        for (KotlinCompilerUsageExtractor.InferredTypeHint hint : inferredTypes.items()) {
            response.append("T\t").append(hint.start).append('\t').append(hint.end).append('\t')
                .append(hint.name).append('\t').append(hint.type).append('\n');
        }
    }

    private static Set<String> receiverNames(KtFile file, TextRange marker, Function<KtFile, FirResult> analyze) {
        PsiElement leaf = file.findElementAt(marker.getStartOffset());
        KtNameReferenceExpression selector = PsiTreeUtil.getParentOfType(leaf, KtNameReferenceExpression.class, false);
        if (selector == null || !selector.getTextRange().equals(marker)) return null;
        PsiElement expression = selector.getParent() instanceof KtCallExpression ? selector.getParent() : selector;
        if (!isQualifiedSelector(expression)) return null;
        PsiElement qualified = expression.getParent();
        PsiElement context = qualified.getParent();
        boolean inferredInitializer = context instanceof KtProperty && ((KtProperty) context).getInitializer() == qualified &&
            ((KtProperty) context).getTypeReference() == null;
        String value = inferredInitializer ? "kotlin.Unit" : "throw null!!";
        int start = marker.getStartOffset();
        String text = file.getText();
        KtFile probe = new KtPsiFactory(file.getProject(), false).createPhysicalFile(file.getName(),
            text.substring(0, start) + "let { " + value + " }" + text.substring(expression.getTextRange().getEndOffset()));
        if (PsiTreeUtil.findChildOfType(probe, PsiErrorElement.class) != null) return null;
        FirResult result = analyze.apply(probe);
        if (result == null) return null;
        TextRange letRange = new TextRange(start, start + "let".length());
        List<Set<String>> matches = new ArrayList<>();
        for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
            FirVisitorVoid visitor = new FirVisitorVoid() {
                @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
                @Override public Object visitElement(FirElement element, Object ignored) {
                    visitElement(element);
                    return null;
                }
                @Override public void visitFunctionCall(FirFunctionCall call) {
                    capture(call);
                    visitElement(call);
                }
                private void capture(FirFunctionCall call) {
                    if (!(call.getCalleeReference() instanceof FirResolvedNamedReference) ||
                        !(call.getCalleeReference().getSource() instanceof KtPsiSourceElement) ||
                        call.getExplicitReceiver() == null) return;
                    FirResolvedNamedReference reference = (FirResolvedNamedReference) call.getCalleeReference();
                    if (!(reference.getResolvedSymbol() instanceof FirNamedFunctionSymbol) ||
                        !"kotlin.let".equals(((FirNamedFunctionSymbol) reference.getResolvedSymbol()).getCallableId()
                            .asSingleFqName().asString())) return;
                    PsiElement name = ((KtPsiSourceElement) reference.getSource()).getPsi();
                    if (!name.getTextRange().equals(letRange)) return;
                    FirScope scope = KotlinCompilerUsageExtractor.kotlinReceiverScope(
                        call.getExplicitReceiver(), output.getSession(), output.getScopeSession());
                    if (!(scope instanceof FirContainingNamesAwareScope)) return;
                    Set<String> names = new LinkedHashSet<>();
                    ((FirContainingNamesAwareScope) scope).getCallableNames().forEach(member -> names.add(member.asString()));
                    matches.add(names);
                }
            };
            for (FirFile firFile : output.getFir()) firFile.accept(visitor);
        }
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private static String complete(String contextHash, KtFile file, int cursor, Function<KtFile, FirResult> analyze,
                                   Set<String> receiverNames) {
        PsiElement at = cursor > 0 ? file.findElementAt(cursor - 1) : null;
        KtNameReferenceExpression reference = PsiTreeUtil.getParentOfType(at, KtNameReferenceExpression.class, false);
        if (reference == null || reference.getTextRange().getEndOffset() != cursor || !identifier(reference.getText())) {
            return "REFUSED\tkotlin.scriptCompletionUnavailable\n";
        }
        StringBuilder response = ready(contextHash);
        Set<String> offered = new LinkedHashSet<>();
        if (receiverNames == null) {
            boolean label = completeArgumentName(file, reference, analyze, response, offered);
            if (label || !offered.isEmpty() && PsiTreeUtil.findChildOfType(file, PsiErrorElement.class) != null) {
                return response.toString();
            }
        }
        PsiElement parent = reference.getParent();
        KtCallExpression call = parent instanceof KtCallExpression ? (KtCallExpression) parent : null;
        PsiElement bareExpression = isQualifiedSelector(reference) ? parent : reference;
        boolean bare = bareExpression.getParent() instanceof KtProperty &&
            ((KtProperty) bareExpression.getParent()).getInitializer() == bareExpression;
        boolean callPrefix = call != null && call.getCalleeExpression() == reference;
        boolean propertyPrefix = !callPrefix && (bare || isValueExpression(bareExpression));
        if (!propertyPrefix && (!callPrefix || call.getValueArguments().size() > MAX_PARAMETERS)) {
            return "REFUSED\tkotlin.scriptCompletionUnavailable\n";
        }
        String text = file.getText();
        KtPsiFactory factory = new KtPsiFactory(file.getProject(), false);
        if (PsiTreeUtil.findChildOfType(file, PsiErrorElement.class) != null) {
            text = recoverCompletionCall(file, call, factory);
            if (text == null) return "REFUSED\tkotlin.scriptCompletionUnavailable\n";
        }
        boolean qualified = isQualifiedSelector(callPrefix ? call : reference);
        Set<String> candidates = new LinkedHashSet<>();
        Set<String> properties = new LinkedHashSet<>();
        Set<String> callables = new LinkedHashSet<>();
        if (receiverNames != null && !qualified) return "REFUSED\tkotlin.scriptCompletionUnavailable\n";
        String prefix = receiverNames == null ? reference.getText() : "";
        for (KtDeclaration declaration : PsiTreeUtil.collectElementsOfType(file, KtDeclaration.class)) {
            if (propertyPrefix && isScriptCompletionProperty(declaration, file, qualified)) {
                String name = ((KtNamedDeclaration) declaration).getName();
                if (addCandidate(candidates, prefix, name, receiverNames)) properties.add(name);
            }
            if (!bare && !callPrefix) {
                if (candidates.size() == MAX_COMPLETION_TRIALS) break;
                continue;
            }
            if (declaration instanceof KtNamedFunction) {
                KtNamedFunction function = (KtNamedFunction) declaration;
                if (isScriptCompletionTarget(function, file, qualified) && (!bare || function.getValueParameters().isEmpty())) {
                    if (addCandidate(candidates, prefix, function.getName(), receiverNames)) callables.add(function.getName());
                }
            } else if (declaration instanceof KtClass) {
                KtClass type = (KtClass) declaration;
                if (!type.isInterface() && KotlinStandaloneScriptTypeEvidence.isScriptType(type, file) &&
                    (!bare || type.getPrimaryConstructorParameters().isEmpty() ||
                        type.getSecondaryConstructors().stream().anyMatch(constructor -> constructor.getValueParameters().isEmpty()))) {
                    if (addCandidate(candidates, prefix, type.getName(), receiverNames)) callables.add(type.getName());
                }
            }
            if (candidates.size() == MAX_COMPLETION_TRIALS) break;
        }
        int start = reference.getTextOffset();
        int editEnd = receiverNames == null ? cursor : start;
        for (String candidate : candidates) {
            if (offered.size() == MAX_COMPLETION_TRIALS) break;
            if (offered.contains(candidate)) continue;
            if (properties.contains(candidate)) {
                KtFile trial = factory.createPhysicalFile(file.getName(), text.substring(0, start) + candidate + text.substring(cursor));
                String detail = propertyCompletion(trial, new TextRange(start, start + candidate.length()), analyze, qualified);
                if (detail != null) {
                    appendCompletion(response, start, editEnd, candidate, detail, candidate, "property");
                    offered.add(candidate);
                    continue;
                }
            }
            if (!callables.contains(candidate)) continue;
            String replacement = bare ? candidate + "()" : candidate;
            KtFile trial = factory.createPhysicalFile(file.getName(), text.substring(0, start) + replacement + text.substring(cursor));
            if (PsiTreeUtil.findChildOfType(trial, PsiErrorElement.class) != null) continue;
            KtCallExpression trialCall = callAt(trial, start, candidate.length());
            if (trialCall == null) continue;
            List<CallBinding> matches = callBindings(analyze.apply(trial), trialCall, null, true);
            if (matches.size() == 1) {
                CallBinding match = matches.get(0);
                Binding binding = match.signature;
                if (bare && !binding.parameters.isEmpty()) continue;
                appendCompletion(response, start, editEnd, candidate, binding.label, replacement,
                    match.constructor ? "constructor" : "function");
                offered.add(candidate);
            }
        }
        return response.toString();
    }

    private static KtCallExpression emptyArgumentCall(KtFile file, int cursor) {
        String text = file.getText();
        int before = cursor - 1;
        while (before >= 0 && Character.isWhitespace(text.charAt(before))) before--;
        if (before < 0) return null;
        PsiElement delimiter = file.findElementAt(before);
        if (delimiter == null || !(delimiter.getParent() instanceof KtValueArgumentList) ||
            !(delimiter.getParent().getParent() instanceof KtCallExpression) ||
            delimiter.getNode().getElementType() != KtTokens.LPAR &&
                delimiter.getNode().getElementType() != KtTokens.COMMA) return null;

        int after = cursor;
        while (after < text.length() && Character.isWhitespace(text.charAt(after))) after++;
        if (after < text.length() && ",)};".indexOf(text.charAt(after)) < 0 && !text.startsWith("//", after)) return null;
        return (KtCallExpression) delimiter.getParent().getParent();
    }

    private static boolean completeArgumentName(KtFile file, KtNameReferenceExpression reference,
                                                Function<KtFile, FirResult> analyze, StringBuilder response, Set<String> offered) {
        PsiElement parent = reference.getParent();
        boolean label = parent instanceof KtValueArgumentName &&
            ((KtValueArgumentName) parent).getReferenceExpression() == reference;
        PsiElement container = label ? parent.getParent() : parent;
        if (!(container instanceof KtValueArgument)) return false;
        KtValueArgument argument = (KtValueArgument) container;
        if ((!label && (argument.isNamed() || argument.isSpread() || argument.getArgumentExpression() != reference)) ||
            !(argument.getParent() instanceof KtValueArgumentList)) return false;
        KtValueArgumentList list = (KtValueArgumentList) argument.getParent();
        if (!(list.getParent() instanceof KtCallExpression) || list.getArguments().size() > MAX_PARAMETERS) return false;
        KtCallExpression call = (KtCallExpression) list.getParent();
        int end = reference.getTextRange().getEndOffset();
        completeArgumentSlot(file, call, reference.getText(), reference.getTextOffset(), end,
            label ? argument.getTextRange().getEndOffset() : end, label, !label || argument.getArgumentExpression() == null,
            analyze, response, offered);
        return label;
    }

    private static void completeArgumentSlot(KtFile file, KtCallExpression call, String prefix, int start, int end,
                                             int bareValue, boolean label, boolean missingValue,
                                             Function<KtFile, FirResult> analyze, StringBuilder response, Set<String> offered) {
        if (call.getValueArgumentList().getArguments().size() > MAX_PARAMETERS) return;
        List<KtFunction> declarations = candidateDeclarations(file, call);
        Set<String> candidates = new LinkedHashSet<>();
        for (KtFunction declaration : declarations) {
            for (KtParameter parameter : declaration.getValueParameters()) {
                String name = parameter.getName();
                if (identifier(name) && name.startsWith(prefix)) candidates.add(name);
                if (candidates.size() > MAX_COMPLETION_TRIALS) return;
            }
        }
        String text = file.getText();
        String hole = "(throw null!!)";
        KtPsiFactory factory = new KtPsiFactory(file.getProject(), false);
        for (String candidate : candidates) {
            String separator = label ? "" : " = ";
            String insertion = candidate + separator;
            String intermediate = text.substring(0, start) + insertion + text.substring(end, bareValue);
            int valueOffset = intermediate.length();
            KtFile trial = factory.createPhysicalFile(file.getName(), intermediate + (missingValue ? hole : "") + text.substring(bareValue));
            if (PsiTreeUtil.findChildOfType(trial, PsiErrorElement.class) != null) {
                PsiElement callee = call.getCalleeExpression();
                if (callee == null) continue;
                KtCallExpression open = callAt(trial, callee.getTextOffset(), callee.getTextLength());
                String repaired = recoverCompletionCall(trial, open, factory);
                if (repaired == null) continue;
                trial = factory.createPhysicalFile(file.getName(), repaired);
            }
            PsiElement trialLeaf = trial.findElementAt(start);
            KtValueArgumentName trialName = PsiTreeUtil.getParentOfType(trialLeaf, KtValueArgumentName.class, false);
            if (trialName == null || !trialName.getTextRange().equals(new TextRange(start, start + candidate.length())) ||
                !(trialName.getParent() instanceof KtValueArgument)) continue;
            KtValueArgument trialArgument = (KtValueArgument) trialName.getParent();
            if (!(trialArgument.getParent() instanceof KtValueArgumentList) ||
                !(trialArgument.getParent().getParent() instanceof KtCallExpression)) continue;
            KtCallExpression trialCall = (KtCallExpression) trialArgument.getParent().getParent();
            if (trialCall.getTextOffset() != call.getTextOffset()) continue;
            ArgumentSelection selection = new ArgumentSelection(trialCall, trialArgument);
            List<CallBinding> matches;
            if (missingValue) {
                PsiElement value = trialArgument.getArgumentExpression();
                if (value == null || !value.getTextRange().equals(new TextRange(valueOffset, valueOffset + hole.length()))) continue;
                matches = missingArgumentSignatures(trial, selection, valueOffset, hole.length(), analyze);
            } else {
                CallBinding match = signatureBinding(trial, selection, analyze, false);
                matches = match == null ? Collections.emptyList() : Collections.singletonList(match);
            }
            Set<String> details = new LinkedHashSet<>();
            for (CallBinding match : matches) {
                TextRange span = match.signature.parameters.get(match.ordinal);
                String detail = match.signature.label.substring(span.getStartOffset(), span.getEndOffset());
                if (detail.startsWith(candidate + ": ") || detail.startsWith("vararg " + candidate + ": ")) details.add(detail);
            }
            String detail = String.join(" | ", details);
            if (!detail.isEmpty() && detail.length() <= MAX_LABEL_LENGTH) {
                appendCompletion(response, start, end, candidate, detail, insertion, "parameter");
                offered.add(candidate);
            }
        }
    }

    private static boolean addCandidate(Set<String> candidates, String prefix, String name, Set<String> receiverNames) {
        if (!identifier(name) || !name.startsWith(prefix) || receiverNames != null && !receiverNames.contains(name)) return false;
        candidates.add(name);
        return true;
    }

    private static void appendCompletion(StringBuilder response, int start, int cursor, String candidate,
                                         String detail, String replacement, String kind) {
        response.append("C\t").append(start).append('\t').append(cursor)
            .append('\t').append(candidate).append('\t').append(encode(detail))
            .append('\t').append(replacement).append('\t').append(kind).append('\n');
    }

    private static boolean isValueExpression(PsiElement expression) {
        PsiElement parent = expression.getParent();
        return parent instanceof KtValueArgument && ((KtValueArgument) parent).getArgumentExpression() == expression ||
            parent instanceof KtReturnExpression && ((KtReturnExpression) parent).getReturnedExpression() == expression ||
            parent instanceof KtBinaryExpression &&
                (((KtBinaryExpression) parent).getLeft() == expression || ((KtBinaryExpression) parent).getRight() == expression);
    }

    private static boolean isScriptCompletionProperty(PsiElement target, KtFile file, boolean qualified) {
        if (KotlinStandaloneScriptBridgeMain.scriptPropertyName(target) == null) return false;
        return qualified != file.getScript().getDeclarations().contains(target);
    }

    private static String propertyCompletion(KtFile file, TextRange range, Function<KtFile, FirResult> analyze, boolean qualified) {
        if (PsiTreeUtil.findChildOfType(file, PsiErrorElement.class) != null) return null;
        FirResult result = analyze.apply(file);
        if (result == null) return null;
        Map<PsiElement, String> matches = new LinkedHashMap<>();
        FirVisitorVoid visitor = new FirVisitorVoid() {
            @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
            @Override public Object visitElement(FirElement element, Object ignored) {
                visitElement(element);
                return null;
            }
            @Override public void visitResolvedNamedReference(FirResolvedNamedReference reference) {
                if (!(reference.getResolvedSymbol() instanceof FirPropertySymbol) ||
                    !(reference.getSource() instanceof KtPsiSourceElement) ||
                    !(reference.getResolvedSymbol().getSource() instanceof KtPsiSourceElement)) return;
                PsiElement use = ((KtPsiSourceElement) reference.getSource()).getPsi();
                PsiElement target = ((KtPsiSourceElement) reference.getResolvedSymbol().getSource()).getPsi();
                if (!(use instanceof KtNameReferenceExpression) || !use.getTextRange().equals(range) ||
                    !file.equals(target.getContainingFile()) || !isScriptCompletionProperty(target, file, qualified)) return;
                PsiElement name = KotlinStandaloneScriptBridgeMain.scriptPropertyName(target);
                if (!use.getText().equals(name.getText())) return;
                String detail = KotlinStandaloneScriptBridgeMain.signature(reference, (KtNamedDeclaration) target, name.getText());
                if (detail != null && detail.length() <= MAX_LABEL_LENGTH) matches.put(target, detail);
            }
        };
        for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
            for (FirFile firFile : output.getFir()) firFile.accept(visitor);
        }
        return matches.size() == 1 ? matches.values().iterator().next() : null;
    }

    private static KtCallExpression callAt(KtFile file, int start, int calleeLength) {
        PsiElement leaf = file.findElementAt(start);
        KtNameReferenceExpression callee = PsiTreeUtil.getParentOfType(leaf, KtNameReferenceExpression.class, false);
        if (callee == null || !callee.getTextRange().equals(new TextRange(start, start + calleeLength)) ||
            !(callee.getParent() instanceof KtCallExpression)) return null;
        KtCallExpression call = (KtCallExpression) callee.getParent();
        return call.getCalleeExpression() == callee ? call : null;
    }

    private static String recoverCompletionCall(KtFile file, KtCallExpression call, KtPsiFactory factory) {
        if (call == null) return null;
        KtValueArgumentList arguments = call.getValueArgumentList();
        if (arguments == null || arguments.getLeftParenthesis() == null ||
            PsiTreeUtil.findChildOfType(arguments, PsiErrorElement.class) == null) return null;

        // Prefer the end of the parsed argument list. Recovery can also absorb a following statement.
        int opening = arguments.getLeftParenthesis().getTextRange().getEndOffset();
        int closing = opening;
        Set<Integer> boundaries = new LinkedHashSet<>();
        List<KtValueArgument> entered = new ArrayList<>();
        for (PsiElement child = arguments.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof KtValueArgument && child.getTextLength() > 0) {
                entered.add((KtValueArgument) child);
                closing = child.getTextRange().getEndOffset();
            } else if (child.getNode().getElementType() == KtTokens.COMMA) {
                closing = child.getTextRange().getEndOffset();
            } else if (child instanceof PsiErrorElement && child.getTextLength() == 0) {
                boundaries.add(child.getTextOffset());
            }
        }
        if (arguments.getRightParenthesis() == null) {
            String recovered = closeCompletionCall(file, call, factory, closing, entered);
            if (recovered != null) return recovered;
        }
        String text = file.getText();
        for (int lineEnd = text.indexOf('\n', opening); lineEnd >= 0 && lineEnd < arguments.getTextRange().getEndOffset();
             lineEnd = text.indexOf('\n', lineEnd + 1)) {
            boundaries.add(lineEnd);
            if (boundaries.size() > MAX_COMPLETION_TRIALS) return null;
        }
        for (int boundary : boundaries) {
            if (boundary == closing && arguments.getRightParenthesis() == null) continue;
            String recovered = closeCompletionCall(file, call, factory, boundary, entered);
            if (recovered != null) return recovered;
        }
        return null;
    }

    private static String closeCompletionCall(KtFile file, KtCallExpression call, KtPsiFactory factory,
                                               int closing, List<KtValueArgument> entered) {
        String text = file.getText();
        String repaired = text.substring(0, closing) + ")" + text.substring(closing);
        KtFile trial = factory.createPhysicalFile(file.getName(), repaired);
        if (PsiTreeUtil.findChildOfType(trial, PsiErrorElement.class) != null) return null;
        PsiElement callee = call.getCalleeExpression();
        KtCallExpression recovered = callAt(trial, callee.getTextOffset(), callee.getTextLength());
        if (recovered == null || recovered.getValueArgumentList() == null) return null;
        KtValueArgumentList recoveredList = recovered.getValueArgumentList();
        if (recoveredList.getRightParenthesis() == null || recoveredList.getRightParenthesis().getTextOffset() != closing) return null;

        List<KtValueArgument> recoveredArguments = recoveredList.getArguments();
        int index = 0;
        for (KtValueArgument argument : entered) {
            TextRange original = argument.getTextRange();
            if (original.getStartOffset() >= closing) break;
            if (index >= recoveredArguments.size()) return null;
            TextRange current = recoveredArguments.get(index++).getTextRange();
            if (current.getStartOffset() != original.getStartOffset() ||
                original.getEndOffset() <= closing && !current.equals(original)) return null;
        }
        return index == recoveredArguments.size() ? repaired : null;
    }

    private static String signatureHelp(String contextHash, KtFile file, int cursor, Function<KtFile, FirResult> analyze,
                                        boolean includeOverloads) {
        List<CallBinding> matches;
        if (PsiTreeUtil.findChildOfType(file, PsiErrorElement.class) == null) {
            ArgumentSelection selection = selectArgument(file, cursor);
            matches = selection != null && isEmptyArgumentPosition(selection.call, cursor)
                ? incompleteSignatures(file, cursor, analyze)
                : Collections.emptyList();
            if (matches.isEmpty() || !includeOverloads && matches.size() > 1) {
                CallBinding match = signatureBinding(file, selection, analyze, false);
                matches = match == null ? Collections.emptyList() : Collections.singletonList(match);
            }
        } else {
            matches = incompleteSignatures(file, cursor, analyze);
        }
        if (matches.isEmpty() || !includeOverloads && matches.size() != 1) {
            return "REFUSED\tkotlin.scriptSignatureHelpUnavailable\n";
        }
        StringBuilder response = ready(contextHash);
        for (CallBinding match : matches) {
            response.append("P\t").append(match.ordinal).append('\t').append(encode(match.signature.label));
            for (TextRange range : match.signature.parameters) {
                response.append('\t').append(range.getStartOffset()).append('\t').append(range.getEndOffset());
            }
            response.append('\n');
        }
        return response.toString();
    }

    private static boolean isEmptyArgumentPosition(KtCallExpression call, int cursor) {
        KtValueArgumentList list = call.getValueArgumentList();
        if (list == null || list.getRightParenthesis() == null || !call.getLambdaArguments().isEmpty() ||
            cursor > list.getRightParenthesis().getTextOffset()) return false;
        PsiElement opening = list.getArguments().isEmpty() ? list.getLeftParenthesis() : list.getTrailingComma();
        return opening != null && cursor >= opening.getTextRange().getEndOffset();
    }

    private static CallBinding signatureBinding(KtFile file, ArgumentSelection selection,
                                                Function<KtFile, FirResult> analyze, boolean completion) {
        if (selection == null || !(selection.call.getCalleeExpression() instanceof KtNameReferenceExpression)) return null;
        List<KtValueArgument> arguments = selection.call.getValueArguments();
        if (arguments.size() > MAX_PARAMETERS || arguments.stream().anyMatch(argument -> argument.getArgumentExpression() == null)) {
            return null;
        }
        List<CallBinding> resolved = callBindings(analyze.apply(file), selection.call, selection.argument, completion);
        return resolved.size() == 1 ? resolved.get(0) : null;
    }

    private static List<CallBinding> incompleteSignatures(KtFile file, int cursor, Function<KtFile, FirResult> analyze) {
        String text = file.getText();
        int lineEnd = text.indexOf('\n', cursor);
        String restOfLine = text.substring(cursor, lineEnd < 0 ? text.length() : lineEnd).trim();
        boolean mayClose = restOfLine.isEmpty() || restOfLine.startsWith("//") ||
            restOfLine.startsWith("}") || restOfLine.startsWith(";");
        // A throw expression contributes no type information about the argument being written.
        String hole = "(throw null!!)";
        String[] insertions = mayClose ? new String[] {")", hole + ")", hole} : new String[] {hole};
        KtPsiFactory factory = new KtPsiFactory(file.getProject(), false);
        for (String insertion : insertions) {
            KtFile trial = factory.createPhysicalFile(file.getName(),
                text.substring(0, cursor) + insertion + text.substring(cursor));
            if (PsiTreeUtil.findChildOfType(trial, PsiErrorElement.class) != null) continue;
            ArgumentSelection selection = selectArgument(trial, cursor);
            if (selection == null || selection.argument == null) continue;
            KtValueArgumentList list = selection.call.getValueArgumentList();
            if (list == null || !sameIncompleteList(file, list, cursor, insertion)) continue;
            boolean missingArgument = !")".equals(insertion);
            if (missingArgument) {
                PsiElement value = selection.argument.getArgumentExpression();
                if (value == null || !value.getTextRange().equals(new TextRange(cursor, cursor + hole.length()))) continue;
                return missingArgumentSignatures(trial, selection, cursor, hole.length(), analyze);
            } else if (list.getTrailingComma() != null) {
                continue;
            }
            CallBinding match = signatureBinding(trial, selection, analyze, false);
            if (match != null) return Collections.singletonList(match);
        }
        return Collections.emptyList();
    }

    private static boolean sameIncompleteList(KtFile file, KtValueArgumentList trial, int cursor, String insertion) {
        int opening = trial.getLeftParenthesis().getTextOffset();
        int closing = trial.getRightParenthesis().getTextOffset();
        for (KtValueArgumentList original : PsiTreeUtil.collectElementsOfType(file, KtValueArgumentList.class)) {
            if (original.getTextOffset() != opening) continue;
            PsiElement right = original.getRightParenthesis();
            return right == null ? closing == cursor + insertion.length() - 1
                : closing == right.getTextOffset() + insertion.length();
        }
        return false;
    }

    private static List<KtFunction> candidateDeclarations(KtFile file, KtCallExpression call) {
        if (!(call.getCalleeExpression() instanceof KtNameReferenceExpression)) return Collections.emptyList();
        String name = ((KtNameReferenceExpression) call.getCalleeExpression()).getReferencedName();
        boolean qualified = isQualifiedSelector(call);
        boolean allowMembers = qualified || PsiTreeUtil.getParentOfType(call, KtClassOrObject.class) != null;
        List<KtFunction> declarations = new ArrayList<>();
        for (KtNamedFunction function : PsiTreeUtil.collectElementsOfType(file, KtNamedFunction.class)) {
            boolean topLevel = file.getScript().getDeclarations().contains(function);
            if (name.equals(function.getName()) && (topLevel ? !qualified : allowMembers) &&
                KotlinStandaloneScriptBridgeMain.isScriptCallable(function)) declarations.add(function);
        }
        for (KtClass type : PsiTreeUtil.collectElementsOfType(file, KtClass.class)) {
            if (!name.equals(type.getName()) || !KotlinStandaloneScriptTypeEvidence.isScriptType(type, file)) continue;
            if (type.getPrimaryConstructor() != null) declarations.add(type.getPrimaryConstructor());
            declarations.addAll(type.getSecondaryConstructors());
        }
        return declarations;
    }

    private static List<CallBinding> missingArgumentSignatures(KtFile trial, ArgumentSelection selection,
                                                                int cursor, int holeLength, Function<KtFile, FirResult> analyze) {
        KtCallExpression call = selection.call;
        List<KtFunction> declarations = candidateDeclarations(trial, call);
        if (declarations.isEmpty() || declarations.size() > MAX_SIGNATURE_TRIALS) return Collections.emptyList();
        KtValueArgument argument = selection.argument;
        int position = call.getValueArgumentList().getArguments().indexOf(argument);
        if (position < 0) return Collections.emptyList();
        String argumentName = argument.isNamed() ? argument.getArgumentName().getAsName().asString() : null;
        if (declarations.size() == 1) {
            KtParameter parameter = continuationParameter(declarations.get(0), position, argumentName);
            if (parameter == null || !parameter.isVarArg() || !argument.isNamed() && !argument.isSpread()) {
                CallBinding match = signatureBinding(trial, selection, analyze, false);
                return match == null ? Collections.emptyList() : Collections.singletonList(match);
            }
        }

        Set<String> types = new LinkedHashSet<>();
        for (KtFunction declaration : declarations) {
            if (!declaration.getTypeParameters().isEmpty() || declaration.getReceiverTypeReference() != null) {
                return Collections.emptyList();
            }
            KtParameter parameter = continuationParameter(declaration, position, argumentName);
            if (parameter == null || parameter.getTypeReference() == null || argument.isSpread() && !parameter.isVarArg()) {
                continue;
            }
            String type = parameter.getTypeReference().getText();
            if (parameter.isVarArg() && (argument.isNamed() || argument.isSpread())) {
                String primitiveArray = primitiveVarargArray(type);
                if (primitiveArray != null) types.add(primitiveArray);
                types.add("kotlin.Array<out " + type + ">");
            } else {
                types.add(type);
            }
            if (types.size() > MAX_SIGNATURE_TRIALS) return Collections.emptyList();
        }
        Map<String, CallBinding> verified = new LinkedHashMap<>();
        String text = trial.getText();
        KtPsiFactory factory = new KtPsiFactory(trial.getProject(), false);
        for (String type : types) {
            String value = "(null as " + type + ")";
            KtFile typedTrial = factory.createPhysicalFile(trial.getName(),
                text.substring(0, cursor) + value + text.substring(cursor + holeLength));
            if (PsiTreeUtil.findChildOfType(typedTrial, PsiErrorElement.class) != null) return Collections.emptyList();
            ArgumentSelection typedSelection = selectArgument(typedTrial, cursor);
            if (typedSelection == null || typedSelection.argument == null ||
                typedSelection.argument.getArgumentExpression() == null ||
                !typedSelection.argument.getArgumentExpression().getTextRange().equals(new TextRange(cursor, cursor + value.length()))) {
                return Collections.emptyList();
            }
            CallBinding match = signatureBinding(typedTrial, typedSelection, analyze, false);
            if (match == null) continue;
            CallBinding previous = verified.putIfAbsent(match.signature.label, match);
            if (previous != null && previous.ordinal != match.ordinal) return Collections.emptyList();
        }
        return new ArrayList<>(verified.values());
    }

    private static KtParameter continuationParameter(KtFunction declaration, int position, String argumentName) {
        List<KtParameter> parameters = declaration.getValueParameters();
        if (argumentName != null) {
            return parameters.stream().filter(parameter -> argumentName.equals(parameter.getName())).findFirst().orElse(null);
        }
        for (int index = 0; index < parameters.size(); index++) {
            KtParameter parameter = parameters.get(index);
            if (parameter.isVarArg() || index == position) return parameter;
        }
        return null;
    }

    private static String primitiveVarargArray(String elementType) {
        String name = elementType.startsWith("kotlin.") ? elementType.substring("kotlin.".length()) : elementType;
        switch (name) {
            case "Boolean": case "Byte": case "Char": case "Double":
            case "Float": case "Int": case "Long": case "Short":
            case "UByte": case "UInt": case "ULong": case "UShort":
                return "kotlin." + name + "Array";
            default:
                return null;
        }
    }

    private static ArgumentSelection selectArgument(KtFile file, int cursor) {
        PsiElement at = cursor < file.getTextLength() ? file.findElementAt(cursor) : null;
        for (PsiElement parent = at; parent != null; parent = parent.getParent()) {
            if (!(parent.getParent() instanceof KtCallExpression)) continue;
            KtCallExpression call = (KtCallExpression) parent.getParent();
            if (parent instanceof KtLambdaArgument && call.getLambdaArguments().contains(parent) &&
                parent.getTextRange().contains(cursor)) {
                return new ArgumentSelection(call, (KtLambdaArgument) parent);
            }
            if (!(parent instanceof KtValueArgumentList)) continue;
            KtValueArgumentList list = (KtValueArgumentList) parent;
            if (list.getLeftParenthesis() == null || list.getRightParenthesis() == null ||
                cursor < list.getLeftParenthesis().getTextRange().getEndOffset() ||
                cursor > list.getRightParenthesis().getTextOffset()) continue;
            List<KtValueArgument> arguments = list.getArguments();
            if (arguments.isEmpty()) {
                KtValueArgument trailing = call.getLambdaArguments().isEmpty() ? null : call.getLambdaArguments().get(0);
                return new ArgumentSelection(call, trailing);
            }
            int active = 0;
            for (PsiElement child = list.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child != list.getTrailingComma() && child.getNode().getElementType() == KtTokens.COMMA &&
                    child.getTextRange().getEndOffset() <= cursor) active++;
            }
            return active < arguments.size() ? new ArgumentSelection(call, arguments.get(active)) : null;
        }
        return null;
    }

    private static final class ArgumentSelection {
        final KtCallExpression call;
        final KtValueArgument argument;

        ArgumentSelection(KtCallExpression call, KtValueArgument argument) {
            this.call = call;
            this.argument = argument;
        }
    }

    static KtCallExpression callPsi(FirResolvedNamedReference reference) {
        if (!(reference.getSource() instanceof KtPsiSourceElement)) return null;
        PsiElement token = ((KtPsiSourceElement) reference.getSource()).getPsi();
        if (!(token instanceof KtNameReferenceExpression) || !(token.getParent() instanceof KtCallExpression)) return null;
        KtCallExpression call = (KtCallExpression) token.getParent();
        return call.getCalleeExpression() == token ? call : null;
    }

    static String localCallableName(FirResolvedNamedReference reference, KtCallExpression use) {
        if (!(reference.getResolvedSymbol() instanceof FirFunctionSymbol) ||
            !(reference.getResolvedSymbol().getSource() instanceof KtPsiSourceElement) ||
            !(use.getContainingFile() instanceof KtFile)) return null;
        PsiElement target = ((KtPsiSourceElement) reference.getResolvedSymbol().getSource()).getPsi();
        KtFile file = (KtFile) use.getContainingFile();
        if (!file.equals(target.getContainingFile()) || file.getScript() == null) return null;
        if (reference.getResolvedSymbol() instanceof FirConstructorSymbol) {
            KtClassOrObject owner = target instanceof KtConstructor ?
                ((KtConstructor<?>) target).getContainingClassOrObject() :
                target instanceof KtClassOrObject ? (KtClassOrObject) target : null;
            if (owner == null || !KotlinStandaloneScriptTypeEvidence.isScriptType(owner, file)) return null;
            return owner.getName();
        }
        return target instanceof KtNamedFunction && KotlinStandaloneScriptBridgeMain.isScriptCallable((KtNamedFunction) target)
            ? ((KtNamedFunction) target).getName() : null;
    }

    static Map<KtValueArgument, FirValueParameter> mappedArguments(FirFunctionCall call, List<KtValueArgument> sourceArguments) {
        if (!(call.getArgumentList() instanceof FirResolvedArgumentList)) return null;
        FirResolvedArgumentList resolved = (FirResolvedArgumentList) call.getArgumentList();
        Map<KtValueArgument, FirValueParameter> bound = new LinkedHashMap<>();
        for (Map.Entry<FirExpression, FirValueParameter> item : resolved.getMapping().entrySet()) {
            FirExpression argument = item.getKey();
            List<FirExpression> expressions = argument instanceof FirVarargArgumentsExpression
                ? ((FirVarargArgumentsExpression) argument).getArguments() : Collections.singletonList(argument);
            for (FirExpression expression : expressions) {
                KtValueArgument source = KotlinCompilerUsageExtractor.signatureArgument(expression, sourceArguments);
                if (source == null || bound.put(source, item.getValue()) != null) return null;
            }
        }
        return bound.size() == sourceArguments.size() ? bound : null;
    }

    private static List<CallBinding> callBindings(FirResult result, KtCallExpression call, KtValueArgument selected,
                                                  boolean completion) {
        List<CallBinding> matches = new ArrayList<>();
        if (result == null) return matches;
        FirVisitorVoid visitor = new FirVisitorVoid() {
            @Override public void visitElement(FirElement element) { element.acceptChildren(this); }
            @Override public Object visitElement(FirElement element, Object ignored) {
                visitElement(element);
                return null;
            }
            @Override public void visitFunctionCall(FirFunctionCall candidate) {
                if (candidate.getCalleeReference() instanceof FirResolvedNamedReference) {
                    FirResolvedNamedReference reference = (FirResolvedNamedReference) candidate.getCalleeReference();
                    if (call.equals(callPsi(reference))) {
                        String name = localCallableName(reference, call);
                        if (identifier(name) && (!completion || reference.getResolvedSymbol() instanceof FirConstructorSymbol ||
                            isScriptCompletionTarget(reference, call))) {
                            FirFunction declaration = ((FirFunctionSymbol<?>) reference.getResolvedSymbol()).getFir();
                            Map<KtValueArgument, FirValueParameter> arguments = mappedArguments(candidate, call.getValueArguments());
                            if (arguments != null) {
                                int ordinal = selected == null ? -1 : declaration.getValueParameters().indexOf(arguments.get(selected));
                                boolean constructor = reference.getResolvedSymbol() instanceof FirConstructorSymbol;
                                Binding signature = label(declaration, name, constructor);
                                if (signature != null && (selected == null || ordinal >= 0)) {
                                    matches.add(new CallBinding(signature, ordinal, constructor));
                                }
                            }
                        }
                    }
                }
                visitElement(candidate);
            }
        };
        for (ModuleCompilerAnalyzedOutput output : result.getOutputs()) {
            for (FirFile file : output.getFir()) file.accept(visitor);
        }
        return matches;
    }

    private static boolean isQualifiedSelector(PsiElement expression) {
        return expression.getParent() instanceof KtQualifiedExpression &&
            ((KtQualifiedExpression) expression.getParent()).getSelectorExpression() == expression;
    }

    private static boolean isScriptCompletionTarget(FirResolvedNamedReference reference, KtCallExpression call) {
        PsiElement target = ((KtPsiSourceElement) reference.getResolvedSymbol().getSource()).getPsi();
        return target instanceof KtNamedFunction &&
            isScriptCompletionTarget((KtNamedFunction) target, (KtFile) call.getContainingFile(), isQualifiedSelector(call));
    }

    private static boolean isScriptCompletionTarget(KtNamedFunction function, KtFile file, boolean qualified) {
        boolean topLevel = file.getScript().getDeclarations().contains(function);
        if (!qualified) return topLevel && function.getReceiverTypeReference() == null;
        return topLevel ? function.getReceiverTypeReference() != null : KotlinStandaloneScriptBridgeMain.isScriptCallable(function);
    }

    private static Binding label(FirFunction declaration, String name, boolean constructor) {
        if (declaration.getValueParameters().size() > MAX_PARAMETERS) return null;
        StringBuilder label = new StringBuilder(constructor ? "" : "fun ").append(name).append('(');
        List<TextRange> parameters = new ArrayList<>();
        for (FirValueParameter parameter : declaration.getValueParameters()) {
            String parameterName = parameter.getName().asString();
            if (!identifier(parameterName)) return null;
            if (!parameters.isEmpty()) label.append(", ");
            int start = label.length();
            ConeKotlinType type = parameter.getSymbol().getResolvedReturnType();
            if (parameter.isVararg()) {
                label.append("vararg ");
                type = ArrayUtilsKt.varargElementType(type);
            }
            label.append(parameterName).append(": ").append(type.toString().replace('/', '.'));
            parameters.add(new TextRange(start, label.length()));
        }
        label.append(')');
        if (!constructor) label.append(": ").append(declaration.getSymbol().getResolvedReturnType().toString().replace('/', '.'));
        return label.length() <= MAX_LABEL_LENGTH ? new Binding(label.toString(), parameters) : null;
    }

    private static final class CallBinding {
        final Binding signature;
        final int ordinal;
        final boolean constructor;

        CallBinding(Binding signature, int ordinal, boolean constructor) {
            this.signature = signature;
            this.ordinal = ordinal;
            this.constructor = constructor;
        }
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
