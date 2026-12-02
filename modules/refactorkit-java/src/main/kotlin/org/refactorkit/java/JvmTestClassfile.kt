package org.refactorkit.java

import org.eclipse.jdt.core.ToolFactory
import org.eclipse.jdt.core.util.IClassFileAttribute
import org.eclipse.jdt.core.util.IClassFileReader
import org.eclipse.jdt.core.util.IRuntimeVisibleAnnotationsAttribute
import java.io.ByteArrayInputStream
import java.lang.reflect.Modifier

/** Checks a compiler-produced class without loading it or initializing a JUnit runner. */
object JvmTestClassfile {
    enum class Framework(val wireName: String) {
        JUNIT4("junit4"),
        JUNIT_JUPITER("junit-jupiter"),
    }

    private const val JUNIT4_TEST = "Lorg/junit/Test;"
    private const val IGNORE = "Lorg/junit/Ignore;"
    private const val RUN_WITH = "Lorg/junit/runner/RunWith;"

    private const val JUPITER_TEST = "Lorg/junit/jupiter/api/Test;"
    private const val REGISTER_EXTENSION = "Lorg/junit/jupiter/api/extension/RegisterExtension;"
    private val ordinaryJupiterAnnotations = setOf(
        "Lkotlin/Metadata;", "Lorg/junit/jupiter/api/DisplayName;",
        "Lorg/junit/jupiter/api/Tag;", "Lorg/junit/jupiter/api/Tags;",
    )

    fun ordinaryTestFramework(bytes: ByteArray, binaryName: String, methodName: String): Framework? {
        val reader = ToolFactory.createDefaultClassFileReader(
            ByteArrayInputStream(bytes), IClassFileReader.ALL_BUT_METHOD_BODIES,
        ) ?: return null
        if (!reader.isClass || String(reader.className) != binaryName.replace('.', '/') ||
            reader.superclassName?.let(::String) != "java/lang/Object" ||
            !Modifier.isPublic(reader.accessFlags) || Modifier.isAbstract(reader.accessFlags)
        ) return null
        val annotations = visibleAnnotations(reader.attributes)

        val constructor = reader.methodInfos.filter { it.isConstructor }.singleOrNull() ?: return null
        if (!Modifier.isPublic(constructor.accessFlags) || String(constructor.descriptor) != "()V") return null
        val method = reader.methodInfos.filter { String(it.name) == methodName }.singleOrNull() ?: return null
        val modifiers = method.accessFlags
        if (String(method.descriptor) != "()V" || !Modifier.isPublic(modifiers) ||
            Modifier.isStatic(modifiers) || Modifier.isAbstract(modifiers) || method.isSynthetic
        ) return null
        val methodAnnotations = visibleAnnotations(method.attributes)
        return when {
            JUNIT4_TEST in methodAnnotations && JUPITER_TEST !in methodAnnotations &&
                IGNORE !in annotations && RUN_WITH !in annotations && IGNORE !in methodAnnotations -> Framework.JUNIT4
            JUPITER_TEST in methodAnnotations &&
                ordinaryJupiterAnnotations.containsAll(annotations) &&
                ordinaryJupiterAnnotations.containsAll(methodAnnotations - JUPITER_TEST) &&
                reader.fieldInfos.none { REGISTER_EXTENSION in visibleAnnotations(it.attributes) } -> Framework.JUNIT_JUPITER
            else -> null
        }
    }

    private fun visibleAnnotations(attributes: Array<IClassFileAttribute>): Set<String> =
        attributes.filterIsInstance<IRuntimeVisibleAnnotationsAttribute>().flatMap { attribute ->
            attribute.annotations.map { String(it.typeName) }
        }.toSet()
}
