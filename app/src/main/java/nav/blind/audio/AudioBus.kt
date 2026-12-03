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
    ) {
        var usedLocal = false
    }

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
        now: Long = System.currentTimeMillis(),
        replaceNavigation: Boolean = false
    ) {
        if (req.text.isBlank() || req.expired(now)) return
        // 用户已经选择或改口。只淘汰导航会话的旧提示，保留安全和场景问答。
        val replacing = replaceNavigation && req.navigation && !req.priority.isSafety
        if (replacing) pending.removeAll { it.req.navigation && !it.req.priority.isSafety }
        // 同一句同样的等级正在念，不重复起头
        if (active?.entry?.req?.matches(req) == true) return

        pending.removeAll { it.req.matches(req) }

        val entry = Entry(req, onDone, onError)
        val cur = active
        if (cur == null) {
            if (routePaused && req.priority.pauseable) enqueue(entry, now) else start(entry)
            return
        }
        when {
            replacing && cur.entry.req.navigation && !cur.entry.req.priority.isSafety -> {
                cut()
                enqueue(entry, now)
                nextOrIdle()
            }
            replacing -> enqueue(entry, now)
            // 更急的抢话：旧的安全/路线项作废，但已经等待的紧急项必须保留。
            req.priority.rank < cur.entry.req.priority.rank -> {
                pending.removeAll {
                    it.req.expired(now) || it.req.priority != SpeechPriority.EMERGENCY
                }
                val hasWaitingEmergency = pending.isNotEmpty()
                cut()
                if (!hasWaitingEmergency) {
                    start(entry)
                } else {
                    enqueue(entry, now)
                    nextOrIdle()
                }
            }
            // 同级紧急：不能丢，排后面补播
            req.priority == SpeechPriority.EMERGENCY -> enqueue(entry, now)
            // 安全/路线压不住当前这句，但也要补出去
            req.priority.rank <= SpeechPriority.ROUTE.rank -> enqueue(entry, now)
            // 提示类不插队
            else -> Unit
        }
    }

    /** 立刻停掉正在说的，也不补播队列，不再回调任何 onDone。用于打断和用户说“停一下”。 */
    fun stopAll() {
        pending.clear()
        cut()
        focus.release()
        onIdle?.let(::notify)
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

    private fun enqueue(entry: Entry, now: Long) {
        // 过期项不再占队列槽位，尤其不能让已过期的紧急项参与淘汰比较。
        pending.removeAll { it.req.expired(now) }
        if (pending.size < MAX_QUEUE) {
            pending.addLast(entry)
            return
        }

        // 满队列时先淘汰最缓、且同级里最早的一条。新来的更缓则直接丢掉，
        // 不能让普通提示挤掉已经排队的紧急或安全播报。
        var victim: Entry? = null
        for (queued in pending) {
            if (victim == null || queued.req.priority.rank > victim.req.priority.rank) {
                victim = queued
            }
        }
        if (victim != null && entry.req.priority.rank <= victim.req.priority.rank) {
            pending.remove(victim)
            pending.addLast(entry)
        }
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
                notify { entry.error("语音引擎没准备好") }
                nextOrIdle()
                return
            }
            startOnLocal(entry, reason = "语音引擎没准备好")
            return
        }
        deliver(entry, sink)
    }

    private fun chooseSink(req: SpeechRequest): SpeechSink {
        if (!req.priority.cloudAllowed || (req.navigation && local.ready)) return local
        // 一次真实云端失败后本次会话保持离线，避免每句都先等一次超时。
        if (fellBack) return local
        val c = cloud ?: return local
        return if (c.ready) c else local
    }

    private fun startOnLocal(entry: Entry, reason: String?) {
        if (!local.ready) {
            active = null
            focus.release()
            notify { entry.error("语音引擎没准备好") }
            nextOrIdle()
            return
        }
        if (!fellBack && reason != null) {
            fellBack = true
            onFallback?.let { listener -> notify { listener(reason) } }
        }
        // 回落时直接念原句。技术诊断只交给 onFallback，不插入用户导航内容。
        deliver(entry, local)
    }

    private fun deliver(entry: Entry, sink: SpeechSink) {
        if (sink === local) entry.usedLocal = true
        focus.acquire()
        val id = ++token
        active = Active(entry, sink)
        onSpoken?.let { listener -> notify { listener(entry.req) } }
        sink.speakWithSkipped(
            entry.req,
            onDone = { done(id) },
            onError = { reason -> failed(id, reason) },
            onSkipped = { skipped(id) }
        )
    }

    private fun done(id: Int) {
        if (id != token) return
        val a = active ?: return
        active = null
        focus.release()
        notify(a.entry.done)
        nextOrIdle()
    }

    private fun failed(id: Int, reason: String) {
        if (id != token) return
        val a = active ?: return
        active = null
        val req = a.entry.req
        if (req.navigation && req.priority.cloudAllowed && a.sink === local &&
            !fellBack && cloud?.ready == true && !req.expired(System.currentTimeMillis())
        ) {
            deliver(a.entry, cloud)
            return
        }
        // 本地失败后如果云端也失败，直接报告，避免两条通道来回重试。
        if (a.sink !== local && a.entry.usedLocal) fellBack = true
        if (a.sink !== local && !a.entry.usedLocal && req.priority.cloudAllowed && local.ready && reason.isNotBlank()) {
            // 云端念不出来：立刻退回本地，别让用户以为话已经说完了
            startOnLocal(a.entry, reason)
            return
        }
        focus.release()
        notify { a.entry.error(reason) }
        nextOrIdle()
    }

    /** 输出通道在真正出声前发现已过期：静默释放当前槽，不触发业务回调。 */
    private fun skipped(id: Int) {
        if (id != token) return
        if (active == null) return
        active = null
        focus.release()
        nextOrIdle()
    }

    private fun cut() {
        token++
        val a = active ?: return
        active = null
        a.sink.stop()
    }

    private fun nextOrIdle() {
        // 恢复路线或一个旧回调晚到时，不能在现有播报之上再起一句。
        if (active != null) return

        val now = System.currentTimeMillis()
        pending.removeAll { it.req.expired(now) }

        // 在可播放项里选最高优先级；同级只替换为更高等级，保持原有入队顺序。
        var next: Entry? = null
        for (candidate in pending) {
            if (routePaused && candidate.req.priority.pauseable) continue
            val selected = next
            if (selected == null || candidate.req.priority.rank < selected.req.priority.rank) {
                next = candidate
            }
        }
        if (next != null) {
            pending.remove(next)
            start(next)
            return
        }
        onIdle?.let(::notify)
    }

    private fun notify(action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
            // 单个业务回调失败不能卡住语音队列。
        }
    }

    companion object {
        /** 排队上限。超过时先丢最缓且最早的条目。 */
        const val MAX_QUEUE = 3
    }
}
