# Cross-device chat sync and Google Workspace audit

## Why chats differed

- Chat transcripts are stored in a phone-local Room database. A Google account sign-in does not mirror that database automatically.
- X-Codes uses VM Project Hub endpoints (`/chats/sync`, `/chats`, and `/chats/{id}`) for cross-device chat sync. The Hub user session from **Sign in with Google** is the credential for that path.
- **Connect Google Drive & Sheets** is a separate OAuth grant. It authorizes Drive/Sheets operations, but this app currently does not store chat transcripts in Drive.
- The app previously discarded the `VmResult` from outbound chat uploads because its cloud hook returned `Unit`; HTTP/API failures therefore looked like no sync. Upload failures now go to the diagnostics log, and opening/refreshing Chats now pulls Hub history and uploads the local conversations so missed/offline uploads can recover. Failures from either direction are displayed in the Chats screen.
- The backend/plugin implementation for those Hub chat endpoints is not in this checkout. The `backend_extracted` folder is a Laravel backend and contains no X-Codes WordPress plugin or matching chat-sync routes, so server-side account scoping and endpoint behavior remain unverified.

## Google Drive and Sheets

- X-Codes already has one Google Workspace OAuth flow whose consent request includes Drive and Sheets scopes. The refresh token is stored in the device secure credential store.
- OAuth credentials are device-local. Each phone must grant Drive/Sheets access to the same Google account once before that phone can use those APIs.
- Workspace OAuth no longer marks X-Codes signed in or overwrites the app profile; VM Project Hub account sign-in remains a separate flow.
- The Android connector no longer invites users to paste short-lived bearer tokens; it directs them to the single sign-in flow.
- The screenshot's service-account JSON field belongs to the separate X-Brain WordPress admin UI. That plugin source is not present here, so its UI and server-side Google credential handling cannot be redesigned in this repo.

## X-Brain plugin work still needed

- Replace the service-account JSON form with per-user Google OAuth authorization-code flow and a single Drive + Sheets consent.
- Store refresh credentials encrypted and scoped to the authenticated WordPress user; do not treat an administrator service account as each user's Google identity.
- Define and implement a chat backup/sync API with conflict handling, deletion tombstones, incremental uploads, and explicit user opt-in. Drive and Sheets authentication alone is not a chat-sync implementation.
- Verify Hub chat endpoints authenticate both devices as the same user and return the same account's conversations.
- Add truthful connector health, reconnect, and permission-scope status; test Drive and Sheets separately after consent.
