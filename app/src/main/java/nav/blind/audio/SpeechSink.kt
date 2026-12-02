package nav.blind.audio

/**
 * 一路出声通道。AudioBus 后面挂两路：本地离线 TTS（安全固定走它）和云端 TTS。
 * 实现方只负责把这一句念完，抢话和排队由 [AudioBus] 决定。
 */
interface SpeechSink {
    /** 现在能不能念。false 时 AudioBus 会退回另一路，或者直接报错。 */
    val ready: Boolean

    fun speak(req: SpeechRequest, onDone: () -> Unit, onError: (String) -> Unit)

    /** 立刻静默，不再回调 onDone。 */
    fun stop()
}
