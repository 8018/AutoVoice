package meter

import com.autovoice.voicecore.*
import com.autovoice.voiceengine.api.EngineResult
import com.autovoice.voiceengine.arbiter.*
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class DeviceWin(private val id: String) : AutoCloseable {
    private val outputs = LinkedBlockingQueue<ArbitrationOutput>()
    private val race = OnDeviceRaceArbiter(sink = com.autovoice.voiceengine.api.arbiter.DecisionSink {})

    fun win() {
        race.openTurn(id) { outputs.add(it) }
        val intent = Intent(schemaVersion = "1.0", domain = "window", intent = "power_on",
            slots = emptyMap(), confidence = 1.0, source = "rule.nlu")
        race.submitLocal(id, NluResult(intent, null), LocalAdmission.IMMEDIATE)
        check((outputs.poll(5, TimeUnit.SECONDS) as ArbitrationOutput.Winner).value is EngineResult.Local)
    }

    fun late(text: String) {
        race.submitCloud(id, TextReply(text))
        check(outputs.poll(5, TimeUnit.SECONDS) == ArbitrationOutput.AlreadyOutput)
    }

    override fun close() = race.close()
}
