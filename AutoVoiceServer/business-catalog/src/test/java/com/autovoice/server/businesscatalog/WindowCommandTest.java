package com.autovoice.server.businesscatalog;

import com.autovoice.server.contracts.Intent;
import com.autovoice.server.contracts.SlotValue;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static com.autovoice.server.businesscatalog.WindowCommand.*;
import static org.junit.jupiter.api.Assertions.*;

class WindowCommandTest {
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
}
