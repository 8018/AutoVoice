package com.autovoice.app.ui

/** A late frame never catches up by displaying a batch. */
internal class TypewriterController {
    private var nextAt = 0L
    private var count = 0

    fun advance(now: Long, total: Int, pause: (Int) -> Int = { 0 }): Int {
        count = minOf(count, total)
        if (count < total && now >= nextAt) {
            count++
            nextAt = now + 40L + pause(count)
        }
        return count
    }
}

private val heading = Regex("(?m)^#{1,6}\\s")
private val link = Regex("\\[([^\\[\\]]*)\\]\\([^)]*\\)")
private val number = Regex("[¥￥]?\\d[\\d:.]*°?$")
private val unfinishedEmoji = Regex("[\\x{1F000}-\\x{1FAFF}\\u200D\\uFE0F]+$")

internal fun longAnswer(text: String): Boolean {
    val plain = text.replace(link,"$1").replace(heading,"").replace("**","").trim()
    return plain.codePointCount(0, plain.length) >= 60 ||
        (heading.containsMatchIn(text) && text.lineSequence().count { it.isNotBlank() && !it.startsWith("#") } >= 2)
}

/** Keep incomplete syntax in the source until the stream resolves it. */
internal fun safeTail(raw: String): String {
    val start = raw.lastIndexOf('\n') + 1
    var line = raw.substring(start)
    if (line.startsWith("#") || line.startsWith("来源") || line.startsWith("发布于"))
        return raw.take(start)
    val bracket = line.lastIndexOf('[')
    if (bracket >= 0) {
        val end = line.indexOf(']',bracket)
        if (end < 0 || end == line.lastIndex || (line[end+1] == '(' && line.indexOf(')',end) < 0))
            line = line.take(bracket) + line.substring(bracket+1).substringBefore(']')
    }
    line = line.replace(number, "").replace(unfinishedEmoji, "")
    if (line.endsWith("*") && !line.endsWith("**")) line = line.dropLast(1)
    val marker = line.lastIndexOf("**")
    if (marker >= 0 && line.split("**").size % 2 == 0) line = line.removeRange(marker, marker + 2)
    return raw.take(start) + line
}
