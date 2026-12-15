package com.autovoice.app.ui

internal fun rate(pending: Int) = when {
    pending > 100 -> 90
    pending > 40 -> 50
    else -> 30
}

internal class TypewriterController {
    private var last: Long? = null
    private var credit = 0L
    private var count = 0

    fun advance(now: Long, total: Int, pause: (Int) -> Int = { 0 }): Int {
        val previous = last
        if (previous != null && now < previous) return count
        last = now
        if (count >= total) {
            credit = 0
            count = total
        } else if (count == 0) {
            count = minOf(8, total)
        } else {
            val remaining = total - count
            credit += (now - (previous ?: now)).coerceIn(0, 50) * rate(remaining)
            repeat(minOf(remaining, 4)) {
                if (credit < 1000) return count
                credit -= 1000
                count++
                val hold = pause(count)
                if (remaining <= 40 && hold > 0) {
                    last = now + hold
                    credit = 0
                    return count
                }
            }
        }
        return count
    }
}

private val heading = Regex("(?m)^#{1,6}\\s")
private val openLink = Regex("\\[([^\\]]*)(?:\\](?:\\([^)]*)?)?$")
private val number = Regex("[¥￥]?\\d[\\d:.]*$")

internal fun longAnswer(text: String) =
    text.codePointCount(0, text.length) >= 60 ||
        (heading.containsMatchIn(text) && text.lines().count { it.isNotBlank() && !it.startsWith("#") } >= 2)

internal fun safeTail(raw: String): String {
    val text = raw.replace(openLink, "$1").replace(number, "").let { if (it.endsWith("*") && !it.endsWith("**")) it.dropLast(1) else it }
    val marker = text.lastIndexOf("**")
    return if (marker >= 0 && text.split("**").size % 2 == 0)
        text.removeRange(marker, marker + 2) else text
}
