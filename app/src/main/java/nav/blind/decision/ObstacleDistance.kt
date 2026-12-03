package nav.blind.decision

// 标定常数取实测距离乘以归一化框高。不同机型和视角会改变估计。
private val CALIB_BY_LABEL = mapOf(
    "person" to 1.2f,
    "car" to 1.1f,
    "bicycle" to 1.0f,
    "motorcycle" to 1.0f,
    "bus" to 2.1f,
    "truck" to 2.1f,
    "dog" to 0.35f,
    "chair" to 0.6f,
    "bench" to 0.6f,
    "fire hydrant" to 0.5f
)

private val LARGE_VEHICLE_LABELS = setOf("bus", "truck")

/**
 * 无可信测距时，公交/卡车可见框高达到画面 80% 的独立近障几何证据。
 * 80% 是“默认 2 米阈值下大致近障”的现场假设，不换算米数，也不随 obstacleNearM 改变。
 */
private const val LARGE_VEHICLE_VISUAL_EMERGENCY_HEIGHT = 0.8f

/** 由框高估计距离，供提醒分级和调试显示。遮挡和裁切会改变框高。 */
internal fun Detection.estimatedDistanceFromBox(defaultCalibration: Float = 1.2f): Float {
    val calibration = CALIB_BY_LABEL[label] ?: defaultCalibration
    return calibration / bbox.height.coerceAtLeast(0.05f)
}

/**
 * 没有可信测距时，公交/卡车的大框是否必须按近障处理。
 *
 * 框坐标按归一化画面处理，裁切部分不计入可见高度。可信 distanceM 优先，其它类别不启用。
 */
internal fun Detection.isUnmeasuredLargeVehicleVisuallyNear(): Boolean {
    if (distanceM != null || label !in LARGE_VEHICLE_LABELS) return false
    return bbox.visibleHeightInViewport() >= LARGE_VEHICLE_VISUAL_EMERGENCY_HEIGHT
}

private fun Bbox.visibleHeightInViewport(): Float {
    val visibleTop = top.coerceIn(0f, 1f)
    val visibleBottom = bottom.coerceIn(0f, 1f)
    return (visibleBottom - visibleTop).coerceAtLeast(0f)
}
