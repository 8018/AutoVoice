package com.autovoice.navigation

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TripEditorTest {
    private val mall = EditStop("m", "万达广场")
    private val shop = EditStop("s", "大华超市")
    private val fuel = EditStop("f", "沿江加油站")
    private val original = listOf(mall, shop, fuel)
    private val editor = TripEditor(original)

    @Test fun compoundIsOneCorrectableChangeAndKeepsTheRemovedStopRestorable() {
        val next = EditStop("n", "新加油站")
        editor.add(EditStop("x", "机场"))
        editor.removeThenAdd("missing", next)
        editor.removeThenAdd(shop.id, mall)
        assertEquals(1L, editor.revision)
        editor.removeThenAdd(shop.id, next)
        assertEquals(2L, editor.revision)
        assertEquals(listOf("n","x","m","f"), editor.stops.map { it.id })
        editor.edit("不对，是第四个")
        assertEquals(listOf("n","x","m","s"), editor.stops.map { it.id })
        editor.edit("撤销")
        assertEquals(listOf("x","m","s","f"), editor.stops.map { it.id })
        editor.edit("撤销")
        editor.removeThenAdd(shop.id, next)
        editor.edit("恢复刚删的那个")
        assertEquals(listOf(next) + original, editor.stops)
    }

    @Test fun lastValidDeletionSurvivesInterveningMovesAndUndo() {
        editor.edit("删除万达")
        editor.edit("删除超市")
        editor.edit("撤销")
        editor.edit("加油站放到最前面")
        editor.edit("把刚才删的那个加回来")
        assertEquals(listOf(fuel, mall, shop), editor.stops)
    }

    @Test fun historyExportsOnlyEffectiveEditsAndTracksSubmissionAsOneGroup() {
        editor.edit("删除第二个")
        val first = editor.records().single()
        editor.edit("不对，是第一个")
        editor.removeThenAdd(shop.id, EditStop("n", "新站"))
        editor.submitted()
        val records = editor.records()
        assertNotEquals(first.operationId, records.first().operationId)
        assertEquals(mall.id, records.first().targetStopId)
        assertEquals(original, records.first().before)
        assertEquals(records.first().after, records.last().before)
        assertEquals(editor.stops, records.last().after)
        assertEquals(TripEditor.EditType.REMOVE_THEN_ADD, records.last().type)
        assertTrue(records.all { it.commitStatus == TripEditor.CommitStatus.SUBMITTED && it.timestampMs > 0 })
        editor.submissionFailed()
        assertTrue(editor.records().all { it.commitStatus == TripEditor.CommitStatus.FAILED })
        editor.edit("撤销")
        assertEquals(TripEditor.CommitStatus.DRAFT, editor.records().single().commitStatus)
    }

    @Test fun passingNeverRestoresAPassedStopOrRebasesAcrossAnEditedPrefix() {
        editor.edit("删除超市")
        assertFalse(editor.passPrefix(listOf(mall.id, shop.id)))
        assertTrue(editor.passPrefix(listOf(mall.id)))
        editor.edit("撤销")
        assertEquals(listOf(shop, fuel), editor.stops)
        editor.edit("恢复原路线")
        assertEquals(listOf(shop, fuel), editor.stops)
    }

    @Test fun ambiguousMoveKeepsBothReferencesInOriginalRouteOrder() {
        val other = EditStop("x", "小区超市")
        editor.add(other)
        val source = requireNotNull(editor.moveQuestion("把超市放到超市后面"))
        lateinit var anchor: TripEditor.MoveQuestion
        editor.answerMove(source, other.id) { anchor = it; it.prompt }
        assertEquals(1L, editor.revision)
        editor.answerMove(anchor, shop.id) { error("already resolved") }
        assertEquals(listOf(mall, shop, other, fuel), editor.stops)
        editor.edit("撤销")
        assertEquals(listOf(other) + original, editor.stops)
        assertNull(editor.moveQuestion("把不存在的地方放到超市后面"))
    }

    @Test fun restoringEitherDeletionPreservesOrderAndEarlierEdits() {
        editor.edit("把加油站放到最前面")
        editor.edit("超市不去了")
        editor.edit("加油站也删了")
        assertEquals(listOf(mall), editor.stops)
        editor.edit("还是把加油站加回来")
        assertEquals(listOf(fuel, mall), editor.stops)
        assertEquals(fuel, editor.focused)
        editor.edit("恢复超市")
        assertEquals(listOf(fuel, mall, shop), editor.stops)
        editor.edit("撤销")
        assertEquals(fuel, editor.focused)
        editor.edit("刚才那个也删掉")
        assertEquals(listOf(mall), editor.stops)
    }

    @Test fun restoringOlderDeletionFirstPreservesAdjacentOrder() {
        editor.edit("删除超市")
        editor.edit("删除加油站")
        editor.edit("恢复超市")
        editor.edit("恢复加油站")
        assertEquals(original, editor.stops)
        editor.edit("恢复超市")
        assertEquals(4L, editor.revision)
    }

    @Test fun ambiguousOrOverCapacityRestorationDoesNotChangeHistory() {
        editor.add(EditStop("x", "小区超市"))
        editor.edit("删除小区超市")
        editor.edit("删除大华超市")
        editor.edit("恢复超市")
        assertEquals(3L, editor.revision)
        editor.add(EditStop("a", "机场"))
        editor.add(EditStop("b", "公园"))
        assertTrue(editor.edit("恢复小区超市")!!.contains("最多"))
        editor.edit("撤销")
        editor.edit("恢复小区超市")
        assertEquals(listOf("机场", "小区超市", "万达广场", "沿江加油站"), editor.stops.map { it.name })
    }

    @Test fun correctionReplaysPreviousDeletionOnItsOriginalOrder() {
        editor.edit("把超市删掉")
        assertEquals(listOf(mall, fuel), editor.stops)
        editor.edit("不对，是第一个")
        assertEquals(listOf(shop, fuel), editor.stops)
        editor.edit("第二个也删掉")
        assertEquals(listOf(shop), editor.stops)
        editor.edit("撤销上一步")
        assertEquals(listOf(shop, fuel), editor.stops)
        editor.edit("撤销")
        assertEquals(original, editor.stops)
        assertEquals(5L, editor.revision)
    }

    @Test fun latestAdditionAndCurrentFocusAreDistinctAfterMovementAndUndo() {
        val lake = EditStop("l", "西湖")
        editor.add(lake)
        editor.edit("把超市移到最后")
        assertEquals(shop, editor.resolve("刚才那个"))
        assertEquals(lake, editor.resolve("刚才加的那个"))
        editor.edit("刚才加的那个删了")
        assertEquals(listOf(mall, fuel, shop), editor.stops)
        editor.edit("不对，我是说删第三个")
        assertEquals(listOf(lake, mall, shop), editor.stops)
        editor.edit("撤销")
        assertEquals(shop, editor.focused)
        assertEquals(lake, editor.resolve("刚加的"))
    }

    @Test fun correctionCanReferToAnOrdinalNoLongerPresent() {
        editor.edit("删除第一个途经点")
        editor.edit("不是，是第三个")
        assertEquals(listOf(mall, shop), editor.stops)
        editor.edit("不对，是第五个")
        assertEquals(2L, editor.revision)
        editor.edit("把刚才删的加回来")
        assertEquals(original, editor.stops)
    }

    @Test fun focusTracksIdentityAcrossMovesAndRemoval() {
        editor.edit("万达放到超市后面")
        assertEquals(listOf(shop, mall, fuel), editor.stops)
        assertEquals(mall, editor.focused)
        editor.edit("刚才那个不要了")
        editor.edit("加油站也不要了")
        assertEquals(listOf(shop), editor.stops)
        editor.edit("所有途经点都删掉")
        assertTrue(editor.stops.isEmpty())
        editor.edit("恢复原来的路线")
        assertEquals(original, editor.stops)
    }

    @Test fun ambiguityInvalidReferencesAndUnrelatedCommandsNeverMutate() {
        editor.add(EditStop("x", "小区超市"))
        assertTrue(editor.edit("把超市删掉")!!.contains("哪"))
        assertNull(editor.edit("重新选择第二个"))
        assertNull(editor.edit("第二个"))
        editor.edit("移除目的地")
        editor.edit("删除第六个")
        editor.edit("把第二个移到第二个前面")
        assertEquals(1L, editor.revision)
    }

    @Test fun relativeMovementAndAbsolutePositionUseDistinctOrders() {
        editor.edit("把第一个移到最后面")
        assertEquals(listOf(shop, fuel, mall), editor.stops)
        editor.edit("把第二个放在万达之后")
        assertEquals(listOf(shop, mall, fuel), editor.stops)
        assertNull(editor.edit("取消导航"))
    }

    @Test fun undoIsBoundedAndDoesNotMutateOlderSnapshots() {
        val snapshot = editor.stops
        repeat(12) { editor.edit("把第一个移到最后") }
        repeat(15) { editor.edit("撤销") }
        assertEquals(22L, editor.revision)
        assertEquals(original, snapshot)
    }

    @Test fun insertionDefaultsToNextAndUnqualifiedDeletionCannotClear() {
        val lake = EditStop("l", "西湖")
        editor.edit("删除途经点")
        editor.edit("途经点删掉")
        editor.add(lake, afterId = "missing")
        assertEquals(0L, editor.revision)
        editor.add(lake)
        assertEquals(listOf(lake) + original, editor.stops)
        editor.edit("撤销")
        editor.add(lake, afterId = shop.id)
        assertEquals(listOf(mall, shop, lake, fuel), editor.stops)
        editor.edit("清空途经点")
        assertTrue(editor.stops.isEmpty())
    }

    @Test fun capacityDuplicateAndStaleReplacementAreCheckedBeforeMutation() {
        val lake = EditStop("l", "西湖")
        val park = EditStop("p", "公园")
        editor.add(mall)
        editor.add(lake, "missing")
        editor.add(lake)
        editor.add(park)
        editor.add(mall, shop.id)
        assertEquals(listOf(lake) + original, editor.stops)
        assertEquals(1L, editor.revision)
        editor.add(park, shop.id)
        assertEquals(listOf(lake, mall, park, fuel), editor.stops)
        editor.edit("撤销")
        assertEquals(listOf(lake) + original, editor.stops)
    }
}
