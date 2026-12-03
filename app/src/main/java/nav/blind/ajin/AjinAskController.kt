package nav.blind.ajin

import android.os.Handler
import android.os.Looper
import android.util.Log
import nav.blind.AjinAsk
import nav.blind.BuildConfig
import nav.blind.audio.SpeechPriority
import nav.blind.decision.Vibrate
import nav.blind.guide.LlmPlaceClient
import nav.blind.guide.PreparedVisionRequest
import nav.blind.service.NavService
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 问答外部系统的最小接口。单独抽出来，让会话作废和迟到回调能在 JVM 上做确定性回归测试。
 * ASR 回调由服务在主线程触发；[prepareVision] 在 [AjinAskController] 的工作线程调用；
 * [startVision] 只在控制器的短小同步锁内调用；[deliver] 经主线程投递后调用。
 */
internal interface AjinAskHost {
    fun addUtteranceListener(listener: (String) -> Unit)
    fun removeUtteranceListener(listener: (String) -> Unit)
    fun addListenFailureListener(listener: (String) -> Unit)
    fun removeListenFailureListener(listener: (String) -> Unit)
    fun listen()
    fun stopListening()
    fun isPageActive(pageSessionId: Long): Boolean
    fun prepareVision(question: String, jpeg: ByteArray?): PreparedVisionRequest
    fun startVision(
        prepared: PreparedVisionRequest,
        onCancelReady: (() -> Unit) -> Unit,
        onResult: (String) -> Unit
    )

    fun deliver(pageSessionId: Long, text: String, vibrate: Vibrate)
    fun logFailure(reason: String)
    fun release()
}

/**
 * 问问阿珍的问答链路：麦克风 → ASR → 带画面的大模型 → 云端/本机 TTS 念答案 + 大字显示。
 *
 * 每个页面会话和每次提问都有独立编号。停麦、退页或新提问只作废当前编号：
 * ASR 的迟到终稿、工作线程里还没开跑的旧任务、已经发出但无法追回的旧网络响应，
 * 都不能完成或覆盖新请求。网络取消只是尽力而为，编号校验才是最终边界。
 *
 * 生命周期：由 [NavService] 创建并挂到 [AjinAsk.listener]；服务销毁时 [detach]。
 */
class AjinAskController internal constructor(
    private val host: AjinAskHost,
    private val worker: ExecutorService,
    private val main: Executor
) : AjinAsk.Listener {

    constructor(service: NavService) : this(
        NavServiceAjinHost(service, createClient()),
        newWorker(),
        mainExecutor()
    )

    private enum class Phase {
        LISTENING,
        QUEUED,
        PREPARING,
        REQUESTING
    }

    private class Request(
        val id: Long,
        val pageSessionId: Long,
        val utteranceListener: (String) -> Unit,
        val failureListener: (String) -> Unit
    ) {
        var phase = Phase.LISTENING
        var question: String? = null
        var jpeg: ByteArray? = null
        var cancelVision: (() -> Unit)? = null
    }

    private val lock = Any()
    private var nextRequestId = 0L
    private var activePageSessionId = 0L
    private var newestRequestId = 0L
    private var current: Request? = null
    private var released = false

    override fun onPageStarted(pageSessionId: Long) {
        if (pageSessionId <= 0L) return
        val stale = synchronized(lock) {
            if (released) return
            val oldPage = activePageSessionId
            activePageSessionId = pageSessionId
            if (oldPage != 0L && oldPage != pageSessionId) takeCurrentLocked() else null
        }
        if (stale != null) abandon(stale)
    }

    override fun onMic(pageSessionId: Long, jpeg: ByteArray?) {
        if (pageSessionId <= 0L) return
        val request = synchronized(lock) {
            if (released || current != null) return
            if (activePageSessionId != pageSessionId) {
                if (activePageSessionId != 0L || !host.isPageActive(pageSessionId)) return
                activePageSessionId = pageSessionId
            }
            val id = ++nextRequestId
            newestRequestId = id
            Request(
                id = id,
                pageSessionId = pageSessionId,
                utteranceListener = { text -> onHeard(id, text) },
                failureListener = { reason -> onFailure(id, reason) }
            ).also {
                it.jpeg = jpeg?.copyOf()
                current = it
            }
        }

        host.addUtteranceListener(request.utteranceListener)
        host.addListenFailureListener(request.failureListener)
        val stillCurrent = synchronized(lock) {
            current === request && request.phase == Phase.LISTENING && !released
        }
        if (!stillCurrent) {
            cleanupListeners(request)
            return
        }
        host.listen()
    }

    private fun onHeard(requestId: Long, raw: String) {
        val question = raw.trim()
        if (question.isEmpty()) return
        val request = synchronized(lock) {
            val request = current ?: return
            if (request.id != requestId || request.phase != Phase.LISTENING) return
            request.question = question
            request.phase = Phase.QUEUED
            request
        }

        host.stopListening()
        cleanupListeners(request)
        try {
            worker.execute { prepareAndStartVision(request) }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            synchronized(lock) {
                if (current === request) current = null
                request.jpeg = null
            }
            host.logFailure("worker rejected: ${e.javaClass.simpleName}")
            main.execute {
                deliverIfLatestPage(request, FAILURE_TEXT, Vibrate.SHORT)
            }
        }
    }

    private fun onFailure(requestId: Long, reason: String) {
        val request = synchronized(lock) {
            val request = current ?: return
            if (request.id != requestId || request.phase != Phase.LISTENING) return
            current = null
            request.jpeg = null
            request
        }
        host.logFailure("asr listen failed: $reason")
        host.stopListening()
        cleanupListeners(request)
        main.execute {
            deliverIfLatestPage(request, FAILURE_TEXT, Vibrate.SHORT)
        }
    }

    private fun prepareAndStartVision(request: Request) {
        val snapshot = synchronized(lock) {
            val current = current
            if (released ||
                current !== request ||
                request.id != newestRequestId ||
                request.phase != Phase.QUEUED
            ) {
                return
            }
            val question = request.question ?: return
            val jpeg = request.jpeg
            request.jpeg = null
            request.phase = Phase.PREPARING
            question to jpeg
        }

        val prepared = try {
            host.prepareVision(snapshot.first, snapshot.second)
        } catch (e: Exception) {
            host.logFailure("vision prepare failed: ${e.javaClass.simpleName}")
            synchronized(lock) {
                if (current === request && request.phase == Phase.PREPARING) {
                    request.phase = Phase.REQUESTING
                }
            }
            onVisionResult(request.id, "")
            return
        }

        var startFailure: Exception? = null
        synchronized(lock) {
            val current = current
            if (released ||
                current !== request ||
                request.id != newestRequestId ||
                request.phase != Phase.PREPARING
            ) {
                return
            }
            request.phase = Phase.REQUESTING
            try {
                host.startVision(
                    prepared,
                    onCancelReady = { cancel -> request.cancelVision = cancel },
                    onResult = { answer -> onVisionResult(request.id, answer) }
                )
            } catch (e: Exception) {
                startFailure = e
            }
        }

        val failure = startFailure ?: return
        host.logFailure("vision start failed: ${failure.javaClass.simpleName}")
        val cancel = synchronized(lock) {
            if (current === request && request.phase == Phase.REQUESTING) {
                request.cancelVision.also { request.cancelVision = null }
            } else {
                null
            }
        }
        cancel?.invoke()
        onVisionResult(request.id, "")
    }

    private fun onVisionResult(requestId: Long, answer: String) {
        val request = synchronized(lock) {
            val request = current ?: return
            if (request.id != requestId ||
                request.id != newestRequestId ||
                request.phase != Phase.REQUESTING
            ) {
                return
            }
            current = null
            request.cancelVision = null
            request
        }
        val spoken = answer.ifBlank { EMPTY_ANSWER_TEXT }
        main.execute {
            deliverIfLatestPage(request, spoken, Vibrate.NONE)
        }
    }

    override fun onPagePaused(pageSessionId: Long) {
        val stale = synchronized(lock) {
            if (activePageSessionId == pageSessionId) activePageSessionId = 0L
            val request = current
            if (request?.pageSessionId == pageSessionId) takeCurrentLocked() else null
        }
        if (stale != null) abandon(stale)
    }

    private fun deliverIfLatestPage(request: Request, text: String, vibrate: Vibrate) {
        val allowed = synchronized(lock) {
            !released &&
                request.id == newestRequestId &&
                activePageSessionId == request.pageSessionId
        }
        if (allowed) host.deliver(request.pageSessionId, text, vibrate)
    }

    private fun takeCurrentLocked(): Request? {
        val request = current ?: return null
        current = null
        request.jpeg = null
        return request
    }

    private fun abandon(request: Request) {
        val cancel = synchronized(lock) {
            request.jpeg = null
            request.cancelVision.also { request.cancelVision = null }
        }
        cancel?.invoke()
        cleanupListeners(request)
        host.stopListening()
    }

    private fun cleanupListeners(request: Request) {
        host.removeUtteranceListener(request.utteranceListener)
        host.removeListenFailureListener(request.failureListener)
    }

    /** 服务销毁：作废一切、停麦、尽力取消网络，并关闭工作线程。 */
    fun detach() {
        val stale = synchronized(lock) {
            if (released) return
            released = true
            activePageSessionId = 0L
            takeCurrentLocked()
        }
        if (stale != null) abandon(stale) else host.stopListening()
        worker.shutdownNow()
        host.release()
    }

    private companion object {
        private const val EMPTY_ANSWER_TEXT = "没查到，先问身边的人"
        private const val FAILURE_TEXT = "语音识别用不了，先问身边的人"

        fun createClient(): LlmPlaceClient? = LlmPlaceClient.create(
            BuildConfig.LLM_PROVIDER,
            BuildConfig.LLM_API_KEY,
            BuildConfig.LLM_MODEL,
            BuildConfig.LLM_BASE_URL
        )

        fun newWorker(): ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ajin-llm").apply { isDaemon = true }
        }

        fun mainExecutor(): Executor {
            val handler = Handler(Looper.getMainLooper())
            return Executor { command -> handler.post(command) }
        }
    }
}

private class NavServiceAjinHost(
    private val service: NavService,
    private val client: LlmPlaceClient?
) : AjinAskHost {

    override fun addUtteranceListener(listener: (String) -> Unit) {
        service.addUtteranceListener(listener)
    }

    override fun removeUtteranceListener(listener: (String) -> Unit) {
        service.removeUtteranceListener(listener)
    }

    override fun addListenFailureListener(listener: (String) -> Unit) {
        service.addListenFailureListener(listener)
    }

    override fun removeListenFailureListener(listener: (String) -> Unit) {
        service.removeListenFailureListener(listener)
    }

    override fun listen() {
        service.listen()
    }

    override fun stopListening() {
        service.stopListening()
    }

    override fun isPageActive(pageSessionId: Long): Boolean {
        return AjinAsk.isPageActive(pageSessionId)
    }

    override fun prepareVision(
        question: String,
        jpeg: ByteArray?
    ): PreparedVisionRequest {
        val placeClient = client
        if (placeClient == null) {
            return PreparedVisionRequest(question, null)
        }
        return placeClient.prepareVision(question, jpeg)
    }

    override fun startVision(
        prepared: PreparedVisionRequest,
        onCancelReady: (() -> Unit) -> Unit,
        onResult: (String) -> Unit
    ) {
        val placeClient = client
        if (placeClient == null) {
            onResult("")
            return
        }
        placeClient.startVision(prepared, onCancelReady, onResult)
    }

    override fun deliver(pageSessionId: Long, text: String, vibrate: Vibrate) {
        service.speak(
            text,
            vibrate,
            interrupt = false,
            priority = SpeechPriority.DIALOG
        )
        AjinAsk.showAnswer(pageSessionId, text)
    }

    override fun logFailure(reason: String) {
        Log.w(TAG, reason)
    }

    override fun release() = Unit

    private companion object {
        const val TAG = "AjinAsk"
    }
}
