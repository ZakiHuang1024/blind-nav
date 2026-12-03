package nav.blind.guide

import nav.blind.audio.SpeechPriority
import nav.blind.decision.Announcement
import nav.blind.decision.Band
import nav.blind.decision.Severity
import nav.blind.decision.Vibrate

/**
 * v0.2 导航会话。DecisionEngine 仍只负责障碍和红绿灯，这里决定路线什么时候能插嘴。
 * 所有方法都在同一条线程上调用（界面主线程，或测试线程）。
 */
class GuideSession(
    private val io: GuideIo,
    private val memory: GuideMemory
) {
    private enum class Phase {
        IDLE, ASK_RESUME, ASK_DEST, CHANGE_DEST, BIND, CHOOSE, ROUTING, CONFIRM,
        WALKING, CONFIRM_END, FREE, TAIL
    }

    private enum class RouteState {
        ACTIVE, REROUTING, SUSPENDED
    }

    /**
     * 播报等级。数字越小越急：
     * EMERGENCY 只给 2 米内障碍和长震动；SAFETY 是灯；PROMPT 是问答；ROUTE 是路线；NOTICE 是提示。
     * 仲裁规则：只有严格更急的才截断（P0-3），同级排队。
     */
    private enum class Level(val rank: Int) {
        EMERGENCY(0), SAFETY(1), PROMPT(2), ROUTE(3), NOTICE(4)
    }

    private data class Pending(
        val text: String,
        val vibrate: Vibrate,
        val level: Level,
        val route: Boolean,
        val validUntilMs: Long = Long.MAX_VALUE
    )

    private data class DestinationChangeBackup(
        val place: Place,
        val route: WalkingRoute,
        val tracker: RouteTracker,
        val pendingPlace: Place?,
        val pendingRoute: WalkingRoute?,
        val travel: TravelMode,
        val routePaused: Boolean,
        val crossingStepIndex: Int,
        val lastRouteLine: String?
    )

    /** 会话等级 → 音频总线等级。两边顺序必须一致，AudioBus 单测里也钉了这一点。 */
    private fun priorityOf(level: Level): SpeechPriority = when (level) {
        Level.EMERGENCY -> SpeechPriority.EMERGENCY
        Level.SAFETY -> SpeechPriority.SAFETY
        Level.PROMPT -> SpeechPriority.DIALOG
        Level.ROUTE -> SpeechPriority.ROUTE
        Level.NOTICE -> SpeechPriority.NOTICE
    }

    private var phase = Phase.IDLE
    private var micOk = false
    private var locationOk = false
    private var listeningPaused = false

    private var lastBd: LatLng? = null
    private var lastWgs: LatLng? = null
    private var heldQuery: String? = null
    private var resumePlace: Place? = null
    private var pendingAlias: String? = null
    private var pendingPlace: Place? = null
    private var pendingRoute: WalkingRoute? = null
    private var candidates: List<Place> = emptyList()
    private var dest: Place? = null
    private var route: WalkingRoute? = null
    private var tracker: RouteTracker? = null
    private var destinationChangeActive = false
    private var destinationChangeBackup: DestinationChangeBackup? = null
    private var travel = TravelMode.WALK
    private var routePaused = false
    private var routeState = RouteState.ACTIVE
    private var deviationCount = 0
    private var onPathSince = 0L

    private var misses = 0
    private var retries = 0
    private var walkUnclear = false
    private var offlineSaid = false
    private var gpsWeakSaid = false
    private var batterySaid = false
    private var cameraBlocked = false
    private var blockSaid = false
    private var requestToken = 0
    private var understandToken = 0
    private var preferNearest = false
    private var tailToken = 0

    private var speaking = false
    private var speakingLevel = Level.NOTICE
    private var speakingRoute = false
    private var pending: Pending? = null
    private var lastSpoken = ""
    private var lastSpokenAt = 0L
    private var lastRouteLine: String? = null
    private var uiHeadline = "盲人导航"
    private var nextPromptLead: String? = null

    /** 视觉是不是真的开着。没开就不能说“障碍和红绿灯照常报”（P0-4）。 */
    private var visionOk = true

    /** 当前正在过的那一段（P0-1）。-1 表示还没绑定。 */
    private var crossingStepIndex = -1

    private var audioUnavailableSaid = false
    private var lastProtectionSaid = ""

    fun start(
        visionProblem: String?,
        locationOk: Boolean,
        micOk: Boolean,
        micProblem: String? = null,
        initialDestination: String? = null
    ) {
        if (phase != Phase.IDLE && phase != Phase.TAIL) return
        resetRuntime()
        val requestedDestination = initialDestination?.trim().orEmpty()
        val hasInitialDestination = requestedDestination.isNotEmpty()
        this.locationOk = locationOk
        this.micOk = micOk
        listeningPaused = false
        visionOk = visionProblem == null
        val networkOk = io.hasNetwork()
        if (!networkOk) offlineSaid = true
        val startupLead = listOfNotNull(
            visionProblem,
            micProblem.takeIf { !micOk }
        ).distinct().joinToString("。")

        val fatal = ArrayList<String>()
        if (visionProblem != null) fatal += visionProblem
        if (!locationOk) fatal += "没给定位权限，路线算不了"
        if (!networkOk) fatal += "没联网，路线算不了"
        if (!locationOk || !networkOk) {
            phase = Phase.FREE
            val fallback = if (hasInitialDestination) {
                "恢复后，在输入框重新提交目的地。先用自由探索模式走，${visionTail()}"
            } else {
                "先用自由探索模式走，${visionTail()}"
            }
            prompt(
                fatal.joinToString("。") + "。$fallback",
                Vibrate.SHORT
            )
            return
        }

        if (hasInitialDestination) {
            phase = Phase.ASK_DEST
            nextPromptLead = startupLead.takeIf { it.isNotBlank() }
            handleDest(requestedDestination)
            return
        }

        val last = memory.getUnfinished()
        if (last != null) {
            phase = Phase.ASK_RESUME
            val lead = if (startupLead.isBlank()) "" else "$startupLead。"
            val question = if (canSpeakInput()) {
                "上次去${last.name}还没到。要接着走吗？说继续，或者直接告诉我新的地方"
            } else {
                "上次去${last.name}还没到。要继续就点继续；换地方就点换个地方"
            }
            prompt(lead + question, Vibrate.SHORT)
        } else {
            val lead = if (startupLead.isBlank()) "" else "$startupLead。"
            askDest(lead, Vibrate.SHORT)
        }
    }

    fun abandon() {
        tailToken++
        requestToken++
        understandToken++
        phase = Phase.IDLE
        destinationChangeActive = false
        destinationChangeBackup = null
        speaking = false
        pending = null
        listeningPaused = true
        io.stopListen()
    }

    fun onHeard(text: String) {
        io.log("heard $text phase=$phase")
        if (phase == Phase.WALKING && routeState != RouteState.ACTIVE &&
            Heard.normalize(text).contains("重试")
        ) {
            retryRoute()
            return
        }
        val cmd = Heard.commandOf(text)
        if (destinationChangeActive && Heard.isCancelDestinationChange(text)) {
            cancelDestinationChange()
            return
        }
        if (phase == Phase.ROUTING || phase == Phase.TAIL || phase == Phase.IDLE) return
        if (cmd == Command.END && phase != Phase.CONFIRM_END) {
            askEnd()
            return
        }
        when (phase) {
            Phase.ASK_RESUME -> handleResume(text)
            Phase.CONFIRM -> handleConfirm(text)
            Phase.CHOOSE -> handleChoice(text)
            Phase.CONFIRM_END -> handleEnd(text)
            Phase.CHANGE_DEST -> {
                if (cmd != null && cmd != Command.END) {
                    prompt("现在正在改目的地。请说新地点，或者点取消修改")
                } else {
                    handleDest(text)
                }
            }
            Phase.ASK_DEST, Phase.BIND -> {
                if (cmd != null && cmd != Command.END &&
                    Heard.destinationRequestOf(text) == null
                ) {
                    prompt("还没开始走")
                } else {
                    handleDest(text)
                }
            }
            Phase.WALKING, Phase.FREE -> {
                val requested = if (phase == Phase.WALKING) {
                    Heard.destinationRequestOf(text)
                } else {
                    null
                }
                if (requested != null) {
                    if (startDestinationChange(announce = false)) handleDest(text)
                } else if (cmd != null) {
                    handleCommand(cmd)
                } else {
                    handleFreeText(text)
                }
            }
            else -> Unit
        }
    }

    fun onListenFailed() {
        if (phase == Phase.ROUTING || phase == Phase.TAIL || phase == Phase.IDLE) return
        if (phase == Phase.WALKING || phase == Phase.FREE) {
            if (canListen()) io.listen()
            return
        }
        misses++
        if ((phase == Phase.ASK_DEST || phase == Phase.CHANGE_DEST ||
                phase == Phase.BIND) && misses >= 3
        ) {
            if (destinationChangeActive) {
                cancelDestinationChange("刚才没听清目的地。这次修改已取消，继续原路线")
            } else {
                enterFree("先用自由探索模式走，${visionTail()}")
            }
            return
        }
        if (retries >= 1 && phase != Phase.ASK_DEST &&
            phase != Phase.CHANGE_DEST && phase != Phase.BIND
        ) {
            if (phase == Phase.CONFIRM_END) backFromEnd() else askDest()
            return
        }
        if (phase != Phase.ASK_DEST && phase != Phase.CHANGE_DEST && phase != Phase.BIND) {
            retries++
        }
        prompt("没听清，再说一遍")
    }

    fun onLocation(wgsLat: Double, wgsLng: Double, accuracyM: Float) {
        lastWgs = LatLng(wgsLat, wgsLng)
        onBd(Coord.wgs84ToBd09(wgsLat, wgsLng), accuracyM)
    }

    internal fun onBd(bd: LatLng, accuracyM: Float) {
        lastBd = bd
        if (accuracyM > 40f && !gpsWeakSaid && (phase == Phase.WALKING || phase == Phase.FREE)) {
            gpsWeakSaid = true
            prompt("定位不太准，请停下来确认位置，${if (visionOk) "障碍照常报" else "障碍检测没开，用盲杖探路"}")
        }
        val query = heldQuery
        if (query != null && accuracyM <= 80f) {
            heldQuery = null
            resolve(query, pendingAlias, preferNearest)
            return
        }
        val resume = resumePlace
        if (resume != null && phase == Phase.ASK_RESUME && accuracyM <= 80f) {
            resumePlace = null
            beginRoute(resume, bd, null)
            return
        }
        if (accuracyM > 40f || phase != Phase.WALKING || routePaused ||
            routeState != RouteState.ACTIVE
        ) {
            return
        }
        val t = tracker ?: return
        val quiet = !speaking && pending == null && io.now() - lastSpokenAt >= 10_000L
        val cues = t.onFix(bd, io.now(), accuracyM, travel, quiet)
        if (cues.any { it is RouteCue.Deviated }) onPathSince = 0L
        else {
            if (onPathSince == 0L) onPathSince = io.now()
            else if (io.now() - onPathSince >= 30_000L) deviationCount = 0
        }
        handleCues(cues)
    }

    fun onSafety(announcement: Announcement) {
        if (phase == Phase.IDLE || cameraBlocked) return
        val emergency = announcement.severity == Severity.EMERGENCY ||
            announcement.band == Band.NEAR ||
            announcement.vibrate == Vibrate.LONG
        // P0-2：等灯/过街时只压非紧急的远障碍，2 米内和长震动必须放行（原来是全丢）
        if (phase == Phase.WALKING && travel != TravelMode.WALK && !emergency &&
            announcement.priority != 2
        ) {
            return
        }
        var text = SpeechText.soften(announcement.text)
        // P0-3：紧急句停止词前置，先喊“停一下”再报是什么
        if (emergency && !text.startsWith("停一下")) text = "停一下，$text"
        val level = when {
            emergency -> Level.EMERGENCY
            // 红绿灯一律按安全信息处理，哪怕绿灯只是提示
            announcement.priority == 2 || announcement.severity == Severity.CRITICAL -> Level.SAFETY
            else -> Level.NOTICE
        }
        offer(text, announcement.vibrate, level, route = false, validUntilMs = announcement.validUntilMs)
    }

    /**
     * 保护状态变了（P0-4）。这里只管话术开关和状态标记，
     * 降级/恢复的播报由服务层做一次，免得界面和会话各念一遍。
     */
    fun onProtection(state: String, active: Boolean) {
        if (active) {
            lastProtectionSaid = ""
        } else {
            lastProtectionSaid = state
        }
        visionOk = active
        io.log("protection state=$state active=$active")
    }

    /** 语音播报失败（P0-4）。只说一次，别每帧念。 */
    fun onAudioUnavailable(message: String) {
        if (audioUnavailableSaid) return
        audioUnavailableSaid = true
        prompt("${message}。以后只听震动，慢一点走")
    }

    /** 给测试看的当前出行状态（P0-1 过街确认）。 */
    internal val travelMode: TravelMode get() = travel

    fun onCameraBlocked(blocked: Boolean) {
        if (blocked) {
            cameraBlocked = true
            if (!blockSaid && phase != Phase.IDLE) {
                blockSaid = true
                prompt("相机被挡住了，检查一下挂袋", Vibrate.SHORT)
            }
        } else if (cameraBlocked) {
            cameraBlocked = false
            blockSaid = false
            if (phase != Phase.IDLE) prompt("相机好了")
        }
    }

    fun onBattery(percent: Int) {
        if (!batterySaid && percent in 0..19 && phase != Phase.IDLE) {
            batterySaid = true
            prompt("电量低了，还有百分之$percent")
        }
    }

    fun onNetwork(online: Boolean) {
        if (online) {
            val wasOffline = offlineSaid
            offlineSaid = false
            if (wasOffline && destinationChangeActive) {
                prompt("有网了。${destinationChangeNetworkHint()}")
            } else if (wasOffline && locationOk &&
                (phase == Phase.FREE || phase == Phase.ASK_DEST)
            ) {
                if (micOk) {
                    askDest("有网了。", Vibrate.NONE)
                } else {
                    phase = Phase.ASK_DEST
                    prompt("有网了。请输入地名，或者点常用地点")
                }
            } else if (wasOffline && phase == Phase.WALKING &&
                routeState != RouteState.ACTIVE
            ) {
                prompt("有网了，刚才的路线还没有恢复。${retryInstruction()}")
            }
            return
        }
        val firstNotice = !offlineSaid
        offlineSaid = true
        if (destinationChangeActive) {
            requestToken++
            if (phase == Phase.ROUTING) phase = destinationEntryPhase()
            if (firstNotice) {
                prompt(
                    "没网了。新目的地还没启用，原路线保持暂停。" +
                        destinationChangeNetworkHint()
                )
            }
        } else if (phase == Phase.WALKING && route != null &&
            routeState != RouteState.ACTIVE
        ) {
            requestToken++
            suspendRoute(
                if (firstNotice) {
                    "没网了，旧路线提醒已暂停。联网后${retryInstruction()}"
                } else {
                    null
                }
            )
        } else if (phase == Phase.WALKING && route != null && firstNotice) {
            prompt("没网了，先按刚才的路线走，偏了也先不重算。${visionTail()}")
        } else if (phase != Phase.IDLE && firstNotice) {
            phase = Phase.FREE
            prompt("没网了，先按自由探索走，${visionTail()}")
        }
    }

    fun onSpeechFinished() {
        speaking = false
        speakingLevel = Level.NOTICE
        speakingRoute = false
        val next = pending
        pending = null
        if (next != null && next.validUntilMs > io.now()) {
            say(next, interrupt = false)
            return
        }
        // 麦克风是否恢复由 VoiceEngine 根据 continuous 和用户闭麦意愿决定。
    }

    /** 用户显式闭麦。之后的播报仍可继续，但在 resume 前不会再申请开麦。 */
    fun pause() {
        listeningPaused = true
        io.stopListen()
    }

    /** 用户显式恢复收音。 */
    fun resume() {
        listeningPaused = false
        if (canListen()) io.listen()
    }

    /** 用户从纯文字模式明确开启麦克风。新会话是否可用仍由下一次 start 决定。 */
    fun enableMicrophone() {
        micOk = true
        resume()
    }

    /** 立刻停掉正在说的，也不把排队的旧句子补上。 */
    fun silence() {
        pending = null
        speaking = false
        speakingLevel = Level.NOTICE
        speakingRoute = false
        io.silencePlayback()
        if (canListen()) io.listen()
    }

    /**
     * 用户插话打断了播报。只把“正在说”清掉，不重新开麦——
     * 开麦时机归 VoiceEngine 的停止守卫管，这里再抢一次会把 TTS 尾音当成人说话。
     */
    fun onInterrupted() {
        pending = null
        speaking = false
        speakingLevel = Level.NOTICE
        speakingRoute = false
    }

    fun repeatLast() {
        val line = lastSpoken.ifBlank { lastRouteLine ?: "" }
        if (line.isBlank()) prompt("还没有可以重复的话") else prompt(line)
    }

    fun submitDestination(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) {
            prompt(
                if (canSpeakInput()) "说个具体地名，或者点一个常用地点"
                else "请输入具体地名，或者点一个常用地点"
            )
            return
        }
        if (phase == Phase.WALKING && !destinationChangeActive) {
            if (!startDestinationChange(announce = false)) return
        }
        handleDest(text)
    }

    /** 从正在导航的原路线进入明确的改目的地状态。 */
    fun changeDestination() {
        startDestinationChange(announce = true)
    }

    /** 取消修改并恢复修改前的路线、进度和暂停状态。 */
    fun cancelDestinationChange() {
        cancelDestinationChange(null)
    }

    fun primaryAction() {
        when (phase) {
            Phase.ASK_RESUME -> onHeard("继续")
            Phase.CONFIRM -> onHeard("对")
            Phase.CONFIRM_END -> onHeard("确定")
            Phase.CHANGE_DEST -> cancelDestinationChange()
            Phase.CHOOSE -> if (destinationChangeActive) cancelDestinationChange()
            Phase.ROUTING -> if (destinationChangeActive) cancelDestinationChange()
            Phase.WALKING -> if (routeState != RouteState.ACTIVE) retryRoute()
            else -> Unit
        }
    }

    fun secondaryAction() {
        when (phase) {
            Phase.ASK_RESUME -> if (canSpeakInput()) onHeard("重新说") else askDest()
            Phase.CHANGE_DEST -> cancelDestinationChange()
            Phase.CHOOSE -> if (destinationChangeActive) cancelDestinationChange() else {
                onHeard("结束导航")
            }
            Phase.ROUTING -> if (destinationChangeActive) cancelDestinationChange() else {
                onHeard("结束导航")
            }
            Phase.CONFIRM -> if (destinationChangeActive) cancelDestinationChange() else {
                onHeard("换一个")
            }
            Phase.CONFIRM_END -> onHeard("不")
            else -> onHeard("结束导航")
        }
    }

    fun chooseIndex(index: Int) {
        if (phase != Phase.CHOOSE) return
        onHeard(if (index == 1) "一" else "二")
    }

    private fun destinationEntryPhase(): Phase =
        if (destinationChangeActive) Phase.CHANGE_DEST else Phase.ASK_DEST

    private fun startDestinationChange(announce: Boolean): Boolean {
        if (destinationChangeActive) return true
        val oldPlace = dest
        val oldRoute = route
        val oldTracker = tracker
        if (phase != Phase.WALKING || routeState != RouteState.ACTIVE ||
            oldPlace == null || oldRoute == null || oldTracker == null
        ) {
            prompt("当前路线还没恢复，暂时不能改目的地")
            return false
        }
        requestToken++
        understandToken++
        destinationChangeBackup = DestinationChangeBackup(
            place = oldPlace,
            route = oldRoute,
            tracker = oldTracker,
            pendingPlace = pendingPlace,
            pendingRoute = pendingRoute,
            travel = travel,
            routePaused = routePaused,
            crossingStepIndex = crossingStepIndex,
            lastRouteLine = lastRouteLine
        )
        destinationChangeActive = true
        pendingPlace = null
        pendingRoute = null
        pendingAlias = null
        candidates = emptyList()
        misses = 0
        retries = 0
        phase = Phase.CHANGE_DEST
        routeState = RouteState.SUSPENDED
        dropRouteGuidance()
        stopRoutePlayback()
        if (announce) {
            prompt(
                if (canSpeakInput()) {
                    "先暂停这条路线。你想改去哪里？"
                } else {
                    "先暂停这条路线。你想改去哪里？可以输入新地点。"
                }
            )
        }
        return true
    }

    private fun stopRoutePlayback() {
        if (!speakingRoute) return
        pending = null
        speaking = false
        speakingLevel = Level.NOTICE
        speakingRoute = false
        io.silencePlayback()
    }

    private fun cancelDestinationChange(message: String?) {
        val backup = destinationChangeBackup
        if (!destinationChangeActive || backup == null) return
        requestToken++
        understandToken++
        destinationChangeActive = false
        destinationChangeBackup = null
        dest = backup.place
        route = backup.route
        tracker = backup.tracker
        pendingPlace = backup.pendingPlace
        pendingRoute = backup.pendingRoute
        pendingAlias = null
        candidates = emptyList()
        travel = backup.travel
        routePaused = backup.routePaused
        routeState = RouteState.ACTIVE
        crossingStepIndex = backup.crossingStepIndex
        lastRouteLine = backup.lastRouteLine
        phase = Phase.WALKING
        val fallback = if (routePaused) {
            "已取消修改，原路线仍暂停"
        } else {
            "已取消修改，继续去${backup.place.name}"
        }
        prompt(message ?: fallback)
    }

    private fun acceptDestinationChange() {
        val place = pendingPlace
        val planned = pendingRoute
        val here = lastBd
        if (place == null || planned == null || here == null) {
            askDest("新路线信息不完整，")
            return
        }
        val origin = planned.steps.firstOrNull()?.start
        val moved = origin != null && Geo.meters(here, origin) > 80
        if (moved) {
            prepareConfirm(place, pendingAlias)
            return
        }
        requestToken++
        understandToken++
        pendingAlias?.let { memory.putFavorite(it, place) }
        pendingAlias = null
        destinationChangeActive = false
        destinationChangeBackup = null
        dest = place
        route = planned
        pendingRoute = planned
        tracker = RouteTracker(planned)
        travel = TravelMode.WALK
        routePaused = false
        routeState = RouteState.ACTIVE
        crossingStepIndex = -1
        deviationCount = 0
        onPathSince = io.now()
        phase = Phase.WALKING
        memory.setUnfinished(place)
        memory.rememberRecent(place.name)
        val line = SpeechText.overview(planned)
        lastRouteLine = line
        prompt("已改去${place.name}。$line")
    }

    private fun resetRuntime() {
        tailToken++
        requestToken++
        understandToken++
        preferNearest = false
        phase = Phase.IDLE
        heldQuery = null
        resumePlace = null
        pendingAlias = null
        pendingPlace = null
        pendingRoute = null
        candidates = emptyList()
        dest = null
        route = null
        tracker = null
        destinationChangeActive = false
        destinationChangeBackup = null
        travel = TravelMode.WALK
        routePaused = false
        routeState = RouteState.ACTIVE
        deviationCount = 0
        onPathSince = 0L
        misses = 0
        retries = 0
        walkUnclear = false
        offlineSaid = false
        gpsWeakSaid = false
        speaking = false
        speakingLevel = Level.NOTICE
        speakingRoute = false
        pending = null
        lastSpoken = ""
        lastRouteLine = null
        nextPromptLead = null
        visionOk = true
        crossingStepIndex = -1
        audioUnavailableSaid = false
        lastProtectionSaid = ""
    }

    private fun askDest(prefix: String = "", vibrate: Vibrate = Vibrate.NONE) {
        phase = destinationEntryPhase()
        misses = 0
        retries = 0
        pendingAlias = null
        val promptText = if (destinationChangeActive) {
            if (canSpeakInput()) {
                "你想改去哪里？直接说新地点，点取消修改就继续原路线"
            } else {
                "你想改去哪里？请输入新地点，点取消修改就继续原路线"
            }
        } else {
            SpeechText.destinationPrompt(canSpeakInput())
        }
        prompt(prefix + promptText, vibrate)
    }

    private fun askEnd() {
        if (phase == Phase.TAIL || phase == Phase.IDLE) return
        retries = 0
        phase = Phase.CONFIRM_END
        prompt("确定结束吗")
    }

    private fun handleResume(text: String) {
        val n = Heard.normalize(text)
        when {
            Heard.destinationRequestOf(text) != null -> handleDest(text)
            n.contains("重新") -> askDest()
            n.contains("继续") || Heard.confirm(text) == Confirm.YES -> {
                val place = memory.getUnfinished()
                val here = lastBd
                if (place == null) askDest()
                else if (here == null) {
                    resumePlace = place
                    prompt("定位还没好，请到室外等一会儿")
                } else {
                    beginRoute(place, here, null)
                }
            }
            retries >= 1 -> askDest()
            else -> {
                retries++
                prompt("没听清，再说一遍。说继续，或者说重新说")
            }
        }
    }

    private fun handleDest(text: String) {
        val token = ++understandToken
        requestToken++
        val aliasContext = if (phase == Phase.BIND) pendingAlias else null
        phase = destinationEntryPhase()
        uiHeadline = "正在理解要去的地方"
        publish()
        io.understand(text, lastWgs, lastBd) { destHeard ->
            if (token != understandToken) return@understand
            if (phase != Phase.ASK_DEST && phase != Phase.CHANGE_DEST) return@understand
            applyDest(destHeard, aliasContext)
        }
    }

    private fun applyDest(destHeard: Dest, aliasContext: String?) {
        when (destHeard) {
            Dest.Empty -> onListenFailed()
            Dest.Vague -> miss("这个说法还不够具体。请说一个店名或路名，比如沃尔玛")
            is Dest.Alias -> {
                val saved = memory.getFavorite(destHeard.name)
                if (saved == null) {
                    pendingAlias = destHeard.name
                    phase = Phase.BIND
                    retries = 0
                    prompt(
                        if (canSpeakInput()) {
                            "${destHeard.name}还没存过地址。说一个具体地方，比如中山路沃尔玛"
                        } else {
                            "${destHeard.name}还没存过地址。请输入一个具体地方，比如中山路沃尔玛"
                        }
                    )
                } else {
                    prepareConfirm(saved, destHeard.name)
                }
            }
            is Dest.Query -> {
                preferNearest = destHeard.nearest
                resolve(
                    destHeard.text,
                    aliasContext,
                    destHeard.nearest
                )
            }
        }
    }

    private fun handleChoice(text: String) {
        if (Heard.replacementDestinationOf(text) != null ||
            Heard.destinationRequestOf(text) != null
        ) {
            handleDest(text)
            return
        }
        val pick = Heard.choice(text)
        if (pick == null) {
            if (Heard.confirm(text) == Confirm.SWITCH) {
                askDest("好，")
                return
            }
            if (retries >= 1) askDest()
            else {
                retries++
                prompt("还没选好。说第一个或第二个")
            }
            return
        }
        val place = candidates.getOrNull(pick - 1) ?: return askDest()
        prepareConfirm(place, pendingAlias)
    }

    private fun handleConfirm(text: String) {
        if (Heard.replacementDestinationOf(text) != null ||
            Heard.destinationRequestOf(text) != null
        ) {
            handleDest(text)
            return
        }
        when (Heard.confirm(text)) {
            Confirm.YES -> accept()
            Confirm.NO -> askDest()
            Confirm.SWITCH -> askDest("那")
            Confirm.CANCEL -> {
                if (destinationChangeActive) cancelDestinationChange()
                else enterFree("已取消，先用自由探索模式走，${visionTail()}")
            }
            Confirm.UNCLEAR -> {
                if (retries >= 1) askDest()
                else {
                    retries++
                    prompt(SpeechText.retryConfirmationPrompt(canSpeakInput()))
                }
            }
        }
    }

    private fun handleEnd(text: String) {
        val n = Heard.normalize(text)
        when {
            n.contains("确定") || n == "对" -> confirmEnd()
            retries >= 1 || n.contains("不") || n.contains("取消") -> backFromEnd()
            else -> {
                retries++
                prompt("没听清。确定结束吗")
            }
        }
    }

    private fun handleCommand(cmd: Command) {
        walkUnclear = false
        when (cmd) {
            Command.CHANGE_DEST -> changeDestination()
            Command.PAUSE -> {
                if (phase != Phase.WALKING) {
                    prompt("还没开始走")
                    return
                }
                routePaused = true
                prompt("路线先停一下，${visionTail()}")
            }
            Command.RESUME -> {
                if (routeState != RouteState.ACTIVE) {
                    retryRoute()
                    return
                }
                routePaused = false
                if (phase == Phase.WALKING && travel == TravelMode.WAIT) {
                    // P0-1：等灯状态下说“继续走”才真正开始过街，不给绿灯自动放行
                    travel = TravelMode.CROSS
                    prompt("已恢复路线提醒，请自行确认过街条件")
                    return
                }
                val again = lastRouteLine
                prompt(if (again != null) "继续走。$again" else "继续走")
            }
            Command.REPEAT -> prompt(lastRouteLine ?: "还没有路线指令")
            Command.HOW_FAR -> sayRemaining()
            Command.END -> askEnd()
            Command.OK -> {
                if (phase == Phase.CONFIRM_END) confirmEnd() else prompt("没听清，再说一遍")
            }
        }
    }

    private fun handleFreeText(text: String) {
        if (phase == Phase.FREE && locationOk && micOk && io.hasNetwork()) {
            handleDest(text)
            return
        }
        if (phase == Phase.WALKING && !walkUnclear) {
            walkUnclear = true
            prompt("没听清，可以说停一下、继续走、重复一遍、还有多远，或结束导航")
        }
    }

    private fun resolve(query: String, alias: String?, nearest: Boolean = false) {
        val here = lastBd
        if (here == null) {
            heldQuery = query
            pendingAlias = alias
            prompt("定位还没好，请到室外等一会儿")
            return
        }
        if (!io.hasNetwork()) {
            onNetwork(false)
            return
        }
        val token = ++requestToken
        phase = Phase.ROUTING
        pendingAlias = alias
        uiHeadline = "正在查找…"
        publish()
        io.stopListen()
        io.search(query, here) { outcome ->
            if (token != requestToken || phase != Phase.ROUTING) return@search
            when (outcome) {
                SearchOutcome.Offline -> onNetwork(false)
                SearchOutcome.NotFound -> miss(
                    SpeechText.placeNotFoundPrompt(query, canSpeakInput())
                )
                is SearchOutcome.Failed -> {
                    phase = destinationEntryPhase()
                    prompt(SpeechText.searchServiceFailurePrompt(outcome.reason))
                }
                is SearchOutcome.Found -> {
                    val places = if (nearest && outcome.places.size > 1) {
                        listOf(outcome.places.minBy { Geo.meters(here, it.point) })
                    } else {
                        outcome.places
                    }
                    when (places.size) {
                        0 -> miss(SpeechText.placeNotFoundPrompt(query, canSpeakInput()))
                        1 -> prepareConfirm(places[0], alias)
                        else -> {
                            candidates = places.take(2)
                            pendingAlias = alias
                            phase = Phase.CHOOSE
                            retries = 0
                            val a = candidates[0]
                            val b = candidates[1]
                            prompt(SpeechText.choicePrompt(
                                choiceLabel(a),
                                choiceLabel(b),
                                canSpeakInput()
                            ))
                        }
                    }
                }
            }
        }
    }

    private fun prepareConfirm(place: Place, alias: String?) {
        val here = lastBd
        if (here == null) {
            pendingPlace = place
            pendingAlias = alias
            heldQuery = place.name
            prompt("定位还没好，请到室外等一会儿")
            return
        }
        val token = ++requestToken
        phase = Phase.ROUTING
        pendingPlace = place
        pendingAlias = alias
        uiHeadline = "正在算路线"
        publish()
        io.stopListen()
        io.route(here, place.point) { outcome ->
            if (token != requestToken || phase != Phase.ROUTING) return@route
            when (outcome) {
                RouteOutcome.Offline -> onNetwork(false)
                RouteOutcome.TooFar -> miss("目的地太远，走不到")
                RouteOutcome.NoBridge -> miss("目的地在河对面，没桥")
                is RouteOutcome.Failed -> miss(routeFailText(outcome.reason))
                is RouteOutcome.Ok -> {
                    pendingRoute = outcome.route
                    phase = Phase.CONFIRM
                    retries = 0
                    val dist = SpeechText.distance(outcome.route.distanceM)
                    val min = SpeechText.minutes(outcome.route.durationSec)
                    if (destinationChangeActive) {
                        val instruction = if (canSpeakInput()) {
                            "想走这条路吗？可以说“走吧”，也可以说“继续原路线”。"
                        } else {
                            "想走这条路，就点“改用新路线”。想接着走原路，就点“取消修改”。"
                        }
                        prompt("改去${place.name}，步行 $dist，大约 $min 分钟。$instruction")
                    } else {
                        prompt(SpeechText.confirmationPrompt(
                            place.name,
                            dist,
                            min,
                            canSpeakInput()
                        ))
                    }
                }
            }
        }
    }

    private fun accept() {
        if (destinationChangeActive) {
            acceptDestinationChange()
            return
        }
        val place = pendingPlace
        val here = lastBd
        if (place == null || here == null) {
            askDest()
            return
        }
        val planned = pendingRoute
        val origin = planned?.steps?.firstOrNull()?.start
        val moved = origin != null && Geo.meters(here, origin) > 80
        beginRoute(place, here, if (moved || planned == null) null else planned)
    }

    private fun beginRoute(place: Place, here: LatLng, already: WalkingRoute?) {
        if (already != null) {
            enterWalk(place, already)
            return
        }
        if (!io.hasNetwork()) {
            onNetwork(false)
            return
        }
        val token = ++requestToken
        phase = Phase.ROUTING
        uiHeadline = "正在算路线"
        publish()
        io.stopListen()
        io.route(here, place.point) { outcome ->
            if (token != requestToken || phase != Phase.ROUTING) return@route
            when (outcome) {
                is RouteOutcome.Ok -> enterWalk(place, outcome.route)
                RouteOutcome.Offline -> onNetwork(false)
                RouteOutcome.TooFar -> miss("目的地太远，走不到")
                RouteOutcome.NoBridge -> miss("目的地在河对面，没桥")
                is RouteOutcome.Failed -> miss(routeFailText(outcome.reason))
            }
        }
    }

    private fun enterWalk(place: Place, planned: WalkingRoute) {
        pendingAlias?.let { memory.putFavorite(it, place) }
        pendingAlias = null
        dest = place
        route = planned
        pendingRoute = planned
        tracker = RouteTracker(planned)
        travel = TravelMode.WALK
        routePaused = false
        routeState = RouteState.ACTIVE
        deviationCount = 0
        onPathSince = io.now()
        phase = Phase.WALKING
        // 确认通过、真正开始走：通知界面这时才进导航页、开相机
        io.onNavStarted()
        memory.setUnfinished(place)
        memory.rememberRecent(place.name)
        val line = SpeechText.overview(planned)
        lastRouteLine = line
        prompt(line)
    }

    private fun handleCues(cues: List<RouteCue>) {
        if (cues.isEmpty()) return
        if (cues.any { it is RouteCue.Arrived }) {
            arrive()
            return
        }
        if (cues.any { it is RouteCue.Deviated }) {
            deviate()
            return
        }
        for (cue in cues) {
            when (cue) {
                is RouteCue.Approach -> if (bindCrossing(cue.index)) {
                    offer("前方 20 米到路口，准备过马路", Vibrate.NONE, Level.ROUTE, true)
                }
                is RouteCue.AtCrosswalk -> if (bindCrossing(cue.index)) {
                    // P0-1：只停下等，不再因为“绿灯”自动放行；说继续走才过
                    travel = TravelMode.WAIT
                    offer(
                        "路线提示附近可能需要过街。请停下自行确认路况",
                        Vibrate.NONE,
                        Level.ROUTE,
                        true
                    )
                }
                is RouteCue.CrossWithoutLight -> if (matchesCrossing(cue.index)) {
                    // 降级成提示，不改出行状态
                    offer(
                        "当前无法确认人行信号，请停下核实",
                        Vibrate.NONE,
                        Level.ROUTE,
                        true
                    )
                }
                is RouteCue.Crossed -> if (matchesCrossing(cue.index)) {
                    travel = TravelMode.WALK
                    crossingStepIndex = -1
                    offer("定位显示接近路口另一侧，请核对位置", Vibrate.NONE, Level.ROUTE, true)
                }
                is RouteCue.Turn -> offer(cue.text, Vibrate.NONE, Level.ROUTE, true)
                is RouteCue.Preview -> offer(cue.text, Vibrate.NONE, Level.NOTICE, true)
                RouteCue.NearDest -> offer("快到了，还有 20 米", Vibrate.NONE, Level.ROUTE, true)
                else -> Unit
            }
        }
    }

    /** 绑定“正在过的这一段”。已经绑了别的段就忽略，错 index 不串段。 */
    private fun bindCrossing(index: Int): Boolean {
        if (crossingStepIndex == -1) {
            crossingStepIndex = index
            return true
        }
        return crossingStepIndex == index
    }

    private fun matchesCrossing(index: Int): Boolean =
        crossingStepIndex == -1 || crossingStepIndex == index

    private fun deviate() {
        val here = lastBd
        val place = dest
        if (here == null || place == null) return
        if (!io.hasNetwork()) {
            offlineSaid = true
            requestToken++
            suspendRoute("没网了，旧路线提醒已暂停。联网后${retryInstruction()}")
            return
        }
        deviationCount++
        onPathSince = 0L
        if (deviationCount >= 3) {
            requestToken++
            suspendRoute(
                "路线和位置不太一致，旧路线提醒已暂停。请先停下确认周边，" +
                    "${retryInstruction()}，或结束导航"
            )
            return
        }
        requestReroute("你走偏了，正在重新算路线。旧路线提醒已暂停，请先停下")
    }

    private fun retryRoute() {
        val message = if (routeState == RouteState.REROUTING) {
            "重新发起路线计算。旧路线提醒仍暂停，请先停下"
        } else {
            "正在重新算路线。旧路线提醒仍暂停，请先停下"
        }
        requestReroute(message)
    }

    private fun requestReroute(message: String) {
        val here = lastBd
        val place = dest
        if (here == null || place == null) {
            requestToken++
            suspendRoute(
                "现在位置或目的地不明确，旧路线提醒已暂停。请到室外定位后${retryInstruction()}"
            )
            return
        }
        if (!io.hasNetwork()) {
            offlineSaid = true
            requestToken++
            suspendRoute("没网了，旧路线提醒已暂停。联网后${retryInstruction()}")
            return
        }
        val token = ++requestToken
        dropRouteGuidance()
        routeState = RouteState.REROUTING
        prompt(message)
        io.route(here, place.point) { outcome ->
            if (token != requestToken || phase != Phase.WALKING ||
                routeState != RouteState.REROUTING
            ) {
                return@route
            }
            if (!io.hasNetwork()) {
                offlineSaid = true
                requestToken++
                suspendRoute("没网了，旧路线提醒已暂停。联网后${retryInstruction()}")
                return@route
            }
            when (outcome) {
                is RouteOutcome.Ok -> adoptReroute(outcome.route)
                RouteOutcome.Offline -> {
                    offlineSaid = true
                    requestToken++
                    suspendRoute("没网了，旧路线提醒已暂停。联网后${retryInstruction()}")
                }
                RouteOutcome.TooFar -> failReroute("目的地太远，走不到")
                RouteOutcome.NoBridge -> failReroute("目的地在河对面，没桥")
                is RouteOutcome.Failed -> failReroute(
                    "重新算路线没成功，${outcome.reason.ifBlank { "请稍后重试" }}"
                )
            }
        }
    }

    private fun adoptReroute(planned: WalkingRoute) {
        route = planned
        pendingRoute = planned
        tracker = RouteTracker(planned)
        travel = TravelMode.WALK
        routeState = RouteState.ACTIVE
        routePaused = false
        crossingStepIndex = -1
        onPathSince = io.now()
        val line = SpeechText.overview(planned)
        lastRouteLine = line
        prompt(line)
    }

    private fun failReroute(reason: String) {
        requestToken++
        suspendRoute("$reason。旧路线提醒已暂停，${retryInstruction()}，或结束导航")
    }

    /**
     * 旧路线一旦不可信，就同时撤掉跟踪器、待播路线句和口头重复入口。
     * 保留 route 只是为了结束确认和未完成目的地继续存在，不会再用它导航。
     */
    private fun suspendRoute(message: String?) {
        dropRouteGuidance()
        routeState = RouteState.SUSPENDED
        if (message != null) prompt(message) else publish()
    }

    private fun dropRouteGuidance() {
        routePaused = true
        tracker = null
        travel = TravelMode.WALK
        crossingStepIndex = -1
        lastRouteLine = null
        if (pending?.route == true) pending = null
    }

    private fun arrive() {
        val name = dest?.name ?: "目的地"
        memory.setUnfinished(null)
        route = null
        tracker = null
        destinationChangeActive = false
        destinationChangeBackup = null
        routePaused = false
        routeState = RouteState.ACTIVE
        phase = Phase.TAIL
        val token = ++tailToken
        prompt("到了，$name，导航结束", Vibrate.SHORT)
        io.schedule(30_000L) {
            if (token == tailToken && phase == Phase.TAIL) io.finish()
        }
    }

    private fun confirmEnd() {
        memory.setUnfinished(null)
        route = null
        tracker = null
        destinationChangeActive = false
        destinationChangeBackup = null
        routePaused = false
        routeState = RouteState.ACTIVE
        phase = Phase.TAIL
        val token = ++tailToken
        prompt("导航结束", Vibrate.SHORT)
        io.schedule(30_000L) {
            if (token == tailToken && phase == Phase.TAIL) io.finish()
        }
    }

    private fun backFromEnd() {
        if (destinationChangeActive) {
            phase = destinationEntryPhase()
            prompt("那继续改目的地。请说新地点，或者点取消修改继续原路线")
            return
        }
        phase = if (route != null) Phase.WALKING else Phase.FREE
        prompt(
            when {
                route == null -> "那先用自由探索模式走"
                routeState != RouteState.ACTIVE ->
                    "刚才的路线仍未恢复。说继续重试，或结束导航"
                else -> "那继续走"
            }
        )
    }

    /** 给导航画面用，不改路线状态。 */
    fun look(): NavLook? {
        if (phase != Phase.WALKING || routeState != RouteState.ACTIVE) return null
        val here = lastBd ?: return null
        val place = dest ?: return null
        val t = tracker ?: return null
        val step = t.currentStep() ?: return null
        val toTurn = Geo.meters(here, step.end).toInt().coerceAtLeast(0)
        val line = SpeechText.turnCue(step, toTurn) ?: lastRouteLine.orEmpty()
        return NavLook(
            place = place.name,
            remainingM = t.remainingM(here),
            toTurnM = toTurn,
            bearingDeg = Geo.bearing(here, step.end).toFloat(),
            line = line,
            stepIndex = t.currentIndex()
        )
    }

    private fun sayRemaining() {
        val t = tracker
        val here = lastBd
        val planned = route
        if (t == null || here == null || planned == null || planned.distanceM <= 0) {
            prompt("还没在走路")
            return
        }
        val remain = t.remainingM(here)
        val min = ((remain.toDouble() / planned.distanceM) * planned.durationSec / 60.0)
            .toInt()
            .coerceAtLeast(1)
        prompt("还剩 ${SpeechText.distance(remain)}，大约 $min 分钟")
    }

    private fun miss(text: String) {
        misses++
        if (misses >= 3) {
            if (destinationChangeActive) {
                cancelDestinationChange("$text。这次修改已取消，继续原路线")
            } else {
                enterFree("$text。先用自由探索模式走，${visionTail()}")
            }
        } else {
            phase = destinationEntryPhase()
            prompt(text)
        }
    }

    private fun enterFree(text: String) {
        phase = Phase.FREE
        routePaused = true
        prompt(text)
    }

    /** “障碍和红绿灯照常报”只在视觉真的开着时才说（P0-4）。 */
    private fun visionTail(): String =
        if (visionOk) "障碍和红绿灯照常报" else "障碍检测没开，用盲杖探路"

    private fun offer(
        text: String,
        vibrate: Vibrate,
        level: Level,
        route: Boolean,
        validUntilMs: Long = Long.MAX_VALUE
    ) {
        if (level != Level.EMERGENCY && text == lastSpoken && io.now() - lastSpokenAt < 2000L) return
        val item = Pending(text, vibrate, level, route, validUntilMs)
        if (!speaking) {
            say(item, interrupt = false)
            return
        }
        // P0-3：只有严格更急的才截断同级和更缓的句子；紧急句不能被灯之类的反压
        if (level.rank < speakingLevel.rank) {
            if (pending?.level != Level.EMERGENCY) pending = null
            say(item, interrupt = true)
            return
        }
        // 两个紧急同帧时，后一条排队补播，不能直接丢
        if (level == Level.EMERGENCY && pending == null) {
            pending = item
            return
        }
        // 安全/路线的话虽然压不住当前这句，也要排在后面补出去（斑马线不能因为正在问路就没了）
        if (level.rank <= Level.ROUTE.rank && pending == null) {
            pending = item
            return
        }
        // 不够急的不进队列，路线换了以后不再补播旧句子
    }

    private fun prompt(text: String, vibrate: Vibrate = Vibrate.NONE) {
        val lead = nextPromptLead
        nextPromptLead = null
        val fullText = if (lead.isNullOrBlank() || text.startsWith(lead)) text else "$lead。$text"
        val item = Pending(fullText, vibrate, Level.PROMPT, route = false)
        if (speaking) {
            // 新的提问会顶掉旧提问（旧的已经过期），路线和提示也让开；
            // 只有正在念的紧急和灯能把提问压进队列
            if (speakingLevel == Level.PROMPT || speakingLevel.rank >= Level.ROUTE.rank) {
                pending = null
                say(item, interrupt = true)
            } else {
                pending = item
            }
            return
        }
        say(item, interrupt = false)
    }

    private fun say(item: Pending, interrupt: Boolean) {
        if (item.route && item.level.rank <= Level.ROUTE.rank) lastRouteLine = item.text
        lastSpoken = item.text
        lastSpokenAt = io.now()
        speaking = true
        speakingLevel = item.level
        speakingRoute = item.route
        // 先声明会话希望收音，VoiceEngine.onSpoken 才能正确区分半双工与连续流。
        if (canListen()) io.listen()
        io.log("speak ${item.text}")
        io.speak(item.text, item.vibrate, interrupt, priorityOf(item.level))
        uiHeadline = item.text
        publish()
    }

    private fun publish() {
        val actions = when (phase) {
            Phase.ASK_RESUME -> "继续" to (if (canSpeakInput()) "重新说" else "换个地方")
            Phase.CHANGE_DEST -> "取消修改" to "结束导航"
            Phase.CHOOSE -> if (destinationChangeActive) {
                "取消修改" to "结束导航"
            } else {
                null to null
            }
            Phase.ROUTING -> if (destinationChangeActive) {
                "取消修改" to "结束导航"
            } else {
                null to null
            }
            Phase.CONFIRM -> if (destinationChangeActive) {
                "改用新路线" to "取消修改"
            } else {
                "去这里" to "换一家"
            }
            Phase.CONFIRM_END -> "确定结束" to "继续走"
            Phase.WALKING -> when (routeState) {
                RouteState.ACTIVE -> null to null
                RouteState.REROUTING -> "重新计算" to "结束导航"
                RouteState.SUSPENDED -> "重试路线" to "结束导航"
            }
            else -> null to null
        }
        val showDestination =
            (phase != Phase.CONFIRM && phase != Phase.CHOOSE &&
                phase != Phase.CONFIRM_END && phase != Phase.ASK_RESUME &&
                phase != Phase.TAIL) ||
                ((phase == Phase.CHOOSE || phase == Phase.CONFIRM) && !canSpeakInput())
        val places = (Heard.aliases + memory.recentNames()).distinct()
        io.onUi(
            GuideUi(
                headline = uiHeadline,
                showDestination = showDestination,
                primaryLabel = actions.first,
                secondaryLabel = actions.second,
                showChoice = phase == Phase.CHOOSE && candidates.size >= 2,
                choiceA = candidates.getOrNull(0)?.let { choiceLabel(it) },
                choiceB = candidates.getOrNull(1)?.let { choiceLabel(it) },
                places = places,
                changeDestinationLabel = if (
                    phase == Phase.WALKING && routeState == RouteState.ACTIVE &&
                    !destinationChangeActive
                ) {
                    "改目的地"
                } else {
                    null
                },
                changeDestinationActive = destinationChangeActive
            )
        )
    }

    private fun canListen(): Boolean {
        if (listeningPaused) return false
        if (!micOk || phase == Phase.TAIL || phase == Phase.IDLE || phase == Phase.ROUTING) return false
        if (!locationOk && phase == Phase.FREE) return false
        return true
    }

    private fun canSpeakInput(): Boolean = micOk && !listeningPaused

    private fun retryInstruction(): String =
        if (canSpeakInput()) "说继续重试" else "点重试路线"

    private fun destinationChangeNetworkHint(): String = when (phase) {
        Phase.CONFIRM -> "可以确认已算好的新路线，或点取消修改继续原路线"
        Phase.CHOOSE -> "可以选择候选地点，或点取消修改继续原路线"
        else -> "可以重新提交新地点，或点取消修改继续原路线"
    }

    private fun routeFailText(reason: String): String {
        return if (reason.isBlank()) "这条路步行走不到" else "这条路步行走不到，$reason"
    }

    private fun choiceLabel(place: Place): String {
        val address = place.address.trim().take(18).trimEnd('，', ',', ' ')
        return if (address.isBlank()) place.name else "${place.name}，$address"
    }
}
