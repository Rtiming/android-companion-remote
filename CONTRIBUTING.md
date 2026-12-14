# Contributing

- Keep capabilities typed and named. Pull requests that add a raw shell, arbitrary Intents,
  arbitrary file paths or password-field input to the remote channel will not be accepted.
- Every module under `apps/rtime-mobile/modules/` needs `module.json`, `MODULE.md`, `src/` and
  `test/ModuleTests.kt`; new permissions are declared in `module.json`, not added by hand.
- Tests use synthetic data, fake clocks and temporary directories. Never commit tokens, signing
  keys, relay configs, device serials, screenshots or logs from a real device.
- Before opening a PR:

  ```sh
  uv run --locked python -m pytest tests -q
  uv run --locked python scripts/check-mobile-module-contracts.py
  ANDROID_STUDIO_APP=... bash apps/rtime-mobile/tools/build.sh   # if you touched Kotlin
  ```

- Comments explain why, not what. Chinese and English are both fine.

By contributing you agree that your contribution is licensed under AGPL-3.0-only.
