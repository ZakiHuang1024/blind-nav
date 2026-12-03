package nav.blind.audio

/**
 * 一路出声通道。AudioBus 后面挂两路：本地离线 TTS（安全固定走它）和云端 TTS。
 * 实现方只负责把这一句念完，抢话和排队由 [AudioBus] 决定。
 */
interface SpeechSink {
    /** 能不能接收这句。初始化中的通道可先排队并在就绪后开播；false 才表示暂时无法接收。 */
    val ready: Boolean

    fun speak(req: SpeechRequest, onDone: () -> Unit, onError: (String) -> Unit)

    /**
     * 带“过期未播”回调的版本。默认实现兼容只关心完成/错误的旧通道；
     * 能推迟真正出声的通道应覆盖它，在过期时调用 onSkipped 而不是 onDone。
     */
    fun speakWithSkipped(
        req: SpeechRequest,
        onDone: () -> Unit,
        onError: (String) -> Unit,
        onSkipped: () -> Unit
    ) {
        speak(req, onDone, onError)
    }

    /** 立刻静默，不再回调 onDone。 */
    fun stop()
}
