package nav.blind.pipeline

import androidx.annotation.OptIn
import androidx.camera.view.TransformExperimental
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import androidx.camera.core.ImageProxy
import androidx.camera.view.transform.ImageProxyTransformFactory
import androidx.camera.view.transform.OutputTransform
import nav.blind.decision.Announcement
import nav.blind.decision.DecisionEngine
import nav.blind.decision.DecisionInput
import nav.blind.decision.Detection
import nav.blind.decision.ObjectLabels
import nav.blind.decision.Severity
import nav.blind.feedback.Announcer
import nav.blind.ml.YoloDetector
import nav.blind.service.ProtectionHealth
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 视觉流水线：
 * 相机帧 -> 节流(目标 ~12.5fps) -> 后台单线程 TFLite 推理 -> DecisionEngine -> 播报层。
 *
 * - 推理线程只有一个，保证帧不进 OVERLAP。
 * - 上一帧还在推理时，新帧直接丢弃（丢帧优于积压）。
 * - DecisionEngine 全程同一个实例，start() 时 reset()。
 * - P0-4：首帧、推理失败、无帧（watchdog）都报给 [ProtectionHealth]，
 *   不让“检测停了但还在报没事”这种情况静默发生。
 */
@OptIn(TransformExperimental::class)
class NavPipeline(
    private val detector: YoloDetector,
    private val decisionEngine: DecisionEngine,
    private val announcer: Announcer,
    private val health: ProtectionHealth? = null,
    private val targetFps: Int = 12
) {
    private val inferenceExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "blind-nav-infer").apply { priority = Thread.NORM_PRIORITY + 1 }
    }

    private val watchdog: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()

    private val busy = AtomicBoolean(false)
    private val minIntervalNs = 1_000_000_000L / targetFps.coerceIn(1, 30)
    private var lastSubmitNs = 0L

    @Volatile
    private var running = false

    /**
     * 调试叠层回调。在推理线程调用，参数为检测结果、分析帧到视图的源变换、旋转后的宽高。
     * 不参与 [DecisionEngine.decideAll]。
     */
    @Volatile
    var onDetections: ((List<Detection>, OutputTransform?, Int, Int) -> Unit)? = null

    /** 非空时由导航会话逐条决定怎么说，流水线不再自己播。 */
    @Volatile
    var onAnnouncements: ((List<Announcement>) -> Unit)? = null

    /** 镜头被挡住或恢复时回调。挡住期间不把障碍交给决策层。 */
    @Volatile
    var onCameraBlocked: ((Boolean) -> Unit)? = null

    @Volatile
    var onUsableFrame: ((List<Detection>, Long) -> Unit)? = null

    private var darkStreak = 0
    private var cameraBlocked = false
    private var sawFirstFrame = false

    fun start() {
        running = true
        sawFirstFrame = false
        decisionEngine.reset()
        lastSubmitNs = 0L
        health?.start(System.currentTimeMillis())
        try {
            watchdog.scheduleWithFixedDelay({
                try {
                    health?.tick(System.currentTimeMillis())
                } catch (e: Exception) {
                    Log.w(TAG, "watchdog", e)
                }
            }, 1L, 1L, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "watchdog start failed", e)
        }
    }

    fun stop() {
        running = false
    }

    /** 由 CameraX 分析线程回调。 */
    fun onFrame(image: ImageProxy) {
        if (!running) {
            image.close()
            return
        }
        val now = System.nanoTime()
        // 节流：未到间隔 或 上一帧还在推理 -> 丢帧
        if (now - lastSubmitNs < minIntervalNs || !busy.compareAndSet(false, true)) {
            image.close()
            return
        }
        lastSubmitNs = now

        val frameAtMs = System.currentTimeMillis()
        val rotation = image.imageInfo.rotationDegrees
        val rotW = if (rotation % 180 == 0) image.width else image.height
        val rotH = if (rotation % 180 == 0) image.height else image.width
        val sourceTransform = if (onDetections != null) captureTransform(image) else null

        val bitmap = try {
            image.toBitmapRotated()
        } catch (e: Exception) {
            Log.w(TAG, "frame convert failed", e)
            null
        } finally {
            image.close()
        }

        if (bitmap == null) {
            health?.onInferenceFailed(System.currentTimeMillis())
            busy.set(false)
            return
        }

        val task = Runnable {
            try {
                processFrame(bitmap, sourceTransform, rotW, rotH, frameAtMs)
            } catch (e: Exception) {
                Log.w(TAG, "inference failed", e)
                health?.onInferenceFailed(System.currentTimeMillis())
            } finally {
                bitmap.recycle()
                busy.set(false)
            }
        }
        try {
            inferenceExecutor.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            bitmap.recycle()
            busy.set(false)
        }
    }

    private fun captureTransform(image: ImageProxy): OutputTransform? {
        return try {
            ImageProxyTransformFactory().apply { isUsingRotationDegrees = true }
                .getOutputTransform(image)
        } catch (e: Exception) {
            Log.w(TAG, "output transform failed", e)
            null
        }
    }

    private fun processFrame(
        bitmap: Bitmap,
        sourceTransform: OutputTransform?,
        rotW: Int,
        rotH: Int,
        frameAtMs: Long
    ) {
        if (!running) return
        val result = detector.detect(bitmap)
        if (!running) return
        if (!sawFirstFrame) {
            sawFirstFrame = true
            Log.i(TAG, "first frame ok")
        }
        val blocked = watchCamera(bitmap)
        val nowMs = System.currentTimeMillis()
        health?.onFrameOk(nowMs)
        health?.onCameraBlocked(blocked, nowMs)

        val detections: List<Detection> = result.detections
        onDetections?.invoke(detections, sourceTransform, rotW, rotH)
        if (blocked || !running) return

        onUsableFrame?.invoke(detections, frameAtMs)
        val announcements = decisionEngine.decideAll(
            DecisionInput(
                detections = detections,
                trafficLight = result.trafficLight,
                // 斑马线类 COCO 里没有；过马路改由路线步骤触发
                crosswalkDetected = false,
                timestampMs = frameAtMs
            )
        )
        if (announcements.isEmpty()) return
        for (a in announcements) {
            Log.i(TAG, "announce ${ObjectLabels.spokenChinese(a.text)} [${a.eventId}/${a.severity}]")
        }
        val sink = onAnnouncements
        if (sink != null) {
            sink.invoke(announcements)
        } else {
            // 没有会话接管时按严重度先后直接播，最少保证最急的那条出去
            val ordered = announcements.sortedBy { if (it.severity == Severity.EMERGENCY) 0 else 1 }
            for (a in ordered) announcer.post(a)
        }
    }

    /** 镜头贴住或塞在袋子里时画面接近全黑。夜路不会这么黑，所以阈值压得很低。 */
    private fun watchCamera(bitmap: Bitmap): Boolean {
        val luma = meanLuma(bitmap)
        if (luma < 8) {
            darkStreak++
            if (!cameraBlocked && darkStreak >= 12) {
                cameraBlocked = true
                onCameraBlocked?.invoke(true)
            }
        } else {
            darkStreak = 0
            if (cameraBlocked) {
                cameraBlocked = false
                onCameraBlocked?.invoke(false)
            }
        }
        return cameraBlocked
    }

    private fun meanLuma(bitmap: Bitmap): Int {
        val width = bitmap.width
        val height = bitmap.height
        if (width == 0 || height == 0) return 255
        var sum = 0L
        var count = 0
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                val color = bitmap.getPixel(x, y)
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF
                sum += (r * 3 + g * 6 + b) / 10
                count++
                x += 32
            }
            y += 32
        }
        return if (count == 0) 255 else (sum / count).toInt()
    }

    fun shutdown() {
        running = false
        try {
            watchdog.shutdownNow()
        } catch (e: Exception) {
            Log.w(TAG, "watchdog shutdown", e)
        }
        // Close on the same worker after any in-flight native inference returns.
        inferenceExecutor.execute { detector.close() }
        inferenceExecutor.shutdown()
        health?.stop(System.currentTimeMillis())
    }

    companion object {
        private const val TAG = "NavPipeline"
    }
}

/** ImageProxy(RGBA_8888) -> 顺时针旋转后的 Bitmap（适配传感器方向）。 */
private fun ImageProxy.toBitmapRotated(): Bitmap {
    // OUTPUT_IMAGE_FORMAT_RGBA_8888：planes[0] 是逐像素 RGBA。行距可能大于 width*4，不能整段拷贝。
    val plane = planes[0]
    val buffer = plane.buffer
    val pixelStride = plane.pixelStride
    val rowStride = plane.rowStride
    val raw = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    buffer.rewind()
    if (pixelStride == 4 && rowStride == width * 4) {
        raw.copyPixelsFromBuffer(buffer)
    } else {
        val pixels = IntArray(width * height)
        var out = 0
        for (y in 0 until height) {
            val row = y * rowStride
            for (x in 0 until width) {
                val i = row + x * pixelStride
                val r = buffer.get(i).toInt() and 0xFF
                val g = buffer.get(i + 1).toInt() and 0xFF
                val b = buffer.get(i + 2).toInt() and 0xFF
                val a = buffer.get(i + 3).toInt() and 0xFF
                pixels[out++] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        raw.setPixels(pixels, 0, width, 0, 0, width, height)
    }

    val rotation = imageInfo.rotationDegrees
    if (rotation == 0) return raw
    val m = Matrix().apply { postRotate(rotation.toFloat()) }
    val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    if (rotated !== raw) raw.recycle()
    return rotated
}
