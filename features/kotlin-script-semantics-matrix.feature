# language: en
Feature: Kotlin script semantics fail closed by host context

  @REQ-KOTLIN-MATRIX-001#standalone-script-refusal
  Scenario: Standalone script refusal
    Given a standalone Kotlin script declares an explicit @file:DependsOn host dependency
    When the bounded Kotlin/JVM build projection and compiler gate inspect the captured workspace
    Then the inspection reports "kotlin.scriptSemanticsUnsupported" before launching a compiler process
    And Kotlin semantic admission exposes "kotlin.scriptSemanticsUnsupported" as a structured daemon diagnostic code
    And the script contributes no symbols, references, workspace edits, or managed plans

  @REQ-KOTLIN-MATRIX-001#standalone-implicit-receiver-refusal
  Scenario: Standalone implicit receiver refusal
    Given a standalone Kotlin script references an unbound host-provided receiver
    When the bounded Kotlin/JVM build projection and compiler gate inspect the captured workspace
    Then the inspection reports "kotlin.scriptSemanticsUnsupported" before launching a compiler process
    And the script contributes no symbols, references, workspace edits, or managed plans

  @REQ-KOTLIN-MATRIX-001#standalone-script-change-refusal
  Scenario: Standalone script change refusal
    Given a standalone Kotlin script declares an explicit @file:DependsOn host dependency
    When the bounded Kotlin/JVM build projection and compiler gate inspect the captured workspace
    Then the inspection reports "kotlin.scriptSemanticsUnsupported" before launching a compiler process
    And the standalone script dependency input changes and the workspace is reprojected
    Then the inspection reports "kotlin.scriptSemanticsUnsupported" before launching a compiler process
    And the script contributes no symbols, references, workspace edits, or managed plans

  @REQ-KOTLIN-MATRIX-001#gradle-host-receiver-scope-refusal
  Scenario Outline: Gradle host receiver scope refusal
    Given a Gradle Kotlin DSL "<script>" uses nested host receiver scopes
    When the bounded Kotlin/JVM build projection and compiler gate inspect the captured workspace
    Then the inspection reports "kotlin.scriptSemanticsUnsupported" before launching a compiler process
    And the script contributes no symbols, references, workspace edits, or managed plans
    And the Gradle host captures "<script>" as an auxiliary input outside Kotlin source ownership

    Examples:
      | script             |
      | settings.gradle.kts |
      | build.gradle.kts    |

  @REQ-KOTLIN-MATRIX-001#gradle-build-context-change-refusal
  Scenario: Gradle build context change refusal
    Given a Gradle project has settings and project Kotlin scripts with a versioned plugin context
    When the bounded Kotlin/JVM build projection and compiler gate inspect the captured workspace
    Then the inspection reports "kotlin.scriptSemanticsUnsupported" before launching a compiler process
    And the Gradle settings and project script inputs change and the workspace is reprojected
    Then the inspection reports "kotlin.scriptSemanticsUnsupported" before launching a compiler process
    And the script contributes no symbols, references, workspace edits, or managed plans
    And the Gradle host captures "build.gradle.kts" as an auxiliary input outside Kotlin source ownership

  @REQ-KOTLIN-MATRIX-001#gradle-settings-script-refusal
  Scenario: Gradle settings script refusal
    Given a Gradle settings.gradle.kts script declares plugin management and a marker-writing body
    When the bounded Kotlin/JVM build projection and compiler gate inspect the captured workspace
    Then the inspection reports "kotlin.scriptSemanticsUnsupported" before launching a compiler process
    And the script contributes no symbols, references, workspace edits, or managed plans
    And the Gradle host captures "settings.gradle.kts" as an auxiliary input outside Kotlin source ownership

  @REQ-KOTLIN-MATRIX-001#gradle-project-script-refusal
  Scenario: Gradle project script refusal
    Given a Gradle build.gradle.kts script declares a plugin-provided accessor and a marker-writing body
    When the bounded Kotlin/JVM build projection and compiler gate inspect the captured workspace
    Then the inspection reports "kotlin.scriptSemanticsUnsupported" before launching a compiler process
    And the script contributes no symbols, references, workspace edits, or managed plans
    And the Gradle host captures "build.gradle.kts" as an auxiliary input outside Kotlin source ownership

  @cli-script-query @REQ-KOTLIN-MATRIX-001#standalone-script-compiles-local-editor-evidence
  Scenario: Standalone script compiles local editor evidence
    Given a saved standalone Kotlin script with local overloads and a body sentinel
    When the daemon reads standalone Kotlin script diagnostics and definitions
    Then the script reads attest exact saved ranges without evaluating the body

  @cli-script-query @REQ-KOTLIN-MATRIX-001#standalone-script-draft-attests-one-editor-buffer
  Scenario: Standalone script draft attests one editor buffer
    Given a saved standalone Kotlin script with local overloads and a body sentinel
    When the daemon reads one immutable standalone Kotlin script draft
    Then the draft explains its own ranges and preserves the saved script

  @cli-script-query @REQ-KOTLIN-MATRIX-001#standalone-script-outlines-and-explains-local-bindings
  Scenario: Standalone script outlines and explains local bindings
    Given a saved standalone Kotlin script with local overloads and a body sentinel
    When the daemon outlines and explains standalone Kotlin script bindings
    Then the outline and hover attest the selected script bytes without evaluation

  @cli-script-query @REQ-KOTLIN-MATRIX-001#standalone-script-completes-and-describes-local-calls
  Scenario: Standalone script completes and describes local calls
    Given a saved standalone Kotlin script with local overloads and a body sentinel
    When the daemon completes and describes local standalone script calls
    Then script assist attests the selected overload and buffer without evaluation

  @cli-script-query @REQ-KOTLIN-MATRIX-001#standalone-script-finds-local-overload-usages
  Scenario: Standalone script finds local overload usages
    Given a saved standalone Kotlin script with local overloads and a body sentinel
    When the daemon finds usages of a standalone script overload
    Then script usages attest same-script calls and callable references without evaluation

  @cli-script-query @REQ-KOTLIN-MATRIX-001#standalone-script-groups-local-call-sites
  Scenario: Standalone script groups local call sites
    Given a saved standalone Kotlin script with local overloads and a body sentinel
    When the daemon reads incoming and outgoing script calls
    Then script call hierarchy groups exact overload sites without evaluation

  @cli-script-query @REQ-KOTLIN-MATRIX-001#standalone-script-navigates-local-types
  Scenario: Standalone script navigates local types
    Given a saved standalone Kotlin script with local overloads and a body sentinel
    When the daemon inspects inheritance in saved and draft scripts
    Then type navigation attests scoped inheritance without evaluation

  @cli-script-query @REQ-KOTLIN-MATRIX-001#standalone-script-outlines-and-defines-local-types
  Scenario: Standalone script outlines and defines local types
    Given a saved standalone Kotlin script with local overloads and a body sentinel
    When the daemon outlines and locates types in saved and draft scripts
    Then the script type reads attest exact declaration ranges without evaluation
