package nav.blind.decision

/**
 * 将同一会话的连续检测帧转换为有时限的提示。风险升级可直接打破重复间隔。
 * 每个会话复用一个实例，开始时调用 [reset]。交付顺序由 [decideAll] 决定。
 */
class DecisionEngine(
    private val repeatIntervalMs: Long = 2000L,  // 同一事件同一带 2 秒内不重复
    private val obstacleNearM: Float = 2.0f,     // 2 米内算"近"，紧急
    private val obstacleWarnM: Float = 5.0f,     // 5 米内算"注意"
    private val minConfidence: Float = 0.5f,     // 低于此置信度的检测直接忽略
    private val distanceCalib: Float = 1.2f,     // 默认标定常数（人的值），无类别标定值时使用
    private val emergencyTtlMs: Long = 2_500L,
    private val lightTtlMs: Long = 4_000L,
    private val noticeTtlMs: Long = 5_000L,
    private val maxPerFrame: Int = 3
) {
    /** 本帧画面里看到的灯色。 */
    private var observedLight: LightColor? = null

    /** 真正交出去的灯色。被压掉、去重掉的都不算，所以不算“已报”。 */
    private var announcedLight: LightColor? = null

    /** key = eventId|band|severity -> 上次交付时间。 */
    private val deliveredAt = HashMap<String, Long>()

    /** eventId -> 上次交付的严重度，用来判断是不是升级。 */
    private val deliveredSeverity = HashMap<String, Severity>()

    private val lastNearWasCentral = HashMap<String, Boolean>()

    // 障碍物白名单（2026-11-30）：只报真正挡路的类别；牙刷、杯子、书、手机等小物件不报。
    // wall/building/house 先放进来，自定义模型训出来能直接报；红绿灯不在白名单里，它走红绿灯逻辑。
    private val obstacleLabels = setOf(
        "person", "car", "bicycle", "motorcycle", "bus", "truck",
        "dog", "chair", "bench", "fire hydrant",
        "wall", "building", "house"
    )

    fun reset() {
        observedLight = null
        announcedLight = null
        deliveredAt.clear()
        deliveredSeverity.clear()
        lastNearWasCentral.clear()
    }

    /** 兼容老调用：只要一条，取最急的那条。 */
    fun decide(input: DecisionInput): Announcement? = decideAll(input).firstOrNull()

    /**
     * 一帧的全部播报。顺序就是播报顺序：紧急障碍在前，灯在后，提示最后。
     * 近障碍和红灯同一帧都会产出（P0-2：不再一帧只产一条）。
     */
    fun decideAll(input: DecisionInput): List<Announcement> {
        val valid = input.detections.filter { it.confidence >= minConfidence }
        val out = ArrayList<Announcement>(maxPerFrame)

        // 同类只取一个；先看近处，再看镜头中央，再按估算距离排序。
        val obstacles = valid.filter { it.label in obstacleLabels }
            .sortedWith(compareBy<Detection>(
                { !isNear(it) },
                { isNear(it) && !central(it) },
                { distanceOf(it) }
            ))
            .distinctBy { it.label }

        for (d in obstacles) {
            if (out.size >= maxPerFrame) break
            val dist = distanceOf(d)
            val near = isNear(d)
            val severity: Severity
            val band: Band
            val vibrate: Vibrate
            when {
                near -> {
                    severity = Severity.EMERGENCY
                    band = Band.NEAR
                    vibrate = Vibrate.LONG
                }
                dist <= obstacleWarnM -> {
                    severity = Severity.CRITICAL
                    band = Band.WARN
                    vibrate = Vibrate.SHORT
                }
                else -> continue   // 5 米外不报，避免噪音
            }
            val a = Announcement(
                text = obstacleText(d),
                priority = 1,
                vibrate = vibrate,
                timestampMs = input.timestampMs,
                eventId = "obstacle:${d.label}",
                severity = severity,
                band = band,
                validUntilMs = input.timestampMs +
                    if (severity == Severity.EMERGENCY) emergencyTtlMs else noticeTtlMs,
                allowsCross = false
            )
            val centralNow = central(d)
            // 侧方目标明确移入中央后再打破重复间隔，避免框在边界抖动时连续播报。
            val movedIn = band == Band.NEAR && lastNearWasCentral[d.label] == false &&
                d.bbox.centerX in 0.4f..0.6f
            if (accept(a, input.timestampMs, movedIn)) {
                out += a
                if (band == Band.NEAR) lastNearWasCentral[d.label] = centralNow
            }
        }

        // 2. 红绿灯：看到就记“已观察”，变了才交；交出去才记“已交付”。
        val light = input.trafficLight
        if (light != null && observedLight != null && light != observedLight) {
            // 变灯了：把灯的记账清掉，新颜色要能立刻报，不被上一盏的 2 秒窗口挡住
            deliveredAt.keys.removeAll { it.startsWith("light:") }
            deliveredSeverity.keys.removeAll { it.startsWith("light:") }
        }
        if (light != null) observedLight = light
        if (light != null && light != LightColor.UNKNOWN && light != announcedLight) {
            val a = lightAnnouncement(light, input.timestampMs)
            if (accept(a, input.timestampMs)) {
                out += a
                announcedLight = light
            }
        }

        // 3. 斑马线提示（COCO 里没有斑马线类，目前恒为 false，路线过街走 RouteTracker）。
        if (input.crosswalkDetected && out.size < maxPerFrame) {
            val a = Announcement(
                text = "前方是斑马线",
                priority = 3,
                vibrate = Vibrate.SHORT,
                timestampMs = input.timestampMs,
                eventId = "crosswalk",
                severity = Severity.NOTICE,
                band = Band.NONE,
                validUntilMs = input.timestampMs + noticeTtlMs,
                allowsCross = false
            )
            if (accept(a, input.timestampMs)) out += a
        }

        out.sortWith(compareBy({ it.severity.ordinal }, { bandOrder(it.band) }))
        return out
    }

    // ---------- 内部 ----------

    /**
     * 去重：eventId + band + severity 作为一件事的身份。
     * 同一件事同一带同一严重度，2 秒内不重复；严重度升级直接放行（2.1→2.0 不被挡住）。
     */
    private fun accept(a: Announcement, now: Long, movedIn: Boolean = false): Boolean {
        if (a.validUntilMs <= now) return false
        val key = "${a.eventId}|${a.band}|${a.severity}"
        val last = deliveredAt[key]
        val prev = deliveredSeverity[a.eventId]
        val upgraded = prev != null && a.severity.ordinal < prev.ordinal
        if (last != null && now - last < repeatIntervalMs && !upgraded && !movedIn) return false
        deliveredAt[key] = now
        deliveredSeverity[a.eventId] = a.severity
        return true
    }

    private fun central(d: Detection) = d.bbox.centerX in 0.33f..0.67f

    private fun bandOrder(band: Band): Int = when (band) {
        Band.NEAR -> 0
        Band.WARN -> 1
        Band.FAR -> 2
        Band.NONE -> 3
    }

    private fun lightAnnouncement(color: LightColor, now: Long): Announcement {
        // P0-1：灯色文案不带“可以走”，放行一律要人自己确认。
        val text = when (color) {
            LightColor.RED -> "看到红灯，先停"
            LightColor.YELLOW -> "看到黄灯，先停一下"
            LightColor.GREEN -> "看到绿灯，先确认是面前的人行灯"
            LightColor.UNKNOWN -> "看到红绿灯，看不出颜色"
        }
        val severity = if (color == LightColor.GREEN) Severity.NOTICE else Severity.CRITICAL
        return Announcement(
            text = text,
            priority = 2,
            vibrate = if (color == LightColor.GREEN) Vibrate.SHORT else Vibrate.DOUBLE,
            timestampMs = now,
            eventId = "light:$color",
            severity = severity,
            band = Band.NONE,
            validUntilMs = now + lightTtlMs,
            allowsCross = false
        )
    }

    private fun distanceOf(d: Detection): Float = d.distanceM ?: d.estimatedDistanceFromBox(distanceCalib)

    /** 可信测距优先；大型车辆的无米数大框规则只补充紧急档。 */
    private fun isNear(d: Detection): Boolean =
        distanceOf(d) <= obstacleNearM || d.isUnmeasuredLargeVehicleVisuallyNear()

    /** 障碍物播报文本，如 "前方 2 米有人"、"左前方 3 米有车"。 */
    private fun obstacleText(d: Detection): String {
        val dir = when {
            d.bbox.centerX < 0.33f -> "左前方"
            d.bbox.centerX > 0.67f -> "右前方"
            else -> "前方"
        }
        // 单目框高只用于提示分级。手机视角、物体高度及遮挡均会改变估计。
        if (d.distanceM == null) {
            val proximity = if (isNear(d)) "近处" else ""
            return "$dir${proximity}有${ObjectLabels.zh(d.label)}"
        }
        val dist = distanceOf(d).coerceAtLeast(0.5f)
        val distText = if (dist < 1f) "不到 1 米" else "${dist.toInt()} 米"
        return "$dir $distText 有${ObjectLabels.zh(d.label)}"
    }
}
