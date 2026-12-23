package com.example.ptp

import android.hardware.usb.UsbConstants

/**
 * ISO 15740 PTP and Nikon Z-series (EXPEED 6/7 — Z50 II, Z5 II, Z6/II/III, Z8, Z9) constants.
 */
object PtpConstants {

    // USB Identifiers
    const val NIKON_VENDOR_ID = 0x04B0 // 1200 decimal
    const val USB_CLASS_PTP = UsbConstants.USB_CLASS_STILL_IMAGE // 6
    const val USB_SUBCLASS_PTP = 0x01
    const val USB_PROTOCOL_PTP = 0x01

    // PTP Bulk Container Types (UInt16 Little Endian)
    const val CONTAINER_UNDEFINED = 0x0000
    const val CONTAINER_COMMAND = 0x0001
    const val CONTAINER_DATA = 0x0002
    const val CONTAINER_RESPONSE = 0x0003
    const val CONTAINER_EVENT = 0x0004

    // Standard PTP Header Size
    const val HEADER_SIZE = 12
    const val INDEFINITE_LENGTH = 0xFFFFFFFFL

    // Standard PTP Operation Codes
    const val OP_GET_DEVICE_INFO = 0x1001
    const val OP_OPEN_SESSION = 0x1002
    const val OP_CLOSE_SESSION = 0x1003
    const val OP_GET_STORAGE_IDS = 0x1004
    const val OP_GET_STORAGE_INFO = 0x1005
    const val OP_GET_NUM_OBJECTS = 0x1006
    const val OP_GET_OBJECT_HANDLES = 0x1007
    const val OP_GET_OBJECT_INFO = 0x1008
    const val OP_GET_OBJECT = 0x1009
    const val OP_GET_THUMB = 0x100A
    const val OP_INITIATE_CAPTURE = 0x100E
    const val OP_GET_DEVICE_PROP_DESC = 0x1014
    const val OP_GET_DEVICE_PROP_VALUE = 0x1015
    const val OP_SET_DEVICE_PROP_VALUE = 0x1016
    const val OP_GET_PARTIAL_OBJECT = 0x101B

    // Nikon Vendor Operation Codes
    const val OP_NIKON_CAPTURE = 0x90C0
    const val OP_NIKON_AF_DRIVE = 0x90C1
    const val OP_NIKON_CHANGE_CAMERA_MODE = 0x90C2 // 0 = Camera Mode, 1 = Host Mode
    const val OP_NIKON_GET_LARGE_THUMB = 0x90C4    // High-res JPEG preview for NEF/JPG
    const val OP_NIKON_GET_EVENT = 0x90C7
    const val OP_NIKON_DEVICE_READY = 0x90C8
    const val OP_NIKON_AF_AND_CAPTURE_IN_SDRAM = 0x90CB
    const val OP_NIKON_START_LIVE_VIEW = 0x9201
    const val OP_NIKON_END_LIVE_VIEW = 0x9202
    const val OP_NIKON_GET_LIVE_VIEW_IMAGE = 0x9203
    const val OP_NIKON_CHANGE_AF_AREA = 0x9205
    const val OP_NIKON_AF_DRIVE_CANCEL = 0x9206
    const val OP_NIKON_INITIATE_CAPTURE_REC_IN_MEDIA = 0x9207
    const val OP_NIKON_START_MOVIE_REC = 0x920A
    const val OP_NIKON_END_MOVIE_REC = 0x920B
    const val OP_NIKON_GET_PARTIAL_OBJECT_EX = 0x9400 // Extended partial read if supported
    const val OP_MTP_GET_PARTIAL_OBJECT_64 = 0x95C1   // Standard MTP 64-bit offset partial read (>4GB clips)
    const val OP_MTP_GET_OBJECT_PROP_VALUE = 0x9803   // Standard MTP GetObjectPropValue (e.g. 64-bit size)
    const val OBJ_PROP_OBJECT_SIZE = 0xDC04           // MTP ObjectSize (UINT64)

    // Standard PTP & Nikon Device Property Codes (DPC)
    const val DPC_BATTERY_LEVEL = 0x5001               // UINT8: 0..100%
    const val DPC_WHITE_BALANCE = 0x5005               // UINT16 enum
    const val DPC_F_NUMBER = 0x5007                    // UINT16: F-number * 100
    const val DPC_FOCUS_MODE = 0x500A                  // UINT16: 0x0001 MF, 0x8010 AF-S, 0x8011 AF-C, 0x8012 AF-A, 0x8013 AF-F
    const val DPC_EXPOSURE_METERING_MODE = 0x500B      // UINT16: 2=Center, 3=Matrix, 4=Spot, 0x8010=Highlight
    const val DPC_EXPOSURE_TIME = 0x500D               // UINT32: 0.1ms units (fallback)
    const val DPC_EXPOSURE_PROGRAM_MODE = 0x500E       // UINT16: 1=M, 2=P, 3=A, 4=S, 0x8010=AUTO
    const val DPC_EXPOSURE_INDEX = 0x500F              // UINT16: ISO value (e.g. 100, 400, 6400)
    const val DPC_EXPOSURE_BIAS_COMPENSATION = 0x5010  // INT16: millistops (-5000..+5000)

    // Nikon Vendor DPCs
    const val DPC_NIKON_WB_COLOR_TEMP = 0xD01E         // UINT16: Kelvin (2500..10000)
    const val DPC_NIKON_AUTO_ISO = 0xD054              // UINT8: 0=Off, 1=On
    const val DPC_NIKON_MOVIE_REC_PROHIBITION = 0xD0A4 // UINT32: Bitmask of reasons movie REC is blocked
    const val DPC_NIKON_EXPOSURE_TIME = 0xD100         // UINT32: (num << 16) | denom (Nikon exact shutter!)
    const val DPC_NIKON_AC_POWER = 0xD101              // UINT8
    const val DPC_NIKON_EXPOSURE_REMAINING = 0xD102    // UINT32: Shots remaining on card
    const val DPC_NIKON_EXPOSURE_DISPLAY_STATUS = 0xD105 // INT8: metering bar
    const val DPC_NIKON_RECORDING_MEDIA = 0xD10B       // UINT8: 0=Card, 1=SDRAM, 2=Card+SDRAM
    const val DPC_NIKON_AF_MODE_SELECT = 0xD161        // UINT8: AF-S / AF-C / AF-F / MF
    const val DPC_NIKON_ISO_AUTO_CONTROL = 0xD16A      // UINT8: 0=Off, 1=On (newer Z bodies)
    const val DPC_NIKON_ACTIVE_ISO = 0xD16B            // UINT32: Real-time active Auto-ISO value on Z-series!
    const val DPC_NIKON_LIVE_VIEW_STATUS = 0xD1A2      // UINT8: 0=Off, 1=On, 3=On_RemoteLV (Dual LCD + Host)
    const val DPC_NIKON_LIVE_VIEW_PROHIBIT = 0xD1A4    // UINT32 bitmask
    const val DPC_NIKON_LIVE_VIEW_SELECTOR = 0xD1A6    // UINT8: 0=Photo, 1=Movie
    const val DPC_NIKON_LIVE_VIEW_AF_AREA_MODE = 0xD1A8 // UINT8: Pinpoint / Single / Wide / Auto-Area / 3D
    const val DPC_NIKON_MOVIE_SHUTTER_SPEED = 0xD1A9   // UINT32: Movie shutter speed (num << 16 | denom)
    const val DPC_NIKON_MOVIE_F_NUMBER = 0xD1AA        // UINT16: Movie aperture * 100
    const val DPC_NIKON_MOVIE_ISO = 0xD1AB             // UINT16/UINT32: Movie ISO
    const val DPC_NIKON_LIVE_VIEW_IMAGE_SIZE = 0xD1AC  // UINT8: 1=QVGA, 2=VGA (640x424), 3=XGA/HQ (1024x680+)
    const val DPC_NIKON_LIVE_VIEW_IMAGE_COMPRESSION = 0xD1BC // UINT8: Live View JPEG quality/compression
    const val DPC_NIKON_APPLICATION_MODE = 0xD1F0      // UINT8: 0=Off, 1=On
    const val DPC_NIKON_SUBJECT_DETECTION = 0xD247     // UINT8: Subject detection type (People/Animal/Vehicle/Auto)

    // PTP/IP (CIPA DC-X005) Wi-Fi Constants
    const val PTPIP_DEFAULT_PORT = 15740
    const val PTPIP_DEFAULT_HOST = "192.168.1.1"
    const val PTPIP_PROTOCOL_VERSION = 0x00010000
    const val PTPIP_INIT_COMMAND_REQUEST = 0x00000001
    const val PTPIP_INIT_COMMAND_ACK = 0x00000002
    const val PTPIP_INIT_EVENT_REQUEST = 0x00000003
    const val PTPIP_INIT_EVENT_ACK = 0x00000004
    const val PTPIP_INIT_FAIL = 0x00000005
    const val PTPIP_CMD_REQUEST = 0x00000006
    const val PTPIP_CMD_RESPONSE = 0x00000007
    const val PTPIP_EVENT = 0x00000008
    const val PTPIP_START_DATA_PACKET = 0x00000009
    const val PTPIP_DATA_PACKET = 0x0000000A
    const val PTPIP_CANCEL_TRANSACTION = 0x0000000B
    const val PTPIP_END_DATA_PACKET = 0x0000000C
    const val PTPIP_PROBE_REQUEST = 0x0000000D
    const val PTPIP_PROBE_RESPONSE = 0x0000000E

    // PTP Object Format Codes (for SD Card Gallery & Video Player)
    const val FORMAT_ASSOCIATION = 0x3001 // Folder / Directory
    const val FORMAT_UNDEFINED = 0x3000   // Sometimes NEF on older bodies
    const val FORMAT_EXIF_JPEG = 0x3801
    const val FORMAT_TIFF_EP = 0x3802     // Often NEF RAW
    const val FORMAT_TIFF = 0x380D
    const val FORMAT_HEIF = 0x3812
    const val FORMAT_NIKON_NEF = 0x3800   // Undefined image / NEF
    const val FORMAT_AVI = 0x300A
    const val FORMAT_MPEG = 0x300B
    const val FORMAT_ASF = 0x300C
    const val FORMAT_MOV = 0x300D         // QuickTime MOV (Nikon Z video)
    const val FORMAT_MP4 = 0xB982         // MP4 (Nikon Z video)

    // Standard PTP Response Codes
    const val RESP_OK = 0x2001
    const val RESP_GENERAL_ERROR = 0x2002
    const val RESP_SESSION_NOT_OPEN = 0x2003
    const val RESP_INVALID_TRANSACTION_ID = 0x2004
    const val RESP_OPERATION_NOT_SUPPORTED = 0x2005
    const val RESP_PARAMETER_NOT_SUPPORTED = 0x2006
    const val RESP_INCOMPLETE_TRANSFER = 0x2007
    const val RESP_INVALID_STORAGE_ID = 0x2008
    const val RESP_INVALID_OBJECT_HANDLE = 0x2009
    const val RESP_DEVICE_PROP_NOT_SUPPORTED = 0x200A
    const val RESP_ACCESS_DENIED = 0x200F
    const val RESP_NO_THUMBNAIL_PRESENT = 0x2010
    const val RESP_DEVICE_BUSY = 0x2019
    const val RESP_INVALID_DEVICE_PROP_FORMAT = 0x201B
    const val RESP_INVALID_DEVICE_PROP_VALUE = 0x201C
    const val RESP_INVALID_PARAMETER = 0x201D
    const val RESP_SESSION_ALREADY_OPEN = 0x201E

    // Nikon Vendor Response Codes
    const val RESP_NIKON_HARDWARE_ERROR = 0xA001
    const val RESP_NIKON_OUT_OF_FOCUS = 0xA002
    const val RESP_NIKON_CHANGE_CAMERA_MODE_FAILED = 0xA003
    const val RESP_NIKON_INVALID_STATUS = 0xA004
    const val RESP_NIKON_LIVE_VIEW_PROHIBITED = 0xA006
    const val RESP_NIKON_NOT_LIVE_VIEW = 0xA00B
    const val RESP_NIKON_COMMAND_NOT_SUPPORTED = 0xA022

    // Standard PTP Events
    const val EVENT_OBJECT_ADDED = 0x4002
    const val EVENT_DEVICE_PROP_CHANGED = 0x4006
    const val EVENT_CAPTURE_COMPLETE = 0x400D

    fun hex16(value: Int): String = "0x%04X".format(value and 0xFFFF)
    fun hex32(value: Long): String = "0x%08X".format(value and 0xFFFFFFFFL)

    fun opCodeName(code: Int): String = when (code) {
        OP_GET_DEVICE_INFO -> "GetDeviceInfo"
        OP_OPEN_SESSION -> "OpenSession"
        OP_CLOSE_SESSION -> "CloseSession"
        OP_GET_STORAGE_IDS -> "GetStorageIDs"
        OP_GET_OBJECT_HANDLES -> "GetObjectHandles"
        OP_GET_OBJECT_INFO -> "GetObjectInfo"
        OP_GET_OBJECT -> "GetObject"
        OP_GET_THUMB -> "GetThumb"
        OP_INITIATE_CAPTURE -> "InitiateCapture"
        OP_GET_DEVICE_PROP_DESC -> "GetDevicePropDesc"
        OP_GET_DEVICE_PROP_VALUE -> "GetDevicePropValue"
        OP_SET_DEVICE_PROP_VALUE -> "SetDevicePropValue"
        OP_GET_PARTIAL_OBJECT -> "GetPartialObject"
        OP_NIKON_CAPTURE -> "NikonCapture"
        OP_NIKON_AF_DRIVE -> "NikonAfDrive"
        OP_NIKON_CHANGE_CAMERA_MODE -> "ChangeCameraMode"
        OP_NIKON_GET_LARGE_THUMB -> "NikonGetLargeThumb"
        OP_NIKON_GET_EVENT -> "NikonGetEvent"
        OP_NIKON_DEVICE_READY -> "NikonDeviceReady"
        OP_NIKON_START_LIVE_VIEW -> "StartLiveView"
        OP_NIKON_END_LIVE_VIEW -> "EndLiveView"
        OP_NIKON_GET_LIVE_VIEW_IMAGE -> "GetLiveViewImage"
        OP_NIKON_CHANGE_AF_AREA -> "ChangeAfArea"
        OP_NIKON_INITIATE_CAPTURE_REC_IN_MEDIA -> "CaptureInMedia"
        OP_NIKON_START_MOVIE_REC -> "StartMovieRec"
        OP_NIKON_END_MOVIE_REC -> "EndMovieRec"
        OP_NIKON_GET_PARTIAL_OBJECT_EX -> "GetPartialObjectEx"
        OP_MTP_GET_PARTIAL_OBJECT_64 -> "GetPartialObject64"
        OP_MTP_GET_OBJECT_PROP_VALUE -> "GetObjectPropValue"
        else -> "Op(${hex16(code)})"
    }

    fun responseCodeName(code: Int): String = when (code) {
        RESP_OK -> "OK"
        RESP_GENERAL_ERROR -> "GeneralError"
        RESP_SESSION_NOT_OPEN -> "SessionNotOpen"
        RESP_INVALID_TRANSACTION_ID -> "InvalidTransactionId"
        RESP_OPERATION_NOT_SUPPORTED -> "OperationNotSupported"
        RESP_PARAMETER_NOT_SUPPORTED -> "ParameterNotSupported"
        RESP_INCOMPLETE_TRANSFER -> "IncompleteTransfer"
        RESP_INVALID_STORAGE_ID -> "InvalidStorageId"
        RESP_INVALID_OBJECT_HANDLE -> "InvalidObjectHandle"
        RESP_DEVICE_PROP_NOT_SUPPORTED -> "PropNotSupported"
        RESP_ACCESS_DENIED -> "AccessDenied"
        RESP_NO_THUMBNAIL_PRESENT -> "NoThumbnail"
        RESP_DEVICE_BUSY -> "DeviceBusy"
        RESP_INVALID_DEVICE_PROP_FORMAT -> "InvalidPropFormat"
        RESP_INVALID_DEVICE_PROP_VALUE -> "InvalidPropValue"
        RESP_INVALID_PARAMETER -> "InvalidParameter"
        RESP_SESSION_ALREADY_OPEN -> "SessionAlreadyOpen"
        RESP_NIKON_HARDWARE_ERROR -> "NikonHardwareError"
        RESP_NIKON_OUT_OF_FOCUS -> "NikonOutOfFocus"
        RESP_NIKON_CHANGE_CAMERA_MODE_FAILED -> "NikonChangeModeFailed"
        RESP_NIKON_INVALID_STATUS -> "NikonInvalidStatus"
        RESP_NIKON_LIVE_VIEW_PROHIBITED -> "NikonLiveViewProhibited"
        RESP_NIKON_NOT_LIVE_VIEW -> "NikonNotLiveView"
        RESP_NIKON_COMMAND_NOT_SUPPORTED -> "NikonCommandProhibited"
        else -> "Resp(${hex16(code)})"
    }

    fun exposureModeName(code: Int): String = when (code) {
        0x0001 -> "M"
        0x0002 -> "P"
        0x0003 -> "A"
        0x0004 -> "S"
        0x8010 -> "AUTO"
        0x8011 -> "PORT"
        0x8012 -> "LAND"
        0x8016 -> "SCN"
        0x8018 -> "U1"
        0x8019 -> "U2"
        0x801A -> "U3"
        else -> hex16(code)
    }

    fun whiteBalanceName(code: Int, kelvin: Int? = null): String = when (code) {
        0x0002 -> "AUTO"
        0x0004 -> "SUN"
        0x0005 -> "FLUOR"
        0x0006 -> "INCAND"
        0x0007 -> "FLASH"
        0x8010 -> "CLOUDY"
        0x8011 -> "SHADE"
        0x8012 -> if (kelvin != null && kelvin in 2000..15000) "${kelvin}K" else "KELVIN"
        0x8013 -> "PRE"
        0x8016 -> "AUTO-N" // Natural light auto on Nikon Z
        else -> "WB"
    }

    fun focusModeName(code: Int): String = when (code) {
        0x0001 -> "MF"
        0x8010 -> "AF-S"
        0x8011 -> "AF-C"
        0x8012 -> "AF-A"
        0x8013 -> "AF-F"
        else -> "AF"
    }

    fun meteringModeName(code: Int): String = when (code) {
        0x0002 -> "CENTER"
        0x0003 -> "MATRIX"
        0x0004 -> "SPOT"
        0x8010 -> "HIGHLIGHT"
        else -> "MTR"
    }

    fun afAreaModeName(code: Int): String = when (code) {
        0 -> "FACE/AUTO"
        1 -> "WIDE-S"
        2 -> "SINGLE"
        3 -> "TRACKING"
        4 -> "PINPOINT"
        5 -> "WIDE-L"
        6 -> "WIDE-C1"
        7 -> "WIDE-C2"
        8 -> "3D-TRACK"
        9 -> "AUTO-AREA"
        else -> "AF-AREA"
    }

    fun formatShutterSpeedNikon(raw: Long): String {
        val u32 = raw and 0xFFFFFFFFL
        if (u32 == 0xFFFFFFFFL || u32 == 0L) return "BULB"
        if (u32 == 0xFFFFFFFDL) return "TIME"
        if (u32 == 0xFFFFFFFEL) return "X200"

        val num = ((u32 ushr 16) and 0xFFFFL).toInt()
        val den = (u32 and 0xFFFFL).toInt()
        if (den == 0) return "--"
        return formatShutterFraction(num, den)
    }

    fun formatShutterFraction(num: Int, den: Int): String {
        if (num <= 0 || den <= 0) return "--"
        return if (num < den) {
            val reciprocal = (den.toDouble() / num.toDouble())
            val rounded = Math.round(reciprocal)
            if (Math.abs(reciprocal - rounded) < 0.05) {
                "1/$rounded"
            } else {
                "1/${"%.1f".format(reciprocal)}"
            }
        } else {
            val seconds = num.toDouble() / den.toDouble()
            if (Math.abs(seconds - Math.round(seconds)) < 0.05) {
                "${Math.round(seconds)}\""
            } else {
                "${"%.1f".format(seconds)}\""
            }
        }
    }

    fun formatAperture(rawX100: Int): String {
        if (rawX100 <= 0 || rawX100 > 9900) return "F--"
        val f = rawX100 / 100.0
        return if (rawX100 % 100 == 0) {
            "F${rawX100 / 100}"
        } else {
            "F${"%.1f".format(f)}"
        }
    }

    fun formatEvBias(millistops: Int): String {
        val ev = millistops / 1000.0
        return when {
            Math.abs(ev) < 0.05 -> "0.0"
            ev > 0 -> "+${"%.1f".format(ev)}"
            else -> "%.1f".format(ev)
        }
    }

    fun describeMovieProhibition(mask: Long): String {
        if (mask == 0L) return "OK"
        val reasons = mutableListOf<String>()
        if ((mask and 0x0001L) != 0L) reasons.add("Không có thẻ nhớ")
        if ((mask and 0x0002L) != 0L) reasons.add("Thẻ nhớ lỗi/đầy")
        if ((mask and 0x0004L) != 0L) reasons.add("Thẻ nhớ khóa ghi")
        if ((mask and 0x0008L) != 0L) reasons.add("Chưa ở chế độ Video")
        if ((mask and 0x0010L) != 0L) reasons.add("Bộ nhớ đệm đầy")
        if ((mask and 0x0020L) != 0L) reasons.add("Chưa bật Live View")
        if ((mask and 0x0080L) != 0L) reasons.add("Pin yếu")
        if ((mask and 0x0100L) != 0L) reasons.add("Máy quá nhiệt")
        return if (reasons.isNotEmpty()) {
            reasons.joinToString(", ")
        } else {
            "Prohibit=${hex32(mask)}"
        }
    }
}
