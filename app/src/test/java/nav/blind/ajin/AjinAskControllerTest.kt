package nav.blind.ajin

import nav.blind.decision.Vibrate
import nav.blind.guide.PreparedVisionRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AjinAskControllerTest {

    private class ManualExecutor(private val threadName: String) : AbstractExecutorService() {
        private val tasks = ArrayDeque<Runnable>()
        private var stopped = false
        var shutdownNowCalls = 0

        override fun execute(command: Runnable) {
            synchronized(tasks) {
                check(!stopped) { "executor is shut down" }
                tasks.addLast(command)
            }
        }

        fun runNext() {
            startNext().join()
        }

        fun startNext(): Thread {
            val task = synchronized(tasks) { tasks.removeFirst() }
            return Thread(task, threadName).apply { start() }
        }

        fun runAll() {
            while (pending() > 0) runNext()
        }

        fun pending(): Int = synchronized(tasks) { tasks.size }

        override fun shutdown() {
            synchronized(tasks) { stopped = true }
        }

        override fun shutdownNow(): MutableList<Runnable> {
            synchronized(tasks) {
                stopped = true
                shutdownNowCalls++
                return ArrayList(tasks).also { tasks.clear() }
            }
        }

        override fun isShutdown(): Boolean = synchronized(tasks) { stopped }

        override fun isTerminated(): Boolean = synchronized(tasks) {
            stopped && tasks.isEmpty()
        }

        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = isTerminated
    }

    private class VisionCall(
        val question: String,
        val onResult: (String) -> Unit
    ) {
        var cancelCalls = 0
    }

    private data class Delivery(
        val pageSessionId: Long,
        val text: String,
        val threadName: String
    )

    private class FakeHost : AjinAskHost {
        private val utterances = mutableListOf<(String) -> Unit>()
        private val failures = mutableListOf<(String) -> Unit>()
        val activePages = mutableSetOf<Long>()
        val preparations = mutableListOf<Pair<String, ByteArray?>>()
        val preparationThreads = mutableListOf<String>()
        val visionCalls = mutableListOf<VisionCall>()
        val deliveries = mutableListOf<Delivery>()
        val logs = mutableListOf<String>()
        var listenCalls = 0
        var stopCalls = 0
        var enqueueCalls = 0
        var releaseCalls = 0
        var onPrepare: (() -> Unit)? = null

        override fun addUtteranceListener(listener: (String) -> Unit) {
            if (listener !in utterances) utterances += listener
        }

        override fun removeUtteranceListener(listener: (String) -> Unit) {
            utterances.remove(listener)
        }

        override fun addListenFailureListener(listener: (String) -> Unit) {
            if (listener !in failures) failures += listener
        }

        override fun removeListenFailureListener(listener: (String) -> Unit) {
            failures.remove(listener)
        }

        override fun listen() {
            listenCalls++
        }

        override fun stopListening() {
            stopCalls++
        }

        override fun isPageActive(pageSessionId: Long): Boolean {
            return pageSessionId in activePages
        }

        override fun prepareVision(
            question: String,
            jpeg: ByteArray?
        ): PreparedVisionRequest {
            preparations += question to jpeg?.copyOf()
            preparationThreads += Thread.currentThread().name
            onPrepare?.invoke()
            return PreparedVisionRequest(question, null)
        }

        override fun startVision(
            prepared: PreparedVisionRequest,
            onCancelReady: (() -> Unit) -> Unit,
            onResult: (String) -> Unit
        ) {
            enqueueCalls++
            val call = VisionCall(prepared.question, onResult)
            visionCalls += call
            onCancelReady({ call.cancelCalls++ })
        }

        override fun deliver(pageSessionId: Long, text: String, vibrate: Vibrate) {
            deliveries += Delivery(pageSessionId, text, Thread.currentThread().name)
        }

        override fun logFailure(reason: String) {
            logs += reason
        }

        override fun release() {
            releaseCalls++
        }

        fun currentFinal(): ((String) -> Unit)? = utterances.lastOrNull()

        fun listenerCount(): Int = utterances.size
    }

    @Test
    fun normalPathDeliversOnceOnMainAndReleasesWorker() {
        val host = FakeHost()
        val worker = ManualExecutor("ajin-worker")
        val main = ManualExecutor("ajin-main")
        val controller = AjinAskController(host, worker, main)

        controller.onPageStarted(11L)
        controller.onMic(11L, byteArrayOf(1, 2, 3))
        assertEquals(1, host.listenCalls)

        host.currentFinal()?.invoke("  这是什么 ")
        assertEquals(1, worker.pending())
        worker.runNext()

        assertEquals(1, host.visionCalls.size)
        assertEquals("这是什么", host.visionCalls[0].question)
        assertArrayEquals(
            byteArrayOf(1, 2, 3),
            host.preparations.single().second ?: ByteArray(0)
        )
        assertEquals(listOf("ajin-worker"), host.preparationThreads)
        assertEquals(1, host.enqueueCalls)

        host.visionCalls[0].onResult("这是消防栓")
        assertEquals(0, host.deliveries.size)
        assertEquals(1, main.pending())
        main.runNext()

        assertEquals(
            listOf(Delivery(11L, "这是消防栓", "ajin-main")),
            host.deliveries
        )

        controller.onMic(11L, null)
        assertEquals(1, host.listenerCount())
        controller.detach()
        assertTrue(worker.isShutdown())
        assertEquals(1, worker.shutdownNowCalls)
        assertEquals(1, host.releaseCalls)
    }

    @Test
    fun queuedWorkFromOldPageNeverStartsNetwork() {
        val host = FakeHost()
        val worker = ManualExecutor("ajin-worker")
        val main = ManualExecutor("ajin-main")
        val controller = AjinAskController(host, worker, main)

        controller.onPageStarted(21L)
        controller.onMic(21L, null)
        host.currentFinal()?.invoke("旧页问题")
        assertEquals(1, worker.pending())

        controller.onPagePaused(21L)
        controller.onPageStarted(22L)
        controller.onMic(22L, null)
        host.currentFinal()?.invoke("新页问题")
        assertEquals(2, worker.pending())

        worker.runNext()
        assertEquals(0, host.visionCalls.size)

        worker.runNext()
        assertEquals(1, host.visionCalls.size)
        assertEquals("新页问题", host.visionCalls[0].question)
        assertEquals(0, host.visionCalls[0].cancelCalls)

        controller.detach()
        assertEquals(1, host.visionCalls[0].cancelCalls)
    }

    @Test
    fun lateOldFinalAndNetworkResponseCannotFinishNewRequest() {
        val host = FakeHost()
        val worker = ManualExecutor("ajin-worker")
        val main = ManualExecutor("ajin-main")
        val controller = AjinAskController(host, worker, main)

        controller.onPageStarted(31L)
        controller.onMic(31L, null)
        val oldFinal = host.currentFinal()
        oldFinal?.invoke("旧页问题")
        worker.runNext()
        val oldCall = host.visionCalls.single()
        assertEquals(0, oldCall.cancelCalls)

        controller.onPagePaused(31L)
        assertEquals(1, oldCall.cancelCalls)

        controller.onPageStarted(32L)
        controller.onMic(32L, null)

        // 已摘掉的旧监听仍可能排进主线程，页面号已经变化时必须丢弃。
        oldFinal?.invoke("旧页迟到终稿")
        assertEquals(0, worker.pending())

        // 已发出的旧网络请求无法追回；它迟到返回时也不能结束或覆盖新请求。
        oldCall.onResult("旧页答案")
        assertEquals(0, main.pending())

        host.currentFinal()?.invoke("新页问题")
        worker.runNext()
        assertEquals(2, host.visionCalls.size)
        val newCall = host.visionCalls[1]

        oldCall.onResult("旧页再次迟到")
        assertEquals(0, main.pending())

        newCall.onResult("新页答案")
        assertEquals(1, main.pending())
        main.runNext()

        assertEquals(
            listOf(Delivery(32L, "新页答案", "ajin-main")),
            host.deliveries
        )
        controller.detach()
        assertEquals(1, worker.shutdownNowCalls)
    }

    @Test
    fun queuedOldAnswerCannotDisplayAfterNewRequestStartsOnSamePage() {
        val host = FakeHost()
        val worker = ManualExecutor("ajin-worker")
        val main = ManualExecutor("ajin-main")
        val controller = AjinAskController(host, worker, main)

        controller.onPageStarted(41L)
        controller.onMic(41L, null)
        host.currentFinal()?.invoke("第一个问题")
        worker.runNext()
        host.visionCalls.single().onResult("第一个答案")
        assertEquals(1, main.pending())

        // 答案还在主线程队列里时又发起了新请求，旧答案不能盖到新请求上。
        controller.onMic(41L, null)
        main.runNext()
        assertEquals(0, host.deliveries.size)

        controller.detach()
    }

    @Test
    fun pauseDuringVisionPreparationNeverStartsNetwork() {
        val host = FakeHost()
        val worker = ManualExecutor("ajin-worker")
        val main = ManualExecutor("ajin-main")
        val controller = AjinAskController(host, worker, main)
        val preparing = CountDownLatch(1)
        val releasePreparation = CountDownLatch(1)
        host.onPrepare = {
            preparing.countDown()
            releasePreparation.await(2, TimeUnit.SECONDS)
        }

        controller.onPageStarted(51L)
        controller.onMic(51L, byteArrayOf(9, 8, 7))
        host.currentFinal()?.invoke("构建期间退出")
        val workerThread = worker.startNext()

        val enteredPreparation = preparing.await(2, TimeUnit.SECONDS)
        controller.onPagePaused(51L)
        releasePreparation.countDown()
        workerThread.join(2_000)

        assertTrue(enteredPreparation)
        assertTrue(!workerThread.isAlive)
        assertEquals(1, host.preparations.size)
        assertEquals(0, host.enqueueCalls)
        assertEquals(0, host.visionCalls.size)
        controller.detach()
    }

    @Test
    fun lateServiceFallbackAcceptsActivePageButCannotRevivePausedPage() {
        val host = FakeHost()
        val worker = ManualExecutor("ajin-worker")
        val main = ManualExecutor("ajin-main")
        val controller = AjinAskController(host, worker, main)

        // 新服务迟到启动时，旧页已经暂停。onMic 补位不能把旧页重新设为活动页。
        controller.onMic(61L, null)
        assertEquals(0, host.listenCalls)

        // 当前页仍处于前台但错过了 onPageStarted 时，允许按真实页面状态补位。
        host.activePages += 62L
        controller.onMic(62L, null)
        assertEquals(1, host.listenCalls)

        controller.detach()
    }
}
