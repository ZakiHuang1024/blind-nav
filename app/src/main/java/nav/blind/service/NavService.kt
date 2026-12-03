package nav.blind.service

import androidx.annotation.OptIn
import androidx.camera.view.TransformExperimental
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.camera.core.ImageProxy
import androidx.camera.view.transform.OutputTransform
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import nav.blind.BuildConfig
import nav.blind.R
import nav.blind.AjinAsk
import nav.blind.ajin.AjinAskController
import nav.blind.audio.AndroidAudioFocus
import nav.blind.audio.AndroidTtsSink
import nav.blind.audio.AudioBus
import nav.blind.audio.CloudTtsSink
import nav.blind.audio.OpenAiCompatibleTtsSink
import nav.blind.audio.SpeechPriority
import nav.blind.audio.SpeechRequest
import nav.blind.audio.SpeechSink
import nav.blind.decision.Announcement
import nav.blind.decision.DecisionEngine
import nav.blind.decision.Detection
import nav.blind.decision.Vibrate
import nav.blind.feedback.Announcer
import nav.blind.ml.YoloDetector
import nav.blind.pipeline.NavPipeline
import nav.blind.voice.AndroidAsrStream
import nav.blind.voice.AsrStream
import nav.blind.voice.VoiceEngine
import nav.blind.voice.VolcAsrStream

/**
 * 前台 + 绑定服务：
 * - 前台保活（CameraX 在 Activity 侧绑定预览与分析，Service 存活不被回收）。
 * - 绑定后通过 [LocalBinder] 拿到实例，把 CameraX 的帧交给 [onFrame]。
 *
 * 一个会话只 new 一个 DecisionEngine，start 时 reset()，stop/destroy 时释放。
 *
 * 2026-12-02（P0-4）：
 * - 先建播报器再加载模型，模型失败也保留播报器，降级要说得出话；
 * - [ProtectionHealth] 管状态，状态变了才播一次，通知跟着状态走；
 * - 播报失败走 onError，不再把失败当“念完了”。
 */
class NavService : Service() {

    companion object {
        private const val TAG = "NavService"
        private const val CHANNEL_ID = "blind_nav_channel"
        private const val NOTIF_ID = 1001

        fun start(context: Context) {
            // Both screens also bind while visible. Without camera permission the bound
            // service can provide route/dialog audio, but cannot start a camera FGS on API 34.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
            ) return
            val intent = Intent(context, NavService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NavService::class.java))
        }
    }

    inner class LocalBinder : Binder() {
        val service: NavService get() = this@NavService
    }

    private val binder = LocalBinder()

    private var pipeline: NavPipeline? = null
    private var announcer: Announcer? = null
    private var detector: YoloDetector? = null
    private var health: ProtectionHealth? = null

    // 全双工 v1：单一音频出口 + 服务级语音引擎（麦克风不跟 Activity 走）
    private var audioBus: AudioBus? = null
    private var voiceEngine: VoiceEngine? = null
    private var asrStream: AsrStream? = null
    private var audioFocus: AndroidAudioFocus? = null
    private var ajinController: AjinAskController? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var announcementListener: ((List<Announcement>) -> Unit)? = null
    private val healthListeners = java.util.concurrent.CopyOnWriteArrayList<(ProtectionSnapshot) -> Unit>()
    private val utteranceListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
    private val listenFailureListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
    private val bargeInListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private var hadDegrade = false
    private var foreground = false
    private var cameraMonitoringStarted = false

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        // 先建播报器：模型没装好也要能说出“障碍检测开不了”
        val announcer = Announcer(this)
        this.announcer = announcer

        val health = ProtectionHealth()
        this.health = health
        announcer.onTtsBroken = { reason ->
            Log.w(TAG, "tts broken: $reason")
            health.onTtsFailed(System.currentTimeMillis())
        }
        announcer.onTtsWorking = { health.onTtsOk(System.currentTimeMillis()) }
        health.onChanged = { snapshot -> mainHandler.post { if (this.health === health) onHealthChanged(snapshot) } }

        initAudio(announcer)
        ajinController = AjinAskController(this)
        AjinAsk.listener = ajinController
        initPipeline()
    }

    /**
     * 全双工 v1：所有出声走 [AudioBus]，所有收音走 [VoiceEngine]。
     * 云端 TTS 只在 Key/音色都配好时才挂上来；挂了也只会服务 DIALOG/ROUTE，
     * 安全类由 AudioBus 锁死走本地离线 TTS。
     */
    private fun initAudio(announcer: Announcer) {
        if (audioBus != null) return

        val focus = AndroidAudioFocus(this)
        audioFocus = focus

        val bus = AudioBus(
            local = AndroidTtsSink(announcer),
            cloud = buildCloudTts(),
            focus = focus
        )
        bus.onFallback = { reason -> Log.w(TAG, "cloud tts fallback: $reason") }
        audioBus = bus

        val stream = buildAsrStream()
        asrStream = stream

        val engine = VoiceEngine(
            bus = bus,
            asr = stream,
            post = { delayMs, block -> mainHandler.postDelayed(block, delayMs) }
        )
        engine.onUtterance = { text ->
            utteranceListeners.forEach { listener ->
                try {
                    listener(text)
                } catch (e: Exception) {
                    Log.w(TAG, "utterance listener failed", e)
                }
            }
        }
        engine.onListenFailed = { reason ->
            health?.onAsrFailed(System.currentTimeMillis())
            listenFailureListeners.forEach { listener ->
                try {
                    listener(reason)
                } catch (e: Exception) {
                    Log.w(TAG, "listen failure listener failed", e)
                }
            }
        }
        // 唤醒词钩子（审查 P1-10）：本版只留事件位，不触发任何动作
        engine.onWakeCandidate = { text -> Log.i(TAG, "wake candidate: ${text.take(12)}") }
        engine.onLog = { line -> Log.i(TAG, "voice: $line") }
        engine.onBargeIn = { _ ->
            bargeInListeners.forEach { listener ->
                try {
                    listener()
                } catch (e: Exception) {
                    Log.w(TAG, "barge-in listener failed", e)
                }
            }
        }
        voiceEngine = engine
    }

    /**
     * 有 Key 就上火山流式识别（常驻麦，播报中也能听），没有就退回系统识别（半双工）。
     * 火山那边 401/403（服务没开通）会自动降级，见 [VolcAsrStream]。
     */
    private fun buildAsrStream(): AsrStream {
        val key = BuildConfig.SPEECH_API_KEY
        if (key.isBlank()) {
            Log.i(TAG, "asr: system recognizer (no speech key)")
            return AndroidAsrStream(this)
        }
        return VolcAsrStream(
            context = this,
            apiKey = key,
            resourceId = BuildConfig.SPEECH_ASR_RESOURCE_ID,
            url = BuildConfig.SPEECH_ASR_URL,
            post = { block -> mainHandler.post(block) }
        )
    }

    /** 优先使用显式配置的 OpenAI 兼容端点，否则保留原有火山协议。 */
    private fun buildCloudTts(): SpeechSink? {
        val openUrl = BuildConfig.OPEN_TTS_URL.trim()
        if (openUrl.isNotEmpty()) {
            val model = BuildConfig.OPEN_TTS_MODEL.trim()
            val voice = BuildConfig.OPEN_TTS_VOICE.trim()
            if (model.isBlank() || voice.isBlank()) {
                Log.w(TAG, "open tts off: model or voice empty")
                return null
            }
            Log.i(TAG, "cloud tts: openai-compatible model=$model")
            return OpenAiCompatibleTtsSink(
                endpoint = openUrl,
                // 商业语音 Key 只属于原火山通道，禁止复用于开放 TTS 服务。
                apiKey = "",
                model = model,
                voice = voice
            )
        }

        val key = BuildConfig.SPEECH_API_KEY
        val voice = BuildConfig.SPEECH_TTS_VOICE
        if (key.isBlank() || voice.isBlank()) {
            Log.i(TAG, "cloud tts off: key or voice empty")
            return null
        }
        return CloudTtsSink(
            apiKey = key,
            voice = voice,
            resourceId = BuildConfig.SPEECH_TTS_RESOURCE_ID,
            url = BuildConfig.SPEECH_TTS_HTTP_URL
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat(buildNotification(health?.snapshot))
        foreground = true
        return START_NOT_STICKY
    }

    /**
     * Android 14 起，声明了 microphone 类型就必须在启动时按实际权限决定类型，
     * 否则没给麦克风权限时会直接抛 SecurityException。给了才带 microphone。
     */
    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (mic) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(NOTIF_ID, notification, types)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun initPipeline() {
        if (pipeline != null || detector != null) return

        val detector = YoloDetector.createFromAsset(this)
        if (detector == null) {
            Log.e(TAG, "模型未就绪：assets/yolo11n.tflite 缺失或加载失败")
            // 模型缺失是终态：不建流水线，健康状态永远不 ACTIVE
            health?.onModelMissing(System.currentTimeMillis())
            return
        }
        this.detector = detector

        val speaker = announcer ?: Announcer(this).also { announcer = it }
        val pipeline = NavPipeline(
            detector = detector,
            decisionEngine = DecisionEngine(),   // 会话唯一实例
            announcer = speaker,
            health = health
        )
        pipeline.onAnnouncements = announcementListener
        this.pipeline = pipeline
    }

    /**
     * 导航页面真正开始请求相机时调用；无相机权限时不要调用。
     * 问答/目的地准备阶段不应启动相机 watchdog。
     * 幂等，重复调用不会重复启动流水线或 watchdog。
     */
    @Synchronized
    fun requestCameraMonitoring() {
        if (cameraMonitoringStarted) return
        cameraMonitoringStarted = true
        initPipeline()
        val p = pipeline
        if (p != null) {
            p.start()
        } else {
            // 模型缺失时没有流水线，也要让健康状态从“未请求相机”进入 MODEL_FAILED。
            health?.start(System.currentTimeMillis())
        }
    }

    /** CameraX 分析回调转交进来的帧。 */
    fun onFrame(image: ImageProxy) {
        val p = pipeline
        if (p != null) p.onFrame(image) else image.close()
    }

    /**
     * 调试检测框。listener 在推理线程回调，界面自己切回主线程。
     * 传 null 关闭。不影响决策与播报。
     */
    @OptIn(TransformExperimental::class)
    fun setDetectionListener(
        listener: ((List<Detection>, OutputTransform?, Int, Int) -> Unit)?
    ) {
        pipeline?.onDetections = listener
    }

    /** 一次交付一帧的整张公告列表（P0-2）。 */
    fun setAnnouncementListener(listener: ((List<Announcement>) -> Unit)?) {
        announcementListener = listener
        pipeline?.onAnnouncements = listener
    }

    fun setCameraBlockedListener(listener: ((Boolean) -> Unit)?) {
        pipeline?.onCameraBlocked = listener
    }

    fun setHealthListener(listener: ((ProtectionSnapshot) -> Unit)?) {
        healthListeners.clear()
        if (listener != null) addHealthListener(listener)
    }

    /** 可以有多个观察者（会话一个、界面一个），加进来立刻收到一次当前状态。 */
    fun addHealthListener(listener: (ProtectionSnapshot) -> Unit) {
        if (!healthListeners.contains(listener)) healthListeners += listener
        listener(health?.snapshot ?: ProtectionSnapshot(ProtectionState.STOPPED))
    }

    fun removeHealthListener(listener: (ProtectionSnapshot) -> Unit) {
        healthListeners.remove(listener)
    }

    /** 旧签名：按“抢不抢话”映射成等级，内部统一走 [AudioBus]。 */
    fun speakCue(
        text: String,
        vibrate: Vibrate,
        interrupt: Boolean,
        onDone: () -> Unit,
        onError: (String) -> Unit = {}
    ) {
        val priority = if (interrupt) SpeechPriority.SAFETY else SpeechPriority.ROUTE
        speak(text, vibrate, interrupt, priority, onDone, onError)
    }

    /** 带等级的播报。所有出声都必须走这里，不能再直接摸 Announcer。 */
    fun speak(
        text: String,
        vibrate: Vibrate,
        interrupt: Boolean,
        priority: SpeechPriority,
        onDone: () -> Unit = {},
        onError: (String) -> Unit = {},
        navigation: Boolean = false
    ) {
        val bus = audioBus
        if (bus == null) {
            onError("播报器没起来")
            return
        }
        bus.speak(
            SpeechRequest(
                text = text,
                priority = priority,
                vibrate = vibrate,
                interruptible = priority.interruptibleByVoice,
                navigation = navigation
            ),
            onDone = onDone,
            onError = onError,
            replaceNavigation = interrupt && navigation
        )
    }

    fun silence() {
        audioBus?.stopAll()
    }

    /** 问答页打开时暂停路线/提示播报，安全类和问答句不受影响。 */
    fun setRouteAnnouncementsPaused(paused: Boolean) {
        audioBus?.pauseRoute(paused)
    }

    // ---- 语音引擎（全双工 v1）----

    /** 会话要听。麦克风归服务，不跟 Activity 走。 */
    fun listen() {
        voiceEngine?.start()
    }

    /** 会话闭麦（用户静音、结束导航）。常驻流式后端在播报期间不会真关。 */
    fun stopListening() {
        voiceEngine?.pause()
    }

    /** 说完一句。listener 在主线程回调。 */
    fun addUtteranceListener(listener: (String) -> Unit) {
        if (!utteranceListeners.contains(listener)) utteranceListeners += listener
    }

    fun removeUtteranceListener(listener: (String) -> Unit) {
        utteranceListeners.remove(listener)
    }

    fun addListenFailureListener(listener: (String) -> Unit) {
        if (!listenFailureListeners.contains(listener)) listenFailureListeners += listener
    }

    fun removeListenFailureListener(listener: (String) -> Unit) {
        listenFailureListeners.remove(listener)
    }

    /** 被打断（用户插话）。会话要把自己的“正在说”状态清掉，否则后面的话永远排不上。 */
    fun addBargeInListener(listener: () -> Unit) {
        if (!bargeInListeners.contains(listener)) bargeInListeners += listener
    }

    fun removeBargeInListener(listener: () -> Unit) {
        bargeInListeners.remove(listener)
    }

    val isAsrAvailable: Boolean get() = asrStream?.available ?: false

    /** 语音识别不可用时通知健康状态机（P0-4）。 */
    fun reportAsrUnavailable(reason: String) {
        Log.w(TAG, "asr unavailable: $reason")
        health?.onAsrFailed(System.currentTimeMillis())
    }

    val isModelReady: Boolean get() = detector != null

    val protectionState: ProtectionState
        get() = health?.snapshot?.state ?: ProtectionState.STOPPED

    val isProtectionActive: Boolean get() = health?.isProtectionActive ?: false

    private fun onHealthChanged(snapshot: ProtectionSnapshot) {
        Log.i(TAG, "protection ${snapshot.state} ${snapshot.detail}")
        if (foreground) updateNotification(snapshot)

        when (snapshot.state) {
            ProtectionState.STOPPED -> hadDegrade = false
            ProtectionState.ACTIVE -> if (hadDegrade) {
                hadDegrade = false
                speak(snapshot.spoken(), Vibrate.SHORT, interrupt = false, priority = SpeechPriority.SAFETY)
            }
            else -> {
                hadDegrade = true
                // 降级：震一下 + 说明，绝不当没事
                val vibrate = when (snapshot.state) {
                    ProtectionState.MODEL_FAILED, ProtectionState.NO_FRAMES -> Vibrate.DOUBLE
                    else -> Vibrate.SHORT
                }
                speak(snapshot.spoken(), vibrate, interrupt = false, priority = SpeechPriority.SAFETY)
            }
        }
        healthListeners.forEach { listener ->
            try {
                listener(snapshot)
            } catch (e: Exception) {
                Log.w(TAG, "health listener failed", e)
            }
        }
    }

    private fun buildNotification(snapshot: ProtectionSnapshot?): Notification {
        createChannel()
        val state = snapshot ?: ProtectionSnapshot(ProtectionState.STOPPED)
        val text = if (state.isActive) {
            getString(R.string.notification_text)
        } else {
            getString(R.string.notification_text) + "｜" + state.spoken()
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(snapshot: ProtectionSnapshot) {
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIF_ID, buildNotification(snapshot))
        } catch (e: Exception) {
            Log.w(TAG, "notification update failed", e)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    override fun onDestroy() {
        ajinController?.detach()
        ajinController = null
        AjinAsk.listener = null
        voiceEngine?.release()
        voiceEngine = null
        audioBus?.shutdown()
        audioBus = null
        audioFocus?.release()
        audioFocus = null
        asrStream = null
        pipeline?.shutdown()
        pipeline = null
        announcer?.shutdown()
        announcer = null
        health?.stop(System.currentTimeMillis())
        health = null
        super.onDestroy()
    }
}
