package nav.blind.guide

import nav.blind.audio.SpeechPriority
import nav.blind.decision.Vibrate

interface GuideMemory {
    fun getFavorite(alias: String): Place?
    fun putFavorite(alias: String, place: Place)
    fun getUnfinished(): Place?
    fun setUnfinished(place: Place?)
    fun recentNames(): List<String> = emptyList()
    fun rememberRecent(name: String) {}
}

sealed class SearchOutcome {
    data class Found(val places: List<Place>) : SearchOutcome()
    data object NotFound : SearchOutcome()
    data object Offline : SearchOutcome()
    data class Failed(val reason: String) : SearchOutcome()
}

sealed class RouteOutcome {
    data class Ok(val route: WalkingRoute) : RouteOutcome()
    data object Offline : RouteOutcome()
    data object TooFar : RouteOutcome()
    data object NoBridge : RouteOutcome()
    data class Failed(val reason: String) : RouteOutcome()
}

interface GuideIo {
    fun speak(text: String, vibrate: Vibrate, interrupt: Boolean)

    /**
     * 带等级的播报（全双工分层）。默认退回旧的三参版本，
     * 这样测试里的假实现和别的调用方都不用改。
     */
    fun speak(text: String, vibrate: Vibrate, interrupt: Boolean, priority: SpeechPriority) {
        speak(text, vibrate, interrupt)
    }
    fun listen()
    fun stopListen()
    fun hasNetwork(): Boolean
    fun now(): Long
    /**
     * 听懂要去哪。wgs 是 GPS 经纬度，bd 是百度坐标，用来查城市。
     * 没配大模型时走原来的说法。回调与调用方同一条线程。
     */
    fun understand(utterance: String, wgs: LatLng?, bd: LatLng?, done: (Dest) -> Unit) {
        done(Heard.destinationOf(utterance))
    }

    fun search(query: String, near: LatLng, done: (SearchOutcome) -> Unit)
    fun route(from: LatLng, to: LatLng, done: (RouteOutcome) -> Unit)
    fun schedule(delayMs: Long, block: () -> Unit)
    fun finish()
    /** 目的地已确认、真正开始走：界面这时才进导航页、开相机。确认前不触发。 */
    fun onNavStarted() {}
    fun silencePlayback() {}
    fun onUi(state: GuideUi) {}
    fun log(message: String) {}
}
