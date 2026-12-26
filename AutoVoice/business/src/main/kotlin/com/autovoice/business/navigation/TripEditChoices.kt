package com.autovoice.business.navigation

import com.autovoice.navigation.*

internal fun categoryFor(query: String?): MapAlongCategory? {
    val name = query?.removePrefix("一")?.removePrefix("个")?.removePrefix("家")?.removeSuffix("吧")
    if (name == "厕所" || name == "卫生间") return MapAlongCategory.TOILET
    return MapAlongCategory.entries.firstOrNull { it.label == name }
}

internal fun editCandidates(offer: Trip?): List<Candidate> {
    val stop = offer?.stops?.singleOrNull()
    val ref = offer?.queryRef
    return if (stop == null || ref == null || offer.requirements.isNotEmpty() || offer.preferences.isNotEmpty()) emptyList()
        else stop.choices.filter { it.evidenceRef != null && it.point.crs == Crs.GCJ02 }.map {
            Candidate(it.id, NavigationTarget(it.name, it.point.lat, it.point.lon), EditEvidence(ref, stop.id, it))
        }
}

internal fun Draft.answerList(
    text: String, shown: NavigationPanel?, paused: NavigationPanel?,
    show: (Draft, String, List<Pair<String, String>>) -> String,
    choose: (Draft, Int) -> String,
): String? {
    val options = when {
        question != null -> editor.stops.map { it.id to it.name }
        choices.isNotEmpty() -> choices.map { it.id to it.target.name }
        else -> return null
    }
    val resume = Regex("刚才(?:那个|的)?(.+?)[，,]?(?:选|选择)第([一二三四五12345])(?:个|家|站)?").matchEntire(text)
    if (text in setOf("好", "好的", "确认", "确认修改", "嗯", "就这样", "换一家", "继续修改")) return null
    val name = text.removePrefix("选择").removePrefix("选")
    if (name.length < 2 && options.none { it.second == name }) return null
    val matches = options.indices.filter { name.isNotBlank() && options[it].second.contains(name) }
    if (resume == null && (shown == null || matches.isEmpty())) return null
    val index = if (resume == null) matches.singleOrNull() else {
        val anchor = resume.groupValues[1]
        val i = "一二三四五12345".indexOf(resume.groupValues[2]) % 5
        i.takeIf { options.getOrNull(it)?.second?.contains(anchor) == true }
    }
    val question = shown ?: paused
    // A repeated shared name asks for clarification on the existing list.
    // Keep its original identity, order, evidence and listening deadline.
    if (index == null && shown != null && shown.options == options) return shown.prompt
    if (index == null || question?.options != options) {
        val labels = options.mapIndexed { i, option -> "第${i + 1}个${option.second}" }.joinToString("，")
        return show(this, "$labels，请重新选择", options)
    }
    return choose(this, index)
}
