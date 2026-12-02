package nav.blind.decision

data class Bbox(
    val left: Float,   // 归一化 0..1
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) / 2f
}

data class Detection(
    val label: String,        // COCO 类别：person / car / bicycle / traffic light ...
    val confidence: Float,    // 0..1
    val bbox: Bbox,           // 归一化坐标
    val distanceM: Float? = null  // 已有距离估计就填，没有就由决策层按框大小估算
)

enum class LightColor { RED, YELLOW, GREEN, UNKNOWN }

enum class Vibrate { NONE, SHORT, DOUBLE, LONG }

/** 严重度。数字越小越急，仲裁层按它决定能不能截断别人。 */
enum class Severity { EMERGENCY, CRITICAL, NOTICE }

/** 距离安全带。用带而不是整数米：整数米每跳一下都是一条新事件，会刷屏。 */
enum class Band { NEAR, WARN, FAR, NONE }

data class Announcement(
    val text: String,         // 播报文本，如 "前方 2 米有人"
    val priority: Int,        // 数字越小越优先：1 障碍物，2 红绿灯，3 斑马线
    val vibrate: Vibrate,
    val timestampMs: Long,
    val eventId: String = "",                  // 同一件事跨帧保持同一个 id，如 "obstacle:person"
    val severity: Severity = Severity.NOTICE,
    val band: Band = Band.NONE,
    val validUntilMs: Long = Long.MAX_VALUE,   // 过期就不再念
    val allowsCross: Boolean = false           // 当前模型无法确认灯色与人行方向的对应关系
)

data class DecisionInput(
    val detections: List<Detection>,
    val trafficLight: LightColor?,  // null = 画面里没看到红绿灯
    val crosswalkDetected: Boolean,
    val timestampMs: Long
)
