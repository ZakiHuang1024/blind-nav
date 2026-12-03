package nav.blind.guide

/** 中文地点与短回答解析。命令词保持严格，澄清阶段允许自然说法。 */
object Heard {

    val aliases = listOf("家", "公司", "菜市场", "地铁站")

    fun normalize(raw: String): String {
        return raw.replace(Regex("[。！？，、,.!\\?：:；;\\s]"), "").trim()
    }

    fun confirm(raw: String): Confirm {
        val s = normalize(raw)
        return when {
            s.contains("取消") || s.contains("不去了") || s.contains("结束") -> Confirm.CANCEL
            s.contains("不对") || s.contains("不是") || s.contains("错了") -> Confirm.NO
            s.contains("换一个") || s.contains("换个") || s.contains("换一家") ||
                s.contains("另一家") || s.contains("重新找") || s.contains("再找") ->
                Confirm.SWITCH
            s in CONFIRM_YES || s.contains("就是这里") ||
                s.contains("就这个") || s.contains("这个可以") ||
                s.contains("走吧") || s.contains("没问题") -> Confirm.YES
            else -> Confirm.UNCLEAR
        }
    }

    fun commandOf(raw: String): Command? {
        val s = normalize(raw)
        return when {
            s.contains("结束导航") || s == "结束" -> Command.END
            (s.contains("目的地") && (s.contains("改") || s.contains("换"))) ||
                s.contains("换个地方") || s == "改地方" -> Command.CHANGE_DEST
            s.contains("停一下") || s == "停下" || s == "暂停" -> Command.PAUSE
            s.contains("继续走") || s == "继续" -> Command.RESUME
            s.contains("重复") -> Command.REPEAT
            s.contains("还有多远") || s == "多远" || s.contains("还有多久") -> Command.HOW_FAR
            s == "确定" || s == "确定结束" -> Command.OK
            else -> null
        }
    }

    fun isCancelDestinationChange(raw: String): Boolean {
        val s = normalize(raw)
        if (s.contains("取消导航") || s.contains("结束导航")) return false
        return s.contains("取消") || s.contains("算了") || s.contains("不去了") ||
            s.contains("不改了") ||
            s.contains("不想改") || s.contains("还是算了") ||
            s.contains("保留原路线") || s.contains("继续原路线")
    }

    fun choice(raw: String): Int? {
        val s = normalize(raw).removeSuffix("吧").removeSuffix("啊").removeSuffix("呀")
        return when {
            s == "1" || s == "一" || s == "壹" ||
                CHOICE_FIRST.any { s == it || hasChoicePrefix(s, it) } -> 1
            s == "2" || s == "二" || s == "贰" ||
                CHOICE_SECOND.any { s == it || hasChoicePrefix(s, it) } -> 2
            else -> null
        }
    }

    fun destinationOf(raw: String): Dest {
        var s = trimRequestTail(stripRequest(normalize(raw)))
        if (s.isEmpty()) return Dest.Empty
        s = s
            .removePrefix("离我最近的")
            .removePrefix("离我最近")
            .removePrefix("最近的那家")
            .removePrefix("最近的")
            .removePrefix("附近的那家")
            .removePrefix("附近的")
        if (s.isEmpty()) return Dest.Empty
        if (s.startsWith("我") && s.removePrefix("我") in aliases) {
            s = s.removePrefix("我")
        }
        if (s.startsWith("我回") && s.removePrefix("我回") in aliases) {
            s = s.removePrefix("我回")
        }
        if (s.startsWith("回") && s.removePrefix("回") in aliases) {
            s = s.removePrefix("回")
        }
        if (s.isEmpty()) return Dest.Empty
        if (isVague(s)) return Dest.Vague
        val name = if (FILLER.any { s.contains(it) }) withoutFiller(s) else s
        if (name in aliases) return Dest.Alias(name)
        val nearest = normalize(raw).let {
            it.contains("最近") || it.contains("附近") || it.contains("离我近")
        }
        return Dest.Query(name, nearest)
    }

    /** 明确说了“带我去/想去/导航到”等换目的地请求时返回地点。 */
    fun destinationRequestOf(raw: String): Dest? {
        val s = normalize(raw)
        if (!hasRequestIntent(s)) return null
        val destination = destinationOf(raw)
        if (destination is Dest.Query && destination.text in CONTEXT_ONLY) return null
        return destination.takeIf { it is Dest.Query || it is Dest.Alias }
    }

    /** 从“不是那家，我想去……”或“换成……”里提取纠正后的地点。 */
    fun replacementDestinationOf(raw: String): Dest? {
        val s = normalize(raw)
        if (CORRECTION_CUES.none { s.contains(it) }) return null
        if (!hasReplacementIntent(s)) return null
        var target = s
        var stripped = true
        while (stripped) {
            stripped = false
            for (prefix in CORRECTION_PREFIXES) {
                if (target.startsWith(prefix)) {
                    target = target.removePrefix(prefix)
                    stripped = true
                    break
                }
            }
        }
        target = trimRequestTail(stripRequest(target))
        if (target.isEmpty()) return null
        return destinationOf(target).takeIf { it is Dest.Query || it is Dest.Alias }
    }

    private fun hasReplacementIntent(raw: String): Boolean {
        var rest = raw
        for (negative in listOf("不是", "不对", "错了")) {
            if (rest.contains(negative)) {
                rest = rest.replaceFirst(negative, "")
                break
            }
        }
        return hasRequestIntent(rest) || REPLACEMENT_MARKERS.any { rest.contains(it) }
    }

    private fun stripRequest(s: String): String {
        var bestStart = -1
        var bestLength = 0
        for (marker in REQUEST_MARKERS) {
            val at = s.indexOf(marker)
            if (at < 0) continue
            if (bestStart == -1 || at < bestStart ||
                (at == bestStart && marker.length > bestLength)
            ) {
                bestStart = at
                bestLength = marker.length
            }
        }
        var body = if (bestStart >= 0) s.substring(bestStart + bestLength) else s
        while (body.startsWith("去") || body.startsWith("到") || body.startsWith("往")) {
            body = body.drop(1)
        }
        return body
    }

    private fun hasRequestIntent(s: String): Boolean {
        if (REQUEST_MARKERS.any { s.contains(it) }) return true
        return s.startsWith("去") || s.startsWith("到") || s.startsWith("往")
    }

    private fun hasChoicePrefix(raw: String, choice: String): Boolean {
        if (!raw.endsWith(choice)) return false
        val prefix = raw.removeSuffix(choice)
        return prefix in setOf("选", "就", "要", "我要", "想要", "我要选", "我选", "是")
    }

    private fun trimRequestTail(raw: String): String {
        var s = raw
        var changed = true
        while (changed) {
            changed = false
            for (tail in REQUEST_TAILS) {
                if (s.endsWith(tail)) {
                    s = s.dropLast(tail.length)
                    changed = true
                    break
                }
            }
        }
        return s
    }

    private val FILLER = listOf("前面", "旁边", "附近", "那个", "这边", "那边")
    private val REQUEST_MARKERS = listOf(
        "能不能带我去", "可不可以带我去", "可以带我去", "能带我去", "能否带我去",
        "麻烦带我去", "请带我去", "帮我导航到", "导航到", "导航去",
        "能不能去", "可不可以去", "可以去", "能去", "能否去", "麻烦去", "请去",
        "改目的地去", "改目的地到", "换目的地去", "换目的地到",
        "改去", "换去", "带我去", "带我回", "领我去", "送我去", "送我回", "我想去", "我想回",
        "我要去", "我要回", "我想找", "我要找", "想去", "要去", "去往", "前往"
    )
    private val REQUEST_TAILS = listOf(
        "可以吗", "行吗", "好吗", "谢谢你", "谢谢", "拜托", "吗", "嘛", "呢", "吧"
    )
    private val CORRECTION_CUES = listOf(
        "不是", "不对", "错了", "换一个", "换个", "换一家", "另一家",
        "改成", "改为", "换成", "换到", "而是"
    )
    private val CORRECTION_PREFIXES = listOf(
        "不是那家", "不是这家", "不是这个", "不是那里", "不是这里", "不是",
        "不对", "错了", "换一家", "换一个", "换个", "另一家",
        "改成", "改为", "换成", "换到", "而是", "是"
    )
    private val REPLACEMENT_MARKERS = listOf(
        "我想去", "我要去", "想去", "要去", "带我去", "导航到", "前往",
        "改成", "改为", "换成", "换到", "而是", "是"
    )
    private val CONFIRM_YES = setOf(
        "对", "对的", "对啊", "对呀", "嗯", "嗯嗯", "嗯对", "是", "是的",
        "好", "好的", "好呀", "好嘞", "行", "可以", "可以啊", "走吧", "走",
        "开始", "开始吧", "没问题", "确定", "确认",
        "就是这里", "就这里", "就这个", "去这里"
    )
    private val CHOICE_FIRST = setOf(
        "第一个", "第1个", "第一项", "第一家", "第一家店", "头一个"
    )
    private val CHOICE_SECOND = setOf(
        "第二个", "第2个", "第二项", "第二家", "第二家店", "后一个"
    )
    private val CONTEXT_ONLY = setOf(
        "这里", "那里", "这里吧", "那里吧", "这个地方", "那个地方",
        "这家", "那家", "这家店", "那家店", "这个", "那个"
    )

    private fun isVague(s: String): Boolean {
        if (FILLER.none { s.contains(it) }) return false
        return withoutFiller(s).length < 2
    }

    private fun withoutFiller(s: String): String {
        var rest = s
        listOf(
            "前面那个", "旁边那个", "附近的", "附近", "前面", "旁边",
            "那个", "这个", "这边", "那边", "超市", "商场", "商店", "店"
        ).forEach { rest = rest.replace(it, "") }
        return rest
    }
}

enum class Confirm { YES, NO, SWITCH, CANCEL, UNCLEAR }

enum class Command { CHANGE_DEST, PAUSE, RESUME, REPEAT, HOW_FAR, END, OK }

sealed class Dest {
    data object Empty : Dest()
    data object Vague : Dest()
    data class Alias(val name: String) : Dest()
    data class Query(val text: String, val nearest: Boolean = false) : Dest()
}
