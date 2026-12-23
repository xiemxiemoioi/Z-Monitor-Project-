package com.example.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import com.example.ui.DebugLogStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Kotlin Android Bluetooth Low Energy (BLE) controller for Nikon Z-series cameras
 * (Z50 II, Z5 II, Z6/Z8/Z9) supporting:
 * - Scanning for Nikon BLE cameras (Nikon Manufacturer ID `0x0399`, Service `0xDE00`, or Z-series name)
 * - Listing already-paired Nikon Bluetooth devices for instant 1-tap reconnect
 * - Nikon Remote Control GATT Service (`0000de00-3dd4-4255-8d62-6dc7b9bd5561`):
 *     - Pairing / handshake (`2087`, `2082`)
 *     - Remote Shutter release & Movie REC toggle (`2083`)
 *     - Status indication feedback (`2084`)
 *     - Wi-Fi Wake-up / AP activation assist before handing off to Wi-Fi PTP/IP (`192.168.1.1:15740`)
 */
class NikonBleController(
    context: Context,
    private val logger: DebugLogStore
) {
    data class DiscoveredCamera(
        val name: String,
        val address: String,
        val rssi: Int,
        val isBonded: Boolean,
        val isNikonService: Boolean,
        val device: BluetoothDevice
    )

    sealed class BleState {
        data object Idle : BleState()
        data class Scanning(val devices: List<DiscoveredCamera>) : BleState()
        data class Connecting(val deviceName: String, val step: String) : BleState()
        data class Connected(
            val deviceName: String,
            val address: String,
            val remoteReady: Boolean,
            val statusNote: String
        ) : BleState()
        data class Error(val message: String) : BleState()
    }

    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager?.adapter
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<BleState>(BleState.Idle)
    val state: StateFlow<BleState> = _state.asStateFlow()

    private val discoveredMap = ConcurrentHashMap<String, DiscoveredCamera>()
    private var scanStopJob: Job? = null
    private var isScanning = false

    @Volatile
    private var activeGatt: BluetoothGatt? = null

    @Volatile
    private var activeDeviceName: String = "Nikon Z"

    @Volatile
    private var activeDeviceAddress: String = ""

    @Volatile
    private var remoteConfigChar: BluetoothGattCharacteristic? = null

    @Volatile
    private var remoteCommandChar: BluetoothGattCharacteristic? = null

    @Volatile
    private var remotePairChar: BluetoothGattCharacteristic? = null

    @Volatile
    private var remoteFeedbackChar: BluetoothGattCharacteristic? = null

    @Volatile
    private var wifiWakeChar: BluetoothGattCharacteristic? = null

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    @SuppressLint("MissingPermission")
    fun startScan() {
        val adapter = bluetoothAdapter
        if (adapter == null) {
            _state.value = BleState.Error("Thiết bị không hỗ trợ Bluetooth LE")
            return
        }
        if (!adapter.isEnabled) {
            _state.value = BleState.Error("Hãy bật Bluetooth trên điện thoại trước khi quét")
            return
        }

        stopScanInternal()
        discoveredMap.clear()

        // Seed list with already-paired Nikon devices for instant 1-tap connect
        runCatching {
            adapter.bondedDevices.orEmpty().forEach { dev ->
                val name = dev.name?.trim().orEmpty()
                if (looksLikeNikonName(name)) {
                    discoveredMap[dev.address] = DiscoveredCamera(
                        name = name.ifEmpty { "Nikon Z (${dev.address.takeLast(5)})" },
                        address = dev.address,
                        rssi = -50,
                        isBonded = true,
                        isNikonService = true,
                        device = dev
                    )
                }
            }
        }

        _state.value = BleState.Scanning(sortedDiscovered())

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            _state.value = BleState.Error("Không thể khởi tạo BLE Scanner")
            return
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            isScanning = true
            scanner.startScan(null, settings, scanCallback)
            logger.usb("BLE scan started (looking for Nikon Z50 II / 0x0399 / 0xDE00)...")

            scanStopJob?.cancel()
            scanStopJob = scope.launch {
                delay(SCAN_TIMEOUT_MS)
                stopScanInternal()
                val cur = _state.value
                if (cur is BleState.Scanning) {
                    logger.usb("BLE scan finished (${discoveredMap.size} device(s) found)")
                }
            }
        } catch (se: SecurityException) {
            isScanning = false
            _state.value = BleState.Error("Thiếu quyền Bluetooth (BLUETOOTH_SCAN)")
        } catch (t: Throwable) {
            isScanning = false
            _state.value = BleState.Error("Lỗi quét BLE: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        stopScanInternal()
        if (_state.value is BleState.Scanning) {
            _state.value = BleState.Idle
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        scanStopJob?.cancel()
        scanStopJob = null
        if (isScanning) {
            isScanning = false
            runCatching {
                bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(camera: DiscoveredCamera) {
        stopScanInternal()
        disconnectInternal(resetState = false)

        activeDeviceName = camera.name
        activeDeviceAddress = camera.address
        _state.value = BleState.Connecting(camera.name, "Đang kết nối GATT BLE...")
        logger.usb("BLE connecting to ${camera.name} [${camera.address}]...")

        try {
            if (camera.device.bondState == BluetoothDevice.BOND_NONE && camera.isNikonService) {
                runCatching { camera.device.createBond() }
            }
            activeGatt = camera.device.connectGatt(
                appContext,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE
            )
        } catch (se: SecurityException) {
            _state.value = BleState.Error("Thiếu quyền BLUETOOTH_CONNECT")
        } catch (t: Throwable) {
            _state.value = BleState.Error("Kết nối BLE thất bại: ${t.message}")
        }
    }

    fun disconnect() {
        stopScanInternal()
        disconnectInternal(resetState = true)
    }

    @SuppressLint("MissingPermission")
    private fun disconnectInternal(resetState: Boolean) {
        val gatt = activeGatt
        activeGatt = null
        remoteConfigChar = null
        remoteCommandChar = null
        remotePairChar = null
        remoteFeedbackChar = null
        wifiWakeChar = null
        if (gatt != null) {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
            logger.usb("BLE disconnected ($activeDeviceName)")
        }
        if (resetState) {
            _state.value = BleState.Idle
        }
    }

    /**
     * Triggers Nikon BLE Remote Shutter (focus half-press -> shutter full-press -> release)
     * without locking physical controls on the camera body.
     */
    fun triggerBleShutter(onResult: (Boolean, String) -> Unit) {
        val gatt = activeGatt
        val cmdChar = remoteCommandChar
        if (gatt == null || cmdChar == null) {
            onResult(false, "Máy ảnh chưa ở chế độ Điều khiển từ xa BLE (ML-L7)")
            return
        }
        scope.launch {
            try {
                // ML-L7 / Nikon 0x2083 remote shutter press + release pulse
                val okDown = writeCharacteristicCompat(gatt, cmdChar, BLE_CMD_SHUTTER_PRESS)
                delay(180L)
                writeCharacteristicCompat(gatt, cmdChar, BLE_CMD_RELEASE)
                logger.ptp("BLE Remote Shutter sent -> ${if (okDown) "OK" else "FAIL"}")
                onResult(okDown, if (okDown) "Đã gửi lệnh chụp qua Bluetooth" else "Gửi lệnh chụp BLE thất bại")
            } catch (t: Throwable) {
                logger.error("BLE shutter error", t)
                onResult(false, "Lỗi chụp BLE: ${t.message}")
            }
        }
    }

    /**
     * Sends a BLE Wi-Fi wake/activation write if the camera exposes a writable Nikon control/wake
     * characteristic, preparing the Nikon Z50 II to accept a Wi-Fi PTP/IP Live View session.
     */
    fun triggerBleWifiWake(onComplete: (Boolean, String) -> Unit) {
        val gatt = activeGatt
        if (gatt == null) {
            onComplete(false, "Chưa kết nối Bluetooth với máy ảnh")
            return
        }
        scope.launch {
            try {
                val wakeTarget = wifiWakeChar ?: remoteConfigChar ?: remotePairChar
                val sent = if (wakeTarget != null) {
                    writeCharacteristicCompat(gatt, wakeTarget, BLE_CMD_WIFI_WAKE)
                } else {
                    false
                }
                logger.ptp("BLE Wi-Fi wake signal sent=$sent (char=${wakeTarget?.uuid})")
                delay(250L)
                onComplete(
                    true,
                    if (sent) {
                        "Đã gửi tín hiệu đánh thức Wi-Fi — chuyển sang kết nối Wi-Fi Live View"
                    } else {
                        "Đã sẵn sàng chuyển sang kết nối Wi-Fi Live View"
                    }
                )
            } catch (t: Throwable) {
                logger.warn("BLE Wi-Fi wake error: ${t.message}")
                onComplete(true, "Chuyển sang kết nối Wi-Fi Live View")
            }
        }
    }

    fun close() {
        stopScanInternal()
        disconnectInternal(resetState = false)
        scope.cancel()
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val record = result.scanRecord
            val advName = record?.deviceName?.trim().orEmpty()
            val devName = runCatching { device.name?.trim().orEmpty() }.getOrDefault("")
            val bestName = advName.ifEmpty { devName }

            val hasNikonMfg = record?.getManufacturerSpecificData(NIKON_COMPANY_ID) != null
            val hasNikonSvc = record?.serviceUuids?.any {
                it.uuid == UUID_NIKON_REMOTE_SERVICE || it.uuid == UUID_NIKON_SNAPBRIDGE_SERVICE
            } == true
            val nameMatches = looksLikeNikonName(bestName)

            if (!hasNikonMfg && !hasNikonSvc && !nameMatches) return

            val displayName = bestName.ifEmpty { "Nikon Z (${device.address.takeLast(5)})" }
            val bonded = runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
            val prev = discoveredMap[device.address]
            val entry = DiscoveredCamera(
                name = displayName,
                address = device.address,
                rssi = result.rssi,
                isBonded = bonded,
                isNikonService = hasNikonSvc || hasNikonMfg,
                device = device
            )
            discoveredMap[device.address] = entry
            if (prev == null || kotlin.math.abs(prev.rssi - entry.rssi) >= 6) {
                _state.value = BleState.Scanning(sortedDiscovered())
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            _state.value = BleState.Error("BLE scan failed (code=$errorCode)")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_DISCONNECTED) {
                logger.warn("BLE connection dropped (status=$status)")
                disconnectInternal(resetState = false)
                _state.value = BleState.Error("Mất kết nối Bluetooth (status=$status). Thử kết nối lại.")
                return
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    logger.usb("BLE GATT connected to $activeDeviceName — discovering Nikon services...")
                    _state.value = BleState.Connecting(activeDeviceName, "Đang đọc dịch vụ GATT Nikon Z...")
                    runCatching { gatt.requestMtu(185) }
                    val started = runCatching { gatt.discoverServices() }.getOrDefault(false)
                    if (!started) {
                        _state.value = BleState.Error("Không thể đọc dịch vụ GATT từ máy ảnh")
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    logger.usb("BLE GATT disconnected ($activeDeviceName)")
                    disconnectInternal(resetState = true)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _state.value = BleState.Error("Đọc dịch vụ GATT lỗi (status=$status)")
                return
            }

            val nikonRemoteSvc = gatt.getService(UUID_NIKON_REMOTE_SERVICE)
            val snapBridgeSvc = gatt.getService(UUID_NIKON_SNAPBRIDGE_SERVICE)
            val allServices = gatt.services.orEmpty()
            logger.ptp(
                "BLE GATT services (${allServices.size}): " +
                    allServices.joinToString { it.uuid.toString().substring(0, 8) }
            )

            if (nikonRemoteSvc != null) {
                remoteConfigChar = nikonRemoteSvc.getCharacteristic(UUID_CHAR_REMOTE_CONFIG)
                remoteCommandChar = nikonRemoteSvc.getCharacteristic(UUID_CHAR_REMOTE_COMMAND)
                remotePairChar = nikonRemoteSvc.getCharacteristic(UUID_CHAR_REMOTE_PAIR)
                remoteFeedbackChar = nikonRemoteSvc.getCharacteristic(UUID_CHAR_REMOTE_FEEDBACK)
            }
            if (snapBridgeSvc != null) {
                wifiWakeChar = snapBridgeSvc.characteristics.firstOrNull { ch ->
                    val props = ch.properties
                    (props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
                        (props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                }
            }

            // Enable indications & run Nikon ML-L7 pairing/config handshake asynchronously
            scope.launch {
                val feedback = remoteFeedbackChar
                if (feedback != null) {
                    enableNotificationsOrIndications(gatt, feedback)
                    delay(120L)
                }
                val pair = remotePairChar
                if (pair != null) {
                    enableNotificationsOrIndications(gatt, pair)
                    delay(120L)
                    writeCharacteristicCompat(gatt, pair, BLE_HANDSHAKE_INIT)
                    delay(150L)
                }
                val cfg = remoteConfigChar
                if (cfg != null) {
                    writeCharacteristicCompat(gatt, cfg, BLE_REMOTE_MODE_ENABLE)
                    delay(120L)
                }

                val hasRemote = remoteCommandChar != null
                val note = when {
                    hasRemote -> "Sẵn sàng điều khiển chụp ảnh BLE & đánh thức Wi-Fi"
                    snapBridgeSvc != null -> "Đã kết nối BLE SnapBridge — hỗ trợ đánh thức / chuyển Wi-Fi Live View"
                    else -> "Đã kết nối BLE — bật 'Save wireless remote (ML-L7)' trên Z50 II để chụp BLE"
                }
                logger.ptp("BLE ready: remote=$hasRemote, snapBridge=${snapBridgeSvc != null}")
                _state.value = BleState.Connected(
                    deviceName = activeDeviceName,
                    address = activeDeviceAddress,
                    remoteReady = hasRemote,
                    statusNote = note
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotificationsOrIndications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ) {
        runCatching {
            gatt.setCharacteristicNotification(characteristic, true)
            val cccd = characteristic.getDescriptor(UUID_CCCD) ?: return
            val value = if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, value)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray
    ): Boolean {
        return try {
            val writeType = if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(characteristic, payload, writeType) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.writeType = writeType
                @Suppress("DEPRECATION")
                characteristic.value = payload
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun sortedDiscovered(): List<DiscoveredCamera> {
        return discoveredMap.values.sortedWith(
            compareByDescending<DiscoveredCamera> { it.isBonded }
                .thenByDescending { it.isNikonService }
                .thenByDescending { it.rssi }
        )
    }

    companion object {
        const val NIKON_COMPANY_ID = 0x0399
        private const val SCAN_TIMEOUT_MS = 14_000L

        // Nikon Z BLE Remote (ML-L7) & SnapBridge base service UUIDs
        val UUID_NIKON_REMOTE_SERVICE: UUID = UUID.fromString("0000de00-3dd4-4255-8d62-6dc7b9bd5561")
        val UUID_NIKON_SNAPBRIDGE_SERVICE: UUID = UUID.fromString("00002000-3dd4-4255-8d62-6dc7b9bd5561")
        val UUID_CHAR_REMOTE_CONFIG: UUID = UUID.fromString("00002082-3dd4-4255-8d62-6dc7b9bd5561")
        val UUID_CHAR_REMOTE_COMMAND: UUID = UUID.fromString("00002083-3dd4-4255-8d62-6dc7b9bd5561")
        val UUID_CHAR_REMOTE_FEEDBACK: UUID = UUID.fromString("00002084-3dd4-4255-8d62-6dc7b9bd5561")
        val UUID_CHAR_REMOTE_PAIR: UUID = UUID.fromString("00002087-3dd4-4255-8d62-6dc7b9bd5561")
        private val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Nikon ML-L7 BLE remote command payloads
        private val BLE_HANDSHAKE_INIT = byteArrayOf(0x01, 0x00, 0x00, 0x00)
        private val BLE_REMOTE_MODE_ENABLE = byteArrayOf(0x01, 0x00)
        private val BLE_CMD_SHUTTER_PRESS = byteArrayOf(0x02, 0x02)
        private val BLE_CMD_RELEASE = byteArrayOf(0x00, 0x00)
        private val BLE_CMD_WIFI_WAKE = byteArrayOf(0x01, 0x01)

        fun looksLikeNikonName(name: String): Boolean {
            if (name.isBlank()) return false
            val u = name.uppercase()
            return u.contains("NIKON") ||
                u.startsWith("Z50") ||
                u.startsWith("Z5") ||
                u.startsWith("Z6") ||
                u.startsWith("Z7") ||
                u.startsWith("Z8") ||
                u.startsWith("Z9") ||
                u.startsWith("Z30") ||
                u.startsWith("ZF") ||
                u.startsWith("Z_")
        }
    }
}
