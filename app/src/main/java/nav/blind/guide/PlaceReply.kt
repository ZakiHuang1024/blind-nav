package nav.blind.guide

/**
 * 大模型只许回一行 JSON。解析失败就当没听懂，不从废话里猜店名。
 */
object PlaceReply {

    fun parse(raw: String): Dest? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val body = raw.substring(start + 1, end)
        val kind = field(body, "kind") ?: return null
        val name = field(body, "name").orEmpty().trim()
        val nearest = field(body, "nearest") == "true"
        return when (kind) {
            "empty" -> Dest.Empty
            "vague" -> Dest.Vague
            "alias" -> aliasOrQuery(name, nearest)
            "query" -> if (name.length < 2) Dest.Vague else Dest.Query(name, nearest)
            else -> null
        }
    }

    private fun aliasOrQuery(name: String, nearest: Boolean): Dest {
        val alias = Heard.aliases.firstOrNull { it == name }
        if (alias != null && !nearest) return Dest.Alias(alias)
        if (name.length < 2) return Dest.Vague
        return Dest.Query(name, nearest)
    }

    private fun field(body: String, key: String): String? {
        val mark = "\"$key\""
        val at = body.indexOf(mark)
        if (at < 0) return null
        val colon = body.indexOf(':', at + mark.length)
        if (colon < 0) return null
        var i = colon + 1
        while (i < body.length && body[i].isWhitespace()) i++
        if (i >= body.length) return null
        if (body[i] == '"') {
            val close = body.indexOf('"', i + 1)
            if (close < 0) return null
            return body.substring(i + 1, close).trim()
        }
        return body.substring(i).takeWhile { it != ',' && it != '\n' && it != '\r' }.trim()
    }
}
