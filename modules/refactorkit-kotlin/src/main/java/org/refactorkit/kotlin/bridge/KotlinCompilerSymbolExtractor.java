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
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil;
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
    private static final Pattern JVM_SEGMENT = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern JVM_BINARY_NAME = Pattern.compile(
        "[A-Za-z_][A-Za-z0-9_]*(?:[.$][A-Za-z_][A-Za-z0-9_]*)*"
    );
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
                collectProperty(
                    (KtProperty) declaration, source, outputDirectory, callableOwner, identities, fields, result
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
                false, false, false, PlainPropertyKind.NONE
            ));
            if (type instanceof KtClass) {
                KtClass klass = (KtClass) type;
                KtPrimaryConstructor primary = klass.getPrimaryConstructor();
                if (primary != null) {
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
        JvmMethod verifiedMethod = verifyJvmMethod(outputDirectory, signature, methods);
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
        result.add(new ExtractedSymbol(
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
            false, false, false, false, !jvmName.equals(name), signature.hasExternalHierarchyBoundary(), PlainPropertyKind.NONE
        ));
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
            signature.overrideFamilyId(), signature.isHierarchyMember(), identities, result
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
        JvmMethod verifiedMethod = verifyJvmMethod(outputDirectory, signature, methods);
        String owner = signature.owner();
        String descriptor = verifiedMethod.descriptor;
        String identity = owner + "#<init>" + descriptor;
        if (!identities.add(identity)) throw new SymbolExtractionException("kotlin.symbolIdentityCollision");
        if (result.size() >= MAX_SYMBOLS) throw new SymbolExtractionException("kotlin.symbolLimitExceeded");
        String declaredVisibility = visibility(constructor);
        result.add(new ExtractedSymbol(
            identity, name, "CONSTRUCTOR", source.toString(), owner, "<init>", descriptor, identifier.getText(),
            declaredVisibility, identifier.getTextRange().getStartOffset(), identifier.getTextRange().getEndOffset()
        ));
        collectParameters(
            constructor.getValueParameters(), source, owner, "<init>", descriptor,
            declaredVisibility, "", false, identities, result
        );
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
            result.add(new ExtractedSymbol(
                parameterIdentity, parameterName, "PARAMETER", source.toString(), owner, jvmName,
                parameterDescriptor, parameterIdentifier.getText(), declaredVisibility,
                parameterIdentifier.getTextRange().getStartOffset(), parameterIdentifier.getTextRange().getEndOffset(),
                false, false, false, false, overrideFamilyId, hierarchyMember, false, 0
            ));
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
                false, false, false, false, false, false, false, false, plainPropertyKind
            ));
        }
    }

    private static JvmMethod verifyJvmMethod(
        Path outputDirectory,
        KotlinCompilerCallableSignatureExtractor.ExtractedCallableSignature signature,
        Map<String, List<JvmMethod>> methods
    ) {
        List<JvmMethod> ownerMethods = methods.get(signature.owner());
        if (ownerMethods == null) {
            ownerMethods = readMethods(outputDirectory, signature.owner());
            methods.put(signature.owner(), ownerMethods);
        }
        List<JvmMethod> exact = new ArrayList<JvmMethod>();
        for (JvmMethod method : ownerMethods) {
            if (method.name.equals(signature.jvmName()) && method.descriptor.equals(signature.descriptor())) {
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
        Set<String> identities,
        Map<String, List<JvmField>> fields,
        List<ExtractedSymbol> result
    ) {
        if (owner == null || property.isLocal()) return;
        if (property.hasDelegate()) {
            throw new SymbolExtractionException("kotlin.symbolDelegatedPropertyUnsupported");
        }
        String name = property.getName();
        org.jetbrains.kotlin.com.intellij.psi.PsiElement identifier = property.getNameIdentifier();
        if (name == null || identifier == null || !JVM_SEGMENT.matcher(name).matches()) return;
        List<JvmField> ownerFields = fields.get(owner);
        if (ownerFields == null) {
            ownerFields = readFields(outputDirectory, owner);
            fields.put(owner, ownerFields);
        }
        List<JvmField> matches = new ArrayList<JvmField>();
        for (JvmField field : ownerFields) if (field.name.equals(name)) matches.add(field);
        if (matches.size() != 1) return;
        String descriptor = matches.get(0).descriptor;
        String identity = owner + "#property:" + name + ":" + descriptor;
        if (!identities.add(identity)) throw new SymbolExtractionException("kotlin.symbolIdentityCollision");
        if (result.size() >= MAX_SYMBOLS) throw new SymbolExtractionException("kotlin.symbolLimitExceeded");
        result.add(new ExtractedSymbol(
            identity, name, "PROPERTY", source.toString(), owner, name, descriptor, identifier.getText(),
            visibility(property), identifier.getTextRange().getStartOffset(), identifier.getTextRange().getEndOffset(),
            false, false, false,
            PsiTreeUtil.findChildOfType(property, KtCallableReferenceExpression.class) != null, "", false,
            isTopLevelDeclaration(property), sourceTopLevelDeclarationCount(property),
            property.getTextRange().getStartOffset(), property.getTextRange().getEndOffset(), -1, -1, false,
            property.getReceiverTypeReference() != null, false, false, false, false,
            property.hasDelegate(), false, false,
            plainPropertyKind(property)
        ));
    }

    private static PlainPropertyKind plainPropertyKind(KtProperty property) {
        if (!property.hasInitializer() || property.getGetter() != null ||
            property.getSetter() != null || property.getReceiverTypeReference() != null ||
            property.hasModifier(KtTokens.CONST_KEYWORD) || !property.getAnnotationEntries().isEmpty()) {
            return PlainPropertyKind.NONE;
        }
        if (isTopLevelDeclaration(property)) return property.isVar() ? PlainPropertyKind.MUTABLE_TOP_LEVEL : PlainPropertyKind.TOP_LEVEL;
        if (!(property.getParent() instanceof KtClassBody)) return PlainPropertyKind.NONE;
        org.jetbrains.kotlin.com.intellij.psi.PsiElement owner = property.getParent().getParent();
        if (!(owner instanceof KtClass) || !isTopLevelDeclaration((KtClass) owner) ||
            property.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return PlainPropertyKind.NONE;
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
            ClassNode targetClass = classes.computeIfAbsent(owner, key -> readBridgeClass(outputDirectory, key));
            MethodNode target = uniqueMethod(targetClass, function);
            if (target == null || (target.access & Opcodes.ACC_PUBLIC) == 0 ||
                (target.access & Opcodes.ACC_STATIC) != 0 || target.visibleAnnotations == null ||
                target.visibleAnnotations.stream().noneMatch(annotation -> "Lkotlin/jvm/JvmStatic;".equals(annotation.desc))) continue;
            ClassNode outerClass = classes.computeIfAbsent(outer, key -> readBridgeClass(outputDirectory, key));
            MethodNode bridge = uniqueMethod(outerClass, function);
            if (bridge != null && forwardsToCompanion(bridge, outerClass.name, targetClass.name, function)) {
                owners.put(function.identity(), outer);
            }
        }
        return owners;
    }

    private static ClassNode readBridgeClass(Path outputDirectory, String owner) {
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
                    if ((access & Opcodes.ACC_SYNTHETIC) == 0) fields.add(new JvmField(name, descriptor));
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
                    if (!"<clinit>".equals(name) &&
                        (access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) == 0) {
                        if (methods.size() >= MAX_METHODS_PER_OWNER) {
                            throw new SymbolExtractionException("kotlin.symbolCallableEvidenceLimitExceeded");
                        }
                        methods.add(new JvmMethod(name, descriptor));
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
        private final boolean jvmNameEffect;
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
                false, false, false, false, false, false, false, false, PlainPropertyKind.NONE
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
        boolean hasJvmNameEffect() { return jvmNameEffect; }
        boolean hasExternalHierarchyBoundary() { return externalHierarchyBoundary; }
        PlainPropertyKind plainPropertyKind() { return plainPropertyKind; }
    }

    private static final class JvmField {
        private final String name;
        private final String descriptor;
        private JvmField(String name, String descriptor) { this.name = name; this.descriptor = descriptor; }
    }

    private static final class JvmMethod {
        private final String name;
        private final String descriptor;

        private JvmMethod(String name, String descriptor) {
            this.name = name;
            this.descriptor = descriptor;
        }
    }

    static final class SymbolExtractionException extends RuntimeException {
        SymbolExtractionException(String code) { super(code); }
    }
}
