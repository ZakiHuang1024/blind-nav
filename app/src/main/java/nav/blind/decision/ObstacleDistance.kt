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

/** 由框高估计距离，供提醒分级和调试显示。遮挡和裁切会改变框高。 */
internal fun Detection.estimatedDistanceFromBox(defaultCalibration: Float = 1.2f): Float {
    val calibration = CALIB_BY_LABEL[label] ?: defaultCalibration
    return calibration / bbox.height.coerceAtLeast(0.05f)
}
