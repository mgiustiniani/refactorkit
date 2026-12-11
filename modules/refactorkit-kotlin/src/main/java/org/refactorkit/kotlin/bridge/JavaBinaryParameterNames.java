package org.refactorkit.kotlin.bridge;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jetbrains.org.objectweb.asm.ClassReader;
import org.jetbrains.org.objectweb.asm.ClassVisitor;
import org.jetbrains.org.objectweb.asm.MethodVisitor;
import org.jetbrains.org.objectweb.asm.Opcodes;
import org.jetbrains.org.objectweb.asm.Type;

/** Reads the optional MethodParameters attribute for compiler-resolved dependency calls. */
final class JavaBinaryParameterNames {
    private static final int MAX_OWNERS = 64;
    private static final int MAX_CLASS_BYTES = 16 * 1024 * 1024;
    private static final String VERSIONED = "META-INF/versions/";

    private final List<Path> classpath;
    private final int dependencyCount;
    private final List<Path> platformModules;
    private final Map<String, Map<String, List<String>>> owners = new HashMap<>();

    static JavaBinaryParameterNames create(List<Path> classpath, int dependencyCount) {
        try {
            Path modules = FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules");
            try (Stream<Path> entries = Files.list(modules)) {
                return new JavaBinaryParameterNames(classpath, dependencyCount, entries.collect(Collectors.toList()));
            }
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private JavaBinaryParameterNames(List<Path> classpath, int dependencyCount, List<Path> platformModules) {
        this.classpath = classpath;
        this.dependencyCount = dependencyCount;
        this.platformModules = platformModules;
    }

    List<String> forCallable(String identity) {
        int separator = identity.indexOf('#');
        String owner = identity.substring(0, separator);
        if (!owners.containsKey(owner)) {
            if (owners.size() >= MAX_OWNERS) return Collections.emptyList();
            Map<String, List<String>> methods = Collections.emptyMap();
            try {
                byte[] bytes = uniqueDependencyClass(owner);
                if (bytes != null) methods = readParameters(owner, bytes);
            } catch (IOException | RuntimeException ignored) {
                // Binary names are optional evidence. Other editor results remain usable.
            }
            owners.put(owner, methods);
        }
        return owners.get(owner).getOrDefault(identity.substring(separator + 1), Collections.emptyList());
    }

    private byte[] uniqueDependencyClass(String owner) throws IOException {
        if (!owner.matches("[A-Za-z_][A-Za-z_0-9]*(?:[.$][A-Za-z_][A-Za-z_0-9]*)*")) return null;
        String relative = owner.replace('.', '/') + ".class";
        for (Path module : platformModules) {
            if (Files.isRegularFile(module.resolve(relative), LinkOption.NOFOLLOW_LINKS)) return null;
        }
        byte[] found = null;
        for (int i = 0; i < classpath.size(); i++) {
            Path root = classpath.get(i);
            if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.notExists(root.resolve(relative), LinkOption.NOFOLLOW_LINKS)) return null;
                continue;
            }
            try (JarFile jar = new JarFile(root.toFile(), false)) {
                JarEntry entry = jar.getJarEntry(relative);
                java.util.jar.Manifest manifest = jar.getManifest();
                if (manifest != null && Boolean.parseBoolean(manifest.getMainAttributes().getValue("Multi-Release"))) {
                    try (Stream<JarEntry> entries = jar.stream()) {
                        if (entries.anyMatch(candidate -> {
                            String name = candidate.getName();
                            int slash = name.startsWith(VERSIONED) ? name.indexOf('/', VERSIONED.length()) : -1;
                            return slash >= 0 && name.substring(slash + 1).equals(relative);
                        })) return null;
                    }
                }
                if (entry == null) continue;
                if (found != null || i >= dependencyCount || entry.getSize() > MAX_CLASS_BYTES) return null;
                try (Stream<JarEntry> entries = jar.stream()) {
                    if (entries.filter(candidate -> candidate.getName().equals(relative)).limit(2).count() != 1) return null;
                }
                try (InputStream stream = jar.getInputStream(entry)) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = stream.read(buffer)) != -1) {
                        if (bytes.size() + read > MAX_CLASS_BYTES) return null;
                        bytes.write(buffer, 0, read);
                    }
                    found = bytes.toByteArray();
                }
            }
        }
        return found;
    }

    private static Map<String, List<String>> readParameters(String owner, byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        if (!owner.replace('.', '/').equals(reader.getClassName())) return Collections.emptyMap();
        Map<String, List<String>> result = new HashMap<>();
        Set<String> seen = new HashSet<>();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                String key = name + descriptor;
                if (!seen.add(key)) {
                    result.remove(key);
                    return null;
                }
                if ((access & (Opcodes.ACC_BRIDGE | Opcodes.ACC_SYNTHETIC)) != 0) return null;
                int count = Type.getArgumentTypes(descriptor).length;
                if (count < 1 || count > 32) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    private final List<String> names = new ArrayList<>();
                    private boolean valid = true;

                    @Override
                    public void visitParameter(String parameter, int flags) {
                        if (parameter == null || !parameter.matches("[A-Za-z_][A-Za-z_0-9]{0,127}")
                            || (flags & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_MANDATED)) != 0) valid = false;
                        if (valid) names.add(parameter);
                    }

                    @Override
                    public void visitEnd() {
                        if (valid && names.size() == count) result.put(key, Collections.unmodifiableList(names));
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        return result;
    }
}
