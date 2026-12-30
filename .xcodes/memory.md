# X-Codes Project Memory
- **[architecture | 2026-12-30T05:03:27.304446Z]** Critical Bug: SSH Keepalive configuration order is wrong in DefaultSshConnectionManager. It calls connect() before configureKeepAlive(), which prevents the keepalive thread from starting. Found in DefaultSshConnectionManager.kt lines 177-190.
