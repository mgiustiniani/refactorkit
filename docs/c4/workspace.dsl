workspace "RefactorKit" "Deterministic refactoring and code-intelligence engine for safe, previewable, rollbackable code transformations." {

    model {
        developer = person "Developer / Maintainer" "Runs refactorings, reviews previews, applies or rolls back patch plans, and maintains Java projects."
        editorUser = person "Editor / IDE User" "Uses editor-native code intelligence and refactoring actions exposed through LSP."
        automation = person "Automation / CI User" "Runs scan, diagnostics, recipes, and smoke-test commands in scripts or CI jobs."

        ide = softwareSystem "Editor / IDE" "External editor or IDE that uses RefactorKit over LSP or its daemon protocol." {
            tags "External System"
        }
        localAgent = softwareSystem "Local LLM Agent / MCP Client" "External local AI agent or MCP client that asks RefactorKit for focused context and deterministic tool execution." {
            tags "External System"
        }
        hostJvmApp = softwareSystem "Embedding JVM Application" "External JVM application that can consume RefactorKit as an in-process library." {
            tags "External System"
        }
        targetWorkspace = softwareSystem "Target Source Workspace" "User-owned Java or multi-language source tree, build metadata, recipes, and .refactorkit transaction logs." {
            tags "External System"
        }
        buildToolchain = softwareSystem "Java Build Toolchain" "External Gradle, JDK, K2, jlink, Maven, and test tools used for packaging, explicit compiler workers, and caller-selected smoke checks." {
            tags "External System"
        }
        externalCodeSources = softwareSystem "External Code Sources" "Clipboard, local files, URLs, snippets, or LLM responses used by the external Java class importer." {
            tags "External System"
        }
        externalLanguageServers = softwareSystem "Optional Language Servers" "Extension point for external providers such as Pyright, rust-analyzer, gopls, Roslyn, and Kotlin language servers." {
            tags "External System"
        }
        clangToolchain = softwareSystem "Configured Clang Toolchain" "Explicit Clang, clangd, clang-format, and native resource inputs for the qualified C profiles." {
            tags "External System"
        }
        typeScriptToolchain = softwareSystem "Configured TypeScript Toolchain" "Explicit Node.js, TypeScript compiler and language-server inputs for the qualified TypeScript and JavaScript profiles." {
            tags "External System"
        }

        refactorKit = softwareSystem "RefactorKit" "Deterministic refactoring and code-intelligence engine. It produces patch previews, applies safe workspace edits, records transactions, and exposes CLI, JSON-RPC daemon, LSP, MCP, and library integration modes." {
            cli = container "CLI Application" "Command-line executable for users, scripts, CI, Java commands, recipes, patch apply/rollback, outline/search/local-rename, golden tests, and self-contained runtime packaging." "Kotlin/JVM application (modules/refactorkit-cli)"
            daemon = container "JSON-RPC Daemon" "Long-running local stdio session exposing read-only project/symbol APIs, explicit mutating patch recovery, refactor/transaction APIs, and additive IDE diagnostics.v2 with snapshot, lease, source authority, compiler attestation, and exact range evidence." "Kotlin/JVM application (modules/refactorkit-daemon)"
            lsp = container "LSP Server" "Language Server Protocol process over stdio that exposes definition, references, prepareRename, rename, code actions, document symbols, semantic tokens, diagnostics, and executeCommand hooks." "Kotlin/JVM application (modules/refactorkit-lsp)"
            mcp = container "MCP Server" "Local Model Context Protocol server over newline-delimited JSON-RPC that exposes deterministic project, symbol, diagnostics, preview/apply/rollback, import, and context-bundle tools." "Kotlin/JVM application (modules/refactorkit-mcp)"
            embeddedRuntime = container "Embedded Library Runtime" "In-process runtime for external JVM consumers. This is a library integration mode rather than a standalone process." "Kotlin/JVM library artifacts"

            core = container "Core Patch and Model Engine" "Language-independent models, project snapshots, source files, text/file/workspace edits, patch plans, previews, apply/rollback engine, transaction log, diagnostics, JSON-RPC primitives, symbols, references, and LanguageAdapter contract." "Kotlin/JVM library (modules/refactorkit-core)" {
                tags "Runtime Building Block"
            }
            javaAdapter = container "Java Language Adapter" "Builds full Maven reactor classpath source sets and release-aware diagnostics; filters module output; returns typed unavailability or JPMS-unsupported results." "Kotlin/JVM library (modules/refactorkit-java)" {
                tags "Runtime Building Block"
            }
            javaPlatformSignatures = container "Java Platform Signature Catalog" "Immutable, licensed, integrity-verified Java SE API signatures for supported releases, independent of the host JDK and reduced jlink runtime." "Immutable hash-attested data" {
                tags "Data Store"
            }
            kotlinAdapter = container "Kotlin Language Adapter" "Hash-bound Kotlin/JVM projection, external K2 diagnostics, durable declarations/usages, and bounded managed private-declaration rename proposals over immutable overlays." "Kotlin/JVM library (modules/refactorkit-kotlin)" {
                tags "Runtime Building Block"
            }
            cAdapter = container "C Language Adapter" "Captures saved C sources and compilation inputs, resolves compiler declaration families, and prepares operation-specific managed plans and diagnostics." "Kotlin/JVM library (modules/refactorkit-c)" {
                tags "Runtime Building Block"
                cInputs = component "C Workspace and Compilation Capture" "CProjectScanner and CCompilationSnapshotCapture bind source, header and per-translation-unit configuration to the saved workspace." "Kotlin/JVM"
                cTools = component "Clang Toolchain Authority" "ClangToolchainDiscoverer verifies the explicitly configured provider. CReadToolchainSession can retain discovery evidence while the executables and native inputs remain current." "Kotlin/JVM"
                cNavigation = component "Compiler Navigation" "CLanguageRegistration admits typed snapshot reads. CCompilerReadQueries obtains declaration families and CSavedCompilerPositionQuery binds the saved cursor request." "Kotlin/JVM"
                cPlanning = component "Managed C Refactoring Plans" "CRefactoringFacade uses registered capabilities to select a planner and retain a diagnostic gate for the resulting plan." "Kotlin/JVM"
                cNative = component "Clang Evaluation" "CFunctionFactsService, ClangdSemanticClient, CCompilerDiagnostics and CFormatter acquire compiler facts, navigation, diagnostics and formatting evidence." "Kotlin/JVM and native child processes"
            }
            typeScriptAdapter = container "TypeScript and JavaScript Semantic Adapter" "Binds compiler-backed project, navigation and diagnostics evidence and prepares normalized proposals for the supported managed operations." "Kotlin/JVM library (modules/refactorkit-typescript)" {
                tags "Runtime Building Block"
            }
            jvmComposition = container "Shared JVM Semantic Composition" "Composes exact K2/JDT and bounded annotation-processing-free ECJ/K2 evidence for bidirectional public type/member rename and bounded Kotlin package-move plans without coupling core to either adapter." "Kotlin/JVM library (modules/refactorkit-jvm)" {
                tags "Runtime Building Block"
            }
            webImporter = container "External Java Class Importer" "Preview-only external source assimilation for Java classes: strips Markdown fences, detects license/provenance, validates package names, detects/splits public types, rewrites packages, organizes imports, refuses conflicts, and emits PatchPlans." "Kotlin/JVM library (modules/refactorkit-web-importer)" {
                tags "Runtime Building Block"
            }
            treeSitterFoundation = container "Multi-language Structural Foundation" "Native Tree-sitter grammar bindings and a structural fallback for outline, search and local rename. ExternalLspAdapter owns bounded language-server sessions, source overlays and normalized protocol proposals for configured providers." "Kotlin/JVM library (modules/refactorkit-tree-sitter)" {
                tags "Runtime Building Block"
            }
            testkit = container "Test Harness" "Golden test loader/runner and agent simulation support for preview/apply/rollback and refusal scenarios across Java and importer workflows." "Kotlin/JVM library (modules/refactorkit-testkit)" {
                tags "Test Building Block"
            }
            transactionLog = container "Transaction Log Store" "Rollback metadata written under .refactorkit/transactions for applied patch plans and recipes." "Local file storage" {
                tags "Data Store"
            }
        }

        developer -> cli "Runs refactoring, scan, diagnostics, recipe, patch, import, packaging, and test commands" "Shell"
        developer -> hostJvmApp "Can embed RefactorKit as a library" "JVM API"
        editorUser -> ide "Requests editor-native navigation, diagnostics, and refactorings" "Editor UI"
        automation -> cli "Runs deterministic scans, diagnostics, golden tests, recipes, and smoke tests" "Shell / CI job"
        ide -> lsp "Uses editor integration" "LSP over stdio"
        ide -> daemon "Discovers capabilities, reads saved semantic results, and reviews managed transactions" "JSON-RPC over stdio"
        localAgent -> mcp "Uses deterministic tools, resources, and prompts" "MCP / JSON-RPC over stdio"
        hostJvmApp -> embeddedRuntime "Calls in-process APIs" "Kotlin/JVM API"

        cli -> core "Creates snapshots, renders previews, applies/rolls back PatchPlans, and writes transactions" "In-process calls"
        cli -> daemon "Reuses the in-process session for C saved queries and managed previews" "Kotlin/JVM calls"
        cli -> javaAdapter "Runs Java scan, symbols, references, diagnostics, and Java refactoring commands" "In-process calls"
        cli -> kotlinAdapter "Configures explicit Kotlin toolchain and requests diagnostics, navigation, and bounded mutation previews" "In-process orchestration + external K2 worker"
        cli -> typeScriptAdapter "Configures the explicit TypeScript provider for supported semantic commands" "In-process calls"
        cli -> jvmComposition "Requests mixed Java/Kotlin public rename previews with explicit public-API risk acceptance" "In-process calls"
        cli -> webImporter "Runs external Java class import preview workflows" "In-process calls"
        cli -> treeSitterFoundation "Runs outline, structural search, and local-rename commands" "In-process calls"
        cli -> testkit "Runs golden tests" "In-process calls"
        cli -> buildToolchain "Builds self-contained CLI runtime and may run build/test smoke checks" "Gradle / jlink / shell"

        daemon -> core "Inspects recovery state without writes; explicitly recovers, previews, applies, and rolls back managed plans" "In-process calls"
        daemon -> javaAdapter "Delegates Java scans, symbol queries, diagnostics, and refactoring previews" "In-process calls"
        daemon -> kotlinAdapter "Manages Kotlin read lease, snapshot and compiler worker" "In-process orchestration + external K2 worker"
        daemon -> jvmComposition "Composes K2/JDT evidence for mixed-language managed previews" "In-process calls"
        daemon -> cAdapter "Binds saved C navigation and review requests to the configured native provider" "In-process calls"
        daemon -> typeScriptAdapter "Owns the semantic session and requests saved or overlay reads and managed proposals" "In-process calls"
        daemon -> treeSitterFoundation "Scans saved non-Java source and configuration inputs for project snapshots" "In-process calls"
        daemon -> webImporter "Previews external Java imports with provenance and license warnings" "In-process calls"

        lsp -> core "Maps LSP workspace edits, commands, and diagnostics to patch-oriented models" "In-process calls"
        lsp -> javaAdapter "Delegates Java navigation, references, rename, code actions, symbols, semantic tokens, and diagnostics" "In-process calls"
        lsp -> kotlinAdapter "Reports Kotlin capability/refusal metadata without claiming LSP ownership" "In-process calls"
        lsp -> jvmComposition "Selects an operation-owned diagnostics gate for retained plans before apply" "In-process calls"
        lsp -> cAdapter "Requests compiler navigation and C managed plans through the explicit C commands" "In-process calls"
        lsp -> typeScriptAdapter "Uses TypeScript and JavaScript capability descriptors" "In-process calls"
        lsp -> treeSitterFoundation "Projects syntax-level outlines for supported document views" "In-process calls"

        mcp -> core "Generates project resources, focused context, previews, applies, and rollbacks" "In-process calls"
        mcp -> javaAdapter "Delegates project scan, symbols, definitions, references, diagnostics, and Java refactorings" "In-process calls"
        mcp -> kotlinAdapter "Configures and queries compiler-backed Kotlin diagnostics and symbols" "In-process orchestration + external K2 worker"
        mcp -> jvmComposition "Composes K2/JDT evidence for mixed-language managed previews" "In-process calls"
        mcp -> webImporter "Delegates import_external_java_class preview workflows" "In-process calls"
        mcp -> cAdapter "Requests saved symbol reads and managed C proposals" "In-process calls"
        mcp -> typeScriptAdapter "Requests compiler-backed symbol reads and supported managed previews" "In-process calls"
        mcp -> treeSitterFoundation "Scans saved non-Java inputs for project and context tools" "In-process calls"

        embeddedRuntime -> core "Uses language-independent patch, model, diagnostics, and transaction APIs" "In-process calls"
        embeddedRuntime -> javaAdapter "Uses Java intelligence and refactoring planners when Java support is enabled" "In-process calls"
        embeddedRuntime -> kotlinAdapter "Can inspect Kotlin capability/refusal metadata" "In-process calls"
        embeddedRuntime -> cAdapter "Uses saved compiler reads and the C managed refactoring facade" "In-process calls"
        embeddedRuntime -> webImporter "Can preview external Java class imports" "In-process calls"
        embeddedRuntime -> treeSitterFoundation "Can use structural multi-language outline/search/local rename" "In-process calls"

        javaAdapter -> core "Builds SymbolIndex, diagnostics, and PatchPlan objects through core contracts" "Kotlin/JVM API"
        javaAdapter -> javaPlatformSignatures "Consumes exact release platform signatures as semantic evidence" "Hash-attested reads"
        kotlinAdapter -> core "Uses immutable overlays/process manager and returns compiler diagnostics, durable declarations/usages and normalized proposals" "Kotlin/JVM API"
        cAdapter -> core "Uses snapshot, capability registry, process lifecycle, diagnostics and patch contracts" "Kotlin/JVM API"
        cAdapter -> clangToolchain "Acquires evidence from explicitly configured native tools" "Owned native processes"
        typeScriptAdapter -> core "Uses snapshot, diagnostic, normalized proposal and process contracts" "Kotlin/JVM API"
        typeScriptAdapter -> treeSitterFoundation "Uses structural adapters where the supported operation calls for structural evidence" "Kotlin/JVM API"
        typeScriptAdapter -> typeScriptToolchain "Uses bounded compiler and language-server processes" "Local protocol and process I/O"

        daemon -> cNavigation "Submits saved snapshot queries, including the opt-in paired cursor reads" "Kotlin/JVM API"
        daemon -> cPlanning "Retains the plan and diagnostic gate for managed Apply" "Kotlin/JVM API"
        lsp -> cNavigation "Resolves compiler-bound definitions and references" "Kotlin/JVM API"
        lsp -> cPlanning "Previews explicit managed C commands" "Kotlin/JVM API"
        mcp -> cNavigation "Resolves saved declarations and references" "Kotlin/JVM API"
        mcp -> cPlanning "Previews requested managed operations" "Kotlin/JVM API"
        embeddedRuntime -> cPlanning "Uses the facade for preview and the core engine for authorized apply" "Kotlin/JVM API"
        cNavigation -> cInputs "Binds facts to saved source and compilation context" "Kotlin/JVM calls"
        cNavigation -> cTools "Uses the request toolchain and verifies its currency" "Kotlin/JVM calls"
        cNavigation -> cNative "Acquires compiler declaration and reference evidence" "Kotlin/JVM calls"
        cPlanning -> cInputs "Proves source, build and configuration authority for a proposed edit" "Kotlin/JVM calls"
        cPlanning -> cNative "Uses compiler diagnostics and operation-specific evidence" "Kotlin/JVM calls"
        cNavigation -> core "Binds read-only capabilities and immutable snapshot inputs" "Kotlin/JVM API"
        cPlanning -> core "Admits the registered capability and delegates writes to PatchEngine after approval" "Kotlin/JVM API"
        cNative -> core "Uses the external semantic process manager and cancellation token" "Kotlin/JVM API"
        cNative -> clangToolchain "Runs the owned compiler, navigation or formatting process" "Native process I/O"
        cTools -> clangToolchain "Verifies native executables and resource evidence" "Local reads and bounded probes"
        jvmComposition -> core "Produces normalized mixed-language PatchPlans and typed refusals" "Kotlin/JVM API"
        jvmComposition -> kotlinAdapter "Consumes exact K2 declaration, internal/external usage, diagnostics and hash-bound ephemeral class-file evidence" "Kotlin/JVM API"
        jvmComposition -> javaAdapter "Consumes exact JDT binding uses and diagnostics" "Kotlin/JVM API"
        webImporter -> core "Creates preview PatchPlans and file creation edits" "Kotlin/JVM API"
        webImporter -> javaAdapter "Reuses Java package/import parsing and source-root knowledge" "Kotlin/JVM API"
        testkit -> cAdapter "Executes C golden previews, compiler checks and exact rollback cases" "In-process calls"
        treeSitterFoundation -> core "Produces ProjectSnapshot, outline symbols, and local-rename PatchPlans" "Kotlin/JVM API"
        treeSitterFoundation -> externalLanguageServers "Can launch optional language servers for future LSP-backed language support" "LSP over stdio"
        testkit -> core "Applies, rolls back, and compares patch plans in tests" "Kotlin/JVM API"
        testkit -> javaAdapter "Runs Java refactoring golden and simulation scenarios" "Kotlin/JVM API"
        testkit -> webImporter "Runs external import simulation scenarios" "Kotlin/JVM API"

        core -> targetWorkspace "Scans files, computes snapshot hashes, previews edits, applies workspace edits, and restores rollback metadata" "Local filesystem"
        core -> transactionLog "Writes and reads transaction metadata" "Local filesystem"
        javaAdapter -> targetWorkspace "Reads declared reactor root and source-set evidence without build execution" "Credential-free, confined filesystem reads"
        webImporter -> targetWorkspace "Checks target source roots, existing files, and naming conflicts before creating import previews" "Local filesystem"
        treeSitterFoundation -> targetWorkspace "Scans supported language files and plans local renames" "Local filesystem"
        transactionLog -> targetWorkspace "Stores rollback metadata inside the workspace" "Local filesystem"
        kotlinAdapter -> buildToolchain "Executes the explicitly supplied hash-bound JDK/K2 compiler in a bounded external process for read-only diagnostics and regular-class symbols" "External Java process"
        cli -> externalCodeSources "Accepts file, URL, clipboard, snippet, or LLM-provided Java source for import preview" "User-provided source"
        mcp -> externalCodeSources "Accepts agent-provided Java source for import preview" "MCP tool input"

        deploymentEnvironment "Workstation" {
            developerWorkstation = deploymentNode "Developer Workstation" "Local Linux, macOS, or Windows machine hosting the workspace and RefactorKit processes." "OS host" {
                deploymentNode "User Runtime" "Isolated stdio processes launched by user shell, IDE, or agent harness." "Process boundary" {
                    containerInstance cli
                    containerInstance daemon
                    containerInstance lsp
                    containerInstance mcp
                }
                deploymentNode "Workspace Storage" "Local filesystem owning user source files and transaction rollback journals." "Filesystem" {
                    softwareSystemInstance targetWorkspace
                    containerInstance transactionLog
                }
                deploymentNode "Explicit External Toolchains" "Caller-selected JDK, Maven/Gradle, TypeScript, and Clang installations." "Local toolchains" {
                    softwareSystemInstance buildToolchain
                    softwareSystemInstance clangToolchain
                    softwareSystemInstance typeScriptToolchain
                }
            }
        }
    }

    views {
        systemContext refactorKit "SystemContext" {
            include developer editorUser automation ide localAgent hostJvmApp targetWorkspace buildToolchain externalCodeSources externalLanguageServers clangToolchain typeScriptToolchain refactorKit
            autolayout lr
        }

        container refactorKit "ContainerAndBuildingBlockView" {
            include *
            autolayout lr
        }

        component cAdapter "CAdapterComponents" "Saved C authority, compiler evidence and managed preview boundaries." {
            include cInputs cTools cNavigation cPlanning cNative daemon lsp mcp embeddedRuntime core clangToolchain
            autolayout lr
        }

        dynamic refactorKit "PreviewApplyRollbackRuntime" "Reviewed refactoring lifecycle: preview, explicit Apply, transaction journal, and guarded rollback." {
            ide -> daemon "1. Request refactoring preview (snapshot / overlay bound)"
            daemon -> javaAdapter "2. Compute semantic plan & diagnostics"
            javaAdapter -> core "3. Emit immutable PatchPlan with exact revision hashes"
            daemon -> ide "4. Return preview diff & eligibility gates"
            ide -> daemon "5. Apply reviewed plan after explicit user approval"
            daemon -> core "6. Recheck exact file hashes & stage atomic writes"
            core -> transactionLog "7. Record rollback metadata"
            core -> targetWorkspace "8. Commit verified file edits"
            autolayout lr
        }

        deployment refactorKit "Workstation" "DeveloperWorkstationDeployment" "Local workstation deployment of CLI, daemon, LSP, MCP, workspace storage, and explicit external toolchains." {
            include *
            autolayout lr
        }

        styles {
            element "Person" {
                shape Person
                background #08427b
                color #ffffff
            }
            element "Software System" {
                background #1168bd
                color #ffffff
            }
            element "External System" {
                background #999999
                color #ffffff
            }
            element "Container" {
                background #438dd5
                color #ffffff
            }
            element "Runtime Building Block" {
                background #85bbf0
                color #000000
            }
            element "Test Building Block" {
                background #f4b183
                color #000000
            }
            element "Data Store" {
                shape Cylinder
                background #f5da81
                color #000000
            }
        }
    }

    configuration {
        scope softwaresystem
    }
}
