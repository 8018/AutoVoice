package com.autovoice.app.navigation

import com.autovoice.business.api.*
import com.autovoice.dm.dialog.localTaskPorts
import com.autovoice.navigation.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class NavigationTaskCoordinatorBindingTest {
    private lateinit var port: BoundTaskPort<Any>
    private fun factory() = TaskPortFactory {
        if (::port.isInitialized) assertNull(port.active, "Previous owner still active")
        localTaskPorts("navigation") { false }.open().also { port = it }
    }

    private fun offer(): TaskKey {
        val stamp = port.stamp("record")
        assertEquals(CommitResult.ACCEPTED, port.commit(stamp, "record") {
            TaskUpdate(TripState.empty(), InputExpectation("CHOOSE_STOP", 30_000))
        })
        return requireNotNull(port.active).key
    }

    @Test fun retiredSessionCannotDetachNewerBindingOrMutateTheOldSlot() {
        val controller = NavigationInputController({}, {})
        val old = factory()
        val current = factory()
        controller.bindTasks(old)
        offer()
        val retired = port
        controller.bindTasks(current)
        controller.unbindTasks(old)
        val key = offer()
        assertEquals(key, controller.current?.key)
        assertEquals(CommitResult.STALE, retired.commit(retired.stamp("late"), "late") { error("retired") })
        controller.unbindTasks(current)
        assertNull(controller.current)
        assertNull(port.active)
    }

    @Test fun resetCancelsOnlyTheBoundTaskBeforeOpeningAnotherPort() {
        val controller = NavigationInputController({}, {})
        controller.bindTasks(factory())
        val shared = port
        assertEquals(offer(), controller.current?.key)
        controller.reset()
        assertNull(shared.active)
        assertNull(controller.current)
        assertNotSame(shared, port)
    }

    @Test fun manualNavigationWorksBeforeVoiceConnectsAndAfterDisconnect() {
        var active: String? = null
        val operations = mutableListOf<TripEffect>()
        val controller = NavigationInputController({}, { operations += it.effect }, activeTrip = { active },
            savedPlace = { Place("company", "公司", Point(33.0, 113.0, Crs.GCJ02), savedVersion = "1") })
        fun manual() {
            controller.capture("manual", "去公司")
            controller.adopt(AdoptedTurn("manual", "去公司"))
            assertEquals(if (active == null) Step.PREPARING else Step.CONFIRM_TRIP, controller.current?.context?.step)
        }
        manual()
        assertEquals(listOf(TripEffect.Prepare("manual")), operations)
        active = "existing"
        val ports = factory()
        controller.bindTasks(ports)
        assertNull(controller.current)
        manual()
        assertEquals(port.active?.key, controller.current?.key)
        controller.unbindTasks(ports)
        assertNull(port.active)
        manual()
        assertEquals(1, operations.size)
    }

    @Test fun supersededLocalInputCannotReplaceTheDisplayedTask() {
        val controller = NavigationInputController({}, { error("unconfirmed") }, activeTrip = { "active" },
            savedPlace = { Place("company", "公司", Point(33.0, 113.0, Crs.GCJ02), savedVersion = "1") })
        controller.capture("first", "去公司")
        controller.adopt(AdoptedTurn("first", "去公司"))
        val displayed = requireNotNull(controller.current)
        controller.capture("old", "去公司")
        controller.capture("new", "去公司")
        controller.adopt(AdoptedTurn("old", "去公司"))
        assertSame(displayed, controller.current)
        controller.adopt(AdoptedTurn("new", "去公司"))
        assertEquals("new", controller.current?.key?.originRecordId)
    }
}
