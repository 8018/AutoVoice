package com.autovoice.app.navigation

import com.autovoice.business.api.InputExpectation
import com.autovoice.business.api.TaskCoordinator
import com.autovoice.navigation.TripState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NavigationTaskCoordinatorBindingTest {
    @Test
    fun `navigation view consumes the DM-owned coordinator and reset cancels its task`() {
        val controller = NavigationInputController(
            publish = {},
            dispatch = {},
        )
        val shared = TaskCoordinator<Any>()
        controller.bindTaskCoordinator(shared)

        val task = shared.offer(
            "session-1", "record-1", "navigation",
            InputExpectation("CHOOSE_STOP", 30_000), TripState.empty(),
        )
        assertEquals(task.key, controller.current?.key)

        controller.reset()
        assertNull(shared.active)
        assertNull(controller.current)
    }
}
