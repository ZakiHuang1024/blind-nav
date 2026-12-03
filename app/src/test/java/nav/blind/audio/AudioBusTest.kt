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
        var onSkipped: (() -> Unit)? = null
        var stops = 0

        override fun speak(req: SpeechRequest, onDone: () -> Unit, onError: (String) -> Unit) {
            speakWithSkipped(req, onDone, onError, onSkipped = {})
        }

        override fun speakWithSkipped(
            req: SpeechRequest,
            onDone: () -> Unit,
            onError: (String) -> Unit,
            onSkipped: () -> Unit
        ) {
            spoken += req.text
            this.onDone = onDone
            this.onFail = onError
            this.onSkipped = onSkipped
        }

        override fun stop() {
            stops++
            onDone = null
            onFail = null
            onSkipped = null
        }

        fun finish() {
            val callback = onDone
            onDone = null
            callback?.invoke()
        }

        fun fail(reason: String) {
            val callback = onFail
            onFail = null
            callback?.invoke(reason)
        }

        fun skip() {
            val callback = onSkipped
            onSkipped = null
            callback?.invoke()
        }
    }

    private fun req(text: String, priority: SpeechPriority) = SpeechRequest(text, priority)

    @Test
    fun navigationUsesDeviceWhileSceneAnswersUseConfiguredCloud() {
        val local = FakeSink()
        val cloud = FakeSink()
        val bus = AudioBus(local, cloud)
        bus.speak(SpeechRequest("去公园", SpeechPriority.DIALOG, navigation = true))
        local.finish()
        bus.speak(req("眼前有一张桌子", SpeechPriority.DIALOG))
        assertEquals(listOf("去公园"), local.spoken)
        assertEquals(listOf("眼前有一张桌子"), cloud.spoken)
    }

    @Test
    fun failedDeviceNavigationTriesCloudOnceAndPreservesSafety() {
        val local = FakeSink()
        val cloud = FakeSink()
        val bus = AudioBus(local, cloud)
        var errors = 0
        bus.speak(SpeechRequest("改去海边", SpeechPriority.DIALOG, navigation = true), onError = { errors++ })
        local.fail("缺中文语音")
        cloud.fail("服务不可用")
        assertEquals(listOf("改去海边"), local.spoken)
        assertEquals(listOf("改去海边"), cloud.spoken)
        assertEquals(1, errors)
        bus.speak(SpeechRequest("停一下", SpeechPriority.EMERGENCY, navigation = true))
        local.fail("引擎错误")
        assertEquals(1, cloud.spoken.size)
    }

    @Test
    fun newerNavigationPromptCancelsOnlyItsOwnObsoleteSpeech() {
        val local = FakeSink()
        val cloud = FakeSink()
        val bus = AudioBus(local, cloud)
        fun prompt(text: String) = SpeechRequest(text, SpeechPriority.DIALOG, navigation = true)
        bus.speak(prompt("选择地点"))
        val oldDone = local.onDone
        bus.speak(prompt("确认新路线"), replaceNavigation = true)
        oldDone?.invoke()
        assertEquals("确认新路线", bus.current?.text)
        bus.speak(req("近处有车", SpeechPriority.EMERGENCY))
        bus.speak(req("场景问答", SpeechPriority.DIALOG))
        bus.speak(prompt("旧路线"))
        bus.speak(prompt("新路线"), replaceNavigation = true)
        assertEquals("近处有车", bus.current?.text)
        local.finish()
        assertEquals("场景问答", bus.current?.text)
        cloud.finish()
        assertEquals("新路线", bus.current?.text)
        assertFalse(local.spoken.contains("旧路线"))
    }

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
    fun cloudFailureFallsBackToLocalWithoutSpeakingDiagnostics() {
        val local = FakeSink()
        val cloud = FakeSink()
        val bus = AudioBus(local, cloud)
        var fallback = ""
        var doneCalls = 0
        bus.onFallback = { fallback = it }

        bus.speak(req("前面路口左转", SpeechPriority.ROUTE), onDone = { doneCalls++ })
        cloud.fail("网络超时")

        assertEquals("网络超时", fallback)
        assertEquals(listOf("前面路口左转"), local.spoken)

        local.finish()

        assertEquals(1, doneCalls)
    }

    @Test
    fun cloudFailureKeepsSessionOfflineAndStillReturnsCallbacks() {
        val local = FakeSink()
        val cloud = FakeSink()
        val bus = AudioBus(local, cloud)
        var fallbackCalls = 0
        bus.onFallback = { fallbackCalls++ }

        bus.speak(req("第一句路线", SpeechPriority.ROUTE))
        cloud.fail("断网")
        local.finish()

        var doneCalls = 0
        bus.speak(req("第二句路线", SpeechPriority.ROUTE), onDone = { doneCalls++ })

        assertEquals(1, cloud.spoken.size)
        assertEquals(listOf("第一句路线", "第二句路线"), local.spoken)
        assertEquals(1, fallbackCalls)

        local.finish()

        assertEquals(1, doneCalls)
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
    fun throwingDoneCallbackDoesNotBlockTheNextAnnouncement() {
        val local = FakeSink()
        val bus = AudioBus(local)

        bus.speak(
            req("第一句路线", SpeechPriority.ROUTE),
            onDone = { throw IllegalStateException("业务回调失败") }
        )
        bus.speak(req("第二句路线", SpeechPriority.ROUTE))

        local.finish()

        assertEquals("第二句路线", local.spoken[1])
        assertEquals("第二句路线", bus.current?.text)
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
    fun sinkSkippingExpiredSpeechReleasesQueueWithoutBusinessCallbacks() {
        val local = FakeSink()
        val bus = AudioBus(local)
        var doneCalls = 0
        var errorCalls = 0

        bus.speak(
            SpeechRequest("短效安全提醒", SpeechPriority.SAFETY, validUntilMs = 10L),
            onDone = { doneCalls++ },
            onError = { errorCalls++ },
            now = 0L
        )
        bus.speak(req("下一句路线", SpeechPriority.ROUTE))

        local.skip()

        assertEquals(0, doneCalls)
        assertEquals(0, errorCalls)
        assertEquals("下一句路线", bus.current?.text)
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
    fun fullQueueEvictsLowPriorityInsteadOfEmergency() {
        val local = FakeSink()
        val bus = AudioBus(local)
        var emergencyDone = 0

        bus.speak(req("正在念紧急", SpeechPriority.EMERGENCY))
        bus.speak(
            req("排队紧急", SpeechPriority.EMERGENCY),
            onDone = { emergencyDone++ }
        )
        bus.speak(req("排队安全", SpeechPriority.SAFETY))
        bus.speak(req("旧路线", SpeechPriority.ROUTE))
        bus.speak(req("新路线", SpeechPriority.ROUTE))

        assertEquals(AudioBus.MAX_QUEUE, bus.queued)
        local.finish()

        assertEquals("排队紧急", local.spoken[1])
        assertEquals(0, emergencyDone)

        local.finish()

        assertEquals(1, emergencyDone)
    }

    @Test
    fun waitingEmergencyRunsBeforeEarlierSafetyAndRoute() {
        val local = FakeSink()
        val bus = AudioBus(local)

        bus.speak(req("正在念紧急", SpeechPriority.EMERGENCY))
        bus.speak(req("先排队的灯", SpeechPriority.SAFETY))
        bus.speak(req("更早排队的路线", SpeechPriority.ROUTE))
        bus.speak(req("等待中的紧急", SpeechPriority.EMERGENCY))

        local.finish()
        assertEquals("等待中的紧急", local.spoken[1])

        local.finish()
        assertEquals("先排队的灯", local.spoken[2])

        local.finish()
        assertEquals("更早排队的路线", local.spoken[3])
    }

    @Test
    fun samePriorityEmergenciesKeepInsertionOrder() {
        val local = FakeSink()
        val bus = AudioBus(local)

        bus.speak(req("正在念紧急", SpeechPriority.EMERGENCY))
        bus.speak(req("紧急第一句", SpeechPriority.EMERGENCY))
        bus.speak(req("紧急第二句", SpeechPriority.EMERGENCY))

        local.finish()
        assertEquals("紧急第一句", local.spoken[1])

        local.finish()
        assertEquals("紧急第二句", local.spoken[2])
    }

    @Test
    fun preemptionKeepsWaitingEmergencyAdjacentToNewEmergency() {
        val local = FakeSink()
        val bus = AudioBus(local)

        bus.speak(req("先念的紧急", SpeechPriority.EMERGENCY))
        bus.speak(req("等待中的紧急", SpeechPriority.EMERGENCY))
        bus.stopCurrent()
        bus.speak(req("随后回答的问题", SpeechPriority.DIALOG))

        bus.speak(req("抢话的紧急", SpeechPriority.EMERGENCY))

        assertEquals("等待中的紧急", bus.current?.text)
        assertEquals(1, bus.queued)

        local.finish()
        assertEquals("抢话的紧急", local.spoken[3])
    }

    @Test
    fun resumingRouteDoesNotReplaceActiveRequest() {
        val local = FakeSink()
        val bus = AudioBus(local)
        var dialogDone = 0

        bus.pauseRoute(true)
        bus.speak(req("暂停中的路线", SpeechPriority.ROUTE))
        bus.speak(req("正在回答的问题", SpeechPriority.DIALOG), onDone = { dialogDone++ })

        bus.pauseRoute(false)

        assertEquals(listOf("正在回答的问题"), local.spoken)
        assertEquals("正在回答的问题", bus.current?.text)
        assertEquals(0, dialogDone)

        local.finish()

        assertEquals(1, dialogDone)
        assertEquals("暂停中的路线", local.spoken[1])
        assertEquals("暂停中的路线", bus.current?.text)
    }

    @Test
    fun pausedRouteHeadDoesNotBlockEmergencyBehindIt() {
        val local = FakeSink()
        val bus = AudioBus(local)
        var laterEmergencyDone = 0

        bus.pauseRoute(true)
        bus.speak(req("正在念紧急", SpeechPriority.EMERGENCY))
        bus.speak(req("暂停中的路线", SpeechPriority.ROUTE))
        bus.speak(
            req("后续紧急", SpeechPriority.EMERGENCY),
            onDone = { laterEmergencyDone++ }
        )

        local.finish()

        assertEquals("后续紧急", local.spoken[1])
        assertEquals("后续紧急", bus.current?.text)
        assertEquals(1, bus.queued)
        assertEquals(0, laterEmergencyDone)

        local.finish()

        assertEquals(1, laterEmergencyDone)
        assertEquals(1, bus.queued)

        bus.pauseRoute(false)

        assertEquals("暂停中的路线", local.spoken[2])
        assertEquals(0, bus.queued)
    }

    @Test
    fun expiredQueuedSafetyIsDroppedAndNeverCallsDone() {
        val local = FakeSink()
        val bus = AudioBus(local)
        var expiredDone = 0

        bus.pauseRoute(true)
        bus.speak(req("正在念紧急", SpeechPriority.EMERGENCY))
        bus.speak(req("暂停中的路线", SpeechPriority.ROUTE))
        bus.speak(
            SpeechRequest(
                text = "已过期的安全提醒",
                priority = SpeechPriority.SAFETY,
                validUntilMs = 0L
            ),
            onDone = { expiredDone++ },
            now = -1L
        )

        local.finish()

        assertEquals(1, bus.queued)
        assertEquals(0, expiredDone)

        bus.pauseRoute(false)

        assertEquals("暂停中的路线", local.spoken[1])
        assertEquals(0, expiredDone)
    }

    @Test
    fun expiredEmergencyDoesNotOccupyQueueCapacity() {
        val local = FakeSink()
        val bus = AudioBus(local)

        bus.speak(req("正在念紧急", SpeechPriority.EMERGENCY))
        bus.speak(
            SpeechRequest(
                text = "已过期的紧急",
                priority = SpeechPriority.EMERGENCY,
                validUntilMs = 0L
            ),
            now = -1L
        )
        bus.speak(req("第一盏灯", SpeechPriority.SAFETY), now = 1L)
        bus.speak(req("唯一路线", SpeechPriority.ROUTE), now = 1L)
        bus.speak(req("第二盏灯", SpeechPriority.SAFETY), now = 2L)

        local.finish()
        local.finish()
        local.finish()

        assertEquals(
            listOf("正在念紧急", "第一盏灯", "第二盏灯", "唯一路线"),
            local.spoken
        )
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
