package nav.blind.guide

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class LatLng(val lat: Double, val lng: Double)

data class Place(
    val name: String,
    val address: String,
    /** 应用内部统一使用 BD09，和定位转换及 RouteTracker 保持一致。 */
    val point: LatLng
)

/** 过街类型（P0-1）。“路口”不等于斑马线，不能当成有人行横道的过街处理。 */
enum class CrossingKind {
    NONE,       // 不是过街
    CROSSWALK,  // 斑马线 / 人行横道 / 过马路 / 天桥 / 地下通道
    JUNCTION    // 只是路口（十字路口、丁字路口），没有斑马线证据
}

data class RouteStep(
    val instruction: String,
    val distanceM: Int,
    val start: LatLng,
    val end: LatLng,
    val path: List<LatLng>,
    val crossingKind: CrossingKind = CrossingKind.NONE
) {
    /** 兼容老调用：是不是需要过街的一段。 */
    val crossing: Boolean get() = crossingKind != CrossingKind.NONE

    constructor(
        instruction: String,
        distanceM: Int,
        start: LatLng,
        end: LatLng,
        path: List<LatLng>,
        crossing: Boolean
    ) : this(
        instruction = instruction,
        distanceM = distanceM,
        start = start,
        end = end,
        path = path,
        crossingKind = if (crossing) CrossingKind.CROSSWALK else CrossingKind.NONE
    )
}

data class WalkingRoute(
    val distanceM: Int,
    val durationSec: Int,
    val steps: List<RouteStep>,
    val destination: LatLng
)

object Geo {
    private const val EARTH_M = 6_371_000.0

    /** 从 from 看向 to，正北为 0，顺时针，单位度。 */
    fun bearing(from: LatLng, to: LatLng): Double {
        val lat1 = Math.toRadians(from.lat)
        val lat2 = Math.toRadians(to.lat)
        val dLng = Math.toRadians(to.lng - from.lng)
        val y = sin(dLng) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLng)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    fun meters(a: LatLng, b: LatLng): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLng = Math.toRadians(b.lng - a.lng)
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(lat1) * cos(lat2) * sin(dLng / 2) * sin(dLng / 2)
        return 2 * EARTH_M * asin(min(1.0, sqrt(h)))
    }

    fun distanceToSegment(p: LatLng, a: LatLng, b: LatLng): Double {
        val bx = east(a, b)
        val by = north(a, b)
        val px = east(a, p)
        val py = north(a, p)
        val len2 = bx * bx + by * by
        val t = if (len2 < 1e-4) 0.0 else ((px * bx + py * by) / len2).coerceIn(0.0, 1.0)
        val dx = px - bx * t
        val dy = py - by * t
        return sqrt(dx * dx + dy * dy)
    }

    private fun north(from: LatLng, to: LatLng): Double {
        return Math.toRadians(to.lat - from.lat) * EARTH_M
    }

    private fun east(from: LatLng, to: LatLng): Double {
        return Math.toRadians(to.lng - from.lng) * EARTH_M * cos(Math.toRadians(from.lat))
    }
}

/**
 * 百度指令 -> 过街类型（P0-1）。
 * 纯 Kotlin，方便 JVM 单测；不含任何网络和 Android 依赖。
 */
object CrossingClassifier {

    // 明确是过街的证据
    private val crosswalkWords = listOf(
        "斑马线", "人行横道", "人行道横穿", "过马路", "穿过马路", "穿过街道", "横穿",
        "过街", "人行天桥", "地下通道", "走天桥", "走地下"
    )

    // 只说明是路口，不能推出“这里有斑马线”
    private val junctionWords = listOf("路口", "十字路口", "丁字路口", "交叉口")

    fun of(instruction: String): CrossingKind {
        if (instruction.isBlank()) return CrossingKind.NONE
        if (crosswalkWords.any { instruction.contains(it) }) return CrossingKind.CROSSWALK
        if (junctionWords.any { instruction.contains(it) }) return CrossingKind.JUNCTION
        return CrossingKind.NONE
    }
}
