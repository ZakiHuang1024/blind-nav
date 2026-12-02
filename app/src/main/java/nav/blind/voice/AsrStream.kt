package nav.blind.voice

/**
 * 识别流。全双工改造把“耳朵”抽象成这个接口：
 * - 现在挂的是系统 SpeechRecognizer（[AndroidAsrStream]），它是半双工，播报时必须关麦；
 * - 接了火山流式 ASR 之后换成常驻流，[continuous] 为 true，麦克风不关，
 *   靠 AEC + [BargeInGate] 在播报中做打断。
 *
 * 回调都在主线程。
 */
interface AsrStream {

    /** 常驻流式（播报时麦克风也不关）。半双工后端必须返回 false。 */
    val continuous: Boolean

    /** 这个后端现在能不能用（缺权限、缺 Key 时为 false）。 */
    val available: Boolean

    var onPartial: ((String) -> Unit)?
    var onFinal: ((String) -> Unit)?
    var onError: ((String) -> Unit)?

    fun start()

    /** 停麦。[continuous] 为 true 时也不该在播报时调它。 */
    fun stop()

    fun release()
}
