package org.refactorkit.java

import org.eclipse.jdt.core.ToolFactory
import org.eclipse.jdt.core.util.IAnnotation
import org.eclipse.jdt.core.util.IAnnotationComponentValue
import org.eclipse.jdt.core.util.IClassFileAttribute
import org.eclipse.jdt.core.util.IClassFileReader
import org.eclipse.jdt.core.util.IRuntimeVisibleAnnotationsAttribute
import org.eclipse.jdt.core.util.IRuntimeVisibleParameterAnnotationsAttribute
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
    private const val PARAMETERIZED_TEST = "Lorg/junit/jupiter/params/ParameterizedTest;"
    private const val VALUE_SOURCE = "Lorg/junit/jupiter/params/provider/ValueSource;"
    private val valueSources = mapOf(
        "shorts" to ("(S)V" to IAnnotationComponentValue.SHORT_TAG),
        "bytes" to ("(B)V" to IAnnotationComponentValue.BYTE_TAG),
        "ints" to ("(I)V" to IAnnotationComponentValue.INTEGER_TAG),
        "longs" to ("(J)V" to IAnnotationComponentValue.LONG_TAG),
        "floats" to ("(F)V" to IAnnotationComponentValue.FLOAT_TAG),
        "doubles" to ("(D)V" to IAnnotationComponentValue.DOUBLE_TAG),
        "chars" to ("(C)V" to IAnnotationComponentValue.CHAR_TAG),
        "booleans" to ("(Z)V" to IAnnotationComponentValue.BOOLEAN_TAG),
        "strings" to ("(Ljava/lang/String;)V" to IAnnotationComponentValue.STRING_TAG),
    )
    private val ordinaryJupiterAnnotations = setOf(
        "Lkotlin/Metadata;", "Lorg/junit/jupiter/api/DisplayName;",
        "Lorg/junit/jupiter/api/Tag;", "Lorg/junit/jupiter/api/Tags;",
    )

    fun supportsValueSourceDescriptor(descriptor: String): Boolean =
        valueSources.values.any { (valueDescriptor, _) -> valueDescriptor == descriptor }

    fun testFramework(bytes: ByteArray, binaryName: String, methodName: String, descriptor: String): Framework? {
        val reader = ToolFactory.createDefaultClassFileReader(
            ByteArrayInputStream(bytes), IClassFileReader.ALL_BUT_METHOD_BODIES,
        ) ?: return null
        if (!reader.isClass || String(reader.className) != binaryName.replace('.', '/') ||
            reader.superclassName?.let(::String) != "java/lang/Object" ||
            !Modifier.isPublic(reader.accessFlags) || Modifier.isAbstract(reader.accessFlags)
        ) return null
        val annotations = annotationNames(reader.attributes)

        val constructor = reader.methodInfos.filter { it.isConstructor }.singleOrNull() ?: return null
        if (!Modifier.isPublic(constructor.accessFlags) || String(constructor.descriptor) != "()V") return null
        val method = reader.methodInfos.filter { String(it.name) == methodName }.singleOrNull() ?: return null
        val modifiers = method.accessFlags
        if (String(method.descriptor) != descriptor || !Modifier.isPublic(modifiers) ||
            Modifier.isStatic(modifiers) || Modifier.isAbstract(modifiers) || method.isSynthetic
        ) return null
        val methodAnnotations = annotationNames(method.attributes)
        if (descriptor == "()V" && JUNIT4_TEST in methodAnnotations &&
            JUPITER_TEST !in methodAnnotations && PARAMETERIZED_TEST !in methodAnnotations &&
            IGNORE !in annotations && RUN_WITH !in annotations && IGNORE !in methodAnnotations
        ) return Framework.JUNIT4
        if (!ordinaryJupiterAnnotations.containsAll(annotations) ||
            reader.fieldInfos.any { REGISTER_EXTENSION in annotationNames(it.attributes) }
        ) return null
        return when {
            descriptor == "()V" && JUPITER_TEST in methodAnnotations &&
                ordinaryJupiterAnnotations.containsAll(methodAnnotations - JUPITER_TEST) -> Framework.JUNIT_JUPITER
            PARAMETERIZED_TEST in methodAnnotations && VALUE_SOURCE in methodAnnotations &&
                ordinaryJupiterAnnotations.containsAll(methodAnnotations - PARAMETERIZED_TEST - VALUE_SOURCE) &&
                method.attributes.filterIsInstance<IRuntimeVisibleParameterAnnotationsAttribute>()
                    .flatMap { it.parameterAnnotations.asList() }.all { it.annotations.isEmpty() } &&
                matchesValueSource(method.attributes, descriptor) -> Framework.JUNIT_JUPITER
            else -> null
        }
    }

    private fun matchesValueSource(attributes: Array<IClassFileAttribute>, descriptor: String): Boolean {
        val annotation = visibleAnnotations(attributes).singleOrNull { String(it.typeName) == VALUE_SOURCE }
            ?: return false
        val component = annotation.components.singleOrNull() ?: return false
        val (expectedDescriptor, tag) = valueSources[String(component.componentName)] ?: return false
        val value = component.componentValue
        return descriptor == expectedDescriptor && value.tag == IAnnotationComponentValue.ARRAY_TAG &&
            value.valuesNumber > 0 && value.annotationComponentValues.all { it.tag == tag }
    }

    private fun annotationNames(attributes: Array<IClassFileAttribute>): Set<String> =
        visibleAnnotations(attributes).mapTo(mutableSetOf()) { String(it.typeName) }

    private fun visibleAnnotations(attributes: Array<IClassFileAttribute>): List<IAnnotation> =
        attributes.filterIsInstance<IRuntimeVisibleAnnotationsAttribute>().flatMap { it.annotations.asList() }
}
