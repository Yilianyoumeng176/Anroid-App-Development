package com.example.facedetectdemo.domain.model

import android.graphics.PointF
import android.graphics.RectF

data class FaceResult(
    val bbox: RectF,
    val landmarks: List<PointF> = emptyList(), // 新增：5个关键点
    val detectScore: Float,
    val livenessScore: Float,
    val isLive: Boolean,
    val matchName: String? = null,
    val matchScore: Float = 0f
)