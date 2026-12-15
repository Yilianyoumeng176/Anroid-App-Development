package com.example.facedetectdemo.data.local

object RuntimeConfig {
    @Volatile var inferenceThreads: Int = 1
    @Volatile var maxInFlight: Int = 2
}