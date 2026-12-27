package com.autovoice.app.navigation

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import com.autovoice.app.navigation.AmapExitPolicy.Stage
import com.autovoice.app.navigation.AmapExitPolicy.Step

class AmapExitPolicyTest {
    private val amap = AmapExitPolicy.PACKAGE

    @Test fun disconnectedStopReturnsBeforeEvaluatingTargetOrTouchingOverlay() {
        val message = AmapExitService.requestStop { error("Unexpected authorization") }
        assertTrue(message.contains("未连接"))
    }

    @Test fun missingOrReleasedWindowIsHarmlessAndEachRestoreRunsOnce() {
        val overlays = OverlayRegistry()
        assertEquals(null, overlays.suspendForMap())
        var restores = 0
        val unregister = overlays.register { { restores++; Unit } }
        val restore = requireNotNull(overlays.suspendForMap())
        restore()
        restore()
        assertEquals(1, restores)
        unregister()
        assertEquals(null, overlays.suspendForMap())
    }

    @Test fun lateDestructionCannotUnregisterANewShowingEvenWithTheSameControl() {
        val overlays = OverlayRegistry()
        var restores = 0
        val control = OverlayControl { { restores++; Unit } }
        val oldRelease = overlays.register(control)
        val oldRestore = requireNotNull(overlays.suspendForMap())
        val release = overlays.register(control)
        oldRelease()
        oldRestore()
        assertEquals(0, restores)
        requireNotNull(overlays.suspendForMap())()
        assertEquals(1, restores)
        release()
        assertEquals(null, overlays.suspendForMap())
    }

    @Test fun delayedStopExpiresAcrossSleepAndCannotFollowANewHandoff() {
        var token = "first"
        val permission = AmapExitPolicy.Authorization(100) { token == "first" }
        assertTrue(permission.valid(8_599))
        assertFalse(permission.valid(8_600))
        assertFalse(permission.valid(90_100))
        val next = AmapExitPolicy.Authorization(90_101) { token == "first" }
        token = "second"
        assertFalse(next.valid(90_102))
    }

    @Test fun matchesObservedControlsOnlyInAmap() {
        assertTrue(AmapExitPolicy.exit(amap, "com.autonavi.minimap:id/hc_navi_exit_navi_btn", null))
        assertTrue(AmapExitPolicy.exit(amap, null, "退出导航按钮"))
        assertFalse(AmapExitPolicy.exit("another.app", AmapExitPolicy.EXIT_ID, "退出导航按钮"))
        assertFalse(AmapExitPolicy.exit(amap, null, "退出"))
        assertFalse(AmapExitPolicy.exit(amap, null, "退出导航设置"))
    }

    @Test fun waitsForForegroundAndNeverRepeatsExitOrConfirmation() {
        fun step(stage: Stage, foreground: Boolean = true, exit: Boolean = true,
                 confirm: Boolean = false, expired: Boolean = false, outside: Boolean = false, misses: Int = 0) =
            AmapExitPolicy.next(stage, expired, foreground, exit, confirm, outside, misses)
        assertEquals(Step.WAIT, step(Stage.FIND, foreground = false))
        assertEquals(Step.WAIT, step(Stage.FIND, exit = false, confirm = true))
        assertEquals(Step.EXIT, step(Stage.FIND))
        assertEquals(Step.WAIT, step(Stage.VERIFY))
        assertEquals(Step.CONFIRM, step(Stage.VERIFY, confirm = true))
        assertEquals(Step.WAIT, step(Stage.CONFIRMED, confirm = true))
        assertEquals(Step.WAIT, step(Stage.VERIFY, exit = false))
        assertEquals(Step.WAIT, step(Stage.VERIFY, exit = false, misses = 4))
        assertEquals(Step.WAIT, step(Stage.CONFIRMED, exit = false, outside = true, misses = 1))
        assertEquals(Step.GONE, step(Stage.CONFIRMED, exit = false, outside = true, misses = 2))
        assertEquals(Step.WAIT, step(Stage.CONFIRMED, foreground = false, exit = false, outside = true, misses = 3))
        assertEquals(Step.WAIT, step(Stage.CONFIRMED, exit = true, outside = true, misses = 3))
        assertEquals(Step.FAILED, step(Stage.FIND, expired = true))
    }

    @Test fun recognizesOnlyThePositiveSideOfTheObservedBar() {
        val id = "com.autonavi.minimap:id/hc_navi_exit_navi_bar_positive"
        assertTrue(AmapExitPolicy.positiveBar(amap, id, "退出导航"))
        assertFalse(AmapExitPolicy.positiveBar(amap, id, "取消"))
        assertFalse(AmapExitPolicy.positiveBar(amap, "com.autonavi.minimap:id/car_projection_exit_navi_cancel", "退出导航"))
        assertFalse(AmapExitPolicy.positiveBar("another.app", id, "退出导航"))
        assertTrue(AmapExitPolicy.closeLabel(amap, "关闭导航", null))
        assertFalse(AmapExitPolicy.closeLabel(amap, "关闭导航语音", null))
    }

    @Test fun confirmsOnlyNavigationExit() {
        assertTrue(AmapExitPolicy.confirm(amap, "确定退出导航？", "退出"))
        assertTrue(AmapExitPolicy.confirm(amap, "是否结束本次导航?", "确定"))
        assertFalse(AmapExitPolicy.confirm(amap, "退出登录？", "确定"))
        assertFalse(AmapExitPolicy.confirm(amap, "是否退出导航？", "继续导航"))
        assertFalse(AmapExitPolicy.confirm("another.app", "结束导航？", "确认"))
    }
}
