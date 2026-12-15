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
    val semaphoreAvailable: Int = 0,
    val inFlightTasks: Int = 0,
    val droppedFrames: Long = 0L,
    val timeoutFrames: Long = 0L,
    val inferenceThreads: Int = 1,
    val maxInFlight: Int = 2
)