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

    private class ManualPost {
        data class Task(val delayMs: Long, val block: () -> Unit)

        val tasks = mutableListOf<Task>()

        fun post(delayMs: Long, block: () -> Unit) {
            tasks += Task(delayMs, block)
        }

        fun run(index: Int = 0) {
            val task = tasks.removeAt(index)
            task.block()
        }
    }

    private fun engine(
        asr: FakeAsr,
        sink: FakeSink = FakeSink(),
        bus: AudioBus = AudioBus(sink),
        post: (Long, () -> Unit) -> Unit = { _, block -> block() }
    ): VoiceEngine = VoiceEngine(bus, asr, post = post)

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
        // 连续流在插话期间本来就开着麦，守卫过后只恢复 LISTENING 状态
        assertTrue(e.isListening)
        assertEquals(1, asr.starts)
    }

    @Test
    fun pauseDuringGuardPreventsDelayedReopen() {
        val asr = FakeAsr(continuous = true)
        val sink = FakeSink()
        val bus = AudioBus(sink)
        val delayed = ManualPost()
        val e = engine(asr, sink, bus, delayed::post)

        e.start()
        bus.speak(SpeechRequest("沿中山路走八百米，然后左转", SpeechPriority.ROUTE, Vibrate.NONE))
        asr.partial("停一下")
        assertEquals(VoiceEngine.STOP_GUARD_MS, delayed.tasks.single().delayMs)
        e.pause()
        delayed.run()

        assertEquals(1, asr.starts)
        assertEquals(1, asr.stops)
        assertEquals(VoiceEngine.State.IDLE, e.state)
        assertFalse(e.isListening)
    }

    @Test
    fun oldGuardCannotReopenMicrophoneInNewSession() {
        val asr = FakeAsr(continuous = true)
        val sink = FakeSink()
        val bus = AudioBus(sink)
        val delayed = ManualPost()
        val e = engine(asr, sink, bus, delayed::post)

        e.start()
        bus.speak(SpeechRequest("沿中山路走八百米，然后左转", SpeechPriority.ROUTE, Vibrate.NONE))
        asr.partial("停一下")
        e.pause()
        e.start()
        delayed.run()

        assertEquals(2, asr.starts)
        assertEquals(1, asr.stops)
        assertTrue(e.isListening)
    }

    @Test
    fun pauseWhileContinuousBackendIsSpeakingClosesOpenMicrophone() {
        val asr = FakeAsr(continuous = true)
        val sink = FakeSink()
        val bus = AudioBus(sink)
        val e = engine(asr, sink, bus)

        e.start()
        bus.speak(SpeechRequest("沿中山路走八百米", SpeechPriority.ROUTE, Vibrate.NONE))
        e.pause()
        sink.finish()

        assertEquals(1, asr.starts)
        assertEquals(1, asr.stops)
        assertEquals(VoiceEngine.State.IDLE, e.state)
    }

    @Test
    fun lateSpeechStartAfterPauseDoesNotReopenContinuousMicrophone() {
        val asr = FakeAsr(continuous = true)
        val sink = FakeSink()
        val bus = AudioBus(sink)
        val e = engine(asr, sink, bus)

        e.start()
        e.pause()
        bus.speak(SpeechRequest("沿中山路走八百米", SpeechPriority.ROUTE, Vibrate.NONE))

        assertEquals(1, asr.starts)
        assertEquals(1, asr.stops)
        assertEquals(VoiceEngine.State.IDLE, e.state)
    }

    @Test
    fun pauseWhileHalfDuplexIsSpeakingDoesNotTreatMicAsOpen() {
        val asr = FakeAsr(continuous = false)
        val sink = FakeSink()
        val bus = AudioBus(sink)
        val e = engine(asr, sink, bus)

        e.start()
        bus.speak(SpeechRequest("沿中山路走八百米", SpeechPriority.ROUTE, Vibrate.NONE))
        e.pause()
        sink.finish()

        assertEquals(1, asr.starts)
        assertEquals(1, asr.stops)
        assertEquals(VoiceEngine.State.IDLE, e.state)
    }

    @Test
    fun pauseIgnoresLateFinalAndErrorCallbacks() {
        val asr = FakeAsr(continuous = true)
        val sink = FakeSink()
        val bus = AudioBus(sink)
        val e = engine(asr, sink, bus)
        var heard = ""
        var failures = 0
        e.onUtterance = { heard = it }
        e.onListenFailed = { failures++ }

        e.start()
        e.pause()
        asr.final("旧会话的结果")
        asr.error("旧会话的错误")

        assertEquals("", heard)
        assertEquals(0, failures)
        assertEquals(VoiceEngine.State.IDLE, e.state)
    }

    @Test
    fun releaseCancelsGuardAndIgnoresLateCallbacks() {
        val asr = FakeAsr(continuous = true)
        val sink = FakeSink()
        val bus = AudioBus(sink)
        val delayed = ManualPost()
        val e = engine(asr, sink, bus, delayed::post)
        var heard = ""
        var failures = 0
        e.onUtterance = { heard = it }
        e.onListenFailed = { failures++ }

        e.start()
        bus.speak(SpeechRequest("沿中山路走八百米，然后左转", SpeechPriority.ROUTE, Vibrate.NONE))
        asr.partial("停一下")
        e.release()
        delayed.run()
        sink.finish()
        bus.speak(SpeechRequest("释放后的播报", SpeechPriority.ROUTE, Vibrate.NONE))
        asr.final("释放后的旧结果")
        asr.error("释放后的旧错误")

        assertEquals(1, asr.starts)
        assertEquals(1, asr.released)
        assertEquals("", heard)
        assertEquals(0, failures)
        assertEquals(VoiceEngine.State.IDLE, e.state)
    }

    @Test
    fun explicitStartAfterReleaseBeginsNewSession() {
        val asr = FakeAsr(continuous = true)
        val bus = AudioBus(FakeSink())
        val e = engine(asr, bus = bus)

        e.start()
        e.release()
        e.start()

        assertEquals(2, asr.starts)
        assertEquals(1, asr.released)
        assertTrue(e.isListening)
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
