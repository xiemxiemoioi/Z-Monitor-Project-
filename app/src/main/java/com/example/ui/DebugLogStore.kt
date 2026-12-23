package com.example.ui

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Thread-safe in-memory ring buffer for real-time USB/PTP diagnostics.
 * Mirrors every entry to Android Logcat under tag "ZMonitor".
 */
class DebugLogStore(private val maxEntries: Int = 80) {

    enum class Level(val tag: String, val colorHex: Int) {
        INFO("INF", 0xFFD0D7E2.toInt()),
        USB("USB", 0xFF56D4FF.toInt()),
        PTP("PTP", 0xFFF5B800.toInt()),
        WARN("WRN", 0xFFFFAB40.toInt()),
        ERR("ERR", 0xFFFF5252.toInt())
    }

    data class Entry(
        val timestamp: String,
        val level: Level,
        val message: String
    ) {
        fun formatted(): String = "$timestamp [${level.tag}] $message"
    }

    private val lock = Any()
    private val buffer = ArrayDeque<Entry>(maxEntries)
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    fun info(msg: String) = append(Level.INFO, msg)
    fun usb(msg: String) = append(Level.USB, msg)
    fun ptp(msg: String) = append(Level.PTP, msg)
    fun warn(msg: String) = append(Level.WARN, msg)
    fun error(msg: String, tr: Throwable? = null) {
        val full = if (tr != null) "$msg (${tr.javaClass.simpleName}: ${tr.message})" else msg
        append(Level.ERR, full)
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
        }
    }

    fun dumpAsPlainText(): String {
        val snapshot = synchronized(lock) { buffer.toList() }
        return snapshot.joinToString("\n") { it.formatted() }
    }

    private fun append(level: Level, message: String) {
        when (level) {
            Level.ERR -> Log.e(LOG_TAG, message)
            Level.WARN -> Log.w(LOG_TAG, message)
            else -> Log.d(LOG_TAG, "[${level.tag}] $message")
        }
        val ts = LocalTime.now().format(timeFormatter)
        val entry = Entry(ts, level, message)
        val snapshot = synchronized(lock) {
            if (buffer.size >= maxEntries) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            buffer.toList()
        }
        _entries.value = snapshot
    }

    companion object {
        private const val LOG_TAG = "ZMonitor"
    }
}
