# RefactorKit

[![CI](https://github.com/mgiustiniani/refactorkit/actions/workflows/ci.yml/badge.svg)](.github/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue)](LICENSE)

Independent, multilingual **code intelligence and deterministic refactoring
engine** for the Paranoid developer tools suite. Replaces fragile text edits
with capability-qualified semantic analysis, previewable patch plans, and
rollbackable transactions across CLI, daemon, LSP, MCP, and JVM library
surfaces.

> **Status:** `v0.7.0` published; `v0.8.0` focuses on C11/C17 qualification on
> Linux x86-64. Always query advertised capabilities before invoking an
> operation — unsupported shapes fail closed with typed refusals.

## Features

- **Safe transactions** — immutable `PatchPlan`, preview-before-apply, revision checks, atomic staging, and journaled rollback.
- **Multilingual adapters** — Java (widest qualified catalog), Kotlin, TypeScript/JavaScript, and bounded C11/C17 (Clang + `compile_commands.json`).
- **Multiple integration surfaces** — library, self-contained CLI (`jlink`), NDJSON daemon, LSP server, and MCP server for AI agents.
- **Build-model awareness** — consumes authoritative Maven/Gradle project context without embedding editor UI concerns.
- **Honest qualification** — explicit capability discovery and typed refusals instead of guessed edits.

## Quick Start

### Prerequisites

- JDK 21 (for building from source; packaged CLI ships its own `jlink` runtime)
- Language toolchains as required by the target workspace (Maven/Gradle, Clang for C, TypeScript)

### Build & Verify

```sh
./gradlew check
./gradlew :refactorkit-cli:installDist
refactorkit --version
```

## Documentation

- **[User Manual](docs/usermanual/index.adoc)** — installation, CLI/daemon/LSP/MCP workflows, and troubleshooting.
- **[Architecture (arc42)](docs/arc42/arc42-template.adoc)** — modular AsciiDoc architecture documentation, C4 views, ADRs, quality requirements, risks, glossary, and appendices (executable requirements, release plans, API schemas, specs, and legacy baseline chapters).

## Contributing

Follow the repository rules in [AGENTS.md](AGENTS.md) and review
[CHANGELOG.md](CHANGELOG.md) for current release boundaries.

## License

MIT — see [LICENSE](LICENSE).
