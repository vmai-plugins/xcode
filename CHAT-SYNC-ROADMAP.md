# Chat backup and sync — engineering roadmap

Proposals, not implemented features. A = Android, H = Hub, O = operations. Complexity: L = substantial subsystem, XL = coordinated protocol, migration or recovery work. Each checkbox includes its acceptance test. Hub capabilities need verification before API changes.

## P0 — protect existing history

- [x] 01 A/L — Strict snapshot validation and partial reports. Reject missing messages, identities, roles or ordering rather than inventing defaults. One malformed chat among ten leaves nine usable and one explicitly pending.
- [ ] 02 A/L — Atomic restore and repair. Validate then commit a conversation, messages and checkpoint together. Kill mid-import; retry must restore all messages even when timestamps match.
- [ ] 03 A/L — Project-independent restore. Stage unresolved project references without creating a fake project; a fresh device can read history before linking the workspace. Confirm deletion scope before project cascade.
- [ ] 04 A+H/XL — Account and Hub isolation. Partition data and work by account and destination. Switch accounts during upload; no old data reaches the new account. Quarantine unowned legacy rows until linked.
- [ ] 05 A+H/XL — Durable upload queue. Commit edits and pending operations together, retry through WorkManager, acknowledge only the submitted version. Drop a response and reboot; one logical change survives exactly once.
- [ ] 06 A+H/XL — Versioned deletion. Retain deletion records and require stale clients to refresh after retention expires. Reconnect an offline tablet; deleted chats stay deleted and divergent edits remain recoverable separately.
- [ ] 07 A+H/L — Safe migration. Negotiate capabilities and preserve unsent changes on legacy servers. Upgrade a populated database without losing messages or silently uploading local-only chats.

## P1 — multi-device continuity

- [ ] 08 A+H/XL — Revision-based merge. Preserve independent replies as branches with stable message IDs and parent links. Two offline devices append at the same sequence number; both converge despite clock skew.
- [ ] 09 A+H/XL — Incremental sync. Batch changes with resumable cursors. Interrupt page two and retry; no skipped or duplicated messages. One new reply does not resend the transcript.
- [ ] 10 A+H/L — Progressive setup. Restore the index first and prioritize the opened chat. Test 10,000 conversations; opening one does not wait for all bodies. Measure time to first readable chat, memory and bytes.
- [ ] 11 A+H/XL — Streaming recovery. Distinguish partial output from finalized turns. Interrupt generation; another device sees interrupted status, not a completed answer or automatic rerun.
- [ ] 12 A+H/XL — Read-only agent history. Preserve approved-for-sync tool summaries, task links and diff references. Restore on a second device; no credentials, execution permissions or pending commands transfer. Validate workspace before resume.
- [ ] 13 A+H/L — Integrity checks and targeted repair. Compare per-chat manifests; repair a missing middle message without replacing unsent local edits.
- [ ] 14 A/L — Sync center. Show local-only, queued, acknowledged, partial and blocked states separately from backup status. Expired authentication pauses retries and offers sign-in without clearing work.
- [ ] 15 A+H/L — Privacy controls. Define local-only and temporary chat policy before queueing. Inspect outgoing sync and diagnostic payloads; excluded content never appears. Explain AI provider transmission separately.

## P1 — independent recovery, parallel to client work

- [ ] 16 H+O/XL — Encrypted independent snapshots with separate credentials. Restore into an isolated environment after simulated primary loss; verify counts and checksums, record actual recovery time and data loss window.
- [ ] 17 A+H+O/XL — Selective point-in-time restore. Preview differences and recover one chat as a copy without rolling back unrelated history. Enforce account authorization and deletion retention.

## P2 — advanced controls

- [ ] 18 A+H/XL — Optional end-to-end encrypted vault. Design key recovery, rotation, device revocation and metadata disclosure before rollout. Verify new-device recovery and denial of future keys to revoked devices.
- [ ] 19 A+H/L — Remote-change notifications with cursor catch-up. Drop all notifications; foreground refresh still converges. No chat content in push payloads.
- [ ] 20 A/L — Adaptive scheduling. Respect metered network and battery preferences while prioritizing user-requested restores. Verify deferred work resumes when constraints clear.

Start with 01–03 and failure-injection tests. In parallel verify Hub ownership, revisions, idempotency, deletion, retention and recovery support. Do not enable automatic bulk upload before 04, 07 and 15. Do not label history backed up solely on a successful sync.
