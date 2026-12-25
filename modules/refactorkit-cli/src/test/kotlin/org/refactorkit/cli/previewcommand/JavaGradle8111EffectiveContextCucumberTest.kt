package org.refactorkit.cli.previewcommand

import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.refactorkit.core.JsonRpcException
import org.refactorkit.core.SemanticCancellationToken
import org.refactorkit.core.JsonRpcErrorCodes
import org.refactorkit.daemon.DaemonSession
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.cucumber.junit.platform.engine.Constants.FILTER_TAGS_PROPERTY_NAME
import io.cucumber.junit.platform.engine.Constants.GLUE_PROPERTY_NAME
import org.junit.platform.suite.api.ConfigurationParameter
import org.junit.platform.suite.api.IncludeEngines
import org.junit.platform.suite.api.SelectClasspathResource
import org.junit.platform.suite.api.Suite

@Suite
@IncludeEngines("cucumber")
@SelectClasspathResource("java-effective-project-context.feature")
@SelectClasspathResource("java-gradle-effective-context.feature")
@SelectClasspathResource("java-gradle-kotlin-compiler-ownership.feature")
@SelectClasspathResource("kotlin-jvm-saved-mixed-reads.feature")
@SelectClasspathResource("kotlin-jvm-mixed-references.feature")
@SelectClasspathResource("kotlin-jvm-draft-assist.feature")
@SelectClasspathResource("kotlin-jvm-move-top-level-function.feature")
@SelectClasspathResource("kotlin-jvm-move-public-type.feature")
@SelectClasspathResource("kotlin-jvm-safe-delete-private-function.feature")
@SelectClasspathResource("kotlin-jvm-extract-variable.feature")
@SelectClasspathResource("kotlin-jvm-extract-method.feature")
@SelectClasspathResource("kotlin-jvm-inline-method.feature")
@SelectClasspathResource("kotlin-jvm-change-signature-reorder-parameters.feature")
@SelectClasspathResource("kotlin-jvm-change-signature-add-parameter.feature")
@SelectClasspathResource("kotlin-jvm-change-signature-remove-parameter.feature")
@SelectClasspathResource("kotlin-jvm-change-signature-parameter-type.feature")
@SelectClasspathResource("kotlin-jvm-inline-variable.feature")
@SelectClasspathResource("kotlin-jvm-saved-private-rename.feature")
@SelectClasspathResource("kotlin-script-semantics-matrix.feature")
@SelectClasspathResource("kotlin-jvm-project-style-aware-formatting.feature")
@SelectClasspathResource("java-27-maven-semantic-analysis-refusal.feature")
@ConfigurationParameter(key = GLUE_PROPERTY_NAME, value = "org.refactorkit.cli.previewcommand")
@ConfigurationParameter(
    key = FILTER_TAGS_PROPERTY_NAME,
    value = "@REQ-JAVA-GRADLE-KOTLIN-OWNERSHIP-001#evaluated-gradle-context-attests-kotlin-debug-source-roots or " +
        "@REQ-JAVA-GRADLE-KOTLIN-OWNERSHIP-001#saved-kotlin-diagnostics-use-the-evaluated-gradle-kotlin-roots or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-diagnostics-use-registered-compiler-authority or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-mixed-kotlin-outline-uses-registered-document-authority or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#evaluated-kotlin-symbols-and-launchers-use-distinct-registered-reads or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-outline-uses-the-registered-document-read or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-declarations-use-the-registered-compiler-read or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-mixed-jvm-reads-bind-kotlin-to-java-compiler-evidence or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#bound-kotlin-reads-select-compiler-evidence-without-java-sources or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-reads-support-an-uncompiled-java-consumer or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#uncompiled-java-consumer-retains-proven-kotlin-errors or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#uncompiled-java-consumer-retains-an-unresolved-kotlin-call or " +
        "@REQ-JAVA-KOTLIN-DEFINITION-002#saved-java-definition-follows-the-owned-kotlin-gradle-project-artifact or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-type-tokens-define-the-upstream-kotlin-class or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-construction-defines-the-upstream-kotlin-type or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-type-references-include-qualified-downstream-main-callers or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-references-report-exact-qualified-java-and-kotlin-usages or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#returned-kotlin-reference-paths-carry-saved-content-hashes or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-cursor-navigation-uses-registered-compiler-authority or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-cursor-reads-reuse-exact-java-context-analysis or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-implementation-lookup-reports-bounded-coverage or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-implementation-lookup-works-before-a-first-mixed-build or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-type-hierarchy-reports-bound-relations or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-call-hierarchy-reports-exact-callers-and-sites or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-definition-binds-a-declared-upstream-java-method or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-reads-preserve-the-main-classpath-boundary or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-reads-bootstrap-main-without-project-outputs or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-main-reports-persistent-errors-in-an-uncompiled-jvm-cycle or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-main-checks-a-valid-jvm-cycle-before-build or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-main-references-include-bound-same-module-kotlin-tests or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-function-references-stay-in-the-owning-test-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-type-navigation-stays-in-the-owning-test-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-source-resolves-a-jvm-report-identity or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-source-verifies-the-java-test-helper-image or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-source-attests-a-java-test-caller or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-source-attests-a-reciprocal-test-cycle or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#versioned-kotlin-test-drafts-use-the-owning-test-classpath or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-test-draft-imports-a-unique-public-classpath-type or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-test-imports-count-only-exported-jdk-types or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-mixed-context-qualifies-kotlin-draft-assistance or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#draft-completion-proves-argument-labels or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-diagnostics-follow-captured-java or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#draft-completion-proves-compiled-argument-labels or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#incomplete-kotlin-calls-and-receiver-queries-use-bound-draft-evidence or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#draft-kotlin-adds-only-a-unique-compiler-proven-import or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#draft-kotlin-imports-unique-types-from-the-selected-compile-scope or " +
        "@daemon-saved-type-move or @REQ-KOTLIN-MOVE-FUNCTION-001#saved-daemon-move-verifies-a-top-level-function-and-its-consumers or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-a-private-function-and-its-consumers or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-a-private-property or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-recursive-calls or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-preserves-leading-comments or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-extensions or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-preserves-other-callable-references or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-class-members or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-member-properties or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-object-members or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-companion-members or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-nested-members or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-private-inner-members or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-safe-delete-verifies-local-owner-neighbors or " +
        "@REQ-KOTLIN-SAFE-DELETE-001#saved-kotlin-test-safe-delete-verifies-a-file-private-function or " +
        "@REQ-KOTLIN-EXTRACT-VARIABLE-001#saved-kotlin-extract-variable-verifies-a-local-initializer or " +
        "@REQ-KOTLIN-EXTRACT-VARIABLE-001#saved-kotlin-return-extraction-preserves-later-declarations or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-extract-method-verifies-a-private-integer-expression or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-extract-method-uses-the-owning-test-classpath or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-inline-method-verifies-a-private-integer-expression or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-inline-method-preserves-other-callable-bindings or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-reorder-mixed-parameter-types or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-test-reorder-mixed-parameter-types or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-reorder-with-default-expressions or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-test-reorder-with-default-expressions or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-reorder-int-parameters-preserves-argument-bindings or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-004#saved-kotlin-test-reorder-int-parameters-preserves-test-bindings or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-open-calls-preserve-inferred-initializers or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-test-imports-keep-binding-with-one-main-image or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-signatures-and-imports-attest-companion-buffers or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-drafts-share-an-attested-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-completion-resolves-a-receiver-from-the-direct-main-dependency or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-call-assistance-uses-the-direct-main-dependency or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-missing-import-uses-the-direct-main-dependency or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-navigates-to-the-direct-main-dependency or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-navigates-to-the-saved-main-dependency or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-binds-a-saved-upstream-java-method or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-use-the-effective-main-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-use-the-owning-test-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-companion-overloads or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-navigation-proves-a-jvmstatic-companion-bridge or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-java-definition-resolves-a-local-jvmstatic-companion or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-jvmstatic-companion-references-cross-java-and-kotlin or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#draft-jvmstatic-companion-references-include-saved-java or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-draft-jvmstatic-companion-references-include-saved-kotlin or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-companion-references-include-java-drafts or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-companion-references-include-kotlin-and-java-drafts or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-companion-references-include-kotlin-and-java-drafts or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-companion-definition-includes-kotlin-and-java-drafts or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-java-definition-includes-editor-drafts or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-java-references-include-editor-drafts or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-java-navigation-with-production-dependency or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-local-method-references-with-production-dependency or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-local-java-navigation-with-production-dependency or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-local-method-references-include-kotlin-callers or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-java-local-method-references-include-kotlin-callers or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#java-draft-definition-resolves-a-saved-jvmstatic-companion or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-companion-navigation-uses-the-owning-test-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-member-overloads or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-type-and-its-constructions or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-follow-the-direct-main-consumer or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-implementations-use-the-owning-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-type-hierarchy-uses-the-owning-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-call-hierarchy-uses-the-owning-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-top-level-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-member-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-mutable-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-mutable-top-level-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-mutable-constructor-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-read-write-constructor-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-read-write-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-constructor-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-top-level-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-member-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-mutable-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-mutable-top-level-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-mutable-constructor-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-read-write-constructor-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-read-write-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-references-bind-a-constructor-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-navigates-within-the-main-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-navigates-within-the-owning-test-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-navigates-to-a-saved-source-in-the-owning-source-set or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-a-companion-overload or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-resolves-the-selected-class-method-overload or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-distinguishes-class-and-primary-constructor or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-definition-binds-a-saved-java-static-method or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-test-draft-definition-binds-a-saved-main-java-static-method or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-draft-diagnostics-use-the-direct-main-dependency-overlay or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#versioned-kotlin-draft-diagnostics-report-compiler-ranges or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-int-to-long-preserves-test-bindings or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-int-to-long-preserves-existing-results or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-selected-parameter-preserves-multiple-arguments or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-selected-parameter-preserves-multiple-arguments or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-selected-parameter-preserves-mixed-signatures or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-selected-parameter-preserves-mixed-signatures or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-selected-parameter-preserves-block-bindings or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-selected-parameter-preserves-block-bindings or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-selected-parameter-preserves-recursive-bindings or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-selected-parameter-preserves-recursive-bindings or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-selected-parameter-preserves-calls-in-defaults or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-selected-parameter-preserves-calls-in-defaults or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-primary-constructor-parameter or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-primary-constructor-parameter or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-constructor-property-parameter or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-constructor-property-parameter or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-constructor-compound-assignment or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-constructor-compound-assignment or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-constructor-increment or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-constructor-increment or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-secondary-constructor or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-secondary-constructor or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-immediate-constructor-reference or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-test-widen-immediate-constructor-reference or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-java-constructions or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-java-boxed-constructions or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-007#saved-kotlin-widen-java-construction-references or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-test-remove-int-parameter-preserves-test-bindings or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-remove-int-parameter-preserves-retained-arguments or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-remove-int-parameter-preserves-defaults or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-test-remove-int-parameter-preserves-defaults or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-remove-parameter-preserves-mixed-signatures or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-006#saved-kotlin-test-remove-parameter-preserves-mixed-signatures or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-005#saved-kotlin-add-int-parameter-preserves-existing-arguments or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-005#saved-kotlin-test-add-int-parameter-preserves-test-bindings or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-005#saved-kotlin-add-int-parameter-preserves-existing-defaults or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-005#saved-kotlin-test-add-int-parameter-preserves-existing-defaults or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-005#saved-kotlin-add-int-parameter-preserves-mixed-signatures or " +
        "@REQ-KOTLIN-CHANGE-SIGNATURE-005#saved-kotlin-test-add-int-parameter-preserves-mixed-signatures or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-inline-method-uses-the-owning-test-classpath or " +
        "@REQ-KOTLIN-EXTRACT-VARIABLE-001#saved-kotlin-test-extract-variable-uses-the-owning-test-classpath or " +
        "@REQ-KOTLIN-INLINE-VARIABLE-001#saved-kotlin-inline-variable-verifies-one-local-read or " +
        "@REQ-KOTLIN-INLINE-VARIABLE-001#saved-kotlin-test-inline-variable-uses-the-owning-test-classpath or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-authorizes-only-a-closed-private-function-rename or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-cursor-authorizes-a-file-private-function-rename or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-type-rename-updates-declared-downstream-callers or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-type-rename-preserves-explicit-import-aliases or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-type-rename-updates-explicit-imports-and-signatures or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-type-rename-preserves-int-constructor-bindings or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-type-rename-updates-java-and-kotlin-constructors or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-jvm-function-rename-updates-java-and-kotlin-callers or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-property-rename-updates-exact-jvm-accessors or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-property-rename-updates-direct-downstream-callers or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-property-navigates-the-direct-main-dependency or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-java-accessors-define-the-upstream-kotlin-property or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-private-member-function or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-private-extension or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-cursor-renames-a-private-extension or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-public-member-function-rename-preserves-overloads or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-public-jvm-extension or " +
        "@REQ-KOTLIN-MATRIX-001#standalone-script-compiles-local-editor-evidence or " +
        "@REQ-KOTLIN-MATRIX-001#standalone-script-draft-attests-one-editor-buffer or " +
        "@REQ-KOTLIN-MATRIX-001#standalone-script-outlines-and-explains-local-bindings or " +
        "@REQ-KOTLIN-MATRIX-001#standalone-script-completes-and-describes-local-calls or " +
        "@REQ-KOTLIN-MATRIX-001#standalone-script-finds-local-overload-usages or " +
        "@REQ-KOTLIN-MATRIX-001#standalone-script-groups-local-call-sites or " +
        "@REQ-KOTLIN-MATRIX-001#standalone-script-navigates-local-types or " +
        "@REQ-KOTLIN-MATRIX-001#standalone-script-outlines-and-defines-local-types or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-test-cursor-renames-parameters-and-local-variables or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-private-top-level-properties or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-private-top-level-property-with-primitive-updates or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-private-member-properties or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-private-member-property-with-primitive-updates or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-private-primary-constructor-properties or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-cursor-renames-a-primary-constructor-property-with-primitive-updates or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#kotlin-test-rename-rollback-reports-the-verified-restored-image or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#managed-kotlin-apply-reports-the-transaction-compiler-attestation or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-parameter-rename-updates-proven-named-labels or " +
        "@REQ-KOTLIN-CAPABILITY-BOUNDARY-001#saved-kotlin-local-rename-preserves-lexical-binding or " +
        "@REQ-KOTLIN-IMPORT-STYLE-001#saved-kotlin-organize-imports-retains-alias-wildcard-and-style or " +
        "@REQ-KOTLIN-IMPORT-STYLE-001#saved-kotlin-imports-bind-the-reactor-root-editorconfig or " +
        "@REQ-KOTLIN-IMPORT-STYLE-001#saved-kotlin-format-preserves-comments-and-literal-content or " +
        "@REQ-KOTLIN-IMPORT-STYLE-001#saved-kotlin-gradle-organize-imports-captures-root-properties or " +
        "@REQ-KOTLIN-IMPORT-STYLE-001#kotlin-organize-imports-preserves-exact-external-java-field-bindings or " +
        "@REQ-KOTLIN-IMPORT-STYLE-001#saved-kotlin-test-imports-use-the-owning-test-classpath or " +
        "@REQ-KOTLIN-IMPORT-STYLE-001#saved-kotlin-test-format-preserves-contents-and-test-scope or " +
        "@REQ-JAVA-GRADLE-CONTEXT-001#gradle-composite-resync-retains-parent-owned-artifacts-after-run or " +
        "@REQ-JAVA-GRADLE-CONTEXT-001#gradle-selected-context-retains-build-tree-project-path-across-compilation or " +
        "@REQ-JAVA-GRADLE-CONTEXT-001#aggregate-gradle-context-exports-the-evaluated-build-tree-project-path or " +
        "@REQ-JAVA-GRADLE-CONTEXT-001#runtime-classpath-ownership-follows-resolved-project-artifacts-at-a-shared-jar-path or " +
        "@REQ-JAVA-GRADLE-CONTEXT-001#composite-gradle-context-qualifies-workspace-build-identity-or-refuses-ambiguous-stale-and-outside-roots or " +
        "@REQ-JAVA-GRADLE-CONTEXT-001#explicit-gradle-sync-provides-effective-java-context-or-refuses-execution-and-stale-evidence or " +
        "@REQ-JAVA-PROJECT-CONTEXT-001#offline-gradle-plugin-resolution-reports-bounded-process-evidence or " +
        "@REQ-JAVA-GRADLE-CONTEXT-001#failed-gradle-export-reports-bounded-redacted-process-cause or @REQ-JAVA-PROJECT-CONTEXT-001#gradle-java-26-diagnostics-use-the-selected-platform or @REQ-JAVA-PROJECT-CONTEXT-001#gradle-java-26-v7-class-rename-retains-managed-authority or @REQ-JAVA-PROJECT-CONTEXT-001#gradle-java-26-v7-navigation-consumes-the-verified-sdk or @REQ-JAVA-PROJECT-CONTEXT-001#gradle-8-11-1-jpms-context-uses-public-build-tree-identity or @REQ-JAVA-GRADLE-CONTEXT-001#included-gradle-app-selection-retains-build-root-project-path-and-project-directory or @REQ-JAVA-GRADLE-CONTEXT-001#aggregate-gradle-context-retains-qualified-workspace-identities-across-repeated-sync or @REQ-JAVA-PROJECT-CONTEXT-001#gradle-java-26-context-binds-source-to-selected-jdk-platform or @REQ-JAVA-PROJECT-CONTEXT-001#gradle-java-27-metadata-is-available-with-unqualified-source-analysis or @REQ-JAVA-PROJECT-CONTEXT-001#gradle-java-27-v7-metadata-remains-available-with-unqualified-source-analysis or @REQ-JAVA-PROJECT-CONTEXT-001#gradle-java-27-v7-source-owner-is-available-with-unqualified-semantic-analysis or @REQ-JAVA-PROJECT-CONTEXT-001#gradle-java-27-definition-query-returns-the-typed-source-analysis-refusal or @REQ-JAVA-PROJECT-CONTEXT-001#gradle-release-27-is-refused-without-lower-source-fallback or @REQ-JAVA-27-SEMANTIC-ANALYSIS-001#gradle-java-27-definition-and-class-rename-refuse-unqualified-source-analysis",
)
class JavaGradle8111EffectiveContextCucumberTest

class KotlinDraftAssistSteps {
    private lateinit var temp: Path
    private lateinit var root: Path
    private lateinit var path: String
    private lateinit var before: Map<Path, String>
    private lateinit var draft: String
    private lateinit var completion: JsonObject
    private lateinit var hover: JsonObject
    private lateinit var signature: JsonObject
    private lateinit var stale: JsonObject
    private lateinit var staleContext: JsonObject
    private lateinit var capability: JsonObject
    private lateinit var expectedContext: JsonElement
    private lateinit var evaluatedReadChecks: KotlinEvaluatedWorkspaceReadChecks
    private lateinit var mixedOutlineChecks: KotlinMixedSavedOutlineChecks
    private lateinit var savedDiagnosticsChecks: KotlinSavedDiagnosticsChecks
    private var maven = false
    private var savedRefactoringRolledBack = false
    private val extension = linkedMapOf<String, Triple<JsonObject, String, Int>>()

    private fun setting(key: String) = requireNotNull(System.getenv("REFACTORKIT_KOTLIN_DRAFT_$key"))

    @Given("a Kotlin draft assistance fixture on evaluated {string}")
    fun fixture(system: String) {
        assumeTrue(listOf("FIXTURES", "MAVEN_REPOSITORY", "GRADLE", "COMPILER")
            .all { !System.getenv("REFACTORKIT_KOTLIN_DRAFT_$it").isNullOrBlank() },
            "Set the mixed JVM fixture and compiler paths for draft qualification")
        temp = Files.createTempDirectory("rk-kotlin-draft-")
        root = Files.createDirectory(temp.resolve("project"))
        maven = system == "Maven"
        val folder = when (system) {
            "Maven" -> "maven-reactor-baseline"
            "Gradle multi" -> "gradle-multimodule-baseline"
            else -> "gradle-single"
        }
        val input = Path.of(setting("FIXTURES")).resolve("$folder/project")
        Files.walk(input).use { paths ->
            paths.filter(::tracked).forEach { source ->
                val target = root.resolve(input.relativize(source))
                Files.createDirectories(target.parent)
                Files.copy(source, target)
            }
        }
        path = when (system) {
            "Maven" -> "app/src/main/kotlin/pkg/Greeter.kt"
            "Gradle multi" -> "lib/src/main/kotlin/fixture/Greeter.kt"
            else -> "src/main/kotlin/fixture/Greeter.kt"
        }
        val packageLine = Files.readAllLines(root.resolve(path)).first()
        val java = if (maven) "Runner" else "Main"
        draft = """
            $packageLine
            object Greeter {
                @JvmStatic fun message(): String {
                    val marker = "😀"; val built: String = draftJoin("a", 7)
                    return built + $java.fromJava() + marker
                }
                private fun draftJoin(text: String, count: Int): String = text + count
                private fun draftJoinWrong(text: String): String = text
            }
        """.trimIndent() + "\n"
        before = images()
    }

    @When("the daemon completes and explains the unsaved Kotlin call")
    fun query() = runQueries(extended = false)

    @When("the daemon requests evaluated Kotlin symbols and a saved production launcher")
    fun queryEvaluatedWorkspace() {
        val file = root.resolve(path).resolveSibling("Launch.kt")
        val packageLine = Files.readAllLines(root.resolve(path)).first()
        val saved = "$packageLine\nfun /* 😀 */ main() { println(workspaceMarker()) }\n" +
            "fun /* 😀 */ workspaceMarker(): String = \"verified\"\n"
        Files.writeString(file, saved)
        before = images()
        evaluatedReadChecks = KotlinEvaluatedWorkspaceReadChecks(
            root.relativize(file).toString().replace('\\', '/'), saved,
            if (maven) "maven-effective-v1" else "gradle-effective-v1",
            if (maven) "app" else ":lib",
        )
        withSavedRefactoringDaemon { daemon, start -> evaluatedReadChecks.query(daemon, start()) }
    }

    @Then("Kotlin search and launcher results retain their source-set evidence and refuse stale authority")
    fun verifyEvaluatedWorkspace() {
        evaluatedReadChecks.verify()
        assertEquals(before, images())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @Then("each evaluated Kotlin read requires its own registered capability")
    fun verifyEvaluatedWorkspaceRegistration() {
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        evaluatedReadChecks.verifyRegistration(root, compiler)
    }

    @When("the daemon requests saved Kotlin diagnostics with and without the bound Java build context")
    fun querySavedKotlinDiagnostics() {
        val source = root.resolve(path)
        val original = Files.readString(source)
        val saved = original + "\nfun /* 😀 */ diagnosticSample(): Int = \"compiler probe\"\n"
        Files.writeString(source, saved)
        val javaConsumer = root.resolve(if (maven) "app/src/main/java/pkg/Runner.java" else "app/src/main/java/fixture/Main.java")
        val consumer = Files.readString(javaConsumer)
        assertEquals(1, consumer.windowed("Greeter.message()".length).count { it == "Greeter.message()" })
        Files.writeString(javaConsumer, consumer.replace("Greeter.message()", "\"java fixture\""))
        before = images()
        savedDiagnosticsChecks = KotlinSavedDiagnosticsChecks(path, saved.lines().indexOfFirst { "diagnosticSample()" in it })
        withSavedRefactoringDaemon { daemon, start -> savedDiagnosticsChecks.query(daemon, start()) }
    }

    @Then("saved Kotlin diagnostics retain compiler evidence and preserve the workspace")
    fun verifySavedKotlinDiagnostics() {
        savedDiagnosticsChecks.verify()
        assertEquals(before, images())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @Then("saved Kotlin diagnostics require the registered read capability")
    fun verifySavedKotlinDiagnosticsRegistration() {
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        savedDiagnosticsChecks.verifyRegistration(root, compiler)
    }

    @When("the daemon requests the saved Kotlin outline with the bound Java build context")
    fun queryBoundKotlinOutline() {
        val source = root.resolve(path)
        val original = Files.readString(source)
        val saved = original + "\nfun /* 😀 */ outlineLabel(): String = Greeter.message()\n"
        Files.writeString(source, saved)
        Files.writeString(source.resolveSibling("Peer.kt"), original.lineSequence().first() + "\nfun excludedPeer() = 0\n")
        before = images()
        mixedOutlineChecks = KotlinMixedSavedOutlineChecks(path, saved, sha(saved.toByteArray(Charsets.UTF_8)))
        withSavedRefactoringDaemon { daemon, start -> mixedOutlineChecks.query(daemon, start()) }
    }

    @Then("the mixed outline retains its compiler evidence and exact document authority")
    fun verifyBoundKotlinOutline() {
        mixedOutlineChecks.verify()
        assertEquals(before, images())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @Then("the bound outline requires the registered document capability")
    fun verifyBoundKotlinOutlineRegistration() {
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        mixedOutlineChecks.verifyRegistration(root, compiler)
    }

    @When("the daemon completes a partial and an empty Kotlin argument label")
    fun argumentNames() = runQueries(extended = false, argumentNames = true)

    @When("the daemon completes argument labels from compiled Kotlin dependencies")
    fun binaryArgumentNames() = runQueries(extended = false, binaryArgumentNames = true)

    @When("the daemon checks the same Kotlin source with changed Java buffers")
    fun mixedDiagnostics() = runQueries(extended = false, mixedDiagnostics = true)

    @When("the daemon inspects open calls, a receiver and JVM references in Kotlin drafts")
    fun queryExtended() = runQueries(extended = true)

    @When("the daemon checks the missing Kotlin import in an immutable draft")
    fun missingImport() = runQueries(extended = false, quickFix = true)

    @When("the daemon checks JAR and source imports, collisions and classpath drift in the selected compile scope")
    fun scopedMissingImport() = runQueries(extended = false, quickFix = true, scopedImports = true)

    private fun runQueries(
        extended: Boolean,
        quickFix: Boolean = false,
        scopedImports: Boolean = false,
        argumentNames: Boolean = false,
        binaryArgumentNames: Boolean = false,
        mixedDiagnostics: Boolean = false,
    ) {
        val importFixture = if (scopedImports) installScopedImportFixture() else null
        if (scopedImports) before = images()
        val diagnosticsPeer = if (mixedDiagnostics) {
            val source = root.resolve(path)
            val original = Files.readString(source)
            val packageLine = original.lineSequence().first().trim()
            val prefix = path.substringBefore("kotlin/")
            val javaPackage = packageLine.removePrefix("package ").trim()
            val java = "${prefix}java/${javaPackage.replace('.', '/')}/DraftDiagnosticsApi.java"
            val savedJava = "$packageLine; public final class DraftDiagnosticsApi { public static String label() { return \"saved\"; } public static String resolve(int value) { return String.valueOf(value); } public String value(int seed) { return String.valueOf(seed); } public static String staticValue(int seed) { return String.valueOf(seed); } }\n"
            Files.writeString(root.resolve(java), savedJava)
            val importJava = root.resolve("${prefix}java/offer/saved/DraftImportApi.java")
            val peerJava = root.resolve("${prefix}java/offer/peer/DraftImportApi.java")
            Files.createDirectories(importJava.parent)
            Files.createDirectories(peerJava.parent)
            Files.writeString(importJava, "package offer.saved; public final class DraftImportApi {}\n")
            Files.writeString(peerJava, "package offer.peer;\n")
            draft = original + "\nfun javaDraftLabel(): String = /* 😀 */ DraftDiagnosticsApi.label()\nfun javaDraftCall(): Any = /* 😀 */ DraftDiagnosticsApi.resolve(7)\nfun javaDraftCompletion(api: DraftDiagnosticsApi): Any = /* 😀 */ api\n"
            Files.writeString(source, draft)
            before = images()
            java to savedJava
        } else null
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        DaemonSession().use { daemon ->
            fun call(method: String, params: JsonObject) = daemon.dispatch(method, params).jsonObject
            capability = call("server.capabilities", buildJsonObject {}).getValue("methods").jsonArray.map { it.jsonObject }
                .single { it["name"] == JsonPrimitive("intelligence.query") }
            val opened = call("project.open", buildJsonObject {
                put("root", root.toString())
                if (maven) put("mavenRepository", importFixture?.first?.toString() ?: setting("MAVEN_REPOSITORY"))
            })
            if (!maven) {
                val sync = call("project.sync", buildJsonObject {
                    put("buildSystem", "gradle"); put("allowBuildExecution", true)
                    put("expectedSnapshotHash", opened.getValue("snapshotHash")); put("gradleExecutable", setting("GRADLE"))
                    put("gradleUserHome", Files.createDirectory(temp.resolve("gradle-home")).toString())
                    put("sdkHome", compiler.getValue("jdkHome"))
                })
                assertEquals(JsonPrimitive("synchronized"), sync["status"], sync.toString())
            }
            val started = call("kotlin.semantic.start", compiler)
            val context = call("project.context.aggregate", buildJsonObject {
                put("sdkHome", compiler.getValue("jdkHome")); put("expectedSnapshotHash", started.getValue("snapshotHash"))
            })
            assertEquals(JsonPrimitive("available"), context["status"], context.toString())
            expectedContext = context.getValue("contextHash")
            val authority = buildJsonObject {
                put("sdkHome", compiler.getValue("jdkHome")); put("expectedContextHash", expectedContext)
                put("contextSchemaVersion", context.getValue("schemaVersion"))
            }
            fun request(kind: String, text: String, column: Int, version: Int, lineNumber: Int = 3) = buildJsonObject {
                put("requestId", kind); put("kind", kind); put("languageId", "kotlin"); put("path", path)
                put("position", position(column, lineNumber)); put("expectedSnapshotHash", started.getValue("snapshotHash"))
                put("semanticLease", started.getValue("semanticLease")); put("javaContext", authority)
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray { add(buildJsonObject {
                        put("path", path); put("version", version); put("content", text)
                    }) })
                })
            }
            if (diagnosticsPeer != null) {
                assertEquals(JsonPrimitive(true), capability["features"]?.jsonObject?.get("kotlinDraftLocalJavaOverlayDiagnostics"))
                val (java, savedJava) = diagnosticsPeer
                val broken = savedJava.replace("String label() { return \"saved\";", "int label() { return 41;")
                val corrected = savedJava.replace("\"saved\"", "\"draft\"")
                val generation = call("index.status", buildJsonObject {}).getValue("generation")
                fun queryCapturedJava(
                    peer: String,
                    version: Int,
                    expectedHash: String? = null,
                    text: String = draft,
                    kind: String = "diagnostics",
                    extraJava: Map<String, String> = emptyMap(),
                ): JsonObject {
                    val docs = sortedMapOf(path to text, java to peer).apply { putAll(extraJava) }
                    val overlay = sha(docs.entries.joinToString("") { (name, text) ->
                        "$name\u0000$version\u0000$text\u0000"
                    }.toByteArray())
                    return call("intelligence.query", buildJsonObject {
                        put("requestId", "captured-java-$kind-$version"); put("kind", kind)
                        if (kind != "diagnostics") {
                            val marker = when {
                                kind == "quickFix" -> "DraftImportApi"
                                kind != "completion" -> "DraftDiagnosticsApi.resolve("
                                text.contains("DraftDiagnosticsApi.sta") -> "DraftDiagnosticsApi.sta"
                                else -> "api.va"
                            }
                            val callLine = text.lineSequence().indexOfFirst { it.contains(marker) }
                            val line = text.lineSequence().elementAt(callLine)
                            val column = when (kind) {
                                "completion" -> line.indexOf(marker) + marker.length
                                "hover" -> line.indexOf("resolve") + 1
                                "quickFix" -> line.indexOf(marker) + 1
                                else -> line.indexOf("(7)") + 1
                            }
                            put("position", position(column, callLine))
                        }
                        put("languageId", "kotlin"); put("path", path)
                        put("expectedSnapshotHash", started.getValue("snapshotHash"))
                        put("expectedIndexGeneration", generation)
                        put("semanticLease", started.getValue("semanticLease")); put("javaContext", authority)
                        put("expectedDocumentVersion", version); put("expectedDocumentSha256", sha(text.toByteArray()))
                        put("expectedOverlayHash", expectedHash ?: overlay)
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "immutable-editor-overlay")
                            put("documents", buildJsonArray { docs.forEach { (name, text) ->
                                add(buildJsonObject { put("path", name); put("version", version); put("content", text) })
                            } })
                        })
                    })
                }
                val current = queryCapturedJava(broken, 1)
                assertEquals(JsonPrimitive("ready"), current["status"], current.toString())
                assertEquals(JsonPrimitive("main"), current["sourceSetKind"])
                val item = current["items"]!!.jsonArray.single().jsonObject
                assertEquals(JsonPrimitive("KOTLIN_RETURN_TYPE_MISMATCH"), item["code"])
                assertEquals(JsonPrimitive("exact-range"), item["locationPrecision"])
                assertEquals(JsonPrimitive(path), item["location"]!!.jsonObject["path"])
                val captured = current["sourceAuthority"]!!.jsonObject
                val documents = captured["documents"]!!.jsonArray.associate { doc ->
                    val entry = doc.jsonObject
                    entry["path"]!!.jsonPrimitive.content to entry["contentSha256"]
                }
                assertEquals(mapOf(path to JsonPrimitive(sha(draft.toByteArray())), java to JsonPrimitive(sha(broken.toByteArray()))), documents)
                val stale = queryCapturedJava(corrected, 2, captured["overlayHash"]!!.jsonPrimitive.content)
                assertEquals(JsonPrimitive("refused"), stale["status"])
                assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), stale["error"]!!.jsonObject["code"])
                val clean = queryCapturedJava(corrected, 2)
                assertEquals(JsonPrimitive("ready"), clean["status"], clean.toString())
                assertEquals(emptyList(), clean["items"]!!.jsonArray.toList())
                val malformed = broken.replace("return 41;", "return \"invalid\";")
                for (text in listOf(draft, draft.replace("DraftDiagnosticsApi.label()", "missingCapturedHelper()"))) {
                    val failure = queryCapturedJava(malformed, 3, text = text)
                    assertEquals(JsonPrimitive("refused"), failure["status"], failure.toString())
                    assertEquals(JsonPrimitive("jvm.javaCompilationFailed"), failure["error"]!!.jsonObject["code"])
                }
                val changedReturn = savedJava.replace("String resolve(int value) { return String.valueOf(value);",
                    "int resolve(int value) { return value;")
                assertTrue(changedReturn != savedJava)
                for ((kind, capabilityName) in mapOf(
                    "hover" to "kotlinDraftLocalJavaOverlayHover",
                    "signatureHelp" to "kotlinDraftLocalJavaOverlaySignatureHelp",
                )) {
                    assertEquals(JsonPrimitive(true), capability["features"]?.jsonObject?.get(capabilityName))
                    for ((offset, peer) in listOf(savedJava, changedReturn).withIndex()) {
                        val result = queryCapturedJava(peer, 5 + offset, kind = kind)
                        assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                        assertEquals(JsonPrimitive("main"), result["sourceSetKind"])
                        if (kind == "hover") {
                            val contents = result.getValue("contents").jsonArray.single().jsonObject
                            val descriptor = if (offset == 0) "Ljava/lang/String;" else "I"
                            val packageName = draft.lineSequence().first().removePrefix("package ").trim()
                            assertEquals(JsonPrimitive("$packageName.DraftDiagnosticsApi#resolve(I)$descriptor"), contents["value"])
                        } else {
                            val signature = result.getValue("signatures").jsonArray.single().jsonObject
                            val returnType = if (offset == 0) "String" else "Int"
                            assertEquals(JsonPrimitive("fun resolve(Int): $returnType"), signature["label"])
                            assertEquals(JsonPrimitive(0), result["activeParameter"])
                        }
                    }
                    val invalidJava = changedReturn.replace("return value;", "return \"invalid\";")
                    val failure = queryCapturedJava(invalidJava, 7, kind = kind)
                    assertEquals(JsonPrimitive("refused"), failure["status"], failure.toString())
                }
                assertEquals(JsonPrimitive(true), capability["features"]?.jsonObject?.get("kotlinDraftLocalJavaOverlayCompletion"))
                val renamedMethod = savedJava.replace("String value(int seed) { return String.valueOf(seed);",
                    "int variant(int seed) { return seed;")
                val unfinished = draft.replace("/* 😀 */ api\n", "/* 😀 */ api.va(7)\n")
                assertTrue(renamedMethod != savedJava && unfinished != draft)
                for ((offset, peer) in listOf(savedJava, renamedMethod).withIndex()) {
                    val completion = queryCapturedJava(peer, 8 + offset, text = unfinished, kind = "completion")
                    assertEquals(JsonPrimitive("ready"), completion["status"], completion.toString())
                    assertEquals(JsonPrimitive("main"), completion["sourceSetKind"])
                    val method = if (offset == 0) "value" else "variant"
                    val returnType = if (offset == 0) "String" else "Int"
                    val item = completion.getValue("items").jsonArray.single().jsonObject
                    assertEquals(JsonPrimitive(method), item["label"])
                    assertEquals(JsonPrimitive(method), item["insertText"])
                    assertEquals(JsonPrimitive("fun $method(Int): $returnType"), item["detail"])
                }
                val renamedStatic = savedJava.replace("String staticValue(int seed) { return String.valueOf(seed);",
                    "int staticVariant(int seed) { return seed;")
                val staticCall = draft.replace("/* 😀 */ api\n", "/* 😀 */ DraftDiagnosticsApi.sta(7)\n")
                assertTrue(renamedStatic != savedJava && staticCall != draft)
                for ((offset, peer) in listOf(savedJava, renamedStatic).withIndex()) {
                    val completion = queryCapturedJava(peer, 10 + offset, text = staticCall, kind = "completion")
                    assertEquals(JsonPrimitive("ready"), completion["status"], completion.toString())
                    assertEquals(JsonPrimitive("main"), completion["sourceSetKind"])
                    val method = if (offset == 0) "staticValue" else "staticVariant"
                    val returnType = if (offset == 0) "String" else "Int"
                    val item = completion.getValue("items").jsonArray.single().jsonObject
                    assertEquals(JsonPrimitive(method), item["label"])
                    assertEquals(JsonPrimitive(method), item["insertText"])
                    assertEquals(JsonPrimitive("fun $method(Int): $returnType"), item["detail"])
                }
                assertEquals(JsonPrimitive(true), capability["features"]?.jsonObject?.get("kotlinDraftLocalJavaOverlayAddMissingImport"))
                val importDraft = draft + "\nprivate val selectedImport: DraftImportApi? = null\n"
                val imports = "${path.substringBefore("kotlin/")}java/offer"
                val movedType = mapOf("$imports/saved/DraftImportApi.java" to "package offer.draft; public final class DraftImportApi {}\n")
                val quickFix = queryCapturedJava(savedJava, 12, text = importDraft, kind = "quickFix", extraJava = movedType)
                assertEquals(JsonPrimitive("ready"), quickFix["status"], quickFix.toString())
                assertEquals(JsonPrimitive("main"), quickFix["sourceSetKind"])
                val action = quickFix.getValue("actions").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive("offer.draft.DraftImportApi"), action["qualifiedName"])
                assertEquals(JsonPrimitive("editor-buffer"), action["writeAuthority"])
                assertEquals(JsonPrimitive(path), action["path"])
                assertEquals(JsonPrimitive("\nimport offer.draft.DraftImportApi\n"), action["edit"]!!.jsonObject["newText"])
                val rivals = movedType + ("$imports/peer/DraftImportApi.java" to "package offer.peer; public final class DraftImportApi {}\n")
                val ambiguous = queryCapturedJava(savedJava, 13, text = importDraft, kind = "quickFix", extraJava = rivals)
                assertEquals(JsonPrimitive("refused"), ambiguous["status"], ambiguous.toString())
                assertEquals(JsonPrimitive("kotlin.missingImportAmbiguous"), ambiguous["error"]!!.jsonObject["code"])
                return
            }
            if (argumentNames || binaryArgumentNames) {
                val packageLine = draft.lineSequence().first { it.startsWith("package ") }
                val packageName = packageLine.removePrefix("package ").trim()
                val declarations = draft + if (binaryArgumentNames) {
                    "private fun padStart(length: Int): Int = length\n"
                } else """
                    private fun blendLabel(seed: Int, note: String): String = seed.toString() + note
                    private fun blendLabel(seed: String, amount: Int): String = seed + amount
                    private class LabelBox(val payload: String, val copies: Int)
                    internal class GenericLabelBox<T>(val payload: T, val copies: Int)
                    private typealias LabelBoxAlias = LabelBox
                    internal typealias GenericLabelBoxAlias<T> = GenericLabelBox<T>
                """.trimIndent() + "\n"
                val declarationsWithImport = declarations.replaceFirst(
                    packageLine,
                    "$packageLine\n\nimport $packageName.GenericLabelBoxAlias as ImportedGenericLabelBoxAlias",
                )
                val cases = if (binaryArgumentNames) listOf(
                    Triple("kotlin.Pair(fi|ZZ = \"x\", second = 1).first", "first", "first"),
                    Triple("Pair(|, second = 1).first", "first", "first = "),
                    Triple("Pair(se|ZZ = 1, first = \"x\").first", "second", "second"),
                    Triple("Pair(fi|ZZ = \"x\" // keep the comment\n).first", "first", "first"),
                    Triple("Pair(fi| /* keep the comment */).first", "first", "first = "),
                    Triple("\"x\".padStart(le|ZZ = 5)", "length", "length"),
                    Triple("\"x\".padStart(|)", "length", "length = "),
                ) else listOf(
                    Triple("blendLabel(41, no|ZZ = \"x\")", "note", "note"),
                    Triple("blendLabel(\"x\", |)", "amount", "amount = "),
                    Triple("blendLabel(\"x\", |", "amount", "amount = "),
                    Triple("blendLabel(|)", "seed", "seed = "),
                    Triple("blendLabel(|", "seed", "seed = "),
                    Triple("blendLabel(|, note = \"x\")", "seed", "seed = "),
                    Triple("LabelBox(pa|ZZ = \"x\").payload", "payload", "payload"),
                    Triple("LabelBox(pa|).payload", "payload", "payload = "),
                    Triple("GenericLabelBox<String>(pa|).payload", "payload", "payload = "),
                    Triple("GenericLabelBox(pa|ZZ = \"x\").payload.trim()", "payload", "payload"),
                    Triple("LabelBoxAlias(pa|).payload", "payload", "payload = "),
                    Triple("LabelBoxAlias(pa|ZZ = \"x\").payload", "payload", "payload"),
                    Triple("ImportedGenericLabelBoxAlias(pa|ZZ = \"x\").payload.trim()", "payload", "payload"),
                    Triple("GenericLabelBoxAlias(pa|).payload", "payload", "payload = "),
                    Triple("ImportedGenericLabelBoxAlias<String>(pa|ZZ = \"x\")?.payload ?: \"\"", "payload", "payload"),
                )
                for ((ordinal, case) in cases.withIndex()) {
                    val (expression, name, insertion) = case
                    val line = "private fun sample(): String = /* 😀 */ $expression"
                    val column = line.indexOf('|')
                    val source = if (expression.startsWith("ImportedGenericLabelBoxAlias")) declarationsWithImport else declarations
                    val row = source.count { it == '\n' }
                    val text = source + line.replace("|", "") + "\n"
                    val result = call("intelligence.query", request("completion", text, column, 90 + ordinal, row))
                    assertEquals(JsonPrimitive("ready"), result["status"], "$expression $result")
                    val items = result.getValue("items").jsonArray.map { it.jsonObject }
                    val item = items.single { it["label"] == JsonPrimitive(name) }
                    if (expression in setOf("blendLabel(|)", "blendLabel(|")) {
                        assertEquals(setOf("seed", "note", "amount"), items.map { it.getValue("label").jsonPrimitive.content }.toSet())
                        val types = item.getValue("detail").jsonPrimitive.content.split(" | ").toSet()
                        assertEquals(setOf("seed: Int", "seed: String"), types)
                    }
                    assertEquals(JsonPrimitive(name), item["label"])
                    assertEquals(JsonPrimitive("parameter"), item["symbolKind"])
                    assertEquals(JsonPrimitive(insertion), item["insertText"])
                    val range = item.getValue("replacementRange").jsonObject
                    val prefixWidth = if ("|ZZ" in expression || "pa|" in expression || "fi|" in expression) 2 else 0
                    val suffixWidth = if ("|ZZ" in expression) 2 else 0
                    assertEquals(position(column - prefixWidth, row), range["start"])
                    assertEquals(position(column + suffixWidth, row), range["end"])
                }
                return
            }
            if (quickFix) {
                fun missingType(name: String, version: Int): Pair<JsonObject, String> {
                    val text = Files.readString(root.resolve(path)).trimEnd() + "\n\nprivate val sample: $name? = null\n"
                    val row = text.trimEnd().lines().lastIndex
                    val column = text.lines()[row].indexOf(name)
                    return JsonObject(request("quickFix", text, column, version, row) + mapOf(
                        "expectedDocumentVersion" to JsonPrimitive(version),
                        "expectedDocumentSha256" to JsonPrimitive(sha(text.toByteArray())),
                    )) to text
                }
                if (importFixture != null) {
                    val allowed = linkedMapOf(
                        "BinaryWidget" to "external.widgets.BinaryWidget",
                        "SourceWidget" to "workspace.shared.SourceWidget",
                        "LocalWidget" to "workspace.local.LocalWidget",
                    )
                    for ((name, expected) in allowed) {
                        val (query, text) = missingType(name, 35)
                        val result = call("intelligence.query", query)
                        assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                        val action = result.getValue("actions").jsonArray.single().jsonObject
                        assertEquals(JsonPrimitive(expected), action["qualifiedName"])
                        assertEquals(JsonPrimitive("editor-buffer"), action["writeAuthority"])
                        assertEquals(JsonPrimitive("\nimport $expected\n"), action.getValue("edit").jsonObject["newText"])
                        val document = result.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray.single().jsonObject
                        assertEquals(JsonPrimitive(35), document["version"])
                        assertEquals(JsonPrimitive(sha(text.toByteArray())), document["contentSha256"])
                        assertFalse("planId" in result || "transactionId" in result)
                    }
                    assertEquals(JsonPrimitive(true), capability.getValue("features").jsonObject["kotlinDraftAddMissingImportJarAndWorkspaceTypes"])
                    val denied = linkedMapOf(
                        "Clash" to "kotlin.missingImportAmbiguous",
                        "DuplicateWidget" to "kotlin.missingImportAmbiguous",
                        "HiddenWidget" to "kotlin.missingImportUnavailable",
                    )
                    for ((name, expected) in denied) {
                        val result = call("intelligence.query", missingType(name, 36).first)
                        assertEquals(JsonPrimitive(expected), result.getValue("error").jsonObject["code"], result.toString())
                        assertFalse("actions" in result)
                    }
                    val (query, _) = missingType("BinaryWidget", 37)
                    val archive = importFixture.second
                    val bytes = Files.readAllBytes(archive)
                    try {
                        Files.write(archive, byteArrayOf(1), StandardOpenOption.APPEND)
                        val result = call("intelligence.query", query)
                        assertEquals(JsonPrimitive("refused"), result["status"], result.toString())
                        val code = result.getValue("error").jsonObject.getValue("code").jsonPrimitive.content
                        assertTrue(code.endsWith("Stale") || code.endsWith("EvidenceChanged"), result.toString())
                        assertFalse("actions" in result)
                    } finally {
                        Files.write(archive, bytes)
                    }
                    return
                }
                val (request, text) = missingType("LocalDate", 31)
                val proposed = call("intelligence.query", request)
                assertEquals(JsonPrimitive(true), capability.getValue("features").jsonObject["kotlinDraftAddMissingImport"])
                assertEquals(JsonPrimitive(false), capability["writesWorkspace"])
                assertEquals(JsonPrimitive("ready"), proposed["status"], proposed.toString())
                assertEquals(JsonPrimitive("compiler"), proposed["evidence"])
                assertEquals(expectedContext, proposed["contextHash"])
                val document = proposed.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive(31), document["version"])
                assertEquals(JsonPrimitive(sha(text.toByteArray())), document["contentSha256"])
                val action = proposed.getValue("actions").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive("kotlin.addMissingImport"), action["id"])
                assertEquals(JsonPrimitive("java.time.LocalDate"), action["qualifiedName"])
                assertEquals(JsonPrimitive("editor-buffer"), action["writeAuthority"])
                assertEquals(JsonPrimitive(path), action["path"])
                val edit = action.getValue("edit").jsonObject
                assertEquals(buildJsonObject { put("start", position(0, 1)); put("end", position(0, 1)) }, edit["range"])
                assertEquals(JsonPrimitive("\nimport java.time.LocalDate\n"), edit["newText"])
                assertFalse("planId" in proposed || "transactionId" in proposed)
                val (collision, _) = missingType("Date", 32)
                val negative = listOf(
                    collision to "kotlin.missingImportAmbiguous",
                    JsonObject(request + ("expectedDocumentVersion" to JsonPrimitive(30))) to "kotlin.draftAuthorityStale",
                    JsonObject(request + ("expectedDocumentSha256" to JsonPrimitive("0".repeat(64)))) to "kotlin.draftAuthorityStale",
                )
                for ((probe, code) in negative) {
                    val result = call("intelligence.query", probe)
                    assertEquals(JsonPrimitive(code), result.getValue("error").jsonObject["code"], result.toString())
                    assertFalse("actions" in result)
                }
                return
            }
            val line = draft.lines()[3]
            if (extended) {
                val qualified = draft.replace("    private fun draftJoinWrong",
                    "    private fun draftValue(): String = \"value\"\n    private fun draftJoinWrong")
                fun probe(key: String, kind: String, text: String, column: Int, row: Int = 3) {
                    val version = 30 + extension.size
                    extension[key] = Triple(call("intelligence.query", request(kind, text, column, version, row)), text, version)
                }
                val open = qualified.replace("draftJoin(\"a\", 7)", "draftJoin(")
                val comma = qualified.replace("draftJoin(\"a\", 7)", "draftJoin(\"a\", ")
                val dot = qualified.replace("draftJoin(\"a\", 7)", "this.")
                val overload = open.replace("    private fun draftValue",
                    "    private fun draftJoin(value: Boolean): String = value.toString()\n    private fun draftValue")
                probe("open", "signatureHelp", open, open.lines()[3].length)
                probe("comma", "signatureHelp", comma, comma.lines()[3].length)
                probe("receiver", "completion", dot, dot.lines()[3].length)
                probe("jvm", "hover", qualified, qualified.lines()[4].indexOf("fromJava") + 1, 4)
                probe("ambiguous", "signatureHelp", overload, overload.lines()[3].length)
                return
            }
            val column = line.indexOf("draftJoin")
            val incomplete = draft.replace("draftJoin(\"a\", 7)", "draftJo(\"a\", 7)")
            completion = call("intelligence.query", request("completion", incomplete, column + "draftJo".length, 17))
            val hoverRequest = request("hover", draft, column + 1, 18)
            hover = call("intelligence.query", hoverRequest)
            signature = call("intelligence.query", request("signatureHelp", draft, line.indexOf(", 7") + 2, 18))
            val old = JsonPrimitive("0".repeat(64))
            stale = call("intelligence.query", JsonObject(hoverRequest + ("expectedSnapshotHash" to old)))
            staleContext = call("intelligence.query", JsonObject(hoverRequest + ("javaContext" to
                JsonObject(authority + ("expectedContextHash" to old)))))
        }
    }

    @When("the daemon moves the saved top-level function with a {string} consumer")
    fun moveSavedFunction(consumerKind: String) {
        val kotlinRoot = if (maven) "app/src/main/kotlin" else "lib/src/main/kotlin"
        val source = "$kotlinRoot/fixture/pricing/Invoice.kt"
        val destination = "$kotlinRoot/fixture/accounting/Invoice.kt"
        val samePackage = consumerKind in setOf("same-package Kotlin caller", "same-package wildcard", "qualified and same-package Kotlin calls")
        val qualifiedOnly = consumerKind == "qualified Kotlin call"
        val qualifiedAndUnqualified = consumerKind in setOf("qualified and imported Kotlin calls", "qualified and same-package Kotlin calls")
        val unprovenQualifiedSpelling = consumerKind == "unproven qualified Kotlin spelling"
        val retainWildcard = consumerKind in setOf("same-package wildcard", "wildcard retains other imports")
        val replaceWildcard = consumerKind == "obsolete wildcard"
        val removeWildcard = consumerKind == "obsolete wildcard with explicit import"
        val wildcard = "import fixture.pricing.*"
        val wildcardStringDecoy = consumerKind == "wildcard string decoy"
        val ownSourceImports = consumerKind.startsWith("moved source ")
        val keepSourceWildcard = consumerKind == "moved source with surviving wildcard"
        val aliasSourceHelper = consumerKind == "moved source with aliased helper"
        val sourceWildcard = "import fixture.pricing.* // source wildcard comment"
        val implicitPackage = consumerKind == "moved source with implicit package bindings"
        val explicitPackage = consumerKind == "moved source with explicit package import"
        val qualifiedPackage = consumerKind == "moved source with qualified package call"
        val conflictingPackage = consumerKind == "moved source with conflicting package overload"
        val usesOriginalPackage = implicitPackage || explicitPackage || qualifiedPackage || conflictingPackage
        val importOnly = consumerKind.startsWith("sibling imports ")
        val keepPackage = consumerKind == "sibling imports with surviving package"
        val noCallers = consumerKind == "sibling imports only"
        val idle = "$kotlinRoot/fixture/consumer/Idle.kt"
        val idleBefore = """
            package fixture.consumer

            import fixture.pricing.* // wildcard comment
            import fixture.pricing.price as uncalled // alias comment
            import fixture.pricing.price // explicit comment

            fun idle(): Int = 7
        """.trimIndent() + "\n"
        val idleAfter = idleBefore
            .let { if (keepPackage) it else it.replace("import fixture.pricing.*", "") }
            .replace("import fixture.pricing.price", "import fixture.accounting.price")
        val consumerPackage = if (samePackage) "pricing" else "consumer"
        val consumer = "$kotlinRoot/fixture/$consumerPackage/InvoiceUse.kt"
        val body = when (consumerKind) {
            "callable reference", "same-package Kotlin caller", "same-package wildcard" -> "fun price(): Int { val callback: () -> Int = /* 😀 */ ::seed; return callback() }\n" +
                "private fun seed(): Int = 41\n"
            "unverified Kotlin callable reference" -> "import kotlin.math.abs\n\n" +
                "fun price(): Int { val callback: (Int) -> Int = ::abs; return callback(-41) }\n"
            else -> "fun price(): Int = 41\n"
        }
        val invoice = if (usesOriginalPackage) {
            val imports = when {
                explicitPackage -> "import fixture.pricing.shipping // existing import comment\n\n"
                conflictingPackage -> "import fixture.peer.shipping\n\n"
                else -> ""
            }
            val code = when {
                implicitPackage -> "val callback: () -> Int = /* 😀 */ ::shipping; val quote: Quote = Quote(adjustment); " +
                    "return 39 + shipping() + callback() + quote.value"
                explicitPackage -> "return shipping() + 40"
                conflictingPackage -> "return shipping(1, 2) + shipping(\"text\")"
                else -> "return fixture.pricing.shipping() + 40"
            }
            "package fixture.pricing // package comment\n\n$imports" +
                "fun price(): Int { $code }\n"
        } else "package fixture.pricing\n\n" + if (ownSourceImports) {
            val alias = if (aliasSourceHelper) "import fixture.pricing.seed as localSeed // source alias comment\n" else ""
            val helper = if (aliasSourceHelper) "localSeed" else "seed"
            val oldPackageCall = if (keepSourceWildcard) " + shipping() - 1" else ""
            "$sourceWildcard\n$alias\n" +
                "fun price(): Int { val callback: (Int) -> Int = /* 😀 */ ::$helper; return callback(2)$oldPackageCall }\n" +
                "private fun seed(depth: Int): Int = if (depth == 0) 41 else /* 😀 */ fixture.pricing.seed(depth - 1)\n"
        } else body
        val imports = when (consumerKind) {
            "same-package Kotlin caller", "qualified Kotlin call", "qualified and same-package Kotlin calls", "unproven qualified Kotlin spelling", "wildcard string decoy" -> ""
            "same-package wildcard", "wildcard retains other imports", "obsolete wildcard" -> "$wildcard\n\n"
            "obsolete wildcard with explicit import" -> "$wildcard\nimport fixture.pricing.price\n\n"
            else -> "import fixture.pricing.price\n\n"
        }
        val consumerBefore = "package fixture.$consumerPackage\n\n$imports" + when {
            unprovenQualifiedSpelling ->
                "fun total(): Int = fixture.pricing.price() + 1 // fixture.pricing.price()\n"
            qualifiedOnly ->
                "fun total(): Int = /* 😀 */ fixture.pricing.price() + fixture.pricing.price() - 40\n"
            wildcardStringDecoy ->
                "val message = \"\"\"\n$wildcard\n\"\"\"\nfun total(): Int = fixture.pricing.price() + 1\n"
            consumerKind == "wildcard retains other imports" ->
                "fun total(): Int = price() + shipping() + /* 😀 */ fixture.pricing.price() - 41\n"
            replaceWildcard || removeWildcard ->
                "fun total(): Int = price() + /* 😀 */ fixture.pricing.price() - 40\n"
            qualifiedAndUnqualified || consumerKind == "callable reference" || samePackage ->
                "private class Peer { fun price(): Int = 1 }\n" +
                    "fun total(): Int { val peer: () -> Int = Peer()::price; val selected: () -> Int = /* 😀 */ ::price; " +
                    "return peer() + selected() + price() - selected()" +
                    (if (qualifiedAndUnqualified) " + /* 😀 */ fixture.pricing.price() - 41" else "") + " }\n"
            else -> "fun invoiceTotal(): Int = price() + 1\n"
        }
        fun write(file: String, text: String) {
            val target = root.resolve(file)
            Files.createDirectories(target.parent)
            Files.writeString(target, text)
        }
        if (!maven) {
            val greeter = root.resolve(path)
            Files.writeString(greeter, Files.readString(greeter).replace("Helper.fromJava()", "Bridge.fromJava()"))
            write("lib/src/main/java/fixture/Bridge.java",
                "package fixture; public final class Bridge { public static String fromJava() { return Helper.fromJava(); } }")
        }
        write(source, invoice)
        if (!noCallers) write(consumer, consumerBefore)
        if (importOnly) write(idle, idleBefore)
        if (consumerKind == "wildcard retains other imports" || keepPackage || keepSourceWildcard || usesOriginalPackage) {
            val supportingDeclarations = when {
                implicitPackage -> "val adjustment: Int = 1\nclass Quote(val value: Int)\n"
                conflictingPackage -> "fun shipping(value: Int, extra: Int): Int = value + extra\n" +
                    "fun shipping(value: String): Int = 79\n"
                else -> ""
            }
            if (conflictingPackage) write("$kotlinRoot/fixture/peer/PeerShipping.kt",
                "package fixture.peer\n\nfun shipping(value: Any): Int = 100\n")
            write("$kotlinRoot/fixture/pricing/Shipping.kt",
                "package fixture.pricing\n\nfun shipping(): Int = 1\n" + supportingDeclarations)
        }
        val javaRoot = if (maven) "app/src/main/java" else "lib/src/main/java"
        val javaConsumer = "$javaRoot/fixture/consumer/JavaInvoice.java"
        val javaBefore = when (consumerKind) {
            "Java call" -> """
                package fixture.consumer;
                import fixture.pricing.InvoiceKt;
                import static fixture.pricing.InvoiceKt.price;
                public final class JavaInvoice {
                    public static int total() { return /* 😀 */ price() + InvoiceKt.price() + fixture.pricing.InvoiceKt.price(); }
                    public static int unrelated() { return Math.abs(-2); }
                }
            """.trimIndent()
            "Java method reference" -> """
                package fixture.consumer;
                import fixture.pricing.InvoiceKt;
                public final class JavaInvoice {
                    public static java.util.function.IntSupplier imported() { return /* 😀 */ InvoiceKt::price; }
                    public static java.util.function.IntSupplier qualified() { return fixture.pricing.InvoiceKt::price; }
                    public static java.util.function.IntUnaryOperator unrelated() { return Math::abs; }
                }
            """.trimIndent()
            "serializable Java method reference" -> """
                package fixture.consumer;
                public final class JavaInvoice {
                    public static java.util.function.IntSupplier total() {
                        return (java.util.function.IntSupplier & java.io.Serializable) fixture.pricing.InvoiceKt::price;
                    }
                }
            """.trimIndent()
            else -> null
        }
        if (javaBefore != null) write(javaConsumer, javaBefore)
        before = images()
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val authority = start()
            val request = JsonObject(authority + buildJsonObject {
                put("operation", "moveDeclaration"); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("kotlinMovePosition", buildJsonObject {
                    put("path", source)
                    put("position", position(4, invoice.lines().indexOfFirst { it.startsWith("fun price(") }))
                })
                put("arguments", buildJsonObject {
                    put("targetPackage", "fixture.accounting"); put("acceptExternalConsumerRisk", true)
                })
            })
            val journal = root.resolve(".refactorkit/transactions")
            val refusalCode = when (consumerKind) {
                "unverified Kotlin callable reference" -> "kotlin.moveFunctionCallableReferenceUnsupported"
                "serializable Java method reference" -> "kotlin.moveFunctionJavaConsumerUnsupported"
                "unproven qualified Kotlin spelling" -> "kotlin.moveFunctionConsumerShapeUnsupported"
                "moved source with conflicting package overload" -> "kotlin.moveOutboundBindingChanged"
                else -> null
            }
            if (refusalCode != null) {
                val refusal = runCatching { call("refactor.preview", request) }.exceptionOrNull() as? JsonRpcException
                    ?: error("Expected a typed move refusal")
                assertEquals(JsonPrimitive(refusalCode), refusal.data?.jsonObject?.get("refusalCode"), refusal.message)
                assertFalse(Files.exists(journal))
                return@withSavedRefactoringDaemon
            }
            val preview = call("refactor.preview", request)
            assertEquals(JsonPrimitive("PREVIEW"), preview["status"], preview.toString())
            assertEquals(JsonPrimitive("managed-stable"), preview["managedWriteAuthority"])
            val caps = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("name").jsonPrimitive.content }
            val discovery = caps.getValue("refactor.preview").getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), discovery["kotlinSavedTopLevelFunctionMove"])
            assertEquals(JsonPrimitive(true), discovery["kotlinSavedTopLevelFunctionMoveLocalJavaSource"])
            assertEquals(JsonPrimitive(true), discovery["kotlinSavedTopLevelFunctionMoveLeaseRebind"])
            assertEquals(JsonPrimitive(true), caps.getValue("refactor.apply").getValue("features")
                .jsonObject["kotlinSavedTopLevelFunctionMoveVerifiedApply"])
            val affected = setOf(source, destination) + listOfNotNull(
                consumer.takeUnless { noCallers },
                idle.takeIf { importOnly },
                javaConsumer.takeIf { javaBefore != null },
            )
            assertEquals(affected, preview.getValue("affectedFiles").jsonArray.map {
                it.jsonPrimitive.content
            }.toSet())
            val edit = preview.getValue("structuredDiff").jsonArray.map { it.jsonObject }
                .single { it["type"] == JsonPrimitive("renameFile") }
            assertEquals(JsonPrimitive(source), edit["path"])
            assertEquals(JsonPrimitive(destination), edit["newPath"])
            assertEquals(before, images())
            assertFalse(Files.exists(journal))
            val planId = "planId" to preview.getValue("planId")
            assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
            val stale = runCatching { call("refactor.apply", JsonObject(authority + planId)) }.exceptionOrNull() as? JsonRpcException
                ?: error("Expected stale move authority refusal")
            assertEquals(JsonPrimitive("kotlin.moveAuthorityStale"), stale.data?.jsonObject?.get("refusalCode"))
            assertFalse(Files.exists(journal))
            val rebound = start()
            assertEquals(authority["javaContext"], rebound["javaContext"])
            assertEquals(authority["expectedSnapshotHash"], rebound["expectedSnapshotHash"])
            val applied = call("refactor.apply", JsonObject(rebound + planId))
            assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
            assertTrue(applied.getValue("diagnostics").jsonArray.none { it.jsonObject["severity"] == JsonPrimitive("error") })
            val moved = applied.getValue("changedFiles").jsonArray.map { it.jsonObject }
                .single { it["change"] == JsonPrimitive("move") }
            assertEquals(JsonPrimitive(source), moved["previousPath"])
            assertEquals(JsonPrimitive(destination), moved["path"])
            assertFalse(Files.exists(root.resolve(source)))
            var movedInvoice = invoice.replace("package fixture.pricing", "package fixture.accounting")
            if (ownSourceImports) {
                movedInvoice = movedInvoice.replace("fixture.pricing.seed", "fixture.accounting.seed")
                if (!keepSourceWildcard) movedInvoice = movedInvoice.replace(sourceWildcard, " // source wildcard comment")
            }
            if (implicitPackage) {
                val header = "package fixture.accounting // package comment\n"
                movedInvoice = movedInvoice.replace(header,
                    header + "import fixture.pricing.Quote\nimport fixture.pricing.adjustment\nimport fixture.pricing.shipping\n")
            }
            assertEquals(movedInvoice, Files.readString(root.resolve(destination)))
            val relocatedCalls = consumerBefore.replace("fixture.pricing.price()", "fixture.accounting.price()")
            val consumerAfter = when {
                retainWildcard -> relocatedCalls.replace("$wildcard\n", "$wildcard\nimport fixture.accounting.price\n")
                replaceWildcard -> relocatedCalls.replace(wildcard, "import fixture.accounting.price")
                removeWildcard -> relocatedCalls.replace(wildcard, "")
                    .replace("import fixture.pricing.price", "import fixture.accounting.price")
                samePackage -> relocatedCalls.replace(
                    "package fixture.pricing\n", "package fixture.pricing\nimport fixture.accounting.price\n",
                )
                else -> relocatedCalls.replace("import fixture.pricing.price", "import fixture.accounting.price")
            }
            if (!noCallers) assertEquals(consumerAfter, Files.readString(root.resolve(consumer)))
            if (importOnly) assertEquals(idleAfter, Files.readString(root.resolve(idle)))
            if (javaBefore != null) assertEquals(javaBefore.replace("fixture.pricing", "fixture.accounting"),
                Files.readString(root.resolve(javaConsumer)))
            val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
            assertEquals(JsonPrimitive("rolledBack"), rollback["status"])
            if (usesOriginalPackage) {
                assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
            }
            val restored = rollback.getValue("changedFiles").jsonArray.map { it.jsonObject }
                .single { it["change"] == JsonPrimitive("move") }
            assertEquals(JsonPrimitive(destination), restored["previousPath"])
            assertEquals(JsonPrimitive(source), restored["path"])
            assertFalse(Files.exists(root.resolve(destination)))
            savedRefactoringRolledBack = true
        }
    }

    @When("the daemon moves a saved Kotlin class with {string} consumers")
    fun moveSavedType(references: String) {
        val mixed = references != "imported"
        val local = references == "including the moved file and unused imports"
        val staticJavaImports = references == "static Java imports"
        val friendAccess = references == "production and test dependency with Kotlin friend access"
        val testCallers = friendAccess || references == "production and test dependency"
        val middleModule = testCallers || references == "upstream and downstream production dependency"
        val downstream = middleModule || references == "production dependency"
        if (downstream) {
            if (maven) {
                val rootPom = root.resolve("pom.xml")
                Files.writeString(rootPom, Files.readString(rootPom).replace(
                    "<module>app</module>", "<module>lib</module><module>app</module>",
                ))
                val appPom = root.resolve("app/pom.xml")
                val template = Files.readString(appPom)
                Files.createDirectories(root.resolve("lib"))
                Files.writeString(root.resolve("lib/pom.xml"), template.replaceFirst("<artifactId>app</artifactId>", "<artifactId>lib</artifactId>"))
                Files.writeString(appPom, template.replaceFirst("<dependencies>", "<dependencies>" +
                    "<dependency><groupId>ide.mixed</groupId><artifactId>lib</artifactId><version>1.0</version></dependency>"))
            } else {
                val library = Files.readString(root.resolve("lib/build.gradle"))
                Files.writeString(root.resolve("app/build.gradle"), library + "\ndependencies { implementation project(':lib') }\n")
            }
        }
        if (middleModule) {
            if (maven) {
                val rootPom = root.resolve("pom.xml")
                Files.writeString(rootPom, Files.readString(rootPom).replace(
                    "<module>lib</module>", "<module>base</module><module>lib</module>",
                ))
                val libPom = root.resolve("lib/pom.xml")
                val template = Files.readString(libPom)
                Files.createDirectories(root.resolve("base"))
                Files.writeString(root.resolve("base/pom.xml"), template.replaceFirst("<artifactId>lib</artifactId>", "<artifactId>base</artifactId>"))
                Files.writeString(libPom, template.replaceFirst("<dependencies>", "<dependencies>" +
                    "<dependency><groupId>ide.mixed</groupId><artifactId>base</artifactId><version>1.0</version></dependency>"))
            } else {
                val settings = root.resolve("settings.gradle")
                Files.writeString(settings, Files.readString(settings) + "\ninclude 'base'\n")
                val libScript = root.resolve("lib/build.gradle")
                val template = Files.readString(libScript)
                Files.createDirectories(root.resolve("base"))
                Files.writeString(root.resolve("base/build.gradle"), template)
                Files.writeString(libScript, template.replaceFirst("plugins {", "plugins { id 'java-library';") +
                    "\ndependencies { api project(':base') }\n")
            }
            val base = root.resolve("base/src/main/kotlin/fixture/foundation/BaseRates.kt")
            Files.createDirectories(base.parent)
            Files.writeString(base, "package fixture.foundation\nobject BaseRates { fun neutral(): Int = 1 }\n")
        }
        if (testCallers && maven) {
            val appPom = root.resolve("app/pom.xml")
            val basedir = "${'$'}{project.basedir}"
            Files.writeString(appPom, Files.readString(appPom).replaceFirst("</executions>",
                "<execution><id>kotlin-test-compile</id><phase>process-test-sources</phase>" +
                    "<goals><goal>test-compile</goal></goals><configuration><sourceDirs>" +
                    "<sourceDir>$basedir/src/test/kotlin</sourceDir><sourceDir>$basedir/src/test/java</sourceDir>" +
                    "</sourceDirs></configuration></execution></executions>"))
        }
        val comment = if (mixed) " // fixture.pricing.PublicInvoice in a comment" else ""
        val secondKotlinType = if (mixed) "fixture.pricing.PublicInvoice" else "Invoice"
        val secondJavaType = if (mixed) "fixture.pricing.PublicInvoice" else "PublicInvoice"
        val module = if (maven && !downstream) "app" else "lib"
        val consumerModule = if (downstream) "app" else module
        val source = "$module/src/main/kotlin/fixture/pricing/Invoice.kt"
        val destination = source.replace("/pricing/", "/accounting/")
        val kotlinCaller = "$consumerModule/src/main/kotlin/fixture/client/InvoiceUse.kt"
        val javaCaller = "$consumerModule/src/main/java/fixture/client/InvoiceUse.java"
        val companion = if (staticJavaImports) {
            "    companion object {\n" +
                "        @JvmStatic fun fromMove(value: Int): Int = value\n" +
                "        @JvmStatic fun fromMove(text: String): Int = text.length + 40\n" +
                "        @JvmField val one: Int = 1\n    }\n"
        } else ""
        val sourceText = "package fixture.pricing\nclass PublicInvoice(val value: Int) {\n" +
            "    constructor(text: String): this(text.length + 40)\n" +
            (if (middleModule) "    fun baseRate() = fixture.foundation.BaseRates.neutral()\n" else "") +
            (if (local) "    fun copy(): fixture.pricing.PublicInvoice = /* 😀 */ fixture.pricing.PublicInvoice(value)\n" else "") +
            "$companion}\n"
        val idle = if (local) mapOf(
            "$module/src/main/kotlin/fixture/client/Idle.kt" to
                "package fixture.client\nimport fixture.pricing.* // keep this comment\nfun idle(): Int = 7\n",
            "$module/src/main/java/fixture/client/Idle.java" to
                "package fixture.client;\nimport fixture.pricing.*; // keep this comment\npublic final class Idle {}\n",
        ) else emptyMap()
        val kotlinText = "package fixture.client\nimport fixture.pricing.PublicInvoice as Invoice$comment\n" +
            "fun invoice() = Invoice(41).value + /* 😀 */ $secondKotlinType(\"x\").value\n" +
            if (friendAccess) "internal class TestValues { internal fun offset() = 1 }\n" else ""
        val javaText = if (staticJavaImports) {
            val imports = if (maven) "import static fixture.pricing.PublicInvoice.fromMove;$comment\n" +
                "import static fixture.pricing.PublicInvoice.one;\n"
            else "import static fixture.pricing.PublicInvoice.*;$comment\n"
            "package fixture.client;\n$imports" +
                "public final class InvoiceUse { public static int invoice() { return " +
                "/* 😀 */ fromMove(41) + fromMove(\"x\") + one; } }\n"
        } else {
            "package fixture.client;\nimport fixture.pricing.PublicInvoice;$comment\n" +
                "public final class InvoiceUse { public static int invoice() { return " +
                "new PublicInvoice(41).getValue() + new $secondJavaType(\"x\").getValue(); } }\n"
        }
        fun movedReferences(text: String): String = text.split('\n').joinToString("\n") { line ->
            line.substringBefore("//").replace("fixture.pricing.PublicInvoice", "fixture.accounting.PublicInvoice") +
                if ("//" in line) "//" + line.substringAfter("//") else ""
        }
        val tests = if (testCallers) mapOf(
            "app/src/test/kotlin/fixture/client/TestCaller.kt" to (
                "package fixture.client\nimport fixture.pricing.PublicInvoice as Invoice\n" +
                    "fun fromTest() = /* 😀 */ Invoice(\"x\").value + JavaTestInvoice.price()" +
                    (if (friendAccess) " + TestValues().offset() - 1" else "") + "\n"
            ),
            "app/src/test/java/fixture/client/JavaTestInvoice.java" to (
                "package fixture.client;\nimport fixture.pricing.PublicInvoice;\n" +
                    "public final class JavaTestInvoice {\n" +
                    " public static int price() { return new PublicInvoice(41).getValue(); }\n" +
                    " public static int kotlinTest() { return TestCallerKt.fromTest(); }\n}\n"
            ),
        ) else emptyMap()
        (mapOf(source to sourceText, kotlinCaller to kotlinText, javaCaller to javaText) + idle + tests).forEach { (name, text) ->
            val file = root.resolve(name)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
        if (!maven) {
            val greeter = root.resolve(path)
            Files.writeString(greeter, Files.readString(greeter).replace("Helper.fromJava()", "Bridge.fromJava()"))
            val bridge = root.resolve("lib/src/main/java/fixture/Bridge.java")
            Files.createDirectories(bridge.parent)
            Files.writeString(bridge,
                "package fixture; public final class Bridge { public static String fromJava() { return Helper.fromJava(); } }")
        }
        before = images()
        withSavedRefactoringDaemon { daemon, start ->
            val authority = start()
            val preview = daemon.dispatch("refactor.preview", JsonObject(authority + buildJsonObject {
                put("operation", "moveDeclaration"); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("kotlinMovePosition", buildJsonObject { put("path", source); put("position", position(7, 1)) })
                put("arguments", buildJsonObject {
                    put("targetPackage", "fixture.accounting"); put("acceptExternalConsumerRisk", true)
                })
            })).jsonObject
            assertEquals(JsonPrimitive("PREVIEW"), preview["status"])
            assertEquals(JsonPrimitive("type"), preview["moveTargetKind"])
            assertEquals(setOf(source, destination, kotlinCaller, javaCaller) + idle.keys + tests.keys,
                preview.getValue("affectedFiles").jsonArray.map { it.jsonPrimitive.content }.toSet())
            assertEquals(before, images())
            val applied = daemon.dispatch("refactor.apply",
                JsonObject(authority + ("planId" to preview.getValue("planId")))).jsonObject
            assertEquals(JsonPrimitive("applied"), applied["status"])
            assertFalse(Files.exists(root.resolve(source)))
            assertEquals(sourceText.replace("fixture.pricing", "fixture.accounting"), Files.readString(root.resolve(destination)))
            assertEquals(movedReferences(kotlinText), Files.readString(root.resolve(kotlinCaller)))
            assertEquals(movedReferences(javaText), Files.readString(root.resolve(javaCaller)))
            tests.forEach { (file, text) ->
                assertEquals(movedReferences(text), Files.readString(root.resolve(file)))
            }
            idle.forEach { (file, text) ->
                val expected = text.replace(Regex("import fixture\\.pricing\\.\\*;?"), "")
                assertEquals(expected, Files.readString(root.resolve(file)))
            }
            val rollback = daemon.dispatch("patch.rollback", buildJsonObject {
                put("transactionId", applied.getValue("transactionId"))
            }).jsonObject
            assertEquals(JsonPrimitive("rolledBack"), rollback["status"])
            assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
            assertEquals(before, images())
            savedRefactoringRolledBack = true
        }
    }

    @When("the daemon reviews Safe Delete for a saved Kotlin private declaration with {string} evidence")
    fun safeDeleteSavedFunction(consumerKind: String) {
        if (consumerKind.startsWith("test-delete-")) {
            savedKotlinTestReads(consumerKind)
            return
        }
        val source = root.resolve(path)
        val property = consumerKind.startsWith("property-")
        val declaration = when (consumerKind) {
            "property-division" -> "private val archived: Int = 84 / (10 % 6)"
            "property-zero-divisor" -> "private val archived: Int = 84 % (2_147_483_647 * 2 + 2)"
            "property-no-use", "property-comment", "property-string" -> "private val archived: Int = (1 + 2) * 3"
            "recursive", "recursive with caller" ->
                "private fun archived(n: Int): Int = if (n == 0) 0 else /* 😀 */ archived(n - 1)"
            "unused extension", "used extension" -> "private fun String.archived(n: Int): Int = length + n"
            "callable other overload", "callable selected overload" -> "private fun archived(n: Int): Int = n"
            "callable inside declaration" -> "private fun archived(n: Int): Int { " +
                "val step: (Int) -> Int = /* 😀 */ ::archived; return if (n == 0) n else step(n - 1) }"
            "unused member", "used member", "object method", "companion method", "nested method", "inner method" -> "private fun archived(n: Int): Int = n"
            "property-member", "property-object", "property-companion", "property-nested-object", "property-nested-companion" -> "private val archived: Int = 84 / (10 % 6)"
            "property-member-effect" -> "private val archived: Int = initializeArchive()"
            else -> "private fun archived(): Int = 7"
        }
        val base = Files.readString(source).trimEnd() + when (consumerKind) {
            "unused member", "used member", "property-member", "property-member-effect" -> "\n\nclass ArchiveOwner {"
            "object method", "property-object" -> "\n\nobject ArchiveOwner {"
            "inner method" -> "\n\nclass OuterOwner(private val outer: Int) { inner class ArchiveOwner(val value: Int) {"
            "property-nested-companion" -> "\n\nclass OuterOwner { class ArchiveOwner { companion object Named {"
            "nested method" -> "\n\nclass OuterOwner { class ArchiveOwner {"
            "property-nested-object" -> "\n\nclass OuterOwner { object ArchiveOwner {"
            "companion method", "property-companion" -> "\n\nclass ArchiveOwner { companion object Named {"
            else -> if (property) "\n\nfun retainedInFile(): Int = 5" else ""
        }
        val consumer = when (consumerKind) {
            "direct Kotlin call" -> "\nfun consumeArchive(): Int = archived()"
            "recursive with caller" -> "\nfun consumeArchive(): Int = archived(3)"
            "used extension" -> "\nfun consumeArchive(): Int = \"live\".archived(3)"
            "used member" -> "\nfun consumeArchive(): Int = archived(3)"
            "external KDoc" -> "\n/** A surviving link to [archived]. */\nfun linkingPeer(): Int = 9"
            "callable reference" -> "\nval consumeArchive: () -> Int = ::archived"
            else -> ""
        }
        val untouched = when (consumerKind) {
            "property-comment" -> "\n\n/* 😀 Former /* ::archived */ default value. */\n"
            "property-string" -> "\n\nfun savedLookupName(): String = \"archived\"\n"
            "callable other overload" -> "\n\nprivate fun archived(text: String): Int = text.length\n" +
                "private val keptCallable: (String) -> Int = /* 😀 */ ::`archived`\n"
            "callable selected overload" -> "\n\nprivate val keptCallable: (Int) -> Int = :: /* Keep spacing. */ archived\n"
            "unused member", "used member", "object method" -> "\n\nprivate fun archived(value: String): Int = value.length\n" +
                "private val keptCallable: (String) -> Int = /* 😀 */ this::archived\n}\n"
            "anonymous neighbor" -> "\n\nprivate val neighbor = object { private val amount = 21; " +
                "private fun twice() = amount * 2; fun value() = twice() }\nfun kept() = neighbor.value()\n"
            "local class caller" -> "\n\nfun kept(): Int { class Neighbor(val value: Int) { " +
                "private fun twice() = value * 2; fun total() = twice() + archived() }; " +
                "val local: Neighbor = Neighbor(21); return local.total() }\n"
            "inner method" -> "\n\nfun read(): Int = this@OuterOwner.outer + value\n} }\n"
            "property-nested-companion" -> "\n\n} } }\nfun retainedOwner() = OuterOwner.ArchiveOwner.Named\n"
            "companion method", "nested method" -> "\n\nprivate fun archived(value: String): Int = value.length\n" +
                "private val keptCallable: (String) -> Int = /* 😀 */ this::archived\n} }\n"
            "property-nested-object" -> "\n\n} }\nfun retainedOwner() = OuterOwner.ArchiveOwner\n"
            "property-companion" -> "\n\n@JvmStatic fun keepBridge(): Int = 42\n} }\n"
            "property-member", "property-member-effect", "property-object" ->
                "\n\nprivate fun initializeArchive(): Int { println(\"initialization\"); return 8 }\n}\n"
            else -> "\n\n// Keep spacing and the Java bridge exactly.\n"
        }
        val leading = when (consumerKind) {
            "leading comment" -> "// 😀 Former ::archived example.\n/* Keep this comment too. */\n"
            "leading KDoc", "external KDoc" -> "/** 😀 Former [archived] and `::archived` example. */\n"
            "annotated KDoc" -> "/** Documentation. */\n@Deprecated(\"example\")\n"
            else -> ""
        }
        val original = "$base\n\n$leading$declaration$consumer$untouched"
        Files.writeString(source, original)
        before = images()
        val line = base.lines().size + 1 + leading.count { it == '\n' }
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val authority = start()
            val request = JsonObject(authority + buildJsonObject {
                put("operation", "safeDelete"); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("kotlinSafeDeletePosition", buildJsonObject { put("path", path); put("position", position(declaration.indexOf("archived"), line)) })
                put("arguments", buildJsonObject {})
            })
            val journal = root.resolve(".refactorkit/transactions")
            fun expectRefusal(method: String, params: JsonObject, code: String) {
                val refusal = runCatching { call(method, params) }.exceptionOrNull() as? JsonRpcException
                    ?: error("Expected a typed Safe Delete refusal")
                assertEquals(JsonPrimitive(code), refusal.data?.jsonObject?.get("refusalCode"), refusal.message)
                assertFalse(Files.exists(journal))
                assertEquals(before, images())
            }
            when (consumerKind) {
                "external KDoc" -> {
                    expectRefusal("refactor.preview", request, "kotlin.safeDeleteReferenceCompletenessUnavailable")
                    return@withSavedRefactoringDaemon
                }
                "annotated KDoc" -> {
                    expectRefusal("refactor.preview", request, "kotlin.safeDeleteSelectionUnavailable")
                    return@withSavedRefactoringDaemon
                }
                "property-string" -> {
                    expectRefusal("refactor.preview", request, "kotlin.safeDeleteReferenceCompletenessUnavailable")
                    return@withSavedRefactoringDaemon
                }
                "property-zero-divisor", "property-member-effect" -> {
                    expectRefusal("refactor.preview", request, "kotlin.safeDeleteInitializerUnproven")
                    return@withSavedRefactoringDaemon
                }
                "direct Kotlin call", "recursive with caller", "used extension", "used member", "local class caller" -> {
                    expectRefusal("refactor.preview", request, "kotlin.safeDeleteReferencesExist")
                    return@withSavedRefactoringDaemon
                }
                "callable reference", "callable selected overload" -> {
                    expectRefusal("refactor.preview", request, "kotlin.safeDeleteCallableReferenceUnsupported")
                    return@withSavedRefactoringDaemon
                }
            }
            expectRefusal("refactor.preview", JsonObject(request + ("expectedSnapshotHash" to JsonPrimitive("0".repeat(64)))),
                "kotlin.safeDeleteAuthorityStale")
            val plan = call("refactor.preview", request)
            assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
            assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
            assertEquals(listOf(path), plan.getValue("affectedFiles").jsonArray.map { it.jsonPrimitive.content })
            val edit = plan.getValue("structuredDiff").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("modifyFile"), edit["type"])
            assertEquals(JsonPrimitive(path), edit["path"])
            val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("name").jsonPrimitive.content }
            val flags = methods.getValue("refactor.preview").getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), flags["kotlinSavedPrivateFunctionSafeDelete"])
            if (property) assertEquals(JsonPrimitive(true), flags["kotlinSavedPrivatePropertySafeDelete"])
            assertEquals(JsonPrimitive(true), flags["kotlinSavedPrivateFunctionSafeDeleteLeaseRebind"])
            assertEquals(JsonPrimitive(true), methods.getValue("refactor.apply").getValue("features").jsonObject[
                "kotlinSavedPrivateFunctionSafeDeleteVerifiedApply"])
            assertEquals(before, images())
            assertFalse(Files.exists(journal))
            assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
            val id = "planId" to plan.getValue("planId")
            expectRefusal("refactor.apply", JsonObject(authority + id), "kotlin.safeDeleteAuthorityStale")
            val resumed = start()
            assertEquals(authority["expectedSnapshotHash"], resumed["expectedSnapshotHash"])
            assertEquals(authority["javaContext"], resumed["javaContext"])
            val applied = call("refactor.apply", JsonObject(resumed + id))
            assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
            assertEquals(listOf(path), applied.getValue("changedFilePaths").jsonArray.map { it.jsonPrimitive.content })
            assertTrue(applied.getValue("diagnostics").jsonArray.none { it.jsonObject["severity"] == JsonPrimitive("error") })
            val retainedComments = if (consumerKind == "leading KDoc") "" else leading
            assertEquals("$base\n\n$retainedComments$untouched", Files.readString(source))
            val restored = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
            assertEquals(JsonPrimitive("rolledBack"), restored["status"], restored.toString())
            assertEquals(applied["transactionId"], restored["transactionId"])
            savedRefactoringRolledBack = true
        }
    }

    @When("the daemon extracts the saved private Kotlin integer body with {string} evidence")
    fun extractSavedMethod(mode: String) {
        if (mode.startsWith("test-extract-method-")) return savedKotlinTestReads(mode)
        val source = root.resolve(path).resolveSibling("Extraction.kt")
        val relative = root.relativize(source).joinToString("/")
        val packageLine = Files.readAllLines(root.resolve(path)).first()
        val parameters = mode == "inputs" || mode == "unsafe-inputs"
        val expression = when (mode) {
            "inputs" -> "last * first + first + 12"
            "unsafe-inputs" -> "last * first + existing()"
            else -> "40 + 2"
        }
        val signature = if (parameters) "seed(first: Int, unused: Int, last: Int)" else "seed()"
        val seed = "private fun $signature: Int = $expression"
        val invocation = if (parameters) "seed(last = 2, first = 10, unused = 99)" else "seed()"
        val original = "$packageLine\n\n$seed\n\nfun answer(): Int = $invocation\nprivate fun existing(): Int = 1\n"
        Files.writeString(source, original)
        before = images()
        val journal = root.resolve(".refactorkit/transactions")
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val authority = start()
            val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                .associate { it.getValue("name").jsonPrimitive.content to it["features"]?.jsonObject }
            val capability = "kotlinSavedExtractMethodIntExpression"
            assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get(capability))
            assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get("${capability}LeaseRebind"))
            assertEquals(JsonPrimitive(true), features["refactor.apply"]?.get("${capability}VerifiedApply"))
            fun request(name: String, end: Int = seed.length) = JsonObject(authority + buildJsonObject {
                put("operation", "extractMethod"); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("kotlinExtractMethodRange", buildJsonObject {
                    put("path", relative)
                    put("range", buildJsonObject { put("start", position(seed.indexOf(expression), 2)); put("end", position(end, 2)) })
                })
                put("arguments", buildJsonObject { put("methodName", name) })
            })
            fun refused(method: String, parameters: JsonObject, code: String? = null) {
                val failure = runCatching { call(method, parameters) }.exceptionOrNull() as? JsonRpcException
                assertTrue(failure != null, "Expected a refusal from $method")
                if (code != null) assertEquals(JsonPrimitive(code), failure?.data?.jsonObject?.get("refusalCode"), failure.toString())
                assertFalse(Files.exists(journal))
            }
            if (mode == "unsafe-inputs") {
                refused("refactor.preview", request("lifted"), "kotlin.extractSelectionUnsupported")
                assertEquals(before, images())
                return@withSavedRefactoringDaemon
            }
            if (mode == "selection") {
                refused("refactor.preview", request("lifted", 28), "kotlin.extractSelectionUnsupported")
                refused("refactor.preview", request("existing"), "kotlin.extractNameConflict")
                assertEquals(before, images())
                return@withSavedRefactoringDaemon
            }
            val plan = call("refactor.preview", request("lifted"))
            assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
            assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
            val edit = plan.getValue("structuredDiff").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("modifyFile"), edit["type"])
            assertEquals(JsonPrimitive(relative), edit["path"])
            assertEquals(before, images())
            assertFalse(Files.exists(journal))
            val id = "planId" to plan.getValue("planId")
            if (mode == "drift") {
                val changed = original.replace("40 + 2", "41 + 2")
                Files.writeString(source, changed)
                try {
                    refused("refactor.apply", JsonObject(authority + id))
                    assertEquals(changed, Files.readString(source))
                } finally {
                    Files.writeString(source, original)
                }
                return@withSavedRefactoringDaemon
            }
            assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
            refused("refactor.apply", JsonObject(authority + id), "kotlin.extractMethodAuthorityStale")
            val renewed = start()
            assertEquals(authority["javaContext"], renewed["javaContext"])
            val applied = call("refactor.apply", JsonObject(renewed + id))
            assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
            assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
            val callArguments = if (parameters) "first, last" else ""
            val helperParameters = if (parameters) "first: Int, last: Int" else ""
            assertEquals(original.replace(seed,
                "private fun $signature: Int = lifted($callArguments)\n\nprivate fun lifted($helperParameters) = $expression"),
                Files.readString(source))
            val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
            assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
            assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
            assertEquals(before, images())
            savedRefactoringRolledBack = true
        }
    }

    private val parameterizedInlineHelper = "private fun seed(first: Int, ignored: Int, last: Int): Int = first + first + last"
    private val parameterizedInlineCall = "seed(last = mark(2), ignored = mark(7), first = mark(20))"
    private val parameterizedInlineReplacement =
        "(when (val inlinedArgument1: kotlin.Int = (mark(2))) { else -> " +
            "when (val inlinedArgument2: kotlin.Int = (mark(7))) { else -> " +
            "when (val inlinedArgument3: kotlin.Int = (mark(20))) { else -> " +
            "inlinedArgument3 + inlinedArgument3 + inlinedArgument1 } } })"
    private val nestedInlineCall = "seed(mark(10), mark(7), seed(last = mark(0), ignored = mark(9), first = mark(1)))"
    private val nestedInlineReplacement =
        "(when (val inlinedArgument4: kotlin.Int = (mark(10))) { else -> " +
            "when (val inlinedArgument5: kotlin.Int = (mark(7))) { else -> " +
            "when (val inlinedArgument6: kotlin.Int = ((when (val inlinedArgument7: kotlin.Int = (mark(0))) { else -> " +
            "when (val inlinedArgument8: kotlin.Int = (mark(9))) { else -> " +
            "when (val inlinedArgument9: kotlin.Int = (mark(1))) { else -> " +
            "inlinedArgument9 + inlinedArgument9 + inlinedArgument7 } } }))) { else -> " +
            "inlinedArgument4 + inlinedArgument4 + inlinedArgument6 } } })"
    private val allInlineCalls = "$parameterizedInlineCall + $nestedInlineCall"
    private val allInlineReplacements = "$parameterizedInlineReplacement + $nestedInlineReplacement"
    private val inlineProbe =
        "private var evaluationTrace = 0\n" +
            "private fun mark(value: Int): Int { evaluationTrace = evaluationTrace * 10 + value; return value }\n"

    @When("the daemon inlines the saved private Kotlin integer helper with {string} evidence")
    fun inlineSavedMethod(mode: String) {
        if (mode.startsWith("test-inline-method-")) return savedKotlinTestReads(mode)
        val source = root.resolve(path).resolveSibling("Inlining.kt")
        val relative = root.relativize(source).joinToString("/")
        val packageLine = Files.readAllLines(root.resolve(path)).first()
        val inputs = mode.startsWith("inputs")
        val helper = if (inputs) parameterizedInlineHelper else "private fun seed(): Int = 40 + 2"
        val invocation = when (mode) {
            "inputs" -> allInlineCalls
            "inputs-comment" -> parameterizedInlineCall + " + " + parameterizedInlineCall.replace("last =", "/* keep */ last =")
            "unused" -> "42"
            else -> "seed()"
        }
        val caller = "fun answer(): Int = /* 😀 */ $invocation"
        val extra = when (mode) {
            "inputs", "inputs-comment" -> inlineProbe
            "multiple" -> "fun another(): Int = seed()\n"
            "callable" -> "val reference = ::seed\n"
            "same-file" -> "private fun alternate(): Int = 7\nval reference = ::alternate\n"
            "unproven" -> "val reference: (String) -> Boolean = String::isEmpty\n"
            else -> ""
        }
        val original = "$packageLine\n\n$helper\n\n$caller\n$extra"
        Files.writeString(source, original)
        if (mode == "other-file") {
            Files.writeString(source.resolveSibling("Peer.kt"),
                "$packageLine\nprivate fun seed(): Int = 7\nval reference = ::seed\n")
        }
        before = images()
        val journal = root.resolve(".refactorkit/transactions")
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val authority = start()
            val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                .associate { it.getValue("name").jsonPrimitive.content to it["features"]?.jsonObject }
            val capability = "kotlinSavedInlineMethodIntExpression"
            assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get(capability))
            assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get("${capability}LeaseRebind"))
            assertEquals(JsonPrimitive(true), features["refactor.apply"]?.get("${capability}VerifiedApply"))
            val selectedLine = if (maven || mode == "unused") helper else caller
            val nameIndex = if (mode == "inputs" && !maven) selectedLine.lastIndexOf("seed") else selectedLine.indexOf("seed")
            val request = JsonObject(authority + buildJsonObject {
                put("operation", "inlineMethod"); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("kotlinInlineMethodPosition", buildJsonObject {
                    put("path", relative)
                    put("position", position(nameIndex, original.lines().indexOf(selectedLine)))
                })
            })
            fun refused(method: String, parameters: JsonObject, code: String) {
                val failure = runCatching { call(method, parameters) }.exceptionOrNull() as? JsonRpcException
                assertEquals(JsonPrimitive(code), failure?.data?.jsonObject?.get("refusalCode"), failure.toString())
                assertFalse(Files.exists(journal))
            }
            if (mode in setOf("unused", "callable", "unproven")) {
                val code = if (mode == "unused") "kotlin.inlineUsageCardinalityUnsupported" else "kotlin.inlineCallableReferenceUnsupported"
                refused("refactor.preview", request, code)
                assertEquals(before, images())
                return@withSavedRefactoringDaemon
            }
            if (mode == "inputs-comment") {
                refused("refactor.preview", request, "kotlin.inlineArgumentBindingUnavailable")
                assertEquals(before, images())
                return@withSavedRefactoringDaemon
            }
            val plan = call("refactor.preview", request)
            assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
            assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
            val edit = plan.getValue("structuredDiff").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("modifyFile"), edit["type"])
            assertEquals(JsonPrimitive(relative), edit["path"])
            assertEquals(before, images())
            assertFalse(Files.exists(journal))
            val id = "planId" to plan.getValue("planId")
            if (mode == "drift") {
                val changed = original.replace("40 + 2", "41 + 2")
                Files.writeString(source, changed)
                try {
                    refused("refactor.apply", JsonObject(authority + id), "java.context.snapshotStale")
                    assertEquals(changed, Files.readString(source))
                } finally {
                    Files.writeString(source, original)
                }
                return@withSavedRefactoringDaemon
            }
            assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
            refused("refactor.apply", JsonObject(authority + id), "kotlin.inlineMethodAuthorityStale")
            val renewed = start()
            assertEquals(authority["javaContext"], renewed["javaContext"])
            val applied = call("refactor.apply", JsonObject(renewed + id))
            assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
            assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
            val replacement = if (inputs) allInlineReplacements else "(40 + 2)"
            val expected = original.replace("$helper\n", "").replace(invocation, replacement)
            assertEquals(expected, Files.readString(source))
            val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
            assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
            assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
            assertEquals(before, images())
            savedRefactoringRolledBack = true
        }
    }

    @When("the daemon checks an inferred Kotlin initializer after a comma with {string} evidence")
    fun inferKotlinOpenSignature(mode: String) {
        if (mode.startsWith("inferred-open-test")) return savedKotlinTestReads(mode)
        prepareSavedKotlinCycle()
        val source = root.resolve(path)
        val files = prepareDraftDocuments(source.parent, source.parent, Files.readAllLines(source).first())
        before = images()
        withSavedRefactoringDaemon { daemon, start -> verifyInferredKotlinOpenSignature(files, mode, daemon, start()) }
    }

    private fun verifyInferredKotlinOpenSignature(
        files: Pair<Path, Path>, mode: String, daemon: DaemonSession, authority: JsonObject,
    ) {
        val (declarationFile, useFile) = files
        val declarationPath = root.relativize(declarationFile).joinToString("/")
        val usePath = root.relativize(useFile).joinToString("/")
        val packageLine = Files.readAllLines(useFile).first()
        val test = mode.startsWith("inferred-open-test")
        val overloaded = mode.endsWith("-overload")
        val signature = "fun draftOnlyOffer(text: String, count: Int): String"
        val rival = if (overloaded) "fun draftOnlyOffer(other: Int, flag: Boolean): String = other.toString() + flag\n" else ""
        val declaration = "$packageLine\n$signature = text + count\n$rival"
        val prefix = "val inferred = /* 😀 */ draftOnlyOffer(\"a\", "
        val features = daemon.dispatch("server.capabilities", buildJsonObject {}).jsonObject.getValue("methods").jsonArray
            .map { it.jsonObject }.single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
        assertEquals(JsonPrimitive(true), features["kotlinDraftOpenCallInferredInitializerSignatureHelp"])
        assertEquals(JsonPrimitive(true), features["kotlinDraftSameSourceSetOverlaySignatureHelp"])
        fun document(path: String, version: Int, content: String) = buildJsonObject {
            put("path", path); put("version", version); put("content", content)
        }
        for ((index, suffix) in listOf("", ")").withIndex()) {
            val version = 24 + index
            val use = "$packageLine\n$prefix$suffix\n"
            val request = JsonObject(authority + buildJsonObject {
                put("requestId", "kotlin-inferred-open-$version"); put("kind", "signatureHelp"); put("languageId", "kotlin")
                put("path", usePath); put("position", position(prefix.length, 1))
                put("expectedDocumentVersion", version); put("expectedDocumentSha256", sha(use.toByteArray(Charsets.UTF_8)))
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray {
                        add(document(declarationPath, 17, declaration)); add(document(usePath, version, use))
                    })
                })
            })
            val reply = daemon.dispatch("intelligence.query", request).jsonObject
            if (overloaded) {
                assertEquals(JsonPrimitive("refused"), reply["status"], reply.toString())
                assertEquals(JsonPrimitive("kotlin.draftShapeUnsupported"), reply.getValue("error").jsonObject["code"])
                assertFalse("signatures" in reply)
                continue
            }
            assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
            assertEquals(JsonPrimitive(0), reply["activeSignature"])
            assertEquals(JsonPrimitive(1), reply["activeParameter"])
            val result = reply.getValue("signatures").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(signature), result["label"])
            val parameters = result.getValue("parameters").jsonArray.map { it.jsonObject }
            assertEquals(listOf("text: String", "count: Int"), parameters.map {
                signature.substring(it.getValue("labelStart").jsonPrimitive.content.toInt(), it.getValue("labelEnd").jsonPrimitive.content.toInt())
            })
            val expected = mapOf(declarationPath to (17 to declaration), usePath to (version to use))
            val attestation = reply.getValue("sourceAuthority").jsonObject
            assertEquals(authority["expectedSnapshotHash"], attestation["baseSnapshotHash"])
            val actual = attestation.getValue("documents").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("path").jsonPrimitive.content }
            assertEquals(expected.keys, actual.keys)
            for ((path, state) in expected) {
                assertEquals(JsonPrimitive(state.first), actual.getValue(path)["version"])
                assertEquals(JsonPrimitive(sha(state.second.toByteArray(Charsets.UTF_8))), actual.getValue(path)["contentSha256"])
            }
            if (test) {
                assertEquals(JsonPrimitive("test"), reply["sourceSetKind"])
                assertEquals(JsonPrimitive("saved-main-source-classes"), reply["javaEvidence"])
            }
        }
        assertEquals(before, images())
        Files.walk(root).use { entries -> assertFalse(entries.anyMatch { it.toString().endsWith(".class") }) }
    }

    @When("the daemon reviews a companion Kotlin draft with {string} evidence")
    fun reviewCompanionKotlinDraft(mode: String) {
        if (mode.startsWith("companion-test")) return savedKotlinTestReads(mode)
        prepareSavedKotlinCycle()
        val source = root.resolve(path)
        val packageLine = Files.readAllLines(source).first()
        val files = prepareDraftDocuments(source.parent, source.parent, packageLine)
        if (mode == "companion-competes") {
            Files.writeString(files.first.resolveSibling("DraftRival.kt"), "$packageLine\nclass SavedRival\n")
        }
        before = images()
        withSavedRefactoringDaemon { daemon, start -> verifyCompanionKotlinDraft(files, mode, daemon, start()) }
    }

    private fun verifyCompanionKotlinDraft(
        files: Pair<Path, Path>, mode: String, daemon: DaemonSession, authority: JsonObject,
    ) {
        val (first, second) = files
        val declarationPath = root.relativize(first).joinToString("/")
        val usePath = root.relativize(second).joinToString("/")
        val test = mode.startsWith("companion-test")
        val warm = mode.endsWith("-warm")
        val packageLine = Files.readAllLines(second).first()
        val packageName = packageLine.removePrefix("package ")
        val function = "draftOnlyOffer"
        val type = "DraftOnlyPayload"
        val offerPackage = "$packageName.offer"
        val signature = "fun $function(text: String): String"
        val body = if (test) "fixture.testonly.TestOnly.token() + text" else "text"
        val declaration = "$packageLine\n$signature = $body\n"
        val importDeclaration = "package $offerPackage\nclass $type\n"
        val importLine = "val draftUse: $type? = null"
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
        val importCapability = if (test) "kotlinTestDraftSameSourceSetOverlayAddMissingImport"
        else "kotlinDraftSameSourceSetOverlayAddMissingImport"
        for (feature in listOf("kotlinDraftSameSourceSetOverlaySignatureHelp", importCapability, "kotlinDraftExpectedOverlayHash")) {
            assertEquals(JsonPrimitive(true), features[feature])
        }
        fun document(path: String, version: Int, content: String) = buildJsonObject {
            put("path", path); put("version", version); put("content", content)
        }
        fun request(kind: String, line: String, column: Int, draft: String, version: Int = 17,
                    rival: JsonObject? = null, expectedOverlay: JsonPrimitive? = null) =
            JsonObject(authority + buildJsonObject {
                val use = "$packageLine\n$line\n"
                put("requestId", "kotlin-companion-$kind-$version")
                put("kind", kind); put("languageId", "kotlin"); put("path", usePath); put("position", position(column, 1))
                put("expectedDocumentVersion", 23)
                put("expectedDocumentSha256", sha(use.toByteArray(Charsets.UTF_8)))
                if (expectedOverlay != null) put("expectedOverlayHash", expectedOverlay)
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray {
                        add(document(declarationPath, version, draft))
                        add(document(usePath, 23, use))
                        if (rival != null) add(rival)
                    })
                })
            })
        fun verify(payload: JsonObject): JsonObject {
            val reply = call("intelligence.query", payload)
            assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
            val expected = payload.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("path") }
            val attestation = reply.getValue("sourceAuthority").jsonObject
            val actual = attestation.getValue("documents").jsonArray.map { it.jsonObject }.associateBy { it.getValue("path") }
            assertEquals(expected.keys, actual.keys)
            for ((path, sent) in expected) {
                val result = actual.getValue(path)
                assertEquals(sent["version"], result["version"])
                val content = sent.getValue("content").jsonPrimitive.content
                assertEquals(JsonPrimitive(sha(content.toByteArray(Charsets.UTF_8))), result["contentSha256"])
            }
            assertEquals(authority["expectedSnapshotHash"], attestation["baseSnapshotHash"])
            if (test) {
                assertEquals(JsonPrimitive("test"), reply["sourceSetKind"])
                assertEquals(JsonPrimitive(if (warm) "attested-main-output" else "saved-main-source-classes"), reply["javaEvidence"])
            }
            return reply
        }
        fun importRequest(draft: String, version: Int = 17, rival: JsonObject? = null, expectedOverlay: JsonPrimitive? = null) =
            request("quickFix", importLine, importLine.indexOf(type), draft, version, rival, expectedOverlay)
        fun checkImport(reply: JsonObject, qualified: String) {
            val action = reply.getValue("actions").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("kotlin.addMissingImport"), action["id"])
            assertEquals(JsonPrimitive("editor-buffer"), action["writeAuthority"])
            assertEquals(JsonPrimitive(usePath), action["path"])
            assertEquals(JsonPrimitive(qualified), action["qualifiedName"])
            assertEquals(buildJsonObject {
                put("range", buildJsonObject { put("start", position(0, 1)); put("end", position(0, 1)) })
                put("newText", "\nimport $qualified\n")
            }, action["edit"])
        }
        fun refused(payload: JsonObject, code: String) {
            val reply = call("intelligence.query", payload)
            assertEquals(JsonPrimitive("refused"), reply["status"], reply.toString())
            assertEquals(JsonPrimitive(code), reply.getValue("error").jsonObject["code"])
            assertFalse("actions" in reply)
        }
        when (mode) {
            "companion-competes" -> {
                val rival = root.relativize(first.resolveSibling("DraftRival.kt")).joinToString("/")
                refused(importRequest(importDeclaration, rival = document(rival, 5, "package $packageName.alternate\nclass $type\n")),
                    "kotlin.missingImportAmbiguous")
            }
            "companion-stale" -> {
                val reviewed = verify(importRequest(importDeclaration))
                checkImport(reviewed, "$offerPackage.$type")
                val hash = reviewed.getValue("sourceAuthority").jsonObject.getValue("overlayHash").jsonPrimitive
                val modified = "package $packageName.other\nclass $type\n"
                refused(importRequest(modified, version = 18, expectedOverlay = hash), "kotlin.draftAuthorityStale")
                val fresh = verify(importRequest(modified, version = 18))
                checkImport(fresh, "$packageName.other.$type")
                assertNotEquals(hash, fresh.getValue("sourceAuthority").jsonObject["overlayHash"])
            }
            else -> {
                val closed = "val draftUse: String = /* 😀 */ $function(\"a\")"
                val open = closed.substringBefore("\"a\"")
                for ((line, column) in listOf(closed to closed.indexOf("\"a\""), open to open.length)) {
                    val reply = verify(request("signatureHelp", line, column, declaration))
                    assertEquals(JsonPrimitive(0), reply["activeParameter"])
                    assertEquals(JsonPrimitive(signature), reply.getValue("signatures").jsonArray.single().jsonObject["label"])
                }
                checkImport(verify(importRequest(importDeclaration)), "$offerPackage.$type")
            }
        }
        assertEquals(before, images())
        Files.walk(root).use { entries -> assertEquals(warm, entries.anyMatch { it.toString().endsWith(".class") }) }
    }

    @When("the daemon evaluates two Kotlin drafts with {string} evidence")
    fun evaluateKotlinDraftDocuments(mode: String) {
        if (mode != "multi-main") return savedKotlinTestReads(mode)
        prepareSavedKotlinCycle()
        val source = root.resolve(path)
        val packageLine = Files.readAllLines(source).first()
        val files = prepareDraftDocuments(source.parent, source.parent, packageLine)
        before = images()
        withSavedRefactoringDaemon { daemon, start -> verifyKotlinDraftDocuments(files, mode, daemon, start()) }
    }

    private fun prepareDraftDocuments(declarations: Path, uses: Path, packageLine: String): Pair<Path, Path> {
        val first = declarations.resolve("DraftDeclaration.kt")
        val second = uses.resolve("DraftUse.kt")
        Files.writeString(first, "$packageLine\nfun savedOnlyOffer(value: Int): Int = value\n")
        Files.writeString(second, "$packageLine\nval savedUse: String = \"disk\"\n")
        return first to second
    }

    @When("the daemon finds Kotlin MAIN references across draft and saved files")
    fun mainDraftReferences() = verifyMainDraftReferences(DraftReferenceTarget.FUNCTION)

    @When("the daemon finds Kotlin draft property usages with {string} evidence")
    fun draftPropertyReferences(mode: String) {
        when (mode) {
            "main" -> verifyMainDraftReferences(DraftReferenceTarget.PROPERTY)
            "member-main" -> verifyMainDraftReferences(DraftReferenceTarget.MEMBER_PROPERTY)
            "mutable-main" -> verifyMainDraftReferences(DraftReferenceTarget.MUTABLE_PROPERTY)
            "mutable-top-level-main" -> verifyMainDraftReferences(DraftReferenceTarget.MUTABLE_TOP_LEVEL_PROPERTY)
            "mutable-constructor-main" -> verifyMainDraftReferences(DraftReferenceTarget.MUTABLE_CONSTRUCTOR_PROPERTY)
            "read-write-constructor-main" -> verifyMainDraftReferences(DraftReferenceTarget.READ_WRITE_CONSTRUCTOR_PROPERTY)
            "read-write-main" -> verifyMainDraftReferences(DraftReferenceTarget.READ_WRITE_PROPERTY)
            "constructor-main" -> verifyMainDraftReferences(DraftReferenceTarget.CONSTRUCTOR_PROPERTY)
            else -> savedKotlinTestReads(mode)
        }
    }

    private enum class DraftReferenceTarget(val capabilitySuffix: String) {
        FUNCTION(""),
        MEMBER("Member"),
        COMPANION("CompanionFunction"),
        JVM_STATIC_COMPANION("JvmStaticCompanionFunction"),
        PROPERTY("Property"),
        MEMBER_PROPERTY("MemberProperty"),
        MUTABLE_PROPERTY("MutableProperty"),
        MUTABLE_TOP_LEVEL_PROPERTY("MutableTopLevelProperty"),
        MUTABLE_CONSTRUCTOR_PROPERTY("MutableConstructorProperty"),
        READ_WRITE_CONSTRUCTOR_PROPERTY("ReadWriteConstructorProperty"),
        READ_WRITE_PROPERTY("ReadWriteProperty"),
        CONSTRUCTOR_PROPERTY("ConstructorProperty"),
    }

    private fun verifyMainDraftReferences(target: DraftReferenceTarget) {
        prepareSavedKotlinCycle()
        val source = root.resolve(path)
        val verify = prepareDraftReferences(source, "value", target = target)
        before = images()
        withSavedRefactoringDaemon { daemon, start -> verify(daemon, start()) }
        assertTrue(images().keys.none { it.toString().endsWith(".class") })
    }

    private fun prepareDraftReferences(
        source: Path,
        body: String,
        testEvidence: String? = null,
        outsideScope: Path? = null,
        target: DraftReferenceTarget = DraftReferenceTarget.FUNCTION,
        testProbe: String = "",
    ): (DaemonSession, JsonObject) -> Unit {
        val member = target == DraftReferenceTarget.MEMBER
        val staticCompanion = target == DraftReferenceTarget.JVM_STATIC_COMPANION
        val companion = target == DraftReferenceTarget.COMPANION || staticCompanion
        val readWriteConstructor = target == DraftReferenceTarget.READ_WRITE_CONSTRUCTOR_PROPERTY
        val mutableConstructor = target == DraftReferenceTarget.MUTABLE_CONSTRUCTOR_PROPERTY || readWriteConstructor
        val constructorProperty = target == DraftReferenceTarget.CONSTRUCTOR_PROPERTY || mutableConstructor
        val mutableTopLevel = target == DraftReferenceTarget.MUTABLE_TOP_LEVEL_PROPERTY
        val readWriteProperty = target == DraftReferenceTarget.READ_WRITE_PROPERTY || readWriteConstructor || mutableTopLevel
        val mutableProperty = target == DraftReferenceTarget.MUTABLE_PROPERTY || readWriteProperty || mutableConstructor
        val classProperty = target == DraftReferenceTarget.MEMBER_PROPERTY || constructorProperty || (mutableProperty && !mutableTopLevel)
        val property = target == DraftReferenceTarget.PROPERTY || classProperty || mutableTopLevel
        val pkg = Files.readAllLines(source).first()
        val name = "overlayOffer"
        val owner = "UsageTarget"
        val callee = when {
            constructorProperty -> "$owner(7).$name"
            member || classProperty -> "$owner().$name"
            companion -> "$owner.$name"
            else -> name
        }
        fun access(argument: Int) = if (property) callee else "$callee($argument)"
        val declaration = when (target) {
            DraftReferenceTarget.FUNCTION -> "fun $name(value: Int): Int = $body"
            DraftReferenceTarget.MEMBER -> "class $owner { fun $name(value: Int): Int = $body"
            DraftReferenceTarget.COMPANION, DraftReferenceTarget.JVM_STATIC_COMPANION ->
                "class $owner { companion object { " + (if (staticCompanion) "@JvmStatic " else "") +
                    "fun /* 😀 */ $name(value: Int): Int = $body"
            DraftReferenceTarget.PROPERTY -> "val /* 😀 */ $name: Int = 7"
            DraftReferenceTarget.MUTABLE_TOP_LEVEL_PROPERTY -> "var /* 😀 */ $name: Int = 7"
            DraftReferenceTarget.MEMBER_PROPERTY -> "class $owner { val /* 😀 */ $name: Int = 7 }"
            DraftReferenceTarget.MUTABLE_PROPERTY, DraftReferenceTarget.READ_WRITE_PROPERTY -> "class $owner { var /* 😀 */ $name: Int = 7 }"
            DraftReferenceTarget.CONSTRUCTOR_PROPERTY -> "class $owner(val /* 😀 */ $name: Int)"
            DraftReferenceTarget.MUTABLE_CONSTRUCTOR_PROPERTY,
            DraftReferenceTarget.READ_WRITE_CONSTRUCTOR_PROPERTY -> "class $owner(var /* 😀 */ $name: Int)"
        }
        val overload = when {
            property -> "class Shadow { val $name = 99 }"
            companion -> "fun $name(value: String): Int = value.length"
            else -> "fun $name(value: String): String = value"
        }
        val active = source.resolveSibling("ReferenceActive.kt")
        val peer = source.resolveSibling("ReferencePeer.kt")
        val saved = source.resolveSibling("ReferenceSaved.kt")
        val activeSaved = "$pkg\n$declaration\n$overload\n" + when {
            member -> "}\n"
            companion -> (if (staticCompanion) "}\nfun $name(instance: Long): Int = instance.toInt()\n}\n"
                else "}\nfun $name(instance: Int): Int = instance\n}\n") +
                "class OtherUsageTarget { companion object { " + (if (staticCompanion) "@JvmStatic " else "") +
                "fun $name(other: Int): Int = other } }\n"
            else -> ""
        }
        val activeRow = activeSaved.lineSequence().count() - 1
        Files.writeString(active, activeSaved)
        if (staticCompanion) {
            val javaRoot = root.resolve(root.relativize(source.parent).toString().replace("/src/main/kotlin", "/src/main/java"))
            Files.createDirectories(javaRoot)
            Files.writeString(javaRoot.resolve("JavaCompanionCaller.java"),
                "$pkg;\npublic class JavaCompanionCaller { public static int bridge() { return $owner.$name(1); } }\n")
        }
        val oldCall = "val oldPeer = ${access(8)}"
        Files.writeString(peer, "$pkg\n$oldCall\n")
        val savedCall = "val savedCaller = /* 😀 */ ${access(3)}"
        val savedContent = "$pkg\n$savedCall\n"
        Files.writeString(saved, savedContent)
        val activeCall = "val activeCaller = /* 😀 */ ${access(1)}"
        val unrelated = when (target) {
            DraftReferenceTarget.MEMBER_PROPERTY, DraftReferenceTarget.CONSTRUCTOR_PROPERTY,
            DraftReferenceTarget.MUTABLE_PROPERTY, DraftReferenceTarget.READ_WRITE_PROPERTY,
            DraftReferenceTarget.MUTABLE_CONSTRUCTOR_PROPERTY, DraftReferenceTarget.READ_WRITE_CONSTRUCTOR_PROPERTY -> "Shadow().$name + $name"
            DraftReferenceTarget.PROPERTY, DraftReferenceTarget.MUTABLE_TOP_LEVEL_PROPERTY -> "Shadow().$name"
            DraftReferenceTarget.COMPANION, DraftReferenceTarget.JVM_STATIC_COMPANION ->
                "$callee(\"string\") + $owner().$name(${if (staticCompanion) "9L" else "9"}) + OtherUsageTarget.$name(4)"
            else -> "$callee(\"string\")"
        }
        val topLevelHomonym = if (classProperty) "val $name = 17\n" else ""
        val namedConstructor = if (constructorProperty) "val namedConstructor = $owner($name = 10)\n" else ""
        val targetParameter = if (mutableTopLevel) "" else "target: $owner"
        val targetProperty = if (mutableTopLevel) name else "target.$name"
        val compound = if (mutableProperty) "fun unsupported($targetParameter) { $targetProperty -= 1 }\n" else ""
        val updates = if (readWriteProperty) listOf(
            "fun increment($targetParameter) { /* 😀 */ ++$targetProperty }",
            "fun decrement($targetParameter) { $targetProperty-- }",
        ) else emptyList()
        val assignment = if (mutableTopLevel) "fun assign() { /* 😀 */ $name = 9 }\n" else ""
        val updateLines = updates.joinToString("") { "$it\n" }
        val callableReference = if (companion) "val callableOnly: (Int) -> Int = $owner.Companion::$name\n" else ""
        val activeDraft = "$activeSaved$activeCall\n${topLevelHomonym}val unrelated = $unrelated\n$namedConstructor$assignment$updateLines$compound$callableReference$testProbe"
        val peerCall = when {
            readWriteProperty -> "fun change($targetParameter) { /* 😀 */ $targetProperty += 2 }"
            mutableProperty -> "fun change(target: $owner) { /* 😀 */ target.$name = 9 }"
            else -> if (staticCompanion) "val draftPeer = /* 😀 */ $owner.Companion.$name(2)"
                else "val draftPeer = /* 😀 */ ${access(2)}"
        }
        val peerOther = "val draftOther = /* 😀 */ $callee(\"other\")"
        val retainedOverload = if (member || companion) "$peerOther\n" else ""
        val peerDraft = "$pkg\n\n$peerCall\n$retainedOverload"
        val peerRemoved = "$pkg\nval draftPeer = 2\n$retainedOverload"
        fun relative(file: Path) = root.relativize(file).joinToString("/")
        fun digest(content: String) = sha(content.toByteArray(Charsets.UTF_8))
        fun location(file: Path, line: Int, text: String, access: String = "read") = buildJsonObject {
            val start = text.indexOf(name)
            put("path", relative(file))
            if (mutableProperty) put("accessKind", access)
            put("range", buildJsonObject { put("start", position(start, line)); put("end", position(start + name.length, line)) })
        }
        return { daemon, authority ->
            val features = daemon.dispatch("server.capabilities", buildJsonObject {}).jsonObject.getValue("methods")
                .jsonArray.map { it.jsonObject }.single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
            val scope = if (testEvidence == null) "kotlinDraft" else "kotlinTestDraft"
            val feature = scope + "SameSourceSet" + target.capabilitySuffix + "References"
            assertEquals(JsonPrimitive(true), features[feature])
            if (companion) assertEquals(JsonPrimitive(true), features[scope + "SameSourceSet" + target.capabilitySuffix + "Definition"])
            if (mutableTopLevel) assertEquals(JsonPrimitive(true), features[scope + "SameSourceSetReadWriteTopLevelPropertyReferences"])
            fun request(
                content: String, version: Int, declarationCursor: Boolean = false, includeDeclaration: Boolean = false, limit: Int = 20,
            ) = JsonObject(authority + buildJsonObject {
                put("requestId", "draft-main-references-$version"); put("kind", "references"); put("languageId", "kotlin")
                put("path", relative(active)); put("expectedDocumentVersion", 7); put("expectedDocumentSha256", digest(activeDraft))
                put("position", if (declarationCursor) position(declaration.indexOf(name), 1) else position(activeCall.indexOf(name), activeRow))
                put("includeDeclaration", includeDeclaration); put("limit", limit)
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray {
                        add(buildJsonObject { put("path", relative(active)); put("version", 7); put("content", activeDraft) })
                        add(buildJsonObject { put("path", relative(peer)); put("version", version); put("content", content) })
                    })
                })
            })
            fun companionIdentity(descriptor: String, bridge: Boolean = false) = buildJsonObject {
                val binaryName = if (bridge) owner else "$owner\$Companion"
                put("kind", "callable"); put("ownerBinaryName", "${pkg.removePrefix("package ")}.$binaryName")
                put("memberName", name); put("descriptor", descriptor)
            }
            fun verify(
                request: JsonObject, locations: List<JsonObject>, digests: Map<Path, String>, total: Int,
                descriptor: String = "(I)I",
            ): JsonObject {
                val result = daemon.dispatch("intelligence.query", request).jsonObject
                assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                assertEquals(JsonPrimitive(if (testEvidence == null) "main" else "test"), result["sourceSetKind"])
                assertEquals(testEvidence?.let(::JsonPrimitive), result["javaEvidence"])
                assertEquals(JsonPrimitive("partial"), result["completeness"])
                assertEquals(JsonPrimitive(false), result["complete"])
                assertEquals(if (companion) JsonPrimitive("companion") else null, result["functionDeclarationKind"])
                assertEquals(if (companion) companionIdentity(descriptor) else null, result["jvmIdentity"])
                assertEquals(if (staticCompanion && descriptor == "(I)I") companionIdentity(descriptor, bridge = true) else null,
                    result["jvmStaticBridgeIdentity"])
                val declarationKind = when {
                    mutableTopLevel -> "top-level"
                    mutableConstructor -> "constructor"
                    mutableProperty -> "member"
                    else -> null
                }
                assertEquals(declarationKind?.let(::JsonPrimitive), result["propertyDeclarationKind"])
                assertEquals(if (mutableProperty) JsonPrimitive("var") else null, result["propertyMutability"])
                assertEquals(JsonPrimitive(total), result["total"])
                assertEquals(JsonPrimitive(locations.size), result["returned"])
                assertEquals(JsonPrimitive(total > locations.size), result["truncated"])
                assertEquals(JsonArray(locations), result["references"])
                assertEquals(buildJsonObject { digests.forEach { (file, content) -> put(relative(file), digest(content)) } },
                    result["referenceContentSha256"])
                val input = request.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray
                val proof = result.getValue("sourceAuthority").jsonObject
                assertEquals(authority["expectedSnapshotHash"], proof["baseSnapshotHash"])
                val docs = proof.getValue("documents").jsonArray.map { it.jsonObject }.associateBy { it.getValue("path") }
                assertEquals(input.size, docs.size)
                input.map { it.jsonObject }.forEach { doc ->
                    val attested = docs.getValue(doc.getValue("path"))
                    assertEquals(doc["version"], attested["version"])
                    assertEquals(JsonPrimitive(digest(doc.getValue("content").jsonPrimitive.content)), attested["contentSha256"])
                }
                return proof
            }
            val activeLocation = location(active, activeRow, activeCall)
            val savedLocation = location(saved, 1, savedCall)
            val first = request(peerDraft, 17, declarationCursor = member || property || companion)
            val peerLocation = location(peer, 2, peerCall, if (readWriteProperty) "read-write" else "write")
            val activeLocations = buildList {
                add(activeLocation)
                if (mutableTopLevel) {
                    val line = assignment.trimEnd()
                    add(location(active, activeDraft.lines().indexOf(line), line, "write"))
                }
                updates.forEach { line ->
                    add(location(active, activeDraft.lines().indexOf(line), line, "read-write"))
                }
            }
            val expectedBeforeRemoval = activeLocations + listOf(peerLocation, savedLocation)
            val expectedAfterRemoval = activeLocations + savedLocation
            val capturedContents = mapOf(active to activeDraft, peer to peerDraft, saved to savedContent)
            val beforeRemoval = verify(first, expectedBeforeRemoval, capturedContents, expectedBeforeRemoval.size)
            if (companion) {
                val fromCall = request(peerDraft, 17)
                verify(fromCall, expectedBeforeRemoval, capturedContents, expectedBeforeRemoval.size)
                fun verifyDefinition(call: JsonObject) {
                    val definition = daemon.dispatch("intelligence.query", JsonObject(
                        call - setOf("includeDeclaration", "limit") + ("kind" to JsonPrimitive("definition")),
                    )).jsonObject
                    assertEquals(JsonPrimitive("ready"), definition["status"], definition.toString())
                    assertEquals(JsonPrimitive("companion"), definition["functionDeclarationKind"])
                    assertEquals(companionIdentity("(I)I"), definition["jvmIdentity"])
                    assertEquals(if (staticCompanion) companionIdentity("(I)I", bridge = true) else null,
                        definition["jvmStaticBridgeIdentity"])
                    assertEquals(testEvidence?.let { JsonPrimitive("test") }, definition["sourceSetKind"])
                    assertEquals(testEvidence?.let(::JsonPrimitive), definition["javaEvidence"])
                    assertEquals(JsonPrimitive("same-source-set-kotlin-draft"), definition["definitionOrigin"])
                    assertEquals(JsonArray(listOf(location(active, 1, declaration))), definition["locations"])
                    assertEquals(beforeRemoval, definition["sourceAuthority"])
                }
                verifyDefinition(fromCall)
                if (staticCompanion) {
                    val explicit = JsonObject(fromCall + buildJsonObject {
                        put("path", relative(peer)); put("position", position(peerCall.indexOf(name), 2))
                        put("expectedDocumentVersion", 17); put("expectedDocumentSha256", digest(peerDraft))
                    })
                    verify(explicit, expectedBeforeRemoval, capturedContents, expectedBeforeRemoval.size)
                    verifyDefinition(explicit)
                }
                val referenceLine = callableReference.trimEnd()
                val referenceRow = activeDraft.lineSequence().indexOfFirst { it == referenceLine }
                val reference = JsonObject(fromCall + ("position" to position(referenceLine.indexOf(name), referenceRow)))
                val denied = daemon.dispatch("intelligence.query", reference).jsonObject
                assertEquals(JsonPrimitive("refused"), denied["status"])
                assertEquals(JsonPrimitive("kotlin.draftReferencesUnavailable"), denied.getValue("error").jsonObject["code"])
                assertFalse("references" in denied)
            }
            if (mutableProperty) {
                val fromWrite = JsonObject(first + buildJsonObject {
                    put("path", relative(peer))
                    put("position", position(peerCall.indexOf(name), 2))
                    put("expectedDocumentVersion", 17)
                    put("expectedDocumentSha256", digest(peerDraft))
                })
                verify(fromWrite, expectedBeforeRemoval, capturedContents, expectedBeforeRemoval.size)
            }
            val afterRemoval = verify(request(peerRemoved, 18), expectedAfterRemoval,
                mapOf(active to activeDraft, saved to savedContent), expectedAfterRemoval.size)
            assertNotEquals(beforeRemoval["overlayHash"], afterRemoval["overlayHash"])
            if (member || companion) {
                val stringQuery = JsonObject(request(peerRemoved, 18) + ("position" to position(overload.indexOf(name), 2)))
                verify(stringQuery, listOf(location(active, activeRow + 1, "val unrelated = $unrelated"),
                    location(peer, 2, peerOther)), mapOf(active to activeDraft, peer to peerRemoved), 2,
                    descriptor = "(Ljava/lang/String;)I")
            }
            verify(request(peerRemoved, 18, declarationCursor = true, includeDeclaration = true, limit = 1),
                listOf(location(active, 1, declaration, "declaration")), mapOf(active to activeDraft), expectedAfterRemoval.size + 1)
            if (property || companion) {
                verify(request(peerRemoved, 18, includeDeclaration = true),
                    listOf(location(active, 1, declaration, "declaration")) + expectedAfterRemoval,
                    mapOf(active to activeDraft, saved to savedContent), expectedAfterRemoval.size + 1)
            }
            if (constructorProperty) {
                val row = activeDraft.lineSequence().indexOfFirst { it.startsWith("val namedConstructor") }
                val named = JsonObject(request(peerRemoved, 18) + ("position" to position(namedConstructor.indexOf(name), row)))
                val denied = daemon.dispatch("intelligence.query", named).jsonObject
                assertEquals(JsonPrimitive("refused"), denied["status"], denied.toString())
                assertEquals(JsonPrimitive("kotlin.draftReferencesUnavailable"), denied.getValue("error").jsonObject["code"])
                assertFalse("references" in denied)
            }
            if (mutableProperty) {
                val row = activeDraft.lineSequence().indexOfFirst { it.startsWith("fun unsupported") }
                val operation = JsonObject(request(peerRemoved, 18) + ("position" to position(compound.indexOf(name), row)))
                val denied = daemon.dispatch("intelligence.query", operation).jsonObject
                assertEquals(JsonPrimitive("refused"), denied["status"], denied.toString())
                assertEquals(JsonPrimitive("kotlin.draftReferencesUnavailable"), denied.getValue("error").jsonObject["code"])
                assertFalse("references" in denied)
            }
            val stale = daemon.dispatch("intelligence.query",
                JsonObject(request(peerRemoved, 18) + ("expectedOverlayHash" to beforeRemoval.getValue("overlayHash")))).jsonObject
            assertEquals(JsonPrimitive("refused"), stale["status"])
            assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), stale.getValue("error").jsonObject["code"])
            assertFalse("references" in stale)
            if (outsideScope != null) {
                val captured = first.getValue("sourceAuthority").jsonObject
                val outside = buildJsonObject {
                    put("path", relative(outsideScope)); put("version", 3); put("content", Files.readString(outsideScope))
                }
                val mixed = JsonObject(captured + ("documents" to JsonArray(captured.getValue("documents").jsonArray + outside)))
                val foreign = JsonObject(first + ("sourceAuthority" to mixed))
                val denied = daemon.dispatch("intelligence.query", foreign).jsonObject
                assertEquals(JsonPrimitive("refused"), denied["status"], denied.toString())
                assertEquals(JsonPrimitive("kotlin.testDraftScopeUnavailable"), denied.getValue("error").jsonObject["code"])
                assertFalse("references" in denied)
                if (companion) {
                    val definition = daemon.dispatch("intelligence.query", JsonObject(
                        foreign - setOf("includeDeclaration", "limit") + ("kind" to JsonPrimitive("definition")),
                    )).jsonObject
                    assertEquals(JsonPrimitive("refused"), definition["status"], definition.toString())
                    assertEquals(JsonPrimitive("kotlin.testDraftScopeUnavailable"), definition.getValue("error").jsonObject["code"])
                    assertFalse("locations" in definition)
                }
            }
        }
    }

    @When("the daemon finds Kotlin draft type usages with {string} evidence")
    fun draftTypeReferences(mode: String) {
        if (mode != "main") {
            savedKotlinTestReads(mode)
            return
        }
        prepareSavedKotlinCycle()
        val verify = prepareDraftTypeReferences(root.resolve(path))
        before = images()
        withSavedRefactoringDaemon { daemon, start -> verify(daemon, start()) }
        assertTrue(images().keys.none { it.toString().endsWith(".class") })
    }

    private fun prepareDraftTypeReferences(
        source: Path,
        testEvidence: String? = null,
        testProbe: String = "",
    ): (DaemonSession, JsonObject) -> Unit {
        val namespace = Files.readAllLines(source).first().removePrefix("package ")
        val name = "UsageType"
        val declaration = "class $name(val value: Int)"
        val active = source.resolveSibling("TypeActive.kt")
        val peer = source.resolveSibling("TypePeer.kt")
        val saved = source.resolveSibling("TypeSaved.kt")
        val other = source.resolveSibling("TypeOther.kt")
        val activeSaved = "package $namespace\n$declaration\n"
        val importLine = "import $namespace.$name"
        val peerSaved = "package usage.consumer\n$importLine\n\nval old = $name(9)\n"
        val activeCall = "val active: $name = /* 😀 */ $name(1)"
        val peerCall = "val peer: $name = /* 😀 */ $name(2)"
        val savedCall = "fun fromSaved(input: $name): $name = $name(input.value)"
        val savedContent = "package $namespace\n$savedCall\n"
        Files.writeString(active, activeSaved)
        Files.writeString(peer, peerSaved)
        Files.writeString(saved, savedContent)
        Files.writeString(other, "package usage.other\nclass $name(val value: Int)\n")
        val draft = "$activeSaved\n$activeCall\n$testProbe"
        val peerDraft = "package usage.consumer\n$importLine\n\n$peerCall\nval other = usage.other.$name(5)\n"
        val peerChanged = peerDraft.replace(peerCall, "val peer = usage.other.$name(2)")
        fun relative(file: Path) = root.relativize(file).joinToString("/")
        fun digest(content: String) = sha(content.toByteArray(Charsets.UTF_8))
        fun locations(file: Path, row: Int, line: String) = Regex(name).findAll(line).map { match ->
            buildJsonObject {
                put("path", relative(file))
                put("range", buildJsonObject {
                    put("start", position(match.range.first, row))
                    put("end", position(match.range.last + 1, row))
                })
            }
        }.toList()
        return { daemon, authority ->
            val features = daemon.dispatch("server.capabilities", buildJsonObject {}).jsonObject.getValue("methods")
                .jsonArray.map { it.jsonObject }.single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
            val capability = if (testEvidence == null) "kotlinDraftSameSourceSetTypeReferences" else "kotlinTestDraftSameSourceSetTypeReferences"
            assertEquals(JsonPrimitive(true), features[capability])
            fun request(
                selected: Path, row: Int, col: Int, companion: String, version: Int, includeDeclaration: Boolean = false,
            ) = JsonObject(authority + buildJsonObject {
                val selectedContent = if (selected == active) draft else companion
                put("requestId", "draft-type-references-$version-$row"); put("kind", "references"); put("languageId", "kotlin")
                put("path", relative(selected)); put("position", position(col, row)); put("includeDeclaration", includeDeclaration)
                put("expectedDocumentVersion", if (selected == active) 10 else version)
                put("expectedDocumentSha256", digest(selectedContent))
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray {
                        add(buildJsonObject { put("path", relative(active)); put("version", 10); put("content", draft) })
                        add(buildJsonObject { put("path", relative(peer)); put("version", version); put("content", companion) })
                    })
                })
            })
            fun verify(query: JsonObject, expected: List<JsonObject>, companion: String, version: Int): String {
                val result = daemon.dispatch("intelligence.query", query).jsonObject
                assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                assertEquals(JsonPrimitive("partial"), result["completeness"])
                assertEquals(JsonPrimitive(false), result["complete"])
                assertEquals(JsonPrimitive(expected.size), result["total"])
                assertEquals(JsonArray(expected), result["references"])
                assertEquals(JsonPrimitive(if (testEvidence == null) "main" else "test"), result["sourceSetKind"])
                assertEquals(testEvidence?.let(::JsonPrimitive), result["javaEvidence"])
                assertEquals(buildJsonObject {
                    put(relative(active), digest(draft)); put(relative(peer), digest(companion)); put(relative(saved), digest(savedContent))
                }, result["referenceContentSha256"])
                val proof = result.getValue("sourceAuthority").jsonObject
                val attested = proof.getValue("documents").jsonArray.map { it.jsonObject }.associateBy { it.getValue("path").jsonPrimitive.content }
                assertEquals(setOf(relative(active), relative(peer)), attested.keys)
                assertEquals(JsonPrimitive(10), attested.getValue(relative(active))["version"])
                assertEquals(JsonPrimitive(digest(draft)), attested.getValue(relative(active))["contentSha256"])
                assertEquals(JsonPrimitive(version), attested.getValue(relative(peer))["version"])
                assertEquals(JsonPrimitive(digest(companion)), attested.getValue(relative(peer))["contentSha256"])
                return proof.getValue("overlayHash").jsonPrimitive.content
            }
            val activeUses = locations(active, 3, activeCall)
            val peerImport = locations(peer, 1, importLine)
            val savedUses = locations(saved, 1, savedCall)
            val all = activeUses + peerImport + locations(peer, 3, peerCall) + savedUses
            val declarationQuery = request(active, 1, declaration.indexOf(name), peerDraft, 20)
            val overlay = verify(declarationQuery, all, peerDraft, 20)
            verify(request(active, 3, activeCall.indexOf(name), peerDraft, 20), all, peerDraft, 20)
            verify(request(peer, 1, importLine.indexOf(name), peerDraft, 20), all, peerDraft, 20)
            val after = request(active, 3, activeCall.lastIndexOf(name), peerChanged, 21, includeDeclaration = true)
            val changed = verify(after, locations(active, 1, declaration) + activeUses + peerImport + savedUses, peerChanged, 21)
            assertNotEquals(overlay, changed)
            val stale = daemon.dispatch("intelligence.query", JsonObject(after + ("expectedOverlayHash" to JsonPrimitive(overlay)))).jsonObject
            assertEquals(JsonPrimitive("refused"), stale["status"])
            assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), stale.getValue("error").jsonObject["code"])
            assertFalse("references" in stale)
        }
    }

    @When("the daemon finds Kotlin draft implementations with {string} evidence")
    fun draftImplementations(mode: String) = draftStructuralNavigation(mode, hierarchy = false)

    @When("the daemon finds Kotlin draft type hierarchies with {string} evidence")
    fun draftTypeHierarchy(mode: String) = draftStructuralNavigation(mode, hierarchy = true)

    private fun draftStructuralNavigation(mode: String, hierarchy: Boolean) {
        if (mode != "main") {
            savedKotlinTestReads(mode)
            return
        }
        runMainDraftNavigation { source, outside -> prepareDraftStructuralNavigation(source, outside, hierarchy = hierarchy) }
    }

    private fun runMainDraftNavigation(prepare: (Path, Path) -> ((DaemonSession, JsonObject) -> Unit)) {
        prepareSavedKotlinCycle()
        val source = root.resolve(path)
        val outside = root.resolve(root.relativize(source).toString().replace("/src/main/", "/src/test/"))
        Files.createDirectories(outside.parent)
        Files.writeString(outside, "package outside\nclass Outside\n")
        val verify = prepare(source, outside)
        before = images()
        withSavedRefactoringDaemon { daemon, start -> verify(daemon, start()) }
        assertTrue(images().keys.none { it.toString().endsWith(".class") })
    }

    private fun prepareDraftStructuralNavigation(
        source: Path,
        outside: Path,
        testEvidence: String? = null,
        testProbe: String = "",
        hierarchy: Boolean = false,
    ): (DaemonSession, JsonObject) -> Unit {
        val pkg = Files.readAllLines(source).first()
        val active = source.resolveSibling("ImplementationActive.kt")
        val peer = source.resolveSibling("ImplementationPeer.kt")
        val saved = source.resolveSibling("ImplementationSaved.kt")
        val rootName = "DraftContract"
        val bareRoot = "/* 😀 */ interface $rootName"
        val rootLine = bareRoot + if (hierarchy) " : ActiveParent, PeerParent, SavedParent" else ""
        val otherLine = "interface EmptyContract"
        val base = "$pkg\n$bareRoot\n$otherLine\n"
        val activeParent = "/* 😀 */ interface ActiveParent"
        val peerParent = "/* 😀 */ interface PeerParent : PeerAncestor"
        val peerAncestor = "interface PeerAncestor"
        val savedParent = "/* 😀 */ interface SavedParent"
        val activeLine = "/* 😀 */ class ActiveImpl : $rootName"
        val peerLine = "/* 😀 */ class PeerImpl : $rootName"
        val savedLine = "/* 😀 */ class SavedImpl : $rootName"
        val draft = "$pkg\n$rootLine\n$otherLine\n$activeLine\n" + (if (hierarchy) "$activeParent\n" else "") + testProbe
        val peerDraft = "$pkg\n\n$peerLine\nclass Other : EmptyContract\n" +
            if (hierarchy) "$peerParent\n$peerAncestor\n" else ""
        val peerChanged = peerDraft.replace(peerLine, "class PeerImpl").replace("PeerParent : PeerAncestor", "PeerParent")
        val savedContent = "$pkg\n$savedLine\n" + if (hierarchy) "$savedParent\n" else ""
        Files.writeString(active, base)
        Files.writeString(peer, "$pkg\nclass OldPeerImpl : $rootName\n")
        Files.writeString(saved, savedContent)
        fun relative(file: Path) = root.relativize(file).joinToString("/")
        fun digest(text: String) = sha(text.toByteArray(Charsets.UTF_8))
        fun verifySymbol(symbol: JsonObject, file: Path, row: Int, line: String, name: String, text: String) {
            val column = line.indexOf(name)
            assertEquals(JsonPrimitive(name), symbol["name"])
            assertEquals(JsonPrimitive(digest(text)), symbol["contentSha256"])
            assertEquals(buildJsonObject {
                put("path", relative(file))
                put("range", buildJsonObject { put("start", position(column, row)); put("end", position(column + name.length, row)) })
            }, symbol["location"])
        }
        return { daemon, authority ->
            val caps = daemon.dispatch("server.capabilities", buildJsonObject {}).jsonObject.getValue("methods").jsonArray
                .map { it.jsonObject }.single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
            val prefix = if (testEvidence == null) "kotlinDraft" else "kotlinTestDraft"
            val feature = prefix + "SameSourceSet" + if (hierarchy) "TypeHierarchy" else "Implementations"
            assertEquals(JsonPrimitive(true), caps[feature])
            fun request(companion: String, version: Int, row: Int = 1, column: Int = rootLine.indexOf(rootName),
                        limit: Int = 10, extra: Boolean = false, direction: String? = null) =
                JsonObject(authority + buildJsonObject {
                    put("kind", if (hierarchy) "typeHierarchy" else "implementations")
                    put("requestId", "draft-navigation-$version"); put("languageId", "kotlin")
                    direction?.let { put("direction", it) }
                    put("path", relative(active)); put("position", position(column, row)); put("limit", limit)
                    put("expectedDocumentVersion", 10); put("expectedDocumentSha256", digest(draft))
                    put("sourceAuthority", buildJsonObject {
                        put("kind", "immutable-editor-overlay")
                        put("documents", buildJsonArray {
                            add(buildJsonObject { put("path", relative(active)); put("version", 10); put("content", draft) })
                            add(buildJsonObject { put("path", relative(peer)); put("version", version); put("content", companion) })
                            if (extra) add(buildJsonObject {
                                put("path", relative(outside)); put("version", 1); put("content", Files.readString(outside))
                            })
                        })
                    })
                })
            fun call(query: JsonObject) = daemon.dispatch("intelligence.query", query).jsonObject
            fun verified(query: JsonObject, expected: Int, returned: Int, companion: String, version: Int): JsonObject {
                val response = call(query)
                assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
                assertEquals(JsonPrimitive(if (hierarchy) "kotlin-k2-fir-type-hierarchy-v1" else "kotlin-k2-fir-direct-implementations-v1"),
                    response["providerId"])
                assertEquals(JsonPrimitive(if (hierarchy) "kotlin-source-set-type-hierarchy" else "kotlin-source-set-direct-implementations"),
                    response["scope"])
                if (hierarchy) assertEquals(query["direction"] ?: JsonPrimitive("both"), response["direction"])
                else assertEquals(JsonPrimitive("type"), response["targetKind"])
                assertEquals(JsonPrimitive(false), response["complete"])
                assertEquals(JsonPrimitive("partial"), response["completeness"])
                assertEquals(JsonPrimitive(expected == returned), response["scopeComplete"])
                assertEquals(JsonPrimitive(expected), response["total"]); assertEquals(JsonPrimitive(returned), response["returned"])
                assertEquals(JsonPrimitive(testEvidence?.let { "test" } ?: "main"), response["sourceSetKind"])
                assertEquals(testEvidence?.let(::JsonPrimitive), response["javaEvidence"])
                verifySymbol(response.getValue("root").jsonObject, active, 1, rootLine, rootName, draft)
                val proof = response.getValue("sourceAuthority").jsonObject
                assertEquals(authority["expectedSnapshotHash"], proof["baseSnapshotHash"])
                val docs = proof.getValue("documents").jsonArray.map { it.jsonObject }.associateBy { it.getValue("path").jsonPrimitive.content }
                assertEquals(setOf(relative(active), relative(peer)), docs.keys)
                assertEquals(JsonPrimitive(10), docs.getValue(relative(active))["version"])
                assertEquals(JsonPrimitive(digest(draft)), docs.getValue(relative(active))["contentSha256"])
                assertEquals(JsonPrimitive(version), docs.getValue(relative(peer))["version"])
                assertEquals(JsonPrimitive(digest(companion)), docs.getValue(relative(peer))["contentSha256"])
                return response
            }
            val initialCount = if (hierarchy) 7 else 3
            val updatedCount = if (hierarchy) 5 else 2
            val first = verified(request(peerDraft, 20), initialCount, initialCount, peerDraft, 20)
            val items = first.getValue("items").jsonArray.map { it.jsonObject }
            val childRelation = if (hierarchy) "subtype" else "concreteType"
            assertTrue(items.take(3).all { it["relation"] == JsonPrimitive(childRelation) })
            verifySymbol(items[0].getValue("symbol").jsonObject, active, 3, activeLine, "ActiveImpl", draft)
            verifySymbol(items[1].getValue("symbol").jsonObject, peer, 2, peerLine, "PeerImpl", peerDraft)
            verifySymbol(items[2].getValue("symbol").jsonObject, saved, 1, savedLine, "SavedImpl", savedContent)
            if (hierarchy) {
                assertTrue(items.drop(3).all { it["relation"] == JsonPrimitive("supertype") })
                verifySymbol(items[3].getValue("symbol").jsonObject, active, 4, activeParent, "ActiveParent", draft)
                verifySymbol(items[4].getValue("symbol").jsonObject, peer, 4, peerParent, "PeerParent", peerDraft)
                verifySymbol(items[5].getValue("symbol").jsonObject, peer, 5, peerAncestor, "PeerAncestor", peerDraft)
                verifySymbol(items[6].getValue("symbol").jsonObject, saved, 2, savedParent, "SavedParent", savedContent)
            }
            fun names(result: JsonObject) = result.getValue("items").jsonArray.map {
                it.jsonObject.getValue("symbol").jsonObject.getValue("name").jsonPrimitive.content
            }
            val next = request(peerChanged, 21, row = 3, column = activeLine.indexOf(rootName))
            val updated = verified(next, updatedCount, updatedCount, peerChanged, 21)
            val children = listOf("ActiveImpl", "SavedImpl")
            val parents = if (hierarchy) listOf("ActiveParent", "PeerParent", "SavedParent") else emptyList()
            assertEquals(children + parents, names(updated))
            if (hierarchy) {
                assertEquals(parents, names(verified(request(peerChanged, 21, direction = "supertypes"), 3, 3, peerChanged, 21)))
                assertEquals(children, names(verified(request(peerChanged, 21, direction = "subtypes"), 2, 2, peerChanged, 21)))
            }
            verified(request(peerChanged, 21, limit = 1), updatedCount, 1, peerChanged, 21)
            val oldHash = first.getValue("sourceAuthority").jsonObject.getValue("overlayHash")
            assertNotEquals(oldHash, updated.getValue("sourceAuthority").jsonObject["overlayHash"])
            fun refuse(query: JsonObject, code: String) {
                val response = call(query)
                assertEquals(JsonPrimitive("refused"), response["status"], response.toString())
                assertEquals(JsonPrimitive(code), response.getValue("error").jsonObject["code"])
                assertFalse("items" in response || "scopeComplete" in response)
            }
            refuse(JsonObject(next + ("expectedOverlayHash" to oldHash)), "kotlin.draftAuthorityStale")
            refuse(request(peerDraft, 20, extra = true),
                if (testEvidence == null) "kotlin.draftSourceSetScopeUnavailable" else "kotlin.testDraftScopeUnavailable")
        }
    }

    @When("the daemon finds Kotlin draft call hierarchies with {string} evidence")
    fun draftCallHierarchy(mode: String) {
        if (mode != "main") {
            savedKotlinTestReads(mode)
            return
        }
        runMainDraftNavigation { source, outside -> prepareDraftCallHierarchy(source, outside) }
    }

    private fun prepareDraftCallHierarchy(
        source: Path,
        outside: Path,
        testEvidence: String? = null,
        testProbe: String = "",
    ): (DaemonSession, JsonObject) -> Unit {
        val pkg = Files.readAllLines(source).first()
        val active = source.resolveSibling("CallsActive.kt")
        val peer = source.resolveSibling("CallsPeer.kt")
        val saved = source.resolveSibling("CallsSaved.kt")
        val local = "fun localLeaf(value: Int): Int = value + 1"
        val anchor = "/* 😀 */ fun anchor(value: Int): Int = /* 😀 */ localLeaf(value) + savedLeaf(value)"
        val activeCaller = "fun activeCaller(value: Int): Int = /* 😀 */ anchor(value)"
        val peerCaller = "fun peerCaller(value: Int): Int = /* 😀 */ anchor(value) + anchor(value + 1)"
        val savedCaller = "fun savedCaller(value: Int): Int = /* 😀 */ anchor(value)"
        val savedLeaf = "fun savedLeaf(value: Int): Int = value * 2"
        val draft = "$pkg\n$local\n$anchor\n$activeCaller\n$testProbe"
        val peerDraft = "$pkg\n\n$peerCaller\n"
        val peerChanged = peerDraft.replace(" + anchor(value + 1)", "")
        val savedSource = "$pkg\n$savedLeaf\n$savedCaller\n"
        Files.writeString(active, "$pkg\nfun anchor(value: Int): Int = value\n")
        Files.writeString(peer, "$pkg\nfun oldCaller(value: Int): Int = anchor(value)\n")
        Files.writeString(saved, savedSource)

        fun relative(file: Path) = root.relativize(file).joinToString("/")
        fun digest(text: String) = sha(text.toByteArray(Charsets.UTF_8))
        fun range(file: Path, row: Int, column: Int, length: Int) = buildJsonObject {
            put("path", relative(file))
            put("range", buildJsonObject { put("start", position(column, row)); put("end", position(column + length, row)) })
        }
        fun checkSymbol(record: JsonObject, file: Path, row: Int, line: String, name: String, text: String) {
            assertEquals(JsonPrimitive(name), record["name"])
            assertEquals(JsonPrimitive(digest(text)), record["contentSha256"])
            assertEquals(range(file, row, line.indexOf(name), name.length), record["location"])
        }
        fun sites(file: Path, row: Int, line: String, name: String, text: String) =
            Regex(Regex.escape(name) + "\\(").findAll(line).map {
                JsonObject(range(file, row, it.range.first, name.length) + ("contentSha256" to JsonPrimitive(digest(text))))
            }.toList()
        fun checkItem(item: JsonObject, file: Path, row: Int, line: String, name: String, text: String, calls: List<JsonObject>) {
            checkSymbol(item.getValue("method").jsonObject, file, row, line, name, text)
            val identity = item.getValue("methodIdentity").jsonObject
            assertEquals(JsonPrimitive("kotlin-callable-binding-identity-v1"), identity["schemaVersion"])
            val binding = identity.getValue("jvmIdentity").jsonObject
            assertEquals(JsonPrimitive(name), binding["memberName"])
            assertEquals(JsonPrimitive("(I)I"), binding["descriptor"])
            assertEquals(JsonPrimitive("available"), item.getValue("sourceNavigation").jsonObject["status"])
            assertEquals(JsonArray(calls), item["callSites"])
        }

        return { daemon, authority ->
            val caps = daemon.dispatch("server.capabilities", buildJsonObject {}).jsonObject.getValue("methods").jsonArray
                .map { it.jsonObject }.single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
            val flag = if (testEvidence == null) "kotlinDraftSameSourceSetCallHierarchy" else "kotlinTestDraftSameSourceSetCallHierarchy"
            assertEquals(JsonPrimitive(true), caps[flag])
            fun request(
                direction: String, companion: String, version: Int, selectUse: Boolean = false, limit: Int = 20, extra: Boolean = false,
            ) = JsonObject(authority + buildJsonObject {
                put("requestId", "draft-call-hierarchy-$direction-$version"); put("kind", "callHierarchy"); put("languageId", "kotlin")
                put("direction", direction); put("path", relative(active)); put("limit", limit)
                put("position", if (selectUse) position(activeCaller.indexOf("anchor"), 3) else position(anchor.indexOf("anchor"), 2))
                put("expectedDocumentVersion", 10); put("expectedDocumentSha256", digest(draft))
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray {
                        add(buildJsonObject { put("path", relative(active)); put("version", 10); put("content", draft) })
                        add(buildJsonObject { put("path", relative(peer)); put("version", version); put("content", companion) })
                        if (extra) add(buildJsonObject {
                            put("path", relative(outside)); put("version", 1); put("content", Files.readString(outside))
                        })
                    })
                })
            })
            fun call(query: JsonObject) = daemon.dispatch("intelligence.query", query).jsonObject
            fun verify(query: JsonObject, companion: String, version: Int, total: Int, returned: Int = total): JsonObject {
                val result = call(query)
                assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                assertEquals(JsonPrimitive("kotlin-k2-fir-call-hierarchy-v1"), result["providerId"])
                assertEquals(JsonPrimitive("kotlin-source-set-direct-calls"), result["scope"])
                assertEquals(JsonPrimitive("kotlin-source-set"), result["targetScope"])
                assertEquals(query["direction"], result["direction"])
                assertEquals(JsonPrimitive("partial"), result["completeness"])
                assertEquals(JsonPrimitive(false), result["complete"])
                assertEquals(JsonPrimitive(total), result["total"]); assertEquals(JsonPrimitive(returned), result["returned"])
                assertEquals(JsonPrimitive(returned == total), result["scopeComplete"])
                assertEquals(JsonPrimitive(returned != total), result["truncated"])
                assertEquals(JsonPrimitive(if (testEvidence == null) "main" else "test"), result["sourceSetKind"])
                assertEquals(testEvidence?.let(::JsonPrimitive), result["javaEvidence"])
                checkSymbol(result.getValue("root").jsonObject, active, 2, anchor, "anchor", draft)
                val proof = result.getValue("sourceAuthority").jsonObject
                assertEquals(authority["expectedSnapshotHash"], proof["baseSnapshotHash"])
                val documents = proof.getValue("documents").jsonArray.map { it.jsonObject }.associateBy {
                    it.getValue("path").jsonPrimitive.content
                }
                assertEquals(setOf(relative(active), relative(peer)), documents.keys)
                assertEquals(JsonPrimitive(10), documents.getValue(relative(active))["version"])
                assertEquals(JsonPrimitive(digest(draft)), documents.getValue(relative(active))["contentSha256"])
                assertEquals(JsonPrimitive(version), documents.getValue(relative(peer))["version"])
                assertEquals(JsonPrimitive(digest(companion)), documents.getValue(relative(peer))["contentSha256"])
                return result
            }
            fun items(result: JsonObject) = result.getValue("items").jsonArray.map { it.jsonObject }
            val incoming = verify(request("incoming", peerDraft, 20), peerDraft, 20, 3)
            val callers = items(incoming)
            checkItem(callers[0], active, 3, activeCaller, "activeCaller", draft, sites(active, 3, activeCaller, "anchor", draft))
            checkItem(callers[1], peer, 2, peerCaller, "peerCaller", peerDraft, sites(peer, 2, peerCaller, "anchor", peerDraft))
            checkItem(callers[2], saved, 2, savedCaller, "savedCaller", savedSource, sites(saved, 2, savedCaller, "anchor", savedSource))
            val outgoing = verify(request("outgoing", peerDraft, 20), peerDraft, 20, 2)
            val callees = items(outgoing)
            checkItem(callees[0], active, 1, local, "localLeaf", draft, sites(active, 2, anchor, "localLeaf", draft))
            checkItem(callees[1], saved, 1, savedLeaf, "savedLeaf", savedSource, sites(active, 2, anchor, "savedLeaf", draft))
            val old = incoming.getValue("sourceAuthority").jsonObject.getValue("overlayHash")
            assertEquals(old, outgoing.getValue("sourceAuthority").jsonObject["overlayHash"])
            val next = request("incoming", peerChanged, 21, selectUse = true)
            val changed = verify(next, peerChanged, 21, 3)
            assertNotEquals(old, changed.getValue("sourceAuthority").jsonObject["overlayHash"])
            val changedLine = peerChanged.lines()[2]
            checkItem(items(changed)[1], peer, 2, changedLine, "peerCaller", peerChanged, sites(peer, 2, changedLine, "anchor", peerChanged))
            verify(request("incoming", peerChanged, 21, limit = 1), peerChanged, 21, 3, 1)
            fun refuse(query: JsonObject, code: String) {
                val response = call(query)
                assertEquals(JsonPrimitive("refused"), response["status"], response.toString())
                assertEquals(JsonPrimitive(code), response.getValue("error").jsonObject["code"])
                assertFalse("items" in response || "scopeComplete" in response)
            }
            refuse(JsonObject(next + ("expectedOverlayHash" to old)), "kotlin.draftAuthorityStale")
            refuse(request("incoming", peerDraft, 20, extra = true),
                if (testEvidence == null) "kotlin.draftSourceSetScopeUnavailable" else "kotlin.testDraftScopeUnavailable")
        }
    }

    @When("the daemon resolves a Kotlin draft call in the same MAIN source set")
    fun mainDraftDefinition() = exerciseMainDraftDefinition()

    @When("the daemon validates Kotlin draft definitions against saved files with {string} evidence")
    fun draftDefinitionAgainstSaved(mode: String) {
        if (mode == "main") exerciseMainDraftDefinition(DraftDefinitionCase.SAVED) else savedKotlinTestReads(mode)
    }

    @When("the daemon resolves overloaded Kotlin draft calls with {string} evidence")
    fun overloadedDraftDefinition(mode: String) {
        when (mode) {
            "main" -> exerciseMainDraftDefinition(DraftDefinitionCase.MEMBER)
            "companion-main" -> exerciseMainDraftDefinition(DraftDefinitionCase.COMPANION)
            else -> savedKotlinTestReads(mode)
        }
    }

    @When("the daemon resolves Kotlin draft types and constructors with {string} evidence")
    fun typeDraftDefinition(mode: String) {
        if (mode == "main") exerciseMainDraftDefinition(DraftDefinitionCase.TYPE) else savedKotlinTestReads(mode)
    }

    @When("the daemon resolves a Kotlin property from a draft with {string} evidence")
    fun propertyDraftDefinition(mode: String) {
        when (mode) {
            "main" -> exerciseMainDraftDefinition(DraftDefinitionCase.PROPERTY)
            "member-main" -> exerciseMainDraftDefinition(DraftDefinitionCase.MEMBER_PROPERTY)
            "mutable-main" -> exerciseMainDraftDefinition(DraftDefinitionCase.MUTABLE_PROPERTY)
            "mutable-top-level-main" -> exerciseMainDraftDefinition(DraftDefinitionCase.MUTABLE_TOP_LEVEL_PROPERTY)
            "mutable-constructor-main" -> exerciseMainDraftDefinition(DraftDefinitionCase.MUTABLE_CONSTRUCTOR_PROPERTY)
            "read-write-constructor-main" -> exerciseMainDraftDefinition(DraftDefinitionCase.READ_WRITE_CONSTRUCTOR_PROPERTY)
            "read-write-main" -> exerciseMainDraftDefinition(DraftDefinitionCase.READ_WRITE_PROPERTY)
            "constructor-main" -> exerciseMainDraftDefinition(DraftDefinitionCase.CONSTRUCTOR_PROPERTY)
            else -> savedKotlinTestReads(mode)
        }
    }

    @When("the daemon resolves a Java declaration from a Kotlin MAIN draft")
    fun localJavaDraftDefinition() {
        prepareSavedKotlinCycle()
        val pkg = if (maven) "pkg" else "fixture"
        val owner = if (maven) "Runner" else "Helper"
        val javaPath = "${if (maven) "app" else "lib"}/src/main/java/$pkg/$owner.java"
        val javaFile = root.resolve(javaPath)
        val original = Files.readString(javaFile).trimEnd().dropLast(1)
        val publicMethod = if (maven) original.replace("    static String fromJava()", "    public static String fromJava()") else original
        val java = publicMethod + """

            public static String fromJava(int value) { return Integer.toString(value); }
            static String packageOnly() { return "package"; }
            public String instanceOnly() { return "instance"; }
        }
        """.trimIndent().let { "\n$it\n" }
        Files.writeString(javaFile, java)
        val kotlinFile = root.resolve(path).resolveSibling("DraftUse.kt")
        Files.writeString(kotlinFile, "package $pkg\nval savedUse = \"disk\"\n")
        val kotlinPath = root.relativize(kotlinFile).joinToString("/")
        before = images()
        withSavedRefactoringDaemon { daemon, start ->
            verifyLocalJavaDraftDefinition(daemon, start(), kotlinPath, javaPath, pkg, owner)
        }
    }

    private fun verifyLocalJavaDraftDefinition(
        daemon: DaemonSession,
        authority: JsonObject,
        kotlinPath: String,
        javaPath: String,
        pkg: String,
        owner: String,
        expectedTestEvidence: String? = null,
    ) {
        val java = Files.readString(root.resolve(javaPath))
        fun call(method: String, args: JsonObject = buildJsonObject {}) = daemon.dispatch(method, args).jsonObject
        val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
        val capability = if (expectedTestEvidence == null) "kotlinDraftLocalJavaDefinition" else "kotlinTestDraftMainJavaDefinition"
        assertEquals(JsonPrimitive(true), features[capability])
        fun request(expression: String, name: String, version: Int, dirtyJava: Boolean = false): JsonObject {
            val dependency = if (expectedTestEvidence == null) "" else " + fixture.testonly.TestOnly.token()"
            val line = "val draftUse = /* 😀 */ $expression$dependency"
            val draft = "package $pkg\n$line\n"
            return JsonObject(authority + buildJsonObject {
                put("requestId", "draft-local-java-$version")
                put("kind", "definition"); put("languageId", "kotlin"); put("path", kotlinPath)
                put("position", position(line.indexOf(name) + 2, 1))
                put("expectedDocumentVersion", version)
                put("expectedDocumentSha256", sha(draft.toByteArray(Charsets.UTF_8)))
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray {
                        add(buildJsonObject { put("path", kotlinPath); put("version", version); put("content", draft) })
                        if (dirtyJava) add(buildJsonObject {
                            put("path", javaPath); put("version", 1); put("content", "// dirty\n$java")
                        })
                    })
                })
            })
        }
        fun ready(
            args: JsonObject, marker: String, descriptor: String, target: String = java,
            captured: Boolean = false, member: String = "fromJava",
        ) {
            val response = call("intelligence.query", args)
            assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
            assertEquals(JsonPrimitive(if (captured) "local-java-draft" else "local-java-saved"), response["definitionOrigin"])
            assertFalse("draftMainDependencyScope" in response)
            assertEquals(expectedTestEvidence?.let { JsonPrimitive("test") }, response["sourceSetKind"])
            assertEquals(expectedTestEvidence?.let(::JsonPrimitive), response["javaEvidence"])
            assertEquals(buildJsonObject {
                put("kind", "callable"); put("ownerBinaryName", "$pkg.$owner"); put("memberName", member)
                put("descriptor", descriptor)
            }, response["jvmIdentity"])
            assertEquals(buildJsonObject { put(javaPath, sha(target.toByteArray(Charsets.UTF_8))) },
                response["definitionContentSha256"])
            val location = response.getValue("locations").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(javaPath), location["path"])
            val lines = target.lines()
            val row = lines.indexOfFirst { marker in it }
            val column = lines[row].indexOf(member)
            assertEquals(buildJsonObject {
                put("start", position(column, row)); put("end", position(column + member.length, row))
            }, location["range"])
            val document = response.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray.single { it.jsonObject["path"] == JsonPrimitive(kotlinPath) }.jsonObject
            assertEquals(JsonPrimitive(kotlinPath), document["path"])
            assertEquals(args["expectedDocumentVersion"], document["version"])
            assertEquals(args["expectedDocumentSha256"], document["contentSha256"])
        }
        val initial = request("$owner.fromJava()", "fromJava", 10)
        ready(initial, "String fromJava()", "()Ljava/lang/String;")
        ready(request("$owner.fromJava(7)", "fromJava", 11), "String fromJava(int value)", "(I)Ljava/lang/String;")
        val instance = "$owner().instanceOnly()"
        ready(request(instance, "instanceOnly", 12), "String instanceOnly()", "()Ljava/lang/String;", member = "instanceOnly")
        for ((expression, name) in listOf("$owner.packageOnly()" to "packageOnly",
            "$owner.fromJava(true)" to "fromJava")
        ) {
            val refusal = call("intelligence.query", request(expression, name, 12))
            assertEquals(JsonPrimitive("refused"), refusal["status"], refusal.toString())
            assertEquals(JsonPrimitive("kotlin.draftDefinitionUnavailable"), refusal["error"]?.jsonObject?.get("code"))
            assertFalse("locations" in refusal)
        }
        val dirty = request("$owner.fromJava()", "fromJava", 10, dirtyJava = true)
        if (expectedTestEvidence == null) {
            ready(dirty, "String fromJava()", "()Ljava/lang/String;", "// dirty\n$java", captured = true)
            ready(request(instance, "instanceOnly", 13, dirtyJava = true), "String instanceOnly()",
                "()Ljava/lang/String;", "// dirty\n$java", captured = true, member = "instanceOnly")
        } else {
            val rejected = call("intelligence.query", dirty)
            assertEquals(JsonPrimitive("refused"), rejected["status"], rejected.toString())
            assertEquals(JsonPrimitive("kotlin.draftSourceSetScopeUnavailable"), rejected["error"]?.jsonObject?.get("code"))
        }
        ready(initial, "String fromJava()", "()Ljava/lang/String;")
    }

    private fun prepareTestMainJavaDefinitionSource(module: String, pkg: String, warm: Boolean): String {
        val path = "$module/src/main/java/$pkg/DraftJavaBridge.java"
        val file = Files.writeString(root.resolve(path), """
            package $pkg;
            public final class DraftJavaBridge {
                public static String fromJava() { return "java"; }
                public static String fromJava(int value) { return Integer.toString(value); }
                static String packageOnly() { return "package"; }
                public String instanceOnly() { return "instance"; }
            }
        """.trimIndent() + "\n")
        if (warm) {
            val outputPath = if (maven) "$module/target/classes" else "$module/build/classes/java/main"
            val output = Files.createDirectories(root.resolve(outputPath))
            assertEquals(0, requireNotNull(ToolProvider.getSystemJavaCompiler()).run(
                null, null, null, "-d", output.toString(), file.toString(),
            ))
        }
        return path
    }

    private enum class DraftDefinitionCase { DRAFT, SAVED, MEMBER, COMPANION, TYPE, PROPERTY, MEMBER_PROPERTY, CONSTRUCTOR_PROPERTY, MUTABLE_PROPERTY, READ_WRITE_PROPERTY, MUTABLE_CONSTRUCTOR_PROPERTY, READ_WRITE_CONSTRUCTOR_PROPERTY, MUTABLE_TOP_LEVEL_PROPERTY }

    private fun exerciseMainDraftDefinition(definitionCase: DraftDefinitionCase = DraftDefinitionCase.DRAFT) {
        prepareSavedKotlinCycle()
        val source = root.resolve(path)
        val packageLine = Files.readAllLines(source).first()
        val files = prepareDraftDocuments(source.parent, source.parent, packageLine)
        prepareDefinitionSource(files.first, packageLine, definitionCase)
        before = images()
        withSavedRefactoringDaemon { daemon, start ->
            verifySameSourceSetDraftDefinition(files, packageLine, daemon, start(),
                definitionCase = definitionCase)
        }
    }

    private fun memberDefinitionSource(packageLine: String, extra: String = "") = """
        $packageLine
        class LocalAnswer {
            fun render(value: String): String = value$extra
            fun render(value: Int): String = value.toString()$extra
        }
    """.trimIndent() + "\n"

    private fun prepareDefinitionSource(file: Path, packageLine: String, definitionCase: DraftDefinitionCase, extra: String = "") {
        val overloads = """
            class Bucket { operator fun plusAssign(value: Int) {} }
            class Counter { operator fun plus(value: Int): Counter = this }
            class AssignAnswer { var savedOnlyValue = Bucket() }
            class OverloadedAnswer { var savedOnlyValue = Counter() }
        """.trimIndent() + "\n"
        when (definitionCase) {
            DraftDefinitionCase.MEMBER -> Files.writeString(file, memberDefinitionSource(packageLine, extra))
            DraftDefinitionCase.COMPANION -> Files.writeString(file, """
                $packageLine
                class Answer {
                    companion object {
                        fun /* 😀 */ score(value: Int): Int = value
                        fun score(value: String): Int = value.length
                        @JvmStatic fun staticOnly(value: Int): Int = value
                    }
                    fun score(instance: Int): Int = instance + 100
                }
                class OtherAnswer { companion object { fun score(other: Int): Int = other } }
            """.trimIndent() + "\n")
            DraftDefinitionCase.TYPE -> Files.writeString(file,
                "$packageLine\n/* 😀 */ class LocalAnswer(val value: Int) { fun result(): String = value.toString()$extra }\n")
            DraftDefinitionCase.CONSTRUCTOR_PROPERTY, DraftDefinitionCase.MUTABLE_CONSTRUCTOR_PROPERTY,
            DraftDefinitionCase.READ_WRITE_CONSTRUCTOR_PROPERTY -> Files.writeString(file, """
                $packageLine
                class LocalAnswer(
                    ${if (definitionCase == DraftDefinitionCase.CONSTRUCTOR_PROPERTY) "val" else "var"} /* 😀 */ savedOnlyValue: Int,
                )
                class OtherAnswer(val savedOnlyValue: Int)
                class ValueOnly(savedOnlyValue: Int) { val copy = savedOnlyValue }
                val savedOnlyValue: Int = 9
                fun dependencyProof(): String = "seed"$extra
            """.trimIndent() + "\n" + if (definitionCase == DraftDefinitionCase.READ_WRITE_CONSTRUCTOR_PROPERTY) overloads else "")
            DraftDefinitionCase.MEMBER_PROPERTY, DraftDefinitionCase.MUTABLE_PROPERTY, DraftDefinitionCase.READ_WRITE_PROPERTY -> Files.writeString(file, """
                $packageLine
                class LocalAnswer {
                    ${if (definitionCase == DraftDefinitionCase.MEMBER_PROPERTY) "val" else "var"} /* 😀 */ savedOnlyValue: Int = 7
                }
                class OtherAnswer { val savedOnlyValue: Int = 8 }
                val savedOnlyValue: Int = 9
                fun dependencyProof(): String = "seed"$extra
            """.trimIndent() + "\n" + if (definitionCase == DraftDefinitionCase.READ_WRITE_PROPERTY) overloads else "")
            DraftDefinitionCase.MUTABLE_TOP_LEVEL_PROPERTY -> Files.writeString(file, """
                $packageLine
                var /* 😀 */ savedOnlyValue: Int = 7
                class OtherAnswer(var savedOnlyValue: Int = 8)
                var assignedOnly = Bucket()
                var overloadedOnly = Counter()
                fun dependencyProof(): String = "seed"$extra
            """.trimIndent() + "\n" + overloads)
            DraftDefinitionCase.PROPERTY -> Files.writeString(file,
                "$packageLine\nval /* 😀 */ savedOnlyValue: Int = 7\nfun dependencyProof(): String = \"seed\"$extra\n")
            else -> Unit
        }
    }

    private fun verifySameSourceSetDraftDefinition(
        files: Pair<Path, Path>, packageLine: String, daemon: DaemonSession, authority: JsonObject,
        expectedJavaEvidence: String? = null,
        declarationBody: String = "text",
        outsideSourceSet: Path? = null,
        definitionCase: DraftDefinitionCase = DraftDefinitionCase.DRAFT,
    ) {
        val (declarations, uses) = files
        val declarationPath = root.relativize(declarations).joinToString("/")
        val usePath = root.relativize(uses).joinToString("/")
        val pkg = packageLine.removePrefix("package ")
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
        val capabilityName = if (expectedJavaEvidence == null) "kotlinDraftSameSourceSetDefinition"
            else "kotlinTestDraftSameSourceSetDefinition"
        assertEquals(JsonPrimitive(true), features[capabilityName])
        if (definitionCase == DraftDefinitionCase.SAVED) {
            val savedCapability = if (expectedJavaEvidence == null) "kotlinDraftSameSourceSetSavedDefinition"
                else "kotlinTestDraftSameSourceSetSavedDefinition"
            assertEquals(JsonPrimitive(true), features[savedCapability])
        }
        if (definitionCase == DraftDefinitionCase.MEMBER) {
            val memberCapability = if (expectedJavaEvidence == null) "kotlinDraftSameSourceSetMemberDefinition"
                else "kotlinTestDraftSameSourceSetMemberDefinition"
            assertEquals(JsonPrimitive(true), features[memberCapability])
        }
        if (definitionCase == DraftDefinitionCase.COMPANION) {
            assertEquals(JsonPrimitive(true), features["kotlinDraftSameSourceSetCompanionFunctionDefinition"])
        }
        if (definitionCase == DraftDefinitionCase.TYPE) {
            val typeCapability = if (expectedJavaEvidence == null) "kotlinDraftSameSourceSetTypeDefinition"
                else "kotlinTestDraftSameSourceSetTypeDefinition"
            assertEquals(JsonPrimitive(true), features[typeCapability])
        }
        val memberProperty = definitionCase == DraftDefinitionCase.MEMBER_PROPERTY
        val readWriteConstructor = definitionCase == DraftDefinitionCase.READ_WRITE_CONSTRUCTOR_PROPERTY
        val mutableConstructorProperty = definitionCase == DraftDefinitionCase.MUTABLE_CONSTRUCTOR_PROPERTY || readWriteConstructor
        val constructorProperty = definitionCase == DraftDefinitionCase.CONSTRUCTOR_PROPERTY || mutableConstructorProperty
        val readWriteProperty = definitionCase == DraftDefinitionCase.READ_WRITE_PROPERTY || readWriteConstructor
        val mutableTopLevel = definitionCase == DraftDefinitionCase.MUTABLE_TOP_LEVEL_PROPERTY
        val mutableProperty = definitionCase == DraftDefinitionCase.MUTABLE_PROPERTY || readWriteProperty ||
            mutableConstructorProperty || mutableTopLevel
        val classProperty = memberProperty || constructorProperty || (mutableProperty && !mutableTopLevel)
        val propertyDefinition = definitionCase == DraftDefinitionCase.PROPERTY || classProperty || mutableTopLevel
        if (propertyDefinition) {
            val prefix = if (expectedJavaEvidence == null) "kotlinDraft" else "kotlinTestDraft"
            val feature = when (definitionCase) {
                DraftDefinitionCase.CONSTRUCTOR_PROPERTY -> "SameSourceSetConstructorPropertyDefinition"
                DraftDefinitionCase.MUTABLE_CONSTRUCTOR_PROPERTY -> "SameSourceSetMutableConstructorPropertyDefinition"
                DraftDefinitionCase.READ_WRITE_CONSTRUCTOR_PROPERTY -> "SameSourceSetReadWriteConstructorPropertyDefinition"
                DraftDefinitionCase.MEMBER_PROPERTY -> "SameSourceSetMemberPropertyDefinition"
                DraftDefinitionCase.MUTABLE_PROPERTY -> "SameSourceSetMutablePropertyDefinition"
                DraftDefinitionCase.MUTABLE_TOP_LEVEL_PROPERTY -> "SameSourceSetMutableTopLevelPropertyDefinition"
                DraftDefinitionCase.READ_WRITE_PROPERTY -> "SameSourceSetReadWritePropertyDefinition"
                else -> "SameSourceSetPropertyDefinition"
            }
            assertEquals(JsonPrimitive(true), features[prefix + feature])
            if (mutableTopLevel) assertEquals(JsonPrimitive(true), features[prefix + "SameSourceSetReadWriteTopLevelPropertyDefinition"])
        }
        fun document(file: String, version: Int, text: String) = buildJsonObject {
            put("path", file); put("version", version); put("content", text)
        }
        fun request(name: String, use: JsonObject, companion: JsonObject? = null): JsonObject {
            val text = use.getValue("content").jsonPrimitive.content
            val line = text.lines().indexOfFirst { it.startsWith("val draftUse") }
            val point = text.lines()[line].indexOf(name) + 2
            return JsonObject(authority + buildJsonObject {
                put("requestId", "same-main-definition-" + use.getValue("version") + "-" + companion?.get("version"))
                put("kind", "definition"); put("languageId", "kotlin"); put("path", usePath)
                put("expectedDocumentVersion", use.getValue("version"))
                put("expectedDocumentSha256", sha(text.toByteArray(Charsets.UTF_8)))
                put("position", position(point, line))
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray { add(use); companion?.let(::add) })
                })
            })
        }
        fun ready(
            args: JsonObject, target: JsonObject, name: String, owner: String,
            descriptor: String = "(Ljava/lang/String;)Ljava/lang/String;",
            savedTarget: Boolean = false,
            declarationMarker: String = "fun $name(",
            identityKind: String = "callable",
            memberName: String = name,
            readWriteAccess: Boolean = false,
            functionDeclarationKind: String? = null,
        ): JsonElement {
            val response = call("intelligence.query", args)
            assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
            assertEquals(JsonPrimitive(if (savedTarget) "same-source-set-kotlin-saved" else "same-source-set-kotlin-draft"),
                response["definitionOrigin"])
            assertFalse("draftMainDependencyScope" in response)
            assertEquals(functionDeclarationKind?.let(::JsonPrimitive), response["functionDeclarationKind"])
            assertEquals(expectedJavaEvidence?.let { JsonPrimitive("test") }, response["sourceSetKind"])
            assertEquals(expectedJavaEvidence?.let(::JsonPrimitive), response["javaEvidence"])
            if (identityKind == "property") {
                val material = listOf("kotlin-jvm-property-v1", "$pkg.$owner", name, descriptor).joinToString("\u0000")
                assertEquals(buildJsonObject {
                    put("kind", "property"); put("ownerBinaryName", "$pkg.$owner"); put("propertyName", name)
                    put("descriptor", descriptor); put("symbolId", "kotlin-jvm-property-v1:${sha(material.toByteArray(Charsets.UTF_8))}")
                }, response["kotlinPropertyIdentity"])
                assertFalse("jvmIdentity" in response)
                val declarationKind = when (definitionCase) {
                    DraftDefinitionCase.CONSTRUCTOR_PROPERTY, DraftDefinitionCase.MUTABLE_CONSTRUCTOR_PROPERTY,
                    DraftDefinitionCase.READ_WRITE_CONSTRUCTOR_PROPERTY -> JsonPrimitive("constructor")
                    DraftDefinitionCase.MEMBER_PROPERTY, DraftDefinitionCase.MUTABLE_PROPERTY,
                    DraftDefinitionCase.READ_WRITE_PROPERTY -> JsonPrimitive("member")
                    DraftDefinitionCase.MUTABLE_TOP_LEVEL_PROPERTY -> JsonPrimitive("top-level")
                    else -> null
                }
                assertEquals(declarationKind, response["propertyDeclarationKind"])
                assertEquals(if (mutableProperty) JsonPrimitive("var") else null, response["propertyMutability"])
                assertEquals(if (readWriteAccess) JsonPrimitive("read-write") else null, response["accessKind"])
            } else {
                assertEquals(buildJsonObject {
                    put("kind", identityKind); put("ownerBinaryName", "$pkg.$owner"); put("memberName", memberName)
                    put("descriptor", descriptor)
                }, response["jvmIdentity"])
                assertFalse("kotlinPropertyIdentity" in response)
            }
            val location = response.getValue("locations").jsonArray.single().jsonObject
            assertEquals(target["path"], location["path"])
            val targetText = target.getValue("content").jsonPrimitive.content
            val lines = targetText.lines()
            val savedDigests = if (savedTarget) buildJsonObject {
                put(target.getValue("path").jsonPrimitive.content, sha(targetText.toByteArray(Charsets.UTF_8)))
            } else null
            assertEquals(savedDigests, response["definitionContentSha256"])
            val row = lines.indexOfFirst { declarationMarker in it }
            val column = lines[row].indexOf(name)
            assertEquals(buildJsonObject {
                put("start", position(column, row)); put("end", position(column + name.length, row))
            }, location["range"])
            val source = response.getValue("sourceAuthority").jsonObject
            val expected = args.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray.map { it.jsonObject }
            val actual = source.getValue("documents").jsonArray.map { it.jsonObject }.associateBy { it.getValue("path") }
            assertEquals(expected.size, actual.size)
            for (doc in expected) {
                val observed = actual.getValue(doc.getValue("path"))
                assertEquals(doc["version"], observed["version"])
                assertEquals(JsonPrimitive(sha(doc.getValue("content").jsonPrimitive.content.toByteArray(Charsets.UTF_8))),
                    observed["contentSha256"])
            }
            return source.getValue("overlayHash")
        }
        fun refuse(args: JsonObject, code: String) {
            val response = call("intelligence.query", args)
            assertEquals(JsonPrimitive("refused"), response["status"], response.toString())
            assertEquals(JsonPrimitive(code), response["error"]?.jsonObject?.get("code"))
            assertFalse("locations" in response || "kotlinPropertyIdentity" in response)
        }
        if (propertyDefinition) {
            val name = "savedOnlyValue"
            val saved = Files.readString(declarations)
            val header = "${if (mutableProperty) "var" else "val"} /* 😀 */ $name"
            val receiver = when (definitionCase) {
                DraftDefinitionCase.CONSTRUCTOR_PROPERTY, DraftDefinitionCase.MUTABLE_CONSTRUCTOR_PROPERTY,
                    DraftDefinitionCase.READ_WRITE_CONSTRUCTOR_PROPERTY -> "LocalAnswer(7)."
                DraftDefinitionCase.MEMBER_PROPERTY, DraftDefinitionCase.MUTABLE_PROPERTY,
                DraftDefinitionCase.READ_WRITE_PROPERTY -> "LocalAnswer()."
                else -> ""
            }
            val otherReads = when (definitionCase) {
                DraftDefinitionCase.CONSTRUCTOR_PROPERTY, DraftDefinitionCase.MUTABLE_CONSTRUCTOR_PROPERTY,
                    DraftDefinitionCase.READ_WRITE_CONSTRUCTOR_PROPERTY -> "val unrelated = OtherAnswer(8).$name + $name + ValueOnly(10).copy\n"
                DraftDefinitionCase.MEMBER_PROPERTY, DraftDefinitionCase.MUTABLE_PROPERTY,
                DraftDefinitionCase.READ_WRITE_PROPERTY -> "val unrelated = OtherAnswer().$name + $name\n"
                DraftDefinitionCase.MUTABLE_TOP_LEVEL_PROPERTY -> "val unrelated = OtherAnswer().$name\n"
                else -> ""
            }
            val expression = if (readWriteProperty) "run { /* 😀 */ $receiver$name += 2 }" else "/* 😀 */ $receiver$name + 2"
            val use = document(usePath, 10, "$packageLine\nval draftUse = $expression\n$otherReads")
            fun verify(args: JsonObject, target: JsonObject, onDisk: Boolean = false, readWrite: Boolean = readWriteProperty) =
                ready(args, target, name, if (classProperty) "LocalAnswer" else "DraftDeclarationKt", "I", savedTarget = onDisk,
                    declarationMarker = "$name:", identityKind = "property", readWriteAccess = readWrite)
            val first = verify(request(name, use), document(declarationPath, 0, saved), onDisk = true)
            val shifted = document(declarationPath, 20, saved.replace(header, "\n\n$header"))
            val captured = request(name, use, shifted)
            refuse(JsonObject(captured + ("expectedOverlayHash" to first)), "kotlin.draftAuthorityStale")
            assertNotEquals(first, verify(captured, shifted))
            val removed = document(declarationPath, 21, saved.replace(header, "val other"))
            refuse(request(name, use, removed), "kotlin.draftDefinitionUnavailable")
            if (readWriteProperty) {
                val qualified = "$receiver$name"
                for ((index, operation) in listOf("++$qualified", "$qualified++", "--$qualified", "$qualified--").withIndex()) {
                    val draft = document(usePath, 11 + index, "$packageLine\nval draftUse = run { /* 😀 */ $operation }\n")
                    verify(request(name, draft, shifted), shifted)
                }
                for ((index, owner) in listOf("AssignAnswer", "OverloadedAnswer").withIndex()) {
                    val draft = document(usePath, 16 + index, "$packageLine\nval draftUse = run { $owner().$name += 2 }\n")
                    refuse(request(name, draft), "kotlin.draftDefinitionUnavailable")
                }
            } else if (mutableProperty) {
                val write = document(usePath, 11, "$packageLine\nval draftUse = run { /* 😀 */ ${receiver}$name = 9 }\n")
                verify(request(name, write), document(declarationPath, 0, saved), onDisk = true)
                verify(request(name, write, shifted), shifted)
                if (mutableConstructorProperty) refuse(request(name, write, removed), "kotlin.draftDefinitionUnavailable")
                val compound = document(usePath, 12, "$packageLine\nval draftUse = run { ${receiver}$name -= 1 }\n")
                refuse(request(name, compound), "kotlin.draftDefinitionUnavailable")
            } else {
                val mutable = document(declarationPath, 22, saved.replace(header, "var $name"))
                val mutableRequest = request(name, use, mutable)
                val result = call("intelligence.query", mutableRequest)
                assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                assertEquals(JsonPrimitive("var"), result["propertyMutability"])
            }
            if (mutableTopLevel) {
                for ((i, term) in listOf("$name += 2", "++$name", "$name++", "--$name", "$name--").withIndex()) {
                    val update = document(usePath, 25 + i, "$packageLine\nval draftUse = run { /* 😀 */ $term }\n")
                    verify(request(name, update, shifted), shifted, readWrite = true)
                }
                for ((i, decoy) in listOf("assignedOnly", "overloadedOnly").withIndex()) {
                    val unsupported = document(usePath, 35 + i, "$packageLine\nval draftUse = run { $decoy += 1 }\n")
                    refuse(request(decoy, unsupported), "kotlin.draftDefinitionUnavailable")
                }
            }
            if (constructorProperty) {
                val parameter = document(usePath, 11, "$packageLine\nval draftUse = ValueOnly($name = 7).copy\n")
                refuse(request(name, parameter), "kotlin.draftDefinitionUnavailable")
                if (mutableConstructorProperty) {
                    val namedArgument = document(usePath, 13, "$packageLine\nval draftUse = LocalAnswer($name = 7)\n")
                    refuse(request(name, namedArgument), "kotlin.draftDefinitionUnavailable")
                }
            } else {
                val custom = document(declarationPath, 23, saved.replace("$header: Int = 7", "$header: Int = 7\n    get() = field + 1"))
                refuse(request(name, use, custom), "kotlin.draftDefinitionUnavailable")
            }
            outsideSourceSet?.let { file ->
                val foreign = document(root.relativize(file).joinToString("/"), 1, Files.readString(file))
                refuse(request(name, use, foreign), "kotlin.testDraftScopeUnavailable")
            }
            return
        }
        if (definitionCase == DraftDefinitionCase.TYPE) {
            val name = "LocalAnswer"
            val marker = "class $name"
            val typeDescriptor = "L${pkg.replace('.', '/')}/LocalAnswer;"
            val saved = Files.readString(declarations)
            val savedTarget = document(declarationPath, 0, saved)
            val typeUse = document(usePath, 10, "$packageLine\nval draftUse: /* 😀 */ LocalAnswer? = null\n")
            val construction = document(usePath, 11, "$packageLine\nval draftUse = /* 😀 */ LocalAnswer(7)\n")
            val firstHash = ready(request(name, typeUse), savedTarget, name, name, typeDescriptor,
                savedTarget = true, declarationMarker = marker, identityKind = "type", memberName = "")
            ready(request(name, construction), savedTarget, name, name, "(I)V",
                savedTarget = true, declarationMarker = marker, memberName = "<init>")
            val moved = document(declarationPath, 20, saved.replace("/* 😀 */ class", "\n\n/* 😀 */ class"))
            val newType = request(name, typeUse, moved)
            refuse(JsonObject(newType + ("expectedOverlayHash" to firstHash)), "kotlin.draftAuthorityStale")
            ready(newType, moved, name, name, typeDescriptor, declarationMarker = marker, identityKind = "type", memberName = "")
            ready(request(name, construction, moved), moved, name, name, "(I)V",
                declarationMarker = marker, memberName = "<init>")
            val changed = document(declarationPath, 21, saved.replace("val value: Int", "val value: String"))
            refuse(request(name, construction, changed), "kotlin.draftDefinitionUnavailable")
            ready(request(name, typeUse, changed), changed, name, name, typeDescriptor,
                declarationMarker = marker, identityKind = "type", memberName = "")
            return
        }
        if (definitionCase == DraftDefinitionCase.MEMBER) {
            val name = "render"
            val intDescriptor = "(I)Ljava/lang/String;"
            val intMarker = "fun render(value: Int)"
            val stringMarker = "fun render(value: String)"
            val saved = Files.readString(declarations)
            val savedTarget = document(declarationPath, 0, saved)
            fun callDraft(argument: String, version: Int) =
                document(usePath, version, "$packageLine\nval draftUse = /* 😀 */ LocalAnswer().render($argument)\n")
            val intCall = callDraft("7", 10)
            val firstHash = ready(request(name, intCall), savedTarget, name, "LocalAnswer", intDescriptor,
                savedTarget = true, declarationMarker = intMarker)
            val stringCall = callDraft("\"x\"", 11)
            ready(request(name, stringCall), savedTarget, name, "LocalAnswer",
                savedTarget = true, declarationMarker = stringMarker)
            val moved = document(declarationPath, 20, saved.replace("    $intMarker", "\n\n    $intMarker"))
            val restoredInt = request(name, callDraft("7", 12), moved)
            refuse(JsonObject(restoredInt + ("expectedOverlayHash" to firstHash)), "kotlin.draftAuthorityStale")
            ready(restoredInt, moved, name, "LocalAnswer", intDescriptor, declarationMarker = intMarker)
            val remaining = saved.lineSequence().filterNot { intMarker in it }.joinToString("\n")
            val withoutInt = document(declarationPath, 21, remaining)
            refuse(request(name, callDraft("7", 12), withoutInt), "kotlin.draftDefinitionUnavailable")
            ready(request(name, stringCall, withoutInt), withoutInt, name, "LocalAnswer", declarationMarker = stringMarker)
            val reference = document(usePath, 13, "$packageLine\nval draftUse: (Int) -> String = LocalAnswer()::render\n")
            refuse(request(name, reference), "kotlin.draftDefinitionUnavailable")
            return
        }
        if (definitionCase == DraftDefinitionCase.COMPANION) {
            val name = "score"
            val intMarker = "fun /* 😀 */ score(value: Int)"
            val stringMarker = "fun score(value: String)"
            val saved = Files.readString(declarations)
            val savedTarget = document(declarationPath, 0, saved)
            fun callDraft(expression: String, version: Int) =
                document(usePath, version, "$packageLine\nval draftUse = /* 😀 */ $expression\n")
            val intCall = callDraft("Answer.score(41)", 10)
            val firstHash = ready(request(name, intCall), savedTarget, name, "Answer\$Companion", "(I)I",
                savedTarget = true, declarationMarker = intMarker, functionDeclarationKind = "companion")
            val moved = document(declarationPath, 20, saved.replace("        $intMarker", "\n\n        $intMarker"))
            val movedInt = request(name, intCall, moved)
            refuse(JsonObject(movedInt + ("expectedOverlayHash" to firstHash)), "kotlin.draftAuthorityStale")
            ready(movedInt, moved, name, "Answer\$Companion", "(I)I", declarationMarker = intMarker,
                functionDeclarationKind = "companion")
            val stringCall = callDraft("Answer.score(\"x\")", 11)
            ready(request(name, stringCall, moved), moved, name, "Answer\$Companion", "(Ljava/lang/String;)I",
                declarationMarker = stringMarker, functionDeclarationKind = "companion")
            ready(request(name, callDraft("Answer().score(7)", 12), moved), moved, name, "Answer", "(I)I",
                declarationMarker = "fun score(instance: Int)")
            ready(request(name, callDraft("OtherAnswer.score(11)", 13), moved), moved, name, "OtherAnswer\$Companion",
                "(I)I", declarationMarker = "fun score(other: Int)", functionDeclarationKind = "companion")
            val renamed = document(declarationPath, 21, saved.replace(intMarker, intMarker.replace(name, "otherScore")))
            refuse(request(name, intCall, renamed), "kotlin.draftDefinitionUnavailable")
            refuse(request("staticOnly", callDraft("Answer.staticOnly(1)", 14)), "kotlin.draftDefinitionUnavailable")
            val reference = document(usePath, 15, "$packageLine\nval draftUse: (Int) -> Int = Answer.Companion::score\n")
            refuse(request(name, reference), "kotlin.draftDefinitionUnavailable")
            return
        }
        val local = "draftOnlyLocal"
        val peer = "draftOnlyPeer"
        fun declaration(name: String) = "/* 😀 */ fun $name(text: String): String = $declarationBody"
        fun use(name: String) = "val draftUse: String = /* 😀 */ $name(\"x\")"
        val single = document(usePath, 10, "$packageLine\n${declaration(local)}\n${use(local)}\n")
        ready(request(local, single), single, local, "DraftUseKt")
        val selected = document(usePath, 11, "$packageLine\n${use(peer)}\n")
        val initial = document(declarationPath, 20, "$packageLine\n${declaration(peer)}\n")
        val moved = document(declarationPath, 21, "$packageLine\n\n\n${declaration(peer)}\n")
        val first = ready(request(peer, selected, initial), initial, peer, "DraftDeclarationKt")
        val changed = request(peer, selected, moved)
        refuse(JsonObject(changed + ("expectedOverlayHash" to first)), "kotlin.draftAuthorityStale")
        refuse(JsonObject(changed + ("expectedDocumentVersion" to JsonPrimitive(10))), "kotlin.draftAuthorityStale")
        assertNotEquals(first, ready(changed, moved, peer, "DraftDeclarationKt"))
        refuse(request(peer, selected, document(declarationPath, 22, "$packageLine\n${declaration("other")}\n")),
            "kotlin.draftDefinitionUnavailable")
        if (definitionCase == DraftDefinitionCase.SAVED) {
            val name = "savedOnlyOffer"
            val saved = Files.readString(declarations)
            val uncaptured = document(usePath, 12, "$packageLine\nval draftUse = /* 😀 */ $name(1)\n")
            val savedHash = ready(request(name, uncaptured), document(declarationPath, 0, saved), name,
                "DraftDeclarationKt", "(I)I", savedTarget = true)
            val shifted = document(declarationPath, 23, saved.replace("fun $name", "\n\n/* 😀 */ fun $name"))
            val captured = request(name, uncaptured, shifted)
            refuse(JsonObject(captured + ("expectedOverlayHash" to savedHash)), "kotlin.draftAuthorityStale")
            assertNotEquals(savedHash, ready(captured, shifted, name, "DraftDeclarationKt", "(I)I"))
            val removed = document(declarationPath, 24, saved.replace("fun $name", "fun other"))
            refuse(request(name, uncaptured, removed), "kotlin.draftDefinitionUnavailable")
        }
        outsideSourceSet?.let { file ->
            val foreign = document(root.relativize(file).joinToString("/"), 1, Files.readString(file))
            refuse(request(local, single, foreign), "kotlin.testDraftScopeUnavailable")
        }
    }

    private fun verifyKotlinDraftDocuments(
        files: Pair<Path, Path>, mode: String, daemon: DaemonSession, authority: JsonObject,
    ) {
        val (first, second) = files
        val declarationPath = root.relativize(first).joinToString("/")
        val usePath = root.relativize(second).joinToString("/")
        val test = mode.startsWith("multi-test")
        val crossScope = mode.endsWith("-scope")
        val packageLine = Files.readAllLines(second).first()
        val name = "draftOnlyOffer"
        val declarationBody = if (test) "fixture.testonly.TestOnly.token() + text" else "text + \"draft\""
        val declaration = "$packageLine\nfun $name(text: String): String = $declarationBody\n"
        val completionLine = "val draftUse: String = /* 😀 */ draftOnlyOf(\"a\")"
        val correctLine = completionLine.replace("draftOnlyOf(", "$name(")
        val errorLine = correctLine.replace("draftUse: String", "draftUse: Int")
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
        assertEquals(JsonPrimitive(true), features["kotlinDraftSameSourceSetOverlayDocuments"])
        fun request(kind: String, line: String, version: Int, column: Int? = null, includeFirst: Boolean = true) =
            JsonObject(authority + buildJsonObject {
                val use = "$packageLine\n$line\n"
                put("requestId", "kotlin-multi-$kind-$version")
                put("kind", kind); put("languageId", "kotlin"); put("path", usePath)
                put("expectedDocumentVersion", version)
                put("expectedDocumentSha256", sha(use.toByteArray(Charsets.UTF_8)))
                if (column != null) put("position", position(column, 1))
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray {
                        if (includeFirst) add(buildJsonObject {
                            put("path", declarationPath); put("version", 17); put("content", declaration)
                        })
                        add(buildJsonObject { put("path", usePath); put("version", version); put("content", use) })
                    })
                })
            })

        val offset = completionLine.indexOf("draftOnlyOf")
        val completion = request("completion", completionLine, 20, offset + "draftOnlyOf".length)
        val hover = request("hover", correctLine, 21, correctLine.indexOf(name))
        val diagnostics = request("diagnostics", errorLine, 22)
        if (crossScope) {
            val reason = if (test) "kotlin.testDraftScopeUnavailable" else "kotlin.draftSourceSetScopeUnavailable"
            listOf(completion, hover, diagnostics).forEach { payload ->
                val response = call("intelligence.query", payload)
                assertEquals(JsonPrimitive("refused"), response["status"], response.toString())
                assertEquals(JsonPrimitive(reason), response.getValue("error").jsonObject["code"])
                assertFalse("items" in response || "contents" in response)
            }
        } else {
            val seen = mutableSetOf<String>()
            fun verify(payload: JsonObject, line: String, version: Int): JsonObject {
                val response = call("intelligence.query", payload)
                assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
                val proof = response.getValue("sourceAuthority").jsonObject
                assertEquals(authority["expectedSnapshotHash"], proof["baseSnapshotHash"])
                assertTrue(seen.add(proof.getValue("overlayHash").jsonPrimitive.content))
                val docs = proof.getValue("documents").jsonArray.map { it.jsonObject }.associateBy {
                    it.getValue("path").jsonPrimitive.content
                }
                assertEquals(setOf(declarationPath, usePath), docs.keys)
                assertEquals(JsonPrimitive(17), docs.getValue(declarationPath)["version"])
                assertEquals(JsonPrimitive(sha(declaration.toByteArray(Charsets.UTF_8))), docs.getValue(declarationPath)["contentSha256"])
                assertEquals(JsonPrimitive(version), docs.getValue(usePath)["version"])
                assertEquals(JsonPrimitive(sha("$packageLine\n$line\n".toByteArray(Charsets.UTF_8))), docs.getValue(usePath)["contentSha256"])
                if (test) {
                    assertEquals(JsonPrimitive("test"), response["sourceSetKind"])
                    assertEquals(JsonPrimitive("saved-main-source-classes"), response["javaEvidence"])
                }
                return response
            }
            val candidate = verify(completion, completionLine, 20).getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(name), candidate["label"])
            assertEquals(buildJsonObject {
                put("start", position(offset, 1)); put("end", position(offset + "draftOnlyOf".length, 1))
            }, candidate["replacementRange"])
            val hovered = verify(hover, correctLine, 21).getValue("contents").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("fun $name(text: String): String"), hovered["value"])
            val diagnosticsInUse = verify(diagnostics, errorLine, 22).getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(listOf("KOTLIN_INITIALIZER_TYPE_MISMATCH", "KOTLIN_TYPE_MISMATCH"),
                diagnosticsInUse.map { it.getValue("code").jsonPrimitive.content })
            diagnosticsInUse.forEach { diagnostic ->
                assertEquals(JsonPrimitive(usePath), diagnostic.getValue("location").jsonObject["path"])
                assertEquals(JsonPrimitive("exact-range"), diagnostic["locationPrecision"])
            }
            val fixed = verify(request("diagnostics", correctLine, 23), correctLine, 23)
            assertTrue(fixed.getValue("items").jsonArray.isEmpty())
            val withoutDeclaration = call("intelligence.query", request("diagnostics", correctLine, 24, includeFirst = false))
            val unresolved = withoutDeclaration.getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("KOTLIN_UNRESOLVED_REFERENCE"), unresolved["code"])
        }
        assertEquals(before, images())
        Files.walk(root).use { entries -> assertFalse(entries.anyMatch { it.toString().endsWith(".class") }) }
    }

    @When("the daemon diagnoses an immutable Kotlin draft with {string} evidence")
    fun diagnoseKotlinDraft(mode: String) {
        if (mode.startsWith("test-diagnostics")) return savedKotlinTestReads(mode)
        prepareSavedKotlinCycle()
        val source = root.resolve(path)
        val file = source.resolveSibling("DraftDiagnostics.kt")
        val owner = if (maven) "Runner" else "Helper"
        val packageLine = Files.readAllLines(source).first()
        Files.writeString(file, "$packageLine\nval draftLabel: String = /* 😀 */ $owner.fromJava()\n")
        before = images()
        withSavedRefactoringDaemon { daemon, start -> verifyKotlinDraftDiagnostics(file, mode, daemon, start()) }
    }

    private fun verifyKotlinDraftDiagnostics(file: Path, mode: String, daemon: DaemonSession, authority: JsonObject) {
        val saved = Files.readString(file)
        val test = mode.startsWith("test-diagnostics")
        val valid = if (test) "TestOnly.token()" else if (maven) "Runner.fromJava()" else "Helper.fromJava()"
        val name = "missingDraftValue"
        val relative = root.relativize(file).joinToString("/")
        val broken = saved.replace(valid, "$name()")
        assertNotEquals(saved, broken)
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
        assertEquals(JsonPrimitive(true), features["kotlinImmutableEditorOverlayDiagnostics"])
        assertEquals(JsonPrimitive(true), features["kotlinTestDraftDiagnostics"])
        fun request(text: String, version: Int, limit: Int? = null) = JsonObject(authority + buildJsonObject {
            put("requestId", "draft-diagnostics-$version")
            put("kind", "diagnostics")
            put("languageId", "kotlin")
            put("path", relative)
            put("expectedDocumentVersion", version)
            put("expectedDocumentSha256", sha(text.toByteArray(Charsets.UTF_8)))
            if (limit != null) put("limit", limit)
            put("sourceAuthority", buildJsonObject {
                put("kind", "immutable-editor-overlay")
                put("documents", buildJsonArray { add(buildJsonObject {
                    put("path", relative); put("version", version); put("content", text)
                }) })
            })
        })
        fun attest(reply: JsonObject, text: String, version: Int, total: Int, returned: Int) {
            assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
            assertEquals(JsonPrimitive("compiler-diagnostics"), reply["coverage"])
            assertEquals(JsonPrimitive("kotlin-k2-draft-assist-v1"), reply["providerId"])
            assertEquals(JsonPrimitive(relative), reply["path"])
            assertEquals(authority["expectedSnapshotHash"], reply["snapshotHash"])
            assertEquals(authority["expectedIndexGeneration"], reply["indexGeneration"])
            assertEquals(JsonPrimitive(total), reply["total"])
            assertEquals(JsonPrimitive(returned), reply["returned"])
            assertEquals(JsonPrimitive(returned < total), reply["truncated"])
            assertEquals(JsonPrimitive(returned == total), reply["complete"])
            val overlay = reply.getValue("sourceAuthority").jsonObject
            assertEquals(JsonPrimitive("immutable-editor-overlay"), overlay["kind"])
            assertEquals(authority["expectedSnapshotHash"], overlay["baseSnapshotHash"])
            val document = overlay.getValue("documents").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(relative), document["path"])
            assertEquals(JsonPrimitive(version), document["version"])
            assertEquals(JsonPrimitive(sha(text.toByteArray(Charsets.UTF_8))), document["contentSha256"])
            if (test) {
                assertEquals(JsonPrimitive("test"), reply["sourceSetKind"])
                assertEquals(JsonPrimitive("saved-main-source-classes"), reply["javaEvidence"])
            }
        }

        if (mode == "stale") {
            val base = request(broken, 7)
            val mismatches = listOf("expectedDocumentVersion" to JsonPrimitive(6), "expectedDocumentSha256" to JsonPrimitive("0".repeat(64)))
            mismatches.forEach { mismatch ->
                val result = call("intelligence.query", JsonObject(base + mismatch))
                assertEquals(JsonPrimitive("refused"), result["status"], result.toString())
                assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), result.getValue("error").jsonObject["code"])
            }
        } else {
            val truncated = mode == "truncated"
            val text = if (truncated) broken + "val second: String = anotherMissingDraftValue()\n" else broken
            val first = call("intelligence.query", request(text, 7, if (truncated) 1 else null))
            attest(first, text, 7, if (truncated) 2 else 1, 1)
            val diagnostic = first.getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("error"), diagnostic["severity"])
            assertEquals(JsonPrimitive("KOTLIN_UNRESOLVED_REFERENCE"), diagnostic["code"])
            assertEquals(JsonPrimitive("exact-range"), diagnostic["locationPrecision"])
            assertTrue(diagnostic.getValue("message").jsonPrimitive.content.contains(name))
            val location = diagnostic.getValue("location").jsonObject
            assertEquals(JsonPrimitive(relative), location["path"])
            val row = text.lines().indexOfFirst { name in it }
            val column = text.lines()[row].indexOf(name)
            val range = location.getValue("range").jsonObject
            assertEquals(position(column, row), range["start"])
            assertEquals(position(column + name.length, row), range["end"])

            val fixedText = saved.replace("draftLabel", "fixedDraftLabel")
            val fixed = call("intelligence.query", request(fixedText, 8))
            attest(fixed, fixedText, 8, 0, 0)
            assertTrue(fixed.getValue("items").jsonArray.isEmpty())
            assertNotEquals(first.getValue("sourceAuthority").jsonObject["overlayHash"],
                fixed.getValue("sourceAuthority").jsonObject["overlayHash"])
            attest(first, text, 7, if (truncated) 2 else 1, 1)
        }
        assertEquals(saved, Files.readString(file))
        assertEquals(before, images())
        Files.walk(root).use { entries -> assertFalse(entries.anyMatch { it.toString().endsWith(".class") }) }
    }

    @When("the daemon widens a saved Kotlin integer parameter with {string} evidence")
    fun widenSavedKotlinParameter(mode: String) {
        if (mode.startsWith("test-widen-")) return savedKotlinTestReads(mode)
        val source = root.resolve(path)
        val file = source.resolveSibling("Widening.kt")
        val packageLine = Files.readAllLines(source).first()
        Files.writeString(file, wideningFixture(packageLine, mode))
        val java = if (mode in setOf("constructor-java-calls", "constructor-java-boxed-calls", "constructor-java-references")) {
            val resultType = if (mode == "constructor-java-calls") "int" else "Integer"
            val reference = if (mode == "constructor-java-references") {
                "static final java.util.function.BiFunction<Integer, Long, WideningCounter> FACTORY = WideningCounter::new;"
            } else ""
            val packagePath = packageLine.removePrefix("package ").replace('.', '/')
            source.parent.parent.parent.resolve("java/$packagePath/WideningCaller.java").also {
                Files.createDirectories(it.parent)
                Files.writeString(it, """
                    $packageLine;
                    final class WideningCaller {
                        $reference
                        static $resultType next() { return 7; }
                        static int check() {
                            WideningCounter value = new WideningCounter(next(), 2L);
                            return value.getResult();
                        }
                    }
                """.trimIndent() + "\n")
            }
        } else null
        before = images()
        withSavedRefactoringDaemon { daemon, start -> verifyWidenParameter(file, mode, daemon, start(), start, java) }
    }

    private fun wideningMode(scope: String): String =
        scope.removePrefix("test-widen-").removeSuffix("-cold").removeSuffix("-warm")

    private fun wideningFixture(packageLine: String, scope: String, testOwner: String? = null): String {
        val mode = wideningMode(scope)
        val expanded = mode.startsWith("expanded-")
        val recursive = mode.startsWith("recursive-")
        val callsInDefaults = mode.startsWith("default-call-")
        val block = recursive || callsInDefaults || mode.startsWith("block-")
        val mixed = block || mode.startsWith("mixed-")
        val returnType = if (mode.endsWith("long-body")) "Long" else "Int"
        val body = when (mode) {
            "long-body" -> "value.toLong() * 2L"
            "expanded-int-body" -> "value * 2 + offset + value"
            "expanded-long-body" -> "value.toLong() * 2L + offset + value.toLong()"
            "mixed-int-body" -> "label.length + value + offset.toInt()"
            "mixed-long-body" -> "label.length + value.toLong() + offset"
            "block-int-body", "recursive-int-body", "default-call-int-body" -> "val initial = value + 1\n    return label.length + initial + offset.toInt()"
            "block-long-body", "recursive-long-body", "default-call-long-body" -> "val initial = value.toLong()\n    if (value < 0) return -initial\n    return label.length + initial + offset"
            "body" -> "value + 2"
            else -> "value * 2"
        }
        val positional = when {
            mixed -> "label = effect(2).toString(), value = effect(7)"
            expanded -> "offset = effect(2), value = effect(7)"
            mode == "effects" -> "effect(7)"
            else -> "-2147483648"
        }
        return buildString {
            appendLine(packageLine)
            if (testOwner != null) {
                appendLine()
                appendLine("import fixture.testonly.TestOnly as TestDependency")
            }
            appendLine()
            if (mode.startsWith("constructor-")) {
                val property = mode.startsWith("constructor-property-")
                val reference = if (property) "this.value" else "value"
                val compound = "-compound-" in mode
                val increment = "-increment-" in mode
                val modifier = if (!property) "" else if (returnType == "Long" || compound || increment) "var " else "val "
                val expression = if (returnType == "Long") "$reference.toLong() * 2L + offset" else "$reference * 2 + offset.toInt()"
                if (mode.startsWith("constructor-secondary-")) {
                    appendLine("private class WideningCounter(val result: $returnType) {")
                    appendLine("    constructor(value: Int = -2, offset: Long = (value + 2).toLong()) : this(result = $expression)")
                    appendLine("    constructor(flag: Boolean) : this(value = if (flag) 4 else 5)")
                    appendLine("}")
                } else {
                    appendLine("private class WideningCounter(${modifier}value: Int = -2, offset: Long = (value + 2).toLong()) { val result = $expression }")
                }
                if (compound) {
                    appendLine("private fun receiver(counter: WideningCounter) = counter")
                    appendLine("fun assignment(): Int { val counter = WideningCounter(); /* 😀 */ receiver(counter).value += counter.value + 1; return counter.value }")
                } else if (increment) {
                    appendLine("private fun receiver(counter: WideningCounter) = counter")
                    appendLine("fun assignment(): Int { val counter = WideningCounter(); val old = /* 😀 */ receiver(counter).value++; return --receiver(counter).value + old }")
                } else if (property && returnType == "Long") {
                    appendLine("fun assignment(): Int { val counter = WideningCounter(); counter.value = counter.value + 1; return counter.value }")
                }
                val positionalConstructor = if (mode.startsWith("constructor-reference-")) "(::WideningCounter)" else "WideningCounter"
                appendLine("fun positional(): $returnType = /* 😀 */ $positionalConstructor(-2147483648, 0L).result")
                appendLine("fun named(): $returnType = WideningCounter(value  =  2147483647).result")
                if (testOwner != null) {
                    appendLine("fun dependency(): Boolean = $testOwner.fromJava().isNotEmpty() && TestDependency.token() == \"test\"")
                }
                return@buildString
            }
            val parameters = when {
                callsInDefaults -> {
                    val resultConversion = if (returnType == "Long") ".toInt()" else ""
                    """label: String = "", value: Int = widenForType(label, /* 😀 */ effect(2), 0L)$resultConversion, offset: Long = widenForType(label, value = value, offset = 0L).toLong()"""
                }
                mixed -> "label: String = \"\", value: Int = -2, offset: Long = (value + 2).toLong()"
                expanded -> "offset: Int = 0, value: Int = -2"
                else -> "value: Int"
            }
            val recursion = if (recursive) "if (offset < 0L) return widenForType(label, value, offset + 1L)\n    " else ""
            val definition = if (block) "{\n    $recursion$body\n}" else "= $body"
            val explicitResult = if (mode == "body") "" else ": $returnType"
            appendLine("private fun widenForType($parameters)$explicitResult $definition")
            appendLine("fun positional(): $returnType = /* 😀 */ widenForType($positional)")
            appendLine("fun named(): $returnType = widenForType(value  =  2147483647)")
            if (testOwner != null) {
                appendLine("fun dependency(): Boolean = $testOwner.fromJava().isNotEmpty() && TestDependency.token() == \"test\"")
            }
            if (mode == "reference") appendLine("val reference = ::widenForType")
            if (expanded || mixed) appendLine("fun omitted(): $returnType = widenForType()")
            if (mode == "effects" || expanded || mixed) {
                appendLine("private var trace = 0")
                appendLine("private fun effect(input: Int): Int { trace += input; return input }")
            }
        }
    }

    private fun verifyWidenParameter(
        file: Path, scope: String, daemon: DaemonSession, authority: JsonObject, start: () -> JsonObject,
        javaCaller: Path? = null,
    ) {
        val test = scope.startsWith("test-widen-")
        val mode = wideningMode(scope)
        val original = Files.readString(file)
        val originalJava = javaCaller?.let(Files::readString)
        val constructor = mode.startsWith("constructor-")
        val secondary = mode.startsWith("constructor-secondary-")
        val targetName = if (secondary && maven) "constructor" else if (constructor) "WideningCounter" else "widenForType"
        val expanded = mode.startsWith("expanded-")
        val recursive = mode.startsWith("recursive-")
        val callsInDefaults = mode.startsWith("default-call-")
        val block = recursive || callsInDefaults || mode.startsWith("block-")
        val mixed = block || mode.startsWith("mixed-")
        val returnType = if (mode.endsWith("long-body")) "Long" else "Int"
        val relative = root.relativize(file).joinToString("/")
        val journal = root.resolve(".refactorkit/transactions")
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .associate { it.getValue("name").jsonPrimitive.content to it["features"]?.jsonObject }
        val capability = if (test) "kotlinSavedTestChangeIntToLongParameterType" else "kotlinSavedChangeIntToLongParameterType"
        fun checkTestEvidence(result: JsonObject) {
            if (test) {
                val evidence = if (scope.endsWith("-warm")) "attested-main-output" else "saved-main-source-classes"
                assertEquals(JsonPrimitive("test"), result["sourceSetKind"])
                assertEquals(JsonPrimitive(evidence), result["javaEvidence"])
            }
        }
        assertEquals(JsonPrimitive(true), features["kotlin.changeSignatureParameters"]
            ?.get(if (test) "changeTestIntToLongParameterTargets" else "changeIntToLongParameterTargets"))
        assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get(capability))
        assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get("kotlinSavedChangeIntToLongParameterTypeLeaseRebind"))
        assertEquals(JsonPrimitive(true), features["refactor.apply"]?.get("${capability}VerifiedApply"))
        val declarationRow = if (test) 4 else 2
        val row = when {
            secondary && maven -> original.lines().indexOfFirst { it.trimStart().startsWith("constructor(value:") }
            maven -> declarationRow
            else -> original.lines().indexOfFirst { it.startsWith("fun positional()") }
        }
        val selection = buildJsonObject {
            put("languageId", "kotlin")
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            put("kotlinChangeSignaturePosition", buildJsonObject {
                put("path", relative)
                put("position", position(original.lines()[row].indexOf(targetName), row))
            })
        }
        val metadataRequest = authority + selection
        val metadata = call("kotlin.changeSignatureParameters", JsonObject(
            if (constructor) metadataRequest + ("operation" to JsonPrimitive("changeSignature.changeParameterType"))
            else metadataRequest,
        ))
        assertEquals(JsonPrimitive("ready"), metadata["status"], metadata.toString())
        assertEquals(authority["expectedSnapshotHash"], metadata["snapshotHash"])
        checkTestEvidence(metadata)
        val parameters = metadata.getValue("parameters").jsonArray.map { it.jsonObject }
        val names = when {
            constructor -> listOf("value", "offset")
            mixed -> listOf("label", "value", "offset")
            expanded -> listOf("offset", "value")
            else -> listOf("value")
        }
        assertEquals(names, parameters.map { it.getValue("name").jsonPrimitive.content })
        for ((index, parameter) in parameters.withIndex()) {
            val type = when {
                constructor -> listOf("Int", "Long")[index]
                mixed -> listOf("String", "Int", "Long")[index]
                else -> "Int"
            }
            assertEquals(JsonPrimitive("kotlin.$type"), parameter["type"])
            assertEquals(JsonPrimitive(index), parameter["ordinal"])
            val default = when {
                constructor && index == 0 -> -2
                mixed && type == "Int" && !callsInDefaults -> -2
                expanded -> listOf(0, -2)[index]
                else -> null
            }
            assertEquals(default?.let(::JsonPrimitive), parameter["defaultValue"])
        }
        val request = JsonObject(authority + selection + buildJsonObject {
            put("operation", "changeSignature.changeParameterType")
            put("arguments", buildJsonObject {
                put("name", "value")
                put("type", "Long")
                if (javaCaller != null) put("includeJavaCallers", true)
            })
        })
        fun refused(method: String, params: JsonObject, code: String) {
            val failure = runCatching { call(method, params) }.exceptionOrNull() as? JsonRpcException
            assertEquals(JsonPrimitive(code), failure?.data?.jsonObject?.get("refusalCode"), failure.toString())
            assertFalse(Files.exists(journal))
        }
        val reason = when (mode) {
            "body" -> "kotlin.changeIntToLongParameterBodyUnsupported"
            "reference" -> "kotlin.reorderParametersReferencesIncomplete"
            else -> null
        }
        if (reason != null) {
            refused("refactor.preview", request, reason)
            assertEquals(before, images())
            return
        }
        if (mixed) {
            val wrongType = JsonObject(request + ("arguments" to buildJsonObject { put("name", "label"); put("type", "Long") }))
            refused("refactor.preview", wrongType, "kotlin.changeIntToLongParameterTargetUnsupported")
            assertEquals(before, images())
        }
        val plan = call("refactor.preview", request)
        assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
        assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
        checkTestEvidence(plan)
        val diff = plan.getValue("structuredDiff").jsonArray.map { it.jsonObject }
        assertTrue(diff.all { it["type"] == JsonPrimitive("modifyFile") })
        assertEquals(setOf(relative) + listOfNotNull(javaCaller?.let { root.relativize(it).joinToString("/") }),
            diff.map { it.getValue("path").jsonPrimitive.content }.toSet())
        val warnings = plan.getValue("warnings").jsonArray
        if (returnType == "Int" || mixed || constructor) {
            assertTrue(warnings.single().jsonPrimitive.content.contains("-2147483648..2147483647"))
            assertTrue(warnings.single().jsonPrimitive.content.contains("ArithmeticException"))
        } else {
            assertTrue(warnings.isEmpty())
        }
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val id = "planId" to plan.getValue("planId")
        if (mode == "drift") {
            val changed = original.replace("value * 2", "value * 3")
            Files.writeString(file, changed)
            try {
                refused("refactor.apply", JsonObject(authority + id), "java.context.snapshotStale")
                assertEquals(changed, Files.readString(file))
            } finally {
                Files.writeString(file, original)
            }
            return
        }
        assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
        refused("refactor.apply", JsonObject(authority + id), "kotlin.changeIntToLongParameterAuthorityStale")
        val renewed = start()
        assertEquals(authority["javaContext"], renewed["javaContext"])
        val applied = call("refactor.apply", JsonObject(renewed + id))
        assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
        assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
        val expected = if (constructor) {
            val reference = if (mode.startsWith("constructor-property-")) "this.value" else "value"
            val oldRead = if (returnType == "Long") "$reference.toLong() * 2L" else "$reference * 2"
            val widenedRead = if (returnType == "Long") "java.lang.Math.toIntExact($reference).toLong() * 2L"
                else "java.lang.Math.toIntExact($reference) * 2"
            original.replace("value: Int = -2", "value: Long = -2L")
                .replace("(value + 2).toLong()", "(java.lang.Math.toIntExact(value) + 2).toLong()")
                .replace(oldRead, widenedRead)
                .replace("this(value = if (flag) 4 else 5)", "this(value = (if (flag) 4 else 5).toLong())")
                .replace("receiver(counter).value++",
                    "when (val refactorReceiver1 = receiver(counter)) { else -> when (val refactorValue1 = java.lang.Math.toIntExact(refactorReceiver1.value)) { else -> { refactorReceiver1.value = refactorValue1.inc().toLong(); refactorValue1 } } }")
                .replace("--receiver(counter).value",
                    "when (val refactorReceiver2 = receiver(counter)) { else -> when (val refactorValue2 = java.lang.Math.toIntExact(refactorReceiver2.value).dec()) { else -> { refactorReceiver2.value = refactorValue2.toLong(); refactorValue2 } } }")
                .replace("receiver(counter).value += counter.value + 1; return counter.value",
                    "when (val refactorReceiver1 = receiver(counter)) { else -> { refactorReceiver1.value = (java.lang.Math.toIntExact(refactorReceiver1.value) + (java.lang.Math.toIntExact(counter.value) + 1)).toLong() } }; return java.lang.Math.toIntExact(counter.value)")
                .replace("counter.value = counter.value + 1; return counter.value",
                    "counter.value = (java.lang.Math.toIntExact(counter.value) + 1).toLong(); return java.lang.Math.toIntExact(counter.value)")
                .replace("WideningCounter(-2147483648,", "WideningCounter((-2147483648).toLong(),")
                .replace("(::WideningCounter)(-2147483648,", "(::WideningCounter)((-2147483648).toLong(),")
                .replace("value  =  2147483647", "value  =  (2147483647).toLong()")
        } else if (mixed) {
            val defaults = if (callsInDefaults) {
                val resultConversion = if (returnType == "Long") ".toInt()" else ""
                original.replace(
                    "value: Int = widenForType(label, /* 😀 */ effect(2), 0L)$resultConversion",
                    "value: Long = (widenForType(label, /* 😀 */ (effect(2)).toLong(), 0L)$resultConversion).toLong()",
                ).replace(
                    "widenForType(label, value = value, offset = 0L)",
                    "widenForType(label, value = (java.lang.Math.toIntExact(value)).toLong(), offset = 0L)",
                )
            } else original.replace("value: Int = -2", "value: Long = -2L")
            val updated = defaults
                .replace("(value + 2).toLong()", "(java.lang.Math.toIntExact(value) + 2).toLong()")
                .replace("value = effect(7)", "value = (effect(7)).toLong()")
                .replace("value  =  2147483647", "value  =  (2147483647).toLong()")
            when (mode) {
                "block-int-body", "recursive-int-body", "default-call-int-body" -> updated.replace("val initial = value + 1",
                    "val initial = java.lang.Math.toIntExact(value) + 1")
                "block-long-body", "recursive-long-body", "default-call-long-body" -> updated.replace("val initial = value.toLong()", "val initial = value")
                    .replace("if (value < 0)", "if (java.lang.Math.toIntExact(value) < 0)")
                "mixed-int-body" -> updated.replace("label.length + value + offset.toInt()",
                    "label.length + java.lang.Math.toIntExact(value) + offset.toInt()")
                else -> updated.replace("label.length + value.toLong() + offset", "label.length + value + offset")
            }
        } else if (expanded) {
            val updated = original.replace("value: Int = -2", "value: Long = -2L")
                .replace("value = effect(7)", "value = (effect(7)).toLong()")
                .replace("value  =  2147483647", "value  =  (2147483647).toLong()")
            if (returnType == "Int") updated.replace("value * 2 + offset + value",
                "java.lang.Math.toIntExact(value) * 2 + offset + java.lang.Math.toIntExact(value)")
            else updated.replace("value.toLong() * 2L + offset + value.toLong()", "value * 2L + offset + value")
        } else {
            val expectedBody = if (returnType == "Int") "java.lang.Math.toIntExact(value) * 2" else "value * 2L"
            val originalBody = if (returnType == "Int") "value * 2" else "value.toLong() * 2L"
            original.replace("value: Int): $returnType = $originalBody", "value: Long): $returnType = $expectedBody")
                .replace("widenForType(-2147483648)", "widenForType((-2147483648).toLong())")
                .replace("widenForType(effect(7))", "widenForType((effect(7)).toLong())")
                .replace("value  =  2147483647", "value  =  (2147483647).toLong()")
        }
        val expectedWithRecursion = if (recursive) expected.replace(
            "widenForType(label, value, offset + 1L)",
            "widenForType(label, (java.lang.Math.toIntExact(value)).toLong(), offset + 1L)",
        ) else expected
        assertEquals(expectedWithRecursion, Files.readString(file))
        if (javaCaller != null) assertEquals(
            checkNotNull(originalJava).replace("new WideningCounter(next(),", "new WideningCounter((long) (next()),"),
            Files.readString(javaCaller),
        )
        val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
        assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
        assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
        assertEquals(before, images())
        savedRefactoringRolledBack = true
    }

    @When("the daemon removes a saved Kotlin integer parameter with {string} evidence")
    fun removeSavedKotlinParameter(mode: String) {
        if (mode.startsWith("test-remove-")) return savedKotlinTestReads(mode)
        val source = root.resolve(path)
        val file = source.resolveSibling("Removal.kt")
        Files.writeString(file, removalFixture(Files.readAllLines(source).first(), mode))
        before = images()
        withSavedRefactoringDaemon { daemon, start -> verifyRemoveParameter(file, mode, daemon, start(), start) }
    }

    private fun removalFixture(packageLine: String, scope: String, testOwner: String? = null): String {
        val mode = scope.removePrefix("test-remove-")
        val expanded = "expanded" in scope
        val mixed = "mixed" in scope
        val header = when {
            mixed -> "value: Int = 4, ignored: String = \"spare\", offset: Long = 0L"
            expanded -> "value: Int = 4, ignored: Int = 7, offset: Int = 0"
            maven -> "ignored: Int, value: Int"
            else -> "value: Int, ignored: Int"
        }
        val discarded = if (mode == "effects") "effect(7)" else "7"
        val positional = if (mixed) "4, \"spare\", 0L" else if (expanded) "4, $discarded, 0" else if (maven) "$discarded, 4" else "4, $discarded"
        val named = if (mixed) "offset = 0L, ignored = \"spare\", value  =  4" else if (expanded) "offset = 0, ignored = 7, value  =  4" else if (maven) "value  =  4, ignored = 7" else "ignored = 7, value  =  4"
        val body = if (mode == "body-use") "value * 2 + ignored" else "value * 2"
        return buildString {
            appendLine(packageLine)
            if (testOwner != null) {
                appendLine()
                appendLine("import fixture.testonly.TestOnly as TestDependency")
            }
            appendLine()
            appendLine("private fun scaleForRemoval($header): Int = $body")
            appendLine("fun positional(): Int = /* 😀 */ scaleForRemoval($positional)")
            appendLine("fun named(): Int = scaleForRemoval($named)")
            if (expanded) {
                appendLine("fun omitted(): Int = scaleForRemoval()")
                if (mixed) {
                    appendLine("fun onlyDiscarded(): Int = scaleForRemoval(ignored = \"spare\",)")
                    appendLine("fun nested(): Int { val local = \"spare\"; return scaleForRemoval(scaleForRemoval(2, local, 0L), local, 0L) }")
                } else {
                    appendLine("fun onlyDiscarded(): Int = scaleForRemoval(ignored = 7,)")
                    appendLine("fun nested(): Int = scaleForRemoval(scaleForRemoval(2, 7, 0), 7, 0)")
                }
            }
            if (testOwner != null) {
                appendLine("fun dependency(): Boolean = $testOwner.fromJava().isNotEmpty() && TestDependency.token() == \"test\"")
            }
            if (mode == "reference") appendLine("val reference = ::scaleForRemoval")
            if (mode == "effects") {
                appendLine("private var trace = 0")
                appendLine("private fun effect(input: Int): Int { trace += input; return input }")
            }
        }
    }

    private fun verifyRemoveParameter(
        file: Path, scope: String, daemon: DaemonSession, authority: JsonObject, start: () -> JsonObject,
    ) {
        val test = scope.startsWith("test-remove-")
        val expanded = "expanded" in scope
        val mixed = "mixed" in scope
        val mode = scope.removePrefix("test-remove-").removePrefix("expanded-").removePrefix("mixed-")
        val original = Files.readString(file)
        val relative = root.relativize(file).joinToString("/")
        val journal = root.resolve(".refactorkit/transactions")
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .associate { it.getValue("name").jsonPrimitive.content to it["features"]?.jsonObject }
        assertEquals(JsonPrimitive(true), features["kotlin.changeSignatureParameters"]?.get(if (test) "removeTestIntParameterTargets" else "removeIntParameterTargets"))
        val capability = if (test) "kotlinSavedTestRemoveIntParameter" else "kotlinSavedRemoveIntParameter"
        assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get(capability))
        assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get("kotlinSavedRemoveIntParameterLeaseRebind"))
        assertEquals(JsonPrimitive(true), features["refactor.apply"]?.get("${capability}VerifiedApply"))
        val declarationRow = if (test) 4 else 2
        val row = if (maven) declarationRow else declarationRow + 1
        fun checkTestEvidence(result: JsonObject) {
            if (test) {
                assertEquals(JsonPrimitive("test"), result["sourceSetKind"])
                assertEquals(JsonPrimitive(if (mode == "warm") "attested-main-output" else "saved-main-source-classes"),
                    result["javaEvidence"])
            }
        }
        val selection = buildJsonObject {
            put("languageId", "kotlin")
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            put("kotlinChangeSignaturePosition", buildJsonObject {
                put("path", relative)
                put("position", position(original.lines()[row].indexOf("scaleForRemoval"), row))
            })
        }
        fun parameters(current: JsonObject): List<String> {
            val result = call("kotlin.changeSignatureParameters", JsonObject(current + selection))
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(current["expectedSnapshotHash"], result["snapshotHash"])
            checkTestEvidence(result)
            return result.getValue("parameters").jsonArray.mapIndexed { index, parameter ->
                val detail = parameter.jsonObject
                assertEquals(JsonPrimitive(index), detail["ordinal"])
                val name = detail.getValue("name").jsonPrimitive.content
                val type = if (mixed) mapOf("ignored" to "String", "offset" to "Long")[name] ?: "Int" else "Int"
                assertEquals(JsonPrimitive("kotlin.$type"), detail["type"])
                val expectedDefault = if (expanded && type == "Int") mapOf("value" to 4, "ignored" to 7, "offset" to 0)[name] else null
                assertEquals(expectedDefault?.let(::JsonPrimitive), detail["defaultValue"])
                if (type != "Int") {
                    val expression = detail.getValue("defaultExpressionRange").jsonObject
                    val start = expression.getValue("start").jsonObject
                    val end = expression.getValue("end").jsonObject
                    assertEquals(JsonPrimitive(declarationRow), start["line"])
                    assertEquals(start["line"], end["line"])
                    assertEquals(if (type == "Long") "0L" else "\"spare\"",
                        Files.readAllLines(file)[declarationRow].substring(start.getValue("character").jsonPrimitive.int,
                            end.getValue("character").jsonPrimitive.int))
                }
                val range = detail.getValue("range").jsonObject
                val startRange = range.getValue("start").jsonObject
                val endRange = range.getValue("end").jsonObject
                assertEquals(JsonPrimitive(declarationRow), startRange["line"])
                assertEquals(JsonPrimitive(declarationRow), endRange["line"])
                assertEquals(name, Files.readAllLines(file)[declarationRow].substring(
                    startRange.getValue("character").jsonPrimitive.int, endRange.getValue("character").jsonPrimitive.int))
                name
            }
        }
        val originalParameters = if (expanded) listOf("value", "ignored", "offset")
            else if (maven) listOf("ignored", "value") else listOf("value", "ignored")
        assertEquals(originalParameters, parameters(authority))
        val request = JsonObject(authority + selection + buildJsonObject {
            put("operation", "changeSignature.removeParameter")
            put("arguments", buildJsonObject { put("name", "ignored") })
        })
        fun refused(method: String, params: JsonObject, code: String) {
            val failure = runCatching { call(method, params) }.exceptionOrNull() as? JsonRpcException
            assertEquals(JsonPrimitive(code), failure?.data?.jsonObject?.get("refusalCode"), failure.toString())
            assertFalse(Files.exists(journal))
        }
        val reason = when (mode) {
            "body-use" -> "kotlin.removeIntParameterUsedInBody"
            "effects" -> "kotlin.removeIntParameterEvaluationOrderUnproven"
            "reference" -> "kotlin.reorderParametersReferencesIncomplete"
            else -> null
        }
        if (reason != null) {
            refused("refactor.preview", request, reason)
            assertEquals(before, images())
            return
        }
        val plan = call("refactor.preview", request)
        assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
        assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
        checkTestEvidence(plan)
        val diff = plan.getValue("structuredDiff").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("modifyFile"), diff["type"])
        assertEquals(JsonPrimitive(relative), diff["path"])
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val id = "planId" to plan.getValue("planId")
        if (mode == "drift") {
            val changed = original.replace("value * 2", "value * 3")
            Files.writeString(file, changed)
            try {
                refused("refactor.apply", JsonObject(authority + id), "java.context.snapshotStale")
                assertEquals(changed, Files.readString(file))
            } finally {
                Files.writeString(file, original)
            }
            return
        }
        assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
        refused("refactor.apply", JsonObject(authority + id), "kotlin.removeIntParameterAuthorityStale")
        val renewed = start()
        assertEquals(authority["javaContext"], renewed["javaContext"])
        val applied = call("refactor.apply", JsonObject(renewed + id))
        assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
        assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
        val expected = if (mixed) {
            original.replace(", ignored: String = \"spare\",", ",")
                .replace("scaleForRemoval(4, \"spare\", 0L)", "scaleForRemoval(4, 0L)")
                .replace("scaleForRemoval(offset = 0L, ignored = \"spare\", value  =  4)", "scaleForRemoval(offset = 0L, value  =  4)")
                .replace("scaleForRemoval(ignored = \"spare\",)", "scaleForRemoval()")
                .replace("scaleForRemoval(scaleForRemoval(2, local, 0L), local, 0L)", "scaleForRemoval(scaleForRemoval(2, 0L), 0L)")
        } else if (expanded) {
            original.replace(", ignored: Int = 7,", ",")
                .replace("scaleForRemoval(4, 7, 0)", "scaleForRemoval(4, 0)")
                .replace("scaleForRemoval(offset = 0, ignored = 7, value  =  4)", "scaleForRemoval(offset = 0, value  =  4)")
                .replace("scaleForRemoval(ignored = 7,)", "scaleForRemoval()")
                .replace("scaleForRemoval(scaleForRemoval(2, 7, 0), 7, 0)", "scaleForRemoval(scaleForRemoval(2, 0), 0)")
        } else {
            val header = if (maven) "ignored: Int, value: Int" else "value: Int, ignored: Int"
            val positional = if (maven) "7, 4" else "4, 7"
            val named = if (maven) "value  =  4, ignored = 7" else "ignored = 7, value  =  4"
            original.replace("scaleForRemoval($header)", "scaleForRemoval(value: Int)")
                .replace("scaleForRemoval($positional)", "scaleForRemoval(4)")
                .replace("scaleForRemoval($named)", "scaleForRemoval(value  =  4)")
        }
        assertEquals(expected, Files.readString(file))
        assertEquals(originalParameters - "ignored", parameters(start()))
        val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
        assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
        assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
        assertEquals(before, images())
        savedRefactoringRolledBack = true
    }

    @When("the daemon adds a saved Kotlin integer parameter with {string} evidence")
    fun addSavedKotlinParameter(mode: String) {
        if (mode.startsWith("test-add-")) return savedKotlinTestReads(mode)
        val source = root.resolve(path)
        val file = source.resolveSibling("Addition.kt")
        Files.writeString(file, additionFixture(Files.readAllLines(source).first(), mode))
        before = images()
        withSavedRefactoringDaemon { daemon, start -> verifyAddParameter(file, mode, daemon, start(), start) }
    }

    private fun additionFixture(packageLine: String, mode: String, testOwner: String? = null): String = buildString {
        appendLine(packageLine)
        appendLine()
        if (testOwner != null) {
            appendLine("import fixture.testonly.TestOnly as TestDependency")
            appendLine()
        }
        if ("expanded" in mode) {
            val mixed = "mixed" in mode
            val offsetType = if (mixed) "Long" else "Int"
            val zero = if (mixed) "0L" else "0"
            val convertedOffset = if (mixed) "offset.toInt()" else "offset"
            appendLine("private fun scaleForAddition(value: Int = 4, offset: $offsetType = $zero): Int = value * 2 + $convertedOffset")
            appendLine("fun positional(): Int = /* 😀 */ scaleForAddition(4, $zero)")
            appendLine("fun named(): Int = scaleForAddition(value = 4)")
            appendLine("fun omitted(): Int = scaleForAddition()")
            appendLine("fun nested(): Int = scaleForAddition(scaleForAddition(2, $zero), $zero)")
        } else {
            appendLine("private fun scaleForAddition(value: Int): Int = value * 2")
            appendLine("fun positional(): Int = /* 😀 */ scaleForAddition(4)")
            appendLine("fun named(): Int = scaleForAddition(value = 4)")
        }
        if (mode.endsWith("reference")) appendLine("val reference = ::scaleForAddition")
        if (testOwner != null) appendLine("fun dependency(): Boolean = $testOwner.fromJava().isNotEmpty() && TestDependency.token() == \"test\"")
    }

    private fun verifyAddParameter(
        file: Path, scope: String, daemon: DaemonSession, authority: JsonObject, start: () -> JsonObject,
    ) {
        val relative = root.relativize(file).joinToString("/")
        val original = Files.readString(file)
        val journal = root.resolve(".refactorkit/transactions")
        val test = scope.startsWith("test-add-")
        val expanded = "expanded" in scope
        val mixed = "mixed" in scope
        val zero = if (mixed) "0L" else "0"
        val offsetType = if (mixed) "Long" else "Int"
        val mode = scope.removePrefix("test-add-").removePrefix("expanded-").removePrefix("mixed-")
        val originalParameters = if (expanded) listOf("value", "offset") else listOf("value")
        val testEvidence = JsonPrimitive(if (mode == "warm") "attested-main-output" else "saved-main-source-classes")
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .associate { it.getValue("name").jsonPrimitive.content to it["features"]?.jsonObject }
        val capability = if (test) "kotlinSavedTestAddIntParameter" else "kotlinSavedAddIntParameter"
        assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get(capability))
        assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get("kotlinSavedAddIntParameterLeaseRebind"))
        assertEquals(JsonPrimitive(true), features["refactor.apply"]?.get("${capability}VerifiedApply"))
        assertEquals(JsonPrimitive(true), features["kotlin.changeSignatureParameters"]?.get(if (test) "addTestIntParameterTargets" else "addIntParameterTargets"))
        val line = original.lineSequence().single {
            if (maven) it.startsWith("private fun scaleForAddition(") else it.startsWith("fun positional()")
        }
        val selection = buildJsonObject {
            put("languageId", "kotlin")
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            put("kotlinChangeSignaturePosition", buildJsonObject {
                put("path", relative)
                put("position", position(line.indexOf("scaleForAddition"), original.lines().indexOf(line)))
            })
        }
        fun checkParameters(current: JsonObject, names: List<String>) {
            val response = call("kotlin.changeSignatureParameters", JsonObject(current + selection))
            assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
            assertEquals(current["expectedSnapshotHash"], response["snapshotHash"])
            assertEquals(current["semanticLease"], response["semanticLease"])
            if (test) {
                assertEquals(JsonPrimitive("test"), response["sourceSetKind"])
                assertEquals(testEvidence, response["javaEvidence"])
            }
            val parameters = response.getValue("parameters").jsonArray.map { it.jsonObject }
            assertEquals(names, parameters.map { it.getValue("name").jsonPrimitive.content })
            val text = Files.readAllLines(file)
            for ((index, parameter) in parameters.withIndex()) {
                assertEquals(JsonPrimitive(index), parameter["ordinal"])
                val parameterName = names[index]
                val longOffset = mixed && parameterName == "offset"
                assertEquals(JsonPrimitive(if (longOffset) "kotlin.Long" else "kotlin.Int"), parameter["type"])
                val expression = parameter["defaultExpressionRange"]?.jsonObject
                if (longOffset) {
                    val start = expression!!.getValue("start").jsonObject
                    val end = expression.getValue("end").jsonObject
                    val row = start.getValue("line").jsonPrimitive.int
                    assertEquals(row, end.getValue("line").jsonPrimitive.int)
                    assertEquals("0L", text[row].substring(start.getValue("character").jsonPrimitive.int,
                        end.getValue("character").jsonPrimitive.int))
                } else assertEquals(null, expression)
                val expectedDefault = if (expanded && !longOffset) mapOf("value" to 4, "offset" to 0)[parameterName] else null
                assertEquals(expectedDefault?.let(::JsonPrimitive), parameter["defaultValue"])
                val range = parameter.getValue("range").jsonObject
                val start = range.getValue("start").jsonObject
                val end = range.getValue("end").jsonObject
                val row = start.getValue("line").jsonPrimitive.int
                assertEquals(row, end.getValue("line").jsonPrimitive.int)
                assertEquals(names[index], text[row].substring(start.getValue("character").jsonPrimitive.int,
                    end.getValue("character").jsonPrimitive.int))
            }
        }
        checkParameters(authority, originalParameters)
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val argument = when (mode) {
            "minimum" -> Int.MIN_VALUE
            "maximum" -> Int.MAX_VALUE
            "cold" -> if (maven) Int.MIN_VALUE else Int.MAX_VALUE
            else -> 0
        }
        val request = JsonObject(authority + selection + buildJsonObject {
            put("operation", "changeSignature.addParameter")
            put("arguments", buildJsonObject {
                put("name", if (mode == "collision") "value" else "extra")
                put("type", "Int"); put("defaultArgument", argument)
            })
        })
        fun refused(method: String, parameters: JsonObject, code: String) {
            val failure = runCatching { call(method, parameters) }.exceptionOrNull() as? JsonRpcException
            assertEquals(JsonPrimitive(code), failure?.data?.jsonObject?.get("refusalCode"), failure.toString())
            assertFalse(Files.exists(journal))
        }
        if (mode == "collision" || mode == "reference") {
            val reason = if (mode == "collision") "kotlin.addIntParameterNameConflict" else "kotlin.reorderParametersReferencesIncomplete"
            refused("refactor.preview", request, reason)
            assertEquals(before, images())
            return
        }
        val plan = call("refactor.preview", request)
        assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
        assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
        if (test) {
            assertEquals(JsonPrimitive("test"), plan["sourceSetKind"])
            assertEquals(testEvidence, plan["javaEvidence"])
        }
        val diff = plan.getValue("structuredDiff").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("modifyFile"), diff["type"])
        assertEquals(JsonPrimitive(relative), diff["path"])
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val id = "planId" to plan.getValue("planId")
        if (mode == "drift") {
            val changed = original.replace("value * 2", "value * 3")
            Files.writeString(file, changed)
            try {
                refused("refactor.apply", JsonObject(authority + id), "java.context.snapshotStale")
                assertEquals(changed, Files.readString(file))
            } finally {
                Files.writeString(file, original)
            }
            return
        }
        assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
        refused("refactor.apply", JsonObject(authority + id), "kotlin.addIntParameterAuthorityStale")
        val renewed = start()
        assertEquals(authority["javaContext"], renewed["javaContext"])
        val applied = call("refactor.apply", JsonObject(renewed + id))
        assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
        assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
        val expected = if (expanded) {
            original.replace("offset: $offsetType = $zero)", "offset: $offsetType = $zero, extra: Int)")
                .replace("scaleForAddition(4, $zero)", "scaleForAddition(4, $zero, $argument)")
                .replace("scaleForAddition(value = 4)", "scaleForAddition(value = 4, extra = $argument)")
                .replace("scaleForAddition()", "scaleForAddition(extra = $argument)")
                .replace("scaleForAddition(scaleForAddition(2, $zero), $zero)", "scaleForAddition(scaleForAddition(2, $zero, $argument), $zero, $argument)")
        } else {
            original.replace("scaleForAddition(value: Int)", "scaleForAddition(value: Int, extra: Int)")
                .replace("scaleForAddition(4)", "scaleForAddition(4, $argument)")
                .replace("scaleForAddition(value = 4)", "scaleForAddition(value = 4, extra = $argument)")
        }
        assertEquals(expected, Files.readString(file))
        checkParameters(start(), originalParameters + "extra")
        val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
        assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
        assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
        assertEquals(before, images())
        savedRefactoringRolledBack = true
    }

    @When("the daemon reads and reorders the saved Kotlin integer parameters with {string} evidence")
    fun reorderSavedKotlinParameters(mode: String) {
        if (mode.startsWith("test-reorder-")) return savedKotlinTestReads(mode)
        val source = root.resolve(path)
        val file = source.resolveSibling("Order.kt")
        Files.writeString(file, reorderFixture(Files.readAllLines(source).first(), mode))
        before = images()
        withSavedRefactoringDaemon { daemon, start -> verifyReorderParameters(file, mode, daemon, start(), start) }
    }

    private fun reorderFixture(
        packageLine: String,
        mode: String,
        testOwner: String? = null,
    ): String = buildString {
        appendLine(packageLine)
        appendLine()
        if (testOwner != null) {
            appendLine("import fixture.testonly.TestOnly as TestDependency")
            appendLine()
        }
        val mixed = "mixed-types" in mode
        val expressions = mixed || "expression-defaults" in mode
        val rotation = expressions || "rotation" in mode
        val parameters = when {
            mixed -> "left: Int = mark(2), right: Int = mark(left + 5), offset: Long = 0L"
            expressions -> "left: Int = mark(2), right: Int = mark(left + 5), offset: Int = 0"
            rotation -> "left: Int, right: Int = 7, offset: Int = 0"
            "defaults" in mode -> "left: Int = 2, right: Int = 7"
            else -> "left: Int, right: Int"
        }
        val body = when {
            mixed -> "left * 10 + right + offset.toInt()"
            rotation -> "left * 10 + right + offset"
            else -> "left * 10 + right"
        }
        appendLine("private fun scoreForReorder($parameters): Int = $body")
        appendLine("fun positional(): Int = /* 😀 */ scoreForReorder(2, 7)")
        appendLine("fun locals(): Int {")
        if (testOwner != null) appendLine("    check($testOwner.fromJava().isNotEmpty() && TestDependency.token() == \"test\")")
        appendLine("    val first = 2")
        appendLine("    val second = 7")
        appendLine("    return scoreForReorder(first, second)")
        appendLine("}")
        appendLine("fun named(): Int = scoreForReorder(right = 7, left = 2)")
        if ("defaults" in mode) {
            appendLine("fun fromDefaults(): Int = scoreForReorder()")
            appendLine("fun partial(): Int = scoreForReorder(3)")
            appendLine("fun partialNamed(): Int = scoreForReorder(right = 9)")
            appendLine("fun mixed(): Int = scoreForReorder(3, right = 9)")
        }
        if (rotation) {
            appendLine("private fun mark(value: Int): Int = value")
            val offset = if (mixed) "mark(3).toLong()" else "mark(3)"
            appendLine("fun withOffset(): Int = scoreForReorder(mark(2), 7, offset = $offset)")
            appendLine("fun omitDefaults(): Int = scoreForReorder(3)")
            if (expressions) appendLine("fun omitAll(): Int = scoreForReorder()")
        }
        if ("effects" in mode) {
            appendLine("private var trace = 0")
            appendLine("private fun effect(value: Int): Int { trace = trace * 10 + value; return value }")
            if (mode == "delegated effects") {
                appendLine("fun effects(): Int {")
                appendLine("    val first by lazy { effect(2) }")
                appendLine("    val second by lazy { effect(7) }")
                appendLine("    return scoreForReorder(first, second)")
                appendLine("}")
            } else appendLine("fun effects(): Int = scoreForReorder(scoreForReorder(effect(2), effect(7)), effect(1))")
        }
        if (mode == "reference") appendLine("val reorderReference = ::scoreForReorder")
    }

    private fun verifyReorderParameters(
        file: Path, mode: String, daemon: DaemonSession, authority: JsonObject, start: () -> JsonObject,
    ) {
        val relative = root.relativize(file).joinToString("/")
        val original = Files.readString(file)
        val journal = root.resolve(".refactorkit/transactions")
        val test = mode.startsWith("test-reorder-")
        val testEvidence = JsonPrimitive(if (mode.endsWith("-warm")) "attested-main-output" else "saved-main-source-classes")
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .associate { it.getValue("name").jsonPrimitive.content to it["features"]?.jsonObject }
        val discovery = if (test) "kotlinSavedTestReorderIntParameters" else "kotlinSavedReorderIntParameters"
        assertEquals(JsonPrimitive(true), methods["refactor.preview"]?.get(discovery))
        assertEquals(JsonPrimitive(true), methods["refactor.preview"]?.get("kotlinSavedReorderIntParametersLeaseRebind"))
        assertEquals(JsonPrimitive(true), methods["refactor.apply"]?.get("${discovery}VerifiedApply"))
        assertEquals(JsonPrimitive(true), methods["kotlin.changeSignatureParameters"]?.get("declaredParameterOrder"))
        if (test) assertEquals(JsonPrimitive(true), methods["kotlin.changeSignatureParameters"]?.get("declaredTestParameterOrder"))
        val line = original.lineSequence().single {
            if (maven) it.startsWith("private fun scoreForReorder(") else it.startsWith("fun positional()")
        }
        val selection = buildJsonObject {
            put("languageId", "kotlin")
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            put("kotlinChangeSignaturePosition", buildJsonObject {
                put("path", relative)
                put("position", position(line.indexOf("scoreForReorder"), original.lines().indexOf(line)))
            })
        }
        val mixed = "mixed-types" in mode
        val expressions = mixed || "expression-defaults" in mode
        val rotation = expressions || "rotation" in mode
        val originalOrder = if (rotation) listOf("left", "right", "offset") else listOf("left", "right")
        val requestedOrder = if (rotation) listOf("offset", "left", "right") else originalOrder.reversed()
        fun checkParameters(current: JsonObject, names: List<String>) {
            val result = call("kotlin.changeSignatureParameters", JsonObject(current + selection))
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(current["expectedSnapshotHash"], result["snapshotHash"])
            assertEquals(current["semanticLease"], result["semanticLease"])
            if (test) {
                assertEquals(JsonPrimitive("test"), result["sourceSetKind"])
                assertEquals(testEvidence, result["javaEvidence"])
            }
            assertEquals(JsonPrimitive("scoreForReorder"), result.getValue("function").jsonObject["name"])
            val parameters = result.getValue("parameters").jsonArray.map { it.jsonObject }
            assertEquals(names, parameters.map { it.getValue("name").jsonPrimitive.content })
            assertEquals(names.indices.map { JsonPrimitive(it) }, parameters.map { it["ordinal"] })
            assertEquals(names.map { JsonPrimitive(if (mixed && it == "offset") "kotlin.Long" else "kotlin.Int") },
                parameters.map { it["type"] })
            assertTrue(parameters.all { "range" in it }, result.toString())
            val defaults = when {
                mixed -> emptyMap()
                expressions -> mapOf("offset" to JsonPrimitive(0))
                rotation -> mapOf("right" to JsonPrimitive(7), "offset" to JsonPrimitive(0))
                "defaults" in mode -> mapOf("left" to JsonPrimitive(2), "right" to JsonPrimitive(7))
                else -> emptyMap()
            }
            assertEquals(names.map(defaults::get), parameters.map { it["defaultValue"] })
            if (expressions) {
                val source = Files.readAllLines(file)
                val expected = mapOf("left" to "mark(2)", "right" to "mark(left + 5)") +
                    if (mixed) mapOf("offset" to "0L") else emptyMap()
                for (parameter in parameters) {
                    val name = parameter.getValue("name").jsonPrimitive.content
                    if (name !in expected) {
                        assertFalse("defaultExpressionRange" in parameter)
                        continue
                    }
                    val range = parameter.getValue("defaultExpressionRange").jsonObject
                    val start = range.getValue("start").jsonObject
                    val end = range.getValue("end").jsonObject
                    val line = start.getValue("line").jsonPrimitive.int
                    assertEquals(line, end.getValue("line").jsonPrimitive.int)
                    assertEquals(expected[name], source[line].substring(
                        start.getValue("character").jsonPrimitive.int, end.getValue("character").jsonPrimitive.int))
                }
            }
        }
        checkParameters(authority, originalOrder)
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val request = JsonObject(authority + selection + buildJsonObject {
            put("operation", "changeSignature.reorderParameters")
            put("arguments", buildJsonObject { put("order", JsonArray(requestedOrder.map { JsonPrimitive(it) })) })
        })
        fun refused(method: String, parameters: JsonObject, code: String) {
            val failure = runCatching { call(method, parameters) }.exceptionOrNull() as? JsonRpcException
            assertEquals(JsonPrimitive(code), failure?.data?.jsonObject?.get("refusalCode"), failure.toString())
            assertFalse(Files.exists(journal))
        }
        if (mode == "reference") {
            refused("refactor.preview", request, "kotlin.reorderParametersReferencesIncomplete")
            assertEquals(before, images())
            return
        }
        if (rotation) {
            for (invalidOrder in listOf(originalOrder, listOf("offset", "left", "left"), listOf("offset", "left"))) {
                val invalidArguments = buildJsonObject { put("order", JsonArray(invalidOrder.map { JsonPrimitive(it) })) }
                refused("refactor.preview", JsonObject(request + ("arguments" to invalidArguments)),
                    "kotlin.reorderParametersOrderUnsupported")
            }
        }
        if (expressions) {
            val arguments = buildJsonObject {
                put("order", JsonArray(listOf("right", "left", "offset").map { JsonPrimitive(it) }))
            }
            refused("refactor.preview", JsonObject(request + ("arguments" to arguments)),
                "kotlin.reorderParametersDefaultOrderUnproven")
            assertEquals(before, images())
        }
        val plan = call("refactor.preview", request)
        assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
        assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
        if (test) {
            assertEquals(JsonPrimitive("test"), plan["sourceSetKind"])
            assertEquals(testEvidence, plan["javaEvidence"])
        }
        val diff = plan.getValue("structuredDiff").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("modifyFile"), diff["type"])
        assertEquals(JsonPrimitive(relative), diff["path"])
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val id = "planId" to plan.getValue("planId")
        if (mode == "drift") {
            val changed = original.replace("left * 10", "left * 100")
            Files.writeString(file, changed)
            try {
                refused("refactor.apply", JsonObject(authority + id), "java.context.snapshotStale")
                assertEquals(changed, Files.readString(file))
            } finally {
                Files.writeString(file, original)
            }
            return
        }
        assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
        refused("refactor.apply", JsonObject(authority + id), "kotlin.reorderParametersAuthorityStale")
        val renewed = start()
        assertEquals(authority["javaContext"], renewed["javaContext"])
        val applied = call("refactor.apply", JsonObject(renewed + id))
        assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
        assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
        val preservesOrder = rotation || "effects" in mode
        val declaration = when {
            mixed -> original.replace("left: Int = mark(2), right: Int = mark(left + 5), offset: Long = 0L",
                "offset: Long = 0L, left: Int = mark(2), right: Int = mark(left + 5)")
            expressions -> original.replace("left: Int = mark(2), right: Int = mark(left + 5), offset: Int = 0",
                "offset: Int = 0, left: Int = mark(2), right: Int = mark(left + 5)")
            rotation -> original.replace("left: Int, right: Int = 7, offset: Int = 0", "offset: Int = 0, left: Int, right: Int = 7")
            else -> original.replace("left: Int, right: Int", "right: Int, left: Int")
                .replace("left: Int = 2, right: Int = 7", "right: Int = 7, left: Int = 2")
        }
        val expected = declaration
            .replace("scoreForReorder(2, 7)", if (preservesOrder) "scoreForReorder(left = 2, right = 7)" else "scoreForReorder(7, 2)")
            .replace("scoreForReorder(first, second)", if (preservesOrder) "scoreForReorder(left = first, right = second)" else "scoreForReorder(second, first)")
            .replace("scoreForReorder(scoreForReorder(effect(2), effect(7)), effect(1))",
                "scoreForReorder(left = scoreForReorder(left = effect(2), right = effect(7)), right = effect(1))")
            .replace("scoreForReorder(3)", "scoreForReorder(left = 3)")
            .replace("scoreForReorder(3, right = 9)", "scoreForReorder(left = 3, right = 9)")
            .replace("scoreForReorder(mark(2), 7, offset = mark(3))",
                "scoreForReorder(left = mark(2), right = 7, offset = mark(3))")
            .replace("scoreForReorder(mark(2), 7, offset = mark(3).toLong())",
                "scoreForReorder(left = mark(2), right = 7, offset = mark(3).toLong())")
            .replace("scoreForReorder(3)", "scoreForReorder(left = 3)")
        assertEquals(expected, Files.readString(file))
        assertEquals(before - setOf(Path.of(relative)), images() - setOf(Path.of(relative)))
        checkParameters(start(), requestedOrder)
        val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
        assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
        assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
        assertEquals(before, images())
        savedRefactoringRolledBack = true
    }

    @When("the daemon extracts the saved Kotlin initializer expression with {string} evidence")
    fun extractSavedLocalInitializer(scope: String) {
        if (scope.startsWith("test-extract-")) return savedKotlinTestReads(scope)
        val source = root.resolve(path)
        val base = Files.readString(source).trimEnd()
        val initializer = "    val result = /* 😀 */ (2 + 3) * probe() + next()"
        val statement = when (scope) {
            "return expression" -> "    return /* 😀 */ (9 - 4) * 1 + result"
            "return with trailing declarations" -> "    return /* 😀 */ (9 - 4) * 1"
            "call argument" -> "    accept(/* 😀 */ (9 - 4) * 1)"
            "lambda argument" -> "    acceptLater { (9 - 4) * 1 }"
            else -> initializer
        }
        val function = """
            |private var trace = 0
            |private fun probe(): Int { trace = trace * 10 + 4; return 4 }
            |private fun next(): Int { trace = trace * 10 + 2; return 2 }
            |private fun accept(value: Int) { check(value == 5) }
            |private fun accept(value: Long) { error("unexpected overload: " + value) }
            |private fun acceptLater(value: () -> Int) { accept(value()) }
            |fun localExtraction(): Int {
            |$initializer
            |${if (statement == initializer) "    return result * 100 + trace" else statement}
            |${if (scope.startsWith("return ") || statement == initializer) "" else "    return result * 100 + trace"}
            |}
        """.trimMargin()
        val trailingDeclarations = if (scope == "return with trailing declarations") """
            |
            |/** Reads the result from a later declaration. */
            |private fun laterDeclaration(expected: Int = 5): Boolean = localExtraction() == expected
        """.trimMargin() else ""
        val original = "$base\n\n$function$trailingDeclarations\n"
        Files.writeString(source, original)
        before = images()
        val row = original.lines().indexOf(statement)
        check(row >= 0)
        val selected = when (scope) {
            "partial" -> "2 +"
            "unproven" -> "(2 + 3) * probe()"
            "return expression", "return with trailing declarations", "call argument", "lambda argument" -> "(9 - 4) * 1"
            else -> "2 + 3"
        }
        val column = statement.indexOf(selected)
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val authority = start()
            val request = JsonObject(authority + buildJsonObject {
                put("operation", "extractVariable")
                put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("kotlinExtractVariableRange", buildJsonObject {
                    put("path", path)
                    put("range", buildJsonObject {
                        put("start", position(column, row))
                        put("end", position(column + selected.length, row))
                    })
                })
                put("arguments", buildJsonObject { put("newName", "extracted") })
            })
            val journal = root.resolve(".refactorkit/transactions")
            fun expectRefusal(method: String, params: JsonObject, code: String) {
                val refusal = runCatching { call(method, params) }.exceptionOrNull() as? JsonRpcException
                    ?: error("Expected a typed Extract Variable refusal")
                assertEquals(JsonPrimitive(code), refusal.data?.jsonObject?.get("refusalCode"), refusal.message)
                assertFalse(Files.exists(journal))
                assertEquals(before, images())
            }
            if (scope in setOf("partial", "unproven", "lambda argument")) {
                val code = if (scope == "unproven") "EvaluationOrderUnproven" else "SelectionUnsupported"
                expectRefusal("refactor.preview", request, "kotlin.extractVariable$code")
                return@withSavedRefactoringDaemon
            }
            expectRefusal("refactor.preview", JsonObject(request + ("arguments" to buildJsonObject { put("newName", "result") })),
                "kotlin.extractVariableNameConflict")
            val plan = call("refactor.preview", request)
            assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
            val fileEdit = plan.getValue("structuredDiff").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("modifyFile"), fileEdit["type"])
            assertEquals(JsonPrimitive(path), fileEdit["path"])
            val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("name").jsonPrimitive.content }
            val flags = methods.getValue("refactor.preview").getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), flags["kotlinSavedExtractVariableLocalInitializer"])
            assertEquals(JsonPrimitive(true), flags["kotlinSavedExtractVariableLocalInitializerLeaseRebind"])
            assertEquals(JsonPrimitive(true), methods.getValue("refactor.apply").getValue("features").jsonObject[
                "kotlinSavedExtractVariableLocalInitializerVerifiedApply"])
            assertEquals(before, images())
            assertFalse(Files.exists(journal))
            assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
            val id = "planId" to plan.getValue("planId")
            expectRefusal("refactor.apply", JsonObject(authority + id), "kotlin.extractVariableAuthorityStale")
            val resumed = start()
            assertEquals(authority["expectedSnapshotHash"], resumed["expectedSnapshotHash"])
            assertEquals(authority["javaContext"], resumed["javaContext"])
            val applied = call("refactor.apply", JsonObject(resumed + id))
            assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
            assertTrue(applied.getValue("diagnostics").jsonArray.none { it.jsonObject["severity"] == JsonPrimitive("error") })
            assertEquals(original.replace(statement, "    val extracted = $selected\n${statement.replace(selected, "extracted")}"),
                Files.readString(source))
            val restored = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
            for (result in listOf(applied, restored)) {
                val change = result.getValue("changedFiles").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive("modify"), change["change"])
                assertEquals(JsonPrimitive(path), change["path"])
            }
            assertEquals(JsonPrimitive("rolledBack"), restored["status"], restored.toString())
            assertEquals(applied["transactionId"], restored["transactionId"])
            if (scope != "eligible") assertTrue(restored.getValue("diagnostics").jsonArray.isEmpty(), restored.toString())
            assertEquals(before, images())
            savedRefactoringRolledBack = true
        }
    }

    @When("the daemon inlines the saved Kotlin local initializer with {string} evidence")
    fun inlineSavedLocalInitializer(scope: String) {
        if (scope.startsWith("test-inline-")) return savedKotlinTestReads(scope)
        val source = root.resolve(path)
        val base = Files.readString(source).trimEnd()
        val local = "    val local = " + if (scope == "effects") "probe()" else "2 + 3"
        val consumer = "    val result = /* 😀 */ local * probe() + " + if (scope == "multiple reads") "local" else "next()"
        val template = "    val display = \"value=${'$'}local\""
        val returnStatement = if (scope == "multiple reads") "    return if (display == \"value=5\") result * 100 + trace else local"
            else "    return result * 100 + trace"
        val function = """
            |private var trace = 0
            |private fun probe(): Int { trace = trace * 10 + 4; return 4 }
            |private fun next(): Int { trace = trace * 10 + 2; return 2 }
            |fun localInlining(): Int {
            |$local
            |$consumer
            |${if (scope == "multiple reads") "$template\n|" else ""}$returnStatement
            |}
        """.trimMargin()
        val original = "$base\n\n$function\n"
        Files.writeString(source, original)
        before = images()
        val target = if (scope == "read") consumer else local
        val row = original.lines().indexOf(target)
        val column = target.indexOf("local")
        check(row >= 0 && column >= 0)
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val authority = start()
            val request = JsonObject(authority + buildJsonObject {
                put("operation", "inlineVariable")
                put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("kotlinInlineVariablePosition", buildJsonObject {
                    put("path", path)
                    put("position", position(column, row))
                })
                put("arguments", buildJsonObject {})
            })
            val journal = root.resolve(".refactorkit/transactions")
            fun expectRefusal(method: String, params: JsonObject, code: String) {
                val refusal = runCatching { call(method, params) }.exceptionOrNull() as? JsonRpcException
                    ?: error("Expected a typed Inline Variable refusal")
                assertEquals(JsonPrimitive(code), refusal.data?.jsonObject?.get("refusalCode"), refusal.message)
                assertFalse(Files.exists(journal))
                assertEquals(before, images())
            }
            if (scope == "effects") {
                expectRefusal("refactor.preview", request, "kotlin.inlineVariableEvaluationOrderUnproven")
                return@withSavedRefactoringDaemon
            }
            val plan = call("refactor.preview", request)
            assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
            val fileEdit = plan.getValue("structuredDiff").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("modifyFile"), fileEdit["type"])
            assertEquals(JsonPrimitive(path), fileEdit["path"])
            val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("name").jsonPrimitive.content }
            val flags = methods.getValue("refactor.preview").getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), flags["kotlinSavedInlineVariableLocalInitializer"])
            assertEquals(JsonPrimitive(true), flags["kotlinSavedInlineVariableLocalInitializerLeaseRebind"])
            assertEquals(JsonPrimitive(true), methods.getValue("refactor.apply").getValue("features").jsonObject[
                "kotlinSavedInlineVariableLocalInitializerVerifiedApply"])
            assertEquals(before, images())
            assertFalse(Files.exists(journal))
            assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
            val id = "planId" to plan.getValue("planId")
            expectRefusal("refactor.apply", JsonObject(authority + id), "kotlin.inlineVariableAuthorityStale")
            val resumed = start()
            assertEquals(authority["expectedSnapshotHash"], resumed["expectedSnapshotHash"])
            assertEquals(authority["javaContext"], resumed["javaContext"])
            val applied = call("refactor.apply", JsonObject(resumed + id))
            assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
            assertTrue(applied.getValue("diagnostics").jsonArray.none { it.jsonObject["severity"] == JsonPrimitive("error") })
            val expected = original.replace("$local\n", "").replace(consumer, consumer.replace("local", "(2 + 3)"))
                .replace(template, template.replace("${'$'}local", "${'$'}{(2 + 3)}"))
                .replace(returnStatement, returnStatement.replace("else local", "else (2 + 3)"))
            assertEquals(expected, Files.readString(source))
            val restored = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
            for (result in listOf(applied, restored)) {
                val change = result.getValue("changedFiles").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive("modify"), change["change"])
                assertEquals(JsonPrimitive(path), change["path"])
            }
            assertEquals(JsonPrimitive("rolledBack"), restored["status"], restored.toString())
            assertEquals(applied["transactionId"], restored["transactionId"])
            savedRefactoringRolledBack = true
        }
    }

    @When("the daemon requests registered Kotlin cursor navigation for {string}")
    fun queryRegisteredKotlinCursor(operation: String) {
        when (operation) {
            "definition" -> upstreamJavaDefinition("clean")
            "references" -> savedKotlinTestReads("test-references-cold")
            "implementations" -> findSavedKotlinImplementations("exact")
            "typeHierarchy" -> savedKotlinTypeHierarchy("type use")
            "callHierarchy" -> savedKotlinCallHierarchy("incoming")
            "draft implementations" -> draftImplementations("main")
            else -> error("Unknown Kotlin cursor operation $operation")
        }
    }

    @When("the daemon requests Kotlin cursor reads from a warmed Java project context")
    fun queryKotlinCursorWithWarmJavaContext() {
        prepareSavedKotlinCycle()
        val file = root.resolve(path)
        val declaration = "fun /* 😀 */ exactTarget(): Int = 17"
        val call = "fun exactCaller(): Int = /* 😀 */ exactTarget()"
        val targetType = "interface CursorContract"
        val implementation = "class /* 😀 */ CapturedCursor : CursorContract"
        val token = "exactTarget"
        val saved = Files.readString(file).trimEnd() + "\n\n$declaration\n$call\n$targetType\n"
        val captured = "$saved$implementation\n"
        Files.writeString(file, saved)
        before = images()
        withSavedRefactoringDaemon { daemon, start ->
            val authority = start()
            val warmedOperations = mutableListOf<String>()
            fun locate(text: String, line: String, name: String) = buildJsonObject {
                val row = text.lines().indexOf(line)
                val column = line.indexOf(name)
                require(row >= 0 && column >= 0)
                put("path", path)
                put("range", buildJsonObject {
                    put("start", position(column, row)); put("end", position(column + name.length, row))
                })
            }
            fun request(kind: String, line: String, name: String) = JsonObject(authority + buildJsonObject {
                put("requestId", "warm-kotlin-$kind"); put("kind", kind); put("languageId", "kotlin")
                put("path", path); put("position", position(line.indexOf(name), saved.lines().indexOf(line)))
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            })
            fun observe(kind: String, params: JsonObject): JsonObject {
                var parsedSavedJava = false
                val cancellation = SemanticCancellationToken {
                    if (!parsedSavedJava) {
                        val stack = Thread.currentThread().stackTrace
                        parsedSavedJava = stack.any { it.className == "org.refactorkit.java.JavaEffectiveProjectContextProvider" } &&
                            stack.any { it.className == "org.refactorkit.java.JdtJavaSemanticAnalyzer" && it.methodName == "analyzeInternal" }
                    }
                    false
                }
                val result = daemon.dispatch("intelligence.query", params, cancellation).jsonObject
                if (parsedSavedJava) warmedOperations += kind
                return result
            }
            fun verifyReady(result: JsonObject, request: JsonObject) {
                assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                assertEquals(JsonPrimitive("compiler"), result["evidence"])
                assertEquals(request["requestId"], result["requestId"])
                assertEquals(authority["expectedSnapshotHash"], result["snapshotHash"])
                assertEquals(authority["expectedIndexGeneration"], result["indexGeneration"])
                assertEquals(authority["javaContext"]?.jsonObject?.get("expectedContextHash"), result["contextHash"])
            }
            fun verifyRefusal(result: JsonObject, codes: Set<String>) {
                assertEquals(JsonPrimitive("refused"), result["status"], result.toString())
                assertTrue(result["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content in codes, result.toString())
                assertFalse(listOf("locations", "references", "items").any { it in result })
            }
            val definition = request("definition", call, token)
            val defined = observe("definition", definition)
            verifyReady(defined, definition)
            assertEquals(locate(saved, declaration, token), defined.getValue("locations").jsonArray.single())
            val references = request("references", declaration, token)
            val found = observe("references", references)
            verifyReady(found, references)
            assertTrue(locate(saved, call, token) in found.getValue("references").jsonArray)
            val draft = JsonObject(request("implementations", targetType, "CursorContract") + buildJsonObject {
                put("expectedDocumentVersion", 5); put("expectedDocumentSha256", sha(captured.toByteArray(Charsets.UTF_8)))
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray { add(buildJsonObject { put("path", path); put("version", 5); put("content", captured) }) })
                })
            })
            val implemented = observe("draft implementations", draft)
            verifyReady(implemented, draft)
            val symbol = implemented.getValue("items").jsonArray.single().jsonObject.getValue("symbol").jsonObject
            assertEquals(locate(captured, implementation, "CapturedCursor"), symbol["location"])
            assertEquals(JsonPrimitive(sha(captured.toByteArray(Charsets.UTF_8))), symbol["contentSha256"])
            val wrongContext = JsonObject(definition.getValue("javaContext").jsonObject + ("expectedContextHash" to JsonPrimitive("0".repeat(64))))
            verifyRefusal(observe("stale context", JsonObject(definition + ("javaContext" to wrongContext))), setOf("java.context.contextStale"))
            val differentSchema = JsonObject(definition.getValue("javaContext").jsonObject +
                ("contextSchemaVersion" to JsonPrimitive("java-project-context-v6")))
            verifyRefusal(observe("different semantic context schema", JsonObject(definition + ("javaContext" to differentSchema))),
                setOf("java.context.contextStale"))
            verifyRefusal(daemon.dispatch("intelligence.query", definition, SemanticCancellationToken { true }).jsonObject,
                setOf("java.context.cancelled"))
            val previousTime = Files.getLastModifiedTime(file)
            val changed = saved.replace(declaration, declaration.replace("17", "19"))
            try {
                Files.writeString(file, changed)
                Files.setLastModifiedTime(file, previousTime)
                verifyRefusal(observe("stale snapshot", definition), setOf("java.context.snapshotStale", "intelligence.snapshotStale"))
                assertEquals(changed, Files.readString(file))
            } finally {
                Files.writeString(file, saved)
                Files.setLastModifiedTime(file, previousTime)
            }
            assertTrue(warmedOperations.isEmpty(), "A warmed Kotlin cursor request reparsed saved Java: $warmedOperations")
        }
    }

    @Then("each Kotlin cursor operation requires its declared read capability")
    fun verifyKotlinCursorRegistrations() {
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        val registration = org.refactorkit.jvm.KotlinEvaluatedWorkspaceReads.registration(
            org.refactorkit.kotlin.KotlinLanguageAdapter(), evaluatedKotlinToolchain(root, compiler),
        )
        val operations = org.refactorkit.jvm.KotlinCursorNavigation.Kind.entries
        val registry = org.refactorkit.core.LanguageAdapterRegistry(listOf(registration))
        for (operation in operations) {
            val capability = assertNotNull(registration.descriptor.capabilities.singleOrNull { it.operation == operation.operation },
                "The evaluated Kotlin registry does not declare cursor operation $operation")
            assertEquals(org.refactorkit.core.SemanticEvidenceKind.COMPILER, capability.evidence)
            assertEquals(org.refactorkit.core.MutationAuthority.NONE, capability.mutationAuthority)
            assertNotNull(org.refactorkit.jvm.KotlinEvaluatedWorkspaceReads.cursorNavigation(registry, operation))
            val restricted = org.refactorkit.core.LanguageAdapterRegistry(listOf(registration.copy(
                descriptor = registration.descriptor.copy(capabilities = registration.descriptor.capabilities - capability),
            )))
            assertNull(org.refactorkit.jvm.KotlinEvaluatedWorkspaceReads.cursorNavigation(restricted, operation))
            operations.filterNot { it == operation }.forEach { available ->
                assertNotNull(org.refactorkit.jvm.KotlinEvaluatedWorkspaceReads.cursorNavigation(restricted, available))
            }
        }
    }

    @When("the daemon looks up saved Kotlin implementations with {string} evidence")
    fun findSavedKotlinImplementations(case: String) {
        val cycle = case == "clean cycle" || case.startsWith("cycle ")
        val positive = case == "exact" || case == "clean cycle"
        val kotlinBroken = case == "cycle Kotlin broken"
        val javaBroken = case == "cycle Java broken"
        val limited = case == "exact"
        if (cycle) prepareSavedKotlinCycle(javaBroken)
        val source = root.resolve(path)
        val existing = Files.readString(source).trimEnd()
        val packageLine = existing.lineSequence().first()
        val contents = "$existing\n\ninterface Port\n" +
            when {
                kotlinBroken -> "val brokenPort: Int = \"wrong\"\n"
                case == "unavailable" -> "fun brokenPort(): Int = \"wrong\"\n"
                else -> ""
            }
        Files.writeString(source, contents)
        val destination = source.resolveSibling("PortImplementations.kt")
        val implementationLine = "class /* 😀 */ Impl : Port"
        val implementations = if (positive) {
            "$implementationLine\nclass Secondary : Port\nabstract class AbstractOnly : Port\n"
        } else {
            "interface SubPort : Port\nabstract class AbstractOnly : Port\nclass Indirect : SubPort\n"
        }
        val destinationText = "$packageLine\n$implementations"
        Files.writeString(destination, destinationText)
        Files.writeString(source.resolveSibling("OtherPort.kt"), "package other\ninterface Port\nclass Decoy : Port\n")
        before = images()
        val line = contents.lines().indexOf("interface Port")
        val interfaceName = "interface ".length
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val authority = start()
            val request = JsonObject(authority + buildJsonObject {
                put("requestId", "kotlin-implementations")
                put("kind", "implementations")
                put("languageId", "kotlin")
                put("path", path)
                put("position", position(interfaceName, line))
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                if (limited) put("limit", 1)
            })
            val capability = call("server.capabilities").getValue("methods").jsonArray.first {
                it.jsonObject["name"] == JsonPrimitive("intelligence.query")
            }.jsonObject.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), capability["kotlinSavedSnapshotImplementations"])
            val result = call("intelligence.query", request)
            if (cycle) Files.walk(root).use { entries -> assertFalse(entries.anyMatch { it.toString().endsWith(".class") }) }
            if (case == "unavailable" || kotlinBroken || javaBroken) {
                assertEquals(JsonPrimitive("refused"), result["status"], result.toString())
                val reason = if (javaBroken) "jvm.javaCompilationFailed" else "kotlin.implementationsUnavailable"
                assertEquals(JsonPrimitive(reason), result["error"]?.jsonObject?.get("code"))
                assertFalse("items" in result)
                assertFalse("scopeComplete" in result)
                return@withSavedRefactoringDaemon
            }
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(JsonPrimitive("kotlin-k2-fir-direct-implementations-v1"), result["providerId"])
            assertEquals(JsonPrimitive("kotlin-source-set-direct-implementations"), result["scope"])
            assertEquals(JsonPrimitive(false), result["complete"])
            assertEquals(JsonPrimitive(!limited), result["scopeComplete"])
            assertEquals(JsonPrimitive(limited), result["truncated"])
            assertEquals(authority["expectedSnapshotHash"], result["snapshotHash"])
            val items = result.getValue("items").jsonArray
            if (case == "empty") {
                assertEquals(JsonPrimitive(0), result["total"])
                assertTrue(items.isEmpty())
            } else {
                assertEquals(JsonPrimitive(2), result["total"])
                assertEquals(JsonPrimitive(if (limited) 1 else 2), result["returned"])
                val item = items.first().jsonObject
                assertEquals(JsonPrimitive("concreteType"), item["relation"])
                val symbol = item.getValue("symbol").jsonObject
                assertEquals(JsonPrimitive("Impl"), symbol["name"])
                val location = symbol.getValue("location").jsonObject
                assertEquals(JsonPrimitive(root.relativize(destination).toString()), location["path"])
                val column = implementationLine.indexOf("Impl")
                assertEquals(buildJsonObject {
                    put("start", position(column, 1))
                    put("end", position(column + "Impl".length, 1))
                }, location["range"])
                val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(destination))
                    .joinToString("") { "%02x".format(it) }
                assertEquals(JsonPrimitive(digest), symbol["contentSha256"])
                val stale = call("intelligence.query", JsonObject(request + ("expectedIndexGeneration" to JsonPrimitive(0))))
                assertEquals(JsonPrimitive("intelligence.indexStale"), stale["error"]?.jsonObject?.get("code"))
                assertFalse("items" in stale)
            }
        }
    }

    private fun removeFixtureOutputs() {
        Files.walk(root).use { entries ->
            entries.filter { it != root && Files.isDirectory(it) && it.fileName.toString() in setOf("target", "build") }
                .toList()
        }.forEach { check(it.toFile().deleteRecursively()) }
    }

    private fun prepareSavedKotlinCycle(javaBroken: Boolean = false) {
        removeFixtureOutputs()
        val bridge = root.resolve(if (maven) "app/src/main/java/pkg/Runner.java" else "lib/src/main/java/fixture/Helper.java")
        var java = Files.readString(bridge).trimEnd()
        if (!maven) {
            java = java.dropLast(1) + " public static String callKotlin() { return Greeter.message(); } }"
        }
        check("Greeter.message()" in java)
        if (javaBroken) java = java.replace("Greeter.message()", "Greeter.missingMessage()")
        Files.writeString(bridge, "$java\n")
        Files.walk(root).use { entries -> assertFalse(entries.anyMatch { it.toString().endsWith(".class") }) }
    }

    @When("the daemon requests the saved Kotlin type hierarchy with {string} evidence")
    fun savedKotlinTypeHierarchy(case: String) {
        prepareSavedKotlinCycle()
        val source = root.resolve(path)
        val base = Files.readString(source).trimEnd()
        val packageLine = base.lineSequence().first()
        val declaration = "interface Branch : Root"
        val typeUse = "fun selected(value: Branch): Branch = value"
        val isolated = case == "isolated"
        val unavailable = case == "unavailable"
        val suffix = if (isolated) "interface Alone\n" else "$declaration\n$typeUse\n"
        val original = "$base\n\n$suffix" + if (unavailable) "val brokenHierarchy: Int = \"wrong\"\n" else ""
        Files.writeString(source, original)
        val neighbor = source.resolveSibling("HierarchyNeighbors.kt")
        val leaf = "class /* 😀 */ Leaf : Branch"
        val relations = if (isolated) "" else "interface Arm : Branch\nabstract class Bridge : Arm\n$leaf\nclass Final : Bridge()\n"
        val neighbors = "$packageLine\ninterface Base\ninterface Root : Base\n$relations"
        Files.writeString(neighbor, neighbors)
        Files.writeString(source.resolveSibling("Decoy.kt"), "package other\ninterface Branch\nclass Decoy : Branch\n")
        before = images()
        val selected = when (case) {
            "type use" -> typeUse
            "isolated" -> "interface Alone"
            else -> declaration
        }
        val targetName = if (isolated) "Alone" else "Branch"
        val line = original.lines().indexOf(selected)
        val column = selected.indexOf(targetName)
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val authority = start()
            val request = JsonObject(authority + buildJsonObject {
                put("requestId", "kotlin-type-hierarchy")
                put("kind", "typeHierarchy")
                put("languageId", "kotlin")
                put("path", path)
                put("position", position(column, line))
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                if (case == "type use") put("direction", "subtypes")
            })
            val capability = call("server.capabilities").getValue("methods").jsonArray.first {
                it.jsonObject["name"] == JsonPrimitive("intelligence.query")
            }.jsonObject.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), capability["kotlinSavedSnapshotTypeHierarchy"])
            val response = call("intelligence.query", request)
            Files.walk(root).use { entries -> assertFalse(entries.anyMatch { it.toString().endsWith(".class") }) }
            if (unavailable) {
                assertEquals(JsonPrimitive("refused"), response["status"], response.toString())
                assertEquals(JsonPrimitive("kotlin.typeHierarchyUnavailable"), response["error"]?.jsonObject?.get("code"))
                assertFalse("items" in response)
                assertFalse("scopeComplete" in response)
                return@withSavedRefactoringDaemon
            }
            assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
            assertEquals(JsonPrimitive("kotlin-k2-fir-type-hierarchy-v1"), response["providerId"])
            assertEquals(JsonPrimitive("kotlin-source-set-type-hierarchy"), response["scope"])
            assertEquals(JsonPrimitive(if (case == "type use") "subtypes" else "both"), response["direction"])
            assertEquals(JsonPrimitive(false), response["complete"])
            assertEquals(JsonPrimitive(true), response["scopeComplete"])
            assertEquals(JsonPrimitive(false), response["truncated"])
            assertEquals(authority["expectedSnapshotHash"], response["snapshotHash"])
            assertEquals(JsonPrimitive(targetName), response.getValue("root").jsonObject["name"])
            val expected = if (isolated) emptyMap() else buildMap {
                listOf("Arm", "Bridge", "Leaf", "Final").forEach { put(it, "subtype") }
                if (case != "type use") listOf("Base", "Root").forEach { put(it, "supertype") }
            }
            assertEquals(JsonPrimitive(expected.size), response["total"])
            val items = response.getValue("items").jsonArray
            assertEquals(expected.size, items.size)
            val digest = sha(Files.readAllBytes(neighbor))
            assertEquals(expected, items.associate { item ->
                val pair = item.jsonObject
                val symbol = pair.getValue("symbol").jsonObject
                val name = symbol.getValue("name").jsonPrimitive.content
                val row = neighbors.lineSequence().withIndex().single {
                    Regex("\\b(?:class|interface)(?: /\\* .*? \\*/)? $name\\b").containsMatchIn(it.value)
                }
                val start = row.value.indexOf(name)
                val end = start + name.length
                val location = symbol.getValue("location").jsonObject
                assertEquals(JsonPrimitive(root.relativize(neighbor).toString()), location["path"])
                assertEquals(buildJsonObject {
                    put("start", position(start, row.index))
                    put("end", position(end, row.index))
                }, location["range"])
                assertEquals(JsonPrimitive(digest), symbol["contentSha256"])
                name to pair.getValue("relation").jsonPrimitive.content
            })
        }
    }

    @When("the daemon requests the saved Kotlin call hierarchy with {string} evidence")
    fun savedKotlinCallHierarchy(case: String) {
        prepareSavedKotlinCycle()
        val source = root.resolve(path)
        val base = Files.readString(source).trimEnd()
        val packageLine = base.lineSequence().first()
        val focus = "fun focus(value: Int): Int = helper(value) + /* 😀 */ helper(value + 1)"
        val entry = "fun entry(): Int = focus(10) + /* 😀 */ focus(11)"
        val original = "$base\n\n$focus\nfun focus(value: String): String = value\nfun alone(): Int = 0\n" +
            if (case == "unavailable") "val brokenCall: Int = \"wrong\"\n" else ""
        Files.writeString(source, original)
        val other = source.resolveSibling("Calls.kt")
        val otherText = "$packageLine\nfun helper(value: Int): Int = value\n$entry\nfun overload(): String = focus(\"text\")\n"
        Files.writeString(other, otherText)
        before = images()
        val outgoing = case == "outgoing"
        val selectedLine = if (outgoing) entry else if (case == "isolated") "fun alone(): Int = 0" else focus
        val selectedName = if (case == "isolated") "alone" else "focus"
        val row = (if (outgoing) otherText else original).lines().indexOf(selectedLine)
        val pathSelected = if (outgoing) root.relativize(other).toString() else path
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val authority = start()
            val request = JsonObject(authority + buildJsonObject {
                put("requestId", "kotlin-call-hierarchy")
                put("kind", "callHierarchy")
                put("languageId", "kotlin")
                put("direction", if (outgoing) "outgoing" else "incoming")
                put("path", pathSelected)
                put("position", position(selectedLine.indexOf(selectedName), row))
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            })
            val capability = call("server.capabilities").getValue("methods").jsonArray.first {
                it.jsonObject["name"] == JsonPrimitive("intelligence.query")
            }.jsonObject.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), capability["kotlinSavedSnapshotCallHierarchy"])
            val response = call("intelligence.query", request)
            Files.walk(root).use { entries -> assertFalse(entries.anyMatch { it.toString().endsWith(".class") }) }
            if (case == "unavailable") {
                assertEquals(JsonPrimitive("refused"), response["status"], response.toString())
                assertEquals(JsonPrimitive("kotlin.callHierarchyUnavailable"), response["error"]?.jsonObject?.get("code"))
                assertFalse("items" in response)
                assertFalse("scopeComplete" in response)
                return@withSavedRefactoringDaemon
            }
            assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
            assertEquals(JsonPrimitive("kotlin-k2-fir-call-hierarchy-v1"), response["providerId"])
            assertEquals(JsonPrimitive("kotlin-source-set-direct-calls"), response["scope"])
            assertEquals(JsonPrimitive(if (outgoing) "outgoing" else "incoming"), response["direction"])
            assertEquals(JsonPrimitive(false), response["complete"])
            assertEquals(JsonPrimitive(true), response["scopeComplete"])
            assertEquals(authority["expectedSnapshotHash"], response["snapshotHash"])
            val rootSymbol = response.getValue("root").jsonObject
            assertEquals(JsonPrimitive(selectedName), rootSymbol["name"])
            assertEquals(JsonPrimitive(sha(Files.readAllBytes(source))), rootSymbol["contentSha256"])
            val items = response.getValue("items").jsonArray
            if (case == "isolated") {
                assertEquals(JsonPrimitive(0), response["total"])
                assertTrue(items.isEmpty())
                return@withSavedRefactoringDaemon
            }
            assertEquals(JsonPrimitive(1), response["total"])
            val item = items.single().jsonObject
            val method = item.getValue("method").jsonObject
            val methodName = if (outgoing) "helper" else "entry"
            assertEquals(JsonPrimitive(methodName), method["name"])
            assertEquals(JsonPrimitive(sha(Files.readAllBytes(other))), method["contentSha256"])
            val methodLocation = method.getValue("location").jsonObject
            assertEquals(JsonPrimitive(root.relativize(other).toString()), methodLocation["path"])
            val identity = item.getValue("methodIdentity").jsonObject
            assertEquals(JsonPrimitive("kotlin-callable-binding-identity-v1"), identity["schemaVersion"])
            assertEquals(JsonPrimitive(if (outgoing) "(I)I" else "()I"), identity.getValue("jvmIdentity").jsonObject["descriptor"])
            assertEquals(methodLocation, item.getValue("sourceNavigation").jsonObject["location"])
            val callFile = if (outgoing) source else other
            val callLine = if (outgoing) focus else entry
            val callName = if (outgoing) "helper" else "focus"
            val callRow = Files.readAllLines(callFile).indexOf(callLine)
            val columns = Regex("$callName\\(").findAll(callLine).map { it.range.first }.toList()
            val callDigest = sha(Files.readAllBytes(callFile))
            val sites = item.getValue("callSites").jsonArray
            assertEquals(2, sites.size)
            assertEquals(columns.size, sites.size)
            for ((site, column) in sites.zip(columns)) {
                val location = site.jsonObject
                assertEquals(JsonPrimitive(root.relativize(callFile).toString()), location["path"])
                assertEquals(JsonPrimitive(callDigest), location["contentSha256"])
                assertEquals(buildJsonObject {
                    put("start", position(column, callRow))
                    put("end", position(column + callName.length, callRow))
                }, location["range"])
            }
        }
    }

    @When("the daemon requests an upstream Java definition with {string} evidence")
    fun upstreamJavaDefinition(mode: String) {
        val draft = mode.startsWith("draft-")
        val case = mode.removePrefix("draft-")
        prepareSavedKotlinCycle()
        val runner = root.resolve("app/src/main/java/pkg/Runner.java")
        val mavenBridge = if (maven) Files.readString(runner) else null
        val (repository, duplicateArchive) = installScopedImportFixture()
        if (mavenBridge != null) Files.writeString(runner, mavenBridge)
        val javaPath = root.resolve("shared/src/main/java/workspace/shared/SourceWidget.java")
        val signature = "    public static int /* 😀 */ choose(int value) { return value + 1; }"
        val simple = "package workspace.shared;\npublic final class SourceWidget {\n$signature\n}\n"
        Files.writeString(javaPath, simple)
        if (case != "clean") {
            val outputs = Files.createDirectory(temp.resolve("upstream-definition-classes"))
            val javac = requireNotNull(ToolProvider.getSystemJavaCompiler())
            assertEquals(0, javac.run(null, null, null, "-d", outputs.toString(), javaPath.toString()))
            val entry = "workspace/shared/SourceWidget.class"
            if (case == "stale") {
                val deployed = root.resolve(if (maven) "shared/target/classes" else "shared/build/classes/java/main").resolve(entry)
                Files.createDirectories(deployed.parent)
                Files.copy(outputs.resolve(entry), deployed)
            } else {
                JarOutputStream(Files.newOutputStream(duplicateArchive)).use { jar ->
                    jar.putNextEntry(JarEntry(entry))
                    Files.copy(outputs.resolve(entry), jar)
                    jar.closeEntry()
                }
            }
            if (case == "stale") {
                Files.writeString(javaPath, simple.replace("\n}\n",
                    "\n    public static int choose(String value) { return value.length(); }\n}\n"))
            }
        }
        val kotlinPath = root.resolve(path)
        val existing = Files.readString(kotlinPath).trimEnd()
        val callLine = "fun upstream(): Int = ${if (draft) "/* 😀 */ " else ""}workspace.shared.SourceWidget.choose(7)"
        val contents = "$existing\n\n$callLine\n"
        if (!draft) Files.writeString(kotlinPath, contents)
        before = images()
        withSavedRefactoringDaemon(repository.toString()) { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val authority = start()
            val request = JsonObject(authority + buildJsonObject {
                put("requestId", "upstream-definition")
                put("kind", "definition")
                put("languageId", "kotlin")
                put("path", path)
                put("position", position(callLine.indexOf("choose"), contents.lines().indexOf(callLine)))
                if (draft) {
                    put("expectedDocumentVersion", 10)
                    put("expectedDocumentSha256", sha(contents.toByteArray(Charsets.UTF_8)))
                }
                put("sourceAuthority", buildJsonObject {
                    put("kind", if (draft) "immutable-editor-overlay" else "saved-snapshot")
                    if (draft) put("documents", buildJsonArray { add(buildJsonObject {
                        put("path", path); put("version", 10); put("content", contents)
                    }) })
                })
            })
            val response = call("intelligence.query", request)
            val flags = call("server.capabilities").getValue("methods").jsonArray
                .first { it.jsonObject["name"] == JsonPrimitive("intelligence.query") }.jsonObject.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), flags[if (draft) "kotlinDraftSavedUpstreamJavaDefinition"
                else "kotlinSavedUpstreamJavaDefinition"])
            if (case != "clean") {
                assertEquals(JsonPrimitive("refused"), response["status"], response.toString())
                val expected = if (case == "ambiguous") "kotlin.upstreamDefinitionAmbiguous" else "kotlin.upstreamDefinitionStale"
                assertEquals(JsonPrimitive(expected), response["error"]?.jsonObject?.get("code"))
                assertFalse("locations" in response)
                return@withSavedRefactoringDaemon
            }
            assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
            assertEquals(JsonPrimitive(if (draft) "upstream-java-saved" else "upstream-java-source"), response["definitionOrigin"])
            val relative = root.relativize(javaPath).toString()
            val column = signature.indexOf("choose")
            assertEquals(buildJsonObject {
                put("path", relative)
                put("range", buildJsonObject { put("start", position(column, 2)); put("end", position(column + 6, 2)) })
            }, response.getValue("locations").jsonArray.single())
            assertEquals(JsonPrimitive(sha(Files.readAllBytes(javaPath))),
                response.getValue("definitionContentSha256").jsonObject[relative])
            val identity = response.getValue("jvmIdentity").jsonObject
            assertEquals(JsonPrimitive("workspace.shared.SourceWidget"), identity["ownerBinaryName"])
            assertEquals(JsonPrimitive("choose"), identity["memberName"])
            assertEquals(JsonPrimitive("(I)I"), identity["descriptor"])
            if (draft) {
                val scope = response.getValue("draftMainDependencyScope").jsonObject
                assertEquals(JsonPrimitive(if (maven) "shared" else ":shared"), scope["ownerModuleId"])
                assertEquals(JsonPrimitive("main"), scope["ownerSourceSetId"])
                assertEquals(JsonPrimitive(if (maven) "app" else ":lib"), scope["consumerModuleId"])
                val overlay = response.getValue("sourceAuthority").jsonObject
                val document = overlay.getValue("documents").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive(path), document["path"])
                assertEquals(request["expectedDocumentVersion"], document["version"])
                assertEquals(request["expectedDocumentSha256"], document["contentSha256"])
                val stale = call("intelligence.query", JsonObject(request + ("expectedDocumentVersion" to JsonPrimitive(9))))
                assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), stale["error"]?.jsonObject?.get("code"))
                Files.walk(root).use { entries -> assertFalse(entries.anyMatch { it.toString().endsWith(".class") }) }
                return@withSavedRefactoringDaemon
            }
            val token = "fromJava"
            val kotlinRow = contents.lines().indexOfFirst { token in it }
            val local = call("intelligence.query", JsonObject(request + mapOf(
                "requestId" to JsonPrimitive("same-module-definition"),
                "position" to position(contents.lines()[kotlinRow].indexOf(token), kotlinRow),
            )))
            assertEquals(JsonPrimitive("ready"), local["status"], local.toString())
            assertEquals(JsonPrimitive("compiler"), local["evidence"])
            val bridgePath = if (maven) runner else root.resolve("lib/src/main/java/fixture/Helper.java")
            val bridgeRelative = root.relativize(bridgePath).toString()
            if (maven) {
                assertFalse("definitionOrigin" in local)
            } else {
                assertEquals(JsonPrimitive("local-java-saved"), local["definitionOrigin"])
                assertEquals(buildJsonObject {
                    put("kind", "callable")
                    put("ownerBinaryName", "fixture.Helper")
                    put("memberName", token)
                    put("descriptor", "()Ljava/lang/String;")
                }, local["jvmIdentity"])
                assertEquals(buildJsonObject { put(bridgeRelative, sha(Files.readAllBytes(bridgePath))) },
                    local["definitionContentSha256"])
            }
            val javaLines = Files.readAllLines(bridgePath)
            val javaRow = javaLines.indexOfFirst { "static String fromJava" in it }
            val javaColumn = javaLines[javaRow].indexOf(token)
            assertEquals(buildJsonObject {
                put("path", bridgeRelative)
                put("range", buildJsonObject {
                    put("start", position(javaColumn, javaRow)); put("end", position(javaColumn + token.length, javaRow))
                })
            }, local.getValue("locations").jsonArray.single())
            Files.walk(root).use { entries -> assertFalse(entries.anyMatch { it.toString().endsWith(".class") }) }
        }
    }

    private fun addKotlinProductionDependency(module: String) {
        val upstream = Files.createDirectories(root.resolve("upstream/src/main/kotlin/fixture/upstream"))
        Files.writeString(upstream.resolve("Messages.kt"),
            "package fixture.upstream\nfun message(): String = \"library\"\n")
        if (maven) {
            val reactor = root.resolve("pom.xml")
            Files.writeString(reactor, Files.readString(reactor).replace(
                "<module>app</module>", "<module>upstream</module><module>app</module>"))
            val descriptor = root.resolve("$module/pom.xml")
            val original = Files.readString(descriptor)
            Files.writeString(root.resolve("upstream/pom.xml"),
                original.replace("<artifactId>app</artifactId>", "<artifactId>upstream</artifactId>"))
            Files.writeString(descriptor, original.replace("</dependencies>",
                "<dependency><groupId>ide.mixed</groupId><artifactId>upstream</artifactId>" +
                    "<version>1.0</version></dependency></dependencies>"))
        } else {
            Files.writeString(root.resolve("settings.gradle"), "\ninclude 'upstream'\n", StandardOpenOption.APPEND)
            val script = root.resolve("$module/build.gradle")
            Files.copy(script, root.resolve("upstream/build.gradle"))
            Files.writeString(script, "\ndependencies { implementation project(':upstream') }\n", StandardOpenOption.APPEND)
        }
    }

    @When("the daemon navigates a Kotlin production draft with an evaluated production dependency")
    fun kotlinDraftNavigationWithProductionDependency() {
        prepareSavedKotlinCycle()
        addKotlinProductionDependency(if (maven) "app" else "lib")
        val owner = root.resolve(path).parent
        val pkg = Files.readAllLines(root.resolve(path)).first()
        val target = owner.resolve("Values.kt")
        val caller = owner.resolve("Caller.kt")
        val saved = "$pkg\ninternal class Values { internal fun /* 😀 */ count() = fixture.upstream.message() }\n"
        val local = "$pkg\ninternal val selected = /* 😀 */ Values().count()\n"
        Files.writeString(target, saved)
        Files.writeString(caller, local)
        val targetPath = root.relativize(target).joinToString("/")
        val callerPath = root.relativize(caller).joinToString("/")
        val draft = "\n$saved"
        val column = saved.lines()[1].indexOf("count")
        val selected = local.lines()[1].indexOf("count")
        fun document(file: String, content: String) = buildJsonObject {
            put("path", file); put("version", 7); put("content", content)
        }
        fun site(file: String, line: Int, start: Int) = buildJsonObject {
            put("path", file)
            put("range", buildJsonObject {
                put("start", position(start, line))
                put("end", position(start + "count".length, line))
            })
        }
        before = images()
        withSavedRefactoringDaemon { daemon, start ->
            val authority = start()
            for (kind in listOf("definition", "references")) {
                val result = daemon.dispatch("intelligence.query", JsonObject(authority + buildJsonObject {
                    put("requestId", "workspace-draft-$kind")
                    put("kind", kind); put("languageId", "kotlin"); put("path", callerPath)
                    put("expectedDocumentVersion", 7)
                    put("expectedDocumentSha256", sha(local.toByteArray(Charsets.UTF_8)))
                    put("position", position(selected, 1))
                    put("sourceAuthority", buildJsonObject {
                        put("kind", "immutable-editor-overlay")
                        put("documents", buildJsonArray { add(document(callerPath, local)); add(document(targetPath, draft)) })
                    })
                })).jsonObject
                assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                val destination = site(targetPath, 2, column)
                if (kind == "definition") {
                    assertEquals(JsonPrimitive("same-source-set-kotlin-draft"), result["definitionOrigin"])
                    assertEquals(JsonPrimitive("count"), result["sourceName"])
                    assertEquals(JsonPrimitive("()Ljava/lang/String;"), result["jvmIdentity"]?.jsonObject?.get("descriptor"))
                    assertEquals(destination, result.getValue("locations").jsonArray.single())
                } else {
                    assertEquals(listOf(site(callerPath, 1, selected), destination), result.getValue("references").jsonArray.toList())
                    assertEquals(JsonPrimitive(false), result["complete"])
                }
            }
        }
    }

    @When("the daemon qualifies saved Kotlin TEST reads with {string} evidence")
    fun savedKotlinTestReads(case: String) {
        when (case) {
            "main-draft-member-references" -> return verifyMainDraftReferences(DraftReferenceTarget.MEMBER)
            "main-draft-companion-references" -> return verifyMainDraftReferences(DraftReferenceTarget.COMPANION)
            "main-draft-jvm-static-companion-references" -> return verifyMainDraftReferences(DraftReferenceTarget.JVM_STATIC_COMPANION)
            "main-saved-java-jvmstatic-definition" -> return verifySavedJavaJvmStaticDefinition()
            "main-saved-static-references-cold", "main-saved-static-references-warm" ->
                return verifySavedJavaJvmStaticDefinition(referenceMode = case.removePrefix("main-saved-static-references-"))
            "main-draft-static-references-cold", "main-draft-static-references-warm" ->
                return verifySavedJavaJvmStaticDefinition(
                    referenceMode = case.removePrefix("main-draft-static-references-"), draftReferences = true,
                )
            "java-draft-static-references-cold", "java-draft-static-references-warm" ->
                return verifySavedJavaJvmStaticDefinition(
                    referenceMode = case.removePrefix("java-draft-static-references-"), javaDraftReferences = true,
                )
            "kotlin-saved-java-draft-refs-cold", "kotlin-saved-java-draft-refs-warm" ->
                return verifySavedJavaJvmStaticDefinition(
                    referenceMode = case.removePrefix("kotlin-saved-java-draft-refs-"),
                    javaDraftReferences = true, savedKotlinCursor = true,
                )
            "kotlin-java-draft-refs-cold", "kotlin-java-draft-refs-warm" ->
                return verifySavedJavaJvmStaticDefinition(
                    referenceMode = case.removePrefix("kotlin-java-draft-refs-"),
                    javaDraftReferences = true, savedKotlinCursor = true, mixedKotlinJavaDraft = true,
                )
            "java-kotlin-mixed-refs-cold", "java-kotlin-mixed-refs-warm" ->
                return verifySavedJavaJvmStaticDefinition(
                    referenceMode = case.removePrefix("java-kotlin-mixed-refs-"),
                    javaDraftReferences = true, javaMixedCursor = true,
                )
            "java-kotlin-mixed-definition-cold", "java-kotlin-mixed-definition-warm" ->
                return verifySavedJavaJvmStaticDefinition(
                    referenceMode = case.removePrefix("java-kotlin-mixed-definition-"),
                    javaDraftReferences = true, javaMixedCursor = true, javaMixedDefinition = true,
                )
            "main-java-draft-jvmstatic-definition" -> return verifySavedJavaJvmStaticDefinition(draftMode = true)
            "kotlin-java-overlay-definition-cold", "kotlin-java-overlay-definition-warm" ->
                return verifyKotlinJavaOverlayDefinition(warm = case.endsWith("-warm"))
            "kotlin-java-overlay-references-cold", "kotlin-java-overlay-references-warm" ->
                return verifyKotlinJavaOverlayDefinition(warm = case.endsWith("-warm"), findUsages = true)
            "kotlin-java-navigation-dependency-cold", "kotlin-java-navigation-dependency-warm" ->
                return verifyKotlinJavaOverlayDefinition(
                    warm = case.endsWith("-warm"), findUsages = true, productionDependency = true,
                )
            "java-local-method-references-cold", "java-local-method-references-warm" ->
                return verifyJavaLocalMethodReferences(warm = case.endsWith("-warm"))
            "saved-java-local-method-references-cold", "saved-java-local-method-references-warm" ->
                return verifyJavaLocalMethodReferences(warm = case.endsWith("-warm"), savedSources = true)
            "kotlin-saved-java-navigation-dependency-cold", "kotlin-saved-java-navigation-dependency-warm" ->
                return verifyJavaLocalMethodReferences(
                    warm = case.endsWith("-warm"), savedSources = true, productionDependency = true, kotlinNavigationOnly = true,
                )
            "java-local-method-dependency-cold", "java-local-method-dependency-warm",
            "saved-java-local-method-dependency-cold", "saved-java-local-method-dependency-warm" ->
                return verifyJavaLocalMethodReferences(
                    warm = case.endsWith("-warm"), savedSources = case.startsWith("saved-"), productionDependency = true,
                )
        }
        val mainDiagnostics = case.startsWith("main-") && case != "main-unproven"
        val testReferences = case.startsWith("test-references-")
        val internalReferences = case.startsWith("test-references-internal-")
        val kotlinOnlyMain = "-kotlin-only-" in case
        val productionDependency = "-production-dependency-" in case
        val referencesFromTest = case.startsWith("test-references-internal-anchor-")
        val friendDefinition = case.startsWith("test-diagnostics-friend-definition")
        val unicode = case.endsWith("-unicode") && (internalReferences || friendDefinition)
        val ownedReferences = case.startsWith("test-owned-references-")
        val testDraftReferences = case.startsWith("test-draft-references-")
        val testDraftTypeReferences = case.startsWith("test-draft-type-references-")
        val testDraftCallHierarchy = case.startsWith("test-draft-call-hierarchy-")
        val testDraftHierarchy = case.startsWith("test-draft-type-hierarchy-")
        val testDraftStructure = testDraftHierarchy || case.startsWith("test-draft-implementations-")
        val testEditor = case.startsWith("editor-test-")
        val testDraftMainJavaDefinition = case.startsWith("test-draft-main-java-definition-")
        val draftDefinition = when {
            case.startsWith("test-draft-saved-definition-") -> DraftDefinitionCase.SAVED
            case.startsWith("test-draft-member-definition-") -> DraftDefinitionCase.MEMBER
            case.startsWith("test-draft-type-definition-") -> DraftDefinitionCase.TYPE
            case.startsWith("test-draft-constructor-property-definition-") -> DraftDefinitionCase.CONSTRUCTOR_PROPERTY
            case.startsWith("test-draft-read-write-constructor-property-definition-") -> DraftDefinitionCase.READ_WRITE_CONSTRUCTOR_PROPERTY
            case.startsWith("test-draft-read-write-property-definition-") -> DraftDefinitionCase.READ_WRITE_PROPERTY
            case.startsWith("test-draft-mutable-constructor-property-definition-") -> DraftDefinitionCase.MUTABLE_CONSTRUCTOR_PROPERTY
            case.startsWith("test-draft-mutable-top-level-property-definition-") -> DraftDefinitionCase.MUTABLE_TOP_LEVEL_PROPERTY
            case.startsWith("test-draft-mutable-property-definition-") -> DraftDefinitionCase.MUTABLE_PROPERTY
            case.startsWith("test-draft-member-property-definition-") -> DraftDefinitionCase.MEMBER_PROPERTY
            case.startsWith("test-draft-property-definition-") -> DraftDefinitionCase.PROPERTY
            case.startsWith("test-draft-definition-") -> DraftDefinitionCase.DRAFT
            else -> null
        }
        val testDraftDiagnostics = case.startsWith("test-diagnostics")
        val friendDiagnostics = case.startsWith("test-diagnostics-friend")
        val multiDraft = case.startsWith("multi-")
        val companionDraft = case.startsWith("companion-test")
        val inferredOpen = case.startsWith("inferred-open-test")
        val testRename = case.startsWith("test-rename-")
        val memberFunctionTestRename = case.startsWith("test-rename-member-function-")
        val extensionFunctionTestRename = case.startsWith("test-rename-extension-")
        val lexicalTestRename = case.startsWith("test-rename-lexical-")
        val propertyTestRename = case.startsWith("test-rename-property-")
        val propertyCase = when {
            case.startsWith("test-rename-property-compound-") -> PropertyRenameForm.TOP_LEVEL_COMPOUND
            case.startsWith("test-rename-property-member-compound-") -> PropertyRenameForm.MEMBER_COMPOUND
            case.startsWith("test-rename-property-member-") -> PropertyRenameForm.MEMBER
            case.startsWith("test-rename-property-constructor-rmw-") -> PropertyRenameForm.CONSTRUCTOR_COMPOUND
            case.startsWith("test-rename-property-constructor-") -> PropertyRenameForm.CONSTRUCTOR
            else -> PropertyRenameForm.TOP_LEVEL
        }
        val testDelete = case.startsWith("test-delete-")
        val testReorder = case.startsWith("test-reorder-")
        val testAdd = case.startsWith("test-add-")
        val testRemove = case.startsWith("test-remove-")
        val testWiden = case.startsWith("test-widen-")
        val testOrganize = case.startsWith("test-organize-")
        val testFormat = case.startsWith("test-format-")
        val extractMethod = case.startsWith("test-extract-method-")
        val testMethod = extractMethod || case.startsWith("test-inline-method-")
        val extract = case.startsWith("test-extract-") && !testMethod
        val localInitializer = !testMethod && (extract || case.startsWith("test-inline-"))
        val testNavigation = case.startsWith("test-navigation-")
        val testImport = case.startsWith("test-import-")
        val ambiguousImport = case == "test-import-ambiguous"
        val hiddenJdkImport = case == "test-import-jdk-hidden"
        val exportedJdkImport = case == "test-import-jdk-exported"
        val withoutOutputs = mainDiagnostics || multiDraft || companionDraft && !case.endsWith("-warm") ||
            (draftDefinition != null || testDraftMainJavaDefinition || testDraftReferences || testDraftTypeReferences || testDraftStructure || testDraftCallHierarchy) && case.endsWith("-cold") ||
            inferredOpen || testDraftDiagnostics || internalReferences || case in setOf("source-only", "main-unproven", "test-references-cold",
            "test-owned-references-cold", "test-owned-references-bad", "editor-test-cold", "test-import-cold", "test-import-ambiguous",
            "test-import-jdk-hidden", "test-import-jdk-exported", "test-navigation-cold", "test-navigation-refused")
        if (withoutOutputs || (testRename || testDelete || testOrganize || testFormat || localInitializer || testMethod || testReorder || testAdd || testRemove || testWiden) && !case.endsWith("-warm")) {
            prepareSavedKotlinCycle(javaBroken = case == "main-incoherent-java")
        }
        val module = if (maven) "app" else "lib"
        val namespace = if (maven) "pkg" else "fixture"
        val owner = if (maven) "Runner" else "Helper"
        if (kotlinOnlyMain) {
            Files.delete(root.resolve("$module/src/main/java/$namespace/$owner.java"))
            val message = if (productionDependency) "fixture.upstream.message()" else "\"production\""
            Files.writeString(root.resolve("$module/src/main/kotlin/$namespace/Greeter.kt"),
                "package $namespace\nobject Greeter { @JvmStatic fun message(): String = $message }\n")
            Files.walk(root.resolve("$module/src/main")).use { paths ->
                assertFalse(paths.anyMatch { it.toString().endsWith(".java") })
            }
        }
        if (productionDependency) addKotlinProductionDependency(module)
        val dependencySource = Files.writeString(temp.resolve("TestOnly.java"),
            "package fixture.testonly; public final class TestOnly { public static String token() { return \"test\"; } }")
        val classes = Files.createDirectory(temp.resolve("dependency-classes"))
        val inputs = mutableListOf(dependencySource.toString())
        if (testImport) {
            val unique = temp.resolve("FixtureTestScopeType.java")
            Files.writeString(unique, "package fixture.testonly; public final class FixtureTestScopeType {}")
            inputs += unique.toString()
        }
        if (hiddenJdkImport) {
            val exported = temp.resolve("StringUtils.java")
            Files.writeString(exported, "package org.apache.commons.lang3; public final class StringUtils {}")
            inputs += exported.toString()
        }
        if (ambiguousImport) {
            val other = Files.createDirectories(temp.resolve("ambiguous-import")).resolve("FixtureTestScopeType.java")
            Files.writeString(other, "package fixture.alternative; public final class FixtureTestScopeType {}")
            inputs += other.toString()
        }
        assertEquals(0, requireNotNull(ToolProvider.getSystemJavaCompiler())
            .run(null, null, null, "-d", classes.toString(), *inputs.toTypedArray()))
        val repository = if (maven) {
            val target = Files.createDirectory(temp.resolve("test-maven-repository"))
            val offline = Path.of(setting("MAVEN_REPOSITORY"))
            Files.walk(offline).use { entries ->
                entries.filter(Files::isRegularFile).forEach { source ->
                    val copy = target.resolve(offline.relativize(source))
                    Files.createDirectories(copy.parent)
                    Files.copy(source, copy)
                }
            }
            target
        } else null
        val artifact = repository?.let {
            val directory = Files.createDirectories(it.resolve("fixture/testonly/test-only/1"))
            val coordinates = "<groupId>fixture.testonly</groupId><artifactId>test-only</artifactId><version>1</version>"
            Files.writeString(directory.resolve("test-only-1.pom"), "<project><modelVersion>4.0.0</modelVersion>$coordinates</project>")
            val descriptor = root.resolve("$module/pom.xml")
            val testExecution = """
                <execution><id>kotlin-test</id><phase>process-test-sources</phase>
                <goals><goal>test-compile</goal></goals><configuration><sourceDirs>
                <sourceDir>${'$'}{project.basedir}/src/test/kotlin</sourceDir>
                </sourceDirs></configuration></execution>
            """.trimIndent()
            Files.writeString(descriptor, Files.readString(descriptor)
                .replace("</dependencies>", "<dependency>$coordinates<scope>test</scope></dependency></dependencies>")
                .replace("</executions>", "$testExecution</executions>"))
            directory.resolve("test-only-1.jar")
        } ?: temp.resolve("test-only.jar").also { jar ->
            Files.writeString(root.resolve("$module/build.gradle"),
                "\ndependencies { testImplementation files(${JsonPrimitive(jar.toString())}) }\n", StandardOpenOption.APPEND)
        }
        JarOutputStream(Files.newOutputStream(artifact)).use { jar ->
            val entries = listOfNotNull(
                "fixture/testonly/TestOnly.class",
                "fixture/testonly/FixtureTestScopeType.class".takeIf { testImport },
                "fixture/alternative/FixtureTestScopeType.class".takeIf { ambiguousImport },
                "org/apache/commons/lang3/StringUtils.class".takeIf { hiddenJdkImport },
            )
            for (entry in entries) {
                jar.putNextEntry(JarEntry(entry))
                Files.copy(classes.resolve(entry), jar)
                jar.closeEntry()
            }
        }
        if (case == "main-unproven") {
            val java = root.resolve("$module/src/main/java/$namespace/$owner.java")
            val source = Files.readString(java).trimEnd()
            Files.writeString(java, source.dropLast(1) +
                " public static String invalid() { return fixture.testonly.TestOnly.token(); } }\n")
        }
        val testPath = "$module/src/test/kotlin/$namespace/Probe.kt"
        val mainJavaDefinitionPath = if (testDraftMainJavaDefinition)
            prepareTestMainJavaDefinitionSource(module, namespace, warm = !withoutOutputs) else null
        Files.createDirectories(root.resolve(testPath).parent)
        val line = "fun fromTest(): String = /* 😀 */ $owner.fromJava() + Greeter.message() + fixture.testonly.TestOnly.token()"
        Files.writeString(root.resolve(testPath), "package $namespace\n$line\n")
        val mainPath = "$module/src/main/kotlin/$namespace"
        val mainCaller = "$mainPath/MainCaller.kt"
        val mainCallLine = "fun fromMain(): String = Greeter.message()"
        val testCallLine = "fun fromTestReference(): String = /* 😀 */ Greeter.message() + Shadow.message() + fixture.testonly.TestOnly.token()"
        if (testReferences) {
            Files.writeString(root.resolve(mainCaller), "package $namespace\n$mainCallLine\n")
            Files.writeString(root.resolve(testPath), "package $namespace\n$testCallLine\nobject Shadow { fun message() = \"shadow\" }\n")
        }
        val friendClass = if (unicode) "ValeurÉ" else "FriendCounter"
        val friendMethod = if (unicode) "mesuré" else "offset"
        val friendProperty = if (unicode) "préférence" else "adjustment"
        val friendIsProperty = if (unicode) "isé" else "isReady"
        val friendGetterDecoy = if (unicode) "getIsé" else "getIsReady"
        val friendPath = "$mainPath/${friendClass}.kt"
        val friendDeclarations = listOf("package $namespace",
            "internal class ${friendClass} { internal fun ${friendMethod}(): Int = 1; internal fun ${friendMethod}(peer: String): Int = peer.length }",
            "internal val ${friendProperty}: Int = 2",
            "internal val ${friendIsProperty}: Int = 4",
            "internal fun ${friendGetterDecoy}(): Int = 5")
        val friendCalls = "internal fun testFriend(): Int = /* 😀 */ ${friendClass}().${friendMethod}() + ${friendProperty} + ${friendIsProperty} + ${friendGetterDecoy}() + PeerCounter().${friendMethod}()"
        val friendType = "internal fun preserveType(counter: ${friendClass}): Int = counter.${friendMethod}(\"x\")"
        val friendConstructorReference = "internal val create: () -> ${friendClass} = /* 😀 */ ::${friendClass}"
        val friendReceiver = "private val receiver = ${friendClass}()"
        val friendMethodReference = "private val bound: () -> Int = /* 😀 */ receiver::${friendMethod}"
        val friendOverloadReference = "private val overload: (String) -> Int = receiver::${friendMethod}"
        val friendPropertyReference = "private val property: () -> Int = /* 😀 */ ::${friendProperty}"
        val friendIsReference = "private val isProperty: () -> Int = /* 😀 */ ::${friendIsProperty}"
        val mainFriendUse = "fun mainFriendUse(): Int = ${friendClass}().${friendMethod}() + ${friendProperty} + ${friendIsProperty}"
        if (internalReferences) {
            val declarations = if (referencesFromTest) friendDeclarations + mainFriendUse else friendDeclarations
            Files.writeString(root.resolve(friendPath), declarations.joinToString("\n", postfix = "\n"))
            Files.writeString(root.resolve(testPath), listOf("package $namespace", friendCalls, friendType,
                "private class PeerCounter { fun ${friendMethod}(): Int = 3 }",
                "fun testDependency(): String = fixture.testonly.TestOnly.token()", friendConstructorReference,
                friendReceiver, friendMethodReference, friendOverloadReference, friendPropertyReference, friendIsReference,
                "private val decoy: () -> Int = ::${friendGetterDecoy}").joinToString("\n", postfix = "\n"))
        }
        val ownedDeclaration = "fun lookupValue(): String = Greeter.message() + fixture.testonly.TestOnly.token()"
        val ownedUse = "fun savedTestCaller(): String = /* 😀 */ lookupValue() + Other.lookupValue()"
        val testCaller = "$module/src/test/kotlin/$namespace/Caller.kt"
        if (ownedReferences) {
            Files.writeString(root.resolve(testPath), "package $namespace\n$ownedDeclaration\n")
            val bad = if (case.endsWith("-bad")) "\nval badTest: Int = \"bad\"\n" else ""
            Files.writeString(root.resolve(testCaller), "package $namespace\n$ownedUse\nobject Other { fun lookupValue() = \"other\" }\n$bad")
            Files.writeString(root.resolve(mainCaller),
                "package $namespace\nobject MainPeer { fun lookupValue() = \"main\" }\nfun mainPeer() = MainPeer.lookupValue()\n")
        }
        val navigationLines = listOf("package $namespace", "interface BasePort", "interface Port : BasePort",
            "interface EmptyPort", "fun chosen(value: Port): Port = value", line)
        val implementations = listOf("package $namespace", "open class /* 😀 */ TestImpl : Port",
            "class IndirectTestImpl : TestImpl()")
        val navigationDest = "$module/src/test/kotlin/$namespace/Implementations.kt"
        if (testNavigation) {
            val broken = if (case.endsWith("-refused")) "val broken: Int = \"bad\"\n" else ""
            Files.writeString(root.resolve(testPath), navigationLines.joinToString("\n", postfix = "\n") + broken)
            Files.writeString(root.resolve(navigationDest), implementations.joinToString("\n", postfix = "\n"))
            Files.writeString(root.resolve(mainCaller), "package decoy\ninterface Port\nclass MainCandidate : Port\n")
        }
        val renameLines = listOf("package $namespace",
            "private fun ownedSeed(): String = Greeter.message() + fixture.testonly.TestOnly.token()",
            "private object Peer { fun ownedSeed(): String = \"same-name\" }",
            "fun callTest(): String = /* 😀 */ ownedSeed() + Peer.ownedSeed()")
        if (extensionFunctionTestRename) {
            writePrivateExtensionFixture(root.resolve(testPath), "package $namespace",
                "fun testScopeEvidence() = fixture.testonly.TestOnly.token()")
            Files.writeString(root.resolve(mainCaller),
                "package $namespace\nprivate fun String.renderScore(value: Int) = value\nfun sameMain() = \"main\".renderScore(7)\n")
            Files.writeString(root.resolve(testPath).resolveSibling("SeparateTest.kt"),
                "package $namespace\nprivate fun String.renderScore(value: Int) = value\nfun sameTest() = \"test\".renderScore(7)\n")
        } else if (memberFunctionTestRename) {
            writePrivateMemberFunctionFixture(root.resolve(testPath), "package $namespace",
                "fun testScopeEvidence() = fixture.testonly.TestOnly.token()")
            Files.writeString(root.resolve(mainCaller), "package $namespace\nclass MainMemberPeer { fun calculate(value: Int) = value }\n")
        } else if (propertyTestRename) {
            writePrivatePropertyRenameFixture(root.resolve(testPath), "package $namespace", "fixture.testonly.TestOnly.token().length + Greeter.message().length", propertyCase)
            Files.writeString(root.resolve(mainCaller), "package $namespace\nprivate val renameSeed = 11\nfun mainDecoy() = renameSeed\n")
            Files.writeString(root.resolve(testPath).resolveSibling("SeparateTest.kt"),
                "package $namespace\nprivate var renameCounter = 40\nfun testDecoy() = renameCounter\n")
        } else if (lexicalTestRename) {
            Files.writeString(root.resolve(testPath), """
                package $namespace
                private fun ownedLexical(lexicalTestParameter: Int): Int = lexicalTestParameter + Greeter.message().length
                fun callLexical(): Int = /* 😀 */ ownedLexical(lexicalTestParameter = 1)
                fun sampleLexical(): Int {
                    val lexicalTestVal = fixture.testonly.TestOnly.token().length
                    var lexicalTestCounter = 2
                    lexicalTestCounter = lexicalTestCounter + 1
                    return lexicalTestVal + lexicalTestCounter
                }
            """.trimIndent() + "\n")
            for ((homonym, function) in listOf(mainCaller to "lexicalMainDecoy",
                root.resolve(testPath).resolveSibling("SeparateTest.kt").let(root::relativize).toString() to "lexicalTestDecoy")) {
                Files.writeString(root.resolve(homonym), """
                    package $namespace
                    private fun $function(lexicalTestParameter: Int): Int {
                        val lexicalTestVal = lexicalTestParameter
                        var lexicalTestCounter = 2
                        lexicalTestCounter = lexicalTestCounter + 1
                        return lexicalTestVal + lexicalTestCounter
                    }
                """.trimIndent() + "\n")
            }
        } else if (testRename) {
            val opaque = if (case.endsWith("-opaque")) "private val opaque = ::ownedSeed\n" else ""
            Files.writeString(root.resolve(testPath), renameLines.joinToString("\n", postfix = "\n") + opaque)
            Files.writeString(root.resolve(testPath).resolveSibling("SeparateTest.kt"),
                "package $namespace\nprivate fun ownedSeed() = \"other-test\"\nfun callOtherTest() = ownedSeed()\n")
            Files.writeString(root.resolve(mainCaller),
                "package $namespace\nprivate fun ownedSeed() = \"main\"\nfun callMain() = ownedSeed()\n")
        }
        val propertyDelete = case.startsWith("test-delete-property-")
        val unused = when {
            propertyDelete -> "private var ownedUnused: Int = 40 + 2"
            case.startsWith("test-delete-recursive-") ->
                "private fun ownedUnused(n: Int): String = if (n == 0) Greeter.message() else ownedUnused(n - 1)"
            else -> "private fun ownedUnused(): String = Greeter.message() + fixture.testonly.TestOnly.token()"
        }
        if (testDelete) {
            val uses = if (case.endsWith("-referenced")) """
                private fun ownedCalled(): String = Greeter.message()
                fun direct() = ownedCalled()
                private fun ownedReferenced(): String = Greeter.message()
                private val callback = ::ownedReferenced
            """.trimIndent() + "\n" else ""
            Files.writeString(root.resolve(testPath), "package $namespace\n$unused\n$line\n$uses")
            Files.writeString(root.resolve(testPath).resolveSibling("SeparateTest.kt"),
                "package $namespace\nprivate fun ownedUnused() = \"test-peer\"\nfun callOther() = ownedUnused()\n")
            Files.writeString(root.resolve(mainCaller),
                "package $namespace\nprivate fun ownedUnused() = \"main\"\nfun callMain() = ownedUnused()\n")
        }
        val aliases = listOf("import $namespace.$owner as MainBridge", "import fixture.testonly.TestOnly as TestDependency")
        val testBody = "fun fromTest(): String = MainBridge.fromJava() + TestDependency.token() + Instant.EPOCH.toString()"
        val organized = "package $namespace\n\n${aliases.sorted().joinToString("\n")}\n\nimport java.time.Instant\n\n$testBody\n"
        if (testOrganize) {
            Files.writeString(root.resolve(".editorconfig"), "root = true\n\n[*.kt]\nij_kotlin_imports_layout = ^,java.time.**,*\n")
            Files.writeString(root.resolve(testPath), "package $namespace\n\nimport java.time.Instant\nimport java.util.UUID\n" +
                aliases.joinToString("\n") + "\n\n$testBody\n")
        }
        val formatStyle = root.resolve(".editorconfig")
        val formatted = if (testFormat) {
            val indentSize = if (maven) 2 else 4
            val indent = " ".repeat(indentSize)
            val lineIndent = indent + indent
            val comment = "// Keep  this comment."
            val raw = "\"\"\"left\n        literal  spacing\n  right\"\"\""
            val header = "package $namespace\n\nimport fixture.testonly.TestOnly as TestDependency\n\n"
            val expression = "$owner.fromJava() + TestDependency.token() + value"
            Files.writeString(formatStyle,
                "root = true\n\n[*.kt]\nindent_style = space\nindent_size = $indentSize\nend_of_line = lf\n")
            Files.writeString(root.resolve(testPath), header + "object Probe{\nfun fromTest(): String{\n    $comment\n" +
                "      val value= $raw\n return $expression\n}\n}\n")
            header + "object Probe {\n${indent}fun fromTest(): String {\n$lineIndent$comment\n" +
                "${lineIndent}val value = $raw\n${lineIndent}return $expression\n$indent}\n}\n"
        } else null
        val initializer = if (extract) "    val result = /* 😀 */ (2 + 3) * probe() + next()"
            else "    val result = /* 😀 */ local * probe() + next()"
        val declaration = "    val local = 2 + 3"
        if (localInitializer) {
            val original = buildString {
                appendLine("package $namespace")
                appendLine()
                appendLine("import fixture.testonly.TestOnly as TestDependency")
                appendLine()
                appendLine("private var trace = 0")
                appendLine("private fun probe(): Int { trace = trace * 10 + 4; return 4 }")
                appendLine("private fun next(): Int { trace = trace * 10 + 2; return 2 }")
                appendLine("fun calculate(): Int {")
                if (!extract) appendLine(declaration)
                appendLine(initializer)
                appendLine("    check($owner.fromJava().isNotEmpty() && TestDependency.token() == \"test\")")
                if (!extract) {
                    appendLine("    val display = \"value=${'$'}local\"")
                    appendLine("    return if (display == \"value=5\") result * 100 + trace else local")
                } else appendLine("    return result * 100 + trace")
                appendLine("}")
                if (!extract && case.endsWith("-refused")) {
                    appendLine("fun unusedValue(): Int {\n    val unused = 2 + 3\n    return 42\n}")
                    appendLine("fun observable(): Int {\n    val effected = probe()\n    val result = effected * next()\n    return result\n}")
                }
            }
            Files.writeString(root.resolve(testPath), original)
        }
        val extractInputs = case.startsWith("test-extract-method-inputs-")
        val inlineInputs = case.startsWith("test-inline-method-inputs-")
        val helper = when {
            extractInputs -> "private fun seed(first: Int, unused: Int, last: Int): Int = last * first + first + 12"
            inlineInputs -> parameterizedInlineHelper
            else -> "private fun seed(): Int = 40 + 2"
        }
        val caller = when {
            maven && case == "test-inline-method-refused" -> "    return 42"
            extractInputs -> "    return /* 😀 */ seed(last = 2, first = 10, unused = 99)"
            inlineInputs -> "    return /* 😀 */ $allInlineCalls"
            else -> "    return /* 😀 */ seed()"
        }
        if (testMethod) {
            Files.writeString(root.resolve(testPath), buildString {
                appendLine("package $namespace")
                appendLine()
                appendLine("import fixture.testonly.TestOnly as TestDependency")
                appendLine()
                appendLine(helper)
                if (inlineInputs) append(inlineProbe)
                appendLine()
                appendLine("fun answer(): Int {")
                appendLine("    check($owner.fromJava().isNotEmpty() && TestDependency.token() == \"test\")")
                appendLine(caller)
                appendLine("}")
                appendLine("private fun existing(): Int = 1")
                if (!maven && case == "test-inline-method-refused") {
                    appendLine("val reference = ::seed")
                }
            })
            if (case.endsWith("-other-file")) {
                Files.writeString(root.resolve(testPath).resolveSibling("Peer.kt"),
                    "package $namespace\nprivate fun seed(): Int = 7\nval reference = ::seed\n")
            }
        }
        if (testReorder) Files.writeString(root.resolve(testPath), reorderFixture("package $namespace", case, owner))
        if (testAdd) Files.writeString(root.resolve(testPath), additionFixture("package $namespace", case, owner))
        if (testRemove) Files.writeString(root.resolve(testPath), removalFixture("package $namespace", case, owner))
        if (testWiden) Files.writeString(root.resolve(testPath), wideningFixture("package $namespace", case, owner))
        if (testDraftDiagnostics) Files.writeString(root.resolve(testPath),
            "package $namespace\nimport fixture.testonly.TestOnly\nval draftLabel: String = /* 😀 */ TestOnly.token()\n")
        if (friendDiagnostics) {
            Files.writeString(root.resolve("$mainPath/${friendClass}.kt"),
                "package $namespace\ninternal class ${friendClass} { internal fun ${friendMethod}(): Int = 1 }\n" +
                    "internal val ${friendProperty}: Int = 2\n")
            Files.writeString(root.resolve(testPath),
                "fun useInternal(): Int = ${friendClass}().${friendMethod}() + ${friendProperty}\n" +
                    "internal val factory: () -> ${friendClass} = /* 😀 */ ::${friendClass}\n" +
                    "private val receiver = ${friendClass}()\n" +
                    "private val methodReference: () -> Int = /* 😀 */ receiver::${friendMethod}\n" +
                    "private val propertyReference: () -> Int = /* 😀 */ ::${friendProperty}\n", StandardOpenOption.APPEND)
        }
        val draftFiles = if (multiDraft) {
            val testRoot = root.resolve(testPath).parent
            val mainRoot = root.resolve(mainPath)
            val selected = if (case.startsWith("multi-test")) testRoot else mainRoot
            val declaration = if (!case.endsWith("-scope")) selected else if (selected == testRoot) mainRoot else testRoot
            prepareDraftDocuments(declaration, selected, "package $namespace")
        } else null
        val companionFiles = if (companionDraft || inferredOpen) {
            val testRoot = root.resolve(testPath).parent
            prepareDraftDocuments(testRoot, testRoot, "package $namespace")
        } else null
        val definitionFiles = if (draftDefinition != null) {
            val testRoot = root.resolve(testPath).parent
            prepareDraftDocuments(testRoot, testRoot, "package $namespace").also { files ->
                prepareDefinitionSource(files.first, "package $namespace", draftDefinition,
                    " + fixture.testonly.TestOnly.token() + $owner.fromJava()")
            }
        } else null
        val testDraftPropertyReferences = when {
            case.startsWith("test-draft-references-constructor-property-") -> DraftReferenceTarget.CONSTRUCTOR_PROPERTY
            case.startsWith("test-draft-references-read-write-constructor-property-") -> DraftReferenceTarget.READ_WRITE_CONSTRUCTOR_PROPERTY
            case.startsWith("test-draft-references-read-write-property-") -> DraftReferenceTarget.READ_WRITE_PROPERTY
            case.startsWith("test-draft-references-mutable-constructor-property-") -> DraftReferenceTarget.MUTABLE_CONSTRUCTOR_PROPERTY
            case.startsWith("test-draft-references-mutable-top-level-property-") -> DraftReferenceTarget.MUTABLE_TOP_LEVEL_PROPERTY
            case.startsWith("test-draft-references-mutable-property-") -> DraftReferenceTarget.MUTABLE_PROPERTY
            case.startsWith("test-draft-references-member-property-") -> DraftReferenceTarget.MEMBER_PROPERTY
            case.startsWith("test-draft-references-property-") -> DraftReferenceTarget.PROPERTY
            else -> null
        }
        val verifyDraftReferences = if (testDraftReferences) prepareDraftReferences(
            root.resolve(testPath), "value + fixture.testonly.TestOnly.token().length + $owner.fromJava().length",
            testEvidence = if (withoutOutputs) "saved-main-source-classes" else "attested-main-output",
            outsideScope = root.resolve("$mainPath/Greeter.kt"),
            target = when {
                testDraftPropertyReferences != null -> testDraftPropertyReferences
                case.startsWith("test-draft-references-companion-") -> DraftReferenceTarget.COMPANION
                case.startsWith("test-draft-references-member-") -> DraftReferenceTarget.MEMBER
                else -> DraftReferenceTarget.FUNCTION
            },
            testProbe = if (testDraftPropertyReferences != null) {
                "val testProof = fixture.testonly.TestOnly.token() + $owner.fromJava()\n"
            } else "",
        ) else null
        val verifyDraftTypeReferences = if (testDraftTypeReferences) prepareDraftTypeReferences(
            root.resolve(testPath),
            testEvidence = if (withoutOutputs) "saved-main-source-classes" else "attested-main-output",
            testProbe = "val testProof = fixture.testonly.TestOnly.token() + $owner.fromJava()\n",
        ) else null
        val verifyDraftStructure = if (testDraftStructure) prepareDraftStructuralNavigation(
            root.resolve(testPath), outside = root.resolve("$mainPath/Greeter.kt"),
            testEvidence = if (withoutOutputs) "saved-main-source-classes" else "attested-main-output",
            hierarchy = testDraftHierarchy,
            testProbe = "val testProof = fixture.testonly.TestOnly.token() + $owner.fromJava()\n",
        ) else null
        val verifyDraftCallHierarchy = if (testDraftCallHierarchy) prepareDraftCallHierarchy(
            root.resolve(testPath), outside = root.resolve("$mainPath/Greeter.kt"),
            testEvidence = if (withoutOutputs) "saved-main-source-classes" else "attested-main-output",
            testProbe = "val testProof = fixture.testonly.TestOnly.token() + $owner.fromJava()\n",
        ) else null
        val queriedPath = when (case) {
            "isolation", "main-isolated-error" -> "$mainPath/Isolation.kt".also { source ->
                Files.writeString(root.resolve(source), "package $namespace\nimport fixture.testonly.TestOnly\nfun leak(): String = TestOnly.token()\n")
            }
            "main-cyclic-error" -> "$mainPath/Greeter.kt".also { source ->
                val file = root.resolve(source)
                val original = Files.readString(file)
                val withImport = original.replace("package $namespace", "package $namespace\nimport fixture.testonly.TestOnly")
                Files.writeString(file, withImport.replace("\"-kotlin\"", "TestOnly.token()"))
            }
            "main-cycle-healthy", "main-incoherent-java" -> "$mainPath/Greeter.kt"
            else -> testPath
        }
        before = images()
        withSavedRefactoringDaemon(repository?.toString()) { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val authority = start()
            if (verifyDraftCallHierarchy != null) {
                verifyDraftCallHierarchy(daemon, authority)
                if (withoutOutputs) assertTrue(images().keys.none { it.toString().endsWith(".class") })
                return@withSavedRefactoringDaemon
            }
            if (verifyDraftStructure != null) {
                verifyDraftStructure(daemon, authority)
                if (withoutOutputs) assertTrue(images().keys.none { it.toString().endsWith(".class") })
                return@withSavedRefactoringDaemon
            }
            if (verifyDraftTypeReferences != null) {
                verifyDraftTypeReferences(daemon, authority)
                if (withoutOutputs) assertTrue(images().keys.none { it.toString().endsWith(".class") })
                return@withSavedRefactoringDaemon
            }
            if (verifyDraftReferences != null) {
                verifyDraftReferences(daemon, authority)
                if (withoutOutputs) assertTrue(images().keys.none { it.toString().endsWith(".class") })
                return@withSavedRefactoringDaemon
            }
            if (mainJavaDefinitionPath != null) {
                verifyLocalJavaDraftDefinition(daemon, authority, testPath, mainJavaDefinitionPath, namespace, "DraftJavaBridge",
                    expectedTestEvidence = if (withoutOutputs) "saved-main-source-classes" else "attested-main-output")
                return@withSavedRefactoringDaemon
            }
            if (definitionFiles != null) {
                verifySameSourceSetDraftDefinition(definitionFiles, "package $namespace", daemon, authority,
                    expectedJavaEvidence = if (withoutOutputs) "saved-main-source-classes" else "attested-main-output",
                    declarationBody = "text + fixture.testonly.TestOnly.token() + $owner.fromJava()",
                    outsideSourceSet = root.resolve("$mainPath/Greeter.kt"),
                    definitionCase = checkNotNull(draftDefinition))
                return@withSavedRefactoringDaemon
            }
            if (companionFiles != null) {
                if (inferredOpen) verifyInferredKotlinOpenSignature(companionFiles, case, daemon, authority)
                else verifyCompanionKotlinDraft(companionFiles, case, daemon, authority)
                return@withSavedRefactoringDaemon
            }
            if (draftFiles != null) {
                verifyKotlinDraftDocuments(draftFiles, case, daemon, authority)
                return@withSavedRefactoringDaemon
            }
            if (testDraftDiagnostics) {
                if (friendDefinition) {
                    val target = "$mainPath/${friendClass}.kt"
                    val targetText = Files.readString(root.resolve(target))
                    val saved = Files.readString(root.resolve(testPath))
                    val draft = saved.replace("${friendClass}().${friendMethod}()", "/* 😀 */ ${friendClass}().${friendMethod}()")
                    fun definition(
                        text: String, token: String, useDraft: Boolean, includeMain: Boolean = false,
                        anchor: String = "fun useInternal",
                    ): JsonObject {
                        val row = text.lineSequence().indexOfFirst { anchor in it }
                        val line = text.lineSequence().elementAt(row)
                        val column = line.indexOf(token, line.indexOf(anchor))
                        return call("intelligence.query", JsonObject(authority + buildJsonObject {
                            put("requestId", "test-main-kotlin-$token")
                            put("kind", "definition"); put("languageId", "kotlin"); put("path", testPath)
                            put("position", position(column + 1, row))
                            put("sourceAuthority", buildJsonObject {
                                put("kind", if (useDraft) "immutable-editor-overlay" else "saved-snapshot")
                                if (useDraft) put("documents", buildJsonArray {
                                    add(buildJsonObject { put("path", testPath); put("version", 7); put("content", text) })
                                    if (includeMain) add(buildJsonObject {
                                        put("path", target); put("version", 8); put("content", targetText)
                                    })
                                })
                            })
                            if (useDraft) {
                                put("expectedDocumentVersion", 7)
                                put("expectedDocumentSha256", sha(text.toByteArray()))
                            }
                        }))
                    }
                    for (token in listOf(friendClass, friendMethod, friendProperty)) {
                        val row = targetText.lineSequence().indexOfFirst { token in it }
                        val column = targetText.lineSequence().elementAt(row).indexOf(token)
                        for (anchor in listOf("fun useInternal", "::$token")) for (useDraft in listOf(false, true)) {
                            val result = definition(if (useDraft) draft else saved, token, useDraft, anchor = anchor)
                            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                            assertEquals(JsonPrimitive("test-main-kotlin-saved"), result["definitionOrigin"])
                            assertEquals(JsonPrimitive("test"), result["sourceSetKind"])
                            assertEquals(JsonPrimitive("saved-main-source-classes"), result["javaEvidence"])
                            assertEquals(buildJsonObject {
                                put("path", target)
                                put("range", buildJsonObject {
                                    put("start", position(column, row)); put("end", position(column + token.length, row))
                                })
                            }, result.getValue("locations").jsonArray.single())
                            assertEquals(JsonPrimitive(sha(targetText.toByteArray())),
                                result.getValue("definitionContentSha256").jsonObject[target])
                        }
                    }
                    val dirtyMain = definition(draft, friendMethod, true, includeMain = true)
                    assertEquals(JsonPrimitive("refused"), dirtyMain["status"], dirtyMain.toString())
                    assertEquals(JsonPrimitive("kotlin.testDraftScopeUnavailable"), dirtyMain["error"]?.jsonObject?.get("code"))
                    return@withSavedRefactoringDaemon
                }
                if (friendDiagnostics) {
                    val savedDiagnostics = call("kotlin.diagnostics", JsonObject(authority + buildJsonObject {
                        put("requestId", "saved-test-friend-diagnostics")
                        put("path", testPath)
                    }))
                    assertEquals(JsonPrimitive("ready"), savedDiagnostics["status"], savedDiagnostics.toString())
                    assertTrue(savedDiagnostics.getValue("diagnostics").jsonArray.isEmpty(), savedDiagnostics.toString())
                }
                verifyKotlinDraftDiagnostics(root.resolve(testPath), case, daemon, authority)
                return@withSavedRefactoringDaemon
            }
            if (testWiden) {
                verifyWidenParameter(root.resolve(testPath), case, daemon, authority, start)
                return@withSavedRefactoringDaemon
            }
            if (testRemove) {
                verifyRemoveParameter(root.resolve(testPath), case, daemon, authority, start)
                return@withSavedRefactoringDaemon
            }
            if (testAdd) {
                verifyAddParameter(root.resolve(testPath), case, daemon, authority, start)
                return@withSavedRefactoringDaemon
            }
            if (testReorder) {
                verifyReorderParameters(root.resolve(testPath), case, daemon, authority, start)
                return@withSavedRefactoringDaemon
            }
            if (testMethod) {
                verifyKotlinTestMethod(daemon, start, authority, testPath, helper, caller, case, extractMethod)
                return@withSavedRefactoringDaemon
            }
            if (localInitializer) {
                verifyKotlinTestLocalInitializer(daemon, start, authority, testPath, declaration, initializer, case, extract)
                return@withSavedRefactoringDaemon
            }
            if (testOrganize || testFormat) {
                val formatter = if (testFormat) Path.of(requireNotNull(System.getenv("REFACTORKIT_KOTLIN_FORMATTER_JAR"))) else null
                verifyKotlinTestDocument(daemon, start, authority, testPath, formatted ?: organized,
                    if (testFormat) formatStyle else artifact, case, formatter)
                return@withSavedRefactoringDaemon
            }
            if (testDelete) {
                verifyKotlinTestDelete(daemon, start, authority, testPath, unused, case)
                return@withSavedRefactoringDaemon
            }
            if (extensionFunctionTestRename) {
                val evidence = if (case.endsWith("-warm")) "attested-main-output" else "saved-main-source-classes"
                verifyPrivateExtensionRename(daemon, start, authority, root.resolve(testPath), evidence)
                return@withSavedRefactoringDaemon
            }
            if (memberFunctionTestRename) {
                val evidence = if (case.endsWith("-warm")) "attested-main-output" else "saved-main-source-classes"
                verifyPrivateMemberFunctionRename(daemon, start, authority, testPath, evidence)
                return@withSavedRefactoringDaemon
            }
            if (propertyTestRename) {
                val evidence = if (case.endsWith("-warm")) "attested-main-output" else "saved-main-source-classes"
                verifyPrivatePropertyRename(daemon, start, authority, testPath, evidence, propertyCase)
                return@withSavedRefactoringDaemon
            }
            if (lexicalTestRename) {
                verifyKotlinTestLexicalRename(daemon, start, authority, testPath, cold = !case.endsWith("-warm"))
                return@withSavedRefactoringDaemon
            }
            if (testRename) {
                verifyKotlinTestRename(daemon, start, authority, testPath, renameLines, case)
                return@withSavedRefactoringDaemon
            }
            if (testNavigation) {
                verifyKotlinTestStructure(daemon, authority, testPath, navigationDest, navigationLines,
                    implementations, withoutOutputs, case.endsWith("-refused"))
                return@withSavedRefactoringDaemon
            }
            if (testImport) {
                val target = when {
                    hiddenJdkImport -> "org.apache.commons.lang3.StringUtils"
                    exportedJdkImport -> "Date"
                    else -> "fixture.testonly.FixtureTestScopeType"
                }
                verifyKotlinTestImport(daemon, authority, testPath, namespace, withoutOutputs, target,
                    ambiguousImport || exportedJdkImport)
                return@withSavedRefactoringDaemon
            }
            if (testEditor) {
                verifyKotlinTestDraft(daemon, authority, testPath, namespace, withoutOutputs)
                return@withSavedRefactoringDaemon
            }
            val request = JsonObject(authority + mapOf("requestId" to JsonPrimitive("test-diagnostics"), "path" to JsonPrimitive(queriedPath)))
            if (internalReferences) {
                val digest = sha(Files.readAllBytes(root.resolve(testPath)))
                for ((name, row, usageLines) in listOf(
                    Triple(friendClass, 1, listOf(1 to friendCalls, 2 to friendType,
                        5 to friendConstructorReference, 6 to friendReceiver)),
                    Triple(friendMethod, 1, listOf(1 to friendCalls, 7 to friendMethodReference)),
                    Triple(friendProperty, 2, listOf(1 to friendCalls, 9 to friendPropertyReference)),
                    Triple(friendIsProperty, 3, listOf(1 to friendCalls, 10 to friendIsReference)),
                )) {
                    if (referencesFromTest) {
                        val (referenceRow, referenceLine) = usageLines.first { "::" in it.second }
                        val column = referenceLine.indexOf(name, referenceLine.indexOf("::"))
                        val mainDigest = sha(Files.readAllBytes(root.resolve(friendPath)))
                        val savedTest = Files.readString(root.resolve(testPath))
                        val draft = "\n$savedTest"
                        for (useDraft in listOf(false, true)) {
                            val shift = if (useDraft) 1 else 0
                            val testDigest = if (useDraft) sha(draft.toByteArray()) else digest
                            val reply = call("intelligence.query", JsonObject(authority + buildJsonObject {
                                put("requestId", "test-main-references-$name")
                                put("kind", "references"); put("languageId", "kotlin"); put("path", testPath)
                                put("includeDeclaration", useDraft)
                                put("position", position(column, referenceRow + shift))
                                put("sourceAuthority", buildJsonObject {
                                    put("kind", if (useDraft) "immutable-editor-overlay" else "saved-snapshot")
                                    if (useDraft) put("documents", buildJsonArray {
                                        add(buildJsonObject { put("path", testPath); put("version", 7); put("content", draft) })
                                    })
                                })
                                if (useDraft) {
                                    put("expectedDocumentVersion", 7)
                                    put("expectedDocumentSha256", testDigest)
                                }
                            }))
                            assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
                            assertEquals(JsonPrimitive("test"), reply["sourceSetKind"])
                            assertEquals(JsonPrimitive("saved-main-source-classes"), reply["javaEvidence"])
                            assertEquals(JsonPrimitive(false), reply["complete"])
                            assertEquals(JsonPrimitive(true), reply["testMainDeclarationAnalyzed"])
                            fun location(path: String, line: Int, text: String) = buildJsonObject {
                                val start = text.indexOf(name, text.indexOf("::").coerceAtLeast(0))
                                put("path", path)
                                put("range", buildJsonObject {
                                    put("start", position(start, line))
                                    put("end", position(start + name.length, line))
                                })
                            }
                            val expected = buildList {
                                if (useDraft) add(location(friendPath, row, friendDeclarations[row]))
                                add(location(friendPath, friendDeclarations.size, mainFriendUse))
                                usageLines.forEach { (line, text) -> add(location(testPath, line + shift, text)) }
                            }
                            assertEquals(expected, reply.getValue("references").jsonArray.toList(), reply.toString())
                            assertEquals(buildJsonObject {
                                put(friendPath, mainDigest); put(testPath, testDigest)
                            }, reply["referenceContentSha256"])
                        }
                        continue
                    }
                    val results = call("intelligence.query", JsonObject(authority + buildJsonObject {
                        put("requestId", "main-internal-test-references-$name")
                        put("kind", "references"); put("languageId", "kotlin"); put("path", friendPath)
                        put("includeDeclaration", false)
                        put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                        put("position", position(friendDeclarations[row].indexOf(name), row))
                    }))
                    assertEquals(JsonPrimitive("ready"), results["status"], results.toString())
                    assertEquals(JsonPrimitive(false), results["complete"])
                    assertEquals(JsonPrimitive("partial"), results["completeness"])
                    assertEquals(JsonPrimitive(true), results["sameModuleKotlinTestsAnalyzed"], results.toString())
                    val usages = usageLines.map { (lineNumber, usage) ->
                        val start = usage.indexOf(name, usage.indexOf("::").coerceAtLeast(0))
                        buildJsonObject {
                            put("path", testPath)
                            put("range", buildJsonObject {
                                put("start", position(start, lineNumber))
                                put("end", position(start + name.length, lineNumber))
                            })
                        }
                    }
                    assertEquals(usages, results.getValue("references").jsonArray.toList(), results.toString())
                    assertEquals(buildJsonObject { put(testPath, digest) }, results["referenceContentSha256"])
                }
                return@withSavedRefactoringDaemon
            }
            if (testReferences) {
                val greeter = "$mainPath/Greeter.kt"
                val declaration = Files.readAllLines(root.resolve(greeter))
                val row = declaration.indexOfFirst { "fun message" in it }
                val column = declaration[row].indexOf("message")
                val results = call("intelligence.query", JsonObject(authority + buildJsonObject {
                    put("requestId", "main-test-references")
                    put("kind", "references"); put("languageId", "kotlin"); put("path", greeter)
                    put("includeDeclaration", false)
                    put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                    put("position", position(column, row))
                }))
                assertEquals(JsonPrimitive("ready"), results["status"], results.toString())
                assertEquals(JsonPrimitive(false), results["complete"])
                assertEquals(JsonPrimitive("partial"), results["completeness"])
                assertEquals(JsonPrimitive(true), results["sameModuleKotlinTestsAnalyzed"], results.toString())
                val refs = results.getValue("references").jsonArray.map { it.jsonObject }
                val hashes = results.getValue("referenceContentSha256").jsonObject
                assertEquals(refs.map { it.getValue("path").jsonPrimitive.content }.toSet(), hashes.keys)
                hashes.forEach { (file, digest) -> assertEquals(sha(Files.readAllBytes(root.resolve(file))), digest.jsonPrimitive.content) }
                for ((file, use) in listOf(mainCaller to mainCallLine, testPath to testCallLine)) {
                    val start = use.indexOf("message")
                    assertEquals(buildJsonObject {
                        put("path", file)
                        put("range", buildJsonObject { put("start", position(start, 1)); put("end", position(start + 7, 1)) })
                    }, refs.single { it["path"] == JsonPrimitive(file) }, results.toString())
                }
                return@withSavedRefactoringDaemon
            }
            if (ownedReferences) {
                val flags = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                    .single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
                assertEquals(JsonPrimitive(true), flags["mixedJvmTestSourceReferences"])
                val sites = listOf(testPath to ownedDeclaration, testCaller to ownedUse)
                for ((source, selectedLine) in sites) {
                    val results = call("intelligence.query", JsonObject(authority + buildJsonObject {
                        put("requestId", "owned-test-references")
                        put("kind", "references")
                        put("languageId", "kotlin")
                        put("path", source)
                        put("includeDeclaration", true)
                        put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                        put("position", position(selectedLine.indexOf("lookupValue"), 1))
                    }))
                    if (case.endsWith("-bad")) {
                        assertEquals(JsonPrimitive("refused"), results["status"], results.toString())
                        assertEquals(JsonPrimitive("kotlin.testReferencesUnqualified"), results["error"]?.jsonObject?.get("code"))
                        assertFalse("references" in results)
                        continue
                    }
                    assertEquals(JsonPrimitive("ready"), results["status"], results.toString())
                    assertEquals(JsonPrimitive("test"), results["sourceSetKind"])
                    assertEquals(JsonPrimitive(if (withoutOutputs) "saved-main-source-classes" else "attested-main-output"), results["javaEvidence"])
                    assertEquals(JsonPrimitive(false), results["complete"])
                    assertEquals(JsonPrimitive("partial"), results["completeness"])
                    assertFalse("sameModuleKotlinTestsAnalyzed" in results)
                    val refs = results.getValue("references").jsonArray.map { it.jsonObject }
                    assertEquals(2, refs.size, results.toString())
                    val hashes = results.getValue("referenceContentSha256").jsonObject
                    assertEquals(sites.map { it.first }.toSet(), hashes.keys)
                    for ((file, use) in sites) {
                        val start = use.indexOf("lookupValue")
                        assertEquals(buildJsonObject {
                            put("path", file)
                            put("range", buildJsonObject {
                                put("start", position(start, 1))
                                put("end", position(start + "lookupValue".length, 1))
                            })
                        }, refs.single { it["path"] == JsonPrimitive(file) })
                        assertEquals(sha(Files.readAllBytes(root.resolve(file))), hashes.getValue(file).jsonPrimitive.content)
                    }
                }
                return@withSavedRefactoringDaemon
            }
            val diagnostics = call("kotlin.diagnostics", request)
            val capabilities = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            for (method in listOf("kotlin.diagnostics", "intelligence.query")) {
                val flags = capabilities.single { it["name"] == JsonPrimitive(method) }.getValue("features").jsonObject
                assertEquals(JsonPrimitive(true), flags["mixedJvmTestSourceSets"])
                assertEquals(JsonPrimitive(true), flags["mixedJvmTestSourceBootstrap"])
            }
            if (mainDiagnostics) {
                if (case == "main-cycle-healthy") {
                    assertEquals(JsonPrimitive("ready"), diagnostics["status"], diagnostics.toString())
                    assertEquals(JsonPrimitive("saved-source-classes"), diagnostics["javaEvidence"])
                    assertTrue(diagnostics.getValue("diagnostics").jsonArray.isEmpty(), diagnostics.toString())
                    val kotlinSource = Files.readAllLines(root.resolve(queriedPath))
                    val kotlinLine = kotlinSource.indexOfFirst { "fromJava()" in it }
                    val kotlinColumn = kotlinSource[kotlinLine].indexOf("fromJava")
                    val definition = call("intelligence.query", JsonObject(request + buildJsonObject {
                        put("requestId", "main-cycle-definition")
                        put("kind", "definition")
                        put("languageId", "kotlin")
                        put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                        put("position", position(kotlinColumn, kotlinLine))
                    }))
                    assertEquals(JsonPrimitive("ready"), definition["status"], definition.toString())
                    val javaPath = "$module/src/main/java/$namespace/$owner.java"
                    val javaLines = Files.readAllLines(root.resolve(javaPath))
                    val row = javaLines.indexOfFirst { "static String fromJava" in it }
                    val column = javaLines[row].indexOf("fromJava")
                    assertEquals(buildJsonObject {
                        put("path", javaPath)
                        put("range", buildJsonObject { put("start", position(column, row)); put("end", position(column + 8, row)) })
                    }, definition.getValue("locations").jsonArray.single())
                } else if (case == "main-incoherent-java") {
                    assertEquals(JsonPrimitive("refused"), diagnostics["status"], diagnostics.toString())
                    assertEquals(JsonPrimitive("jvm.javaCompilationFailed"), diagnostics["failure"]?.jsonObject?.get("code"))
                    assertTrue(diagnostics.getValue("diagnostics").jsonArray.isEmpty(), diagnostics.toString())
                } else {
                    assertEquals(JsonPrimitive("ready"), diagnostics["status"], diagnostics.toString())
                    assertEquals(JsonPrimitive("kotlin-errors-before-java"), diagnostics["javaEvidence"])
                    val errors = diagnostics.getValue("diagnostics").jsonArray.map { it.jsonObject }
                        .filter { it["severity"] == JsonPrimitive("error") }
                    assertTrue(errors.isNotEmpty(), diagnostics.toString())
                    assertTrue(errors.all {
                        val message = it.getValue("message").jsonPrimitive.content.substringAfter("] ")
                        it["file"] == JsonPrimitive(queriedPath) &&
                            message in setOf(
                                "Unresolved reference 'fixture'.", "Unresolved reference 'testonly'.", "Unresolved reference 'TestOnly'.",
                            )
                    }, diagnostics.toString())
                }
                return@withSavedRefactoringDaemon
            }
            if (case == "isolation") {
                assertEquals(JsonPrimitive("ready"), diagnostics["status"], diagnostics.toString())
                assertFalse("sourceSetKind" in diagnostics)
                assertTrue(diagnostics.getValue("diagnostics").jsonArray.any {
                    val item = it.jsonObject
                    item["file"] == JsonPrimitive(queriedPath) && item["severity"] == JsonPrimitive("error") &&
                        "Unresolved reference" in item.getValue("message").jsonPrimitive.content
                }, diagnostics.toString())
                return@withSavedRefactoringDaemon
            }
            val definition = call("intelligence.query", JsonObject(request + buildJsonObject {
                put("requestId", "test-definition")
                put("kind", "definition"); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("position", position(line.indexOf("fromJava"), 1))
            }))
            if (case == "main-unproven") {
                assertEquals(JsonPrimitive("refused"), diagnostics["status"], diagnostics.toString())
                assertEquals(JsonPrimitive("kotlin.testMainBootstrapUnavailable"), diagnostics["failure"]?.jsonObject?.get("code"))
                assertEquals(JsonPrimitive("refused"), definition["status"], definition.toString())
                assertEquals(JsonPrimitive("kotlin.testMainBootstrapUnavailable"), definition["error"]?.jsonObject?.get("code"))
            } else {
                assertEquals(JsonPrimitive("ready"), diagnostics["status"], diagnostics.toString())
                assertEquals(JsonPrimitive("test"), diagnostics["sourceSetKind"])
                val javaEvidence = if (withoutOutputs) "saved-main-source-classes" else "attested-main-output"
                assertEquals(JsonPrimitive(javaEvidence), diagnostics["javaEvidence"])
                assertEquals(JsonPrimitive(javaEvidence), definition["javaEvidence"])
                assertTrue(diagnostics.getValue("diagnostics").jsonArray.isEmpty(), diagnostics.toString())
                assertEquals(JsonPrimitive("ready"), definition["status"], definition.toString())
                assertEquals(JsonPrimitive("test"), definition["sourceSetKind"])
                val javaPath = "$module/src/main/java/$namespace/$owner.java"
                val javaLines = Files.readAllLines(root.resolve(javaPath))
                val row = javaLines.indexOfFirst { "static String fromJava" in it }
                val column = javaLines[row].indexOf("fromJava")
                assertEquals(buildJsonObject {
                    put("path", javaPath)
                    put("range", buildJsonObject { put("start", position(column, row)); put("end", position(column + 8, row)) })
                }, definition.getValue("locations").jsonArray.single())
                assertEquals(JsonPrimitive(sha(Files.readAllBytes(root.resolve(javaPath)))),
                    definition.getValue("definitionContentSha256").jsonObject[javaPath])
            }
        }
        if (withoutOutputs) Files.walk(root).use { paths ->
            assertFalse(paths.anyMatch { it.toString().endsWith(".class") || it.toString().endsWith(".kotlin_module") })
        }
    }

    private fun verifyKotlinTestMethod(
        daemon: DaemonSession,
        start: () -> JsonObject,
        authority: JsonObject,
        path: String,
        helper: String,
        caller: String,
        mode: String,
        extract: Boolean,
    ) {
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val operation = if (extract) "extractMethod" else "inlineMethod"
        val feature = if (extract) "kotlinSavedTestExtractMethodIntExpression" else "kotlinSavedTestInlineMethodIntExpression"
        val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .associate { it.getValue("name").jsonPrimitive.content to it["features"]?.jsonObject }
        assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get(feature))
        assertEquals(JsonPrimitive(true), features["refactor.apply"]?.get("${feature}VerifiedApply"))
        val file = root.resolve(path)
        val journal = root.resolve(".refactorkit/transactions")
        val original = Files.readString(file)
        val lines = original.lines()
        val warm = mode.endsWith("-warm")
        val target = if (extract || !warm) helper else caller
        val row = lines.indexOf(target)
        fun request(selection: String, name: String = "lifted"): JsonObject {
            val column = target.indexOf(selection)
            check(row >= 0 && column >= 0)
            return JsonObject(authority + buildJsonObject {
                put("operation", operation); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                if (extract) {
                    put("kotlinExtractMethodRange", buildJsonObject {
                        put("path", path)
                        put("range", buildJsonObject {
                            put("start", position(column, row)); put("end", position(column + selection.length, row))
                        })
                    })
                    put("arguments", buildJsonObject { put("methodName", name) })
                } else put("kotlinInlineMethodPosition", buildJsonObject {
                    put("path", path); put("position", position(column, row))
                })
            })
        }
        fun expectRefusal(method: String, params: JsonObject, reason: String) {
            val refused = runCatching { call(method, params) }.exceptionOrNull() as? JsonRpcException
            assertEquals(JsonPrimitive(reason), refused?.data?.jsonObject?.get("refusalCode"), refused.toString())
            assertFalse(Files.exists(journal))
            assertEquals(before, images())
        }
        val inputs = mode.startsWith("test-extract-method-inputs-")
        val expression = helper.substringAfter(" = ")
        val params = request(if (extract) expression else "seed")
        if (mode.endsWith("-refused")) {
            if (extract) {
                expectRefusal("refactor.preview", request("40"), "kotlin.extractSelectionUnsupported")
                expectRefusal("refactor.preview", request("40 + 2", "existing"), "kotlin.extractNameConflict")
            } else {
                val reason = if (maven) "kotlin.inlineUsageCardinalityUnsupported" else "kotlin.inlineCallableReferenceUnsupported"
                expectRefusal("refactor.preview", params, reason)
            }
            return
        }
        val plan = call("refactor.preview", params)
        assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
        assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
        assertEquals(JsonPrimitive("test"), plan["sourceSetKind"])
        assertEquals(JsonPrimitive(if (warm) "attested-main-output" else "saved-main-source-classes"), plan["javaEvidence"])
        val edit = plan.getValue("structuredDiff").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("modifyFile"), edit["type"])
        assertEquals(JsonPrimitive(path), edit["path"])
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val planId = "planId" to plan.getValue("planId")
        assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
        expectRefusal("refactor.apply", JsonObject(authority + planId), "kotlin.${operation}AuthorityStale")
        val renewed = start()
        assertEquals(authority["javaContext"], renewed["javaContext"])
        val applied = call("refactor.apply", JsonObject(renewed + planId))
        assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
        assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
        val expected = if (extract) {
            val arguments = if (inputs) "first, last" else ""
            val parameters = if (inputs) "first: Int, last: Int" else ""
            original.replace(helper, "${helper.substringBefore(" = ")} = lifted($arguments)\n\nprivate fun lifted($parameters) = $expression")
        } else {
            val call = if (mode.startsWith("test-inline-method-inputs-")) allInlineCalls else "seed()"
            val replacement = if (call == allInlineCalls) allInlineReplacements else "(40 + 2)"
            original.replace("$helper\n", "").replace(caller, caller.replace(call, replacement))
        }
        assertEquals(expected, Files.readString(file))
        assertEquals(before - setOf(Path.of(path)), images() - setOf(Path.of(path)))
        val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
        assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
        assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
        assertEquals(before, images())
        savedRefactoringRolledBack = true
    }

    private fun verifyKotlinTestLocalInitializer(
        daemon: DaemonSession,
        start: () -> JsonObject,
        authority: JsonObject,
        path: String,
        declaration: String,
        initializer: String,
        mode: String,
        extract: Boolean,
    ) {
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val operation = if (extract) "extractVariable" else "inlineVariable"
        val feature = if (extract) "kotlinSavedTestExtractVariableLocalInitializer" else "kotlinSavedTestInlineVariableLocalInitializer"
        val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .associate { it.getValue("name").jsonPrimitive.content to it["features"]?.jsonObject }
        assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get(feature))
        assertEquals(JsonPrimitive(true), features["refactor.apply"]?.get("${feature}VerifiedApply"))
        assertEquals(JsonPrimitive(true), features["patch.rollback"]?.get("${feature}RollbackDiagnostics"))
        val file = root.resolve(path)
        val journal = root.resolve(".refactorkit/transactions")
        val original = Files.readString(file)
        val lines = original.lines()
        fun request(line: String, selected: String): JsonObject {
            val row = lines.indexOf(line)
            val column = line.indexOf(selected)
            check(row >= 0 && column >= 0)
            return JsonObject(authority + buildJsonObject {
                put("operation", operation); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                if (extract) {
                    put("kotlinExtractVariableRange", buildJsonObject {
                        put("path", path)
                        put("range", buildJsonObject {
                            put("start", position(column, row)); put("end", position(column + selected.length, row))
                        })
                    })
                    put("arguments", buildJsonObject { put("newName", "extracted") })
                } else put("kotlinInlineVariablePosition", buildJsonObject {
                    put("path", path); put("position", position(column, row))
                })
            })
        }
        fun expectRefusal(method: String, params: JsonObject, reason: String) {
            val refused = runCatching { call(method, params) }.exceptionOrNull() as? JsonRpcException
            assertEquals(JsonPrimitive("kotlin.$operation$reason"), refused?.data?.jsonObject?.get("refusalCode"), refused.toString())
            assertFalse(Files.exists(journal))
            assertEquals(before, images())
        }
        if (mode.endsWith("-refused")) {
            if (extract) {
                expectRefusal("refactor.preview", request(initializer, "2 +"), "SelectionUnsupported")
                expectRefusal("refactor.preview", request(initializer, "(2 + 3) * probe()"), "EvaluationOrderUnproven")
            } else {
                expectRefusal("refactor.preview", request("    val unused = 2 + 3", "unused"), "UsageCountUnsupported")
                expectRefusal("refactor.preview", request("    val effected = probe()", "effected"), "EvaluationOrderUnproven")
            }
            return
        }
        val warm = mode.endsWith("-warm")
        val target = if (extract || warm) initializer else declaration
        val plan = call("refactor.preview", request(target, if (extract) "2 + 3" else "local"))
        assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
        assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
        assertEquals(JsonPrimitive("test"), plan["sourceSetKind"])
        assertEquals(JsonPrimitive(if (warm) "attested-main-output" else "saved-main-source-classes"), plan["javaEvidence"])
        val edit = plan.getValue("structuredDiff").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("modifyFile"), edit["type"])
        assertEquals(JsonPrimitive(path), edit["path"])
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val planId = "planId" to plan.getValue("planId")
        assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
        expectRefusal("refactor.apply", JsonObject(authority + planId), "AuthorityStale")
        val renewed = start()
        assertEquals(authority["javaContext"], renewed["javaContext"])
        val applied = call("refactor.apply", JsonObject(renewed + planId))
        assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
        assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
        val expected = if (extract) original.replace(initializer, "    val extracted = 2 + 3\n" + initializer.replace("2 + 3", "extracted"))
            else original.replace("$declaration\n", "").replace(initializer, initializer.replace("local", "(2 + 3)"))
                .replace("${'$'}local", "${'$'}{(2 + 3)}").replace("else local", "else (2 + 3)")
        assertEquals(expected, Files.readString(file))
        assertEquals(before - setOf(Path.of(path)), images() - setOf(Path.of(path)))
        val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
        assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
        assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
        assertEquals(before, images())
        savedRefactoringRolledBack = true
    }

    private fun verifyKotlinTestDocument(
        daemon: DaemonSession,
        start: () -> JsonObject,
        authority: JsonObject,
        path: String,
        expected: String,
        driftInput: Path,
        mode: String,
        formatter: Path?,
    ) {
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            .associate { it.getValue("name").jsonPrimitive.content to it["features"]?.jsonObject }
        val format = formatter != null
        val feature = if (format) "kotlinSavedTestFormatDocument" else "kotlinSavedTestOrganizeImports"
        val family = if (format) "kotlin.formatDocument" else "kotlin.organizeImports"
        assertEquals(JsonPrimitive(true), features["refactor.preview"]?.get(feature))
        assertEquals(JsonPrimitive(true), features["refactor.apply"]?.get("${feature}VerifiedApply"))
        assertEquals(JsonPrimitive(true), features["patch.rollback"]?.get("${feature}RollbackDiagnostics"))
        val file = root.resolve(path)
        val journal = root.resolve(".refactorkit/transactions")
        val cold = !mode.endsWith("-warm")
        fun request(jar: Path?) = JsonObject(authority + buildJsonObject {
            put("operation", if (format) "formatFile" else "organizeImports"); put("languageId", "kotlin")
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            put("arguments", buildJsonObject {
                put("file", path)
                if (jar != null) put("formatterJar", jar.toString())
            })
        })
        val plan = call("refactor.preview", request(formatter))
        if (formatter != null) {
            val attestation = plan.getValue("formatter").jsonObject
            assertEquals(JsonPrimitive("ktlint-cli-1.5.0"), attestation["id"])
            assertEquals(JsonPrimitive(sha(Files.readAllBytes(formatter))), attestation["sha256"])
            assertEquals(JsonPrimitive(".editorconfig"), attestation["stylePath"])
            assertEquals(JsonPrimitive(sha(Files.readAllBytes(root.resolve(".editorconfig")))), attestation["styleSha256"])
        }
        assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
        assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
        assertEquals(JsonPrimitive("test"), plan["sourceSetKind"])
        assertEquals(JsonPrimitive(if (cold) "saved-main-source-classes" else "attested-main-output"), plan["javaEvidence"])
        assertEquals(listOf(JsonPrimitive(path)), plan.getValue("affectedFiles").jsonArray.toList())
        val style = if (format) "formatting style" else "import layout"
        assertEquals(listOf(JsonPrimitive("Kotlin $style is bound to .editorconfig")), plan.getValue("warnings").jsonArray.toList())
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val planId = "planId" to plan.getValue("planId")
        fun refuseApply(): JsonRpcException = runCatching { call("refactor.apply", JsonObject(authority + planId)) }
            .exceptionOrNull() as? JsonRpcException ?: error("Expected an Apply refusal")
        if (mode.endsWith("-drift")) {
            if (format) {
                val unknown = Files.writeString(temp.resolve("unverified.jar"), "not the qualified artifact")
                val refused = runCatching { call("refactor.preview", request(unknown)) }.exceptionOrNull() as? JsonRpcException
                assertEquals(JsonPrimitive("kotlin.formatDocumentFormatterUnverified"), refused?.data?.jsonObject?.get("refusalCode"))
                assertEquals(before, images())
                assertFalse(Files.exists(journal))
            }
            val savedInput = Files.readAllBytes(driftInput)
            val driftedInput = savedInput + byteArrayOf(0)
            try {
                Files.write(driftInput, driftedInput)
                val refusal = refuseApply()
                assertTrue(refusal.data?.jsonObject?.get("refusalCode") != null, refusal.toString())
                assertTrue(Files.readAllBytes(driftInput).contentEquals(driftedInput))
                assertEquals(before - setOf(root.relativize(driftInput)), images() - setOf(root.relativize(driftInput)))
                assertFalse(Files.exists(journal))
            } finally {
                Files.write(driftInput, savedInput)
            }
            return
        }
        assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
        assertEquals(JsonPrimitive("${family}AuthorityStale"), refuseApply().data?.jsonObject?.get("refusalCode"))
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val renewed = start()
        assertEquals(authority["javaContext"], renewed["javaContext"])
        assertTrue(authority["semanticLease"] != renewed["semanticLease"])
        val applied = call("refactor.apply", JsonObject(renewed + planId))
        assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
        assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
        assertEquals(expected, Files.readString(file))
        assertEquals(before - setOf(Path.of(path)), images() - setOf(Path.of(path)))
        val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
        assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
        assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
        assertEquals(before, images())
        if (cold) Files.walk(root).use { paths ->
            assertFalse(paths.anyMatch { it.toString().endsWith(".class") || it.toString().endsWith(".kotlin_module") })
        }
    }

    private fun verifyKotlinTestDelete(
        daemon: DaemonSession,
        start: () -> JsonObject,
        authority: JsonObject,
        path: String,
        unused: String,
        mode: String,
    ) {
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
        for ((method, flag) in listOf("refactor.preview" to "kotlinSavedTestPrivateFunctionSafeDelete",
            "refactor.apply" to "kotlinSavedTestPrivateFunctionSafeDeleteVerifiedApply")) {
            val flags = methods.single { it["name"] == JsonPrimitive(method) }.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), flags[flag])
        }
        val property = mode.startsWith("test-delete-property-")
        if (property) {
            val previewFlags = methods.single { it["name"] == JsonPrimitive("refactor.preview") }.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), previewFlags["kotlinSavedTestPrivatePropertySafeDelete"])
        }
        val source = root.resolve(path)
        val original = Files.readString(source)
        val lines = original.lines()
        fun previewRequest(name: String, auth: JsonObject): JsonObject {
            val marker = if (property) "private var $name:" else "private fun $name("
            val line = lines.indexOfFirst { marker in it }
            return JsonObject(auth + buildJsonObject {
                put("operation", "safeDelete"); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("kotlinSafeDeletePosition", buildJsonObject {
                    put("path", path); put("position", position(lines[line].indexOf(name), line))
                })
            })
        }
        val journal = root.resolve(".refactorkit/transactions")
        if (mode.endsWith("-referenced")) {
            for ((name, code) in listOf("ownedCalled" to "kotlin.safeDeleteReferencesExist",
                "ownedReferenced" to "kotlin.safeDeleteCallableReferenceUnsupported")) {
                val refused = runCatching { call("refactor.preview", previewRequest(name, authority)) }
                    .exceptionOrNull() as? JsonRpcException
                assertEquals(JsonPrimitive(code), refused?.data?.jsonObject?.get("refusalCode"), refused.toString())
            }
            assertEquals(before, images())
            assertFalse(Files.exists(journal))
            return
        }
        val plan = call("refactor.preview", previewRequest("ownedUnused", authority))
        val cold = !mode.endsWith("-warm")
        assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
        assertEquals(JsonPrimitive("test"), plan["sourceSetKind"])
        assertEquals(JsonPrimitive(if (cold) "saved-main-source-classes" else "attested-main-output"), plan["javaEvidence"])
        assertEquals(listOf(JsonPrimitive(path)), plan.getValue("affectedFiles").jsonArray.toList())
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val planId = "planId" to plan.getValue("planId")
        assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
        val stale = runCatching { call("refactor.apply", JsonObject(authority + planId)) }
            .exceptionOrNull() as? JsonRpcException
        assertEquals(JsonPrimitive("kotlin.safeDeleteAuthorityStale"), stale?.data?.jsonObject?.get("refusalCode"))
        assertFalse(Files.exists(journal))
        val renewed = start()
        assertEquals(authority["javaContext"], renewed["javaContext"])
        val applied = call("refactor.apply", JsonObject(renewed + planId))
        assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
        assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
        assertEquals(original.replaceFirst(unused, ""), Files.readString(source))
        assertEquals(before - setOf(Path.of(path)), images() - setOf(Path.of(path)))
        val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
        assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
        assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
        assertEquals(before, images())
        savedRefactoringRolledBack = true
        if (cold) Files.walk(root).use { paths ->
            assertFalse(paths.anyMatch { it.toString().endsWith(".class") || it.toString().endsWith(".kotlin_module") })
        }
    }

    private enum class PropertyRenameForm(val capabilitySubject: String, val declarationKind: String) {
        TOP_LEVEL("TopLevelProperty", "top-level"),
        TOP_LEVEL_COMPOUND("TopLevelReadWriteProperty", "top-level"),
        MEMBER("MemberProperty", "member"),
        MEMBER_COMPOUND("MemberReadWriteProperty", "member"),
        CONSTRUCTOR("ConstructorProperty", "constructor"),
        CONSTRUCTOR_COMPOUND("ConstructorReadWriteProperty", "constructor"),
    }

    private fun writePrivatePropertyRenameFixture(file: Path, packageLine: String, seedValue: String, form: PropertyRenameForm) {
        val memberUpdates = if (form == PropertyRenameForm.MEMBER_COMPOUND) """
                        this.heldCounter += 2
                        /* 😀 */ ++this.heldCounter
                        this.heldCounter--
        """.trimEnd() else ""
        val extra = when (form) {
            PropertyRenameForm.TOP_LEVEL -> ""
            PropertyRenameForm.TOP_LEVEL_COMPOUND -> """
                private var ownedCounter: Int = 20
                private object OtherOwner { var ownedCounter: Int = 40 }
                fun compoundResult(): Int {
                    ownedCounter += 2
                    /* 😀 */ ++ownedCounter
                    ownedCounter--
                    ownedCounter = ownedCounter + 1
                    return ownedCounter + OtherOwner.ownedCounter
                }
            """.trimIndent() + "\n"
            PropertyRenameForm.MEMBER, PropertyRenameForm.MEMBER_COMPOUND -> """
                private val heldValue: Int = 90
                private var heldCounter: Int = 91
                class Counter {
                    private val heldValue: Int = 10
                    private var heldCounter: Int = 20
                    private var unsupportedMember: Int = 1
                    fun result(): Int {$memberUpdates
                        /* 😀 */ this.heldCounter = this.heldCounter + 1
                        return /* 😀 */ this.heldValue + this.heldCounter
                    }
                    fun compound() { this.unsupportedMember -= 1 }
                }
                class OtherCounter { val heldValue: Int = 80; var heldCounter: Int = 81 }
                fun unrenamed(): Int = heldValue + heldCounter + OtherCounter().heldValue + OtherCounter().heldCounter
            """.trimIndent() + "\n"
            PropertyRenameForm.CONSTRUCTOR, PropertyRenameForm.CONSTRUCTOR_COMPOUND -> {
                val compound = if (form == PropertyRenameForm.CONSTRUCTOR_COMPOUND) """
                        this.ownedCounter += 2
                        /* 😀 */ ++this.ownedCounter
                        this.ownedCounter--
                """.trimEnd() else ""
                """
                private class FixedCounter(private val ownedValue: Int) {
                    fun value(): Int = this.ownedValue
                }
                private class StoredCounter(private var ownedCounter: Int) {
                    fun value(): Int = this.ownedCounter
                    fun advance() {$compound
                        this.ownedCounter = this.ownedCounter + 1
                    }
                }
                private class OtherCounter(ownedCounter: Int) { val value = ownedCounter }
                private class UnqualifiedCounter(private var unsupportedPrimary: Int) {
                    fun advance() { this.unsupportedPrimary -= 1 }
                }
                fun fixed() = /* 😀 */ FixedCounter(ownedValue = 7).value() + FixedCounter(8).value()
                fun stored() = /* 😀 */ StoredCounter(ownedCounter = 7).value() + StoredCounter(8).value()
                fun other() = OtherCounter(ownedCounter = 9).value
                """.trimIndent() + "\n"
            }
        }
        Files.writeString(file, """
            $packageLine
            private val /* 😀 */ renameSeed: Int = $seedValue
            private var renameCounter: Int = 2
            private var compoundValue: Int = 7
            private object Decoy { val renameSeed: Int = 1; var renameCounter: Int = 2 }
            private val occupiedName = 3
            fun propertyResult(): Int {
                renameCounter = renameCounter + 1
                return /* 😀 */ renameSeed + renameCounter + Decoy.renameSeed + Decoy.renameCounter + occupiedName
            }
            fun unsupportedUpdate() { compoundValue -= 1 }
        """.trimIndent() + "\n" + extra)
    }

    private fun writePrivateMemberFunctionFixture(file: Path, packageLine: String, extra: String = "") {
        Files.writeString(file, """
            $packageLine
            class NumberBox {
                private fun /* 😀 */ calculate(value: Int): Int = value + 1
                private fun calculate(value: String): Int = value.length
                private fun occupied(value: Int): Int = value - 1
                private fun blocked(value: Int): Int = value * 2
                fun blockedReference(): (Int) -> Int = this::blocked
                fun stringReference(): (String) -> Int = this::calculate
                fun answer(): Int = /* 😀 */ this.calculate(20) + calculate(20) + this.calculate("x") - 1
            }
            class PeerBox {
                private fun calculate(value: Int): Int = value * 3
                fun answer(): Int = this.calculate(7)
            }
            $extra
        """.trimIndent() + "\n")
        Files.writeString(file.resolveSibling("SeparateMember.kt"),
            "$packageLine\nclass SeparateMember { private fun calculate(value: Int) = value; fun answer() = calculate(7) }\n")
    }

    private fun renamePrivateExtension() {
        prepareSavedKotlinCycle()
        val file = root.resolve(path).resolveSibling("ExtensionRename.kt")
        writePrivateExtensionFixture(file, Files.readAllLines(root.resolve(path)).first())
        before = images()
        withSavedRefactoringDaemon { daemon, start ->
            verifyPrivateExtensionRename(daemon, start, start(), file, null)
        }
    }

    private fun writePrivateExtensionFixture(file: Path, packageLine: String, extra: String = "") {
        val source = """
            $packageLine
            private fun String.renderScore(value: Int): Int = length + value
            private fun Int.renderScore(value: Int): Int = this + value
            private fun renderScore(flag: Boolean): Int = if (flag) 1 else 0
            private class Peer { fun renderScore(value: Int): Int = 10 + value }
            private fun String.blocked(value: Int): Int = length + value
            val blockedReference: (String, Int) -> Int = String::blocked
            fun answer(): Int = /* 😀 */ "abc".renderScore(1) + "defg".renderScore(1) + 6.renderScore(1) + renderScore(true) + Peer().renderScore(1)
        """.trimIndent() + "\n"
        Files.writeString(file, source + extra + "\n")
    }

    private fun verifyPrivateExtensionRename(
        daemon: DaemonSession,
        start: () -> JsonObject,
        authority: JsonObject,
        file: Path,
        testEvidence: String?,
    ) {
        val source = Files.readString(file)
        val packageLine = source.lineSequence().first()
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
        val scope = if (testEvidence == null) "kotlinSavedPrivate" else "kotlinSavedTestPrivate"
        for ((method, flag) in listOf(
            "refactor.preview" to "${scope}ExtensionFunctionCursorRename",
            "refactor.apply" to "${scope}ExtensionFunctionRenameVerifiedApply",
        )) assertEquals(JsonPrimitive(true), methods.single { it["name"] == JsonPrimitive(method) }
            .getValue("features").jsonObject[flag])
        val relative = root.relativize(file)
        val wirePath = relative.joinToString("/")
        val journal = root.resolve(".refactorkit/transactions")
        fun preview(row: Int, name: String, snapshot: JsonElement? = null): JsonObject =
            JsonObject(authority + buildJsonObject {
                snapshot?.let { put("expectedSnapshotHash", it) }
                put("operation", "renameSymbol"); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("arguments", buildJsonObject { put("newName", "renamed") })
                put("kotlinRenamePosition", buildJsonObject {
                    put("path", wirePath); put("position", position(source.lines()[row].indexOf(name) + 1, row))
                })
            })
        for ((params, code) in listOf(
            preview(5, "blocked") to "kotlin.renameReferenceCompletenessUnavailable",
            preview(7, "renderScore", JsonPrimitive("0".repeat(64))) to "kotlin.renameAuthorityStale",
        )) {
            val failure = runCatching { call("refactor.preview", params) }.exceptionOrNull() as? JsonRpcException
            assertEquals(JsonPrimitive(code), failure?.data?.jsonObject?.get("refusalCode"), failure.toString())
            assertEquals(before, images())
            assertFalse(Files.exists(journal))
        }
        val plan = call("refactor.preview", preview(if (maven) 1 else 7, "renderScore"))
        assertEquals(JsonPrimitive("PREVIEW"), plan["status"])
        assertEquals(JsonPrimitive("function"), plan["renameTargetKind"])
        assertEquals(JsonPrimitive("top-level-extension"), plan["functionDeclarationKind"])
        assertEquals(JsonPrimitive(3), plan["provenRenameTokenCount"])
        assertEquals(testEvidence?.let(::JsonPrimitive), plan["javaEvidence"])
        assertEquals(testEvidence?.let { JsonPrimitive("test") }, plan["sourceSetKind"])
        assertEquals(buildJsonArray { add(JsonPrimitive(wirePath)) }, plan["affectedFiles"])
        assertEquals(before, images())
        val bindings = plan.getValue("jvmCallableBindings").jsonObject
        val owner = "${packageLine.removePrefix("package ").trim()}.${file.fileName.toString().removeSuffix(".kt")}Kt"
        for ((side, name) in listOf("before" to "renderScore", "after" to "renamed")) {
            assertEquals(buildJsonObject {
                put("kind", "callable"); put("ownerBinaryName", owner); put("memberName", name); put("descriptor", "(Ljava/lang/String;I)I")
            }, bindings[side])
        }
        assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
        val rebound = start()
        assertNotEquals(authority["semanticLease"], rebound["semanticLease"])
        assertEquals(authority["javaContext"], rebound["javaContext"])
        val applied = call("refactor.apply", JsonObject(rebound + ("planId" to plan.getValue("planId"))))
        assertEquals(JsonPrimitive("applied"), applied["status"])
        assertEquals(buildJsonArray {}, applied["diagnostics"])
        val expected = source.replace("fun String.renderScore(", "fun String.renamed(")
            .replace("\"abc\".renderScore(", "\"abc\".renamed(")
            .replace("\"defg\".renderScore(", "\"defg\".renamed(")
        assertEquals(expected, Files.readString(file))
        assertEquals(before.filterKeys { it != relative }, images().filterKeys { it != relative })
        val transaction = applied.getValue("transactionId")
        val persisted = Files.readString(journal.resolve(transaction.jsonPrimitive.content + ".json"))
        assertTrue("kotlinCleanRollbackSnapshot" in persisted)
        val undone = call("patch.rollback", buildJsonObject { put("transactionId", transaction) })
        assertEquals(JsonPrimitive("rolledBack"), undone["status"])
        assertEquals(buildJsonArray {}, undone["diagnostics"])
        assertEquals(before, images())
    }

    private fun verifyPrivateMemberFunctionRename(
        daemon: DaemonSession,
        start: () -> JsonObject,
        authority: JsonObject,
        path: String,
        testEvidence: String?,
    ) {
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
        val scope = if (testEvidence == null) "kotlinSavedPrivate" else "kotlinSavedTestPrivate"
        for ((method, flag) in listOf(
            "refactor.preview" to "${scope}MemberFunctionCursorRename",
            "refactor.preview" to "kotlinSavedPrivateRenameLeaseRebind",
            "refactor.apply" to "${scope}MemberFunctionRenameVerifiedApply",
            "patch.rollback" to "kotlinSavedTestPrivateRenameRollbackDiagnostics",
        )) {
            val features = methods.single { it["name"] == JsonPrimitive(method) }.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), features[flag])
        }
        val file = root.resolve(path)
        val original = Files.readString(file)
        val lines = original.lines()
        fun preview(marker: String, token: String, replacement: String) = JsonObject(authority + buildJsonObject {
            val row = lines.indexOfFirst { marker in it }
            assertTrue(row >= 0)
            put("operation", "renameSymbol")
            put("languageId", "kotlin")
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            put("kotlinRenamePosition", buildJsonObject {
                put("path", path); put("position", position(lines[row].indexOf(token) + 1, row))
            })
            put("arguments", buildJsonObject { put("newName", replacement) })
        })
        val declared = "calculate(value: Int): Int = value + 1"
        val callSite = "this.calculate(20)"
        val journal = root.resolve(".refactorkit/transactions")
        for ((request, code) in listOf(
            preview(declared, "calculate", "occupied") to "kotlin.renameConflict",
            preview("private fun blocked", "blocked", "unblocked") to "kotlin.renameReferenceCompletenessUnavailable",
            JsonObject(preview(callSite, "calculate", "renamed") + ("expectedSnapshotHash" to JsonPrimitive("0".repeat(64)))) to
                "kotlin.renameAuthorityStale",
        )) {
            val failure = runCatching { call("refactor.preview", request) }.exceptionOrNull() as? JsonRpcException
            assertEquals(JsonPrimitive(code), failure?.data?.jsonObject?.get("refusalCode"), failure.toString())
            assertEquals(before, images())
            assertFalse(Files.exists(journal))
        }
        val plan = call("refactor.preview", preview(if (maven) declared else callSite, "calculate", "renamed"))
        assertEquals(JsonPrimitive("PREVIEW"), plan["status"])
        assertEquals(JsonPrimitive("function"), plan["renameTargetKind"])
        assertEquals(JsonPrimitive("member"), plan["functionDeclarationKind"])
        assertEquals(JsonPrimitive(3), plan["provenRenameTokenCount"])
        assertEquals(testEvidence?.let(::JsonPrimitive), plan["javaEvidence"])
        assertEquals(if (testEvidence == null) null else JsonPrimitive("test"), plan["sourceSetKind"])
        assertEquals(buildJsonArray { add(JsonPrimitive(path)) }, plan["affectedFiles"])
        assertEquals(before, images())
        assertFalse(Files.exists(journal))

        assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
        val rebound = start()
        assertNotEquals(authority["semanticLease"], rebound["semanticLease"])
        assertEquals(authority["javaContext"], rebound["javaContext"])
        val applied = call("refactor.apply", JsonObject(rebound + ("planId" to plan.getValue("planId"))))
        assertEquals(JsonPrimitive("applied"), applied["status"])
        assertEquals(buildJsonArray {}, applied["diagnostics"])
        assertEquals(original.replace(declared, declared.replace("calculate", "renamed"))
            .replace("this.calculate(20)", "this.renamed(20)").replace("+ calculate(20)", "+ renamed(20)"), Files.readString(file))
        val relativeFile = root.relativize(file)
        assertEquals(before.filterKeys { it != relativeFile }, images().filterKeys { it != relativeFile })

        val transaction = applied.getValue("transactionId")
        val persisted = Files.readString(journal.resolve(transaction.jsonPrimitive.content + ".json"))
        assertTrue("kotlinCleanRollbackSnapshot" in persisted)
        val undone = call("patch.rollback", buildJsonObject { put("transactionId", transaction) })
        assertEquals(JsonPrimitive("rolledBack"), undone["status"])
        assertEquals(buildJsonArray {}, undone["diagnostics"])
        assertEquals(before, images())
    }

    private fun verifyPrivatePropertyRename(
        daemon: DaemonSession,
        start: () -> JsonObject,
        authority: JsonObject,
        path: String,
        testEvidence: String?,
        form: PropertyRenameForm,
    ) {
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
        val scope = if (testEvidence == null) "kotlinSavedPrivate" else "kotlinSavedTestPrivate"
        val operationFlags = mutableListOf(
            "refactor.preview" to "$scope${form.capabilitySubject}CursorRename",
            "refactor.preview" to "kotlinSavedPrivateRenameLeaseRebind",
            "refactor.apply" to "${scope}RenameVerifiedApply",
        )
        if (form != PropertyRenameForm.TOP_LEVEL) {
            operationFlags += "refactor.apply" to "$scope${form.capabilitySubject}RenameVerifiedApply"
        }
        for ((method, flag) in operationFlags) {
            val features = methods.single { it["name"] == JsonPrimitive(method) }.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), features[flag])
        }

        val file = root.resolve(path)
        val original = Files.readString(file)
        val lines = original.lines()
        var current = authority
        fun preview(occurrence: String, token: String, replacement: String) = JsonObject(current + buildJsonObject {
            val row = lines.indexOfFirst { it.trimStart().startsWith(occurrence) }
            put("operation", "renameSymbol")
            put("languageId", "kotlin")
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            put("kotlinRenamePosition", buildJsonObject {
                put("path", path)
                put("position", position(lines[row].indexOf(token) + 1, row))
            })
            put("arguments", buildJsonObject { put("newName", replacement) })
        })
        val refusalCases = mutableListOf(
            preview("return", "renameSeed", "occupiedName") to "kotlin.renameConflict",
            preview("private var compoundValue", "compoundValue", "movedCompound") to "kotlin.renameReferenceCompletenessUnavailable",
            JsonObject(preview("return", "renameSeed", "stableValue") +
                ("expectedSnapshotHash" to JsonPrimitive("0".repeat(64)))) to "kotlin.renameAuthorityStale",
        )
        if (form.declarationKind == "constructor") {
            refusalCases += preview("private class UnqualifiedCounter", "unsupportedPrimary", "movedPrimary") to
                "kotlin.renameReferenceCompletenessUnavailable"
        }
        for ((request, code) in refusalCases) {
            val error = runCatching { call("refactor.preview", request) }.exceptionOrNull() as? JsonRpcException
            assertEquals(JsonPrimitive(code), error?.data?.jsonObject?.get("refusalCode"), error.toString())
        }
        assertEquals(before, images())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))

        val renamedVal = original.replace("*/ renameSeed: Int", "*/ stableValue: Int").replace("*/ renameSeed +", "*/ stableValue +")
        val renamedVar = original.replace("private var renameCounter:", "private var runningValue:")
            .replace("renameCounter = renameCounter +", "runningValue = runningValue +")
            .replace("renameSeed + renameCounter +", "renameSeed + runningValue +")
        val cases = when (form) {
            PropertyRenameForm.TOP_LEVEL -> listOf(
                Triple(preview("return", "renameSeed", "stableValue"), "val", renamedVal),
                Triple(preview("private var renameCounter", "renameCounter", "runningValue"), "var", renamedVar),
            )
            PropertyRenameForm.TOP_LEVEL_COMPOUND -> listOf(
                Triple(
                    preview(if (maven) "private var ownedCounter" else "/* 😀 */ ++", "ownedCounter", "runningValue"),
                    "var",
                    original.replace("private var ownedCounter:", "private var runningValue:")
                        .replace("ownedCounter += 2", "runningValue += 2")
                        .replace("++ownedCounter", "++runningValue")
                        .replace("ownedCounter--", "runningValue--")
                        .replace("ownedCounter = ownedCounter +", "runningValue = runningValue +")
                        .replace("return ownedCounter +", "return runningValue +"),
                ),
            )
            PropertyRenameForm.MEMBER -> listOf(
                Triple(
                    preview(if (maven) "private val heldValue: Int = 10" else "return /* 😀 */ this.heldValue", "heldValue", "stableValue"),
                    "val",
                    original.replace("private val heldValue: Int = 10", "private val stableValue: Int = 10")
                        .replace("this.heldValue", "this.stableValue"),
                ),
                Triple(
                    preview(if (maven) "private var heldCounter: Int = 20" else "/* 😀 */ this.heldCounter", "heldCounter", "runningValue"),
                    "var",
                    original.replace("private var heldCounter: Int = 20", "private var runningValue: Int = 20")
                        .replace("this.heldCounter", "this.runningValue"),
                ),
            )
            PropertyRenameForm.MEMBER_COMPOUND -> listOf(
                Triple(
                    preview(if (maven) "private var heldCounter: Int = 20" else "/* 😀 */ ++this.heldCounter", "heldCounter", "runningValue"),
                    "var",
                    original.replace("private var heldCounter: Int = 20", "private var runningValue: Int = 20")
                        .replace("this.heldCounter", "this.runningValue"),
                ),
            )
            PropertyRenameForm.CONSTRUCTOR_COMPOUND -> listOf(
                Triple(
                    preview(if (maven) "/* 😀 */ ++this.ownedCounter" else "fun stored()", "ownedCounter", "runningValue"),
                    "var",
                    original.replace("private var ownedCounter:", "private var runningValue:")
                        .replace("this.ownedCounter", "this.runningValue")
                        .replace("StoredCounter(ownedCounter =", "StoredCounter(runningValue ="),
                ),
            )
            PropertyRenameForm.CONSTRUCTOR -> {
                val fixed = when {
                    !maven -> "fun fixed()"
                    testEvidence == "attested-main-output" -> "fun value(): Int = this.ownedValue"
                    else -> "private class FixedCounter"
                }
                val stored = when {
                    !maven -> "fun stored()"
                    testEvidence == "attested-main-output" -> "fun value(): Int = this.ownedCounter"
                    else -> "private class StoredCounter"
                }
                listOf(
                    Triple(
                        preview(fixed, "ownedValue", "stableValue"), "val",
                        original.replace("private val ownedValue:", "private val stableValue:")
                            .replace("this.ownedValue", "this.stableValue")
                            .replace("FixedCounter(ownedValue =", "FixedCounter(stableValue ="),
                    ),
                    Triple(
                        preview(stored, "ownedCounter", "runningValue"), "var",
                        original.replace("private var ownedCounter:", "private var runningValue:")
                            .replace("this.ownedCounter", "this.runningValue")
                            .replace("StoredCounter(ownedCounter =", "StoredCounter(runningValue ="),
                    ),
                )
            }
        }
        for ((request, mutability, expected) in cases) {
            val plan = call("refactor.preview", JsonObject(request + current))
            assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
            assertEquals(JsonPrimitive("property"), plan["renameTargetKind"])
            assertEquals(JsonPrimitive(form.declarationKind), plan["propertyDeclarationKind"])
            val compoundCount = if (form in setOf(
                    PropertyRenameForm.TOP_LEVEL_COMPOUND, PropertyRenameForm.MEMBER_COMPOUND, PropertyRenameForm.CONSTRUCTOR_COMPOUND,
                )) 3 else null
            val namedCount = if (form.declarationKind == "constructor") 1 else null
            assertEquals(compoundCount?.let(::JsonPrimitive), plan["provenReadWriteTokenCount"])
            assertEquals(namedCount?.let(::JsonPrimitive), plan["provenNamedArgumentTokenCount"])
            assertEquals(JsonPrimitive(mutability), plan["propertyMutability"])
            val total = (if (mutability == "val") 2 else 4) + (compoundCount ?: 0) + (namedCount ?: 0)
            assertEquals(JsonPrimitive(total), plan["provenRenameTokenCount"])
            assertEquals(testEvidence?.let(::JsonPrimitive), plan["javaEvidence"])
            assertEquals(testEvidence?.let { JsonPrimitive("test") }, plan["sourceSetKind"])
            assertEquals(listOf(JsonPrimitive(path)), plan.getValue("affectedFiles").jsonArray.toList())
            assertEquals(before, images())
            assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
            val renewed = start()
            assertEquals(current["expectedSnapshotHash"], renewed["expectedSnapshotHash"])
            assertTrue(current["semanticLease"] != renewed["semanticLease"])
            val applied = call("refactor.apply", JsonObject(renewed + ("planId" to plan.getValue("planId"))))
            assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
            assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
            assertEquals(expected, Files.readString(file))
            assertEquals(before - setOf(Path.of(path)), images() - setOf(Path.of(path)))
            val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
            assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
            assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
            assertEquals(before, images())
            current = start()
        }
    }

    private fun verifyKotlinTestLexicalRename(
        daemon: DaemonSession,
        start: () -> JsonObject,
        authority: JsonObject,
        path: String,
        cold: Boolean,
    ) {
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
        for ((method, flag) in listOf(
            "refactor.preview" to "kotlinSavedTestParameterCursorRename",
            "refactor.preview" to "kotlinSavedTestLocalVariableCursorRename",
            "refactor.preview" to "kotlinSavedPrivateRenameLeaseRebind",
            "refactor.apply" to "kotlinSavedTestPrivateRenameVerifiedApply",
        )) {
            val features = methods.single { it["name"] == JsonPrimitive(method) }.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), features[flag])
        }
        val file = root.resolve(path)
        val original = Files.readString(file)
        val lines = original.lines()
        val journal = root.resolve(".refactorkit/transactions")
        val selections = listOf(
            Triple("lexicalTestParameter", "ownedLexical(lexicalTestParameter =", 3),
            Triple("lexicalTestVal", "return lexicalTestVal", 2),
            Triple("lexicalTestCounter", "lexicalTestCounter = lexicalTestCounter", 4),
        )
        var current = authority
        for ((token, occurrence, count) in selections) {
            val row = lines.indexOfFirst { occurrence in it }
            val newName = token + "Renamed"
            val plan = call("refactor.preview", JsonObject(current + buildJsonObject {
                put("operation", "renameSymbol"); put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("kotlinRenamePosition", buildJsonObject {
                    put("path", path); put("position", position(lines[row].indexOf(token) + 1, row))
                })
                put("arguments", buildJsonObject { put("newName", newName) })
            }))
            assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
            assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
            assertEquals(JsonPrimitive("test"), plan["sourceSetKind"])
            assertEquals(JsonPrimitive(if (cold) "saved-main-source-classes" else "attested-main-output"), plan["javaEvidence"])
            assertEquals(JsonPrimitive(count), plan["provenRenameTokenCount"])
            assertEquals(listOf(JsonPrimitive(path)), plan.getValue("affectedFiles").jsonArray.toList())
            assertEquals(before, images())
            val planId = "planId" to plan.getValue("planId")
            assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
            val renewed = start()
            assertEquals(current["javaContext"], renewed["javaContext"])
            assertEquals(current["expectedSnapshotHash"], renewed["expectedSnapshotHash"])
            assertTrue(current["semanticLease"] != renewed["semanticLease"])
            val applied = call("refactor.apply", JsonObject(renewed + planId))
            assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
            assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
            assertEquals(original.replace(token, newName), Files.readString(file))
            assertEquals(before - setOf(Path.of(path)), images() - setOf(Path.of(path)))
            val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
            assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
            assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
            assertEquals(before, images())
            current = start()
        }
        assertTrue(Files.isDirectory(journal))
        if (cold) Files.walk(root).use { paths ->
            assertFalse(paths.anyMatch { it.toString().endsWith(".class") || it.toString().endsWith(".kotlin_module") })
        }
    }

    private fun verifyKotlinTestRename(
        daemon: DaemonSession,
        start: () -> JsonObject,
        authority: JsonObject,
        path: String,
        lines: List<String>,
        mode: String,
    ) {
        fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
        val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
        for ((method, flag) in listOf("refactor.preview" to "kotlinSavedTestPrivateCursorRename",
            "refactor.apply" to "kotlinSavedTestPrivateRenameVerifiedApply")) {
            val flags = methods.single { it["name"] == JsonPrimitive(method) }.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), flags[flag])
        }
        val cold = !mode.endsWith("-warm")
        val caretLine = if (cold) 3 else 1
        fun request(current: JsonObject) = JsonObject(current + buildJsonObject {
            put("operation", "renameSymbol"); put("languageId", "kotlin")
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            put("kotlinRenamePosition", buildJsonObject {
                put("path", path); put("position", position(lines[caretLine].indexOf("ownedSeed"), caretLine))
            })
            put("arguments", buildJsonObject { put("newName", "renamedTestSeed") })
        })
        val journal = root.resolve(".refactorkit/transactions")
        val source = root.resolve(path)
        val original = Files.readString(source)
        if (mode.endsWith("-opaque")) {
            val failure = runCatching { call("refactor.preview", request(authority)) }.exceptionOrNull() as? JsonRpcException
            assertEquals(JsonPrimitive("kotlin.renameReferenceCompletenessUnavailable"), failure?.data?.jsonObject?.get("refusalCode"))
            assertFalse(Files.exists(journal))
            return
        }
        val initial = call("refactor.preview", request(authority))
        assertEquals(JsonPrimitive("PREVIEW"), initial["status"], initial.toString())
        assertEquals(JsonPrimitive("managed-stable"), initial["managedWriteAuthority"])
        assertEquals(JsonPrimitive("test"), initial["sourceSetKind"])
        assertEquals(JsonPrimitive(if (cold) "saved-main-source-classes" else "attested-main-output"), initial["javaEvidence"])
        assertEquals(JsonPrimitive(2), initial["provenRenameTokenCount"])
        assertEquals(listOf(JsonPrimitive(path)), initial.getValue("affectedFiles").jsonArray.toList())
        assertEquals(before, images())
        assertFalse(Files.exists(journal))
        val (plan, liveAuthority) = if (mode.startsWith("test-rename-rollback-")) {
            initial to authority
        } else {
            val changed = "$original\n"
            Files.writeString(source, changed)
            val drifted = runCatching { call("refactor.apply",
                JsonObject(authority + ("planId" to initial.getValue("planId")))) }.exceptionOrNull() as? JsonRpcException
            assertTrue(drifted?.data?.jsonObject?.get("refusalCode") != null)
            assertEquals(changed, Files.readString(source))
            assertFalse(Files.exists(journal))
            Files.writeString(source, original)
            call("kotlin.semantic.stop")
            val revived = start()
            call("refactor.preview", request(revived)) to revived
        }
        assertEquals(JsonPrimitive("PREVIEW"), plan["status"])
        val applied = call("refactor.apply", JsonObject(liveAuthority + ("planId" to plan.getValue("planId"))))
        assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
        assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
        val expected = original.replace("private fun ownedSeed(", "private fun renamedTestSeed(")
            .replace("*/ ownedSeed() +", "*/ renamedTestSeed() +")
        assertEquals(expected, Files.readString(source))
        assertEquals(before - setOf(Path.of(path)), images() - setOf(Path.of(path)))
        val unrelated = source.resolveSibling("SeparateTest.kt")
        val unrelatedOriginal = Files.readString(unrelated)
        val withDrift = mode.endsWith("-drift")
        if (withDrift) Files.writeString(unrelated, "$unrelatedOriginal\n")
        val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
        assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
        assertEquals(original, Files.readString(source))
        val diagnostics = rollback.getValue("diagnostics").jsonArray
        if (withDrift) {
            assertEquals(JsonPrimitive("kotlin.rollbackDiagnosticsAuthorityUnavailable"), diagnostics.single().jsonObject["code"])
            assertEquals("$unrelatedOriginal\n", Files.readString(unrelated))
            Files.writeString(unrelated, unrelatedOriginal)
        } else {
            assertTrue(diagnostics.isEmpty(), rollback.toString())
        }
        assertEquals(before, images())
        if (cold) Files.walk(root).use { paths ->
            assertFalse(paths.anyMatch { it.toString().endsWith(".class") || it.toString().endsWith(".kotlin_module") })
        }
    }

    private fun verifyKotlinTestStructure(
        daemon: DaemonSession,
        authority: JsonObject,
        path: String,
        destination: String,
        lines: List<String>,
        implementationLines: List<String>,
        cold: Boolean,
        broken: Boolean,
    ) {
        fun query(kind: String, row: Int, name: String): JsonObject {
            val request = JsonObject(authority + buildJsonObject {
                put("requestId", "$kind-TEST-$row")
                put("kind", kind); put("languageId", "kotlin"); put("path", path)
                put("position", position(lines[row].indexOf(name), row))
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
            })
            val result = daemon.dispatch("intelligence.query", request).jsonObject
            if (broken) {
                assertEquals(JsonPrimitive("refused"), result["status"], result.toString())
                assertEquals(JsonPrimitive(kind.let { "kotlin." + it + "Unavailable" }), result["error"]?.jsonObject?.get("code"))
                assertFalse("items" in result || "scopeComplete" in result)
            } else {
                assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                assertEquals(JsonPrimitive("test"), result["sourceSetKind"])
                assertEquals(JsonPrimitive(if (cold) "saved-main-source-classes" else "attested-main-output"), result["javaEvidence"])
                assertEquals(JsonPrimitive("partial"), result["completeness"])
                assertEquals(JsonPrimitive(false), result["complete"])
                assertEquals(JsonPrimitive(true), result["scopeComplete"])
                val declared = result.getValue("root").jsonObject
                assertEquals(JsonPrimitive(name), declared["name"])
                assertEquals(JsonPrimitive(path), declared.getValue("location").jsonObject["path"])
                assertEquals(JsonPrimitive(sha(Files.readAllBytes(root.resolve(path)))), declared["contentSha256"])
            }
            return result
        }
        val direct = query("implementations", 2, "Port")
        val hierarchy = query("typeHierarchy", 4, "Port")
        if (broken) return

        fun checkItems(result: JsonObject, expected: Map<String, String>) {
            val items = result.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(expected.size, items.size, result.toString())
            for (item in items) {
                val symbol = item.getValue("symbol").jsonObject
                val name = symbol.getValue("name").jsonPrimitive.content
                assertEquals(JsonPrimitive(expected.getValue(name)), item["relation"])
                val parent = name == "BasePort"
                val file = if (parent) path else destination
                val row = if (parent || name == "TestImpl") 1 else 2
                val column = (if (parent) lines else implementationLines)[row].indexOf(name)
                assertEquals(buildJsonObject {
                    put("path", file)
                    put("range", buildJsonObject { put("start", position(column, row)); put("end", position(column + name.length, row)) })
                }, symbol["location"])
                assertEquals(JsonPrimitive(sha(Files.readAllBytes(root.resolve(file)))), symbol["contentSha256"])
            }
        }
        checkItems(direct, mapOf("TestImpl" to "concreteType"))
        checkItems(hierarchy, mapOf("BasePort" to "supertype", "TestImpl" to "subtype", "IndirectTestImpl" to "subtype"))
        if (!cold) {
            checkItems(query("implementations", 3, "EmptyPort"), emptyMap())
            checkItems(query("typeHierarchy", 3, "EmptyPort"), emptyMap())
        }
    }

    private fun verifyKotlinTestImport(
        daemon: DaemonSession,
        authority: JsonObject,
        path: String,
        namespace: String,
        cold: Boolean,
        qualifiedName: String,
        ambiguous: Boolean,
    ) {
        val name = qualifiedName.substringAfterLast('.')
        val line = "private val candidate: $name? = null"
        val text = "package $namespace\n\n$line\n"
        val digest = sha(text.toByteArray(Charsets.UTF_8))
        val request = JsonObject(authority + buildJsonObject {
            put("requestId", "test-draft-import")
            put("kind", "quickFix"); put("languageId", "kotlin"); put("path", path)
            put("position", position(line.indexOf(name), 2))
            put("expectedDocumentVersion", 32); put("expectedDocumentSha256", digest)
            put("sourceAuthority", buildJsonObject {
                put("kind", "immutable-editor-overlay")
                put("documents", buildJsonArray { add(buildJsonObject {
                    put("path", path); put("version", 32); put("content", text)
                }) })
            })
        })
        fun query(params: JsonObject) = daemon.dispatch("intelligence.query", params).jsonObject
        val result = query(request)
        if (ambiguous) {
            assertEquals(JsonPrimitive("refused"), result["status"], result.toString())
            assertEquals(JsonPrimitive("kotlin.missingImportAmbiguous"), result["error"]?.jsonObject?.get("code"))
            assertFalse("actions" in result)
            return
        }
        assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
        assertEquals(JsonPrimitive("test"), result["sourceSetKind"])
        assertEquals(JsonPrimitive(if (cold) "saved-main-source-classes" else "attested-main-output"), result["javaEvidence"])
        val document = result.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(path), document["path"])
        assertEquals(JsonPrimitive(32), document["version"])
        assertEquals(JsonPrimitive(digest), document["contentSha256"])
        val action = result.getValue("actions").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(path), action["path"])
        assertEquals(JsonPrimitive("editor-buffer"), action["writeAuthority"])
        assertEquals(JsonPrimitive(qualifiedName), action["qualifiedName"])
        val edit = action.getValue("edit").jsonObject
        assertEquals(buildJsonObject { put("start", position(0, 1)); put("end", position(0, 1)) }, edit["range"])
        assertEquals(JsonPrimitive("\nimport $qualifiedName\n"), edit["newText"])
        assertFalse("planId" in result || "transactionId" in result)
        for ((key, value) in listOf("expectedDocumentVersion" to JsonPrimitive(31),
            "expectedDocumentSha256" to JsonPrimitive("0".repeat(64)))) {
            val stale = query(JsonObject(request + (key to value)))
            assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), stale["error"]?.jsonObject?.get("code"))
            assertFalse("actions" in stale)
        }
    }

    private fun verifyKotlinTestDraft(
        daemon: DaemonSession,
        authority: JsonObject,
        path: String,
        namespace: String,
        cold: Boolean,
    ) {
        val line = "fun both(): String = /* 😀 */ Greeter.message() + fixture.testonly.TestOnly.token()"
        val incomplete = "fun prefix(): String = localDraftJo(\"x\", 7)"
        val text = "package $namespace\nprivate fun localDraftJoin(text: String, count: Int): String = text + count\n$line\n$incomplete\n"
        val valid = text.replace("localDraftJo(\"x\", 7)", "localDraftJoin(\"x\", 7)")
        fun request(kind: String, draft: String, row: Int, column: Int, version: Int) = JsonObject(authority + buildJsonObject {
            put("requestId", "test-draft-$version")
            put("kind", kind); put("languageId", "kotlin"); put("path", path)
            put("position", position(column, row))
            put("expectedDocumentVersion", version)
            put("expectedDocumentSha256", sha(draft.toByteArray(Charsets.UTF_8)))
            put("sourceAuthority", buildJsonObject {
                put("kind", "immutable-editor-overlay")
                put("documents", buildJsonArray { add(buildJsonObject {
                    put("path", path); put("version", version); put("content", draft)
                }) })
            })
        })
        fun query(kind: String, draft: String, row: Int, column: Int, version: Int): JsonObject {
            val response = daemon.dispatch("intelligence.query", request(kind, draft, row, column, version)).jsonObject
            assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
            assertEquals(JsonPrimitive("test"), response["sourceSetKind"])
            assertEquals(JsonPrimitive(if (cold) "saved-main-source-classes" else "attested-main-output"), response["javaEvidence"])
            val source = response.getValue("sourceAuthority").jsonObject
            assertEquals(authority["expectedSnapshotHash"], source["baseSnapshotHash"])
            val document = source.getValue("documents").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(path), document["path"])
            assertEquals(JsonPrimitive(version), document["version"])
            assertEquals(JsonPrimitive(sha(draft.toByteArray(Charsets.UTF_8))), document["contentSha256"])
            assertFalse("planId" in response || "transactionId" in response)
            return response
        }
        val prefixColumn = incomplete.indexOf("localDraftJo")
        val completion = query("completion", text, 3, prefixColumn + "localDraftJo".length, 21)
        val item = completion.getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("localDraftJoin"), item["label"])
        assertEquals(buildJsonObject {
            put("start", position(prefixColumn, 3))
            put("end", position(prefixColumn + "localDraftJo".length, 3))
        }, item["replacementRange"])
        val candidates = listOf(
            "message" to "$namespace.Greeter#message()Ljava/lang/String;",
            "token" to "fixture.testonly.TestOnly#token()Ljava/lang/String;",
        )
        for ((index, candidate) in candidates.withIndex()) {
            val (name, label) = candidate
            val start = line.indexOf(name)
            val hover = query("hover", valid, 2, start, 22 + index)
            assertEquals(JsonPrimitive(label), hover.getValue("contents").jsonArray.single().jsonObject["value"])
            assertEquals(buildJsonObject {
                put("start", position(start, 2)); put("end", position(start + name.length, 2))
            }, hover["range"])
        }
        val hoverRequest = request("hover", valid, 2, line.indexOf("message"), 24)
        val stale = listOf("expectedDocumentVersion" to JsonPrimitive(23), "expectedDocumentSha256" to JsonPrimitive("0".repeat(64)))
        for ((key, value) in stale) {
            val response = daemon.dispatch("intelligence.query", JsonObject(hoverRequest + (key to value))).jsonObject
            assertEquals(JsonPrimitive("refused"), response["status"], response.toString())
            assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), response["error"]?.jsonObject?.get("code"))
        }
    }

    private fun withSavedRefactoringDaemon(
        repository: String? = null,
        action: (DaemonSession, () -> JsonObject) -> Unit,
    ) {
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        DaemonSession().use { daemon ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val opened = call("project.open", buildJsonObject {
                put("root", root.toString())
                if (maven) put("mavenRepository", repository ?: setting("MAVEN_REPOSITORY"))
            })
            if (!maven) {
                val sync = call("project.sync", buildJsonObject {
                    put("buildSystem", "gradle"); put("allowBuildExecution", true)
                    put("expectedSnapshotHash", opened.getValue("snapshotHash"))
                    put("gradleExecutable", setting("GRADLE"))
                    put("gradleUserHome", Files.createDirectory(temp.resolve("gradle-refactoring-home")).toString())
                    put("sdkHome", compiler.getValue("jdkHome"))
                })
                assertEquals(JsonPrimitive("synchronized"), sync["status"], sync.toString())
            }
            fun start(): JsonObject {
                val session = call("kotlin.semantic.start", compiler)
                val snapshot = session.getValue("snapshotHash")
                val context = call("project.context.aggregate", buildJsonObject {
                    put("sdkHome", compiler.getValue("jdkHome")); put("expectedSnapshotHash", snapshot)
                })
                assertEquals(JsonPrimitive("available"), context["status"], context.toString())
                return buildJsonObject {
                    put("expectedSnapshotHash", snapshot)
                    put("expectedIndexGeneration", call("index.status").getValue("generation"))
                    put("semanticLease", session.getValue("semanticLease"))
                    put("javaContext", buildJsonObject {
                        put("sdkHome", compiler.getValue("jdkHome"))
                        put("expectedContextHash", context.getValue("contextHash"))
                        put("contextSchemaVersion", context.getValue("schemaVersion"))
                    })
                }
            }
            action(daemon, ::start)
        }
    }

    private fun installScopedImportFixture(): Pair<Path, Path> {
        val artifacts = linkedMapOf(
            "import-types" to listOf("BinaryWidget", "Clash", "DuplicateWidget"),
            "import-duplicate" to listOf("DuplicateWidget"),
        ).mapValues { (artifact, classNames) ->
            val classes = Files.createDirectory(temp.resolve(artifact))
            val inputs = classNames.map { name ->
                Files.writeString(classes.resolve("$name.java"), "package external.widgets; public final class $name {}")
            }
            val javac = requireNotNull(ToolProvider.getSystemJavaCompiler())
            assertEquals(0, javac.run(null, null, null, "-d", classes.toString(), *inputs.map(Path::toString).toTypedArray()))
            classes.resolve("$artifact.jar").also { jar ->
                JarOutputStream(Files.newOutputStream(jar)).use { output ->
                    for (name in classNames) {
                        val entry = "external/widgets/$name.class"
                        output.putNextEntry(JarEntry(entry))
                        Files.copy(classes.resolve(entry), output)
                        output.closeEntry()
                    }
                }
            }
        }
        fun fixture(path: String, contents: String) {
            val file = root.resolve(path)
            Files.createDirectories(file.parent)
            Files.writeString(file, contents)
        }
        fixture("shared/src/main/java/workspace/shared/SourceWidget.java",
            "package workspace.shared; public final class SourceWidget {}")
        fixture("shared/src/main/java/workspace/shared/Clash.java",
            "package workspace.shared; public final class Clash {}")
        val hidden = if (maven) "hidden" else "app"
        fixture("$hidden/src/main/java/workspace/hidden/HiddenWidget.java",
            "package workspace.hidden; public final class HiddenWidget {}")
        val kotlinRoot = if (maven) "app" else "lib"
        fixture("$kotlinRoot/src/main/kotlin/workspace/local/LocalWidget.kt",
            "package workspace.local\nclass LocalWidget\nprivate val existing: LocalWidget? = null\n")

        val offline = Path.of(setting("MAVEN_REPOSITORY"))
        if (!maven) {
            val settings = root.resolve("settings.gradle")
            Files.writeString(settings, "\ninclude 'shared'\n", StandardOpenOption.APPEND)
            fixture("shared/build.gradle", "plugins { id 'java-library' }\njava { toolchain { languageVersion = JavaLanguageVersion.of(21) } }\n")
            val files = artifacts.values.joinToString(", ") { JsonPrimitive(it.toString()).toString() }
            Files.writeString(root.resolve("lib/build.gradle"),
                "\ndependencies { implementation project(':shared'); implementation files($files) }\n", StandardOpenOption.APPEND)
            return offline to artifacts.getValue("import-types")
        }
        val reactor = root.resolve("pom.xml")
        Files.writeString(reactor, Files.readString(reactor).replace("</modules>", "<module>shared</module><module>hidden</module></modules>"))
        for (module in listOf("shared", "hidden")) {
            fixture("$module/pom.xml", """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <parent><groupId>ide.mixed</groupId><artifactId>mixed-jvm</artifactId><version>1.0</version></parent>
                  <artifactId>$module</artifactId>
                  <properties><maven.compiler.release>21</maven.compiler.release></properties>
                  <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId>
                    <artifactId>maven-compiler-plugin</artifactId><version>3.14.1</version>
                  </plugin></plugins></build>
                </project>
            """.trimIndent())
        }
        val repository = Files.createDirectory(temp.resolve("import-maven-repository"))
        Files.walk(offline).use { paths ->
            paths.filter { Files.isRegularFile(it) }.forEach { source ->
                val target = repository.resolve(offline.relativize(source))
                Files.createDirectories(target.parent)
                Files.copy(source, target)
            }
        }
        val declarations = artifacts.entries.joinToString("\n") { (artifact, jar) ->
            val location = Files.createDirectories(repository.resolve("fixture/imports/$artifact/1"))
            Files.copy(jar, location.resolve("$artifact-1.jar"))
            val coordinates = "<groupId>fixture.imports</groupId><artifactId>$artifact</artifactId><version>1</version>"
            Files.writeString(location.resolve("$artifact-1.pom"), "<project><modelVersion>4.0.0</modelVersion>$coordinates</project>")
            "<dependency>$coordinates</dependency>"
        }
        val pom = root.resolve("app/pom.xml")
        val shared = "<dependency><groupId>ide.mixed</groupId><artifactId>shared</artifactId><version>1.0</version></dependency>"
        Files.writeString(pom, Files.readString(pom).replace("</dependencies>", "$shared$declarations</dependencies>"))
        val runner = root.resolve("app/src/main/java/pkg/Runner.java")
        Files.writeString(runner, Files.readString(runner).replace("Greeter.message()", "fromJava()"))
        return repository to repository.resolve("fixture/imports/import-types/1/import-types-1.jar")
    }

    @Then("draft assistance returns the exact ranges and refuses stale authority without writing the workspace")
    fun verify() {
        val features = capability.getValue("features").jsonObject
        for (name in listOf("kotlinImmutableEditorOverlayCompletion", "kotlinImmutableEditorOverlayHover", "kotlinImmutableEditorOverlaySignatureHelp")) {
            assertEquals(JsonPrimitive(true), features[name], name)
        }
        val full = "fun draftJoin(text: String, count: Int): String"
        val column = draft.lines()[3].indexOf("draftJoin")
        for ((response, version) in listOf(completion to 17, hover to 18, signature to 18)) {
            assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
            assertEquals(JsonPrimitive("compiler"), response["evidence"])
            assertEquals(expectedContext, response["contextHash"])
            val authority = response.getValue("sourceAuthority").jsonObject
            assertEquals(JsonPrimitive("immutable-editor-overlay"), authority["kind"])
            val document = authority.getValue("documents").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(version), document["version"])
            assertEquals(JsonPrimitive(path), document["path"])
            val content = if (version == 17) draft.replace("draftJoin(\"a\", 7)", "draftJo(\"a\", 7)") else draft
            assertEquals(JsonPrimitive(sha(content.toByteArray())), document["contentSha256"])
        }
        val item = completion.getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("draftJoin"), item["label"])
        assertEquals(JsonPrimitive("draftJoin"), item["insertText"])
        assertEquals(range(column, column + "draftJo".length), item["replacementRange"])
        assertEquals(JsonPrimitive(true), completion["incomplete"])
        assertEquals(range(column, column + "draftJoin".length), hover["range"])
        assertEquals(JsonPrimitive(full), hover.getValue("contents").jsonArray.single().jsonObject["value"])
        assertEquals(JsonPrimitive(1), signature["activeParameter"])
        val signatureRow = signature.getValue("signatures").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(full), signatureRow["label"])
        val parameters = signatureRow.getValue("parameters").jsonArray.map { it.jsonObject }
        assertEquals(listOf("text: String", "count: Int"), parameters.map {
            full.substring(it.getValue("labelStart").jsonPrimitive.content.toInt(), it.getValue("labelEnd").jsonPrimitive.content.toInt())
        })
        assertEquals(JsonPrimitive("intelligence.snapshotStale"), stale.getValue("error").jsonObject["code"])
        assertEquals(JsonPrimitive("java.context.contextStale"), staleContext.getValue("error").jsonObject["code"])
        assertFalse("contents" in stale || "contents" in staleContext)
        assertEquals(before, images())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @Then("the extended assistance uses exact compiler evidence and preserves the workspace")
    fun verifyExtension() {
        assertEquals(before, images())
        if (!savedRefactoringRolledBack) assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
        if (extension.isEmpty()) return
        val features = capability.getValue("features").jsonObject
        for (name in listOf("kotlinDraftOpenCallSignatureHelp", "kotlinDraftReceiverCompletion", "kotlinDraftJvmBindingHover")) {
            assertEquals(JsonPrimitive(true), features[name], name)
        }
        fun result(key: String) = extension.getValue(key).first
        for ((key, facts) in extension) {
            val (response, content, version) = facts
            if (key == "ambiguous") {
                assertEquals(JsonPrimitive("refused"), response["status"], response.toString())
                assertFalse("signatures" in response)
                continue
            }
            assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
            assertEquals(JsonPrimitive("compiler"), response["evidence"])
            assertEquals(expectedContext, response["contextHash"])
            val document = response.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(version), document["version"])
            assertEquals(JsonPrimitive(sha(content.toByteArray())), document["contentSha256"])
        }
        for ((key, parameter) in mapOf("open" to 0, "comma" to 1)) {
            val signature = result(key)
            assertEquals(JsonPrimitive(parameter), signature["activeParameter"])
            assertEquals(JsonPrimitive("fun draftJoin(text: String, count: Int): String"),
                signature.getValue("signatures").jsonArray.single().jsonObject["label"])
        }
        val receiver = result("receiver")
        assertEquals(JsonPrimitive(true), receiver["incomplete"])
        val choice = receiver.getValue("items").jsonArray.single { it.jsonObject["label"] == JsonPrimitive("draftValue") }.jsonObject
        val dot = extension.getValue("receiver").second.lines()[3].length
        assertEquals(range(dot, dot), choice["replacementRange"])
        assertEquals(JsonPrimitive("draftValue()"), choice["insertText"])
        val jvm = result("jvm")
        val column = draft.lines()[4].indexOf("fromJava")
        assertEquals(buildJsonObject {
            put("start", position(column, 4))
            put("end", position(column + "fromJava".length, 4))
        }, jvm["range"])
        val owner = if (maven) "pkg.Runner" else "fixture.Main"
        assertEquals(JsonPrimitive("$owner#fromJava()Ljava/lang/String;"),
            jvm.getValue("contents").jsonArray.single().jsonObject["value"])
        assertEquals(before, images())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @When("a saved Kotlin function rename is requested with {string}")
    fun renameFromSavedCursor(consumer: String) {
        when (consumer) {
            "private top-level property", "private top-level compound property", "private member property",
            "private member compound property", "private constructor property", "private constructor compound property" -> {
                val form = when (consumer) {
                    "private top-level compound property" -> PropertyRenameForm.TOP_LEVEL_COMPOUND
                    "private member property" -> PropertyRenameForm.MEMBER
                    "private member compound property" -> PropertyRenameForm.MEMBER_COMPOUND
                    "private constructor property" -> PropertyRenameForm.CONSTRUCTOR
                    "private constructor compound property" -> PropertyRenameForm.CONSTRUCTOR_COMPOUND
                    else -> PropertyRenameForm.TOP_LEVEL
                }
                prepareSavedKotlinCycle()
                val file = root.resolve(path).resolveSibling("PropertyRename.kt")
                writePrivatePropertyRenameFixture(file, Files.readAllLines(root.resolve(path)).first(), "Greeter.message().length", form)
                before = images()
                withSavedRefactoringDaemon { daemon, start ->
                    verifyPrivatePropertyRename(daemon, start, start(), root.relativize(file).joinToString("/"), testEvidence = null, form = form)
                }
                return
            }
            "private member function" -> {
                prepareSavedKotlinCycle()
                val file = root.resolve(path).resolveSibling("MemberFunctionRename.kt")
                writePrivateMemberFunctionFixture(file, Files.readAllLines(root.resolve(path)).first())
                before = images()
                withSavedRefactoringDaemon { daemon, start ->
                    verifyPrivateMemberFunctionRename(daemon, start, start(),
                        root.relativize(file).joinToString("/"), testEvidence = null)
                }
                return
            }
            "private extension function" -> return renamePrivateExtension()
            "public JVM property" -> return renamePublicJvmProperties()
            "public JVM property with downstream callers" -> return renamePublicJvmProperties(downstream = true)
            "public JVM function" -> return publicJvmRename(type = false)
            "public JVM member function" -> return renamePublicJvmOverload(extension = false)
            "public JVM extension function" -> return renamePublicJvmOverload(extension = true)
            "public JVM type" -> return publicJvmRename(type = true)
            "public JVM type with Int constructor" -> return publicJvmRename(type = true, intConstructor = true)
            "public JVM type with explicit imports" -> return publicJvmRename(type = true, intConstructor = true, explicitImports = true)
            "public JVM type with an import alias" ->
                return publicJvmRename(type = true, intConstructor = true, explicitImports = true, aliasedImport = true)
            "public JVM type with downstream callers" ->
                return publicJvmRename(type = true, intConstructor = true, explicitImports = true, downstream = true)
        }
        if (consumer.startsWith("test-rename-")) {
            savedKotlinTestReads(consumer)
            return
        }
        val packageLine = Files.readAllLines(root.resolve(path)).first()
        val java = if (maven) "Runner" else "Main"
        val source = root.resolve(path)
        val old = if (consumer == "local variable") """
            $packageLine
            private fun hidden(): String {
                var lexicalSeed = "kotlin"
                lexicalSeed = lexicalSeed + "!"
                return lexicalSeed
            }
            private fun other(lexicalSeed: String): String = lexicalSeed
            private fun collision(): String = "occupied"
            object Greeter {
                @JvmStatic fun message(): String {
                    val marker = "😀"; return $java.fromJava() + hidden() + other(lexicalSeed = "other") + marker
                }
            }
        """.trimIndent() + "\n" else if (consumer == "parameter") """
            $packageLine
            private fun hidden(lexicalSeed: String): String = lexicalSeed
            private fun other(lexicalSeed: String): String = lexicalSeed
            fun exposed(publicInput: String): String = publicInput
            private fun collision(): String = "occupied"
            object Greeter {
                @JvmStatic fun message(): String {
                    val marker = "😀"; return $java.fromJava() + hidden(lexicalSeed = "kotlin") + other(lexicalSeed = "other") + marker
                }
            }
        """.trimIndent() + "\n" else """
            $packageLine
            private fun hidden(): String = "kotlin"
            private fun collision(): String = "occupied"
            private object Other { fun hidden(): String = "other" }
            object Greeter {
                @JvmStatic fun message(): String {
                    val marker = "😀"; return $java.fromJava() + hidden() + Other.hidden() + marker
                }
            }
        """.trimIndent() + "\n"
        val original = if (consumer == "callable ref") old + "private val opaque = ::hidden\n" else old
        Files.writeString(source, original)
        if (consumer == "opaque Java") {
            val javaSource = root.resolve(if (maven) "app/src/main/java/pkg/Runner.java" else "src/main/java/fixture/Main.java")
            Files.writeString(javaSource, Files.readString(javaSource).replace("static String fromJava()",
                "static final String MEMBER = \"hidden\"; static String fromJava()"))
        }
        before = images()
        val configuredCompiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        val changedDependency = if (consumer == "changed compiler") {
            val dependency = configuredCompiler.getValue("compilerClasspath").jsonArray.single {
                it.jsonPrimitive.content.endsWith("/annotations-13.0.jar")
            }
            val originalPath = Path.of(dependency.jsonPrimitive.content)
            Files.copy(originalPath, temp.resolve(originalPath.fileName))
        } else null
        val compiler = if (changedDependency == null) configuredCompiler else JsonObject(configuredCompiler + (
            "compilerClasspath" to JsonArray(configuredCompiler.getValue("compilerClasspath").jsonArray.map {
                if (it.jsonPrimitive.content.endsWith("/annotations-13.0.jar")) JsonPrimitive(changedDependency.toString()) else it
            })
        ))
        DaemonSession().use { daemon ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            val capabilities = methods.single { it["name"] == JsonPrimitive("refactor.preview") }
            val opened = call("project.open", buildJsonObject {
                put("root", root.toString())
                if (maven) put("mavenRepository", setting("MAVEN_REPOSITORY"))
            })
            if (!maven) {
                val sync = call("project.sync", buildJsonObject {
                    put("buildSystem", "gradle")
                    put("allowBuildExecution", true)
                    put("expectedSnapshotHash", opened.getValue("snapshotHash"))
                    put("gradleExecutable", setting("GRADLE"))
                    put("gradleUserHome", Files.createDirectory(temp.resolve("gradle-rename-home")).toString())
                    put("sdkHome", compiler.getValue("jdkHome"))
                })
                assertEquals(JsonPrimitive("synchronized"), sync["status"], sync.toString())
            }
            fun start(): JsonObject {
                val started = call("kotlin.semantic.start", compiler)
                val expected = started.getValue("snapshotHash")
                val context = call("project.context.aggregate", buildJsonObject {
                    put("sdkHome", compiler.getValue("jdkHome"))
                    put("expectedSnapshotHash", expected)
                })
                assertEquals(JsonPrimitive("available"), context["status"], context.toString())
                return buildJsonObject {
                    put("expectedSnapshotHash", expected)
                    put("semanticLease", started.getValue("semanticLease"))
                    put("expectedIndexGeneration", call("index.status").getValue("generation"))
                    put("javaContext", buildJsonObject {
                        put("sdkHome", compiler.getValue("jdkHome"))
                        put("expectedContextHash", context.getValue("contextHash"))
                        put("contextSchemaVersion", context.getValue("schemaVersion"))
                    })
                }
            }
            val line = old.lines()[6]
            val column = line.indexOf("hidden(") + 2
            fun preview(authority: JsonObject, newName: String, mode: String = "saved-snapshot", caret: JsonObject = position(column, 6)) =
                JsonObject(authority + buildJsonObject {
                    put("operation", "renameSymbol")
                    put("languageId", "kotlin")
                    put("sourceAuthority", buildJsonObject { put("kind", mode) })
                    put("kotlinRenamePosition", buildJsonObject { put("path", path); put("position", caret) })
                    put("arguments", buildJsonObject { put("newName", newName) })
                })
            fun refusal(method: String, request: JsonObject): JsonRpcException {
                val result = runCatching { call(method, request) }
                return result.exceptionOrNull() as? JsonRpcException
                    ?: error("Expected refusal for $method, observed ${result.getOrNull()}")
            }
            fun assertRefusal(code: String, request: JsonObject) {
                val failure = refusal("refactor.preview", request)
                assertEquals(JsonPrimitive(code), failure.data?.jsonObject?.get("refusalCode"), failure.toString())
            }
            val authority = start()
            val journal = root.resolve(".refactorkit/transactions")
            if (consumer in setOf("parameter", "local variable")) {
                val local = consumer == "local variable"
                val lines = original.lines()
                val occurrence = if (local) "return lexicalSeed" else "hidden(lexicalSeed ="
                val selectedLine = lines.indexOfFirst { occurrence in it }
                val caret = position(lines[selectedLine].indexOf("lexicalSeed") + 2, selectedLine)
                if (!local) {
                    val publicLine = lines.indexOfFirst { "fun exposed(" in it }
                    assertRefusal("kotlin.renameVisibilityUnsupported", preview(authority, "lexicalMoved",
                        caret = position(lines[publicLine].indexOf("publicInput") + 1, publicLine)))
                }
                assertRefusal("kotlin.renameConflict", preview(authority, "collision", caret = caret))
                val plan = call("refactor.preview", preview(authority, "lexicalMoved", caret = caret))
                assertEquals(JsonPrimitive("PREVIEW"), plan["status"])
                assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
                assertEquals(JsonPrimitive(if (local) 4 else 3), plan["provenRenameTokenCount"])
                assertEquals(before, images())
                assertFalse(Files.exists(journal))
                val apply = call("refactor.apply", JsonObject(authority + ("planId" to plan.getValue("planId"))))
                assertEquals(JsonPrimitive("applied"), apply["status"])
                assertTrue(apply.getValue("diagnostics").jsonArray.isEmpty(), apply.toString())
                val expected = if (local) original
                    .replace("var lexicalSeed =", "var lexicalMoved =")
                    .replace("lexicalSeed = lexicalSeed +", "lexicalMoved = lexicalMoved +")
                    .replace("return lexicalSeed", "return lexicalMoved")
                else original.replace("hidden(lexicalSeed: String): String = lexicalSeed",
                    "hidden(lexicalMoved: String): String = lexicalMoved")
                    .replace("hidden(lexicalSeed =", "hidden(lexicalMoved =")
                assertEquals(expected, Files.readString(source))
                val rollback = call("patch.rollback", buildJsonObject { put("transactionId", apply.getValue("transactionId")) })
                assertEquals(JsonPrimitive("rolledBack"), rollback["status"])
            } else if (changedDependency != null) {
                val plan = call("refactor.preview", preview(authority, "renamed"))
                assertEquals(JsonPrimitive("PREVIEW"), plan["status"])
                assertEquals(before, images())
                assertFalse(Files.exists(journal))
                Files.write(changedDependency, byteArrayOf(0), StandardOpenOption.APPEND)
                val failure = refusal("refactor.apply", JsonObject(authority + ("planId" to plan.getValue("planId"))))
                assertEquals(JsonRpcErrorCodes.DIAGNOSTICS_FAILED, failure.code, failure.message)
                assertTrue(failure.message.contains("baseline") && failure.message.contains("kotlin.renameEvidenceChanged"), failure.message)
                assertFalse(Files.exists(journal))
            } else if (consumer in setOf("opaque Java", "callable ref")) {
                val reason = if (consumer == "opaque Java") "kotlin.renameCrossLanguageIncomplete"
                    else "kotlin.renameReferenceCompletenessUnavailable"
                assertRefusal(reason, preview(authority, "renamed"))
                assertEquals(before, images())
                assertFalse(Files.exists(journal))
            } else {
                assertEquals(JsonPrimitive(true), capabilities["features"]?.jsonObject?.get("kotlinSavedPrivateCursorRename"))
                assertRefusal("kotlin.renameConflict", preview(authority, "collision"))
                assertRefusal("kotlin.renameSavedSourceRequired", preview(authority, "renamed", "immutable-editor-overlay"))
                assertRefusal("jvm.renameExternalConsumerApprovalRequired",
                    preview(authority, "renamed", caret = position(old.lines()[5].indexOf("message") + 1, 5)))
                val plan = call("refactor.preview", preview(authority, "renamed"))
                assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
                assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
                assertEquals(JsonPrimitive(2), plan["provenRenameTokenCount"])
                assertEquals(listOf(JsonPrimitive(path)), plan.getValue("affectedFiles").jsonArray.toList())
                assertEquals(before, images())
                assertFalse(Files.exists(journal))
                assertEquals(JsonPrimitive(true), capabilities["features"]?.jsonObject?.get("kotlinSavedPrivateRenameLeaseRebind"))
                val planId = "planId" to plan.getValue("planId")
                assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
                refusal("refactor.apply", JsonObject(authority + planId))
                val resumed = start()
                assertEquals(authority["expectedSnapshotHash"], resumed["expectedSnapshotHash"])
                assertEquals(authority["javaContext"], resumed["javaContext"])
                assertTrue(authority["semanticLease"] != resumed["semanticLease"])
                assertTrue(authority["expectedIndexGeneration"] != resumed["expectedIndexGeneration"])
                refusal("refactor.apply", JsonObject(authority + planId))
                assertEquals(before, images())
                assertFalse(Files.exists(journal))
                val apply = call("refactor.apply", JsonObject(resumed + planId))
                assertEquals(JsonPrimitive("applied"), apply["status"], apply.toString())
                assertTrue(apply.getValue("diagnostics").jsonArray.isEmpty(), apply.toString())
                val expected = old.replace("private fun hidden(", "private fun renamed(")
                    .replace("+ hidden() +", "+ renamed() +")
                assertEquals(expected, Files.readString(source))
                val rollback = call("patch.rollback", buildJsonObject { put("transactionId", apply.getValue("transactionId")) })
                assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
                assertEquals(before, images())
                val retryAuthority = start()
                val retry = call("refactor.preview", preview(retryAuthority, "renamed"))
                val journalBefore = Files.list(journal).use { it.sorted().toList() }
                val modified = original + "\n"
                Files.writeString(source, modified)
                refusal("refactor.apply", JsonObject(retryAuthority + ("planId" to retry.getValue("planId"))))
                assertEquals(modified, Files.readString(source))
                assertEquals(journalBefore, Files.list(journal).use { it.sorted().toList() })
                Files.writeString(source, original)
            }
            if (consumer in setOf("attested Apply", "changed compiler")) {
                val applyCapability = methods.single { it["name"] == JsonPrimitive("refactor.apply") }
                assertEquals(JsonPrimitive(true), applyCapability["features"]?.jsonObject?.get("kotlinSavedPrivateRenameVerifiedApply"))
            }
        }
    }

    @When("the daemon finds Kotlin draft class usages across its direct MAIN consumer")
    fun downstreamDraftTypeReferences() {
        preparePublicDownstreamModules()
        val peer = prepareDraftPeerModule()
        val pkg = if (maven) "pkg" else "fixture"
        val declaration = "lib/src/main/kotlin/$pkg/Models.kt"
        val active = "app/src/main/kotlin/$pkg/DraftConsumer.kt"
        val saved = "app/src/main/kotlin/$pkg/SavedConsumer.kt"
        val name = "PublicAnswer"
        val classLine = "class $name(val value: Int)"
        val ownerBase = "package $pkg\n$classLine\n"
        val ownerUse = "val inLib = /* 😀 */ $name(1)"
        val ownerDraft = "$ownerBase$ownerUse\n"
        val appUse = "val inDraft = /* 😀 */ $pkg.$name(2)"
        val savedUse = "val inSaved = /* 😀 */ $pkg.$name(3)"
        val appBase = "package $pkg.consumer\n"
        val appDraft = "$appBase$appUse\n"
        val appChanged = "${appBase}val inDraft = 2\n"
        val savedSource = "$appBase$savedUse\n"
        val peerSource = Files.readString(root.resolve(peer))
        val test = "app/src/test/kotlin/$pkg/Tests.kt"
        val testSource = "package $pkg.consumer\nval inTest = $pkg.$name(5)\n"
        mapOf(declaration to ownerBase, active to "${appBase}val oldInDraft = $pkg.$name(9)\n", saved to savedSource, test to testSource)
            .forEach { (path, content) ->
                val file = root.resolve(path)
                Files.createDirectories(file.parent)
                Files.writeString(file, content)
            }
        before = images()
        fun digest(text: String) = sha(text.toByteArray(Charsets.UTF_8))
        fun location(file: String, row: Int, line: String) = buildJsonObject {
            val start = line.indexOf(name)
            put("path", file)
            put("range", buildJsonObject { put("start", position(start, row)); put("end", position(start + name.length, row)) })
        }
        withSavedRefactoringDaemon { daemon, start ->
            val authority = start()
            val methods = daemon.dispatch("server.capabilities", buildJsonObject {}).jsonObject.getValue("methods").jsonArray
            val capability = methods.map { it.jsonObject }.single { it["name"] == JsonPrimitive("intelligence.query") }
            assertEquals(JsonPrimitive(true), capability.getValue("features").jsonObject["kotlinDraftDownstreamMainTypeReferences"])
            fun request(content: String, version: Int, include: Boolean = false, extra: Pair<String, String>? = null) =
                JsonObject(authority + buildJsonObject {
                    put("requestId", "draft-downstream-references-$version")
                    put("kind", "references"); put("languageId", "kotlin"); put("path", declaration)
                    put("position", position(classLine.indexOf(name), 1))
                    put("includeDeclaration", include)
                    put("expectedDocumentVersion", 10); put("expectedDocumentSha256", digest(ownerDraft))
                    put("sourceAuthority", buildJsonObject {
                        put("kind", "immutable-editor-overlay")
                        put("documents", buildJsonArray {
                            add(buildJsonObject { put("path", declaration); put("version", 10); put("content", ownerDraft) })
                            add(buildJsonObject { put("path", active); put("version", version); put("content", content) })
                            if (extra != null) add(buildJsonObject {
                                put("path", extra.first); put("version", 1); put("content", extra.second)
                            })
                        })
                    })
                })
            fun verify(query: JsonObject, locations: List<JsonObject>, inputs: Map<String, String>, draft: String, version: Int): JsonObject {
                val result = daemon.dispatch("intelligence.query", query).jsonObject
                assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                assertEquals(JsonPrimitive("partial"), result["completeness"])
                assertEquals(JsonPrimitive(false), result["complete"])
                assertEquals(JsonPrimitive("main"), result["sourceSetKind"])
                assertEquals(JsonPrimitive(locations.size), result["total"])
                assertEquals(JsonArray(locations), result["references"])
                assertEquals(buildJsonObject { inputs.forEach { (path, text) -> put(path, digest(text)) } }, result["referenceContentSha256"])
                val scope = result.getValue("draftMainDependencyScope").jsonObject
                assertEquals(JsonPrimitive(if (maven) "maven-effective-v1" else "gradle-effective-v1"), scope["buildModelProviderId"])
                assertEquals(JsonPrimitive(if (maven) "lib" else ":lib"), scope["ownerModuleId"])
                assertEquals(JsonPrimitive(if (maven) "app" else ":app"), scope["consumerModuleId"])
                listOf("ownerSourceSetId", "javaSourceSetId", "kotlinSourceSetId").forEach {
                    assertTrue(scope.getValue(it).jsonPrimitive.content.isNotBlank())
                }
                val proof = result.getValue("sourceAuthority").jsonObject
                assertEquals(authority["expectedSnapshotHash"], proof["baseSnapshotHash"])
                val docs = proof.getValue("documents").jsonArray.map { it.jsonObject }.associateBy { it.getValue("path").jsonPrimitive.content }
                assertEquals(setOf(active, declaration), docs.keys)
                assertEquals(JsonPrimitive(10), docs.getValue(declaration)["version"])
                assertEquals(JsonPrimitive(digest(ownerDraft)), docs.getValue(declaration)["contentSha256"])
                assertEquals(JsonPrimitive(version), docs.getValue(active)["version"])
                assertEquals(JsonPrimitive(digest(draft)), docs.getValue(active)["contentSha256"])
                return proof
            }
            val inDraft = location(active, 1, appUse)
            val inSaved = location(saved, 1, savedUse)
            val inLib = location(declaration, 2, ownerUse)
            val first = verify(request(appDraft, 20), listOf(inDraft, inSaved, inLib),
                mapOf(active to appDraft, saved to savedSource, declaration to ownerDraft), appDraft, 20)
            val second = verify(request(appChanged, 21), listOf(inSaved, inLib),
                mapOf(saved to savedSource, declaration to ownerDraft), appChanged, 21)
            assertNotEquals(first["overlayHash"], second["overlayHash"])
            verify(request(appChanged, 21, include = true), listOf(inSaved, location(declaration, 1, classLine), inLib),
                mapOf(saved to savedSource, declaration to ownerDraft), appChanged, 21)
            fun refuse(query: JsonObject, code: String) {
                val result = daemon.dispatch("intelligence.query", query).jsonObject
                assertEquals(JsonPrimitive("refused"), result["status"], result.toString())
                assertEquals(JsonPrimitive(code), result.getValue("error").jsonObject["code"])
                assertFalse("references" in result || "draftMainDependencyScope" in result)
            }
            refuse(JsonObject(request(appChanged, 21) + ("expectedOverlayHash" to first.getValue("overlayHash"))), "kotlin.draftAuthorityStale")
            refuse(request(appDraft, 20, extra = peer to peerSource), "kotlin.draftSourceSetScopeUnavailable")
            refuse(request(appDraft, 20, extra = test to testSource), "kotlin.draftSourceSetScopeUnavailable")
        }
        assertTrue(images().keys.none { it.toString().endsWith(".class") })
    }

    @When("the daemon requests saved references across the declared MAIN dependency")
    fun publicDownstreamReferences() =
        publicJvmRename(type = true, intConstructor = true, explicitImports = true, downstream = true, referencesOnly = true)

    @Then("downstream references are attested and the saved workspace is preserved")
    fun verifyPublicDownstreamReferences() {
        assertEquals(before, images())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @When("the daemon requests the definition of a saved downstream Kotlin constructor call")
    fun upstreamKotlinTypeDefinition() =
        publicJvmRename(type = true, intConstructor = true, explicitImports = true, downstream = true, definitionOnly = true)

    @When("the daemon requests upstream Kotlin definitions from type and constructor tokens")
    fun upstreamKotlinTypeTokenDefinitions() =
        publicJvmRename(type = true, intConstructor = true, explicitImports = true, downstream = true,
            definitionOnly = true, includeTypeTokens = true)

    @Then("the exact upstream Kotlin class is attested without project writes")
    fun verifyUpstreamKotlinTypeDefinition() {
        assertEquals(before, images())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @When("the daemon diagnoses Kotlin drafts across the direct MAIN dependency")
    fun downstreamKotlinDraftDiagnostics() =
        publicJvmRename(type = true, intConstructor = true, explicitImports = true, downstream = true,
            draftDependencyDiagnostics = true)

    @Then("the dependency draft diagnostics preserve the saved workspace")
    fun verifyDownstreamKotlinDraftDiagnostics() {
        assertEquals(before, images())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @When("the daemon completes a Kotlin receiver from its direct MAIN dependency draft")
    fun downstreamKotlinDraftCompletion() =
        publicJvmRename(type = true, intConstructor = true, explicitImports = true, downstream = true,
            draftDependencyCompletion = true)

    @Then("the dependency draft completion preserves the saved workspace")
    fun verifyDownstreamKotlinDraftCompletion() {
        assertEquals(before, images())
        assertFalse(Files.exists(root.resolve(".refactorkit/transactions")))
    }

    @When("the daemon reads Kotlin call signatures from its direct MAIN dependency draft")
    fun downstreamKotlinDraftCallAssist() =
        publicJvmRename(type = true, intConstructor = true, explicitImports = true, downstream = true,
            draftDependencyCallAssist = true)

    @Then("the dependency draft call assistance preserves the saved workspace")
    fun verifyDownstreamKotlinDraftCallAssist() = verifyDownstreamKotlinDraftCompletion()

    @When("the daemon proves a missing import from its direct MAIN dependency draft")
    fun downstreamKotlinDraftImport() =
        publicJvmRename(type = true, intConstructor = true, explicitImports = true, downstream = true,
            draftDependencyImport = true)

    @Then("the dependency draft import preserves the saved workspace")
    fun verifyDownstreamKotlinDraftImport() = verifyDownstreamKotlinDraftCompletion()

    @When("the daemon resolves a Kotlin draft call into its direct MAIN dependency draft")
    fun downstreamKotlinDraftDefinition() =
        publicJvmRename(type = true, intConstructor = true, explicitImports = true, downstream = true,
            draftDependencyDefinition = true)

    @When("the daemon resolves a Kotlin draft call into its saved MAIN dependency")
    fun downstreamSavedKotlinDraftDefinition() =
        publicJvmRename(type = true, intConstructor = true, explicitImports = true, downstream = true,
            draftDependencyDefinition = true, savedDraftDependency = true)

    private val savedUpstreamFunction =
        "/* 😀 */ fun renderSaved(count: Int, text: String): String = text.repeat(count)"

    @Then("the dependency draft definition preserves the saved workspace")
    fun verifyDownstreamKotlinDraftDefinition() = verifyDownstreamKotlinDraftCompletion()

    @When("the daemon resolves saved Kotlin properties and their exact downstream JVM usages")
    fun navigateDownstreamSavedKotlinProperties() = renamePublicJvmProperties(downstream = true, navigation = true)

    @When("the daemon resolves saved Java accessors to their upstream Kotlin property")
    fun defineUpstreamKotlinPropertyFromJava() = renamePublicJvmProperties(downstream = true, javaNavigation = true)

    private fun verifyKotlinJavaOverlayDefinition(
        warm: Boolean,
        findUsages: Boolean = false,
        productionDependency: Boolean = false,
    ) {
        prepareSavedKotlinCycle()
        val module = if (maven) "app" else "lib"
        if (productionDependency) addKotlinProductionDependency(module)
        val pkg = if (maven) "pkg" else "fixture"
        val javaRoot = "$module/src/main/java/$pkg"
        val kotlin = "$module/src/main/kotlin/$pkg/OverlayUse.kt"
        val helper = "$javaRoot/DraftInput.java"
        val target = "$javaRoot/OverloadTarget.java"
        val foreign = "$module/src/test/java/$pkg/Outside.java"
        val caller = "package $pkg\nval answer = /* 😀 */ OverloadTarget.score(DraftInput.input())\n"
        val callerDraft = caller + if (productionDependency) {
            "val draftDependency = fixture.upstream.message()\n"
        } else "val draftOnly = 0\n"
        val input = "package $pkg; public class DraftInput { public static int input() { return 41; } }\n"
        val editedInput = input.replace("int input() { return 41;", "String input() { return \"four\";")
        val declaration = """
            package $pkg;
            public class OverloadTarget {
                public static int score(int value) { return value + 1; }
                public static int score(String value) { return value.length(); }
            }
        """.trimIndent() + "\n"
        val moved = declaration.replace("public static int score(String", "\n\n    public static int /* 😀 */ score(String")
        val outside = "package $pkg; class Outside {}\n"
        val peer = "$javaRoot/JavaPeer.java"
        val originalPeer = """
            package $pkg;
            class JavaPeer {
                static int draftSite() { return OverloadTarget.score(7); }
                static int savedSite() { return OverloadTarget.score("saved"); }
            }
        """.trimIndent() + "\n"
        val peerDraft = originalPeer.replace("OverloadTarget.score(7)", "/* 😀 */ OverloadTarget.score(\"draft\")")
        val savedUse = "$module/src/main/kotlin/$pkg/SavedUse.kt"
        val savedUseText = """
            package $pkg
            import $pkg.OverloadTarget.score as aliasedScore
            val savedUse = /* 😀 */ OverloadTarget.score("saved")
            val aliasedUse = /* 😀 */ aliasedScore("alias")
        """.trimIndent() + "\n"
        val fixture = mapOf(kotlin to caller, helper to input, target to declaration, foreign to outside)
        val callers = if (findUsages) mapOf(peer to originalPeer, savedUse to savedUseText) else emptyMap()
        for ((path, contents) in fixture + callers) {
            val file = root.resolve(path)
            Files.createDirectories(file.parent)
            Files.writeString(file, contents)
        }
        if (warm) compileJvmStaticMain("OverloadTarget.class")
        before = images()
        fun digest(text: String) = sha(text.toByteArray(Charsets.UTF_8))
        fun document(path: String, version: Int, text: String) = buildJsonObject {
            put("path", path); put("version", version); put("content", text)
        }
        val helperDoc = document(helper, 21, editedInput)
        val movedDoc = document(target, 31, moved)
        withSavedRefactoringDaemon { daemon, start ->
            val authority = start()
            fun call(method: String, args: JsonObject = buildJsonObject {}) = daemon.dispatch(method, args).jsonObject
            val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                .single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), features["kotlinDraftLocalJavaOverlayDefinition"])
            fun query(
                id: String, kotlinDoc: JsonObject, companions: List<JsonObject>, expectedHash: String? = null,
                kind: String = "definition", includeDeclaration: Boolean = false, limit: Int = 20,
                cursor: JsonElement = position(caller.lines()[1].indexOf("score"), 1),
            ) = call("intelligence.query", JsonObject(authority + buildJsonObject {
                    put("requestId", id); put("languageId", "kotlin"); put("kind", kind); put("path", kotlinDoc.getValue("path"))
                    if (kind == "references") { put("includeDeclaration", includeDeclaration); put("limit", limit) }
                    put("position", cursor)
                    put("expectedDocumentVersion", kotlinDoc.getValue("version"))
                    put("expectedDocumentSha256", digest(kotlinDoc.getValue("content").jsonPrimitive.content))
                    expectedHash?.let { put("expectedOverlayHash", it) }
                    put("sourceAuthority", buildJsonObject {
                        put("kind", "immutable-editor-overlay"); put("documents", JsonArray(listOf(kotlinDoc) + companions))
                    })
                }))
            fun verify(
                id: String, kotlinDoc: JsonObject, companions: List<JsonObject>, source: String, argument: String, descriptor: String,
            ) {
                val reply = query(id, kotlinDoc, companions)
                assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
                assertEquals(JsonPrimitive("kotlin-k2-draft-assist-v1"), reply["providerId"])
                assertEquals(authority["expectedIndexGeneration"], reply["indexGeneration"])
                val origin = if (companions.any { it["path"] == JsonPrimitive(target) }) "local-java-draft" else "local-java-saved"
                assertEquals(JsonPrimitive(origin), reply["definitionOrigin"])
                assertEquals(buildJsonObject {
                    put("kind", "callable"); put("ownerBinaryName", "$pkg.OverloadTarget"); put("memberName", "score")
                    put("descriptor", descriptor)
                }, reply["jvmIdentity"])
                val location = reply.getValue("locations").jsonArray.single().jsonObject
                val row = source.lines().indexOfFirst { "score($argument" in it }
                val col = source.lines()[row].indexOf("score")
                assertEquals(JsonPrimitive(target), location["path"])
                assertEquals(buildJsonObject { put("start", position(col, row)); put("end", position(col + 5, row)) }, location["range"])
                assertEquals(buildJsonObject { put(target, digest(source)) }, reply["definitionContentSha256"])
                val capture = reply.getValue("sourceAuthority").jsonObject
                assertEquals(authority["expectedSnapshotHash"], capture["baseSnapshotHash"])
                val expected = (listOf(kotlinDoc) + companions).map { doc ->
                    buildJsonObject {
                        put("path", doc.getValue("path")); put("version", doc.getValue("version"))
                        put("contentSha256", digest(doc.getValue("content").jsonPrimitive.content))
                    }
                }.toSet()
                assertEquals(expected, capture.getValue("documents").jsonArray.map { it.jsonObject }.toSet())
            }
            val clean = document(kotlin, 10, caller)
            val dirty = document(kotlin, 11, callerDraft)
            val string = "(Ljava/lang/String;)I"
            if (findUsages) {
                assertEquals(JsonPrimitive(true), features["kotlinDraftLocalJavaOverlayReferences"])
                fun site(path: String, text: String, marker: String, token: String = "score") = buildJsonObject {
                    val row = text.lines().indexOfFirst { marker in it }
                    val col = text.lines()[row].indexOf(token)
                    put("path", path)
                    put("range", buildJsonObject { put("start", position(col, row)); put("end", position(col + token.length, row)) })
                    if (token != "score") put("sourceName", token)
                }
                val anchor = site(kotlin, caller, "val answer")
                val saved = site(savedUse, savedUseText, "val savedUse")
                val editedPeer = document(peer, 32, peerDraft)
                val companions = listOf(helperDoc, movedDoc, editedPeer)
                val alias = site(savedUse, savedUseText, "val aliasedUse", "aliasedScore")
                val expected = listOf(site(peer, peerDraft, "draftSite"), site(peer, peerDraft, "savedSite"), anchor, saved, alias)
                fun check(reply: JsonObject, expectedSites: List<JsonObject>, total: Int, bytesByPath: Map<String, String>) {
                    assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
                    assertEquals(JsonPrimitive("partial"), reply["completeness"])
                    assertEquals(JsonPrimitive(false), reply["complete"])
                    assertEquals(JsonPrimitive("main"), reply["sourceSetKind"])
                    assertEquals(JsonPrimitive(true), reply["sameModuleJavaMethodReferencesAnalyzed"])
                    assertFalse("jvmStaticBridgeIdentity" in reply || "sameModuleMixedDraftCallersAnalyzed" in reply)
                    assertEquals(buildJsonObject {
                        put("kind", "callable"); put("ownerBinaryName", "$pkg.OverloadTarget"); put("memberName", "score")
                        put("descriptor", string)
                    }, reply["jvmIdentity"])
                    assertEquals(JsonPrimitive(total), reply["total"])
                    assertEquals(JsonPrimitive(expectedSites.size), reply["returned"])
                    assertEquals(JsonPrimitive(expectedSites.size < total), reply["truncated"])
                    assertEquals(JsonArray(expectedSites), reply["references"])
                    assertEquals(buildJsonObject {
                        for (path in expectedSites.map { it.getValue("path").jsonPrimitive.content }.distinct()) {
                            put(path, digest(bytesByPath.getValue(path)))
                        }
                    }, reply["referenceContentSha256"])
                }
                val bytes = mapOf(kotlin to caller, peer to peerDraft, savedUse to savedUseText, target to moved)
                check(query("both", clean, companions, kind = "references"), expected, 5, bytes)
                check(query("anchor-alias", document(savedUse, 33, savedUseText), companions + clean,
                    kind = "references", cursor = alias.getValue("range").jsonObject.getValue("start")), expected, 5, bytes)
                val decl = site(target, moved, "score(String")
                val withDeclaration = expected.take(2) + decl + expected.drop(2)
                check(query("include-declaration", clean, companions, kind = "references", includeDeclaration = true),
                    withDeclaration, 6, bytes)
                check(query("limit", clean, companions, kind = "references", includeDeclaration = true, limit = 1),
                    withDeclaration.take(1), 6, bytes)
                verify("mixed-f12", dirty, companions, moved, "String", string)
                val refused = query("stale", clean, companions, "0".repeat(64), kind = "references")
                assertEquals(JsonPrimitive("refused"), refused["status"], refused.toString())
                assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), refused["error"]?.jsonObject?.get("code"))
                assertFalse("references" in refused)
                return@withSavedRefactoringDaemon
            }
            verify("kotlin-only", clean, emptyList(), declaration, "int", "(I)I")
            verify("helper-draft", clean, listOf(helperDoc), declaration, "String", string)
            verify("moved-draft", dirty, listOf(helperDoc, movedDoc), moved, "String", string)
            verify("saved-again", dirty, listOf(helperDoc), declaration, "String", string)
            val failures = listOf(
                query("stale-overlay", dirty, listOf(helperDoc), "0".repeat(64)) to "kotlin.draftAuthorityStale",
                query("outside", dirty, listOf(helperDoc, document(foreign, 41, outside))) to "kotlin.draftSourceSetScopeUnavailable",
            )
            for ((refusal, code) in failures) {
                assertEquals(JsonPrimitive("refused"), refusal["status"], refusal.toString())
                assertEquals(JsonPrimitive(code), refusal["error"]?.jsonObject?.get("code"))
                assertFalse("locations" in refusal)
            }
        }
    }

    private fun verifyJavaLocalMethodReferences(
        warm: Boolean,
        savedSources: Boolean = false,
        productionDependency: Boolean = false,
        kotlinNavigationOnly: Boolean = false,
    ) {
        prepareSavedKotlinCycle()
        val module = if (maven) "app" else "lib"
        if (productionDependency) addKotlinProductionDependency(module)
        val pkg = if (maven) "pkg" else "fixture"
        val javaRoot = "$module/src/main/java/$pkg"
        val target = "$javaRoot/OverloadTarget.java"
        val helper = "$javaRoot/DraftInput.java"
        val caller = "$javaRoot/JavaCaller.java"
        val kotlin = "$module/src/main/kotlin/$pkg/Calls.kt"
        val declaration = """
            package $pkg;
            public class OverloadTarget {
                public static int score(int arg) { return arg; }
                public static int score(String arg) { return arg.length(); }
            }
        """.trimIndent() + "\n"
        val moved = declaration.replace("public static int score(", "public static int /* 😀 */ score(").let { "\n\n$it" }
        val input = "package $pkg; public class DraftInput { public static int input() { return 41; } }\n"
        val editedInput = input.replace("int input() { return 41;", "String input() { return \"draft\";")
        val javaSource = """
            package $pkg;
            public class JavaCaller {
                public static int answer() { return /* 😀 */ OverloadTarget.score(DraftInput.input()); }
            }
        """.trimIndent() + "\n"
        val kotlinSource = """
            package $pkg
            import $pkg.OverloadTarget.score as viaScore
            val intUse = OverloadTarget.score(41)
            val stringUse = /* 😀 */ viaScore("kotlin")
        """.trimIndent() + "\n"
        val kotlinDraft = "\n$kotlinSource" + if (productionDependency) {
            "val draftDependency = fixture.upstream.message()\n"
        } else ""
        val targetOnDisk = if (savedSources) moved else declaration
        val helperOnDisk = if (savedSources) editedInput else input
        for ((path, text) in mapOf(target to targetOnDisk, helper to helperOnDisk, caller to javaSource, kotlin to kotlinSource)) {
            val file = root.resolve(path)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
        if (warm) compileJvmStaticMain("OverloadTarget.class")
        before = images()
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        fun digest(text: String) = sha(text.toByteArray(Charsets.UTF_8))
        fun document(path: String, version: Int, text: String) = buildJsonObject {
            put("path", path); put("version", version); put("content", text)
        }
        fun site(path: String, text: String, marker: String, token: String = "score") = buildJsonObject {
            val row = text.lines().indexOfFirst { marker in it }
            val col = text.lines()[row].indexOf(token)
            put("path", path)
            put("range", buildJsonObject { put("start", position(col, row)); put("end", position(col + token.length, row)) })
            if (token != "score") put("sourceName", token)
        }
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, args: JsonObject = buildJsonObject {}) = daemon.dispatch(method, args).jsonObject
            val snapshot = call("index.status").getValue("snapshotHash")
            val context = call("project.context.aggregate", buildJsonObject {
                put("sdkHome", compiler.getValue("jdkHome")); put("expectedSnapshotHash", snapshot)
            })
            assertEquals(JsonPrimitive("available"), context["status"], context.toString())
            val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                .single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
            val capability = if (savedSources) "javaSavedLocalJavaMethodReferences" else "javaDraftLocalJavaOverlayReferences"
            assertEquals(JsonPrimitive(true), features[capability])
            fun query(
                id: String, selection: JsonObject, documents: List<JsonObject>, enabled: Boolean,
                declaration: Boolean = false, limit: Int = 20, expectedHash: String? = null,
                staleVersion: Boolean = false, staleDigest: Boolean = false,
            ): JsonObject {
                val current = call("index.status")
                val path = selection.getValue("path")
                val anchor = if (savedSources) null else documents.single { it["path"] == path }
                return call("intelligence.query", buildJsonObject {
                    put("requestId", id); put("languageId", "java"); put("kind", "references"); put("path", path)
                    put("position", selection.getValue("range").jsonObject.getValue("start"))
                    put("expectedSnapshotHash", if (savedSources && expectedHash != null) JsonPrimitive(expectedHash) else snapshot)
                    put("expectedIndexGeneration", current.getValue("generation"))
                    put("kotlinDefinitionToolchain", compiler); put("includeDeclaration", declaration); put("limit", limit)
                    if (anchor != null) {
                        put("expectedDocumentVersion", anchor.getValue("version").jsonPrimitive.int + if (staleVersion) 1 else 0)
                        put("expectedDocumentSha256", if (staleDigest) "0".repeat(64) else digest(anchor.getValue("content").jsonPrimitive.content))
                        expectedHash?.let { put("expectedOverlayHash", it) }
                    }
                    if (enabled) put("includeSameModuleKotlinCallers", true)
                    put("javaContext", buildJsonObject {
                        put("sdkHome", compiler.getValue("jdkHome")); put("expectedContextHash", context.getValue("contextHash"))
                        put("contextSchemaVersion", context.getValue("schemaVersion"))
                    })
                    put("sourceAuthority", buildJsonObject {
                        if (savedSources) put("kind", "saved-snapshot") else {
                            put("kind", "immutable-editor-overlay"); put("documents", JsonArray(documents))
                        }
                    })
                })
            }
            fun check(
                reply: JsonObject, docs: List<JsonObject>, expected: List<JsonObject>, descriptor: String,
                textByPath: Map<String, String>, limit: Int = 20, savedPath: String? = null,
                provider: String = "java-jdt-bindings-v1", overlayBaseSnapshot: JsonElement = snapshot,
            ) {
                assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
                assertEquals(JsonPrimitive(provider), reply["providerId"])
                assertEquals(JsonPrimitive("partial"), reply["completeness"])
                assertEquals(JsonPrimitive(false), reply["complete"])
                assertEquals(JsonPrimitive(true), reply["sameModuleJavaMethodReferencesAnalyzed"])
                assertEquals(JsonPrimitive("main"), reply["sourceSetKind"])
                assertEquals(buildJsonObject {
                    put("kind", "callable"); put("ownerBinaryName", "$pkg.OverloadTarget")
                    put("memberName", "score"); put("descriptor", descriptor)
                }, reply["jvmIdentity"])
                val returned = expected.take(limit)
                assertEquals(JsonPrimitive(expected.size), reply["total"])
                assertEquals(JsonPrimitive(returned.size), reply["returned"])
                assertEquals(JsonPrimitive(returned.size < expected.size), reply["truncated"])
                assertEquals(JsonArray(returned), reply["references"])
                assertEquals(buildJsonObject {
                    for (path in returned.map { it.getValue("path").jsonPrimitive.content }.distinct()) {
                        put(path, digest(textByPath.getValue(path)))
                    }
                }, reply["referenceContentSha256"])
                val capture = reply.getValue("sourceAuthority").jsonObject
                if (savedPath != null) {
                    assertEquals(buildJsonObject {
                        put("kind", "saved-snapshot"); put("path", savedPath); put("contentSha256", digest(textByPath.getValue(savedPath)))
                    }, capture)
                    return
                }
                assertEquals(overlayBaseSnapshot, capture["baseSnapshotHash"])
                val expectedDocs = docs.map {
                    buildJsonObject {
                        put("path", it.getValue("path")); put("version", it.getValue("version"))
                        put("contentSha256", digest(it.getValue("content").jsonPrimitive.content))
                    }
                }.toSet()
                assertEquals(expectedDocs, capture.getValue("documents").jsonArray.map { it.jsonObject }.toSet())
            }
            val javaCall = site(caller, javaSource, "answer()")
            val intDecl = site(target, moved, "score(int")
            val stringDecl = site(target, moved, "score(String")
            fun checkFromKotlin(savedAlias: JsonObject, texts: Map<String, String>, string: String) {
                assertEquals(JsonPrimitive(true), features["kotlinSavedLocalJavaMethodReferences"])
                val kotlinAuthority = start()
                val fromKotlin = call("intelligence.query", JsonObject(kotlinAuthority + buildJsonObject {
                    put("requestId", "saved-kotlin-alias"); put("languageId", "kotlin"); put("kind", "references")
                    put("path", kotlin)
                    put("position", savedAlias.getValue("range").jsonObject.getValue("start"))
                    put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                    put("includeDeclaration", true)
                }))
                check(fromKotlin, emptyList(), listOf(javaCall, stringDecl, savedAlias), string, texts,
                    savedPath = kotlin, provider = "kotlin-k2-fir-usages-v1")
                if (productionDependency) {
                    assertEquals(JsonPrimitive(true), features["kotlinSavedLocalJavaMethodDefinition"])
                    val definition = call("intelligence.query", JsonObject(kotlinAuthority + buildJsonObject {
                        put("requestId", "saved-kotlin-java-definition"); put("languageId", "kotlin"); put("kind", "definition")
                        put("path", kotlin)
                        put("position", savedAlias.getValue("range").jsonObject.getValue("start"))
                        put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                    }))
                    assertEquals(JsonPrimitive("ready"), definition["status"], definition.toString())
                    assertEquals(JsonPrimitive("local-java-saved"), definition["definitionOrigin"])
                    assertEquals(JsonArray(listOf(stringDecl)), definition["locations"])
                    assertEquals(fromKotlin["jvmIdentity"], definition["jvmIdentity"])
                    assertEquals(buildJsonObject { put(target, digest(moved)) }, definition["definitionContentSha256"])
                }
                if (kotlinNavigationOnly) return
                assertEquals(JsonPrimitive(true), features["kotlinDraftLocalJavaMethodReferences"])
                val draftDoc = document(kotlin, 5, kotlinDraft)
                val draftAlias = site(kotlin, kotlinDraft, "val stringUse", "viaScore")
                val fromKotlinDraft = call("intelligence.query", JsonObject(kotlinAuthority + buildJsonObject {
                    put("expectedIndexGeneration", call("index.status").getValue("generation"))
                    put("requestId", "draft-kotlin-alias"); put("languageId", "kotlin"); put("kind", "references")
                    put("path", kotlin)
                    put("position", draftAlias.getValue("range").jsonObject.getValue("start"))
                    put("expectedDocumentVersion", 5); put("expectedDocumentSha256", digest(kotlinDraft))
                    put("sourceAuthority", buildJsonObject {
                        put("kind", "immutable-editor-overlay"); put("documents", JsonArray(listOf(draftDoc)))
                    })
                    put("includeDeclaration", true)
                }))
                check(fromKotlinDraft, listOf(draftDoc), listOf(javaCall, stringDecl, draftAlias), string,
                    texts + (kotlin to kotlinDraft), provider = "kotlin-k2-draft-assist-v1",
                    overlayBaseSnapshot = kotlinAuthority.getValue("expectedSnapshotHash"))
            }
            if (savedSources) {
                val savedAlias = site(kotlin, kotlinSource, "val stringUse", "viaScore")
                val texts = mapOf(caller to javaSource, target to moved, kotlin to kotlinSource)
                val string = "(Ljava/lang/String;)I"
                if (kotlinNavigationOnly) {
                    checkFromKotlin(savedAlias, texts, string)
                    return@withSavedRefactoringDaemon
                }
                val ordinary = query("saved-ordinary", javaCall, emptyList(), enabled = false)
                assertEquals(JsonPrimitive("semantic"), ordinary["completeness"])
                assertEquals(JsonArray(listOf(javaCall)), ordinary["references"])
                assertFalse("sameModuleJavaMethodReferencesAnalyzed" in ordinary)
                check(query("saved-call", javaCall, emptyList(), enabled = true), emptyList(),
                    listOf(javaCall, savedAlias), string, texts, savedPath = caller)
                check(query("saved-declaration", stringDecl, emptyList(), enabled = true, declaration = true), emptyList(),
                    listOf(javaCall, stringDecl, savedAlias), string, texts, savedPath = target)
                check(query("saved-limit", stringDecl, emptyList(), enabled = true, declaration = true, limit = 1), emptyList(),
                    listOf(javaCall, stringDecl, savedAlias), string, texts, limit = 1, savedPath = target)
                if (!productionDependency) checkFromKotlin(savedAlias, texts, string)
                val refused = query("stale-saved", javaCall, emptyList(), enabled = true, expectedHash = "0".repeat(64))
                assertEquals(JsonPrimitive("refused"), refused["status"], refused.toString())
                assertEquals(JsonPrimitive("java.context.snapshotStale"), refused["error"]?.jsonObject?.get("code"))
                assertFalse("references" in refused)
                return@withSavedRefactoringDaemon
            }
            val kotlinCall = site(kotlin, kotlinSource, "val intUse")
            val alias = site(kotlin, kotlinDraft, "val stringUse", "viaScore")
            val targetDoc = document(target, 10, moved)
            val javaOnly = listOf(targetDoc)
            val mixed = listOf(document(caller, 11, javaSource), document(helper, 12, editedInput), document(kotlin, 13, kotlinDraft), targetDoc)
            val encoded = mixed.sortedBy { it.getValue("path").jsonPrimitive.content }.joinToString("") {
                it.getValue("path").jsonPrimitive.content + "\u0000" + it.getValue("version").jsonPrimitive.content +
                    "\u0000" + it.getValue("content").jsonPrimitive.content + "\u0000"
            }
            val captureHash = sha(encoded.toByteArray(Charsets.UTF_8))
            val effectiveTexts = mapOf(caller to javaSource, target to moved, kotlin to kotlinDraft)
            check(query("java-only-declaration", intDecl, javaOnly, enabled = true, declaration = true), javaOnly,
                listOf(javaCall, intDecl, kotlinCall), "(I)I", effectiveTexts + (kotlin to kotlinSource))
            val ordinary = query("legacy-ordinary", javaCall, mixed, enabled = false)
            if (productionDependency) {
                assertEquals(JsonPrimitive("refused"), ordinary["status"])
                assertEquals(JsonPrimitive("java.overlay.jvmStaticScopeUnavailable"), ordinary["error"]?.jsonObject?.get("code"))
            } else {
                assertEquals(JsonPrimitive("semantic"), ordinary["completeness"])
                assertEquals(JsonArray(listOf(javaCall)), ordinary["references"])
                assertEquals(JsonPrimitive(captureHash), ordinary.getValue("sourceAuthority").jsonObject["overlayHash"])
                val pinned = query("legacy-pinned", javaCall, mixed, enabled = false, expectedHash = captureHash)
                assertEquals(ordinary["references"], pinned["references"])
                assertEquals(ordinary["sourceAuthority"], pinned["sourceAuthority"])
            }
            assertFalse("sameModuleJavaMethodReferencesAnalyzed" in ordinary)
            val string = "(Ljava/lang/String;)I"
            check(query("clean-anchor", javaCall, mixed, enabled = true), mixed, listOf(javaCall, alias), string, effectiveTexts)
            check(query("clean-anchor-pinned", javaCall, mixed, enabled = true, expectedHash = captureHash), mixed,
                listOf(javaCall, alias), string, effectiveTexts)
            check(query("declaration-limit", stringDecl, mixed, enabled = true, declaration = true, limit = 2), mixed,
                listOf(javaCall, stringDecl, alias), string, effectiveTexts, limit = 2)
            val refused = query("stale-overlay", javaCall, mixed, enabled = true, expectedHash = "0".repeat(64))
            assertEquals(JsonPrimitive("refused"), refused["status"], refused.toString())
            assertEquals(JsonPrimitive("java.overlay.hashStale"), refused["error"]?.jsonObject?.get("code"))
            assertFalse("references" in refused)
            for (enabled in listOf(false, true)) for (badVersion in listOf(false, true)) {
                val stale = query("stale-selected-$enabled-$badVersion", javaCall, mixed, enabled,
                    expectedHash = captureHash, staleVersion = badVersion, staleDigest = !badVersion)
                assertEquals(JsonPrimitive("java.overlay.documentStale"), stale["error"]?.jsonObject?.get("code"), stale.toString())
                assertFalse("references" in stale)
            }
        }
    }

    private fun compileJvmStaticMain(expectedClass: String) {
        val executable = if (maven) requireNotNull(System.getenv("REFACTORKIT_KOTLIN_DRAFT_MAVEN")) else setting("GRADLE")
        val command = if (maven) listOf(executable, "-o", "-Dmaven.repo.local=${setting("MAVEN_REPOSITORY")}", "compile")
            else listOf(executable, "--offline", "--no-daemon", "--max-workers=2",
                "-Pkotlin.compiler.execution.strategy=in-process", ":lib:classes")
        val output = Files.createTempFile(root.parent, "mixed-main-build-", ".log")
        val build = ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true)
            .redirectOutput(output.toFile()).start()
        val built = build.waitFor(180, TimeUnit.SECONDS)
        if (!built) build.destroyForcibly()
        assertTrue(built && build.exitValue() == 0, Files.readString(output))
        assertTrue(Files.walk(root).use { paths -> paths.anyMatch { it.fileName.toString() == expectedClass } })
    }

    private fun verifySavedJavaJvmStaticDefinition(
        draftMode: Boolean = false,
        referenceMode: String? = null,
        draftReferences: Boolean = false,
        javaDraftReferences: Boolean = false,
        savedKotlinCursor: Boolean = false,
        mixedKotlinJavaDraft: Boolean = false,
        javaMixedCursor: Boolean = false,
        javaMixedDefinition: Boolean = false,
    ) {
        prepareSavedKotlinCycle()
        val kotlinRoot = root.resolve(path).parent
        val packageLine = Files.readAllLines(root.resolve(path)).first()
        val pkg = packageLine.removePrefix("package ")
        val javaRoot = root.resolve(root.relativize(kotlinRoot).toString().replace("/src/main/kotlin", "/src/main/java"))
        val kotlin = kotlinRoot.resolve("JvmStaticAnswer.kt")
        val java = javaRoot.resolve("JvmStaticCaller.java")
        val declarations = """
            $packageLine
            class Answer {
                companion object {
                    @JvmStatic fun /* 😀 */ score(value: Int): Int = value + 1
                    fun score(value: String): Int = value.length
                }
                fun score(value: Long): Int = value.toInt()
            }
            class OtherAnswer { companion object { @JvmStatic fun score(value: Int): Int = value + 200 } }
            val mixedPeer = JvmStaticCaller.value()
        """.trimIndent().let {
            if (!javaDraftReferences) it else it.replace(
                "class OtherAnswer { companion object { @JvmStatic fun score(value: Int): Int = value + 200 } }",
                """
                    class OtherAnswer {
                        companion object {
                            @JvmStatic fun score(value: Int): Int = value + 200
                            @JvmStatic fun score(value: Long): Int = value.toInt() + 400
                            @JvmStatic fun score(value: String): Int = value.length
                        }
                    }
                """.trimIndent(),
            )
        } + "\n"
        val javaSource = """
            $packageLine;
            public class JvmStaticCaller {
                public static int value() { return 7; }
                public static int bridge() { return /* 😀 */ Answer.score(41); }
                public static int peer() { return /* 😀 */ JavaPeer.score(41); }
                public static int instance() { return new Answer().score(41L); }
            }
            class JavaPeer { static int score(int input) { return input; } }
        """.trimIndent().let {
            if (!javaDraftReferences) it else it.replace("    public static int bridge()", """
                |    public static int otherInt() { return OtherAnswer.score(41); }
                |    public static int otherLong() { return OtherAnswer.score(41L); }
                |    public static int otherString() { return OtherAnswer.score("text"); }
                |    public static int bridge()
            """.trimMargin().trimEnd())
        }.let { source ->
            val callers = if (savedKotlinCursor || javaMixedCursor)
                source.lineSequence().filterNot { "int otherInt()" in it }.joinToString("\n") else source
            if (javaMixedCursor) callers.replaceFirst(
                "return /* 😀 */ Answer.score(41)", "return /* 😀 */ OtherAnswer.score(DraftInputKt.argument())",
            ).replaceFirst(
                "    public static int peer()", "    public static int secondary() { return OtherAnswer.score(DraftArgument.value); }\n    public static int peer()",
            ) else callers
        } + "\n"
        Files.writeString(kotlin, declarations)
        Files.writeString(java, javaSource)
        val argument = javaRoot.resolve("DraftArgument.java")
        val savedArgument = if (javaMixedCursor) "$packageLine;\nclass DraftArgument { static int value = 41; }\n"
            else "$packageLine;\nclass DraftArgument { static long value = 41L; }\n"
        val helper = kotlinRoot.resolve("DraftInput.kt")
        val savedHelper = "$packageLine\nfun argument(): Int = 41\n"
        if (javaMixedCursor) Files.writeString(helper, savedHelper)
        if (draftMode || javaDraftReferences) Files.writeString(argument, savedArgument)
        val foreign = root.resolve(root.relativize(javaRoot).toString().replace("/src/main/java", "/src/test/java"))
            .resolve("Outside.java")
        val foreignSource = "$packageLine; class Outside {}"
        if (savedKotlinCursor || javaMixedCursor) {
            Files.createDirectories(foreign.parent)
            Files.writeString(foreign, foreignSource)
        }
        val callers = kotlinRoot.resolve("JvmStaticUses.kt")
        val calls = """
            $packageLine
            val direct = /* 😀 */ Answer.score(41)
            val explicit = /* 😀 */ Answer.Companion.score(41)
            val overload = Answer.score("other")
            val peer = OtherAnswer.score(41)
            val instance = Answer().score(41L)
        """.trimIndent() + "\n"
        val savedKotlinCalls = calls + if (javaDraftReferences) """
            val otherInt = /* 😀 */ OtherAnswer.Companion.score(40)
            val otherLong = OtherAnswer.score(40L)
            val otherLongExplicit = OtherAnswer.Companion.score(41L)
            val otherString = OtherAnswer.score("text")
            val otherStringExplicit = OtherAnswer.Companion.score("text")
        """.trimIndent() + "\n" else ""
        if (referenceMode != null) Files.writeString(callers, savedKotlinCalls)
        if (referenceMode == "warm") compileJvmStaticMain("Answer.class")
        before = images()
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        fun relative(file: Path) = root.relativize(file).joinToString("/")
        fun location(file: Path, text: String, marker: String) = buildJsonObject {
            val row = text.lineSequence().indexOfFirst { marker in it }
            val column = text.lineSequence().elementAt(row).indexOf("score")
            put("path", relative(file))
            put("range", buildJsonObject {
                put("start", position(column, row)); put("end", position(column + "score".length, row))
            })
        }
        fun identity(owner: String, descriptor: String = "(I)I") = buildJsonObject {
            put("kind", "callable"); put("ownerBinaryName", "$pkg.$owner")
            put("memberName", "score"); put("descriptor", descriptor)
        }
        withSavedRefactoringDaemon { daemon, start ->
            val kotlinAuthority = start()
            val authority = kotlinAuthority - "semanticLease"
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val features = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                .single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), features["javaSavedJvmStaticCompanionFunctionDefinition"])
            fun define(marker: String): JsonObject {
                val cursor = location(java, javaSource, marker)
                return call("intelligence.query", JsonObject(authority + buildJsonObject {
                    put("requestId", marker); put("kind", "definition"); put("languageId", "java")
                    put("path", relative(java)); put("position", cursor.getValue("range").jsonObject.getValue("start"))
                    put("expectedIndexGeneration", call("index.status").getValue("generation"))
                    put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                    put("kotlinDefinitionToolchain", compiler)
                }))
            }
            if (javaMixedCursor) {
                assertEquals(JsonPrimitive(true), features["javaMixedDraftJvmStaticCompanionFunctionReferences"])
                fun digest(text: String) = sha(text.toByteArray(Charsets.UTF_8))
                fun document(file: Path, version: Int, content: String) = buildJsonObject {
                    put("path", relative(file)); put("version", version); put("content", content)
                }
                val javaAnchor = document(java, 10, javaSource)
                val intPeer = document(argument, 20, savedArgument)
                val stringPeer = document(argument, 21, savedArgument.replace("int value = 41", "String value = \"peer\""))
                val cleanKotlin = document(callers, 30, savedKotlinCalls)
                val edited = savedKotlinCalls.replace("OtherAnswer.Companion.score(40)", "OtherAnswer.Companion.score(\"edited\")")
                assertNotEquals(savedKotlinCalls, edited)
                val cleanHelper = document(helper, 40, savedHelper)
                val editedHelper = document(helper, 41, "$packageLine\nfun argument(): String = \"helper\"\n")
                val generation = call("index.status").getValue("generation")
                fun refs(
                    label: String,
                    documents: List<JsonObject>,
                    include: Boolean = false,
                    limit: Int = 20,
                    marker: String = "int bridge()",
                    expectedOverlayHash: String? = null,
                    kind: String = "references",
                ): JsonObject {
                    val at = location(java, javaSource, marker)
                    return call("intelligence.query", JsonObject(authority + buildJsonObject {
                        put("requestId", label); put("kind", kind); put("languageId", "java")
                        put("path", relative(java)); put("position", at.getValue("range").jsonObject.getValue("start"))
                        put("expectedIndexGeneration", generation)
                        put("expectedDocumentVersion", 10); put("expectedDocumentSha256", digest(javaSource))
                        put("kotlinDefinitionToolchain", compiler); put("includeDeclaration", include); put("limit", limit)
                        expectedOverlayHash?.let { put("expectedOverlayHash", it) }
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "immutable-editor-overlay"); put("documents", JsonArray(documents))
                        })
                    }))
                }
                fun verify(reply: JsonObject, all: List<JsonObject>, documents: List<JsonObject>, descriptor: String, limit: Int = 20) {
                    assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
                    assertEquals(generation, reply["indexGeneration"])
                    assertEquals(JsonPrimitive("java-jdt-bindings-v1"), reply["providerId"])
                    assertEquals(JsonPrimitive(true), reply["sameModuleMixedDraftCallersAnalyzed"])
                    assertEquals(JsonPrimitive(false), reply["complete"])
                    assertEquals(JsonPrimitive("partial"), reply["completeness"])
                    assertEquals(identity("OtherAnswer\$Companion", descriptor), reply["jvmIdentity"])
                    assertEquals(identity("OtherAnswer", descriptor), reply["jvmStaticBridgeIdentity"])
                    assertEquals(JsonPrimitive(all.size), reply["total"])
                    val returned = all.take(limit)
                    assertEquals(JsonArray(returned), reply["references"])
                    assertEquals(JsonPrimitive(returned.size), reply["returned"])
                    assertEquals(JsonPrimitive(returned.size < all.size), reply["truncated"])
                    val captured = documents.associate {
                        it.getValue("path").jsonPrimitive.content to (it.getValue("version").jsonPrimitive.int to
                            digest(it.getValue("content").jsonPrimitive.content))
                    }
                    val expectedDigests = returned.associate {
                        val path = it.getValue("path").jsonPrimitive.content
                        path to JsonPrimitive(captured[path]?.second ?: digest(declarations))
                    }
                    assertEquals(JsonObject(expectedDigests), reply["referenceContentSha256"])
                    val observed = reply.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray.associate {
                        val doc = it.jsonObject
                        doc.getValue("path").jsonPrimitive.content to (doc.getValue("version").jsonPrimitive.int to
                            doc.getValue("contentSha256").jsonPrimitive.content)
                    }
                    assertEquals(captured, observed)
                }
                if (javaMixedDefinition) {
                    assertEquals(JsonPrimitive(true), features["javaMixedDraftJvmStaticCompanionFunctionDefinition"])
                    val intTarget = location(kotlin, declarations, "value + 200")
                    val stringMarker = "@JvmStatic fun score(value: String)"
                    val stringTarget = location(kotlin, declarations, stringMarker)
                    val movedMarker = "@JvmStatic fun /* 😀 */ score(value: String)"
                    val moved = declarations.replaceFirst(stringMarker, "\n\n        $movedMarker")
                    assertNotEquals(declarations, moved)
                    val helperOnly = listOf(javaAnchor, intPeer, cleanKotlin, editedHelper)
                    val movedCapture = helperOnly + document(kotlin, 51, moved)
                    fun definition(label: String, captured: List<JsonObject>, marker: String = "int bridge()", hash: String? = null) =
                        refs(label, captured, marker = marker, expectedOverlayHash = hash, kind = "definition")
                    fun verifyDefinition(
                        reply: JsonObject,
                        captured: List<JsonObject>,
                        target: JsonObject,
                        descriptor: String,
                        declarationText: String,
                        origin: String,
                    ) {
                        assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
                        assertEquals(generation, reply["indexGeneration"])
                        assertEquals(JsonPrimitive("java-jdt-bindings-v1"), reply["providerId"])
                        assertEquals(JsonPrimitive(origin), reply["definitionOrigin"])
                        assertEquals(identity("OtherAnswer\$Companion", descriptor), reply["jvmIdentity"])
                        assertEquals(identity("OtherAnswer", descriptor), reply["jvmStaticBridgeIdentity"])
                        assertEquals(JsonArray(listOf(target)), reply["locations"])
                        assertEquals(buildJsonObject { put(relative(kotlin), digest(declarationText)) }, reply["definitionContentSha256"])
                        val expected = captured.associate { doc ->
                            doc.getValue("path").jsonPrimitive.content to (doc.getValue("version").jsonPrimitive.int to
                                digest(doc.getValue("content").jsonPrimitive.content))
                        }
                        val actual = reply.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray.associate {
                            val doc = it.jsonObject
                            doc.getValue("path").jsonPrimitive.content to (doc.getValue("version").jsonPrimitive.int to
                                doc.getValue("contentSha256").jsonPrimitive.content)
                        }
                        assertEquals(expected, actual)
                    }
                    val javaOnly = listOf(javaAnchor, intPeer)
                    verifyDefinition(definition("java-only-int", javaOnly), javaOnly, intTarget, "(I)I", declarations, "local-kotlin-source")
                    verifyDefinition(definition("helper-only", helperOnly), helperOnly, stringTarget,
                        "(Ljava/lang/String;)I", declarations, "local-kotlin-source")
                    verifyDefinition(definition("moved", movedCapture), movedCapture, location(kotlin, moved, movedMarker),
                        "(Ljava/lang/String;)I", moved, "local-kotlin-draft")
                    verifyDefinition(definition("back-to-saved", helperOnly), helperOnly, stringTarget,
                        "(Ljava/lang/String;)I", declarations, "local-kotlin-source")
                    val ordinary = definition("ordinary-java", helperOnly, "int peer()")
                    assertEquals(JsonArray(listOf(location(java, javaSource, "class JavaPeer"))), ordinary["locations"])
                    assertFalse("jvmStaticBridgeIdentity" in ordinary)
                    val usage = refs("mixed-refs-regression", helperOnly, include = true)
                    assertEquals(JsonPrimitive(true), usage["sameModuleMixedDraftCallersAnalyzed"])
                    assertTrue(stringTarget in usage.getValue("references").jsonArray)
                    val failures = listOf(
                        definition("stale", movedCapture, hash = "0".repeat(64)) to "java.overlay.hashStale",
                        definition("outside", helperOnly + document(foreign, 52, foreignSource)) to
                            "java.overlay.jvmStaticScopeUnavailable",
                    )
                    for ((reply, code) in failures) {
                        assertEquals(JsonPrimitive(code), reply["error"]?.jsonObject?.get("code"), reply.toString())
                        assertFalse("locations" in reply)
                    }
                    return@withSavedRefactoringDaemon
                }
                val main = location(java, javaSource, "int bridge()")
                val secondary = location(java, javaSource, "int secondary()")
                val intKotlin = location(callers, savedKotlinCalls, "val peer")
                val editedUse = location(callers, savedKotlinCalls, "val otherInt")
                val baseline = listOf(javaAnchor, intPeer, cleanKotlin, cleanHelper)
                val first = refs("int-baseline", baseline)
                verify(first, listOf(main, secondary, intKotlin, editedUse), baseline, "(I)I")
                val encoded = baseline.sortedBy { it.getValue("path").jsonPrimitive.content }.joinToString("") {
                    it.getValue("path").jsonPrimitive.content + "\u0000" + it.getValue("version").jsonPrimitive.content +
                        "\u0000" + it.getValue("content").jsonPrimitive.content + "\u0000"
                }
                val overlayHash = sha(encoded.toByteArray(Charsets.UTF_8))
                assertEquals(JsonPrimitive(overlayHash), first.getValue("sourceAuthority").jsonObject["overlayHash"])
                val pinned = refs("int-pinned", baseline, expectedOverlayHash = overlayHash)
                verify(pinned, listOf(main, secondary, intKotlin, editedUse), baseline, "(I)I")
                assertEquals(first["sourceAuthority"], pinned["sourceAuthority"])
                val kotlinOnly = listOf(javaAnchor, intPeer, document(callers, 31, edited), cleanHelper)
                verify(refs("kotlin-only", kotlinOnly), listOf(main, secondary, intKotlin), kotlinOnly, "(I)I")
                val javaOnly = listOf(javaAnchor, stringPeer, document(callers, 32, savedKotlinCalls), cleanHelper)
                verify(refs("java-only", javaOnly), listOf(main, intKotlin, editedUse), javaOnly, "(I)I")
                val both = listOf(javaAnchor, stringPeer, document(callers, 33, edited), cleanHelper)
                verify(refs("both", both), listOf(main, intKotlin), both, "(I)I")
                val helperOnly = listOf(javaAnchor, document(argument, 22, savedArgument),
                    document(callers, 34, savedKotlinCalls), editedHelper)
                val stringReferences = listOf(location(java, javaSource, "int otherString()"), main,
                    location(callers, savedKotlinCalls, "val otherString ="), location(callers, savedKotlinCalls, "val otherStringExplicit"))
                verify(refs("helper-only", helperOnly), stringReferences, helperOnly, "(Ljava/lang/String;)I")
                val declaration = location(kotlin, declarations, "@JvmStatic fun score(value: String)")
                verify(refs("truncated", helperOnly, include = true, limit = 1), stringReferences.take(2) +
                    listOf(declaration) + stringReferences.drop(2), helperOnly, "(Ljava/lang/String;)I", 1)
                val ordinary = refs("ordinary", helperOnly, marker = "int peer()")
                assertEquals(JsonPrimitive("semantic"), ordinary["completeness"], ordinary.toString())
                assertFalse("sameModuleMixedDraftCallersAnalyzed" in ordinary)
                assertEquals(JsonArray(listOf(location(java, javaSource, "int peer()"))), ordinary["references"])
                val failures = listOf(
                    refs("stale", helperOnly, expectedOverlayHash = "0".repeat(64)) to "java.overlay.hashStale",
                    refs("stale-document-version", listOf(document(java, 11, javaSource)) + helperOnly.drop(1)) to "java.overlay.documentStale",
                    refs("stale-document-digest", listOf(document(java, 10, javaSource + "// changed\n")) + helperOnly.drop(1)) to "java.overlay.documentStale",
                    refs("outside", helperOnly + document(foreign, 50, foreignSource)) to "java.overlay.jvmStaticScopeUnavailable",
                    refs("declaration-draft", helperOnly + document(kotlin, 51, declarations + "\n")) to "kotlin.draftSavedKotlinDivergent",
                )
                for ((reply, code) in failures) {
                    assertEquals(JsonPrimitive(code), reply["error"]?.jsonObject?.get("code"), reply.toString())
                    assertFalse("references" in reply)
                }
                return@withSavedRefactoringDaemon
            }
            if (savedKotlinCursor) {
                assertEquals(JsonPrimitive(true), features["mixedJvmSavedKotlinJavaDraftJvmStaticCompanionFunctionReferences"])
                if (mixedKotlinJavaDraft) assertEquals(
                    JsonPrimitive(true), features["mixedJvmKotlinJavaDraftJvmStaticCompanionFunctionReferences"],
                )
                fun digest(text: String) = sha(text.toByteArray(Charsets.UTF_8))
                fun capture(file: Path, version: Int, content: String) = buildJsonObject {
                    put("path", relative(file)); put("version", version); put("content", content)
                }
                val draft = javaSource.replaceFirst(
                    "return /* 😀 */ Answer.score(41)", "return /* 😀 */ OtherAnswer.score(DraftArgument.value)",
                )
                val intArgument = savedArgument.replace("long value = 41L", "int value = 41")
                val stringArgument = savedArgument.replace("long value = 41L", "String value = \"text\"")
                val declaration = location(kotlin, declarations, "value + 200")
                val savedCalls = listOf(location(callers, savedKotlinCalls, "val peer"), location(callers, savedKotlinCalls, "val otherInt"))
                val javaUse = location(java, draft, "int bridge()")
                val generation = call("index.status").getValue("generation")
                fun query(
                    cursor: JsonObject,
                    peer: String,
                    peerVersion: Int,
                    selectedText: String,
                    include: Boolean = false,
                    limit: Int = 20,
                    extra: JsonObject? = null,
                    overlayHash: String? = null,
                    selectedVersion: Int = 10,
                ): JsonObject {
                    val selected = if (cursor["path"] == JsonPrimitive(relative(kotlin))) kotlin else callers
                    val documents = listOf(capture(selected, selectedVersion, selectedText), capture(java, 55, draft),
                        capture(argument, peerVersion, peer)) + listOfNotNull(extra)
                    return call("intelligence.query", JsonObject(kotlinAuthority + buildJsonObject {
                        put("requestId", "saved-kotlin-java-draft-$peerVersion"); put("kind", "references"); put("languageId", "kotlin")
                        put("path", relative(selected)); put("position", cursor.getValue("range").jsonObject.getValue("start"))
                        put("expectedIndexGeneration", generation)
                        put("expectedDocumentVersion", selectedVersion); put("expectedDocumentSha256", digest(selectedText))
                        put("includeDeclaration", include); put("limit", limit)
                        overlayHash?.let { put("expectedOverlayHash", it) }
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "immutable-editor-overlay"); put("documents", JsonArray(documents))
                        })
                    }))
                }
                fun verify(
                    reply: JsonObject,
                    all: List<JsonObject>,
                    limit: Int,
                    selected: Path,
                    peerVersion: Int,
                    peer: String,
                    kotlinDraft: JsonObject? = null,
                    selectedVersion: Int = 10,
                ) {
                    assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
                    assertEquals(JsonPrimitive("kotlin-k2-draft-assist-v1"), reply["providerId"])
                    assertEquals(generation, reply["indexGeneration"])
                    val marker = if (kotlinDraft == null) "sameModuleJavaDraftCallersAnalyzed" else "sameModuleMixedDraftCallersAnalyzed"
                    val other = if (kotlinDraft == null) "sameModuleMixedDraftCallersAnalyzed" else "sameModuleJavaDraftCallersAnalyzed"
                    assertEquals(JsonPrimitive(true), reply[marker])
                    assertFalse(other in reply)
                    assertEquals(JsonPrimitive(false), reply["complete"])
                    assertEquals(identity("OtherAnswer\$Companion"), reply["jvmIdentity"])
                    assertEquals(identity("OtherAnswer"), reply["jvmStaticBridgeIdentity"])
                    assertEquals(JsonPrimitive(all.size), reply["total"])
                    val returned = all.take(limit)
                    assertEquals(JsonArray(returned), reply["references"])
                    assertEquals(JsonPrimitive(returned.size), reply["returned"])
                    assertEquals(JsonPrimitive(returned.size != all.size), reply["truncated"])
                    val digests = mutableMapOf(relative(kotlin) to digest(declarations),
                        relative(callers) to digest(savedKotlinCalls), relative(java) to digest(draft))
                    kotlinDraft?.let {
                        digests[it.getValue("path").jsonPrimitive.content] = digest(it.getValue("content").jsonPrimitive.content)
                    }
                    assertEquals(JsonObject(returned.associate {
                        val path = it.getValue("path").jsonPrimitive.content
                        path to JsonPrimitive(digests.getValue(path))
                    }), reply["referenceContentSha256"])
                    val captured = reply.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray
                    val authority = mutableMapOf(relative(selected) to (selectedVersion to digests.getValue(relative(selected))),
                        relative(java) to (55 to digest(draft)), relative(argument) to (peerVersion to digest(peer)))
                    kotlinDraft?.let {
                        val name = it.getValue("path").jsonPrimitive.content
                        authority[name] = it.getValue("version").jsonPrimitive.int to digests.getValue(name)
                    }
                    assertEquals(authority, captured.associate {
                            val doc = it.jsonObject
                            doc.getValue("path").jsonPrimitive.content to
                                (doc.getValue("version").jsonPrimitive.int to doc.getValue("contentSha256").jsonPrimitive.content)
                        })
                }
                val first = query(declaration, intArgument, 1, declarations)
                verify(first, listOf(javaUse) + savedCalls, 20, kotlin, 1, intArgument)
                if (mixedKotlinJavaDraft) {
                    val edited = savedKotlinCalls.replace("OtherAnswer.Companion.score(40)", "OtherAnswer.Companion.score(\"changed\")")
                    assertNotEquals(savedKotlinCalls, edited)
                    val stable = savedCalls.first()
                    val kotlinDraft = capture(callers, 11, edited)
                    verify(query(stable, intArgument, 1, edited, selectedVersion = 11), listOf(javaUse, stable),
                        20, callers, 1, intArgument, kotlinDraft, selectedVersion = 11)
                    verify(query(declaration, stringArgument, 2, declarations), savedCalls, 20, kotlin, 2, stringArgument)
                    val both = query(declaration, stringArgument, 2, declarations, extra = kotlinDraft)
                    verify(both, listOf(stable), 20, kotlin, 2, stringArgument, kotlinDraft)
                    verify(query(declaration, stringArgument, 2, declarations, include = true, extra = kotlinDraft),
                        listOf(declaration, stable), 20, kotlin, 2, stringArgument, kotlinDraft)
                    verify(query(declaration, stringArgument, 2, declarations, include = true, limit = 1, extra = kotlinDraft),
                        listOf(declaration, stable), 1, kotlin, 2, stringArgument, kotlinDraft)
                    val firstHash = first.getValue("sourceAuthority").jsonObject.getValue("overlayHash").jsonPrimitive.content
                    val refusals = listOf(
                        query(stable, stringArgument, 2, edited, selectedVersion = 11, overlayHash = firstHash) to
                            "kotlin.draftAuthorityStale",
                        query(stable, stringArgument, 2, edited, selectedVersion = 11,
                            extra = capture(kotlin, 12, declarations + "\n")) to "kotlin.draftSavedKotlinDivergent",
                    )
                    for ((reply, code) in refusals) {
                        assertEquals(JsonPrimitive(code), reply["error"]?.jsonObject?.get("code"), reply.toString())
                        assertFalse("references" in reply)
                    }
                    return@withSavedRefactoringDaemon
                }
                verify(query(savedCalls[0], stringArgument, 2, savedKotlinCalls), savedCalls, 20, callers, 2, stringArgument)
                verify(query(savedCalls[0], stringArgument, 2, savedKotlinCalls, include = true, limit = 1),
                    listOf(declaration) + savedCalls, 1, callers, 2, stringArgument)
                val hash = first.getValue("sourceAuthority").jsonObject.getValue("overlayHash").jsonPrimitive.content
                val refusals = listOf(
                    query(declaration, stringArgument, 2, declarations, overlayHash = hash) to "kotlin.draftAuthorityStale",
                    query(declaration, stringArgument, 2, declarations + "\n") to "kotlin.draftSavedKotlinDivergent",
                    query(declaration, stringArgument, 2, declarations, extra = capture(foreign, 3, foreignSource)) to
                        "java.overlay.jvmStaticScopeUnavailable",
                )
                for ((reply, code) in refusals) {
                    assertEquals(JsonPrimitive(code), reply["error"]?.jsonObject?.get("code"), reply.toString())
                    assertFalse("references" in reply)
                }
                return@withSavedRefactoringDaemon
            }
            if (javaDraftReferences) {
                assertEquals(JsonPrimitive(true), features["javaDraftJvmStaticCompanionFunctionReferences"])
                fun digest(text: String) = sha(text.toByteArray(Charsets.UTF_8))
                val draft = javaSource.replaceFirst(
                    "return /* 😀 */ Answer.score(41)", "return /* 😀 */ OtherAnswer.score(DraftArgument.value)",
                )
                val intArgument = savedArgument.replace("long value = 41L", "int value = 41")
                val stringArgument = savedArgument.replace("long value = 41L", "String value = \"text\"")
                fun query(
                    label: String,
                    peer: String,
                    peerVersion: Int,
                    caller: String = draft,
                    callerVersion: Int = 55,
                    marker: String = "int bridge()",
                    overlayHash: String? = null,
                ): JsonObject {
                    val cursor = location(java, caller, marker)
                    return call("intelligence.query", JsonObject(authority + buildJsonObject {
                        put("requestId", label); put("kind", "references"); put("languageId", "java")
                        put("path", relative(java)); put("position", cursor.getValue("range").jsonObject.getValue("start"))
                        put("expectedIndexGeneration", call("index.status").getValue("generation"))
                        put("expectedDocumentVersion", callerVersion); put("expectedDocumentSha256", digest(caller))
                        put("kotlinDefinitionToolchain", compiler); put("includeDeclaration", false)
                        overlayHash?.let { put("expectedOverlayHash", it) }
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "immutable-editor-overlay")
                            put("documents", buildJsonArray {
                                add(buildJsonObject { put("path", relative(java)); put("version", callerVersion); put("content", caller) })
                                add(buildJsonObject { put("path", relative(argument)); put("version", peerVersion); put("content", peer) })
                            })
                        })
                    }))
                }
                val cases = listOf(
                    Triple(savedArgument, "(J)I", "Long"),
                    Triple(intArgument, "(I)I", "Int"),
                    Triple(stringArgument, "(Ljava/lang/String;)I", "String"),
                )
                for ((index, case) in cases.withIndex()) {
                    val (peer, descriptor, type) = case
                    val javaMarker = "int other$type()"
                    val kotlinMarkers = if (type == "Int") listOf("val peer", "val otherInt")
                        else listOf("val other$type =", "val other${type}Explicit")
                    val reply = query("select-$descriptor", peer, index + 1)
                    assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
                    assertEquals(JsonPrimitive("java-jdt-bindings-v1"), reply["providerId"])
                    assertEquals(JsonPrimitive("partial"), reply["completeness"])
                    assertEquals(JsonPrimitive(false), reply["complete"])
                    assertEquals(identity("OtherAnswer\$Companion", descriptor), reply["jvmIdentity"])
                    assertEquals(identity("OtherAnswer", descriptor), reply["jvmStaticBridgeIdentity"])
                    val locations = listOf(location(java, draft, javaMarker), location(java, draft, "int bridge()")) +
                        kotlinMarkers.map { location(callers, savedKotlinCalls, it) }
                    assertEquals(JsonArray(locations), reply["references"])
                    assertEquals(JsonPrimitive(4), reply["total"])
                    assertEquals(buildJsonObject {
                        put(relative(java), digest(draft)); put(relative(callers), digest(savedKotlinCalls))
                    }, reply["referenceContentSha256"])
                    val captured = reply.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray
                    assertEquals(mapOf(relative(java) to (55 to digest(draft)), relative(argument) to (index + 1 to digest(peer))),
                        captured.associate {
                            val doc = it.jsonObject
                            doc.getValue("path").jsonPrimitive.content to
                                (doc.getValue("version").jsonPrimitive.int to doc.getValue("contentSha256").jsonPrimitive.content)
                        })
                }
                val stale = query("stale-hash", stringArgument, 3, overlayHash = "0".repeat(64))
                assertEquals(JsonPrimitive("java.overlay.hashStale"), stale["error"]?.jsonObject?.get("code"))
                assertFalse("references" in stale)
                val peer = query("ordinary-java", stringArgument, 3, marker = "int peer()")
                assertEquals(JsonPrimitive("semantic"), peer["completeness"])
                assertFalse("jvmStaticBridgeIdentity" in peer)
                val inconsistent = draft.replace("static int value()", "static int renamedValue()")
                val fallback = query("saved-kotlin-unproved", stringArgument, 3, inconsistent, 56)
                assertEquals(JsonPrimitive("ready"), fallback["status"], fallback.toString())
                assertEquals(JsonPrimitive("semantic"), fallback["completeness"])
                assertFalse("jvmStaticBridgeIdentity" in fallback)
                assertFalse("referenceContentSha256" in fallback)
                return@withSavedRefactoringDaemon
            }
            if (draftReferences) {
                assertEquals(JsonPrimitive(true), features["mixedJvmDraftJvmStaticCompanionFunctionReferences"])
                fun digest(text: String) = sha(text.toByteArray(Charsets.UTF_8))
                fun query(
                    content: String,
                    version: Int,
                    declarationText: String = declarations,
                    newTarget: Boolean = false,
                    expectedOverlay: String? = null,
                ): JsonObject {
                    val selected = if (newTarget) location(callers, content, "val direct")
                        else location(kotlin, declarations, "@JvmStatic")
                    return call("intelligence.query", JsonObject(kotlinAuthority + buildJsonObject {
                        put("requestId", "draft-bridge-refs-$version"); put("kind", "references"); put("languageId", "kotlin")
                        put("path", selected.getValue("path")); put("position", selected.getValue("range").jsonObject.getValue("start"))
                        put("expectedDocumentVersion", if (newTarget) version else 25)
                        put("expectedDocumentSha256", digest(if (newTarget) content else declarationText))
                        put("includeDeclaration", false)
                        expectedOverlay?.let { put("expectedOverlayHash", it) }
                        put("sourceAuthority", buildJsonObject {
                            put("kind", "immutable-editor-overlay")
                            put("documents", buildJsonArray {
                                add(buildJsonObject { put("path", relative(kotlin)); put("version", if (newTarget) 26 else 25); put("content", declarationText) })
                                add(buildJsonObject { put("path", relative(callers)); put("version", version); put("content", content) })
                            })
                        })
                    }))
                }
                val first = calls + "\n"
                val edited = first.replace("Answer.Companion.score(41)", "Answer.Companion.score(\"other\")")
                val javaUse = location(java, javaSource, "int bridge()")
                for ((index, draft) in listOf(first, edited).withIndex()) {
                    val reply = query(draft, 31 + index)
                    assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
                    assertEquals(JsonPrimitive(true), reply["sameModuleSavedJavaCallersAnalyzed"])
                    assertEquals(JsonPrimitive("partial"), reply["completeness"])
                    assertEquals(JsonPrimitive(false), reply["complete"])
                    assertEquals(identity("Answer\$Companion"), reply["jvmIdentity"])
                    assertEquals(identity("Answer"), reply["jvmStaticBridgeIdentity"])
                    val uses = listOf(javaUse, location(callers, draft, "val direct")) +
                        listOfNotNull(location(callers, draft, "val explicit").takeIf { index == 0 })
                    assertEquals(JsonArray(uses), reply["references"])
                    assertEquals(JsonPrimitive(3 - index), reply["total"])
                    assertEquals(buildJsonObject {
                        put(relative(java), digest(javaSource)); put(relative(callers), digest(draft))
                    }, reply["referenceContentSha256"])
                    val captured = reply.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray
                    assertEquals(mapOf(relative(kotlin) to (25 to digest(declarations)), relative(callers) to (31 + index to digest(draft))),
                        captured.associate {
                            val document = it.jsonObject
                            document.getValue("path").jsonPrimitive.content to
                                (document.getValue("version").jsonPrimitive.int to document.getValue("contentSha256").jsonPrimitive.content)
                        })
                    if (index == 0) {
                        val overlayHash = reply.getValue("sourceAuthority").jsonObject.getValue("overlayHash").jsonPrimitive.content
                        val stale = query(edited, 32, expectedOverlay = overlayHash)
                        assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), stale["error"]?.jsonObject?.get("code"))
                        assertFalse("references" in stale)
                    }
                }
                val newDeclarations = declarations +
                    "class DraftAnswer { companion object { @JvmStatic fun score(value: Int): Int = value } }\n"
                val newDraft = edited.replaceFirst("Answer.score(41)", "DraftAnswer.score(41)")
                val unqualified = query(newDraft, 33, newDeclarations, newTarget = true)
                assertEquals(JsonPrimitive("ready"), unqualified["status"], unqualified.toString())
                assertEquals(identity("DraftAnswer"), unqualified["jvmStaticBridgeIdentity"])
                assertFalse("sameModuleSavedJavaCallersAnalyzed" in unqualified)
                assertEquals(JsonArray(listOf(location(callers, newDraft, "val direct"))), unqualified["references"])
                return@withSavedRefactoringDaemon
            }
            if (referenceMode != null) {
                assertEquals(JsonPrimitive(true), features["mixedJvmSavedJvmStaticCompanionFunctionReferences"])
                val declaration = location(kotlin, declarations, "@JvmStatic")
                val javaUse = location(java, javaSource, "int bridge()")
                val callSites = listOf(javaUse, location(callers, calls, "val direct"), location(callers, calls, "val explicit"))
                val sourceHashes = mapOf(
                    relative(kotlin) to sha(declarations.toByteArray()), relative(java) to sha(javaSource.toByteArray()),
                    relative(callers) to sha(calls.toByteArray()),
                )
                fun references(selected: JsonObject, language: String, include: Boolean = false, limit: Int = 20): JsonObject {
                    val input = if (language == "java") authority + ("kotlinDefinitionToolchain" to compiler) else kotlinAuthority
                    return call("intelligence.query", JsonObject(input + buildJsonObject {
                        put("requestId", "references-$language-$include-$limit"); put("kind", "references")
                        put("languageId", language); put("path", selected.getValue("path"))
                        put("position", selected.getValue("range").jsonObject.getValue("start"))
                        put("expectedIndexGeneration", call("index.status").getValue("generation"))
                        put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                        put("includeDeclaration", include); put("limit", limit)
                    }))
                }
                for ((cursor, language) in listOf(declaration to "kotlin", javaUse to "java")) {
                    fun verify(include: Boolean, limit: Int) {
                        val expected = (callSites + listOfNotNull(declaration.takeIf { include }))
                            .sortedWith(compareBy({ it.getValue("path").jsonPrimitive.content },
                                { it.getValue("range").jsonObject.getValue("start").jsonObject.getValue("line").jsonPrimitive.content.toInt() }))
                        val reply = references(cursor, language, include, limit)
                        assertEquals(JsonPrimitive("ready"), reply["status"], reply.toString())
                        assertEquals(JsonPrimitive(if (language == "java") "java-jdt-bindings-v1" else "kotlin-k2-fir-usages-v1"), reply["providerId"])
                        assertEquals(JsonPrimitive("companion"), reply["functionDeclarationKind"])
                        assertEquals(identity("Answer\$Companion"), reply["jvmIdentity"])
                        assertEquals(identity("Answer"), reply["jvmStaticBridgeIdentity"])
                        assertEquals(JsonPrimitive(false), reply["complete"])
                        assertEquals(JsonPrimitive("partial"), reply["completeness"])
                        assertEquals(JsonPrimitive(expected.size), reply["total"])
                        assertEquals(JsonPrimitive(minOf(limit, expected.size)), reply["returned"])
                        assertEquals(JsonPrimitive(limit < expected.size), reply["truncated"])
                        assertEquals(JsonArray(expected.take(limit)), reply["references"])
                        assertEquals(JsonObject(expected.take(limit).associate {
                            val name = it.getValue("path").jsonPrimitive.content
                            name to JsonPrimitive(sourceHashes.getValue(name))
                        }), reply["referenceContentSha256"])
                        assertTrue(listOf("backend", "indexGeneration", "contextHash", "platformIdentities", "provenanceHash",
                            "sourceAuthority", "warningCount").all(reply::containsKey))
                    }
                    verify(false, 20)
                    verify(true, 20)
                    verify(true, 1)
                }
                val peer = references(location(java, javaSource, "int peer()"), "java")
                assertEquals(JsonPrimitive("ready"), peer["status"], peer.toString())
                assertFalse("jvmStaticBridgeIdentity" in peer)
                assertEquals(JsonPrimitive("semantic"), peer["completeness"])
                return@withSavedRefactoringDaemon
            }
            if (draftMode) {
                assertEquals(JsonPrimitive(true), features["javaDraftJvmStaticCompanionFunctionDefinition"])
                val buffer = javaSource.replace("Answer.score(41)", "OtherAnswer.score(DraftArgument.value)")
                val argumentBuffer = savedArgument.replace("long value = 41L", "int value = 41")
                fun digest(content: String) = sha(content.toByteArray(Charsets.UTF_8))
                fun document(file: Path, version: Int, content: String) = buildJsonObject {
                    put("path", relative(file)); put("version", version); put("content", content)
                }
                val cursor = location(java, buffer, "int bridge()")
                val params = JsonObject(authority + buildJsonObject {
                    put("requestId", "draft-bridge"); put("kind", "definition"); put("languageId", "java")
                    put("path", relative(java)); put("position", cursor.getValue("range").jsonObject.getValue("start"))
                    put("expectedIndexGeneration", call("index.status").getValue("generation"))
                    put("expectedDocumentVersion", 12); put("expectedDocumentSha256", digest(buffer))
                    put("kotlinDefinitionToolchain", compiler)
                    put("sourceAuthority", buildJsonObject {
                        put("kind", "immutable-editor-overlay")
                        put("documents", JsonArray(listOf(document(java, 12, buffer), document(argument, 4, argumentBuffer))))
                    })
                })
                val result = call("intelligence.query", params)
                assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                assertEquals(JsonPrimitive("local-kotlin-source"), result["definitionOrigin"])
                assertEquals(identity("OtherAnswer\$Companion"), result["jvmIdentity"])
                assertEquals(identity("OtherAnswer"), result["jvmStaticBridgeIdentity"])
                assertEquals(JsonArray(listOf(location(kotlin, declarations, "class OtherAnswer"))), result["locations"])
                assertEquals(buildJsonObject { put(relative(kotlin), digest(declarations)) }, result["definitionContentSha256"])
                val captured = result.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray
                assertEquals(mapOf(relative(java) to (12 to digest(buffer)), relative(argument) to (4 to digest(argumentBuffer))),
                    captured.associate { entry ->
                        val doc = entry.jsonObject
                        doc.getValue("path").jsonPrimitive.content to
                            (doc.getValue("version").jsonPrimitive.content.toInt() to doc.getValue("contentSha256").jsonPrimitive.content)
                    })
                val stale = call("intelligence.query", JsonObject(params + ("expectedDocumentVersion" to JsonPrimitive(11))))
                assertEquals(JsonPrimitive("java.overlay.documentStale"), stale["error"]?.jsonObject?.get("code"))
                assertFalse("locations" in stale)
                val saved = define("int bridge()")
                assertEquals(identity("Answer"), saved["jvmStaticBridgeIdentity"])
                return@withSavedRefactoringDaemon
            }
            val result = define("int bridge()")
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(JsonPrimitive("java-jdt-bindings-v1"), result["providerId"])
            assertEquals(JsonPrimitive("local-kotlin-source"), result["definitionOrigin"])
            assertEquals(JsonPrimitive("companion"), result["functionDeclarationKind"])
            assertEquals(identity("Answer\$Companion"), result["jvmIdentity"])
            assertEquals(identity("Answer"), result["jvmStaticBridgeIdentity"])
            assertFalse("downstreamMainScope" in result)
            assertEquals(JsonArray(listOf(location(kotlin, declarations, "@JvmStatic"))), result["locations"])
            assertEquals(buildJsonObject {
                put(relative(kotlin), sha(declarations.toByteArray(Charsets.UTF_8)))
            }, result["definitionContentSha256"])
            assertEquals(buildJsonObject {
                put("kind", "saved-snapshot"); put("path", relative(java))
                put("contentSha256", sha(javaSource.toByteArray(Charsets.UTF_8)))
            }, result["sourceAuthority"])
            val peer = define("int peer()")
            assertEquals(JsonPrimitive("ready"), peer["status"], peer.toString())
            assertEquals(JsonArray(listOf(location(java, javaSource, "class JavaPeer"))), peer["locations"])
            assertFalse("jvmStaticBridgeIdentity" in peer)
            assertFalse("jvmStaticBridgeIdentity" in define("int instance()"))
        }
        assertEquals(referenceMode == "warm", images().keys.any { it.toString().endsWith(".class") })
    }

    private fun checkJavaUpstreamPropertyDefinition(
        authority: JsonObject,
        pkg: String,
        declaration: String,
        java: String,
        sources: Map<String, String>,
        call: (String, JsonObject) -> JsonObject,
    ) {
        val compiler = Files.readString(Path.of(setting("COMPILER"))).let { Json.parseToJsonElement(it).jsonObject }
        fun request(accessor: String, marker: String): JsonObject {
            val lines = sources.getValue(java).lines()
            val row = lines.indexOfFirst { accessor in it && marker in it }
            assertTrue(row >= 0, "$accessor:$marker")
            val column = lines[row].indexOf(accessor)
            val generation = call("index.status", buildJsonObject {}).getValue("generation")
            return call("intelligence.query", JsonObject(authority - "semanticLease" + buildJsonObject {
                put("requestId", "$accessor:$marker"); put("kind", "definition"); put("languageId", "java")
                put("expectedIndexGeneration", generation); put("path", java); put("position", position(column, row))
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("kotlinDefinitionToolchain", compiler)
            }))
        }
        val identities = mutableMapOf<String, JsonObject>()
        for ((accessor, property, access) in listOf(
            Triple("getPublicValue", "publicValue", "read"),
            Triple("getPublicCounter", "publicCounter", "read"),
            Triple("setPublicCounter", "publicCounter", "write"),
        )) {
            val result = request(accessor, if (access == "write") "seed());" else "== 42")
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(JsonPrimitive("upstream-kotlin-source"), result["definitionOrigin"])
            assertEquals(JsonPrimitive("top-level"), result["propertyDeclarationKind"])
            assertEquals(JsonPrimitive(if (property == "publicCounter") "var" else "val"), result["propertyMutability"])
            assertEquals(JsonPrimitive(access), result["accessKind"])
            assertFalse("jvmIdentity" in result)
            assertEquals(JsonPrimitive("java-jdt-bindings-v1"), result["providerId"])
            assertTrue(result.getValue("provenanceHash").jsonPrimitive.content.matches(Regex("[0-9a-f]{64}")))
            val identity = result.getValue("kotlinPropertyIdentity").jsonObject
            assertEquals(JsonPrimitive("property"), identity["kind"])
            assertEquals(JsonPrimitive("$pkg.PublicPropertiesKt"), identity["ownerBinaryName"])
            assertEquals(JsonPrimitive(property), identity["propertyName"])
            assertEquals(JsonPrimitive("I"), identity["descriptor"])
            assertTrue(identity.getValue("symbolId").jsonPrimitive.content.isNotBlank())
            identities.put(property, identity)?.let { assertEquals(it, identity) }
            val scope = result.getValue("downstreamMainScope").jsonObject
            assertEquals(JsonPrimitive(if (maven) "lib" else ":lib"), scope["ownerModuleId"])
            assertEquals(JsonPrimitive(if (maven) "app" else ":app"), scope["consumerModuleId"])
            val text = sources.getValue(declaration)
            val lines = text.lines()
            val row = lines.indexOfFirst { "$property:" in it }
            val column = lines[row].indexOf(property)
            assertEquals(buildJsonArray {
                add(buildJsonObject {
                    put("path", declaration)
                    put("range", buildJsonObject {
                        put("start", position(column, row)); put("end", position(column + property.length, row))
                    })
                })
            }, result["locations"])
            assertEquals(buildJsonObject { put(declaration, sha(text.toByteArray())) }, result["definitionContentSha256"])
        }
        val peer = request("setPublicCounter", "Peer.setPublicCounter(10)")
        assertEquals(JsonPrimitive("ready"), peer["status"], peer.toString())
        assertTrue(peer.getValue("locations").jsonArray.single().jsonObject.getValue("path").jsonPrimitive.content.endsWith("/Peer.java"))
        val overload = request("setPublicCounter", "setPublicCounter(\"peer\")")
        for (result in listOf(peer, overload)) {
            assertFalse("kotlinPropertyIdentity" in result)
            assertFalse("downstreamMainScope" in result)
        }
    }

    private fun checkDownstreamPropertyNavigation(
        authority: JsonObject,
        pkg: String,
        declaration: String,
        caller: String,
        java: String,
        sources: Map<String, String>,
        query: (JsonObject) -> JsonObject,
    ) {
        fun location(path: String, token: String, marker: String): JsonObject {
            val lines = sources.getValue(path).lines()
            val row = lines.indexOfFirst { token in it && marker in it }
            assertTrue(row >= 0, "$path:$marker")
            val column = lines[row].indexOf(token)
            return buildJsonObject {
                put("path", path)
                put("range", buildJsonObject {
                    put("start", position(column, row)); put("end", position(column + token.length, row))
                })
            }
        }
        fun classified(location: JsonObject, access: String) =
            JsonObject(location + ("accessKind" to JsonPrimitive(access)))
        fun request(kind: String, at: JsonObject, suffix: String, limit: Int = 20, include: Boolean = false) =
            query(JsonObject(authority + buildJsonObject {
                put("requestId", "$kind-$suffix"); put("kind", kind); put("languageId", "kotlin")
                put("path", at.getValue("path")); put("position", at.getValue("range").jsonObject.getValue("start"))
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                if (kind == "references") {
                    put("includeDeclaration", include); put("limit", limit)
                }
            })).also { assertEquals(JsonPrimitive("ready"), it["status"], it.toString()) }

        for ((name, mutability) in listOf("publicValue" to "val", "publicCounter" to "var")) {
            val suffix = name.replaceFirstChar(Char::uppercaseChar)
            val declared = location(declaration, name, "$mutability $name")
            val read = location(caller, name, "return /*")
            val javaRead = location(java, "get$suffix", "== 42")
            val expected = mutableSetOf(classified(read, "read"), classified(javaRead, "read"))
            val selections = mutableListOf(read to "read")
            if (mutability == "var") {
                val write = location(caller, name, " = ")
                selections += write to "write"
                expected += classified(write, "write")
                expected += classified(location(java, "set$suffix", "seed());"), "write")
            }
            val refs = request("references", declared, name)
            assertEquals(expected, refs.getValue("references").jsonArray.toSet())
            assertEquals(JsonPrimitive(false), refs["complete"])
            assertEquals(JsonPrimitive(expected.size), refs["total"])
            assertEquals(buildJsonObject {
                for (path in listOf(caller, java)) put(path, sha(sources.getValue(path).toByteArray()))
            }, refs["referenceContentSha256"])
            val scope = refs.getValue("downstreamMainScope").jsonObject
            assertEquals(setOf("buildModelProviderId", "ownerModuleId", "ownerSourceSetId",
                "consumerModuleId", "javaSourceSetId", "kotlinSourceSetId"), scope.keys)
            assertEquals(JsonPrimitive(if (maven) "lib" else ":lib"), scope["ownerModuleId"])
            assertEquals(JsonPrimitive(if (maven) "app" else ":app"), scope["consumerModuleId"])
            val identity = refs.getValue("kotlinPropertyIdentity").jsonObject
            assertEquals(JsonPrimitive("property"), identity["kind"])
            assertEquals(JsonPrimitive("$pkg.PublicPropertiesKt"), identity["ownerBinaryName"])
            assertEquals(JsonPrimitive(name), identity["propertyName"])
            assertEquals(JsonPrimitive("I"), identity["descriptor"])
            assertTrue(identity.getValue("symbolId").jsonPrimitive.content.isNotBlank())
            assertEquals(JsonPrimitive("top-level"), refs["propertyDeclarationKind"])
            assertEquals(JsonPrimitive(mutability), refs["propertyMutability"])
            for ((selection, access) in selections) {
                val result = request("definition", selection, "$name-$access")
                assertEquals(JsonPrimitive("upstream-kotlin-source"), result["definitionOrigin"])
                assertEquals(JsonPrimitive(access), result["accessKind"])
                assertFalse("jvmIdentity" in result)
                assertEquals(scope, result["downstreamMainScope"])
                assertEquals(identity, result["kotlinPropertyIdentity"])
                assertEquals(JsonPrimitive("top-level"), result["propertyDeclarationKind"])
                assertEquals(JsonPrimitive(mutability), result["propertyMutability"])
                assertEquals(buildJsonArray { add(declared) }, result["locations"])
                assertEquals(buildJsonObject { put(declaration, sha(sources.getValue(declaration).toByteArray())) },
                    result["definitionContentSha256"])
            }
            val limited = request("references", declared, "$name-limit", 1, include = true)
            assertEquals(JsonPrimitive(expected.size + 1), limited["total"])
            assertEquals(JsonPrimitive(true), limited["truncated"])
            assertEquals(identity, limited["kotlinPropertyIdentity"])
            assertEquals(scope, limited["downstreamMainScope"])
            val item = limited.getValue("references").jsonArray.single().jsonObject
            val returnedPath = item.getValue("path").jsonPrimitive.content
            assertEquals(buildJsonObject { put(returnedPath, sha(sources.getValue(returnedPath).toByteArray())) },
                limited["referenceContentSha256"])
        }
    }

    private fun renamePublicJvmProperties(
        downstream: Boolean = false,
        navigation: Boolean = false,
        javaNavigation: Boolean = false,
    ) {
        if (downstream) preparePublicDownstreamModules()
        val pkg = if (maven) "pkg" else "fixture"
        val javaName = if (maven) "Runner" else "Main"
        val module = if (maven || downstream) "app/" else ""
        val kotlinRoot = "${module}src/main/kotlin/$pkg"
        val javaRoot = "${module}src/main/java/$pkg"
        val declaration = if (downstream) "lib/src/main/kotlin/$pkg/PublicProperties.kt" else "$kotlinRoot/PublicProperties.kt"
        val caller = "$kotlinRoot/PropertyCaller.kt"
        val java = "$javaRoot/$javaName.java"
        val originals = mapOf(
            path to "package $pkg\n",
            declaration to """
                package $pkg
                val publicValue: Int = 42
                var publicCounter: Int = 21
                fun getPublicValue(text: String): Int = text.length
                fun getPublicCounter(text: String): Int = text.length
                fun setPublicCounter(text: String) { require(text.isNotEmpty()) }
            """.trimIndent() + "\n",
            caller to """
                package $pkg
                fun fromKotlin(): Int {
                    publicCounter = $javaName.seed()
                    return /* 😀 */ publicValue + publicCounter - KotlinPeer.answer() - 24
                }
            """.trimIndent() + "\n",
            "$kotlinRoot/KotlinPeer.kt" to """
                package $pkg
                object KotlinPeer {
                    val publicValue = 8
                    var publicCounter = 10
                    fun answer() = publicValue + publicCounter
                }
            """.trimIndent() + "\n",
            java to """
                package $pkg;
                public final class $javaName {
                    public static int seed() { return 42; }
                    public static int fromJava() {
                        /* 😀 */ PublicPropertiesKt.setPublicCounter(seed());
                        PublicPropertiesKt.setPublicCounter("peer");
                        Peer.setPublicCounter(10);
                        if (Peer.getPublicValue() + Peer.getPublicCounter() != 18) return 0;
                        if (PublicPropertiesKt.getPublicValue("x") + PublicPropertiesKt.getPublicCounter("xy") != 3) return 0;
                        return PublicPropertiesKt.getPublicCounter() == 42 ? PublicPropertiesKt.getPublicValue() : 0;
                    }
                }
            """.trimIndent() + "\n",
            "$javaRoot/Peer.java" to """
                package $pkg;
                final class Peer {
                    static int getPublicValue() { return 8; }
                    static int getPublicCounter() { return 10; }
                    static void setPublicCounter(int value) { if (value != 10) throw new AssertionError(); }
                }
            """.trimIndent() + "\n",
        )
        originals.forEach { (file, contents) ->
            val location = root.resolve(file)
            Files.createDirectories(location.parent)
            Files.writeString(location, contents)
        }
        before = images()
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            if (javaNavigation) {
                val features = methods.single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
                assertEquals(JsonPrimitive(true), features["javaSavedUpstreamKotlinPropertyDefinition"])
                checkJavaUpstreamPropertyDefinition(start(), pkg, declaration, java, originals, ::call)
                return@withSavedRefactoringDaemon
            }
            if (navigation) {
                val features = methods.single { it["name"] == JsonPrimitive("intelligence.query") }.getValue("features").jsonObject
                assertEquals(JsonPrimitive(true), features["kotlinSavedUpstreamKotlinPropertyDefinition"])
                assertEquals(JsonPrimitive(true), features["mixedJvmDownstreamMainPropertyReferences"])
                checkDownstreamPropertyNavigation(start(), pkg, declaration, caller, java, originals) {
                    call("intelligence.query", it)
                }
                return@withSavedRefactoringDaemon
            }
            val feature = if (downstream) "kotlinSavedDownstreamPublicJvmProperty" else "kotlinSavedPublicJvmProperty"
            for ((method, flag) in listOf(
                "refactor.preview" to "${feature}CursorRename",
                "refactor.apply" to "${feature}RenameVerifiedApply",
            )) {
                val advertised = methods.single { it["name"] == JsonPrimitive(method) }.getValue("features").jsonObject
                assertEquals(JsonPrimitive(true), advertised[flag])
            }
            var authority = start()
            for ((mutability, original, renamed) in listOf(
                Triple("val", "publicValue", "renamedValue"),
                Triple("var", "publicCounter", "renamedCounter"),
            )) {
                val selection = if (maven || downstream) declaration else caller
                val lines = originals.getValue(selection).lines()
                val row = lines.indexOfFirst { original in it && (selection == declaration || "return /*" in it) }
                fun preview(accepted: Boolean) = JsonObject(authority + buildJsonObject {
                    put("operation", "renameSymbol")
                    put("languageId", "kotlin")
                    put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                    put("kotlinRenamePosition", buildJsonObject {
                        put("path", selection); put("position", position(lines[row].indexOf(original) + 1, row))
                    })
                    put("arguments", buildJsonObject {
                        put("newName", renamed)
                        if (accepted) put("acceptExternalConsumerRisk", true)
                    })
                })
                val denied = runCatching { call("refactor.preview", preview(false)) }.exceptionOrNull() as? JsonRpcException
                assertEquals(JsonPrimitive("jvm.renameExternalConsumerApprovalRequired"), denied?.data?.jsonObject?.get("refusalCode"))
                assertEquals(before, images())
                val plan = call("refactor.preview", preview(true))
                assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
                assertEquals(JsonPrimitive("public-jvm"), plan["renameScope"])
                assertEquals(JsonPrimitive("property"), plan["renameTargetKind"])
                assertEquals(JsonPrimitive("top-level"), plan["propertyDeclarationKind"])
                if (downstream) {
                    val scope = plan.getValue("downstreamMainScope").jsonObject
                    assertEquals(setOf(
                        "buildModelProviderId", "ownerModuleId", "ownerSourceSetId", "consumerModuleId",
                        "javaSourceSetId", "kotlinSourceSetId",
                    ), scope.keys)
                    assertEquals(JsonPrimitive(if (maven) "lib" else ":lib"), scope["ownerModuleId"])
                    assertEquals(JsonPrimitive(if (maven) "app" else ":app"), scope["consumerModuleId"])
                    assertEquals(JsonPrimitive(if (maven) "maven-effective-v1" else "gradle-effective-v1"), scope["buildModelProviderId"])
                    assertTrue(scope.values.all { it.jsonPrimitive.content.isNotBlank() })
                } else assertFalse("downstreamMainScope" in plan)
                assertEquals(JsonPrimitive(mutability), plan["propertyMutability"])
                assertEquals(JsonPrimitive(if (mutability == "val") 3 else 5), plan["provenRenameTokenCount"])
                val oldSuffix = original.replaceFirstChar(Char::uppercaseChar)
                val newSuffix = renamed.replaceFirstChar(Char::uppercaseChar)
                fun accessor(role: String, prefix: String, descriptor: String) = buildJsonObject {
                    put("role", role); put("ownerBinaryName", "$pkg.PublicPropertiesKt")
                    put("memberName", "$prefix$oldSuffix"); put("newMemberName", "$prefix$newSuffix")
                    put("descriptor", descriptor)
                }
                assertEquals(buildJsonArray {
                    add(accessor("getter", "get", "()I"))
                    if (mutability == "var") add(accessor("setter", "set", "(I)V"))
                }, plan["jvmAccessorBindings"])
                assertEquals(setOf(declaration, caller, java), plan.getValue("affectedFiles").jsonArray.map { it.jsonPrimitive.content }.toSet())
                assertEquals(before, images())
                assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
                val renewed = start()
                assertEquals(authority["expectedSnapshotHash"], renewed["expectedSnapshotHash"])
                assertNotEquals(authority["semanticLease"], renewed["semanticLease"])
                val applied = call("refactor.apply", JsonObject(renewed + ("planId" to plan.getValue("planId"))))
                assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
                assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty())
                val expectedJava = originals.getValue(java).replace("PublicPropertiesKt.get$oldSuffix()", "PublicPropertiesKt.get$newSuffix()")
                    .replace("PublicPropertiesKt.set$oldSuffix(seed())", "PublicPropertiesKt.set$newSuffix(seed())")
                val expected = originals + mapOf(
                    declaration to originals.getValue(declaration).replace("$mutability $original:", "$mutability $renamed:"),
                    caller to originals.getValue(caller).replace(original, renamed),
                    java to expectedJava,
                )
                for ((file, contents) in expected) assertEquals(contents, Files.readString(root.resolve(file)), file)
                val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
                assertEquals(JsonPrimitive("rolledBack"), rollback["status"], rollback.toString())
                assertTrue(rollback.getValue("diagnostics").jsonArray.isEmpty(), rollback.toString())
                assertEquals(before, images())
                authority = start()
            }
        }
    }

    private fun renamePublicJvmOverload(extension: Boolean) {
        removeFixtureOutputs()
        val kotlinDir = root.resolve(path).parent
        val packageLine = Files.readAllLines(root.resolve(path)).first()
        val namespace = packageLine.substringAfter("package ")
        val module = if (maven) "app/" else ""
        val javaName = if (maven) "Runner" else "Main"
        Files.writeString(root.resolve("${module}src/main/java/$namespace/$javaName.java"), """
            $packageLine;
            public class $javaName {
                public static String fromJava() { return "java"; }
                public static String fromKotlin() { return Greeter.message(); }
            }
        """.trimIndent() + "\n")
        Files.writeString(root.resolve(path), "$packageLine\nobject Greeter { @JvmStatic fun message() = $javaName.fromJava() }\n")

        val declaration = kotlinDir.resolve(if (extension) "PublicAnswers.kt" else "NumberBox.kt")
        val caller = kotlinDir.resolve("KotlinMemberCaller.kt")
        val java = root.resolve("${module}src/main/java/$namespace/JavaMemberCaller.java")
        val originals = if (extension) mapOf(
            declaration to """
                $packageLine
                fun String.renderScore(value: Int): Int = length + value
                fun Int.renderScore(value: Int): Int = this + value
                fun renderScore(flag: Boolean): Int = if (flag) 1 else 0
                fun String.blocked(value: Int): Int = length + value
                fun occupied() = 0
            """.trimIndent() + "\n",
            caller to """
                $packageLine
                fun callExtension(): Int =
                    /* 😀 */ "abc".renderScore(31) + 6.renderScore(1) + renderScore(true)
                fun usesBlocked(): Int = "abc".blocked(42)
                fun reference(): (String, Int) -> Int = String::blocked
            """.trimIndent() + "\n",
            java to """
                $packageLine;
                public class JavaMemberCaller {
                    public static int answer() {
                        return /* 😀 */ PublicAnswersKt.renderScore("abc", 31) +
                            PublicAnswersKt.renderScore(6, 1) + PublicAnswersKt.renderScore(true);
                    }
                    public static int usesBlocked() { return PublicAnswersKt.blocked("abc", 42); }
                }
            """.trimIndent() + "\n",
        ) else mapOf(
            declaration to """
                $packageLine
                class NumberBox {
                    public final fun calculate(value: Int): Int = value + 1
                    public final fun calculate(value: String): Int = value.length
                    public final fun occupied(value: Int): Int = value - 1
                    public final fun blocked(value: Int): Int = value
                }
                class PeerBox { fun calculate(value: Int): Int = value * 3 }
            """.trimIndent() + "\n",
            caller to """
                $packageLine
                fun callMember(box: NumberBox): Int =
                    /* 😀 */ box.calculate(41) + box.calculate("x") - 1 + PeerBox().calculate(7) - 21
                fun usesBlocked(box: NumberBox): Int = box.blocked(42)
                fun reference(box: NumberBox): (Int) -> Int = box::blocked
            """.trimIndent() + "\n",
            java to """
                $packageLine;
                public class JavaMemberCaller {
                    public static int answer(NumberBox box) {
                        return /* 😀 */ box.calculate(41) + box.calculate("x") - 1 + new PeerBox().calculate(7) - 21;
                    }
                    public static int usesBlocked(NumberBox box) { return box.blocked(42); }
                }
            """.trimIndent() + "\n",
        )
        originals.forEach { (file, text) -> Files.writeString(file, text) }
        before = images()
        withSavedRefactoringDaemon { daemon, start ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val advertised = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            val feature = if (extension) "Extension" else "Member"
            for ((method, flag) in listOf(
                "refactor.preview" to "kotlinSavedPublicJvm${feature}FunctionCursorRename",
                "refactor.apply" to "kotlinSavedPublicJvm${feature}FunctionRenameVerifiedApply",
            )) {
                val features = advertised.single { it["name"] == JsonPrimitive(method) }.getValue("features").jsonObject
                assertEquals(JsonPrimitive(true), features[flag])
            }
            val authority = start()
            fun request(source: Path, marker: String, token: String, replacement: String, accepted: Boolean): JsonObject {
                val lines = originals.getValue(source).lines()
                val row = lines.indexOfFirst { marker in it }
                return JsonObject(authority + buildJsonObject {
                    put("operation", "renameSymbol"); put("languageId", "kotlin")
                    put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                    put("kotlinRenamePosition", buildJsonObject {
                        put("path", root.relativize(source).toString()); put("position", position(lines[row].indexOf(token) + 1, row))
                    })
                    put("arguments", buildJsonObject {
                        put("newName", replacement)
                        if (accepted) put("acceptExternalConsumerRisk", true)
                    })
                })
            }
            val source = if (maven) declaration else caller
            val marker = if (extension) {
                if (maven) "fun String.renderScore" else "\"abc\".renderScore(31)"
            } else if (maven) "fun calculate(value: Int)" else "box.calculate(41)"
            val token = if (extension) "renderScore" else "calculate"
            val blocked = if (extension) "fun String.blocked" else "fun blocked"
            val journal = root.resolve(".refactorkit/transactions")
            for ((params, code) in listOf(
                request(source, marker, token, "renamed", false) to "jvm.renameExternalConsumerApprovalRequired",
                request(source, marker, token, "occupied", true) to "jvm.renameConflict",
                request(declaration, blocked, "blocked", "unblocked", true) to "jvm.renameReferenceCompletenessUnavailable",
            )) {
                val error = runCatching { call("refactor.preview", params) }.exceptionOrNull() as? JsonRpcException
                assertEquals(JsonPrimitive(code), error?.data?.jsonObject?.get("refusalCode"), error.toString())
                assertFalse(Files.exists(journal))
                assertEquals(before, images())
            }
            val preview = call("refactor.preview", request(source, marker, token, "renamed", true))
            assertEquals(JsonPrimitive("PREVIEW"), preview["status"])
            assertEquals(JsonPrimitive("public-jvm"), preview["renameScope"])
            assertEquals(JsonPrimitive("function"), preview["renameTargetKind"])
            assertEquals(JsonPrimitive(if (extension) "top-level-extension" else "member"), preview["functionDeclarationKind"])
            if (extension) {
                assertEquals(buildJsonObject {
                    for ((key, name) in listOf("before" to token, "after" to "renamed")) put(key, buildJsonObject {
                        put("kind", "callable"); put("ownerBinaryName", "$namespace.PublicAnswersKt")
                        put("memberName", name); put("descriptor", "(Ljava/lang/String;I)I")
                    })
                }, preview["jvmCallableBindings"])
            }
            assertEquals(JsonPrimitive(3), preview["provenRenameTokenCount"])
            val paths = originals.keys.map { root.relativize(it).toString() }.toSet()
            assertEquals(paths, preview.getValue("affectedFiles").jsonArray.map { it.jsonPrimitive.content }.toSet())
            assertEquals(before, images())
            assertFalse(Files.exists(journal))
            assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
            val rebound = start()
            assertNotEquals(authority["semanticLease"], rebound["semanticLease"])
            assertEquals(authority["javaContext"], rebound["javaContext"])
            val applied = call("refactor.apply", JsonObject(rebound + ("planId" to preview.getValue("planId"))))
            assertEquals(JsonPrimitive("applied"), applied["status"])
            assertEquals(preview["planId"], applied["planId"])
            assertEquals(buildJsonArray {}, applied["diagnostics"])
            for ((file, original) in originals) {
                val expected = if (extension) original.replace("fun String.renderScore(", "fun String.renamed(")
                    .replace("\"abc\".renderScore(31)", "\"abc\".renamed(31)")
                    .replace("PublicAnswersKt.renderScore(\"abc\", 31)", "PublicAnswersKt.renamed(\"abc\", 31)")
                else original.replace("fun calculate(value: Int): Int = value + 1", "fun renamed(value: Int): Int = value + 1")
                    .replace("box.calculate(41)", "box.renamed(41)")
                assertEquals(expected, Files.readString(file), file.toString())
            }
            val transaction = applied.getValue("transactionId")
            assertTrue("kotlinCleanRollbackSnapshot" in Files.readString(journal.resolve(transaction.jsonPrimitive.content + ".json")))
            val rollback = call("patch.rollback", buildJsonObject { put("transactionId", transaction) })
            assertEquals(JsonPrimitive("rolledBack"), rollback["status"])
            assertEquals(buildJsonArray {}, rollback["diagnostics"])
        }
    }

    private fun publicJvmRename(
        type: Boolean,
        intConstructor: Boolean = false,
        explicitImports: Boolean = false,
        aliasedImport: Boolean = false,
        downstream: Boolean = false,
        referencesOnly: Boolean = false,
        definitionOnly: Boolean = false,
        includeTypeTokens: Boolean = false,
        draftDependencyDiagnostics: Boolean = false,
        draftDependencyCompletion: Boolean = false,
        draftDependencyCallAssist: Boolean = false,
        draftDependencyImport: Boolean = false,
        draftDependencyDefinition: Boolean = false,
        savedDraftDependency: Boolean = false,
    ) {
        val pkg = if (maven) "pkg" else "fixture"
        val javaName = if (maven) "Runner" else "Main"
        val app = if (maven || downstream) "app/" else ""
        val javaRunner = "${app}src/main/java/$pkg/$javaName.java"
        val callerPackage = if (explicitImports) "$pkg.consumer" else pkg
        val kotlinRoot = "${app}src/main/kotlin/$pkg"
        val ownerRoot = if (downstream) "lib/src/main/kotlin/$pkg" else kotlinRoot
        val declaration = "$ownerRoot/" + if (type) "Models.kt" else "PublicAnswers.kt"
        if (downstream) preparePublicDownstreamModules()
        val peer = if (draftDependencyDiagnostics || draftDependencyDefinition) prepareDraftPeerModule() else null
        val java = javaRunner.substringBeforeLast('/') + (if (explicitImports) "/consumer" else "") + "/JavaPublicCaller.java"
        val caller = kotlinRoot + (if (explicitImports) "/consumer" else "") + "/KotlinPublicCaller.kt"
        val oldName = if (type) "PublicAnswer" else "publicSeed"
        val newName = if (type) "UpdatedAnswer" else "publicValue"
        val alias = "AnswerAlias"
        val kotlinType = if (aliasedImport) alias else oldName
        val kotlinImport = "import $pkg.$oldName" + if (aliasedImport) " as $alias" else ""
        val inputs = if (explicitImports) mapOf(
            declaration to ("package $pkg\nclass PublicAnswer(private val number: Int) { fun value(): Int = number + 1 }\n" +
                if (savedDraftDependency) "\n$savedUpstreamFunction\n" else ""),
            caller to """
                package $callerPackage
                $kotlinImport
                object KotlinPublicCaller {
                    private fun echo(value: $kotlinType): $kotlinType = value
                    @JvmStatic fun answer() = /* 😀 */ echo($kotlinType(41)).value()
                }
            """.trimIndent() + "\n",
            java to """
                package $callerPackage;
                import $pkg.PublicAnswer;
                public class JavaPublicCaller {
                    private static PublicAnswer echo(PublicAnswer value) { return value; }
                    public static int answer() { return echo(new PublicAnswer(41)).value(); }
                }
            """.trimIndent() + "\n",
        ) else if (type) {
            val constructor = if (intConstructor) "(private val number: Int)" else ""
            val argument = if (intConstructor) "41" else ""
            val value = if (intConstructor) "number + 1" else "42"
            mapOf(
                declaration to "package $pkg\nclass PublicAnswer$constructor { fun value(): Int = $value }\n",
                caller to "package $pkg\nobject KotlinPublicCaller { @JvmStatic fun answer() = /* 😀 */ PublicAnswer($argument).value() }\n",
                java to "package $pkg; public class JavaPublicCaller { public static int answer() { return new PublicAnswer($argument).value(); } }\n",
            )
        } else mapOf(
            declaration to "package $pkg\npublic fun publicSeed(value: Int): Int = value + 1\n",
            caller to "package $pkg\nobject KotlinPublicCaller { @JvmStatic fun answer() = /* 😀 */ publicSeed(41) }\n",
            java to "package $pkg; public class JavaPublicCaller { public static int answer() { return PublicAnswersKt.publicSeed(41); } }\n",
        )
        inputs.forEach { (name, content) ->
            val file = root.resolve(name)
            Files.createDirectories(file.parent)
            Files.writeString(file, content)
        }
        if (!downstream) Files.writeString(root.resolve(path),
            "package $pkg\nobject Greeter { @JvmStatic fun message(): String = $javaName.fromJava() }\n")
        val requireGreeter = if (downstream) "" else "if (Greeter.message().isEmpty()) throw new IllegalStateException();"
        Files.writeString(root.resolve(javaRunner), """
            package $pkg;
            public class $javaName {
                public static String fromJava() { return "java"; }
                public static void main(String[] args) {
                    $requireGreeter
                    System.out.println($callerPackage.JavaPublicCaller.answer() + ":" + $callerPackage.KotlinPublicCaller.answer());
                }
            }
        """.trimIndent() + "\n")
        before = images()
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        DaemonSession().use { daemon ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
            fun checkCapability(method: String, feature: String) {
                val descriptor = methods.single { it["name"] == JsonPrimitive(method) }
                assertEquals(JsonPrimitive(true), descriptor["features"]?.jsonObject?.get(feature))
            }
            val featureNoun = if (type) "Type" else "Function"
            checkCapability("refactor.preview", "kotlinSavedPublicJvm${featureNoun}CursorRename")
            checkCapability("refactor.apply", "kotlinSavedPublicJvm${featureNoun}RenameVerifiedApply")
            val opened = call("project.open", buildJsonObject {
                put("root", root.toString())
                if (maven) put("mavenRepository", setting("MAVEN_REPOSITORY"))
            })
            if (!maven) {
                val sync = call("project.sync", buildJsonObject {
                    put("buildSystem", "gradle")
                    put("allowBuildExecution", true)
                    put("expectedSnapshotHash", opened.getValue("snapshotHash"))
                    put("gradleExecutable", setting("GRADLE"))
                    put("gradleUserHome", Files.createDirectory(temp.resolve("gradle-public-rename-home")).toString())
                    put("sdkHome", compiler.getValue("jdkHome"))
                })
                assertEquals(JsonPrimitive("synchronized"), sync["status"], sync.toString())
            }
            fun start(): JsonObject {
                val started = call("kotlin.semantic.start", compiler)
                val context = call("project.context.aggregate", buildJsonObject {
                    put("sdkHome", compiler.getValue("jdkHome"))
                    put("expectedSnapshotHash", started.getValue("snapshotHash"))
                })
                assertEquals(JsonPrimitive("available"), context["status"], context.toString())
                return buildJsonObject {
                    put("expectedSnapshotHash", started.getValue("snapshotHash"))
                    put("semanticLease", started.getValue("semanticLease"))
                    put("expectedIndexGeneration", call("index.status").getValue("generation"))
                    put("javaContext", buildJsonObject {
                        put("sdkHome", compiler.getValue("jdkHome"))
                        put("expectedContextHash", context.getValue("contextHash"))
                        put("contextSchemaVersion", context.getValue("schemaVersion"))
                    })
                }
            }
            fun preview(authority: JsonObject, risk: JsonPrimitive? = null, declarationCursor: Boolean = maven || downstream) = JsonObject(authority + buildJsonObject {
                val selection = if (declarationCursor) declaration else caller
                val lines = inputs.getValue(selection).lines()
                val row = if (explicitImports && !declarationCursor) lines.indexOfFirst { "answer()" in it } else 1
                put("operation", "renameSymbol")
                put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("kotlinRenamePosition", buildJsonObject {
                    put("path", selection)
                    val token = if (aliasedImport && !declarationCursor) alias else oldName
                    put("position", position(lines[row].indexOf(token) + 2, row))
                })
                put("arguments", buildJsonObject {
                    put("newName", newName)
                    risk?.let { put("acceptExternalConsumerRisk", it) }
                })
            })
            fun assertRefusal(method: String, params: JsonObject): JsonRpcException =
                runCatching { call(method, params) }.exceptionOrNull() as? JsonRpcException
                    ?: error("Expected refusal from $method")

            val journal = root.resolve(".refactorkit/transactions")
            val authority = start()
            if (draftDependencyDefinition) {
                checkCapability("intelligence.query", if (savedDraftDependency) "kotlinDraftSavedUpstreamKotlinDefinition"
                    else "kotlinDraftMainDependencyDefinition")
                verifyDraftDependencyDefinition(::call, authority, pkg, declaration, caller, checkNotNull(peer), inputs, savedDraftDependency)
                return@use
            }
            if (draftDependencyImport) {
                checkCapability("intelligence.query", "kotlinDraftMainDependencyAddMissingImport")
                verifyDraftDependencyImport(::call, authority, pkg, declaration, caller, inputs)
                return@use
            }
            if (draftDependencyCallAssist) {
                checkCapability("intelligence.query", "kotlinDraftMainDependencyHover")
                checkCapability("intelligence.query", "kotlinDraftMainDependencySignatureHelp")
                verifyDraftDependencyCallAssist(::call, authority, pkg, declaration, caller, inputs)
                return@use
            }
            if (draftDependencyCompletion) {
                checkCapability("intelligence.query", "kotlinDraftMainDependencyCompletion")
                verifyDraftDependencyCompletion(::call, authority, pkg, declaration, caller, inputs)
                return@use
            }
            if (draftDependencyDiagnostics) {
                checkCapability("intelligence.query", "kotlinDraftMainDependencyDiagnostics")
                verifyDraftDependencyDiagnostics(::call, authority, pkg, declaration, caller, checkNotNull(peer), inputs)
                return@use
            }
            if (referencesOnly) {
                checkCapability("intelligence.query", "mixedJvmDownstreamMainTypeReferences")
                verifyDownstreamReferences(::call, ::start, authority, declaration, caller, java, inputs)
                return@use
            }
            if (definitionOnly) {
                checkCapability("intelligence.query", "kotlinSavedUpstreamKotlinDefinition")
                val name = "PublicAnswer"
                val lines = inputs.getValue(caller).lines()
                val constructorRow = lines.indexOfFirst { "answer()" in it }
                val constructor = position(lines[constructorRow].indexOf(name) + 2, constructorRow)
                val queries = buildList {
                    if (includeTypeTokens) {
                        checkCapability("intelligence.query", "kotlinSavedUpstreamKotlinTypeDefinition")
                        val importRow = lines.indexOfFirst { it.startsWith("import ") }
                        val signatureRow = lines.indexOfFirst { "fun echo(" in it }
                        add("import" to position(lines[importRow].indexOf(name) + 2, importRow))
                        add("parameter" to position(lines[signatureRow].indexOf(name) + 2, signatureRow))
                        add("return" to position(lines[signatureRow].lastIndexOf(name) + 2, signatureRow))
                    }
                    add("constructor" to constructor)
                }
                for ((token, caret) in queries) {
                    val result = call("intelligence.query", JsonObject(authority + buildJsonObject {
                        put("requestId", "upstream-kotlin-$token")
                        put("kind", "definition")
                        put("languageId", "kotlin")
                        put("path", caller)
                        put("position", caret)
                        put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                    }))
                    assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
                    assertEquals(JsonPrimitive("upstream-kotlin-source"), result["definitionOrigin"])
                    val callSite = token == "constructor"
                    assertEquals(buildJsonObject {
                        put("kind", if (callSite) "callable" else "type")
                        put("ownerBinaryName", "$pkg.$name")
                        put("memberName", if (callSite) "<init>" else "")
                        put("descriptor", if (callSite) "(I)V" else "L$pkg/$name;")
                    }, result["jvmIdentity"])
                    assertEquals(buildJsonObject {
                        put("path", declaration)
                        put("range", buildJsonObject {
                            put("start", position(6, 1))
                            put("end", position(6 + name.length, 1))
                        })
                    }, result.getValue("locations").jsonArray.single())
                    assertEquals(buildJsonObject { put(declaration, before.getValue(Path.of(declaration))) },
                        result["definitionContentSha256"])
                }
                return@use
            }
            for (consent in listOf(null, JsonPrimitive(false))) {
                val refused = assertRefusal("refactor.preview", preview(authority, consent))
                assertEquals(JsonPrimitive("jvm.renameExternalConsumerApprovalRequired"), refused.data?.jsonObject?.get("refusalCode"))
            }
            assertRefusal("refactor.preview", preview(authority, JsonPrimitive("true")))
            val plan = call("refactor.preview", preview(authority, JsonPrimitive(true)))
            assertEquals(JsonPrimitive("PREVIEW"), plan["status"], plan.toString())
            assertEquals(JsonPrimitive("public-jvm"), plan["renameScope"])
            assertEquals(JsonPrimitive(if (type) "type" else "function"), plan["renameTargetKind"])
            assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
            val expectedTokens = when {
                aliasedImport -> 6
                explicitImports -> 9
                else -> 3
            }
            assertEquals(JsonPrimitive(expectedTokens), plan["provenRenameTokenCount"])
            assertEquals(inputs.keys.map(::JsonPrimitive).toSet(), plan.getValue("affectedFiles").jsonArray.toSet())
            val changes = plan.getValue("structuredDiff").jsonArray.map { it.jsonObject }
            assertEquals(inputs.keys.map(::JsonPrimitive).toSet(), changes.map { it["path"] }.toSet())
            assertTrue(changes.all { it["type"] == JsonPrimitive("modifyFile") })
            assertTrue(plan.getValue("warnings").jsonArray.isNotEmpty())
            assertEquals(before, images())
            assertFalse(Files.exists(journal))

            val planId = "planId" to plan.getValue("planId")
            assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
            val resumed = start()
            assertTrue(authority["semanticLease"] != resumed["semanticLease"])
            assertRefusal("refactor.apply", JsonObject(authority + planId))
            assertFalse(Files.exists(journal))
            val applied = call("refactor.apply", JsonObject(resumed + planId))
            assertEquals(JsonPrimitive("applied"), applied["status"], applied.toString())
            assertTrue(applied.getValue("diagnostics").jsonArray.isEmpty(), applied.toString())
            val appliedChanges = applied.getValue("changedFiles").jsonArray.map { it.jsonObject }
            assertEquals(inputs.keys.map(::JsonPrimitive).toSet(), appliedChanges.map { it["path"] }.toSet())
            assertTrue(appliedChanges.all { it["change"] == JsonPrimitive("modify") })
            inputs.forEach { (name, original) ->
                assertEquals(original.replace(oldName, newName), Files.readString(root.resolve(name)))
            }
            val undo = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
            assertEquals(JsonPrimitive("rolledBack"), undo["status"], undo.toString())
            assertTrue(undo.getValue("diagnostics").jsonArray.isEmpty(), undo.toString())
            assertEquals(before, images())

            if (explicitImports && !downstream) {
                val kotlin = root.resolve(caller)
                val original = inputs.getValue(caller)
                val wildcard = original.replace(kotlinImport, "import $pkg.*").replace(kotlinType, oldName)
                val journalBefore = Files.list(journal).use { it.sorted().toList() }
                call("kotlin.semantic.stop")
                Files.writeString(kotlin, wildcard)
                call("workspace.refresh")
                val rejected = assertRefusal("refactor.preview", preview(start(), JsonPrimitive(true), declarationCursor = true))
                assertEquals(JsonPrimitive("jvm.renameImportShapeUnsupported"),
                    rejected.data?.jsonObject?.get("refusalCode"), rejected.toString())
                assertEquals(wildcard, Files.readString(kotlin))
                assertEquals(journalBefore, Files.list(journal).use { it.sorted().toList() })
                call("kotlin.semantic.stop")
                Files.writeString(kotlin, original)
                call("workspace.refresh")
                assertEquals(before, images())
            }
            val refreshed = start()
            val next = call("refactor.preview", preview(refreshed, JsonPrimitive(true)))
            val mutated = inputs.getValue(java) + "\n"
            Files.writeString(root.resolve(java), mutated)
            val journalBefore = Files.list(journal).use { it.sorted().toList() }
            assertRefusal("refactor.apply", JsonObject(refreshed + ("planId" to next.getValue("planId"))))
            assertEquals(mutated, Files.readString(root.resolve(java)))
            assertEquals(journalBefore, Files.list(journal).use { it.sorted().toList() })
            Files.writeString(root.resolve(java), inputs.getValue(java))
        }
    }

    private fun verifyDownstreamReferences(
        call: (String, JsonObject) -> JsonObject,
        start: () -> JsonObject,
        authority: JsonObject,
        declaration: String,
        kotlinCaller: String,
        javaCaller: String,
        inputs: Map<String, String>,
    ) {
        val name = "PublicAnswer"
        val column = inputs.getValue(declaration).lines()[1].indexOf(name)
        fun find(binding: JsonObject, id: String) = call("intelligence.query", JsonObject(binding + buildJsonObject {
            put("requestId", id)
            put("kind", "references")
            put("languageId", "kotlin")
            put("path", declaration)
            put("position", position(column, 1))
            put("includeDeclaration", false)
            put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
        }))
        val result = find(authority, "downstream-main")
        assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
        assertEquals(JsonPrimitive("partial"), result["completeness"])
        assertEquals(JsonPrimitive(false), result["complete"])
        val scope = result.getValue("downstreamMainScope").jsonObject
        assertEquals(JsonPrimitive(if (maven) "maven-effective-v1" else "gradle-effective-v1"), scope["buildModelProviderId"])
        assertEquals(JsonPrimitive(if (maven) "lib" else ":lib"), scope["ownerModuleId"])
        assertEquals(JsonPrimitive(if (maven) "app" else ":app"), scope["consumerModuleId"])
        assertEquals(JsonPrimitive("main"), scope["javaSourceSetId"])
        assertEquals(scope["ownerSourceSetId"], scope["kotlinSourceSetId"])
        val expected = listOf(kotlinCaller, javaCaller).flatMap { file ->
            inputs.getValue(file).lines().flatMapIndexed { line, content ->
                Regex("""\b$name\b""").findAll(content).map { token ->
                    buildJsonObject {
                        put("path", file)
                        put("range", buildJsonObject {
                            put("start", position(token.range.first, line))
                            put("end", position(token.range.last + 1, line))
                        })
                    }
                }.toList()
            }
        }
        assertEquals(8, expected.size)
        assertEquals(expected.toSet(), result.getValue("references").jsonArray.toSet())
        assertEquals(JsonPrimitive(8), result["total"])
        assertEquals(JsonPrimitive(false), result["truncated"])
        assertEquals(JsonObject(listOf(kotlinCaller, javaCaller).associateWith { JsonPrimitive(before.getValue(Path.of(it))) }),
            result["referenceContentSha256"])
        assertEquals(before, images())

        val caller = root.resolve(kotlinCaller)
        val original = inputs.getValue(kotlinCaller)
        val broken = original + "\nval downstreamBroken: Int = \"wrong\"\n"
        call("kotlin.semantic.stop", buildJsonObject {})
        Files.writeString(caller, broken)
        call("workspace.refresh", buildJsonObject {})
        val partial = find(start(), "downstream-main-unavailable")
        assertEquals(JsonPrimitive("ready"), partial["status"], partial.toString())
        assertEquals(JsonPrimitive(false), partial["complete"])
        assertFalse("downstreamMainScope" in partial)
        assertTrue(partial.getValue("references").jsonArray.isEmpty())
        assertEquals(broken, Files.readString(caller))
        Files.writeString(caller, original)
    }

    private fun verifyDraftDependencyDefinition(
        call: (String, JsonObject) -> JsonObject,
        authority: JsonObject,
        pkg: String,
        library: String,
        caller: String,
        peer: String,
        inputs: Map<String, String>,
        savedTarget: Boolean,
    ) {
        val name = if (savedTarget) "renderSaved" else "render"
        val declaration = if (savedTarget) savedUpstreamFunction
            else "class DraftAnswer { /* 😀 */ fun render(count: Int, text: String): String = text.repeat(count) }"
        val libraryDraft = if (savedTarget) inputs.getValue(library) else inputs.getValue(library) + "\n$declaration\n"
        val moved = libraryDraft.replace("\n$declaration", "\n\n\n$declaration")
        val receiver = if (savedTarget) pkg else "receiver"
        val expression = "val draftResult = /* 😀 */ $receiver.$name(1, \"x\")"
        val prefix = if (savedTarget) "" else "val receiver = $pkg.DraftAnswer()\n"
        val appDraft = inputs.getValue(caller) + "\n$prefix$expression\n"
        val appSha = sha(appDraft.toByteArray(Charsets.UTF_8))
        fun request(libVersion: Int?, libText: String, withPeer: Boolean = false): JsonObject =
            JsonObject(authority + buildJsonObject {
                put("requestId", "dependency-definition-$libVersion")
                put("kind", "definition")
                put("languageId", "kotlin")
                put("path", caller)
                put("position", position(expression.indexOf(name) + 2, appDraft.lines().indexOf(expression)))
                put("expectedDocumentVersion", 10)
                put("expectedDocumentSha256", appSha)
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray {
                        if (libVersion != null) add(buildJsonObject { put("path", library); put("version", libVersion); put("content", libText) })
                        add(buildJsonObject { put("path", caller); put("version", 10); put("content", appDraft) })
                        if (withPeer) add(buildJsonObject {
                            put("path", peer); put("version", 1); put("content", Files.readString(root.resolve(peer)))
                        })
                    })
                })
            })
        fun attest(text: String, version: Int?): JsonElement {
            val result = call("intelligence.query", request(version, text))
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(JsonPrimitive(if (version == null) "upstream-kotlin-saved" else "upstream-kotlin-draft"),
                result["definitionOrigin"])
            val digest = sha(text.toByteArray(Charsets.UTF_8))
            assertEquals(if (version == null) buildJsonObject { put(library, digest) } else null,
                result["definitionContentSha256"])
            val scope = result.getValue("draftMainDependencyScope").jsonObject
            assertEquals(JsonPrimitive(if (maven) "lib" else ":lib"), scope["ownerModuleId"])
            assertEquals(JsonPrimitive(if (maven) "app" else ":app"), scope["consumerModuleId"])
            val target = result.getValue("locations").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(library), target["path"])
            val row = text.lines().indexOf(declaration)
            val column = declaration.indexOf(name)
            assertEquals(buildJsonObject {
                put("start", position(column, row)); put("end", position(column + name.length, row))
            }, target["range"])
            assertEquals(buildJsonObject {
                val owner = if (savedTarget) "ModelsKt" else "DraftAnswer"
                put("kind", "callable"); put("ownerBinaryName", "$pkg.$owner"); put("memberName", name)
                put("descriptor", "(ILjava/lang/String;)Ljava/lang/String;")
            }, result["jvmIdentity"])
            val source = result.getValue("sourceAuthority").jsonObject
            val docs = source.getValue("documents").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("path").jsonPrimitive.content }
            assertEquals(if (version == null) setOf(caller) else setOf(library, caller), docs.keys)
            assertEquals(JsonPrimitive(10), docs.getValue(caller)["version"])
            assertEquals(JsonPrimitive(appSha), docs.getValue(caller)["contentSha256"])
            if (version != null) {
                assertEquals(JsonPrimitive(version), docs.getValue(library)["version"])
                assertEquals(JsonPrimitive(digest), docs.getValue(library)["contentSha256"])
            }
            return source.getValue("overlayHash")
        }
        fun refuse(args: JsonObject, code: String) {
            val result = call("intelligence.query", args)
            assertEquals(JsonPrimitive("refused"), result["status"], result.toString())
            assertEquals(JsonPrimitive(code), result["error"]?.jsonObject?.get("code"), result.toString())
            assertFalse("locations" in result)
        }
        val firstVersion = if (savedTarget) null else 11
        val first = attest(libraryDraft, firstVersion)
        refuse(JsonObject(request(12, moved) + ("expectedOverlayHash" to first)), "kotlin.draftAuthorityStale")
        assertNotEquals(first, attest(moved, 12))
        refuse(JsonObject(request(12, moved) + ("expectedDocumentVersion" to JsonPrimitive(9))), "kotlin.draftAuthorityStale")
        refuse(request(13, moved.replace("fun $name", "fun other")), "kotlin.draftDefinitionUnavailable")
        refuse(request(14, moved, withPeer = true), "kotlin.draftSourceSetScopeUnavailable")
        if (savedTarget) {
            refuse(request(null, libraryDraft, withPeer = true), "kotlin.draftSourceSetScopeUnavailable")
            assertEquals(first, attest(libraryDraft, null))
        }
    }

    private fun verifyDraftDependencyImport(
        call: (String, JsonObject) -> JsonObject,
        authority: JsonObject,
        pkg: String,
        library: String,
        caller: String,
        inputs: Map<String, String>,
    ) {
        val name = "DraftOnlyPayload"
        val libraryDraft = inputs.getValue(library) + "\nclass $name\n"
        val removed = libraryDraft.replace("class $name", "class OtherPayload")
        fun request(symbol: String, appVersion: Int, libVersion: Int, libText: String): JsonObject {
            val line = "val draftPayload: $symbol? = null"
            val appDraft = inputs.getValue(caller) + "\n$line\n"
            return JsonObject(authority + buildJsonObject {
                put("requestId", "dependency-import-$appVersion-$libVersion")
                put("kind", "quickFix")
                put("languageId", "kotlin")
                put("path", caller)
                put("position", position(line.indexOf(symbol) + 2, appDraft.lines().indexOf(line)))
                put("expectedDocumentVersion", appVersion)
                put("expectedDocumentSha256", sha(appDraft.toByteArray(Charsets.UTF_8)))
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray {
                        add(buildJsonObject { put("path", library); put("version", libVersion); put("content", libText) })
                        add(buildJsonObject { put("path", caller); put("version", appVersion); put("content", appDraft) })
                    })
                })
            })
        }
        fun attest(args: JsonObject): JsonElement {
            val result = call("intelligence.query", args)
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            val scope = result.getValue("draftMainDependencyScope").jsonObject
            assertEquals(JsonPrimitive(if (maven) "lib" else ":lib"), scope["ownerModuleId"])
            assertEquals(JsonPrimitive(if (maven) "app" else ":app"), scope["consumerModuleId"])
            val source = result.getValue("sourceAuthority").jsonObject
            val sent = args.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray
            val observed = source.getValue("documents").jsonArray.map { it.jsonObject }.associateBy { it.getValue("path") }
            assertEquals(2, observed.size)
            sent.map { it.jsonObject }.forEach { document ->
                val actual = observed.getValue(document.getValue("path"))
                assertEquals(document["version"], actual["version"])
                assertEquals(JsonPrimitive(sha(document.getValue("content").jsonPrimitive.content.toByteArray(Charsets.UTF_8))),
                    actual["contentSha256"])
            }
            val action = result.getValue("actions").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("kotlin.addMissingImport"), action["id"])
            assertEquals(JsonPrimitive("editor-buffer"), action["writeAuthority"])
            assertEquals(JsonPrimitive(caller), action["path"])
            assertEquals(JsonPrimitive("$pkg.$name"), action["qualifiedName"])
            assertEquals(buildJsonObject {
                put("range", buildJsonObject { put("start", position(0, 1)); put("end", position(0, 1)) })
                put("newText", "\nimport $pkg.$name\n")
            }, action["edit"])
            return source.getValue("overlayHash")
        }
        fun refuse(args: JsonObject, code: String) {
            val result = call("intelligence.query", args)
            assertEquals(JsonPrimitive("refused"), result["status"], result.toString())
            assertEquals(JsonPrimitive(code), result["error"]?.jsonObject?.get("code"), result.toString())
            assertFalse("actions" in result)
        }
        val first = request(name, 10, 11, libraryDraft)
        val firstHash = attest(first)
        val missing = request(name, 10, 12, removed)
        refuse(JsonObject(missing + ("expectedOverlayHash" to firstHash)), "kotlin.draftAuthorityStale")
        refuse(missing, "kotlin.missingImportUnavailable")
        val restored = request(name, 10, 13, libraryDraft)
        refuse(JsonObject(restored + ("expectedDocumentVersion" to JsonPrimitive(9))), "kotlin.draftAuthorityStale")
        refuse(JsonObject(restored + ("expectedDocumentSha256" to JsonPrimitive("0".repeat(64)))), "kotlin.draftAuthorityStale")
        assertNotEquals(firstHash, attest(restored))
        val competing = libraryDraft.replace("class $name", "class LocalDate")
        refuse(request("LocalDate", 14, 15, competing), "kotlin.missingImportAmbiguous")
    }

    private fun verifyDraftDependencyCallAssist(
        call: (String, JsonObject) -> JsonObject,
        authority: JsonObject,
        pkg: String,
        library: String,
        caller: String,
        inputs: Map<String, String>,
    ) {
        val lib = inputs.getValue(library) +
            "\nclass DraftAnswer { fun render(count: Int, text: String): String = text.repeat(count) }\n"
        val renamed = lib.replace("text", "label")
        val app = inputs.getValue(caller) + "\nval receiver = $pkg.DraftAnswer()\n"
        val prefix = "val draftResult = /* 😀 */ receiver.render"
        val row = app.lines().lastIndex
        fun request(kind: String, entry: String, caret: Int, appVersion: Int, libVersion: Int, libText: String): JsonObject {
            val content = "$app$entry\n"
            return JsonObject(authority + buildJsonObject {
                put("requestId", "dependency-$kind-$appVersion-$libVersion")
                put("kind", kind)
                put("languageId", "kotlin")
                put("path", caller)
                put("position", position(caret, row))
                put("expectedDocumentVersion", appVersion)
                put("expectedDocumentSha256", sha(content.toByteArray(Charsets.UTF_8)))
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray {
                        add(buildJsonObject { put("path", library); put("version", libVersion); put("content", libText) })
                        add(buildJsonObject { put("path", caller); put("version", appVersion); put("content", content) })
                    })
                })
            })
        }
        fun attest(params: JsonObject, result: JsonObject): JsonElement {
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            val scope = result.getValue("draftMainDependencyScope").jsonObject
            assertEquals(JsonPrimitive(if (maven) "lib" else ":lib"), scope["ownerModuleId"])
            assertEquals(JsonPrimitive(if (maven) "app" else ":app"), scope["consumerModuleId"])
            val source = result.getValue("sourceAuthority").jsonObject
            val sent = params.getValue("sourceAuthority").jsonObject.getValue("documents").jsonArray
            val observed = source.getValue("documents").jsonArray.map { it.jsonObject }.associateBy { it.getValue("path") }
            assertEquals(2, observed.size)
            sent.map { it.jsonObject }.forEach { document ->
                val actual = observed.getValue(document.getValue("path"))
                assertEquals(document["version"], actual["version"])
                assertEquals(JsonPrimitive(sha(document.getValue("content").jsonPrimitive.content.toByteArray(Charsets.UTF_8))),
                    actual["contentSha256"])
            }
            return source.getValue("overlayHash")
        }
        fun hover(args: JsonObject, name: String): JsonElement {
            val result = call("intelligence.query", args)
            val hash = attest(args, result)
            val label = result.getValue("contents").jsonArray.single().jsonObject["value"]
            assertEquals(JsonPrimitive("fun render(count: Int, $name: String): String"), label)
            assertEquals(buildJsonObject {
                put("start", position(prefix.length - "render".length, row))
                put("end", position(prefix.length, row))
            }, result["range"])
            return hash
        }
        val complete = "$prefix(1, \"x\")"
        val hoverCaret = prefix.length - 2
        val firstHash = hover(request("hover", complete, hoverCaret, 10, 11, lib), "text")
        val renamedHover = request("hover", complete, hoverCaret, 10, 12, renamed)
        val stale = call("intelligence.query", JsonObject(renamedHover + ("expectedOverlayHash" to firstHash)))
        assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), stale["error"]?.jsonObject?.get("code"))
        assertTrue(firstHash != hover(renamedHover, "label"))
        fun signature(entry: String, caret: Int, version: Int, libVersion: Int, libText: String, name: String, active: Int) {
            val args = request("signatureHelp", entry, caret, version, libVersion, libText)
            val result = call("intelligence.query", args)
            attest(args, result)
            assertEquals(JsonPrimitive(active), result["activeParameter"])
            assertEquals(JsonPrimitive(0), result["activeSignature"])
            val signature = result.getValue("signatures").jsonArray.single().jsonObject
            val label = signature.getValue("label").jsonPrimitive.content
            assertEquals("fun render(count: Int, $name: String): String", label)
            val parameters = signature.getValue("parameters").jsonArray.map { span ->
                val bounds = span.jsonObject
                label.substring(bounds.getValue("labelStart").jsonPrimitive.content.toInt(),
                    bounds.getValue("labelEnd").jsonPrimitive.content.toInt())
            }
            assertEquals(listOf("count: Int", "$name: String"), parameters)
        }
        val open = "$prefix(1, )"
        signature(open, open.lastIndex, 13, 12, renamed, "label", 1)
        signature(open, open.lastIndex, 13, 14, lib, "text", 1)
        signature("$prefix(", prefix.length + 1, 15, 14, lib, "text", 0)
        signature(complete, complete.indexOf("\"x\"") + 1, 16, 14, lib, "text", 1)
        val overload = lib.trimEnd().dropLast(1) + "\nfun render(count: Int, enabled: Boolean): String = enabled.toString()\n}\n"
        val refused = call("intelligence.query", request("signatureHelp", open, open.lastIndex, 17, 18, overload))
        assertEquals(JsonPrimitive("kotlin.draftShapeUnsupported"), refused["error"]?.jsonObject?.get("code"))
        assertFalse("signatures" in refused)
    }

    private fun verifyDraftDependencyCompletion(
        call: (String, JsonObject) -> JsonObject,
        authority: JsonObject,
        pkg: String,
        library: String,
        caller: String,
        inputs: Map<String, String>,
    ) {
        val libDraft = inputs.getValue(library) + "\nclass DraftAnswer { fun value(): Int = 42 }\n"
        val use = "val draftResult = /* 😀 */ answer.va"
        val appDraft = inputs.getValue(caller) + "\nval answer = $pkg.DraftAnswer()\n$use\n"
        val row = appDraft.lines().indexOf(use)
        val end = use.length
        val appSha = sha(appDraft.toByteArray(Charsets.UTF_8))
        fun request(version: Int, text: String, overlayHash: JsonElement? = null) = JsonObject(authority + buildJsonObject {
            put("requestId", "dependency-completion-$version")
            put("kind", "completion")
            put("languageId", "kotlin")
            put("path", caller)
            put("position", position(end, row))
            put("expectedDocumentVersion", 10)
            put("expectedDocumentSha256", appSha)
            overlayHash?.let { put("expectedOverlayHash", it) }
            put("sourceAuthority", buildJsonObject {
                put("kind", "immutable-editor-overlay")
                put("documents", buildJsonArray {
                    add(buildJsonObject { put("path", library); put("version", version); put("content", text) })
                    add(buildJsonObject { put("path", caller); put("version", 10); put("content", appDraft) })
                })
            })
        })
        fun attest(response: JsonObject, version: Int, text: String, name: String): JsonElement {
            assertEquals(JsonPrimitive("ready"), response["status"], response.toString())
            assertEquals(JsonPrimitive(true), response["incomplete"])
            val scope = response.getValue("draftMainDependencyScope").jsonObject
            assertEquals(JsonPrimitive(if (maven) "lib" else ":lib"), scope["ownerModuleId"])
            assertEquals(JsonPrimitive(if (maven) "app" else ":app"), scope["consumerModuleId"])
            val item = response.getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(name), item["label"])
            assertEquals(JsonPrimitive("$name()"), item["insertText"])
            assertEquals(JsonPrimitive("fun $name(): Int"), item["detail"])
            assertEquals(buildJsonObject {
                put("start", position(end - 2, row))
                put("end", position(end, row))
            }, item["replacementRange"])
            val overlay = response.getValue("sourceAuthority").jsonObject
            assertEquals(authority["expectedSnapshotHash"], overlay["baseSnapshotHash"])
            val docs = overlay.getValue("documents").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("path").jsonPrimitive.content }
            assertEquals(setOf(library, caller), docs.keys)
            assertEquals(JsonPrimitive(version), docs.getValue(library)["version"])
            assertEquals(JsonPrimitive(sha(text.toByteArray(Charsets.UTF_8))), docs.getValue(library)["contentSha256"])
            assertEquals(JsonPrimitive(10), docs.getValue(caller)["version"])
            assertEquals(JsonPrimitive(appSha), docs.getValue(caller)["contentSha256"])
            return overlay.getValue("overlayHash")
        }
        val firstHash = attest(call("intelligence.query", request(11, libDraft)), 11, libDraft, "value")
        val variant = libDraft.replace("class DraftAnswer { fun value()", "class DraftAnswer { fun variant()")
        val stale = call("intelligence.query", request(12, variant, firstHash))
        assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), stale["error"]?.jsonObject?.get("code"))
        val staleVersion = call("intelligence.query", JsonObject(request(12, variant) + ("expectedDocumentVersion" to JsonPrimitive(9))))
        assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), staleVersion["error"]?.jsonObject?.get("code"))
        val variantHash = attest(call("intelligence.query", request(12, variant)), 12, variant, "variant")
        assertTrue(variantHash != firstHash)
        val restoredHash = attest(call("intelligence.query", request(13, libDraft)), 13, libDraft, "value")
        assertTrue(restoredHash != firstHash && restoredHash != variantHash)
        val missing = call("intelligence.query", request(14, libDraft.replace("class DraftAnswer", "class OtherAnswer")))
        assertEquals(JsonPrimitive("kotlin.draftMainDependencyUnavailable"), missing["error"]?.jsonObject?.get("code"))
        assertFalse("items" in missing)
    }

    private fun prepareDraftPeerModule(): String {
        val path = "peer/src/main/kotlin/peer/Peer.kt"
        val source = root.resolve(path)
        Files.createDirectories(source.parent)
        Files.writeString(source, "package peer\nclass UnrelatedPeer\n")
        if (maven) {
            val parent = root.resolve("pom.xml")
            Files.writeString(parent, Files.readString(parent).replace("</modules>", "<module>peer</module></modules>"))
            Files.writeString(root.resolve("peer/pom.xml"), Files.readString(root.resolve("lib/pom.xml"))
                .replace("<artifactId>lib</artifactId>", "<artifactId>peer</artifactId>"))
        } else {
            Files.writeString(root.resolve("settings.gradle"), Files.readString(root.resolve("settings.gradle")) + "\ninclude 'peer'\n")
            Files.copy(root.resolve("lib/build.gradle"), root.resolve("peer/build.gradle"))
        }
        return path
    }

    private fun verifyDraftDependencyDiagnostics(
        call: (String, JsonObject) -> JsonObject,
        authority: JsonObject,
        pkg: String,
        library: String,
        caller: String,
        peer: String,
        inputs: Map<String, String>,
    ) {
        val declaration = "class DraftAnswer(val number: Int)"
        val libDraft = inputs.getValue(library) + "\n$declaration\n"
        val use = "val libraryDraftValue = /* 😀 */ $pkg.DraftAnswer(41).number"
        val appDraft = inputs.getValue(caller) + "\n$use\n"
        fun request(version: Int, text: String, overlayHash: JsonElement? = null, withPeer: Boolean = false) =
            JsonObject(authority + buildJsonObject {
                put("requestId", "main-dependency-draft-$version")
                put("kind", "diagnostics")
                put("languageId", "kotlin")
                put("path", caller)
                put("expectedDocumentVersion", 10)
                put("expectedDocumentSha256", sha(appDraft.toByteArray(Charsets.UTF_8)))
                overlayHash?.let { put("expectedOverlayHash", it) }
                put("sourceAuthority", buildJsonObject {
                    put("kind", "immutable-editor-overlay")
                    put("documents", buildJsonArray {
                        add(buildJsonObject { put("path", library); put("version", version); put("content", text) })
                        add(buildJsonObject { put("path", caller); put("version", 10); put("content", appDraft) })
                        if (withPeer) add(buildJsonObject {
                            put("path", peer); put("version", 1); put("content", Files.readString(root.resolve(peer)) + "\n")
                        })
                    })
                })
            })
        fun attest(result: JsonObject, version: Int, text: String): JsonElement {
            assertEquals(JsonPrimitive("ready"), result["status"], result.toString())
            assertEquals(JsonPrimitive("compiler-diagnostics"), result["coverage"])
            assertEquals(JsonPrimitive(true), result["complete"])
            val scope = result.getValue("draftMainDependencyScope").jsonObject
            assertEquals(JsonPrimitive(if (maven) "maven-effective-v1" else "gradle-effective-v1"), scope["buildModelProviderId"])
            assertEquals(JsonPrimitive(if (maven) "lib" else ":lib"), scope["ownerModuleId"])
            assertEquals(JsonPrimitive(if (maven) "app" else ":app"), scope["consumerModuleId"])
            val overlay = result.getValue("sourceAuthority").jsonObject
            assertEquals(authority["expectedSnapshotHash"], overlay["baseSnapshotHash"])
            val docs = overlay.getValue("documents").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("path").jsonPrimitive.content }
            assertEquals(setOf(library, caller), docs.keys)
            assertEquals(JsonPrimitive(version), docs.getValue(library)["version"])
            assertEquals(JsonPrimitive(sha(text.toByteArray(Charsets.UTF_8))), docs.getValue(library)["contentSha256"])
            assertEquals(JsonPrimitive(10), docs.getValue(caller)["version"])
            assertEquals(JsonPrimitive(sha(appDraft.toByteArray(Charsets.UTF_8))), docs.getValue(caller)["contentSha256"])
            return overlay.getValue("overlayHash")
        }
        val ready = call("intelligence.query", request(11, libDraft))
        val firstHash = attest(ready, 11, libDraft)
        assertEquals(JsonPrimitive(0), ready["total"])
        val broken = libDraft.replace("class DraftAnswer", "class OtherAnswer")
        val stale = call("intelligence.query", request(12, broken, overlayHash = firstHash))
        assertEquals(JsonPrimitive("kotlin.draftAuthorityStale"), stale["error"]?.jsonObject?.get("code"))
        val error = call("intelligence.query", request(12, broken))
        val brokenHash = attest(error, 12, broken)
        assertTrue(firstHash != brokenHash)
        val row = appDraft.lines().indexOf(use)
        val column = use.indexOf("DraftAnswer")
        val unresolved = error.getValue("items").jsonArray.map { it.jsonObject }.firstOrNull {
            it["code"] == JsonPrimitive("KOTLIN_UNRESOLVED_REFERENCE") &&
                it.getValue("location").jsonObject["range"]?.jsonObject?.get("start") == position(column, row)
        }
        assertTrue(unresolved != null, error.toString())
        val restored = call("intelligence.query", request(13, libDraft))
        assertTrue(attest(restored, 13, libDraft) != firstHash)
        assertEquals(JsonPrimitive(0), restored["total"])
        val refused = call("intelligence.query", request(14, libDraft, withPeer = true))
        assertEquals(JsonPrimitive("refused"), refused["status"], refused.toString())
        assertEquals(JsonPrimitive("kotlin.draftSourceSetScopeUnavailable"), refused["error"]?.jsonObject?.get("code"))
    }

    private fun preparePublicDownstreamModules() {
        removeFixtureOutputs()
        Files.deleteIfExists(root.resolve(path))
        if (maven) {
            val app = root.resolve("app/pom.xml")
            val original = Files.readString(app)
            Files.createDirectories(root.resolve("lib"))
            Files.writeString(root.resolve("lib/pom.xml"), original.replace("<artifactId>app</artifactId>", "<artifactId>lib</artifactId>"))
            val parent = root.resolve("pom.xml")
            Files.writeString(parent, Files.readString(parent).replace("<module>app</module>", "<module>lib</module><module>app</module>"))
            Files.writeString(app, original.replace("<dependencies>",
                "<dependencies><dependency><groupId>ide.mixed</groupId><artifactId>lib</artifactId><version>1.0</version></dependency>"))
        } else {
            Files.deleteIfExists(root.resolve("lib/src/main/java/fixture/Helper.java"))
            val app = root.resolve("app/build.gradle")
            Files.writeString(app, Files.readString(app).replace("id 'application'", "id 'application'; id 'org.jetbrains.kotlin.jvm' version '2.0.21'") +
                "\nkotlin { jvmToolchain(21) }\n")
        }
    }

    @Then("only the compiler-closed rename can apply and roll back exactly")
    fun verifySavedRename() {
        assertEquals(before, images())
    }

    @Then("the live Kotlin compiler gate has preserved the expected workspace bytes")
    fun verifyRenameAttestation() {
        assertEquals(before, images())
    }

    @When("the daemon organizes Kotlin imports in a saved {string} import block")
    fun organizeSavedImports(block: String) {
        if (block.startsWith("test-organize-")) return savedKotlinTestReads(block)
        val file = root.resolve(path)
        val packageLine = Files.readAllLines(file).first()
        val java = when {
            maven -> "Runner"
            path.startsWith("lib/") -> "Helper"
            else -> "Main"
        }
        val withFields = block in setOf("external fields", "ambiguous Java fields")
        val ambiguous = block == "ambiguous Java fields"
        val mavenRepository = Path.of(setting("MAVEN_REPOSITORY"))
        val selectedRepository = if (withFields) addJavaFieldDependencies(ambiguous, mavenRepository) else mavenRepository
        val stylePath = when {
            block == "module style" -> "lib/.editorconfig"
            maven && block != "root style" -> "app/.editorconfig"
            else -> ".editorconfig"
        }
        if (block == "root properties") Files.writeString(root.resolve("gradle.properties"), """
            org.gradle.daemon=false
            org.gradle.workers.max=2
            kotlin.compiler.execution.strategy=in-process
            org.gradle.java.installations.auto-download=false
        """.trimIndent() + "\n")
        val style = root.resolve(stylePath)
        Files.writeString(style, "root = true\n\n[*.kt]\nij_kotlin_imports_layout = ^,java.util.**,*\n")
        val body = if (withFields) """
            object Greeter {
                @JvmStatic fun message(): String {
                    val EPOCH = "local"
                    // Same spelling, three distinct bindings.
                    return StringJoiner("|").add($java.fromJava()).add(Stamp.EPOCH.toString())
                        .add(FieldDependency.EPOCH.toString()).add(EPOCH).toString()
                }
            }
        """.trimIndent() + "\n" else """
            object Greeter {
                @JvmStatic fun message(): String {
                    // Preserve this comment and the Java call.
                    return StringJoiner("|").add($java.fromJava()).add(Stamp.ofEpochSecond(0L).toString()).toString()
                }
            }
        """.trimIndent() + "\n"
        val comment = if (block == "comments") "// Keep attached to the following import\n" else ""
        val alias = if (withFields) "import fixture.fields.Owner as FieldDependency\n" else ""
        val original = "$packageLine\n\nimport java.util.*\n${comment}import java.time.LocalDate\nimport java.time.Instant as Stamp\n$alias\n$body"
        Files.writeString(file, original)
        before = images()
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        DaemonSession().use { daemon ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            val opened = call("project.open", buildJsonObject {
                put("root", root.toString())
                if (maven) put("mavenRepository", selectedRepository.toString())
            })
            if (!maven) {
                val sync = call("project.sync", buildJsonObject {
                    put("buildSystem", "gradle")
                    put("allowBuildExecution", true)
                    put("expectedSnapshotHash", opened.getValue("snapshotHash"))
                    put("gradleExecutable", setting("GRADLE"))
                    put("gradleUserHome", Files.createDirectory(temp.resolve("gradle-import-home")).toString())
                    put("sdkHome", compiler.getValue("jdkHome"))
                })
                assertEquals(JsonPrimitive("synchronized"), sync["status"], sync.toString())
            }
            fun start(): JsonObject {
                val started = call("kotlin.semantic.start", compiler)
                val snap = started.getValue("snapshotHash")
                val context = call("project.context.aggregate", buildJsonObject {
                    put("sdkHome", compiler.getValue("jdkHome"))
                    put("expectedSnapshotHash", snap)
                })
                assertEquals(JsonPrimitive("available"), context["status"], context.toString())
                return buildJsonObject {
                    put("expectedSnapshotHash", snap)
                    put("expectedIndexGeneration", call("index.status").getValue("generation"))
                    put("semanticLease", started.getValue("semanticLease"))
                    put("javaContext", buildJsonObject {
                        put("sdkHome", compiler.getValue("jdkHome"))
                        put("expectedContextHash", context.getValue("contextHash"))
                        put("contextSchemaVersion", context.getValue("schemaVersion"))
                    })
                }
            }
            val authority = start()
            val request = JsonObject(authority + buildJsonObject {
                put("operation", "organizeImports")
                put("languageId", "kotlin")
                put("sourceAuthority", buildJsonObject { put("kind", "saved-snapshot") })
                put("arguments", buildJsonObject { put("file", path) })
            })
            val journal = root.resolve(".refactorkit/transactions")
            val preview = runCatching { call("refactor.preview", request) }
            if (block == "comments" || ambiguous) {
                val refusal = preview.exceptionOrNull() as? JsonRpcException
                    ?: error("Expected a safe refusal, observed ${preview.getOrNull()}")
                val code = if (ambiguous) "kotlin.usageExternalFieldUnsupported" else "kotlin.organizeImportsShapeUnsupported"
                assertEquals(JsonPrimitive(code), refusal.data?.jsonObject?.get("refusalCode"), refusal.message)
                assertFalse(Files.exists(journal))
            } else {
                val plan = preview.getOrThrow()
                assertEquals(JsonPrimitive("PREVIEW"), plan["status"])
                assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
                assertTrue(plan.getValue("warnings").jsonArray.any { it.jsonPrimitive.content == "Kotlin import layout is bound to $stylePath" })
                assertEquals(before, images())
                assertFalse(Files.exists(journal))
                assertTrue(plan.getValue("diagnosticsAfterPreview").jsonArray.none {
                    it.jsonObject["severity"] == JsonPrimitive("ERROR")
                })
                val planId = "planId" to plan.getValue("planId")
                assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
                val refused = runCatching { call("refactor.apply", JsonObject(authority + planId)) }
                    .exceptionOrNull() as? JsonRpcException ?: error("Expected old Kotlin lease refusal")
                assertEquals(JsonPrimitive("kotlin.organizeImportsAuthorityStale"), refused.data?.jsonObject?.get("refusalCode"))
                assertEquals(before, images())
                assertFalse(Files.exists(journal))
                val resumed = start()
                assertEquals(authority["javaContext"], resumed["javaContext"])
                assertEquals(authority["expectedSnapshotHash"], resumed["expectedSnapshotHash"])
                assertTrue(authority["semanticLease"] != resumed["semanticLease"])
                assertTrue(authority["expectedIndexGeneration"] != resumed["expectedIndexGeneration"])
                val result = call("refactor.apply", JsonObject(resumed + planId))
                assertEquals(JsonPrimitive("applied"), result["status"])
                assertTrue(result.getValue("diagnostics").jsonArray.none {
                    it.jsonObject["severity"] == JsonPrimitive("error")
                }, result.toString())
                assertEquals("$packageLine\n\n${alias}import java.time.Instant as Stamp\n\nimport java.util.*\n\n$body", Files.readString(file))
                val rolled = call("patch.rollback", buildJsonObject { put("transactionId", result.getValue("transactionId")) })
                assertEquals(JsonPrimitive("rolledBack"), rolled["status"])
            }
            val caps = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("name").jsonPrimitive.content }
            assertEquals(JsonPrimitive(true), caps.getValue("refactor.preview")["features"]?.jsonObject?.get("kotlinSavedOrganizeImports"))
            assertEquals(JsonPrimitive(true), caps.getValue("refactor.preview")["features"]?.jsonObject?.get("kotlinSavedOrganizeImportsLeaseRebind"))
            assertEquals(JsonPrimitive(true), caps.getValue("refactor.apply")["features"]?.jsonObject?.get("kotlinSavedOrganizeImportsVerifiedApply"))
        }
    }

    private fun addJavaFieldDependencies(ambiguous: Boolean, offlineRepository: Path): Path {
        val variants = linkedMapOf("primary" to "String EPOCH = \"dependency\"")
        if (ambiguous) variants["shadow"] = "Integer EPOCH = 2"
        val jars = variants.mapValues { (artifact, field) ->
            val fixture = Files.createDirectory(temp.resolve("field-$artifact"))
            val source = Files.writeString(fixture.resolve("Owner.java"),
                "package fixture.fields; public final class Owner { public static final $field; }")
            val javac = requireNotNull(ToolProvider.getSystemJavaCompiler()) { "The field fixture requires a JDK" }
            assertEquals(0, javac.run(null, null, null, "-d", fixture.toString(), source.toString()))
            val entry = "fixture/fields/Owner.class"
            val jar = fixture.resolve("$artifact.jar")
            JarOutputStream(Files.newOutputStream(jar)).use { output ->
                output.putNextEntry(JarEntry(entry))
                Files.copy(fixture.resolve(entry), output)
                output.closeEntry()
            }
            jar
        }
        if (!maven) {
            val arguments = jars.values.joinToString(", ") { JsonPrimitive(it.toString()).toString() }
            val script = root.resolve("lib/build.gradle")
            Files.writeString(script, "\ndependencies { implementation files($arguments) }\n", StandardOpenOption.APPEND)
            return offlineRepository
        }
        val repository = Files.createDirectory(temp.resolve("field-maven-repository"))
        Files.walk(offlineRepository).use { paths ->
            paths.filter { Files.isRegularFile(it) }.forEach { source ->
                val target = repository.resolve(offlineRepository.relativize(source))
                Files.createDirectories(target.parent)
                Files.copy(source, target)
            }
        }
        val declarations = jars.entries.joinToString("\n") { (artifact, jar) ->
            val location = Files.createDirectories(repository.resolve("fixture/fields/$artifact/1"))
            Files.copy(jar, location.resolve("$artifact-1.jar"))
            val coordinates = "<groupId>fixture.fields</groupId><artifactId>$artifact</artifactId><version>1</version>"
            Files.writeString(location.resolve("$artifact-1.pom"), "<project><modelVersion>4.0.0</modelVersion>$coordinates</project>")
            "<dependency>$coordinates</dependency>"
        }
        val pom = root.resolve("app/pom.xml")
        Files.writeString(pom, Files.readString(pom).replace("</dependencies>", "$declarations</dependencies>"))
        return repository
    }

    @Then("managed import organization preserves the expected bindings and workspace bytes")
    fun verifyOrganizeImports() {
        assertEquals(before, images())
    }

    @When("the daemon formats a saved Kotlin TEST document with {string} evidence")
    fun formatSavedKotlinTest(evidence: String) = savedKotlinTestReads(evidence)

    @When("the daemon formats a saved Kotlin document using the reactor root style")
    fun formatSavedKotlin() {
        val formatter = requireNotNull(System.getenv("REFACTORKIT_KOTLIN_FORMATTER_JAR"))
        val file = root.resolve(path)
        val packageLine = Files.readAllLines(file).first()
        val java = if (maven) "Runner" else "Helper"
        val indentSize = if (maven) 2 else 4
        val indent = " ".repeat(indentSize)
        val line = indent + indent
        val comment = "// Preserve this comment with text."
        val raw = "\"\"\"left\n        literal  spacing\n  right\"\"\""
        val original = "$packageLine\n\nobject Greeter{\n@JvmStatic fun message(): String{\n    $comment\n" +
            "      val value= $raw\n return $java.fromJava() + value\n}\n}\n"
        val expected = "$packageLine\n\nobject Greeter {\n${indent}@JvmStatic fun message(): String {\n$line$comment\n" +
            "${line}val value = $raw\n${line}return $java.fromJava() + value\n$indent}\n}\n"
        Files.writeString(file, original)
        Files.writeString(root.resolve(".editorconfig"),
            "root = true\n\n[*.kt]\nindent_style = space\nindent_size = $indentSize\nend_of_line = lf\n")
        before = images()
        val compiler = Json.parseToJsonElement(Files.readString(Path.of(setting("COMPILER")))).jsonObject
        DaemonSession().use { daemon ->
            fun call(method: String, params: JsonObject = buildJsonObject {}) = daemon.dispatch(method, params).jsonObject
            fun refused(method: String, args: JsonObject, code: String) {
                val result = runCatching { call(method, args) }
                val failure = result.exceptionOrNull() as? JsonRpcException ?: error("Expected a refusal from $method")
                assertEquals(JsonPrimitive(code), failure.data?.jsonObject?.get("refusalCode"), failure.message)
            }
            val opened = call("project.open", buildJsonObject {
                put("root", root.toString())
                if (maven) put("mavenRepository", setting("MAVEN_REPOSITORY"))
            })
            if (!maven) {
                val sync = call("project.sync", buildJsonObject {
                    put("buildSystem", "gradle")
                    put("allowBuildExecution", true)
                    put("expectedSnapshotHash", opened.getValue("snapshotHash"))
                    put("gradleExecutable", setting("GRADLE"))
                    put("gradleUserHome", Files.createDirectory(temp.resolve("gradle-format-home")).toString())
                    put("sdkHome", compiler.getValue("jdkHome"))
                })
                assertEquals(JsonPrimitive("synchronized"), sync["status"], sync.toString())
            }
            fun start(): JsonObject {
                val semantic = call("kotlin.semantic.start", compiler)
                val snap = semantic.getValue("snapshotHash")
                val context = call("project.context.aggregate", buildJsonObject {
                    put("sdkHome", compiler.getValue("jdkHome"))
                    put("expectedSnapshotHash", snap)
                })
                assertEquals(JsonPrimitive("available"), context["status"], context.toString())
                return buildJsonObject {
                    put("expectedSnapshotHash", snap)
                    put("expectedIndexGeneration", call("index.status").getValue("generation"))
                    put("semanticLease", semantic.getValue("semanticLease"))
                    put("javaContext", buildJsonObject {
                        put("sdkHome", compiler.getValue("jdkHome"))
                        put("expectedContextHash", context.getValue("contextHash"))
                        put("contextSchemaVersion", context.getValue("schemaVersion"))
                    })
                }
            }
            val originalAuthority = start()
            fun request(jar: String, source: String = "saved-snapshot") = JsonObject(originalAuthority + buildJsonObject {
                put("languageId", "kotlin")
                put("operation", "formatFile")
                put("sourceAuthority", buildJsonObject { put("kind", source) })
                put("arguments", buildJsonObject { put("file", path); put("formatterJar", jar) })
            })
            val unknown = Files.writeString(temp.resolve("unverified.jar"), "not the qualified artifact")
            refused("refactor.preview", request(unknown.toString()), "kotlin.formatDocumentFormatterUnverified")
            refused("refactor.preview", request(formatter, "immutable-editor-overlay"), "kotlin.formatDocumentSavedSourceRequired")
            val plan = call("refactor.preview", request(formatter))
            assertEquals(JsonPrimitive("PREVIEW"), plan["status"])
            assertEquals(JsonPrimitive("managed-stable"), plan["managedWriteAuthority"])
            val attestation = plan.getValue("formatter").jsonObject
            assertEquals(JsonPrimitive("ktlint-cli-1.5.0"), attestation["id"])
            assertEquals(JsonPrimitive(".editorconfig"), attestation["stylePath"])
            assertEquals(before, images())
            val journal = root.resolve(".refactorkit/transactions")
            assertFalse(Files.exists(journal))
            val planId = "planId" to plan.getValue("planId")
            assertEquals(JsonPrimitive(true), call("kotlin.semantic.stop")["stopped"])
            refused("refactor.apply", JsonObject(originalAuthority + planId), "kotlin.formatDocumentAuthorityStale")
            assertFalse(Files.exists(journal))
            val resumed = start()
            assertEquals(originalAuthority["javaContext"], resumed["javaContext"])
            assertEquals(originalAuthority["expectedSnapshotHash"], resumed["expectedSnapshotHash"])
            assertTrue(originalAuthority["semanticLease"] != resumed["semanticLease"])
            assertTrue(originalAuthority["expectedIndexGeneration"] != resumed["expectedIndexGeneration"])
            val applied = call("refactor.apply", JsonObject(resumed + planId))
            assertEquals(JsonPrimitive("applied"), applied["status"])
            assertTrue(applied.getValue("diagnostics").jsonArray.none { it.jsonObject["severity"] == JsonPrimitive("error") })
            assertEquals(expected, Files.readString(file))
            val rollback = call("patch.rollback", buildJsonObject { put("transactionId", applied.getValue("transactionId")) })
            assertEquals(JsonPrimitive("rolledBack"), rollback["status"])
            val methods = call("server.capabilities").getValue("methods").jsonArray.map { it.jsonObject }
                .associateBy { it.getValue("name").jsonPrimitive.content }
            val previewFeatures = methods.getValue("refactor.preview").getValue("features").jsonObject
            assertEquals(JsonPrimitive(true), previewFeatures["kotlinSavedFormatDocument"])
            assertEquals(JsonPrimitive(true), previewFeatures["kotlinSavedFormatDocumentLeaseRebind"])
            assertEquals(JsonPrimitive(true),
                methods.getValue("refactor.apply").getValue("features").jsonObject["kotlinSavedFormatDocumentVerifiedApply"])
        }
    }

    @Then("the Kotlin format Apply and rollback preserve the expected workspace bytes")
    fun verifyKotlinFormatRollback() {
        assertEquals(before, images())
    }

    private fun position(column: Int, line: Int = 3) = buildJsonObject { put("line", line); put("character", column) }

    private fun range(start: Int, end: Int) = buildJsonObject { put("start", position(start)); put("end", position(end)) }

    private fun tracked(path: Path) = Files.isRegularFile(path) && (
        path.fileName.toString() in setOf("pom.xml", "build.gradle", "settings.gradle", ".editorconfig", "gradle.properties") ||
            path.fileName.toString().substringAfterLast('.') in setOf("java", "kt", "class", "jar", "kotlin_module")
        )

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun images(): Map<Path, String> = Files.walk(root).use { paths ->
        paths.filter(::tracked).toList().associate { root.relativize(it) to sha(Files.readAllBytes(it)) }
    }

    @After
    fun cleanup() {
        if (::temp.isInitialized) org.refactorkit.core.OwnedTemporaryTree.delete(temp)
    }
}
