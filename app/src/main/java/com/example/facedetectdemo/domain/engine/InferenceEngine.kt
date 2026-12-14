package com.example.facedetectdemo.domain.engine

import com.example.facedetectdemo.domain.model.InferenceResult

interface InferenceEngine {
    /**
     * 处理一帧图像
     */
    suspend fun infer(data: ByteArray, width: Int, height: Int): InferenceResult
}