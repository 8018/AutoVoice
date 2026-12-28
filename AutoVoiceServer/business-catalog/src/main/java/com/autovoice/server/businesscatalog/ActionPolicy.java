package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.tools.FunctionTool;

import java.util.List;
import java.util.Set;

/** Immutable decision from one trusted input and the current tool ceiling. Never cache across turns. */
public final class ActionPolicy {
    public static final String DEFAULT_PROMPT =
            "你是车载语音助手。仅车窗调用 car_control，空调由独立服务处理，不得声称已经执行空调操作；导航遵守本轮提供的工具与候选确认规则。"
                    + "其他回答简短自然，不超过两句。";
    public static final String CLARIFICATION = WindowCommand.CLARIFICATION;
    // Without an independent transcript a bare "already opened" is not safe either.
    public static final ActionPolicy NONE = new ActionPolicy(WindowCommand.NONE, "", null, true);
    private static final String GRANTS = ActionPolicy.class.getName();

    // The model may narrow a turn's ceiling, never authorize an action. No transcript or
    // model verdict crosses this boundary. The gateway parses its own evidence again.
    private static final class Grants implements SessionContext.Attribute {
        // null means no lease has been observed. NONE is an irreversible denial.
        volatile WindowCommand leased;

        synchronized WindowCommand intersect(WindowCommand candidate) {
            if (leased == null) leased = candidate;
            else if (leased != candidate) leased = WindowCommand.NONE;
            return leased;
        }
    }

    private final WindowCommand command;
    private final String constraint;
    private final boolean checkImplicit;
    private final Set<FunctionTool> snapshot;

    private ActionPolicy(WindowCommand command, String constraint, Set<FunctionTool> snapshot, boolean checkImplicit) {
        this.checkImplicit = checkImplicit;
        this.snapshot = snapshot;
        this.command = command;
        this.constraint = constraint;
    }

    /** Install before starting the provider, including streaming ASR opened during capture. */
    public static SessionContext beginTurn(SessionContext context) {
        return context.withAttr(GRANTS, new Grants());
    }

    private static Grants grants(SessionContext context) {
        return context != null && context.attrs().get(GRANTS) instanceof Grants g ? g : null;
    }

    public static ActionPolicy current(String input, SessionContext context) {
        var grants = grants(context);
        var requested = WindowCommand.from(input);
        return evaluate(input, grants != null && grants.leased == requested ? requested : WindowCommand.NONE, null);
    }

    /** Standalone business adapters have no gateway turn to carry a lease. */
    public static SessionContext ensureTurn(String input, SessionContext context) {
        return context != null && grants(context) == null && WindowCommand.from(input) != WindowCommand.NONE
                ? beginTurn(context) : context;
    }

    /** A rewritten business fallback cannot supply new evidence to the model. */
    public static SessionContext modelContext(String original, String forwarded, SessionContext context) {
        if (context == null || java.util.Objects.equals(original, forwarded)) return context;
        context = context.withAttr("reactInputRewritten", true);
        if (WindowCommand.from(original) == WindowCommand.from(forwarded)) return context;
        var restricted = new Grants();
        restricted.leased = WindowCommand.NONE;
        return context.withAttr(GRANTS, restricted);
    }

    /** Only the leased request snapshot, after routing and tool filtering, can retain this grant. */
    public static ActionPolicy forRequest(String input, SessionContext context, List<FunctionTool> tools) {
        var snapshot = Set.copyOf(tools);
        boolean enabled = snapshot.stream().anyMatch(t -> controlsVehicle(t.name()));
        var grants = grants(context);
        var requested = enabled ? WindowCommand.from(input) : WindowCommand.NONE;
        if (grants != null) requested = grants.intersect(requested);
        return evaluate(input, requested, snapshot);
    }

    private static ActionPolicy evaluate(String input, WindowCommand command, Set<FunctionTool> snapshot) {
        String constraint = command == WindowCommand.NONE && input != null && input.contains("窗")
                ? "\n本轮未授权车窗操作。保持车窗现状，不调用车控，不推断当前开关状态或声称执行了操作。" : "";
        return new ActionPolicy(command, constraint, snapshot,
                input == null || input.isBlank() || WindowCommand.mentionsWindow(input));
    }

    public static boolean controlsVehicle(String name) {
        return VehicleAgentTools.CAR_CONTROL.equals(name);
    }

    public String promptConstraint() { return constraint; }
    public List<FunctionTool> visible(List<FunctionTool> tools) {
        return command.visible(snapshot == null ? List.copyOf(tools) : tools.stream().filter(snapshot::contains).toList());
    }

    public boolean permitsReply(Reply reply) {
        return permitsOutput(reply.intent(), reply.speakText()) && permitsOutput(reply.intent(), reply.text());
    }
    public Reply guard(Reply reply) {
        if (!permitsReply(reply)) return Reply.ofText(CLARIFICATION);
        var intent = reply.intent();
        if (intent == null || !"window".equals(intent.domain())) return reply;
        // Only the checked action supplies the receipt. Synthesise it locally
        // instead of forwarding provider prose or an unverifiable audio payload.
        String speech = SpeakTexts.speak(intent);
        return reply.candidate() == null ? Reply.ofAction(intent, speech)
                : Reply.fromCandidate(reply.candidate(), reply.candidate().turnId(), speech);
    }
    public boolean permits(Intent intent) { return command.permits(intent); }
    public boolean permitsOutput(Intent intent, String speech) {
        return command.permitsOutput(intent, speech, checkImplicit);
    }
}
