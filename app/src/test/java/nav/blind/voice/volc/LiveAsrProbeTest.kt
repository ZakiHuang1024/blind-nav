package nav.blind.voice.volc

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 活体探针：用真实 Key 走一遍「TTS 出音频 → 流式 ASR 识别」，
 * 验证的是线上真正吃的那套帧格式和回包解析，不是 mock。
 *
 * 没有 Key 时自动跳过（Assume），所以可以留在仓库里当回归工具。
 * 运行：./gradlew testDebugUnitTest --tests "*LiveAsrProbeTest*"
 */
class LiveAsrProbeTest {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun readKey(): String? {
        val candidates = listOf(File("local.properties"), File("../local.properties"))
        val file = candidates.firstOrNull { it.exists() } ?: return null
        return file.readLines()
            .firstOrNull { it.startsWith("speech.api.key=") }
            ?.substringAfter('=')
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    @Test
    fun recognizesWhatTtsJustSaid() {
        val key = readKey()
        assumeTrue("没有 speech.api.key，跳过活体测试", key != null)
        val apiKey = key!!

        val pcm = ttsPcm(apiKey, TTS_TEXT)
        assertTrue("TTS 没拿到音频", pcm.size > 8000)

        val heard = asrOnce(apiKey, pcm)
        println("ASR 回包文本: $heard")
        assertTrue("识别结果为空", heard.isNotBlank())
        // 只要求关键词命中，避免标点/断句差异让测试变脆
        assertTrue("没听到关键词：$heard", heard.contains("台阶") || heard.contains("停下"))
    }

    // ---- TTS ----

    private fun ttsPcm(apiKey: String, text: String): ByteArray {
        val body = JSONObject().apply {
            put("user", JSONObject().put("uid", "live-probe"))
            put(
                "req_params",
                JSONObject().apply {
                    put("text", text)
                    put("speaker", "zh_female_xiaohe_uranus_bigtts")
                    put(
                        "audio_params",
                        JSONObject().apply {
                            put("format", "pcm")
                            put("sample_rate", 16000)
                        }
                    )
                }
            )
        }.toString()

        val request = Request.Builder()
            .url("https://openspeech.bytedance.com/api/v3/tts/unidirectional")
            .addHeader("X-Api-Key", apiKey)
            .addHeader("X-Api-Resource-Id", "seed-tts-2.0")
            .addHeader("X-Api-Request-Id", UUID.randomUUID().toString())
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            assertTrue("TTS HTTP ${resp.code}: $text", resp.isSuccessful)
            val out = java.io.ByteArrayOutputStream()
            text.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                val json = JSONObject(line)
                val data = json.optString("data")
                if (data.isNotEmpty()) out.write(java.util.Base64.getDecoder().decode(data))
            }
            return out.toByteArray()
        }
    }

    // ---- ASR ----

    private fun asrOnce(apiKey: String, pcm: ByteArray): String {
        val reader = VolcFrameReader()
        val finals = StringBuilder()
        val closed = CountDownLatch(1)

        val request = Request.Builder()
            .url("wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async")
            .addHeader("X-Api-Key", apiKey)
            .addHeader("X-Api-Resource-Id", "volc.seedasr.sauc.duration")
            .addHeader("X-Api-Connect-Id", UUID.randomUUID().toString())
            .build()

        val seen = HashSet<Int>()
        val socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val cfg = VolcAsrReply.buildConfig(sampleRate = 16000)
                    webSocket.send(VolcFrameCodec.fullClientRequest(cfg.toByteArray()).toByteString())
                    Thread {
                        val chunk = 6400
                        var off = 0
                        while (off < pcm.size) {
                            val n = minOf(chunk, pcm.size - off)
                            webSocket.send(
                                VolcFrameCodec.audioFrame(pcm.copyOfRange(off, off + n)).toByteString()
                            )
                            off += n
                            Thread.sleep(100)
                        }
                        webSocket.send(VolcFrameCodec.audioFrame(ByteArray(0), last = true).toByteString())
                    }.start()
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    reader.feed(bytes.toByteArray()).forEach { frame ->
                        if (frame.msgType == VolcProtocol.MsgType.ERROR) {
                            println("ASR 错误帧 ${frame.errorCode}: ${String(frame.payload)}")
                            return@forEach
                        }
                        if (frame.msgType != VolcProtocol.MsgType.FULL_SERVER_RESPONSE) return@forEach
                        val reply = VolcAsrReply.parse(String(frame.payload)) ?: return@forEach
                        VolcAsrReply.newDefinite(reply, seen).forEach { finals.append(it) }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    println("ASR 连接失败 ${response?.code}: ${t.message}")
                    closed.countDown()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    closed.countDown()
                }
            }
        )

        closed.await(20, TimeUnit.SECONDS)
        socket.close(1000, "done")
        return finals.toString()
    }

    companion object {
        private const val TTS_TEXT = "前方五米有台阶，请停下。"
    }
}
