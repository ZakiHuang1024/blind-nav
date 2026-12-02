package nav.blind.ml

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import nav.blind.decision.Bbox
import nav.blind.decision.Detection
import nav.blind.decision.estimatedDistanceFromBox
import nav.blind.decision.LightColor
import kotlin.math.max
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * YOLO11n TFLite 推理封装。非线程安全：每次推理请在同一后台线程串行调用。
 *
 * 输入：[1, H, W, 3] float，像素 0..1（YOLO 导出通常要求 /255）。
 * 输出：见 [YoloDecoder]。
 */
class YoloDetector(
    private val interpreter: Interpreter,
    private val inputSize: Int = 640,
    private val confThreshold: Float = 0.35f
) {

    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(4 * inputSize * inputSize * 3).order(ByteOrder.nativeOrder())

    private val pixels = IntArray(inputSize * inputSize)

    private val outputShape = interpreter.getOutputTensor(0).shape()
    private val rows = outputShape[1]
    private val cols = outputShape[2]
    private val output = ByteBuffer.allocateDirect(rows * cols * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
    private val outputFloats = output.asFloatBuffer()
    private val flat = FloatArray(rows * cols)

    /** 推理结果 */
    data class Result(
        val detections: List<Detection>,
        val trafficLight: LightColor?
    )

    /**
     * @param bitmap 任意尺寸的相机帧。按长边等比缩进 inputSize 正方形，余边填灰，
     * 避免直接拉伸把红绿灯和车压变形。框再映射回原图。
     */
    fun detect(bitmap: Bitmap): Result {
        val fitted = letterbox(bitmap)
        fitted.bitmap.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
        fitted.bitmap.recycle()

        inputBuffer.rewind()
        for (p in pixels) {
            inputBuffer.putFloat(((p shr 16) and 0xFF) / 255f)
            inputBuffer.putFloat(((p shr 8) and 0xFF) / 255f)
            inputBuffer.putFloat((p and 0xFF) / 255f)
        }
        inputBuffer.rewind()

        output.rewind()
        interpreter.run(inputBuffer, output)
        outputFloats.rewind()
        outputFloats.get(flat)

        val decoded = YoloDecoder.decode(
            flat, rows, cols, confThreshold, inputSize = inputSize.toFloat()
        )
        val detections = decoded.mapNotNull { unletterbox(it, fitted) }
        return Result(detections, detectTrafficLight(bitmap, detections))
    }

    private data class Letterbox(
        val bitmap: Bitmap,
        val padX: Float,
        val padY: Float
    )

    private fun letterbox(src: Bitmap): Letterbox {
        val scale = inputSize.toFloat() / max(src.width, src.height)
        val newW = (src.width * scale).toInt().coerceAtLeast(1)
        val newH = (src.height * scale).toInt().coerceAtLeast(1)
        val padX = (inputSize - newW) / 2f
        val padY = (inputSize - newH) / 2f
        val canvas = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
        val draw = Canvas(canvas)
        draw.drawColor(Color.rgb(114, 114, 114))
        val scaled = Bitmap.createScaledBitmap(src, newW, newH, true)
        draw.drawBitmap(scaled, padX, padY, null)
        if (scaled !== src) scaled.recycle()
        return Letterbox(canvas, padX, padY)
    }

    /** 模型框是相对 640 画布的 0..1，减掉灰边后回到原图。 */
    private fun unletterbox(detection: Detection, fitted: Letterbox): Detection? {
        val spanX = (inputSize - 2f * fitted.padX).coerceAtLeast(1f)
        val spanY = (inputSize - 2f * fitted.padY).coerceAtLeast(1f)
        val box = detection.bbox
        fun mx(v: Float) = ((v * inputSize - fitted.padX) / spanX).coerceIn(0f, 1f)
        fun my(v: Float) = ((v * inputSize - fitted.padY) / spanY).coerceIn(0f, 1f)
        val left = mx(box.left)
        val top = my(box.top)
        val right = mx(box.right)
        val bottom = my(box.bottom)
        if (right - left < 0.01f || bottom - top < 0.01f) return null
        return detection.copy(bbox = Bbox(left, top, right, bottom))
    }

    /**
     * 多盏红绿灯只把最近的一盏交给决策层。
     * 距离和 DecisionEngine 一样按框高粗估（越大越近），其余灯只留在检测列表里画框。
     */
    private fun detectTrafficLight(source: Bitmap, detections: List<Detection>): LightColor? {
        val lights = detections.filter { it.label == "traffic light" }
        if (lights.isEmpty()) return null
        val nearest = lights.minBy { it.distanceM ?: it.estimatedDistanceFromBox() }
        return TrafficLightColorSampler.sample(source, nearest.bbox)
    }

    fun close() = interpreter.close()

    companion object {
        fun create(
            modelPath: String,
            inputSize: Int = 640,
            confThreshold: Float = 0.35f
        ): YoloDetector {
            val model = loadModelFile(modelPath)
            val options = Interpreter.Options().apply {
                setNumThreads(2)
            }
            return YoloDetector(Interpreter(model, options), inputSize, confThreshold)
        }

        /** 直接从 assets 加载（资产已 noCompress tflite，可直接 memory-map）。 */
        fun createFromAsset(
            context: android.content.Context,
            assetName: String = "yolo11n.tflite",
            inputSize: Int = 640,
            confThreshold: Float = 0.35f
        ): YoloDetector? {
            return try {
                val model = context.assets.openFd(assetName).use { descriptor ->
                    FileInputStream(descriptor.fileDescriptor).use { input ->
                        input.channel.map(FileChannel.MapMode.READ_ONLY, descriptor.startOffset, descriptor.declaredLength)
                    }
                }
                val options = Interpreter.Options().apply { setNumThreads(2) }
                YoloDetector(Interpreter(model, options), inputSize, confThreshold)
            } catch (e: Exception) {
                android.util.Log.w("YoloDetector", "load asset $assetName failed", e)
                null
            }
        }

        private fun loadModelFile(assetPath: String): MappedByteBuffer {
            FileInputStream(assetPath).use { input ->
                val channel: FileChannel = input.channel
                return channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size())
            }
        }
    }
}
