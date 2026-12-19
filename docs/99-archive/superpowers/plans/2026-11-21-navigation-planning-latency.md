# Navigation planning latency implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Reduce avoidable navigation model/tool work and prevent valid slow cloud results from being discarded by the phone.
**Architecture:** Retain the existing resolver-to-candidate terminal path and task identity checks. Align navigation instructions with it, measure queue/model/tool phases without user content, and bound model work from submission, including queue time. Phone processing must outlast the cloud response budget while cancellation/new-turn checks still reject stale replies.
**Tech Stack:** Java 21/Gradle server, Kotlin Android, Node QA.
**Spec:** User-approved four-point proposal in this conversation (2026-11-21), plus docs/99-archive/navigation-model-loop-review-2026-11-21.md and AGENTS.md.

## Global constraints
- Preserve existing dirty workspace; no commits, branch switches, production deployment or human speech tests.
- No credential, raw user speech or private coordinates in new telemetry/results.
- No speculative model switch; retain ordered multi-stop drafts and explicit candidate adoption.
- One fix batch, then all offline and full dev text/route/voice/statistics gates before any further feature batch.

## Review focus
- Queued requests must expire without starting a new HTTP request or leaking worker slots.
- Timeouts and explicit cancellation must abort only their own request.
- A result after 11 seconds is adopted while current, but a cancelled/replaced/expired result never executes.
- Successful resolver output remains one model call; tool failures cannot become successful navigation.
- Prompt changes preserve vehicle controls, travel and location provenance; multi-stop order and candidate identity remain intact.

## Task 1: Navigation loop and bounded execution
- [x] Add regression tests in DeepSeekLlmLoopTest/DeepSeekLlmBudgetTest for one-call multi-stop candidates, phase metadata, queue-inclusive deadline and cancellation; observe failure.
- [x] Update DeepSeekLlmProvider: consistent default navigation instructions, request-owned deadline from chat submission, remaining budget passed to AgentLoop, sanitized queue/model/tool timing events.
- [x] Update only the navigation paragraph of the dev platform prompt with a reviewed exact replacement, preserving unrelated configuration and saving rollback metadata privately.
- [x] Run llm and agent-loop offline suites.

## Task 2: Device result adoption window
- [x] Add virtual-clock VoiceBusinessService tests for 11-second success, finite deadline, and cancelled/replaced late result rejection; observe failure.
- [x] Align processing timeout with dev cloud outer budget plus delivery margin; preserve other phase timeouts and turn admission.
- [x] Run voice-business/app tests and build signed real open target/test APKs; retain data on installation. Verify using non-microphone instrumentation when available.

## Task 3: Full validation and review
- [x] Add append-only versioned public navigation cases for ordered multi-stop planning, failure/boundary and confirmation/cancellation; preserve existing judges.
- [x] Run node --test tools/qa/tests/*.test.mjs and relevant full server tests.
- [x] Obtain fresh independent code review of this batch; address correctness findings.
- [x] Deploy content-identified snapshot to dev and record actual prompt hash and binaries.
- [x] Run full cloud text, route, voice and read-only statistics gates; fix and rerun if needed.
- [x] Save timestamped evidence and report per-version/channel quality and latency, plus any exact remaining physical-test limitations.

## Progress / decisions
- Work continues on codex/navigation-product to preserve the previously installed/deployed dirty changes and local build configuration. No separate checkout will omit those prerequisites.
- Existing simple-search and numbered-selection deterministic paths remain; optimize the measured model path rather than introduce a second parser with different semantics.

- First full gate (release 4460fad04b669c21bbfbc89aef2f3e87fde1079d): text 46/46 (42 functional + 4 boundary), route 3/3, synthetic voice 5/5, statistics 3/3. Public phases: 36 requests used exactly one model call; 10 used existing deterministic navigation handling.
- Review finding fixed: synchronous future callbacks must not run on the single deadline thread. Timed-out work is cancelled before completion on a request-owned virtual thread. Regression blocks one completion callback and proves the next queued request still expires and fresh work recovers.
- Android: existing explicit 10s configured-timeout test retained; new default 50s regression admits LOCAL_ASR before testing processing. Real phone 11s delayed-reply test passed with installed APK identities. No microphone/playback accepted by this test.
- Final check found the text endpoint still allowed 60s. Added a failing timeout-contract regression, changed it to 45s matching dev speech arbitration, and reran offline suites. Final snapshot 8ddfec66fb6cf74595374832a463d883cf11914a is being deployed; all full gates must rerun for it.
- Supplementary phone-to-cloud public fixture attempt 1 timed out at 25s; USB was also unavailable during observation, but causality is unproven. Retained failed result and instrument log. User has reconnected and unlocked; retry only against settled final deployment.

- Final: 8ddfec66fb6cf74595374832a463d883cf11914a full gates all passed; phone public cloud fixture retry passed. All batch tasks complete. Detailed evidence and limitations: docs/99-archive/navigation-planning-latency-2026-11-21.md.
