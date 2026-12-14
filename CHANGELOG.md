# Changelog

## 0.1.0 (2026-12-13)

First public release, extracted from a privately maintained project (remote-control APK 27 line).

- Companion app: always-on standby, accessibility UI query/actions, window screenshots, app scope,
  optional Shizuku backend, file send/receive, shared-storage file access, remote wake, PIN unlock
  and lock, verified self-update with optional background install.
- Relay: standard-library Python server with operator/device roles, hashed tokens, plan/apply/result
  receipts, revocation persistence and content-free audit log.
- Operator CLI with pinned client binding (`bind-client.py`, `launch.py`, `rtime-phone`).
- Changes from the private source: relay URL, photo endpoint and update source are no longer
  hard-coded; build tool paths must be given explicitly; the first build generates a signing key;
  the recording, health and location features, internal design notes and device logs are removed.
