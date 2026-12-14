package com.example.facedetectdemo.domain.model

data class InferenceResult(
    val faces: List<FaceResult>,   // 画面中可能有多张脸
    val inferTimeMs: Long          // 这一帧的总耗时
)