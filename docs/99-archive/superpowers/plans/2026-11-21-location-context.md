# Location context and navigation model review

User request: retain local position, attach it at VAD start, and carry it into cloud planning. Also analyze the current model loop and navigation prompts. Preserve existing workspace changes; no production deployment or human speech tests.

## Contract and decisions

- Each new voice utterance snapshots position at VAD start, before connection scheduling. Repeated segments of that same utterance retain the snapshot; every new request replaces it. Explicit text input also snapshots location.
- Add optional top-level `locationContext` to `audio_start` and `text_request`: version=1, latitude, longitude, coordinateSystem=WGS84|GCJ02, capturedAtEpochMs, ageMs, accuracyMeters, source=live|cached. No arbitrary client city strings or address text. Preserve text contextVersion=1/context={}.
- Android persists the latest valid fix in app-private no-backup storage. Context lifetime is 24 hours, accuracy at most 500m. Monotonic age within a boot; wall-clock age across boots with rollback/future rejection. Permission or disabled location suppresses transmission. Existing 2-minute nearby and 30-second/50m route-origin requirements remain unchanged.
- Legacy bare latitude/longitude are sent only when the fix meets existing nearby freshness. Cached context must never appear fresh to an old server.
- Server validates and replaces location per request, including clearing absent/invalid context. Metadata is immutable across asynchronous work. Model planning receives provenance/age/CRS. Real reverse geocoding resolves city; no invented city. Convert WGS84 before AMap usage. Cached city is a last-known reference, explicit user city wins, precise routing still needs a fresh origin. Bound external work outside WebSocket handling; degrade to unknown when unavailable.
- Carry context through navigation continuation and secondary travel planning, not only the first model call. Do not log private coordinates or speech.
- Model-loop review is analysis in this batch. Do not mix unrelated dialogue/timeout/selector feature rewrites into the location batch.

## Execution

1. Implement Android persistence, immutable request snapshot, audio/text payloads and meaningful cache/protocol tests.
2. Implement server parsing, trusted location enrichment and planning propagation with offline tests. Update shared wire schema.
3. Add versioned location cases to cloud benchmarks, retain all existing cases and group reports.
4. Review the complete location diff. Run Android relevant unit tests and server tests plus `node --test tools/qa/tests/*.test.mjs`.
5. Build signed target/test APKs; install preserving data and run non-human device integration checks. Preserve exact APK identities.
6. Build and deploy dev only using a documented content-derived working-tree snapshot identity. Verify active artifact hash. Run full text, route, synthetic voice and dev read-only statistics gates. Preserve timestamped results and failures; fix/retest before declaring complete.
7. Deliver concise model analysis, installed/deployed status and honest remaining acceptance limits.

## Progress

- Investigation complete: Android cache is memory-only and expires after 2 minutes, text location absent, server text reuses session coordinates, model receives bare coordinates without city/age/CRS. Model review saved in SDK/model-navigation-review.md.
- Ruling: work in the existing dirty codex/navigation-product checkout, since it contains the tested device repairs and user explicitly requires preserving them. No reset, branch replacement or commit.
- Ruling: 24-hour contextual cache is not a current-position assertion. This avoids indefinite reuse of old locations and stale route starts.

- Android implementation and review complete: durable no-backup cache, short in-memory snapshot lock, ordered asynchronous persistence, audio/text snapshots. 284 app tests and lint passed. Signed target/test APKs installed with data preserved; wake initialization passed. Real cache observed with8.2s age/99m accuracy, coordinates not emitted.
- Server implementation and review complete:475 affected tests plus44 Classic app tests passed. Audio/text overlap isolated; bounded dedicated enrichment capacity and total deadline verified. Final review no blocking findings.
- QA expanded: text v4 retains33 and adds11 requests (44total), voice v2 retains3 and adds2 location checks. Offline judge41passed. New cases require actual candidate city and speech recognition; no old cases weakened.
- Model review now includes dev runtime prompt evidence: immediate navigate/first candidate rules conflict with candidate selection and hidden source tools. Analysis saved in docs/99-archive/navigation-model-loop-review-2026-11-21.md; prompt rewrite remains a separate batch.
- Dev release f06a791afbafec1d9f46978910bb1f14edb98bd7 is a content-derived working-tree snapshot, not a git commit. Package built; activation and full gates underway.

- Gate01 complete on f06a791: text42/44 including4 capability boundaries, route3/3, synthetic voice5/5, statistics3/3. Text failures: cachedShanghai askedcity; fresh sameconnection BJ→Shanghai foundno reliableplace (9072ms). Entire failedrun retained. PublicAMap conversion42ms/regeo41ms returnedShanghai; no sampled warningcategories. Fixinitial trustedcity fallback afterexplicitcity parsing, and scopefreshnearby fallback totrustedcity before rerun. Notcomplete.

- Completed: final dev snapshot 958c52a4b039ece60bf5e45adc75e64cd11018b4, targetAPK 6197e5eda5e34dcb;482server/284Android/41judge tests pass, lintpass. Gate02 full text44 (40functional+4boundary),route3,voice5,statistics3 pass. Publicphonecacheprotocol andwake2tests pass; finalartifacthashmatched. Evidence docs/qa/navigation-location-runs/20261121-location-context/verification-summary.json. Failedgate01 andinitialdevice-testentryfailure retained. Humanvoice remains paused. Modelanalysis deliveredseparately; no model-dialoguefeature batch started.
