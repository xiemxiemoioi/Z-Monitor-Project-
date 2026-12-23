package com.example.ptp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import com.example.ui.DebugLogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * High-level Nikon Z-series PTP Controller (optimized for Nikon Z50 II / EXPEED 7 & Z-series)
 * supporting **both USB-C Host Bulk (`PtpTransport`) and Wi-Fi PTP/IP (`PtpIpTransport`)**.
 *
 * Capabilities:
 * - Seamless dual transport: USB-C OTG cable or Nikon Z Wi-Fi (TCP 15740)
 * - Unlocked-body Live View monitoring (keeps Z50 II physical dials, shutter, LCD & menus usable)
 * - Automatic High-Quality Live View resolution negotiation (`LiveViewImageSize 0xD1AC`) with
 *   stable `HQ` / `STD` mode switching
 * - 30–60fps Live View streaming with zero-GC `inBitmap` reuse
 * - Per-frame Nikon Live View header parsing (AF point, Face/Eye/Subject/Animal boxes, REC, EV meter)
 * - Exact camera exposure telemetry polling (Shutter, Aperture, ISO/Auto-ISO, EV, WB, AF Mode, Battery)
 * - Seamless SD Card Media Playback & Original-Quality Photo/Video Download (`PtpMediaRepository`)
 */
class NikonPtpController(
    private val usbManager: UsbManager,
    private val logger: DebugLogStore,
    private val onFrameReady: (Bitmap, NikonLiveViewHeader?) -> Unit,
    private val acquireDecodeBitmap: (width: Int, height: Int) -> Bitmap?
) {

    sealed class State {
        data class Disconnected(val reason: String) : State()
        data class RequestingPermission(val deviceLabel: String) : State()
        data class Connecting(
            val deviceLabel: String,
            val step: String,
            val isReconnecting: Boolean = false
        ) : State()
        data class Streaming(
            val cameraModel: String,
            val firmware: String,
            val linkInfo: String,
            val isWifi: Boolean,
            val fps: Float,
            val width: Int,
            val height: Int,
            val frameKb: Int,
            val busyRetries: Int
        ) : State()

        data class CameraBusy(
            val cameraModel: String,
            val firmware: String,
            val reason: String
        ) : State()

        data class Playback(val cameraModel: String, val firmware: String) : State()
        data class Error(val message: String, val recoverable: Boolean = true, val isWifi: Boolean = false) : State()
    }

    data class DeviceInfo(
        val manufacturer: String,
        val model: String,
        val version: String
    )

    private class CameraStatusException(message: String) : IOException(message)

    private data class DevicePropEnumInfo(
        val dataType: Int,
        val writable: Boolean,
        val currentValue: Long,
        val supportedValues: List<Long>
    )

    private sealed class CameraAction {
        data class CapturePhoto(
            val onResult: (Boolean, String) -> Unit
        ) : CameraAction()
    }

    private val pendingActions = ConcurrentLinkedQueue<CameraAction>()

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<State>(
        State.Disconnected("Connect Nikon Z via USB-C cable or Wi-Fi")
    )
    val state: StateFlow<State> = _state.asStateFlow()

    private val _telemetry = MutableStateFlow(NikonCameraTelemetry())
    val telemetry: StateFlow<NikonCameraTelemetry> = _telemetry.asStateFlow()

    @Volatile
    private var transport: PtpSessionTransport? = null

    @Volatile
    private var activeUsbDevice: UsbDevice? = null

    @Volatile
    private var activeWifiHost: String? = null

    @Volatile
    private var activeDevInfo: DeviceInfo? = null

    @Volatile
    private var sessionOpen = false

    @Volatile
    private var liveViewActive = false

    @Volatile
    private var hostModeEnabled = false

    @Volatile
    private var appModeEnabled = false

    @Volatile
    private var latestHeader: NikonLiveViewHeader? = null

    @Volatile
    var highQualityLiveView: Boolean = true
        private set

    private val pendingQualityChange = AtomicBoolean(false)
    private val playbackModeRequested = AtomicBoolean(false)

    @Volatile
    private var playbackReadyDeferred: CompletableDeferred<PtpMediaRepository?>? = null

    private var sessionJob: Job? = null

    private val boundsOptions = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    private val decodeOptions = BitmapFactory.Options().apply {
        inMutable = true
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inSampleSize = 1
        @Suppress("DEPRECATION")
        inDither = false
    }

    // Cached decoded frame dimensions so steady-state frames skip the extra inJustDecodeBounds pass
    private var cachedDecodeWidth = 0
    private var cachedDecodeHeight = 0

    // Triple-buffered raw JPEG handoff for 2-stage pipelining (Network/USB Fetch || CPU JPEG Decode)
    private class RawJpegSlot {
        var bytes: ByteArray = ByteArray(128 * 1024)
        var length: Int = 0
        var frameKb: Int = 0
        var header: NikonLiveViewHeader? = null

        fun ensureCapacity(required: Int) {
            if (bytes.size < required) {
                val nextSize = ((required + 32767) / 32768) * 32768
                bytes = ByteArray(nextSize)
            }
        }
    }

    private val jpegHandoffLock = Any()
    private var ioJpegSlot = RawJpegSlot()
    private var pendingJpegSlot = RawJpegSlot()
    private var decodeJpegSlot = RawJpegSlot()
    private var hasPendingJpeg = false

    fun markRequestingPermission(device: UsbDevice) {
        val label = formatDeviceLabel(device)
        _state.value = State.RequestingPermission(label)
        logger.usb("Requesting USB permission for $label")
    }

    fun markDisconnected(reason: String) {
        _state.value = State.Disconnected(reason)
        _telemetry.value = NikonCameraTelemetry()
    }

    fun isConnectedToUsb(device: UsbDevice): Boolean {
        val current = activeUsbDevice ?: return false
        return current.deviceId == device.deviceId && sessionJob?.isActive == true
    }

    fun isConnectedWifi(): Boolean {
        return activeWifiHost != null && sessionJob?.isActive == true
    }

    /**
     * Toggles High-Quality Live View (`LiveViewImageSize 0xD1AC` highest supported preset vs balanced VGA).
     * Applied immediately on the live connection without dropping the session.
     */
    fun setHighQualityLiveView(enabled: Boolean) {
        if (highQualityLiveView == enabled) return
        highQualityLiveView = enabled
        pendingQualityChange.set(true)
        logger.ptp("Live View quality set to ${if (enabled) "HQ (High-Res)" else "STD (Balanced)"}")
    }

    /**
     * Triggers full-resolution photo capture directly onto the camera's SD card (`0x9207`)
     * without permanently locking the camera body LCD/buttons.
     */
    fun requestCapturePhoto(onResult: (Boolean, String) -> Unit) {
        if (!sessionOpen || transport?.isOpen != true) {
            onResult(false, "Chưa kết nối máy ảnh")
            return
        }
        if (pendingActions.any { it is CameraAction.CapturePhoto }) return
        pendingActions.offer(CameraAction.CapturePhoto(onResult))
    }

    fun connectUsbAndStartLiveView(device: UsbDevice) {
        playbackModeRequested.set(false)
        val previousJob = sessionJob
        sessionJob = controllerScope.launch {
            if (previousJob != null && previousJob.isActive) {
                previousJob.cancelAndJoin()
            }
            val vidPid = "0x%04X:0x%04X".format(device.vendorId, device.productId)
            val usbLabel = formatDeviceLabel(device)
            activeUsbDevice = device
            activeWifiHost = null
            runSessionLifecycle(
                connectLabel = usbLabel,
                linkInfo = "USB-C • $vidPid",
                isWifi = false,
                fallbackModel = device.productName?.trim().orEmpty().ifEmpty { "Nikon Z Camera" },
                fallbackManufacturer = device.manufacturerName?.trim().orEmpty().ifEmpty { "Nikon" },
                openTransport = {
                    _state.value = State.Connecting(usbLabel, "Opening USB Bulk/Interrupt endpoints...")
                    logger.usb("Opening USB device $usbLabel ($vidPid)")
                    PtpTransport.open(usbManager, device, logger)
                }
            )
        }
    }

    fun connectWifiAndStartLiveView(
        context: Context,
        host: String = PtpConstants.PTPIP_DEFAULT_HOST,
        port: Int = PtpConstants.PTPIP_DEFAULT_PORT
    ) {
        val appContext = context.applicationContext
        val cleanHost = host.trim().ifEmpty { PtpConstants.PTPIP_DEFAULT_HOST }
        playbackModeRequested.set(false)
        val previousJob = sessionJob
        sessionJob = controllerScope.launch {
            if (previousJob != null && previousJob.isActive) {
                previousJob.cancelAndJoin()
            }
            val label = "Wi-Fi $cleanHost:$port"
            activeUsbDevice = null
            activeWifiHost = cleanHost
            runSessionLifecycle(
                connectLabel = label,
                linkInfo = "Wi-Fi • $cleanHost",
                isWifi = true,
                fallbackModel = "Nikon Z Wi-Fi",
                fallbackManufacturer = "Nikon",
                openTransport = {
                    _state.value = State.Connecting(label, "Connecting PTP/IP TCP $cleanHost:$port...")
                    logger.usb("Connecting to Nikon Z over Wi-Fi PTP/IP ($cleanHost:$port)...")
                    PtpIpTransport.connect(
                        context = appContext,
                        host = cleanHost,
                        port = port,
                        clientName = "ZMonitor",
                        logger = logger
                    )
                }
            )
        }
    }

    suspend fun stopAndClose(reason: String = "Disconnected", sendPtpShutdown: Boolean = true) {
        playbackModeRequested.set(false)
        playbackReadyDeferred?.complete(null)
        val job = sessionJob
        sessionJob = null
        if (job != null && job.isActive) {
            job.cancelAndJoin()
        }
        teardownTransport(sendPtpShutdown = sendPtpShutdown)
        _state.value = State.Disconnected(reason)
        _telemetry.value = NikonCameraTelemetry()
    }

    fun stopAsync(reason: String, sendPtpShutdown: Boolean) {
        controllerScope.launch {
            stopAndClose(reason = reason, sendPtpShutdown = sendPtpShutdown)
        }
    }

    /**
     * Pauses Live View cleanly (`EndLiveView 0x9202`) so SD card storage reads & original photo
     * downloads run at full speed without `DeviceBusy (0x2019)`.
     */
    suspend fun enterPlaybackMode(): PtpMediaRepository? {
        val ptp = transport ?: return null
        if (!ptp.isOpen || !sessionOpen) return null
        if (playbackModeRequested.get()) {
            return PtpMediaRepository(ptp, logger)
        }

        val deferred = CompletableDeferred<PtpMediaRepository?>()
        playbackReadyDeferred = deferred
        playbackModeRequested.set(true)
        return deferred.await()
    }

    /**
     * Exits camera playback / gallery mode and resumes Live View streaming immediately.
     */
    fun exitPlaybackMode() {
        playbackReadyDeferred?.complete(null)
        playbackReadyDeferred = null
        playbackModeRequested.set(false)
    }

    private suspend fun runSessionLifecycle(
        connectLabel: String,
        linkInfo: String,
        isWifi: Boolean,
        fallbackModel: String,
        fallbackManufacturer: String,
        openTransport: suspend () -> PtpSessionTransport
    ) {
        var wifiReconnectAttempt = 0
        var hasEverStreamed = false
        var lastKnownModel = fallbackModel

        while (controllerScope.isActive) {
            sessionOpen = false
            liveViewActive = false
            hostModeEnabled = false
            appModeEnabled = false
            latestHeader = null
            pendingQualityChange.set(false)

            var shouldRetryWifi = false
            var retryReason = ""

            try {
                val ptp = openTransport()
                transport = ptp

                val initialModel = (ptp as? PtpIpTransport)?.responderName ?: lastKnownModel
                lastKnownModel = initialModel

                _state.value = State.Connecting(
                    deviceLabel = initialModel,
                    step = "Reading PTP DeviceInfo (0x1001)...",
                    isReconnecting = wifiReconnectAttempt > 0
                )
                val devInfo = readDeviceInfoWithPipeRecovery(ptp, fallbackManufacturer, initialModel)
                activeDevInfo = devInfo
                lastKnownModel = devInfo.model
                logger.ptp("Camera: ${devInfo.manufacturer} ${devInfo.model} (FW ${devInfo.version}) via ${ptp.linkLabel}")

                _state.value = State.Connecting(
                    deviceLabel = devInfo.model,
                    step = "OpenSession (0x1002)...",
                    isReconnecting = wifiReconnectAttempt > 0
                )
                openSessionWithRecovery(ptp)
                sessionOpen = true

                _state.value = State.Connecting(
                    deviceLabel = devInfo.model,
                    step = "Querying Nikon Z Live View state...",
                    isReconnecting = wifiReconnectAttempt > 0
                )
                val lvDiag = queryNikonLiveViewDiagnostics(ptp)
                logNikonDiagnostics(lvDiag)

                _state.value = State.Connecting(
                    deviceLabel = devInfo.model,
                    step = "Configuring High-Quality Live View...",
                    isReconnecting = wifiReconnectAttempt > 0
                )
                configureLiveViewQuality(ptp, preferHighQuality = highQualityLiveView)

                _state.value = State.Connecting(
                    deviceLabel = devInfo.model,
                    step = "Starting Nikon Z Live View (0x9201)...",
                    isReconnecting = wifiReconnectAttempt > 0
                )
                activateLiveViewForNikonZ(ptp, lvDiag)
                liveViewActive = true

                _state.value = State.Connecting(
                    deviceLabel = devInfo.model,
                    step = "Waiting for DeviceReady (0x90C8)...",
                    isReconnecting = wifiReconnectAttempt > 0
                )
                waitForDeviceReady(ptp, maxAttempts = 50, retryDelayMs = 50L)

                // Re-apply HQ size after LV start in case camera only allows 0xD1AC changes while LV is active
                configureLiveViewQuality(ptp, preferHighQuality = highQualityLiveView, logIfUnchanged = false)

                refreshCameraTelemetry(ptp, slowTick = true)

                logger.ptp("Entering pipelined GetLiveViewImage (0x9203) loop (${ptp.linkLabel})")
                streamLiveViewLoop(
                    ptp = ptp,
                    devInfo = devInfo,
                    linkInfo = linkInfo,
                    onStreamHealthy = {
                        hasEverStreamed = true
                        wifiReconnectAttempt = 0
                    }
                )
                return
            } catch (ce: CancellationException) {
                logger.info("PTP session cancelled")
                throw ce
            } catch (cs: CameraStatusException) {
                logger.error("Camera refused Live View: ${cs.message}")
                _state.value = State.Error(
                    message = cs.message ?: "Camera status prevented Live View",
                    recoverable = false,
                    isWifi = isWifi
                )
                return
            } catch (e: Throwable) {
                logger.error("PTP session failed ($connectLabel)", e)
                val canAutoRetryWifi = isWifi &&
                    hasEverStreamed &&
                    wifiReconnectAttempt < WIFI_RECONNECT_BACKOFF_MS.size &&
                    controllerScope.isActive
                if (canAutoRetryWifi) {
                    shouldRetryWifi = true
                    retryReason = e.message ?: "Wi-Fi link interrupted"
                } else {
                    _state.value = State.Error(
                        message = e.message ?: "PTP communication error",
                        recoverable = true,
                        isWifi = isWifi
                    )
                    return
                }
            } finally {
                withContext(NonCancellable) {
                    playbackReadyDeferred?.complete(null)
                    playbackReadyDeferred = null
                    teardownTransport(
                        sendPtpShutdown = !shouldRetryWifi,
                        preserveLinkTarget = shouldRetryWifi
                    )
                }
            }

            if (shouldRetryWifi) {
                val backoffMs = WIFI_RECONNECT_BACKOFF_MS[wifiReconnectAttempt]
                wifiReconnectAttempt++
                val attemptLabel = "$wifiReconnectAttempt/${WIFI_RECONNECT_BACKOFF_MS.size}"
                logger.warn("Wi-Fi dropped ($retryReason) — seamless auto-reconnect $attemptLabel in ${backoffMs}ms...")
                _state.value = State.Connecting(
                    deviceLabel = lastKnownModel,
                    step = "Wi-Fi reconnecting ($attemptLabel)...",
                    isReconnecting = true
                )
                delay(backoffMs)
            } else {
                return
            }
        }
    }

    private suspend fun readDeviceInfoWithPipeRecovery(
        ptp: PtpSessionTransport,
        fallbackManufacturer: String,
        fallbackModel: String
    ): DeviceInfo {
        repeat(2) { attempt ->
            try {
                ptp.resetTransactionId()
                val resp = ptp.executeCommand(
                    opCode = PtpConstants.OP_GET_DEVICE_INFO,
                    timeoutMs = if (ptp.isWifi) 3000 else 1500,
                    forceTransactionId = 0
                )
                if (resp.isOk && resp.dataLength > 12) {
                    return parseDeviceInfoDataset(resp.data, resp.dataLength, fallbackManufacturer, fallbackModel)
                }
                logger.warn("GetDeviceInfo returned ${PtpConstants.responseCodeName(resp.responseCode)}")
                return DeviceInfo(fallbackManufacturer, fallbackModel, if (ptp.isWifi) "Wi-Fi" else "USB")
            } catch (ce: CancellationException) {
                throw ce
            } catch (io: IOException) {
                if (attempt == 0 && !ptp.isWifi) {
                    logger.warn("GetDeviceInfo I/O error (${io.message}) — resetting USB pipes...")
                    ptp.clearEndpointsAndReset(includeClassReset = true)
                    delay(250L)
                } else {
                    logger.warn("GetDeviceInfo skipped: ${io.message}")
                    return DeviceInfo(fallbackManufacturer, fallbackModel, if (ptp.isWifi) "Wi-Fi" else "USB")
                }
            }
        }
        return DeviceInfo(fallbackManufacturer, fallbackModel, if (ptp.isWifi) "Wi-Fi" else "USB")
    }

    private suspend fun openSessionWithRecovery(ptp: PtpSessionTransport) {
        var lastError: Throwable? = null
        val timeout = if (ptp.isWifi) 4000 else 2000
        repeat(2) { attempt ->
            try {
                ptp.resetTransactionId()
                var resp = ptp.executeCommand(
                    opCode = PtpConstants.OP_OPEN_SESSION,
                    params = intArrayOf(SESSION_ID),
                    timeoutMs = timeout,
                    forceTransactionId = 0
                )
                logger.ptp(
                    "OpenSession(0x1002) -> ${PtpConstants.hex16(resp.responseCode)} " +
                        "(${PtpConstants.responseCodeName(resp.responseCode)})"
                )

                if (resp.responseCode == PtpConstants.RESP_SESSION_ALREADY_OPEN) {
                    logger.warn("Session already open (0x201E) — sending CloseSession & retrying")
                    runCatchingNonCancel {
                        ptp.executeCommand(PtpConstants.OP_CLOSE_SESSION, timeoutMs = 1500)
                    }
                    delay(150L)
                    ptp.resetTransactionId()
                    resp = ptp.executeCommand(
                        opCode = PtpConstants.OP_OPEN_SESSION,
                        params = intArrayOf(SESSION_ID),
                        timeoutMs = timeout,
                        forceTransactionId = 0
                    )
                    logger.ptp(
                        "OpenSession retry -> ${PtpConstants.hex16(resp.responseCode)} " +
                            "(${PtpConstants.responseCodeName(resp.responseCode)})"
                    )
                }

                if (resp.isOk || resp.responseCode == PtpConstants.RESP_SESSION_ALREADY_OPEN) {
                    return
                }
                throw IOException(
                    "OpenSession failed: ${PtpConstants.hex16(resp.responseCode)} " +
                        "(${PtpConstants.responseCodeName(resp.responseCode)})"
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (io: IOException) {
                lastError = io
                if (attempt == 0 && !ptp.isWifi) {
                    logger.warn("OpenSession I/O error — clearing USB halt & retrying once...")
                    ptp.clearEndpointsAndReset(includeClassReset = true)
                    delay(300L)
                } else {
                    throw io
                }
            }
        }
        throw lastError ?: IOException("OpenSession failed")
    }

    /**
     * Queries `GetDevicePropDesc (0x1014)` for Nikon `LiveViewImageSize (0xD1AC)` and
     * `LiveViewImageCompression (0xD1BC)` to select a higher-resolution, stable Live View stream
     * (e.g., XGA 1024×680+ instead of default VGA 640×424) safely without breaking unsupported bodies.
     */
    private suspend fun configureLiveViewQuality(
        ptp: PtpSessionTransport,
        preferHighQuality: Boolean,
        logIfUnchanged: Boolean = true
    ) {
        // 1. LiveViewImageSize (0xD1AC): 1=QVGA, 2=VGA (640x424), 3=XGA/HQ (1024x680+)
        val sizeDesc = queryDevicePropEnumDesc(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_IMAGE_SIZE)
        if (sizeDesc != null) {
            val supported = sizeDesc.supportedValues.sorted()
            val targetValue = if (supported.isNotEmpty()) {
                if (preferHighQuality) {
                    supported.last() // Highest supported preset (typically 3 = XGA/HQ)
                } else {
                    // Balanced stable preset (prefer 2 = VGA if available, else median)
                    supported.firstOrNull { it == 2L } ?: supported[supported.size / 2]
                }
            } else {
                if (preferHighQuality) 3L else 2L
            }

            if (sizeDesc.writable && targetValue != sizeDesc.currentValue) {
                val setResp = setDevicePropTyped(
                    ptp = ptp,
                    propCode = PtpConstants.DPC_NIKON_LIVE_VIEW_IMAGE_SIZE,
                    dataType = sizeDesc.dataType,
                    value = targetValue
                )
                logger.ptp(
                    "LiveViewImageSize(0xD1AC): ${sizeDesc.currentValue} -> $targetValue " +
                        "(supported=$supported) => ${setResp?.let { PtpConstants.responseCodeName(it.responseCode) } ?: "err"}"
                )
            } else if (logIfUnchanged) {
                logger.ptp(
                    "LiveViewImageSize(0xD1AC)=${sizeDesc.currentValue} " +
                        "(supported=$supported, writable=${sizeDesc.writable})"
                )
            }
        } else if (preferHighQuality && logIfUnchanged) {
            // Fallback: try setting 0xD1AC=3 (XGA) directly if GetDevicePropDesc isn't supported
            val cur = getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_IMAGE_SIZE)
            if (cur != null && cur < 3L) {
                val resp = setDevicePropUInt8(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_IMAGE_SIZE, 3)
                logger.ptp(
                    "LiveViewImageSize(0xD1AC) $cur -> 3 => " +
                        (resp?.let { PtpConstants.responseCodeName(it.responseCode) } ?: "unsupported")
                )
            }
        }

        // 2. LiveViewImageCompression (0xD1BC) — log & prefer higher quality if camera exposes it as writable
        val compDesc = queryDevicePropEnumDesc(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_IMAGE_COMPRESSION)
        if (compDesc != null && compDesc.supportedValues.isNotEmpty()) {
            val sorted = compDesc.supportedValues.sorted()
            // On Nikon, lower compression index (e.g. 0 or 1) or Fine preset gives cleaner JPEG detail
            val targetComp = if (preferHighQuality) sorted.first() else sorted.last()
            if (compDesc.writable && targetComp != compDesc.currentValue) {
                val setResp = setDevicePropTyped(
                    ptp = ptp,
                    propCode = PtpConstants.DPC_NIKON_LIVE_VIEW_IMAGE_COMPRESSION,
                    dataType = compDesc.dataType,
                    value = targetComp
                )
                logger.ptp(
                    "LiveViewCompression(0xD1BC): ${compDesc.currentValue} -> $targetComp => " +
                        (setResp?.let { PtpConstants.responseCodeName(it.responseCode) } ?: "err")
                )
            }
        }
    }

    private suspend fun queryDevicePropEnumDesc(
        ptp: PtpSessionTransport,
        propCode: Int
    ): DevicePropEnumInfo? {
        val (respCode, data) = runCatchingNonCancel {
            ptp.executeCommandCopyData(
                opCode = PtpConstants.OP_GET_DEVICE_PROP_DESC,
                params = intArrayOf(propCode),
                timeoutMs = 1500
            )
        } ?: return null

        if (respCode != PtpConstants.RESP_OK || data.size < 8) return null

        val dataType = PtpTransport.getUInt16LE(data, 2)
        val elemSize = when (dataType) {
            0x0001, 0x0002 -> 1 // INT8 / UINT8
            0x0003, 0x0004 -> 2 // INT16 / UINT16
            0x0005, 0x0006 -> 4 // INT32 / UINT32
            else -> return null
        }
        val getSet = data[4].toInt() and 0xFF
        val minSize = 5 + elemSize * 2 + 1
        if (data.size < minSize) return null

        fun readElem(offset: Int): Long = when (elemSize) {
            1 -> (data[offset].toLong() and 0xFFL)
            2 -> PtpTransport.getUInt16LE(data, offset).toLong()
            else -> PtpTransport.getUInt32LE(data, offset)
        }

        val currentValue = readElem(5 + elemSize)
        val formFlagOffset = 5 + elemSize * 2
        val formFlag = data[formFlagOffset].toInt() and 0xFF
        val values = mutableListOf<Long>()

        if (formFlag == 0x02 && formFlagOffset + 3 <= data.size) {
            // Enumeration form: [2B count][count * elemSize]
            val count = PtpTransport.getUInt16LE(data, formFlagOffset + 1).coerceIn(0, 64)
            var pos = formFlagOffset + 3
            for (i in 0 until count) {
                if (pos + elemSize > data.size) break
                values.add(readElem(pos))
                pos += elemSize
            }
        } else if (formFlag == 0x01 && formFlagOffset + 1 + elemSize * 3 <= data.size) {
            // Range form: [min][max][step]
            val minV = readElem(formFlagOffset + 1)
            val maxV = readElem(formFlagOffset + 1 + elemSize)
            val stepV = readElem(formFlagOffset + 1 + elemSize * 2).coerceAtLeast(1L)
            var v = minV
            while (v <= maxV && values.size < 32) {
                values.add(v)
                v += stepV
            }
        }

        return DevicePropEnumInfo(
            dataType = dataType,
            writable = getSet == 0x01,
            currentValue = currentValue,
            supportedValues = values
        )
    }

    private suspend fun setDevicePropTyped(
        ptp: PtpSessionTransport,
        propCode: Int,
        dataType: Int,
        value: Long
    ): PtpResponse? {
        val payload = when (dataType) {
            0x0001, 0x0002 -> byteArrayOf((value and 0xFFL).toByte())
            0x0003, 0x0004 -> ByteArray(2).also { PtpTransport.putUInt16LE(it, 0, value.toInt()) }
            0x0005, 0x0006 -> ByteArray(4).also { PtpTransport.putUInt32LE(it, 0, value.toInt()) }
            else -> byteArrayOf((value and 0xFFL).toByte())
        }
        return runCatchingNonCancel {
            ptp.executeCommandWithDataOut(
                opCode = PtpConstants.OP_SET_DEVICE_PROP_VALUE,
                params = intArrayOf(propCode),
                payload = payload,
                timeoutMs = 2000
            )
        }
    }

    private data class NikonLiveViewDiag(
        val liveViewStatus: Int?,
        val liveViewProhibit: Long?,
        val applicationMode: Int?,
        val liveViewSelector: Int?,
        val exposureMode: Int?,
        val batteryLevel: Int?
    )

    private suspend fun queryNikonLiveViewDiagnostics(ptp: PtpSessionTransport): NikonLiveViewDiag {
        val lvStatus = getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_STATUS)?.toInt()
        val lvProhibit = getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_PROHIBIT)
        val appMode = getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_APPLICATION_MODE)?.toInt()
        val lvSelector = getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_SELECTOR)?.toInt()
        val expMode = getDevicePropUInt(ptp, PtpConstants.DPC_EXPOSURE_PROGRAM_MODE)?.toInt()
        val battery = getDevicePropUInt(ptp, PtpConstants.DPC_BATTERY_LEVEL)?.toInt()
        return NikonLiveViewDiag(lvStatus, lvProhibit, appMode, lvSelector, expMode, battery)
    }

    private fun logNikonDiagnostics(d: NikonLiveViewDiag) {
        val expStr = d.exposureMode?.let { PtpConstants.exposureModeName(it) } ?: "?"
        val prohibitStr = d.liveViewProhibit?.let { PtpConstants.hex32(it) } ?: "?"
        logger.ptp(
            "Z-State: LV=${d.liveViewStatus ?: "?"} Prohibit=$prohibitStr " +
                "AppMode=${d.applicationMode ?: "?"} LvSel=${d.liveViewSelector ?: "?"} " +
                "Mode=$expStr Bat=${d.batteryLevel?.let { "$it%" } ?: "?"}"
        )
    }

    /**
     * Activates Nikon Z Live View while prioritizing **Camera Control Mode (`ChangeCameraMode 0x90C2 = 0`)**
     * so the camera's physical rear LCD, touchscreen, dials, shutter button, AF-ON, and menus remain
     * fully interactive while mirroring Live View over USB-C or Wi-Fi.
     */
    private suspend fun activateLiveViewForNikonZ(ptp: PtpSessionTransport, initialDiag: NikonLiveViewDiag) {
        if (initialDiag.liveViewStatus == 1 || initialDiag.liveViewStatus == 3) {
            if (probeLiveViewFrame(ptp, "already active LV=${initialDiag.liveViewStatus}")) {
                ensureCameraBodyUnlocked(ptp)
                return
            }
        }

        waitForDeviceReadyBestEffort(ptp, maxAttempts = 10, retryDelayMs = 50L)
        ensureCameraBodyUnlocked(ptp)

        // Strategy 1: Direct StartLiveView (0x9201) in Camera Control Mode (zero body lock!)
        var code = tryStartLiveViewOnce(ptp, "camera-mode direct")
        if (code == PtpConstants.RESP_OK) {
            logger.ptp("Live View active in Camera Control Mode (body LCD & buttons unlocked)")
            return
        }

        // Strategy 2: Nikon Z Dual Live View — SetDevicePropValue(LiveViewStatus 0xD1A2 = 3 On_RemoteLV)
        if (isStatusRetryable(code)) {
            logger.ptp("Trying Nikon Z Dual Live View: SetProp(0xD1A2 = 3 On_RemoteLV)...")
            val lv3Resp = setDevicePropUInt8(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_STATUS, 3)
            if (lv3Resp != null) {
                logger.ptp(
                    "SetProp(0xD1A2=3) -> ${PtpConstants.hex16(lv3Resp.responseCode)} " +
                        "(${PtpConstants.responseCodeName(lv3Resp.responseCode)})"
                )
                if (lv3Resp.isOk) {
                    delay(120L)
                    waitForDeviceReadyBestEffort(ptp, maxAttempts = 20, retryDelayMs = 50L)
                    if (probeLiveViewFrame(ptp, "after 0xD1A2=3")) return
                    code = tryStartLiveViewOnce(ptp, "after 0xD1A2=3")
                    if (code == PtpConstants.RESP_OK) return
                }
            }
        }

        // Strategy 3: Set ApplicationMode (0xD1F0 = 1) WITHOUT locking ChangeCameraMode(1)
        if (isStatusRetryable(code)) {
            logger.ptp("Trying ApplicationMode(0xD1F0 = 1) in Camera Control Mode...")
            val appResp = setDevicePropUInt8(ptp, PtpConstants.DPC_NIKON_APPLICATION_MODE, 1)
            if (appResp != null) {
                logger.ptp(
                    "SetProp(0xD1F0=1) -> ${PtpConstants.hex16(appResp.responseCode)} " +
                        "(${PtpConstants.responseCodeName(appResp.responseCode)})"
                )
                if (appResp.isOk) {
                    appModeEnabled = true
                    delay(150L)
                    waitForDeviceReadyBestEffort(ptp, maxAttempts = 20, retryDelayMs = 50L)

                    code = tryStartLiveViewOnce(ptp, "after ApplicationMode=1")
                    if (code == PtpConstants.RESP_OK) {
                        ensureCameraBodyUnlocked(ptp)
                        if (probeLiveViewFrame(ptp, "unlocked after AppMode=1")) return
                    }

                    val lv3AppResp = setDevicePropUInt8(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_STATUS, 3)
                    if (lv3AppResp != null && lv3AppResp.isOk) {
                        delay(120L)
                        waitForDeviceReadyBestEffort(ptp, maxAttempts = 15, retryDelayMs = 50L)
                        if (probeLiveViewFrame(ptp, "AppMode=1 + 0xD1A2=3")) return
                    }
                }
            }
        }

        // Strategy 4: Clear stale Live View state with EndLiveView(0x9202) and retry
        if (code == PtpConstants.RESP_NIKON_INVALID_STATUS) {
            logger.ptp("Sending EndLiveView(0x9202) to clear stale state (keeping body unlocked)...")
            runCatchingNonCancel {
                val endResp = ptp.executeCommand(PtpConstants.OP_NIKON_END_LIVE_VIEW, timeoutMs = 1500)
                logger.ptp("EndLiveView -> ${PtpConstants.responseCodeName(endResp.responseCode)}")
            }
            delay(200L)
            waitForDeviceReadyBestEffort(ptp, maxAttempts = 15, retryDelayMs = 50L)
            code = tryStartLiveViewOnce(ptp, "after EndLiveView reset")
            if (code == PtpConstants.RESP_OK) return
        }

        // Strategy 5 (Last resort): Brief Host handshake -> StartLiveView -> IMMEDIATELY unlock body (ChangeCameraMode=0)
        if (isStatusRetryable(code)) {
            logger.ptp("Trying transient Host handshake + immediate body unlock (0x90C2: 1 -> 0)...")
            val hostResp = runCatchingNonCancel {
                ptp.executeCommand(
                    opCode = PtpConstants.OP_NIKON_CHANGE_CAMERA_MODE,
                    params = intArrayOf(1),
                    timeoutMs = 2000
                )
            }
            if (hostResp != null && hostResp.isOk) {
                hostModeEnabled = true
                waitForDeviceReadyBestEffort(ptp, maxAttempts = 20, retryDelayMs = 50L)
                code = tryStartLiveViewOnce(ptp, "transient Host handshake")
                if (code == PtpConstants.RESP_OK) {
                    waitForDeviceReadyBestEffort(ptp, maxAttempts = 25, retryDelayMs = 50L)
                    val unlockResp = runCatchingNonCancel {
                        ptp.executeCommand(
                            opCode = PtpConstants.OP_NIKON_CHANGE_CAMERA_MODE,
                            params = intArrayOf(0),
                            timeoutMs = 2000
                        )
                    }
                    logger.ptp(
                        "Release body lock ChangeCameraMode(0) -> " +
                            (unlockResp?.let { PtpConstants.responseCodeName(it.responseCode) } ?: "null")
                    )
                    if (unlockResp != null && unlockResp.isOk) {
                        hostModeEnabled = false
                        delay(120L)
                        waitForDeviceReadyBestEffort(ptp, maxAttempts = 15, retryDelayMs = 50L)
                        if (probeLiveViewFrame(ptp, "unlocked after transient handshake")) {
                            logger.ptp("SUCCESS: Camera body UNLOCKED + Live View streaming!")
                            return
                        }
                        val lv3Retry = setDevicePropUInt8(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_STATUS, 3)
                        if (lv3Retry != null && lv3Retry.isOk) {
                            delay(100L)
                            if (probeLiveViewFrame(ptp, "unlocked 0xD1A2=3")) {
                                logger.ptp("SUCCESS: Dual LV (0xD1A2=3) active with camera body UNLOCKED!")
                                return
                            }
                        }
                        logger.warn(
                            "Camera FW terminated LV on ChangeCameraMode(0) — re-enabling Host LV as fallback"
                        )
                        val reHost = runCatchingNonCancel {
                            ptp.executeCommand(PtpConstants.OP_NIKON_CHANGE_CAMERA_MODE, intArrayOf(1), 2000)
                        }
                        if (reHost != null && reHost.isOk) {
                            hostModeEnabled = true
                            waitForDeviceReadyBestEffort(ptp, maxAttempts = 20, retryDelayMs = 50L)
                            code = tryStartLiveViewOnce(ptp, "fallback Host LV")
                            if (code == PtpConstants.RESP_OK) return
                        }
                    } else {
                        return
                    }
                }
            }
        }

        if (probeLiveViewFrame(ptp, "final direct probe")) return

        val freshDiag = queryNikonLiveViewDiagnostics(ptp)
        logNikonDiagnostics(freshDiag)
        val prohibitHex = freshDiag.liveViewProhibit?.let { PtpConstants.hex32(it) } ?: "N/A"
        val hint = buildProhibitHint(freshDiag)

        throw CameraStatusException(
            "StartLiveView(0x9201) rejected: ${PtpConstants.hex16(code)} " +
                "(${PtpConstants.responseCodeName(code)}), Prohibit=$prohibitHex. $hint"
        )
    }

    private fun isStatusRetryable(code: Int): Boolean {
        return code == PtpConstants.RESP_NIKON_INVALID_STATUS ||
            code == PtpConstants.RESP_NIKON_LIVE_VIEW_PROHIBITED ||
            code == PtpConstants.RESP_ACCESS_DENIED ||
            code == PtpConstants.RESP_NIKON_NOT_LIVE_VIEW
    }

    private suspend fun ensureCameraBodyUnlocked(ptp: PtpSessionTransport) {
        val resp = runCatchingNonCancel {
            ptp.executeCommand(
                opCode = PtpConstants.OP_NIKON_CHANGE_CAMERA_MODE,
                params = intArrayOf(0),
                timeoutMs = 1500
            )
        }
        if (resp != null && resp.isOk) {
            hostModeEnabled = false
        }
    }

    private suspend fun probeLiveViewFrame(ptp: PtpSessionTransport, label: String): Boolean {
        val probeResp = runCatchingNonCancel {
            ptp.executeCommand(
                PtpConstants.OP_NIKON_GET_LIVE_VIEW_IMAGE,
                timeoutMs = if (ptp.isWifi) 2500 else 1500
            )
        }
        if (probeResp != null && probeResp.isOk && probeResp.dataLength > 128) {
            logger.ptp("GetLiveViewImage(0x9203) probe [$label] OK (${probeResp.dataLength / 1024}KB)")
            return true
        }
        return false
    }

    private suspend fun tryStartLiveViewOnce(ptp: PtpSessionTransport, label: String): Int {
        var lastCode = 0
        repeat(10) { attempt ->
            val resp = ptp.executeCommand(PtpConstants.OP_NIKON_START_LIVE_VIEW, timeoutMs = 3000)
            lastCode = resp.responseCode
            if (resp.isOk) {
                logger.ptp("StartLiveView(0x9201) [$label] -> 0x2001 (OK)")
                return PtpConstants.RESP_OK
            }
            if (resp.isBusy) {
                if (attempt == 0 || attempt % 3 == 0) {
                    logger.warn("StartLiveView [$label] busy (0x2019), retry ${attempt + 1}/10...")
                }
                delay(100L)
            } else {
                logger.warn(
                    "StartLiveView(0x9201) [$label] -> ${PtpConstants.hex16(lastCode)} " +
                        "(${PtpConstants.responseCodeName(lastCode)})"
                )
                return lastCode
            }
        }
        return lastCode
    }

    private suspend fun waitForDeviceReadyBestEffort(
        ptp: PtpSessionTransport,
        maxAttempts: Int,
        retryDelayMs: Long
    ) {
        repeat(maxAttempts) {
            val resp = runCatchingNonCancel {
                ptp.executeCommand(PtpConstants.OP_NIKON_DEVICE_READY, timeoutMs = 1500)
            } ?: return
            if (resp.isOk || !resp.isBusy) return
            delay(retryDelayMs)
        }
    }

    private suspend fun waitForDeviceReady(
        ptp: PtpSessionTransport,
        maxAttempts: Int,
        retryDelayMs: Long
    ) {
        var busyCount = 0
        repeat(maxAttempts) {
            val resp = ptp.executeCommand(PtpConstants.OP_NIKON_DEVICE_READY, timeoutMs = 2000)
            when {
                resp.isOk -> {
                    logger.ptp("DeviceReady(0x90C8) -> 0x2001 (OK) after $busyCount busy polls")
                    return
                }

                resp.isBusy -> {
                    busyCount++
                    if (busyCount == 1 || busyCount % 10 == 0) {
                        logger.ptp("DeviceReady -> 0x2019 (DeviceBusy #$busyCount), waiting...")
                    }
                    delay(retryDelayMs)
                }

                else -> {
                    throw IOException(
                        "DeviceReady returned ${PtpConstants.hex16(resp.responseCode)} " +
                            "(${PtpConstants.responseCodeName(resp.responseCode)})"
                    )
                }
            }
        }
        throw IOException("DeviceReady timed out after $maxAttempts DeviceBusy polls")
    }

    /**
     * Reads exact Nikon Z50 II exposure, focus, WB, and battery properties via `GetDevicePropValue (0x1015)`.
     */
    private suspend fun refreshCameraTelemetry(ptp: PtpSessionTransport, slowTick: Boolean = true) {
        val prev = _telemetry.value
        val hdr = latestHeader

        val lvSel = getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_SELECTOR)?.toInt()
        val isVideo = lvSel?.let { it == 1 } ?: prev.isVideoMode

        val rawShutter = if (isVideo) {
            getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_MOVIE_SHUTTER_SPEED)
                ?: getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_EXPOSURE_TIME)
        } else {
            getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_EXPOSURE_TIME)
        }
        val shutterStr = when {
            rawShutter != null -> PtpConstants.formatShutterSpeedNikon(rawShutter)
            else -> {
                val stdExp = getDevicePropUInt(ptp, PtpConstants.DPC_EXPOSURE_TIME)
                if (stdExp != null && stdExp > 0) {
                    PtpConstants.formatShutterFraction(stdExp.toInt(), 10000)
                } else {
                    hdr?.headerShutterText ?: prev.shutterSpeed
                }
            }
        }

        val rawAperture = if (isVideo) {
            getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_MOVIE_F_NUMBER)
                ?: getDevicePropUInt(ptp, PtpConstants.DPC_F_NUMBER)
        } else {
            getDevicePropUInt(ptp, PtpConstants.DPC_F_NUMBER)
        }
        val apertureStr = rawAperture?.let { PtpConstants.formatAperture(it.toInt()) }
            ?: hdr?.headerApertureText
            ?: prev.aperture

        val autoIsoFlag = (getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_ISO_AUTO_CONTROL)
            ?: getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_AUTO_ISO))?.toInt()
        val isAutoIso = autoIsoFlag?.let { it != 0 } ?: prev.isAutoIso

        val activeIso = if (isAutoIso) getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_ACTIVE_ISO) else null
        val baseIso = if (isVideo) {
            getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_MOVIE_ISO)
                ?: getDevicePropUInt(ptp, PtpConstants.DPC_EXPOSURE_INDEX)
        } else {
            getDevicePropUInt(ptp, PtpConstants.DPC_EXPOSURE_INDEX)
        }
        val effectiveIso = activeIso?.takeIf { it in 50..409600 }
            ?: baseIso?.takeIf { it in 50..409600 }
        val isoStr = effectiveIso?.let { "ISO $it" } ?: prev.iso

        val rawEv = getDevicePropSInt16(ptp, PtpConstants.DPC_EXPOSURE_BIAS_COMPENSATION)
        val evStr = rawEv?.let { PtpConstants.formatEvBias(it) } ?: prev.evBias

        var expModeStr = prev.exposureMode
        var wbStr = prev.whiteBalance
        var focusModeStr = prev.focusMode
        var afAreaStr = prev.afAreaMode
        var meteringStr = prev.meteringMode
        var battery = prev.batteryPercent
        var shotsRem = prev.shotsRemaining

        if (slowTick) {
            getDevicePropUInt(ptp, PtpConstants.DPC_EXPOSURE_PROGRAM_MODE)?.let {
                expModeStr = PtpConstants.exposureModeName(it.toInt())
            }
            getDevicePropUInt(ptp, PtpConstants.DPC_WHITE_BALANCE)?.let { wbCode ->
                val kelvin = if (wbCode.toInt() == 0x8012) {
                    getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_WB_COLOR_TEMP)?.toInt()
                } else {
                    null
                }
                wbStr = PtpConstants.whiteBalanceName(wbCode.toInt(), kelvin)
            }
            getDevicePropUInt(ptp, PtpConstants.DPC_FOCUS_MODE)?.let {
                focusModeStr = PtpConstants.focusModeName(it.toInt())
            }
            getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_AF_AREA_MODE)?.let {
                afAreaStr = PtpConstants.afAreaModeName(it.toInt())
            }
            getDevicePropUInt(ptp, PtpConstants.DPC_EXPOSURE_METERING_MODE)?.let {
                meteringStr = PtpConstants.meteringModeName(it.toInt())
            }
            getDevicePropUInt(ptp, PtpConstants.DPC_BATTERY_LEVEL)?.let {
                battery = it.toInt().coerceIn(0, 100)
            }
            getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_EXPOSURE_REMAINING)?.let {
                shotsRem = it.toInt()
            }
        }

        _telemetry.value = prev.copy(
            exposureMode = expModeStr,
            shutterSpeed = shutterStr,
            aperture = apertureStr,
            iso = isoStr,
            isAutoIso = isAutoIso,
            evBias = evStr,
            evMeterSteps = hdr?.exposureLevelSteps ?: prev.evMeterSteps,
            whiteBalance = wbStr,
            focusMode = focusModeStr,
            afAreaMode = afAreaStr,
            meteringMode = meteringStr,
            batteryPercent = battery,
            shotsRemaining = shotsRem,
            isVideoMode = isVideo,
            isRecording = hdr?.isMovieRecording ?: prev.isRecording,
            movieCountdownSec = hdr?.movieCountdownSec ?: prev.movieCountdownSec,
            afSubjectCount = hdr?.subjectBoxes?.size ?: prev.afSubjectCount,
            focusState = hdr?.focusState ?: prev.focusState
        )
    }

    /**
     * Reads **one single camera property** in a single PTP round-trip (~10–20ms over Wi-Fi) so
     * Live View streaming over Wi-Fi stays ultra-smooth with zero multi-command telemetry stalls.
     */
    private suspend fun refreshSingleCameraProperty(ptp: PtpSessionTransport, propCode: Int) {
        val prev = _telemetry.value
        val hdr = latestHeader
        when (propCode) {
            PtpConstants.DPC_NIKON_LIVE_VIEW_SELECTOR -> {
                val sel = getDevicePropUInt(ptp, propCode)?.toInt() ?: return
                val isVid = (sel == 1)
                if (prev.isVideoMode != isVid) {
                    _telemetry.value = prev.copy(isVideoMode = isVid)
                }
            }

            PtpConstants.DPC_NIKON_EXPOSURE_TIME,
            PtpConstants.DPC_NIKON_MOVIE_SHUTTER_SPEED,
            PtpConstants.DPC_EXPOSURE_TIME -> {
                val targetCode = if (prev.isVideoMode) {
                    PtpConstants.DPC_NIKON_MOVIE_SHUTTER_SPEED
                } else {
                    PtpConstants.DPC_NIKON_EXPOSURE_TIME
                }
                val raw = getDevicePropUInt(ptp, targetCode)
                    ?: if (prev.isVideoMode) getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_EXPOSURE_TIME) else null
                val shutterStr = raw?.let { PtpConstants.formatShutterSpeedNikon(it) }
                    ?: hdr?.headerShutterText
                    ?: return
                if (prev.shutterSpeed != shutterStr) {
                    _telemetry.value = prev.copy(shutterSpeed = shutterStr)
                }
            }

            PtpConstants.DPC_F_NUMBER,
            PtpConstants.DPC_NIKON_MOVIE_F_NUMBER -> {
                val targetCode = if (prev.isVideoMode) {
                    PtpConstants.DPC_NIKON_MOVIE_F_NUMBER
                } else {
                    PtpConstants.DPC_F_NUMBER
                }
                val raw = getDevicePropUInt(ptp, targetCode)
                    ?: if (prev.isVideoMode) getDevicePropUInt(ptp, PtpConstants.DPC_F_NUMBER) else null
                val apStr = raw?.let { PtpConstants.formatAperture(it.toInt()) }
                    ?: hdr?.headerApertureText
                    ?: return
                if (prev.aperture != apStr) {
                    _telemetry.value = prev.copy(aperture = apStr)
                }
            }

            PtpConstants.DPC_NIKON_ISO_AUTO_CONTROL,
            PtpConstants.DPC_NIKON_AUTO_ISO -> {
                val flag = getDevicePropUInt(ptp, propCode)?.toInt() ?: return
                val auto = flag != 0
                if (prev.isAutoIso != auto) {
                    _telemetry.value = prev.copy(isAutoIso = auto)
                }
            }

            PtpConstants.DPC_NIKON_ACTIVE_ISO,
            PtpConstants.DPC_EXPOSURE_INDEX,
            PtpConstants.DPC_NIKON_MOVIE_ISO -> {
                val targetCode = when {
                    propCode == PtpConstants.DPC_NIKON_ACTIVE_ISO && prev.isAutoIso -> PtpConstants.DPC_NIKON_ACTIVE_ISO
                    prev.isVideoMode -> PtpConstants.DPC_NIKON_MOVIE_ISO
                    else -> PtpConstants.DPC_EXPOSURE_INDEX
                }
                val raw = getDevicePropUInt(ptp, targetCode)?.takeIf { it in 50..409600 }
                    ?: if (targetCode != PtpConstants.DPC_EXPOSURE_INDEX) {
                        getDevicePropUInt(ptp, PtpConstants.DPC_EXPOSURE_INDEX)?.takeIf { it in 50..409600 }
                    } else null
                    ?: return
                val isoStr = "ISO $raw"
                if (prev.iso != isoStr) {
                    _telemetry.value = prev.copy(iso = isoStr)
                }
            }

            PtpConstants.DPC_EXPOSURE_BIAS_COMPENSATION -> {
                val ev = getDevicePropSInt16(ptp, propCode) ?: return
                val evStr = PtpConstants.formatEvBias(ev)
                if (prev.evBias != evStr) {
                    _telemetry.value = prev.copy(evBias = evStr)
                }
            }

            PtpConstants.DPC_EXPOSURE_PROGRAM_MODE -> {
                val v = getDevicePropUInt(ptp, propCode)?.toInt() ?: return
                val modeStr = PtpConstants.exposureModeName(v)
                if (prev.exposureMode != modeStr) {
                    _telemetry.value = prev.copy(exposureMode = modeStr)
                }
            }

            PtpConstants.DPC_WHITE_BALANCE,
            PtpConstants.DPC_NIKON_WB_COLOR_TEMP -> {
                val wbCode = getDevicePropUInt(ptp, PtpConstants.DPC_WHITE_BALANCE)?.toInt() ?: return
                val kelvin = if (wbCode == 0x8012) {
                    getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_WB_COLOR_TEMP)?.toInt()
                } else null
                val wbStr = PtpConstants.whiteBalanceName(wbCode, kelvin)
                if (prev.whiteBalance != wbStr) {
                    _telemetry.value = prev.copy(whiteBalance = wbStr)
                }
            }

            PtpConstants.DPC_FOCUS_MODE -> {
                val v = getDevicePropUInt(ptp, propCode)?.toInt() ?: return
                val fm = PtpConstants.focusModeName(v)
                if (prev.focusMode != fm) {
                    _telemetry.value = prev.copy(focusMode = fm)
                }
            }

            PtpConstants.DPC_NIKON_LIVE_VIEW_AF_AREA_MODE -> {
                val v = getDevicePropUInt(ptp, propCode)?.toInt() ?: return
                val af = PtpConstants.afAreaModeName(v)
                if (prev.afAreaMode != af) {
                    _telemetry.value = prev.copy(afAreaMode = af)
                }
            }

            PtpConstants.DPC_EXPOSURE_METERING_MODE -> {
                val v = getDevicePropUInt(ptp, propCode)?.toInt() ?: return
                val m = PtpConstants.meteringModeName(v)
                if (prev.meteringMode != m) {
                    _telemetry.value = prev.copy(meteringMode = m)
                }
            }

            PtpConstants.DPC_BATTERY_LEVEL -> {
                val b = getDevicePropUInt(ptp, propCode)?.toInt()?.coerceIn(0, 100) ?: return
                if (prev.batteryPercent != b) {
                    _telemetry.value = prev.copy(batteryPercent = b)
                }
            }

            PtpConstants.DPC_NIKON_EXPOSURE_REMAINING -> {
                val rem = getDevicePropUInt(ptp, propCode)?.toInt() ?: return
                if (prev.shotsRemaining != rem) {
                    _telemetry.value = prev.copy(shotsRemaining = rem)
                }
            }
        }
    }

    private suspend fun getDevicePropUInt(ptp: PtpSessionTransport, propCode: Int): Long? {
        val resp = runCatchingNonCancel {
            ptp.executeCommand(
                opCode = PtpConstants.OP_GET_DEVICE_PROP_VALUE,
                params = intArrayOf(propCode),
                timeoutMs = if (ptp.isWifi) 2000 else 1000
            )
        } ?: return null

        if (!resp.isOk || resp.dataLength <= 0) return null
        return when (resp.dataLength) {
            1 -> (resp.data[0].toLong() and 0xFFL)
            2 -> PtpTransport.getUInt16LE(resp.data, 0).toLong()
            4 -> PtpTransport.getUInt32LE(resp.data, 0)
            else -> PtpTransport.getUInt32LE(resp.data, 0)
        }
    }

    private suspend fun getDevicePropSInt16(ptp: PtpSessionTransport, propCode: Int): Int? {
        val raw = getDevicePropUInt(ptp, propCode) ?: return null
        return (raw.toInt() and 0xFFFF).toShort().toInt()
    }

    private suspend fun setDevicePropUInt8(
        ptp: PtpSessionTransport,
        propCode: Int,
        value: Int
    ): PtpResponse? {
        return runCatchingNonCancel {
            ptp.executeCommandWithDataOut(
                opCode = PtpConstants.OP_SET_DEVICE_PROP_VALUE,
                params = intArrayOf(propCode),
                payload = byteArrayOf((value and 0xFF).toByte()),
                timeoutMs = 2000
            )
        }
    }

    private fun buildProhibitHint(d: NikonLiveViewDiag): String {
        val hints = mutableListOf<String>()
        if (d.exposureMode != null && d.exposureMode !in setOf(0x0001, 0x0002, 0x0003, 0x0004)) {
            hints += "Set Mode Dial to M/A/S/P (currently ${PtpConstants.exposureModeName(d.exposureMode)})"
        }
        val p = d.liveViewProhibit ?: 0L
        if ((p and 0x00000010L) != 0L || (p and 0x00010000L) != 0L) {
            hints += "Unlock/extend retractable Z lens (check F--)"
        }
        if ((p and 0x00000001L) != 0L) {
            hints += "Insert/check SD card"
        }
        if ((p and 0x00000004L) != 0L) {
            hints += "Battery too low for Live View"
        }
        if ((p and 0x00000100L) != 0L) {
            hints += "Exit camera Menu / Playback"
        }
        if (hints.isEmpty()) {
            hints += "Check: Mode Dial on M/A/S/P, lens extended & unlocked, Menu/Playback closed"
        }
        return hints.joinToString("; ")
    }

    private suspend fun streamLiveViewLoop(
        ptp: PtpSessionTransport,
        devInfo: DeviceInfo,
        linkInfo: String,
        onStreamHealthy: () -> Unit
    ) {
        var loggedHeaderInfo = false
        var loggedFirstSubject = false
        var consecutiveErrors = 0
        val busyRetriesCounter = AtomicInteger(0)
        var healthyFramesDelivered = 0
        var loopCounter = 0

        var lastTelemetryMs = SystemClock.elapsedRealtime()
        var telemetryTickCount = 0
        var wifiPropRotationIndex = 0

        val frameTimeoutMs = if (ptp.isWifi) 2400 else 1500
        val maxErrors = if (ptp.isWifi) MAX_WIFI_CONSECUTIVE_ERRORS else MAX_USB_CONSECUTIVE_ERRORS

        // Reset triple-buffer state & launch dedicated concurrent JPEG decoder stage on Dispatchers.Default
        synchronized(jpegHandoffLock) {
            hasPendingJpeg = false
        }
        val decodeWakeChannel = Channel<Unit>(Channel.CONFLATED)
        val decoderJob = controllerScope.launch(Dispatchers.Default) {
            var fpsWindowStartMs = SystemClock.elapsedRealtime()
            var fpsFrameCount = 0
            var smoothedFps = 0f

            for (signal in decodeWakeChannel) {
                val slot: RawJpegSlot? = synchronized(jpegHandoffLock) {
                    if (!hasPendingJpeg) {
                        null
                    } else {
                        val oldDecode = decodeJpegSlot
                        decodeJpegSlot = pendingJpegSlot
                        pendingJpegSlot = oldDecode
                        hasPendingJpeg = false
                        decodeJpegSlot
                    }
                }
                if (slot == null || slot.length <= 0) continue

                val lvHeader = slot.header
                val decoded = decodeJpegFastWithReuse(
                    data = slot.bytes,
                    offset = 0,
                    length = slot.length,
                    hintWidth = lvHeader?.jpegWidth ?: 0,
                    hintHeight = lvHeader?.jpegHeight ?: 0
                ) ?: continue

                onFrameReady(decoded, lvHeader)

                if (lvHeader != null) {
                    val curT = _telemetry.value
                    if (curT.isRecording != lvHeader.isMovieRecording ||
                        curT.focusState != lvHeader.focusState ||
                        curT.afSubjectCount != lvHeader.subjectBoxes.size ||
                        (lvHeader.exposureLevelSteps != null && curT.evMeterSteps != lvHeader.exposureLevelSteps) ||
                        curT.movieCountdownSec != lvHeader.movieCountdownSec
                    ) {
                        _telemetry.value = curT.copy(
                            isRecording = lvHeader.isMovieRecording,
                            movieCountdownSec = lvHeader.movieCountdownSec,
                            focusState = lvHeader.focusState,
                            afSubjectCount = lvHeader.subjectBoxes.size,
                            evMeterSteps = lvHeader.exposureLevelSteps ?: curT.evMeterSteps
                        )
                    }
                }

                fpsFrameCount++
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - fpsWindowStartMs
                if (elapsed >= 400L || (smoothedFps == 0f && fpsFrameCount == 1)) {
                    if (elapsed >= 400L) {
                        val instantFps = (fpsFrameCount * 1000f) / elapsed.toFloat()
                        smoothedFps = if (smoothedFps <= 0.1f) {
                            instantFps
                        } else {
                            smoothedFps * 0.65f + instantFps * 0.35f
                        }
                        fpsFrameCount = 0
                        fpsWindowStartMs = now
                    }
                    _state.value = State.Streaming(
                        cameraModel = devInfo.model,
                        firmware = devInfo.version,
                        linkInfo = linkInfo,
                        isWifi = ptp.isWifi,
                        fps = smoothedFps,
                        width = decoded.width,
                        height = decoded.height,
                        frameKb = slot.frameKb,
                        busyRetries = busyRetriesCounter.get()
                    )
                }
            }
        }

        try {
            while (controllerScope.isActive && ptp.isOpen) {
                if (playbackModeRequested.get()) {
                    handlePlaybackPauseCycle(ptp, devInfo)
                    consecutiveErrors = 0
                    continue
                }

                if (pendingQualityChange.compareAndSet(true, false)) {
                    configureLiveViewQuality(ptp, preferHighQuality = highQualityLiveView)
                }

                // Service queued unlocked-body camera controls (Tap-AF, Capture, Movie REC) cleanly between frames
                while (pendingActions.isNotEmpty() && !playbackModeRequested.get()) {
                    val action = pendingActions.poll() ?: break
                    executeQueuedCameraAction(ptp, action)
                }

                try {
                    val resp = ptp.executeCommand(
                        opCode = PtpConstants.OP_NIKON_GET_LIVE_VIEW_IMAGE,
                        timeoutMs = frameTimeoutMs
                    )

                    when {
                        resp.isOk && resp.dataLength > 32 -> {
                            consecutiveErrors = 0
                            healthyFramesDelivered++
                            if (healthyFramesDelivered == 5) {
                                onStreamHealthy()
                            }

                            val jpegSpan = findJpegBounds(resp.data, resp.dataLength)
                            if (jpegSpan != null) {
                                val jpegOffset = jpegSpan.first
                                val jpegLength = jpegSpan.second

                                val lvHeader = NikonLiveViewHeader.parse(
                                    data = resp.data,
                                    headerSize = jpegOffset,
                                    actualJpegW = cachedDecodeWidth,
                                    actualJpegH = cachedDecodeHeight
                                )
                                latestHeader = lvHeader

                                if (!loggedHeaderInfo) {
                                    loggedHeaderInfo = true
                                    logger.ptp(
                                        "First LV frame OK! ${lvHeader?.summaryString() ?: "Hdr=${jpegOffset}B"} " +
                                            "JPEG=${jpegLength / 1024}KB | raw24=[${NikonLiveViewHeader.formatHexPrefix(resp.data, 24)}]"
                                    )
                                } else if (!loggedFirstSubject && lvHeader != null && lvHeader.subjectBoxes.isNotEmpty()) {
                                    loggedFirstSubject = true
                                    logger.ptp("Subject/Face/Eye tracking active: ${lvHeader.subjectBoxes.size} box(es)")
                                }

                                // Copy ONLY the JPEG payload (~40–90KB, <0.05ms) into the triple-buffered slot
                                // and immediately request the next frame over Wi-Fi/USB while CPU decodes in parallel!
                                ioJpegSlot.ensureCapacity(jpegLength)
                                System.arraycopy(resp.data, jpegOffset, ioJpegSlot.bytes, 0, jpegLength)
                                ioJpegSlot.length = jpegLength
                                ioJpegSlot.frameKb = (jpegLength + 512) / 1024
                                ioJpegSlot.header = lvHeader

                                synchronized(jpegHandoffLock) {
                                    val oldPending = pendingJpegSlot
                                    pendingJpegSlot = ioJpegSlot
                                    ioJpegSlot = oldPending
                                    hasPendingJpeg = true
                                }
                                decodeWakeChannel.trySend(Unit)
                            } else {
                                logger.warn("LV payload (${resp.dataLength}B) missing JPEG SOI/EOI markers")
                            }
                        }

                        resp.isBusy -> {
                            busyRetriesCounter.incrementAndGet()
                            delay(if (ptp.isWifi) 12L else 10L)
                        }

                        resp.responseCode == PtpConstants.RESP_NIKON_NOT_LIVE_VIEW ||
                            resp.responseCode == PtpConstants.RESP_NIKON_INVALID_STATUS -> {
                            consecutiveErrors = 0
                            waitForCameraBodyResume(ptp, devInfo)
                        }

                        else -> {
                            consecutiveErrors++
                            logger.warn(
                                "GetLiveViewImage returned ${PtpConstants.hex16(resp.responseCode)} " +
                                    "(${PtpConstants.responseCodeName(resp.responseCode)}), data=${resp.dataLength}B"
                            )
                            if (consecutiveErrors >= maxErrors) {
                                throw IOException(
                                    "Aborting Live View after $consecutiveErrors errors " +
                                        "(last=${PtpConstants.hex16(resp.responseCode)})"
                                )
                            }
                            delay(40L)
                        }
                    }

                    // Service camera events (0ms queue drain on Wi-Fi, periodic Interrupt IN on USB)
                    loopCounter++
                    if (ptp.hasInterruptEndpoint && !playbackModeRequested.get()) {
                        if (ptp.isWifi) {
                            // Drain up to 3 queued events per iteration — O(1) lock-free poll!
                            var handledPropEvents = 0
                            while (handledPropEvents < 3) {
                                val event = ptp.pollInterruptEvent(timeoutMs = 0) ?: break
                                if (event.eventCode == PtpConstants.EVENT_DEVICE_PROP_CHANGED) {
                                    val changedProp = event.params.firstOrNull()
                                    if (changedProp != null) {
                                        refreshSingleCameraProperty(ptp, changedProp)
                                    }
                                    handledPropEvents++
                                } else {
                                    logger.usb(
                                        "PTP Event ${PtpConstants.hex16(event.eventCode)} " +
                                            "params=${event.params.joinToString { PtpConstants.hex16(it) }}"
                                    )
                                }
                            }
                        } else if (loopCounter % 15 == 0) {
                            val event = ptp.pollInterruptEvent(timeoutMs = 2)
                            if (event != null) {
                                if (event.eventCode == PtpConstants.EVENT_DEVICE_PROP_CHANGED) {
                                    val changedProp = event.params.firstOrNull()
                                    if (changedProp != null) {
                                        refreshSingleCameraProperty(ptp, changedProp)
                                    } else {
                                        refreshCameraTelemetry(ptp, slowTick = true)
                                    }
                                } else {
                                    logger.usb(
                                        "PTP Event ${PtpConstants.hex16(event.eventCode)} " +
                                            "params=${event.params.joinToString { PtpConstants.hex16(it) }}"
                                    )
                                }
                            }
                        }
                    }

                    // Telemetry pacing:
                    // - On Wi-Fi: read ONLY 1 single property per 240ms (zero 300ms burst freezes!)
                    // - On USB-C: fast batched refresh every 450ms
                    val nowMs = SystemClock.elapsedRealtime()
                    if (!playbackModeRequested.get()) {
                        if (ptp.isWifi) {
                            if (nowMs - lastTelemetryMs >= WIFI_SINGLE_PROP_POLL_MS) {
                                lastTelemetryMs = nowMs
                                val propCode = WIFI_TELEMETRY_ROTATION[wifiPropRotationIndex % WIFI_TELEMETRY_ROTATION.size]
                                wifiPropRotationIndex++
                                refreshSingleCameraProperty(ptp, propCode)
                            }
                        } else if (nowMs - lastTelemetryMs >= USB_TELEMETRY_POLL_MS) {
                            lastTelemetryMs = nowMs
                            telemetryTickCount++
                            refreshCameraTelemetry(ptp, slowTick = (telemetryTickCount % 5 == 0))
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (io: IOException) {
                    consecutiveErrors++
                    logger.error("LV I/O error (#$consecutiveErrors)", io)
                    if (ptp.isWifi || consecutiveErrors >= maxErrors) {
                        // On TCP (Wi-Fi), an I/O error or timeout mid-stream can desync packet framing;
                        // rethrow immediately so seamless Wi-Fi auto-reconnect restores a fresh TCP link!
                        throw io
                    }
                    delay(80L)
                }
            }
        } finally {
            decodeWakeChannel.close()
            withContext(NonCancellable) {
                decoderJob.cancelAndJoin()
            }
        }
    }

    /**
     * Dispatches Tap-to-AF, Photo Capture, or Movie REC toggle using our **Camera-Mode-First +
     * Transient Pulse-Unlock** strategy:
     * 1. Attempts the PTP command directly in Camera Mode (`0x90C2 = 0`) so the body is never locked.
     * 2. If Nikon Z50 II returns `InvalidStatus (0xA004)` or `AccessDenied (0x200F)`, performs a
     *    sub-second `ChangeCameraMode(1)` pulse -> runs the single command -> ALWAYS restores
     *    `ChangeCameraMode(0)` inside `finally` so physical buttons, dials, and LCD stay free!
     */
    private suspend fun executeQueuedCameraAction(
        ptp: PtpSessionTransport,
        action: CameraAction
    ) {
        when (action) {
            is CameraAction.CapturePhoto -> executeCapturePhotoAction(ptp, action)
        }
    }

    private suspend fun executeCapturePhotoAction(
        ptp: PtpSessionTransport,
        action: CameraAction.CapturePhoto
    ) {
        val resp = executeUnlockedCameraCommand(
            ptp = ptp,
            actionLabel = "CapturePhoto",
            reviveLiveViewInFinally = true
        ) {
            var capResp = ptp.executeCommand(
                opCode = PtpConstants.OP_NIKON_INITIATE_CAPTURE_REC_IN_MEDIA,
                params = intArrayOf(-1, 0), // 0xFFFFFFFF (AF + Capture), 0 = SD card
                timeoutMs = 4500
            )
            if (capResp.responseCode == PtpConstants.RESP_NIKON_OUT_OF_FOCUS) {
                // Retry direct shutter release without AF wait
                capResp = ptp.executeCommand(
                    opCode = PtpConstants.OP_NIKON_INITIATE_CAPTURE_REC_IN_MEDIA,
                    params = intArrayOf(-2, 0), // 0xFFFFFFFE (No-AF Capture), 0 = SD card
                    timeoutMs = 4500
                )
            } else if (capResp.responseCode == PtpConstants.RESP_OPERATION_NOT_SUPPORTED) {
                capResp = ptp.executeCommand(
                    opCode = PtpConstants.OP_INITIATE_CAPTURE,
                    params = intArrayOf(0, 0),
                    timeoutMs = 4500
                )
            }
            if (capResp.isOk) {
                waitForDeviceReadyBestEffort(ptp, maxAttempts = 25, retryDelayMs = 60L)
            }
            capResp
        }
        if (resp != null && resp.isOk) {
            logger.ptp("CapturePhoto -> OK (saved to SD card, body unlocked)")
            refreshSingleCameraProperty(ptp, PtpConstants.DPC_NIKON_EXPOSURE_REMAINING)
            action.onResult(true, "Đã chụp ảnh vào thẻ nhớ")
        } else {
            val codeName = resp?.let { PtpConstants.responseCodeName(it.responseCode) } ?: "busy"
            logger.warn("CapturePhoto -> $codeName")
            action.onResult(false, "Máy chưa thể chụp ($codeName)")
        }
    }

    private fun isModeRestrictedError(code: Int): Boolean {
        return code == PtpConstants.RESP_NIKON_INVALID_STATUS ||
            code == PtpConstants.RESP_ACCESS_DENIED ||
            code == PtpConstants.RESP_NIKON_COMMAND_NOT_SUPPORTED ||
            code == PtpConstants.RESP_GENERAL_ERROR
    }

    private suspend fun executeUnlockedCameraCommand(
        ptp: PtpSessionTransport,
        actionLabel: String,
        reviveLiveViewInFinally: Boolean = true,
        command: suspend () -> PtpResponse
    ): PtpResponse? {
        // Phase 1: Try directly in Camera Control Mode (zero body lock!)
        val direct = runCatchingNonCancel { command() } ?: return null
        if (direct.isOk) return direct

        val needsBriefHostPulse = !hostModeEnabled && isModeRestrictedError(direct.responseCode)
        if (!needsBriefHostPulse) return direct

        // Phase 2: Sub-second transient Host pulse -> execute -> GUARANTEED unlock back to Camera Mode (0)
        logger.ptp("$actionLabel needs transient Host pulse (0x90C2: 1 -> cmd -> 0)...")
        val lockResp = runCatchingNonCancel {
            ptp.executeCommand(
                opCode = PtpConstants.OP_NIKON_CHANGE_CAMERA_MODE,
                params = intArrayOf(1),
                timeoutMs = 1800
            )
        }
        if (lockResp == null || !lockResp.isOk) return direct

        return try {
            waitForDeviceReadyBestEffort(ptp, maxAttempts = 12, retryDelayMs = 35L)
            runCatchingNonCancel { command() } ?: direct
        } finally {
            withContext(NonCancellable) {
                runCatchingNonCancel {
                    ptp.executeCommand(
                        opCode = PtpConstants.OP_NIKON_CHANGE_CAMERA_MODE,
                        params = intArrayOf(0),
                        timeoutMs = 1800
                    )
                }
                hostModeEnabled = false
                waitForDeviceReadyBestEffort(ptp, maxAttempts = 10, retryDelayMs = 35L)
                // If Live View momentarily paused after Capture/Pulse, gently revive it in Camera Mode
                if (reviveLiveViewInFinally && !probeLiveViewFrame(ptp, "post-$actionLabel")) {
                    setDevicePropUInt8(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_STATUS, 3)
                    runCatchingNonCancel {
                        ptp.executeCommand(PtpConstants.OP_NIKON_START_LIVE_VIEW, timeoutMs = 1500)
                    }
                }
            }
        }
    }

    private suspend fun waitForCameraBodyResume(ptp: PtpSessionTransport, devInfo: DeviceInfo) {
        logger.ptp("Live View paused by camera body (Menu / Playback / Shooting) — waiting to resume...")
        _state.value = State.CameraBusy(
            cameraModel = devInfo.model,
            firmware = devInfo.version,
            reason = "Camera Menu / Playback active — Live View will auto-resume"
        )

        while (controllerScope.isActive && ptp.isOpen && !playbackModeRequested.get()) {
            delay(400L)
            if (playbackModeRequested.get()) return

            if (probeLiveViewFrame(ptp, "body-resume")) {
                liveViewActive = true
                refreshCameraTelemetry(ptp, slowTick = true)
                return
            }

            val prohibit = getDevicePropUInt(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_PROHIBIT)
            if (prohibit == null || prohibit == 0L) {
                val resp = runCatchingNonCancel {
                    ptp.executeCommand(PtpConstants.OP_NIKON_START_LIVE_VIEW, timeoutMs = 1500)
                }
                if (resp != null && resp.isOk) {
                    liveViewActive = true
                    waitForDeviceReadyBestEffort(ptp, maxAttempts = 20, retryDelayMs = 50L)
                    refreshCameraTelemetry(ptp, slowTick = true)
                    logger.ptp("Live View auto-resumed after camera body operation")
                    return
                }
                val lv3 = setDevicePropUInt8(ptp, PtpConstants.DPC_NIKON_LIVE_VIEW_STATUS, 3)
                if (lv3 != null && lv3.isOk) {
                    delay(100L)
                    if (probeLiveViewFrame(ptp, "body-resume 0xD1A2=3")) {
                        liveViewActive = true
                        refreshCameraTelemetry(ptp, slowTick = true)
                        return
                    }
                }
            }
        }
    }

    private suspend fun handlePlaybackPauseCycle(ptp: PtpSessionTransport, devInfo: DeviceInfo) {
        logger.ptp("Pausing Live View for Camera Media Playback...")
        if (liveViewActive) {
            runCatchingNonCancel {
                val endResp = ptp.executeCommand(PtpConstants.OP_NIKON_END_LIVE_VIEW, timeoutMs = 1500)
                logger.ptp("EndLiveView(playback) -> ${PtpConstants.responseCodeName(endResp.responseCode)}")
            }
            liveViewActive = false
            delay(150L)
            waitForDeviceReadyBestEffort(ptp, maxAttempts = 15, retryDelayMs = 50L)
        }

        _state.value = State.Playback(devInfo.model, devInfo.version)
        val repo = PtpMediaRepository(ptp, logger)
        playbackReadyDeferred?.complete(repo)
        playbackReadyDeferred = null

        while (controllerScope.isActive && ptp.isOpen && playbackModeRequested.get()) {
            delay(100L)
        }

        if (controllerScope.isActive && ptp.isOpen) {
            logger.ptp("Resuming Live View from Camera Media Playback...")
            val diag = queryNikonLiveViewDiagnostics(ptp)
            configureLiveViewQuality(ptp, preferHighQuality = highQualityLiveView, logIfUnchanged = false)
            activateLiveViewForNikonZ(ptp, diag)
            liveViewActive = true
            waitForDeviceReady(ptp, maxAttempts = 40, retryDelayMs = 50L)
            refreshCameraTelemetry(ptp, slowTick = true)
        }
    }

    /**
     * Single-pass JPEG decoder using reusable `inBitmap` without double-parsing JPEG bounds on
     * every steady-state frame. Falls back cleanly to `inJustDecodeBounds` on the first frame or
     * whenever the camera changes Live View resolution (e.g. HQ <-> STD or Photo <-> Video crop).
     */
    private fun decodeJpegFastWithReuse(
        data: ByteArray,
        offset: Int,
        length: Int,
        hintWidth: Int,
        hintHeight: Int
    ): Bitmap? {
        val targetW = if (hintWidth in 160..4096) hintWidth else cachedDecodeWidth
        val targetH = if (hintHeight in 120..3072) hintHeight else cachedDecodeHeight

        if (targetW > 0 && targetH > 0) {
            val candidate = acquireDecodeBitmap(targetW, targetH)
            decodeOptions.inBitmap = candidate
            try {
                val bmp = BitmapFactory.decodeByteArray(data, offset, length, decodeOptions)
                if (bmp != null) {
                    cachedDecodeWidth = bmp.width
                    cachedDecodeHeight = bmp.height
                    return bmp
                }
            } catch (_: IllegalArgumentException) {
                // Resolution changed — fall through to exact bounds probe below
            }
        }

        BitmapFactory.decodeByteArray(data, offset, length, boundsOptions)
        val w = boundsOptions.outWidth
        val h = boundsOptions.outHeight
        if (w <= 0 || h <= 0) return null

        cachedDecodeWidth = w
        cachedDecodeHeight = h
        val candidate = acquireDecodeBitmap(w, h)
        decodeOptions.inBitmap = candidate
        return try {
            BitmapFactory.decodeByteArray(data, offset, length, decodeOptions)
        } catch (_: IllegalArgumentException) {
            decodeOptions.inBitmap = null
            BitmapFactory.decodeByteArray(data, offset, length, decodeOptions)
        }
    }

    private suspend fun teardownTransport(
        sendPtpShutdown: Boolean,
        preserveLinkTarget: Boolean = false
    ) {
        val ptp = transport
        transport = null
        if (!preserveLinkTarget) {
            activeUsbDevice = null
            activeWifiHost = null
            activeDevInfo = null
        }

        if (ptp != null && ptp.isOpen) {
            if (sendPtpShutdown && !ptp.hadFatalIoError) {
                if (liveViewActive) {
                    runCatchingNonCancel {
                        val resp = ptp.executeCommand(
                            opCode = PtpConstants.OP_NIKON_END_LIVE_VIEW,
                            timeoutMs = 1200
                        )
                        logger.ptp("EndLiveView(0x9202) -> ${PtpConstants.responseCodeName(resp.responseCode)}")
                    }
                }
                if (appModeEnabled && !ptp.hadFatalIoError) {
                    runCatchingNonCancel {
                        setDevicePropUInt8(ptp, PtpConstants.DPC_NIKON_APPLICATION_MODE, 0)
                    }
                }
                if (hostModeEnabled && !ptp.hadFatalIoError) {
                    runCatchingNonCancel {
                        ptp.executeCommand(
                            opCode = PtpConstants.OP_NIKON_CHANGE_CAMERA_MODE,
                            params = intArrayOf(0),
                            timeoutMs = 1200
                        )
                    }
                }
                if (sessionOpen && !ptp.hadFatalIoError) {
                    runCatchingNonCancel {
                        val resp = ptp.executeCommand(
                            opCode = PtpConstants.OP_CLOSE_SESSION,
                            timeoutMs = 1200
                        )
                        logger.ptp("CloseSession(0x1003) -> ${PtpConstants.responseCodeName(resp.responseCode)}")
                    }
                }
            }
            ptp.close()
        }
        liveViewActive = false
        sessionOpen = false
        hostModeEnabled = false
        appModeEnabled = false
        latestHeader = null
    }

    private suspend inline fun <T> runCatchingNonCancel(block: () -> T): T? {
        return try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun formatDeviceLabel(device: UsbDevice): String {
        val name = device.productName?.trim().takeUnless { it.isNullOrEmpty() }
            ?: device.manufacturerName?.trim().takeUnless { it.isNullOrEmpty() }
            ?: "PTP Camera"
        return "$name (${device.deviceName})"
    }

    companion object {
        private const val SESSION_ID = 1
        private const val MAX_USB_CONSECUTIVE_ERRORS = 5
        private const val MAX_WIFI_CONSECUTIVE_ERRORS = 6
        private const val USB_TELEMETRY_POLL_MS = 450L
        private const val WIFI_SINGLE_PROP_POLL_MS = 240L

        private val WIFI_RECONNECT_BACKOFF_MS = longArrayOf(1000L, 1800L, 2500L, 3500L, 4500L)

        private val WIFI_TELEMETRY_ROTATION = intArrayOf(
            PtpConstants.DPC_NIKON_EXPOSURE_TIME,
            PtpConstants.DPC_F_NUMBER,
            PtpConstants.DPC_NIKON_ACTIVE_ISO,
            PtpConstants.DPC_EXPOSURE_INDEX,
            PtpConstants.DPC_EXPOSURE_BIAS_COMPENSATION,
            PtpConstants.DPC_NIKON_LIVE_VIEW_SELECTOR,
            PtpConstants.DPC_EXPOSURE_PROGRAM_MODE,
            PtpConstants.DPC_FOCUS_MODE,
            PtpConstants.DPC_NIKON_LIVE_VIEW_AF_AREA_MODE,
            PtpConstants.DPC_WHITE_BALANCE,
            PtpConstants.DPC_EXPOSURE_METERING_MODE,
            PtpConstants.DPC_BATTERY_LEVEL,
            PtpConstants.DPC_NIKON_EXPOSURE_REMAINING
        )

        fun findJpegBounds(data: ByteArray, length: Int): Pair<Int, Int>? {
            if (length < 16) return null
            var soi = -1
            val searchLimit = length - 3
            var i = 0
            while (i <= searchLimit) {
                if ((data[i].toInt() and 0xFF) == 0xFF &&
                    (data[i + 1].toInt() and 0xFF) == 0xD8 &&
                    (data[i + 2].toInt() and 0xFF) == 0xFF
                ) {
                    soi = i
                    break
                }
                i++
            }
            if (soi < 0) return null

            var eoi = -1
            var j = length - 2
            while (j > soi + 2) {
                if ((data[j].toInt() and 0xFF) == 0xFF &&
                    (data[j + 1].toInt() and 0xFF) == 0xD9
                ) {
                    eoi = j + 2
                    break
                }
                j--
            }
            if (eoi <= soi) return null
            return soi to (eoi - soi)
        }

        private fun parseDeviceInfoDataset(
            data: ByteArray,
            length: Int,
            fallbackManufacturer: String,
            fallbackModel: String
        ): DeviceInfo {
            var pos = 0

            fun skip(bytes: Int): Boolean {
                pos += bytes
                return pos <= length
            }

            fun readPtpString(): String {
                if (pos >= length) return ""
                val numChars = data[pos].toInt() and 0xFF
                pos += 1
                if (numChars == 0) return ""
                val byteLen = numChars * 2
                if (pos + byteLen > length) {
                    pos = length
                    return ""
                }
                val sb = StringBuilder(numChars)
                for (c in 0 until numChars) {
                    val ch = PtpTransport.getUInt16LE(data, pos + c * 2)
                    if (ch != 0) sb.append(ch.toChar())
                }
                pos += byteLen
                return sb.toString().trim()
            }

            fun skipUInt16Array(): Boolean {
                if (pos + 4 > length) return false
                val count = PtpTransport.getUInt32LE(data, pos).toInt()
                pos += 4
                if (count < 0 || count > 4096) return false
                return skip(count * 2)
            }

            if (!skip(8)) return DeviceInfo(fallbackManufacturer, fallbackModel, "-")
            readPtpString()
            if (!skip(2)) return DeviceInfo(fallbackManufacturer, fallbackModel, "-")
            if (!skipUInt16Array()) return DeviceInfo(fallbackManufacturer, fallbackModel, "-")
            if (!skipUInt16Array()) return DeviceInfo(fallbackManufacturer, fallbackModel, "-")
            if (!skipUInt16Array()) return DeviceInfo(fallbackManufacturer, fallbackModel, "-")
            if (!skipUInt16Array()) return DeviceInfo(fallbackManufacturer, fallbackModel, "-")
            if (!skipUInt16Array()) return DeviceInfo(fallbackManufacturer, fallbackModel, "-")

            val manufacturer = readPtpString().ifEmpty { fallbackManufacturer }
            val model = readPtpString().ifEmpty { fallbackModel }
            val version = readPtpString().ifEmpty { "-" }
            return DeviceInfo(manufacturer, model, version)
        }

        private val EMPTY_PARAMS = IntArray(0)
    }
}
