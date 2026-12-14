package com.example.facedetectdemo.domain.model

data class SystemMetrics(
    val detectMs: Long = 0L,
    val livenessMs: Long = 0L,
    val recognizeMs: Long = 0L,
    val totalMs: Long = 0L,
    val fps: Float = 0f,
    val cameraThreadName: String = "",
    val inferenceThreadName: String = "",
    val mainPid: Int = 0,
    // === 新增 ===
    val semaphoreAvailable: Int = 0, // 剩余许可证
    val inFlightTasks: Int = 0,      // 正在排队的任务数
    val droppedFrames: Long = 0L     // 累计丢帧数
)