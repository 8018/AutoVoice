# Gateway protocol conformance recordings (AC-TEST-2)

These transcripts are real JSON downlink frames emitted by
`com.autovoice.server.gateway.VoiceGatewayHandler` while
`GatewayProtocolConformanceTest` drives its handling chain in-process.

- **Scope:** handler-level, in-process harness. It does **not** start Spring Boot/Tomcat, open a
  WebSocket, exercise Spring bean wiring, or call real ASR/LLM/TTS services.
- **Recorded coverage:** `hello`/`ready`, `text_request`, `audio_start`/`audio_end`,
  `travel_start`, `news_start`, `cancel_turn`, `navigation_proposal_v1`, plus an
  `UNSUPPORTED_CAPABILITY` error. The three terminal recordings cover text supersession
  with distinct request and utterance IDs, voice cancellation after negotiation, and
  the same cancellation without a client offer. The last one must retain the original
  cancellation sequence even when the gateway feature is enabled.
- **Nondeterministic normalisation:** `sessionId`, `resumeToken`, wall-clock timestamps
  (`serverTime`, `timestampMs`) and the compatibility `actionId` UUID are replaced with fixed
  values. JSON object keys are sorted. Everything else is the handler output.
- **Validation:** `shared/validate-fixtures.mjs` checks the committed files against
  `shared/contracts/gateway-messages.schema.json` plus per-scenario semantic expectations and
  tamper self-tests. The dedicated `gateway-protocol-conformance` CI job regenerates the
  recordings through the real handler, runs the same validator, and compares fresh output to
  these committed files.

Refresh the committed recordings after an intentional protocol change by running the recorder
with an absolute output directory:

```bash
cd AutoVoiceServer
./gradlew :gateway:test --tests '*GatewayProtocolConformanceTest' --rerun \
  -PprotocolRecordDir="$PWD/../shared/fixtures/protocol"
cd ..
node shared/validate-protocol-conformance.mjs AutoVoiceServer/gateway/build/protocol-recordings
```

On Windows, pass an absolute Windows path to `-PprotocolRecordDir=...` if the shell path
expansion above is not available.
