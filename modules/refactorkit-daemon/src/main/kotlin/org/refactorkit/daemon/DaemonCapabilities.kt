package org.refactorkit.daemon

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.refactorkit.core.LanguageAdapterDescriptor
import org.refactorkit.core.LanguageAdapterRuntime
import org.refactorkit.core.LanguageCapabilityProtocol
import org.refactorkit.core.ProtocolLimits
import org.refactorkit.core.RefactorKitVersion
import org.refactorkit.java.JavaAdapterRegistration
import org.refactorkit.java.JavaBoundContext
import org.refactorkit.java.JavaEditorMutationMode
import org.refactorkit.java.JavaEditorMutationProtocol
import org.refactorkit.java.JavaEditorMutationSelectionWire
import org.refactorkit.java.JavaEditorPreviewOperation
import org.refactorkit.java.JavaLanguageAdapter
import org.refactorkit.java.JavaSafeDeletePlanner
import org.refactorkit.java.JavaSafeDeleteReferenceAnalysis
import org.refactorkit.jvm.JvmLanguageAdapters
import org.refactorkit.kotlin.KotlinLanguageAdapter
import org.refactorkit.typescript.TypeScriptAdapterDescriptors

/** Projects the current adapters and the method catalogue into the public discovery response. */
internal object DaemonCapabilities {
    fun render(adapter: JavaLanguageAdapter, kotlinAdapter: KotlinLanguageAdapter): JsonObject = buildJsonObject {
        put("name", RefactorKitVersion.NAME)
        put("version", RefactorKitVersion.VERSION)
        put("apiVersion", RefactorKitVersion.API_VERSION)
        put("protocol", "json-rpc-2.0")
        put("transport", "stdio")
        put("methods", DaemonMethodCatalogue.render())
        put("languageKernel", LanguageCapabilityProtocol.render(
            JvmLanguageAdapters.descriptors(adapter, kotlinAdapter, ::javaDaemonAdapterDescriptor) +
                TypeScriptAdapterDescriptors.descriptors(),
        ))
        put("safety", buildJsonObject {
            put("previewBeforeApply", true)
            put("snapshotValidation", true)
            put("transactionRollback", true)
            put("workspaceScopedWrites", true)
        })
        put("javaContextRefactoring", javaContextRefactoring())
    }

    private fun javaContextRefactoring(): JsonObject = buildJsonObject {
        put("schemaVersion", 1)
        put("operations", buildJsonArray {
            JavaBoundContext.supportedMutationOperations().forEach { add(JsonPrimitive(it)) }
        })
        put("operationCapabilities", buildJsonArray {
            JavaAdapterRegistration.mutationCapabilities()
                .sortedBy { it.operation }
                .forEach { capability ->
                    add(buildJsonObject {
                        put("operation", capability.operation)
                        put("stability", capability.stability.name.lowercase().replace('_', '-'))
                        put("mutationAuthority", capability.mutationAuthority.name.lowercase().replace('_', '-'))
                        put("evidence", capability.evidence.name.lowercase().replace('_', '-'))
                        when (capability.operation) {
                            "changeSignature.addParameter" ->
                                put("features", buildJsonObject { put("thisMethodReferenceMigration", true) })
                            "batchCleanup", "cleanupFile" ->
                                put("features", buildJsonObject { put("formatterProfile", true) })
                        }
                        if (capability.operation == "moveClass") {
                            put("targetModuleSelection", buildJsonObject {
                                put("schemaVersion", "java-move-class-target-module-v1")
                                put("argument", "targetModuleId")
                                put("identity", "module-id-within-source-provider")
                                put("requiresAvailableContext", true)
                                put("sourceSetKind", "main")
                                put("requiresUniqueNonGeneratedRoot", true)
                            })
                        }
                        if (capability.operation == JavaSafeDeleteReferenceAnalysis.OPERATION) {
                            put("referenceAnalysis", safeDeleteReferenceAnalysisCapabilityJson())
                        }
                    })
                }
        })
        put("requiresExplicitContext", true)
        put("sourceAuthority", "saved-snapshot")
        put("rollbackAuthority", true)
        put("renderedDiff", true)
        put("dirtyEditorMutationAuthority", true)
        val editorOperations = buildJsonArray {
            JavaEditorPreviewOperation.entries.forEach { add(JsonPrimitive(it.wire)) }
        }
        put("editorMutationOperations", editorOperations)
        put("editorMutationModes", buildJsonArray {
            JavaEditorMutationMode.entries.forEach { add(JsonPrimitive(it.wire)) }
        })
        put("dirtyEditorPreview", true)
        put("editorPreviewMethod", "refactor.editor.preview")
        put("editorPreviewSchemaVersion", JavaEditorMutationProtocol.VERSION)
        put("editorPreviewOperations", editorOperations)
        put("selectionQueryKind", "mutationSelection")
        put("selectionSchemaVersion", "java-mutation-selection-v1")
        put("editorSelectionSchemaVersion", JavaEditorMutationSelectionWire.VERSION)
        put("editorTransactionSchemaVersion", "java-editor-transaction-v1")
        put("durableEditorRecovery", true)
        put("editorJournalSchemaVersion", "java-editor-journal-v1")
        put("editorTransactionDiscoveryMethod", "refactor.editor.transactions")
        put("editorRecoveryMethod", "refactor.editor.recover")
    }

    /** Daemon-only runtime projection: only scheduled JDT reads accept cooperative cancellation. */
    private fun javaDaemonAdapterDescriptor(
        descriptor: LanguageAdapterDescriptor,
    ): LanguageAdapterDescriptor {
        fun daemonRuntime(runtime: LanguageAdapterRuntime, cancellable: Boolean) = runtime.copy(
            supportsCancellation = cancellable,
            limits = runtime.limits.copy(maxOutputBytes = ProtocolLimits.MAX_DAEMON_RESPONSE_BYTES.toLong()),
        )
        val cancellableReads = setOf(
            "completion", "definition", "hover", "references",
            "typeDefinition", "typeHierarchy", "callHierarchy", "implementations",
            JavaAdapterRegistration.SAVED_WORKSPACE_SYMBOLS_OPERATION,
        )
        val daemonCapabilities = JavaAdapterRegistration.withSavedWorkspaceSymbols(descriptor).capabilities.map { capability ->
            val runtime = capability.runtime ?: descriptor.runtime
            capability.copy(runtime = daemonRuntime(runtime, capability.operation in cancellableReads))
        }
        return descriptor.copy(
            runtime = daemonRuntime(descriptor.runtime, cancellable = false),
            capabilities = daemonCapabilities,
        )
    }

    private fun safeDeleteReferenceAnalysisCapabilityJson(): JsonObject = buildJsonObject {
        put("schemaVersion", JavaSafeDeleteReferenceAnalysis.SCHEMA_VERSION)
        put("scope", JavaSafeDeleteReferenceAnalysis.SCOPE)
        put("resultField", "referenceAnalysis")
        put("statusValues", buildJsonArray {
            add(JsonPrimitive("complete"))
            add(JsonPrimitive("incomplete"))
        })
        put("managedApplyAuthority", "conditional-snapshot-bound")
        put("completeProject", false)
        put("referenceClosureValues", buildJsonArray {
            add(JsonPrimitive("incomplete"))
            add(JsonPrimitive(JavaSafeDeletePlanner.MANAGED_REFERENCE_CLOSURE))
        })
        put("managedApplyRequirements", buildJsonArray {
            listOf("maven-effective-v1", "complete-source-ownership", "complete-text-scan", "clean-jdt-bindings",
                "no-generated-sources", "no-binary-resources", "no-unmodeled-inputs", "no-dynamic-lookup",
                "sdk-bound-java-context")
                .forEach { add(JsonPrimitive(it)) }
        })
    }
}
