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

    private val stateLock = Any()

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        // 说话间隙可能很长，读超时不能短，否则会把正常的静音当成断线
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var recorder: AudioRecord? = null

    private val captureLock = Any()
    private var captureThread: Thread? = null
    private val capturing = AtomicBoolean(false)
    private val seenSegments = HashSet<Int>()
    private val reader = VolcFrameReader()

    private val lifecycle = VolcConnectionLifecycle(
        onCaptureStart = { token -> startCapture(token) },
        onCaptureStop = { stopCapture() }
    )

    override fun start() {
        synchronized(stateLock) {
            if (degraded) {
                fallback.start()
                return
            }
            val token = lifecycle.begin() ?: return
            seenSegments.clear()
            reader.reset()
            connect(token)
        }
    }

    override fun stop() {
        if (degraded) {
            fallback.stop()
            return
        }
        val stopped = lifecycle.stop() ?: return
        finishStream(stopped.socket)
    }

    override fun release() {
        val stopped = lifecycle.stop()
        closeSocket(stopped?.socket, "release")
        fallback.release()
    }

    // ---- 连接 ----

    private fun connect(token: Long) {
        val request = Request.Builder()
            .url(url)
            .addHeader("X-Api-Key", apiKey)
            .addHeader("X-Api-Resource-Id", resourceId)
            .addHeader("X-Api-Connect-Id", UUID.randomUUID().toString())
            .build()
        val ws = try {
            client.newWebSocket(request, listener)
        } catch (e: Exception) {
            fail("识别连接失败：${e.message}", token = token)
            return
        }
        if (!lifecycle.attach(token, ws)) {
            closeSocket(ws, "stale")
        }
    }

    private val listener = object : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            val token = lifecycle.onOpen(webSocket)
            if (token == null) {
                closeSocket(webSocket, "stale")
                return
            }
            val config = VolcAsrReply.buildConfig(sampleRate = SAMPLE_RATE)
            val ok = webSocket.send(
                VolcFrameCodec.fullClientRequest(config.toByteArray(Charsets.UTF_8)).toByteString()
            )
            if (!ok) {
                fail("识别请求发送失败", webSocket)
                return
            }
            lifecycle.startCapture(token)
        }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            if (!lifecycle.isCurrent(webSocket)) return
            // 服务端会把一帧拆成多条消息，必须先过增量读取器
            reader.feed(bytes.toByteArray()).forEach { decoded -> handleFrame(decoded, webSocket) }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!lifecycle.isCurrent(webSocket)) return
            val code = response?.code ?: 0
            val detail = response?.message?.takeIf { it.isNotBlank() }
            if (code == 401 || code == 403) {
                // Key 不对或服务没开通：这一轮没法常驻，退回系统识别，别把功能整死
                degrade("识别服务不可用（HTTP $code）", webSocket)
                return
            }
            fail(detail ?: t.message ?: t.javaClass.simpleName, webSocket)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!lifecycle.isCurrent(webSocket) || degraded) return
            fail("识别连接已关闭（$code）", webSocket)
        }
    }

    private fun handleFrame(decoded: VolcFrame, webSocket: WebSocket) {
        if (decoded.msgType == VolcProtocol.MsgType.ERROR) {
            fail(
                "识别错误 ${decoded.errorCode}: ${String(decoded.payload, Charsets.UTF_8).take(120)}",
                webSocket
            )
            return
        }
        if (decoded.msgType != VolcProtocol.MsgType.FULL_SERVER_RESPONSE) return
        val reply = VolcAsrReply.parse(String(decoded.payload, Charsets.UTF_8)) ?: return

        val finals = VolcAsrReply.newDefinite(reply, seenSegments)
        if (finals.isNotEmpty()) {
            post {
                if (!lifecycle.isCurrent(webSocket)) return@post
                finals.forEach { text -> onFinal?.invoke(text) }
            }
            return
        }
        if (reply.text.isNotBlank()) {
            val text = reply.text
            post {
                if (lifecycle.isCurrent(webSocket)) onPartial?.invoke(text)
            }
        }
    }

    // ---- 采集 ----

    private fun startCapture(token: Long): Boolean {
        return synchronized(captureLock) {
            if (!lifecycle.isTokenActive(token)) return@synchronized false
            if (!capturing.compareAndSet(false, true)) return@synchronized false
            val thread = Thread({ captureLoop(token) }, "volc-asr").apply {
                priority = Thread.NORM_PRIORITY + 1
            }
            captureThread = thread
            thread.start()
            true
        }
    }

    private fun stopCapture() {
        capturing.set(false)
        val thread = synchronized(captureLock) {
            captureThread.also { captureThread = null }
        }
        try {
            recorder?.stop()
        } catch (_: Exception) {
        }
        if (thread === Thread.currentThread()) return
        try {
            thread?.join(600)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
    }

    private fun captureLoop(token: Long) {
        val thread = Thread.currentThread()
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            fail("麦克风不可用", token = token)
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
            fail("需要麦克风权限才能使用语音输入", token = token)
            return
        } catch (e: Exception) {
            fail("麦克风打不开：${e.message}", token = token)
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            fail("麦克风初始化失败", token = token)
            return
        }
        if (!lifecycle.isTokenActive(token)) {
            rec.release()
            return
        }
        recorder = rec
        val buf = ByteArray(CHUNK_BYTES)
        try {
            rec.startRecording()
            while (capturing.get() && lifecycle.isTokenActive(token)) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                val ws = lifecycle.currentSocket() ?: break
                if (!lifecycle.isTokenActive(token)) break
                val pcm = if (n == buf.size) buf else buf.copyOf(n)
                val frame = VolcFrameCodec.audioFrame(pcm)
                if (!ws.send(frame.toByteString())) break
            }
        } catch (e: Exception) {
            if (lifecycle.isTokenActive(token)) fail("采集失败：${e.message}", token = token)
        } finally {
            try {
                rec.stop()
            } catch (_: Exception) {
            }
            try {
                rec.release()
            } catch (_: Exception) {
            }
            if (recorder === rec) recorder = null
            synchronized(captureLock) {
                if (captureThread === thread) {
                    captureThread = null
                    capturing.set(false)
                }
            }
        }
    }

    /** 发负序号包告诉服务端“这段说完了”，再正常关连接。 */
    private fun finishStream(ws: WebSocket?) {
        if (ws == null) return
        try {
            ws.send(
                VolcFrameCodec.audioFrame(ByteArray(0), last = true).toByteString()
            )
        } catch (_: Exception) {
        }
        closeSocket(ws, "stop")
    }

    // ---- 降级与上报 ----

    /** 服务端明确不给用：切系统识别，剩下的交给上层兜。 */
    private fun degrade(reason: String, webSocket: WebSocket) {
        synchronized(stateLock) {
            if (degraded) return
            val stopped = lifecycle.stopIfCurrent(webSocket) ?: return
            Log.w(TAG, "degrade to system asr: $reason")
            degraded = true
            closeSocket(stopped.socket, "degrade")
            fallback.onPartial = { onPartial?.invoke(it) }
            fallback.onFinal = { onFinal?.invoke(it) }
            fallback.onError = { onError?.invoke(it) }
            post { onError?.invoke(reason) }
        }
    }

    private fun fail(reason: String, webSocket: WebSocket? = null, token: Long? = null) {
        val stopped = when {
            webSocket != null -> lifecycle.stopIfCurrent(webSocket)
            token != null -> lifecycle.stopIfToken(token)
            else -> lifecycle.stop()
        } ?: return
        closeSocket(stopped.socket, "fail")
        post { onError?.invoke(reason) }
    }

    private fun closeSocket(ws: WebSocket?, reason: String) {
        if (ws == null) return
        try {
            ws.close(NORMAL_CLOSE, reason)
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "VolcAsrStream"
        private const val SAMPLE_RATE = 16000

        /** 200ms 一包：官方建议双向流式用 200ms，性能最优。 */
        private const val CHUNK_BYTES = SAMPLE_RATE / 1000 * 200 * 2
        private const val NORMAL_CLOSE = 1000
    }
}

/**
 * 火山连接与采集的代次守卫。
 *
 * OkHttp 的旧连接可能在新会话开始后才回调 onOpen。只靠共享的 running 布尔值会让
 * 旧连接误启动新会话的录音，因此这里同时校验会话代次和具体的 WebSocket 身份。
 * 这类状态不依赖 Android，可以在本地 JVM 测试里直接回归启动/停止次数。
 */
internal class VolcConnectionLifecycle(
    private val onCaptureStart: (Long) -> Boolean,
    private val onCaptureStop: () -> Unit
) {
    private val lock = Any()
    private var running = false
    private var generation = 0L
    private var socket: WebSocket? = null
    private var captureGeneration: Long? = null

    /** 只有空闲时成功开始才返回新代次；重复 start 返回 null。 */
    fun begin(): Long? = synchronized(lock) {
        if (running) {
            null
        } else {
            running = true
            generation++
            socket = null
            captureGeneration = null
            generation
        }
    }

    /** 把 newWebSocket 的返回值挂到对应代次；已完成或已过期的连接会被拒绝。 */
    fun attach(token: Long, webSocket: WebSocket): Boolean = synchronized(lock) {
        if (!running || token != generation) {
            false
        } else {
            socket = webSocket
            true
        }
    }

    /** onOpen 只接受当前代次、当前 WebSocket。 */
    fun onOpen(webSocket: WebSocket): Long? = synchronized(lock) {
        if (running && socket === webSocket) generation else null
    }

    /** 配置帧发送成功后启动采集；同一代次重复回调不会重复启动。 */
    fun startCapture(token: Long): Boolean {
        synchronized(lock) {
            if (!running || token != generation || socket == null || captureGeneration == token) {
                return false
            }
            val started = onCaptureStart(token)
            if (started) captureGeneration = token
            return started
        }
    }

    fun isTokenActive(token: Long): Boolean = synchronized(lock) {
        running && token == generation
    }

    fun isCurrent(webSocket: WebSocket): Boolean = synchronized(lock) {
        running && socket === webSocket
    }

    fun currentSocket(): WebSocket? = synchronized(lock) { socket }

    /** 关闭当前会话并返回它的连接；没有采集时不产生多余的 stop 计数。 */
    fun stop(): VolcStopResult? = stopWhere { true }

    /** 只停止指定连接，旧连接晚到的失败回调不能误停新会话。 */
    fun stopIfCurrent(webSocket: WebSocket): VolcStopResult? = stopWhere {
        socket === webSocket
    }

    /** 只停止指定代次，连接建立失败与采集失败走这里。 */
    fun stopIfToken(token: Long): VolcStopResult? = stopWhere {
        token == generation
    }

    private fun stopWhere(predicate: () -> Boolean): VolcStopResult? {
        val stopped = synchronized(lock) {
            if (!running || !predicate()) {
                null
            } else {
                val previousSocket = socket
                val stopCapture = captureGeneration == generation
                running = false
                generation++
                socket = null
                captureGeneration = null
                VolcStopResult(previousSocket, stopCapture)
            }
        } ?: return null
        if (stopped.stoppedCapture) onCaptureStop()
        return stopped
    }
}

internal data class VolcStopResult(
    val socket: WebSocket?,
    val stoppedCapture: Boolean
)
