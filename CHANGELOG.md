# Changelog

All notable changes to BitMusic are documented here.

## [Unreleased]

## [1.4.6] - 2026-12-24

### Changed

- **Smaller Linux package:** dropped other platforms' native libraries, unused FFmpeg parts, the unused vocal model and unreferenced icons (464 MB to 361 MB installed).
- Removed the unused `:sharedUi` module.

### Fixed

- **Built-in party server:** now built from `backend/` at packaging time. The committed binary predated the 1.4.5 server fixes, and an extracted copy was never replaced. It now listens on this machine only; set `JAM_BIND_ADDR=0.0.0.0` to host for the local network.
- **Downloads:** cancelling one transfer no longer stalls the queue; fixed two queue races, partial-file collisions, resume failures and truncated canvas clips.
- **Playback:** skipping while a track opens no longer leaks a decoder; a stalled stream no longer blocks Next or seek; seeking back cancels a crossfade.
- **Privacy:** cookie database copies are private, logged URLs are stripped of signatures, and account tokens use the system keyring when available.
- **Responsiveness:** listening stats, queue and history are saved off the UI thread.
- **Linux local packages:** builds made with a Nix or distro JDK aborted in the launcher at startup ("pure virtual method called") and depended on `/nix/store` paths. `local-release.sh` now prefers a Temurin 21 JDK, and packaging fails when the launcher would be affected. Published releases were not affected.

## [1.4.5] - 2026-12-14

### Fixed

- **Audio analysis:** fixed-rate analysis now receives 11,025 Hz and 22,050 Hz PCM instead of the source sample rate, restoring correct Automix beat grids, keys, cue positions and seeks.
- **Multichannel playback:** the decoder now passes `AVFrame.extended_data()` to the resampler, preventing native out-of-bounds reads for planar audio with more than eight channels.
- **Audio cache reliability:** downloads are written to a temporary `.part` file, checked for the stated length, then atomically moved into place. Interrupted downloads no longer become permanent truncated playback sources.
- **Audio cache bounds:** enforced the configured cache budget while downloading, added LRU eviction and serialized cache writers. Oversized or endless responses are rejected instead of filling the filesystem.
- **Manifest caching:** HLS/DASH manifests are no longer cached as whole audio files. Stale cache entries fall back to the original network source instead of breaking replay.
- **Listen Together locking:** WebSocket frames are built under the party lock and sent after unlocking, so a stalled client cannot freeze every party. Sweeps no longer hold the store lock while taking party locks.
- **Listen Together reconnects:** reconnecting a device no longer marks the live member offline or schedules the party for deletion.
- **Listen Together queue growth:** played queue history is now capped by `JAM_MAX_HISTORY_LENGTH` (default 100), preventing unbounded memory and broadcast growth during long parties.
- **Invite landing page:** validated `Host` and `X-Forwarded-Proto` values before reflecting them into invite deep links and scripts.

### Security

- **Discord gateway:** `RESUME` payloads are redacted from logs, matching `IDENTIFY`, so the account token is no longer written to application logs.
- **PoToken WebView:** request keys are generated from a counter instead of interpolating the caller-supplied identifier into page JavaScript.
- **Credential storage:** Google and Spotify session credentials use Windows DPAPI, macOS Keychain or Linux Secret Service where available, with migration of legacy plaintext preference entries.

### Changed

- Version base bumped to `1.4.5`.
- Added this changelog.
