# Navigation execution and interruption repair

User report: playback cannot be interrupted; a destination candidate or route is visible but navigation does not begin. Human acoustic acceptance remains paused. Preserve all existing local changes and credentials.

## Design and constraints

Keep route planning, user route selection, and confirmed SDK start separate. Retain a destination while obtaining a precise current fix; resume once, cancel obsolete work, and never fabricate a location. Keep the current WGS84 native location source in this batch. Expose the start action clearly. Do not conflate device acceptance with runtime audio availability. Retain echo admission and semantic confirmation; repair capture time continuity with bounded hardware verification, not a looser frontend guard.

## Tasks

- [x] Navigation: retain pending origin request; cache accepted native fix; resume once; invalidate on replacement, cancel, background and close. Cover success, timeout, stale callbacks, route-start command behavior and preview boundaries with offline tests.
- [x] Audio: diagnose timestamp rejection categories without PCM/transcripts; implement a session sample timeline with bounded hardware anchor reuse only when verified; test jitter, missing timestamp, expiry, restart and playback boundary safety. Refresh runtime availability in coordinator; show acceptance separately.
- [x] Run relevant Kotlin tests and Node judge contract; build signed real SDK APK and verify identities. Review changed code before installation.
- [x] Execute sequential device file/runtime tests and canonical fixed ASR comparison; full dev text/route/voice/statistics gate against actual deployed revision. Preserve failed results and existing immutable baselines. Execution is complete; Zipformer strict comparison remains failed (25/29), and one timeout is retained.
- [x] Install retaining app data; document exact results and remaining real speaker/microphone/driving acceptance. Do not claim unrun gates passed.

## Execution notes

Ruling: use existing dirty codex/navigation-product workspace because it contains the installed integration and user changes; no reset, stash, commit or worktree migration.
Ruling: no new AMap location-source feature in this repair; coordinate propagation would expand scope and must have its own full gate. Native location failures remain explicit and retryable.
Evidence: current system.aec health oscillates CAPTURE_TIMING_UNAVAILABLE; exact predicate not yet observable. Candidate selection currently finishes before origin refresh, and refresh never resumes runtime plan. Runtime UI caches barge availability only at wake initialization.

Final evidence: docs/99-archive/navigation-interruption-execution-2026-11-21.md. Real muted SDK start reproduced an additional route-ID/index mismatch; fixed 12-based selection, verified exact recommended and second route start/stop. Clock diagnostics established adjacent-anchor jitter as the cause; final conservative bound 8ms, 143.36s stable window after one early rejected anchor. No human interruption/driving acceptance claim.
