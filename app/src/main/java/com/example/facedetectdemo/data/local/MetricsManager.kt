package com.example.facedetectdemo.data.local

import android.content.Context
import android.os.Process
import com.example.facedetectdemo.domain.model.SystemMetrics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

object MetricsManager {

    private val _metrics = MutableStateFlow(SystemMetrics())
    val metrics: StateFlow<SystemMetrics> = _metrics

    private var lastUpdateTime = 0L
    private var frameCount = 0

    private var currentSemaphoreAvailable = 0
    private var currentInFlightTasks = 0
    private var totalDroppedFrames = 0L
    private var totalTimeoutFrames = 0L

    @Volatile
    private var recording = false
    private val samples = mutableListOf<SampleRecord>()

    data class SampleRecord(
        val timeMs: Long,
        val processMode: String,
        val threads: Int,
        val maxInFlight: Int,
        val detectMs: Long,
        val liveMs: Long,
        val recMs: Long,
        val totalMs: Long,
        val fps: Float,
        val droppedFrames: Long,
        val timeoutFrames: Long,
        val semaphoreAvailable: Int,
        val inFlightTasks: Int
    )

    fun updateProcessMode(dualProcess: Boolean) {
        val mode = if (dualProcess) "双进程 (:inference)" else "单进程"
        _metrics.value = _metrics.value.copy(
            processMode = mode,
            mainPid = if (_metrics.value.mainPid == 0) Process.myPid() else _metrics.value.mainPid
        )
    }

    fun updateServiceState(connected: Boolean, inferencePid: Int, reconnectCount: Int = -1) {
        val old = _metrics.value
        _metrics.value = old.copy(
            serviceConnected = connected,
            inferencePid = inferencePid,
            reconnectCount = if (reconnectCount >= 0) reconnectCount else old.reconnectCount
        )
    }

    fun updateIpcStats(count: Int, avgIpcMs: Long, avgE2eMs: Long) {
        _metrics.value = _metrics.value.copy(
            ipcCount = count,
            ipcAvgLatencyMs = avgIpcMs,
            e2eAvgLatencyMs = avgE2eMs
        )
    }

    fun updateThreadConfig(threads: Int, maxInFlight: Int) {
        _metrics.value = _metrics.value.copy(
            inferenceThreads = threads,
            maxInFlight = maxInFlight
        )
    }

    fun updateSemaphoreState(available: Int, inFlight: Int) {
        currentSemaphoreAvailable = available
        currentInFlightTasks = inFlight
        _metrics.value = _metrics.value.copy(
            semaphoreAvailable = available,
            inFlightTasks = inFlight
        )
    }

    fun addDroppedFrame() {
        totalDroppedFrames++
        _metrics.value = _metrics.value.copy(droppedFrames = totalDroppedFrames)
    }

    fun addTimeoutFrame() {
        totalTimeoutFrames++
        _metrics.value = _metrics.value.copy(timeoutFrames = totalTimeoutFrames)
    }

    fun update(detectMs: Long, livenessMs: Long, recognizeMs: Long, totalMs: Long) {
        frameCount++
        val now = System.currentTimeMillis()

        // 每次推理回调都记录样本（如果正在录制）
        if (recording) {
            synchronized(samples) {
                samples.add(
                    SampleRecord(
                        timeMs = now,
                        processMode = _metrics.value.processMode,
                        threads = RuntimeConfig.inferenceThreads,
                        maxInFlight = RuntimeConfig.maxInFlight,
                        detectMs = detectMs,
                        liveMs = livenessMs,
                        recMs = recognizeMs,
                        totalMs = totalMs,
                        fps = _metrics.value.fps,
                        droppedFrames = totalDroppedFrames,
                        timeoutFrames = totalTimeoutFrames,
                        semaphoreAvailable = currentSemaphoreAvailable,
                        inFlightTasks = currentInFlightTasks
                    )
                )
                if (samples.size > 10000) {
                    samples.removeAt(0)
                }
            }
        }

        // 每秒刷新一次 UI 指标
        if (now - lastUpdateTime >= 1000L) {
            val elapsed = now - lastUpdateTime
            val fps = if (elapsed > 0) frameCount * 1000f / elapsed else 0f

            val old = _metrics.value
            _metrics.value = old.copy(
                mainPid = if (old.mainPid == 0) Process.myPid() else old.mainPid,
                cameraThreadName = "CameraThread",
                inferenceThreadName = old.inferenceThreadName.ifEmpty {
                    if (old.processMode.startsWith("双进程")) {
                        "InferenceWorker (远程 :inference)"
                    } else {
                        "InferenceThread-${RuntimeConfig.inferenceThreads}"
                    }
                },
                inferenceThreads = RuntimeConfig.inferenceThreads,
                maxInFlight = RuntimeConfig.maxInFlight,
                semaphoreAvailable = currentSemaphoreAvailable,
                inFlightTasks = currentInFlightTasks,
                droppedFrames = totalDroppedFrames,
                timeoutFrames = totalTimeoutFrames,
                detectMs = detectMs,
                livenessMs = livenessMs,
                recognizeMs = recognizeMs,
                totalMs = totalMs,
                fps = fps
            )

            frameCount = 0
            lastUpdateTime = now
        }
    }

    fun startRecording() {
        synchronized(samples) {
            samples.clear()
            recording = true
        }
    }

    fun stopRecording() {
        recording = false
    }

    fun isRecording(): Boolean = recording

    fun getSampleCount(): Int {
        synchronized(samples) {
            return samples.size
        }
    }

    fun exportCsv(context: Context): File? {
        val list = synchronized(samples) {
            samples.toList()
        }
        if (list.isEmpty()) return null

        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        val file = File(dir, "metrics_${System.currentTimeMillis()}.csv")

        file.bufferedWriter().use { writer ->
            writer.appendLine(
                "timeMs,processMode,threads,maxInFlight,detectMs,liveMs,recMs,totalMs,fps,droppedFrames,timeoutFrames,semaphoreAvailable,inFlightTasks"
            )
            for (s in list) {
                writer.appendLine(
                    "${s.timeMs},${s.processMode},${s.threads},${s.maxInFlight}," +
                            "${s.detectMs},${s.liveMs},${s.recMs},${s.totalMs},${s.fps}," +
                            "${s.droppedFrames},${s.timeoutFrames},${s.semaphoreAvailable},${s.inFlightTasks}"
                )
            }
        }

        return file
    }

    fun resetCounters() {
        totalDroppedFrames = 0L
        totalTimeoutFrames = 0L
        frameCount = 0
        lastUpdateTime = 0L
        _metrics.value = _metrics.value.copy(
            droppedFrames = 0L,
            timeoutFrames = 0L,
            fps = 0f
        )
    }
}