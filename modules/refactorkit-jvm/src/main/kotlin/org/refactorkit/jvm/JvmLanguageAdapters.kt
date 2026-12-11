package org.refactorkit.jvm

import org.refactorkit.core.LanguageAdapterDescriptor
import org.refactorkit.core.LanguageAdapterRegistry
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.kotlin.KotlinAdapterRegistration
import org.refactorkit.kotlin.KotlinLanguageAdapter

/** Composes the JVM adapters owned by the caller's current session. */
object JvmLanguageAdapters {
    fun registry(java: JavaLanguageAdapter, kotlin: KotlinLanguageAdapter): LanguageAdapterRegistry =
        LanguageAdapterRegistry(listOf(JavaAdapterRegistration.create(java), KotlinAdapterRegistration.create(kotlin)))

    fun descriptors(
        java: JavaLanguageAdapter,
        kotlin: KotlinLanguageAdapter,
        projectJava: (LanguageAdapterDescriptor) -> LanguageAdapterDescriptor = { it },
    ): List<LanguageAdapterDescriptor> =
        registry(java, kotlin).descriptors().map { descriptor ->
            if (descriptor.languageId == java.languageId()) projectJava(descriptor) else descriptor
        }
}
