package com.example.facedetectdemo.data.local

import com.example.facedetectdemo.domain.model.SystemMetrics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object MetricsManager {
    private val _metrics = MutableStateFlow(SystemMetrics())
    val metrics: StateFlow<SystemMetrics> = _metrics

    private var lastUpdateTime = 0L
    private var frameCount = 0

    // 信号量状态（由 CameraFragment 实时更新）
    private var currentSemaphoreAvailable = 0
    private var currentInFlightTasks = 0
    private var totalDroppedFrames = 0L

    fun updateSemaphoreState(available: Int, inFlight: Int) {
        currentSemaphoreAvailable = available
        currentInFlightTasks = inFlight
        // 这里不立刻更新 UI，等待 AI 处理完一起更新，节省性能
    }

    fun addDroppedFrame() {
        totalDroppedFrames++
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
                cameraThreadName = Thread.currentThread().name,
                inferenceThreadName = "InferenceThread",
                semaphoreAvailable = currentSemaphoreAvailable,
                inFlightTasks = currentInFlightTasks,
                droppedFrames = totalDroppedFrames
            )

            frameCount = 0
            lastUpdateTime = now
        }
    }
}