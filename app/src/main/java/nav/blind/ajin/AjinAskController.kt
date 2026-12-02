package nav.blind.ajin

import nav.blind.AjinAsk
import nav.blind.BuildConfig
import nav.blind.audio.SpeechPriority
import nav.blind.decision.Vibrate
import nav.blind.guide.LlmPlaceClient
import nav.blind.service.NavService
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 问问阿珍的问答链路：麦克风 → ASR → 带画面的大模型 → 云端/本机 TTS 念答案 + 大字显示。
 *
 * 安全播报（2 米内障碍、红灯变灯）等级高于问答，仍可打断回答；这里只发 DIALOG 等级。
 * 识别失败、断网或模型没返回时说一句兜底话，不卡死、不瞎猜。
 *
 * 生命周期：由 [NavService] 创建并挂到 [AjinAsk.listener]；服务销毁时 [detach]。
 */
class AjinAskController(
    private val service: NavService
) : AjinAsk.Listener {

    private val client = LlmPlaceClient.create(
        BuildConfig.LLM_PROVIDER,
        BuildConfig.LLM_API_KEY,
        BuildConfig.LLM_MODEL,
        BuildConfig.LLM_BASE_URL
    )

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ajin-llm").apply { isDaemon = true }
    }

    /** 一次只问一个问题；重复点麦克风直接忽略。 */
    private val busy = AtomicBoolean(false)

    private var pendingJpeg: ByteArray? = null
    private var token = 0

    private val utteranceListener: (String) -> Unit = { onHeard(it) }
    private val failureListener: (String) -> Unit = { onFailure(it) }

    override fun onMic(jpeg: ByteArray?) {
        if (!busy.compareAndSet(false, true)) return
        pendingJpeg = jpeg
        service.addUtteranceListener(utteranceListener)
        service.addListenFailureListener(failureListener)
        service.listen()
    }

    private fun onHeard(raw: String) {
        val question = raw.trim()
        if (question.isEmpty()) return
        service.stopListening()
        val myToken = ++token
        worker.execute {
            if (myToken != token) return@execute
            val answer = client?.visionReply(question, pendingJpeg).orEmpty()
            pendingJpeg = null
            val spoken = answer.ifBlank { "没查到，先问身边的人" }
            service.speak(spoken, Vibrate.NONE, interrupt = false, priority = SpeechPriority.DIALOG)
            AjinAsk.showAnswer(spoken)
            finishRequest()
        }
    }

    private fun onFailure(reason: String) {
        if (!busy.get()) return
        Log.w(TAG, "asr listen failed: $reason")
        val myToken = ++token
        worker.execute {
            if (myToken != token) return@execute
            val msg = "语音识别用不了，先问身边的人"
            service.speak(msg, Vibrate.SHORT, interrupt = false, priority = SpeechPriority.DIALOG)
            AjinAsk.showAnswer(msg)
            finishRequest()
        }
    }

    private fun finishRequest() {
        busy.set(false)
        cleanupListeners()
    }

    private fun cleanupListeners() {
        service.removeUtteranceListener(utteranceListener)
        service.removeListenFailureListener(failureListener)
    }

    /** 服务销毁或离开问答页：停麦、摘监听，别让回调落到旧实例上。 */
    fun detach() {
        token++
        busy.set(false)
        cleanupListeners()
        service.stopListening()
    }

    companion object {
        private const val TAG = "AjinAsk"
    }
}
