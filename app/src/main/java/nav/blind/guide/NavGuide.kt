package nav.blind.guide

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import nav.blind.BuildConfig
import nav.blind.audio.SpeechPriority
import nav.blind.decision.Vibrate
import nav.blind.service.NavService
import nav.blind.service.ProtectionSnapshot
import nav.blind.service.ProtectionState
import java.util.concurrent.Executors

/**
 * 把语音、定位、路线服务和决策播报接到 [GuideSession]。
 * 会话回调都回到主线程。
 */
class NavGuide(
    private val activity: AppCompatActivity,
    private val stopAll: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val client: MapClient = MapClientFactory.create(
        openGeocoderUrl = BuildConfig.OPEN_GEOCODER_URL,
        openRouterUrl = BuildConfig.OPEN_ROUTER_URL,
        baiduAk = BuildConfig.BAIDU_MAP_AK,
        debug = BuildConfig.DEBUG
    )
    private val places = LlmPlaceClient.create(
        BuildConfig.LLM_PROVIDER,
        BuildConfig.LLM_API_KEY,
        BuildConfig.LLM_MODEL,
        BuildConfig.LLM_BASE_URL
    )
    private val memory = PrefsGuideMemory(activity)
    private val session = GuideSession(Io(), memory)

    // 麦克风归 NavService 的 VoiceEngine 管，界面只订阅结果（全双工 3.4）
    private val utteranceListener: (String) -> Unit = { text ->
        note("识别到：$text")
        main.post { if (running) session.onHeard(text) }
    }
    private val listenFailureListener: (String) -> Unit = { reason ->
        note(reason)
        main.post { if (running) session.onListenFailed() }
    }
    private val bargeInListener: () -> Unit = {
        main.post { if (running) session.onInterrupted() }
    }

    var onTrace: ((String) -> Unit)? = null
    var onLook: ((NavLook?) -> Unit)? = null
    var onObstacle: ((String) -> Unit)? = null
    private val trace = ArrayDeque<String>()

    fun note(line: String) {
        Log.i(TAG, line)
        main.post {
            trace.addLast(line)
            while (trace.size > 4) trace.removeFirst()
            onTrace?.invoke(trace.joinToString("\n"))
        }
    }

    private var service: NavService? = null
    private var running = false
    private var locationManager: LocationManager? = null
    private var connectivity: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var batteryReceiver: BroadcastReceiver? = null
    var onUiListener: ((GuideUi) -> Unit)? = null
    var onNavStarted: (() -> Unit)? = null

    fun silence() {
        if (running) session.silence()
    }

    fun enableMicrophone() {
        if (running) session.enableMicrophone()
    }

    fun repeatLast() {
        if (running) session.repeatLast()
    }

    fun submitDestination(raw: String) {
        if (running) session.submitDestination(raw)
    }

    fun changeDestination() {
        if (running) session.changeDestination()
    }

    fun cancelDestinationChange() {
        if (running) session.cancelDestinationChange()
    }

    fun primaryAction() {
        if (running) session.primaryAction()
    }

    fun secondaryAction() {
        if (running) session.secondaryAction()
    }

    fun chooseIndex(index: Int) {
        if (running) session.chooseIndex(index)
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!running) return
            session.onLocation(location.latitude, location.longitude, location.accuracy)
            onLook?.invoke(session.look())
        }

        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    fun attach(service: NavService) {
        this.service = service
        // P0-2：一帧的整张公告表逐条交给会话，不再只收一条
        service.setAnnouncementListener { announcements ->
            main.post {
                if (!running) return@post
                announcements.forEach { session.onSafety(it) }
            }
        }
        service.setCameraBlockedListener { blocked ->
            main.post { if (running) session.onCameraBlocked(blocked) }
        }
        // P0-4：健康状态变了才回调一次；真正播报由服务做，这里只更新会话话术和调试行
        service.addHealthListener(healthListener)
        service.addUtteranceListener(utteranceListener)
        service.addListenFailureListener(listenFailureListener)
        service.addBargeInListener(bargeInListener)
    }

    private val healthListener: (ProtectionSnapshot) -> Unit = { snapshot ->
        main.post {
            if (running) {
                note("保护状态 ${snapshot.state} ${snapshot.detail}")
                session.onProtection(protectionLabel(snapshot), snapshot.isActive)
            }
        }
    }

    private fun protectionLabel(snapshot: ProtectionSnapshot): String = when (snapshot.state) {
        ProtectionState.ACTIVE -> "正常"
        ProtectionState.MODEL_FAILED -> "模型缺失"
        ProtectionState.CAMERA_BLOCKED -> "相机被挡"
        ProtectionState.NO_FRAMES -> "没有画面"
        ProtectionState.INFERENCE_FAILED -> "识别出错"
        ProtectionState.TTS_FAILED -> "播报坏了"
        ProtectionState.ASR_FAILED -> "识别坏了"
        ProtectionState.STOPPED -> "已停止"
    }

    fun begin(
        cameraGranted: Boolean,
        modelReady: Boolean,
        locationGranted: Boolean,
        micGranted: Boolean,
        initialDestination: String? = null
    ) {
        if (running) return
        running = true
        val vision = when {
            !cameraGranted -> "没给相机权限，障碍检测开不了"
            !modelReady -> "模型没装好，障碍检测开不了"
            else -> null
        }
        val recognizer = service?.isAsrAvailable == true
        if (micGranted && !recognizer) service?.reportAsrUnavailable("这台手机没有语音识别")
        startLocation(locationGranted)
        startNetwork()
        watchBattery()
        session.start(
            visionProblem = vision,
            locationOk = locationGranted,
            micOk = micGranted && recognizer,
            micProblem = if (micGranted && !recognizer) "这台手机没有语音识别，听不到你说话" else null,
            initialDestination = initialDestination
        )
    }

    fun shutdown() {
        if (!running) return
        running = false
        session.abandon()
        service?.stopListening()
        service?.removeUtteranceListener(utteranceListener)
        service?.removeListenFailureListener(listenFailureListener)
        service?.removeBargeInListener(bargeInListener)
        stopLocation()
        networkCallback?.let { cb ->
            try {
                connectivity?.unregisterNetworkCallback(cb)
            } catch (e: Exception) {
                Log.w(TAG, "unregister network", e)
            }
        }
        networkCallback = null
        batteryReceiver?.let { receiver ->
            try {
                activity.unregisterReceiver(receiver)
            } catch (e: Exception) {
                Log.w(TAG, "unregister battery", e)
            }
        }
        batteryReceiver = null
        service?.setAnnouncementListener(null)
        service?.setCameraBlockedListener(null)
        service?.removeHealthListener(healthListener)
    }

    private fun startLocation(granted: Boolean) {
        if (!granted) return
        val manager = activity.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        locationManager = manager
        val fine = ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        for (provider in providers) {
            try {
                if (!manager.isProviderEnabled(provider)) continue
                manager.requestLocationUpdates(provider, 1000L, 1f, locationListener, Looper.getMainLooper())
                val last = manager.getLastKnownLocation(provider) ?: continue
                session.onLocation(last.latitude, last.longitude, last.accuracy)
            } catch (e: SecurityException) {
                Log.w(TAG, "location $provider", e)
            }
        }
    }

    private fun stopLocation() {
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (e: Exception) {
            Log.w(TAG, "remove location", e)
        }
    }

    private fun startNetwork() {
        val cm = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivity = cm
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post { if (running) session.onNetwork(true) }
            }

            override fun onLost(network: Network) {
                main.post { if (running) session.onNetwork(onlineNow()) }
            }
        }
        networkCallback = callback
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.registerNetworkCallback(request, callback)
    }

    private fun onlineNow(): Boolean {
        val cm = connectivity ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun watchBattery() {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: return
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                if (level >= 0 && scale > 0 && running) session.onBattery(level * 100 / scale)
            }
        }
        batteryReceiver = receiver
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            activity.registerReceiver(receiver, filter)
        }
    }

    private inner class Io : GuideIo {
        override fun speak(text: String, vibrate: Vibrate, interrupt: Boolean) {
            speak(text, vibrate, interrupt, SpeechPriority.ROUTE)
        }

        override fun speak(
            text: String,
            vibrate: Vibrate,
            interrupt: Boolean,
            priority: SpeechPriority
        ) {
            Log.i(TAG, "speak $text")
            val obstacle = text.startsWith("停一下") || listOf("前方", "左前方", "右前方").any { text.startsWith(it) && text.contains("有") }
            if (obstacle) onObstacle?.invoke(text)
            val svc = service
            if (svc == null) {
                main.post { if (running) session.onSpeechFinished() }
                return
            }
            svc.speak(text, vibrate, interrupt, priority, navigation = true, onDone = {
                if (running) session.onSpeechFinished()
            }, onError = { reason ->
                // P0-4：念不出来不能当念完了，得让用户知道只剩震动
                if (running) session.onAudioUnavailable(reason)
            })
        }

        override fun silencePlayback() {
            service?.silence()
        }

        override fun onUi(state: GuideUi) {
            // 确认或取消改道时也更新在途画面，静止的用户可能不会收到下一条定位。
            val currentLook = session.look()
            main.post {
                if (running) {
                    onUiListener?.invoke(state)
                    onLook?.invoke(currentLook)
                }
            }
        }

        override fun onNavStarted() {
            main.post { if (running) onNavStarted?.invoke() }
        }

        override fun listen() {
            service?.listen()
        }

        override fun stopListen() {
            service?.stopListening()
        }

        override fun hasNetwork(): Boolean = onlineNow()

        override fun now(): Long = System.currentTimeMillis()

        override fun understand(utterance: String, wgs: LatLng?, bd: LatLng?, done: (Dest) -> Unit) {
            val model = places
            if (model == null) {
                done(Heard.destinationOf(utterance))
                return
            }
            worker.execute {
                val city = if (bd != null) client.cityName(bd) else ""
                val hit = model.understand(utterance, city, wgs)
                val kind = when (val dest = hit.dest) {
                    null -> "没有 JSON"
                    Dest.Empty -> "empty"
                    Dest.Vague -> "vague"
                    is Dest.Alias -> "alias ${dest.name}"
                    is Dest.Query -> "query ${dest.text}"
                }
                note("豆包 HTTP ${hit.http}，理解 $kind，返回 ${hit.body.take(120)}")
                main.post { if (running) done(hit.dest ?: Dest.Empty) }
            }
        }

        override fun search(query: String, near: LatLng, done: (SearchOutcome) -> Unit) {
            worker.execute {
                val outcome = client.search(query, near)
                main.post { if (running) done(outcome) }
            }
        }

        override fun route(from: LatLng, to: LatLng, done: (RouteOutcome) -> Unit) {
            worker.execute {
                val outcome = client.route(from, to)
                main.post { if (running) done(outcome) }
            }
        }

        override fun schedule(delayMs: Long, block: () -> Unit) {
            main.postDelayed({ if (running) block() }, delayMs)
        }

        override fun finish() {
            main.post { if (running) stopAll() }
        }

        override fun log(message: String) {
            Log.i(TAG, message)
        }
    }

    companion object {
        private const val TAG = "NavGuide"
    }
}
