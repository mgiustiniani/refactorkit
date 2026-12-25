# Java CLI change-signature registry dispatch

Authority: [the executable feature](../../features/java-cli-change-signature-registry-dispatch.feature)
owns `REQ-JAVA-CLI-CHANGE-SIGNATURE-REGISTRY-DISPATCH-001#cli-change-signature-preview-uses-the-matching-registered-stable-managed-capability`.
[ARC42](../arc42/appendix-requirements.adoc) owns the integrated architecture and
qualification state.

The public Java `change-signature` command has five registered operation
capabilities. The CLI must preserve its existing operation names, aliases,
argument handling and preview output while dispatching each operation through
the corresponding `LanguageAdapterRegistry` capability. Preview remains
read-only. Existing approval and managed mutation semantics are outside this
dispatch qualification.
