package com.autovoice.app.navigation

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AmapExitPolicyTest {
    private val amap = AmapExitPolicy.PACKAGE

    @Test fun matchesObservedControlsOnlyInAmap() {
        assertTrue(AmapExitPolicy.exit(amap, "com.autonavi.minimap:id/hc_navi_exit_navi_btn", null))
        assertTrue(AmapExitPolicy.exit(amap, null, "退出导航按钮"))
        assertFalse(AmapExitPolicy.exit("another.app", AmapExitPolicy.EXIT_ID, "退出导航按钮"))
        assertFalse(AmapExitPolicy.exit(amap, null, "退出"))
        assertFalse(AmapExitPolicy.exit(amap, null, "退出导航设置"))
    }

    @Test fun confirmsOnlyNavigationExit() {
        assertTrue(AmapExitPolicy.confirm(amap, "确定退出导航？", "退出"))
        assertTrue(AmapExitPolicy.confirm(amap, "是否结束本次导航?", "确定"))
        assertFalse(AmapExitPolicy.confirm(amap, "退出登录？", "确定"))
        assertFalse(AmapExitPolicy.confirm(amap, "是否退出导航？", "继续导航"))
        assertFalse(AmapExitPolicy.confirm("another.app", "结束导航？", "确认"))
    }
}
