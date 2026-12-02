package nav.blind.voice

import nav.blind.audio.AudioBus
import nav.blind.audio.SpeechPriority
import nav.blind.audio.SpeechRequest
import nav.blind.audio.SpeechSink
import nav.blind.decision.Vibrate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceEngineTest {

    private class FakeAsr(override val continuous: Boolean = false) : AsrStream {
        override val available: Boolean = true
        override var onPartial: ((String) -> Unit)? = null
        override var onFinal: ((String) -> Unit)? = null
        override var onError: ((String) -> Unit)? = null
        var starts = 0
        var stops = 0
        var released = 0

        override fun start() {
            starts++
        }

        override fun stop() {
            stops++
        }

        override fun release() {
            released++
        }

        fun partial(text: String) = onPartial?.invoke(text)

        fun final(text: String) = onFinal?.invoke(text)

        fun error(reason: String) = onError?.invoke(reason)
    }

    private class FakeSink : SpeechSink {
        override val ready: Boolean = true
        var done: (() -> Unit)? = null
        var spoken = 0

        override fun speak(req: SpeechRequest, onDone: () -> Unit, onError: (String) -> Unit) {
            spoken++
            done = onDone
        }

        override fun stop() {
            done = null
        }

        fun finish() {
            done?.invoke()
            done = null
        }
    }

    private fun engine(
        asr: FakeAsr,
        sink: FakeSink = FakeSink(),
        bus: AudioBus = AudioBus(sink)
    ): VoiceEngine = VoiceEngine(bus, asr, post = { _, block -> block() })

    @Test
    fun startOpensMic() {
        val asr = FakeAsr()
        val e = engine(asr)

        e.start()

        assertEquals(1, asr.starts)
        assertTrue(e.isListening)
    }

    @Test
    fun halfDuplexClosesMicWhileSpeaking_andReopensAfter() {
        val asr = FakeAsr(continuous = false)
        val sink = FakeSink()
        val bus = AudioBus(sink)
        val e = engine(asr, sink, bus)

        e.start()
        bus.speak(SpeechRequest("沿中山路走八百米", SpeechPriority.ROUTE, Vibrate.NONE))
        assertEquals(1, asr.stops)
        assertFalse(e.isListening)

        sink.finish()
        assertEquals(2, asr.starts)
        assertTrue(e.isListening)
    }

    @Test
    fun continuousBackendKeepsMicOpenWhileSpeaking() {
        val asr = FakeAsr(continuous = true)
        val bus = AudioBus(FakeSink())
        val e = engine(asr, bus = bus)

        e.start()
        bus.speak(SpeechRequest("沿中山路走八百米", SpeechPriority.ROUTE, Vibrate.NONE))

        assertEquals(0, asr.stops)
        assertTrue(e.isListening)
    }

    @Test
    fun stopWordInterruptsAndReopensMicAfterGuard() {
        val asr = FakeAsr(continuous = true)
        val sink = FakeSink()
        val bus = AudioBus(sink)
        val e = engine(asr, sink, bus)
        var barged = 0
        e.onBargeIn = { barged++ }

        e.start()
        bus.speak(SpeechRequest("沿中山路走八百米，然后左转", SpeechPriority.ROUTE, Vibrate.NONE))
        asr.partial("停一下")

        assertEquals(1, barged)
        assertFalse(bus.isSpeaking)
        // 停止守卫过后重新开麦
        assertTrue(e.isListening)
        assertEquals(2, asr.starts)
    }

    @Test
    fun ambientVoiceDoesNotCutEmergency() {
        val asr = FakeAsr(continuous = true)
        val bus = AudioBus(FakeSink())
        val e = engine(asr, bus = bus)

        e.start()
        bus.speak(SpeechRequest("停一下，前方两米有障碍", SpeechPriority.EMERGENCY, Vibrate.LONG))
        asr.partial("这附近有超市吗")

        assertTrue(bus.isSpeaking)
        assertFalse(e.state == VoiceEngine.State.BARGE_PENDING)
    }

    @Test
    fun finalResultIsForwarded() {
        val asr = FakeAsr()
        val e = engine(asr)
        var heard = ""
        e.onUtterance = { heard = it }

        e.start()
        asr.final("我想去沃尔玛")

        assertEquals("我想去沃尔玛", heard)
    }

    @Test
    fun errorWhileSpeakingIsNotReportedAsFailure() {
        val asr = FakeAsr()
        val bus = AudioBus(FakeSink())
        val e = engine(asr, bus = bus)
        var failures = 0
        e.onListenFailed = { failures++ }

        e.start()
        bus.speak(SpeechRequest("沿中山路走八百米", SpeechPriority.ROUTE, Vibrate.NONE))
        asr.error("识别失败：识别客户端出错")

        assertEquals(0, failures)
    }

    @Test
    fun wakeCandidateIsExposedButDoesNothing() {
        val asr = FakeAsr()
        val e = engine(asr)
        var wake = ""
        e.onWakeCandidate = { wake = it }

        e.start()
        asr.partial("阿珍阿珍")
        assertEquals("阿珍阿珍", wake)

        asr.partial("阿珍")
        assertEquals("阿珍阿珍", wake)
    }
}
