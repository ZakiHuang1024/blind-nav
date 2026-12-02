package nav.blind.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 云端 TTS 通道（火山 豆包语音 单向流 HTTP）。
 *
 * 只服务 DIALOG / ROUTE 这类“说清楚就行”的播报；安全类由 [AudioBus] 锁死在本地离线 TTS，
 * 走不到这里。念不出来就抛错，AudioBus 会退回本机语音并明说“网络语音用不了”。
 *
 * 为什么用 HTTP 单向流而不是双向流：这几句播报没有实时改稿的需求，单向流少一次握手、
 * 少一套事件状态机，断网/超时也更好收拾。返回 PCM 直接喂 AudioTrack，省掉解码。
 *
 * 线程：speak 立刻返回，取流和出声都在单线程池里；回调统一切回主线程。
 */
class CloudTtsSink(
    private val apiKey: String,
    private val voice: String,
    private val resourceId: String,
    private val url: String
) : SpeechSink {

    private val main = Handler(Looper.getMainLooper())

    /** 单线程串行：一句话念完再念下一句，和 AudioBus 的“同时只有一句”对齐。 */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cloud-tts").apply { isDaemon = true }
    }

    /** 每次 speak/stop 自增。旧任务发现代数变了就自己退出，不回调、不再出声。 */
    private val generation = AtomicInteger(0)

    @Volatile private var conn: HttpURLConnection? = null
    @Volatile private var track: AudioTrack? = null

    override val ready: Boolean
        get() = apiKey.isNotBlank() && voice.isNotBlank() && url.isNotBlank()

    override fun speak(req: SpeechRequest, onDone: () -> Unit, onError: (String) -> Unit) {
        if (!ready) {
            onError("云端语音没配置")
            return
        }
        val gen = generation.incrementAndGet()
        val text = req.text
        worker.execute {
            // 上一句留下的 track 先清掉，避免旧尾音串进新一句
            releaseTrack()
            var audioBytes = 0
            try {
                for (part in TtsText.split(text)) {
                    ensureAlive(gen)
                    audioBytes += fetchAndPlay(part, gen)
                }
                if (gen != generation.get()) return@execute
                // 只有“整句一点音频都没回来”才算云端失败；流正常关闭、分片结束都不是错误
                if (audioBytes == 0) {
                    main.post { onError("云端没返回音频") }
                    return@execute
                }
                main.post(onDone)
            } catch (e: Cancelled) {
                // 被 stop 或被新一句顶掉，静默收场
            } catch (e: InterruptedException) {
                ensureAlive(gen)
            } catch (e: Exception) {
                if (gen == generation.get()) {
                    val reason = e.message?.take(120) ?: e.javaClass.simpleName
                    Log.w(TAG, "cloud tts failed: $reason", e)
                    main.post { onError(reason) }
                }
            }
            // 不在这里释放 track：PCM 可能还在缓冲里等播放，提前 stop/flush 会切掉尾音；
            // 下一句 speak 开头或 stop() 时才释放。
        }
    }

    override fun stop() {
        generation.incrementAndGet()
        try {
            conn?.disconnect()
        } catch (_: Exception) {
        }
        conn = null
        releaseTrack()
    }

    // ---- 取流与出声 ----

    private fun ensureAlive(gen: Int) {
        if (gen != generation.get()) throw Cancelled()
    }

    private fun fetchAndPlay(part: String, gen: Int): Int {
        val body = JSONObject().apply {
            put("user", JSONObject().put("uid", UID))
            put(
                "req_params",
                JSONObject().apply {
                    put("text", part)
                    put("speaker", voice)
                    put(
                        "audio_params",
                        JSONObject().apply {
                            put("format", "pcm")
                            put("sample_rate", SAMPLE_RATE)
                        }
                    )
                }
            )
        }

        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("X-Api-Key", apiKey)
            setRequestProperty("X-Api-Resource-Id", resourceId)
            setRequestProperty("X-Api-Request-Id", UUID.randomUUID().toString())
        }
        conn = c

        try {
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                val raw = (c.errorStream ?: c.inputStream)?.use { st ->
                    BufferedReader(InputStreamReader(st, Charsets.UTF_8)).readText()
                } ?: ""
                throw IllegalStateException("HTTP $code ${raw.replace('\n', ' ').trim().take(160)}")
            }

            BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { reader ->
                var written = 0
                while (true) {
                    ensureAlive(gen)
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val json = JSONObject(line)
                    val chunkCode = json.optInt("code", 0)
                    if (chunkCode != 0 && chunkCode != CODE_FINISHED) {
                        throw IllegalStateException(
                            "code=$chunkCode ${json.optString("message").take(100)}"
                        )
                    }
                    val data = json.optString("data")
                    if (data.isNotEmpty()) {
                        written += writePcm(Base64.decode(data, Base64.DEFAULT), gen)
                    }
                }
                return written
            }
        } finally {
            try {
                c.disconnect()
            } catch (_: Exception) {
            }
            if (conn === c) conn = null
        }
    }

    private fun writePcm(bytes: ByteArray, gen: Int): Int {
        ensureAlive(gen)
        val t = track ?: createTrack().also { track = it }
        var offset = 0
        var written = 0
        while (offset < bytes.size) {
            ensureAlive(gen)
            val n = t.write(bytes, offset, bytes.size - offset)
            if (n < 0) throw IllegalStateException("AudioTrack write=$n")
            if (n == 0) {
                // 缓冲还没腾出位置，稍等再写；0 不是错误，不能据此回退本机语音
                Thread.sleep(1)
                continue
            }
            offset += n
            written += n
        }
        return written
    }

    private fun createTrack(): AudioTrack {
        val minBuffer = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferBytes = if (minBuffer > 0) minBuffer * 2 else SAMPLE_RATE / 2
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.play()
        return t
    }

    /** 幂等：stop() 和任务收尾都会调，谁先到谁释放。 */
    private fun releaseTrack() {
        val t = synchronized(this) { track.also { track = null } } ?: return
        try {
            if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.stop()
            t.flush()
        } catch (_: Exception) {
        }
        try {
            t.release()
        } catch (_: Exception) {
        }
    }

    /** 内部信号：这句作废了，不是错误，不上报。 */
    private class Cancelled : RuntimeException("cancelled")

    companion object {
        private const val TAG = "CloudTtsSink"
        private const val UID = "blind-nav"
        private const val SAMPLE_RATE = 24000
        private const val CONNECT_TIMEOUT_MS = 8000
        private const val READ_TIMEOUT_MS = 20000

        /** 火山流式返回的“本句结束”码。 */
        private const val CODE_FINISHED = 20000000
    }
}
