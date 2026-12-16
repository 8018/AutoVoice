package com.autovoice.app.navigation

import com.autovoice.app.navigation.AmapStartPolicy.Label
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AmapStartPolicyTest {
    private val policy = AmapStartPolicy(listOf("公园", "车站"), 100)
    private val labels = listOf(Label("过路费10元 途经点1个", 1811), Label("起点，我的位置", 139),
        Label("途经点，公园", 232), Label("终点，车站", 295), Label("添加途经点，按钮", 215))

    @Test fun onlyTheClickableControlAndTheConfirmedRouteMatch() {
        assertTrue(policy.startControl("开始导航，按钮", true))
        assertFalse(policy.startControl("开始导航", false))
        assertFalse(policy.startControl("开始导航，按钮", false))
        assertFalse(policy.startControl("模拟开始导航，按钮", true))
        assertTrue(policy.matches(labels))
        assertFalse(policy.matches(labels.drop(1)))
        assertFalse(policy.matches(labels + Label("途经点，学校", 250)))
        assertFalse(AmapStartPolicy(listOf("公园", "车站东门"), 100).matches(labels))
        assertFalse(AmapStartPolicy(listOf("车站"), 100).matches(labels))
    }

    @Test fun everyWaypointMustBePresentInTheCorrectOrder() {
        val page = labels.drop(1) + Label("途经点，学校", 250) + Label("途经点2个", 1800)
        assertTrue(AmapStartPolicy(listOf("公园", "学校", "车站"), 100).matches(page))
        assertFalse(AmapStartPolicy(listOf("学校", "公园", "车站"), 100).matches(page))
        assertFalse(policy.matches(page))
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
