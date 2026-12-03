package nav.blind.guide

import nav.blind.decision.Announcement
import nav.blind.decision.Band
import nav.blind.decision.Severity
import nav.blind.decision.Vibrate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class GuideFlowTest {

    @Test
    fun confirm_acceptsShortYes_andQuestionsStayUnclear() {
        assertEquals(Confirm.YES, Heard.confirm("对"))
        assertEquals(Confirm.YES, Heard.confirm("嗯"))
        assertEquals(Confirm.YES, Heard.confirm("走吧"))
        assertEquals(Confirm.NO, Heard.confirm("不对"))
        assertEquals(Confirm.SWITCH, Heard.confirm("换一个"))
        assertEquals(Confirm.CANCEL, Heard.confirm("取消"))
        assertEquals(Confirm.UNCLEAR, Heard.confirm("也许吧"))
        assertEquals(Confirm.UNCLEAR, Heard.confirm("对吧"))
        assertEquals(Confirm.UNCLEAR, Heard.confirm("这个对吗"))
    }

    @Test
    fun choice_requiresASelectionExpression_notAPlaceStartingWithSecond() {
        assertEquals(2, Heard.choice("第二个"))
        assertEquals(2, Heard.choice("第二个吧"))
        assertEquals(2, Heard.choice("我选第二个"))
        assertTrue(Heard.choice("第二医院") == null)
        assertTrue(Heard.choice("第二家医院") == null)
    }

    @Test
    fun vaguePlace_isRejected_specificName_isKept() {
        assertTrue(Heard.destinationOf("去前面那个超市") is Dest.Vague)
        assertEquals("沃尔玛", (Heard.destinationOf("去前面那个沃尔玛") as Dest.Query).text)
        assertEquals("家", (Heard.destinationOf("去我家") as Dest.Alias).name)
        assertEquals("家", (Heard.destinationOf("带我回家") as Dest.Alias).name)
        assertEquals("沃尔玛", (Heard.destinationOf("能带我去沃尔玛吗") as Dest.Query).text)
        assertEquals("肯德基", (
            Heard.replacementDestinationOf("不是那家，我想去肯德基") as Dest.Query
        ).text)
        assertEquals("第二医院", (Heard.destinationOf("第二医院") as Dest.Query).text)
        assertEquals(
            "中山路往东门",
            (Heard.destinationOf("中山路往东门") as Dest.Query).text
        )
        assertEquals("东到西巷", (Heard.destinationOf("东到西巷") as Dest.Query).text)
        assertEquals("西去街", (Heard.destinationOf("西去街") as Dest.Query).text)
        assertTrue(Heard.destinationRequestOf("中山路往东门") == null)
        assertTrue(Heard.destinationRequestOf("东到西巷") == null)
        assertTrue(Heard.destinationRequestOf("西去街") == null)
    }

    @Test
    fun destinationChangeCommand_supportsSpeech_andCancelHint() {
        assertEquals(Command.CHANGE_DEST, Heard.commandOf("改目的地"))
        assertEquals(Command.CHANGE_DEST, Heard.commandOf("换个地方"))
        assertTrue(Heard.isCancelDestinationChange("取消修改"))
        assertTrue(Heard.isCancelDestinationChange("继续原路线"))
        assertTrue(Heard.isCancelDestinationChange("算了，不去了"))
        assertFalse(Heard.isCancelDestinationChange("结束导航"))
    }

    @Test
    fun modelReply_keepsAPlace_andDoesNotInventOne() {
        val station = PlaceReply.parse("""{"kind":"query","name":"地铁站","nearest":true}""") as Dest.Query
        assertEquals("地铁站", station.text)
        assertTrue(station.nearest)
        assertTrue(PlaceReply.parse("好的\n{\"kind\":\"vague\"}") is Dest.Vague)
        assertTrue(PlaceReply.parse("我猜是沃尔玛") == null)
        assertEquals("家", (PlaceReply.parse("""{"kind":"alias","name":"家"}""") as Dest.Alias).name)
        assertTrue(LlmPrompt.SYSTEM.contains("全程靠听"))
        assertTrue(LlmPrompt.SYSTEM.contains("左/右/直行"))
        assertTrue(LlmPrompt.SYSTEM.contains("没查到"))
        assertTrue(LlmPrompt.SYSTEM.contains("DecisionEngine"))
        val told = LlmPrompt.userMessage("去最近的地铁站", "杭州市", LatLng(30.27, 120.15))
        assertTrue(told.contains("杭州市"))
        assertTrue(told.contains("30.27000"))
        assertTrue(told.contains("120.15000"))
        assertTrue(told.contains("去最近的地铁站"))
    }

    @Test
    fun nearestStation_keepsTheCloserOne() {
        val io = FakeIo()
        io.places = listOf(
            Place("地铁站甲", "远路", LatLng(40.2, 116.4)),
            Place("地铁站乙", "近路", LatLng(39.901, 116.401))
        )
        io.scripted = Dest.Query("地铁站", nearest = true)
        val session = GuideSession(io, MapMemory())
        session.start(null, true, true)
        session.onBd(LatLng(39.9, 116.4), 8f)
        session.onHeard("去最近的地铁站")
        assertTrue(io.said.last().contains("地铁站乙"))
        assertFalse(io.said.any { it.contains("说一或二") })
    }

    @Test
    fun vagueReply_asksForARealName() {
        val io = FakeIo()
        io.scripted = Dest.Vague
        val session = GuideSession(io, MapMemory())
        session.start(null, true, true)
        session.onBd(LatLng(39.9, 116.4), 8f)
        session.onHeard("去前面那个超市")
        assertTrue(io.said.last().contains("不够具体"))
    }

    @Test
    fun askingWhere_sendsTheGpsFix() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())
        session.start(null, true, true)
        session.onLocation(30.27, 120.15, 8f)
        session.onHeard("沃尔玛")
        assertEquals(30.27, io.heardWgs!!.lat, 0.0001)
        assertEquals(120.15, io.heardWgs!!.lng, 0.0001)
    }

    @Test
    fun initialDestination_waitsForFirstFix_withoutAskingAgain() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())

        session.start(
            visionProblem = null,
            locationOk = true,
            micOk = false,
            initialDestination = "能带我去沃尔玛吗"
        )

        assertEquals(1, io.understandCalls)
        assertEquals(0, io.searchCalls)
        assertTrue(io.said.last().contains("定位还没好"))
        assertFalse(io.said.any { it.contains("你想去哪里") })

        session.onSafety(Announcement("前方 2 米 有人", 1, Vibrate.LONG, io.time))
        assertTrue(io.said.last().startsWith("停一下"))
        session.onSpeechFinished()

        io.time += 500
        session.onBd(LatLng(39.9, 116.4), 8f)
        assertEquals(1, io.searchCalls)
        assertTrue(io.said.last().contains("沃尔玛"))
        assertTrue(io.said.last().contains("确认就点去这里"))
        assertEquals("去这里", io.uiStates.last().primaryLabel)
    }

    @Test
    fun noMicrophone_withoutPrefill_offersTextEntry_andButtonConfirmation() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())
        session.start(null, true, false)
        session.onBd(LatLng(39.9, 116.4), 8f)

        assertTrue(io.said.last().contains("请输入地名"))
        assertFalse(io.said.any { it.contains("自由探索") })
        assertTrue(io.uiStates.last().showDestination)

        session.submitDestination("能带我去沃尔玛吗")
        assertTrue(io.said.last().contains("确认就点去这里"))
        assertEquals("去这里", io.uiStates.last().primaryLabel)

        session.primaryAction()
        assertTrue(io.said.last().contains("全程"))
    }

    @Test
    fun enableMicrophone_opensListeningForCurrentSessionOnly() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())
        session.start(null, true, false)
        session.submitDestination("能带我去沃尔玛吗")
        assertEquals(0, io.listenCalls)

        session.enableMicrophone()
        assertEquals(1, io.listenCalls)

        session.abandon()
        io.listenCalls = 0
        session.start(null, true, false)
        assertEquals(0, io.listenCalls)
    }

    @Test
    fun missingLocation_orNetwork_staysExplicit_withInitialText() {
        val noLocation = FakeIo()
        val noLocationSession = GuideSession(noLocation, MapMemory())
        noLocationSession.start(
            null,
            locationOk = false,
            micOk = false,
            initialDestination = "能带我去沃尔玛吗"
        )
        assertTrue(noLocation.said.last().contains("定位权限"))
        assertEquals(0, noLocation.understandCalls)

        val offline = FakeIo().apply { network = false }
        val offlineSession = GuideSession(offline, MapMemory())
        offlineSession.start(
            null,
            locationOk = true,
            micOk = false,
            initialDestination = "能带我去沃尔玛吗"
        )
        assertTrue(offline.said.last().contains("没联网"))
        assertEquals(0, offline.understandCalls)
    }

    @Test
    fun safetySpeech_doesNotAskTheModel() {
        val io = FakeIo()
        val session = walking(io)
        val before = io.understandCalls
        session.onSafety(Announcement("前方 2 米 有人", 1, Vibrate.LONG, io.time))
        assertEquals(before, io.understandCalls)
    }

    @Test
    fun distanceSpeech_usesKilometersAboveOne() {
        assertEquals("800 米", SpeechText.distance(800))
        assertEquals("1.2 公里", SpeechText.distance(1200))
        assertEquals("前方 3 米左右 有车", SpeechText.soften("前方 3 米 有车"))
        assertEquals("前方 不到 1 米 有人", SpeechText.soften("前方 不到 1 米 有人"))
    }

    @Test
    fun wgs84NearTiananmen_landsNearBaidu() {
        val bd = Coord.wgs84ToBd09(39.9087, 116.3975)
        assertTrue(abs(bd.lat - 39.915) < 0.02)
        assertTrue(abs(bd.lng - 116.404) < 0.02)
    }

    @Test
    fun startup_asksWhereToGo_thenConfirms_thenOverview() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())
        session.start(null, true, true)
        session.onBd(LatLng(39.9, 116.4), 8f)
        session.onHeard("沃尔玛")
        assertTrue(io.said.last().contains("带你去"))
        assertTrue(io.said.last().contains("沃尔玛"))
        session.onHeard("对")
        assertTrue(io.said.last().contains("全程"))
        assertTrue(io.said.last().contains("左转"))
    }

    @Test
    fun changeDestinationFromWalking_pausesOldRoute_andActivatesOnlyAfterConfirmation() {
        val io = FakeIo()
        val memory = MapMemory()
        val session = walking(io, memory)
        assertEquals(1, io.navStartedCalls)
        assertEquals("改目的地", io.uiStates.last().changeDestinationLabel)
        val oldLook = session.look()!!

        session.changeDestination()
        assertTrue(io.uiStates.last().changeDestinationActive)
        assertTrue(io.uiStates.last().showDestination)
        assertEquals("取消修改", io.uiStates.last().primaryLabel)
        assertEquals(null, io.uiStates.last().changeDestinationLabel)
        assertEquals(null, session.look())

        val beforeLocations = io.said.size
        session.onBd(LatLng(39.902, 116.402), 8f)
        session.onBd(LatLng(39.903, 116.403), 8f)
        assertEquals(beforeLocations, io.said.size)
        assertEquals(null, session.look())

        io.places = listOf(Place("肯德基", "中山路 9 号", LatLng(39.93, 116.43)))
        var plannedFrom: LatLng? = null
        val routes = ArrayList<(RouteOutcome) -> Unit>()
        io.routeResponder = { from, _, done ->
            plannedFrom = from
            routes += done
        }
        session.submitDestination("能带我去肯德基吗")

        assertEquals(LatLng(39.903, 116.403), plannedFrom)
        assertEquals(1, routes.size)
        assertEquals("取消修改", io.uiStates.last().primaryLabel)
        assertEquals(null, session.look())

        routes[0](RouteOutcome.Ok(routeFrom(plannedFrom!!, "右转")))
        assertTrue(io.said.last().contains("改去肯德基"))
        assertEquals("改用新路线", io.uiStates.last().primaryLabel)
        assertEquals("取消修改", io.uiStates.last().secondaryLabel)
        assertEquals("沃尔玛", memory.unfinishedName())
        val beforeConfirmLocation = io.said.size
        session.onBd(LatLng(39.903, 116.403), 8f)
        assertEquals(beforeConfirmLocation, io.said.size)
        assertEquals(null, session.look())
        session.onHeard("对")

        assertFalse(io.uiStates.last().changeDestinationActive)
        assertEquals("改目的地", io.uiStates.last().changeDestinationLabel)
        assertTrue(session.look()!!.line.contains("右转"))
        assertTrue(io.said.last().contains("已改去肯德基"))
        assertEquals("肯德基", memory.unfinishedName())
        assertTrue(oldLook.place == "沃尔玛")
        assertEquals(1, io.navStartedCalls)
    }

    @Test
    fun spokenDestinationChange_cancelRestoresOldRouteAndProgress() {
        val io = FakeIo()
        val memory = MapMemory()
        val session = walking(io, memory)
        val before = session.look()!!

        session.onHeard("改目的地")
        assertTrue(io.uiStates.last().changeDestinationActive)
        assertTrue(io.said.last().contains("先暂停这条路线"))
        assertEquals(null, session.look())

        session.cancelDestinationChange()
        assertFalse(io.uiStates.last().changeDestinationActive)
        assertEquals(before, session.look())
        assertTrue(io.said.last().contains("已取消修改"))
        assertEquals("改目的地", io.uiStates.last().changeDestinationLabel)
        assertEquals("沃尔玛", memory.unfinishedName())
        assertEquals(1, io.navStartedCalls)
    }

    @Test
    fun destinationChangeCancel_restoresWaitingAtCrossingState() {
        val io = FakeIo()
        io.crossing = true
        val session = walking(io)
        session.onBd(LatLng(39.9, 116.4), 8f)
        assertEquals(TravelMode.WAIT, session.travelMode)

        session.changeDestination()
        session.cancelDestinationChange()

        assertEquals(TravelMode.WAIT, session.travelMode)
        assertFalse(io.uiStates.last().changeDestinationActive)
        assertTrue(session.look() != null)
    }

    @Test
    fun acceptingChangedRouteAfterMoving_replansFromCurrentLocation_first() {
        val io = FakeIo()
        io.places = listOf(Place("肯德基", "中山路 9 号", LatLng(39.93, 116.43)))
        val session = walking(io)
        val routes = ArrayList<(RouteOutcome) -> Unit>()
        io.routeResponder = { _, _, done -> routes += done }

        session.changeDestination()
        session.submitDestination("改去肯德基")
        routes[0](RouteOutcome.Ok(routeFrom(LatLng(39.9, 116.4), "右转")))
        assertTrue(io.uiStates.last().changeDestinationActive)

        val moved = LatLng(39.902, 116.402)
        session.onBd(moved, 8f)
        session.onHeard("对")
        assertEquals(2, routes.size)
        assertTrue(io.uiStates.last().changeDestinationActive)
        assertEquals(null, session.look())

        routes[1](RouteOutcome.Ok(routeFrom(moved, "右转")))
        assertTrue(io.uiStates.last().changeDestinationActive)
        session.onHeard("走吧")
        assertFalse(io.uiStates.last().changeDestinationActive)
        assertTrue(session.look()!!.line.contains("右转"))
    }

    @Test
    fun destinationChange_ignoresLateSearchResponseFromSupersededRequest() {
        val io = FakeIo()
        val session = walking(io)
        val searches = ArrayList<(SearchOutcome) -> Unit>()
        val routes = ArrayList<(RouteOutcome) -> Unit>()
        io.searchResponder = { _, _, done -> searches += done }
        io.routeResponder = { from, _, done ->
            routes += done
            assertTrue(Geo.meters(from, LatLng(39.904, 116.404)) < 2.0)
        }

        session.changeDestination()
        session.onBd(LatLng(39.904, 116.404), 8f)
        session.submitDestination("去肯德基")
        session.submitDestination("去麦当劳")
        assertEquals(2, searches.size)

        searches[0](SearchOutcome.Found(
            listOf(Place("肯德基旧响应", "旧地址", LatLng(39.93, 116.43)))
        ))
        assertEquals(0, routes.size)
        searches[1](SearchOutcome.Found(
            listOf(Place("麦当劳", "新地址", LatLng(39.94, 116.44)))
        ))
        assertEquals(1, routes.size)

        routes[0](RouteOutcome.Ok(routeFrom(LatLng(39.904, 116.404), "右转")))
        assertTrue(io.said.last().contains("改去麦当劳"))
        assertFalse(io.said.last().contains("肯德基旧响应"))
    }

    @Test
    fun typedDestinationDuringWalking_entersChangeModeAutomatically() {
        val io = FakeIo()
        val session = walking(io)

        session.submitDestination("我想去肯德基")

        assertTrue(io.uiStates.last().changeDestinationActive)
        assertTrue(io.uiStates.any { it.headline == "正在理解要去的地方" })
        assertTrue(io.uiStates.any { it.headline == "正在查找…" })
    }

    @Test
    fun spokenDestinationChangeWithNewPlace_entersFlow() {
        val io = FakeIo()
        io.places = listOf(Place("肯德基", "中山路 9 号", LatLng(39.93, 116.43)))
        val session = walking(io)

        session.onHeard("改去肯德基")

        assertTrue(io.uiStates.last().changeDestinationActive)
        assertTrue(io.said.last().contains("改去肯德基"))
        assertEquals("改用新路线", io.uiStates.last().primaryLabel)
    }

    @Test
    fun naturalCandidateSelection_acceptsSecond_withoutConfusingSecondHospital() {
        val io = FakeIo()
        io.places = listOf(
            Place("沃尔玛一店", "一号店", LatLng(39.91, 116.41)),
            Place("沃尔玛二店", "二号店", LatLng(39.92, 116.42))
        )
        val session = GuideSession(io, MapMemory())
        session.start(null, true, true)
        session.onBd(LatLng(39.9, 116.4), 8f)
        session.onHeard("能带我去沃尔玛吗")

        assertTrue(io.said.last().contains("第一个"))
        session.onHeard("第二个")
        assertTrue(io.said.last().contains("沃尔玛二店"))
    }

    @Test
    fun confirmationCorrection_usesTheNewPlace_andQuestionDoesNotDepart() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())
        session.onBd(LatLng(39.9, 116.4), 8f)
        session.start(null, true, true, initialDestination = "带我去沃尔玛")
        assertTrue(io.said.last().contains("沃尔玛"))

        session.onHeard("这个对吗")
        assertTrue(io.said.last().contains("我没听清"))
        assertEquals(1, io.routeCalls)

        io.places = listOf(Place("肯德基", "中山路 9 号", LatLng(39.93, 116.43)))
        session.onHeard("不是那家，我想去肯德基")
        assertTrue(io.said.last().contains("肯德基"))
        assertFalse(io.said.last().contains("带你去沃尔玛"))
    }

    @Test
    fun shortConfirmation_startsNavigation() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())
        session.onBd(LatLng(39.9, 116.4), 8f)
        session.start(null, true, true, initialDestination = "能带我去沃尔玛吗")

        session.onHeard("走吧")
        assertTrue(io.said.last().contains("全程"))
    }

    @Test
    fun failedSearch_recoversWithNaturalReplacement() {
        val io = FakeIo().apply { places = emptyList() }
        val session = GuideSession(io, MapMemory())
        session.onBd(LatLng(39.9, 116.4), 8f)
        session.start(null, true, true, initialDestination = "带我去沃尔玛")

        assertTrue(io.said.last().contains("没找到沃尔玛"))
        io.places = listOf(Place("肯德基", "中山路 9 号", LatLng(39.93, 116.43)))
        session.onHeard("能带我去肯德基吗")
        assertTrue(io.said.last().contains("肯德基"))
    }

    @Test
    fun searchServiceFailure_reportsReason_withoutNameMissFallback() {
        val io = FakeIo()
        io.searchResponder = { _, _, done ->
            done(SearchOutcome.Failed("地图服务尚未开通，请稍后再试"))
        }
        val session = GuideSession(io, MapMemory())
        session.start(null, true, true)
        session.onBd(LatLng(39.9, 116.4), 8f)

        repeat(3) {
            session.onHeard("沃尔玛")
            assertTrue(io.said.last().contains("地图服务尚未开通"))
            assertFalse(io.said.last().contains("没找到"))
            assertFalse(io.said.last().contains("更具体"))
        }

        assertEquals(3, io.searchCalls)
        assertFalse(io.said.last().contains("自由探索"))
        assertTrue(io.uiStates.last().showDestination)
    }

    @Test
    fun searchAndRouteStages_useDistinctHeadlines() {
        val io = FakeIo()
        val searches = ArrayList<(SearchOutcome) -> Unit>()
        val routes = ArrayList<(RouteOutcome) -> Unit>()
        io.searchResponder = { _, _, done -> searches += done }
        io.routeResponder = { _, _, done -> routes += done }
        val session = GuideSession(io, MapMemory())
        session.start(null, true, true)
        session.onBd(LatLng(39.9, 116.4), 8f)

        session.onHeard("沃尔玛")
        assertEquals("正在查找…", io.uiStates.last().headline)
        assertFalse(io.uiStates.any { it.headline == "正在算路线" })

        searches[0](SearchOutcome.Found(io.places))
        assertEquals("正在算路线", io.uiStates.last().headline)
        assertEquals(1, routes.size)
    }

    @Test
    fun noTranscription_candidateAndConfirm_reallyOfferInputFields() {
        val io = FakeIo()
        io.places = listOf(
            Place("沃尔玛一店", "一号店", LatLng(39.91, 116.41)),
            Place("沃尔玛二店", "二号店", LatLng(39.92, 116.42))
        )
        val session = GuideSession(io, MapMemory())
        session.start(null, true, false)
        session.onBd(LatLng(39.9, 116.4), 8f)
        session.submitDestination("能带我去沃尔玛吗")

        assertTrue(io.said.last().contains("输入新的地点"))
        assertTrue(io.uiStates.last().showDestination)

        session.chooseIndex(2)
        assertTrue(io.said.last().contains("输入新的地点"))
        assertTrue(io.uiStates.last().showDestination)
    }

    @Test
    fun navigationSpeechRequestsListeningBeforePlayback_andDoesNotStopIt() {
        val io = FakeIo()
        val session = walking(io)
        session.onSpeechFinished()
        io.listenCalls = 0
        io.stopListenCalls = 0
        io.events.clear()

        session.onSafety(Announcement("前方 3 米 有车", 1, Vibrate.SHORT, io.time))

        assertEquals(1, io.listenCalls)
        assertEquals(0, io.stopListenCalls)
        assertEquals(listOf("listen", "speak"), io.events)
        session.onSpeechFinished()
        assertEquals(1, io.listenCalls)
    }

    @Test
    fun explicitPauseBlocksSpeechAndFinishFromReopeningUntilResume() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())
        session.start(null, true, true)
        session.pause()
        io.listenCalls = 0

        session.repeatLast()
        session.onSpeechFinished()

        assertEquals(0, io.listenCalls)
        assertEquals(1, io.stopListenCalls)

        session.resume()
        assertEquals(1, io.listenCalls)
    }

    @Test
    fun newGuideSessionStartClearsPreviousExplicitPause() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())
        session.start(null, true, true)
        session.pause()
        session.abandon()
        io.listenCalls = 0

        session.start(null, true, true)

        assertEquals(1, io.listenCalls)
    }

    @Test
    fun wrongAnswer_asksAgain_withoutRestarting() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())
        session.start(null, true, true)
        session.onBd(LatLng(39.9, 116.4), 8f)
        session.onHeard("沃尔玛")
        session.onHeard("不对")
        assertTrue(io.said.last().contains("你想去哪里"))
    }

    @Test
    fun threeMisses_fallBackToFreeExplore() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())
        session.start(null, true, true)
        session.onListenFailed()
        session.onListenFailed()
        session.onListenFailed()
        assertTrue(io.said.last().contains("自由探索"))
    }

    @Test
    fun nearObstacle_interruptsAndSaysStop() {
        val io = FakeIo()
        val session = walking(io)
        session.onSafety(Announcement("前方 不到 1 米 有人", 1, Vibrate.LONG, io.time))
        assertTrue(io.said.last().contains("停一下"))
        assertTrue(io.interrupts.last())
    }

    @Test
    fun fiveMeterObstacle_isRoughAndDoesNotSayStop() {
        val io = FakeIo()
        val session = walking(io)
        session.onSpeechFinished()
        session.onSafety(Announcement("前方 3 米 有车", 1, Vibrate.SHORT, io.time))
        assertTrue(io.said.last().contains("3 米左右"))
        assertFalse(io.said.last().contains("停一下"))
    }

    @Test
    fun waitingAtLight_ignoresCars_butSpeaksTheLight() {
        val io = FakeIo()
        io.crossing = true
        val session = walking(io)
        session.onBd(LatLng(39.9, 116.4), 8f)
        session.onSpeechFinished()
        assertTrue(io.said.last().contains("路线提示"))
        assertTrue(io.said.last().contains("自行确认"))
        assertFalse(io.said.last().contains("前方是斑马线"))
        val before = io.said.size
        session.onSafety(Announcement("前方 3 米 有车", 1, Vibrate.SHORT, io.time))
        assertEquals(before, io.said.size)
        session.onSafety(Announcement("红灯，停", 2, Vibrate.DOUBLE, io.time))
        assertTrue(io.said.last().contains("红灯"))
    }

    @Test
    fun offRouteForEightSeconds_reroutesOnce() {
        val io = FakeIo()
        val session = walking(io)
        val start = LatLng(39.9, 116.4)
        session.onBd(start, 8f)
        io.time += 1_000
        session.onBd(LatLng(start.lat + 0.0005, start.lng), 8f)
        io.time += 9_000
        session.onBd(LatLng(start.lat + 0.0005, start.lng), 8f)
        assertTrue(io.said.any { it.contains("走偏了") })
    }

    @Test
    fun rerouteFailure_suspendsOldDirections_andContinueStartsNewRequest() {
        val io = FakeIo()
        val session = walking(io)
        val reroutes = ArrayList<(RouteOutcome) -> Unit>()
        io.routeResponder = { _, _, done -> reroutes += done }

        val offRoute = deviate(io, session)
        assertEquals(1, reroutes.size)
        assertTrue(io.said.last().contains("旧路线提醒已暂停"))
        assertEquals(null, session.look())
        assertEquals("重新计算", io.uiStates.last().primaryLabel)

        reroutes[0](RouteOutcome.Failed("服务超时"))
        assertTrue(io.said.last().contains("服务超时"))
        assertTrue(io.said.last().contains("说继续重试"))
        assertEquals("重试路线", io.uiStates.last().primaryLabel)

        val beforeRetry = io.said.size
        session.onHeard("继续走")
        assertEquals(2, reroutes.size)
        assertTrue(io.said.last().contains("正在重新算路线"))
        assertEquals(null, session.look())
        assertFalse(io.said.drop(beforeRetry).any { it.contains("左转") })
        assertFalse(io.said.drop(beforeRetry).any { it.contains("直行") })
        assertEquals("重新计算", io.uiStates.last().primaryLabel)

        reroutes[1](RouteOutcome.Ok(routeFrom(offRoute, "右转")))
        assertTrue(io.said.last().contains("右转"))
        assertTrue(session.look()!!.line.contains("右转"))
    }

    @Test
    fun offlineReroute_staysSuspended_untilRetrySucceeds_andNearObstacleStillStops() {
        val io = FakeIo()
        val session = walking(io)
        io.network = false

        val offRoute = deviate(io, session)
        assertEquals(1, io.routeCalls)
        assertTrue(io.said.last().contains("没网了"))
        assertTrue(io.said.last().contains("旧路线提醒已暂停"))

        session.onHeard("继续走")
        assertEquals(1, io.routeCalls)
        assertTrue(io.said.last().contains("联网后说继续"))

        session.onSafety(
            Announcement(
                "前方 2 米 有人", 1, Vibrate.LONG, io.time,
                eventId = "obstacle:person", severity = Severity.EMERGENCY, band = Band.NEAR
            )
        )
        assertTrue(io.said.last().startsWith("停一下"))
        session.onSpeechFinished()

        io.network = true
        io.routeResponder = { _, _, done ->
            done(RouteOutcome.Ok(routeFrom(offRoute, "右转")))
        }
        session.onNetwork(true)
        assertEquals("重试路线", io.uiStates.last().primaryLabel)
        session.primaryAction()
        assertEquals(2, io.routeCalls)
        assertTrue(io.said.last().contains("右转"))
    }

    @Test
    fun overlappingReroutes_ignoreLateSuccessFromTheSupersededRequest() {
        val io = FakeIo()
        val session = walking(io)
        val reroutes = ArrayList<(RouteOutcome) -> Unit>()
        io.routeResponder = { _, _, done -> reroutes += done }

        val offRoute = deviate(io, session)
        session.onHeard("重试路线")
        assertEquals(2, reroutes.size)

        reroutes[1](RouteOutcome.Ok(routeFrom(offRoute, "右转")))
        val acceptedLine = session.look()!!.line
        assertTrue(acceptedLine.contains("右转"))

        val beforeLateCallback = io.said.size
        reroutes[0](RouteOutcome.Ok(routeFrom(offRoute, "左转")))
        assertEquals(acceptedLine, session.look()!!.line)
        assertFalse(io.said.drop(beforeLateCallback).any { it.contains("左转") })
    }

    @Test
    fun newObstacle_cutsTheSentenceAlreadySpeaking() {
        val io = FakeIo()
        val session = walking(io)
        session.onSpeechFinished()
        session.onSafety(Announcement("前方 3 米 有椅子", 1, Vibrate.SHORT, io.time))
        io.time += 2500
        session.onSafety(Announcement("前方 2 米 有人", 1, Vibrate.LONG, io.time))
        assertTrue(io.interrupts.last())
        assertTrue(io.said.last().contains("人"))
        assertEquals(1, io.said.count { it.contains("人") })
    }

    @Test
    fun waitingAtLight_nearObstacleStillSpeaks_andLightFollows() {
        val io = FakeIo()
        io.crossing = true
        val session = walking(io)
        session.onBd(LatLng(39.9, 116.4), 8f)          // 进入 WAIT
        session.onSpeechFinished()
        assertEquals(TravelMode.WAIT, session.travelMode)

        // P0-2：等红灯时 2 米内有障碍，必须报（原来是全丢）
        session.onSafety(
            Announcement(
                "前方 2 米 有人", 1, Vibrate.LONG, io.time,
                eventId = "obstacle:person", severity = Severity.EMERGENCY, band = Band.NEAR
            )
        )
        assertTrue(io.said.last().contains("人"))
        assertTrue(io.said.last().contains("停一下"))

        // 红灯随后仍然要报出来（等这句紧急话念完）
        session.onSafety(
            Announcement(
                "看到红灯，先停", 2, Vibrate.DOUBLE, io.time + 300,
                eventId = "light:RED", severity = Severity.CRITICAL, band = Band.NONE
            )
        )
        session.onSpeechFinished()
        assertTrue(io.said.last().contains("红灯"))
    }

    @Test
    fun stopWord_comesFirst() {
        val io = FakeIo()
        val session = walking(io)
        session.onSafety(
            Announcement(
                "前方 不到 1 米 有人", 1, Vibrate.LONG, io.time,
                eventId = "obstacle:person", severity = Severity.EMERGENCY, band = Band.NEAR
            )
        )
        assertTrue(io.said.last().startsWith("停一下"))
    }

    @Test
    fun light_neverCutsEmergency_butEmergencyCutsLight() {
        val io = FakeIo()
        val session = walking(io)
        session.onSpeechFinished()

        // 灯先念
        session.onSafety(
            Announcement(
                "看到绿灯，先确认是面前的人行灯", 2, Vibrate.SHORT, io.time,
                eventId = "light:GREEN", severity = Severity.NOTICE, band = Band.NONE
            )
        )
        val beforeEmergency = io.said.size
        session.onSafety(
            Announcement(
                "前方 1 米 有人", 1, Vibrate.LONG, io.time + 100,
                eventId = "obstacle:person", severity = Severity.EMERGENCY, band = Band.NEAR
            )
        )
        assertTrue(io.interrupts.last())                       // 紧急截断灯
        assertTrue(io.said.size > beforeEmergency)

        // 反过来：紧急在念，灯不能截断它（只能说不了，进队列）
        val before = io.said.size
        session.onSafety(
            Announcement(
                "看到红灯，先停", 2, Vibrate.DOUBLE, io.time + 200,
                eventId = "light:RED", severity = Severity.CRITICAL, band = Band.NONE
            )
        )
        assertEquals(before, io.said.size)
        assertTrue(io.said.last().contains("人"))
    }

    @Test
    fun greenLight_doesNotAutoCross_userMustSayContinue() {
        val io = FakeIo()
        io.crossing = true
        val session = walking(io)
        session.onBd(LatLng(39.9, 116.4), 8f)
        assertEquals(TravelMode.WAIT, session.travelMode)

        session.onSafety(
            Announcement(
                "看到绿灯，先确认是面前的人行灯", 2, Vibrate.SHORT, io.time,
                eventId = "light:GREEN", severity = Severity.NOTICE, band = Band.NONE
            )
        )
        assertEquals(TravelMode.WAIT, session.travelMode)   // P0-1：绿灯不自动放行

        session.onHeard("继续走")
        assertEquals(TravelMode.CROSS, session.travelMode)  // 用户确认才过街
    }

    @Test
    fun visionMissing_neverSaysProtectionIsOn() {
        val io = FakeIo()
        val session = GuideSession(io, MapMemory())
        session.start("模型没装好，障碍检测开不了", false, false)
        assertTrue(io.said.last().contains("用盲杖探路"))
        assertFalse(io.said.last().contains("照常报"))
    }

    @Test
    fun expiredQueuedEmergency_isDropped() {
        val io = FakeIo()
        val session = walking(io)
        session.onSafety(
            Announcement(
                "前方 1 米 有人", 1, Vibrate.LONG, io.time,
                eventId = "obstacle:person", severity = Severity.EMERGENCY, band = Band.NEAR,
                validUntilMs = io.time + 1_000
            )
        )
        val firstCount = io.said.size
        // 第二件紧急事排队，但 2 秒后才轮到它，已经过期
        session.onSafety(
            Announcement(
                "左前方 1 米 有车", 1, Vibrate.LONG, io.time,
                eventId = "obstacle:car", severity = Severity.EMERGENCY, band = Band.NEAR,
                validUntilMs = io.time + 1_000
            )
        )
        io.time += 2_000
        session.onSpeechFinished()
        assertEquals(firstCount, io.said.size)
    }

    private fun walking(io: FakeIo, memory: GuideMemory = MapMemory()): GuideSession {
        val session = GuideSession(io, memory)
        session.start(null, true, true)
        session.onBd(LatLng(39.9, 116.4), 8f)
        session.onHeard("沃尔玛")
        session.onHeard("对")
        return session
    }

    private fun deviate(io: FakeIo, session: GuideSession): LatLng {
        val start = LatLng(39.9, 116.4)
        val offRoute = LatLng(start.lat + 0.0005, start.lng)
        session.onBd(start, 8f)
        io.time += 1_000
        session.onBd(offRoute, 8f)
        io.time += 9_000
        session.onBd(offRoute, 8f)
        return offRoute
    }

    private fun routeFrom(start: LatLng, instruction: String): WalkingRoute {
        val end = LatLng(start.lat, start.lng + 0.01)
        val step = RouteStep(
            instruction = "走600米，然后$instruction",
            distanceM = 600,
            start = start,
            end = end,
            path = listOf(start, end)
        )
        return WalkingRoute(600, 9 * 60, listOf(step), end)
    }
}

private class MapMemory : GuideMemory {
    private val favorites = HashMap<String, Place>()
    private var trip: Place? = null
    override fun getFavorite(alias: String): Place? = favorites[alias]
    override fun putFavorite(alias: String, place: Place) { favorites[alias] = place }
    override fun getUnfinished(): Place? = trip
    override fun setUnfinished(place: Place?) { trip = place }
    fun unfinishedName(): String? = trip?.name
}

private class FakeIo : GuideIo {
    val said = ArrayList<String>()
    val interrupts = ArrayList<Boolean>()
    var time = 10_000L
    var network = true
    var crossing = false
    var places = listOf(Place("沃尔玛", "中山路 1 号", LatLng(39.91, 116.41)))
    var scripted: Dest? = null
    var understandCalls = 0
    var heardWgs: LatLng? = null
    var routeCalls = 0
    var searchCalls: Int = 0
    var searchResponder: ((String, LatLng, (SearchOutcome) -> Unit) -> Unit)? = null
    var routeResponder: ((LatLng, LatLng, (RouteOutcome) -> Unit) -> Unit)? = null
    val uiStates = ArrayList<GuideUi>()
    var listenCalls = 0
    var navStartedCalls = 0
    var stopListenCalls = 0
    val events = ArrayList<String>()

    override fun understand(utterance: String, wgs: LatLng?, bd: LatLng?, done: (Dest) -> Unit) {
        understandCalls++
        heardWgs = wgs
        done(scripted ?: Heard.destinationOf(utterance))
    }

    override fun speak(text: String, vibrate: Vibrate, interrupt: Boolean) {
        events += "speak"
        said += text
        interrupts += interrupt
    }

    override fun listen() {
        listenCalls++
        events += "listen"
    }

    override fun stopListen() {
        stopListenCalls++
        events += "stopListen"
    }
    override fun hasNetwork(): Boolean = network
    override fun now(): Long = time

    override fun search(query: String, near: LatLng, done: (SearchOutcome) -> Unit) {
        searchCalls++
        val responder = searchResponder
        if (responder != null) {
            responder(query, near, done)
            return
        }
        done(if (places.isEmpty()) SearchOutcome.NotFound else SearchOutcome.Found(places))
    }

    override fun route(from: LatLng, to: LatLng, done: (RouteOutcome) -> Unit) {
        routeCalls++
        val responder = routeResponder
        if (responder != null) {
            responder(from, to, done)
            return
        }
        val end = if (crossing) LatLng(from.lat + 0.0003, from.lng) else LatLng(from.lat, from.lng + 0.01)
        val step = RouteStep(
            instruction = if (crossing) "过马路" else "走800米，然后左转",
            distanceM = if (crossing) 40 else 800,
            start = from,
            end = end,
            path = listOf(from, end),
            crossing = crossing
        )
        val meters = if (crossing) 40 else 1200
        done(RouteOutcome.Ok(WalkingRoute(meters, 18 * 60, listOf(step), end)))
    }

    override fun onUi(state: GuideUi) {
        uiStates += state
    }

    override fun onNavStarted() {
        navStartedCalls++
    }

    override fun schedule(delayMs: Long, block: () -> Unit) = Unit
    override fun finish() = Unit
}
