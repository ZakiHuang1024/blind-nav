package nav.blind.voice

import nav.blind.audio.AudioBus
import nav.blind.audio.SpeechRequest

/**
 * 服务级语音引擎（全双工任务卡 3.4）：麦克风归它管，不跟 Activity 走。
 *
 * 为什么要从 GuideSession 里搬出来：
 * - 原来 `say()` 里硬绑 `io.stopListen()`，会话逻辑和麦克风生命周期焊死，
 *   一旦要做“播报中还能听”就必须改会话；
 * - 锁屏、切后台时 Activity 会被回收，麦克风不能跟着走。
 *
 * 状态机：IDLE → LISTENING → SPEAKING → （收到插话）BARGE_PENDING → LISTENING。
 * 半双工后端（系统识别）播报时必须关麦；流式后端（[AsrStream.continuous]）不关，
 * 靠 AEC + [BargeInGate] 判回声。
 *
 * 线程：主线程。
 */
class VoiceEngine(
    private val bus: AudioBus,
    private val asr: AsrStream,
    private val gate: BargeInGate = BargeInGate(),
    private val stopGuardMs: Long = STOP_GUARD_MS,
    private val post: (delayMs: Long, block: () -> Unit) -> Unit = { _, _ -> }
) {

    enum class State { IDLE, LISTENING, SPEAKING, BARGE_PENDING }

    /** 用户说完一句（最终结果）。上层交给会话理解。 */
    var onUtterance: ((String) -> Unit)? = null

    /** 识别失败，且不是我们自己关麦造成的。 */
    var onListenFailed: ((String) -> Unit)? = null

    /** 唤醒词钩子（审查 P1-10）。本版只把候选抛出来，不触发任何动作。 */
    var onWakeCandidate: ((String) -> Unit)? = null

    /** 用户插话成功打断了播报。会话要把自己的“正在说”状态清掉。 */
    var onBargeIn: ((String) -> Unit)? = null

    var onStateChanged: ((State) -> Unit)? = null

    /** 调试输出，主线程。 */
    var onLog: ((String) -> Unit)? = null

    private var wantListening = false
    private var micOpen = false
    private var microphoneEpoch = 0L
    private var bargeSeed = ""

    var state: State = State.IDLE
        private set

    val isListening: Boolean get() = state == State.LISTENING

    init {
        asr.onPartial = { handlePartial(it) }
        asr.onFinal = { handleFinal(it) }
        asr.onError = { handleError(it) }
        bus.onSpoken = { req -> onSpeechStarted(req) }
        bus.onIdle = { onSpeechFinished() }
    }

    /** 会话要求听。重复调用无副作用。 */
    fun start() {
        if (!wantListening) {
            wantListening = true
            microphoneEpoch++
        }
        if (state == State.LISTENING || state == State.BARGE_PENDING) return
        if (bus.isSpeaking) {
            // 正在播报且后端是半双工：先记下意愿，等播完再开麦
            if (!asr.continuous) {
                transition(State.SPEAKING)
                return
            }
        }
        openMic()
    }

    /** 会话主动闭麦（用户点了静音、结束导航）。 */
    fun pause() {
        invalidateListeningWish()
        stopMicIfOpen()
        bargeSeed = ""
        transition(State.IDLE)
    }

    fun stopAll() {
        bus.stopAll()
    }

    fun release() {
        invalidateListeningWish()
        micOpen = false
        bargeSeed = ""
        asr.release()
        transition(State.IDLE)
    }

    private fun onSpeechStarted(req: SpeechRequest) {
        if (!wantListening) return
        // 常驻流式后端不关麦：AEC 负责压掉自己的声音，打断交给门
        if (asr.continuous) {
            if (micOpen) return
            openMic()
            return
        }
        if (state == State.BARGE_PENDING) return
        stopMicIfOpen()
        transition(State.SPEAKING)
    }

    private fun onSpeechFinished() {
        // 打断流程自己控制开麦时机，别被这里抢跑（TTS 尾音还没断干净就开麦会把自己的话当用户说）
        if (state == State.BARGE_PENDING) return
        if (!wantListening) {
            transition(State.IDLE)
            return
        }
        openMic()
    }

    private fun handlePartial(raw: String) {
        if (!wantListening || !micOpen) return
        val text = raw.trim()
        if (text.isEmpty()) return
        val current = bus.current
        if (current == null) {
            if (gate.matchesWake(text)) onWakeCandidate?.invoke(text)
            return
        }
        when (gate.evaluate(current, text)) {
            BargeDecision.ALLOW_STOP,
            BargeDecision.ALLOW_INTERRUPT -> bargeIn(text)
            BargeDecision.DENY_ECHO,
            BargeDecision.DENY_PROTECTED,
            BargeDecision.DENY_TOO_SHORT -> Unit
        }
    }

    private fun bargeIn(text: String) {
        if (!wantListening || state == State.BARGE_PENDING) return
        onLog?.invoke("barge-in: ${text.take(20)}")
        transition(State.BARGE_PENDING)
        bargeSeed = text
        onBargeIn?.invoke(text)
        // 立刻停当前这句。stopAll 会回调 onSpeechFinished，上面已用状态挡住
        bus.stopAll()
        // 停止守卫：等 TTS 真停下来（onStop 回来 + 一小段静音）再开麦
        val guardEpoch = microphoneEpoch
        post(stopGuardMs) {
            if (!wantListening || guardEpoch != microphoneEpoch || state != State.BARGE_PENDING) {
                return@post
            }
            bargeSeed = ""
            openMic()
        }
    }

    private fun handleFinal(raw: String) {
        if (!wantListening) return
        val text = raw.trim()
        if (text.isEmpty()) return
        onUtterance?.invoke(text)
    }

    private fun handleError(reason: String) {
        if (!wantListening) return
        // 播报期间关麦、或打断时停麦，触发的取消类错误不算故障
        if (state == State.SPEAKING || state == State.BARGE_PENDING) {
            onLog?.invoke("ignore asr error while not listening: $reason")
            return
        }
        micOpen = false
        transition(State.IDLE)
        onListenFailed?.invoke(reason)
    }

    private fun openMic() {
        if (!wantListening) return
        if (micOpen) {
            transition(State.LISTENING)
            return
        }
        micOpen = true
        transition(State.LISTENING)
        asr.start()
    }

    private fun stopMicIfOpen() {
        if (!micOpen) return
        micOpen = false
        asr.stop()
    }

    private fun invalidateListeningWish() {
        wantListening = false
        microphoneEpoch++
    }

    private fun transition(next: State) {
        if (state == next) return
        state = next
        onStateChanged?.invoke(next)
    }

    companion object {
        /** 停止守卫默认 200ms，落在任务卡要求的 100–300ms 中段。 */
        const val STOP_GUARD_MS = 200L
    }
}
