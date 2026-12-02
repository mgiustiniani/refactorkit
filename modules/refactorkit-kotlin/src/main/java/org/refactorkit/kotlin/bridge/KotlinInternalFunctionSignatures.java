package org.refactorkit.kotlin.bridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import kotlin.Pair;
import org.jetbrains.kotlin.metadata.ProtoBuf;
import org.jetbrains.kotlin.metadata.deserialization.Flags;
import org.jetbrains.kotlin.metadata.deserialization.TypeTable;
import org.jetbrains.kotlin.metadata.jvm.deserialization.JvmMemberSignature;
import org.jetbrains.kotlin.metadata.jvm.deserialization.JvmNameResolver;
import org.jetbrains.kotlin.metadata.jvm.deserialization.JvmProtoBufUtil;
import org.jetbrains.org.objectweb.asm.ClassReader;
import org.jetbrains.org.objectweb.asm.Opcodes;
import org.jetbrains.org.objectweb.asm.tree.AnnotationNode;
import org.jetbrains.org.objectweb.asm.tree.ClassNode;

/** Joins one FIR internal member to the JVM method recorded in its compiler-produced class. */
final class KotlinInternalFunctionSignatures {
    private static final int MAX_CLASS_BYTES = 16 * 1024 * 1024;

    private KotlinInternalFunctionSignatures() {}

    static String fromOutput(Path output, String owner, String sourceName, String descriptor) {
        Path file = output.resolve(classEntry(owner)).normalize();
        if (!file.startsWith(output) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
        try (InputStream input = Files.newInputStream(file)) {
            return read(input, owner, sourceName, descriptor);
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }

    static String fromFriend(Path friend, String owner, String sourceName, String descriptor) {
        try (JarFile jar = new JarFile(friend.toFile(), false)) {
            JarEntry entry = jar.getJarEntry(classEntry(owner));
            if (entry == null || entry.isDirectory() || entry.getSize() > MAX_CLASS_BYTES) return null;
            try (InputStream input = jar.getInputStream(entry)) {
                return read(input, owner, sourceName, descriptor);
            }
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }

    private static String classEntry(String owner) {
        return owner.replace('.', '/') + ".class";
    }

    private static String read(InputStream input, String owner, String sourceName, String descriptor) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int count; (count = input.read(buffer)) != -1;) {
            if (count > MAX_CLASS_BYTES - bytes.size()) return null;
            bytes.write(buffer, 0, count);
        }
        ClassNode node = new ClassNode();
        new ClassReader(bytes.toByteArray()).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!node.name.equals(owner.replace('.', '/')) || node.visibleAnnotations == null) return null;
        AnnotationNode metadata = null;
        for (AnnotationNode annotation : node.visibleAnnotations) {
            if (!"Lkotlin/Metadata;".equals(annotation.desc)) continue;
            if (metadata != null) return null;
            metadata = annotation;
        }
        if (metadata == null || metadata.values == null) return null;
        String[] data = strings(metadata, "d1");
        String[] names = strings(metadata, "d2");
        if (data.length == 0 || names.length == 0) return null;

        Pair<JvmNameResolver, ProtoBuf.Class> decoded = JvmProtoBufUtil.readClassDataFrom(data, names);
        JvmNameResolver resolver = decoded.getFirst();
        ProtoBuf.Class type = decoded.getSecond();
        TypeTable table = new TypeTable(type.getTypeTable());
        String match = null;
        for (ProtoBuf.Function function : type.getFunctionList()) {
            if (Flags.VISIBILITY.get(function.getFlags()) != ProtoBuf.Visibility.INTERNAL ||
                !sourceName.equals(resolver.getString(function.getName()))) continue;
            JvmMemberSignature.Method method = JvmProtoBufUtil.INSTANCE.getJvmMethodSignature(function, resolver, table);
            if (method == null || !descriptor.equals(method.getDesc())) continue;
            if (match != null) return null;
            match = method.getName();
        }
        if (match == null || !match.matches(KotlinJvmNames.RAW_MEMBER_NAME)) return null;
        final String methodName = match;
        return node.methods.stream().filter(method -> methodName.equals(method.name) && descriptor.equals(method.desc))
            .filter(method -> (method.access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) == 0)
            .count() == 1 ? match : null;
    }

    private static String[] strings(AnnotationNode metadata, String attribute) {
        for (int index = 0; index + 1 < metadata.values.size(); index += 2) {
            if (!attribute.equals(metadata.values.get(index))) continue;
            if (!(metadata.values.get(index + 1) instanceof List<?>)) break;
            List<String> strings = new ArrayList<>();
            for (Object value : (List<?>) metadata.values.get(index + 1)) {
                if (!(value instanceof String)) return new String[0];
                strings.add((String) value);
            }
            return strings.toArray(new String[0]);
        }
        return new String[0];
    }
}
