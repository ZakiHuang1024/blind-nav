package nav.blind.ui

import androidx.camera.core.ImageAnalysis
import java.util.concurrent.Executor

/** 三个相机入口均消费最新的 RGBA 帧。分析器负责在每条返回路径上关闭 ImageProxy。 */
internal fun createRgbaAnalysis(executor: Executor, analyzer: ImageAnalysis.Analyzer): ImageAnalysis =
    ImageAnalysis.Builder()
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        .build()
        .also { it.setAnalyzer(executor, analyzer) }
