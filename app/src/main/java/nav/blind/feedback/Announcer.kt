package nav.blind.feedback

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import nav.blind.decision.Announcement
import nav.blind.decision.ObjectLabels
import nav.blind.decision.Vibrate
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * 在主线程驱动震动和 Android TTS。引擎异步初始化，播毕与出错由各自回调通知调用方。
 * AudioBus 依据回调释放当前提示，避免初始化失败时一直占用队列。
 */
class Announcer(context: Context) : TextToSpeech.OnInitListener {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tts = TextToSpeech(appContext, this)
    private val vibrator: Vibrator? =
        appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    private var initFinished = false
    private var ttsReady = false
    private var shutDown = false
    private var currentId = ""
    private var postGeneration = 0L
    private var cueGeneration = 0L
    private val utteranceSeq = AtomicLong()
    private var onDone: (() -> Unit)? = null
    private var onError: ((String) -> Unit)? = null
    private var queued: Cue? = null

    /** 语音能力掉了/恢复时通知外层健康状态机。 */
    var onTtsBroken: ((String) -> Unit)? = null
    var onTtsWorking: (() -> Unit)? = null

    val isReady: Boolean get() = ttsReady

    /** 初始化中也可以收一句并排队，初始化失败后才拒绝新播报。 */
    val canAcceptSpeech: Boolean get() = !shutDown && (!initFinished || ttsReady)

    private data class Cue(
        val text: String,
        val vibrate: Vibrate,
        val interrupt: Boolean,
        val done: () -> Unit,
        val failed: (String) -> Unit,
        val validUntilMs: Long,
        val skipped: () -> Unit,
        val generation: Long
    )

    override fun onInit(status: Int) {
        mainHandler.post { configureEngine(status) }
    }

    private fun configureEngine(status: Int) {
        if (shutDown) return
        initFinished = true
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TTS init failed: $status")
            breakTts("语音引擎起不来")
            failQueued("语音引擎起不来")
            return
        }
        val currentVoice = try {
            tts.voice
        } catch (e: Exception) {
            Log.w(TAG, "read current voice failed", e)
            null
        }
        val r = try {
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            var langResult = tts.setLanguage(Locale.CHINA)
            if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                langResult = tts.setLanguage(Locale.CHINESE)
            }
            langResult
        } catch (e: Exception) {
            Log.w(TAG, "configure tts failed", e)
            TextToSpeech.LANG_NOT_SUPPORTED
        }
        val voiceSelected = configureVoice(currentVoice)
        val languageReady =
            r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
        ttsReady = languageReady || voiceSelected
        if (ttsReady) {
            applySystemSpeechRateIfAvailable()
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finish(utteranceId, null)
            override fun onError(utteranceId: String?) = finish(utteranceId, "这句没念出来")
            override fun onError(utteranceId: String?, errorCode: Int) =
                finish(utteranceId, ttsError(errorCode))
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
        onError: (String) -> Unit = {},
        validUntilMs: Long = Long.MAX_VALUE,
        onSkipped: () -> Unit = {}
    ) {
        if (shutDown) {
            mainHandler.post { onError("语音引擎已关闭") }
            return
        }
        if (System.currentTimeMillis() > validUntilMs) {
            mainHandler.post(onSkipped)
            return
        }
        val cue = Cue(
            text,
            vibrate,
            interrupt,
            onDone,
            onError,
            validUntilMs,
            onSkipped,
            cueGeneration
        )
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
        postGeneration++
        cueGeneration++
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
        if (!isCueActive(cue)) return
        if (System.currentTimeMillis() > cue.validUntilMs) {
            mainHandler.post(cue.skipped)
            return
        }
        val id = "blind-nav-${utteranceSeq.incrementAndGet()}"
        currentId = id
        onDone = cue.done
        onError = cue.failed
        val spoken = ObjectLabels.spokenChinese(cue.text)
        val ok = try {
            tts.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, id)
        } catch (e: Exception) {
            Log.w(TAG, "tts speak failed", e)
            TextToSpeech.ERROR
        }
        if (ok == TextToSpeech.ERROR) finish(id, "语音引擎拒收了这句")
    }

    private fun finish(utteranceId: String?, error: String?) {
        // 系统语音回调可来自多个线程，句子编号和各自的完成回调只在主线程配对。
        if (Looper.myLooper() != mainHandler.looper) {
            mainHandler.post { finish(utteranceId, error) }
            return
        }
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
        if (cue == null) return
        if (!isCueActive(cue)) return
        if (System.currentTimeMillis() > cue.validUntilMs) {
            mainHandler.post(cue.skipped)
        } else {
            mainHandler.post { cue.failed(reason) }
        }
    }

    private fun isCueActive(cue: Cue): Boolean =
        !shutDown && cue.generation == cueGeneration

    private fun breakTts(reason: String) {
        onTtsBroken?.let { listener -> mainHandler.post { listener(reason) } }
    }

    /** 保留当前 zh-CN 离线音色；需要重选时按质量、时延和名称稳定排序。 */
    private fun configureVoice(currentVoice: Voice?): Boolean {
        val voices = try {
            tts.voices.orEmpty().toList()
        } catch (e: Exception) {
            Log.w(TAG, "read offline voices failed", e)
            emptyList()
        }
        val voicesByName = voices.associateBy { it.name }.toMutableMap()
        if (currentVoice != null) voicesByName[currentVoice.name] = currentVoice

        val options = voices.map { it.toOption() }
        val ordered = VoicePreference.ordered(currentVoice?.toOption(), options)
        for (option in ordered) {
            val voice = voicesByName[option.name] ?: continue
            try {
                if (tts.setVoice(voice) == TextToSpeech.SUCCESS) {
                    Log.i(TAG, "voice=${voice.name} quality=${voice.quality} latency=${voice.latency}")
                    return true
                }
            } catch (e: Exception) {
                Log.w(TAG, "select voice ${voice.name} failed", e)
            }
        }
        return false
    }

    /** App 暂无自有语速偏好时，沿用系统 TTS 设置；读不到就保留引擎默认值。 */
    private fun applySystemSpeechRateIfAvailable() {
        val configured = try {
            Settings.Secure.getString(
                appContext.contentResolver,
                Settings.Secure.TTS_DEFAULT_RATE
            )?.toFloatOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "read system speech rate failed", e)
            null
        }
        if (configured != null && configured.isFinite() && configured > 0f) {
            tts.setSpeechRate(configured)
        }
    }

    private fun Voice.toOption(): TtsVoiceOption = TtsVoiceOption(
        name = name,
        language = locale.language,
        country = locale.country,
        quality = quality,
        latency = latency,
        networkRequired = isNetworkConnectionRequired,
        installed = !(features?.contains(NOT_INSTALLED_FEATURE) ?: false)
    )

    private fun ttsError(code: Int): String = when (code) {
        TextToSpeech.ERROR_SYNTHESIS -> "语音合成失败"
        TextToSpeech.ERROR_SERVICE -> "语音服务不可用"
        TextToSpeech.ERROR_OUTPUT -> "语音输出失败"
        TextToSpeech.ERROR_NETWORK -> "语音网络错误"
        TextToSpeech.ERROR_NETWORK_TIMEOUT -> "语音网络超时"
        else -> "语音播放失败($code)"
    }

    /** 任意线程调用：切回主线程播报。 */
    fun post(a: Announcement) {
        val generation = postGeneration
        mainHandler.post {
            if (!shutDown && generation == postGeneration) speak(a)
        }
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
        shutDown = true
        initFinished = true
        ttsReady = false
        queued = null
        cutOff()
        try {
            tts.shutdown()
        } catch (e: Exception) {
            Log.w(TAG, "tts shutdown error", e)
        }
        vibrator?.cancel()
    }

    companion object {
        private const val TAG = "Announcer"
        private const val NOT_INSTALLED_FEATURE = "notInstalled"
    }
}
