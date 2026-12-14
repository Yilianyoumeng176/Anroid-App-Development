package com.example.facedetectdemo.ui.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.example.facedetectdemo.domain.model.FaceResult

class OverlayView(context: Context, attrs: AttributeSet?) : View(context, attrs) {

    private var faces: List<FaceResult> = emptyList()

    private val boxPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    private val textPaint = Paint().apply {
        textSize = 45f
        isAntiAlias = true
    }

    // 关键点画刷（红色小圆点）
    private val pointPaint = Paint().apply {
        color = Color.RED
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    fun updateFaces(newFaces: List<FaceResult>) {
        this.faces = newFaces
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        for (face in faces) {
            val color = if (face.isLive) Color.GREEN else Color.RED
            boxPaint.color = color
            textPaint.color = color

            // 1. 画框
            canvas.drawRect(face.bbox, boxPaint)

            // 2. 画 5 个关键点（红点）
            for (point in face.landmarks) {
                canvas.drawCircle(point.x, point.y, 8f, pointPaint)
            }

            // 3. 画文字
            val statusText = if (!face.isLive) "SPOOF" else face.matchName ?: "Unknown"
            canvas.drawText(statusText, face.bbox.left, face.bbox.top - 10f, textPaint)
        }
    }
}