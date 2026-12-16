# X-Codes MCP Connector Audit

## Verified in source

- The Android client supports the stateless MCP `2026-07-28` request format and falls back to the `2025-11-25` `initialize` lifecycle for older servers.
- Streamable HTTP discovery results are cached briefly per endpoint, and requests use JSON-RPC over HTTPS by default.
- MCP bearer credentials are stored through the secure credential store; editing a server without entering a replacement key retains the existing credential reference.
- Server management provides per-server enable/disable, connection test, edit, and remove actions.
- Connection status is `CONNECTED` only when every enabled server passes the test. Partial failures remain visible as an error state.
- Tool responses marked `isError: true` are now returned as failures instead of being presented to the agent as successful output.
- Explicit `http://` URLs are retained for private/local targets; remote HTTP endpoints are upgraded to HTTPS. Host checks parse the URL host so lookalike names such as `localhost.attacker.example` do not get the local cleartext exception.

## Remaining limits

- No live MCP endpoint is configured in this workspace, so interoperability with third-party servers has not been exercised on a device.
- The Android client supports HTTP transports; local stdio process spawning is outside the mobile app's runtime model.
- Server OAuth discovery/consent flows and arbitrary custom authentication headers are not implemented; the connector accepts bearer credentials.
- Removal has no confirmation dialog yet, and a removed server's remote side is not changed.
- MCP tool safety still depends on the agent's permission mode. Tool descriptions and annotations from untrusted servers must be treated as untrusted data.

## Chat and Google account sync

- Conversation transcripts are stored in each phone's local Room database.
- The current cross-device path is VM Project Hub: the app uploads through `/chats/sync` and fetches `/chats` plus `/chats/{id}`. It needs a valid Hub session on both phones and those endpoints on the deployed companion plugin.
- Google Drive authorization currently covers Drive and Sheets together, but chat transcripts are not written to Drive by this implementation.
- The X-Brain WordPress plugin source and its deployed REST implementation are not present in this checkout. The companion API cannot be audited or upgraded from this workspace.
