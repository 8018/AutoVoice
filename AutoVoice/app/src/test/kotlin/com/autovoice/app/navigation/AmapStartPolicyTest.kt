package com.autovoice.app.navigation

import com.autovoice.app.navigation.AmapStartPolicy.Label
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AmapStartPolicyTest {
    @Test fun aClaimDoesNotExtendThePhysicalGestureDeadline() {
        val claim = AmapStartPolicy(listOf("公园", "车站"), 100)
        claim.observe(98, 1)
        assertTrue(claim.claim(99, 1))
        assertTrue(claim.withinDeadline(99))
        assertFalse(claim.withinDeadline(100))
        assertEquals(AmapStartPolicy.Retry.STOP, claim.retry(101, 1))
    }

    private val policy = AmapStartPolicy(listOf("公园", "车站"), 100)
    private val labels = listOf(Label("过路费10元 途经点1个", 1811), Label("起点，我的位置", 139),
        Label("途经点，公园", 232), Label("终点，车站", 295), Label("添加途经点，按钮", 215))

    @Test fun onlyTheClickableControlAndTheConfirmedRouteMatch() {
        assertTrue(policy.startControl("开始导航，按钮", true))
        assertFalse(policy.startControl("开始导航", false))
        assertFalse(policy.startControl("开始导航，按钮", false))
        assertFalse(policy.startControl("模拟开始导航，按钮", true))
        assertTrue(policy.matches(labels))
        assertFalse(policy.matches(labels.drop(2)))
        assertFalse(policy.matches(labels + Label("途经点，学校", 250)))
        assertFalse(AmapStartPolicy(listOf("公园", "车站东门"), 100).matches(labels))
        assertFalse(AmapStartPolicy(listOf("车站"), 100).matches(labels))
    }

    @Test fun exactStartVariantsAndPunctuationAreCompatibleWithoutSubstringMatch() {
        for (label in listOf("开始导航", "开始导航按钮", "开始导航, 按钮", "开始 导航，按钮")) {
            assertTrue(policy.startControl(label, true))
            assertFalse(policy.startControl(label, false))
        }
        assertFalse(policy.startControl("取消开始导航", true))
        assertFalse(policy.startControl("开始导航，模拟", true))
        assertTrue(policy.matches(listOf(Label("起点: 我的位置", 10), Label("途径点1， 公园", 20),
            Label("终点：车站", 30))))
        assertEquals(AmapStartPolicy.Header.ORDER_OR_NAME, policy.header(listOf(
            Label("起点: 我的位置", 10), Label("途经点1，公园南门", 20), Label("终点：车站", 30))))
        assertEquals(AmapStartPolicy.Header.INCOMPLETE, policy.header(labels.drop(2)))
    }

    @Test fun multiStopRowsRequireAllOrderedNamesEvenWhenTheMapGroupsThem() {
        val route = AmapStartPolicy(listOf("公园", "广场", "车站"), 100)
        val card = listOf(Label("起点，我的位置", 10), Label("终点，车站", 50))
        assertTrue(route.matches(card + Label("途经点，公园、广场", 20)))
        assertTrue(route.matches(card + Label("途经点，经2地：公园、广场", 20)))
        assertFalse(route.matches(card + Label("途经点，经3地：公园、广场", 20)))
        assertFalse(route.matches(card + Label("途经点，经2地：广场、公园", 20)))
        assertFalse(route.matches(card + Label("途经点，经2地：公园、广…", 20)))
        assertTrue(route.matches(card + Label("途经点1，公园", 20) + Label("途经点2，广场", 30)))
        assertFalse(route.matches(card + Label("途经点2，公园", 20) + Label("途经点1，广场", 30)))
        assertFalse(route.matches(card + Label("途经点，广场、公园", 20)))
        assertFalse(route.matches(card + Label("途经点，公园等2个地点", 20)))
        assertFalse(route.matches(card + Label("途经点，公园、广场", 20) + Label("途经点1个", 40)))
    }

    @Test fun aParkingSubstitutionNeverAuthorizesATapAndCanOnlyReopenOnce() {
        val parking = labels.map { if (it.text.startsWith("终点")) Label("终点，车站东广场停车场", it.top) else it }
        assertEquals(AmapStartPolicy.Header.PARKING_REDIRECT, policy.header(parking))
        assertFalse(policy.matches(parking))
        assertFalse(policy.restoreOnce(1, 1))
        assertFalse(policy.restoreOnce(2, 2))
        assertTrue(policy.restoreOnce(3, 2))
        assertFalse(policy.restoreOnce(4, 2))
        assertFalse(policy.observe(5, 2))
        assertTrue(policy.observe(6, 2))
    }

    @Test fun alternativeRouteCardsOmitSummaryButStillRequireTheWholeHeader() {
        val cards = listOf(Label("起点，我的位置", 139), Label("途经点，示例公园", 232),
            Label("终点，示例北站", 295), Label("切换起终点，按钮", 215), Label("添加途经点，按钮", 215))
        val request = AmapStartPolicy(listOf("示例公园", "示例北站"), 100)
        assertTrue(request.matches(cards))
        assertFalse(request.matches(cards.filterNot { it.top == 232 }))
        assertFalse(request.matches(cards + Label("途经点 2 个", 1811)))
        assertFalse(request.matches(cards + Label("途经点1个，途经点2个", 1811)))
        assertFalse(request.matches(cards + Label("终点，示例北站", 296)))
    }

    @Test fun everyWaypointMustBePresentInTheCorrectOrder() {
        val page = labels.drop(1) + Label("途经点，学校", 250) + Label("途经点2个", 1800)
        assertTrue(AmapStartPolicy(listOf("公园", "学校", "车站"), 100).matches(page))
        assertFalse(AmapStartPolicy(listOf("学校", "公园", "车站"), 100).matches(page))
        assertFalse(policy.matches(page))
    }

    @Test fun slowColdStartAndTemporaryMissingRootCanStillStartExactlyOnce() {
        val slow = AmapStartPolicy.forHandoff(listOf("学校", "车站"), 1000)
        assertTrue(slow.observeForeground(true, "com.autovoice.app"))
        assertTrue(slow.observeForeground(true, AmapExitPolicy.PACKAGE))
        assertTrue(slow.observeForeground(true, null))
        assertFalse(slow.observe(1_400, null))
        assertFalse(slow.observe(1_900, 8))
        assertTrue(slow.observe(2_250, 8))
        assertFalse(slow.claim(2_400, null))
        assertFalse(slow.observe(4_000, 9))
        assertTrue(slow.observe(4_350, 9))
        assertTrue(slow.claim(4_400, 9))
        assertFalse(slow.claim(4_500, 9))
    }

    @Test fun stalledPreviewGetsJustOneRetryAfterBriefGracePeriod() {
        val route = AmapStartPolicy.forHandoff(listOf("学校", "车站"), 0)
        assertFalse(route.claim(700, 3))
        assertTrue(route.claim(1050, 3))
        assertEquals(AmapStartPolicy.Retry.WAIT, route.retry(1550, 3))
        assertEquals(AmapStartPolicy.Retry.WAIT, route.retry(2050, 3))
        assertEquals(AmapStartPolicy.Retry.TAP, route.retry(2550, 3))
        assertEquals(AmapStartPolicy.Retry.STOP, route.retry(4050, 3))
    }

    @Test fun navigationOrWindowChangeOrExpiryPreventsAnyRetry() {
        for (window in listOf(null, 4, 3)) {
            val route = AmapStartPolicy.forHandoff(listOf("学校", "车站"), 0)
            assertFalse(route.claim(700, 3))
            assertTrue(route.claim(1050, 3))
            assertEquals(AmapStartPolicy.Retry.STOP, route.retry(if (window == 3) 12_000 else 1550, window))
            assertEquals(AmapStartPolicy.Retry.STOP, route.retry(12_500, 3))
        }
    }

    @Test fun expiryDuringFinalLookupOrLeavingMapInvalidatesTheStart() {
        val late = AmapStartPolicy.forHandoff(listOf("学校", "车站"), 0)
        assertFalse(late.observe(11_500, 4))
        assertEquals(100L, late.pollDelay(11_900))
        assertTrue(late.observe(11_990, 4))
        assertFalse(late.claim(12_000, 4))
        for (unlocked in listOf(true, false)) {
            val left = AmapStartPolicy.forHandoff(listOf("学校", "车站"), 0)
            assertTrue(left.observeForeground(true, AmapExitPolicy.PACKAGE))
            assertFalse(left.observe(500, 1))
            assertFalse(left.observeForeground(unlocked, if (unlocked) "other.app" else null))
            assertFalse(left.claim(900, 1))
        }
    }

    @Test fun onlyTwoConsecutiveMatchesInOneWindowWithinDeadlineCanClickOnce() {
        assertFalse(policy.claim(0, 1))
        assertFalse(policy.claim(1, null))
        assertFalse(policy.claim(2, 1))
        assertFalse(policy.claim(3, 2))
        assertTrue(policy.claim(4, 2))
        assertFalse(policy.claim(5, 2))
        val late = AmapStartPolicy(listOf("公园", "车站"), 100)
        assertFalse(late.claim(99, 1))
        assertFalse(late.claim(100, 1))
    }
}
