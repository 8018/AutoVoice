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
    private val count = Regex("""途经点([0-9]+)个""")
    private val role = Regex("""^(起点|途经点[0-9]*|终点)[,:](.+)$""")
    private val spaces = Regex("""[\s\u00a0\u200b\u3000]+""")
    private fun normalize(value: String) = value.replace(spaces, "").replace('，', ',').replace('：', ':')
        .replace('（', '(').replace('）', ')').replace("途径点", "途经点")
    private val expected = stops.map(::normalize)
    private var observedWindow: Int? = null
    private var consumed = false

    fun startControl(description: String?, clickable: Boolean) = clickable && description != null &&
        normalize(description) in setOf("开始导航", "开始导航,按钮", "开始导航按钮")

    fun withinDeadline(now: Long) = now < deadline
    fun expired(now: Long) = consumed || !withinDeadline(now)

    enum class Header { MATCH, PARKING_REDIRECT, INCOMPLETE, ORDER_OR_NAME, COUNT, INVALID }

    fun matches(labels: List<Label>) = header(labels) == Header.MATCH

    // Preserve exact names, roles and visual order. Some versions index each via row
    // or group several names on a single row. A count alone never proves the route.
    fun header(labels: List<Label>): Header {
        if (expected.size !in 2..5 || expected.any { it.isBlank() }) return Header.INVALID
        val rows = mutableListOf<Triple<Int, String, String>>()
        for (label in labels) {
            val value = normalize(label.text)
            if (count.findAll(value).any { it.groupValues[1].toIntOrNull() != expected.size - 1 })
                return Header.COUNT
            val match = role.matchEntire(value) ?: continue
            rows += Triple(label.top, match.groupValues[1], match.groupValues[2])
        }
        rows.sortBy { it.first }
        if (rows.size < 3) return Header.INCOMPLETE
        if (rows.first().second != "起点" || rows.first().third != "我的位置" ||
            rows.last().second != "终点" ||
            rows.zipWithNext().any { (a, b) -> a.first >= b.first }) return Header.ORDER_OR_NAME
        val destination = rows.last().third
        val result = when {
            destination == expected.last() -> Header.MATCH
            destination.startsWith(expected.last()) && destination.endsWith("停车场") -> Header.PARKING_REDIRECT
            else -> return Header.ORDER_OR_NAME
        }
        val via = rows.subList(1, rows.lastIndex)
        val names = expected.dropLast(1)
        if (via.size == 1 && names.size > 1 && via[0].second == "途经点" &&
            listOf("、", ",", "|").any {
                val joined = names.joinToString(it)
                // AMap 17.06 groups named waypoints under 经N地：. Require both count and full order.
                via[0].third == joined || via[0].third == "经${names.size}地:$joined"
            }) return result
        if (via.size != names.size) return Header.COUNT
        for ((index, row) in via.withIndex()) {
            if ((row.second != "途经点" && row.second != "途经点${index + 1}") ||
                row.third != names[index]) return Header.ORDER_OR_NAME
        }
        return result
    }

    private var redirectedWindow: Int? = null
    private var restored = false

    fun restoreOnce(now: Long, window: Int?): Boolean {
        val stable = window != null && redirectedWindow == window
        redirectedWindow = window
        if (!stable || restored || expired(now) || firstTap != null) return false
        restored = true
        observedWindow = null
        return true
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
