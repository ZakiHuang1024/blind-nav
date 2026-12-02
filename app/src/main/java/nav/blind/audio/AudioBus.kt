package nav.blind.audio

import java.util.ArrayDeque

/**
 * 协调会话中的语音优先级、打断和音频焦点。调用与回调均在主线程。
 * 紧急障碍提示使用本地语音，以免等待网络。队列中已过期的提示会被丢弃。
 */
class AudioBus(
    private val local: SpeechSink,
    private val cloud: SpeechSink? = null,
    private val focus: FocusControl = FocusControl.None
) {

    /** 音频焦点。安卓实现见 AndroidAudioFocus；测试里用 None。 */
    interface FocusControl {
        fun acquire(): Boolean
        fun release()

        object None : FocusControl {
            override fun acquire(): Boolean = true
            override fun release() = Unit
        }
    }

    private class Entry(
        val req: SpeechRequest,
        val done: () -> Unit,
        val error: (String) -> Unit
    )

    private class Active(val entry: Entry, val sink: SpeechSink)

    /** 真正开始念一句。语音引擎靠它关麦（半双工后端）。 */
    var onSpoken: ((SpeechRequest) -> Unit)? = null

    /** 队列念空、或者被停掉。语音引擎靠它重新开麦。 */
    var onIdle: (() -> Unit)? = null

    /** 云端失败切本地，reason 给调试行用。 */
    var onFallback: ((String) -> Unit)? = null

    private var active: Active? = null
    private val pending = ArrayDeque<Entry>()
    private var token = 0
    private var fellBack = false

    val isSpeaking: Boolean get() = active != null

    /** 正在念的那句；没在念就是 null。打断门要用它判回声。 */
    val current: SpeechRequest? get() = active?.entry?.req

    val queued: Int get() = pending.size

    /** 问答页打开时暂停路线/提示播报；安全类和问答句照常。 */
    @Volatile var routePaused = false

    /** 暂停/恢复路线播报；恢复时把积压的队列接着播。 */
    fun pauseRoute(paused: Boolean) {
        routePaused = paused
        if (!paused) nextOrIdle()
    }

    fun speak(
        req: SpeechRequest,
        onDone: () -> Unit = {},
        onError: (String) -> Unit = {},
        now: Long = System.currentTimeMillis()
    ) {
        if (req.text.isBlank() || req.expired(now)) return
        // 同一句同样的等级正在念，不重复起头
        if (active?.entry?.req?.matches(req) == true) return

        pending.removeAll { it.req.matches(req) }

        val entry = Entry(req, onDone, onError)
        val cur = active
        if (cur == null) {
            if (routePaused && req.priority.pauseable) enqueue(entry) else start(entry)
            return
        }
        when {
            // 更急的抢话，连排队的旧句子一起作废
            req.priority.rank < cur.entry.req.priority.rank -> {
                pending.clear()
                cut()
                start(entry)
            }
            // 同级紧急：不能丢，排后面补播
            req.priority == SpeechPriority.EMERGENCY -> enqueue(entry)
            // 安全/路线压不住当前这句，但也要补出去
            req.priority.rank <= SpeechPriority.ROUTE.rank -> enqueue(entry)
            // 提示类不插队
            else -> Unit
        }
    }

    /** 立刻停掉正在说的，也不补播队列，不再回调任何 onDone。用于打断和用户说“停一下”。 */
    fun stopAll() {
        pending.clear()
        cut()
        focus.release()
        onIdle?.invoke()
    }

    /** 只停当前这句、保留队列。 */
    fun stopCurrent() {
        cut()
    }

    fun shutdown() {
        pending.clear()
        cut()
        focus.release()
    }

    private fun enqueue(entry: Entry) {
        if (pending.size >= MAX_QUEUE) pending.removeFirst()
        pending.addLast(entry)
    }

    private fun start(entry: Entry) {
        val sink = chooseSink(entry.req)
        if (!sink.ready) {
            // 选中的那路没准备好：云端就退本地，本地就认命
            if (sink !== local && local.ready) {
                startOnLocal(entry, reason = null)
                return
            }
            if (sink === local) {
                active = null
                focus.release()
                entry.error("语音引擎没准备好")
                nextOrIdle()
                return
            }
            startOnLocal(entry, reason = "语音引擎没准备好")
            return
        }
        deliver(entry, sink)
    }

    private fun chooseSink(req: SpeechRequest): SpeechSink {
        if (!req.priority.cloudAllowed) return local
        val c = cloud ?: return local
        return if (c.ready) c else local
    }

    private fun startOnLocal(entry: Entry, reason: String?) {
        if (!local.ready) {
            active = null
            focus.release()
            entry.error("语音引擎没准备好")
            nextOrIdle()
            return
        }
        val text = if (fellBack) {
            entry.req.text
        } else {
            reason?.let { onFallback?.invoke(it) }
            fellBack = true
            "网络语音用不了，换本机语音。" + entry.req.text
        }
        deliver(Entry(entry.req.copy(text = text), entry.done, entry.error), local)
    }

    private fun deliver(entry: Entry, sink: SpeechSink) {
        focus.acquire()
        val id = ++token
        active = Active(entry, sink)
        onSpoken?.invoke(entry.req)
        sink.speak(
            entry.req,
            onDone = { done(id) },
            onError = { reason -> failed(id, reason) }
        )
    }

    private fun done(id: Int) {
        if (id != token) return
        val a = active ?: return
        active = null
        focus.release()
        a.entry.done()
        nextOrIdle()
    }

    private fun failed(id: Int, reason: String) {
        if (id != token) return
        val a = active ?: return
        active = null
        if (a.sink !== local && a.entry.req.priority.cloudAllowed && local.ready && reason.isNotBlank()) {
            // 云端念不出来：立刻退回本地，别让用户以为话已经说完了
            startOnLocal(a.entry, reason)
            return
        }
        focus.release()
        a.entry.error(reason)
        nextOrIdle()
    }

    private fun cut() {
        token++
        val a = active ?: return
        active = null
        a.sink.stop()
    }

    private fun nextOrIdle() {
        val now = System.currentTimeMillis()
        while (pending.isNotEmpty()) {
            val next = pending.first()
            if (next.req.expired(now)) {
                pending.removeFirst()
                continue
            }
            // 问答页暂停期间，路线/提示类留在队列里，先不播
            if (routePaused && next.req.priority.pauseable) break
            pending.removeFirst()
            start(next)
            return
        }
        onIdle?.invoke()
    }

    companion object {
        /** 排队上限。超过就丢最旧的，安全信息只保留最新的。 */
        const val MAX_QUEUE = 3
    }
}
