package nav.blind.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import nav.blind.feedback.Announcer

/**
 * 本地离线 TTS 通道：包一层 [Announcer]。
 * 安全播报固定走这里，网络好不好都得能出声。
 */
class AndroidTtsSink(private val announcer: Announcer) : SpeechSink {

    /** 初始化期间仍可接收一句，由 Announcer 排到引擎就绪后播，避免首条安全语音丢失。 */
    override val ready: Boolean get() = announcer.canAcceptSpeech

    override fun speak(req: SpeechRequest, onDone: () -> Unit, onError: (String) -> Unit) {
        speakWithSkipped(req, onDone, onError, onSkipped = {})
    }

    override fun speakWithSkipped(
        req: SpeechRequest,
        onDone: () -> Unit,
        onError: (String) -> Unit,
        onSkipped: () -> Unit
    ) {
        // AudioBus 已负责抢占和 stop；正常句间切换不再额外 stop 一次，减少硬切换和停顿。
        announcer.speakCue(
            req.text,
            req.vibrate,
            interrupt = false,
            onDone = onDone,
            onError = onError,
            validUntilMs = req.validUntilMs,
            onSkipped = onSkipped
        )
    }

    override fun stop() {
        announcer.silence()
    }
}

/**
 * 音频焦点：拿 transient may duck，别把用户正在听的导航/音乐直接掐死。
 * 拿不到焦点也照念——盲人靠这个走路，宁可抢音也不能不说。
 */
class AndroidAudioFocus(context: Context) : AudioBus.FocusControl {

    private val manager = context.applicationContext
        .getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private var request: AudioFocusRequest? = null
    private var held = false

    /** 焦点被别人拿走了（来电、别的导航）。上层可以据此停掉当前这句。 */
    var onLost: (() -> Unit)? = null

    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                held = false
                onLost?.invoke()
            }
            else -> Unit
        }
    }

    override fun acquire(): Boolean {
        val am = manager ?: return false
        return try {
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = request ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener(listener)
                    .setWillPauseWhenDucked(false)
                    .build()
                    .also { request = it }
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    listener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
            }
            held = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!held) Log.w(TAG, "audio focus denied, speak anyway")
            held
        } catch (e: Exception) {
            Log.w(TAG, "request focus failed", e)
            false
        }
    }

    override fun release() {
        if (!held) return
        held = false
        val am = manager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                request?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(listener)
            }
        } catch (e: Exception) {
            Log.w(TAG, "abandon focus failed", e)
        }
    }

    companion object {
        private const val TAG = "AndroidAudioFocus"
    }
}
