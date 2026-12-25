# Java daemon and MCP rename registry dispatch

## Requirement

Daemon and MCP Java `renameClass` and `renameMember` requests must use their
registered stable compiler-evidence capabilities before retaining a plan. The
existing lexical fallback remains available only through the established
evidence-insufficient compatibility rule; unrelated refusals must not fall
through to lexical planning. Request payloads and managed mutation behavior
remain unchanged.

## Qualification scope

The associated Story uses a source-built Maven fixture to qualify the nested
class and member rename paths on both daemon and MCP, including managed Apply,
post-Apply diagnostics, reference updates, and exact path/byte restoration on
rollback. It does not claim that every rename shape, lexical fallback, package,
transport, or language surface is newly qualified.

See the central [ARC42 entry](../arc42/appendix-requirements.adoc#java-daemon-mcp-rename-registry-dispatch-2026-12-13)
and the hash-bound receipt in
`.refactorkit/runs/strategic-realignment/integration/`.
