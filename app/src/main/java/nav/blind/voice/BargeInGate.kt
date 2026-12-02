package nav.blind.voice

import nav.blind.audio.SpeechPriority
import nav.blind.audio.SpeechRequest

enum class BargeDecision {
    /** 用户说了停止词（停一下/暂停），连紧急播报也要停 */
    ALLOW_STOP,

    /** 普通插话，当前这句允许被打断 */
    ALLOW_INTERRUPT,

    /** 识别到的就是自己刚念的内容（外放回声），不能打断 */
    DENY_ECHO,

    /** 当前是紧急播报，除停止词外一律不许打断 */
    DENY_PROTECTED,

    /** 字太少，先攒够再判断 */
    DENY_TOO_SHORT
}

/**
 * 打断门（全双工任务卡 3.6）：决定一句识别出来的话能不能打断当前播报。
 *
 * 三条硬规则：
 * 1. “停一下 / 暂停”永远能停，包括正在念的紧急句——这是用户最后的控制权；
 * 2. 紧急句（2 米内障碍、长震动）默认不可被环境人声打断，防误触；
 * 3. 跟自己正在念的内容太像的，判为外放回声，不算插话。
 *
 * 只有文本还不够，真机上必须再叠一层 VAD + AEC；这里负责文本侧的最后一道闸。
 */
class BargeInGate(private val echoThreshold: Float = 0.55f) {

    fun isStopCommand(text: String): Boolean {
        val t = normalize(text)
        if (t.isEmpty()) return false
        // 必须是开头就说停止词。否则“先停下等红绿灯”这种自己的播报也会被判成用户要停，
        // 外放回声就能把紧急播报掐掉。
        return STOP_WORDS.any { t.startsWith(it) }
    }

    fun evaluate(current: SpeechRequest?, partial: String): BargeDecision {
        val text = normalize(partial)
        if (text.isEmpty()) return BargeDecision.DENY_TOO_SHORT
        if (isStopCommand(text)) return BargeDecision.ALLOW_STOP

        val cur = current ?: return BargeDecision.ALLOW_INTERRUPT
        if (cur.priority == SpeechPriority.EMERGENCY) return BargeDecision.DENY_PROTECTED
        if (!cur.interruptible) return BargeDecision.DENY_PROTECTED
        if (similarity(text, normalize(cur.text)) >= echoThreshold) return BargeDecision.DENY_ECHO
        // 两三个字的碎片先不打断，避免“那个”“嗯”把安全提示掐掉
        if (text.length < MIN_INTERRUPT_LENGTH) return BargeDecision.DENY_TOO_SHORT
        return BargeDecision.ALLOW_INTERRUPT
    }

    /** 唤醒词钩子（下一单“阿珍阿珍”）。本单只暴露事件，不触发任何行为。 */
    fun matchesWake(text: String): Boolean {
        val t = normalize(text)
        return t.contains(WAKE_WORD)
    }

    /** 字符二元组 Jaccard。够用、够快，纯 Kotlin 可单测。入参自己会归一化。 */
    fun similarity(a: String, b: String): Float {
        val x = normalize(a)
        val y = normalize(b)
        if (x == y) return 1f
        if (x.length < 2 || y.length < 2) return 0f
        val sa = bigrams(x)
        val sb = bigrams(y)
        if (sa.isEmpty() || sb.isEmpty()) return 0f
        val inter = sa.count { sb.contains(it) }
        val union = sa.size + sb.size - inter
        return if (union == 0) 0f else inter.toFloat() / union
    }

    private fun bigrams(s: String): Set<String> {
        if (s.length < 2) return emptySet()
        val out = HashSet<String>(s.length)
        for (i in 0 until s.length - 1) out.add(s.substring(i, i + 2))
        return out
    }

    private fun normalize(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            if (ch.isWhitespace()) continue
            if (ch in PUNCTUATION) continue
            sb.append(ch)
        }
        return sb.toString()
    }

    companion object {
        const val WAKE_WORD = "阿珍阿珍"
        const val MIN_INTERRUPT_LENGTH = 3

        val STOP_WORDS = listOf("停一下", "停下", "暂停", "别说了", "先别说", "安静")

        private val PUNCTUATION = charArrayOf(
            '，', '。', '！', '？', '、', '；', '：', '“', '”', '‘', '’',
            '（', '）', ',', '.', '!', '?', ';', ':', '"', '\'', '(', ')', '…', '—'
        )
    }
}
