package nav.blind.service

/**
 * 保护（障碍检测 + 播报 + 识别）的健康状态机（P0-4）。
 *
 * 纯 Kotlin，不依赖 Android，可在 JVM 上单测。
 * 只有状态真的变了才回调一次，所以“降级/恢复只播一次”由它保证。
 * 顺序就是严重度：模型缺失 > 相机被挡 > 没有画面 > 连续推理出错 > 播报坏了 > 识别坏了 > 正常。
 */
enum class ProtectionState {
    ACTIVE,
    MODEL_FAILED,
    CAMERA_BLOCKED,
    NO_FRAMES,
    INFERENCE_FAILED,
    TTS_FAILED,
    ASR_FAILED,
    STOPPED
}

data class ProtectionSnapshot(
    val state: ProtectionState,
    val detail: String = "",
    val sinceMs: Long = 0L
) {
    /** 保护真的在跑：只有 ACTIVE 才算。 */
    val isActive: Boolean get() = state == ProtectionState.ACTIVE

    /** 给盲人念的一句话。 */
    fun spoken(): String = when (state) {
        ProtectionState.ACTIVE -> "障碍检测正常"
        ProtectionState.MODEL_FAILED -> "障碍模型没装好，障碍检测开不了"
        ProtectionState.CAMERA_BLOCKED -> "相机被挡住了，把手机露出来"
        ProtectionState.NO_FRAMES -> "三秒没有画面，障碍检测停了"
        ProtectionState.INFERENCE_FAILED -> "障碍识别连续出错，先稳一点走"
        ProtectionState.TTS_FAILED -> "语音播报用不了，只能靠震动"
        ProtectionState.ASR_FAILED -> "语音输入暂时用不了，可以用屏幕上的按钮操作"
        ProtectionState.STOPPED -> "障碍检测已停止"
    }
}

class ProtectionHealth(
    private val noFrameTimeoutMs: Long = 3_000L,
    private val errorLimit: Int = 3
) {
    @Volatile
    var snapshot: ProtectionSnapshot = ProtectionSnapshot(ProtectionState.STOPPED, "未请求相机", 0L)
        private set

    /** 状态变化回调；进来了就说明变了，不用自己再去重。 */
    var onChanged: ((ProtectionSnapshot) -> Unit)? = null

    private var started = false
    private var modelMissing = false
    private var cameraBlocked = false
    private var ttsFailed = false
    private var asrFailed = false
    private var noFrames = false
    private var inferenceFailed = false
    private var lastFrameAt = 0L
    private var errorStreak = 0

    val isProtectionActive: Boolean get() = snapshot.state == ProtectionState.ACTIVE

    /** 导航相机真正开始请求后才进入保护运行态。 */
    @Synchronized
    fun start(now: Long) {
        started = true
        noFrames = false
        errorStreak = 0
        lastFrameAt = now
        recompute(now)
    }

    @Synchronized
    fun stop(now: Long) {
        started = false
        set(ProtectionState.STOPPED, "已停止", now)
    }

    /** 模型缺失是终态：只要它成立，永远不可能是 ACTIVE。 */
    @Synchronized
    fun onModelMissing(now: Long) {
        modelMissing = true
        recompute(now)
    }

    /** 一帧推理成功。 */
    @Synchronized
    fun onFrameOk(now: Long) {
        lastFrameAt = now
        errorStreak = 0
        noFrames = false
        inferenceFailed = false
        recompute(now)
    }

    @Synchronized
    fun onInferenceFailed(now: Long) {
        errorStreak++
        if (errorStreak >= errorLimit) inferenceFailed = true
        recompute(now)
    }

    @Synchronized
    fun onCameraBlocked(blocked: Boolean, now: Long) {
        cameraBlocked = blocked
        if (blocked) {
            noFrames = false
        } else {
            lastFrameAt = now
        }
        recompute(now)
    }

    @Synchronized
    fun onTtsFailed(now: Long) {
        ttsFailed = true
        recompute(now)
    }

    /** 播报恢复成功，清掉 TTS_FAILED。 */
    @Synchronized
    fun onTtsOk(now: Long) {
        if (!ttsFailed) return
        ttsFailed = false
        recompute(now)
    }

    @Synchronized
    fun onAsrFailed(now: Long) {
        asrFailed = true
        recompute(now)
    }

    @Synchronized
    fun onAsrOk(now: Long) {
        if (!asrFailed) return
        asrFailed = false
        recompute(now)
    }

    /** watchdog：由服务每秒调一次。没有画面超过阈值就降级。 */
    @Synchronized
    fun tick(now: Long) {
        if (!started || modelMissing) return
        if (cameraBlocked || noFrames) return
        if (lastFrameAt > 0 && now - lastFrameAt > noFrameTimeoutMs) {
            noFrames = true
            recompute(now)
        }
    }

    private fun recompute(now: Long) {
        // 未请求相机时只记录模型/音频故障，不改变对外保护状态。
        if (!started) return
        when {
            modelMissing -> set(ProtectionState.MODEL_FAILED, "模型没装好", now)
            cameraBlocked -> set(ProtectionState.CAMERA_BLOCKED, "相机被挡住", now)
            noFrames -> set(ProtectionState.NO_FRAMES, "没有画面", now)
            inferenceFailed -> set(ProtectionState.INFERENCE_FAILED, "识别连续出错", now)
            ttsFailed -> set(ProtectionState.TTS_FAILED, "语音播报用不了", now)
            asrFailed -> set(ProtectionState.ASR_FAILED, "语音识别用不了", now)
            else -> set(ProtectionState.ACTIVE, "", now)
        }
    }

    private fun set(state: ProtectionState, detail: String, now: Long) {
        if (snapshot.state == state && snapshot.detail == detail) return
        snapshot = ProtectionSnapshot(state, detail, now)
        onChanged?.invoke(snapshot)
    }
}
