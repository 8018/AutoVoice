package com.autovoice.app.navigation

/** A single, short-lived authorization for one ordered route, never for an arbitrary map page. */
internal class AmapStartPolicy(private val stops: List<String>, private val deadline: Long) {
    data class Label(val text: String, val top: Int)
    private var observedWindow: Int? = null
    private var consumed = false

    fun startControl(description: String?, clickable: Boolean) = clickable && description == "开始导航，按钮"

    fun expired(now: Long) = consumed || now >= deadline

    fun matches(labels: List<Label>): Boolean {
        if (stops.size !in 2..5 || stops.any { it.isBlank() }) return false
        val expected = listOf("起点，我的位置") + stops.dropLast(1).map { "途经点，$it" } + "终点，${stops.last()}"
        val header = labels.filter { it.text.startsWith("起点，") || it.text.startsWith("途经点，") ||
            it.text.startsWith("终点，") }.sortedBy { it.top }
        if (header.map { it.text } != expected || !header.zipWithNext().all { (a, b) -> a.top < b.top }) return false
        return labels.any { it.text.replace(" ", "").contains("途经点${stops.size - 1}个") }
    }

    // A transient or old window must never qualify on the first observation.
    fun claim(now: Long, matchingWindow: Int?): Boolean {
        if (expired(now)) return false
        val previous = observedWindow
        observedWindow = matchingWindow
        if (matchingWindow == null || previous != matchingWindow) return false
        consumed = true
        return true
    }
}
