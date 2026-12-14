package com.autovoice.server.arbitration;

import com.autovoice.server.contracts.ArbiterDecision;
import com.autovoice.server.contracts.CloudArbiterEvent;
import com.autovoice.server.contracts.DecisionEntry;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.LlmProvider;
import com.autovoice.server.contracts.NluHit;
import com.autovoice.server.contracts.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.SlotValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 仲裁器测试（双候选竞速）：nlu_won / llm_reply（含宽限期）/ safety_timeout
 * 三条收敛路径 + 单赢家守卫 + B3 过程事件（received/won/lost）+ 旧单路入口委托。
 */
class RaceArbiterTest {
    @Test void staleNluCannotPreemptCurrentAnswer() throws Exception {
        var old = com.autovoice.server.contracts.DialogueControlNlu.reply("退出当前对话", "old")
                .orElseThrow().candidate().hit("old", "退出当前对话").orElseThrow();
        var result = eventArbiter.decide(CompletableFuture.completedFuture(old),
                CompletableFuture.completedFuture(Reply.ofText("当前回答").bindLlm("current")), ctx, "current")
                .get(1, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals("当前回答", result.reply().text());
        assertEquals("current", result.reply().candidate().turnId());
    }
    @Test void staleBoundActionCannotWinANewTurn() throws Exception {
        var stale = Reply.ofAction(windowPowerIntent(), "打开车窗").bindLlm("previous");
        var result = eventArbiter.decide(CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(stale), ctx, "current").get(1, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals("online_failed", result.reason());
        assertNull(result.reply().intent());
    }
    @Test void terminalOnlineFailureAndOfflineMissConvergeInEitherOrder() throws Exception {
        for (boolean onlineFirst : List.of(true,false)) {
            var offline=new CompletableFuture<NluHit>();
            var online=new CompletableFuture<Reply>();
            var result=eventArbiter.decide(offline,online,ctx,"failed-"+onlineFirst);
            if(onlineFirst) online.completeExceptionally(new IllegalStateException("provider failed"));
            offline.complete(null);
            if(!onlineFirst) online.completeExceptionally(new IllegalStateException("provider failed"));
            assertEquals("online_failed",result.get(500,java.util.concurrent.TimeUnit.MILLISECONDS).reason());
        }
    }

    @Test void terminalOnlineFailureBoundsOfflineWaitAndRejectsLateWinner() throws Exception {
        var offline=new CompletableFuture<NluHit>();
        var result=eventArbiter.decide(offline,CompletableFuture.failedFuture(new IllegalStateException("provider failed")),ctx,"failed-wait");
        assertEquals("online_failed",result.get(700,java.util.concurrent.TimeUnit.MILLISECONDS).reason());
        offline.complete(hit("公开测试"));
        var later=eventArbiter.decide(CompletableFuture.completedFuture(null),CompletableFuture.completedFuture(Reply.ofText("recovered")),ctx,"recovered");
        assertEquals("llm_reply",later.get(500,java.util.concurrent.TimeUnit.MILLISECONDS).reason());
        assertEquals(1,log.stream().filter(e->e.utteranceId().equals("failed-wait")).count());
    }

    @Test void priorityOfflineStillWinsDuringOnlineFailureGrace() throws Exception {
        var offline=new CompletableFuture<NluHit>();
        var result=eventArbiter.decide(offline,CompletableFuture.failedFuture(new IllegalStateException("provider failed")),ctx,"offline-rescue");
        offline.complete(hit("公开测试"));
        assertEquals("nlu_won",result.get(500,java.util.concurrent.TimeUnit.MILLISECONDS).reason());
    }
    static final long SAFETY = 1000;
    static final long GRACE = 300;
    final List<DecisionEntry> log = new ArrayList<>();
    final DecisionSink sink = log::add;
    final ScheduledExecutorService sched = Executors.newScheduledThreadPool(4);
    final RaceArbiter arbiter = new RaceArbiter(SAFETY, GRACE, sched, sink);
    final SessionContext ctx = new SessionContext("s1", "zh-CN", Map.of());

    /** B3 事件收集：带 eventSink 的仲裁器 + 按序记录 (utteranceId, event)。 */
    record Event(String utteranceId, CloudArbiterEvent event) {
    }

    // eventSink 会由调用线程、LLM future 和 safety scheduler 并发回调；普通 ArrayList
    // 在并发 add 时会丢事件，造成 pending 偶发不可见的 CI 抖动。
    final List<Event> arbEvents = new CopyOnWriteArrayList<>();
    final RaceArbiter eventArbiter = new RaceArbiter(SAFETY, GRACE, sched, sink,
            (uid, e) -> arbEvents.add(new Event(uid, e)));

    @AfterEach
    void shutdownPool() {
        sched.shutdownNow();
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
        CompletableFuture<NluHit> f = new CompletableFuture<>();
        sched.schedule(() -> f.complete(value), delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        return f;
    }

    LlmProvider llm(String text, long delayMs) {
        return (t, c) -> CompletableFuture.supplyAsync(() -> {
            sleep(delayMs);
            return Reply.ofText(text);
        }, sched);
    }

    LlmProvider llmError(long delayMs) {
        return (t, c) -> CompletableFuture.supplyAsync(() -> {
            sleep(delayMs);
            throw new RuntimeException("llm down");
        }, sched);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void observerFailuresDoNotBlockWinnerOrLaterTurns() {
        RaceArbiter isolated = new RaceArbiter(SAFETY, GRACE, sched,
                entry -> { throw new IllegalStateException("sink failed"); },
                (uid, event) -> { throw new IllegalStateException("event failed"); });

        ArbiterDecision first = isolated.decide(
                CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(Reply.ofText("first")),
                ctx, "turn-1").join();
        ArbiterDecision second = isolated.decide(
                CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(Reply.ofText("second")),
                ctx, "turn-2").join();

        assertEquals("first", first.reply().text());
        assertEquals("second", second.reply().text());
    }

    // ------------------------------------------------------------ offline 胜出

    @Test
    void offlineHitWinsImmediatelyEvenIfLlmAlreadyArrived() {
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(hit("打开空调"));
        ArbiterDecision d = arbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42").join();
        assertEquals("nlu_won", d.reason());
        assertEquals("action", d.reply().kind());
        assertEquals("climate", d.reply().intent().domain());
        assertEquals("打开空调", d.nluText());
        assertEquals(1, log.size());
        assertEquals("nlu_won", log.get(0).reason());
        assertEquals("nlu-traditional", log.get(0).route());
    }

    @Test
    void offlineHitBeatsFasterLlm() {
        // LLM 50ms 到达，离线 200ms 命中 → 离线胜出（命中即胜，不看先后）
        CompletableFuture<NluHit> offline = offlineAt(200, hit("关闭空调"));
        ArbiterDecision d = arbiter.decide(offline, llm("LLM回答", 50).chat("x", ctx), ctx, "utt-42").join();
        assertEquals("nlu_won", d.reason());
        assertEquals("关闭空调", d.nluText());
        assertEquals(1, log.size());
    }

    @Test
    void offlineHitWithinGraceBeatsLlmArrivedFirst() {
        // LLM 10ms 到达（离线未完成 → 起宽限期），离线 100ms 命中（< grace 300ms）→ 离线胜出
        CompletableFuture<NluHit> offline = offlineAt(100, hit("打开空调"));
        ArbiterDecision d = arbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42").join();
        assertEquals("nlu_won", d.reason());
        assertEquals(1, log.size());
    }

    // ------------------------------------------------ 能力分级（2026-08-15）：仅空调控制直接胜出

    @Test
    void airconSetTemperatureOfflineWins() {
        // 调温（set_temperature）也是空调控制 → 直接胜出（nlu_won）
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(
                new NluHit("空调调到26度", setTemperatureIntent(26.0)));
        ArbiterDecision d = arbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42").join();
        assertEquals("nlu_won", d.reason());
        assertEquals("空调调到26度", d.nluText());
        assertEquals("climate", d.reply().intent().domain());
        assertEquals("set_temperature", d.reply().intent().intent());
        assertEquals(1, log.size());
        assertEquals("nlu-traditional", log.get(0).route());
    }

    @Test
    void offlineDialogueExitWinsWithoutWaitingForLlmAndDoesNotCancelProducer() {
        Intent exit = Intent.of("1.0", "conversation", "exit_dialogue", Map.of(), 1.0,
                "cloud.nlu.dialogue-control", null);
        CompletableFuture<Reply> online = new CompletableFuture<>();
        ArbiterDecision decision = arbiter.decide(CompletableFuture.completedFuture(
                new NluHit("退出", exit)), online, ctx, "exit-turn").join();
        assertEquals("nlu_won", decision.reason());
        assertEquals("exit_dialogue", decision.reply().intent().intent());
        assertFalse(online.isDone());
        online.complete(Reply.ofText("迟到回复"));
        assertEquals(1, log.size());
    }

    @Test
    void nonAirconOfflineHitDefersToLlm() {
        // 非空调命中（window/misc）按未命中处理：不发 received 事件、不参与胜出，
        // 离线已完成 → LLM 到达即胜出（不花宽限期），reason = llm_reply
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(
                new NluHit("打开车窗", windowPowerIntent()));
        long start = System.currentTimeMillis();
        ArbiterDecision d = eventArbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42").join();
        long elapsed = System.currentTimeMillis() - start;
        assertEquals("llm_reply", d.reason());
        assertEquals("LLM回答", d.reply().text());
        assertNull(d.nluText());
        assertTrue(elapsed < GRACE, "离线已完成（非空调命中）时 LLM 应立即胜出（elapsed=" + elapsed + "ms）");
        assertEquals(1, log.size());
        assertEquals("llm_reply", log.get(0).reason());
        sleep(50); // 等可能迟到的事件回调（sched 线程）
        assertEvents(
                "utt-42|pending(llm)",
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)");
    }

    @Test
    void nonAirconOfflineHitLlmErrorConvergesAsFailure() {
        // 非优先离线结果不能执行；在线已失败时立即结束等待。
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(
                new NluHit("打开车窗", windowPowerIntent()));
        ArbiterDecision d = eventArbiter.decide(offline, llmError(10).chat("x", ctx), ctx, "utt-42").join();
        assertEquals("online_failed", d.reason());
        assertEquals(1, log.size());
        sleep(50); // 等 pending 事件回调（sched 线程）
        assertEvents(
                "utt-42|pending(llm)",
                "utt-42|won(llm,llm_failed,online_failed)");
    }

    // ------------------------------------------------------------ B5 pending 占位事件

    @Test
    void nonAirconOfflineHitEmitsPendingThenLlmWins() {
        // 非空调命中（同步完成）+ LLM 500ms 未完成 → 先发 pending（带 segmentId 快照），
        // LLM 到达后直接胜出（离线已完成 → 不花宽限期）
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(
                new NluHit("打开车窗", windowPowerIntent()));
        ArbiterDecision d = eventArbiter.decide(offline, llm("LLM回答", 500).chat("x", ctx), ctx, "utt-42", "seg-1").join();
        assertEquals("llm_reply", d.reason());
        assertEquals("LLM回答", d.reply().text());
        assertEquals(1, log.size());
        assertEquals("llm_reply", log.get(0).reason());
        sleep(50);
        assertEvents(
                "utt-42|pending(llm)",
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)");
        assertEquals("seg-1", arbEvents.get(0).event().segmentId(), "pending 事件须携带话语快照 segmentId");
        assertEquals("llm_pending", arbEvents.get(0).event().reason().wire());
    }

    @Test
    void airconOfflineHitNeverEmitsPending() {
        // 空调命中（同步完成）→ 直接胜出，LLM 不取消。
        // 无 pending；迟到 LLM 只记 received/lost，不改变胜者。
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(hit("打开空调"));
        ArbiterDecision d = eventArbiter.decide(offline, llm("LLM回答", 100).chat("x", ctx), ctx, "utt-42", "seg-1").join();
        assertEquals("nlu_won", d.reason());
        sleep(150); // 等迟到 LLM 的事件回调（sched 线程）
        assertEvents(
                "utt-42|received(nlu-traditional)",
                "utt-42|won(nlu-traditional,priority,nlu_won)",
                "utt-42|received(llm)",
                "utt-42|lost(llm,command_already_won)");
    }

    @Test
    void pendingSkippedWhenLlmAlreadyDone() {
        // 离线 100ms 完成空结果时 LLM（10ms）已完成 → 占位已无意义，跳过 pending
        CompletableFuture<NluHit> offline = offlineAt(100, null);
        ArbiterDecision d = eventArbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42", "seg-1").join();
        assertEquals("llm_reply", d.reason());
        sleep(GRACE + 100); // 等宽限期到点胜出事件（LLM 到达时离线未完成 → 起宽限期）
        assertEvents(
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)");
    }

    @Test
    void legacyDecideEmitsPendingWithoutSegmentId() {
        // 旧单路入口（offline 恒空）：LLM 未完成 → 发 pending，但 segmentId 为 null（无快照）
        Reply r = eventArbiter.decide("打开空调", llm("LLM回答", 500), ctx, "utt-42").join();
        assertEquals("LLM回答", r.text());
        sleep(50);
        assertEvents(
                "utt-42|pending(llm)",
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)");
        assertNull(arbEvents.get(0).event().segmentId());
    }

    // ------------------------------------------------------------ LLM 胜出

    @Test
    void llmWinsImmediatelyWhenOfflineAlreadyDoneEmpty() {
        // 离线已完成（空结果）→ LLM 到达即胜出，不花宽限期
        CompletableFuture<NluHit> offline = CompletableFuture.completedFuture(null);
        long start = System.currentTimeMillis();
        ArbiterDecision d = arbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42").join();
        long elapsed = System.currentTimeMillis() - start;
        assertEquals("llm_reply", d.reason());
        assertEquals("LLM回答", d.reply().text());
        assertNull(d.nluText());
        assertTrue(elapsed < GRACE, "离线已完成时 LLM 应立即胜出（elapsed=" + elapsed + "ms）");
        assertEquals(1, log.size());
        assertEquals("llm_reply", log.get(0).reason());
        assertEquals("llm", log.get(0).route());
    }

    @Test
    void llmWinsAfterGraceWhenOfflineNeverHits() {
        // LLM 10ms 到达，离线 200ms 空结果（> grace 前未命中）→ 宽限期到点 LLM 胜出
        CompletableFuture<NluHit> offline = offlineAt(200, null);
        ArbiterDecision d = arbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42").join();
        assertEquals("llm_reply", d.reason());
        assertEquals(1, log.size());
    }

    @Test
    void lateOfflineDoesNotStealFromLlm() {
        // LLM 10ms 到达 + 宽限 300ms 到点胜出；离线命中 600ms 才到 → CAS 拒绝，仍是 llm_reply
        CompletableFuture<NluHit> offline = offlineAt(600, hit("打开空调"));
        ArbiterDecision d = arbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42").join();
        assertEquals("llm_reply", d.reason());
        assertEquals(1, log.size(), "迟到的离线不得写第二条决策日志");
    }

    @Test
    void llmErrorFallsBackAfterFiniteOfflineGrace() {
        CompletableFuture<NluHit> offline = offlineAt(5000, null); // 始终未完成
        ArbiterDecision d = arbiter.decide(offline, llmError(10).chat("x", ctx), ctx, "utt-42").join();
        assertEquals("online_failed", d.reason());
        assertTrue(d.reply().text().contains("网络开小差"));
        assertEquals(1, log.size());
    }

    @Test
    void bothHangSafetyFallback() {
        CompletableFuture<NluHit> offline = new CompletableFuture<>();
        CompletableFuture<Reply> llmF = new CompletableFuture<>();
        ArbiterDecision d = arbiter.decide(offline, llmF, ctx, "utt-42").join();
        assertEquals("safety_timeout", d.reason());
        assertEquals(1, log.size());
    }

    // ------------------------------------------------------------ 决策事件 utteranceId

    @Test
    void decisionEntryUsesPassedUtteranceId() {
        // 决策事件填调用方传入的 utteranceId（telemetry 贯通），而非 sessionId
        arbiter.decide(CompletableFuture.completedFuture(null),
                CompletableFuture.completedFuture(Reply.ofText("hi")), ctx, "utt-42").join();
        assertEquals("utt-42", log.get(0).utteranceId());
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
        ArbiterDecision d = eventArbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42").join();
        assertEquals("nlu_won", d.reason());
        sleep(50); // 等迟到 LLM 的事件回调（sched 线程）
        assertEvents(
                "utt-42|received(nlu-traditional)",
                "utt-42|won(nlu-traditional,priority,nlu_won)",
                "utt-42|received(llm)",
                "utt-42|lost(llm,command_already_won)");
    }

    @Test
    void llmWinsAfterGraceThenLateOfflineLoses() {
        // LLM 10ms 到达（离线未完成 → 宽限期），宽限期到点 LLM 胜出；
        // 离线候选不取消，迟到后只记 lost。
        CompletableFuture<NluHit> offline = offlineAt(600, hit("打开空调"));
        ArbiterDecision d = eventArbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42").join();
        assertEquals("llm_reply", d.reason());
        sleep(650); // 等宽限期胜出 + 迟到离线事件
        assertEvents(
                "utt-42|received(llm)",
                "utt-42|won(llm,priority,llm_reply)",
                "utt-42|received(nlu-traditional)",
                "utt-42|lost(nlu-traditional,llm_already_won)");
    }

    @Test
    void graceWindowOfflineHitThenGraceTaskLateLlmLoses() {
        // LLM 10ms 到达（宽限期起），离线 100ms 命中（< grace）→ 离线胜出；
        // 宽限期 300ms 到点迟到 LLM → lost(command_already_won)
        CompletableFuture<NluHit> offline = offlineAt(100, hit("打开空调"));
        ArbiterDecision d = eventArbiter.decide(offline, llm("LLM回答", 10).chat("x", ctx), ctx, "utt-42").join();
        assertEquals("nlu_won", d.reason());
        sleep(GRACE + 100); // 等宽限期任务触发迟到 lost
        assertEvents(
                "utt-42|received(llm)",
                "utt-42|received(nlu-traditional)",
                "utt-42|won(nlu-traditional,priority,nlu_won)",
                "utt-42|lost(llm,command_already_won)");
    }

    @Test
    void safetyTimeoutEmitsWonOnly() {
        // 双候选都不收敛 → safety 到点胜出（won(llm,llm_timeout,safety_timeout)）；
        // 空结果/错误不是候选 → 无 received 事件
        CompletableFuture<NluHit> offline = new CompletableFuture<>();
        CompletableFuture<Reply> llmF = new CompletableFuture<>();
        ArbiterDecision d = eventArbiter.decide(offline, llmF, ctx, "utt-42").join();
        assertEquals("safety_timeout", d.reason());
        assertEvents("utt-42|won(llm,llm_timeout,safety_timeout)");
    }

    // ------------------------------------------------------------ 旧单路入口委托

    @Test
    void legacyDecideDelegatesToLlmOnly() {
        Reply r = arbiter.decide("打开空调", llm("LLM回答", 10), ctx, "utt-42").join();
        assertEquals("LLM回答", r.text());
        assertEquals(1, log.size());
        assertEquals("llm_reply", log.get(0).reason());
    }

    @Test
    void legacyDecideLlmErrorEndsWait() {
        Reply r = arbiter.decide("打开空调", llmError(10), ctx, "utt-42").join();
        assertTrue(r.text().contains("网络开小差"));
        assertEquals(1, log.size());
        assertEquals("online_failed", log.get(0).reason());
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
        assertEquals("new", newDecision.join().reply().text());
        assertFalse(oldDecision.isDone(), "新轮仲裁不得覆盖或收敛旧轮");

        oldOffline.complete(null);
        oldLlm.complete(Reply.ofText("old-late"));
        assertEquals("old-late", oldDecision.join().reply().text(),
                "旧轮即使晚到也应独立完成仲裁；是否下行由会话输出层判断");
        assertEquals(2, log.size());
    }

    @Test
    void winnerCancelsPendingSafetyAndGraceTimersImmediately() {
        java.util.concurrent.ScheduledThreadPoolExecutor tracked =
                new java.util.concurrent.ScheduledThreadPoolExecutor(1);
        tracked.setRemoveOnCancelPolicy(true);
        try {
            RaceArbiter trackedArbiter = new RaceArbiter(60_000, 30_000, tracked, sink);
            CompletableFuture<NluHit> offline = new CompletableFuture<>();
            CompletableFuture<Reply> llm = CompletableFuture.completedFuture(Reply.ofText("llm"));
            CompletableFuture<ArbiterDecision> decision = trackedArbiter.decide(offline, llm, ctx, "utt-timer");
            sleep(30); // 让 LLM 进入宽限期调度
            offline.complete(hit("打开空调"));
            assertEquals("nlu_won", decision.join().reason());
            assertTrue(tracked.getQueue().isEmpty(), "仲裁胜出后 safety/grace 定时器应立即取消并移出队列");
        } finally {
            tracked.shutdownNow();
        }
    }
}
