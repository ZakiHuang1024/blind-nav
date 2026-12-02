package nav.blind.feedback

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import nav.blind.decision.Announcement
import nav.blind.decision.ObjectLabels
import nav.blind.decision.Vibrate
import java.util.Locale

/**
 * 在主线程驱动震动和 Android TTS。引擎异步初始化，播毕与出错由各自回调通知调用方。
 * AudioBus 依据回调释放当前提示，避免初始化失败时一直占用队列。
 */
class Announcer(context: Context) : TextToSpeech.OnInitListener {

    private val appContext = context.applicationContext
    private val tts = TextToSpeech(appContext, this)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val vibrator: Vibrator? =
        appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    private var initFinished = false
    private var ttsReady = false
    private var currentId = ""
    private var onDone: (() -> Unit)? = null
    private var onError: ((String) -> Unit)? = null
    private var queued: Cue? = null

    /** 语音能力掉了/恢复时通知外层健康状态机。 */
    var onTtsBroken: ((String) -> Unit)? = null
    var onTtsWorking: (() -> Unit)? = null

    val isReady: Boolean get() = ttsReady

    private data class Cue(
        val text: String,
        val vibrate: Vibrate,
        val interrupt: Boolean,
        val done: () -> Unit,
        val failed: (String) -> Unit
    )

    override fun onInit(status: Int) {
        initFinished = true
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TTS init failed: $status")
            breakTts("语音引擎起不来")
            failQueued("语音引擎起不来")
            return
        }
        val r = tts.setLanguage(Locale.CHINA)
        ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
        tts.setSpeechRate(1.05f)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finish(utteranceId, null)
            override fun onError(utteranceId: String?) = finish(utteranceId, "这句没念出来")
        })
        Log.i(TAG, "TTS ready=$ttsReady langResult=$r")
        if (!ttsReady) {
            breakTts("这台手机的语音引擎不支持中文")
            failQueued("这台手机的语音引擎不支持中文")
            return
        }
        queued?.let { cue ->
            queued = null
            mainHandler.post { startCue(cue) }
        }
    }

    /** 处理一条决策结果：近处障碍打断正在说的话。 */
    fun speak(a: Announcement) {
        speakCue(a.text, a.vibrate, interrupt = true, onDone = {})
    }

    /**
     * 念一句。先震动，再出声。interrupt 为 true（或上一句还在说）先停掉当前这句。
     * 念完回调 onDone；念不出来回调 onError，二选一，不会都来。
     */
    fun speakCue(
        text: String,
        vibrate: Vibrate,
        interrupt: Boolean,
        onDone: () -> Unit,
        onError: (String) -> Unit = {}
    ) {
        val cue = Cue(text, vibrate, interrupt, onDone, onError)
        // 先震动：语音坏了也要能感觉到危险
        vibrate(vibrate)
        if (!ttsReady) {
            if (initFinished) {
                breakTts("语音引擎没准备好")
                mainHandler.post { onError("语音引擎没准备好，只能靠震动") }
            } else {
                queued = cue
            }
            return
        }
        if (interrupt || currentId.isNotEmpty()) cutOff()
        startCue(cue)
    }

    /** 立刻静默。不接着念队列里剩下的。 */
    fun silence() {
        queued = null
        cutOff()
    }

    private fun cutOff() {
        onDone = null
        onError = null
        currentId = ""
        try {
            tts.stop()
        } catch (e: Exception) {
            Log.w(TAG, "tts stop", e)
        }
    }

    private fun startCue(cue: Cue) {
        val id = "blind-nav-${System.currentTimeMillis()}"
        currentId = id
        onDone = cue.done
        onError = cue.failed
        val spoken = ObjectLabels.spokenChinese(cue.text)
        val ok = tts.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, id)
        if (ok == TextToSpeech.ERROR) finish(id, "语音引擎拒收了这句")
    }

    private fun finish(utteranceId: String?, error: String?) {
        if (utteranceId == null || utteranceId != currentId || currentId.isEmpty()) return
        val cb = onDone
        val err = onError
        onDone = null
        onError = null
        currentId = ""
        if (error != null) {
            breakTts(error)
            err?.let { mainHandler.post { it(error) } }
        } else {
            onTtsWorking?.let { mainHandler.post(it) }
            cb?.let { mainHandler.post(it) }
        }
    }

    private fun failQueued(reason: String) {
        val cue = queued
        queued = null
        cue?.failed?.let { fail -> mainHandler.post { fail(reason) } }
    }

    private fun breakTts(reason: String) {
        onTtsBroken?.let { listener -> mainHandler.post { listener(reason) } }
    }

    /** 任意线程调用：切回主线程播报。 */
    fun post(a: Announcement) {
        mainHandler.post { speak(a) }
    }

    fun vibrate(mode: Vibrate) {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        when (mode) {
            Vibrate.NONE -> return
            Vibrate.SHORT -> oneShot(v, 120L)
            Vibrate.DOUBLE -> pattern(v, longArrayOf(0, 100, 100, 100))
            Vibrate.LONG -> oneShot(v, 500L)
        }
    }

    private fun oneShot(v: Vibrator, ms: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(ms)
        }
    }

    private fun pattern(v: Vibrator, pattern: LongArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            v.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(pattern, -1)
        }
    }

    fun shutdown() {
        try {
            tts.stop()
            tts.shutdown()
        } catch (e: Exception) {
            Log.w(TAG, "tts shutdown error", e)
        }
        vibrator?.cancel()
    }

    companion object {
        private const val TAG = "Announcer"
    }
}
