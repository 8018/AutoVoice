package com.autovoice.voicebusiness

import com.autovoice.business.InputExpectation
import com.autovoice.business.TaskEndReason
import com.autovoice.voicebusiness.dialog.DialogueStateMachine
import com.autovoice.voicebusiness.dialog.TaskCoordinator
import kotlin.math.ceil
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** AC-PERF-1: pure DM state decisions stay below 5ms at the 95th percentile. */
class DmPerformanceTest {
    private val expectation = InputExpectation("choice", 30_000)

    @Test
    fun `DM state decision P95 stays below five milliseconds`() {
        val dialogue = DialogueStateMachine()
        val tasks = TaskCoordinator<String>()
        val warmup = 2_000
        val measured = 3_000
        val samples = LongArray(measured)
        repeat(warmup + measured) { index ->
            val start = System.nanoTime()
            dialogue.onWake(index % 4)
            val record = "record-$index"
            dialogue.onSpeechCommitted(record, inputFinalized = true)
            dialogue.onFinalSemantic(record)
            val task = tasks.offer("session-$index", record, "benchmark", expectation, "context")
            val claimed = tasks.claim(task.key)!!
            tasks.finish(claimed.key, TaskEndReason.COMPLETED)
            dialogue.onPlaybackEnded(record)
            if (index >= warmup) samples[index - warmup] = System.nanoTime() - start
        }
        samples.sort()
        val p95 = samples[(ceil(samples.size * 0.95).toInt() - 1).coerceAtLeast(0)]
        val p95Ms = p95 / 1_000_000.0
        assertTrue(p95Ms < 5.0, "DM state decision P95 was %.3f ms (limit 5 ms)".format(p95Ms))
    }
}
