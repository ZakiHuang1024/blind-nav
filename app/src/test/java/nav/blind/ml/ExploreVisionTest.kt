package nav.blind.ml

import nav.blind.decision.*
import org.junit.Assert.*
import org.junit.Test

class ExploreVisionTest {
    private fun item(label: String, x: Float, confidence: Float) =
        Detection(label, confidence, Bbox(x - 0.05f, 0.1f, x + 0.05f, 0.9f))

    @Test fun overlappingDifferentClassesSurviveWhileDuplicatesAreSuppressed() {
        // Three identical boxes: two people and a bicycle.
        val detections = YoloDecoder.decode(floatArrayOf(
            .5f,.5f,.5f, .5f,.5f,.5f, .5f,.5f,.5f, .5f,.5f,.5f,
            .95f,.9f,0f, 0f,0f,.87f
        ), rows = 6, cols = 3)
        assertEquals(listOf("person", "bicycle"), detections.map { it.label })
    }

    @Test fun sceneNamesConfidentDistinctClassesWithDirectionsAndALimit() {
        val frame = SceneSummary(listOf(
            item("chair", .8f, .88f), item("chair", .2f, .9f), item("cup", .8f, .8f),
            item("person", .5f, .79f), item("cat", .5f, .7f), item("dog", .1f, .49f)
        ), 1000L)
        assertEquals("画面里，左边有椅子，右边有杯子，中间有人", frame.describe(1100L))
        assertFalse(frame.describe(3001L).contains("椅子"))
        assertFalse(frame.describe(900L).contains("椅子"))
    }

    @Test fun emptySceneIncludesNoClearanceClaim() {
        assertEquals("这帧没有认出物品，请慢慢转动手机", SceneSummary(emptyList(), 5L).describe(5L))
    }

    @Test fun uncalibratedBoxKeepsUrgencyWithoutSpokenMeterClaim() {
        val engine = DecisionEngine()
        val a = engine.decide(DecisionInput(listOf(item("person", .5f, .9f)), null, false, 10))!!
        assertEquals("前方近处有人", a.text)
        assertEquals(Vibrate.LONG, a.vibrate)
        val measured = item("person", .2f, .9f).copy(distanceM = 3f)
        assertTrue(engine.decide(DecisionInput(listOf(measured), null, false, 3000))!!.text.contains("3 米"))
    }
}
