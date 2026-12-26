package com.autovoice.server.speechclassic;

import com.autovoice.server.contracts.dialogue.BusinessDialogue.BusinessContext;
import com.autovoice.server.contracts.dialogue.BusinessDialogue;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.businesscatalog.NavigationTurns;
import com.autovoice.server.contracts.dialogue.Reply;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.businesscatalog.BusinessTurn;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** The Omni business delegate leaves all chat routing to its caller. */
public enum ChatEntryPolicy {
    DELEGATED, DISABLED, ENABLED;

    private static final Pattern SEPARATORS = Pattern.compile("[\\p{P}\\p{Z}\\s]+");
    private static final Set<String> COMMANDS = Set.of("进入闲聊", "进入闲聊模式", "陪我聊会天",
            "陪我聊会儿天", "陪我聊天", "陪我聊聊天", "我们聊聊天吧");
    private static final System.Logger LOG = System.getLogger(ChatEntryPolicy.class.getName());

    Optional<Reply> reply(String text, SessionContext context, String turnId, boolean voice) {
        if (this == DELEGATED || !COMMANDS.contains(SEPARATORS.matcher(text).replaceAll(""))) {
            return Optional.empty();
        }
        boolean pending = pendingTask(context);
        LOG.log(System.Logger.Level.INFO, "chat_entry turn={0} enabled={1} voice={2} pending={3}",
                Integer.toHexString(java.util.Objects.hashCode(turnId)), this == ENABLED, voice, pending);
        if (pending) return Optional.of(Reply.ofText("请先完成或取消当前任务，再进入闲聊。"));
        if (this == DISABLED) return Optional.of(Reply.ofText("实时闲聊尚未启用。"));
        if (!voice) return Optional.of(Reply.ofText("请用语音说“进入闲聊”。"));
        return Optional.of(Reply.ofAction(Intent.of("1.0", "conversation", "enter_chat",
                Map.of(), 1.0, "classic-chat-router", null), "正在连接闲聊。"));
    }

    private static boolean pendingTask(SessionContext context) {
        if (context == null) return false;
        if (context.attrs().get(BusinessDialogue.ATTR_CONTEXT) instanceof BusinessContext) return true;
        if (context.attrs().get(NavigationTurns.INPUT) instanceof NavigationTurns.Input input
                && (input.base() != null || input.expectationId() != null)) return true;
        var turn = BusinessTurn.from(context);
        return turn != null && (turn.navigation().containsKey("expectation")
                || turn.navigation().containsKey("pendingEdit"));
    }
}
