package com.example.ptp

/**
 * Parsed real-time metadata from a Nikon Z-series `GetLiveViewImage (0x9203)` binary header.
 * Supports both 384-byte (EXPEED 6 / Z50 / Z6 / Z7) and 1024-byte (EXPEED 7 / Z50 II / Z8 / Z9) layouts.
 *
 * All coordinates in [AfBox] are normalized to `[0.0f .. 1.0f]` of the rendered Live View image
 * so [com.example.ui.CameraOverlayView] can project them pixel-accurately onto the OpenGL quad.
 */
data class NikonLiveViewHeader(
    val headerSize: Int,
    val jpegWidth: Int,
    val jpegHeight: Int,
    val wholeWidth: Int,
    val wholeHeight: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val displayCenterX: Int,
    val displayCenterY: Int,
    val primaryAfBox: AfBox?,
    val subjectBoxes: List<AfBox>,
    val focusState: FocusState,
    val isMovieRecording: Boolean,
    val movieCountdownSec: Int,
    val exposureLevelSteps: Int?, // in 1/6 EV steps (-18..+18 -> -3.0..+3.0 EV)
    val headerShutterText: String?,
    val headerApertureText: String?,
    val rotation: Int
) {
    enum class FocusState {
        IDLE,       // No active AF lock
        SEARCHING,  // Driving AF (red/white)
        IN_FOCUS    // Locked focus (green)
    }

    enum class BoxKind {
        PRIMARY_AF, // Active single-point / wide-area / tracking AF box
        SUBJECT,    // Detected Face / Head / Animal / Vehicle subject
        EYE         // Detected Eye (nested or pinpoint eye lock)
    }

    data class AfBox(
        val leftNorm: Float,
        val topNorm: Float,
        val rightNorm: Float,
        val bottomNorm: Float,
        val kind: BoxKind,
        val isSelected: Boolean
    ) {
        val centerXNorm: Float get() = (leftNorm + rightNorm) * 0.5f
        val centerYNorm: Float get() = (topNorm + bottomNorm) * 0.5f
        val widthNorm: Float get() = (rightNorm - leftNorm).coerceAtLeast(0f)
        val heightNorm: Float get() = (bottomNorm - topNorm).coerceAtLeast(0f)
    }

    fun mapNormToWhole(normX: Float, normY: Float): Pair<Int, Int> {
        val nx = normX.coerceIn(0.01f, 0.99f)
        val ny = normY.coerceIn(0.01f, 0.99f)
        val viewLeft = (displayCenterX - displayWidth * 0.5f).coerceAtLeast(0f)
        val viewTop = (displayCenterY - displayHeight * 0.5f).coerceAtLeast(0f)
        val x = (viewLeft + nx * displayWidth).toInt().coerceIn(8, (wholeWidth - 8).coerceAtLeast(8))
        val y = (viewTop + ny * displayHeight).toInt().coerceIn(8, (wholeHeight - 8).coerceAtLeast(8))
        return x to y
    }

    fun mapNormToJpeg(normX: Float, normY: Float, fallbackW: Int = 1024, fallbackH: Int = 680): Pair<Int, Int> {
        val nx = normX.coerceIn(0.01f, 0.99f)
        val ny = normY.coerceIn(0.01f, 0.99f)
        val jw = if (jpegWidth in 160..4096) jpegWidth else fallbackW.coerceAtLeast(320)
        val jh = if (jpegHeight in 120..3072) jpegHeight else fallbackH.coerceAtLeast(240)
        val x = (nx * jw).toInt().coerceIn(8, (jw - 8).coerceAtLeast(8))
        val y = (ny * jh).toInt().coerceIn(8, (jh - 8).coerceAtLeast(8))
        return x to y
    }

    fun summaryString(): String {
        val afStr = primaryAfBox?.let {
            "AF(${"%.2f".format(it.centerXNorm)},${"%.2f".format(it.centerYNorm)} " +
                "${"%.2f".format(it.widthNorm)}x${"%.2f".format(it.heightNorm)})"
        } ?: "AF(none)"
        return "Hdr=${headerSize}B jpeg=${jpegWidth}x${jpegHeight} grid=${wholeWidth}x${wholeHeight} " +
            "disp=${displayWidth}x${displayHeight}@(${displayCenterX},${displayCenterY}) " +
            "$afStr subj=${subjectBoxes.size} focus=$focusState rec=$isMovieRecording"
    }

    companion object {
        /**
         * Parses Nikon's Live View binary header sitting at `data[0 until headerSize]`.
         * Automatically validates endianness against [actualJpegW]/[actualJpegH] when available
         * (Nikon Z bodies standardly use Big-Endian, with Little-Endian fallback if matched).
         * Returns null only if `headerSize < 64`.
         */
        fun parse(
            data: ByteArray,
            headerSize: Int,
            actualJpegW: Int = 0,
            actualJpegH: Int = 0
        ): NikonLiveViewHeader? {
            if (headerSize < 64 || data.size < headerSize) return null

            val beJpegW = u16BE(data, 0)
            val beJpegH = u16BE(data, 2)
            val leJpegW = u16LE(data, 0)
            val leJpegH = u16LE(data, 2)

            // Detect endianness: default Big-Endian (standard Nikon MTP LV header), switch to LE only if LE matches actual JPEG dims
            val useLittleEndian = if (actualJpegW > 0 && actualJpegH > 0) {
                val beMatches = kotlin.math.abs(beJpegW - actualJpegW) <= 16 && kotlin.math.abs(beJpegH - actualJpegH) <= 16
                val leMatches = kotlin.math.abs(leJpegW - actualJpegW) <= 16 && kotlin.math.abs(leJpegH - actualJpegH) <= 16
                !beMatches && leMatches
            } else {
                val bePlausible = beJpegW in 160..4096 && beJpegH in 120..3072
                val lePlausible = leJpegW in 160..4096 && leJpegH in 120..3072
                !bePlausible && lePlausible
            }

            fun readU16(off: Int): Int = if (useLittleEndian) u16LE(data, off) else u16BE(data, off)
            fun readU32(off: Int): Long = if (useLittleEndian) u32LE(data, off) else u32BE(data, off)

            val rawJpegW = readU16(0)
            val rawJpegH = readU16(2)
            val jpegW = if (rawJpegW in 160..4096) rawJpegW else actualJpegW.coerceAtLeast(640)
            val jpegH = if (rawJpegH in 120..3072) rawJpegH else actualJpegH.coerceAtLeast(424)

            val rawWholeW = readU16(4)
            val rawWholeH = readU16(6)
            val jpegAspect = jpegW.toFloat() / jpegH.toFloat().coerceAtLeast(1f)
            val wholePlausible = rawWholeW in 160..12000 && rawWholeH in 120..8000 &&
                kotlin.math.abs((rawWholeW.toFloat() / rawWholeH.toFloat()) - jpegAspect) < 0.65f
            val wholeW = if (wholePlausible) rawWholeW else jpegW.coerceAtLeast(640)
            val wholeH = if (wholePlausible) rawWholeH else jpegH.coerceAtLeast(424)

            val rawDispW = readU16(8)
            val rawDispH = readU16(10)
            val dispW = if (rawDispW in 64..wholeW) rawDispW else wholeW
            val dispH = if (rawDispH in 64..wholeH) rawDispH else wholeH
            val rawDispCx = readU16(12)
            val rawDispCy = readU16(14)
            val dispCx = if (rawDispCx in 1..wholeW) rawDispCx else wholeW / 2
            val dispCy = if (rawDispCy in 1..wholeH) rawDispCy else wholeH / 2

            // Visible viewport in camera coordinate space (handles 1x full view & magnified LV zoom)
            val viewLeft = (dispCx - dispW * 0.5f).coerceAtLeast(0f)
            val viewTop = (dispCy - dispH * 0.5f).coerceAtLeast(0f)
            val viewW = dispW.toFloat().coerceAtLeast(1f)
            val viewH = dispH.toFloat().coerceAtLeast(1f)

            fun toNormBox(w: Int, h: Int, cx: Int, cy: Int, kind: BoxKind, selected: Boolean): AfBox? {
                if (w < 4 || h < 4 || w > wholeW || h > wholeH) return null
                if (cx <= 0 || cy <= 0 || cx >= wholeW || cy >= wholeH) return null
                val l = ((cx - w * 0.5f) - viewLeft) / viewW
                val t = ((cy - h * 0.5f) - viewTop) / viewH
                val r = ((cx + w * 0.5f) - viewLeft) / viewW
                val b = ((cy + h * 0.5f) - viewTop) / viewH
                // Reject boxes completely outside the visible display window
                if (r <= 0f || b <= 0f || l >= 1f || t >= 1f) return null
                return AfBox(
                    leftNorm = l.coerceIn(0f, 1f),
                    topNorm = t.coerceIn(0f, 1f),
                    rightNorm = r.coerceIn(0f, 1f),
                    bottomNorm = b.coerceIn(0f, 1f),
                    kind = kind,
                    isSelected = selected
                )
            }

            // Primary AF rectangle (offsets 16..23)
            val afW = readU16(16)
            val afH = readU16(18)
            val afCx = readU16(20)
            val afCy = readU16(22)
            val primaryAf = toNormBox(afW, afH, afCx, afCy, BoxKind.PRIMARY_AF, selected = true)

            val rotation = data[28].toInt() and 0xFF
            val driveStatus = data[29].toInt() and 0xFF
            val focusByte44 = data[44].toInt() and 0xFF
            val focusState = when {
                driveStatus == 2 || focusByte44 == 2 -> FocusState.IN_FOCUS
                driveStatus == 1 || focusByte44 == 1 -> FocusState.SEARCHING
                else -> FocusState.IDLE
            }

            val movieCountdown = readU32(32).toInt().coerceAtLeast(0)

            // Exposure values mirrored in header (fallback/fast update alongside exact PTP props)
            val shutterNum = readU16(36)
            val shutterDen = readU16(38)
            val headerShutter = if (shutterNum in 1..60000 && shutterDen in 1..60000) {
                PtpConstants.formatShutterFraction(shutterNum, shutterDen)
            } else {
                null
            }
            val rawAperture = readU16(40)
            val headerAperture = if (rawAperture in 95..6400) {
                PtpConstants.formatAperture(rawAperture)
            } else {
                null
            }

            val movieRecFlag = (data[46].toInt() and 0xFF) == 1
            val rawExpLevel = data[50].toInt() // signed Int8
            val expLevelSteps = if (rawExpLevel in -30..30) rawExpLevel else null

            // Multi-target Face / Eye / Subject / Animal Detection table
            val detectedCount = (data[52].toInt() and 0xFF).coerceAtMost(35)
            val selectedIdx = (data[53].toInt() and 0xFF) // 1-based on Nikon Z (0 = none)

            val rawSubjects = mutableListOf<AfBox>()
            if (detectedCount > 0) {
                // Pass 1: Standard Nikon Z 8-byte AF/Face/Subject array starting at offset 64
                extractBoxesAtOffset(
                    data = data,
                    headerSize = headerSize,
                    baseOffset = 64,
                    stride = 8,
                    count = detectedCount,
                    selectedOneBased = selectedIdx,
                    useLittleEndian = useLittleEndian,
                    toNormBox = ::toNormBox,
                    out = rawSubjects
                )

                // Pass 2: Extended EXPEED 7 (1024-byte header) fallback offsets if offset 64 had no valid rects
                if (rawSubjects.isEmpty() && headerSize >= 512) {
                    val candidateOffsets = intArrayOf(128, 384, 448)
                    for (cand in candidateOffsets) {
                        extractBoxesAtOffset(
                            data = data,
                            headerSize = headerSize,
                            baseOffset = cand,
                            stride = 8,
                            count = detectedCount,
                            selectedOneBased = selectedIdx,
                            useLittleEndian = useLittleEndian,
                            toNormBox = ::toNormBox,
                            out = rawSubjects
                        )
                        if (rawSubjects.isNotEmpty()) break
                    }
                }
            }

            // Classify nested smaller boxes inside a face/body box as Eye detection locks
            val classifiedSubjects = classifyEyesAndSubjects(rawSubjects)

            return NikonLiveViewHeader(
                headerSize = headerSize,
                jpegWidth = jpegW,
                jpegHeight = jpegH,
                wholeWidth = wholeW,
                wholeHeight = wholeH,
                displayWidth = dispW,
                displayHeight = dispH,
                displayCenterX = dispCx,
                displayCenterY = dispCy,
                primaryAfBox = primaryAf,
                subjectBoxes = classifiedSubjects,
                focusState = focusState,
                isMovieRecording = movieRecFlag,
                movieCountdownSec = movieCountdown,
                exposureLevelSteps = expLevelSteps,
                headerShutterText = headerShutter,
                headerApertureText = headerAperture,
                rotation = rotation
            )
        }

        fun formatHexPrefix(data: ByteArray, length: Int = 24): String {
            val n = length.coerceAtMost(data.size)
            val sb = StringBuilder(n * 3)
            for (i in 0 until n) {
                if (i > 0) sb.append(' ')
                sb.append("%02X".format(data[i].toInt() and 0xFF))
            }
            return sb.toString()
        }

        private fun extractBoxesAtOffset(
            data: ByteArray,
            headerSize: Int,
            baseOffset: Int,
            stride: Int,
            count: Int,
            selectedOneBased: Int,
            useLittleEndian: Boolean,
            toNormBox: (Int, Int, Int, Int, BoxKind, Boolean) -> AfBox?,
            out: MutableList<AfBox>
        ) {
            for (i in 0 until count) {
                val off = baseOffset + i * stride
                if (off + 8 > headerSize) break
                val w = if (useLittleEndian) u16LE(data, off) else u16BE(data, off)
                val h = if (useLittleEndian) u16LE(data, off + 2) else u16BE(data, off + 2)
                val cx = if (useLittleEndian) u16LE(data, off + 4) else u16BE(data, off + 4)
                val cy = if (useLittleEndian) u16LE(data, off + 6) else u16BE(data, off + 6)
                if (w == 0 && h == 0) continue
                val isSelected = (selectedOneBased == 0 && i == 0) || (selectedOneBased == i + 1)
                val box = toNormBox(w, h, cx, cy, BoxKind.SUBJECT, isSelected)
                if (box != null) {
                    out.add(box)
                }
            }
        }

        private fun classifyEyesAndSubjects(boxes: List<AfBox>): List<AfBox> {
            if (boxes.size <= 1) return boxes
            return boxes.mapIndexed { idx, box ->
                val area = box.widthNorm * box.heightNorm
                val nestedInsideLarger = boxes.anyIndexed { otherIdx, other ->
                    otherIdx != idx &&
                        box.centerXNorm in other.leftNorm..other.rightNorm &&
                        box.centerYNorm in other.topNorm..other.bottomNorm &&
                        area < (other.widthNorm * other.heightNorm) * 0.25f
                }
                if (nestedInsideLarger) box.copy(kind = BoxKind.EYE) else box
            }
        }

        private inline fun <T> List<T>.anyIndexed(predicate: (Int, T) -> Boolean): Boolean {
            for (i in indices) {
                if (predicate(i, this[i])) return true
            }
            return false
        }

        fun u16BE(buf: ByteArray, offset: Int): Int {
            return ((buf[offset].toInt() and 0xFF) shl 8) or
                (buf[offset + 1].toInt() and 0xFF)
        }

        fun u16LE(buf: ByteArray, offset: Int): Int {
            return (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8)
        }

        fun u32BE(buf: ByteArray, offset: Int): Long {
            return ((buf[offset].toLong() and 0xFFL) shl 24) or
                ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
                ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
                (buf[offset + 3].toLong() and 0xFFL)
        }

        fun u32LE(buf: ByteArray, offset: Int): Long {
            return (buf[offset].toLong() and 0xFFL) or
                ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
                ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
                ((buf[offset + 3].toLong() and 0xFFL) shl 24)
        }
    }
}
