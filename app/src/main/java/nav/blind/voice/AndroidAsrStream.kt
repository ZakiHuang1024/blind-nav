package nav.blind.voice

import android.content.Context
import nav.blind.guide.VoiceListener

/**
 * 系统 SpeechRecognizer 后端。半双工：[continuous] = false，播报时必须关麦。
 *
 * 它的存在意义是“火山流式 ASR 没接通之前，打断门和音频总线就已经能跑起来”。
 * 换成火山流式后，实现 [AsrStream] 的另一份即可，上层不用改。
 */
class AndroidAsrStream(context: Context) : AsrStream {

    override val continuous: Boolean = false

    override var onPartial: ((String) -> Unit)? = null

    override var onFinal: ((String) -> Unit)? = null

    override var onError: ((String) -> Unit)? = null

    private val listener = VoiceListener(
        context,
        onText = { text -> onFinal?.invoke(text) },
        onFail = { reason -> onError?.invoke(reason) }
    )

    override val available: Boolean get() = listener.available()

    override fun start() {
        listener.listen()
    }

    override fun stop() {
        listener.stop()
    }

    override fun release() {
        listener.destroy()
    }
}
