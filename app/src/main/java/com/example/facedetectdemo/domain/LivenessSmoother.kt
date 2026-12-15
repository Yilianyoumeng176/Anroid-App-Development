package com.example.facedetectdemo.domain

import com.example.facedetectdemo.domain.model.LivenessRawResult
import com.example.facedetectdemo.domain.model.LivenessSmoothedResult

class LivenessSmoother(private val windowSize: Int = 7) {

    private val buffer = ArrayDeque<LivenessRawResult>(windowSize)

    @Synchronized
    fun add(raw: LivenessRawResult): LivenessSmoothedResult {
        buffer.addLast(raw)
        while (buffer.size > windowSize) buffer.removeFirst()

        var live = 0f; var print = 0f; var replay = 0f
        for (r in buffer) {
            live += r.liveProb; print += r.printProb; replay += r.replayProb
        }
        val n = buffer.size.toFloat()
        return LivenessSmoothedResult(
            raw = raw,
            liveProb = live / n,
            printProb = print / n,
            replayProb = replay / n,
            windowSize = buffer.size
        )
    }

    @Synchronized
    fun reset() = buffer.clear()
}