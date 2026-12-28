package com.autovoice.server.skillmcp;

import com.autovoice.server.contracts.tools.FunctionTool;
import com.autovoice.server.agentloop.ReadTurn;
import com.autovoice.server.agentloop.ReadTurn.FailureKind;
import java.time.Instant;
import java.util.*;
import java.util.function.Predicate;

import static com.autovoice.server.skillmcp.ReadEvidence.*;

/** Single model-worker owner. Dispatch workers only read the immutable accepted batch. */
final class VerifiedReadTurn implements ReadTurn {
    private final Questions q;
    private final List<FunctionTool> tools;
    private final Instant anchor;
    private final boolean observeOnly;
    private final Predicate<String> authorized;
    private final ForecastFormat weatherFormat;
    private final Map<String,Evidence> facts = new HashMap<>();
    private final Set<String> attempted = new HashSet<>();
    private final Set<String> seenIds = new HashSet<>();
    private volatile Map<String,String> batch = Map.of();
    private final Set<String> claimed = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Map<String,String> feedback = new HashMap<>();
    private String retry;
    private boolean retryUsed;

    VerifiedReadTurn(Questions questions, List<FunctionTool> tools, Instant anchor, boolean observeOnly,
                     Predicate<String> authorized) {
        this(questions, tools, anchor, observeOnly, authorized, ForecastFormat.DAILY);
    }

    VerifiedReadTurn(Questions questions, List<FunctionTool> tools, Instant anchor, boolean observeOnly,
                     Predicate<String> authorized, ForecastFormat weatherFormat) {
        this.weatherFormat = weatherFormat;
        this.q = questions;
        this.tools = List.copyOf(tools);
        this.anchor = anchor;
        this.observeOnly = observeOnly;
        this.authorized = authorized;
    }

    @Override public boolean observeOnly() { return observeOnly; }

    private boolean weatherOpen() {
        if (q.condition() == null) return true;
        var date = facts.get(D);
        return date != null && date.target().getDayOfWeek() == q.condition();
    }

    private boolean pending(String key) {
        return !attempted.contains(key) || key.equals(retry);
    }

    private List<String> cities() {
        return weatherOpen() && !q.needsMetric() ? q.cities().stream().filter(this::pending).toList() : List.of();
    }

    private boolean available(String name) {
        return (D.equals(name) ? q.dateOffset() >= 0 && pending(D) : W.equals(name) && !cities().isEmpty())
                && authorized.test(name);
    }

    @Override public List<FunctionTool> visibleTools() {
        return tools.stream().filter(t -> t.executionTraits().readOnly() && available(t.name())).toList();
    }

    @Override public String guidance() {
        var parts = new ArrayList<String>();
        for (var tool : visibleTools()) {
            if (D.equals(tool.name())) parts.add(D + " 仅查询 Asia/Shanghai，offsetDays=" + q.dateOffset());
            else parts.add(W + " 仅传 city，每个城市查询一次：" + String.join("、", cities()));
        }
        return parts.isEmpty() ? "没有可补查的项目。" : "只查询以下未核实项目。" + String.join("。", parts);
    }

    private String target(String name, String args) {
        String key = key(name, args, q.dateOffset());
        if (key == null) return null;
        if (D.equals(name)) return q.dateOffset() >= 0 ? D : null;
        return W.equals(name) && !D.equals(key) && q.cities().contains(key) ? key : null;
    }

    @Override public Check check(List<Call> calls) {
        batch = Map.of();
        claimed.clear();
        if (calls.isEmpty() || calls.size() > 2) return new Check(false, "batch_limit");
        var ids = new HashSet<String>();
        for (var call : calls) {
            if (call.id() == null || call.id().isBlank() || !ids.add(call.id()) || seenIds.contains(call.id()))
                return new Check(false, "invalid_id");
        }
        seenIds.addAll(ids);
        var visible = visibleTools().stream().map(FunctionTool::name).toList();
        var accepted = new HashMap<String,String>();
        for (var call : calls) {
            String key = target(call.name(), call.boundArgs());
            if (key == null || !visible.contains(call.name()) || !pending(key) || accepted.containsValue(key))
                return new Check(false, "outside_pending_targets");
            accepted.put(call.id(), key);
        }
        batch = Map.copyOf(accepted);
        return new Check(true, "");
    }

    boolean claim(String name, String args) {
        return permits(name, args) && claimed.add(target(name, args));
    }

    boolean permits(String name, String boundArgs) {
        String key = target(name, boundArgs);
        return key != null && batch.containsValue(key) && authorized.test(name);
    }

    @Override public String feedback(String id) { return feedback.getOrDefault(id, "unmatched"); }

    @Override public Decision observe(List<Outcome> outcomes) {
        var accepted = batch;
        batch = Map.of();
        feedback.clear();
        String previousRetry = retry;
        var reasons = new ArrayList<String>();
        for (var outcome : outcomes) {
            var call = outcome.call();
            String key = target(call.name(), call.boundArgs());
            if (key == null || (!observeOnly && !key.equals(accepted.get(call.id()))) || !pending(key)) {
                reasons.add("unmatched");
                continue;
            }
            if (key.equals(previousRetry)) retry = null;
            attempted.add(key);
            if (outcome.failure() != null) {
                feedback.put(call.id(),outcome.failure().name());
                reasons.add(outcome.failure().name());
                if (outcome.failure() == FailureKind.TRANSIENT && !retryUsed && !observeOnly) {
                    retry = key;
                    retryUsed = true;
                }
                continue;
            }
            var result = inspect(call.name(), call.boundArgs(), outcome.content(), anchor,
                    D.equals(key) ? q.dateOffset() : q.weatherOffset(), q.compareHigh(), weatherFormat);
            feedback.put(call.id(), result.coverage() == Coverage.VERIFIED
                    ? result.reason() + " " + result.target() + " " + (D.equals(key) ? weekday(result.target())
                        : key + " " + (q.compareHigh() ? result.high() + "℃" : result.condition()))
                    : result.reason());
            reasons.add(result.reason());
            if (result.coverage() == Coverage.VERIFIED) facts.put(key, result);
        }
        String feedback = String.join(",", reasons);
        if (observeOnly) {
            org.slf4j.LoggerFactory.getLogger(VerifiedReadTurn.class).debug("read verification coverage={}", feedback);
            return new Decision(Next.FINISH, feedback, answer());
        }
        Next next = visibleTools().isEmpty() ? Next.FINISH :
                (retry != null && previousRetry == null ? Next.RETRY : Next.CONTINUE);
        return new Decision(next, feedback, answer());
    }

    @Override public Decision reviewAnswer() {
        return new Decision(visibleTools().isEmpty() ? Next.FINISH : Next.CORRECT, guidance(), answer());
    }

    private static String day(int offset) {
        return switch (offset) { case 0 -> "今天"; case 1 -> "明天"; default -> "后天"; };
    }

    @Override public String answer() {
        if (q.needsMetric()) return "请问要比较两地的最高温吗？";
        if (q.fixedReply() != null) return q.fixedReply();
        var parts = new ArrayList<String>();
        var date = facts.get(D);
        if (q.dateOffset() >= 0) {
            String when = day(q.dateOffset());
            if (date == null) parts.add("未能核实" + when + (q.weekday() ? "星期几" : "的日期"));
            else parts.add(when + "是" + (q.weekday() ? weekday(date.target()) :
                    date.target().getMonthValue() + "月" + date.target().getDayOfMonth() + "日"));
        }
        if (q.dateOnly()) return String.join("，", parts) + "。";
        if (!weatherOpen()) {
            if (date != null) parts.add("未查天气");
            return String.join("，", parts) + "。";
        }
        if (q.cities().isEmpty()) {
            parts.add("请问要查哪个城市的天气");
            return String.join("，", parts) + "？";
        }
        for (String city : q.cities()) {
            var forecast = facts.get(city);
            String subject = city + day(q.weatherOffset());
            if (forecast == null) parts.add(subject + (q.compareHigh() ? "的最高温" : "的预报") + "暂时没查到");
            else parts.add(subject + (q.compareHigh() ? "最高温" + forecast.high() + "℃" : forecast.condition()));
        }
        if (q.umbrellaAdvice()) {
            var forecast = facts.get(q.cities().getFirst());
            if (forecast != null && forecast.condition().contains("雨")) parts.add("建议带伞");
        }
        if (q.compareHigh() && q.cities().size() == 2) {
            var a = q.cities().get(0);
            var b = q.cities().get(1);
            if (facts.containsKey(a) && facts.containsKey(b)) {
                int diff = facts.get(a).high() - facts.get(b).high();
                parts.add(diff == 0 ? "两地一样高" : (diff > 0 ? a : b) + "高" + Math.abs(diff) + "℃");
            }
        }
        return String.join("，", parts) + "。";
    }
}
