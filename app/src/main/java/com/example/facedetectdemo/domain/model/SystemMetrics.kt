package com.example.facedetectdemo.domain.model

data class SystemMetrics(
    // 进程 / IPC
    val processMode: String = "单进程",
    val mainPid: Int = 0,
    val inferencePid: Int = 0,
    val serviceConnected: Boolean = false,
    val ipcCount: Int = 0,
    val ipcAvgLatencyMs: Long = 0L,
    val e2eAvgLatencyMs: Long = 0L,
    val reconnectCount: Int = 0,

    // 线程
    val cameraThreadName: String = "",
    val inferenceThreadName: String = "",
    val inferenceThreads: Int = 1,
    val maxInFlight: Int = 2,

    // 信号量 / 队列
    val semaphoreAvailable: Int = 0,
    val inFlightTasks: Int = 0,
    val droppedFrames: Long = 0L,
    val timeoutFrames: Long = 0L,

    // 三模型耗时
    val detectMs: Long = 0L,
    val livenessMs: Long = 0L,
    val recognizeMs: Long = 0L,
    val totalMs: Long = 0L,

    // 有效 FPS
    val fps: Float = 0f
)