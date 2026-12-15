// data/real/RealInferenceEngine.kt 中的活体部分
package com.example.facedetectdemo.data.real

import android.graphics.Bitmap
import com.example.facedetectdemo.NativeLib
import com.example.facedetectdemo.domain.LivenessSmoother
import com.example.facedetectdemo.domain.model.LivenessRawResult
import com.example.facedetectdemo.domain.model.LivenessSmoothedResult

class RealInferenceEngine(
    private val liveParamPath: String,
    private val liveBinPath: String,
    private val numThreads: Int = 2
) {
    private val smoother = LivenessSmoother(windowSize = 7)

    // 复用 buffer，避免每帧分配造成 GC 压力
    private val probsBuf = FloatArray(3)
    private val pixelBuf = IntArray(80 * 80)
    private val bgrBuf   = ByteArray(80 * 80 * 3)

    @Volatile private var livenessReady = false

    fun init(): Boolean {
        val ret = NativeLib.loadLiveness(liveParamPath, liveBinPath, numThreads)
        livenessReady = (ret == 0)
        return livenessReady
    }

    fun release() {
        NativeLib.unloadLiveness()
        livenessReady = false
    }

    /**
     * @param faceBitmap 已按 2.7x 扩展框裁剪并 resize 到 80x80 的 Bitmap
     * @return 平滑后的结果；模型未就绪或推理失败返回 null
     */
    fun runLiveness(faceBitmap: Bitmap): LivenessSmoothedResult? {
        if (!livenessReady) return null
        if (faceBitmap.width != 80 || faceBitmap.height != 80) return null

        fillBgr(faceBitmap)
        val ret = NativeLib.runLiveness(bgrBuf, 80, 80, probsBuf)
        if (ret != 0) return null

        val raw = LivenessRawResult.fromProbs(probsBuf)
        return smoother.add(raw)
    }

    fun resetSmoother() = smoother.reset()

    private fun fillBgr(bmp: Bitmap) {
        bmp.getPixels(pixelBuf, 0, 80, 0, 0, 80, 80)
        for (i in pixelBuf.indices) {
            val p = pixelBuf[i]
            val base = i * 3
            bgrBuf[base + 0] = ( p         and 0xFF).toByte()  // B
            bgrBuf[base + 1] = ((p shr 8)  and 0xFF).toByte()  // G
            bgrBuf[base + 2] = ((p shr 16) and 0xFF).toByte()  // R
        }
    }
}