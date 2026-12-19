# Online failure convergence implementation plan

> Use superpowers:executing-plans for implementation and requesting-code-review before release.

**Goal:** An already-failed online speech/model candidate must promptly end the phone's understanding wait, without reducing the legitimate navigation processing budget.
**Evidence:** Latest stuck turn had cloud ASR provider_error, no LLM invocation, then safety_timeout 45 seconds later; capture-to-reply was approximately 59 seconds. Async failures are ignored by RaceArbiter.onLlm. Synchronous failures already have an early fallback path.
**Design:** Keep the serialized arbiter and single-winner policy. Remember terminal online failure. If offline has missed/failed, issue an explicit online_failed fallback immediately. If offline is unresolved, retain its existing finite grace window, then issue fallback; an eligible offline result can still win within the window. Preserve safety timeout for genuinely unresolved candidates. Abort buffered online audio for this failed outcome and never label it success. No capture/model/decoder or Android production change in this batch.

- [x] Add failing tests for failed stream + offline miss, both async completion orders, bounded offline wait, priority result inside the window, late candidate and later-turn recovery.
- [x] Implement RaceArbiter failure outcome and event reason; integrate SegmentPipeline audio abort/fallback, including reviewed buffered-failure race.
- [x] Extend public synthetic voice suite to v3 with silent-input failure/recovery cases, preserving old cases and version-specific latency. Add strict judge tests including partial-ASR evidence and request isolation.
- [x] Pass 551 server and 47 QA tests, review fixes, deploy snapshot 6fbbaf0c944789a75987e45c04a68b7cca33d575; full text 46/46, route 3/3, voice 7/7, statistics 3/3 and trace persistence 5/5 pass.
- [x] Phone default processing deadline exits after 50041 ms; late reply rejected and next failure exits. No microphone; target/test APK identities recorded.
- [x] Save timestamped results and limitations in docs/99-archive/navigation-online-failure-2026-11-22.md. Prior diagnostics/baselines retained, local edits preserved, production unchanged.
