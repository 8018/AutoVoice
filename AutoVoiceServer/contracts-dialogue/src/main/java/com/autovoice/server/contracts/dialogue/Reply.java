package com.autovoice.server.contracts.dialogue;
import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.SemanticCandidate;
import com.autovoice.server.contracts.SessionContext;
import com.autovoice.server.contracts.WireSnapshot;

import java.util.List;
import java.util.Map;

/**
 * 回复，单类 + kind 字段；类型化 dialogue 与旧 text/audio/action 互斥。
 *
 * <p>访问器语义（供网关消费）：</p>
 * <ul>
 *   <li>text 回复：{@code text()} / {@code speakText()} 可取，其余访问器返回 null；</li>
 *   <li>audio 回复：{@code mime()} / {@code data()} 可取；</li>
 *   <li>action 回复：{@code intent()} / {@code speakText()} 可取。</li>
 * </ul>
 *
 * <p>所有"不属于本 kind"的访问器均返回 null 而非抛异常，便于网关按 kind 分支后安全读取。</p>
 */
public record Reply(String kind, String text, String speakText, String mime, byte[] data,
                    Intent intent, DialogueProposal dialogue, SemanticCandidate candidate,
                    NavigationProposal navigation) {
    public record NavigationBase(String taskId, long revision, String interactionId) {}
    public record NavigationProposal(String turnId, NavigationBase base, String kind, String purpose, List<String> preferences,
                    List<String> requirements, String queryRef, List<Map<String,Object>> stops) {
        public NavigationProposal {
            preferences = List.copyOf(preferences);
            requirements = List.copyOf(requirements);
            stops = WireSnapshot.snapshotStops(stops);
        }
    }

    public static final String MARKDOWN = "markdown_reply";

    public static boolean supportsMarkdown(SessionContext context) {
        return context != null && Boolean.TRUE.equals(context.attrs().get(MARKDOWN));
    }

    private Reply(String kind, String text, String speakText, String mime, byte[] data, Intent intent) {
        this(kind, text, speakText, mime, data, intent, null);
    }

    private Reply(String kind, String text, String speakText, String mime, byte[] data, Intent intent, DialogueProposal dialogue) {
        this(kind, text, speakText, mime, data, intent, dialogue, null);
    }

    private Reply(String kind, String text, String speakText, String mime, byte[] data, Intent intent,
                  DialogueProposal dialogue, SemanticCandidate candidate) {
        this(kind, text, speakText, mime, data, intent, dialogue, candidate, null);
    }

    @Override public byte[] data() { return data == null ? null : data.clone(); }

    public Reply {
        data = data == null ? null : data.clone();
        // Keep the original factories' mutually exclusive payloads on direct construction too.
        boolean valid = switch (kind) {
            case "dialogue" -> dialogue != null && navigation == null && candidate == null;
            case "navigation" -> navigation != null && dialogue == null && candidate == null;
            case "action", "text", "audio" -> dialogue == null && navigation == null;
            default -> false;
        };
        if (candidate != null) {
            valid &= switch (candidate.result()) {
                case SemanticCandidate.Action a -> a.intent().equals(intent);
                case SemanticCandidate.Text t -> intent == null && t.text().equals(speakText)
                        && ("audio".equals(kind) || t.text().equals(text));
                default -> false;
            };
        }
        if (!valid || (!"audio".equals(kind) && (data != null || mime != null))
                || (!"text".equals(kind) && text != null)
                || (intent != null && !"action".equals(kind) && !"audio".equals(kind))
                || ((dialogue != null || navigation != null) && speakText != null))
            throw new IllegalArgumentException("inconsistent reply payload");
    }

    @Override public String toString() { return "Reply[kind=" + kind + "]"; }

    public static Reply ofDialogue(DialogueProposal dialogue) {
        return new Reply("dialogue", null, null, null, null, null, java.util.Objects.requireNonNull(dialogue));
    }

    public static Reply ofNavigation(NavigationProposal proposal) {
        return new Reply("navigation", null, null, null, null, null, null, null,
                java.util.Objects.requireNonNull(proposal));
    }

    public static Reply fromCandidate(SemanticCandidate candidate, String expectedTurn, String speakText) {
        if (!candidate.turnId().equals(expectedTurn)) throw new IllegalArgumentException("stale candidate");
        if (candidate.result() instanceof SemanticCandidate.Action a)
            return new Reply("action", null, speakText, null, null, a.intent(), null, candidate);
        if (candidate.result() instanceof SemanticCandidate.Text t)
            return new Reply("text", t.text(), t.text(), null, null, null, null, candidate);
        throw new IllegalArgumentException("non-selectable semantic result");
    }

    public static Reply ofText(String text) {
        // speakText 与 text 一致，匹配 fixture 中 text 形态含 speakText 的惯例
        return new Reply("text", text, text, null, null, null);
    }

    public static Reply ofAudio(String mime, byte[] data) {
        return new Reply("audio", null, null, mime, data, null);
    }

    /** S2S 音频回复；可同时携带最终口语文本和需由端侧执行一次的 intent。 */
    public static Reply ofAudio(String mime, byte[] data, String speakText, Intent intent) {
        return new Reply("audio", null, speakText, mime, data, intent);
    }

    public static Reply ofAction(Intent intent, String speakText) {
        return new Reply("action", null, speakText, null, null, intent);
    }
}
