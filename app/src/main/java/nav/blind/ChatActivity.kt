package nav.blind

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import nav.blind.databinding.ActivityChatBinding
import nav.blind.service.NavService
import nav.blind.ui.UiPrefs
import nav.blind.ui.createRgbaAnalysis
import nav.blind.ui.widestBackSelector
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** 问问阿珍：对着画面看。识别和回答由 [AjinAsk.listener] 接，这里不调用。 */
class ChatActivity : AppCompatActivity() {

    private lateinit var binding: ActivityChatBinding
    private var cameraProvider: ProcessCameraProvider? = null
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val latestJpeg = AtomicReference<ByteArray?>(null)
    private val frameLock = Any()
    @Volatile
    private var pageSessionId = 0L
    private var lastShotMs = 0L
    private var navService: NavService? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            navService = (binder as? NavService.LocalBinder)?.service
            bound = true
            navService?.setRouteAnnouncementsPaused(true)
            val session = pageSessionId
            if (session != 0L) AjinAsk.listener?.onPageStarted(session)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            navService = null
            bound = false
        }
    }

    private val requestCamera = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (pageSessionId == 0L) return@registerForActivityResult
        if (granted) startCamera() else showAnswer(getString(R.string.qa_need_camera))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.btnBack.setOnClickListener { finish() }
        binding.btnAsk.setOnClickListener {
            val session = pageSessionId
            if (session == 0L) return@setOnClickListener
            val jpeg = synchronized(frameLock) {
                latestJpeg.get()?.copyOf()
            }
            AjinAsk.listener?.onMic(session, jpeg)
        }
    }

    override fun onResume() {
        super.onResume()
        val session = AjinAsk.startPage(this)
        synchronized(frameLock) {
            pageSessionId = session
            latestJpeg.set(null)
        }
        lastShotMs = 0L
        AjinAsk.listener?.onPageStarted(session)
        NavService.start(this)
        if (!bound) {
            bindService(Intent(this, NavService::class.java), connection, Context.BIND_AUTO_CREATE)
        }
        navService?.setRouteAnnouncementsPaused(true)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestCamera.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onPause() {
        val session = synchronized(frameLock) {
            val current = pageSessionId
            pageSessionId = 0L
            latestJpeg.set(null)
            current
        }
        if (session != 0L) AjinAsk.pausePage(this, session)
        navService?.setRouteAnnouncementsPaused(false)
        releaseCamera()
        super.onPause()
    }

    fun showAnswer(text: String) {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            binding.hintLine.visibility = View.GONE
            binding.answerLine.visibility = View.VISIBLE
            binding.answerLine.text = text
            binding.answerLine.contentDescription = text
            binding.answerLine.announceForAccessibility(text)
        }
    }

    private fun startCamera() {
        val session = pageSessionId
        if (session == 0L) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isDestroyed || pageSessionId != session) return@addListener
            val provider = future.get()
            if (pageSessionId != session) return@addListener
            cameraProvider = provider
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }
            val analysis = createRgbaAnalysis(analysisExecutor) { image ->
                captureJpeg(image, session)
            }
            val wide = getSharedPreferences(UiPrefs.FILE, MODE_PRIVATE)
                .getBoolean(UiPrefs.WIDE, true)
            try {
                provider.unbindAll()
                val viewW = binding.previewView.width
                val viewH = binding.previewView.height
                val selector = widestBackSelector(provider, wide)
                if (viewW > 0 && viewH > 0) {
                    val rotation = binding.previewView.display?.rotation ?: Surface.ROTATION_0
                    val viewport = ViewPort.Builder(Rational(viewW, viewH), rotation)
                        .setScaleType(ViewPort.FILL_CENTER)
                        .build()
                    val group = UseCaseGroup.Builder()
                        .addUseCase(preview)
                        .addUseCase(analysis)
                        .setViewPort(viewport)
                        .build()
                    provider.bindToLifecycle(this, selector, group)
                } else {
                    provider.bindToLifecycle(this, selector, preview, analysis)
                }
            } catch (e: Exception) {
                Log.w(TAG, "ask camera", e)
                try {
                    provider.unbindAll()
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview)
                } catch (again: Exception) {
                    Log.w(TAG, "ask camera fallback", again)
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun captureJpeg(image: ImageProxy, session: Long) {
        try {
            if (pageSessionId != session) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastShotMs < 400) return
            lastShotMs = now
            val jpeg = jpegOf(image) ?: return
            synchronized(frameLock) {
                if (pageSessionId == session) latestJpeg.set(jpeg)
            }
        } catch (e: Exception) {
            Log.w(TAG, "frame", e)
        } finally {
            image.close()
        }
    }

    private fun releaseCamera() {
        cameraProvider?.unbindAll()
        cameraProvider = null
        synchronized(frameLock) {
            latestJpeg.set(null)
        }
    }

    override fun onDestroy() {
        synchronized(frameLock) {
            pageSessionId = 0L
            latestJpeg.set(null)
        }
        releaseCamera()
        analysisExecutor.shutdown()
        AjinAsk.detach(this)
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ChatActivity"
    }
}

private fun jpegOf(image: ImageProxy): ByteArray? {
    if (image.planes.isEmpty()) return null
    val plane = image.planes[0]
    val width = image.width
    val height = image.height
    if (plane.pixelStride < 3 || width <= 0 || height <= 0) return null
    val buffer = plane.buffer.duplicate()
    val pixels = IntArray(width * height)
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    for (y in 0 until height) {
        val row = y * rowStride
        for (x in 0 until width) {
            val i = row + x * pixelStride
            if (i + 2 >= buffer.limit()) break
            val r = buffer.get(i).toInt() and 0xff
            val g = buffer.get(i + 1).toInt() and 0xff
            val b = buffer.get(i + 2).toInt() and 0xff
            pixels[y * width + x] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
    var bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    val maxEdge = 960
    if (width > maxEdge || height > maxEdge) {
        val scale = maxEdge.toFloat() / maxOf(width, height)
        val scaled = Bitmap.createScaledBitmap(
            bitmap,
            (width * scale).toInt().coerceAtLeast(1),
            (height * scale).toInt().coerceAtLeast(1),
            true
        )
        bitmap.recycle()
        bitmap = scaled
    }
    val out = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
    bitmap.recycle()
    return out.toByteArray()
}
