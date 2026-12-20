package com.autovoice.navigation

/** Classification is independent of the current map, search and presentation lifecycle. */
object TripEditPolicy {
    enum class Placement { REPLACE, BEFORE, AFTER, REMOVE_THEN_ADD }

    data class EditIntent(
        val adding: Boolean,
        val placement: Placement?,
        val reference: String?,
        val query: String?,
        val addedPlace: String?,
        val namedChange: String?,
    )

    private val addCommand = Regex("^(?:再|中途|沿途|顺路|路上|帮我|给我)*(?:添加|加一个|加个|加一站|加上|增加|新增|插入|顺路去|顺便去|中途去|途经(?!点)|先去一下|去趟)|加为途经点|加进去")
    private val another = Regex("^(?:请)?(?:帮我)?换(?:一家|一个|个|一座|座)(加油站|充电站|服务区|洗手间|餐饮|厕所|卫生间)吧?$")
    private val insertAfter = Regex("^(?:在)?([^，,。！？]+?)(?:之后|后面|后)[，,]?再?(?:添加|新增|增加|插入|加|去)(?:一个|个)?(?:途[经径]点)?(.+)$")
    private val insertBefore = Regex("^(?:在)?([^，,。！？]+?)(?:之前|前面|前)[，,]?(?:先去|先?(?:添加|新增|增加|插入|加))(?:一个|个)?(?:途[经径]点)?(.+)$")
    private val timeAnchor = Regex("(?:早饭|早餐|午饭|午餐|晚饭|晚餐|上班|下班|开会|散会|睡觉|出发|到家|[一二三四五六七八九十0-9]+点)$")
    private fun insertion(text: String) = (insertBefore.matchEntire(text) ?: insertAfter.matchEntire(text))
        ?.takeUnless { timeAnchor.containsMatchIn(it.groupValues[1]) }

    private val otherCommand = Regex(
        "(?:闹钟|日程|联系人|歌词|播放列表|车窗|空调|音乐|备忘录|消息)" +
            "(?:调到|调成|改成|改为|换成|设为|设置|删掉|删除|不要了|吧?$)"
    )
    fun otherBusiness(text: String) = !text.contains("途经点") && !text.contains("途径点") &&
        otherCommand.containsMatchIn(text)
    fun isEditRequest(text: String) = !otherBusiness(text) && (addCommand.containsMatchIn(text) ||
        another.matches(text) || insertion(text) != null ||
        Regex("途[径经]点|删|移除|去掉|不去了|不要了|移到|移动到|放到|放在|挪到|排到|排在|换成|改成|改为").containsMatchIn(text))
    private val askAdd = Regex("(?:再)?(?:添加|新增|增加|加|插入)(?:一个|个)?途经点吧?")
    private val passedStation = Regex("(?:跳过|已经过了|已经过|已过)(第[一二三四1-4](?:站|个途经点))")
    private val askDelete = Regex("(?:再)?(?:删除|删掉|删|移除|去掉)(?:一个|个|哪个)?途经点吧?")
    private val clearAnswer = Regex("(?:全部|全都|都)(?:删掉|删除|删了|移除|不要了|清空)吧?")
    private val lastChoice = Regex("(?:选择|选|就)?最后一[个家站]吧?")
    private val ordinalChoice = Regex("(?:把|选择|选|就)?第?([一二三四五12345])(?:个|家|站)?(?:加为途经点|加进去|吧)?")

    private val removeThenAdd = Regex("^(?:把)?(.+?)(?:不要了|不去了|删掉)[，,]?再(?:帮我)?(?:找|加|去)(.+)$")
    private val replace = Regex("^(?:把)?(.+?)(?:换成|改成|改为)(.+)$")

    /** Null rejects a temporal anchor even if it looks like a route insertion. */
    fun classify(text: String): EditIntent? {
        val insert = insertion(text)
        val before = insertBefore.matches(text)
        if (insert == null && (before || insertAfter.matches(text))) return null
        val compound = removeThenAdd.matchEntire(text)
        val replacing = replace.matchEntire(text)
        val named = another.matchEntire(text)?.groupValues?.get(1)
        val add = addCommand.find(text)
        val placement = when {
            before -> Placement.BEFORE
            insert != null -> Placement.AFTER
            compound != null -> Placement.REMOVE_THEN_ADD
            replacing != null || named != null -> Placement.REPLACE
            else -> null
        }
        return EditIntent(
            add != null || insert != null, placement,
            (replacing ?: compound ?: insert)?.groupValues?.get(1) ?: named,
            (compound ?: replacing ?: insert)?.groupValues?.get(2) ?: named,
            add?.takeIf { it.range.first == 0 }
                ?.let { text.substring(it.range.last + 1).removePrefix("途经点").removePrefix("一站") },
            named,
        )
    }

    fun askAdd(text: String) = askAdd.matches(text)
    fun askDelete(text: String) = askDelete.matches(text)
    fun clearAnswer(text: String) = clearAnswer.matches(text)
    fun lastChoice(text: String) = lastChoice.matches(text)
    fun passedStation(text: String) = passedStation.matchEntire(text)?.groupValues?.get(1)
    fun ordinal(text: String): Int? = ordinalChoice.matchEntire(text)?.groupValues?.get(1)
        ?.let { "一二三四五12345".indexOf(it) % 5 }

    data class Snapshot(val route: String, val version: Long, val previewId: String, val expiresAt: Long)
    data class Current(val route: String?, val version: Long, val previewId: String?, val now: Long)
    enum class EditDecision { ALLOW, STALE }

    /** Recheck after each asynchronous lookup. The caller owns consumption under its lock. */
    fun authorize(snapshot: Snapshot, current: Current, selection: String?): EditDecision =
        if (snapshot.route == current.route && snapshot.version == current.version &&
            snapshot.previewId == current.previewId && snapshot.previewId == selection &&
            current.now < snapshot.expiresAt) EditDecision.ALLOW else EditDecision.STALE

    fun previewValid(at: Long, now: Long, window: Long, sameRoute: Boolean, sameTrip: Boolean): Boolean =
        sameRoute && sameTrip && now - at in 0L until window
}
