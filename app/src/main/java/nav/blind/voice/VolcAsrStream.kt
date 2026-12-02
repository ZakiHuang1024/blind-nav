package nav.blind.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import nav.blind.voice.volc.VolcAsrReply
import nav.blind.voice.volc.VolcFrame
import nav.blind.voice.volc.VolcFrameCodec
import nav.blind.voice.volc.VolcFrameReader
import nav.blind.voice.volc.VolcProtocol
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 火山大模型流式识别（`/api/v3/sauc/bigmodel_async`）：常驻麦克风 + 双向流。
 *
 * 和 [AndroidAsrStream] 的区别：
 * - 它把麦克风常开，播报时也不关，靠 AEC 压掉自己的声音、靠 [BargeInGate] 判打断；
 * - 服务端 VAD 切句，`definite=true` 的分句才算“用户说完一句”。
 *
 * 降级：连不上、或者返回 401/403（服务没开通、Key 不对）时，一次性退回系统识别，
 * 并且再也 [continuous] 不了——半双工后端播报时必须关麦，否则会把自己的话录进去。
 *
 * 线程：麦克风采集在独立线程；回调通过 [post] 切回主线程。
 */
class VolcAsrStream(
    context: Context,
    private val apiKey: String,
    private val resourceId: String,
    private val url: String,
    private val post: (() -> Unit) -> Unit,
    private val fallback: AsrStream = AndroidAsrStream(context)
) : AsrStream {

    override var onPartial: ((String) -> Unit)? = null
    override var onFinal: ((String) -> Unit)? = null
    override var onError: ((String) -> Unit)? = null

    /** 降级后走系统识别，那时是半双工。 */
    override val continuous: Boolean get() = !degraded

    override val available: Boolean get() = apiKey.isNotBlank() || fallback.available

    @Volatile
    private var degraded = false

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        // 说话间隙可能很长，读超时不能短，否则会把正常的静音当成断线
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var recorder: AudioRecord? = null

    private var captureThread: Thread? = null
    private val capturing = AtomicBoolean(false)
    private val seenSegments = HashSet<Int>()
    private val reader = VolcFrameReader()

    /** 已经开了连接、正在收音。 */
    @Volatile
    private var running = false

    override fun start() {
        if (degraded) {
            fallback.start()
            return
        }
        if (running) return
        running = true
        seenSegments.clear()
        reader.reset()
        connect()
    }

    override fun stop() {
        if (degraded) {
            fallback.stop()
            return
        }
        if (!running) return
        running = false
        stopCapture()
        finishStream()
    }

    override fun release() {
        running = false
        stopCapture()
        try {
            socket?.close(NORMAL_CLOSE, "release")
        } catch (_: Exception) {
        }
        socket = null
        fallback.release()
    }

    // ---- 连接 ----

    private fun connect() {
        val request = Request.Builder()
            .url(url)
            .addHeader("X-Api-Key", apiKey)
            .addHeader("X-Api-Resource-Id", resourceId)
            .addHeader("X-Api-Connect-Id", UUID.randomUUID().toString())
            .build()
        socket = client.newWebSocket(request, listener)
    }

    private val listener = object : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!running) {
                webSocket.close(NORMAL_CLOSE, "stale")
                return
            }
            val config = VolcAsrReply.buildConfig(sampleRate = SAMPLE_RATE)
            val ok = webSocket.send(
                VolcFrameCodec.fullClientRequest(config.toByteArray(Charsets.UTF_8)).toByteString()
            )
            if (!ok) {
                fail("识别请求发送失败")
                return
            }
            startCapture()
        }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            // 服务端会把一帧拆成多条消息，必须先过增量读取器
            reader.feed(bytes.toByteArray()).forEach { decoded -> handleFrame(decoded) }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code ?: 0
            val detail = response?.message?.takeIf { it.isNotBlank() }
            if (code == 401 || code == 403) {
                // Key 不对或服务没开通：这一轮没法常驻，退回系统识别，别把功能整死
                degrade("识别服务不可用（HTTP $code）")
                return
            }
            if (!running) return
            fail(detail ?: t.message ?: t.javaClass.simpleName)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!running || degraded) return
            fail("识别连接已关闭（$code）")
        }
    }

    private fun handleFrame(decoded: VolcFrame) {
        if (decoded.msgType == VolcProtocol.MsgType.ERROR) {
            fail("识别错误 ${decoded.errorCode}: ${String(decoded.payload, Charsets.UTF_8).take(120)}")
            return
        }
        if (decoded.msgType != VolcProtocol.MsgType.FULL_SERVER_RESPONSE) return
        val reply = VolcAsrReply.parse(String(decoded.payload, Charsets.UTF_8)) ?: return

        val finals = VolcAsrReply.newDefinite(reply, seenSegments)
        if (finals.isNotEmpty()) {
            post {
                finals.forEach { text -> onFinal?.invoke(text) }
            }
            return
        }
        if (reply.text.isNotBlank()) {
            val text = reply.text
            post { onPartial?.invoke(text) }
        }
    }

    // ---- 采集 ----

    private fun startCapture() {
        if (!capturing.compareAndSet(false, true)) return
        captureThread = Thread({ captureLoop() }, "volc-asr").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    private fun stopCapture() {
        capturing.set(false)
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        try {
            captureThread?.join(600)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        captureThread = null
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
    }

    private fun captureLoop() {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            fail("麦克风不可用")
            return
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, CHUNK_BYTES * 2)
            )
        } catch (_: SecurityException) {
            fail("需要麦克风权限才能使用语音输入")
            return
        } catch (e: Exception) {
            fail("麦克风打不开：${e.message}")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            fail("麦克风初始化失败")
            return
        }
        recorder = rec
        val buf = ByteArray(CHUNK_BYTES)
        try {
            rec.startRecording()
            while (capturing.get()) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val ws = socket ?: break
                val pcm = if (n == buf.size) buf else buf.copyOf(n)
                val frame = VolcFrameCodec.audioFrame(pcm)
                if (!ws.send(frame.toByteString())) break
            }
        } catch (e: Exception) {
            if (capturing.get()) fail("采集失败：${e.message}")
        } finally {
            capturing.set(false)
            try {
                rec.stop()
            } catch (_: Exception) {
            }
            try {
                rec.release()
            } catch (_: Exception) {
            }
            if (recorder === rec) recorder = null
        }
    }

    /** 发负序号包告诉服务端“这段说完了”，再正常关连接。 */
    private fun finishStream() {
        val ws = socket ?: return
        try {
            ws.send(
                VolcFrameCodec.audioFrame(ByteArray(0), last = true).toByteString()
            )
            ws.close(NORMAL_CLOSE, "stop")
        } catch (_: Exception) {
        }
        socket = null
    }

    // ---- 降级与上报 ----

    /** 服务端明确不给用：切系统识别，剩下的交给上层兜。 */
    private fun degrade(reason: String) {
        if (degraded) return
        Log.w(TAG, "degrade to system asr: $reason")
        degraded = true
        running = false
        stopCapture()
        try {
            socket?.close(NORMAL_CLOSE, "degrade")
        } catch (_: Exception) {
        }
        socket = null
        fallback.onPartial = { onPartial?.invoke(it) }
        fallback.onFinal = { onFinal?.invoke(it) }
        fallback.onError = { onError?.invoke(it) }
        post { onError?.invoke(reason) }
    }

    private fun fail(reason: String) {
        if (!running) return
        running = false
        stopCapture()
        post { onError?.invoke(reason) }
    }

    companion object {
        private const val TAG = "VolcAsrStream"
        private const val SAMPLE_RATE = 16000

        /** 200ms 一包：官方建议双向流式用 200ms，性能最优。 */
        private const val CHUNK_BYTES = SAMPLE_RATE / 1000 * 200 * 2
        private const val NORMAL_CLOSE = 1000
    }
}
