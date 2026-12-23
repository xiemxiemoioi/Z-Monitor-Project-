package com.example

import com.example.ble.NikonBleController
import com.example.ptp.DownloadProgress
import com.example.ptp.NikonLiveViewHeader
import com.example.ptp.NikonPtpController
import com.example.ptp.PtpConstants
import com.example.ptp.PtpIpTransport
import com.example.ptp.PtpTransport
import com.example.ptp.PtpVideoBlockCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PtpProtocolUnitTest {

    @Test
    fun `12-byte PTP header encodes and decodes in Little Endian`() {
        val buf = ByteArray(16)
        PtpTransport.writeHeader(
            buf = buf,
            length = 16,
            type = PtpConstants.CONTAINER_COMMAND,
            code = PtpConstants.OP_OPEN_SESSION,
            transactionId = 0x01020304
        )
        PtpTransport.putUInt32LE(buf, 12, 1)

        assertEquals(16L, PtpTransport.getUInt32LE(buf, 0))
        assertEquals(PtpConstants.CONTAINER_COMMAND, PtpTransport.getUInt16LE(buf, 4))
        assertEquals(PtpConstants.OP_OPEN_SESSION, PtpTransport.getUInt16LE(buf, 6))
        assertEquals(0x01020304L, PtpTransport.getUInt32LE(buf, 8))
        assertEquals(1L, PtpTransport.getUInt32LE(buf, 12))
    }

    @Test
    fun `findJpegBounds strips 384-byte Nikon Z header and ignores false SOI without marker`() {
        val headerSize = 384
        val jpegSize = 2048
        val payload = ByteArray(headerSize + jpegSize + 8)

        payload[40] = 0xFF.toByte()
        payload[41] = 0xD8.toByte()
        payload[42] = 0x00.toByte()

        payload[headerSize] = 0xFF.toByte()
        payload[headerSize + 1] = 0xD8.toByte()
        payload[headerSize + 2] = 0xFF.toByte()
        payload[headerSize + 3] = 0xE0.toByte()

        payload[headerSize + jpegSize - 2] = 0xFF.toByte()
        payload[headerSize + jpegSize - 1] = 0xD9.toByte()

        val bounds = NikonPtpController.findJpegBounds(payload, payload.size)
        assertNotNull(bounds)
        assertEquals(headerSize, bounds!!.first)
        assertEquals(jpegSize, bounds.second)
    }

    @Test
    fun `findJpegBounds returns null when markers missing`() {
        val garbage = ByteArray(256) { 0x12 }
        assertNull(NikonPtpController.findJpegBounds(garbage, garbage.size))
    }

    @Test
    fun `NikonLiveViewHeader parses primary AF, Face and nested Eye boxes accurately`() {
        val header = ByteArray(384)
        fun putU16BE(off: Int, value: Int) {
            header[off] = ((value ushr 8) and 0xFF).toByte()
            header[off + 1] = (value and 0xFF).toByte()
        }
        // JPEG 1024x680, whole grid 1024x680, display 1024x680 center 512x340
        putU16BE(0, 1024); putU16BE(2, 680)
        putU16BE(4, 1024); putU16BE(6, 680)
        putU16BE(8, 1024); putU16BE(10, 680)
        putU16BE(12, 512); putU16BE(14, 340)
        // Primary AF box at center (512, 340), size 80x80
        putU16BE(16, 80); putU16BE(18, 80); putU16BE(20, 512); putU16BE(22, 340)
        // In-focus status = 2, movie recording = 1
        header[29] = 2
        header[46] = 1
        // 2 detected targets (Face + nested Eye), selected = 1
        header[52] = 2
        header[53] = 1
        // Target 1: Face box 200x200 at (500, 300)
        putU16BE(64, 200); putU16BE(66, 200); putU16BE(68, 500); putU16BE(70, 300)
        // Target 2: Nested Eye box 32x32 at (470, 280)
        putU16BE(72, 32); putU16BE(74, 32); putU16BE(76, 470); putU16BE(78, 280)

        val parsed = NikonLiveViewHeader.parse(header, 384)
        assertNotNull(parsed)
        assertEquals(NikonLiveViewHeader.FocusState.IN_FOCUS, parsed!!.focusState)
        assertTrue(parsed.isMovieRecording)
        assertNotNull(parsed.primaryAfBox)
        assertEquals(2, parsed.subjectBoxes.size)
        assertEquals(NikonLiveViewHeader.BoxKind.SUBJECT, parsed.subjectBoxes[0].kind)
        assertEquals(NikonLiveViewHeader.BoxKind.EYE, parsed.subjectBoxes[1].kind)
    }

    @Test
    fun `Nikon shutter, aperture, and EV formatters match camera screen values`() {
        assertEquals("1/250", PtpConstants.formatShutterSpeedNikon(0x0001_00FAL))
        assertEquals("2\"", PtpConstants.formatShutterSpeedNikon(0x0014_000AL))
        assertEquals("BULB", PtpConstants.formatShutterSpeedNikon(0xFFFFFFFFL))
        assertEquals("F2.8", PtpConstants.formatAperture(280))
        assertEquals("F4", PtpConstants.formatAperture(400))
        assertEquals("+0.7", PtpConstants.formatEvBias(667))
        assertEquals("-1.0", PtpConstants.formatEvBias(-1000))
    }

    @Test
    fun `PTPIP Init_Command_Request and Init_Event_Request follow CIPA DC-X005 framing`() {
        val guid = ByteArray(16) { (it + 1).toByte() }
        val cmdPkt = PtpIpTransport.buildInitCommandRequest(guid, "ZMonitor")

        // 8B header + 16B GUID + (8+1)*2 UTF-16LE name + 4B version = 46 bytes
        assertEquals(46, cmdPkt.size)
        assertEquals(46L, PtpTransport.getUInt32LE(cmdPkt, 0))
        assertEquals(PtpConstants.PTPIP_INIT_COMMAND_REQUEST.toLong(), PtpTransport.getUInt32LE(cmdPkt, 4))
        assertEquals(1.toByte(), cmdPkt[8])
        assertEquals(16.toByte(), cmdPkt[23])
        // First UTF-16LE char 'Z' (0x005A), null terminator at offset 40, protocol version at offset 42
        assertEquals('Z'.code, PtpTransport.getUInt16LE(cmdPkt, 24))
        assertEquals(0, PtpTransport.getUInt16LE(cmdPkt, 40))
        assertEquals(PtpConstants.PTPIP_PROTOCOL_VERSION.toLong(), PtpTransport.getUInt32LE(cmdPkt, 42))

        val evPkt = PtpIpTransport.buildInitEventRequest(0x11223344)
        assertEquals(12, evPkt.size)
        assertEquals(12L, PtpTransport.getUInt32LE(evPkt, 0))
        assertEquals(PtpConstants.PTPIP_INIT_EVENT_REQUEST.toLong(), PtpTransport.getUInt32LE(evPkt, 4))
        assertEquals(0x11223344L, PtpTransport.getUInt32LE(evPkt, 8))

        val scratch = ByteArray(64)
        val cmdLen = PtpIpTransport.writeCmdRequestPacket(
            dest = scratch,
            dataPhaseInfo = 1,
            opCode = PtpConstants.OP_NIKON_GET_LIVE_VIEW_IMAGE,
            txId = 42,
            params = intArrayOf(0x0000D1AC)
        )
        assertEquals(22, cmdLen)
        assertEquals(22L, PtpTransport.getUInt32LE(scratch, 0))
        assertEquals(PtpConstants.PTPIP_CMD_REQUEST.toLong(), PtpTransport.getUInt32LE(scratch, 4))
        assertEquals(1L, PtpTransport.getUInt32LE(scratch, 8))
        assertEquals(PtpConstants.OP_NIKON_GET_LIVE_VIEW_IMAGE, PtpTransport.getUInt16LE(scratch, 12))
        assertEquals(42L, PtpTransport.getUInt32LE(scratch, 14))
        assertEquals(0x0000D1ACL, PtpTransport.getUInt32LE(scratch, 18))
    }

    @Test
    fun `DownloadProgress formats MB per sec and KB per sec accurately`() {
        assertEquals("-- MB/s", DownloadProgress.formatSpeed(0.0))
        assertEquals("64 KB/s", DownloadProgress.formatSpeed(64.0 * 1024.0))
        assertEquals("12.5 MB/s", DownloadProgress.formatSpeed(12.5 * 1024.0 * 1024.0))
        val p = DownloadProgress(
            percent = 50,
            bytesTransferred = 5L * 1024 * 1024,
            totalBytes = 10L * 1024 * 1024,
            bytesPerSecond = 8.4 * 1024.0 * 1024.0
        )
        assertEquals("8.4 MB/s", p.speedLabel)
    }

    @Test
    fun `Nikon BLE camera name filter and ChangeAfArea opcode match Nikon Z50 II`() {
        assertTrue(NikonBleController.looksLikeNikonName("Z50_2_123456"))
        assertTrue(NikonBleController.looksLikeNikonName("NIKON Z 50 II"))
        assertTrue(NikonBleController.looksLikeNikonName("Zf_998877"))
        assertFalse(NikonBleController.looksLikeNikonName("Galaxy Watch"))
        assertFalse(NikonBleController.looksLikeNikonName(""))
        assertEquals(0x9205, PtpConstants.OP_NIKON_CHANGE_AF_AREA)
        assertEquals(0x9206, PtpConstants.OP_NIKON_AF_DRIVE_CANCEL)
    }

    @Test
    fun `NikonLiveViewHeader maps normalized taps across full and zoomed display windows and detects LE headers`() {
        val header = ByteArray(384)
        fun putU16LE(off: Int, value: Int) {
            header[off] = (value and 0xFF).toByte()
            header[off + 1] = ((value ushr 8) and 0xFF).toByte()
        }
        // Little-Endian header: JPEG 1024x680, Whole 5568x3712, Zoomed Display 2784x1856 centered at (3000, 2000)
        putU16LE(0, 1024); putU16LE(2, 680)
        putU16LE(4, 5568); putU16LE(6, 3712)
        putU16LE(8, 2784); putU16LE(10, 1856)
        putU16LE(12, 3000); putU16LE(14, 2000)
        putU16LE(16, 200); putU16LE(18, 200); putU16LE(20, 3000); putU16LE(22, 2000)

        val parsed = NikonLiveViewHeader.parse(header, 384, actualJpegW = 1024, actualJpegH = 680)
        assertNotNull(parsed)
        assertEquals(1024, parsed!!.jpegWidth)
        assertEquals(680, parsed.jpegHeight)
        assertEquals(5568, parsed.wholeWidth)
        assertEquals(3712, parsed.wholeHeight)
        // Center tap (0.5, 0.5) should map right onto displayCenter (3000, 2000) in whole-space
        assertEquals(3000 to 2000, parsed.mapNormToWhole(0.5f, 0.5f))
        // Top-left quadrant tap (0.25, 0.25) in zoomed window: viewLeft=1608, viewTop=1072
        assertEquals(2304 to 1536, parsed.mapNormToWhole(0.25f, 0.25f))
        // JPEG-space mapping
        assertEquals(512 to 340, parsed.mapNormToJpeg(0.5f, 0.5f))
    }

    @Test
    fun `PtpVideoBlockCache resolves aligned 32-bit and 64-bit video byte slices accurately`() {
        val blockSize = PtpVideoBlockCache.USB_BLOCK_SIZE // 256 KB
        val fileSize = 5_000_000_000L // ~5 GB 4K Nikon Z50 II MOV clip (> 4 GB)

        // Start of file (ftyp atom)
        val head = PtpVideoBlockCache.resolveBlockSlice(0L, 64, fileSize, blockSize)
        assertEquals(Triple(0L, 0, 64), head)

        // Read crossing a 256 KB block boundary must clamp to end of current block
        val cross = PtpVideoBlockCache.resolveBlockSlice(blockSize - 100L, 4096, fileSize, blockSize)
        assertEquals(Triple(0L, blockSize - 100, 100), cross)

        // End-of-file moov atom beyond 4 GB boundary
        val tailPos = fileSize - 512L
        val tail = PtpVideoBlockCache.resolveBlockSlice(tailPos, 4096, fileSize, blockSize)
        assertNotNull(tail)
        assertEquals(tailPos / blockSize, tail!!.first)
        assertEquals((tailPos % blockSize).toInt(), tail.second)
        assertEquals(512, tail.third)

        // Past EOF returns null
        assertNull(PtpVideoBlockCache.resolveBlockSlice(fileSize, 64, fileSize, blockSize))

        // Verify MTP 64-bit opcodes and block size defaults
        assertEquals(0x95C1, PtpConstants.OP_MTP_GET_PARTIAL_OBJECT_64)
        assertEquals(0x9803, PtpConstants.OP_MTP_GET_OBJECT_PROP_VALUE)
        assertEquals(PtpVideoBlockCache.WIFI_BLOCK_SIZE, PtpVideoBlockCache.defaultBlockSize(isWifi = true))
        assertEquals(PtpVideoBlockCache.USB_BLOCK_SIZE, PtpVideoBlockCache.defaultBlockSize(isWifi = false))
    }
}

