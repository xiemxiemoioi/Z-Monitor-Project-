package com.example.ptp

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import com.example.ui.DebugLogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import kotlin.math.min

/**
 * Live progress & throughput snapshot emitted while downloading original photos/videos from SD card.
 */
data class DownloadProgress(
    val percent: Int,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val bytesPerSecond: Double
) {
    val speedLabel: String get() = formatSpeed(bytesPerSecond)

    companion object {
        fun formatSpeed(bytesPerSec: Double): String {
            if (bytesPerSec <= 0.0) return "-- MB/s"
            val mbPerSec = bytesPerSec / (1024.0 * 1024.0)
            return if (mbPerSec >= 0.1) {
                String.format(Locale.US, "%.1f MB/s", mbPerSec)
            } else {
                val kbPerSec = bytesPerSec / 1024.0
                String.format(Locale.US, "%.0f KB/s", kbPerSec)
            }
        }
    }
}

/**
 * Result returned after saving an untouched original-quality photo or video from the camera SD card.
 */
data class SavedMediaResult(
    val displayName: String,
    val folderLabel: String,
    val bytesWritten: Long,
    val averageBytesPerSecond: Double = 0.0
) {
    val averageSpeedLabel: String get() = DownloadProgress.formatSpeed(averageBytesPerSecond)
}

/**
 * Represents a photo or video stored on the Nikon Z camera's SD card, enumerated via PTP.
 */
data class CameraMediaItem(
    val handle: Int,
    val storageId: Int,
    val formatCode: Int,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val filename: String,
    val captureDateFormatted: String,
    val kind: MediaKind
) {
    enum class MediaKind { PHOTO_JPEG, PHOTO_RAW, VIDEO }

    val isVideo: Boolean get() = kind == MediaKind.VIDEO
    val isRaw: Boolean get() = kind == MediaKind.PHOTO_RAW

    val sizeLabel: String
        get() = when {
            sizeBytes >= 1024L * 1024L * 1024L -> "%.2f GB".format(sizeBytes / (1024.0 * 1024.0 * 1024.0))
            sizeBytes >= 1024L * 1024L -> "%.1f MB".format(sizeBytes / (1024.0 * 1024.0))
            sizeBytes >= 1024L -> "${sizeBytes / 1024} KB"
            else -> "$sizeBytes B"
        }

    val badgeLabel: String
        get() = when (kind) {
            MediaKind.VIDEO -> if (filename.endsWith(".MOV", ignoreCase = true)) "MOV" else "MP4"
            MediaKind.PHOTO_RAW -> "NEF"
            MediaKind.PHOTO_JPEG -> "JPG"
        }
}

/**
 * USB-C PTP Camera SD Card Media Repository.
 *
 * Supports:
 * - Enumerating storage IDs (`0x1004`) and object handles (`0x1007`) sorted newest-first
 * - Parsing `GetObjectInfo (0x1008)` for JPG, NEF RAW, MOV & MP4 files
 * - Fast lazy thumbnail loading via `GetThumb (0x100A)` (works for JPG, NEF, and MOV/MP4 on Nikon Z)
 * - Full-resolution photo loading (`GetLargeThumb 0x90C4` for NEF fast preview, `GetObject 0x1009` /
 *   chunked `GetPartialObject 0x101B` for JPG) with automatic `inSampleSize` downsampling
 * - Direct USB-C video playback via [PtpMediaDataSource] (`GetPartialObject 0x101B` + 512KB LRU cache),
 *   plus chunked cache-file fallback for guaranteed playback of Nikon Z50 II MOV/MP4 clips.
 */
class PtpMediaRepository(
    private val transport: PtpSessionTransport,
    private val logger: DebugLogStore
) {
    val isWifiTransport: Boolean get() = transport.isWifi

    /**
     * Returns all object handles across active camera storages sorted newest-first.
     */
    suspend fun listMediaHandles(): List<Pair<Int, Int>> = withContext(Dispatchers.IO) {
        val (storageResp, storageData) = transport.executeCommandCopyData(
            opCode = PtpConstants.OP_GET_STORAGE_IDS,
            timeoutMs = 3000
        )
        if (storageResp != PtpConstants.RESP_OK || storageData.size < 4) {
            throw IOException("GetStorageIDs failed: ${PtpConstants.responseCodeName(storageResp)}")
        }

        val storageCount = PtpTransport.getUInt32LE(storageData, 0).toInt().coerceIn(0, 16)
        val storageIds = IntArray(storageCount) { idx ->
            PtpTransport.getUInt32LE(storageData, 4 + idx * 4).toInt()
        }
        logger.ptp("Found $storageCount storage(s): ${storageIds.joinToString { PtpConstants.hex32(it.toLong()) }}")

        val allHandles = mutableListOf<Pair<Int, Int>>()
        for (sid in storageIds) {
            val (hResp, hData) = transport.executeCommandCopyData(
                opCode = PtpConstants.OP_GET_OBJECT_HANDLES,
                params = intArrayOf(sid, 0x00000000, 0x00000000),
                timeoutMs = 6000
            )
            if (hResp != PtpConstants.RESP_OK || hData.size < 4) {
                logger.warn("GetObjectHandles(${PtpConstants.hex32(sid.toLong())}) -> ${PtpConstants.responseCodeName(hResp)}")
                continue
            }
            val count = PtpTransport.getUInt32LE(hData, 0).toInt().coerceAtLeast(0)
            val maxReadable = ((hData.size - 4) / 4).coerceAtMost(count)
            for (i in 0 until maxReadable) {
                val handle = PtpTransport.getUInt32LE(hData, 4 + i * 4).toInt()
                allHandles.add(sid to handle)
            }
        }
        // Nikon assigns monotonically increasing handles — reverse so newest shots appear first
        allHandles.reverse()
        logger.ptp("Total PTP objects on card: ${allHandles.size}")
        allHandles
    }

    /**
     * Fetches and parses `GetObjectInfo (0x1008)` for a single object handle.
     * Returns null for directories (`0x3001`) or non-media system files.
     */
    suspend fun getMediaInfo(storageId: Int, handle: Int): CameraMediaItem? = withContext(Dispatchers.IO) {
        val (resp, data) = transport.executeCommandCopyData(
            opCode = PtpConstants.OP_GET_OBJECT_INFO,
            params = intArrayOf(handle),
            timeoutMs = 2500
        )
        if (resp != PtpConstants.RESP_OK || data.size < 52) return@withContext null

        val parsedStorageId = PtpTransport.getUInt32LE(data, 0).toInt()
        val formatCode = PtpTransport.getUInt16LE(data, 4)
        if (formatCode == PtpConstants.FORMAT_ASSOCIATION) return@withContext null

        var compressedSize = PtpTransport.getUInt32LE(data, 8)
        val imageWidth = PtpTransport.getUInt32LE(data, 28).toInt()
        val imageHeight = PtpTransport.getUInt32LE(data, 32).toInt()

        // PTP ObjectInfo fixed header is 52 bytes, followed by PTP Strings: Filename, CaptureDate, ModificationDate, Keywords
        var pos = 52
        val (filename, nextPos1) = readPtpString(data, pos)
        pos = nextPos1
        val (captureDateRaw, _) = readPtpString(data, pos)

        val kind = classifyMedia(formatCode, filename) ?: return@withContext null

        // For >4GB 4K video clips, PTP ObjectCompressedSize saturates to 0xFFFFFFFF -> read 64-bit MTP ObjectSize (0xDC04)
        if (compressedSize == 0xFFFFFFFFL) {
            val size64 = queryObjectSize64(handle)
            if (size64 != null && size64 > 0L) {
                compressedSize = size64
            }
        }

        CameraMediaItem(
            handle = handle,
            storageId = if (parsedStorageId != 0) parsedStorageId else storageId,
            formatCode = formatCode,
            sizeBytes = compressedSize,
            width = imageWidth,
            height = imageHeight,
            filename = filename.ifEmpty { "OBJ_${PtpConstants.hex32(handle.toLong())}" },
            captureDateFormatted = formatPtpDate(captureDateRaw),
            kind = kind
        )
    }

    private suspend fun queryObjectSize64(handle: Int): Long? {
        val (resp, bytes) = runCatchingNonCancel {
            transport.executeCommandCopyData(
                opCode = PtpConstants.OP_MTP_GET_OBJECT_PROP_VALUE,
                params = intArrayOf(handle, PtpConstants.OBJ_PROP_OBJECT_SIZE),
                timeoutMs = 3000
            )
        } ?: return null
        if (resp != PtpConstants.RESP_OK || bytes.size < 8) return null
        var size = 0L
        for (i in 0 until 8) {
            size = size or ((bytes[i].toLong() and 0xFFL) shl (i * 8))
        }
        return size
    }

    /**
     * Fetches the embedded JPEG thumbnail via `GetThumb (0x100A)`.
     * Works for JPG, NEF RAW, and MOV/MP4 videos on Nikon Z50 II.
     */
    suspend fun loadThumbnail(handle: Int): Bitmap? = withContext(Dispatchers.IO) {
        val (resp, bytes) = transport.executeCommandCopyData(
            opCode = PtpConstants.OP_GET_THUMB,
            params = intArrayOf(handle),
            timeoutMs = 3000
        )
        if (resp != PtpConstants.RESP_OK || bytes.size < 64) return@withContext null
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    /**
     * Loads a high-resolution displayable [Bitmap] for a photo (JPG or NEF RAW).
     * For NEF RAW, uses Nikon's fast `GetLargeThumb (0x90C4)` embedded full-HD JPEG preview first!
     */
    suspend fun loadFullPhoto(
        item: CameraMediaItem,
        maxDimensionPx: Int = 2400
    ): Bitmap? = withContext(Dispatchers.IO) {
        // 1. For NEF RAW (or very large JPEGs), try Nikon's fast GetLargeThumb (0x90C4) first
        if (item.isRaw) {
            val (ltResp, ltBytes) = runCatchingNonCancel {
                transport.executeCommandCopyData(
                    opCode = PtpConstants.OP_NIKON_GET_LARGE_THUMB,
                    params = intArrayOf(item.handle),
                    timeoutMs = 6000
                )
            } ?: (0 to ByteArray(0))

            if (ltResp == PtpConstants.RESP_OK && ltBytes.size > 1024) {
                logger.ptp("Loaded NEF high-res preview via GetLargeThumb (${ltBytes.size / 1024} KB)")
                return@withContext decodeSampledBitmap(ltBytes, maxDimensionPx)
            }

            // Fallback for NEF: read first 1.5 MB via GetPartialObject and extract largest embedded JPEG preview
            val partial = readPartialRange(item.handle, 0L, min(item.sizeBytes, 1_500_000L).toInt())
            if (partial != null && partial.size > 1024) {
                val span = NikonPtpController.findJpegBounds(partial, partial.size)
                if (span != null) {
                    return@withContext decodeSampledBitmap(partial, maxDimensionPx, span.first, span.second)
                }
            }
            return@withContext loadThumbnail(item.handle)
        }

        // 2. For standard JPEG: fetch full object via GetObject (0x1009)
        val (resp, bytes) = transport.executeCommandCopyData(
            opCode = PtpConstants.OP_GET_OBJECT,
            params = intArrayOf(item.handle),
            timeoutMs = 15000
        )
        if (resp != PtpConstants.RESP_OK || bytes.size < 128) {
            logger.warn("GetObject(${item.filename}) -> ${PtpConstants.responseCodeName(resp)}")
            return@withContext loadThumbnail(item.handle)
        }
        logger.ptp("Loaded photo ${item.filename} (${bytes.size / 1024} KB)")
        decodeSampledBitmap(bytes, maxDimensionPx)
    }

    /**
     * Reads an arbitrary byte range from a camera object using PTP `GetPartialObject (0x101B)`
     * (or MTP `GetPartialObject64 (0x95C1)` for >4GB offsets / fallback), with automatic
     * `DeviceBusy (0x2019)` retries.
     */
    suspend fun readPartialRange(handle: Int, offset: Long, maxBytes: Int): ByteArray? {
        if (offset < 0L || maxBytes <= 0) return null
        val timeout = if (transport.isWifi) 12000 else 8000

        // Standard 32-bit PTP GetPartialObject (0x101B) when offset fits in UINT32
        if (offset <= 0xFFFFFFFFL) {
            var lastResp = 0
            for (attempt in 0..3) {
                val (resp, bytes) = transport.executeCommandCopyData(
                    opCode = PtpConstants.OP_GET_PARTIAL_OBJECT,
                    params = intArrayOf(handle, offset.toInt(), maxBytes),
                    timeoutMs = timeout
                )
                lastResp = resp
                if (resp == PtpConstants.RESP_OK) return bytes
                if (resp == PtpConstants.RESP_DEVICE_BUSY && attempt < 3) {
                    delay(60L * (attempt + 1))
                    continue
                }
                break
            }
            if (lastResp != PtpConstants.RESP_OPERATION_NOT_SUPPORTED &&
                lastResp != PtpConstants.RESP_PARAMETER_NOT_SUPPORTED &&
                lastResp != PtpConstants.RESP_INVALID_PARAMETER
            ) {
                logger.warn(
                    "GetPartialObject(handle=${PtpConstants.hex32(handle.toLong())}, off=$offset, len=$maxBytes) -> " +
                        PtpConstants.responseCodeName(lastResp)
                )
                return null
            }
        }

        // 64-bit MTP GetPartialObject64 (0x95C1): [handle, offsetLow, offsetHigh, maxBytes]
        val offLow = (offset and 0xFFFFFFFFL).toInt()
        val offHigh = ((offset ushr 32) and 0xFFFFFFFFL).toInt()
        var lastResp64 = 0
        for (attempt in 0..3) {
            val (resp, bytes) = transport.executeCommandCopyData(
                opCode = PtpConstants.OP_MTP_GET_PARTIAL_OBJECT_64,
                params = intArrayOf(handle, offLow, offHigh, maxBytes),
                timeoutMs = timeout
            )
            lastResp64 = resp
            if (resp == PtpConstants.RESP_OK) return bytes
            if (resp == PtpConstants.RESP_DEVICE_BUSY && attempt < 3) {
                delay(60L * (attempt + 1))
                continue
            }
            break
        }
        logger.warn(
            "GetPartialObject64(handle=${PtpConstants.hex32(handle.toLong())}, off=$offset, len=$maxBytes) -> " +
                PtpConstants.responseCodeName(lastResp64)
        )
        return null
    }

    /**
     * Tests whether the camera supports random-access `GetPartialObject` (head + tail probe)
     * so ExoPlayer can parse `ftyp` and end-of-file `moov` atoms over USB-C / Wi-Fi.
     */
    suspend fun supportsPartialStreaming(item: CameraMediaItem): Boolean = withContext(Dispatchers.IO) {
        if (item.sizeBytes <= 0L) return@withContext false
        val headProbe = runCatchingNonCancel {
            readPartialRange(item.handle, 0L, min(4096L, item.sizeBytes).toInt())
        }
        if (headProbe == null || headProbe.isEmpty()) return@withContext false

        if (item.sizeBytes > 8192L) {
            val tailOffset = item.sizeBytes - 4096L
            val tailProbe = runCatchingNonCancel {
                readPartialRange(item.handle, tailOffset, 4096)
            }
            if (tailProbe == null || tailProbe.isEmpty()) return@withContext false
        }
        true
    }

    /**
     * Creates a shared block-cached streaming source for AndroidX Media3 ExoPlayer.
     */
    fun createExoVideoBlockCache(item: CameraMediaItem): PtpVideoBlockCache {
        return PtpVideoBlockCache(
            item = item,
            repository = this,
            logger = logger
        )
    }

    /**
     * Fallback download to app cache when direct PTP streaming fails or container seeks stall.
     * Supports chunked `GetPartialObject` / `GetPartialObject64` with live MB/s speed and `GetObject` fallback.
     */
    suspend fun downloadVideoToCache(
        context: Context,
        item: CameraMediaItem,
        onProgress: (DownloadProgress) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val ext = if (item.filename.endsWith(".MOV", ignoreCase = true)) "mov" else "mp4"
        val outFile = File(context.cacheDir, "zmonitor_preview_${item.handle}.$ext")
        // Clean up any older cached preview files so app cache never balloons
        context.cacheDir.listFiles()?.forEach { f ->
            if (f.name.startsWith("zmonitor_preview") && f.name != outFile.name) {
                runCatching { f.delete() }
            }
        }
        if (outFile.exists() && item.sizeBytes > 0L && outFile.length() == item.sizeBytes) {
            logger.ptp("Reusing cached video preview ${outFile.name} (${item.sizeLabel})")
            onProgress(DownloadProgress(100, item.sizeBytes, item.sizeBytes, 0.0))
            return@withContext outFile
        }
        if (outFile.exists()) outFile.delete()

        try {
            FileOutputStream(outFile).use { fos ->
                streamOriginalObjectToOutput(item, fos, onProgress)
            }
            outFile
        } catch (t: Throwable) {
            runCatching { outFile.delete() }
            throw t
        }
    }

    /**
     * Downloads the **untouched original-quality file** (full-resolution JPG, HEIF, NEF RAW, or MOV/MP4)
     * directly from the camera SD card into Android's Gallery / Downloads via zero-permission MediaStore
     * (API 29+) with chunked low-RAM streaming and live progress reporting.
     */
    suspend fun downloadOriginalMediaToDevice(
        context: Context,
        item: CameraMediaItem,
        onProgress: (DownloadProgress) -> Unit
    ): SavedMediaResult = withContext(Dispatchers.IO) {
        val mimeType = resolveMimeType(item)
        val displayName = item.filename.ifBlank { "ZMONITOR_${item.handle}.${item.badgeLabel.lowercase()}" }
        val startMs = SystemClock.elapsedRealtime()

        logger.ptp("Downloading original ${item.filename} (${item.sizeLabel}, $mimeType)...")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val (collectionUri, relDir) = when (item.kind) {
                CameraMediaItem.MediaKind.PHOTO_JPEG ->
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_PICTURES}/ZMonitor"
                CameraMediaItem.MediaKind.PHOTO_RAW ->
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_DOWNLOADS}/ZMonitor"
                CameraMediaItem.MediaKind.VIDEO ->
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MOVIES}/ZMonitor"
            }

            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collectionUri, values)
                ?: throw IOException("Unable to create MediaStore entry for $displayName")

            try {
                val written = resolver.openOutputStream(uri)?.use { out ->
                    streamOriginalObjectToOutput(item, out, onProgress)
                } ?: throw IOException("Unable to open MediaStore output stream")

                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)) / 1000.0
                val avgBps = written / elapsedSec
                logger.ptp(
                    "Saved original $displayName (${written / 1024} KB @ ${DownloadProgress.formatSpeed(avgBps)}) -> $relDir"
                )
                SavedMediaResult(displayName, relDir, written, avgBps)
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
        } else {
            // Android 8–9 legacy fallback
            val dirType = when (item.kind) {
                CameraMediaItem.MediaKind.PHOTO_JPEG -> Environment.DIRECTORY_PICTURES
                CameraMediaItem.MediaKind.PHOTO_RAW -> Environment.DIRECTORY_DOWNLOADS
                CameraMediaItem.MediaKind.VIDEO -> Environment.DIRECTORY_MOVIES
            }
            @Suppress("DEPRECATION")
            val publicParent = Environment.getExternalStoragePublicDirectory(dirType)
            val targetDir = File(publicParent, "ZMonitor").apply { mkdirs() }
            val outFile = uniqueFile(targetDir, displayName)

            val written = try {
                FileOutputStream(outFile).use { fos ->
                    streamOriginalObjectToOutput(item, fos, onProgress)
                }
            } catch (t: Throwable) {
                runCatching { outFile.delete() }
                throw t
            }
            MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf(mimeType), null)
            val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)) / 1000.0
            val avgBps = written / elapsedSec
            logger.ptp(
                "Saved original ${outFile.name} (${written / 1024} KB @ ${DownloadProgress.formatSpeed(avgBps)}) -> ${targetDir.name}"
            )
            SavedMediaResult(outFile.name, "$dirType/ZMonitor", written, avgBps)
        }
    }

    private suspend fun streamOriginalObjectToOutput(
        item: CameraMediaItem,
        out: OutputStream,
        onProgress: (DownloadProgress) -> Unit
    ): Long {
        val total = item.sizeBytes
        val chunkSize = if (transport.isWifi) 256 * 1024 else 512 * 1024
        val startMs = SystemClock.elapsedRealtime()
        var windowStartMs = startMs
        var windowBytes = 0L
        var smoothedBps = 0.0

        // Prefer chunked GetPartialObject (0x101B / 0x95C1) so large JPEGs/NEFs/MOVs stream with live % + MB/s
        if (total > 0L) {
            var offset = 0L
            var firstChunkSucceeded = false
            while (offset < total) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val toRead = min(chunkSize.toLong(), total - offset).toInt()
                val chunk = readPartialRange(item.handle, offset, toRead)
                if (chunk == null) {
                    if (!firstChunkSucceeded) {
                        break // Fall through to GetObject (0x1009)
                    }
                    throw IOException("GetPartialObject interrupted at $offset/$total bytes")
                }
                if (chunk.isEmpty()) break
                firstChunkSucceeded = true
                out.write(chunk)
                offset += chunk.size
                windowBytes += chunk.size

                val nowMs = SystemClock.elapsedRealtime()
                val windowElapsedMs = nowMs - windowStartMs
                if (windowElapsedMs >= 350L || offset >= total) {
                    val instantBps = if (windowElapsedMs > 0L) {
                        (windowBytes * 1000.0) / windowElapsedMs.toDouble()
                    } else {
                        val totalElapsed = (nowMs - startMs).coerceAtLeast(1L)
                        (offset * 1000.0) / totalElapsed.toDouble()
                    }
                    smoothedBps = if (smoothedBps <= 0.0) {
                        instantBps
                    } else {
                        smoothedBps * 0.60 + instantBps * 0.40
                    }
                    windowStartMs = nowMs
                    windowBytes = 0L
                }

                val reportedBps = if (smoothedBps > 0.0) {
                    smoothedBps
                } else {
                    val totalElapsed = (nowMs - startMs).coerceAtLeast(1L)
                    (offset * 1000.0) / totalElapsed.toDouble()
                }
                val pct = ((offset * 100L) / total).toInt().coerceIn(0, 100)
                onProgress(DownloadProgress(pct, offset, total, reportedBps))
            }
            if (firstChunkSucceeded && offset > 0L) {
                out.flush()
                val totalElapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)) / 1000.0
                onProgress(DownloadProgress(100, offset, total, offset / totalElapsedSec))
                return offset
            }
        }

        // Fallback: full GetObject (0x1009)
        onProgress(DownloadProgress(10, 0L, total, 0.0))
        val (resp, bytes) = transport.executeCommandCopyData(
            opCode = PtpConstants.OP_GET_OBJECT,
            params = intArrayOf(item.handle),
            timeoutMs = if (transport.isWifi) 30000 else 20000
        )
        if (resp != PtpConstants.RESP_OK || bytes.isEmpty()) {
            throw IOException("GetObject(${item.filename}) failed: ${PtpConstants.responseCodeName(resp)}")
        }
        out.write(bytes)
        out.flush()
        val totalElapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)) / 1000.0
        onProgress(DownloadProgress(100, bytes.size.toLong(), bytes.size.toLong(), bytes.size / totalElapsedSec))
        return bytes.size.toLong()
    }

    private fun resolveMimeType(item: CameraMediaItem): String {
        val upper = item.filename.uppercase()
        return when {
            upper.endsWith(".JPG") || upper.endsWith(".JPEG") -> "image/jpeg"
            upper.endsWith(".HIF") || upper.endsWith(".HEIF") -> "image/heif"
            upper.endsWith(".NEF") || upper.endsWith(".NRW") -> "image/x-nikon-nef"
            upper.endsWith(".MOV") -> "video/quicktime"
            upper.endsWith(".MP4") -> "video/mp4"
            item.kind == CameraMediaItem.MediaKind.VIDEO -> "video/mp4"
            item.kind == CameraMediaItem.MediaKind.PHOTO_RAW -> "image/x-nikon-nef"
            else -> "image/jpeg"
        }
    }

    private fun uniqueFile(dir: File, filename: String): File {
        var candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val dot = filename.lastIndexOf('.')
        val base = if (dot > 0) filename.substring(0, dot) else filename
        val ext = if (dot > 0) filename.substring(dot) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$index$ext")
            index++
        }
        return candidate
    }

    private fun decodeSampledBitmap(
        bytes: ByteArray,
        maxDimensionPx: Int,
        offset: Int = 0,
        length: Int = bytes.size
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, offset, length, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null

        var sample = 1
        while ((w / sample) > maxDimensionPx || (h / sample) > maxDimensionPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, offset, length, opts)
    }

    private fun classifyMedia(formatCode: Int, filename: String): CameraMediaItem.MediaKind? {
        val upper = filename.uppercase()
        return when {
            formatCode == PtpConstants.FORMAT_MOV ||
                formatCode == PtpConstants.FORMAT_MP4 ||
                formatCode == PtpConstants.FORMAT_AVI ||
                formatCode == PtpConstants.FORMAT_MPEG ||
                formatCode == 0xB984 ||
                upper.endsWith(".MOV") ||
                upper.endsWith(".MP4") ||
                upper.endsWith(".M4V") -> CameraMediaItem.MediaKind.VIDEO

            formatCode == PtpConstants.FORMAT_EXIF_JPEG ||
                formatCode == PtpConstants.FORMAT_HEIF ||
                upper.endsWith(".JPG") ||
                upper.endsWith(".JPEG") ||
                upper.endsWith(".HIF") -> CameraMediaItem.MediaKind.PHOTO_JPEG

            formatCode == PtpConstants.FORMAT_NIKON_NEF ||
                formatCode == PtpConstants.FORMAT_TIFF_EP ||
                formatCode == PtpConstants.FORMAT_TIFF ||
                upper.endsWith(".NEF") ||
                upper.endsWith(".NRW") -> CameraMediaItem.MediaKind.PHOTO_RAW

            else -> null
        }
    }

    private fun readPtpString(data: ByteArray, startPos: Int): Pair<String, Int> {
        if (startPos >= data.size) return "" to data.size
        val numChars = data[startPos].toInt() and 0xFF
        val next = startPos + 1
        if (numChars == 0) return "" to next
        val byteLen = numChars * 2
        if (next + byteLen > data.size) return "" to data.size
        val sb = StringBuilder(numChars)
        for (i in 0 until numChars) {
            val ch = PtpTransport.getUInt16LE(data, next + i * 2)
            if (ch != 0) sb.append(ch.toChar())
        }
        return sb.toString().trim() to (next + byteLen)
    }

    private fun formatPtpDate(raw: String): String {
        // PTP ISO 8601 compact format: "20261217T143205"
        if (raw.length < 15) return raw
        return try {
            "${raw.substring(0, 4)}-${raw.substring(4, 6)}-${raw.substring(6, 8)} " +
                "${raw.substring(9, 11)}:${raw.substring(11, 13)}"
        } catch (_: Throwable) {
            raw
        }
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
}
