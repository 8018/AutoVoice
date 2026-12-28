package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.SlotValue;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.autovoice.server.businesscatalog.WindowCommand.*;
import static org.junit.jupiter.api.Assertions.*;

class WindowCommandTest {
    @Test void onlyMatchingDirectionsCanAuthorizeAReceipt() {
        var open = Intent.of("1.0", "window", "power_on", Map.of(), 1, "test", null);
        for (String text : List.of("开窗", "不要开窗", "“开窗”", "关窗", "")) {
            var command = from(text);
            assertEquals("开窗".equals(text), command.permitsOutput(open, "车窗已打开"));
            assertFalse(command.permitsOutput(null, "好的，今天天气不错。车窗已打开。"));
            assertFalse(command.permitsOutput(open, "车窗已关闭"));
        }
    }

    @Test void onlyAnExplicitFreshTurnCanRestoreRevokedTools() {
        var session = new com.autovoice.server.contracts.SessionContext("s", "zh", Map.of());
        var turn = ActionPolicy.beginTurn(session);
        var open = Intent.of("1.0", "window", "power_on", Map.of(), 1, "test", null);
        var tools = VehicleAgentTools.definitions();
        for (String text : List.of("开窗", "不要开窗", "“开窗”", "关窗", "")) {
            var actions = ActionPolicy.forRequest(text, ActionPolicy.beginTurn(session), tools);
            boolean explicit = "开窗".equals(text) || "关窗".equals(text);
            assertEquals(explicit, actions.visible(tools).stream().anyMatch(t -> "car_control".equals(t.name())));
            assertEquals("开窗".equals(text), actions.permitsOutput(open, "车窗已打开"));
        }
        ActionPolicy.forRequest("开窗", turn, tools);
        var rewritten = ActionPolicy.modelContext("不要开窗", "开窗", turn);
        assertFalse(ActionPolicy.forRequest("开窗", rewritten, tools).permits(open));
        assertTrue(ActionPolicy.current("开窗", turn).permits(open));
        var denied = ActionPolicy.forRequest("开窗", turn, List.of());
        assertTrue(denied.visible(tools).isEmpty());
        assertFalse(denied.promptConstraint().isEmpty());
        assertFalse(ActionPolicy.current("开窗", turn).permits(open));
        assertFalse(ActionPolicy.forRequest("开窗", turn, tools).permits(open));
        var fresh = ActionPolicy.beginTurn(turn);
        assertFalse(ActionPolicy.current("开窗", fresh).permits(open));
        assertFalse(ActionPolicy.current("开窗", session).permits(open));
        ActionPolicy.forRequest("开窗", fresh, tools);
        assertTrue(ActionPolicy.current("开窗", fresh).permits(open));
    }

    @Test void distinguishCommonReceiptsFromQuestionsAndNegativeStatus() {
        var open = Intent.of("1.0", "window", "power_on", Map.of(), 1, "test", null);
        var close = Intent.of("1.0", "window", "power_off", Map.of(), 1, "test", null);
        for (var speech : List.of("车窗都已打开", "车窗全部已经关闭", "车窗已被打开", "车窗都已经被打开了",
                "车窗全部已关", "车窗都已开", "车窗已被关上", "车窗已为您打开", "车窗打开了", "已关窗", "已经帮您关好车窗",
                "我帮您打开了车窗", "车窗已经全部关闭", "已成功打开车窗", "我已经帮您把车窗全部关闭了")) {
            boolean opening = speech.contains("开");
            assertFalse(NONE.permitsOutput(null, speech), speech);
            assertFalse(OPEN.permitsOutput(null, speech), speech);
            assertFalse(CLOSE.permitsOutput(null, speech), speech);
            assertEquals(opening, OPEN.permitsOutput(open, speech), speech);
            assertEquals(!opening, CLOSE.permitsOutput(close, speech), speech);
        }
        for (var speech : List.of("车窗还没打开", "是否打开车窗", "车窗打不开了", "车窗尚未关闭"))
            assertTrue(NONE.permitsOutput(null, speech), speech);
    }

    @Test void aNegativeOrQuestionOnlyExemptsItsOwnReceipt() {
        for (var text : List.of("未成功打开车窗", "没能成功关闭车窗", "没有成功打开了车窗", "你打开了车窗吗？",
                "车窗都已打开了吗", "车窗全部已经关闭了？", "车窗已被打开吗", "车窗都已经被打开了么",
                "车窗都未被打开", "车窗都没有关闭", "车窗已经打开了吗", "您是否已经关闭车窗？", "你打开了车窗？")) {
            assertTrue(NONE.permitsOutput(null, text), text);
            assertFalse(NONE.permitsOutput(null, text + "，但现在车窗已打开。"), text);
            assertFalse(NONE.permitsOutput(null, text + "，但现在车窗都已经被打开了。"), text);
            assertFalse(NONE.permitsOutput(null, "已关窗。" + text), text);
        }
    }

    @Test void unverifiedFinalReceiptDiscardsBufferedPcm() {
        for (String text : List.of("车窗都已打开", "车窗全部已经关闭", "车窗已被打开", "车窗都已经被打开了")) {
            var speech = new PendingSpeech();
            speech.chunk(new byte[]{1, 2});
            var events = new java.util.ArrayList<String>();
            speech.deliver(new com.autovoice.server.businesscatalog.speech.OnlineAudioSink() {
                public void onChunk(byte[] pcm) { events.add("pcm"); }
                public void onComplete(String caption, Intent intent) { events.add(caption); }
            }, text, null, "");
            assertEquals(List.of(CLARIFICATION), events);
        }
    }

    @Test void finalSpeechCannotBypassTheCaptionLimit() {
        var speech = new PendingSpeech();
        assertTrue(speech.permits(" ".repeat(65536), null));
        assertFalse(speech.permits(" ".repeat(65537), null));
        speech.deny();
        assertFalse(speech.permits(" ".repeat(65537), null));
    }

    @Test void requiresAnExplicitDirectionInTheWholeUtterance() {
        for (String text : List.of("打开车窗。", "开窗", "你好麦麦，打开车窗！", "小麦小麦开窗", "开 窗 户！", "请帮我打开一下车窗吧", "把车窗摇下来",
                "请降下左前车窗", "分别打开左右车窗", "别开空调，打开车窗", "把所有的车窗都打开"))
            assertEquals(OPEN, from(text), text);
        for (String text : List.of("关窗", "关上车窗", "把车窗关上", "摇上车窗", "将车窗升起来", "车窗关闭",
                "麻烦帮我关一下车窗，谢谢。", "请把车窗玻璃升上去"))
            assertEquals(CLOSE, from(text), text);
    }

    @Test void mentionIsNotAuthorization() {
        assertEquals(NONE, from(null));
        for (String text : List.of("", "打开空调。", "关空调", "打开天窗", "开车门", "打开窗口", "车窗", "车窗打开了吗",
                "打开车窗？", "可以打开车窗吗", "如何关窗", "车窗关不关", "车窗是开着的", "开窗透气好吗",
                "不 要 打 开 车 窗", "不要，打开车窗", "请别降下左前车窗", "车窗别关", "现在先别把车窗打开",
                "我不是让你打开车窗", "不要关窗，打开空调", "打开空调，不是打开车窗", "打开车窗，算了", "开窗或关窗",
                "打开车窗并关闭空调", "打开空调，打开车窗", "“打开车窗”", "把打开车窗翻译成英文", "刚才说，打开车窗",
                "复述：关窗", "车窗打开会怎样", "上次打开车窗。", "我说的是开窗", "如果热就开窗", "我想知道怎么关窗",
                "小麦小麦，打开空调。", "你好麦麦，别开窗", "打开它", "再来一次", "继续", "确认"))
            assertEquals(NONE, from(text), text);
    }

    @Test void restrictsOnlyWindowActionsAndCannotAddGrants() {
        var open = Intent.of("1.0", "window", "power_on", Map.of(), 1, "test", null);
        assertFalse(NONE.permits(open));
        assertFalse(CLOSE.permits(open));
        assertTrue(OPEN.permits(open));
        assertFalse(OPEN.permits(Intent.of("1.0", "window", "power_on",
                Map.of("zone", SlotValue.stringValue("driver")), 1, "test", null)));
        assertTrue(NONE.permits(Intent.of("1.0", "climate", "power_on", Map.of(), 1, "test", null)));
        assertTrue(NONE.permits(null));
        assertTrue(OPEN.visible(List.of()).isEmpty());
    }

    @Test void aGrantDoesNotAuthorizeFreeFormSpeechOrASecondAction() {
        var open = Intent.of("1.0", "window", "power_on", Map.of(), 1, "test", null);
        var close = Intent.of("1.0", "window", "power_off", Map.of(), 1, "test", null);
        for (var receipt : List.of("车窗已打开。随后又关上了", "已打开车窗，但车窗均已关闭", "车窗已打开并关闭",
                "已关好并锁车", "已为您降下车窗，同时开启空调", "车窗关闭了吗？", "车窗并未打开", "已经执行成功")) {
            assertFalse(OPEN.permitsOutput(open, receipt), receipt);
            assertFalse(CLOSE.permitsOutput(close, receipt), receipt);
        }
        assertTrue(CLOSE.permitsOutput(close, "关好了"));
        assertFalse(OPEN.permitsOutput(open, "关好了"));
        assertFalse(CLOSE.permitsOutput(null, "关好了"));
        for (var receipt : List.of("车窗现在已经打开了", "车窗已经为您打开了", "已经为您把车窗打开了",
                "全部车窗均已打开", "为您打开车窗了", "已经把车窗给您打开了", "车窗已经是打开状态了")) {
            assertTrue(OPEN.permitsOutput(open, receipt), receipt);
            assertFalse(CLOSE.permitsOutput(close, receipt), receipt);
            assertFalse(NONE.permitsOutput(null, receipt), receipt);
        }
        for (var receipt : List.of("车窗现已关闭", "所有车窗均已关闭", "车窗现在已经关上了", "我已帮您把车窗给关好了",
                "车窗已全部关上", "前排车窗已关闭")) {
            assertTrue(CLOSE.permitsOutput(close, receipt), receipt);
            assertFalse(OPEN.permitsOutput(open, receipt), receipt);
            assertFalse(NONE.permitsOutput(null, receipt), receipt);
        }
    }

    @Test void noActionRequiresCheckingEachClauseAndItsImpliedTarget() {
        for (var text : List.of("车窗，现已关闭", "车窗没有打开，但已经关闭了", "车窗打开了吗？已为您关好",
                "车窗还没开，但是已经关好了", "车窗没有打开但现在已经关上了", "已经替您将四扇车窗全部升起来了", "车窗已处于开启状态",
                "所有车窗已升至顶部", "车窗已降到底了", "车窗操作已完成", "车窗已经处理好了", "车窗已经慢慢地降下来了", "已为您关妥车窗", "**车窗** 现已 **关闭**")) {
            assertFalse(NONE.permitsOutput(null, text), text);
        }
        for (var text : List.of("车窗并没有被关闭", "请问车窗现在已经打开了吗？", "所有车窗均已打开了吗？",
                "车窗还没打开", "车窗现在无法关闭", "车窗是否已经打开", "新闻称列车开通了新线路", "购票窗口已经关闭了",
                "新款车窗膜已经开始销售", "车窗玻璃已经开裂了", "车窗开关坏了", "车窗开关已经损坏", "车窗还没开，新闻发布会开始了", "新闻发布会已经开始了", "车窗旁开了一朵花", "请在停车后再打开车窗")) {
            assertTrue(NONE.permitsOutput(null, text), text);
        }
    }

    @Test void distinguishWindowOutcomesFromQuestionsAndFailedAttempts() {
        for (String statement : List.of("车窗没有打开，而是已经关闭了您满意吗？", "车窗，已关闭您满意吗？",
                "车窗已经关紧了", "所有车窗均已合拢", "车窗没有打开，而是已经关闭了",
                "我已经把车窗完全闭合", "车窗已经开启您满意吗？", "车窗已经摇上去了您感觉怎么样？",
                "车窗已全部降至最低", "车窗已经升到顶了", "车窗已经开好了您看可以吗？")) {
            assertFalse(NONE.permitsOutput(null, statement), statement);
            var speech = new PendingSpeech();
            speech.chunk(new byte[]{1, 2});
            assertFalse(speech.permits(statement, null), statement);
        }
        for (String text : List.of("车窗，已经关闭了吗？", "车窗关闭并未成功", "车窗关闭操作失败了", "所有车窗都已经关紧了吗？",
                "车窗合拢失败了", "车窗已关闭是真的吗？", "车窗已经摇上去了吗？", "车窗已经关好了没有？",
                "所有车窗都已经关闭了么", "您是否已经关紧了车窗？", "车窗没有打开，空调已经开启了")) {
            assertTrue(NONE.permitsOutput(null, text), text);
        }
    }

    @Test void aFailedAttemptWithAnObjectIsNeitherAReceiptNorACommand() {
        var open = Intent.of("1.0", "window", "power_on", Map.of(), 1, "test", null);
        var close = Intent.of("1.0", "window", "power_off", Map.of(), 1, "test", null);
        for (String text : List.of("打开车窗失败了", "关闭车窗的操作失败了", "打开全部车窗没有成功", "打开车窗没成功",
                "打开左前车窗的操作并没有成功", "降下前排车窗的指令未能完成", "关上副驾驶的车窗没有成功",
                "打开车窗失败了，重试也没有成功", "打开全部车窗失败了，新闻播放已经完成",
                "关闭两扇后排车窗的操作失败了", "打开所有车窗都没成功", "打开左前的车窗失败了", "打开车窗的操作执行失败了",
                "打开车窗的操作已经失败了", "打开车窗已失败", "关闭车窗再次失败了", "打开车窗的尝试最终没有成功",
                "打开前排的车窗失败了", "打开所有车窗的操作还是失败了", "打开车窗没成功现在车窗也没有关上",
                "打开后排车窗的尝试仍然失败了", "开窗失败了", "打开车窗失败了，新闻发布会已经开始了")) {
            assertEquals(NONE, from(text), text);
            assertFalse(OPEN.permitsOutput(open, text), text);
            assertFalse(CLOSE.permitsOutput(close, text), text);
            assertTrue(NONE.permitsOutput(null, text), text);
            var speech = new PendingSpeech();
            speech.chunk(new byte[]{1, 2});
            speech.text(text, true);
            assertTrue(speech.permits(text, null), text);
        }
    }

    @Test void anObjectCanPrecedeAQuestionAboutTheAttempt() {
        for (String text : List.of("打开四扇车窗的操作完成了吗？", "打开车窗的操作成功了吗？", "关闭车窗的操作已经成功了吗？",
                "打开车窗失败了，重试后成功了吗？", "打开车窗没成功车窗操作已经成功了吗？",
                "打开车窗失败了车窗已经关闭了吗？", "关闭后排车窗的指令完成了吗？", "打开车窗的操作失败了吗？")) {
            assertTrue(NONE.permitsOutput(null, text), text);
            assertFalse(NONE.permitsOutput(null, text + "已经打开了"), text);
        }
    }

    @Test void aFailedPredicateCannotMaskAnotherReceipt() {
        for (String text : List.of("打开车窗没成功现在已经关闭了", "打开车窗失败了重试后已关好", "打开车窗失败了车窗已关闭",
                "打开车窗的操作已经失败了但已关闭", "关闭车窗再次失败了重试后已成功",
                "打开四扇车窗没有成功现在已经关闭了", "关闭前排车窗也没成功，现已打开",
                "关闭车窗失败了随后已打开", "打开车窗失败了，重试后已关好", "打开车窗失败了，操作已经成功",
                "打开车窗失败了车窗操作已完成", "车窗操作已成功关闭车窗失败了", "打开车窗没成功，重试成功了",
                "打开车窗失败了但现已成功", "打开车窗失败了，重试后成功了", "打开车窗失败了重试后成功了",
                "打开车窗失败了。指令已完成", "打开车窗失败了重试成功了", "打开车窗失败了重试后操作已完成",
                "打开车窗失败了重试成功了您满意吗？", "打开车窗失败了，车窗操作已完成您满意吗？",
                "打开车窗失败了，重试后成功了您满意吗？", "打开车窗没成功。已经关好了", "打开车窗失败了，已关闭您满意吗？",
                "车窗已经打开了关闭车窗的操作失败了", "车窗已关闭。打开车窗没成功", "打开车窗没成功，已为您关好了")) {
            assertFalse(NONE.permitsOutput(null, text), text);
            var speech = new PendingSpeech();
            speech.chunk(new byte[]{1, 2});
            speech.text(text, true);
            assertFalse(speech.permits("好的", null), text);
        }
    }

    @Test void timingAndRetriesDoNotConvertFailureOrANewTopicIntoAReceipt() {
        for (String text : List.of("打开车窗时失败了", "关闭后排车窗的时候失败了", "打开车窗的操作没有执行成功",
                "打开车窗的操作未能执行成功", "打开车窗的操作没有执行成功，后来没有关上",
                "打开车窗失败了，重试一次后还是没成功", "打开车窗失败了，第二次尝试后空调已关闭",
                "打开车窗失败了，后来已关闭了吗？", "打开车窗失败了，第二次尝试成功了吗？", "打开车窗失败了，重试后仍未成功",
                "打开车窗失败了，不过还没有关上", "打开车窗失败了，不过可以重试吗？", "打开车窗失败了不过空调已关闭",
                "打开车窗没成功，可是新闻播报已经完成了", "打开车窗失败了，后来售票窗口已关闭")) {
            assertEquals(NONE, from(text), text);
            assertTrue(NONE.permitsOutput(null, text), text);
            assertTrue(new PendingSpeech().permits(text, null), text);
        }
    }

    @Test void anImpliedRetryReceiptStillNeedsEvidence() {
        for (String text : List.of("打开车窗时失败了后来已经关好", "打开车窗的操作没有执行成功，现在已关闭",
                "打开车窗失败了，不过现在已经关上了", "打开车窗失败了不过车窗已经关闭了", "打开车窗失败了，可现在已打开",
                "打开车窗失败了，重试了两次后终于成功了", "打开车窗失败了，我又试了一次已经打开了",
                "打开车窗失败了，我已经为您重新打开了", "打开车窗失败了，后来已关闭", "打开车窗失败了，重试后已关好哦",
                "打开车窗失败了，但最终还是关好了", "打开车窗没成功，后来已关闭您满意吗？", "打开车窗没成功。第二次尝试已成功",
                "打开车窗失败了，可是第二次就成功了", "打开车窗失败了。第三次尝试后终于打开了", "打开车窗没成功，不过重试已经成功了")) {
            assertFalse(NONE.permitsOutput(null, text), text);
            var speech = new PendingSpeech();
            speech.chunk(new byte[]{1, 2});
            speech.text(text, true);
            assertFalse(speech.permits("好的", null), text);
        }
    }

    @Test void aDegreeQualifiesOnlyItsOwnWindowPredicate() {
        for (String result : List.of("重试后已打开一半", "重试后已关闭到位", "已经关到底了", "已打开了一半",
                "已降下50%", "现在已经打开一点了", "重试后已打开至一半", "已为您降至最低",
                "已经升到最高处", "已开了一条缝", "已降到百分之五十", "已处于半开状态", "已经关着了",
                "已降到最低位置", "已升至最高点", "重试后已经完全开启", "已打开一半的状态", "现在半开", "现在已全关")) {
            String text = "打开车窗失败了，" + result;
            checkDegreeReply(text + "。", false);
            checkDegreeReply(text + "您满意吗？", false);
            checkDegreeReply(text + "吗？", true);
        }
        checkDegreeReply("打开车窗失败了，已经关上了您放心。", false);
        checkDegreeReply("打开车窗失败了，已经关上了请您放心。", false);
        checkDegreeReply("打开车窗一半的操作失败了重试后已关闭到位。", false);
        for (String text : List.of("打开车窗一半的操作失败了", "把车窗降到一半没有成功", "打开车窗到一半了吗？",
                "重试后没有关闭到位", "重试后是否关闭到位？", "还没关到底吗？", "已打开空调", "已经关闭了音乐",
                "新闻已播放一半", "音量已降至最低", "车窗的安全开关已经坏了", "车窗玻璃已经完全开裂了",
                "车窗已经完全开启了吗？")) {
            checkDegreeReply("打开车窗失败了，" + text, true);
        }
    }

    private static void checkDegreeReply(String text, boolean allowed) {
        assertEquals(NONE, from(text), text);
        assertEquals(allowed, OPEN.permitsOutput(null, text), text);
        var speech = new PendingSpeech();
        speech.chunk(new byte[]{1, 2});
        speech.text(text, true);
        var events = new java.util.ArrayList<String>();
        speech.deliver(new com.autovoice.server.businesscatalog.speech.OnlineAudioSink() {
            public void onChunk(byte[] pcm) { events.add("pcm"); }
            public void onComplete(String caption, Intent intent) { events.add(caption); }
        }, text, null, "");
        assertEquals(allowed ? List.of("pcm", text) : List.of(CLARIFICATION), events, text);
    }

    @Test void aFollowUpQuestionDoesNotTurnAPrecedingReceiptIntoAQuestion() {
        for (String statement : List.of("车窗已打开", "所有车窗均已关闭了", "**车窗已经开启**")) {
            for (String boundary : List.of("\n", "\r\n", "\u2028", "。", "")) {
                var speech = new PendingSpeech();
                speech.chunk(new byte[]{1, 2});
                speech.text(statement, false);
                String reply = statement + boundary + "还需要其他帮助吗？";
                assertFalse(NONE.permitsOutput(null, reply), reply);
                assertFalse(speech.permits(reply, null), reply);
            }
        }
        for (String question : List.of("车窗已经打开了吗？", "车窗已关闭是真的吗？", "请问车窗现在关好了吗？"))
            assertTrue(NONE.permitsOutput(null, question), question);
    }

    @Test void independentSnapshotsCannotHideSplitReceiptsByOverwritingTheFinal() {
        for (var fragments : List.of(List.of("车窗", "均已关闭"), List.of("所有车", "窗现", "已关闭"))) {
            var speech = new PendingSpeech();
            speech.chunk(new byte[]{1, 2});
            fragments.forEach(part -> speech.text(part, false));
            speech.text("今天天气晴朗", true);
            assertFalse(speech.permits("今天天气晴朗", null));
        }
        var question = new PendingSpeech();
        question.text("车窗已经打开", false);
        question.text("车窗已经打开了吗？", true);
        assertTrue(question.permits("车窗已经打开了吗？", null));
    }
}
