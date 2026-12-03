package nav.blind.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * OpenAI 兼容的 /v1/audio/speech 通道。可指向自托管服务，也可由本机验收桥接
 * 转发到明确许可的开放模型演示。公共演示地址不应写入默认 APK 配置。
 */
class OpenAiCompatibleTtsSink(
    private val endpoint: String,
    private val apiKey: String,
    private val model: String,
    private val voice: String
) : SpeechSink {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "openai-tts").apply { isDaemon = true }
    }
    private val generation = AtomicInteger(0)

    @Volatile private var conn: HttpURLConnection? = null
    @Volatile private var track: AudioTrack? = null

    override val ready: Boolean
        get() = (endpoint.startsWith("http://") || endpoint.startsWith("https://")) &&
            model.isNotBlank() &&
            voice.isNotBlank()

    override fun speak(req: SpeechRequest, onDone: () -> Unit, onError: (String) -> Unit) {
        speakWithSkipped(req, onDone, onError, onSkipped = {})
    }

    override fun speakWithSkipped(
        req: SpeechRequest,
        onDone: () -> Unit,
        onError: (String) -> Unit,
        onSkipped: () -> Unit
    ) {
        if (!ready) {
            main.post { onError("OpenAI 兼容 TTS 未配置完整") }
            return
        }
        if (req.expired(System.currentTimeMillis())) {
            main.post(onSkipped)
            return
        }

        val gen = generation.incrementAndGet()
        val text = req.text
        val validUntilMs = req.validUntilMs
        worker.execute {
            releaseTrack()
            var connection: HttpURLConnection? = null
            try {
                ensureAlive(gen)
                val body = OpenAiTtsResponse.requestBody(text, model, voice)
                val c = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "audio/wav, audio/pcm, application/octet-stream")
                    if (apiKey.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer $apiKey")
                    }
                }
                connection = c
                conn = c
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                if (code !in 200..299) {
                    val raw = (c.errorStream ?: c.inputStream)?.use {
                        readLimited(it, MAX_ERROR_BYTES)
                    }
                    throw IllegalStateException(
                        "HTTP $code ${raw?.toString(Charsets.UTF_8)?.replace('\n', ' ')?.take(200).orEmpty()}"
                    )
                }

                val contentType = c.contentType
                val audioBytes = c.inputStream.use { readLimited(it, MAX_AUDIO_BYTES) }
                if (System.currentTimeMillis() > validUntilMs) throw Expired()
                val audio = OpenAiTtsResponse.decode(audioBytes, contentType)
                if (System.currentTimeMillis() > validUntilMs) throw Expired()
                play(audio, gen, validUntilMs)
                releaseTrack()
                main.post(onDone)
            } catch (e: Expired) {
                if (gen == generation.get()) {
                    releaseTrack()
                    main.post(onSkipped)
                }
            } catch (e: Cancelled) {
                // AudioBus 已通过 stop 取消这句，不回调。
            } catch (e: Exception) {
                if (gen == generation.get()) {
                    val reason = e.message?.take(200) ?: e.javaClass.simpleName
                    Log.w(TAG, "openai tts failed: $reason", e)
                    releaseTrack()
                    main.post { onError(reason) }
                }
            } finally {
                try {
                    connection?.disconnect()
                } catch (_: Exception) {
                }
                if (conn === connection) conn = null
            }
        }
    }

    override fun stop() {
        // 先让 worker 的代次失效并断开阻塞读取，再立即释放正在写的音轨。
        generation.incrementAndGet()
        try {
            conn?.disconnect()
        } catch (_: Exception) {
        }
        conn = null
        releaseTrack()
    }

    private fun play(audio: PcmAudioData, gen: Int, validUntilMs: Long) {
        if (System.currentTimeMillis() > validUntilMs) throw Expired()
        val channelMask =
            if (audio.channelCount == 1) AudioFormat.CHANNEL_OUT_MONO
            else AudioFormat.CHANNEL_OUT_STEREO
        val minBuffer = AudioTrack.getMinBufferSize(
            audio.sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) throw IllegalStateException("设备无法创建 TTS AudioTrack")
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
                    .setSampleRate(audio.sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(minBuffer * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        t.play()
        val trackStartedNs = System.nanoTime()

        var offset = 0
        while (offset < audio.pcm16.size) {
            ensureAlive(gen)
            if (System.currentTimeMillis() > validUntilMs) throw Expired()
            val written = t.write(audio.pcm16, offset, audio.pcm16.size - offset)
            if (written < 0) throw IllegalStateException("AudioTrack write=$written")
            if (written == 0) {
                Thread.sleep(1)
                continue
            }
            offset += written
        }

        val expectedFrames = audio.pcm16.size.toLong() / (BYTES_PER_SAMPLE * audio.channelCount)
        val playbackMs = expectedFrames * 1000L / audio.sampleRate
        val deadlineNs = System.nanoTime() + (playbackMs + PLAYBACK_TAIL_TIMEOUT_MS) * 1_000_000L
        while (true) {
            ensureAlive(gen)
            if (System.currentTimeMillis() > validUntilMs) throw Expired()
            val playedFrames = t.playbackHeadPosition.toLong() and UINT32_MASK
            if (playedFrames >= expectedFrames) {
                val elapsedMs = (System.nanoTime() - trackStartedNs) / 1_000_000L
                // 匿名完成日志：只记录真实播放头走完的帧数与时长，不含播报内容或地址。
                Log.i(
                    TAG,
                    "track complete frames=$playedFrames expectedFrames=$expectedFrames " +
                        "audioMs=$playbackMs elapsedMs=$elapsedMs " +
                        "sampleRate=${audio.sampleRate} channels=${audio.channelCount}"
                )
                return
            }
            if (System.nanoTime() >= deadlineNs) {
                throw IllegalStateException("TTS 播放等待超时")
            }
            Thread.sleep(PLAYBACK_POLL_MS)
        }
    }

    private fun ensureAlive(gen: Int) {
        if (gen != generation.get()) throw Cancelled()
    }

    private fun readLimited(stream: java.io.InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            if (out.size() + count > limit) throw IllegalStateException("TTS 响应过大")
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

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

    private class Cancelled : RuntimeException("cancelled")

    private class Expired : RuntimeException("expired")

    companion object {
        private const val TAG = "OpenAiTtsSink"
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 48_000
        private const val MAX_AUDIO_BYTES = 8 * 1024 * 1024
        private const val MAX_ERROR_BYTES = 16 * 1024
        private const val BYTES_PER_SAMPLE = 2L
        private const val PLAYBACK_POLL_MS = 5L
        private const val PLAYBACK_TAIL_TIMEOUT_MS = 2_000L
        private const val UINT32_MASK = 0xffff_ffffL
    }
}
