# X-Codes MCP Connector Audit

## Fixed in this pass

- [x] Restored `McpConnector` to the real `McpManager` implementation. Configuration, connection tests, and disconnect had been hard-disabled and always returned failures or misleading success.
- [x] Re-enabled the `core:ai` dependency from `core:connectors`, which the adapter requires.
- [x] Connection status now reports a configured MCP server as disconnected until a connection test succeeds; saving settings no longer falsely marks a server connected.
- [x] MCP API keys are no longer written to preferences in plaintext when secure credential storage fails. Save now returns an error instead.
- [x] Reconfiguring a server without entering a new key preserves its existing secure credential reference.

## Findings and follow-up checklist

- [ ] **Protocol compatibility:** `McpClient` sends `tools/list`, `tools/call`, and resource methods directly. It does not negotiate the MCP `initialize` lifecycle or send the negotiated protocol version. Some servers will reject these requests. Add handshake support while retaining compatibility with the app's WordPress/custom JSON-RPC endpoints.
- [x] **Dead session state removed:** the unused `McpClient.sessionIds` map and its ineffective header lookup are gone. Response metadata is not exposed by `VmHttpClient`, so stateful session support remains unavailable.
- [x] **SSE option removed from new configuration:** requests were POSTed as JSON-RPC and the legacy SSE GET/endpoint-event/message-endpoint flow was not implemented. New configurations no longer present SSE as a supported type; older saved SSE entries still require migration or implementation.
- [ ] **Server management UI:** the generic connector form does not expose the configured server list or a server ID for editing, and disconnect disables every enabled MCP server. `McpManager.removeServer` has no caller. Add per-server edit, enable/disable, and remove controls before treating lifecycle management as complete.
- [ ] **Saved values and secret UX:** `Connector.currentFieldValues()` is not used by the detail screen. Existing endpoint/name/protocol values are not prefilled for editing, and the optional API key field cannot distinguish “keep existing key” from “clear key.”
- [ ] **Runtime interoperability:** test against representative stateless Streamable HTTP, stateful Streamable HTTP, WordPress bridge, and legacy SSE servers. No endpoint credentials or live servers are available in this workspace, so this remains unverified.

## Verification

- [x] `:core:connectors:compileDebugKotlin` — passed after recovering the malformed AI agent-loop source that had been blocking the connector dependency.
- [ ] Device/server interoperability and credential-store failure behavior — not run; requires an Android device and configured test server.

## Scope notes

This checklist covers the MCP connector and transport paths in `core:connectors`, `core:ai`, and `feature:connectors`. The workspace contains unrelated pre-existing changes; this pass does not claim a whole-repository audit.

The AI agent-loop recovery was limited to the malformed tracked file and its orphan helper, because the compiler could not build `core:ai` (an MCP connector dependency) otherwise. Other unrelated workspace edits were left untouched.
