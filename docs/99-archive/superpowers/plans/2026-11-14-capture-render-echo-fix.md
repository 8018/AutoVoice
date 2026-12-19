# Capture/render timing and echo interruption repair

> Execute inline with superpowers:executing-plans and test-driven-development. User explicitly requested implementation and full device verification on the existing branch; preserve local files and installed data.

**Goal:** Correct microphone/render timing and eliminate speaker-only false interruption without preventing near-end double talk.

**Spec:** User request plus `docs/99-archive/navigation-windows-sensevoice-acceptance-2026-11-14.md` and existing echo interruption requirements. Silence-only probe, real double talk and all existing benchmarks remain distinct gates.

**Architecture:** Carry the hardware timestamp of the first sample of each capture block into the continuous frontend. Preserve its position through 32 ms → 10 ms framing. Compute APM delay from render presentation/analysis and capture/processing times, not reference age. Missing/stale/discontinuous timing cannot establish protected barge-in. Keep PCM ownership, request cancellation and existing cloud behavior intact. Measure again before selecting further residual-echo suppression changes.

**Decisions:** Continue on the user's `codex/navigation-product` checkout. No model replacement, fixed text rejection, unconditional playback mute, deletion of failing cases or claims of AEC quality from reference freshness. Keep `openMicDeviceValidated=false` until actual acceptance. Original signing identity is required for replacement APKs.

## Task 1: Timing regression and repair

- [x] Baseline adapter tests with JDK 21 / SDK 34.
- [x] Add failing frontend tests: buffered capture changes APM delay; pending samples keep their timestamps; future/stale/missing timestamp blocks barge-in; timing discontinuity never reuses protected pre-roll.
- [x] Add capture timestamp conversion tests: AudioRecord frame position/monotonic time maps to read block start; restart and invalid timestamps are rejected.
- [x] Add optional timestamp overload to `AudioFrontendEngine`; wire Android capture and acoustic probe; preserve legacy default processing.
- [x] Correct `WebRtcAudioFrontend` delay and timeline validation; run adapter, audio frontend and app suites.

## Task 2: Application test and device measurement

- [x] Route integration test config validation through `ChannelComponentReporting.readConfig`; assert config READY before waiting for ASR.
- [x] Make acoustic probe report timing observations and assert explicit speaker-only acceptance separately from probe completion.
- [x] Build real SDK APK/test APK with original signing key; check certificates/hashes before `install -r`.
- [x] Run actual factory 29 cases + cancellation assertions and full two-model comparison. Preserve all failed attempts.
- [ ] Run public speaker-only signal at unchanged volume, then real user double talk. If echo persists, use measured timing/echo evidence to select and test the next minimal correction.

## Task 3: Required regressions and review

- [x] Run Node judge, Open/Iflytek unit suites, Open lint and full dev text/route/voice/statistics against verified deployed revision. No server deployment is authorized by this repair.
- [x] Independent review of changed capture/playback/ownership logic; fix significant findings and rerun affected checks.
- [x] Update acceptance evidence with actual APK identities, failure/pass counts and remaining limitations. Never replace device acceptance with file decoding.

## Development handoff status

User paused human tests and requested completion of development work. Implemented timing/lifecycle/pre-roll and punctuation admission fixes; original-signed real-SDK development build installed. All automatic gates were executed: app factory and SenseVoice 29/29, existing Zipformer 25/29 failure retained. Windows full test command has two symlink-permission failures; the same 24 model tests pass under WSL without skips. Other modules and app variants pass, lint/Node/native tool gates pass. Cloud text first repeat failed two next-batch steps, full recheck 33/33; route/voice/stats 3/3 each.

Human acceptance remains open: quiet production recorder/coordinator/local ASR test completed without a transcript or interruption, but genuine overlapping phrase accuracy is inconsistent. AGC2 restored one full-window phrase, while actual production cut segments failed exact matching. No playback/NLU acceptance or global zero-VAD claim. A cue-synchronized standalone baseline is prepared and deliberately not executed after the user's pause. See `docs/99-archive/navigation-windows-sensevoice-acceptance-2026-11-14.md` for exact evidence and final APK identities.

## Review focus

- Capture restart, stale hardware timestamp and 32/10 ms remainder must not assign future samples to past audio.
- Processing backlog must not consume future render frames as proof of AEC quality.
- Reference gaps/volume/route changes revoke candidate admission without truncating legitimate admitted user speech.
- Pure playback must not establish a new business turn; genuine overlapping “第二个” must remain recognizable.
- Native handles and processed PCM are consumed once; no blocking JNI work under a new ownership lock.
