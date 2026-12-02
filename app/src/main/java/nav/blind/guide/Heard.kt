package nav.blind.guide

/** 语音指令只认文档里列的那几句，其余当没听清。 */
object Heard {

    val aliases = listOf("家", "公司", "菜市场", "地铁站")

    fun normalize(raw: String): String {
        return raw.replace(Regex("[。！？，、,.!\\?\\s]"), "").trim()
    }

    fun confirm(raw: String): Confirm {
        val s = normalize(raw)
        return when {
            s.contains("不对") || s.contains("不是") -> Confirm.NO
            s.contains("换一个") || s.contains("换个") -> Confirm.SWITCH
            s.contains("取消") -> Confirm.CANCEL
            s == "对" || s == "对的" || s == "对啊" || s == "嗯对" -> Confirm.YES
            else -> Confirm.UNCLEAR
        }
    }

    fun commandOf(raw: String): Command? {
        val s = normalize(raw)
        return when {
            s.contains("结束导航") || s == "结束" -> Command.END
            s.contains("停一下") || s == "停下" || s == "暂停" -> Command.PAUSE
            s.contains("继续走") || s == "继续" -> Command.RESUME
            s.contains("重复") -> Command.REPEAT
            s.contains("还有多远") || s == "多远" || s.contains("还有多久") -> Command.HOW_FAR
            s == "确定" || s == "确定结束" -> Command.OK
            else -> null
        }
    }

    fun choice(raw: String): Int? {
        val s = normalize(raw)
        return when {
            s == "1" || s == "一" || s == "壹" || s.contains("第一") -> 1
            s == "2" || s == "二" || s.contains("第二") -> 2
            else -> null
        }
    }

    fun destinationOf(raw: String): Dest {
        var s = normalize(raw)
        if (s.isEmpty()) return Dest.Empty
        val prefixes = listOf("我要去", "我想去", "帮我去", "导航到", "带我去", "去往", "前往", "我去", "去", "到")
        for (prefix in prefixes) {
            if (s.startsWith(prefix)) {
                s = s.removePrefix(prefix)
                break
            }
        }
        if (s.startsWith("我") && s.removePrefix("我") in aliases) {
            s = s.removePrefix("我")
        }
        if (s.isEmpty()) return Dest.Empty
        if (isVague(s)) return Dest.Vague
        val name = if (FILLER.any { s.contains(it) }) withoutFiller(s) else s
        if (name in aliases) return Dest.Alias(name)
        return Dest.Query(name)
    }

    private val FILLER = listOf("前面", "旁边", "附近", "那个", "这边", "那边")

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

enum class Command { PAUSE, RESUME, REPEAT, HOW_FAR, END, OK }

sealed class Dest {
    data object Empty : Dest()
    data object Vague : Dest()
    data class Alias(val name: String) : Dest()
    data class Query(val text: String, val nearest: Boolean = false) : Dest()
}
