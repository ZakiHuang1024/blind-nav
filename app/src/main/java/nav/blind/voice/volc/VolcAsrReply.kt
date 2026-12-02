package nav.blind.voice.volc

import org.json.JSONObject

/** 一条分句。[definite] 为 true 表示服务端判定这句说完了。 */
data class AsrSegment(val text: String, val definite: Boolean, val startMs: Int)

/** 一包识别结果：整段文本 + 分句列表。 */
data class AsrReply(val text: String, val segments: List<AsrSegment>)

/**
 * 火山大模型流式识别（`/api/v3/sauc/`）的请求配置与回包解析。
 * 纯函数，不碰网络和安卓，JVM 单测覆盖；帧编解码见 [VolcFrameCodec]。
 */
object VolcAsrReply {

    /** 客户端第一帧的会话参数。采样率必须和录音一致，否则识别出来是噪声。 */
    fun buildConfig(
        sampleRate: Int = 16000,
        uid: String = "blind-nav",
        endWindowMs: Int = 800,
        enableNonStream: Boolean = true
    ): String = JSONObject().apply {
        put("user", JSONObject().put("uid", uid))
        put(
            "audio",
            JSONObject().apply {
                put("format", "pcm")
                put("codec", "raw")
                put("rate", sampleRate)
                put("bits", 16)
                put("channel", 1)
            }
        )
        put(
            "request",
            JSONObject().apply {
                put("model_name", "bigmodel")
                put("enable_itn", true)
                put("enable_punc", true)
                put("enable_ddc", true)
                put("show_utterances", true)
                put("result_type", "full")
                // 二遍识别：流式先出字，分句再用非流式重识别，definite 才可信
                put("enable_nonstream", enableNonStream)
                put("end_window_size", endWindowMs)
            }
        )
    }.toString()

    /** 解析一包回包；没有 result 字段（心跳、纯元信息）时返回 null。 */
    fun parse(payload: String): AsrReply? {
        val root = try {
            JSONObject(payload)
        } catch (e: Exception) {
            return null
        }
        val result = root.optJSONObject("result") ?: return null
        val text = result.optString("text")
        val segs = ArrayList<AsrSegment>()
        val arr = result.optJSONArray("utterances")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val t = o.optString("text")
                if (t.isEmpty()) continue
                segs.add(
                    AsrSegment(
                        text = t,
                        definite = o.optBoolean("definite", false),
                        startMs = o.optInt("start_time", 0)
                    )
                )
            }
        }
        return AsrReply(text, segs)
    }

    /**
     * 挑出这次新判定的分句。[seen] 记录已经吐过的分句起点，避免同一句重复交给会话。
     * result_type=full 时每包都带全部历史分句，所以必须去重。
     */
    fun newDefinite(reply: AsrReply, seen: MutableSet<Int>): List<String> {
        val out = ArrayList<String>()
        for (s in reply.segments) {
            if (!s.definite) continue
            if (!seen.add(s.startMs)) continue
            out.add(s.text.trim())
        }
        return out.filter { it.isNotEmpty() }
    }
}
