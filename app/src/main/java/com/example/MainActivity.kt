package com.example

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.ble.NikonBleController
import com.example.databinding.ActivityMainBinding
import com.example.gl.LiveViewRenderer
import com.example.ptp.NikonCameraTelemetry
import com.example.ptp.NikonLiveViewHeader
import com.example.ptp.NikonPtpController
import com.example.ptp.PtpConstants
import com.example.ui.DebugLogStore
import com.example.ui.MediaGalleryController
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * ZMonitor MainActivity for Nikon Z-series (optimized for Nikon Z50 II):
 * - Immersive fullscreen field monitor (`FLAG_KEEP_SCREEN_ON`) with seamless Landscape / Portrait switch
 * - OpenGL ES 3.0 `GLSurfaceView` + pixel-aligned `CameraOverlayView` (AF / Face / Eye / Animal display)
 * - Real-time Nikon Z exposure HUD (Mode, Shutter, Aperture, ISO/Auto-ISO, EV, WB, AF Mode, Battery, REC)
 * - Unlocked-body Photo Shutter (physical camera LCD, dials, shutter & menus stay usable)
 * - USB-C PTP Host, Wi-Fi PTP/IP (CIPA DC-X005) & Bluetooth LE (ML-L7 Shutter + Wi-Fi Wake)
 * - Seamless SD Card Media Browser with ExoPlayer MOV/MP4 playback & original-quality download with MB/s speed
 */
class MainActivity : ComponentActivity() {

    private enum class DispMode(val label: String, val showHudBars: Boolean, val showAf: Boolean, val showGrid: Boolean) {
        FULL("DISP", true, true, false),
        GRID("GRID", true, true, true),
        AF_ONLY("AF", false, true, false),
        CLEAN("CLEAN", false, false, false);

        fun next(): DispMode = entries[(ordinal + 1) % entries.size]
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbManager: UsbManager
    private lateinit var logger: DebugLogStore
    private lateinit var liveViewRenderer: LiveViewRenderer
    private lateinit var ptpController: NikonPtpController
    private lateinit var bleController: NikonBleController
    private lateinit var galleryController: MediaGalleryController

    private var dispMode = DispMode.FULL
    private var debugLogVisible = false
    private var isPortraitMode = false
    private var autoReconnectJob: Job? = null
    private var autoReconnectAttempts = 0
    private var lastSessionWasWifi = false
    private var wifiNetworkCallbackRegistered = false

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val allGranted = grants.values.all { it }
        if (allGranted) {
            bleController.startScan()
        } else {
            val msg = "Cần cấp quyền Bluetooth để quét và kết nối Nikon Z qua BLE"
            binding.tvBleStatus.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private val wifiNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!lastSessionWasWifi) return
            val currentState = ptpController.state.value
            if (currentState is NikonPtpController.State.Error && currentState.isWifi) {
                runOnUiThread {
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        logger.usb("Wi-Fi network available — auto-reconnecting to ${loadLastWifiHost()}...")
                        autoReconnectAttempts = 0
                        ptpController.connectWifiAndStartLiveView(this@MainActivity, host = loadLastWifiHost())
                    }
                }
            }
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val device = intent.getUsbDeviceExtra()
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (device == null) {
                logger.warn("USB permission broadcast received without UsbDevice extra")
                return
            }
            if (granted) {
                logger.usb("USB permission GRANTED for ${describeDevice(device)}")
                autoReconnectAttempts = 0
                ptpController.connectUsbAndStartLiveView(device)
            } else {
                logger.error("USB permission DENIED by user for ${describeDevice(device)}")
                ptpController.markDisconnected("USB permission denied. Tap Scan USB to retry.")
            }
        }
    }

    private val usbHardwareReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.getUsbDeviceExtra()
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (device != null && isSupportedCamera(device)) {
                        logger.usb("USB ATTACHED: ${describeDevice(device)}")
                        autoReconnectAttempts = 0
                        handleCameraDevice(device)
                    }
                }

                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device != null && isSupportedCamera(device)) {
                        logger.warn("USB DETACHED: ${describeDevice(device)}")
                        galleryController.close()
                        liveViewRenderer.clearFrame()
                        binding.cameraOverlayView.clearOverlay()
                        ptpController.stopAsync(
                            reason = "USB cable disconnected — reconnect camera to resume",
                            sendPtpShutdown = false
                        )
                        scheduleAutoReconnect(delayMs = 1500L)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        isPortraitMode = loadPortraitMode()
        applyRequestedOrientation(isPortraitMode)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyImmersiveMode()
        setupDisplayCutoutInsets()

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        logger = DebugLogStore(maxEntries = 100)
        logger.info("ZMonitor initialized (API ${Build.VERSION.SDK_INT})")

        setupOpenGlSurface()

        ptpController = NikonPtpController(
            usbManager = usbManager,
            logger = logger,
            onFrameReady = { bitmap, lvHeader ->
                liveViewRenderer.submitFrame(bitmap)
                binding.cameraOverlayView.updateFrameMetadata(bitmap.width, bitmap.height, lvHeader)
            },
            acquireDecodeBitmap = { w, h -> liveViewRenderer.acquireDecodeBitmap(w, h) }
        )

        bleController = NikonBleController(this, logger)

        galleryController = MediaGalleryController(
            context = this,
            binding = binding,
            scope = lifecycleScope,
            logger = logger,
            onCloseGallery = {
                ptpController.exitPlaybackMode()
                applyImmersiveMode()
            }
        )

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        binding.bleConnectOverlay.visibility == View.VISIBLE -> {
                            closeBleDialog()
                        }
                        binding.wifiConnectOverlay.visibility == View.VISIBLE -> {
                            binding.wifiConnectOverlay.visibility = View.GONE
                            applyImmersiveMode()
                        }
                        galleryController.handleBackPressed() -> Unit
                        else -> {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        }
                    }
                }
            }
        )

        setupUiControls()
        applyResponsiveOrientationLayout(isPortraitMode)
        observeControllerAndLogs()
        registerUsbReceivers()
        registerWifiNetworkCallback()

        val attachedDevice = intent?.getUsbDeviceExtra()
        if (attachedDevice != null && isSupportedCamera(attachedDevice)) {
            logger.usb("Launched via USB_DEVICE_ATTACHED: ${describeDevice(attachedDevice)}")
            handleCameraDevice(attachedDevice)
        } else {
            scanAndConnectAttachedCamera(logWhenEmpty = true)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val device = intent.getUsbDeviceExtra()
        if (device != null && isSupportedCamera(device)) {
            logger.usb("onNewIntent USB_DEVICE_ATTACHED: ${describeDevice(device)}")
            autoReconnectAttempts = 0
            handleCameraDevice(device)
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveMode()
        binding.glSurfaceView.onResume()
        if (ptpController.state.value is NikonPtpController.State.Disconnected) {
            val hasUsb = usbManager.deviceList.values.any { isSupportedCamera(it) }
            if (hasUsb) {
                scanAndConnectAttachedCamera(logWhenEmpty = false)
            } else if (lastSessionWasWifi) {
                val host = loadLastWifiHost()
                logger.usb("Resuming Wi-Fi session ($host)...")
                ptpController.connectWifiAndStartLiveView(this, host = host)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        autoReconnectJob?.cancel()
        galleryController.close()
        binding.glSurfaceView.onPause()
        liveViewRenderer.clearFrame()
        binding.cameraOverlayView.clearOverlay()
        ptpController.stopAsync(
            reason = "Paused in background",
            sendPtpShutdown = true
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val portrait = newConfig.orientation == Configuration.ORIENTATION_PORTRAIT
        isPortraitMode = portrait
        applyResponsiveOrientationLayout(portrait)
        applyImmersiveMode()
    }

    override fun onDestroy() {
        super.onDestroy()
        autoReconnectJob?.cancel()
        bleController.close()
        unregisterWifiNetworkCallback()
        runCatching { unregisterReceiver(usbPermissionReceiver) }
        runCatching { unregisterReceiver(usbHardwareReceiver) }
        liveViewRenderer.releaseBitmaps()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveMode()
        }
    }

    private fun setupOpenGlSurface() {
        liveViewRenderer = LiveViewRenderer(
            logger = logger,
            requestRenderCallback = { binding.glSurfaceView.requestRender() }
        )
        binding.glSurfaceView.apply {
            setEGLContextClientVersion(3)
            setEGLConfigChooser(8, 8, 8, 8, 0, 0)
            preserveEGLContextOnPause = true
            setRenderer(liveViewRenderer)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }
    }

    private fun setupDisplayCutoutInsets() {
        val basePadPx = (12 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.hudOverlayContainer) { view, windowInsets ->
            val cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
            view.setPadding(
                basePadPx + cutout.left,
                basePadPx + cutout.top,
                basePadPx + cutout.right,
                basePadPx + cutout.bottom
            )
            windowInsets
        }
    }

    private fun applyImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun setupUiControls() {
        binding.btnScanUsb.setOnClickListener {
            autoReconnectAttempts = 0
            scanAndConnectAttachedCamera(logWhenEmpty = true, forceRestart = true)
        }

        binding.btnStandbyWifi.setOnClickListener {
            openWifiConnectDialog()
        }

        binding.btnStandbyBle.setOnClickListener {
            openBleConnectDialog()
        }

        binding.btnBleConnect.setOnClickListener {
            openBleConnectDialog()
        }

        binding.btnBleClose.setOnClickListener {
            closeBleDialog()
        }

        binding.btnBleScan.setOnClickListener {
            requestBlePermissionsAndScan()
        }

        binding.btnBleDisconnect.setOnClickListener {
            bleController.disconnect()
        }

        binding.btnBleShutter.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            bleController.triggerBleShutter { _, msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
            }
        }

        binding.btnBleWakeWifi.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            bleController.triggerBleWifiWake { _, msg ->
                runOnUiThread {
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    binding.bleConnectOverlay.visibility = View.GONE
                    openWifiConnectDialog()
                }
            }
        }

        binding.btnRotateScreen.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            isPortraitMode = !isPortraitMode
            savePortraitMode(isPortraitMode)
            applyRequestedOrientation(isPortraitMode)
            applyResponsiveOrientationLayout(isPortraitMode)
        }

        binding.btnWifiConnect.setOnClickListener {
            openWifiConnectDialog()
        }

        binding.btnWifiOpenSettings.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            }.onFailure {
                Toast.makeText(this, "Cannot open Wi-Fi Settings", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnWifiCancel.setOnClickListener {
            binding.wifiConnectOverlay.visibility = View.GONE
            applyImmersiveMode()
        }

        binding.btnWifiConnectConfirm.setOnClickListener {
            val host = binding.etWifiHost.text?.toString()?.trim().orEmpty()
                .ifEmpty { PtpConstants.PTPIP_DEFAULT_HOST }
            saveLastWifiHost(host)
            binding.wifiConnectOverlay.visibility = View.GONE
            applyImmersiveMode()
            autoReconnectAttempts = 0
            lastSessionWasWifi = true
            galleryController.close()
            ptpController.connectWifiAndStartLiveView(this, host = host)
        }

        binding.btnQualityToggle.setOnClickListener {
            val nextHq = !ptpController.highQualityLiveView
            ptpController.setHighQualityLiveView(nextHq)
            liveViewRenderer.sharpnessStrength = if (nextHq) LiveViewRenderer.DEFAULT_SHARPNESS else 0.15f
            updateQualityBadge()
            Toast.makeText(
                this,
                if (nextHq) "Live View: HQ (Độ nét cao)" else "Live View: STD (Tiết kiệm băng thông)",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnReconnect.setOnClickListener {
            autoReconnectAttempts = 0
            galleryController.close()
            if (ptpController.isConnectedWifi()) {
                ptpController.connectWifiAndStartLiveView(this, host = loadLastWifiHost())
            } else {
                val hasUsb = usbManager.deviceList.values.any { isSupportedCamera(it) }
                if (hasUsb) {
                    scanAndConnectAttachedCamera(logWhenEmpty = true, forceRestart = true)
                } else {
                    openWifiConnectDialog()
                }
            }
        }

        binding.btnDispCycle.setOnClickListener {
            dispMode = dispMode.next()
            applyDispMode()
        }

        binding.btnToggleLog.setOnClickListener {
            debugLogVisible = !debugLogVisible
            updateDebugLogPanelVisibility()
        }

        binding.btnCopyLog.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("ZMonitor PTP Log", logger.dumpAsPlainText()))
            Toast.makeText(this, R.string.toast_log_copied, Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLog.setOnClickListener {
            logger.clear()
            logger.info("Log cleared")
        }

        binding.btnShutter.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            animateButtonTap(binding.shutterInnerDot)
            val ptpState = ptpController.state.value
            when {
                ptpState is NikonPtpController.State.Streaming || ptpState is NikonPtpController.State.CameraBusy -> {
                    ptpController.requestCapturePhoto { _, msg ->
                        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
                    }
                }
                bleController.state.value is NikonBleController.BleState.Connected -> {
                    bleController.triggerBleShutter { _, msg ->
                        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
                    }
                }
            }
        }

        binding.btnOpenGallery.setOnClickListener {
            openCameraMediaGallery()
        }

        applyDispMode()
        updateQualityBadge()
        updateDebugLogPanelVisibility()
    }

    private fun animateButtonTap(target: View) {
        target.animate().cancel()
        target.animate()
            .scaleX(0.84f)
            .scaleY(0.84f)
            .setDuration(75L)
            .withEndAction {
                target.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
            }
            .start()
    }

    private fun openWifiConnectDialog() {
        binding.etWifiHost.setText(loadLastWifiHost())
        binding.etWifiHost.setSelection(binding.etWifiHost.text?.length ?: 0)
        binding.wifiConnectOverlay.visibility = View.VISIBLE
    }

    private fun openBleConnectDialog() {
        binding.bleConnectOverlay.visibility = View.VISIBLE
        val state = bleController.state.value
        if (state is NikonBleController.BleState.Idle || state is NikonBleController.BleState.Error) {
            requestBlePermissionsAndScan()
        }
    }

    private fun closeBleDialog() {
        if (bleController.state.value is NikonBleController.BleState.Scanning) {
            bleController.stopScan()
        }
        binding.bleConnectOverlay.visibility = View.GONE
        applyImmersiveMode()
    }

    private fun requiredBlePermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun requestBlePermissionsAndScan() {
        val perms = requiredBlePermissions()
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            bleController.startScan()
        } else {
            blePermissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun applyRequestedOrientation(portrait: Boolean) {
        requestedOrientation = if (portrait) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private fun applyResponsiveOrientationLayout(isPortrait: Boolean) {
        binding.tvRotateLabel.text = getString(
            if (isPortrait) R.string.action_rotate_landscape else R.string.action_rotate_portrait
        )

        // 1. Top HUD Bar: 2 clean rows in Portrait, single horizontal strip in Landscape
        binding.topHudBar.orientation = if (isPortrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        binding.topHudBar.gravity = if (isPortrait) Gravity.START else Gravity.CENTER_VERTICAL

        (binding.topStatusRow.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = if (isPortrait) ViewGroup.LayoutParams.MATCH_PARENT else 0
            lp.weight = if (isPortrait) 0f else 1f
            binding.topStatusRow.layoutParams = lp
        }
        (binding.topActionsScroll.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = if (isPortrait) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
            lp.topMargin = if (isPortrait) dpToPx(6) else 0
            binding.topActionsScroll.layoutParams = lp
        }
        val sizeVis = if (isPortrait) View.GONE else View.VISIBLE
        binding.telemetrySizeDivider.visibility = sizeVis
        binding.tvFrameSize.visibility = sizeVis

        // 2. Shutter / REC / Gallery Control Dock: Horizontal thumb dock in Portrait, right edge rail in Landscape
        binding.rightActionRail.orientation = if (isPortrait) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        (binding.rightActionRail.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = if (isPortrait) {
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            } else {
                Gravity.END or Gravity.CENTER_VERTICAL
            }
            lp.bottomMargin = if (isPortrait) dpToPx(104) else 0
            binding.rightActionRail.layoutParams = lp
        }
        (binding.btnOpenGallery.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.topMargin = if (isPortrait) 0 else dpToPx(14)
            lp.marginStart = if (isPortrait) dpToPx(20) else 0
            binding.btnOpenGallery.layoutParams = lp
        }

        // 3. Bottom Nikon Exposure HUD: stacked 2 compact rows in Portrait, wide 1-row bar in Landscape
        binding.bottomNikonHudBar.orientation = if (isPortrait) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        binding.bottomNikonHudBar.gravity = if (isPortrait) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
        binding.hudExposureSpacer.visibility = if (isPortrait) View.GONE else View.VISIBLE
        (binding.hudExposureSecondaryRow.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.topMargin = if (isPortrait) dpToPx(6) else 0
            binding.hudExposureSecondaryRow.layoutParams = lp
        }

        // 4. Debug log panel sizing
        (binding.debugLogPanel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = if (isPortrait) ViewGroup.LayoutParams.MATCH_PARENT else dpToPx(320)
            lp.bottomMargin = if (isPortrait) dpToPx(176) else dpToPx(64)
            binding.debugLogPanel.layoutParams = lp
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun updateQualityBadge() {
        val hq = ptpController.highQualityLiveView
        binding.tvQualityLabel.text = getString(if (hq) R.string.action_quality_hq else R.string.action_quality_std)
        binding.tvQualityLabel.setTextColor(
            ContextCompat.getColor(this, if (hq) R.color.nikon_amber else R.color.text_secondary)
        )
    }

    private fun loadLastWifiHost(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_WIFI_HOST, PtpConstants.PTPIP_DEFAULT_HOST)
            ?: PtpConstants.PTPIP_DEFAULT_HOST
    }

    private fun saveLastWifiHost(host: String) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_WIFI_HOST, host)
            .apply()
    }

    private fun loadPortraitMode(): Boolean {
        return getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ORIENTATION_PORTRAIT, false)
    }

    private fun savePortraitMode(portrait: Boolean) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ORIENTATION_PORTRAIT, portrait)
            .apply()
    }

    private fun openCameraMediaGallery() {
        if (galleryController.isGalleryVisible) return
        lifecycleScope.launch {
            val repo = ptpController.enterPlaybackMode()
            if (repo != null) {
                galleryController.open(repo)
            } else {
                Toast.makeText(this@MainActivity, "Camera not connected", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun applyDispMode() {
        binding.cameraOverlayView.showAfBoxes = dispMode.showAf
        binding.cameraOverlayView.showGrid = dispMode.showGrid
        binding.tvDispLabel.text = dispMode.label

        val isStreaming = ptpController.state.value is NikonPtpController.State.Streaming
        if (isStreaming) {
            binding.bottomNikonHudBar.visibility = if (dispMode.showHudBars) View.VISIBLE else View.GONE
        }
        updateControlRailVisibility()
    }

    private fun updateControlRailVisibility() {
        val ptpState = ptpController.state.value
        val isPtpStreaming = ptpState is NikonPtpController.State.Streaming
        val isPtpBusy = ptpState is NikonPtpController.State.CameraBusy
        val isBleConnected = bleController.state.value is NikonBleController.BleState.Connected

        when {
            isPtpStreaming -> {
                binding.rightActionRail.visibility = if (dispMode.showHudBars) View.VISIBLE else View.GONE
                binding.btnOpenGallery.visibility = View.VISIBLE
            }
            isPtpBusy -> {
                binding.rightActionRail.visibility = View.VISIBLE
                binding.btnOpenGallery.visibility = View.VISIBLE
            }
            isBleConnected -> {
                binding.rightActionRail.visibility = View.VISIBLE
                binding.btnOpenGallery.visibility = View.GONE
            }
            else -> {
                binding.rightActionRail.visibility = View.GONE
            }
        }
    }

    private fun updateDebugLogPanelVisibility() {
        binding.debugLogPanel.visibility = if (debugLogVisible) View.VISIBLE else View.GONE
        val labelColor = ContextCompat.getColor(
            this,
            if (debugLogVisible) R.color.nikon_amber else R.color.text_secondary
        )
        binding.tvLogToggleLabel.setTextColor(labelColor)
    }

    private fun observeControllerAndLogs() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    ptpController.state.collect { state ->
                        renderState(state)
                    }
                }
                launch {
                    ptpController.telemetry.collect { telemetry ->
                        renderNikonTelemetry(telemetry)
                    }
                }
                launch {
                    bleController.state.collect { bleState ->
                        renderBleState(bleState)
                    }
                }
                launch {
                    logger.entries.collect { entries ->
                        renderDebugLogs(entries)
                    }
                }
            }
        }
    }

    private fun renderBleState(state: NikonBleController.BleState) {
        when (state) {
            is NikonBleController.BleState.Idle -> {
                binding.tvBleBadge.text = getString(R.string.action_connect_ble)
                binding.tvBleBadge.setTextColor(Color.parseColor("#60A5FA"))
                binding.tvBleStatus.text = getString(R.string.ble_dialog_hint)
                binding.btnBleScan.text = getString(R.string.ble_scan)
                binding.btnBleDisconnect.visibility = View.GONE
                binding.bleConnectedControls.visibility = View.GONE
                binding.bleDeviceListContainer.removeAllViews()
            }

            is NikonBleController.BleState.Scanning -> {
                binding.tvBleBadge.text = "BT..."
                binding.tvBleBadge.setTextColor(ContextCompat.getColor(this, R.color.nikon_amber))
                binding.btnBleScan.text = "Đang quét..."
                binding.btnBleDisconnect.visibility = View.GONE
                binding.bleConnectedControls.visibility = View.GONE
                binding.tvBleStatus.text = if (state.devices.isEmpty()) {
                    getString(R.string.ble_empty_devices)
                } else {
                    "Tìm thấy ${state.devices.size} máy Nikon Z — chạm để kết nối BLE:"
                }
                populateBleDeviceList(state.devices)
            }

            is NikonBleController.BleState.Connecting -> {
                binding.tvBleBadge.text = "BT..."
                binding.tvBleBadge.setTextColor(ContextCompat.getColor(this, R.color.nikon_amber))
                binding.tvBleStatus.text = "${state.deviceName}: ${state.step}"
                binding.btnBleScan.text = getString(R.string.ble_scan)
                binding.btnBleDisconnect.visibility = View.VISIBLE
                binding.bleConnectedControls.visibility = View.GONE
            }

            is NikonBleController.BleState.Connected -> {
                binding.tvBleBadge.text = "BT ●"
                binding.tvBleBadge.setTextColor(ContextCompat.getColor(this, R.color.status_live_green))
                binding.tvBleStatus.text = "Đã kết nối: ${state.deviceName}\n${state.statusNote}"
                binding.btnBleScan.text = getString(R.string.ble_scan)
                binding.btnBleDisconnect.visibility = View.VISIBLE
                binding.bleConnectedControls.visibility = View.VISIBLE
                binding.bleDeviceListContainer.removeAllViews()
            }

            is NikonBleController.BleState.Error -> {
                binding.tvBleBadge.text = getString(R.string.action_connect_ble)
                binding.tvBleBadge.setTextColor(ContextCompat.getColor(this, R.color.status_error_red))
                binding.tvBleStatus.text = state.message
                binding.btnBleScan.text = getString(R.string.ble_scan)
                binding.btnBleDisconnect.visibility = View.GONE
                binding.bleConnectedControls.visibility = View.GONE
            }
        }
        updateControlRailVisibility()
    }

    private fun populateBleDeviceList(devices: List<NikonBleController.DiscoveredCamera>) {
        val container = binding.bleDeviceListContainer
        container.removeAllViews()
        for (cam in devices) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpToPx(52)
                setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
                setBackgroundResource(R.drawable.bg_button_ghost)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dpToPx(6)
                }
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    bleController.connect(cam)
                }
            }

            val nameCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvName = TextView(this).apply {
                text = cam.name
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            }
            val tvSub = TextView(this).apply {
                val badge = if (cam.isBonded) "Đã ghép nối" else "${cam.rssi} dBm"
                text = "${cam.address}  •  $badge"
                textSize = 10.5f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            }
            nameCol.addView(tvName)
            nameCol.addView(tvSub)

            val tvConnect = TextView(this).apply {
                text = "Kết nối"
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.nikon_amber))
            }
            row.addView(nameCol)
            row.addView(tvConnect)
            container.addView(row)
        }
    }

    private fun renderState(state: NikonPtpController.State) {
        when (state) {
            is NikonPtpController.State.Disconnected -> {
                liveViewRenderer.clearFrame()
                binding.cameraOverlayView.clearOverlay()
                setStatusDotColor(R.color.status_idle_slate)
                binding.tvCameraName.text = getString(R.string.status_waiting_camera)
                binding.tvConnectionSub.text = getString(R.string.status_usb_standby)
                binding.telemetryPill.visibility = View.GONE
                binding.bottomNikonHudBar.visibility = View.GONE
                binding.recBadgePill.visibility = View.GONE
                binding.standbyCard.visibility = View.VISIBLE
                binding.tvStandbyTitle.text = getString(R.string.standby_title)
                binding.tvStandbyMessage.text = state.reason
                updateControlRailVisibility()
            }

            is NikonPtpController.State.RequestingPermission -> {
                setStatusDotColor(R.color.status_connecting_amber)
                binding.tvCameraName.text = state.deviceLabel
                binding.tvConnectionSub.text = "Awaiting Android USB permission..."
                binding.telemetryPill.visibility = View.GONE
                binding.bottomNikonHudBar.visibility = View.GONE
                binding.standbyCard.visibility = View.VISIBLE
                binding.tvStandbyTitle.text = "Grant USB Camera Access"
                binding.tvStandbyMessage.text = "Tap OK on the Android USB dialog for ${state.deviceLabel}."
                updateControlRailVisibility()
            }

            is NikonPtpController.State.Connecting -> {
                setStatusDotColor(R.color.status_connecting_amber)
                binding.tvCameraName.text = state.deviceLabel
                binding.tvConnectionSub.text = state.step
                binding.telemetryPill.visibility = View.GONE
                if (state.isReconnecting) {
                    // Keep last Live View frame on screen during brief seamless Wi-Fi recovery
                    binding.standbyCard.visibility = View.GONE
                } else {
                    binding.bottomNikonHudBar.visibility = View.GONE
                    binding.standbyCard.visibility = View.VISIBLE
                    binding.tvStandbyTitle.text = "Connecting to ${state.deviceLabel}"
                    binding.tvStandbyMessage.text = state.step
                }
                updateControlRailVisibility()
            }

            is NikonPtpController.State.Streaming -> {
                autoReconnectAttempts = 0
                lastSessionWasWifi = state.isWifi
                setStatusDotColor(R.color.status_live_green)
                binding.tvCameraName.text = state.cameraModel
                binding.tvConnectionSub.text = "FW ${state.firmware}  •  ${state.linkInfo}"
                binding.standbyCard.visibility = View.GONE
                binding.telemetryPill.visibility = View.VISIBLE
                binding.tvFps.text = "%.1f FPS".format(state.fps)
                binding.tvResolution.text = "${state.width}×${state.height}"
                binding.tvFrameSize.text = "${state.frameKb} KB"
                binding.bottomNikonHudBar.visibility = if (dispMode.showHudBars) View.VISIBLE else View.GONE
                updateControlRailVisibility()
            }

            is NikonPtpController.State.CameraBusy -> {
                setStatusDotColor(R.color.status_connecting_amber)
                binding.tvCameraName.text = state.cameraModel
                binding.tvConnectionSub.text = state.reason
                binding.standbyCard.visibility = View.GONE
                binding.telemetryPill.visibility = View.GONE
                updateControlRailVisibility()
            }

            is NikonPtpController.State.Playback -> {
                setStatusDotColor(R.color.nikon_amber)
                binding.tvCameraName.text = state.cameraModel
                binding.tvConnectionSub.text = "SD Card Playback"
                binding.standbyCard.visibility = View.GONE
                binding.telemetryPill.visibility = View.GONE
            }

            is NikonPtpController.State.Error -> {
                liveViewRenderer.clearFrame()
                binding.cameraOverlayView.clearOverlay()
                setStatusDotColor(R.color.status_error_red)
                binding.tvCameraName.text = if (state.isWifi) "WI-FI ERROR" else "PTP ERROR"
                binding.tvConnectionSub.text = "Tap RETRY or check camera"
                binding.telemetryPill.visibility = View.GONE
                binding.bottomNikonHudBar.visibility = View.GONE
                binding.recBadgePill.visibility = View.GONE
                binding.standbyCard.visibility = View.VISIBLE
                binding.tvStandbyTitle.text = "Connection Interrupted"
                binding.tvStandbyMessage.text = state.message
                updateControlRailVisibility()

                if (state.recoverable && autoReconnectAttempts < MAX_AUTO_RECONNECT_ATTEMPTS) {
                    autoReconnectAttempts++
                    logger.warn(
                        "Auto-reconnect attempt $autoReconnectAttempts/$MAX_AUTO_RECONNECT_ATTEMPTS in 2.0s..."
                    )
                    scheduleAutoReconnect(delayMs = 2000L, preferWifi = state.isWifi)
                }
            }
        }
    }

    private fun renderNikonTelemetry(t: NikonCameraTelemetry) {
        binding.tvHudMode.text = t.exposureMode
        binding.tvHudShootType.text = if (t.isVideoMode) "VIDEO" else "PHOTO"
        binding.tvHudShutter.text = t.shutterSpeed
        binding.tvHudAperture.text = t.aperture
        binding.tvHudIsoLabel.text = if (t.isAutoIso) "ISO-A" else "ISO"
        binding.tvHudIso.text = t.iso.removePrefix("ISO ").trim()
        binding.tvHudEv.text = t.evBias

        val afTrackSuffix = if (t.afSubjectCount > 0) " (${t.afSubjectCount})" else ""
        binding.tvHudAfMode.text = "${t.focusMode} • ${t.afAreaMode}$afTrackSuffix"
        val afColorRes = when (t.focusState) {
            NikonLiveViewHeader.FocusState.IN_FOCUS -> R.color.status_live_green
            NikonLiveViewHeader.FocusState.SEARCHING -> R.color.status_error_red
            NikonLiveViewHeader.FocusState.IDLE -> if (t.afSubjectCount > 0) R.color.nikon_amber else R.color.text_primary
        }
        binding.tvHudAfMode.setTextColor(ContextCompat.getColor(this, afColorRes))

        binding.tvHudWbAndMeter.text = "WB ${t.whiteBalance} • ${t.meteringMode}"
        binding.tvHudBattery.text = if (t.batteryPercent >= 0) "BAT ${t.batteryPercent}%" else "BAT --%"
        val batColor = when {
            t.batteryPercent in 0..15 -> R.color.status_error_red
            t.batteryPercent in 16..30 -> R.color.nikon_amber
            else -> R.color.text_primary
        }
        binding.tvHudBattery.setTextColor(ContextCompat.getColor(this, batColor))

        binding.tvHudShots.text = when {
            t.isVideoMode && t.movieCountdownSec > 0 -> {
                val m = t.movieCountdownSec / 60
                val s = t.movieCountdownSec % 60
                "REM %02d:%02d".format(m, s)
            }
            t.shotsRemaining >= 0 -> "[${t.shotsRemaining}]"
            else -> "[---]"
        }

        // Passive top REC tally badge (reflects when recording is started from the camera body)
        binding.recBadgePill.visibility = if (t.isRecording) View.VISIBLE else View.GONE
        if (t.isRecording) {
            val mins = t.movieCountdownSec / 60
            val secs = t.movieCountdownSec % 60
            binding.tvRecStatus.text = if (t.movieCountdownSec > 0) "REC %02d:%02d".format(mins, secs) else "REC"
        }
    }

    private fun renderDebugLogs(entries: List<DebugLogStore.Entry>) {
        val builder = SpannableStringBuilder()
        for (i in entries.indices) {
            val e = entries[i]
            val line = e.formatted()
            val start = builder.length
            builder.append(line)
            builder.setSpan(
                ForegroundColorSpan(e.level.colorHex),
                start,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (i < entries.lastIndex) builder.append('\n')
        }
        binding.tvDebugLog.text = builder
        binding.debugScrollView.post {
            binding.debugScrollView.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun setStatusDotColor(colorRes: Int) {
        binding.statusDot.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, colorRes)
        )
    }

    private fun registerUsbReceivers() {
        val permissionFilter = IntentFilter(ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            permissionFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val hardwareFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            this,
            usbHardwareReceiver,
            hardwareFilter,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    private fun scanAndConnectAttachedCamera(
        logWhenEmpty: Boolean,
        forceRestart: Boolean = false
    ) {
        val devices = usbManager.deviceList.values.toList()
        if (devices.isEmpty()) {
            if (logWhenEmpty) {
                logger.usb("USB scan: 0 devices attached on USB Host bus")
            }
            return
        }

        val nikonDevice = devices.firstOrNull { it.vendorId == PtpConstants.NIKON_VENDOR_ID }
        val ptpDevice = nikonDevice ?: devices.firstOrNull { isSupportedCamera(it) }

        if (ptpDevice != null) {
            logger.usb("USB scan found: ${describeDevice(ptpDevice)}")
            handleCameraDevice(ptpDevice, forceRestart = forceRestart)
        } else if (logWhenEmpty) {
            val summary = devices.joinToString { describeDevice(it) }
            logger.warn("USB scan found ${devices.size} device(s), none matching Nikon/PTP: $summary")
        }
    }

    private fun handleCameraDevice(device: UsbDevice, forceRestart: Boolean = false) {
        autoReconnectJob?.cancel()
        if (!forceRestart && ptpController.isConnectedToUsb(device)) {
            logger.info("Already connected to ${describeDevice(device)}")
            return
        }

        if (usbManager.hasPermission(device)) {
            logger.usb("USB permission already granted — starting Nikon Z PTP session")
            ptpController.connectUsbAndStartLiveView(device)
        } else {
            ptpController.markRequestingPermission(device)
            requestUsbPermission(device)
        }
    }

    private fun requestUsbPermission(device: UsbDevice) {
        val explicitIntent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(packageName)
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(this, 0, explicitIntent, flags)
        usbManager.requestPermission(device, pendingIntent)
    }

    private fun registerWifiNetworkCallback() {
        if (wifiNetworkCallbackRegistered) return
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(request, wifiNetworkCallback)
            wifiNetworkCallbackRegistered = true
        }
    }

    private fun unregisterWifiNetworkCallback() {
        if (!wifiNetworkCallbackRegistered) return
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.unregisterNetworkCallback(wifiNetworkCallback)
        }
        wifiNetworkCallbackRegistered = false
    }

    private fun scheduleAutoReconnect(delayMs: Long, preferWifi: Boolean = false) {
        autoReconnectJob?.cancel()
        autoReconnectJob = lifecycleScope.launch {
            delay(delayMs)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                val device = usbManager.deviceList.values.firstOrNull {
                    it.vendorId == PtpConstants.NIKON_VENDOR_ID || isSupportedCamera(it)
                }
                if (!preferWifi && device != null && usbManager.hasPermission(device)) {
                    logger.usb("Auto-reconnecting USB to ${describeDevice(device)}...")
                    ptpController.connectUsbAndStartLiveView(device)
                } else if (preferWifi || lastSessionWasWifi) {
                    val host = loadLastWifiHost()
                    logger.usb("Auto-reconnecting Wi-Fi to $host...")
                    ptpController.connectWifiAndStartLiveView(this@MainActivity, host = host)
                }
            }
        }
    }

    private fun isSupportedCamera(device: UsbDevice): Boolean {
        if (device.vendorId == PtpConstants.NIKON_VENDOR_ID) return true
        if (device.deviceClass == PtpConstants.USB_CLASS_PTP) return true
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == PtpConstants.USB_CLASS_PTP &&
                iface.interfaceSubclass == PtpConstants.USB_SUBCLASS_PTP &&
                iface.interfaceProtocol == PtpConstants.USB_PROTOCOL_PTP
            ) {
                return true
            }
        }
        return false
    }

    private fun describeDevice(device: UsbDevice): String {
        val name = device.productName?.trim().takeUnless { it.isNullOrEmpty() } ?: "USB Device"
        return "$name [VID=0x%04X PID=0x%04X IFs=%d]".format(
            device.vendorId,
            device.productId,
            device.interfaceCount
        )
    }

    private fun Intent.getUsbDeviceExtra(): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.aistudio.zmonitor.ACTION_USB_PERMISSION"
        private const val MAX_AUTO_RECONNECT_ATTEMPTS = 3
        private const val PREFS_NAME = "zmonitor_prefs"
        private const val KEY_WIFI_HOST = "wifi_host"
        private const val KEY_ORIENTATION_PORTRAIT = "orientation_portrait"
    }
}
