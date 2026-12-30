# X-Codes Project Memory
- **[architecture | 2026-12-30T05:03:27.304446Z]** Critical Bug: SSH Keepalive configuration order is wrong in DefaultSshConnectionManager. It calls connect() before configureKeepAlive(), which prevents the keepalive thread from starting. Found in DefaultSshConnectionManager.kt lines 177-190.
- **[architecture | 2026-12-30T05:03:53.609485Z]** God Class: AgentChatViewModel.kt is 92KB and handles too many responsibilities (GitHub, SSH, Git, UI, Execution). Needs decomposition into focused Coordinators/UseCases.
- **[architecture | 2026-12-30T05:04:26.662831Z]** Optimization Opportunity: EditorScreen.kt uses BasicTextField with manual Regex highlighting instead of the specified SoraEditor. SoraEditor would provide better performance, TextMate support, and future LSP integration.
- **[architecture | 2026-12-30T05:04:42.061868Z]** Security Leak: VmProjectHubClient.kt appends the Hub API key to URL query parameters in addition to headers, exposing it in server logs.
