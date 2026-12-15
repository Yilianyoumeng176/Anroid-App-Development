package com.example.facedetectdemo.domain.model

enum class LivenessClass { LIVE, PRINT, REPLAY }

data class LivenessRawResult(
    val liveProb: Float,
    val printProb: Float,
    val replayProb: Float
) {
    val rawClass: LivenessClass
        get() = when {
            liveProb >= printProb && liveProb >= replayProb -> LivenessClass.LIVE
            printProb >= replayProb -> LivenessClass.PRINT
            else -> LivenessClass.REPLAY
        }

    companion object {
        fun fromProbs(p: FloatArray) = LivenessRawResult(p[0], p[1], p[2])
    }
}

data class LivenessSmoothedResult(
    val raw: LivenessRawResult,
    val liveProb: Float,
    val printProb: Float,
    val replayProb: Float,
    val windowSize: Int
) {
    val isLive: Boolean get() = liveProb >= LIVENESS_THRESHOLD
    val riskScore: Float get() = (1f - liveProb).coerceIn(0f, 1f)

    val attackType: LivenessClass?
        get() = when {
            isLive -> null
            printProb >= replayProb -> LivenessClass.PRINT
            else -> LivenessClass.REPLAY
        }

    val attackRisk: Float get() = maxOf(printProb, replayProb)

    companion object {
        const val LIVENESS_THRESHOLD = 0.6f

        fun empty() = LivenessSmoothedResult(
            raw = LivenessRawResult(0f, 0f, 0f),
            liveProb = 0f, printProb = 0f, replayProb = 0f, windowSize = 0
        )
    }
}