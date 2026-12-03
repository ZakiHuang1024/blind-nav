package nav.blind

import androidx.annotation.OptIn
import androidx.camera.view.TransformExperimental
import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.os.IBinder
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.widget.doAfterTextChanged
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import android.util.Rational
import android.view.Surface
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import nav.blind.R
import nav.blind.databinding.ActivityMainBinding
import nav.blind.debug.DebugProjector
import nav.blind.decision.Detection
import nav.blind.decision.ObjectLabels
import nav.blind.decision.Vibrate
import nav.blind.guide.GuideUi
import nav.blind.guide.NavGuide
import nav.blind.guide.NavLook
import nav.blind.guide.SpeechText
import nav.blind.service.NavService
import nav.blind.service.ProtectionState
import nav.blind.service.ProtectionSnapshot
import nav.blind.ui.UiPrefs
import nav.blind.ui.createRgbaAnalysis
import nav.blind.ui.widestBackSelector
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors

/**
 * 打开就问去哪里。语音是主路，四个大按钮和目的地输入是同一套动作的点按入口。
 *
 * 分工：
 * - Activity：权限、相机、把帧交给 Service。
 * - Service：前台保活、推理、决策。
 * - NavGuide：语音、定位、百度步行路线，和决策播报排队。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var navService: NavService? = null
    private var bound = false
    private var navigating = false
    private var changingDestination = false

    private var cameraProvider: ProcessCameraProvider? = null
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private var debuggable = false
    private var showBoxes = false
    private var lastOverlayLogMs = 0L
    private var permsKnown = false
    private var guideStarted = false
    private var userWantsNav = false
    private lateinit var navGuide: NavGuide
    private var lastPlaces: List<String> = emptyList()
    private var touchListener: AccessibilityManager.TouchExplorationStateChangeListener? = null
    private var lastTrace = ""
    private var wideAngle = true
    private var headingDeg = 0f
    private var look: NavLook? = null
    private var pulsedStep = -1
    private var sensorManager: SensorManager? = null

    /**
     * 返回键收口：导航阶段按返回 = 结束导航回首页；只有在首页按返回才退出 APP。
     */
    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (changingDestination) {
                navGuide.cancelDestinationChange()
            } else if (navigating) {
                endNavigation()
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    private val healthListener: (ProtectionSnapshot) -> Unit = { snapshot ->
        runOnUiThread { showProtection(snapshot) }
    }

    private val requestPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        permsKnown = true
        if (userWantsNav) startServiceAndBegin()
    }

    private val requestVoicePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { allowed ->
        if (!guideStarted) return@registerForActivityResult
        if (allowed && navService?.isAsrAvailable == true) {
            NavService.start(this)
            navGuide.enableMicrophone()
        } else {
            focusDestinationInput()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as? NavService.LocalBinder
            if (local == null) {
                Log.w(TAG, "unexpected binder type")
                return
            }
            bound = true
            navService = local.service
            attachOverlay(local.service)
            // P0-4：模型缺失不再弹一个只有开发者才懂的 Toast，改由服务用语音+震动说明
            local.service.addHealthListener(healthListener)
            if (userWantsNav) maybeBegin()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            navService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setAccessibilityHeading(binding.appHeading, true)
        ViewCompat.setAccessibilityHeading(binding.headline, true)
        onBackPressedDispatcher.addCallback(this, backCallback)

        binding.btnToggle.setOnClickListener {
            if (changingDestination) {
                navGuide.cancelDestinationChange()
            } else if (navigating) {
                endNavigation()
            } else {
                beginFromHome()
            }
        }
        binding.btnExplore.setOnClickListener {
            startActivity(Intent(this, ExploreActivity::class.java))
        }
        binding.qaCard.setOnClickListener {
            startActivity(Intent(this, ChatActivity::class.java))
        }
        binding.btnRepeat.setOnClickListener { if (::navGuide.isInitialized) navGuide.repeatLast() }
        binding.btnSettings.setOnClickListener { openSettings() }
        binding.btnMic.setOnClickListener {
            when {
                !binding.destInput.text.isNullOrBlank() -> goTyped()
                !guideStarted -> beginFromHome()
                navService?.isAsrAvailable != true -> focusDestinationInput()
                !granted(Manifest.permission.RECORD_AUDIO) -> requestVoicePermission.launch(Manifest.permission.RECORD_AUDIO)
                else -> navGuide.enableMicrophone()
            }
        }
        binding.destInput.doAfterTextChanged { text ->
            val hasText = !text.isNullOrBlank()
            binding.btnMic.setImageResource(if (hasText) R.drawable.ic_send_destination else R.drawable.ic_mic)
            binding.btnMic.contentDescription = getString(if (hasText) R.string.submit_destination else R.string.mic_dest)
        }
        binding.btnEnd.setOnClickListener { endNavigation() }
        binding.btnChangeDestination.setOnClickListener { navGuide.changeDestination() }
        if (BuildConfig.OPEN_GEOCODER_URL.isNotBlank() && BuildConfig.OPEN_ROUTER_URL.isNotBlank()) {
            listOf(binding.homeMapCredit, binding.navMapCredit).forEach { credit ->
                credit.visibility = View.VISIBLE
                credit.setOnClickListener {
                    val url = Uri.parse("https://www.openstreetmap.org/copyright")
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, url))
                    } catch (_: android.content.ActivityNotFoundException) {
                        Toast.makeText(this, url.toString(), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        binding.btnPrimary.setOnClickListener { if (::navGuide.isInitialized) navGuide.primaryAction() }
        binding.btnSecondary.setOnClickListener { if (::navGuide.isInitialized) navGuide.secondaryAction() }
        binding.btnChoiceA.setOnClickListener { if (::navGuide.isInitialized) navGuide.chooseIndex(1) }
        binding.btnChoiceB.setOnClickListener { if (::navGuide.isInitialized) navGuide.chooseIndex(2) }
        binding.destInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                goTyped()
                true
            } else {
                false
            }
        }
        binding.touchCatcher.setOnClickListener {
            if (touchExplorationOn()) return@setOnClickListener
            if (::navGuide.isInitialized) navGuide.silence()
        }
        setupDebugBoxes()
        navGuide = NavGuide(this) { stopFromGuide() }
        navGuide.onUiListener = { renderUi(it) }
        navGuide.onTrace = { lastTrace = it }
        navGuide.onLook = { showLook(it) }
        navGuide.onObstacle = { showObstacle(it) }
        navGuide.onNavStarted = { enterNavigation() }
        binding.diagLine.visibility = View.GONE
        val access = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { syncTouchCatcher() }
        touchListener = listener
        access.addTouchExplorationStateChangeListener(listener)
        syncTouchCatcher()
    }

    private fun startServiceAndBegin() {
        NavService.start(this)
        if (!bound) {
            bindService(
                Intent(this, NavService::class.java),
                connection,
                Context.BIND_AUTO_CREATE
            )
        }
        permsKnown = true
        maybeBegin()
    }

    private fun beginFromHome() {
        if (userWantsNav) return
        userWantsNav = true
        requestStartupPermissions()
    }

    private fun showProtection(snapshot: ProtectionSnapshot) {
        if (isDestroyed || !userWantsNav) return
        if (snapshot.state == ProtectionState.STOPPED) {
            binding.diagLine.visibility = View.GONE
            return
        }
        binding.diagLine.text = snapshot.spoken()
        binding.diagLine.visibility = View.VISIBLE
    }

    /** 检测框只在可调试包里默认打开，开关放在设置里。正式包不画框。 */
    private fun setupDebugBoxes() {
        showBoxes = debuggable && getSharedPreferences(UiPrefs.FILE, MODE_PRIVATE).getBoolean(UiPrefs.SHOW_BOXES, true)
        wideAngle = getSharedPreferences(UiPrefs.FILE, MODE_PRIVATE).getBoolean(UiPrefs.WIDE, true)
        applyBoxVisibility()
    }

    private fun applyBoxVisibility() {
        binding.detectionOverlay.visibility = if (showBoxes) View.VISIBLE else View.GONE
        if (!showBoxes) binding.detectionOverlay.setBoxes(emptyList())
    }

    @OptIn(TransformExperimental::class)
    private fun attachOverlay(service: NavService) {
        if (!showBoxes) {
            service.setDetectionListener(null)
            binding.detectionOverlay.setBoxes(emptyList())
            return
        }
        service.setDetectionListener { detections, source, rotW, rotH ->
            runOnUiThread {
                if (!showBoxes || isDestroyed) return@runOnUiThread
                val viewW = binding.detectionOverlay.width.takeIf { it > 0 }
                    ?: binding.previewView.width
                val viewH = binding.detectionOverlay.height.takeIf { it > 0 }
                    ?: binding.previewView.height
                val boxes = DebugProjector.project(
                    detections,
                    source,
                    binding.previewView.outputTransform,
                    rotW,
                    rotH,
                    viewW,
                    viewH
                )
                binding.detectionOverlay.setBoxes(boxes)
                logOverlay(detections, boxes.size)
            }
        }
    }

    private fun logOverlay(detections: List<Detection>, drawn: Int) {
        val now = System.currentTimeMillis()
        if (now - lastOverlayLogMs < 1000L) return
        lastOverlayLogMs = now
        val geom = if (detections.isEmpty()) {
            "none"
        } else detections.joinToString { d ->
            val b = d.bbox
            "${ObjectLabels.zh(d.label)}[${"%.3f".format(b.width)}x${"%.3f".format(b.height)}]"
        }
        Log.i(
            TAG,
            "overlay view=${binding.detectionOverlay.width}x${binding.detectionOverlay.height} " +
                "dets=${detections.size} drawn=$drawn $geom"
        )
    }

    private fun requestStartupPermissions() {
        val needed = ArrayList<String>()
        if (!granted(Manifest.permission.CAMERA)) needed += Manifest.permission.CAMERA
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (!granted(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            needed += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (binding.destInput.text.isNullOrBlank() && !granted(Manifest.permission.RECORD_AUDIO)) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !granted(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isEmpty()) {
            startServiceAndBegin()
        } else {
            requestPermissions.launch(needed.toTypedArray())
        }
    }

    private fun granted(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun maybeBegin() {
        val service = navService
        if (guideStarted || !bound || !permsKnown || service == null) return
        guideStarted = true
        navigating = true
        setNavButton(true)
        navGuide.attach(service)
        // 确认目的地之前留在首页：不开视觉、不进导航页；开始走的回调里再进导航页
        val destination = binding.destInput.text?.toString()?.trim().orEmpty()
        navGuide.begin(
            cameraGranted = granted(Manifest.permission.CAMERA),
            modelReady = service.isModelReady,
            locationGranted = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
                granted(Manifest.permission.ACCESS_COARSE_LOCATION),
            micGranted = granted(Manifest.permission.RECORD_AUDIO),
            initialDestination = destination.ifEmpty { null }
        )
        if (destination.isNotEmpty()) dismissDestinationKeyboard()
    }

    /** 目的地确认通过、真正开始走：这时才进导航页、开相机。 */
    private fun enterNavigation() {
        if (isDestroyed || !navigating) return
        binding.destInput.text?.clear()
        showNavStage(true)
        if (cameraProvider == null && granted(Manifest.permission.CAMERA)) startCamera()
    }

    private fun stopFromGuide() {
        if (::navGuide.isInitialized) navGuide.shutdown()
        stopNavigation()
    }

    private fun startCamera() {
        navService?.requestCameraMonitoring()
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            cameraProvider = provider

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }

            val analysis = createRgbaAnalysis(analysisExecutor) { image ->
                val service = navService
                if (service == null) image.close() else service.onFrame(image)
            }

            try {
                provider.unbindAll()
                val viewW = binding.previewView.width
                val viewH = binding.previewView.height
                if (viewW > 0 && viewH > 0) {
                    val rotation = binding.previewView.display?.rotation
                        ?: Surface.ROTATION_0
                    val viewport = ViewPort.Builder(Rational(viewW, viewH), rotation)
                        .setScaleType(ViewPort.FILL_CENTER)
                        .build()
                    val group = UseCaseGroup.Builder()
                        .addUseCase(preview)
                        .addUseCase(analysis)
                        .setViewPort(viewport)
                        .build()
                    provider.bindToLifecycle(this, widestBackSelector(provider, wideAngle), group)
                } else {
                    provider.bindToLifecycle(this, widestBackSelector(provider, wideAngle), preview, analysis)
                }
            } catch (e: Exception) {
                Log.e(TAG, "bind camera failed", e)
                // 相机打不开必须说出来，不能只在 logcat 里
                navService?.speakCue(
                    "相机打不开，检查一下是不是被别的应用占用了",
                    Vibrate.SHORT,
                    true,
                    {},
                    {}
                )
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /** 结束导航：停掉会话、视觉和播报，回到首页（不退出 APP）。 */
    private fun endNavigation() {
        userWantsNav = false
        if (::navGuide.isInitialized) navGuide.shutdown()
        stopNavigation()
    }

    private fun stopNavigation() {
        userWantsNav = false
        changingDestination = false
        navigating = false
        guideStarted = false
        showNavStage(false)
        cameraProvider?.unbindAll()
        cameraProvider = null
        if (bound) {
            unbindService(connection)
            bound = false
        }
        navService?.setDetectionListener(null)
        navService?.removeHealthListener(healthListener)
        navService = null
        binding.detectionOverlay.setBoxes(emptyList())
        NavService.stop(this)
        setNavButton(false)
        binding.destInput.text?.clear()
        binding.headline.setText(R.string.home_headline_default)
        binding.headline.contentDescription = null
        binding.confirmRow.visibility = View.GONE
        binding.choiceRow.visibility = View.GONE
        binding.destRow.visibility = View.VISIBLE
        binding.diagLine.visibility = View.GONE
        binding.placeRow.removeAllViews()
        lastPlaces = emptyList()
        lastTrace = ""
    }

    override fun onDestroy() {
        if (::navGuide.isInitialized) navGuide.shutdown()
        navService?.setDetectionListener(null)
        navService?.setAnnouncementListener(null)
        navService?.setCameraBlockedListener(null)
        navService?.removeHealthListener(healthListener)
        if (bound) {
            unbindService(connection)
            bound = false
        }
        if (navigating) NavService.stop(this)
        stopCompass()
        touchListener?.let { listener ->
            val access = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
            access.removeTouchExplorationStateChangeListener(listener)
        }
        super.onDestroy()
    }

    private fun setNavButton(running: Boolean) {
        val label = getString(if (running) R.string.stop_nav else R.string.start_nav)
        binding.btnExplore.isEnabled = !running
        binding.btnToggle.text = label
        binding.btnToggle.contentDescription = label
    }

    private fun goTyped() {
        val destination = binding.destInput.text?.toString()?.trim().orEmpty()
        if (destination.isEmpty()) return
        // 保留输入，等权限和服务就绪后由 maybeBegin 提交一次。
        if (!guideStarted) {
            beginFromHome()
            return
        }
        navGuide.submitDestination(destination)
        dismissDestinationKeyboard()
    }

    private fun focusDestinationInput() {
        binding.destInput.requestFocus()
        val keyboard = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        keyboard.showSoftInput(binding.destInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun dismissDestinationKeyboard() {
        val keyboard = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        keyboard.hideSoftInputFromWindow(binding.destInput.windowToken, 0)
    }

    private fun renderUi(ui: GuideUi) {
        binding.btnChangeDestination.visibility = if (ui.changeDestinationLabel == null) View.GONE else View.VISIBLE
        if (changingDestination != ui.changeDestinationActive) {
            changingDestination = ui.changeDestinationActive
            showNavStage(!changingDestination)
            if (changingDestination) {
                binding.destInput.text?.clear()
                binding.btnToggle.setText(R.string.keep_original_route)
                binding.btnToggle.contentDescription = getString(R.string.keep_original_route)
            } else {
                dismissDestinationKeyboard()
                setNavButton(navigating)
            }
        }
        binding.headline.text = ui.headline
        binding.headline.contentDescription = ui.headline
        binding.destRow.visibility = if (ui.showDestination) View.VISIBLE else View.GONE
        binding.confirmRow.visibility = if (ui.primaryLabel != null) View.VISIBLE else View.GONE
        if (ui.primaryLabel != null) {
            binding.btnPrimary.text = ui.primaryLabel
            binding.btnPrimary.contentDescription = ui.primaryLabel
        }
        if (ui.secondaryLabel != null) {
            binding.btnSecondary.text = ui.secondaryLabel
            binding.btnSecondary.contentDescription = ui.secondaryLabel
        }
        binding.choiceRow.visibility = if (ui.showChoice) View.VISIBLE else View.GONE
        if (ui.showChoice) {
            binding.btnChoiceA.text = ui.choiceA ?: "第一个"
            binding.btnChoiceA.contentDescription = binding.btnChoiceA.text
            binding.btnChoiceB.text = ui.choiceB ?: "第二个"
            binding.btnChoiceB.contentDescription = binding.btnChoiceB.text
        }
        if (ui.places == lastPlaces) return
        lastPlaces = ui.places
        binding.placeRow.removeAllViews()
        ui.places.forEach { name ->
            val button = MaterialButton(this).apply {
                text = name
                contentDescription = name
                minHeight = dp(64)
                minimumWidth = dp(48)
                textSize = 18f
                setOnClickListener {
                    if (::navGuide.isInitialized) navGuide.submitDestination(name)
                }
            }
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(64)
            )
            params.marginEnd = dp(8)
            binding.placeRow.addView(button, params)
        }
    }

    private fun openSettings() {
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        view.addView(TextView(this).apply {
            text = buildString {
                append(getString(R.string.settings_body))
                append("\n版本 ").append(BuildConfig.VERSION_NAME)
                if (debuggable) {
                    append(" · ").append(BuildConfig.GIT_SHA)
                    if (lastTrace.isNotBlank()) append('\n').append(lastTrace)
                }
            }
            textSize = 18f
            setPadding(0, 0, 0, dp(12))
        })
        view.addView(CheckBox(this).apply {
            text = getString(R.string.wide_lens)
            contentDescription = text
            isChecked = wideAngle
            minHeight = dp(48)
            textSize = 18f
            setOnCheckedChangeListener { _, checked ->
                wideAngle = checked
                getSharedPreferences(UiPrefs.FILE, MODE_PRIVATE).edit().putBoolean(UiPrefs.WIDE, wideAngle).apply()
                if (navigating) startCamera()
            }
        })
        if (debuggable) {
            view.addView(CheckBox(this).apply {
                text = getString(R.string.show_boxes)
                contentDescription = text
                isChecked = showBoxes
                minHeight = dp(48)
                textSize = 18f
                setOnCheckedChangeListener { _, checked ->
                    showBoxes = checked
                    getSharedPreferences(UiPrefs.FILE, MODE_PRIVATE).edit().putBoolean(UiPrefs.SHOW_BOXES, showBoxes).apply()
                    applyBoxVisibility()
                    navService?.let { attachOverlay(it) }
                }
            })
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.settings)
            .setView(view)
            .setPositiveButton(R.string.close_settings, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                contentDescription = getString(R.string.close_settings)
                minHeight = dp(48)
            }
        }
        dialog.show()
    }

    private fun syncTouchCatcher() {
        val explore = touchExplorationOn()
        binding.touchCatcher.isClickable = !explore
    }

    private fun touchExplorationOn(): Boolean {
        val access = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        return access.isTouchExplorationEnabled
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun showNavStage(on: Boolean) {
        binding.homeGroup.visibility = if (on) View.GONE else View.VISIBLE
        binding.navStage.visibility = if (on) View.VISIBLE else View.GONE
        if (on) startCompass() else stopCompass()
    }

    private fun showLook(next: NavLook?) {
        look = next
        val visibility = if (next == null) View.INVISIBLE else View.VISIBLE
        binding.statusCapsule.visibility = visibility
        binding.directionDisc.visibility = visibility
        if (next == null) {
            binding.instructionCapsule.visibility = View.GONE
            pulsedStep = -1
            return
        }
        renderDisc()
    }

    private fun renderDisc() {
        val shown = look ?: return
        val arrow = (shown.bearingDeg - headingDeg + 360f) % 360f
        binding.directionDisc.show(shown.toTurnM, arrow)
        val status = "${shown.place} · 剩余 ${SpeechText.distance(shown.remainingM)}"
        binding.statusCapsule.text = status
        binding.statusCapsule.contentDescription = status
        if (shown.line.isBlank()) {
            binding.instructionCapsule.visibility = View.GONE
        } else {
            binding.instructionCapsule.visibility = View.VISIBLE
            binding.instructionCapsule.text = shown.line
            binding.instructionCapsule.contentDescription = shown.line
        }
        if (shown.toTurnM <= 10 && pulsedStep != shown.stepIndex) {
            pulsedStep = shown.stepIndex
            binding.directionDisc.pulseOnce()
        }
    }

    private fun showObstacle(text: String) {
        binding.obstacleBar.animate().cancel()
        binding.obstacleBar.alpha = 1f
        binding.obstacleBar.visibility = View.VISIBLE
        binding.obstacleBar.text = text
        binding.obstacleBar.contentDescription = text
        binding.obstacleBar.animate().alpha(0f).setStartDelay(3000).setDuration(400).withEndAction {
            binding.obstacleBar.visibility = View.GONE
        }
    }

    private fun startCompass() {
        val manager = getSystemService(SENSOR_SERVICE) as SensorManager
        sensorManager = manager
        val sensor = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: return
        manager.registerListener(compass, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    private fun stopCompass() {
        sensorManager?.unregisterListener(compass)
    }

    private val compass = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val rot = FloatArray(9)
            val ori = FloatArray(3)
            SensorManager.getRotationMatrixFromVector(rot, event.values)
            SensorManager.getOrientation(rot, ori)
            headingDeg = Math.toDegrees(ori[0].toDouble()).toFloat()
            renderDisc()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    companion object {
        private const val TAG = "MainActivity"
    }
}
