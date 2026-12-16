package com.autovoice.app.navigation

/** A single, short-lived authorization for one ordered route, never for an arbitrary map page. */
internal class AmapStartPolicy(private val stops: List<String>, private val deadline: Long) {
    companion object {
        const val MAX_WAIT_MS = 12_000L
        fun forHandoff(stops: List<String>, now: Long) = AmapStartPolicy(stops.toList(), now + MAX_WAIT_MS)
    }

    private var mapSeen = false

    // Null roots are common during a cold start. A different foreground app after
    // AMap was visible, or a locked screen, ends this authorization permanently.
    fun observeForeground(unlocked: Boolean, foreground: String?): Boolean {
        if (!unlocked || (mapSeen && foreground != null && foreground != AmapExitPolicy.PACKAGE)) consumed = true
        if (foreground == AmapExitPolicy.PACKAGE) mapSeen = true
        return !consumed
    }

    fun elapsed(now: Long) = now - (deadline - MAX_WAIT_MS)
    fun pollDelay(now: Long) = 350L.coerceAtMost((deadline - now).coerceAtLeast(0L))

    private var firstTap: Long? = null
    enum class Retry { WAIT, TAP, STOP }

    // A gesture being accepted by Android doesn't prove AMap processed it.
    // Only the same continuously visible, verified preview may receive one retry.
    fun retry(now: Long, matchingWindow: Int?): Retry {
        val first = firstTap ?: return Retry.STOP
        if (matchingWindow == observedWindow && matchingWindow != null && now < deadline) {
            if (now - first < 1_500L) return Retry.WAIT
            firstTap = null
            return Retry.TAP
        }
        firstTap = null
        return Retry.STOP
    }

    data class Label(val text: String, val top: Int)
    private val count = Regex("""途经点\s*([0-9]+)\s*个""")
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
        // Multiple route cards omit the summary. The complete ordered header already
        // proves the count. Reject any contradictory count when a summary is shown.
        return labels.all { label ->
            count.findAll(label.text).all { it.groupValues[1].toIntOrNull() == stops.size - 1 }
        }
    }

    // A transient or old window must never qualify on the first observation.
    fun observe(now: Long, matchingWindow: Int?): Boolean {
        if (expired(now)) return false
        val previous = observedWindow
        observedWindow = matchingWindow
        return matchingWindow != null && previous == matchingWindow
    }

    fun claim(now: Long, matchingWindow: Int?): Boolean {
        if (!observe(now, matchingWindow)) return false
        consumed = true
        firstTap = now
        return true
    }
}
