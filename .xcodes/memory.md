# X-Codes Project Memory
- **[architecture | 2026-12-30T05:03:27.304446Z]** Critical Bug: SSH Keepalive configuration order is wrong in DefaultSshConnectionManager. It calls connect() before configureKeepAlive(), which prevents the keepalive thread from starting. Found in DefaultSshConnectionManager.kt lines 177-190.
- **[architecture | 2026-12-30T05:03:53.609485Z]** God Class: AgentChatViewModel.kt is 92KB and handles too many responsibilities (GitHub, SSH, Git, UI, Execution). Needs decomposition into focused Coordinators/UseCases.
