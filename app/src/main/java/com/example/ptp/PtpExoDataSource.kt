package com.example.ptp

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.example.ui.DebugLogStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Shared LRU block cache + ExoPlayer [DataSource.Factory] for direct streaming playback of
 * Nikon Z `.MOV` and `.MP4` clips directly from the camera SD card over USB-C PTP or Wi-Fi PTP/IP.
 *
 * Keeping the aligned block cache on the factory (across ExoPlayer's `open()` / `close()` seek
 * cycles) ensures `ftyp` -> end-of-file `moov` -> `mdat` transitions hit RAM in 0ms without
 * re-fetching camera blocks.
 */
@OptIn(UnstableApi::class)
class PtpVideoBlockCache(
    val item: CameraMediaItem,
    private val repository: PtpMediaRepository,
    private val logger: DebugLogStore,
    val blockSize: Int = defaultBlockSize(repository.isWifiTransport),
    private val maxBlocks: Int = MAX_CACHED_BLOCKS
) {
    private val cacheLock = Any()
    private val fetchLock = Any()
    private val released = AtomicBoolean(false)

    private val blocks = object : LinkedHashMap<Long, ByteArray>(maxBlocks + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean {
            return size > maxBlocks
        }
    }

    val isReleased: Boolean get() = released.get()

    fun getOrFetchBlock(blockIndex: Long): ByteArray? {
        if (released.get()) return null
        synchronized(cacheLock) {
            blocks[blockIndex]?.let { return it }
        }

        val byteOffset = blockIndex * blockSize.toLong()
        if (byteOffset < 0L || byteOffset >= item.sizeBytes) return null
        val requestLen = min(blockSize.toLong(), item.sizeBytes - byteOffset).toInt()
        if (requestLen <= 0) return null

        // Serialize PTP fetches for this video so concurrent extractor reads reuse the same fetched block
        synchronized(fetchLock) {
            if (released.get()) return null
            synchronized(cacheLock) {
                blocks[blockIndex]?.let { return it }
            }

            val fetched = try {
                runBlocking(Dispatchers.IO) {
                    repository.readPartialRange(item.handle, byteOffset, requestLen)
                }
            } catch (t: Throwable) {
                logger.error("ExoPlayer PTP fetch failed at offset=$byteOffset len=$requestLen", t)
                null
            } ?: return null

            if (fetched.isEmpty()) return null
            synchronized(cacheLock) {
                if (!released.get()) {
                    blocks[blockIndex] = fetched
                }
            }
            return fetched
        }
    }

    fun release() {
        released.set(true)
        synchronized(cacheLock) {
            blocks.clear()
        }
    }

    companion object {
        const val USB_BLOCK_SIZE = 256 * 1024  // 256 KB aligned USB-C read-ahead block
        const val WIFI_BLOCK_SIZE = 128 * 1024 // 128 KB lower-latency Wi-Fi block for snappy moov seeks
        const val MAX_CACHED_BLOCKS = 32       // 4 MB (Wi-Fi) to 8 MB (USB) RAM LRU cache

        fun defaultBlockSize(isWifi: Boolean): Int = if (isWifi) WIFI_BLOCK_SIZE else USB_BLOCK_SIZE

        /**
         * Pure coordinate helper for computing which aligned block and in-block offset map to [bytePosition].
         */
        fun resolveBlockSlice(
            bytePosition: Long,
            requestedLength: Int,
            totalSize: Long,
            blockSize: Int
        ): Triple<Long, Int, Int>? {
            if (bytePosition < 0L || bytePosition >= totalSize || requestedLength <= 0 || blockSize <= 0) {
                return null
            }
            val blockIdx = bytePosition / blockSize.toLong()
            val inBlockOffset = (bytePosition % blockSize.toLong()).toInt()
            val remainingInFile = (totalSize - bytePosition).coerceAtMost(requestedLength.toLong()).toInt()
            val maxFromBlock = (blockSize - inBlockOffset).coerceAtMost(remainingInFile)
            return Triple(blockIdx, inBlockOffset, maxFromBlock)
        }
    }
}

/**
 * Media3 ExoPlayer [DataSource] backed by [PtpVideoBlockCache] (`GetPartialObject 0x101B` / `0x95C1`).
 */
@OptIn(UnstableApi::class)
class PtpExoDataSource(
    private val cache: PtpVideoBlockCache
) : BaseDataSource(/* isNetwork = */ true) {

    class Factory(
        val cache: PtpVideoBlockCache
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = PtpExoDataSource(cache)
    }

    private var currentUri: Uri? = null
    private var readPosition: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        if (cache.isReleased) {
            throw IOException("PTP video stream closed")
        }
        transferInitializing(dataSpec)

        val totalSize = cache.item.sizeBytes
        if (totalSize <= 0L) {
            throw IOException("Unknown camera video file size (${cache.item.filename})")
        }
        if (dataSpec.position > totalSize) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }

        currentUri = dataSpec.uri
        readPosition = dataSpec.position
        val available = totalSize - readPosition
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            min(dataSpec.length, available)
        } else {
            available
        }

        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining <= 0L || readPosition >= cache.item.sizeBytes) {
            return C.RESULT_END_OF_INPUT
        }
        if (cache.isReleased) {
            throw IOException("PTP video stream cancelled")
        }

        val slice = PtpVideoBlockCache.resolveBlockSlice(
            bytePosition = readPosition,
            requestedLength = min(length.toLong(), bytesRemaining).toInt(),
            totalSize = cache.item.sizeBytes,
            blockSize = cache.blockSize
        ) ?: return C.RESULT_END_OF_INPUT

        val (blockIdx, inBlockOffset, maxCopy) = slice
        val block = cache.getOrFetchBlock(blockIdx)
            ?: throw IOException(
                "Camera PTP read failed for ${cache.item.filename} at offset=$readPosition"
            )

        if (inBlockOffset >= block.size) {
            return C.RESULT_END_OF_INPUT
        }

        val toCopy = min(maxCopy, block.size - inBlockOffset)
        System.arraycopy(block, inBlockOffset, buffer, offset, toCopy)
        readPosition += toCopy.toLong()
        bytesRemaining -= toCopy.toLong()
        bytesTransferred(toCopy)
        return toCopy
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        currentUri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
