package com.autovoice.app.ui

internal data class GuideChapter(val day: String, val heading: String, val markdown: String)
internal data class GuideDocument(val title: String, val chapters: List<GuideChapter>)

private val dayHeading = Regex(
    """^(第\s*[零一二两三四五六七八九十百\d]+\s*[天日]|Day\s*\d+|D\d+)(?=$|[\s:：·、|｜\-—（(])""",
    RegexOption.IGNORE_CASE,
)
private val headingMarker = Regex("""^#{1,6}\s+""")
private fun dayLabel(value: String): String {
    val number = value.filter(Char::isDigit).toIntOrNull()
    val chinese = "零一二三四五六七八九十"
    val label = when {
        number == null -> value.filterNot(Char::isWhitespace).removePrefix("第").dropLast(1)
        number in 1..10 -> chinese[number].toString()
        else -> number.toString()
    }
    return "第${label}天"
}
private val separator = Regex("""^\s*(?:---+|\*\*\*+|___+)\s*$""")
private val tableRule = Regex("""^\|?\s*:?-{3,}:?\s*(?:\|\s*:?-{3,}:?\s*)+\|?$""")

/** Preserve raw Markdown except for document/day headings and wide tables. */
internal fun parseGuide(markdown: String): GuideDocument {
    val lines = markdown.trim().lines()
    val chapters = mutableListOf<GuideChapter>()
    var title = ""
    var day = ""
    var heading = ""
    val body = mutableListOf<String>()
    fun finish() {
        val text = body.joinToString("\n").trim()
        if (day.isNotEmpty() || text.isNotEmpty()) chapters.add(GuideChapter(day, heading, text))
        body.clear()
    }
    var i = 0
    while (i < lines.size) {
        val raw = lines[i++]
        val line = raw.trim()
        if (separator.matches(line)) continue
        val plain = line.replaceFirst(headingMarker, "").replace("**", "").trim()
        val match = dayHeading.find(plain)
        when {
            match != null -> {
                finish()
                day = dayLabel(match.value)
                heading = plain.drop(match.value.length).trimStart(' ', ':', '：', '·', '、', '|', '｜', '-', '—')
            }
            i == 1 && (headingMarker.containsMatchIn(line) || (line.startsWith("**") && line.endsWith("**"))) -> title = plain
            i < lines.size && '|' in line && tableRule.matches(lines[i].trim()) -> {
                // Stack table cells on a narrow display, retaining the original column labels.
                val headers = cells(line)
                i++
                while (i < lines.size && '|' in lines[i]) {
                    val values = cells(lines[i++])
                    body.add("")
                    values.forEachIndexed { index, value ->
                        if (value.isNotBlank()) {
                            val label = headers.getOrNull(index).orEmpty().replace("**", "")
                            body.add(if (label.isBlank()) "$value  " else "**$label**　$value  ")
                        }
                    }
                }
                body.add("")
            }
            headingMarker.containsMatchIn(line) -> body.add("#### $plain")
            else -> body.add(raw)
        }
    }
    finish()
    return GuideDocument(title, chapters)
}

private fun cells(line: String) = line.trim().trim('|').split('|').map { it.trim() }
