package nav.blind.guide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-1：过街 cue 带 index、短段不跳步、过完要“到对岸 + 离开起点”两个证据。
 */
class RouteTrackerTest {

    private val start = LatLng(39.9000, 116.4000)

    private fun north(m: Double): LatLng = LatLng(start.lat + m / 111_195.0, start.lng)

    private fun crossingStep(len: Double, index: Int): RouteStep = RouteStep(
        instruction = "过马路",
        distanceM = len.toInt(),
        start = if (index == 0) start else north(0.0),
        end = north(len),
        path = listOf(start, north(len)),
        crossingKind = CrossingKind.CROSSWALK
    )

    /** 8 米短斑马线 + 后面一段普通路。 */
    private fun shortRoute(): WalkingRoute {
        val cross = RouteStep(
            instruction = "走斑马线过马路",
            distanceM = 8,
            start = start,
            end = north(8.0),
            path = listOf(start, north(8.0)),
            crossingKind = CrossingKind.CROSSWALK
        )
        val rest = RouteStep(
            instruction = "沿中山路直行 100 米",
            distanceM = 100,
            start = north(8.0),
            end = north(108.0),
            path = listOf(north(8.0), north(108.0)),
            crossingKind = CrossingKind.NONE
        )
        return WalkingRoute(108, 120, listOf(cross, rest), north(108.0))
    }

    /** 30 米长过街段。 */
    private fun longRoute(): WalkingRoute {
        val cross = RouteStep(
            instruction = "过马路",
            distanceM = 30,
            start = start,
            end = north(30.0),
            path = listOf(start, north(30.0)),
            crossingKind = CrossingKind.CROSSWALK
        )
        val rest = RouteStep(
            instruction = "直行 80 米",
            distanceM = 80,
            start = north(30.0),
            end = north(110.0),
            path = listOf(north(30.0), north(110.0)),
            crossingKind = CrossingKind.NONE
        )
        return WalkingRoute(110, 150, listOf(cross, rest), north(110.0))
    }

    @Test
    fun shortCrossing_isBoundOnce_andNotSkipped() {
        val tracker = RouteTracker(shortRoute())

        val first = tracker.onFix(start, 1000, 5f, TravelMode.WALK, true)
        assertEquals(1, first.count { it is RouteCue.AtCrosswalk })
        assertEquals(0, (first.first { it is RouteCue.AtCrosswalk } as RouteCue.AtCrosswalk).index)
        assertEquals(0, tracker.currentIndex())

        // 同一点再来一次：同一段只绑一次，不重复念
        val again = tracker.onFix(start, 2000, 5f, TravelMode.WALK, true)
        assertFalse(again.any { it is RouteCue.AtCrosswalk })

        // 走了 3 米，还没到对岸（离终点 5 米）：不许报 Crossed，也不许跳步
        val middle = tracker.onFix(north(3.0), 3000, 5f, TravelMode.CROSS, false)
        assertFalse(middle.any { it is RouteCue.Crossed })
        assertEquals(0, tracker.currentIndex())
    }

    @Test
    fun crossed_needsFarSideAndLeavingTheStart() {
        val tracker = RouteTracker(shortRoute())
        tracker.onFix(start, 1000, 5f, TravelMode.WALK, true)

        // 到了对岸（离终点 2 米，离起点 6 米）：报 Crossed
        val done = tracker.onFix(north(6.0), 2000, 5f, TravelMode.CROSS, false)
        assertTrue(done.any { it is RouteCue.Crossed })
        // 过完这一帧才允许把指针推到下一段
        assertEquals(1, tracker.currentIndex())
    }

    @Test
    fun longCrossing_isNotCrossedUntilReachingFarSide() {
        val tracker = RouteTracker(longRoute())
        tracker.onFix(start, 1000, 5f, TravelMode.WALK, true)

        // 走了 10 米：离终点还有 20 米，肯定没过完
        val ten = tracker.onFix(north(10.0), 2000, 5f, TravelMode.CROSS, false)
        assertFalse(ten.any { it is RouteCue.Crossed })
        assertEquals(0, tracker.currentIndex())
    }

    @Test
    fun approach_thenCrosswalk_bothCarryIndex() {
        val tracker = RouteTracker(longRoute())
        val approach = tracker.onFix(north(-14.0), 1000, 5f, TravelMode.WALK, true)
        val a = approach.filterIsInstance<RouteCue.Approach>()
        assertTrue(a.isNotEmpty())
        assertEquals(0, a.first().index)

        val at = tracker.onFix(start, 2000, 5f, TravelMode.WALK, true)
        val c = at.filterIsInstance<RouteCue.AtCrosswalk>()
        assertTrue(c.isNotEmpty())
        assertEquals(0, c.first().index)
    }
}
