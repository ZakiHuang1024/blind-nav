package nav.blind.guide

import android.util.Log
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * 只把“要去哪里”交给云端模型。障碍和红绿灯不经过这里。
 * 密钥为空时不创建客户端。
 */
data class UnderstandHit(
    val dest: Dest?,
    val http: Int,
    val body: String
)

/** 工作线程上预构造完成的视觉请求；为空表示当前配置无法发起网络。 */
internal class PreparedVisionRequest internal constructor(
    internal val question: String,
    internal val httpRequest: Request?
)

class LlmPlaceClient(
    private val endpoint: String,
    private val model: String,
    private val apiKey: String,
    private val style: Style
) {
    enum class Style { CHAT, RESPONSES }

    private val visionHttp = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    fun understand(utterance: String, city: String, wgs: LatLng?): UnderstandHit {
        if (apiKey.isBlank() || utterance.isBlank()) return UnderstandHit(null, 0, "密钥是空的")
        return try {
            val body = when (style) {
                Style.CHAT -> chatBody(utterance, city, wgs)
                Style.RESPONSES -> responsesBody(utterance, city, wgs)
            }
            val (code, text) = post(body)
            if (code !in 200..299) {
                Log.w(TAG, "place llm http $code")
                return UnderstandHit(null, code, text.take(400))
            }
            val content = when (style) {
                Style.CHAT -> chatText(text)
                Style.RESPONSES -> responsesText(text)
            }
            Log.i(TAG, "http=$code content=${content.take(160)}")
            UnderstandHit(PlaceReply.parse(content), code, content.ifBlank { text }.take(400))
        } catch (e: Exception) {
            Log.w(TAG, "place llm failed", e)
            UnderstandHit(null, -1, e.javaClass.simpleName)
        }
    }

    /** 问答框用。一句话口语，不走地点 JSON。 */
    fun reply(question: String): String {
        if (apiKey.isBlank() || question.isBlank()) return "没查到"
        return try {
            val asked = JSONObject().put("type", "input_text").put("text", question)
            val body = when (style) {
                Style.CHAT -> JSONObject()
                    .put("model", model)
                    .put("temperature", 0)
                    .put(
                        "messages",
                        JSONArray()
                            .put(JSONObject().put("role", "system").put("content", LlmPrompt.CHAT))
                            .put(JSONObject().put("role", "user").put("content", question))
                    )
                Style.RESPONSES -> JSONObject()
                    .put("model", model)
                    .put("stream", false)
                    .put("instructions", LlmPrompt.CHAT)
                    .put(
                        "input",
                        JSONArray().put(
                            JSONObject().put("role", "user").put("content", JSONArray().put(asked))
                        )
                    )
            }
            val (code, text) = post(body)
            if (code !in 200..299) return "没查到"
            val content = when (style) {
                Style.CHAT -> chatText(text)
                Style.RESPONSES -> responsesText(text)
            }
            content.ifBlank { "没查到" }
        } catch (e: Exception) {
            Log.w(TAG, "reply failed", e)
            "没查到"
        }
    }

    /**
     * 只做 JSON、Base64 和 OkHttp Request 构造，不创建 Call，也不启动网络。
     * 必须由工作线程调用。
     */
    internal fun prepareVision(
        question: String,
        jpeg: ByteArray?
    ): PreparedVisionRequest {
        if (apiKey.isBlank() || question.isBlank()) {
            return PreparedVisionRequest(question, null)
        }
        val request = try {
            Request.Builder()
                .url(endpoint)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Authorization", "Bearer $apiKey")
                .post(
                    visionBody(question, jpeg).toString()
                        .toRequestBody(JSON_MEDIA_TYPE)
                )
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "vision request build failed", e)
            null
        }
        return PreparedVisionRequest(question, request)
    }

    /**
     * 先同步交出 Call.cancel 句柄，再 enqueue。控制器会在短锁内确认请求仍为当前后调用这里。
     * 已经发出的传输无法追回，因而迟到的回调仍必须由调用方按请求号过滤。
     */
    internal fun startVision(
        prepared: PreparedVisionRequest,
        onCancelReady: (() -> Unit) -> Unit,
        onResult: (String) -> Unit
    ) {
        val request = prepared.httpRequest
        if (request == null) {
            onResult("")
            return
        }
        val call = visionHttp.newCall(request)
        val cancel: () -> Unit = { call.cancel() }
        onCancelReady(cancel)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: java.io.IOException) {
                if (!call.isCanceled()) Log.w(TAG, "vision reply failed", e)
                onResult("")
            }

            override fun onResponse(call: Call, response: okhttp3.Response) {
                val result = try {
                    response.use {
                        if (!it.isSuccessful) {
                            Log.w(TAG, "vision reply http ${it.code}")
                            ""
                        } else {
                            val text = it.body?.string().orEmpty()
                            when (style) {
                                Style.CHAT -> chatText(text)
                                Style.RESPONSES -> responsesText(text)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "vision response read failed", e)
                    ""
                }
                onResult(result)
            }
        })
    }

    private fun visionBody(question: String, jpeg: ByteArray?): JSONObject {
        val parts = JSONArray().put(
            JSONObject().put("type", "input_text").put("text", question)
        )
        if (jpeg != null && jpeg.isNotEmpty()) {
            val dataUrl = "data:image/jpeg;base64," +
                jpeg.toByteString().base64()
            parts.put(JSONObject().put("type", "input_image").put("image_url", dataUrl))
        }
        return when (style) {
            Style.CHAT -> JSONObject()
                .put("model", model)
                .put("temperature", 0)
                .put(
                    "messages",
                    JSONArray()
                        .put(JSONObject().put("role", "system").put("content", AjinPrompt.SYSTEM))
                        .put(JSONObject().put("role", "user").put("content", parts))
                )
            Style.RESPONSES -> JSONObject()
                .put("model", model)
                .put("stream", false)
                .put("instructions", AjinPrompt.SYSTEM)
                .put(
                    "input",
                    JSONArray().put(
                        JSONObject().put("role", "user").put("content", parts)
                    )
                )
        }
    }

    private fun post(body: JSONObject): Pair<Int, String> {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4_000
            readTimeout = 8_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Authorization", "Bearer $apiKey")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()
            ?.use { it.readText() }
            .orEmpty()
        return code to text
    }

    private fun chatBody(utterance: String, city: String, wgs: LatLng?): JSONObject {
        return JSONObject()
            .put("model", model)
            .put("temperature", 0)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", LlmPrompt.SYSTEM))
                    .put(JSONObject().put("role", "user").put("content", LlmPrompt.userMessage(utterance, city, wgs)))
            )
    }

    private fun responsesBody(utterance: String, city: String, wgs: LatLng?): JSONObject {
        val user = JSONObject()
            .put("type", "input_text")
            .put("text", LlmPrompt.userMessage(utterance, city, wgs))
        return JSONObject()
            .put("model", model)
            .put("stream", false)
            .put("instructions", LlmPrompt.SYSTEM)
            .put(
                "input",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", JSONArray().put(user))
                )
            )
    }

    companion object {
        private const val TAG = "LlmPlace"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun chatText(raw: String): String {
            return JSONObject(raw)
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                .orEmpty()
        }

        /** 豆包 Responses：从 output 里抽出可念的那一段字。 */
        fun responsesText(raw: String): String {
            val root = JSONObject(raw)
            val output = root.optJSONArray("output") ?: return root.optString("output_text")
            val parts = ArrayList<String>()
            for (i in 0 until output.length()) {
                val item = output.optJSONObject(i) ?: continue
                val content = item.optJSONArray("content")
                if (content != null) {
                    for (j in 0 until content.length()) {
                        val piece = content.optJSONObject(j) ?: continue
                        val text = piece.optString("text").ifBlank {
                            piece.optString("output_text")
                        }
                        if (text.isNotBlank()) parts += text
                    }
                } else {
                    val text = item.optString("text")
                    if (text.isNotBlank()) parts += text
                }
            }
            return parts.joinToString("").ifBlank { root.optString("output_text") }
        }

        fun create(provider: String, apiKey: String, model: String, baseUrl: String): LlmPlaceClient? {
            if (apiKey.isBlank()) return null
            val name = provider.trim().lowercase()
            val doubao = name == "doubao" || name == "ark" || name == "volces"
            val deepseek = name == "deepseek"
            val style = if (doubao) Style.RESPONSES else Style.CHAT
            val endpoint = baseUrl.ifBlank {
                when {
                    doubao -> "https://ark.cn-beijing.volces.com/api/v3/responses"
                    deepseek -> "https://api.deepseek.com/chat/completions"
                    else -> "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"
                }
            }
            val chosen = model.ifBlank {
                when {
                    doubao -> "doubao-seed-2-1-lite-260915"
                    deepseek -> "deepseek-chat"
                    else -> "qwen-turbo"
                }
            }
            Log.i(TAG, "provider=$name model=$chosen style=$style")
            return LlmPlaceClient(endpoint, chosen, apiKey, style)
        }
    }
}
