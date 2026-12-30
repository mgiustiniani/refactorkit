pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "refactorkit"

include(
    ":modules:refactorkit-core",
    ":modules:refactorkit-java",
    ":modules:refactorkit-cli",
    ":modules:refactorkit-daemon",
    ":modules:refactorkit-lsp",
    ":modules:refactorkit-mcp",
    ":modules:refactorkit-web-importer",
    ":modules:refactorkit-web",
    ":modules:refactorkit-enterprise",
    ":modules:refactorkit-tree-sitter",
    ":modules:refactorkit-typescript",
    ":modules:refactorkit-c",
    ":modules:refactorkit-cpp",
    ":modules:refactorkit-python",
    ":modules:refactorkit-go",
    ":modules:refactorkit-scala",
    ":modules:refactorkit-swift",
    ":modules:refactorkit-groovy",
    ":modules:refactorkit-csharp",
    ":modules:refactorkit-clojure",
    ":modules:refactorkit-rust",
    ":modules:refactorkit-kotlin",
    ":modules:refactorkit-jvm",
    ":modules:refactorkit-testkit",
)
