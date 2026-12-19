# Open system AEC with WebRTC VAD

User requested the old channel's VQE for Open, explicitly retaining WebRTC VAD. Keep SenseVoice, package identity, signing and phone data. Human microphone/playback testing remains paused.

Implementation: VOICE_COMMUNICATION + the same AndroidCaptureEffects (system AEC/NS) + shared unchanged RNNoise. Run WebRTC native in an explicit VAD-only mode: no APM, no software AEC/NS/AGC. Keep the continuous positioned capture/segmentation bridge, independent 10 ms VAD states, protected pre-roll and actual playback lifetime. RNNoise's 480-sample frames must preserve capture timestamps and real sample counts through 160-sample VAD framing. System AEC activation, not an app render reference, determines barge-in availability. Keep openMicDeviceValidated=false.

Share RNNoise via an Android library without legacy ONNX Runtime so SenseVoice's pinned native runtime cannot conflict with legacy Silero's runtime. Keep existing legacy behavior and software-APM implementation/tests available, but select only the system chain in Open assets/factory. Update reporting and APK packaging expectations.

- [x] Regression tests: source policy, provider validation/reporting, VAD-only no DSP, 512/480/160 continuity/tail handling and system-AEC gating/lifetime.
- [x] Implement shared RNNoise/system effects, VAD-only native path, frontend framing and channel selection.
- [x] Build real SDK original-signed APKs; check native layout/identity and install -r.
- [x] Run relevant/full offline regression, app factory and versioned fixed two-model comparison; no microphone/speaker probes.
- [x] Verify actual dev revision; full cloud text/route/voice/read-only statistics. Preserve failures and baselines.
- [x] Review changed ownership/framing/packaging and document final evidence; human acoustic acceptance remains pending.

Execution record: [2026-11-20 evidence](../../navigation-open-system-aec-2026-11-20.md). Checked items mean execution completed, not every acceptance gate passed. SenseVoice and app factory 29/29; Zipformer's existing four mismatches keep the complete comparison gate failed. Windows full tests have two symbolic-link privilege failures; identical model tests pass 24/24 under WSL. Full dev gates pass after preserving connection failures and rerunning. Human acceptance remains paused by the user, and openMicDeviceValidated remains false.
