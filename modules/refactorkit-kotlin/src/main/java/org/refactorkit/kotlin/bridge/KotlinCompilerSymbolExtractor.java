package org.refactorkit.kotlin.bridge;

import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys;
import org.jetbrains.kotlin.cli.common.config.KotlinSourceRoot;
import org.jetbrains.kotlin.cli.common.messages.MessageCollector;
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment;
import org.jetbrains.kotlin.com.intellij.openapi.Disposable;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.config.CommonConfigurationKeys;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.jetbrains.kotlin.fileClasses.JvmFileClassUtil;
import org.jetbrains.kotlin.lexer.KtTokens;
import org.jetbrains.kotlin.name.ClassId;
import org.jetbrains.kotlin.name.Name;
import org.jetbrains.kotlin.com.intellij.psi.PsiComment;
import org.jetbrains.kotlin.com.intellij.psi.PsiElement;
import org.jetbrains.kotlin.com.intellij.psi.PsiWhiteSpace;
import org.jetbrains.kotlin.com.intellij.psi.tree.IElementType;
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.kotlin.psi.KtBinaryExpression;
import org.jetbrains.kotlin.psi.KtConstantExpression;
import org.jetbrains.kotlin.psi.KtExpression;
import org.jetbrains.kotlin.psi.KtNameReferenceExpression;
import org.jetbrains.kotlin.psi.KtParenthesizedExpression;
import org.jetbrains.kotlin.psi.KtPrefixExpression;
import org.jetbrains.kotlin.psi.KtStringTemplateExpression;
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression;
import org.jetbrains.kotlin.psi.KtClass;
import org.jetbrains.kotlin.psi.KtClassBody;
import org.jetbrains.kotlin.psi.KtClassOrObject;
import org.jetbrains.kotlin.psi.KtConstructor;
import org.jetbrains.kotlin.psi.KtDeclaration;
import org.jetbrains.kotlin.psi.KtEnumEntry;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.psi.KtObjectDeclaration;
import org.jetbrains.kotlin.psi.KtNamedFunction;
import org.jetbrains.kotlin.psi.KtProperty;
import org.jetbrains.kotlin.psi.KtParameter;
import org.jetbrains.kotlin.psi.KtPrimaryConstructor;
import org.jetbrains.kotlin.psi.KtTypeParameter;
import org.jetbrains.org.objectweb.asm.ClassReader;
import org.jetbrains.org.objectweb.asm.ClassVisitor;
import org.jetbrains.org.objectweb.asm.MethodVisitor;
import org.jetbrains.org.objectweb.asm.Opcodes;
import org.jetbrains.kotlin.load.java.JvmAbi;
import org.jetbrains.org.objectweb.asm.tree.AbstractInsnNode;
import org.jetbrains.org.objectweb.asm.tree.ClassNode;
import org.jetbrains.org.objectweb.asm.tree.FieldInsnNode;
import org.jetbrains.org.objectweb.asm.tree.MethodInsnNode;
import org.jetbrains.org.objectweb.asm.tree.MethodNode;
import org.jetbrains.org.objectweb.asm.tree.VarInsnNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Compiler-PSI and class-file extraction for bounded JVM declarations after successful K2 compilation. */
final class KotlinCompilerSymbolExtractor {
    private static final int MAX_SYMBOLS = 500;
    private static final long MAX_CLASS_FILE_BYTES = 16L * 1024L * 1024L;
    private static final int MAX_METHODS_PER_OWNER = 10_000;
    private static final int MAX_DESCRIPTOR_CHARS = 1_024;
    private static final Pattern JVM_SEGMENT = Pattern.compile(KotlinJvmNames.IDENTIFIER);
    private static final Pattern JVM_BINARY_NAME = Pattern.compile(KotlinJvmNames.BINARY_NAME);
    private static final Pattern SIMPLE_INTEGER_EXPRESSION = Pattern.compile("[0-9_()+\\-*/% ]{1,256}");

    private KotlinCompilerSymbolExtractor() {}

    static List<ExtractedSymbol> extract(
        List<Path> sources,
        Path outputDirectory,
        Map<String, KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature> signatures
    ) {
        Disposable disposable = Disposer.newDisposable("refactorkit-kotlin-symbols");
        try {
            CompilerConfiguration configuration = new CompilerConfiguration();
            configuration.put(CommonConfigurationKeys.MODULE_NAME, "refactorkit-symbols");
            configuration.put(CLIConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.Companion.getNONE());
            for (Path source : sources) {
                configuration.add(
                    CLIConfigurationKeys.CONTENT_ROOTS,
                    new KotlinSourceRoot(source.toString(), false, null)
                );
            }
            KotlinCoreEnvironment environment = KotlinCoreEnvironment.createForProduction(
                disposable,
                configuration,
                EnvironmentConfigFiles.JVM_CONFIG_FILES
            );
            List<ExtractedSymbol> result = new ArrayList<ExtractedSymbol>();
            Set<String> identities = new HashSet<String>();
            Map<String, List<JvmMethod>> methods = new HashMap<String, List<JvmMethod>>();
            Map<String, List<JvmField>> fields = new HashMap<String, List<JvmField>>();
            for (KtFile file : environment.getSourceFiles()) {
                Path path = Paths.get(file.getVirtualFilePath()).toAbsolutePath().normalize().toRealPath();
                String fileOwner = null;
                for (KtDeclaration declaration : file.getDeclarations()) {
                    if (declaration instanceof KtNamedFunction || declaration instanceof KtProperty) {
                        fileOwner = binaryOwner(JvmFileClassUtil.getFileClassInternalName(file));
                        break;
                    }
                }
                collect(
                    file.getDeclarations(), path, outputDirectory, fileOwner, signatures,
                    identities, methods, fields, result
                );
            }
            result.sort(Comparator.comparing(ExtractedSymbol::identity));
            return result;
        } catch (SymbolExtractionException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new SymbolExtractionException("kotlin.symbolExtractionFailed");
        } finally {
            Disposer.dispose(disposable);
        }
    }

    private static void collect(
        List<KtDeclaration> declarations,
        Path source,
        Path outputDirectory,
        String callableOwner,
        Map<String, KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature> signatures,
        Set<String> identities,
        Map<String, List<JvmMethod>> methods,
        Map<String, List<JvmField>> fields,
        List<ExtractedSymbol> result
    ) {
        for (KtDeclaration declaration : declarations) {
            if (declaration instanceof KtNamedFunction) {
                collectFunction(
                    (KtNamedFunction) declaration, source, outputDirectory, callableOwner, signatures,
                    identities, methods, result
                );
                continue;
            }
            if (declaration instanceof KtProperty) {
                KtProperty property = (KtProperty) declaration;
                String owner = isTopLevelDeclaration(property) && property.hasModifier(KtTokens.CONST_KEYWORD)
                    ? binaryOwner(JvmFileClassUtil.getFacadeClassInternalName(property.getContainingKtFile())) : callableOwner;
                collectProperty(
                    property, source, outputDirectory, owner, signatures, identities, methods, fields, result
                );
                continue;
            }
            if (declaration instanceof KtConstructor) {
                collectConstructor(
                    (KtConstructor<?>) declaration, source, outputDirectory, signatures,
                    identities, methods, result
                );
                continue;
            }
            if (!(declaration instanceof KtClassOrObject) || declaration instanceof KtEnumEntry) continue;
            KtClassOrObject type = (KtClassOrObject) declaration;
            ClassId classId = type.getClassId();
            String name = type.getName();
            if (classId == null || classId.isLocal() || name == null) continue;
            String identity = binaryName(classId);
            if (name.length() > 512 || identity.length() > 2048) {
                throw new SymbolExtractionException("kotlin.symbolNameLimitExceeded");
            }
            if (!identities.add(identity)) throw new SymbolExtractionException("kotlin.symbolIdentityCollision");
            if (result.size() >= MAX_SYMBOLS) throw new SymbolExtractionException("kotlin.symbolLimitExceeded");
            Path classFile = outputDirectory.resolve(identity.replace('.', '/') + ".class").normalize();
            if (!classFile.startsWith(outputDirectory) || Files.isSymbolicLink(classFile) ||
                !Files.isRegularFile(classFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new SymbolExtractionException("kotlin.symbolBinaryEvidenceMissing");
            }
            org.jetbrains.kotlin.com.intellij.psi.PsiElement identifier = type.getNameIdentifier();
            if (identifier == null && type instanceof KtObjectDeclaration && ((KtObjectDeclaration) type).isCompanion()) {
                identifier = ((KtObjectDeclaration) type).getObjectKeyword();
            }
            if (identifier == null) throw new SymbolExtractionException("kotlin.symbolLocationUnavailable");
            String kind = kind(type);
            result.add(new ExtractedSymbol(
                identity,
                name,
                kind,
                source.toString(),
                identity,
                "",
                "",
                identifier.getText(),
                visibility(type),
                identifier.getTextRange().getStartOffset(),
                identifier.getTextRange().getEndOffset(),
                type instanceof KtObjectDeclaration && ((KtObjectDeclaration) type).isCompanion(),
                false,
                false,
                PsiTreeUtil.findChildOfType(type, KtCallableReferenceExpression.class) != null,
                "",
                false,
                isTopLevelDeclaration(type),
                sourceTopLevelDeclarationCount(type),
                type.getTextRange().getStartOffset(), type.getTextRange().getEndOffset(), -1, -1, false,
                false, false,
                type instanceof KtClass && ((KtClass) type).hasModifier(KtTokens.DATA_KEYWORD),
                type.hasModifier(KtTokens.SEALED_KEYWORD),
                type instanceof KtClass && ((KtClass) type).hasModifier(KtTokens.VALUE_KEYWORD),
                false, false, false, false, PlainPropertyKind.NONE
            ));
            if (type instanceof KtClass) {
                KtClass klass = (KtClass) type;
                KtPrimaryConstructor primary = klass.getPrimaryConstructor();
                if (primary != null &&
                    !(klass.isAnnotation() && Boolean.getBoolean("refactorkit.kotlin.sourceOutline"))) {
                    if (!klass.hasModifier(KtTokens.VALUE_KEYWORD)) {
                        collectConstructor(
                            primary, source, outputDirectory, signatures, identities, methods, result
                        );
                    }
                    collectConstructorProperties(
                        primary, klass, source, outputDirectory, identity, identities, fields, result
                    );
                }
            }
            collect(
                type.getDeclarations(), source, outputDirectory, identity, signatures,
                identities, methods, fields, result
            );
        }
    }

    static int deletionEnd(KtDeclaration declaration) {
        int start = declaration.getTextRange().getStartOffset();
        PsiElement leaf = PsiTreeUtil.getDeepestLast(declaration);
        while (leaf != null && leaf.getTextRange().getStartOffset() >= start) {
            PsiComment comment = PsiTreeUtil.getParentOfType(leaf, PsiComment.class, false);
            if (comment != null) {
                leaf = PsiTreeUtil.prevLeaf(comment);
            } else if (leaf instanceof PsiWhiteSpace || leaf.getNode().getElementType() == KtTokens.SEMICOLON) {
                leaf = PsiTreeUtil.prevLeaf(leaf);
            } else {
                return leaf.getTextRange().getEndOffset();
            }
        }
        throw new SymbolExtractionException("kotlin.symbolDeclarationRangeInvalid");
    }

    private static void collectFunction(
        KtNamedFunction function,
        Path source,
        Path outputDirectory,
        String expectedOwner,
        Map<String, KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature> signatures,
        Set<String> identities,
        Map<String, List<JvmMethod>> methods,
        List<ExtractedSymbol> result
    ) {
        String name = function.getName();
        org.jetbrains.kotlin.com.intellij.psi.PsiElement identifier = function.getNameIdentifier();
        if (name == null || identifier == null) throw new SymbolExtractionException("kotlin.symbolLocationUnavailable");
        KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature signature = signatures.get(
            KotlinCompilerCallableSignatureExtractor.declarationKey(source, identifier.getTextRange().getStartOffset())
        );
        if (signature == null || !"FUNCTION".equals(signature.kind()) || !name.equals(signature.sourceName())) {
            throw new SymbolExtractionException("kotlin.symbolCallableSignatureMissing");
        }
        if (expectedOwner == null || !expectedOwner.equals(signature.owner())) {
            throw new SymbolExtractionException("kotlin.symbolCallableOwnerMismatch");
        }
        boolean reifiedInline = function.hasModifier(KtTokens.INLINE_KEYWORD) &&
            function.getTypeParameters().stream().anyMatch(parameter -> parameter.hasModifier(KtTokens.REIFIED_KEYWORD));
        String methodName = signature.jvmName();
        boolean mangledInternalMember = false;
        if (!function.isTopLevel() && function.hasModifier(KtTokens.INTERNAL_KEYWORD) && name.equals(methodName)) {
            String metadataName = KotlinInternalFunctionSignatures.fromOutput(outputDirectory, signature.owner(), name, signature.descriptor());
            if (metadataName != null) {
                methodName = metadataName;
                mangledInternalMember = metadataName.startsWith(name + "$");
            }
        }
        JvmMethod verifiedMethod = verifyJvmMethod(outputDirectory, signature, methodName, methods, reifiedInline);
        String owner = signature.owner();
        String jvmName = verifiedMethod.name;
        String descriptor = verifiedMethod.descriptor;
        String identity = owner + "#" + jvmName + descriptor;
        if (!identities.add(identity)) throw new SymbolExtractionException("kotlin.symbolIdentityCollision");
        if (result.size() >= MAX_SYMBOLS) throw new SymbolExtractionException("kotlin.symbolLimitExceeded");
        String declaredVisibility = visibility(function);
        org.jetbrains.kotlin.psi.KtExpression body = function.getBodyExpression();
        boolean simpleIntegerExpressionBody = function.getParent() instanceof KtFile &&
            function.getValueParameters().isEmpty() && function.getTypeParameters().isEmpty() &&
            function.getReceiverTypeReference() == null && function.getAnnotationEntries().isEmpty() &&
            !function.hasModifier(KtTokens.SUSPEND_KEYWORD) && !function.hasBlockBody() && body != null &&
            SIMPLE_INTEGER_EXPRESSION.matcher(body.getText()).matches();
        ExtractedSymbol symbol = new ExtractedSymbol(
            identity, name, "FUNCTION", source.toString(), owner, jvmName, descriptor, identifier.getText(),
            declaredVisibility, identifier.getTextRange().getStartOffset(), identifier.getTextRange().getEndOffset(),
            false, function.getParent() instanceof KtFile, isMovePlainFunction(function),
            PsiTreeUtil.findChildOfType(function, KtCallableReferenceExpression.class) != null,
            signature.overrideFamilyId(), signature.isHierarchyMember(),
            isTopLevelDeclaration(function), sourceTopLevelDeclarationCount(function),
            function.getTextRange().getStartOffset(), function.getTextRange().getEndOffset(),
            body == null ? -1 : body.getTextRange().getStartOffset(),
            body == null ? -1 : body.getTextRange().getEndOffset(), simpleIntegerExpressionBody,
            function.getReceiverTypeReference() != null, function.hasModifier(KtTokens.SUSPEND_KEYWORD),
            false, false, false, false, false, !jvmName.equals(name), signature.hasExternalHierarchyBoundary(), PlainPropertyKind.NONE
        );
        symbol.mangledInternalMember = mangledInternalMember;
        symbol.integerExpressionParameterReads = integerExpressionParameterReads(function, body, descriptor);
        if (symbol.isTopLevelFunction() || "PRIVATE".equals(declaredVisibility) && isSafeDeleteMember(function)) {
            symbol.safeDeleteEndOffset = deletionEnd(function);
            PsiElement modifiers = function.getModifierList();
            if (symbol.isTopLevelFunction() && function.getReceiverTypeReference() != null && function.getContextReceivers().isEmpty() &&
                body != null && "PRIVATE".equals(declaredVisibility) && jvmName.equals(name) &&
                function.getContainingKtFile().getFileAnnotationList() == null &&
                modifiers != null && "private".equals(modifiers.getText())) {
                symbol.safeDeleteExtensionHeaderOffset = modifiers.getTextRange().getStartOffset();
            }
            PsiElement documentation = function.getDocComment();
            if ("PRIVATE".equals(declaredVisibility) && documentation != null) {
                symbol.safeDeleteKDocOffsets = new int[] {
                    documentation.getTextRange().getStartOffset(), documentation.getTextRange().getEndOffset()
                };
            }
        }
        result.add(symbol);
        List<KtTypeParameter> typeParameters = function.getTypeParameters();
        for (int index = 0; index < typeParameters.size(); index++) {
            KtTypeParameter parameter = typeParameters.get(index);
            String parameterName = parameter.getName();
            org.jetbrains.kotlin.com.intellij.psi.PsiElement parameterIdentifier = parameter.getNameIdentifier();
            if (parameterName == null || parameterIdentifier == null || !JVM_SEGMENT.matcher(parameterName).matches()) continue;
            String parameterDescriptor = descriptor + "@" + index;
            String parameterIdentity = owner + "#type-parameter:" + jvmName + parameterDescriptor;
            if (!identities.add(parameterIdentity)) throw new SymbolExtractionException("kotlin.symbolIdentityCollision");
            if (result.size() >= MAX_SYMBOLS) throw new SymbolExtractionException("kotlin.symbolLimitExceeded");
            result.add(new ExtractedSymbol(
                parameterIdentity, parameterName, "TYPE_PARAMETER", source.toString(), owner, jvmName,
                parameterDescriptor, parameterIdentifier.getText(), declaredVisibility,
                parameterIdentifier.getTextRange().getStartOffset(), parameterIdentifier.getTextRange().getEndOffset()
            ));
        }
        collectParameters(
            function.getValueParameters(), source, owner, jvmName, descriptor, declaredVisibility,
            signature.overrideFamilyId(), signature.isHierarchyMember(),
            (function.getParent() instanceof KtFile &&
                ("PRIVATE".equals(declaredVisibility) || "PUBLIC".equals(declaredVisibility))) ||
                privateMemberSignature(function) || publicFinalMemberSignature(function), identities, result
        );
    }

    private static void collectConstructor(
        KtConstructor<?> constructor,
        Path source,
        Path outputDirectory,
        Map<String, KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature> signatures,
        Set<String> identities,
        Map<String, List<JvmMethod>> methods,
        List<ExtractedSymbol> result
    ) {
        KtClassOrObject type = constructor.getContainingClassOrObject();
        String name = type.getName();
        org.jetbrains.kotlin.com.intellij.psi.PsiElement identifier = constructor.getConstructorKeyword();
        if (identifier == null && constructor.getValueParameterList() != null) {
            identifier = constructor.getValueParameterList().getLeftParenthesis();
        }
        if (name == null || identifier == null) throw new SymbolExtractionException("kotlin.symbolLocationUnavailable");
        KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature signature = signatures.get(
            KotlinCompilerCallableSignatureExtractor.declarationKey(source, identifier.getTextRange().getStartOffset())
        );
        if (signature == null || !"CONSTRUCTOR".equals(signature.kind()) || !name.equals(signature.sourceName()) ||
            !"<init>".equals(signature.jvmName())) {
            throw new SymbolExtractionException("kotlin.symbolCallableEvidenceMissing");
        }
        JvmMethod verifiedMethod = verifyJvmMethod(outputDirectory, signature, signature.jvmName(), methods, false);
        String owner = signature.owner();
        String descriptor = verifiedMethod.descriptor;
        String identity = owner + "#<init>" + descriptor;
        if (!identities.add(identity)) throw new SymbolExtractionException("kotlin.symbolIdentityCollision");
        if (result.size() >= MAX_SYMBOLS) throw new SymbolExtractionException("kotlin.symbolLimitExceeded");
        String declaredVisibility = visibility(constructor);
        boolean secondary = !(constructor instanceof KtPrimaryConstructor);
        int start = identifier.getTextRange().getStartOffset();
        int end = identifier.getTextRange().getEndOffset();
        result.add(new ExtractedSymbol(
            identity, name, "CONSTRUCTOR", source.toString(), owner, "<init>", descriptor, identifier.getText(),
            declaredVisibility, start, end, false, false, false, false, "", false, false, 0,
            secondary ? constructor.getTextRange().getStartOffset() : start,
            secondary ? constructor.getTextRange().getEndOffset() : end, -1, -1, false
        ));
        collectParameters(
            constructor.getValueParameters(), source, owner, "<init>", descriptor,
            declaredVisibility, "", false, privateTopLevelConstructor(constructor), identities, result
        );
    }

    static boolean privateMemberSignature(KtNamedFunction function) {
        PsiElement container = function.getParent();
        return container instanceof KtClassBody && container.getParent() instanceof KtClass &&
            isTopLevelDeclaration((KtClass) container.getParent()) &&
            isOrdinarySafeDeleteClass((KtClass) container.getParent()) &&
            "PRIVATE".equals(visibility(function));
    }

    static boolean publicFinalMemberSignature(KtNamedFunction function) {
        PsiElement container = function.getParent();
        if (!(container instanceof KtClassBody) || !(container.getParent() instanceof KtClass)) return false;
        KtClass owner = (KtClass) container.getParent();
        return isTopLevelDeclaration(owner) && isOrdinarySafeDeleteClass(owner) &&
            "PUBLIC".equals(visibility(owner)) && !owner.hasModifier(KtTokens.OPEN_KEYWORD) &&
            !owner.hasModifier(KtTokens.ABSTRACT_KEYWORD) &&
            "PUBLIC".equals(visibility(function)) && function.getReceiverTypeReference() == null &&
            !function.hasModifier(KtTokens.OVERRIDE_KEYWORD) && !function.hasModifier(KtTokens.OPEN_KEYWORD) &&
            !function.hasModifier(KtTokens.ABSTRACT_KEYWORD) && !function.hasModifier(KtTokens.SUSPEND_KEYWORD);
    }

    static boolean privateTopLevelConstructor(KtConstructor<?> constructor) {
        KtClassOrObject type = constructor.getContainingClassOrObject();
        return type instanceof KtClass && ((KtClass) type).getPrimaryConstructor() != null &&
            type.getParent() instanceof KtFile && type.hasModifier(KtTokens.PRIVATE_KEYWORD) &&
            !type.hasModifier(KtTokens.DATA_KEYWORD) && !type.hasModifier(KtTokens.VALUE_KEYWORD) &&
            !type.hasModifier(KtTokens.SEALED_KEYWORD) && !type.hasModifier(KtTokens.OPEN_KEYWORD) &&
            !type.hasModifier(KtTokens.ABSTRACT_KEYWORD) && !((KtClass) type).isAnnotation() &&
            !((KtClass) type).isEnum() && !((KtClass) type).isInterface() &&
            type.getAnnotationEntries().isEmpty() && type.getTypeParameters().isEmpty() &&
            constructor.getAnnotationEntries().isEmpty() &&
            ("PUBLIC".equals(visibility(constructor)) || "PRIVATE".equals(visibility(constructor))) &&
            constructor.getValueParameters().stream().noneMatch(parameter ->
                parameter.isVarArg() || parameter.hasModifier(KtTokens.OVERRIDE_KEYWORD) ||
                !parameter.getAnnotationEntries().isEmpty());
    }

    private static void collectParameters(
        List<KtParameter> parameters,
        Path source,
        String owner,
        String jvmName,
        String descriptor,
        String declaredVisibility,
        String overrideFamilyId,
        boolean hierarchyMember,
        boolean captureSignatureSyntax,
        Set<String> identities,
        List<ExtractedSymbol> result
    ) {
        for (int index = 0; index < parameters.size(); index++) {
            KtParameter parameter = parameters.get(index);
            String parameterName = parameter.getName();
            org.jetbrains.kotlin.com.intellij.psi.PsiElement parameterIdentifier = parameter.getNameIdentifier();
            if (parameterName == null || parameterIdentifier == null || !JVM_SEGMENT.matcher(parameterName).matches()) continue;
            String parameterDescriptor = descriptor + "@" + index;
            String parameterIdentity = owner + "#parameter:" + jvmName + parameterDescriptor;
            if (!identities.add(parameterIdentity)) throw new SymbolExtractionException("kotlin.symbolIdentityCollision");
            if (result.size() >= MAX_SYMBOLS) throw new SymbolExtractionException("kotlin.symbolLimitExceeded");
            ExtractedSymbol symbol = new ExtractedSymbol(
                parameterIdentity, parameterName, "PARAMETER", source.toString(), owner, jvmName,
                parameterDescriptor, parameterIdentifier.getText(), declaredVisibility,
                parameterIdentifier.getTextRange().getStartOffset(), parameterIdentifier.getTextRange().getEndOffset(),
                false, false, false, false, overrideFamilyId, hierarchyMember, false, 0
            );
            if (captureSignatureSyntax) {
                org.jetbrains.kotlin.com.intellij.openapi.util.TextRange range = parameter.getTextRange();
                KtExpression defaultValue = parameter.getDefaultValue();
                if (defaultValue == null) {
                    symbol.parameterSyntax = new int[] {range.getStartOffset(), range.getEndOffset()};
                } else {
                    org.jetbrains.kotlin.com.intellij.openapi.util.TextRange defaultRange = defaultValue.getTextRange();
                    symbol.parameterSyntax = new int[] {range.getStartOffset(), range.getEndOffset(),
                        defaultRange.getStartOffset(), defaultRange.getEndOffset(),
                        nonThrowingSignatureDefault(parameter, defaultValue) ? 1 : 0};
                }
            }
            result.add(symbol);
        }
    }

    private static void collectConstructorProperties(
        KtPrimaryConstructor constructor,
        KtClass klass,
        Path source,
        Path outputDirectory,
        String owner,
        Set<String> identities,
        Map<String, List<JvmField>> fields,
        List<ExtractedSymbol> result
    ) {
        List<JvmField> ownerFields = fields.get(owner);
        if (ownerFields == null) {
            ownerFields = readFields(outputDirectory, owner);
            fields.put(owner, ownerFields);
        }
        boolean supportedOwner = isTopLevelDeclaration(klass) && "CLASS".equals(kind(klass)) &&
            !klass.hasModifier(KtTokens.VALUE_KEYWORD);
        for (KtParameter parameter : constructor.getValueParameters()) {
            if (!parameter.hasValOrVar()) continue;
            String name = parameter.getName();
            org.jetbrains.kotlin.com.intellij.psi.PsiElement identifier = parameter.getNameIdentifier();
            if (name == null || identifier == null || !JVM_SEGMENT.matcher(name).matches()) {
                throw new SymbolExtractionException("kotlin.symbolLocationUnavailable");
            }
            List<JvmField> matches = new ArrayList<JvmField>();
            for (JvmField field : ownerFields) if (field.name.equals(name)) matches.add(field);
            if (matches.size() != 1) {
                throw new SymbolExtractionException(
                    matches.isEmpty() ? "kotlin.symbolPropertyBinaryMismatch" : "kotlin.symbolPropertyEvidenceAmbiguous"
                );
            }
            String descriptor = matches.get(0).descriptor;
            String identity = owner + "#property:" + name + ":" + descriptor;
            if (!identities.add(identity)) throw new SymbolExtractionException("kotlin.symbolIdentityCollision");
            if (result.size() >= MAX_SYMBOLS) throw new SymbolExtractionException("kotlin.symbolLimitExceeded");
            PlainPropertyKind plainPropertyKind = supportedOwner && !parameter.isVarArg() &&
                !parameter.hasModifier(KtTokens.OVERRIDE_KEYWORD) && parameter.getAnnotationEntries().isEmpty()
                ? (parameter.isMutable() ? PlainPropertyKind.MUTABLE_CONSTRUCTOR : PlainPropertyKind.CONSTRUCTOR)
                : PlainPropertyKind.NONE;
            result.add(new ExtractedSymbol(
                identity, name, "PROPERTY", source.toString(), owner, name, descriptor, identifier.getText(),
                visibility(parameter), identifier.getTextRange().getStartOffset(), identifier.getTextRange().getEndOffset(),
                false, false, false, false, "", false, false, 0,
                identifier.getTextRange().getStartOffset(), identifier.getTextRange().getEndOffset(), -1, -1, false,
                false, false, false, false, false, false, false, false, false, plainPropertyKind
            ));
        }
    }

    private static JvmMethod verifyJvmMethod(
        Path outputDirectory,
        KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature signature,
        String methodName,
        Map<String, List<JvmMethod>> methods,
        boolean reifiedInline
    ) {
        List<JvmMethod> ownerMethods = methods.get(signature.owner());
        if (ownerMethods == null) {
            ownerMethods = readMethods(outputDirectory, signature.owner());
            methods.put(signature.owner(), ownerMethods);
        }
        List<JvmMethod> exact = new ArrayList<JvmMethod>();
        for (JvmMethod method : ownerMethods) {
            if ((!method.synthetic || reifiedInline) && method.name.equals(methodName) &&
                method.descriptor.equals(signature.descriptor())) {
                exact.add(method);
            }
        }
        if (exact.size() == 1) return exact.get(0);
        if (exact.size() > 1) throw new SymbolExtractionException("kotlin.symbolCallableEvidenceAmbiguous");
        throw new SymbolExtractionException("kotlin.symbolCallableBinaryMismatch");
    }

    private static void collectProperty(
        KtProperty property,
        Path source,
        Path outputDirectory,
        String owner,
        Map<String, KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature> signatures,
        Set<String> identities,
        Map<String, List<JvmMethod>> methods,
        Map<String, List<JvmField>> fields,
        List<ExtractedSymbol> result
    ) {
        if (owner == null || property.isLocal()) return;
        boolean delegated = property.hasDelegate();
        boolean sourceOutline = Boolean.getBoolean("refactorkit.kotlin.sourceOutline");
        if (delegated && !sourceOutline && !Boolean.getBoolean("refactorkit.kotlin.propertyNavigation")) {
            throw new SymbolExtractionException("kotlin.symbolDelegatedPropertyUnsupported");
        }
        String name = property.getName();
        org.jetbrains.kotlin.com.intellij.psi.PsiElement identifier = property.getNameIdentifier();
        if (name == null || identifier == null) return;
        boolean escapedOutlineName = sourceOutline &&
            KotlinJvmNames.isEscapedSourceName(name, identifier.getText());
        if (!JVM_SEGMENT.matcher(name).matches() && !escapedOutlineName) return;
        if (property.getReceiverTypeReference() != null) {
            String key = KotlinCompilerCallableSignatureExtractor.declarationKey(
                source, identifier.getTextRange().getStartOffset());
            KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature signature = signatures.get(key);
            if (signature == null || !signature.kind().equals("PROPERTY") || !signature.owner().equals(owner)) return;
            if (methods.computeIfAbsent(owner, binaryOwner -> readMethods(outputDirectory, binaryOwner)).stream()
                .noneMatch(method -> !method.synthetic && method.name.equals(signature.jvmName()) &&
                    method.descriptor.equals(signature.descriptor()))) return;
            String descriptor = signature.descriptor();
            String identity = owner + "#property:" + name + ":" + descriptor;
            if (!identities.add(identity)) throw new SymbolExtractionException("kotlin.symbolIdentityCollision");
            if (result.size() >= MAX_SYMBOLS) throw new SymbolExtractionException("kotlin.symbolLimitExceeded");
            result.add(new ExtractedSymbol(
                identity, name, "PROPERTY", source.toString(), owner, name, descriptor, identifier.getText(),
                visibility(property), identifier.getTextRange().getStartOffset(), identifier.getTextRange().getEndOffset(),
                false, false, false, false, "", false, true, sourceTopLevelDeclarationCount(property),
                property.getTextRange().getStartOffset(), property.getTextRange().getEndOffset(), -1, -1, false,
                true, false, false, false, false, false, false, false, false, PlainPropertyKind.NONE
            ));
            return;
        }
        String backingOwner = owner;
        boolean privateMemberProperty = "PRIVATE".equals(visibility(property)) && isSafeDeleteMember(property) &&
            isPlainInitializedProperty(property) && !property.hasModifier(KtTokens.OVERRIDE_KEYWORD);
        KtClass companionClass = privateMemberProperty ? safeDeleteCompanionClass(property) : null;
        if (companionClass != null) {
            // The companion declares the property but the enclosing JVM class holds its backing field.
            // Skip source name collisions, where the backend may assign a different field name.
            if (companionClass.getDeclarations().stream().anyMatch(declaration ->
                    declaration instanceof KtProperty && name.equals(declaration.getName())) ||
                companionClass.getPrimaryConstructorParameters().stream().anyMatch(parameter ->
                    parameter.hasValOrVar() && name.equals(parameter.getName()))) return;
            backingOwner = binaryName(companionClass.getClassId());
        }
        List<JvmField> ownerFields = fields.computeIfAbsent(backingOwner, binaryOwner -> readFields(outputDirectory, binaryOwner));
        List<JvmField> matches = new ArrayList<JvmField>();
        String fieldName = delegated ? name + "$delegate" : name;
        for (JvmField field : ownerFields) {
            if (field.name.equals(fieldName) && (companionClass == null || field.privateStatic)) matches.add(field);
        }
        if (matches.size() > 1) return;
        JvmField field = matches.isEmpty() ? null : matches.get(0);
        String descriptor = null;
        if (field != null) {
            descriptor = delegated ? delegatedPropertyDescriptor(property, outputDirectory, owner, name, field) : field.descriptor;
        } else if (sourceOutline && !delegated) {
            descriptor = outlineComputedPropertyDescriptor(property, source, outputDirectory, owner, signatures, methods);
        }
        if (descriptor == null) return;
        String identity = owner + "#property:" + name + ":" + descriptor;
        if (!identities.add(identity)) throw new SymbolExtractionException("kotlin.symbolIdentityCollision");
        if (result.size() >= MAX_SYMBOLS) throw new SymbolExtractionException("kotlin.symbolLimitExceeded");
        ExtractedSymbol symbol = new ExtractedSymbol(
            identity, name, "PROPERTY", source.toString(), owner, name, descriptor, identifier.getText(),
            visibility(property), identifier.getTextRange().getStartOffset(), identifier.getTextRange().getEndOffset(),
            false, false, false,
            PsiTreeUtil.findChildOfType(property, KtCallableReferenceExpression.class) != null, "", false,
            isTopLevelDeclaration(property), sourceTopLevelDeclarationCount(property),
            property.getTextRange().getStartOffset(), property.getTextRange().getEndOffset(), -1, -1, false,
            property.getReceiverTypeReference() != null, false, false, false, false,
            delegated, delegated && property.isVar(), false, false,
            plainPropertyKind(property)
        );
        symbol.topLevelConstant = field != null && isTopLevelDeclaration(property) &&
            property.hasModifier(KtTokens.CONST_KEYWORD) && field.staticConstant;
        KtExpression initializer = property.getInitializer();
        boolean topLevel = isTopLevelDeclaration(property);
        symbol.safeDeleteMemberProperty = privateMemberProperty;
        if (topLevel || privateMemberProperty) {
            symbol.safeDeleteEndOffset = deletionEnd(property);
        }
        symbol.safeDeleteConstantInitializer =
            (topLevel && isPlainInitializedProperty(property) && "PRIVATE".equals(visibility(property)) ||
                privateMemberProperty) && initializer != null &&
            initializer.getTextLength() <= 256 &&
            (isNonThrowingConstant(initializer, descriptor) ||
                ("I".equals(descriptor) && evaluateIntConstant(initializer) != null));
        if (delegated && field != null && !property.isVar() && "PRIVATE".equals(visibility(property)) &&
            "Lkotlin/Lazy;".equals(field.descriptor)) {
            symbol.standardLazyDelegate = provesStandardLazyDelegate(property, outputDirectory, symbol, field);
        }
        result.add(symbol);
    }

    private static String outlineComputedPropertyDescriptor(
        KtProperty property,
        Path source,
        Path outputDirectory,
        String owner,
        Map<String, KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature> signatures,
        Map<String, List<JvmMethod>> methods
    ) {
        String key = KotlinCompilerCallableSignatureExtractor.declarationKey(
            source, property.getNameIdentifier().getTextRange().getStartOffset());
        KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature signature = signatures.get(key);
        if (signature == null || !signature.kind().equals("PROPERTY") || !signature.owner().equals(owner) ||
            !signature.sourceName().equals(property.getName()) || !signature.descriptor().startsWith("()")) return null;
        if (methods.computeIfAbsent(owner, binaryOwner -> readMethods(outputDirectory, binaryOwner)).stream()
            .noneMatch(method -> !method.synthetic && method.name.equals(signature.jvmName()) &&
                method.descriptor.equals(signature.descriptor()))) return null;
        return signature.descriptor().substring(2);
    }

    private static int integerExpressionParameterReads(KtNamedFunction function, KtExpression body, String descriptor) {
        List<KtParameter> parameters = function.getValueParameters();
        if (!(function.getParent() instanceof KtFile) || function.getModifierList() == null ||
            !"private".equals(function.getModifierList().getText()) || function.hasBlockBody() || body == null ||
            body.getTextLength() > 256 || body.getText().contains("\n") || !function.getTypeParameters().isEmpty() ||
            function.getReceiverTypeReference() != null || !function.getContextReceivers().isEmpty() ||
            parameters.isEmpty() || parameters.size() > 16 || !descriptor.equals("(" + String.join("", java.util.Collections.nCopies(parameters.size(), "I")) + ")I")) {
            return -1;
        }
        Set<String> names = new HashSet<>();
        for (KtParameter parameter : parameters) {
            org.jetbrains.kotlin.com.intellij.psi.PsiElement identifier = parameter.getNameIdentifier();
            if (parameter.hasDefaultValue() || parameter.getModifierList() != null || identifier == null ||
                !JVM_SEGMENT.matcher(identifier.getText()).matches() || !names.add(identifier.getText())) return -1;
        }
        return countIntegerParameterReads(body, names);
    }

    private static int countIntegerParameterReads(KtExpression expression, Set<String> parameters) {
        if (expression instanceof KtNameReferenceExpression) {
            return parameters.contains(expression.getText()) ? 1 : -1;
        }
        if (expression instanceof KtConstantExpression) {
            return expression.getText().matches("[0-9][0-9_]*") ? 0 : -1;
        }
        if (expression instanceof KtParenthesizedExpression) {
            return countIntegerParameterReads(((KtParenthesizedExpression) expression).getExpression(), parameters);
        }
        if (expression instanceof KtPrefixExpression) {
            KtPrefixExpression prefix = (KtPrefixExpression) expression;
            org.jetbrains.kotlin.com.intellij.psi.tree.IElementType operation = prefix.getOperationToken();
            if (operation == KtTokens.PLUS || operation == KtTokens.MINUS) {
                return countIntegerParameterReads(prefix.getBaseExpression(), parameters);
            }
        }
        if (expression instanceof KtBinaryExpression) {
            KtBinaryExpression binary = (KtBinaryExpression) expression;
            org.jetbrains.kotlin.com.intellij.psi.tree.IElementType operation = binary.getOperationToken();
            if (operation == KtTokens.PLUS || operation == KtTokens.MINUS || operation == KtTokens.MUL) {
                int left = countIntegerParameterReads(binary.getLeft(), parameters);
                int right = countIntegerParameterReads(binary.getRight(), parameters);
                return left < 0 || right < 0 ? -1 : left + right;
            }
        }
        return -1;
    }

    private static boolean nonThrowingSignatureDefault(KtParameter parameter, KtExpression expression) {
        return parameter.getTypeReference() != null &&
            nonThrowingSignatureConstant(parameter.getTypeReference().getText(), expression);
    }

    static boolean nonThrowingSignatureConstant(String type, KtExpression expression) {
        if (expression.getTextLength() > 256) return false;
        if ("Int".equals(type) && countIntegerParameterReads(expression, java.util.Collections.emptySet()) == 0) {
            return true;
        }
        if ("String".equals(type)) return isNonThrowingConstant(expression, "Ljava/lang/String;");
        if ("Boolean".equals(type)) return isNonThrowingConstant(expression, "Z");
        if ("Char".equals(type)) return isNonThrowingConstant(expression, "C");
        if (!type.matches("Byte|Short|Int|Long|Float|Double")) return false;
        while (expression instanceof KtParenthesizedExpression) {
            expression = ((KtParenthesizedExpression) expression).getExpression();
        }
        if (expression instanceof KtPrefixExpression) {
            KtPrefixExpression prefix = (KtPrefixExpression) expression;
            if (prefix.getOperationToken() != KtTokens.MINUS && prefix.getOperationToken() != KtTokens.PLUS) return false;
            expression = prefix.getBaseExpression();
        }
        return expression instanceof KtConstantExpression && !expression.getText().isEmpty() &&
            Character.isDigit(expression.getText().charAt(0));
    }

    private static boolean isNonThrowingConstant(KtExpression expression, String descriptor) {
        if (expression instanceof KtParenthesizedExpression) {
            return isNonThrowingConstant(((KtParenthesizedExpression) expression).getExpression(), descriptor);
        }
        if (expression instanceof KtConstantExpression) {
            return "null".equals(expression.getText())
                ? descriptor.startsWith("L") || descriptor.startsWith("[")
                : descriptor.length() == 1 && "BCDFIJSZ".contains(descriptor);
        }
        if ("Ljava/lang/String;".equals(descriptor) && expression instanceof KtStringTemplateExpression) {
            return !((KtStringTemplateExpression) expression).hasInterpolation();
        }
        if (!"I".equals(descriptor)) return false;
        if (expression instanceof KtPrefixExpression) {
            KtPrefixExpression prefix = (KtPrefixExpression) expression;
            return (prefix.getOperationToken() == KtTokens.PLUS || prefix.getOperationToken() == KtTokens.MINUS) &&
                isNonThrowingConstant(prefix.getBaseExpression(), descriptor);
        }
        if (expression instanceof KtBinaryExpression) {
            KtBinaryExpression binary = (KtBinaryExpression) expression;
            return (binary.getOperationToken() == KtTokens.PLUS || binary.getOperationToken() == KtTokens.MINUS ||
                binary.getOperationToken() == KtTokens.MUL) && isNonThrowingConstant(binary.getLeft(), descriptor) &&
                isNonThrowingConstant(binary.getRight(), descriptor);
        }
        return false;
    }

    private static Integer evaluateIntConstant(KtExpression expression) {
        if (expression instanceof KtConstantExpression) return intLiteral(expression.getText());
        if (expression instanceof KtParenthesizedExpression) {
            return evaluateIntConstant(((KtParenthesizedExpression) expression).getExpression());
        }
        if (expression instanceof KtPrefixExpression) {
            KtPrefixExpression prefix = (KtPrefixExpression) expression;
            IElementType operation = prefix.getOperationToken();
            if (operation != KtTokens.PLUS && operation != KtTokens.MINUS) return null;
            Integer operand = evaluateIntConstant(prefix.getBaseExpression());
            if (operand == null) return null;
            return operation == KtTokens.MINUS ? -operand : operand;
        }
        if (!(expression instanceof KtBinaryExpression)) return null;
        KtBinaryExpression binary = (KtBinaryExpression) expression;
        IElementType operation = binary.getOperationToken();
        Integer left = evaluateIntConstant(binary.getLeft());
        Integer right = evaluateIntConstant(binary.getRight());
        if (left == null || right == null) return null;
        if (operation == KtTokens.PLUS) return left + right;
        if (operation == KtTokens.MINUS) return left - right;
        if (operation == KtTokens.MUL) return left * right;
        if (right == 0) return null;
        if (operation == KtTokens.DIV) return left / right;
        if (operation == KtTokens.PERC) return left % right;
        return null;
    }

    private static Integer intLiteral(String text) {
        int base = 10;
        String digits = text;
        if (text.startsWith("0x") || text.startsWith("0X")) {
            base = 16;
            digits = text.substring(2);
            if (!digits.matches("[0-9a-fA-F_]+")) return null;
        } else if (text.startsWith("0b") || text.startsWith("0B")) {
            base = 2;
            digits = text.substring(2);
            if (!digits.matches("[01_]+")) return null;
        } else if (!digits.matches("[0-9_]+")) {
            return null;
        }
        try {
            return Integer.parseInt(digits.replace("_", ""), base);
        } catch (NumberFormatException outsideIntRange) {
            return null;
        }
    }

    private static boolean provesStandardLazyDelegate(KtProperty property, Path output, ExtractedSymbol symbol, JvmField delegate) {
        ClassNode binary = readClassNode(output, symbol.owner());
        if (binary == null) return false;
        boolean topLevel = isTopLevelDeclaration(property);
        int storeOpcode = topLevel ? Opcodes.PUTSTATIC : Opcodes.PUTFIELD;
        boolean initialized = false;
        for (MethodNode method : binary.methods) {
            for (AbstractInsnNode instruction : method.instructions) {
                if (!matchesField(instruction, binary, delegate, storeOpcode)) continue;
                if (!method.name.equals(topLevel ? "<clinit>" : "<init>") ||
                    !(instruction.getPrevious() instanceof MethodInsnNode)) return false;
                MethodInsnNode factory = (MethodInsnNode) instruction.getPrevious();
                if (factory.getOpcode() != Opcodes.INVOKESTATIC || !"kotlin/LazyKt".equals(factory.owner) ||
                    !"lazy".equals(factory.name) ||
                    !("(Lkotlin/jvm/functions/Function0;)Lkotlin/Lazy;".equals(factory.desc) ||
                        "(Lkotlin/LazyThreadSafetyMode;Lkotlin/jvm/functions/Function0;)Lkotlin/Lazy;".equals(factory.desc) ||
                        "(Ljava/lang/Object;Lkotlin/jvm/functions/Function0;)Lkotlin/Lazy;".equals(factory.desc))) return false;
                initialized = true;
            }
        }
        MethodNode getter = delegatedAccessor(binary, JvmAbi.getterName(symbol.name()), topLevel,
            ("()" + symbol.descriptor())::equals);
        if (!initialized || getter == null || (getter.access & Opcodes.ACC_PRIVATE) == 0) return false;

        // Inlined Lazy.getValue must load this exact field and call the no-argument
        // Lazy interface method. The getter may then cast or unbox the result.
        int lazyCalls = 0;
        int delegateReads = 0;
        int readOpcode = topLevel ? Opcodes.GETSTATIC : Opcodes.GETFIELD;
        for (AbstractInsnNode instruction : getter.instructions) {
            if (matchesField(instruction, binary, delegate, readOpcode)) {
                if (++delegateReads != 1 || lazyCalls != 0) return false;
                continue;
            }
            if (instruction instanceof MethodInsnNode) {
                MethodInsnNode call = (MethodInsnNode) instruction;
                if (call.getOpcode() == Opcodes.INVOKEINTERFACE && "kotlin/Lazy".equals(call.owner) &&
                    "getValue".equals(call.name) && "()Ljava/lang/Object;".equals(call.desc)) {
                    if (++lazyCalls != 1 || delegateReads != 1) return false;
                } else if (lazyCalls != 1 || !isLazyResultUnbox(call, symbol.descriptor())) return false;
                continue;
            }
            switch (instruction.getOpcode()) {
                case -1:
                case Opcodes.ALOAD:
                case Opcodes.ASTORE:
                case Opcodes.CHECKCAST:
                case Opcodes.IRETURN:
                case Opcodes.LRETURN:
                case Opcodes.FRETURN:
                case Opcodes.DRETURN:
                case Opcodes.ARETURN:
                    break;
                default:
                    return false;
            }
        }
        return lazyCalls == 1 && delegateReads == 1;
    }

    private static boolean matchesField(AbstractInsnNode instruction, ClassNode binary, JvmField delegate, int opcode) {
        if (!(instruction instanceof FieldInsnNode) || instruction.getOpcode() != opcode) return false;
        FieldInsnNode field = (FieldInsnNode) instruction;
        return binary.name.equals(field.owner) && delegate.name.equals(field.name) && delegate.descriptor.equals(field.desc);
    }

    private static boolean isLazyResultUnbox(MethodInsnNode call, String descriptor) {
        if (call.getOpcode() != Opcodes.INVOKEVIRTUAL || !("()" + descriptor).equals(call.desc)) return false;
        switch (descriptor) {
            case "Z": return "java/lang/Boolean".equals(call.owner) && "booleanValue".equals(call.name);
            case "C": return "java/lang/Character".equals(call.owner) && "charValue".equals(call.name);
            case "B": return "java/lang/Number".equals(call.owner) && "byteValue".equals(call.name);
            case "S": return "java/lang/Number".equals(call.owner) && "shortValue".equals(call.name);
            case "I": return "java/lang/Number".equals(call.owner) && "intValue".equals(call.name);
            case "J": return "java/lang/Number".equals(call.owner) && "longValue".equals(call.name);
            case "F": return "java/lang/Number".equals(call.owner) && "floatValue".equals(call.name);
            case "D": return "java/lang/Number".equals(call.owner) && "doubleValue".equals(call.name);
            default: return false;
        }
    }

    private static String delegatedPropertyDescriptor(
        KtProperty property, Path output, String owner, String propertyName, JvmField delegate
    ) {
        if (property.getReceiverTypeReference() != null || property.getGetter() != null ||
            property.getSetter() != null || !property.getAnnotationEntries().isEmpty()) return null;
        boolean topLevel = isTopLevelDeclaration(property);
        boolean objectMember = isDelegatedObjectMember(property);
        if (!topLevel && !objectMember && !isDelegatedClassMember(property)) return null;
        ClassNode binary = readClassNode(output, owner);
        boolean staticField = topLevel || objectMember;
        if (binary == null || binary.fields.stream().noneMatch(field ->
            field.name.equals(delegate.name) && field.desc.equals(delegate.descriptor) &&
                ((field.access & Opcodes.ACC_STATIC) != 0) == staticField)) return null;
        int fieldRead = staticField ? Opcodes.GETSTATIC : Opcodes.GETFIELD;
        String getterName = JvmAbi.getterName(propertyName);
        MethodNode getter = delegatedAccessor(binary, getterName, topLevel,
            descriptor -> descriptor.startsWith("()") && !descriptor.equals("()V"));
        if (!readsDelegate(binary, getter, delegate, fieldRead)) return null;
        String descriptor = getter.desc.substring(2);
        if (property.isVar()) {
            MethodNode setter = delegatedAccessor(binary, JvmAbi.setterName(propertyName), topLevel,
                ("(" + descriptor + ")V")::equals);
            if (!readsDelegate(binary, setter, delegate, fieldRead)) return null;
        }
        return descriptor;
    }

    private static boolean isDelegatedClassMember(KtProperty property) {
        if (!(property.getParent() instanceof KtClassBody)) return false;
        org.jetbrains.kotlin.com.intellij.psi.PsiElement parent = property.getParent().getParent();
        if (!(parent instanceof KtClass)) return false;
        KtClass klass = (KtClass) parent;
        return isTopLevelDeclaration(klass) && "CLASS".equals(kind(klass)) &&
            !property.hasModifier(KtTokens.OVERRIDE_KEYWORD);
    }

    private static boolean isDelegatedObjectMember(KtProperty property) {
        if (!(property.getParent() instanceof KtClassBody) ||
            !(property.getParent().getParent() instanceof KtObjectDeclaration)) return false;
        KtObjectDeclaration object = (KtObjectDeclaration) property.getParent().getParent();
        return object.getName() != null && !object.isCompanion() && !property.hasModifier(KtTokens.OVERRIDE_KEYWORD);
    }

    private static MethodNode delegatedAccessor(
        ClassNode binary, String name, boolean isStatic, java.util.function.Predicate<String> acceptsDescriptor
    ) {
        MethodNode accessor = null;
        for (MethodNode method : binary.methods) {
            if (!name.equals(method.name) || !acceptsDescriptor.test(method.desc) ||
                ((method.access & Opcodes.ACC_STATIC) != 0) != isStatic ||
                (method.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0) continue;
            if (accessor != null) return null;
            accessor = method;
        }
        return accessor;
    }

    private static boolean readsDelegate(ClassNode binary, MethodNode accessor, JvmField delegate, int fieldRead) {
        if (accessor == null) return false;
        for (AbstractInsnNode instruction : accessor.instructions) {
            if (instruction instanceof FieldInsnNode && instruction.getOpcode() == fieldRead) {
                FieldInsnNode field = (FieldInsnNode) instruction;
                if (binary.name.equals(field.owner) && delegate.name.equals(field.name) &&
                    delegate.descriptor.equals(field.desc)) return true;
            }
        }
        return false;
    }

    static boolean hasLocalOrAnonymousOwner(PsiElement declaration) {
        for (PsiElement scope = declaration; scope != null && !(scope instanceof KtFile); scope = scope.getParent()) {
            if (!(scope instanceof KtClassOrObject)) continue;
            KtClassOrObject owner = (KtClassOrObject) scope;
            if (owner.isLocal() || owner instanceof KtObjectDeclaration && ((KtObjectDeclaration) owner).isObjectLiteral()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSafeDeleteMember(KtDeclaration declaration) {
        PsiElement container = declaration.getParent();
        while (container instanceof KtClassBody && container.getParent() instanceof KtClassOrObject) {
            KtClassOrObject owner = (KtClassOrObject) container.getParent();
            ClassId id = owner.getClassId();
            if (owner.getName() == null || id == null || id.isLocal()) return false;
            if (owner instanceof KtObjectDeclaration && ((KtObjectDeclaration) owner).isCompanion() &&
                safeDeleteCompanionClass((KtObjectDeclaration) owner) == null) return false;
            if (owner instanceof KtClass && !isOrdinarySafeDeleteClass((KtClass) owner)) return false;
            if (isTopLevelDeclaration(owner)) return true;
            container = owner.getParent();
        }
        return false;
    }

    private static boolean isOrdinarySafeDeleteClass(KtClass owner) {
        return !owner.isInterface() && !owner.isAnnotation() && !owner.isEnum() &&
            !owner.hasModifier(KtTokens.DATA_KEYWORD) &&
            !owner.hasModifier(KtTokens.SEALED_KEYWORD) && !owner.hasModifier(KtTokens.VALUE_KEYWORD);
    }

    private static KtClass safeDeleteCompanionClass(KtDeclaration declaration) {
        PsiElement container = declaration.getParent();
        if (!(container instanceof KtClassBody) || !(container.getParent() instanceof KtObjectDeclaration)) return null;
        return safeDeleteCompanionClass((KtObjectDeclaration) container.getParent());
    }

    private static KtClass safeDeleteCompanionClass(KtObjectDeclaration object) {
        PsiElement parent = object.getParent();
        if (!object.isCompanion() || !(parent instanceof KtClassBody) || !(parent.getParent() instanceof KtClass)) return null;
        KtClass enclosing = (KtClass) parent.getParent();
        return enclosing.getClassId() != null && isOrdinarySafeDeleteClass(enclosing) ? enclosing : null;
    }

    private static boolean isPlainInitializedProperty(KtProperty property) {
        return property.hasInitializer() && property.getGetter() == null && property.getSetter() == null &&
            property.getReceiverTypeReference() == null && !property.hasModifier(KtTokens.CONST_KEYWORD) &&
            property.getAnnotationEntries().isEmpty();
    }

    private static PlainPropertyKind plainPropertyKind(KtProperty property) {
        if (!isPlainInitializedProperty(property)) return PlainPropertyKind.NONE;
        if (isTopLevelDeclaration(property)) return property.isVar() ? PlainPropertyKind.MUTABLE_TOP_LEVEL : PlainPropertyKind.TOP_LEVEL;
        if (!(property.getParent() instanceof KtClassBody)) return PlainPropertyKind.NONE;
        org.jetbrains.kotlin.com.intellij.psi.PsiElement owner = property.getParent().getParent();
        boolean ownedClass = owner instanceof KtClass && isTopLevelDeclaration((KtClass) owner);
        boolean ownedObject = Boolean.getBoolean("refactorkit.kotlin.objectAliasNavigation") &&
            owner instanceof KtObjectDeclaration && ((KtObjectDeclaration) owner).getClassId() != null &&
            !((KtObjectDeclaration) owner).getClassId().isLocal();
        if ((!ownedClass && !ownedObject) || property.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return PlainPropertyKind.NONE;
        return property.isVar() ? PlainPropertyKind.MUTABLE_MEMBER : PlainPropertyKind.MEMBER;
    }

    static Map<String, String> verifiedJvmStaticBridgeOwners(List<ExtractedSymbol> symbols, Path outputDirectory) {
        Map<String, ExtractedSymbol> companions = new HashMap<>();
        for (ExtractedSymbol symbol : symbols) {
            if (symbol.isCompanion()) companions.put(symbol.owner(), symbol);
        }
        Map<String, ClassNode> classes = new HashMap<>();
        Map<String, String> owners = new HashMap<>();
        String suffix = "$Companion";
        for (ExtractedSymbol function : symbols) {
            String owner = function.owner();
            ExtractedSymbol companion = companions.get(owner);
            if (!"FUNCTION".equals(function.kind()) ||
                !("(I)I".equals(function.descriptor()) || "(J)I".equals(function.descriptor()) ||
                    "(Ljava/lang/String;)I".equals(function.descriptor())) ||
                !"PUBLIC".equals(function.visibility()) || !function.name().equals(function.jvmName()) ||
                !owner.endsWith(suffix) || companion == null || !companion.path().equals(function.path())) continue;
            String outer = owner.substring(0, owner.length() - suffix.length());
            ClassNode targetClass = classes.computeIfAbsent(owner, key -> readClassNode(outputDirectory, key));
            MethodNode target = uniqueMethod(targetClass, function);
            if (target == null || (target.access & Opcodes.ACC_PUBLIC) == 0 ||
                (target.access & Opcodes.ACC_STATIC) != 0 || target.visibleAnnotations == null ||
                target.visibleAnnotations.stream().noneMatch(annotation -> "Lkotlin/jvm/JvmStatic;".equals(annotation.desc))) continue;
            ClassNode outerClass = classes.computeIfAbsent(outer, key -> readClassNode(outputDirectory, key));
            MethodNode bridge = uniqueMethod(outerClass, function);
            if (bridge != null && forwardsToCompanion(bridge, outerClass.name, targetClass.name, function)) {
                owners.put(function.identity(), outer);
            }
        }
        return owners;
    }

    private static ClassNode readClassNode(Path outputDirectory, String owner) {
        String internalName = owner.replace('.', '/');
        Path file = outputDirectory.resolve(internalName + ".class").normalize();
        try {
            if (!file.startsWith(outputDirectory) || Files.isSymbolicLink(file) ||
                !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                Files.size(file) > MAX_CLASS_FILE_BYTES) return null;
            ClassReader reader = new ClassReader(Files.readAllBytes(file));
            if (!internalName.equals(reader.getClassName())) return null;
            ClassNode node = new ClassNode(Opcodes.ASM9);
            reader.accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return node.methods.size() <= MAX_METHODS_PER_OWNER ? node : null;
        } catch (java.io.IOException | IllegalArgumentException failure) {
            return null;
        }
    }

    private static MethodNode uniqueMethod(ClassNode owner, ExtractedSymbol function) {
        if (owner == null) return null;
        MethodNode found = null;
        for (MethodNode method : owner.methods) {
            if (!function.jvmName().equals(method.name) || !function.descriptor().equals(method.desc)) continue;
            if (found != null) return null;
            found = method;
        }
        return found;
    }

    private static boolean forwardsToCompanion(
        MethodNode bridge, String outer, String companion, ExtractedSymbol function
    ) {
        int required = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC;
        if ((bridge.access & required) != required ||
            (bridge.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0 ||
            !bridge.tryCatchBlocks.isEmpty()) return false;
        AbstractInsnNode[] code = Arrays.stream(bridge.instructions.toArray()).filter(it -> it.getOpcode() >= 0)
            .toArray(AbstractInsnNode[]::new);
        final int argumentLoad;
        switch (function.descriptor()) {
            case "(J)I":
                argumentLoad = Opcodes.LLOAD;
                break;
            case "(Ljava/lang/String;)I":
                argumentLoad = Opcodes.ALOAD;
                break;
            default:
                argumentLoad = Opcodes.ILOAD;
        }
        if (code.length != 4 || !(code[0] instanceof FieldInsnNode) || code[0].getOpcode() != Opcodes.GETSTATIC ||
            !(code[1] instanceof VarInsnNode) || code[1].getOpcode() != argumentLoad ||
            !(code[2] instanceof MethodInsnNode) || code[2].getOpcode() != Opcodes.INVOKEVIRTUAL ||
            code[3].getOpcode() != Opcodes.IRETURN) return false;
        FieldInsnNode receiver = (FieldInsnNode) code[0];
        MethodInsnNode invocation = (MethodInsnNode) code[2];
        return outer.equals(receiver.owner) && "Companion".equals(receiver.name) && ("L" + companion + ";").equals(receiver.desc) &&
            ((VarInsnNode) code[1]).var == 0 && !invocation.itf && companion.equals(invocation.owner) &&
            function.jvmName().equals(invocation.name) && function.descriptor().equals(invocation.desc);
    }

    private static List<JvmField> readFields(Path outputDirectory, String owner) {
        Path classFile = outputDirectory.resolve(owner.replace('.', '/') + ".class").normalize();
        try {
            if (!classFile.startsWith(outputDirectory) || Files.isSymbolicLink(classFile) ||
                !Files.isRegularFile(classFile, java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                Files.size(classFile) > MAX_CLASS_FILE_BYTES) {
                throw new SymbolExtractionException("kotlin.symbolBinaryEvidenceMissing");
            }
            final List<JvmField> fields = new ArrayList<JvmField>();
            ClassReader reader = new ClassReader(Files.readAllBytes(classFile));
            if (!reader.getClassName().equals(owner.replace('.', '/'))) {
                throw new SymbolExtractionException("kotlin.symbolBinaryEvidenceMissing");
            }
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override public org.jetbrains.org.objectweb.asm.FieldVisitor visitField(
                    int access, String name, String descriptor, String signature, Object value
                ) {
                    if ((access & Opcodes.ACC_SYNTHETIC) == 0) {
                        int constantFlags = Opcodes.ACC_STATIC | Opcodes.ACC_FINAL;
                        int privateStaticFlags = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC;
                        fields.add(new JvmField(name, descriptor, value != null && (access & constantFlags) == constantFlags,
                            (access & privateStaticFlags) == privateStaticFlags));
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return fields;
        } catch (SymbolExtractionException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new SymbolExtractionException("kotlin.symbolBinaryEvidenceMissing");
        }
    }

    private static List<JvmMethod> readMethods(Path outputDirectory, String owner) {
        Path classFile = outputDirectory.resolve(owner.replace('.', '/') + ".class").normalize();
        try {
            if (!classFile.startsWith(outputDirectory) || Files.isSymbolicLink(classFile) ||
                !Files.isRegularFile(classFile, java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                Files.size(classFile) > MAX_CLASS_FILE_BYTES) {
                throw new SymbolExtractionException("kotlin.symbolBinaryEvidenceMissing");
            }
            final List<JvmMethod> methods = new ArrayList<JvmMethod>();
            ClassReader reader = new ClassReader(Files.readAllBytes(classFile));
            if (!reader.getClassName().equals(owner.replace('.', '/'))) {
                throw new SymbolExtractionException("kotlin.symbolBinaryEvidenceMissing");
            }
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions
                ) {
                    if (!"<clinit>".equals(name) && (access & Opcodes.ACC_BRIDGE) == 0) {
                        if (methods.size() >= MAX_METHODS_PER_OWNER) {
                            throw new SymbolExtractionException("kotlin.symbolCallableEvidenceLimitExceeded");
                        }
                        methods.add(new JvmMethod(name, descriptor, (access & Opcodes.ACC_SYNTHETIC) != 0));
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return methods;
        } catch (SymbolExtractionException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new SymbolExtractionException("kotlin.symbolBinaryEvidenceMissing");
        }
    }

    private static String binaryOwner(String internalName) {
        String owner = internalName.replace('/', '.');
        if (owner.length() > 2048 || !JVM_BINARY_NAME.matcher(owner).matches()) {
            throw new SymbolExtractionException("kotlin.symbolJvmNameUnsupported");
        }
        return owner;
    }

    private static String binaryName(ClassId classId) {
        List<String> segments = new ArrayList<String>();
        for (Name segment : classId.getPackageFqName().pathSegments()) {
            String value = segment.asString();
            if (!JVM_SEGMENT.matcher(value).matches()) throw new SymbolExtractionException("kotlin.symbolJvmNameUnsupported");
            segments.add(value);
        }
        StringBuilder relative = new StringBuilder();
        for (Name segment : classId.getRelativeClassName().pathSegments()) {
            String value = segment.asString();
            if (!JVM_SEGMENT.matcher(value).matches()) throw new SymbolExtractionException("kotlin.symbolJvmNameUnsupported");
            if (relative.length() > 0) relative.append('$');
            relative.append(value);
        }
        if (relative.length() == 0) throw new SymbolExtractionException("kotlin.symbolIdentityUnavailable");
        return (segments.isEmpty() ? "" : String.join(".", segments) + ".") + relative;
    }

    private static String visibility(org.jetbrains.kotlin.psi.KtModifierListOwner declaration) {
        if (declaration.hasModifier(KtTokens.PRIVATE_KEYWORD)) return "PRIVATE";
        if (declaration.hasModifier(KtTokens.PROTECTED_KEYWORD)) return "PROTECTED";
        if (declaration.hasModifier(KtTokens.INTERNAL_KEYWORD)) return "INTERNAL";
        return "PUBLIC";
    }

    private static boolean isTopLevelDeclaration(KtDeclaration declaration) {
        return declaration.getParent() instanceof KtFile;
    }

    private static int sourceTopLevelDeclarationCount(KtDeclaration declaration) {
        return declaration.getContainingKtFile().getDeclarations().size();
    }

    private static boolean isMovePlainFunction(KtNamedFunction function) {
        if (!(function.getParent() instanceof KtFile) || function.getReceiverTypeReference() != null ||
            !function.getContextReceivers().isEmpty() || !function.getTypeParameters().isEmpty() ||
            !function.getAnnotationEntries().isEmpty() ||
            !function.getContainingKtFile().getAnnotationEntries().isEmpty()) {
            return false;
        }
        for (KtParameter parameter : function.getValueParameters()) {
            if (parameter.hasDefaultValue() || !parameter.getAnnotationEntries().isEmpty() ||
                parameter.getModifierList() != null) return false;
        }
        String modifiers = function.getModifierList() == null ? "" : function.getModifierList().getText().trim();
        return modifiers.isEmpty() || "public".equals(modifiers);
    }

    private static String kind(KtClassOrObject type) {
        if (!(type instanceof KtClass)) return "OBJECT";
        KtClass klass = (KtClass) type;
        if (klass.isAnnotation()) return "ANNOTATION";
        if (klass.isInterface()) return "INTERFACE";
        if (klass.isEnum()) return "ENUM";
        return "CLASS";
    }

    enum PlainPropertyKind { NONE, TOP_LEVEL, MEMBER, CONSTRUCTOR, MUTABLE_MEMBER, MUTABLE_CONSTRUCTOR, MUTABLE_TOP_LEVEL }

    static final class ExtractedSymbol {
        private final String identity;
        private final String name;
        private final String kind;
        private final String path;
        private final String owner;
        private final String jvmName;
        private final String descriptor;
        private final String selectionText;
        private final String visibility;
        private final int startOffset;
        private final int endOffset;
        private final boolean companion;
        private final boolean topLevelFunction;
        private final boolean movePlainFunction;
        private final boolean containsCallableReference;
        private final String overrideFamilyId;
        private final boolean hierarchyMember;
        private final boolean topLevelDeclaration;
        private final int sourceTopLevelDeclarationCount;
        private final int declarationStartOffset;
        private final int declarationEndOffset;
        private final int bodyStartOffset;
        private final int bodyEndOffset;
        private final boolean simpleIntegerExpressionBody;
        private final boolean extensionReceiver;
        private final boolean suspendFunction;
        private final boolean dataClass;
        private final boolean sealedClass;
        private final boolean valueClass;
        private final boolean delegatedProperty;
        private boolean standardLazyDelegate;
        private boolean safeDeleteConstantInitializer;
        private boolean safeDeleteMemberProperty;
        private int safeDeleteEndOffset = -1;
        private int[] safeDeleteKDocOffsets;
        private int safeDeleteExtensionHeaderOffset = -1;
        private boolean topLevelConstant;
        private int integerExpressionParameterReads = -1;
        private int[] parameterSyntax;
        private String inferredIntegerReturnType;
        String inferredIntegerReturnType() { return inferredIntegerReturnType; }
        void setInferredIntegerReturnType(String type) { inferredIntegerReturnType = type; }

        private java.util.List<int[]> blockReturnValues;

        java.util.List<int[]> blockReturnValues() { return blockReturnValues; }
        void setBlockReturnValues(java.util.List<int[]> values) { blockReturnValues = values; }

        int[] parameterSyntax() {
            return parameterSyntax;
        }
        private final boolean mutableDelegatedProperty;
        private final boolean jvmNameEffect;
        private boolean mangledInternalMember;
        private final boolean externalHierarchyBoundary;
        private final PlainPropertyKind plainPropertyKind;

        ExtractedSymbol(
            String identity,
            String name,
            String kind,
            String path,
            String owner,
            String jvmName,
            String descriptor,
            String selectionText,
            String visibility,
            int startOffset,
            int endOffset
        ) {
            this(
                identity, name, kind, path, owner, jvmName, descriptor, selectionText,
                visibility, startOffset, endOffset, false, false, false, false, "", false, false, 0,
                startOffset, endOffset, -1, -1, false
            );
        }

        ExtractedSymbol(
            String identity,
            String name,
            String kind,
            String path,
            String owner,
            String jvmName,
            String descriptor,
            String selectionText,
            String visibility,
            int startOffset,
            int endOffset,
            boolean companion
        ) {
            this(
                identity, name, kind, path, owner, jvmName, descriptor, selectionText,
                visibility, startOffset, endOffset, companion, false, false, false, "", false, false, 0,
                startOffset, endOffset, -1, -1, false
            );
        }

        ExtractedSymbol(
            String identity,
            String name,
            String kind,
            String path,
            String owner,
            String jvmName,
            String descriptor,
            String selectionText,
            String visibility,
            int startOffset,
            int endOffset,
            boolean companion,
            boolean topLevelFunction,
            boolean movePlainFunction,
            boolean containsCallableReference,
            String overrideFamilyId,
            boolean hierarchyMember,
            boolean topLevelDeclaration,
            int sourceTopLevelDeclarationCount
        ) {
            this(
                identity, name, kind, path, owner, jvmName, descriptor, selectionText, visibility,
                startOffset, endOffset, companion, topLevelFunction, movePlainFunction,
                containsCallableReference, overrideFamilyId, hierarchyMember, topLevelDeclaration,
                sourceTopLevelDeclarationCount, startOffset, endOffset, -1, -1, false
            );
        }

        ExtractedSymbol(
            String identity,
            String name,
            String kind,
            String path,
            String owner,
            String jvmName,
            String descriptor,
            String selectionText,
            String visibility,
            int startOffset,
            int endOffset,
            boolean companion,
            boolean topLevelFunction,
            boolean movePlainFunction,
            boolean containsCallableReference,
            String overrideFamilyId,
            boolean hierarchyMember,
            boolean topLevelDeclaration,
            int sourceTopLevelDeclarationCount,
            int declarationStartOffset,
            int declarationEndOffset,
            int bodyStartOffset,
            int bodyEndOffset,
            boolean simpleIntegerExpressionBody
        ) {
            this(
                identity, name, kind, path, owner, jvmName, descriptor, selectionText, visibility,
                startOffset, endOffset, companion, topLevelFunction, movePlainFunction,
                containsCallableReference, overrideFamilyId, hierarchyMember, topLevelDeclaration,
                sourceTopLevelDeclarationCount, declarationStartOffset, declarationEndOffset,
                bodyStartOffset, bodyEndOffset, simpleIntegerExpressionBody,
                false, false, false, false, false, false, false, false, false, PlainPropertyKind.NONE
            );
        }

        ExtractedSymbol(
            String identity,
            String name,
            String kind,
            String path,
            String owner,
            String jvmName,
            String descriptor,
            String selectionText,
            String visibility,
            int startOffset,
            int endOffset,
            boolean companion,
            boolean topLevelFunction,
            boolean movePlainFunction,
            boolean containsCallableReference,
            String overrideFamilyId,
            boolean hierarchyMember,
            boolean topLevelDeclaration,
            int sourceTopLevelDeclarationCount,
            int declarationStartOffset,
            int declarationEndOffset,
            int bodyStartOffset,
            int bodyEndOffset,
            boolean simpleIntegerExpressionBody,
            boolean extensionReceiver,
            boolean suspendFunction,
            boolean dataClass,
            boolean sealedClass,
            boolean valueClass,
            boolean delegatedProperty,
            boolean mutableDelegatedProperty,
            boolean jvmNameEffect,
            boolean externalHierarchyBoundary,
            PlainPropertyKind plainPropertyKind
        ) {
            this.identity = identity;
            this.name = name;
            this.kind = kind;
            this.path = path;
            this.owner = owner;
            this.jvmName = jvmName;
            this.descriptor = descriptor;
            this.selectionText = selectionText;
            this.visibility = visibility;
            this.startOffset = startOffset;
            this.endOffset = endOffset;
            this.companion = companion;
            this.topLevelFunction = topLevelFunction;
            this.movePlainFunction = movePlainFunction;
            this.containsCallableReference = containsCallableReference;
            this.overrideFamilyId = overrideFamilyId;
            this.hierarchyMember = hierarchyMember;
            this.topLevelDeclaration = topLevelDeclaration;
            this.sourceTopLevelDeclarationCount = sourceTopLevelDeclarationCount;
            this.declarationStartOffset = declarationStartOffset;
            this.declarationEndOffset = declarationEndOffset;
            this.bodyStartOffset = bodyStartOffset;
            this.bodyEndOffset = bodyEndOffset;
            this.simpleIntegerExpressionBody = simpleIntegerExpressionBody;
            this.extensionReceiver = extensionReceiver;
            this.suspendFunction = suspendFunction;
            this.dataClass = dataClass;
            this.sealedClass = sealedClass;
            this.valueClass = valueClass;
            this.delegatedProperty = delegatedProperty;
            this.mutableDelegatedProperty = mutableDelegatedProperty;
            this.jvmNameEffect = jvmNameEffect;
            this.externalHierarchyBoundary = externalHierarchyBoundary;
            this.plainPropertyKind = plainPropertyKind;
        }

        String identity() { return identity; }
        String name() { return name; }
        String kind() { return kind; }
        String path() { return path; }
        String owner() { return owner; }
        String jvmName() { return jvmName; }
        String descriptor() { return descriptor; }
        String selectionText() { return selectionText; }
        String visibility() { return visibility; }
        int startOffset() { return startOffset; }
        int endOffset() { return endOffset; }
        boolean isCompanion() { return companion; }
        boolean isTopLevelFunction() { return topLevelFunction; }
        boolean isMovePlainFunction() { return movePlainFunction; }
        boolean containsCallableReference() { return containsCallableReference; }
        String overrideFamilyId() { return overrideFamilyId; }
        boolean isHierarchyMember() { return hierarchyMember; }
        boolean isTopLevelDeclaration() { return topLevelDeclaration; }
        int sourceTopLevelDeclarationCount() { return sourceTopLevelDeclarationCount; }
        int declarationStartOffset() { return declarationStartOffset; }
        int declarationEndOffset() { return declarationEndOffset; }
        int bodyStartOffset() { return bodyStartOffset; }
        int bodyEndOffset() { return bodyEndOffset; }
        boolean isSimpleIntegerExpressionBody() { return simpleIntegerExpressionBody; }
        boolean hasExtensionReceiver() { return extensionReceiver; }
        boolean isSuspendFunction() { return suspendFunction; }
        boolean isDataClass() { return dataClass; }
        boolean isSealedClass() { return sealedClass; }
        boolean isValueClass() { return valueClass; }
        boolean isDelegatedProperty() { return delegatedProperty; }
        boolean hasStandardLazyDelegate() { return standardLazyDelegate; }
        int getIntegerExpressionParameterReads() { return integerExpressionParameterReads; }
        boolean hasSafeDeleteConstantInitializer() { return safeDeleteConstantInitializer; }
        boolean isSafeDeleteMemberProperty() { return safeDeleteMemberProperty; }
        int safeDeleteEndOffset() { return safeDeleteEndOffset; }
        int[] safeDeleteKDocOffsets() { return safeDeleteKDocOffsets; }
        int safeDeleteExtensionHeaderOffset() { return safeDeleteExtensionHeaderOffset; }
        boolean isTopLevelConstant() { return topLevelConstant; }
        boolean isMutableDelegatedProperty() { return mutableDelegatedProperty; }
        boolean hasJvmNameEffect() { return jvmNameEffect; }
        boolean isMangledInternalMember() { return mangledInternalMember; }
        boolean hasExternalHierarchyBoundary() { return externalHierarchyBoundary; }
        PlainPropertyKind plainPropertyKind() { return plainPropertyKind; }
    }

    private static final class JvmField {
        private final String name;
        private final String descriptor;
        private final boolean staticConstant;

        private final boolean privateStatic;

        private JvmField(String name, String descriptor, boolean staticConstant, boolean privateStatic) {
            this.name = name;
            this.descriptor = descriptor;
            this.staticConstant = staticConstant;
            this.privateStatic = privateStatic;
        }
    }

    private static final class JvmMethod {
        private final String name;
        private final String descriptor;

        private final boolean synthetic;

        private JvmMethod(String name, String descriptor, boolean synthetic) {
            this.name = name;
            this.descriptor = descriptor;
            this.synthetic = synthetic;
        }
    }

    static final class SymbolExtractionException extends RuntimeException {
        SymbolExtractionException(String code) { super(code); }
    }
}
