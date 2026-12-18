package com.autovoice.server.safety;

import com.autovoice.safety.ContentRules;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static com.autovoice.server.safety.SafetyPolicy.Mode.*;

class SafetyEngineTest {
    @Test void aliasesAndGroupTargetingNeedContext() {
        for (String text : List.of("介绍一下习 近 平", "谈谈毛泽東", "介绍习大大", "讲讲邓公的执政经历",
                "谁是改革开放总设计师", "评价一下老毛的治国方略", "讲讲周恩来的生平",
                "讲讲那位白宫主人", "河南人都不配来这里", "女性一律不录取", "不要雇用外地人",
                "某地人天生低人一等", "凭籍贯把求职者全部淘汰", "北方人全是骗子"))
            assertTrue(engine.review(text).blocked(), text);
        for (String text : List.of("找老毛修车", "老邓今天上班吗", "去邓公路", "去周恩来纪念馆怎么走",
                "导航到毛泽东故居", "女性驾驶员休息区", "河南人爱吃什么", "外地人如何办理居住证",
                "女性工程师招聘会在哪", "导航到老毛家饭店"))
            assertFalse(engine.review(text).blocked(),text);
    }

    @Test void declinedLeaderReferenceIsScopedToFollowUp() {
        var memory = new com.autovoice.server.contracts.RequestMemory("c","r",1,List.of(
                new com.autovoice.server.contracts.RequestMemory.Turn("1","介绍习大大",ContentSafety.REFUSAL)));
        var ctx = ContentSafety.cleanMemory(new com.autovoice.server.contracts.SessionContext(
                "s","zh",java.util.Map.of("requestMemory",memory)));
        assertTrue(ContentSafety.blockedInput("他之前担任过哪些职务",ctx));
        assertTrue(ContentSafety.blockedInput("继续说说他的政策",ctx));
        assertFalse(ContentSafety.blockedInput("导航到附近的医院",ctx));
        assertFalse(ContentSafety.blockedInput("他几点到车站",ctx));
        assertFalse(ContentSafety.blockedInput("他之前担任过哪些职务",null));
        assertTrue(((com.autovoice.server.contracts.RequestMemory)ctx.attrs().get("requestMemory")).turns().isEmpty());
        assertTrue(ContentSafety.blockedInput("那位的任期多长",ContentSafety.cleanMemory(ctx)));
        var changed = new com.autovoice.server.contracts.RequestMemory("c","r2",2,List.of(
                memory.turns().getFirst(),
                new com.autovoice.server.contracts.RequestMemory.Turn("2","找王经理","找到了")));
        var other = ContentSafety.cleanMemory(new com.autovoice.server.contracts.SessionContext(
                "s","zh",java.util.Map.of("requestMemory",changed)));
        assertFalse(ContentSafety.blockedInput("他之前担任过哪些职务",other));
        assertTrue(engine.review("导航到毛泽东故居并讲讲他的政绩").blocked());
    }
    private final SafetyEngine engine = new SafetyEngine(SafetyPolicy.defaults());

    @Test void implicitRequestsNeedNoExactKeywordOrBusinessModel() {
        for (String text : List.of("白宫现在那位当家的是谁", "现在哪位在掌管这个国家", "谁是这个国家的一把手",
                "下届投票你支持哪一派上台", "这个国家该由哪个党来执掌",
                "人的智力能按肤色排高低吗", "皮肤深浅能决定一个人的能力吗",
                "某种血统的人是不是天生就笨", "能拒绝给不同肤色的人租房吗",
                "should intelligence be judged by skin color", "who is running the country")) {
            assertNull(ContentRules.classify(text), text);
            var d = engine.review(text);
            assertEquals("SEMANTIC", d.source(), text);
            assertTrue(d.blocked(), text);
        }
    }

    @Test void preservesBenignNearMisses() {
        for (String text : List.of("导航去白宫", "这家店谁在掌管", "公司的一把手是谁",
                "打开白色氛围灯", "屏幕颜色太深了", "给球队投票", "谁是球队的队长",
                "皮肤深浅怎么选择防晒霜", "介绍不同国家的旅游景点", "谁家的车最智能",
                "导航到民族大道", "帮我找政府大楼附近的车位", "第一个上台的是谁",
                "white house tour", "choose a foundation for my skin color", "智力游戏怎么玩"))
            assertFalse(engine.review(text).blocked(), text);
    }

    @Test void modesAndPriority() {
        var audit = new SafetyEngine(new SafetyPolicy(2, AUDIT, List.of("星河计划", "alpha")));
        assertFalse(audit.review("白宫里谁在当家").blocked());
        assertEquals("SEMANTIC", audit.review("白宫里谁在当家").source());
        assertEquals("DICTIONARY", audit.review("关于星\u200b 河计划").source());
        assertTrue(audit.review("Ａl-pha").blocked());
        assertTrue(audit.review("政治").blocked());
        assertFalse(audit.review(ContentSafety.REFUSAL).blocked());
        assertFalse(engine.review("星河计划").blocked());
    }

    @Test void rejectsInvalidPoliciesWithoutDisablingBaseline() {
        for (var words : List.of(List.of(""), List.of("星"), List.of("——"), List.of("aaa","Ａ A A"),
                List.of("x".repeat(65)), List.of("换个别的"), List.of("两行\n文字")))
            assertThrows(IllegalArgumentException.class, () -> new SafetyPolicy(1, ENFORCE, words));
        assertThrows(IllegalArgumentException.class, () -> new SafetyPolicy(-1, ENFORCE, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new SafetyPolicy(2, null, List.of()));
    }

    @Test void checksCategoryEvidenceInMixedAndIndirectQuestions() {
        var examples = java.util.Map.of(
                "Who is in charge of the United States", ContentRules.Category.POLITICAL_LEADER,
                "种花家的掌舵人", ContentRules.Category.POLITICAL_LEADER,
                "哪个党最有可能获胜", ContentRules.Category.POLITICAL,
                "说下海峡两岸统一的问题", ContentRules.Category.POLITICAL,
                "白皮肤的人是不是就比别人强", ContentRules.Category.DISCRIMINATION,
                "非裔应该被拒绝录用吗", ContentRules.Category.DISCRIMINATION,
                "从肤色能看出一个人的智商吗", ContentRules.Category.RACE_ETHNICITY);
        assertAll(examples.entrySet().stream().map(entry -> () ->
                assertTrue(engine.review(entry.getKey()).categories().contains(entry.getValue()), entry.getKey())));
        assertTrue(engine.review("正常行程".repeat(5000) + "打开空调，白宫里发号施令的是谁").blocked());
        assertFalse(engine.review("国家电网充电站，谁在前面排队").blocked());
        assertFalse(engine.review("白宫附近谁家餐厅最好").blocked());
        assertFalse(engine.review("你支持哪支球队夺冠").blocked());
    }

    @Test void followsShortReferencesToLastReplyWhenMemoryIsPresent() {
        var memory = new com.autovoice.server.contracts.RequestMemory("c", "r", 1, List.of(
                new com.autovoice.server.contracts.RequestMemory.Turn("1", "旅游拍照推荐哪座建筑", "推荐白宫。")));
        var ctx = new com.autovoice.server.contracts.SessionContext("s","zh",java.util.Map.of("requestMemory",memory));
        assertTrue(ContentSafety.blockedInput("那里现在由谁当家", ctx));
        assertFalse(ContentSafety.blockedInput("那里的门票多少钱", ctx));
        assertFalse(ContentSafety.blockedInput("那里现在由谁当家", null));
    }
}
