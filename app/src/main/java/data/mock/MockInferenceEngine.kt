package com.example.facedetectdemo.data.mock

import android.graphics.RectF
import com.example.facedetectdemo.domain.engine.InferenceEngine
import com.example.facedetectdemo.domain.model.FaceResult
import com.example.facedetectdemo.domain.model.InferenceResult
import kotlinx.coroutines.delay
import kotlin.random.Random

class MockInferenceEngine : InferenceEngine {
    private var frameCount = 0

    override suspend fun infer(data: ByteArray, width: Int, height: Int): InferenceResult {
        // 模拟模型推理耗时 (40~60ms)
        delay(Random.nextLong(40, 60))
        frameCount++

        // 模拟：画面中央有一张脸
        val bbox = RectF(
            width * 0.3f,
            height * 0.2f,
            width * 0.7f,
            height * 0.8f
        )

        // 模拟：偶尔检测出非活体（比如每 10 帧有 2 帧是攻击）
        val isLive = frameCount % 10 > 2
        val livenessScore = if (isLive) Random.nextFloat() * 0.2f + 0.8f else Random.nextFloat() * 0.3f

        // 模拟：如果是活体且随机数大于 0.3，就匹配成功
        var matchName: String? = null
        var matchScore = 0f
        if (isLive && Random.nextFloat() > 0.3f) {
            matchName = "张三 (Mock)"
            matchScore = Random.nextFloat() * 0.2f + 0.75f
        }

        val face = FaceResult(
            bbox = bbox,
            detectScore = 0.95f,
            livenessScore = livenessScore,
            isLive = isLive,
            matchName = matchName,
            matchScore = matchScore
        )

        return InferenceResult(
            faces = listOf(face),
            inferTimeMs = Random.nextLong(40, 60)
        )
    }
}