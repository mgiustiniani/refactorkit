package org.refactorkit.kotlin.bridge;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import kotlin.jvm.functions.Function1;
import org.jetbrains.kotlin.fir.FirSession;
import org.jetbrains.kotlin.fir.backend.jvm.FirJvmTypeMapper;
import org.jetbrains.kotlin.fir.declarations.FirContextReceiver;
import org.jetbrains.kotlin.fir.declarations.FirDeclarationOrigin;
import org.jetbrains.kotlin.fir.declarations.FirFunction;
import org.jetbrains.kotlin.fir.declarations.FirProperty;
import org.jetbrains.kotlin.fir.declarations.FirReceiverParameter;
import org.jetbrains.kotlin.fir.declarations.FirValueParameter;
import org.jetbrains.kotlin.fir.java.declarations.FirJavaConstructor;
import org.jetbrains.kotlin.fir.java.declarations.FirJavaMethod;
import org.jetbrains.kotlin.fir.scopes.jvm.SignatureUtilsKt;
import org.jetbrains.kotlin.fir.types.ConeClassLikeType;
import org.jetbrains.kotlin.fir.types.ConeKotlinType;
import org.jetbrains.kotlin.fir.types.ConeNullability;
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef;
import org.jetbrains.kotlin.fir.types.FirTypeRef;
import org.jetbrains.kotlin.fir.types.FunctionalTypeUtilsKt;
import org.jetbrains.kotlin.load.kotlin.TypeMappingMode;
import org.jetbrains.org.objectweb.asm.Type;

/** Maps a FIR scope signature to the JVM descriptor used by both declarations and references. */
final class KotlinJvmDescriptors {
    private static final Set<String> NULLABLE_BOXED_TYPES = new HashSet<>(Arrays.asList(
        "kotlin.Boolean", "kotlin.Byte", "kotlin.Char", "kotlin.Short", "kotlin.Int",
        "kotlin.Long", "kotlin.Float", "kotlin.Double", "kotlin.Unit"
    ));
    private static final Function1<FirTypeRef, ConeKotlinType> RESOLVE = KotlinJvmDescriptors::resolvedType;

    private KotlinJvmDescriptors() {}

    static String method(FirFunction function, String name) {
        String signature = scopeSignature(function, name);
        if (signature == null || !signature.startsWith(name + "(")) return null;
        int argumentStart = name.length() + 1;
        int argumentEnd = signature.indexOf(')', argumentStart);
        if (argumentEnd < 0) return null;
        FirSession session = function.getModuleData().getSession();
        StringBuilder lowered = new StringBuilder(name).append('(');
        for (FirContextReceiver receiver : function.getContextReceivers()) {
            String descriptor = type(receiver.getTypeRef(), session);
            if (descriptor == null || descriptor.isEmpty()) return null;
            lowered.append(descriptor);
        }
        FirReceiverParameter extension = function.getReceiverParameter();
        if (extension != null) {
            String descriptor = type(extension.getTypeRef(), session);
            if (descriptor == null || descriptor.isEmpty()) return null;
            lowered.append(descriptor);
        }
        if (function.getStatus().isSuspend()) {
            return lowered.append(signature, argumentStart, argumentEnd)
                .append("Lkotlin/coroutines/Continuation;)Ljava/lang/Object;").toString();
        }
        return lowered.append(signature, argumentStart, signature.length()).toString();
    }

    private static String scopeSignature(FirFunction function, String name) {
        String signature = SignatureUtilsKt.computeJvmDescriptor(function, name, true, RESOLVE);
        if (signature == null) return null;
        // FIR scope signatures use a dot for a nested class segment.
        signature = signature.replace('.', '$');
        if (function instanceof FirJavaMethod || function instanceof FirJavaConstructor ||
            function.getOrigin() instanceof FirDeclarationOrigin.Enhancement) return signature;

        List<FirValueParameter> parameters = function.getValueParameters();
        boolean constructor = "<init>".equals(name);
        ConeKotlinType result = constructor ? null : resolvedType(function.getReturnTypeRef());
        FirSession session = function.getModuleData().getSession();
        if (!requiresBackendMapping(result, session) && parameters.stream().noneMatch(
            parameter -> requiresBackendMapping(resolvedType(parameter.getReturnTypeRef()), session))) return signature;

        Type existing = Type.getMethodType(signature.substring(name.length()));
        Type[] arguments = existing.getArgumentTypes();
        if (arguments.length != parameters.size()) return null;
        FirJvmTypeMapper mapper = new FirJvmTypeMapper(session);
        for (int index = 0; index < arguments.length; index++) {
            ConeKotlinType type = resolvedType(parameters.get(index).getReturnTypeRef());
            if (requiresBackendMapping(type, session)) arguments[index] = map(type, mapper);
        }
        Type returnType = requiresBackendMapping(result, session) ? map(result, mapper) : existing.getReturnType();
        return name + Type.getMethodDescriptor(returnType, arguments);
    }

    static String propertyGetter(FirProperty property) {
        FirSession session = property.getModuleData().getSession();
        StringBuilder descriptor = new StringBuilder("(");
        for (FirContextReceiver receiver : property.getContextReceivers()) {
            String type = type(receiver.getTypeRef(), session);
            if (type == null) return null;
            descriptor.append(type);
        }
        FirReceiverParameter extension = property.getReceiverParameter();
        if (extension != null) {
            String receiver = type(extension.getTypeRef(), session);
            if (receiver == null) return null;
            descriptor.append(receiver);
        }
        String result = type(property.getReturnTypeRef(), session);
        return result == null ? null : descriptor.append(')').append(result).toString();
    }

    static String type(FirTypeRef ref, FirSession session) {
        ConeKotlinType type = resolvedType(ref);
        if (type == null) return null;
        if (requiresBackendMapping(type, session)) return map(type, new FirJvmTypeMapper(session)).getDescriptor();
        String descriptor = SignatureUtilsKt.computeJvmDescriptorRepresentation(type, RESOLVE);
        return descriptor == null ? null : descriptor.replace('.', '$');
    }

    private static boolean requiresBackendMapping(ConeKotlinType type, FirSession session) {
        if (!(type instanceof ConeClassLikeType)) return false;
        String name = ((ConeClassLikeType) type).getLookupTag().getClassId().asSingleFqName().asString();
        // The JVM backend lowers suspend function values to runtime function interfaces.
        return FunctionalTypeUtilsKt.isSuspendOrKSuspendFunctionType(type, session)
            || name.equals("kotlin.Array")
            || (type.getNullability() == ConeNullability.NULLABLE && NULLABLE_BOXED_TYPES.contains(name));
    }

    private static Type map(ConeKotlinType type, FirJvmTypeMapper mapper) {
        return mapper.mapType(type, TypeMappingMode.DEFAULT, null, null);
    }

    private static ConeKotlinType resolvedType(FirTypeRef ref) {
        return ref instanceof FirResolvedTypeRef ? ((FirResolvedTypeRef) ref).getType() : null;
    }
}
