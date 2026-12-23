package com.example.ptp

/**
 * Snapshot of real-time Nikon Z camera viewfinder telemetry displayed on the monitor HUD.
 * Combines exact PTP Device Properties (0x5007, 0xD100, 0x500F, 0x5010, 0x5005, 0x5001...)
 * with per-frame Live View header status (REC flag, exposure meter bar, AF lock).
 */
data class NikonCameraTelemetry(
    val exposureMode: String = "--",       // M / A / S / P / AUTO / U1..U3
    val shutterSpeed: String = "--",       // e.g. 1/250, 1/60, 2"
    val aperture: String = "F--",          // e.g. F2.8, F5.6
    val iso: String = "ISO --",            // e.g. ISO 400
    val isAutoIso: Boolean = false,
    val evBias: String = "0.0",            // e.g. +0.3, -1.0
    val evMeterSteps: Int = 0,             // Live metering needle in 1/6 EV steps (-18..+18)
    val whiteBalance: String = "AUTO",     // AUTO / SUN / 5600K / CLOUDY
    val focusMode: String = "AF-C",        // AF-S / AF-C / AF-F / MF
    val afAreaMode: String = "AUTO-AREA",  // SINGLE / WIDE-L / AUTO-AREA / 3D-TRACK
    val meteringMode: String = "MATRIX",
    val batteryPercent: Int = -1,          // 0..100 or -1 unknown
    val shotsRemaining: Int = -1,
    val isVideoMode: Boolean = false,
    val isRecording: Boolean = false,
    val movieCountdownSec: Int = 0,
    val afSubjectCount: Int = 0,
    val focusState: NikonLiveViewHeader.FocusState = NikonLiveViewHeader.FocusState.IDLE
)
