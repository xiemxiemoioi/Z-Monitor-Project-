package com.example.ptp

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.example.ui.DebugLogStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Result of a PTP transaction.
 * Note: [data] references the transport's reusable payload buffer to avoid per-frame GC allocations.
 * Consumers must finish reading [data] (0 until [dataLength]) before invoking the next command.
 */
class PtpResponse(
    val responseCode: Int,
    val transactionId: Int,
    val params: IntArray,
    val data: ByteArray,
    val dataLength: Int
) {
    val isOk: Boolean get() = responseCode == PtpConstants.RESP_OK
    val isBusy: Boolean get() = responseCode == PtpConstants.RESP_DEVICE_BUSY
}

/**
 * Asynchronous PTP Interrupt IN Event container.
 */
data class PtpEvent(
    val eventCode: Int,
    val transactionId: Int,
    val params: IntArray
)

/**
 * Low-level USB Host Bulk/Interrupt PTP Transport (Little Endian 12-byte container format).
 *
 * Manages:
 * - Discovery & claiming of Still Imaging (6/1/1) or vendor-fallback PTP interface
 * - All 3 PTP endpoints: Bulk IN, Bulk OUT, Interrupt IN
 * - Multi-packet large Data transfers (>16KB, e.g. Live View JPEG) using reusable buffers
 * - USB Zero-Length Packet (ZLP), exact-multiple packet boundary handling, and CLEAR_FEATURE(ENDPOINT_HALT) recovery
 * - Coroutine-safe serialized transactions via [Mutex]
 */
class PtpTransport private constructor(
    val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint,
    private val interruptIn: UsbEndpoint?,
    private val logger: DebugLogStore
) : PtpSessionTransport {

    private val closed = AtomicBoolean(false)
    private val transactionCounter = AtomicInteger(0)
    private val transferMutex = Mutex()

    @Volatile
    override var hadFatalIoError: Boolean = false
        private set

    // Reusable buffers to keep GC allocation rate near zero during 30-60fps Live View
    private val commandBuffer = ByteArray(64)
    private val responseBuffer = ByteArray(512)
    private val readChunkBuffer = ByteArray(BULK_CHUNK_SIZE)
    private val interruptBuffer = ByteArray((interruptIn?.maxPacketSize ?: 64).coerceAtLeast(64))
    private var sharedDataBuffer = ByteArray(INITIAL_DATA_BUFFER_SIZE)

    val bulkInMaxPacketSize: Int = bulkIn.maxPacketSize.coerceAtLeast(64)
    val bulkOutMaxPacketSize: Int = bulkOut.maxPacketSize.coerceAtLeast(64)
    override val hasInterruptEndpoint: Boolean = interruptIn != null
    override val isWifi: Boolean = false
    override val linkLabel: String = "USB-C"

    override val isOpen: Boolean get() = !closed.get()

    /**
     * Resets transaction ID sequence. Called prior to OpenSession (which uses txId = 0 per ISO 15740).
     */
    override fun resetTransactionId() {
        transactionCounter.set(0)
    }

    /**
     * Executes a standard PTP Command -> Optional Data IN -> Response transaction.
     */
    override suspend fun executeCommand(
        opCode: Int,
        params: IntArray,
        timeoutMs: Int,
        forceTransactionId: Int?
    ): PtpResponse = transferMutex.withLock {
        checkOpen()
        val txId = forceTransactionId ?: nextTransactionId()

        try {
            // 1. Send Command Container (Type = 1)
            sendContainerHeaderAndParams(
                containerType = PtpConstants.CONTAINER_COMMAND,
                code = opCode,
                transactionId = txId,
                params = params,
                timeoutMs = timeoutMs
            )

        // 2. Read first Bulk IN packet (either Data Container or direct Response Container)
        return@withLock readDataAndResponseLocked(expectedTxId = txId, timeoutMs = timeoutMs)
    } catch (io: IOException) {
        hadFatalIoError = true
        throw io
    }
    }

    /**
     * Executes a PTP Command and returns an independent copy of the Data IN payload bytes.
     * Safe for callers outside the Live View hot loop (e.g. DeviceProps, GetObjectInfo, GetThumb, GetPartialObject).
     */
    override suspend fun executeCommandCopyData(
        opCode: Int,
        params: IntArray,
        timeoutMs: Int,
        forceTransactionId: Int?
    ): Pair<Int, ByteArray> = transferMutex.withLock {
        checkOpen()
        val txId = forceTransactionId ?: nextTransactionId()

        try {
            sendContainerHeaderAndParams(
                containerType = PtpConstants.CONTAINER_COMMAND,
                code = opCode,
                transactionId = txId,
                params = params,
                timeoutMs = timeoutMs
            )
            val resp = readDataAndResponseLocked(expectedTxId = txId, timeoutMs = timeoutMs)
            val copy = if (resp.dataLength > 0) {
                resp.data.copyOf(resp.dataLength)
            } else {
                EMPTY_BYTES
            }
            return@withLock resp.responseCode to copy
        } catch (io: IOException) {
            hadFatalIoError = true
            throw io
        }
    }

    /**
     * Executes a PTP Command -> Data OUT -> Response transaction (e.g. SetDevicePropValue 0x1016).
     */
    override suspend fun executeCommandWithDataOut(
        opCode: Int,
        params: IntArray,
        payload: ByteArray,
        payloadLength: Int,
        timeoutMs: Int
    ): PtpResponse = transferMutex.withLock {
        checkOpen()
        val txId = nextTransactionId()

        try {
            // 1. Send Command Container
            sendContainerHeaderAndParams(
                containerType = PtpConstants.CONTAINER_COMMAND,
                code = opCode,
                transactionId = txId,
                params = params,
                timeoutMs = timeoutMs
            )

            // 2. Send Data OUT Container (12-byte header + payload)
            val totalDataLen = PtpConstants.HEADER_SIZE + payloadLength
            val outPacket = ByteArray(totalDataLen)
            writeHeader(
                buf = outPacket,
                length = totalDataLen,
                type = PtpConstants.CONTAINER_DATA,
                code = opCode,
                transactionId = txId
            )
            System.arraycopy(payload, 0, outPacket, PtpConstants.HEADER_SIZE, payloadLength)

            var offset = 0
            while (offset < totalDataLen) {
                val chunk = min(BULK_CHUNK_SIZE, totalDataLen - offset)
                val sent = connection.bulkTransfer(bulkOut, outPacket, offset, chunk, timeoutMs)
                if (sent < 0) {
                    throw IOException("Bulk OUT data failed at offset $offset/$totalDataLen (rc=$sent)")
                }
                offset += sent
            }

            // Send ZLP if Data OUT length is an exact multiple of bulkOut maxPacketSize
            if (totalDataLen % bulkOutMaxPacketSize == 0) {
                connection.bulkTransfer(bulkOut, commandBuffer, 0, 0, timeoutMs)
            }

            // 3. Read Response Container
            return@withLock readResponseOnlyLocked(timeoutMs = timeoutMs)
        } catch (io: IOException) {
            hadFatalIoError = true
            throw io
        }
    }

    /**
     * Polls the Interrupt IN endpoint for asynchronous PTP Event containers without stalling Bulk pipes.
     */
    override fun pollInterruptEvent(timeoutMs: Int): PtpEvent? {
        val ep = interruptIn ?: return null
        if (closed.get()) return null

        val read = connection.bulkTransfer(ep, interruptBuffer, ep.maxPacketSize, timeoutMs)
        if (read < PtpConstants.HEADER_SIZE) return null

        val length = getUInt32LE(interruptBuffer, 0).toInt()
        val type = getUInt16LE(interruptBuffer, 4)
        val code = getUInt16LE(interruptBuffer, 6)
        val txId = getUInt32LE(interruptBuffer, 8).toInt()

        if (type != PtpConstants.CONTAINER_EVENT) return null

        val paramBytes = (min(length, read) - PtpConstants.HEADER_SIZE).coerceAtLeast(0)
        val paramCount = paramBytes / 4
        val params = IntArray(paramCount) { idx ->
            getUInt32LE(interruptBuffer, PtpConstants.HEADER_SIZE + idx * 4).toInt()
        }
        return PtpEvent(eventCode = code, transactionId = txId, params = params)
    }

    /**
     * Clears USB ENDPOINT_HALT STALL conditions and resynchronizes DATA0/DATA1 toggles on both
     * Bulk OUT and Bulk IN pipes. Optionally sends a USB Still-Image Class Device Reset (0x66)
     * and drains any stale residual Bulk IN bytes.
     *
     * Crucial for recovering from `Bulk OUT sent=-1` without physically unplugging the USB-C cable.
     */
    override suspend fun clearEndpointsAndReset(includeClassReset: Boolean) = transferMutex.withLock {
        if (closed.get()) return@withLock
        clearEndpointsLocked(includeClassReset)
        hadFatalIoError = false
    }

    private fun clearEndpointsLocked(includeClassReset: Boolean) {
        // USB 2.0 Standard Request: CLEAR_FEATURE (0x01), wValue = ENDPOINT_HALT (0x0000), recipient = Endpoint (0x02)
        val rcOut = connection.controlTransfer(
            0x02,
            0x01,
            0x0000,
            bulkOut.address,
            null,
            0,
            500
        )
        val rcIn = connection.controlTransfer(
            0x02,
            0x01,
            0x0000,
            bulkIn.address,
            null,
            0,
            500
        )
        val rcIf = connection.setInterface(usbInterface)

        var rcClassReset = 0
        if (includeClassReset) {
            // USB Still Image Class-Specific Request: Device Reset (bmRequestType=0x21, bRequest=0x66)
            rcClassReset = connection.controlTransfer(
                0x21,
                0x66,
                0,
                usbInterface.id,
                null,
                0,
                500
            )
            // Re-clear endpoints after class reset so host & camera toggles both start at DATA0
            connection.controlTransfer(0x02, 0x01, 0x0000, bulkOut.address, null, 0, 500)
            connection.controlTransfer(0x02, 0x01, 0x0000, bulkIn.address, null, 0, 500)
        }

        // Quickly drain any stale bytes sitting in Bulk IN FIFO from an interrupted transfer
        var drained = 0
        repeat(4) {
            val n = connection.bulkTransfer(bulkIn, readChunkBuffer, readChunkBuffer.size, 25)
            if (n > 0) {
                drained += n
            } else {
                return@repeat
            }
        }

        logger.usb(
            "USB pipe reset: clearOut=$rcOut clearIn=$rcIn setIf=$rcIf " +
                "classReset=$rcClassReset drained=${drained}B"
        )
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            if (hadFatalIoError) {
                runCatching { clearEndpointsLocked(includeClassReset = true) }
            }
            try {
                connection.releaseInterface(usbInterface)
            } catch (_: Throwable) {
            }
            try {
                connection.close()
            } catch (_: Throwable) {
            }
            logger.usb("PtpTransport closed & interface released")
        }
    }

    private fun checkOpen() {
        if (closed.get()) throw IOException("PtpTransport is closed")
    }

    private fun nextTransactionId(): Int {
        var next = transactionCounter.incrementAndGet()
        if (next == 0 || next == -1) {
            transactionCounter.set(1)
            next = 1
        }
        return next
    }

    private fun sendContainerHeaderAndParams(
        containerType: Int,
        code: Int,
        transactionId: Int,
        params: IntArray,
        timeoutMs: Int
    ) {
        val totalLength = PtpConstants.HEADER_SIZE + params.size * 4
        writeHeader(commandBuffer, totalLength, containerType, code, transactionId)
        for (i in params.indices) {
            putUInt32LE(commandBuffer, PtpConstants.HEADER_SIZE + i * 4, params[i])
        }

        val sent = connection.bulkTransfer(bulkOut, commandBuffer, totalLength, timeoutMs)
        if (sent != totalLength) {
            throw IOException(
                "Bulk OUT cmd ${PtpConstants.opCodeName(code)} failed: sent=$sent expected=$totalLength"
            )
        }
    }

    private fun readDataAndResponseLocked(expectedTxId: Int, timeoutMs: Int): PtpResponse {
        val firstRead = readNonZeroBulkPacket(readChunkBuffer, readChunkBuffer.size, timeoutMs)
        if (firstRead < PtpConstants.HEADER_SIZE) {
            throw IOException("Short PTP container header: $firstRead bytes")
        }

        val containerLength = getUInt32LE(readChunkBuffer, 0)
        val containerType = getUInt16LE(readChunkBuffer, 4)
        val containerCode = getUInt16LE(readChunkBuffer, 6)
        val containerTxId = getUInt32LE(readChunkBuffer, 8).toInt()

        return when (containerType) {
            PtpConstants.CONTAINER_RESPONSE -> {
                val params = parseResponseParams(readChunkBuffer, firstRead, containerLength.toInt())
                PtpResponse(
                    responseCode = containerCode,
                    transactionId = containerTxId,
                    params = params,
                    data = sharedDataBuffer,
                    dataLength = 0
                )
            }

            PtpConstants.CONTAINER_DATA -> {
                val dataLength = readFullDataPayloadLocked(
                    firstRead = firstRead,
                    containerLength = containerLength,
                    timeoutMs = timeoutMs
                )
                val response = readResponseOnlyLocked(timeoutMs = timeoutMs)
                PtpResponse(
                    responseCode = response.responseCode,
                    transactionId = response.transactionId,
                    params = response.params,
                    data = sharedDataBuffer,
                    dataLength = dataLength
                )
            }

            else -> {
                throw IOException(
                    "Unexpected PTP container type=$containerType code=${PtpConstants.hex16(containerCode)} " +
                        "tx=$containerTxId (expectedTx=$expectedTxId)"
                )
            }
        }
    }

    private fun readFullDataPayloadLocked(
        firstRead: Int,
        containerLength: Long,
        timeoutMs: Int
    ): Int {
        val isIndefinite = containerLength == PtpConstants.INDEFINITE_LENGTH
        val firstPayloadLen = (firstRead - PtpConstants.HEADER_SIZE).coerceAtLeast(0)

        if (!isIndefinite) {
            val expectedPayloadLen = (containerLength - PtpConstants.HEADER_SIZE).toInt()
            if (expectedPayloadLen < 0 || expectedPayloadLen > MAX_DATA_BUFFER_SIZE) {
                throw IOException("Invalid PTP data payload length: $expectedPayloadLen bytes")
            }

            ensureDataBufferCapacity(expectedPayloadLen)

            val initialCopy = min(firstPayloadLen, expectedPayloadLen)
            if (initialCopy > 0) {
                System.arraycopy(readChunkBuffer, PtpConstants.HEADER_SIZE, sharedDataBuffer, 0, initialCopy)
            }

            var totalPayloadRead = initialCopy

            while (totalPayloadRead < expectedPayloadLen) {
                val remaining = expectedPayloadLen - totalPayloadRead
                val alignedRequest = alignUpToPacket(min(remaining, BULK_CHUNK_SIZE))
                val read = connection.bulkTransfer(bulkIn, readChunkBuffer, alignedRequest, timeoutMs)
                if (read < 0) {
                    throw IOException(
                        "Bulk IN data stalled at $totalPayloadRead/$expectedPayloadLen bytes (rc=$read)"
                    )
                }
                if (read == 0) {
                    throw IOException(
                        "Unexpected ZLP during Data phase at $totalPayloadRead/$expectedPayloadLen bytes"
                    )
                }
                val toCopy = min(read, expectedPayloadLen - totalPayloadRead)
                System.arraycopy(readChunkBuffer, 0, sharedDataBuffer, totalPayloadRead, toCopy)
                totalPayloadRead += toCopy
            }

            return totalPayloadRead
        } else {
            var totalPayloadRead = 0
            if (firstPayloadLen > 0) {
                ensureDataBufferCapacity(firstPayloadLen)
                System.arraycopy(readChunkBuffer, PtpConstants.HEADER_SIZE, sharedDataBuffer, 0, firstPayloadLen)
                totalPayloadRead = firstPayloadLen
            }
            if (firstRead < bulkInMaxPacketSize) {
                return totalPayloadRead
            }
            while (true) {
                val read = connection.bulkTransfer(bulkIn, readChunkBuffer, BULK_CHUNK_SIZE, timeoutMs)
                if (read < 0) {
                    throw IOException("Bulk IN indefinite data failed at $totalPayloadRead (rc=$read)")
                }
                if (read == 0) break
                val newTotal = totalPayloadRead + read
                if (newTotal > MAX_DATA_BUFFER_SIZE) {
                    throw IOException("Indefinite PTP payload exceeded max buffer ($MAX_DATA_BUFFER_SIZE)")
                }
                ensureDataBufferCapacity(newTotal)
                System.arraycopy(readChunkBuffer, 0, sharedDataBuffer, totalPayloadRead, read)
                totalPayloadRead = newTotal
                if (read < BULK_CHUNK_SIZE && (read % bulkInMaxPacketSize != 0)) {
                    break
                }
            }
            return totalPayloadRead
        }
    }

    private fun readResponseOnlyLocked(timeoutMs: Int): PtpResponse {
        val read = readNonZeroBulkPacket(responseBuffer, responseBuffer.size, timeoutMs)
        if (read < PtpConstants.HEADER_SIZE) {
            throw IOException("Short PTP response header: $read bytes")
        }

        val length = getUInt32LE(responseBuffer, 0).toInt()
        val type = getUInt16LE(responseBuffer, 4)
        val code = getUInt16LE(responseBuffer, 6)
        val txId = getUInt32LE(responseBuffer, 8).toInt()

        if (type != PtpConstants.CONTAINER_RESPONSE) {
            throw IOException(
                "Expected PTP Response (type=3), got type=$type code=${PtpConstants.hex16(code)}"
            )
        }

        val params = parseResponseParams(responseBuffer, read, length)
        return PtpResponse(
            responseCode = code,
            transactionId = txId,
            params = params,
            data = sharedDataBuffer,
            dataLength = 0
        )
    }

    private fun readNonZeroBulkPacket(buf: ByteArray, maxLen: Int, timeoutMs: Int): Int {
        repeat(3) {
            val read = connection.bulkTransfer(bulkIn, buf, maxLen, timeoutMs)
            if (read > 0) return read
            if (read < 0) {
                throw IOException("Bulk IN transfer failed (rc=$read, timeout=${timeoutMs}ms)")
            }
        }
        throw IOException("Repeated Zero-Length Packets on Bulk IN")
    }

    private fun parseResponseParams(buf: ByteArray, bytesRead: Int, containerLength: Int): IntArray {
        val validBytes = min(bytesRead, containerLength)
        val paramBytes = (validBytes - PtpConstants.HEADER_SIZE).coerceAtLeast(0)
        val count = paramBytes / 4
        if (count == 0) return EMPTY_PARAMS
        return IntArray(count) { idx ->
            getUInt32LE(buf, PtpConstants.HEADER_SIZE + idx * 4).toInt()
        }
    }

    private fun alignUpToPacket(size: Int): Int {
        val rem = size % bulkInMaxPacketSize
        val aligned = if (rem == 0) size else size + (bulkInMaxPacketSize - rem)
        return min(aligned, BULK_CHUNK_SIZE)
    }

    private fun ensureDataBufferCapacity(required: Int) {
        if (required <= sharedDataBuffer.size) return
        val newCap = ((required + 65535) / 65536) * 65536
        sharedDataBuffer = ByteArray(newCap.coerceAtMost(MAX_DATA_BUFFER_SIZE))
        logger.ptp("Resized reusable PTP data buffer to ${sharedDataBuffer.size / 1024} KB")
    }

    companion object {
        private const val BULK_CHUNK_SIZE = 16 * 1024
        private const val INITIAL_DATA_BUFFER_SIZE = 512 * 1024
        private const val MAX_DATA_BUFFER_SIZE = 32 * 1024 * 1024
        private const val DEFAULT_TIMEOUT_MS = 2500
        private val EMPTY_PARAMS = IntArray(0)
        private val EMPTY_BYTES = ByteArray(0)

        fun open(
            usbManager: UsbManager,
            device: UsbDevice,
            logger: DebugLogStore
        ): PtpTransport {
            val usbInterface = findPtpInterface(device)
                ?: throw IOException(
                    "No PTP/Still-Imaging interface found on ${device.deviceName} " +
                        "(interfaces=${device.interfaceCount})"
                )

            var bulkIn: UsbEndpoint? = null
            var bulkOut: UsbEndpoint? = null
            var interruptIn: UsbEndpoint? = null

            for (i in 0 until usbInterface.endpointCount) {
                val ep = usbInterface.getEndpoint(i)
                when (ep.type) {
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> {
                        if (ep.direction == UsbConstants.USB_DIR_IN && bulkIn == null) {
                            bulkIn = ep
                        } else if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOut == null) {
                            bulkOut = ep
                        }
                    }

                    UsbConstants.USB_ENDPOINT_XFER_INT -> {
                        if (ep.direction == UsbConstants.USB_DIR_IN && interruptIn == null) {
                            interruptIn = ep
                        }
                    }
                }
            }

            if (bulkIn == null || bulkOut == null) {
                throw IOException(
                    "Missing required Bulk endpoints (IN=${bulkIn != null}, OUT=${bulkOut != null})"
                )
            }

            val connection = usbManager.openDevice(device)
                ?: throw IOException("UsbManager.openDevice() returned null — check USB permission")

            val claimed = connection.claimInterface(usbInterface, true)
            if (!claimed) {
                connection.close()
                throw IOException("Failed to claim USB interface #${usbInterface.id}")
            }

            logger.usb(
                "Claimed IF#${usbInterface.id} (cls=${usbInterface.interfaceClass}/" +
                    "${usbInterface.interfaceSubclass}/${usbInterface.interfaceProtocol}) | " +
                    "IN=0x%02X(${bulkIn.maxPacketSize}B) OUT=0x%02X(${bulkOut.maxPacketSize}B) INT=%s".format(
                        bulkIn.address,
                        bulkOut.address,
                        interruptIn?.let { "0x%02X(${it.maxPacketSize}B)".format(it.address) } ?: "none"
                    )
            )

            return PtpTransport(
                device = device,
                connection = connection,
                usbInterface = usbInterface,
                bulkIn = bulkIn,
                bulkOut = bulkOut,
                interruptIn = interruptIn,
                logger = logger
            )
        }

        private fun findPtpInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == PtpConstants.USB_CLASS_PTP &&
                    iface.interfaceSubclass == PtpConstants.USB_SUBCLASS_PTP &&
                    iface.interfaceProtocol == PtpConstants.USB_PROTOCOL_PTP
                ) {
                    return iface
                }
            }
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == PtpConstants.USB_CLASS_PTP) {
                    return iface
                }
            }
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                var hasIn = false
                var hasOut = false
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) hasIn = true
                        if (ep.direction == UsbConstants.USB_DIR_OUT) hasOut = true
                    }
                }
                if (hasIn && hasOut) return iface
            }
            return null
        }

        fun writeHeader(buf: ByteArray, length: Int, type: Int, code: Int, transactionId: Int) {
            putUInt32LE(buf, 0, length)
            putUInt16LE(buf, 4, type)
            putUInt16LE(buf, 6, code)
            putUInt32LE(buf, 8, transactionId)
        }

        fun putUInt16LE(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        fun putUInt32LE(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }

        fun getUInt16LE(buf: ByteArray, offset: Int): Int {
            return (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8)
        }

        fun getUInt32LE(buf: ByteArray, offset: Int): Long {
            return (buf[offset].toLong() and 0xFFL) or
                ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
                ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
                ((buf[offset + 3].toLong() and 0xFFL) shl 24)
        }
    }
}
