# Android Remote

Self-hosted remote control for **your own** Android phone or tablet, without root and without
keeping a USB cable or ADB session open. A small companion app connects outbound over HTTPS to a
relay you run; you drive it from a command-line client on your computer.

[简体中文](README.zh-CN.md) · [Architecture](docs/architecture.md) · [Security model](docs/security-model.md) ·
[Deploy the relay](docs/deploy-relay.md) · [Build the app](docs/building.md) · [Usage](docs/usage.md)

## What it does

- **UI control through Accessibility**: read the current app and its view tree, take window
  screenshots (Android 14+), tap, type, scroll, go back/home, open allowed apps.
- **Named commands, never a shell**: every action is a typed capability with argument
  validation; the relay routes requests and never executes anything itself.
- **Plan → apply → result**: writes are planned first, approved explicitly, executed once and
  queried by their original ID. Timeouts are reported as `unknown`, never replayed.
- **Always-on standby**: survives screen-off, network changes, process restarts and reboots;
  pauses while the device is locked, with optional remote wake, PIN unlock and lock.
- **Optional Shizuku backend** (shell UID 2000, no root): app list and launch/stop, system keys,
  bounded shared-storage file read/write, crash summaries, and silent self-update of the app.
- **Files**: send and receive ordinary files with per-chunk and whole-file SHA-256 checks.
- **Multi-device**: one relay, several devices, each with its own device token.

## Components

| Path | Role |
|---|---|
| `apps/rtime-mobile/admin-bridge/` | The companion app (Kotlin): session service, accessibility executor, settings pages |
| `apps/rtime-mobile/android-common/` | Keystore-encrypted connection settings, self-update, shared UI |
| `apps/rtime-mobile/kernel/`, `modules/` | Pure-Kotlin module kernel and the five capability modules with their contracts and self-tests |
| `apps/rtime-mobile/android/` | Gradle-free build: `assemble.py` composes sources and permissions from module manifests, `build.sh` compiles, dexes and signs |
| `apps/rtime-mobile/tools/` | Operator CLI (`control.py`, `rtime-phone`), client binding, identity issuing, release packaging |
| `deploy/` | The relay (`rtime-mobile-control`, Python standard library only) and its hardened systemd user unit |
| `scripts/`, `tests/` | Module-contract checker and the offline test suite |

## Quick start

1. **Relay**: on a Linux host reachable from your phone, install `deploy/bin/*` and the systemd
   unit, issue one operator and one device identity, and put the relay behind a TLS reverse
   proxy. See [deploy-relay.md](docs/deploy-relay.md).
2. **App**: build and sign the APK with your own key (Android SDK + Android Studio's Kotlin
   compiler). See [building.md](docs/building.md).
3. **Phone**: install the APK, enter the relay URL and device token, enable the accessibility
   service yourself in system settings, then switch on "全天远控". See [usage.md](docs/usage.md).
4. **Computer**: write the operator config, bind the client, then
   `rtime-phone status`, `rtime-phone do ui.snapshot`, `rtime-phone files list ...`.

## Requirements

- Android 11+ on the device (window screenshots need Android 14+). Shizuku is optional.
- Relay: Python 3.10+, standard library only; binds to loopback or a CGNAT/Tailscale address
  and expects a reverse proxy for public TLS.
- Build: Android SDK (build-tools 36.0.0, platform android-36) and an Android Studio install for
  `kotlinc`/`r8`. Offline tests need only Python 3.10+ and pytest.

## Responsible use

This is for devices you own. Android makes every capability visible to the person holding the
phone: the accessibility service must be enabled by hand in system settings, standby runs as a
foreground service with a persistent notification, and the app can be switched off from that
notification at any time. Do not use it to monitor anyone else.

## Status

Version 0.1.0, extracted from a personally used private project. The repository was renamed from `android-companion-remote` in December 2026; configuration and state still live under `~/.config/android-companion-remote` and `~/.local/state/android-companion-remote`. The app UI and most developer
notes are in Chinese. The internal recording, health and location features of the original
project are not included. Vendor ROMs differ in background limits; long-term standby and silent
install have to be verified on each device.

## Development

```sh
uv sync --locked
uv run --locked python -m pytest tests -q          # offline: relay, CLI, build composition
uv run --locked python scripts/check-mobile-module-contracts.py
ANDROID_STUDIO_APP=/path/to/Android\ Studio.app bash apps/rtime-mobile/tools/build.sh   # Kotlin kernel + module self-tests
```

See [CONTRIBUTING.md](CONTRIBUTING.md). Security reports: [SECURITY.md](SECURITY.md).

## License

AGPL-3.0-only. Third-party notices are in [NOTICE](NOTICE).
