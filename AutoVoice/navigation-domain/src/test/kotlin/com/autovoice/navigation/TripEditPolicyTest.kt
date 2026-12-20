package com.autovoice.navigation

import com.autovoice.navigation.TripEditPolicy.EditDecision.*
import com.autovoice.navigation.TripEditPolicy.Placement.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TripEditPolicyTest {
    private val policy = TripEditPolicy

    @Test fun placementPreservesAnchorAndQuery() {
        for ((text, placement) in listOf(
            "在学校前添加东湖" to BEFORE, "在学校后插入东湖" to AFTER,
            "学校不要了再去东湖" to REMOVE_THEN_ADD, "把学校换成东湖" to REPLACE,
        )) {
            val intent = requireNotNull(policy.classify(text))
            assertEquals(placement, intent.placement)
            assertEquals("学校", intent.reference)
            assertEquals("东湖", intent.query)
        }
        assertNull(policy.classify("午饭后去东湖"))
        assertFalse(policy.isEditRequest("删除闹钟"))
    }

    @Test fun ambiguousNameRequiresExplicitSelectionWithinTheList() {
        val stops = listOf(EditStop("a", "学校"), EditStop("b", "学校"))
        val anchor = requireNotNull(policy.classify("学校前插入东湖")?.reference)
        val editor = TripEditor(stops)
        assertTrue(editor.ambiguous(anchor))
        assertNull(editor.resolve(anchor))
        assertEquals(stops[1], stops[requireNotNull(policy.ordinal("选第二个"))])
        assertNull(policy.ordinal("第六个"))
        assertEquals(stops[1], NavigationReferenceResolver.resolve("刚才那个", stops, stops[1]))
    }

    @Test fun exactSelectionRequiresLiveDraftAndUnconsumedPreview() {
        val grant = TripEditPolicy.Snapshot("route", 7, "preview", 100)
        val current = TripEditPolicy.Current("route", 7, "preview", 99)
        assertEquals(ALLOW, policy.authorize(grant, current, "preview"))
        assertEquals(STALE, policy.authorize(grant, current, "old"))
        for (changed in listOf(current.copy(version = 8), current.copy(route = "other"),
            current.copy(previewId = null), current.copy(previewId = "new"), current.copy(now = 100))) {
            assertEquals(STALE, policy.authorize(grant, changed, "preview"))
        }
    }

    @Test fun previewWindowIsHalfOpenAndBoundToExactTrip() {
        assertTrue(policy.previewValid(10, 19, 10, true, true))
        assertFalse(policy.previewValid(10, 9, 10, true, true))
        assertFalse(policy.previewValid(10, 20, 10, true, true))
        assertFalse(policy.previewValid(10, 19, 10, false, true))
        assertFalse(policy.previewValid(10, 19, 10, true, false))
    }
}
