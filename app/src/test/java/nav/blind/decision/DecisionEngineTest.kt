package nav.blind.decision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DecisionEngine 行为测试。
 * 2026-12-02 按 P0-2（同帧多候选、灯不提前记账）和 P0-3（升级绕过去重）改写。
 *
 * 公交/卡车大框的工程假设：无可信 distanceM 时，可见框高 >= 80% 作为独立近障证据；
 * 不生成米数，不随 obstacleNearM 改变；侧方沿用关键障碍策略，中央框在同类候选中优先。
 */
class DecisionEngineTest {

    private fun det(
        label: String,
        confidence: Float = 0.9f,
        height: Float = 0.4f,
        centerX: Float = 0.5f
    ) = Detection(
        label = label,
        confidence = confidence,
        bbox = Bbox(
            left = centerX - 0.1f,
            top = 0f,
            right = centerX + 0.1f,
            bottom = height
        )
    )

    @Test
    fun nearObstacle_isEmergencyWithLongVibration() {
        val engine = DecisionEngine()
        val a = engine.decide(
            DecisionInput(
                detections = listOf(det("person", height = 0.8f)), // 1.2/0.8 = 1.5m
                trafficLight = null,
                crosswalkDetected = true,
                timestampMs = 1000
            )
        )
        assertNotNull(a)
        assertEquals(Severity.EMERGENCY, a!!.severity)
        assertEquals(Band.NEAR, a.band)
        assertEquals(Vibrate.LONG, a.vibrate)   // 2 米内长震动
        assertEquals(1, a.priority)
    }

    @Test
    fun lowConfidence_isIgnored() {
        val engine = DecisionEngine()
        val a = engine.decide(
            DecisionInput(
                detections = listOf(det("person", confidence = 0.3f, height = 0.9f)),
                trafficLight = null,
                crosswalkDetected = false,
                timestampMs = 1000
            )
        )
        assertNull(a)
    }

    @Test
    fun redLight_textDoesNotGivePermission_andAnnouncedOnlyOnChange() {
        val engine = DecisionEngine()
        val first = engine.decide(DecisionInput(emptyList(), LightColor.RED, false, 1000))
        assertNotNull(first)
        assertTrue(first!!.text.contains("先停"))
        assertFalse(first.text.contains("可以走"))
        assertFalse(first.allowsCross)

        val second = engine.decide(DecisionInput(emptyList(), LightColor.RED, false, 1001))
        assertNull(second)   // 未变灯不重复
    }

    @Test
    fun greenLight_saysConfirmThePedestrianLight_neverSaysGo() {
        val engine = DecisionEngine()
        val a = engine.decideAll(DecisionInput(emptyList(), LightColor.GREEN, false, 1000)).single()
        assertFalse(a.text.contains("可以走"))
        assertTrue(a.text.contains("人行灯"))
        assertFalse(a.allowsCross)   // P0-1：不自动放行
    }

    @Test
    fun sameFrame_nearObstacleAndRedLight_bothDelivered() {
        val engine = DecisionEngine()
        val out = engine.decideAll(
            DecisionInput(listOf(det("person", height = 0.8f)), LightColor.RED, false, 1000)
        )
        assertEquals(2, out.size)
        assertEquals(Severity.EMERGENCY, out[0].severity)          // 紧急在前
        assertEquals("obstacle:person", out[0].eventId)
        assertTrue(out.any { it.eventId == "light:RED" })          // 红灯没被吞
    }

    @Test
    fun waitSuppressedLight_isNotRecordedAsAnnounced() {
        // 灯色变了要清记账：红 → 绿 → 红，第三次红灯必须能报出来
        val engine = DecisionEngine()
        assertNotNull(engine.decide(DecisionInput(emptyList(), LightColor.RED, false, 1000)))
        assertNull(engine.decide(DecisionInput(emptyList(), LightColor.RED, false, 1200)))
        assertNotNull(engine.decide(DecisionInput(emptyList(), LightColor.GREEN, false, 1400)))
        assertNotNull(engine.decide(DecisionInput(emptyList(), LightColor.RED, false, 1600)))
    }

    @Test
    fun sameObjectSameBand_throttledWithin2s_thenRepeats() {
        val engine = DecisionEngine()
        val near = listOf(det("car", height = 0.8f))   // 1.1/0.8 ≈ 1.4m，紧急带
        val t1 = engine.decideAll(DecisionInput(near, null, false, 1000))
        assertEquals(1, t1.size)

        val t2 = engine.decideAll(DecisionInput(near, null, false, 1500))
        assertTrue(t2.isEmpty())        // 2 秒内同一事件同一带不重复

        val t3 = engine.decideAll(DecisionInput(near, null, false, 3500))
        assertEquals(1, t3.size)        // 超过 2 秒再次提醒
        assertEquals(t1[0].text, t3[0].text)
    }

    @Test
    fun warnToNear_upgrade_isNotDeduped() {
        val engine = DecisionEngine()
        val warn = engine.decideAll(
            DecisionInput(listOf(det("person", height = 1.2f / 2.1f)), null, false, 1000)
        )
        assertEquals(1, warn.size)
        assertEquals(Band.WARN, warn[0].band)
        assertEquals(Vibrate.SHORT, warn[0].vibrate)

        // 2.1 米 → 2.0 米：只隔 500 毫秒，也必须再报一次长震动
        val near = engine.decideAll(
            DecisionInput(listOf(det("person", height = 0.6f)), null, false, 1500)
        )
        assertEquals(1, near.size)
        assertEquals(Band.NEAR, near[0].band)
        assertEquals(Vibrate.LONG, near[0].vibrate)
    }

    @Test
    fun differentObjects_doNotSuppressEachOther() {
        val engine = DecisionEngine()
        val out = engine.decideAll(
            DecisionInput(
                listOf(det("person", height = 0.4f), det("car", height = 0.275f)),
                null,
                false,
                1000
            )
        )
        assertEquals(2, out.size)
        assertTrue(out.any { it.eventId == "obstacle:person" })
        assertTrue(out.any { it.eventId == "obstacle:car" })
    }

    @Test
    fun direction_usesCenterX() {
        val engine = DecisionEngine()
        val a = engine.decide(
            DecisionInput(listOf(det("person", height = 0.8f, centerX = 0.1f)), null, false, 1000)
        )
        assertNotNull(a)
        assertTrue(a!!.text.startsWith("左前方"))
    }

    @Test
    fun unmeasuredBusOrTruckAtLargeFrameThreshold_isEmergencyWithoutFakeMeters() {
        for (label in listOf("bus", "truck")) {
            val a = DecisionEngine().decide(
                DecisionInput(listOf(det(label, height = 0.8f)), null, false, 1000)
            )
            assertNotNull(a)
            assertEquals(Severity.EMERGENCY, a!!.severity)
            assertEquals(Band.NEAR, a.band)
            assertEquals(Vibrate.LONG, a.vibrate)
            assertTrue(a.text.contains("近处"))
            assertFalse(a.text.contains("米"))
        }
    }

    @Test
    fun largeVehicleFrameThreshold_isInclusive_andUsesVisibleHeightWhenTruncated() {
        val below = DecisionEngine().decide(
            DecisionInput(listOf(det("bus", height = 0.79f)), null, false, 1000)
        )
        assertEquals(Severity.CRITICAL, below!!.severity)
        assertEquals(Band.WARN, below.band)

        val atThreshold = DecisionEngine().decide(
            DecisionInput(listOf(det("truck", height = 0.8f)), null, false, 1000)
        )
        assertEquals(Severity.EMERGENCY, atThreshold!!.severity)

        // 原始框高 0.9，但顶部有 0.1 在画面外；可见高度正好是 0.8。
        val truncated = Detection(
            label = "bus",
            confidence = 0.9f,
            bbox = Bbox(left = 0.4f, top = -0.1f, right = 0.6f, bottom = 0.8f)
        )
        val truncatedOut = DecisionEngine().decide(
            DecisionInput(listOf(truncated), null, false, 1000)
        )
        assertEquals(Severity.EMERGENCY, truncatedOut!!.severity)
        assertFalse(truncatedOut.text.contains("米"))
    }

    @Test
    fun nonDefaultNearThreshold_largeVehicleGeometryRemainsEmergency() {
        val a = DecisionEngine(obstacleNearM = 2.1f).decide(
            DecisionInput(listOf(det("truck", height = 0.8f)), null, false, 1000)
        )
        assertEquals(Severity.EMERGENCY, a!!.severity)
    }

    @Test
    fun largeVehicleSmallMediumAndFarFrames_keepExistingWarnAndSilenceBands() {
        fun severityAt(height: Float): Severity? = DecisionEngine().decide(
            DecisionInput(listOf(det("truck", height = height)), null, false, 1000)
        )?.severity

        assertEquals(Severity.CRITICAL, severityAt(0.5f))  // 2.1 / 0.5 = 4.2 米
        assertEquals(Severity.CRITICAL, severityAt(0.7f))  // 2.1 / 0.7 = 3 米
        assertNull(severityAt(0.39f))                      // 约 5.38 米，不进入注意带
    }

    @Test
    fun trustedDistance_winsOverLargeVehicleVisualFallback() {
        val measuredWarn = det("bus", height = 0.9f).copy(distanceM = 2.5f)
        val warn = DecisionEngine().decide(
            DecisionInput(listOf(measuredWarn), null, false, 1000)
        )
        assertEquals(Severity.CRITICAL, warn!!.severity)
        assertEquals(Band.WARN, warn.band)

        val measuredNear = det("truck", height = 0.2f).copy(distanceM = 1.4f)
        val near = DecisionEngine().decide(
            DecisionInput(listOf(measuredNear), null, false, 1000)
        )
        assertEquals(Severity.EMERGENCY, near!!.severity)
        assertTrue(near.text.contains("1 米"))
    }

    @Test
    fun largeVehicleFallback_doesNotChangeOtherCategoryCalibration() {
        val out = DecisionEngine().decideAll(
            DecisionInput(
                listOf(
                    det("car", height = 0.5f),       // 1.1 / 0.5 = 2.2 米
                    det("person", height = 0.5f)     // 1.2 / 0.5 = 2.4 米
                ),
                null,
                false,
                1000
            )
        )
        assertEquals(2, out.size)
        assertTrue(out.all { it.severity == Severity.CRITICAL })
        assertTrue(out.all { it.band == Band.WARN })
    }

    @Test
    fun largeVehicleSideFrame_remainsEmergencyButCentralSameLabelWinsSelection() {
        val sideOnly = DecisionEngine().decide(
            DecisionInput(
                listOf(det("bus", height = 0.8f, centerX = 0.15f)),
                null,
                false,
                1000
            )
        )
        assertEquals(Severity.EMERGENCY, sideOnly!!.severity)
        assertTrue(sideOnly.text.startsWith("左前方"))

        val sideFirst = det("truck", height = 0.8f, centerX = 0.15f)
        val centralSecond = det("truck", height = 0.8f, centerX = 0.5f)
        val chosen = DecisionEngine().decide(
            DecisionInput(listOf(sideFirst, centralSecond), null, false, 1000)
        )
        assertEquals(Severity.EMERGENCY, chosen!!.severity)
        assertTrue(chosen.text.startsWith("前方"))
    }

    @Test
    fun nearCentralPersonPrecedesCloserSidePersonButSideEmergencyBeatsCentralWarning() {
        val side = det("person", centerX = 0.15f).copy(distanceM = 1f)
        val central = det("person", centerX = 0.5f).copy(distanceM = 1.8f)
        fun choose(vararg objects: Detection) = DecisionEngine()
            .decide(DecisionInput(objects.toList(), null, false, 1000))!!.text
        assertTrue(choose(side, central).startsWith("前方"))
        assertTrue(choose(side, central.copy(distanceM = 3f)).startsWith("左前方"))
    }

    @Test
    fun newlyCentralNearObstacleBypassesRepeatWindowOnce() {
        val engine = DecisionEngine()
        fun frame(x: Float, now: Long) = engine.decide(
            DecisionInput(listOf(det("chair", height = 0.8f, centerX = x)), null, false, now)
        )
        assertNotNull(frame(0.2f, 1000))
        assertNull(frame(0.34f, 1050))
        assertNotNull(frame(0.5f, 1100))
        assertNull(frame(0.51f, 1150))
    }

    @Test
    fun reset_clearsState() {
        val engine = DecisionEngine()
        engine.decide(DecisionInput(emptyList(), LightColor.RED, false, 1000))
        engine.reset()
        // reset 后同一红灯应重新播报
        val again = engine.decide(DecisionInput(emptyList(), LightColor.RED, false, 1001))
        assertNotNull(again)
        assertTrue(again!!.text.contains("红灯"))
    }
}
