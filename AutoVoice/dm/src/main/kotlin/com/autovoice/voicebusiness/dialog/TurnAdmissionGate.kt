package com.autovoice.voicebusiness.dialog

/** 能把临时 VAD capture 晋升为真实对话轮的证据。 */
enum class AdmissionEvidence {
    LOCAL_ASR,
    CLOUD_ASR,
    LOCAL_SEMANTIC,
    CLOUD_FINAL_SEMANTIC,
    EXPLICIT_TEXT,
}

data class AdmittedTurn(val recordId: String, val evidence: AdmissionEvidence)

/**
 * VAD 误报隔离层。每次只保留一个待确认 capture，确认操作幂等。
 * 本层不读取或判断 ASR 文本；ASR 模块明确发出“话语成立”后才确认。没有 ASR 的链路可由
 * 有效最终语义兜底。
 */
class TurnAdmissionGate {
    private var pendingRecordId: String? = null
    private var admitted: AdmittedTurn? = null
    private var finalizedRecordId: String? = null
    private val retired = ArrayDeque<String>()

    @Synchronized
    fun open(recordId: String) {
        if (recordId in retired) return
        if (pendingRecordId == recordId) return
        pendingRecordId = recordId
        admitted = null
        finalizedRecordId = null
    }

    @Synchronized
    fun confirmAsr(recordId: String, source: AdmissionEvidence): AdmittedTurn? {
        require(source == AdmissionEvidence.LOCAL_ASR || source == AdmissionEvidence.CLOUD_ASR)
        return confirm(recordId, source)
    }

    @Synchronized
    fun confirmSemantic(recordId: String, source: AdmissionEvidence): AdmittedTurn? {
        require(source == AdmissionEvidence.LOCAL_SEMANTIC || source == AdmissionEvidence.CLOUD_FINAL_SEMANTIC)
        return confirm(recordId, source)
    }

    @Synchronized
    fun confirmExplicitText(recordId: String): AdmittedTurn? =
        confirm(recordId, AdmissionEvidence.EXPLICIT_TEXT)

    @Synchronized
    fun reject(recordId: String): Boolean {
        if (pendingRecordId != recordId || admitted != null) return false
        pendingRecordId = null
        finalizedRecordId = null
        return true
    }

    /** The endpoint can precede ASR admission. Retain it until the candidate is admitted. */
    @Synchronized
    fun finalizeInput(recordId: String): Boolean {
        if (pendingRecordId != recordId) return false
        if (finalizedRecordId == recordId) return false
        finalizedRecordId = recordId
        return true
    }

    @Synchronized
    fun isInputFinalized(recordId: String): Boolean = finalizedRecordId == recordId

    /** A settled response cannot be re-admitted by a delayed ASR or semantic callback. */
    @Synchronized
    fun retire(recordId: String) {
        if (recordId.isBlank()) return
        if (recordId !in retired) {
            retired.addLast(recordId)
            if (retired.size > 64) retired.removeFirst()
        }
        if (pendingRecordId == recordId) {
            pendingRecordId = null
            admitted = null
            finalizedRecordId = null
        }
    }

    @Synchronized
    fun current(): AdmittedTurn? = admitted

    @Synchronized
    fun owns(recordId: String): Boolean = pendingRecordId == recordId

    @Synchronized
    fun reset() {
        pendingRecordId = null
        admitted = null
        finalizedRecordId = null
    }

    private fun confirm(recordId: String, source: AdmissionEvidence): AdmittedTurn? {
        if (pendingRecordId != recordId) return null
        admitted?.let { return it }
        return AdmittedTurn(recordId, source).also { admitted = it }
    }
}
