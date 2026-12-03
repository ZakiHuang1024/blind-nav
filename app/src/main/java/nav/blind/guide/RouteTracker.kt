package nav.blind.guide

import kotlin.math.max
import kotlin.math.min

enum class TravelMode { WALK, WAIT, CROSS }

/**
 * 路线提醒。每条过街 cue 都带步骤 index（P0-1），
 * 会话层靠 index 绑定“当前正在过的这一段”，错 index 的 cue 直接忽略。
 */
sealed class RouteCue {
    data class Approach(val index: Int) : RouteCue()
    data class AtCrosswalk(val index: Int) : RouteCue()
    data class CrossWithoutLight(val index: Int) : RouteCue()
    data class Crossed(val index: Int) : RouteCue()
    data class Turn(val text: String) : RouteCue()
    data class Preview(val text: String) : RouteCue()
    data object NearDest : RouteCue()
    data object Arrived : RouteCue()
    data object Deviated : RouteCue()
}

/**
 * 沿着已经算好的步行路线看现在走到哪。
 * 偏航要连续超过 30 米、持续 8 秒才报，避免 GPS 抖一下就重算。
 *
 * 2026-12-02（P0-1）：
 * - 每条过街 cue 带 index，一句一段，同一段只绑一次；
 * - 阈值随段长收缩，8 米短斑马线不会被一步跳过；
 * - “已过马路”要同时满足贴近对岸和离开起点，光靠近终点不算；
 * - 等灯时的 CrossWithoutLight 只当提示，不再代表“可以过”。
 */
class RouteTracker(private val route: WalkingRoute) {
    private var index = 0
    private val saidTurn = HashSet<Int>()
    private val saidApproach = HashSet<Int>()
    private val saidCross = HashSet<Int>()
    private val saidCrossed = HashSet<Int>()
    private val saidPreview = HashSet<Int>()
    private val saidForceCross = HashSet<Int>()
    private var saidNear = false
    private var saidArrived = false

    // 末段若绕一圈回到起点附近，首次定位落在终点半径内不能作为到达证据。
    private val finalStepLoopsBack = route.steps.lastOrNull()?.let { step ->
        Geo.meters(step.start, route.destination) <= NEAR_DEST_M &&
            step.path.any { Geo.meters(it, route.destination) > NEAR_DEST_M }
    } ?: false
    private var sawFinalApproach = false
    private var offSince = 0L

    fun currentIndex(): Int = index

    /** 只读当前这一段，不推进指针。 */
    fun currentStep(): RouteStep? {
        if (route.steps.isEmpty()) return null
        return route.steps[index.coerceIn(0, route.steps.lastIndex)]
    }

    fun remainingM(here: LatLng): Int {
        if (route.steps.isEmpty()) return Geo.meters(here, route.destination).toInt()
        val i = index.coerceIn(0, route.steps.lastIndex)
        var sum = Geo.meters(here, route.steps[i].end).toInt()
        for (step in route.steps.drop(i + 1)) sum += step.distanceM
        return sum.coerceAtLeast(0)
    }

    fun onFix(
        here: LatLng,
        now: Long,
        accuracyM: Float,
        mode: TravelMode,
        quiet: Boolean
    ): List<RouteCue> {
        if (route.steps.isEmpty() || !accuracyM.isFinite() || accuracyM !in 0f..40f) return emptyList()
        if (index > route.steps.lastIndex) index = route.steps.lastIndex
        val cues = ArrayList<RouteCue>()

        val off = distanceToRoute(here)
        if (off > 30.0) {
            if (offSince == 0L) offSince = now
            if (now - offSince >= 8_000L) {
                offSince = now
                cues += RouteCue.Deviated
                return cues
            }
        } else {
            offSince = 0L
        }

        val step = route.steps[index]
        val len = Geo.meters(step.start, step.end)
        val distEnd = Geo.meters(here, step.end)
        val distStart = Geo.meters(here, step.start)

        val isCrossing = step.crossingKind == CrossingKind.CROSSWALK
        val farSide = max(4.0, len * 0.4)
        val atFarSide = distEnd <= farSide && distStart >= len * 0.6 &&
            distStart > distEnd && accuracyM <= min(ARRIVAL_M, len)

        if (isCrossing) {
            // 接近阈值：长段最多 25 米提醒，短段按段长缩，避免 8 米段一上来就“到斑马线了”
            val approachAt = min(25.0, max(6.0, len * 1.2))
            val crossAt = min(12.0, max(4.0, len * 0.6))

            if (mode == TravelMode.WALK) {
                if (distStart <= approachAt && distStart > crossAt && saidApproach.add(index)) {
                    cues += RouteCue.Approach(index)
                }
                if (distStart <= crossAt && saidCross.add(index)) {
                    cues += RouteCue.AtCrosswalk(index)
                }
            }
            // 站着等灯、越站越靠后：只提示“看不到红绿灯”，不代表可以过
            if (mode == TravelMode.WAIT && distStart > distEnd && distEnd < 40 &&
                saidForceCross.add(index)
            ) {
                cues += RouteCue.CrossWithoutLight(index)
            }
            // 过完 = 贴近对岸 + 已经离开起点（移动证据），两条同时满足才算
            if (atFarSide && saidCrossed.add(index)) {
                cues += RouteCue.Crossed(index)
            }
        } else if (mode == TravelMode.WALK) {
            val phrase = SpeechText.turnCue(step, distEnd.toInt())
            if (phrase != null && distEnd <= 50 && saidTurn.add(index)) {
                cues += RouteCue.Turn(phrase)
            }
            if (quiet && saidPreview.add(index) && distEnd > 50) {
                cues += RouteCue.Preview(
                    "下一段还要走 ${distEnd.toInt()} 米，全程还剩 ${remainingM(here)} 米"
                )
            }
        }

        if (index == route.steps.lastIndex) {
            val distDest = Geo.meters(here, route.destination)
            if (off <= 30.0 && distDest > NEAR_DEST_M && accuracyM <= ARRIVAL_M) {
                sawFinalApproach = true
            }
            // 过街末段必须由当前定位区分两侧；先前一次粗略定位不能确认当前已在对岸。
            val pastCrossing = !isCrossing || (atFarSide && distStart - distEnd >= accuracyM)
            if ((!finalStepLoopsBack || sawFinalApproach) && pastCrossing) {
                if (!saidNear && distDest <= NEAR_DEST_M && accuracyM <= NEAR_DEST_M) {
                    saidNear = true
                    cues += RouteCue.NearDest
                }
                if (!saidArrived && distDest <= ARRIVAL_M && accuracyM <= ARRIVAL_M) {
                    saidArrived = true
                    cues += RouteCue.Arrived
                }
            }
        }

        // 指针推进：过了本段末端才走。过街段没看到“到对岸”的证据时绝不推进（短段也不跳）。
        val passAt = min(12.0, max(4.0, len * 0.35))
        if (distEnd <= passAt && index < route.steps.lastIndex) {
            val holdForCross = isCrossing && !atFarSide
            if (!holdForCross) index++
        }
        return cues
    }

    private fun distanceToRoute(here: LatLng): Double {
        var best = Double.MAX_VALUE
        for (step in route.steps) {
            val pts = if (step.path.size >= 2) step.path else listOf(step.start, step.end)
            for (i in 0 until pts.size - 1) {
                val d = Geo.distanceToSegment(here, pts[i], pts[i + 1])
                if (d < best) best = d
            }
        }
        return best
    }

    private companion object {
        const val NEAR_DEST_M = 20.0
        const val ARRIVAL_M = 12.0
    }
}
