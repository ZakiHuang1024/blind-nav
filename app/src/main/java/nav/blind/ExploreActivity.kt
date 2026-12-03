package nav.blind

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import nav.blind.audio.AndroidAudioFocus
import nav.blind.audio.AndroidTtsSink
import nav.blind.audio.AudioBus
import nav.blind.audio.SpeechPriority
import nav.blind.audio.SpeechRequest
import nav.blind.databinding.ActivityExploreBinding
import nav.blind.decision.DecisionEngine
import nav.blind.decision.Severity
import nav.blind.decision.Vibrate
import nav.blind.feedback.Announcer
import nav.blind.ml.SceneSummary
import nav.blind.ml.YoloDetector
import nav.blind.pipeline.NavPipeline
import nav.blind.service.ProtectionHealth
import nav.blind.service.ProtectionState
import nav.blind.ui.UiPrefs
import nav.blind.ui.createRgbaAnalysis
import nav.blind.ui.widestBackSelector
import java.util.concurrent.Executors

/** User-initiated foreground camera session. No route, microphone, or backend is needed. */
class ExploreActivity : AppCompatActivity() {
    private lateinit var binding: ActivityExploreBinding
    private lateinit var speaker: Announcer
    private lateinit var bus: AudioBus
    private val analyzer = Executors.newSingleThreadExecutor()
    private var session = 0
    private var pipeline: NavPipeline? = null
    private var provider: ProcessCameraProvider? = null
    private var scene: SceneSummary? = null
    private var hasFrame = false
    private var stateMessage = ""
    private var speechProblem = false
    private val clearResult = Runnable { binding.result.visibility = View.GONE }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) startIfReady() else showPermission()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityExploreBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setAccessibilityHeading(binding.exploreHeading, true)
        speaker = Announcer(this)
        bus = AudioBus(AndroidTtsSink(speaker), focus = AndroidAudioFocus(this))
        speaker.onTtsBroken = { speechProblem = true; renderStatus() }
        speaker.onTtsWorking = { if (speechProblem) { speechProblem = false; renderStatus() } }
        binding.end.setOnClickListener { finish() }
        binding.describe.setOnClickListener {
            if (hasCamera()) {
                if (pipeline == null) startIfReady() else describe()
            } else if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                permission.launch(Manifest.permission.CAMERA)
            } else {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
        if (!hasCamera() && savedInstanceState == null) permission.launch(Manifest.permission.CAMERA)
    }

    override fun onStart() {
        super.onStart()
        if (hasCamera()) startCameraSession() else showPermission()
    }

    private fun hasCamera() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED

    private fun startIfReady() {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && pipeline == null) startCameraSession()
    }

    private fun showPermission() {
        stateMessage = "需要相机权限才能识别眼前物品"
        renderStatus()
        binding.describe.text = "允许使用相机"
    }

    private fun renderStatus() {
        val text = if (speechProblem) "$stateMessage。语音暂不可用，请留意震动" else stateMessage
        if (binding.status.text != text) binding.status.text = text
    }

    private fun startCameraSession() {
        // 退出或重启后，上一会话排入主线程的回调可能仍会到达。
        val id = ++session
        binding.describe.setText(R.string.describe_scene)
        stateMessage = "正在等待相机画面"
        renderStatus()
        val detector = YoloDetector.createFromAsset(this)
        if (detector == null) {
            showFailure("识别模型无法打开，请重新安装完整测试包")
            return
        }
        val health = ProtectionHealth()
        val pipe = NavPipeline(detector, DecisionEngine(), speaker, health)
        pipeline = pipe
        health.onChanged = { snapshot ->
            runOnUiThread {
                if (id == session && snapshot.state != ProtectionState.STOPPED) {
                    if (snapshot.isActive) {
                        if (hasFrame) setState("正在识别周围物品")
                    } else {
                        scene = null
                        binding.description.visibility = View.GONE
                        hasFrame = false
                        bus.stopAll()
                        clearResult.run()
                        setState(snapshot.spoken())
                    }
                }
            }
        }
        pipe.onUsableFrame = { detections, time ->
            val frame = SceneSummary(detections, time)
            runOnUiThread {
                if (id == session) {
                    scene = frame
                    if (!hasFrame) {
                        hasFrame = true
                        setState("正在识别周围物品")
                    }
                }
            }
        }
        pipe.onAnnouncements = { list ->
            runOnUiThread {
                if (id == session) {
                    list.filter { it.priority == 1 && it.validUntilMs > System.currentTimeMillis() }.forEach {
                        val near = it.severity == Severity.EMERGENCY
                        val text = if (near) "留意，" + it.text else it.text
                        val priority = if (near) SpeechPriority.EMERGENCY else SpeechPriority.SAFETY
                        say(SpeechRequest(text, priority, it.vibrate, validUntilMs = it.validUntilMs))
                    }
                }
            }
        }
        pipe.start()
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (id != session) return@addListener
            try {
                val camera = future.get()
                provider = camera
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(binding.preview.surfaceProvider) }
                val analysis = createRgbaAnalysis(analyzer, pipe::onFrame)
                val wide = getSharedPreferences(UiPrefs.FILE, MODE_PRIVATE).getBoolean(UiPrefs.WIDE, true)
                camera.bindToLifecycle(this, widestBackSelector(camera, wide), preview, analysis)
            } catch (e: Exception) {
                stopSession()
                showFailure("相机无法打开，请关闭占用相机的应用后重试")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun showFailure(message: String) {
        binding.describe.text = "重新开始识别"
        setState(message)
    }

    private fun setState(message: String) {
        if (stateMessage == message) return
        stateMessage = message
        renderStatus()
        say(SpeechRequest(message, SpeechPriority.SAFETY, Vibrate.SHORT))
    }

    private fun describe() {
        val now = System.currentTimeMillis()
        val frame = scene
        val text = frame?.describe(now) ?: stateMessage
        val expiry = frame?.expiresAtMs?.takeIf { it > now } ?: (now + 2_000L)
        // Keep the manually requested snapshot readable while new obstacle alerts arrive.
        binding.description.text = "上次按键时，$text"
        binding.description.visibility = View.VISIBLE
        say(SpeechRequest(text, SpeechPriority.DIALOG, validUntilMs = expiry))
    }

    private fun say(request: SpeechRequest) {
        val now = System.currentTimeMillis()
        if (request.expired(now)) return
        val currentRank = bus.current?.priority?.rank ?: Int.MAX_VALUE
        if (request.priority.isSafety && request.priority.rank <= currentRank) {
            binding.result.removeCallbacks(clearResult)
            binding.result.text = request.text
            binding.result.visibility = View.VISIBLE
            binding.result.postDelayed(clearResult, minOf(3500L, request.validUntilMs - now))
        }
        if (speaker.canAcceptSpeech) {
            bus.speak(request)
        } else {
            speaker.vibrate(request.vibrate)
            binding.status.announceForAccessibility(request.text)
        }
    }

    private fun stopSession() {
        session++
        provider?.unbindAll()
        provider = null
        pipeline?.shutdown()
        pipeline = null
        hasFrame = false
        scene = null
        binding.result.removeCallbacks(clearResult)
        clearResult.run()
        binding.description.visibility = View.GONE
        bus.stopAll()
    }

    override fun onStop() {
        stopSession()
        super.onStop()
    }

    override fun onDestroy() {
        analyzer.shutdown()
        bus.shutdown()
        speaker.shutdown()
        super.onDestroy()
    }
}
