# BitMusic

- Verify with the CI test command: `./gradlew :shared:jvmTest :desktopUi:jvmTest :desktopApp:test`.
- Keep audio capture and analysis off the UI thread. When a native capture source is missing, fall back to the software FFT instead of failing.
- New dependencies must be GPLv3-compatible and small; prefer the standard library or an existing dependency.
