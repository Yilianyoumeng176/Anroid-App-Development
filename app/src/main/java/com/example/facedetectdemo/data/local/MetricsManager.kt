package com.example.facedetectdemo.data.local

import com.example.facedetectdemo.domain.model.SystemMetrics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object MetricsManager {
    private val _metrics = MutableStateFlow(SystemMetrics())
    val metrics: StateFlow<SystemMetrics> = _metrics

    private var lastUpdateTime = 0L
    private var frameCount = 0

    private var currentSemaphoreAvailable = 0
    private var currentInFlightTasks = 0
    private var totalDroppedFrames = 0L
    private var totalTimeoutFrames = 0L

    fun updateSemaphoreState(available: Int, inFlight: Int) {
        currentSemaphoreAvailable = available
        currentInFlightTasks = inFlight
    }

    fun addDroppedFrame() {
        totalDroppedFrames++
    }

    fun addTimeoutFrame() {
        totalTimeoutFrames++
    }

    fun updateThreadConfig(threads: Int, maxInFlight: Int) {
        _metrics.value = _metrics.value.copy(
            inferenceThreads = threads,
            maxInFlight = maxInFlight
        )
    }

    fun update(detectMs: Long, livenessMs: Long, recognizeMs: Long, totalMs: Long) {
        frameCount++
        val now = System.currentTimeMillis()

        if (now - lastUpdateTime >= 1000) {
            val fps = frameCount * 1000f / (now - lastUpdateTime)

            _metrics.value = SystemMetrics(
                detectMs = detectMs,
                livenessMs = livenessMs,
                recognizeMs = recognizeMs,
                totalMs = totalMs,
                fps = fps,
                mainPid = android.os.Process.myPid(),
                cameraThreadName = "CameraThread",
                inferenceThreadName = "InferenceThread-${RuntimeConfig.inferenceThreads}",
                semaphoreAvailable = currentSemaphoreAvailable,
                inFlightTasks = currentInFlightTasks,
                droppedFrames = totalDroppedFrames,
                timeoutFrames = totalTimeoutFrames,
                inferenceThreads = RuntimeConfig.inferenceThreads,
                maxInFlight = RuntimeConfig.maxInFlight
            )

            frameCount = 0
            lastUpdateTime = now
        }
    }
}