package com.example.ptp

import java.io.Closeable

/**
 * Transport-agnostic PTP session abstraction shared by both USB-C Host Bulk ([PtpTransport])
 * and Wi-Fi PTP/IP TCP ([PtpIpTransport]).
 *
 * Allows [NikonPtpController] and [PtpMediaRepository] to stream Live View, read exposure telemetry,
 * browse SD card photos/videos, and download original-quality files identically over USB-C or Wi-Fi.
 */
interface PtpSessionTransport : Closeable {

    val isOpen: Boolean
    val hadFatalIoError: Boolean
    val hasInterruptEndpoint: Boolean
    val isWifi: Boolean
    val linkLabel: String

    fun resetTransactionId()

    suspend fun executeCommand(
        opCode: Int,
        params: IntArray = EMPTY_PARAMS,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        forceTransactionId: Int? = null
    ): PtpResponse

    suspend fun executeCommandCopyData(
        opCode: Int,
        params: IntArray = EMPTY_PARAMS,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        forceTransactionId: Int? = null
    ): Pair<Int, ByteArray>

    suspend fun executeCommandWithDataOut(
        opCode: Int,
        params: IntArray = EMPTY_PARAMS,
        payload: ByteArray,
        payloadLength: Int = payload.size,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS
    ): PtpResponse

    fun pollInterruptEvent(timeoutMs: Int = 5): PtpEvent?

    suspend fun clearEndpointsAndReset(includeClassReset: Boolean = false)

    companion object {
        val EMPTY_PARAMS = IntArray(0)
        const val DEFAULT_TIMEOUT_MS = 2500
    }
}
