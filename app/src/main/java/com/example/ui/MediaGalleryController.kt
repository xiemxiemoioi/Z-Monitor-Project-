package com.example.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.util.LruCache
import android.view.LayoutInflater
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import com.example.R
import com.example.databinding.ActivityMainBinding
import com.example.ptp.CameraMediaItem
import com.example.ptp.PtpExoDataSource
import com.example.ptp.PtpMediaRepository
import com.example.ptp.PtpVideoBlockCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Self-contained controller for the Nikon Z Camera SD Card Media Browser,
 * Full-Screen Photo Viewer (JPG + NEF preview), and AndroidX Media3 ExoPlayer Video Player
 * supporting Nikon Z50 II `.MOV` (LPCM / HEVC 10-bit / H.264) & `.MP4` clips over USB-C and Wi-Fi.
 */
@OptIn(UnstableApi::class)
class MediaGalleryController(
    private val context: Context,
    private val binding: ActivityMainBinding,
    private val scope: CoroutineScope,
    private val logger: DebugLogStore,
    private val onCloseGallery: () -> Unit
) {

    enum class FilterMode { ALL, PHOTOS, VIDEOS }

    private var repository: PtpMediaRepository? = null
    private var allHandles: List<Pair<Int, Int>> = emptyList()
    private var loadedHandleIndex = 0
    private val allItems = mutableListOf<CameraMediaItem>()
    private var filteredItems: List<CameraMediaItem> = emptyList()
    private var currentFilter = FilterMode.ALL

    private var activeViewerIndex = -1
    private var activePhotoItem: CameraMediaItem? = null
    private var activeVideoItem: CameraMediaItem? = null
    private var isOpen = false
    private var isViewerOpen = false
    private var isVideoOpen = false

    private var listLoadJob: Job? = null
    private var batchLoadJob: Job? = null
    private val activeThumbJobs = mutableMapOf<Int, Job>()
    private var viewerLoadJob: Job? = null
    private var downloadJob: Job? = null
    private var videoPrepareJob: Job? = null
    private var videoSeekTickJob: Job? = null

    private var exoPlayer: ExoPlayer? = null
    private var activeVideoBlockCache: PtpVideoBlockCache? = null
    private var activeCachedVideoFile: File? = null
    private var usingStreamingSource = false
    private var audioDisabledFallback = false
    private var isDownloadingVideoCache = false
    private var userSeeking = false

    private var lastVideoWidth = 0
    private var lastVideoHeight = 0
    private var lastPixelAspectRatio = 1f

    private val thumbCache = object : LruCache<Int, Bitmap>(64) {
        override fun sizeOf(key: Int, value: Bitmap): Int = 1
    }
    private val pendingThumbHandles = mutableSetOf<Int>()

    private val adapter = MediaThumbAdapter()

    val isGalleryVisible: Boolean get() = isOpen

    init {
        binding.mediaGridView.adapter = adapter
        binding.mediaGridView.setOnItemClickListener { _, _, position, _ ->
            val item = filteredItems.getOrNull(position) ?: return@setOnItemClickListener
            openMediaItem(position, item)
        }
        binding.mediaGridView.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {}
            override fun onScroll(
                view: AbsListView?,
                firstVisibleItem: Int,
                visibleItemCount: Int,
                totalItemCount: Int
            ) {
                if (!isVideoOpen && totalItemCount > 0 && firstVisibleItem + visibleItemCount >= totalItemCount - 6) {
                    loadNextBatchIfNeeded()
                }
            }
        })

        binding.btnGalleryClose.setOnClickListener { close() }
        binding.btnFilterAll.setOnClickListener { setFilter(FilterMode.ALL) }
        binding.btnFilterPhotos.setOnClickListener { setFilter(FilterMode.PHOTOS) }
        binding.btnFilterVideos.setOnClickListener { setFilter(FilterMode.VIDEOS) }

        binding.btnPhotoBack.setOnClickListener { closePhotoViewer() }
        binding.btnPhotoPrev.setOnClickListener { navigateViewer(-1) }
        binding.btnPhotoNext.setOnClickListener { navigateViewer(+1) }
        binding.btnPhotoDownload.setOnClickListener {
            activePhotoItem?.let { downloadOriginalItem(it, isVideoButton = false) }
        }

        binding.btnVideoBack.setOnClickListener { closeVideoPlayer() }
        binding.btnVideoPlayPause.setOnClickListener { toggleVideoPlayPause() }
        binding.btnVideoDownload.setOnClickListener {
            activeVideoItem?.let { downloadOriginalItem(it, isVideoButton = true) }
        }
        binding.videoTextureView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (isVideoOpen && lastVideoWidth > 0 && lastVideoHeight > 0) {
                applyVideoAspectTransform(
                    binding.videoTextureView,
                    lastVideoWidth,
                    lastVideoHeight,
                    lastPixelAspectRatio
                )
            }
        }
        binding.videoSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvVideoTime.text = formatTimeMs(progress.toLong())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeeking = false
                val targetMs = seekBar?.progress?.toLong() ?: return
                runCatching { exoPlayer?.seekTo(targetMs) }
            }
        })
    }

    fun open(repo: PtpMediaRepository) {
        repository = repo
        isOpen = true
        isViewerOpen = false
        isVideoOpen = false
        allHandles = emptyList()
        loadedHandleIndex = 0
        allItems.clear()
        filteredItems = emptyList()
        cancelAllThumbnailJobs()
        thumbCache.evictAll()

        binding.galleryOverlay.visibility = View.VISIBLE
        binding.photoViewerOverlay.visibility = View.GONE
        binding.videoPlayerOverlay.visibility = View.GONE
        binding.galleryLoadingBox.visibility = View.VISIBLE
        binding.tvGalleryStatus.text = context.getString(R.string.gallery_scanning_card)
        binding.tvGalleryEmpty.visibility = View.GONE
        setFilter(FilterMode.ALL)
        adapter.notifyDataSetChanged()

        listLoadJob?.cancel()
        listLoadJob = scope.launch {
            try {
                allHandles = repo.listMediaHandles()
                if (allHandles.isEmpty()) {
                    binding.galleryLoadingBox.visibility = View.GONE
                    binding.tvGalleryEmpty.visibility = View.VISIBLE
                    binding.tvGalleryEmpty.text = context.getString(R.string.gallery_empty_card)
                    return@launch
                }
                binding.tvGalleryStatus.text = context.getString(
                    R.string.gallery_loading_items,
                    allHandles.size
                )
                loadNextBatchIfNeeded()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                logger.error("Failed to list SD card media", e)
                binding.galleryLoadingBox.visibility = View.GONE
                binding.tvGalleryEmpty.visibility = View.VISIBLE
                binding.tvGalleryEmpty.text = "Cannot read camera SD card: ${e.message}"
            }
        }
    }

    /**
     * Handles system Back button hierarchically: Video/Photo Viewer -> Gallery Grid -> Live View.
     * Returns true if Back was consumed.
     */
    fun handleBackPressed(): Boolean {
        if (!isOpen) return false
        when {
            isVideoOpen -> closeVideoPlayer()
            isViewerOpen -> closePhotoViewer()
            else -> close()
        }
        return true
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        downloadJob?.cancel()
        closeVideoPlayer()
        closePhotoViewer()
        listLoadJob?.cancel()
        batchLoadJob?.cancel()
        cancelAllThumbnailJobs()
        repository = null
        binding.galleryOverlay.visibility = View.GONE
        onCloseGallery()
    }

    private fun pauseBackgroundGalleryLoads() {
        batchLoadJob?.cancel()
        batchLoadJob = null
        cancelAllThumbnailJobs()
    }

    private fun cancelAllThumbnailJobs() {
        activeThumbJobs.values.forEach { it.cancel() }
        activeThumbJobs.clear()
        pendingThumbHandles.clear()
    }

    private fun setFilter(mode: FilterMode) {
        currentFilter = mode
        updateFilterChips()
        rebuildFilteredList()
    }

    private fun updateFilterChips() {
        val activeColor = ContextCompat.getColor(context, R.color.nikon_on_amber)
        val inactiveColor = ContextCompat.getColor(context, R.color.text_secondary)

        fun styleChip(tv: TextView, selected: Boolean) {
            tv.setBackgroundResource(if (selected) R.drawable.bg_button_amber else R.drawable.bg_button_ghost)
            tv.setTextColor(if (selected) activeColor else inactiveColor)
        }
        styleChip(binding.btnFilterAll, currentFilter == FilterMode.ALL)
        styleChip(binding.btnFilterPhotos, currentFilter == FilterMode.PHOTOS)
        styleChip(binding.btnFilterVideos, currentFilter == FilterMode.VIDEOS)
    }

    private fun rebuildFilteredList() {
        val photos = allItems.count { !it.isVideo }
        val videos = allItems.count { it.isVideo }
        binding.btnFilterAll.text = "ALL (${allItems.size})"
        binding.btnFilterPhotos.text = "PHOTO ($photos)"
        binding.btnFilterVideos.text = "VIDEO ($videos)"

        filteredItems = when (currentFilter) {
            FilterMode.ALL -> allItems.toList()
            FilterMode.PHOTOS -> allItems.filter { !it.isVideo }
            FilterMode.VIDEOS -> allItems.filter { it.isVideo }
        }
        adapter.notifyDataSetChanged()

        if (filteredItems.isEmpty() && loadedHandleIndex >= allHandles.size && allHandles.isNotEmpty()) {
            binding.tvGalleryEmpty.visibility = View.VISIBLE
            binding.tvGalleryEmpty.text = context.getString(R.string.gallery_no_filter_matches)
        } else {
            binding.tvGalleryEmpty.visibility = View.GONE
        }
    }

    private fun loadNextBatchIfNeeded() {
        val repo = repository ?: return
        if (isVideoOpen) return
        if (batchLoadJob?.isActive == true) return
        if (loadedHandleIndex >= allHandles.size) return

        batchLoadJob = scope.launch {
            val end = (loadedHandleIndex + BATCH_SIZE).coerceAtMost(allHandles.size)
            val newItems = mutableListOf<CameraMediaItem>()
            for (i in loadedHandleIndex until end) {
                if (!isActive || !isOpen || isVideoOpen) return@launch
                val (sid, handle) = allHandles[i]
                val info = try {
                    repo.getMediaInfo(sid, handle)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                if (info != null) {
                    newItems.add(info)
                }
            }
            loadedHandleIndex = end
            binding.galleryLoadingBox.visibility = View.GONE
            if (newItems.isNotEmpty()) {
                allItems.addAll(newItems)
                rebuildFilteredList()
            } else if (loadedHandleIndex < allHandles.size) {
                // Skip pure-folder batches automatically
                loadNextBatchIfNeeded()
            } else {
                rebuildFilteredList()
            }
        }
    }

    private fun requestThumbnail(handle: Int) {
        if (isVideoOpen) return
        if (thumbCache.get(handle) != null) return
        if (!pendingThumbHandles.add(handle)) return
        val repo = repository ?: return

        val job = scope.launch {
            try {
                val bmp = repo.loadThumbnail(handle)
                if (bmp != null && isOpen) {
                    thumbCache.put(handle, bmp)
                    adapter.notifyDataSetChanged()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            } finally {
                pendingThumbHandles.remove(handle)
                activeThumbJobs.remove(handle)
            }
        }
        activeThumbJobs[handle] = job
    }

    private fun openMediaItem(position: Int, item: CameraMediaItem) {
        activeViewerIndex = position
        if (item.isVideo) {
            openVideoPlayer(item)
        } else {
            openPhotoViewer(item)
        }
    }

    private fun openPhotoViewer(item: CameraMediaItem) {
        val repo = repository ?: return
        activePhotoItem = item
        isViewerOpen = true
        binding.photoViewerOverlay.visibility = View.VISIBLE
        binding.photoViewerProgress.visibility = View.VISIBLE
        binding.tvPhotoTitle.text = item.filename
        binding.tvPhotoMeta.text = "${item.width}×${item.height}  •  ${item.sizeLabel}  •  ${item.captureDateFormatted}"
        binding.btnPhotoDownload.isEnabled = true
        binding.tvPhotoDownloadLabel.text = context.getString(R.string.action_download_original)

        // Show cached thumbnail immediately while full-res JPEG / NEF preview loads
        val cachedThumb = thumbCache.get(item.handle)
        binding.zoomablePhotoView.setImageBitmap(cachedThumb)

        viewerLoadJob?.cancel()
        viewerLoadJob = scope.launch {
            try {
                val full = repo.loadFullPhoto(item, maxDimensionPx = 2800)
                if (isViewerOpen && full != null) {
                    binding.zoomablePhotoView.setImageBitmap(full)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                logger.error("Failed loading photo ${item.filename}", e)
            } finally {
                binding.photoViewerProgress.visibility = View.GONE
            }
        }
    }

    private fun downloadOriginalItem(item: CameraMediaItem, isVideoButton: Boolean) {
        val repo = repository ?: return
        if (downloadJob?.isActive == true) return

        val buttonView = if (isVideoButton) binding.btnVideoDownload else binding.btnPhotoDownload
        val labelView = if (isVideoButton) binding.tvVideoDownloadLabel else binding.tvPhotoDownloadLabel

        buttonView.isEnabled = false
        labelView.text = "0% • -- MB/s"

        downloadJob = scope.launch {
            try {
                val result = repo.downloadOriginalMediaToDevice(context, item) { progress ->
                    scope.launch(Dispatchers.Main) {
                        if (isOpen) {
                            labelView.text = "${progress.percent}% • ${progress.speedLabel}"
                        }
                    }
                }
                labelView.text = context.getString(R.string.action_download_saved)
                Toast.makeText(
                    context,
                    context.getString(
                        R.string.toast_saved_original_speed,
                        result.displayName,
                        result.folderLabel,
                        result.averageSpeedLabel
                    ),
                    Toast.LENGTH_LONG
                ).show()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                logger.error("Original download failed (${item.filename})", e)
                labelView.text = context.getString(R.string.action_download_original)
                Toast.makeText(context, "Lỗi tải file gốc: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                buttonView.isEnabled = true
            }
        }
    }

    private fun navigateViewer(delta: Int) {
        val next = activeViewerIndex + delta
        val item = filteredItems.getOrNull(next) ?: return
        activeViewerIndex = next
        if (item.isVideo) {
            closePhotoViewer()
            openVideoPlayer(item)
        } else {
            openPhotoViewer(item)
        }
    }

    private fun closePhotoViewer() {
        viewerLoadJob?.cancel()
        activePhotoItem = null
        isViewerOpen = false
        binding.photoViewerOverlay.visibility = View.GONE
    }

    private fun openVideoPlayer(item: CameraMediaItem) {
        val repo = repository ?: return
        // Pause competing thumbnail/batch PTP calls so ExoPlayer owns full USB-C / Wi-Fi bandwidth!
        pauseBackgroundGalleryLoads()
        releaseVideoPlayer()

        activeVideoItem = item
        activeCachedVideoFile = null
        audioDisabledFallback = false
        isDownloadingVideoCache = false
        lastVideoWidth = 0
        lastVideoHeight = 0
        lastPixelAspectRatio = 1f
        isVideoOpen = true

        binding.videoPlayerOverlay.visibility = View.VISIBLE
        binding.videoLoadingBox.visibility = View.VISIBLE
        binding.tvVideoLoadingText.text = context.getString(R.string.video_opening_stream, item.filename)
        binding.tvVideoTitle.text = item.filename
        binding.tvVideoMeta.text = "${item.badgeLabel}  •  ${item.sizeLabel}  •  ${item.captureDateFormatted}"
        binding.btnVideoDownload.isEnabled = true
        binding.tvVideoDownloadLabel.text = context.getString(R.string.action_download_original)
        binding.tvVideoTime.text = "00:00"
        binding.tvVideoDuration.text = "00:00"
        binding.videoSeekBar.progress = 0
        binding.videoSeekBar.max = 100
        binding.btnVideoPlayPause.setImageResource(R.drawable.ic_pause)
        binding.videoTextureView.setTransform(Matrix())

        prepareAndPlayVideo(repo, item)
    }

    private fun prepareAndPlayVideo(
        repo: PtpMediaRepository,
        item: CameraMediaItem
    ) {
        videoPrepareJob?.cancel()
        videoPrepareJob = scope.launch {
            try {
                val canStream = repo.supportsPartialStreaming(item)
                if (!isVideoOpen) return@launch

                if (canStream) {
                    logger.ptp(
                        "ExoPlayer streaming ${item.filename} (${item.sizeLabel}) via PTP GetPartialObject"
                    )
                    startExoPlayerStreaming(repo, item, disableAudio = false)
                } else {
                    logger.warn(
                        "Camera partial-object probe unavailable for ${item.filename} — caching video locally..."
                    )
                    fallbackDownloadAndPlay(repo, item, disableAudio = false)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                logger.warn("Direct PTP video stream init failed (${e.message}), switching to local cache...")
                fallbackDownloadAndPlay(repo, item, disableAudio = false)
            }
        }
    }

    private fun startExoPlayerStreaming(
        repo: PtpMediaRepository,
        item: CameraMediaItem,
        disableAudio: Boolean
    ) {
        if (!isVideoOpen) return
        releaseVideoPlayer()
        usingStreamingSource = true
        audioDisabledFallback = disableAudio

        val blockCache = repo.createExoVideoBlockCache(item)
        activeVideoBlockCache = blockCache

        val dataSourceFactory = PtpExoDataSource.Factory(blockCache)
        val extractorsFactory = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
        val streamUri = Uri.parse("ptp://nikon/${item.handle}/${Uri.encode(item.filename)}")
        val mediaItem = MediaItem.Builder()
            .setUri(streamUri)
            .build()
        val mediaSource = ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
            .createMediaSource(mediaItem)

        val player = buildConfiguredExoPlayer(repo, item, disableAudio = disableAudio)
        exoPlayer = player
        player.setMediaSource(mediaSource)
        player.prepare()
        player.playWhenReady = true
        startSeekBarUpdater()
    }

    private fun startExoPlayerLocalFile(
        repo: PtpMediaRepository,
        item: CameraMediaItem,
        file: File,
        disableAudio: Boolean
    ) {
        if (!isVideoOpen) return
        releaseVideoPlayer()
        usingStreamingSource = false
        audioDisabledFallback = disableAudio
        activeCachedVideoFile = file

        val extractorsFactory = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
        val mediaSourceFactory = DefaultMediaSourceFactory(context, extractorsFactory)
        val mediaItem = MediaItem.fromUri(Uri.fromFile(file))

        val player = buildConfiguredExoPlayer(repo, item, disableAudio = disableAudio)
        exoPlayer = player
        player.setMediaSource(mediaSourceFactory.createMediaSource(mediaItem))
        player.prepare()
        player.playWhenReady = true
        startSeekBarUpdater()
    }

    private fun buildConfiguredExoPlayer(
        repo: PtpMediaRepository,
        item: CameraMediaItem,
        disableAudio: Boolean
    ): ExoPlayer {
        // Enable decoder fallback so 10-bit HEVC / H.265 / Nikon LPCM MOV files decode reliably
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)

        val trackSelector = DefaultTrackSelector(context).apply {
            if (disableAudio) {
                parameters = buildUponParameters()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .build()
            }
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 2500,
                /* maxBufferMs = */ 10000,
                /* bufferForPlaybackMs = */ 500,
                /* bufferForPlaybackAfterRebufferMs = */ 1200
            )
            .build()

        return ExoPlayer.Builder(context, renderersFactory)
            .setTrackSelector(trackSelector)
            .setLoadControl(loadControl)
            .build()
            .apply {
                setVideoTextureView(binding.videoTextureView)
                addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (videoSize.width > 0 && videoSize.height > 0) {
                            lastVideoWidth = videoSize.width
                            lastVideoHeight = videoSize.height
                            lastPixelAspectRatio = videoSize.pixelWidthHeightRatio
                            applyVideoAspectTransform(
                                binding.videoTextureView,
                                videoSize.width,
                                videoSize.height,
                                videoSize.pixelWidthHeightRatio
                            )
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (!isVideoOpen) return
                        when (playbackState) {
                            Player.STATE_BUFFERING -> {
                                if (!isDownloadingVideoCache) {
                                    binding.videoLoadingBox.visibility = View.VISIBLE
                                    binding.tvVideoLoadingText.text = "Đang tải đệm ${item.filename}..."
                                }
                            }

                            Player.STATE_READY -> {
                                binding.videoLoadingBox.visibility = View.GONE
                                val dur = duration
                                if (dur > 0L && dur != C.TIME_UNSET) {
                                    binding.videoSeekBar.max = dur.toInt()
                                    binding.tvVideoDuration.text = formatTimeMs(dur)
                                }
                            }

                            Player.STATE_ENDED -> {
                                binding.videoLoadingBox.visibility = View.GONE
                                binding.btnVideoPlayPause.setImageResource(R.drawable.ic_play)
                            }

                            Player.STATE_IDLE -> Unit
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (!isVideoOpen) return
                        binding.btnVideoPlayPause.setImageResource(
                            if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                        )
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (!isVideoOpen) return
                        handleExoPlayerError(repo, item, error)
                    }
                })
            }
    }

    private fun handleExoPlayerError(
        repo: PtpMediaRepository,
        item: CameraMediaItem,
        error: PlaybackException
    ) {
        val codeName = error.errorCodeName
        logger.error(
            "ExoPlayer error ($codeName / ${error.errorCode}) on ${item.filename}: " +
                "${error.message} | cause=${error.cause?.javaClass?.simpleName}: ${error.cause?.message}"
        )

        val isAudioError = error.errorCode in setOf(
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED
        ) || error.cause?.message?.contains("audio", ignoreCase = true) == true

        // Tier 1: If direct PTP streaming had an IO / container parsing failure, download to cache & replay in ExoPlayer
        if (usingStreamingSource && !isAudioError) {
            logger.warn("Streaming error ($codeName) — switching ${item.filename} to cached local ExoPlayer...")
            binding.videoPlayerOverlay.post {
                if (isVideoOpen) {
                    fallbackDownloadAndPlay(repo, item, disableAudio = audioDisabledFallback)
                }
            }
            return
        }

        // Tier 2: If an exotic audio track failed to decode, retry video-only so the user still watches smoothly
        if (!audioDisabledFallback && (isAudioError || error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)) {
            logger.warn("Retrying ${item.filename} with audio track disabled...")
            Toast.makeText(
                context,
                "Đang phát lại video (bỏ qua kênh âm thanh không tương thích)",
                Toast.LENGTH_SHORT
            ).show()
            val cachedFile = activeCachedVideoFile
            binding.videoPlayerOverlay.post {
                if (isVideoOpen) {
                    if (cachedFile != null && cachedFile.exists()) {
                        startExoPlayerLocalFile(repo, item, cachedFile, disableAudio = true)
                    } else {
                        startExoPlayerStreaming(repo, item, disableAudio = true)
                    }
                }
            }
            return
        }

        // Tier 3: Show clear diagnostic message; user can still tap "TẢI GỐC" to save to phone
        binding.videoLoadingBox.visibility = View.VISIBLE
        binding.tvVideoLoadingText.text =
            "Không thể phát ${item.filename} ($codeName).\nBấm TẢI GỐC ở góc trên để lưu về điện thoại xem."
    }

    private fun fallbackDownloadAndPlay(
        repo: PtpMediaRepository,
        item: CameraMediaItem,
        disableAudio: Boolean
    ) {
        videoPrepareJob?.cancel()
        videoPrepareJob = scope.launch {
            try {
                releaseVideoPlayer()
                isDownloadingVideoCache = true
                binding.videoLoadingBox.visibility = View.VISIBLE
                binding.tvVideoLoadingText.text = "Đang tải đệm ${item.filename} (0%)..."

                val file = repo.downloadVideoToCache(context, item) { progress ->
                    scope.launch(Dispatchers.Main) {
                        if (isVideoOpen) {
                            binding.tvVideoLoadingText.text =
                                "Đang tải đệm ${item.filename} (${progress.percent}% • ${progress.speedLabel})..."
                        }
                    }
                }
                isDownloadingVideoCache = false
                if (!isVideoOpen) return@launch

                logger.ptp("Cached ${item.filename} (${file.length() / 1024} KB) — starting local ExoPlayer")
                startExoPlayerLocalFile(repo, item, file, disableAudio = disableAudio)
            } catch (ce: CancellationException) {
                isDownloadingVideoCache = false
                throw ce
            } catch (e: Throwable) {
                isDownloadingVideoCache = false
                logger.error("Video cache fallback failed", e)
                if (isVideoOpen) {
                    binding.videoLoadingBox.visibility = View.VISIBLE
                    binding.tvVideoLoadingText.text = "Không thể tải video: ${e.message}"
                }
            }
        }
    }

    private fun startSeekBarUpdater() {
        videoSeekTickJob?.cancel()
        videoSeekTickJob = scope.launch {
            while (isActive && isVideoOpen) {
                val player = exoPlayer
                if (player != null && !userSeeking) {
                    val dur = player.duration
                    if (dur > 0L && dur != C.TIME_UNSET) {
                        binding.videoSeekBar.max = dur.toInt()
                        binding.tvVideoDuration.text = formatTimeMs(dur)
                    }
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    binding.videoSeekBar.progress = pos.toInt()
                    binding.tvVideoTime.text = formatTimeMs(pos)
                }
                delay(200L)
            }
        }
    }

    private fun toggleVideoPlayPause() {
        val player = exoPlayer ?: return
        if (player.playbackState == Player.STATE_ENDED) {
            player.seekTo(0L)
            player.play()
        } else if (player.isPlaying) {
            player.pause()
        } else {
            player.play()
        }
    }

    private fun closeVideoPlayer() {
        val wasOpen = isVideoOpen
        isVideoOpen = false
        isDownloadingVideoCache = false
        videoPrepareJob?.cancel()
        videoPrepareJob = null
        videoSeekTickJob?.cancel()
        videoSeekTickJob = null
        releaseVideoPlayer()
        activeVideoItem = null
        activeCachedVideoFile = null
        binding.videoPlayerOverlay.visibility = View.GONE
        binding.videoLoadingBox.visibility = View.GONE

        if (wasOpen && isOpen) {
            adapter.notifyDataSetChanged()
            loadNextBatchIfNeeded()
        }
    }

    private fun releaseVideoPlayer() {
        activeVideoBlockCache?.release()
        activeVideoBlockCache = null
        runCatching { exoPlayer?.clearVideoTextureView(binding.videoTextureView) }
        runCatching { exoPlayer?.release() }
        exoPlayer = null
    }

    private fun applyVideoAspectTransform(
        textureView: TextureView,
        videoWidth: Int,
        videoHeight: Int,
        pixelWidthHeightRatio: Float
    ) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        val viewW = textureView.width.toFloat()
        val viewH = textureView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return

        val effectiveWidth = videoWidth.toFloat() * pixelWidthHeightRatio.coerceAtLeast(0.1f)
        val videoAspect = effectiveWidth / videoHeight.toFloat()
        val viewAspect = viewW / viewH
        val scaleX: Float
        val scaleY: Float
        if (videoAspect > viewAspect) {
            scaleX = 1f
            scaleY = viewAspect / videoAspect
        } else {
            scaleX = videoAspect / viewAspect
            scaleY = 1f
        }
        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewW * 0.5f, viewH * 0.5f)
        textureView.setTransform(matrix)
    }

    private fun formatTimeMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return "%02d:%02d".format(mins, secs)
    }

    private inner class MediaThumbAdapter : BaseAdapter() {
        override fun getCount(): Int = filteredItems.size
        override fun getItem(position: Int): CameraMediaItem = filteredItems[position]
        override fun getItemId(position: Int): Long = filteredItems[position].handle.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(context)
                .inflate(R.layout.item_media_thumb, parent, false)
            val item = filteredItems[position]

            val ivThumb = view.findViewById<ImageView>(R.id.ivMediaThumb)
            val ivPlayBadge = view.findViewById<ImageView>(R.id.ivVideoPlayBadge)
            val tvBadge = view.findViewById<TextView>(R.id.tvMediaBadge)
            val tvName = view.findViewById<TextView>(R.id.tvMediaName)
            val tvSize = view.findViewById<TextView>(R.id.tvMediaSize)

            tvBadge.text = item.badgeLabel
            tvName.text = item.filename
            tvSize.text = item.sizeLabel
            ivPlayBadge.visibility = if (item.isVideo) View.VISIBLE else View.GONE

            val cached = thumbCache.get(item.handle)
            if (cached != null) {
                ivThumb.setImageBitmap(cached)
            } else {
                ivThumb.setImageDrawable(null)
                requestThumbnail(item.handle)
            }
            return view
        }
    }

    companion object {
        private const val BATCH_SIZE = 24
    }
}
