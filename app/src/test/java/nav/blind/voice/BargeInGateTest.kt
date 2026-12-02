package nav.blind.voice

import nav.blind.audio.SpeechPriority
import nav.blind.audio.SpeechRequest
import nav.blind.decision.Vibrate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BargeInGateTest {

    private val gate = BargeInGate()

    private fun speaking(text: String, priority: SpeechPriority) =
        SpeechRequest(text, priority, Vibrate.NONE)

    @Test
    fun stopWordCutsEvenEmergency() {
        val emergency = speaking("停一下，前方两米有障碍", SpeechPriority.EMERGENCY)
        assertEquals(BargeDecision.ALLOW_STOP, gate.evaluate(emergency, "停一下"))
        assertTrue(gate.isStopCommand("停、一下"))
    }

    @Test
    fun ambientVoiceCannotCutEmergency() {
        val emergency = speaking("停一下，前方两米有障碍", SpeechPriority.EMERGENCY)
        assertEquals(BargeDecision.DENY_PROTECTED, gate.evaluate(emergency, "这附近有超市吗"))
    }

    @Test
    fun ownVoiceIsTreatedAsEcho() {
        val line = speaking("前方是斑马线，先停下等红绿灯", SpeechPriority.ROUTE)
        // 外放时识别到自己念的前半句
        assertEquals(BargeDecision.DENY_ECHO, gate.evaluate(line, "前方是斑马线先停下"))
    }

    @Test
    fun normalSpeechInterruptsRoute() {
        val line = speaking("沿中山路走八百米，然后左转", SpeechPriority.ROUTE)
        assertEquals(BargeDecision.ALLOW_INTERRUPT, gate.evaluate(line, "我想去沃尔玛"))
    }

    @Test
    fun nonInterruptibleLineIsProtected() {
        val safety = SpeechRequest(
            text = "看到红灯，先停",
            priority = SpeechPriority.SAFETY,
            vibrate = Vibrate.SHORT,
            interruptible = false
        )
        assertEquals(BargeDecision.DENY_PROTECTED, gate.evaluate(safety, "我想去沃尔玛"))
    }

    @Test
    fun shortFragmentDoesNotCut() {
        val line = speaking("沿中山路走八百米", SpeechPriority.ROUTE)
        assertEquals(BargeDecision.DENY_TOO_SHORT, gate.evaluate(line, "那个"))
    }

    @Test
    fun nothingPlayingAllowsInterrupt() {
        assertEquals(BargeDecision.ALLOW_INTERRUPT, gate.evaluate(null, "去最近的药店"))
    }

    @Test
    fun wakeWordHookMatchesOnlyFullWakeWord() {
        assertTrue(gate.matchesWake("阿珍阿珍，带我去地铁站"))
        assertFalse(gate.matchesWake("阿珍"))
        assertFalse(gate.matchesWake("这附近有药店吗"))
    }

    @Test
    fun similarityDistinguishesDifferentSentences() {
        assertTrue(gate.similarity("前方是斑马线先停下", "前方是斑马线，先停下等红绿灯") > 0.55f)
        assertTrue(gate.similarity("前方是斑马线", "我想去沃尔玛") < 0.2f)
    }
}
