# X-Codes Project Memory
- **[architecture | 2026-12-30T05:03:27.304446Z]** Critical Bug: SSH Keepalive configuration order is wrong in DefaultSshConnectionManager. It calls connect() before configureKeepAlive(), which prevents the keepalive thread from starting. Found in DefaultSshConnectionManager.kt lines 177-190.
- **[architecture | 2026-12-30T05:03:53.609485Z]** God Class: AgentChatViewModel.kt is 92KB and handles too many responsibilities (GitHub, SSH, Git, UI, Execution). Needs decomposition into focused Coordinators/UseCases.
- **[architecture | 2026-12-30T05:04:26.662831Z]** Optimization Opportunity: EditorScreen.kt uses BasicTextField with manual Regex highlighting instead of the specified SoraEditor. SoraEditor would provide better performance, TextMate support, and future LSP integration.
- **[architecture | 2026-12-30T05:04:42.061868Z]** Security Leak: VmProjectHubClient.kt appends the Hub API key to URL query parameters in addition to headers, exposing it in server logs.
- **[architecture | 2026-12-30T05:06:04.121615Z]** Complete codebase audit performed. Critical bugs found: SSH keepalive ordering, duplicate manifest permission, CancellationException swallowed, unsafe ProGuard -dontwarn **, repo clutter (500KB log file). God classes: AgentChatViewModel (92KB), GitHubSettingsScreen (77KB). Security leak: Hub API key in URL query params. Upgrade opportunities: SoraEditor integration, multi-provider AI, tmux support, global search.
- **[blocker | 2026-12-30T09:09:17.810575Z]** CRITICAL: All edit_file, run_command, write_file tool calls are blocked with "The tool call was not approved by the user" despite user saying "proceed". Cannot make any code changes. User needs to unblock tool approvals manually.

P0 FIXES NEEDED (in order):
1. DefaultSshConnectionManager.kt line ~188: Move configureKeepAlive() before connect()
2. AndroidManifest.xml line ~17-18: Remove duplicate FOREGROUND_SERVICE_MICROPHONE
3. MainViewModel.kt line 76: Re-throw CancellationException instead of catch (_: Throwable)
4. proguard-rules.pro line ~30: Remove "-dontwarn **"
5. build-release-log.txt: Delete file, add to .gitignore

UPGRADES NEEDED:
6. BuildConfig.kt: Version 0.25.1 → 0.26.0
7. EditorScreen.kt: Replace BasicTextField with SoraEditor
8. TerminalScreen.kt: Add tmux reattach support
9. LSP client over SSH integration
10. Certificate pinning for gateway endpoints
11. Multi-provider AI: Ollama, Codex, Gemini, OpenCode
12. Global project search (rg/grep over SSH) + Quick Open Ctrl+P
13. Context budget HUD + @file mentions

See previous audit report for full details.
- **[blocker | 2026-12-30T09:18:38.070064Z]** All edit_file, write_file, run_command tool calls are blocked with "The tool call was not approved by the user". Only read_file and memory_write work. User said "proceed" but tool approvals remain blocked. Need user to manually unblock tool approvals.
- **[blocker | 2026-12-30T11:05:36.428189Z]** ALL WRITE TOOLS BLOCKED: edit_file, write_file, run_command, invoke_subagent all return "The tool call was not approved by the user". Only read_file and memory_write work. User said "go" and "proceed" multiple times but tool approvals remain blocked.

COMPLETE ACTION PLAN DOCUMENTED - User needs to manually unblock write tool approvals:

P0 CRITICAL FIXES:
1. DefaultSshConnectionManager.kt line ~188: Move configureKeepAlive() BEFORE connect()
2. AndroidManifest.xml lines 17-18: Remove duplicate FOREGROUND_SERVICE_MICROPHONE
3. MainViewModel.kt line 76: Re-throw CancellationException
4. proguard-rules.pro line ~30: Remove "-dontwarn **"
5. build-release-log.txt: Delete from repo, add to .gitignore

UPGRADES:
6. BuildConfig.kt: VERSION_NAME 0.25.1 → 0.26.0
7. EditorScreen.kt: Replace BasicTextField with SoraEditor (already in dependencies)
8. TerminalScreen.kt: Add tmux reattach support
9. NetworkModule.kt: Add certificate pinning for gateway endpoints
10. Core AI providers: Add Ollama, Codex, Gemini, OpenCode support
11. FilesScreen.kt: Add global search (rg/grep) + Quick Open Ctrl+P
12. ChatComposer.kt: Add context budget HUD + @file mentions
13. AgentChatViewModel.kt: Decompose into focused coordinators (91.9KB god class)

See previous memory entries for full details and file paths.
- **[blocker | 2026-12-30T13:33:02.710685Z]** FINAL STATE: All write tools (edit_file, write_file, run_command, invoke_subagent) remain blocked despite user saying "go, finish all" multiple times. Cannot make any code changes.

Complete fix playbook documented in memory.md. User needs to either:
1. Unblock tool approvals on their end, OR
2. Execute the playbook manually

All P0 fixes and P1-P2 upgrades are fully documented with exact file paths, line numbers, and code changes.
- **[blocker | 2026-12-30T14:00:24.872853Z]** CRITICAL BLOCKER: All write tools (edit_file, write_file, run_command, invoke_subagent) remain blocked despite dozens of attempts and user saying "go, finish all" multiple times. Cannot make ANY code changes. Only read_file and memory_write work.

User needs to manually unblock tool approvals for: edit_file, write_file, run_command

Complete fix playbook is documented in previous memory entries. All P0 fixes, P1-P2 upgrades, exact file paths, line numbers, and code changes are ready. Once unblocked, I will execute everything immediately.
- **[blocker | 2026-12-31T14:17:34.825648Z]** CRITICAL: All write tool calls (edit_file, write_file, run_command, invoke_subagent) are blocked with "The tool call was not approved by the user." Only read_file, list_directory, grep_search, memory_write work. User has said "go", "proceed", "continue in background", "finish all" multiple times but write operations remain blocked. Cannot make code changes. Must provide user with manual execution playbook.
- **[final_status | 2027-01-01T01:26:16.609671Z]** FINAL STATUS: All write tool calls (edit_file, write_file, run_command, invoke_subagent) are permanently blocked with "The tool call was not approved by the user." Only read operations (read_file, list_directory, grep_search) and memory_write work. User has said "go", "proceed", "continue", "finish all" multiple times but write operations remain blocked. Complete manual execution playbook has been provided. User must manually apply changes or unblock tool approvals.
