package com.autovoice.server.arbitration;

import com.autovoice.server.businesscatalog.SemanticPolicy;
import com.autovoice.server.contracts.SemanticCandidate;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.dialogue.LlmProvider;
import com.autovoice.server.contracts.NluHit;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.SlotValue;
import com.autovoice.server.contracts.testing.TestClock;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 仲裁器测试（双候选竞速）：nlu_won / llm_reply（含宽限期）/ safety_timeout
 * 三条收敛路径 + 单赢家守卫 + B3 过程事件（received/won/lost）+ 旧单路入口委托。
 *
 * <p>全部用例走 {@link VirtualClockArbiterScheduler} 与共享的 {@link TestClock}：没有真实线程、
 * 线程休眠或墙钟等待，宽限期与安全超时都按生产毫秒值在虚拟时间上精确推进。</p>
 */
class RaceArbiterTest {
    /** application.yml 的 arbitration.safety-timeout-ms。 */
    static final long SAFETY_MS = 15_000;
    /** RaceArbiter 与 GatewayOptions 的生产默认宽限期。 */
    static final long GRACE_MS = RaceArbiter.DEFAULT_NLU_GRACE_MS;
    static final long START_MS = 1_000;

    final TestClock clock = new TestClock(START_MS);
    final VirtualClockArbiterScheduler scheduler = new VirtualClockArbiterScheduler(clock);
    final List<DecisionEntry> log = new ArrayList<>();
    final DecisionSink sink = log::add;
    final List<Event> arbEvents = new ArrayList<>();
    final RaceArbiter arbiter = new RaceArbiter(SAFETY_MS, GRACE_MS, scheduler, sink);
    final RaceArbiter eventArbiter = new RaceArbiter(SAFETY_MS, GRACE_MS, scheduler, sink,
            (uid, event) -> arbEvents.add(new Event(uid, event)));
    final SessionContext ctx = new SessionContext("s1", "zh-CN", Map.of());

    /** B3 事件收集：带 eventSink 的仲裁器 + 按序记录 (utteranceId, event)。 */
    record Event(String utteranceId, CloudArbiterEvent event) {
    }

    static Intent powerOnIntent() {
        return Intent.of("1.0", "climate", "power_on", Map.of(), 1.0, "test", null);
    }

    static NluHit hit(String text) {
        return new NluHit(text, powerOnIntent());
    }

    static Intent windowPowerIntent() {
        return Intent.of("1.0", "window", "power_on", Map.of(), 1.0, "test", null);
    }

    static Intent setTemperatureIntent(double degrees) {
        return Intent.of("1.0", "climate", "set_temperature",
                Map.of("temperature", SlotValue.number(degrees)), 1.0, "test", null);
    }

    CompletableFuture<NluHit> offlineAt(long delayMs, NluHit value) {
        CompletableFuture<NluHit> future = new CompletableFuture<>();
        scheduler.schedule(delayMs, () -> future.complete(value));
        return future;
    }

    LlmProvider llm(String text, long delayMs) {
        return (t, c) -> {
            CompletableFuture<Reply> reply = new CompletableFuture<>();
            scheduler.schedule(delayMs, () -> reply.complete(Reply.ofText(text)));
            return reply;
        };
    }

    LlmProvider llmError(long delayMs) {
        return (t, c) -> {
            CompletableFuture<Reply> reply = new CompletableFuture<>();
            scheduler.schedule(delayMs, () -> reply.completeExceptionally(new IllegalStateException("llm down")));
            return reply;
        };
    }

    private static ArbiterDecision await(CompletableFuture<ArbiterDecision> decision) {
        assertTrue(decision.isDone(), "virtual time was not advanced far enough for the decision");
        return decision.join();
    }

    @Test void readCandidateCannotExtendGraceOrDisplaceTraditionalWinner() {
        var online = new CompletableFuture<Reply>();
        var decision = arbiter.decide(offlineAt(100 + GRACE_MS - 1, hit("打开空调")), online, ctx, "read");
        scheduler.advance(100);
        assertTrue(online.complete(Reply.ofText("今天十五号，杭州明天有小雨")));
        scheduler.advance(GRACE_MS - 1);
        assertEquals("nlu_won", await(decision).reason());
        assertFalse(online.complete(Reply.ofText("重复答复")));
        scheduler.advance(SAFETY_MS);
        assertEquals(1, log.size());
        assertNoPendingTimers();
    }

    private void assertNoPendingTimers() {
        assertEquals(0, scheduler.pendingTimers(), "winning must cancel every pending safety/grace timer");
    }

    // ------------------------------------------------------------ 旧候选 / 终态错误收敛

    @Test
    void climateApplyKeepsItsAcknowledgementAndTurnBinding() {
        var actions = SlotValue.stringValue("""
                [{"op":"power","value":"on"},{"op":"temperature","value":23,"zone":"driver"}]""");
        var intent = Intent.of("1.0", "climate", "apply", Map.of("actions", actions), 1.0, "rexuninlu", null);
        var bound = SemanticCandidate.nlu("current", SemanticPolicy.action(intent));
        for (var hit : List.of(new NluHit("调整空调", intent), bound.hit("current", "调整空调").orElseThrow())) {
            var result = await(eventArbiter.decide(CompletableFuture.completedFuture(hit),
                    new CompletableFuture<Reply>(), ctx, "current"));
            assertEquals(intent, result.reply().intent());
            assertEquals("收到空调指令", result.reply().speakText());
            assertEquals(hit.candidate(), result.reply().candidate());
            assertNoPendingTimers();
        }
    }

    @Test
    void applyFromAnotherDomainCannotPreemptAnAnswer() {
        var intent = Intent.of("1.0", "other", "apply", Map.of(), 1.0, "test", null);
        var result = await(eventArbiter.decide(CompletableFuture.completedFuture(new NluHit("测试", intent)),
                CompletableFuture.completedFuture(Reply.ofText("当前回答")), ctx, "current"));
        assertEquals("当前回答", result.reply().text());
        assertNoPendingTimers();
    }

    @Test
    void staleNluCannotPreemptCurrentAnswer() {
        var old = com.autovoice.server.businesscatalog.DialogueControlNlu.reply("退出当前对话", "old")
                .orElseThrow().candidate().hit("old", "退出当前对话").orElseThrow();
        var result = await(eventArbiter.decide(CompletableFuture.completedFuture(old),
                CompletableFuture.completedFuture(SemanticPolicy.bindLlm(Reply.ofText("当前回答"), "current")), ctx, "current"));
        assertEquals("当前回答", result.reply().text());
        assertEquals("current", result.reply().candidate().turnId());
    }

    @Test
    void alternateProviderCannotBypassActionPolicyWithABoundCandidate() {
        var intent = Intent.of("1.0", "navigation", "stop_navigation", java.util.Map.of(), 1, "test", null);
        var action = new SemanticCandidate.Action("action", intent);
        var forged = Reply.fromCandidate(SemanticCandidate.llm("current", action), "current", "stop");
        var result = await(eventArbiter.decide(CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(forged), ctx, "current"));
        assertEquals("online_failed", result.reason());
        assertNull(result.reply().intent());
    }

    @Test
    void staleBoundActionCannotWinANewTurn() {
        var stale = SemanticPolicy.bindLlm(Reply.ofAction(windowPowerIntent(), "打开车窗"), "previous");
        var result = await(eventArbiter.decide(CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(stale), ctx, "current"));
        assertEquals("online_failed", result.reason());
        assertNull(result.reply().intent());
    }

    @Test
    void terminalOnlineFailureAndOfflineMissConvergeInEitherOrder() {
        for (boolean onlineFirst : List.of(true, false)) {
            var offline = new CompletableFuture<NluHit>();
            var online = new CompletableFuture<Reply>();
            var result = eventArbiter.decide(offline, online, ctx, "failed-" + onlineFirst);
            if (onlineFirst) online.completeExceptionally(new IllegalStateException("provider failed"));
            offline.complete(null);
            if (!onlineFirst) online.completeExceptionally(new IllegalStateException("provider failed"));
            assertEquals("online_failed", await(result).reason());
        }
        assertNoPendingTimers();
    }

    @Test
    void terminalOnlineFailureBoundsOfflineWaitAndRejectsLateWinner() {
        var offline = new CompletableFuture<NluHit>();
        var result = eventArbiter.decide(offline,
                CompletableFuture.failedFuture(new IllegalStateException("provider failed")), ctx, "failed-wait");
        assertFalse(result.isDone());
        scheduler.advance(GRACE_MS - 1);
        assertFalse(result.isDone(), "failure must still leave the full offline grace window");
        scheduler.advance(1);
        assertEquals("online_failed", await(result).reason());
        assertEquals(START_MS + GRACE_MS, clock.now());

        offline.complete(hit("公开测试"));
        var later = eventArbiter.decide(CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(Reply.ofText("recovered")), ctx, "recovered");
        assertEquals("llm_reply", await(later).reason());
        assertEquals(1, log.stream().filter(e -> e.utteranceId().equals("failed-wait")).count());
        assertNoPendingTimers();
    }

    @Test
    void priorityOfflineStillWinsDuringOnlineFailureGrace() {
        var offline = new CompletableFuture<NluHit>();
        var result = eventArbiter.decide(offline,
                CompletableFuture.failedFuture(new IllegalStateException("provider failed")), ctx, "offline-rescue");
        assertFalse(result.isDone());
        scheduler.advance(GRACE_MS - 1);
        offline.complete(hit("公开测试"));
        assertEquals("nlu_won", await(result).reason());
        assertNoPendingTimers();
    }

    @Test
    void observerFailuresDoNotBlockWinnerOrLaterTurns() {
        RaceArbiter isolated = new RaceArbiter(SAFETY_MS, GRACE_MS, scheduler,
                entry -> { throw new IllegalStateException("sink failed"); },
                (uid, event) -> { throw new IllegalStateException("event failed"); });

        ArbiterDecision first = await(isolated.decide(
                CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(Reply.ofText("first")),
                ctx, "turn-1"));
        ArbiterDecision second = await(isolated.decide(
                CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(Reply.ofText("second")),
                ctx, "turn-2"));

        assertEquals("first", first.reply().text());
        assertEquals("second", second.reply().text());
    }

    // ------------------------------------------------------------ offline 胜出

    @Test
    void offlineHitWinsImmediatelyEvenIfLlmAlreadyArrived() {
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(hit("打开空调"));
        var decision = arbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42");
        ArbiterDecision d = await(decision);
        assertEquals("nlu_won", d.reason());
        assertEquals("action", d.reply().kind());
        assertEquals("climate", d.reply().intent().domain());
        assertEquals("打开空调", d.nluText());
        assertEquals(1, log.size());
        assertEquals("nlu_won", log.get(0).reason());
        assertEquals("nlu-traditional", log.get(0).route());
        assertEquals(START_MS, log.get(0).timestampMs());

        scheduler.advance(10); // flush the late LLM callback
        assertEquals(1, log.size());
        assertNoPendingTimers();
    }

    @Test
    void simultaneousArrivalsAndLateCancellationDoNotDuplicateDecisions() {
        for (int i = 0; i < 16; i++) {
            var online = llm("online", 3).chat("x", ctx);
            var result = arbiter.decide(offlineAt(3, hit("打开空调")), online, ctx, "equal-" + i);
            scheduler.advance(3);
            assertEquals("nlu_won", await(result).reason());
            assertFalse(result.cancel(false));
            assertEquals(i + 1, log.size());
            assertNoPendingTimers();
        }
    }

    @Test
    void offlineHitBeatsFasterLlm() {
        // LLM 50ms 到达，离线 200ms 命中 → 离线胜出（命中即胜，不看先后）
        var decision = arbiter.decide(offlineAt(200, hit("关闭空调")),
                llm("LLM回答", 50).chat("x", ctx), ctx, "utt-42");
        scheduler.advance(50);
        assertFalse(decision.isDone(), "LLM must be held while the offline command is unresolved");
        scheduler.advance(150);
        ArbiterDecision d = await(decision);
        assertEquals("nlu_won", d.reason());
        assertEquals("关闭空调", d.nluText());
        assertEquals(1, log.size());
        assertNoPendingTimers();
    }

    @Test
    void offlineHitWithinGraceBeatsLlmArrivedFirst() {
        // LLM 10ms 到达（离线未完成 → 起宽限期），离线 100ms 命中（< grace）→ 离线胜出
        var decision = arbiter.decide(offlineAt(100, hit("打开空调")),
                llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42");
        scheduler.advance(10);
        assertFalse(decision.isDone());
        scheduler.advance(89);
        assertFalse(decision.isDone());
        scheduler.advance(1);
        ArbiterDecision d = await(decision);
        assertEquals("nlu_won", d.reason());
        assertEquals(1, log.size());
        assertNoPendingTimers();
    }

    // ------------------------------------------------ 能力分级（2026-08-15）：仅空调控制直接胜出

    @Test
    void airconSetTemperatureOfflineWins() {
        // 调温（set_temperature）也是空调控制 → 直接胜出（nlu_won）
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(
                new NluHit("空调调到26度", setTemperatureIntent(26.0)));
        var decision = arbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42");
        ArbiterDecision d = await(decision);
        assertEquals("nlu_won", d.reason());
        assertEquals("空调调到26度", d.nluText());
        assertEquals("climate", d.reply().intent().domain());
        assertEquals("set_temperature", d.reply().intent().intent());
        assertEquals(1, log.size());
        assertEquals("nlu-traditional", log.get(0).route());

        scheduler.advance(10);
        assertEquals(1, log.size());
        assertNoPendingTimers();
    }

    @Test
    void offlineDialogueExitWinsWithoutWaitingForLlmAndDoesNotCancelProducer() {
        Intent exit = Intent.of("1.0", "conversation", "exit_dialogue", Map.of(), 1.0,
                "cloud.nlu.dialogue-control", null);
        CompletableFuture<Reply> online = new CompletableFuture<>();
        ArbiterDecision decision = await(arbiter.decide(CompletableFuture.completedFuture(
                new NluHit("退出", exit)), online, ctx, "exit-turn"));
        assertEquals("nlu_won", decision.reason());
        assertEquals("exit_dialogue", decision.reply().intent().intent());
        assertFalse(online.isDone());
        assertTrue(online.complete(Reply.ofText("迟到回复")));
        assertEquals(1, log.size());
        assertNoPendingTimers();
    }

    @Test
    void nonAirconOfflineHitDefersToLlm() {
        // 非空调命中（window/misc）按未命中处理：不发 received(llm) 前先发 pending，
        // 离线已完成 → LLM 到达即胜出（不花宽限期），reason = llm_reply
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(
                new NluHit("打开车窗", windowPowerIntent()));
        var decision = eventArbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42");
        assertFalse(decision.isDone());
        scheduler.advance(10);
        ArbiterDecision d = await(decision);
        assertEquals("llm_reply", d.reason());
        assertEquals("LLM回答", d.reply().text());
        assertNull(d.nluText());
        assertEquals(START_MS + 10, clock.now(), "LLM is released on arrival, without spending the grace window");
        assertEquals(1, log.size());
        assertEquals("llm_reply", log.get(0).reason());
        assertEvents(
                "utt-42|pending(llm)",
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)");
        assertNoPendingTimers();
    }

    @Test
    void nonAirconOfflineHitLlmErrorConvergesAsFailure() {
        // 非优先离线结果不能执行；在线已失败时立即结束等待。
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(
                new NluHit("打开车窗", windowPowerIntent()));
        var decision = eventArbiter.decide(offline, llmError(10).chat("x", ctx), ctx, "utt-42");
        assertFalse(decision.isDone());
        scheduler.advance(10);
        ArbiterDecision d = await(decision);
        assertEquals("online_failed", d.reason());
        assertEquals(1, log.size());
        assertEvents(
                "utt-42|pending(llm)",
                "utt-42|won(llm,llm_failed,online_failed)");
        assertNoPendingTimers();
    }

    // ------------------------------------------------------------ B5 pending 占位事件

    @Test
    void nonAirconOfflineHitEmitsPendingThenLlmWins() {
        // 非空调命中（同步完成）+ LLM 500ms 未完成 → 先发 pending（带 segmentId 快照），
        // LLM 到达后直接胜出（离线已完成 → 不花宽限期）
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(
                new NluHit("打开车窗", windowPowerIntent()));
        var decision = eventArbiter.decide(offline, llm("LLM回答", 500).chat("x", ctx), ctx, "utt-42", "seg-1");
        assertFalse(decision.isDone());
        assertEvents("utt-42|pending(llm)");
        scheduler.advance(499);
        assertFalse(decision.isDone());
        scheduler.advance(1);
        ArbiterDecision d = await(decision);
        assertEquals("llm_reply", d.reason());
        assertEquals("LLM回答", d.reply().text());
        assertEquals(1, log.size());
        assertEquals("llm_reply", log.get(0).reason());
        assertEvents(
                "utt-42|pending(llm)",
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)");
        assertEquals("seg-1", arbEvents.get(0).event().segmentId(), "pending 事件须携带话语快照 segmentId");
        assertEquals("llm_pending", arbEvents.get(0).event().reason().wire());
        assertNoPendingTimers();
    }

    @Test
    void airconOfflineHitNeverEmitsPending() {
        // 空调命中（同步完成）→ 直接胜出，LLM 不取消。
        // 无 pending；迟到 LLM 只记 received/lost，不改变胜者。
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(hit("打开空调"));
        var decision = eventArbiter.decide(offline, llm("LLM回答", 100).chat("x", ctx), ctx, "utt-42", "seg-1");
        assertEquals("nlu_won", await(decision).reason());
        assertEquals(2, arbEvents.size(), "aircon hit must win without a pending placeholder");
        scheduler.advance(100); // 迟到 LLM
        assertEvents(
                "utt-42|received(nlu-traditional)",
                "utt-42|won(nlu-traditional,priority,nlu_won)",
                "utt-42|received(llm)",
                "utt-42|lost(llm,command_already_won)");
        assertNoPendingTimers();
    }

    @Test
    void pendingSkippedWhenLlmAlreadyDone() {
        // 离线 100ms 完成空结果时 LLM（10ms）已完成 → 占位已无意义，跳过 pending；
        // 离线空结果在宽限期到点前就释放 LLM（不等到 460ms）
        var decision = eventArbiter.decide(offlineAt(100, null),
                llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42", "seg-1");
        scheduler.advance(10);
        assertFalse(decision.isDone());
        assertEvents("utt-42|received(llm)");
        scheduler.advance(89);
        assertFalse(decision.isDone(), "the held LLM must wait for the offline outcome within grace");
        scheduler.advance(1);
        ArbiterDecision d = await(decision);
        assertEquals("llm_reply", d.reason());
        assertEvents(
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)");
        assertEquals(START_MS + 100, clock.now());
        assertNoPendingTimers();

        scheduler.advance(GRACE_MS * 2); // the cancelled grace timer must never fire
        assertEvents(
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)");
        assertEquals(1, log.size());
    }

    @Test
    void legacyDecideEmitsPendingWithoutSegmentId() {
        // 旧单路入口（offline 恒空）：LLM 未完成 → 发 pending，但 segmentId 为 null（无快照）
        CompletableFuture<Reply> decision = eventArbiter.decide("打开空调", llm("LLM回答", 500), ctx, "utt-42");
        assertFalse(decision.isDone());
        assertEvents("utt-42|pending(llm)");
        scheduler.advance(500);
        assertTrue(decision.isDone());
        Reply r = decision.join();
        assertEquals("LLM回答", r.text());
        assertEvents(
                "utt-42|pending(llm)",
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)");
        assertNull(arbEvents.get(0).event().segmentId());
        assertNoPendingTimers();
    }

    // ------------------------------------------------------------ LLM 胜出

    @Test
    void llmWinsImmediatelyWhenOfflineAlreadyDoneEmpty() {
        // 离线已完成（空结果）→ LLM 到达即胜出，不花宽限期
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(null);
        var decision = eventArbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42");
        assertFalse(decision.isDone());
        scheduler.advance(9);
        assertFalse(decision.isDone());
        scheduler.advance(1);
        ArbiterDecision d = await(decision);
        assertEquals("llm_reply", d.reason());
        assertEquals("LLM回答", d.reply().text());
        assertNull(d.nluText());
        assertEquals(1, log.size());
        assertEquals("llm_reply", log.get(0).reason());
        assertEquals("llm", log.get(0).route());
        assertEquals(START_MS + 10, log.get(0).timestampMs());
        assertEvents(
                "utt-42|pending(llm)",
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)");
        assertNoPendingTimers();
    }

    @Test
    void llmWinsAfterGraceWhenOfflineNeverHits() {
        // LLM 10ms 到达，离线永不完成 → 宽限期到点（10 + grace）LLM 胜出
        CompletableFuture<NluHit> offline = new CompletableFuture<>();
        var decision = arbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42");
        scheduler.advance(10);
        assertFalse(decision.isDone());
        scheduler.advance(GRACE_MS - 1);
        assertFalse(decision.isDone(), "the held LLM must stay held until the grace deadline");
        scheduler.advance(1);
        ArbiterDecision d = await(decision);
        assertEquals("llm_reply", d.reason());
        assertEquals(1, log.size());
        assertEquals(START_MS + 10 + GRACE_MS, log.get(0).timestampMs());
        assertNoPendingTimers();
    }

    @Test
    void lateOfflineDoesNotStealFromLlm() {
        // LLM 10ms 到达 + 宽限到点胜出；离线命中 600ms 才到 → 被单赢家守卫拒绝，仍是 llm_reply
        var decision = arbiter.decide(offlineAt(600, hit("打开空调")),
                llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42");
        scheduler.advance(10 + GRACE_MS);
        assertEquals("llm_reply", await(decision).reason());
        scheduler.advance(140); // late offline hit at t = 600
        assertEquals(1, log.size(), "迟到的离线不得写第二条决策日志");
        assertNoPendingTimers();
    }

    @Test
    void llmErrorFallsBackAfterFiniteOfflineGrace() {
        CompletableFuture<NluHit> offline = new CompletableFuture<>(); // 始终未完成
        var decision = eventArbiter.decide(offline, llmError(10).chat("x", ctx), ctx, "utt-42");
        scheduler.advance(10);
        assertFalse(decision.isDone());
        scheduler.advance(GRACE_MS - 1);
        assertFalse(decision.isDone(), "online failure must still leave the finite offline grace window");
        scheduler.advance(1);
        ArbiterDecision d = await(decision);
        assertEquals("online_failed", d.reason());
        assertTrue(d.reply().text().contains("网络开小差"));
        assertEquals(1, log.size());
        assertEvents("utt-42|won(llm,llm_failed,online_failed)");
        assertNoPendingTimers();
    }

    @Test
    void bothHangSafetyFallback() {
        CompletableFuture<NluHit> offline = new CompletableFuture<>();
        CompletableFuture<Reply> llmF = new CompletableFuture<>();
        var decision = arbiter.decide(offline, llmF, ctx, "utt-42");
        assertFalse(decision.isDone());
        scheduler.advance(SAFETY_MS - 1);
        assertFalse(decision.isDone(), "safety fallback must not fire early");
        scheduler.advance(1);
        ArbiterDecision d = await(decision);
        assertEquals("safety_timeout", d.reason());
        assertEquals(1, log.size());
        assertNoPendingTimers();
    }

    // ------------------------------------------------------------ 离线空调优选 vs LLM 宽限期边界

    @Test
    void offlineAirconHitOneMillisecondBeforeGraceDeadlineWins() {
        // LLM 在 t=0 到达并起 450ms 宽限；离线在截止前 1ms 命中 → 仍按命令优选胜出
        var decision = eventArbiter.decide(offlineAt(GRACE_MS - 1, hit("打开空调")),
                llm("LLM回答", 0).chat("x", ctx), ctx, "utt-42");
        scheduler.advance(0);
        assertFalse(decision.isDone());
        scheduler.advance(GRACE_MS - 2);
        assertFalse(decision.isDone(), "the offline command is still eligible one millisecond before the deadline");
        scheduler.advance(1);
        assertEquals("nlu_won", await(decision).reason());
        assertEquals(START_MS + GRACE_MS - 1, clock.now());
        assertEquals(1, log.size());
        assertNoPendingTimers();
    }

    @Test
    void offlineAirconHitAtGraceDeadlineWinsWhenQueuedBeforeGraceTimer() {
        // 离线完成回调与宽限任务同一毫秒到期，离线回调先入队 → 仍先处理并取消宽限任务
        var decision = eventArbiter.decide(offlineAt(GRACE_MS, hit("打开空调")),
                llm("LLM回答", 0).chat("x", ctx), ctx, "utt-42");
        scheduler.advance(0);
        assertFalse(decision.isDone());
        scheduler.advance(GRACE_MS - 1);
        assertFalse(decision.isDone());
        scheduler.advance(1);
        assertEquals("nlu_won", await(decision).reason());
        assertEquals(START_MS + GRACE_MS, clock.now());
        assertEquals(1, log.size());
        assertNoPendingTimers();
    }

    @Test
    void offlineAirconHitAtGraceDeadlineLosesWhenGraceTimerIsQueuedFirst() {
        // 同一毫秒并列时由队列顺序决定：宽限任务先入队并在到点时放行 LLM，
        // 之后才到的离线命中只记 lost，不得抢占已收敛结果
        CompletableFuture<NluHit> offline = new CompletableFuture<>();
        var decision = eventArbiter.decide(offline, llm("LLM回答", 0).chat("x", ctx), ctx, "utt-42");
        scheduler.advance(0); // LLM arrives; grace timer is now due at START_MS + GRACE_MS
        assertFalse(decision.isDone());
        scheduler.schedule(GRACE_MS, () -> offline.complete(hit("打开空调")));
        scheduler.advance(GRACE_MS);
        assertEquals("llm_reply", await(decision).reason());
        assertEvents(
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)",
                "utt-42|received(nlu-traditional)",
                "utt-42|lost(nlu-traditional,llm_already_won)");
        assertEquals(1, log.size());
        assertEquals(START_MS + GRACE_MS, clock.now());
        assertNoPendingTimers();
    }

    @Test
    void offlineAirconHitOneMillisecondAfterGraceDeadlineLoses() {
        var decision = eventArbiter.decide(offlineAt(GRACE_MS + 1, hit("打开空调")),
                llm("LLM回答", 0).chat("x", ctx), ctx, "utt-42");
        scheduler.advance(0);
        assertFalse(decision.isDone());
        scheduler.advance(GRACE_MS);
        assertEquals("llm_reply", await(decision).reason());
        assertEquals(2, arbEvents.size(), "at the deadline the late offline hit has not arrived yet");

        scheduler.advance(1);
        assertEvents(
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)",
                "utt-42|received(nlu-traditional)",
                "utt-42|lost(nlu-traditional,llm_already_won)");
        assertTrue(decision.isDone());
        assertNoPendingTimers();
    }

    // ------------------------------------------------------------ 决策事件 utteranceId

    @Test
    void decisionEntryUsesPassedUtteranceId() {
        // 决策事件填调用方传入的 utteranceId（telemetry 贯通），时间戳来自注入的虚拟时钟而非墙钟
        scheduler.advance(123);
        await(arbiter.decide(CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(Reply.ofText("hi")), ctx, "utt-42"));
        assertEquals("utt-42", log.get(0).utteranceId());
        assertEquals(START_MS + 123, log.get(0).timestampMs());
        assertEquals(clock.now(), log.get(0).timestampMs());
    }

    // ------------------------------------------------------------ B3 仲裁过程事件

    /** 事件 → "utt|received(route)" / "utt|won(route,reason,decision)" / "utt|lost(route,reason)"。 */
    private static String describe(Event e) {
        CloudArbiterEvent ev = e.event();
        return switch (ev.kind()) {
            case RECEIVED -> "received(" + ev.route() + ")";
            case WON -> "won(" + ev.route() + "," + ev.reason().wire() + "," + ev.decisionReason() + ")";
            case LOST -> "lost(" + ev.route() + "," + ev.reason().wire() + ")";
            case PENDING -> "pending(" + ev.route() + ")";
        };
    }

    private void assertEvents(String... expected) {
        List<String> actual = arbEvents.stream()
                .map(e -> e.utteranceId() + "|" + describe(e))
                .toList();
        assertEquals(List.of(expected), actual, "仲裁过程事件序列不符");
    }

    @Test
    void commandHitWinsThenLateLlmLoses() {
        // 命令词同步完成先到；LLM 自然完成后只记迟到失败。
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(hit("打开空调"));
        var decision = eventArbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42");
        assertEquals("nlu_won", await(decision).reason());
        scheduler.advance(10); // late LLM
        assertEvents(
                "utt-42|received(nlu-traditional)",
                "utt-42|won(nlu-traditional,priority,nlu_won)",
                "utt-42|received(llm)",
                "utt-42|lost(llm,command_already_won)");
        assertNoPendingTimers();
    }

    @Test
    void llmWinsAfterGraceThenLateOfflineLoses() {
        // LLM 10ms 到达（离线未完成 → 宽限期），宽限期到点 LLM 胜出；
        // 离线候选不取消，迟到后只记 lost。
        var decision = eventArbiter.decide(offlineAt(600, hit("打开空调")),
                llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42");
        scheduler.advance(10);
        assertFalse(decision.isDone());
        scheduler.advance(GRACE_MS); // grace expires at t = 460
        assertEquals("llm_reply", await(decision).reason());
        scheduler.advance(140); // late offline hit at t = 600
        assertEvents(
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)",
                "utt-42|received(nlu-traditional)",
                "utt-42|lost(nlu-traditional,llm_already_won)");
        assertNoPendingTimers();
    }

    @Test
    void offlineAirconHitInsideGraceStillWinsAndCancelsGraceTimer() {
        // LLM 10ms 到达（宽限期起），离线 100ms 命中（< grace）→ 离线胜出并立即取消宽限任务；
        // 迟到的 LLM 以 command_already_won 记 lost
        var decision = eventArbiter.decide(offlineAt(100, hit("打开空调")),
                llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42");
        scheduler.advance(10);
        assertFalse(decision.isDone());
        scheduler.advance(89);
        assertFalse(decision.isDone());
        scheduler.advance(1);
        assertEquals("nlu_won", await(decision).reason());
        assertNoPendingTimers();
        assertEvents(
                "utt-42|received(llm)",
                "utt-42|received(nlu-traditional)",
                "utt-42|won(nlu-traditional,priority,nlu_won)",
                "utt-42|lost(llm,command_already_won)");

        scheduler.advance(GRACE_MS * 2);
        assertEvents(
                "utt-42|received(llm)",
                "utt-42|received(nlu-traditional)",
                "utt-42|won(nlu-traditional,priority,nlu_won)",
                "utt-42|lost(llm,command_already_won)");
        assertEquals(1, log.size());
    }

    @Test
    void safetyTimeoutEmitsWonOnly() {
        // 双候选都不收敛 → safety 到点胜出（won(llm,llm_timeout,safety_timeout)）；
        // 空结果/错误不是候选 → 无 received 事件
        CompletableFuture<NluHit> offline = new CompletableFuture<>();
        CompletableFuture<Reply> llmF = new CompletableFuture<>();
        var decision = eventArbiter.decide(offline, llmF, ctx, "utt-42");
        scheduler.advance(SAFETY_MS - 1);
        assertFalse(decision.isDone());
        scheduler.advance(1);
        assertEquals("safety_timeout", await(decision).reason());
        assertEvents("utt-42|won(llm,llm_timeout,safety_timeout)");
        assertNoPendingTimers();
    }

    // ------------------------------------------------------------ 旧单路入口委托

    @Test
    void legacyDecideDelegatesToLlmOnly() {
        CompletableFuture<Reply> reply = arbiter.decide("打开空调", llm("LLM回答", 10), ctx, "utt-42");
        assertFalse(reply.isDone());
        scheduler.advance(10);
        assertTrue(reply.isDone());
        assertEquals("LLM回答", reply.join().text());
        assertEquals(1, log.size());
        assertEquals("llm_reply", log.get(0).reason());
        assertNoPendingTimers();
    }

    @Test
    void legacyDecideLlmErrorEndsWait() {
        CompletableFuture<Reply> reply = arbiter.decide("打开空调", llmError(10), ctx, "utt-42");
        assertFalse(reply.isDone());
        scheduler.advance(10);
        assertTrue(reply.isDone());
        assertTrue(reply.join().text().contains("网络开小差"));
        assertEquals(1, log.size());
        assertEquals("online_failed", log.get(0).reason());
        assertNoPendingTimers();
    }

    // ------------------------------------------------ 每次调用独立，不持有“当前轮”

    @Test
    void concurrentTurnsArbitrateIndependentlyEvenWhenOlderTurnFinishesLast() {
        CompletableFuture<NluHit> oldOffline = new CompletableFuture<>();
        CompletableFuture<Reply> oldLlm = new CompletableFuture<>();
        CompletableFuture<ArbiterDecision> oldDecision = eventArbiter.decide(
                oldOffline, oldLlm, ctx, "utt-old", "seg-old");

        CompletableFuture<ArbiterDecision> newDecision = eventArbiter.decide(
                CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(Reply.ofText("new")),
                ctx, "utt-new", "seg-new");
        assertEquals("new", await(newDecision).reply().text());
        assertFalse(oldDecision.isDone(), "新轮仲裁不得覆盖或收敛旧轮");

        oldOffline.complete(null);
        oldLlm.complete(Reply.ofText("old-late"));
        assertEquals("old-late", await(oldDecision).reply().text(),
                "旧轮即使晚到也应独立完成仲裁；是否下行由会话输出层判断");
        assertEquals(2, log.size());
        assertNoPendingTimers();
    }

    @Test
    void winnerCancelsPendingSafetyAndGraceTimersImmediately() {
        RaceArbiter trackedArbiter = new RaceArbiter(60_000, 30_000, scheduler, sink);
        CompletableFuture<NluHit> offline = new CompletableFuture<>();
        CompletableFuture<Reply> llmFuture = llm("llm", 10).chat("x", ctx);
        var decision = trackedArbiter.decide(offline, llmFuture, ctx, "utt-timer");
        scheduler.advance(10);
        assertFalse(decision.isDone());
        assertEquals(2, scheduler.pendingTimers(), "safety and grace timers are queued while LLM is held");

        offline.complete(hit("打开空调"));
        assertEquals("nlu_won", await(decision).reason());
        assertEquals(0, scheduler.pendingTimers(), "winning must cancel both pending timers immediately");

        scheduler.advance(60_000);
        assertEquals(1, log.size(), "cancelled timers must not log a late result");
    }

    // ------------------------------------------------------------ 队列溢出显式失败

    @Test
    void messageQueueOverflowFailsTheTurnExplicitlyWithRejectedExecutionException() throws Exception {
        VirtualClockArbiterScheduler virtual = new VirtualClockArbiterScheduler(new TestClock(START_MS));
        virtual.setAutoRunReady(false); // hold the serial drain like a busy worker would
        List<DecisionEntry> decisions = new ArrayList<>();
        RaceArbiter saturated = new RaceArbiter(SAFETY_MS, GRACE_MS, virtual, decisions::add);

        int acceptedTurns = RaceArbiter.MESSAGE_QUEUE_CAPACITY / 2; // two completed-future messages per turn
        List<CompletableFuture<ArbiterDecision>> accepted = new ArrayList<>();
        for (int i = 0; i < acceptedTurns; i++) {
            accepted.add(saturated.decide(CompletableFuture.completedFuture(null),
                    CompletableFuture.completedFuture(Reply.ofText("reply-" + i)), ctx, "fill-" + i));
        }
        assertTrue(accepted.stream().noneMatch(CompletableFuture::isDone),
                "a paused drain must keep every posted message queued");

        CompletableFuture<ArbiterDecision> overflow = saturated.decide(
                CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(Reply.ofText("overflow")), ctx, "overflow");
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> overflow.get(0, TimeUnit.MILLISECONDS));
        assertInstanceOf(RejectedExecutionException.class, failure.getCause());
        assertEquals("arbitration message queue overflow", failure.getCause().getMessage());
        assertTrue(overflow.isCompletedExceptionally(), "overflow must fail the turn instead of hanging");

        virtual.runReady(); // messages admitted before the overflow must still settle
        for (int i = 0; i < acceptedTurns; i++) {
            ArbiterDecision decision = await(accepted.get(i));
            assertEquals("llm_reply", decision.reason());
            assertEquals("reply-" + i, decision.reply().text());
        }
        assertEquals(acceptedTurns, decisions.size());

        virtual.advance(SAFETY_MS);
        assertTrue(overflow.isCompletedExceptionally(), "late timers must not turn the explicit failure into a result");
        assertEquals(acceptedTurns, decisions.size(), "a rejected turn must not later log a winner");
        assertEquals(0, virtual.pendingTimers());
    }
}
