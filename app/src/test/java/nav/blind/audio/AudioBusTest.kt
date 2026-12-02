package nav.blind.audio

import nav.blind.decision.Vibrate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioBusTest {

    private class FakeSink(override var ready: Boolean = true) : SpeechSink {
        val spoken = ArrayList<String>()
        var onDone: (() -> Unit)? = null
        var onFail: ((String) -> Unit)? = null
        var stops = 0

        override fun speak(req: SpeechRequest, onDone: () -> Unit, onError: (String) -> Unit) {
            spoken += req.text
            this.onDone = onDone
            this.onFail = onError
        }

        override fun stop() {
            stops++
            onDone = null
        }

        fun finish() {
            onDone?.invoke()
            onDone = null
        }

        fun fail(reason: String) {
            onFail?.invoke(reason)
            onFail = null
        }
    }

    private fun req(text: String, priority: SpeechPriority) = SpeechRequest(text, priority)

    @Test
    fun safetyNeverGoesToCloud_evenWhenCloudIsReady() {
        val local = FakeSink()
        val cloud = FakeSink()
        val bus = AudioBus(local, cloud)

        bus.speak(req("看到红灯，先停", SpeechPriority.SAFETY))
        assertEquals(listOf("看到红灯，先停"), local.spoken)

        local.finish()
        bus.speak(req("前方两米有障碍", SpeechPriority.EMERGENCY))

        assertEquals(2, local.spoken.size)
        assertEquals("前方两米有障碍", local.spoken[1])
        assertTrue(cloud.spoken.isEmpty())
    }

    @Test
    fun dialogGoesToCloud() {
        val local = FakeSink()
        val cloud = FakeSink()
        val bus = AudioBus(local, cloud)

        bus.speak(req("你想去哪儿", SpeechPriority.DIALOG))

        assertEquals(listOf("你想去哪儿"), cloud.spoken)
        assertTrue(local.spoken.isEmpty())
    }

    @Test
    fun cloudFailureFallsBackToLocalAndSaysSo() {
        val local = FakeSink()
        val cloud = FakeSink()
        val bus = AudioBus(local, cloud)
        var fallback = ""
        bus.onFallback = { fallback = it }

        bus.speak(req("前面路口左转", SpeechPriority.ROUTE))
        cloud.fail("网络超时")

        assertEquals("网络超时", fallback)
        assertEquals(1, local.spoken.size)
        assertTrue(local.spoken[0].startsWith("网络语音用不了，换本机语音。"))
        assertTrue(local.spoken[0].endsWith("前面路口左转"))
    }

    @Test
    fun moreUrgentCutInStopsCurrent_andSkipsQueue() {
        val local = FakeSink()
        val bus = AudioBus(local)

        bus.speak(req("前方路口左转", SpeechPriority.ROUTE))
        bus.speak(req("前方五十米右转", SpeechPriority.ROUTE))
        bus.speak(req("看到红灯，先停", SpeechPriority.SAFETY))

        assertEquals(2, local.spoken.size)
        assertEquals("看到红灯，先停", local.spoken[1])
        assertEquals(1, local.stops)
        // 被抢掉的那句路线不能等红灯念完再补
        assertEquals(0, bus.queued)
    }

    @Test
    fun sameLevelQueues_thenPlaysAfterDone() {
        val local = FakeSink()
        val bus = AudioBus(local)

        bus.speak(req("看到绿灯，先确认是面前的人行灯", SpeechPriority.SAFETY))
        bus.speak(req("看到红灯，先停", SpeechPriority.SAFETY))
        assertEquals(1, local.spoken.size)
        assertEquals(1, bus.queued)

        local.finish()
        assertEquals(2, local.spoken.size)
        assertEquals("看到红灯，先停", local.spoken[1])
        assertEquals(0, bus.queued)
    }

    @Test
    fun sameSentenceIsNotRepeatedWhileSpeaking() {
        val local = FakeSink()
        val bus = AudioBus(local)

        bus.speak(req("看到红灯，先停", SpeechPriority.SAFETY))
        bus.speak(req("看到红灯，先停", SpeechPriority.SAFETY))

        assertEquals(1, local.spoken.size)
        assertEquals(0, bus.queued)
    }

    @Test
    fun failingLocalDialogEndsWithoutRetryingTheSameSink() {
        val local = FakeSink()
        val bus = AudioBus(local)
        var failure = ""
        bus.speak(req("画面里有椅子", SpeechPriority.DIALOG), onError = { failure = it })
        local.fail("语音引擎出错")
        assertEquals("语音引擎出错", failure)
        assertEquals(1, local.spoken.size)
        assertFalse(bus.isSpeaking)
    }

    @Test
    fun expiredRequestIsDropped() {
        val local = FakeSink()
        val bus = AudioBus(local)

        bus.speak(SpeechRequest("前方是斑马线", SpeechPriority.SAFETY, Vibrate.SHORT, validUntilMs = 100L), now = 200L)

        assertTrue(local.spoken.isEmpty())
        assertFalse(bus.isSpeaking)
    }

    @Test
    fun queueDropsOldestBeyondCap() {
        val local = FakeSink()
        val bus = AudioBus(local)

        bus.speak(req("第一句", SpeechPriority.ROUTE))
        repeat(4) { bus.speak(req("排队$it", SpeechPriority.ROUTE)) }

        assertEquals(AudioBus.MAX_QUEUE, bus.queued)
        local.finish()
        // 最旧的“排队0”被丢掉，补播的是“排队1”
        assertEquals("排队1", local.spoken[1])
    }

    @Test
    fun stopAllClearsQueueAndNeverCallsDone() {
        val local = FakeSink()
        val bus = AudioBus(local)
        var doneCalls = 0

        bus.speak(req("前方路口左转", SpeechPriority.ROUTE), onDone = { doneCalls++ })
        bus.speak(req("前方五十米右转", SpeechPriority.ROUTE))
        bus.stopAll()

        assertEquals(0, doneCalls)
        assertEquals(0, bus.queued)
        assertNull(bus.current)
        assertFalse(bus.isSpeaking)
    }

    @Test
    fun pausedRouteHoldsRouteButStillPlaysDialog() {
        val local = FakeSink()
        val bus = AudioBus(local)
        bus.pauseRoute(true)

        bus.speak(req("前方路口左转", SpeechPriority.ROUTE))
        assertEquals(0, local.spoken.size)
        assertEquals(1, bus.queued)

        bus.speak(req("你想问什么", SpeechPriority.DIALOG))
        assertEquals(1, local.spoken.size)
        assertEquals("你想问什么", local.spoken[0])
    }

    @Test
    fun resumeFlushesQueuedRoute() {
        val local = FakeSink()
        val bus = AudioBus(local)
        bus.pauseRoute(true)
        bus.speak(req("前方路口左转", SpeechPriority.ROUTE))
        assertEquals(1, bus.queued)

        bus.pauseRoute(false)
        assertEquals(1, local.spoken.size)
        assertEquals("前方路口左转", local.spoken[0])
    }

    @Test
    fun notReadyLocalReportsErrorInsteadOfPretending() {
        val local = FakeSink(ready = false)
        val bus = AudioBus(local)
        var error = ""

        bus.speak(req("看到红灯，先停", SpeechPriority.SAFETY), onError = { error = it })

        assertTrue(error.isNotEmpty())
        assertTrue(local.spoken.isEmpty())
        assertFalse(bus.isSpeaking)
    }
}
