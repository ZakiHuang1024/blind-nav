package nav.blind.audio

/**
 * 长句切分：云端 TTS 单次请求文本太长会拖慢首包，也不利于被“停一下”及时掐断。
 * 只在标点处切，不切断词；纯函数，方便单测。
 */
internal object TtsText {

    /** 无条件断句的强标点。 */
    private const val HARD = "。！？!?；;\n"

    /** 句子已经够长了，才允许在这些标点处断开。 */
    private const val SOFT = "，,、：:"

    /**
     * 把 [text] 切成若干段，每段尽量不超过 [max] 个字符。
     * 没有标点的长句只能硬切，保证不会出现超长请求。
     */
    fun split(text: String, max: Int = 100): List<String> {
        val src = text.trim()
        if (src.isEmpty()) return emptyList()
        if (src.length <= max) return listOf(src)
        require(max > 1) { "max too small" }

        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (ch in src) {
            sb.append(ch)
            if (sb.length >= max * 2) {
                out.add(sb.toString().trim())
                sb.setLength(0)
                continue
            }
            val hard = HARD.indexOf(ch) >= 0
            val soft = sb.length >= max && SOFT.indexOf(ch) >= 0
            if (hard || soft) {
                out.add(sb.toString().trim())
                sb.setLength(0)
            }
        }
        if (sb.isNotBlank()) out.add(sb.toString().trim())
        return out.filter { it.isNotBlank() }
    }
}
