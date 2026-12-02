package org.refactorkit.java

import org.eclipse.jdt.core.ToolFactory
import org.eclipse.jdt.core.util.IClassFileAttribute
import org.eclipse.jdt.core.util.IClassFileReader
import org.eclipse.jdt.core.util.IRuntimeVisibleAnnotationsAttribute
import java.io.ByteArrayInputStream
import java.lang.reflect.Modifier

/** Checks a compiler-produced class without loading it or initializing a JUnit runner. */
object Junit4TestClassfile {
    private const val TEST = "Lorg/junit/Test;"
    private const val IGNORE = "Lorg/junit/Ignore;"
    private const val RUN_WITH = "Lorg/junit/runner/RunWith;"

    fun hasOrdinaryTest(bytes: ByteArray, binaryName: String, methodName: String): Boolean {
        val reader = ToolFactory.createDefaultClassFileReader(
            ByteArrayInputStream(bytes), IClassFileReader.ALL_BUT_METHOD_BODIES,
        ) ?: return false
        if (!reader.isClass || String(reader.className) != binaryName.replace('.', '/') ||
            reader.superclassName?.let(::String) != "java/lang/Object" ||
            !Modifier.isPublic(reader.accessFlags) || Modifier.isAbstract(reader.accessFlags)
        ) return false
        val annotations = visibleAnnotations(reader.attributes)
        if (IGNORE in annotations || RUN_WITH in annotations) return false

        val constructor = reader.methodInfos.filter { it.isConstructor }.singleOrNull() ?: return false
        if (!Modifier.isPublic(constructor.accessFlags) || String(constructor.descriptor) != "()V") return false
        val method = reader.methodInfos.filter { String(it.name) == methodName }.singleOrNull() ?: return false
        val modifiers = method.accessFlags
        if (String(method.descriptor) != "()V" || !Modifier.isPublic(modifiers) ||
            Modifier.isStatic(modifiers) || Modifier.isAbstract(modifiers) || method.isSynthetic
        ) return false
        val methodAnnotations = visibleAnnotations(method.attributes)
        return TEST in methodAnnotations && IGNORE !in methodAnnotations
    }

    private fun visibleAnnotations(attributes: Array<IClassFileAttribute>): Set<String> =
        attributes.filterIsInstance<IRuntimeVisibleAnnotationsAttribute>().flatMap { attribute ->
            attribute.annotations.map { String(it.typeName) }
        }.toSet()
}
