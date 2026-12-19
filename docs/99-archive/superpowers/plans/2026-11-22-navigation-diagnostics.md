# Navigation diagnostics implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans for implementation and requesting-code-review before release.

**Goal:** Explain model destinations/constraints, actual map calls, and candidate rejection for one navigation request without logging raw speech, secrets or private locations.
**Architecture:** Explicit request-owned NavigationTrace passed through a backward-compatible ToolExecutor overload into a per-invocation resolver. Reuse the session-wide POI rate gate. Emit bounded versioned events through existing telemetry; tracing cannot change business results. Safe public labels remain readable, sensitive/unclassified values use request-local opaque references. Input-match flags distinguish literal user words from model additions without storing the sentence.
**Spec:** User request “补齐记录” following the missing model→map→filter diagnosis, plus AGENTS.md.

## Constraints
- Preserve dirty workspace, no commits or production changes; dev deployment already authorized.
- No phone microphone/human tests; this batch changes server observability only.
- Do not store raw argument/result JSON, private addresses, precise coordinates, credentials, raw input or exception messages.
- Public labels use conservative allowlists; opaque refs allow correlation when labels are withheld. Do not pretend these are a full recoverable raw JSON archive.
- Full offline judge and dev text/route/synthetic voice/read-only statistics gates mandatory; prior results stay immutable.

## Tasks
- [x] Add failing tests for trace privacy, bounds, provenance, sink failure isolation and one-call model-to-executor propagation; live persisted traces confirm the full wiring.
- [x] Implement NavigationTrace in contracts, ToolExecutor contextual overload, DeepSeek invocation and business wiring. Include original vs trusted-bound argument snapshots, without coordinates.
- [x] Add resolver tests for actual query/counts, per-stop category rejection, provider error, trace/no-trace identical results, shared throttle and concurrent isolation. Retain existing brand/alias/identity/coordinate/radius business tests.
- [x] Implement invocation-local trace wrapper preserving shared rate gate; record actual low-level map call timings and retry reasons, per-stage candidate decisions and final per-stop counts/reasons.
- [x] Add diagnostic contract v1 and five strict public persistence checks, retaining all existing cases; offline failure/privacy/bounds/concurrency cases and full multi-turn business suite remain mandatory.
- [x] Review, run 521 relevant server tests and 45 Node tests, deploy content snapshot fdfd21e4e4634aa7b54bd3d81b15041f8b1fe934, pass all full gates.
- [x] Query only public benchmark trace IDs to verify persisted evidence, save readable public example and report limits in docs/99-archive/navigation-diagnostics-2026-11-22.md. No historical parameters can be reconstructed retroactively.

## Review focus
Concurrent turns must not share stop/candidate IDs. Diagnostic failure must not alter lookup behavior. Forking a resolver must not bypass its existing shared rate limiter. New trace events have bounded data and explicit truncation. Nested provider result strings and malformed JSON never leak into trace payloads.
