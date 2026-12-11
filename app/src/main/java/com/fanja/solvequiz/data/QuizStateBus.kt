package com.fanja.solvequiz.data

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lightweight in-process event bus synchronizing AccessibilityService,
 * OverlayService, ScreenCaptureManager, and MainViewModel.
 */
object QuizStateBus {

    private val _overlayRunning = MutableStateFlow(false)
    val overlayRunning: StateFlow<Boolean> = _overlayRunning.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _status = MutableStateFlow<OverlayStatus>(OverlayStatus.Idle)
    val status: StateFlow<OverlayStatus> = _status.asStateFlow()

    private val _accessibilityConnected = MutableStateFlow(false)
    val accessibilityConnected: StateFlow<Boolean> = _accessibilityConnected.asStateFlow()

    private val _optionCount = MutableStateFlow(4)
    val optionCount: StateFlow<Int> = _optionCount.asStateFlow()

    private val _screenCaptureReady = MutableStateFlow(false)
    val screenCaptureReady: StateFlow<Boolean> = _screenCaptureReady.asStateFlow()

    private val _triggerMode = MutableStateFlow(TriggerMode.AUTO)
    val triggerMode: StateFlow<TriggerMode> = _triggerMode.asStateFlow()

    private val _rescanTrigger = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val rescanTrigger: SharedFlow<Unit> = _rescanTrigger.asSharedFlow()

    private val _manualScanTrigger = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val manualScanTrigger: SharedFlow<Unit> = _manualScanTrigger.asSharedFlow()

    fun setOverlayRunning(running: Boolean) {
        _overlayRunning.value = running
        if (!running) {
            _isPaused.value = false
            _status.value = OverlayStatus.Idle
        } else if (_isPaused.value) {
            _status.value = OverlayStatus.Paused
        } else {
            _status.value = OverlayStatus.Idle
        }
    }

    fun setPaused(paused: Boolean) {
        _isPaused.value = paused
        _status.value = if (paused) OverlayStatus.Paused else OverlayStatus.Idle
        if (!paused) {
            _rescanTrigger.tryEmit(Unit)
        }
    }

    fun setStatus(status: OverlayStatus) {
        _status.value = status
    }

    fun setOptionCount(count: Int) {
        _optionCount.value = count.coerceIn(4, 6)
    }

    fun setAccessibilityConnected(connected: Boolean) {
        _accessibilityConnected.value = connected
    }

    fun setScreenCaptureReady(ready: Boolean) {
        _screenCaptureReady.value = ready
    }

    fun setTriggerMode(mode: TriggerMode) {
        _triggerMode.value = mode
    }

    fun triggerRescan() {
        _rescanTrigger.tryEmit(Unit)
    }

    fun triggerManualScan() {
        _manualScanTrigger.tryEmit(Unit)
    }
}
