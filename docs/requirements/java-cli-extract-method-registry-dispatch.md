# Java CLI extract-method registry dispatch

Authority: [the executable feature](../../features/java-cli-extract-method-registry-dispatch.feature)
owns `REQ-JAVA-CLI-EXTRACT-METHOD-REGISTRY-DISPATCH-001#cli-extract-method-preview-uses-the-registered-stable-managed-capability`.
[ARC42](../arc42/appendix-requirements.adoc) owns the integrated architecture and
qualification state.

The public `extract-method` command consults the registered Java capability before
returning a preview. The existing no-argument, private-void lexical compatibility
shape remains available only when the registry refuses that adapter plan because
its evidence does not meet the declared compiler-backed authority. Only the
qualified lexical preview may cross that compatibility seam. The Story checks the
public CLI output and confirms preview does not change workspace bytes.

This slice does not change extract-method eligibility, managed Apply behavior, or
the daemon, LSP, MCP, and library surfaces. Broader cross-surface service
consolidation remains part of the active architecture work.
