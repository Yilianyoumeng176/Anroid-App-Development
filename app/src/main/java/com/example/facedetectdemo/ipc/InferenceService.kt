package com.example.facedetectdemo.ipc

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.os.IBinder
import android.os.SharedMemory
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@SuppressLint("NewApi")
class InferenceService : Service() {

    external fun nativeInitModel(assetManager: android.content.res.AssetManager): Boolean
    external fun nativeDetectFace(data: ByteArray, width: Int, height: Int): FloatArray?
    external fun nativeInitLiveness(assetManager: android.content.res.AssetManager): Boolean
    external fun nativeCheckLiveness(data: ByteArray, width: Int, height: Int): Float
    external fun nativeInitFaceRec(assetManager: android.content.res.AssetManager): Boolean
    external fun nativeExtractFeature(data: ByteArray): FloatArray?

    private lateinit var inferenceExecutor: ExecutorService
    private val binder = InferenceBinder()

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate: pid=${android.os.Process.myPid()} thread=${Thread.currentThread().name}")

        inferenceExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "InferenceWorker")
        }

        val assets = applicationContext.assets
        val detOk = nativeInitModel(assets)
        val liveOk = nativeInitLiveness(assets)
        val recOk = nativeInitFaceRec(assets)
        Log.i(TAG, "模型加载: det=$detOk live=$liveOk rec=$recOk")
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.i(TAG, "onBind")
        return binder
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "onDestroy: pid=${android.os.Process.myPid()}")
        inferenceExecutor.shutdown()
    }

    inner class InferenceBinder : IInferenceService.Stub() {

        override fun infer(
            shm: SharedMemory?,
            width: Int,
            height: Int,
            requestId: Int,
            callback: IInferenceCallback?
        ) {
            if (shm == null || callback == null) {
                callback?.onError(requestId, "shm or callback is null")
                return
            }

            Log.i(TAG, "收到 infer 请求: requestId=$requestId ${width}x${height}")

            inferenceExecutor.execute {
                try {
                    val result = runThreeModels(shm, width, height, requestId)
                    callback.onResult(
                        requestId,
                        result.faceCoords,
                        result.faceCount,
                        result.liveProb,
                        result.printProb,
                        result.replayProb,
                        result.extractedFeature,
                        result.detectMs,
                        result.liveMs,
                        result.recMs,
                        result.totalMs,
                        android.os.Process.myPid()
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "infer failed", e)
                    callback.onError(requestId, e.message ?: "infer failed")
                } finally {
                    try { shm.close() } catch (_: Exception) {}
                }
            }
        }

        override fun release() {
            Log.i(TAG, "release called")
        }
    }

    private fun runThreeModels(
        shm: SharedMemory,
        width: Int,
        height: Int,
        requestId: Int
    ): InferenceResultData {
        val totalStart = System.currentTimeMillis()

        val bitmap: Bitmap = readBitmapFromShm(shm, width, height)

        val byteBuffer = ByteBuffer.allocate(bitmap.byteCount)
        bitmap.copyPixelsToBuffer(byteBuffer)
        val bytes = byteBuffer.array()

        // 检测
        val detStart = System.currentTimeMillis()
        val resultCoords = nativeDetectFace(bytes, width, height)
        val detectMs = System.currentTimeMillis() - detStart

        if (resultCoords == null || resultCoords.size < 15) {
            return InferenceResultData(
                faceCoords = FloatArray(0),
                faceCount = 0,
                liveProb = 0f, printProb = 0f, replayProb = 0f,
                extractedFeature = FloatArray(0),
                detectMs = detectMs, liveMs = 0, recMs = 0,
                totalMs = System.currentTimeMillis() - totalStart
            )
        }

        val faceCount = resultCoords.size / 15
        val coords = resultCoords.copyOfRange(0, 15)

        // 活体（2.7x 裁剪 → 80×80）
        val liveStart = System.currentTimeMillis()
        val cx = (coords[0] + coords[2]) / 2f
        val cy = (coords[1] + coords[3]) / 2f
        val boxW = coords[2] - coords[0]
        val boxH = coords[3] - coords[1]
        val newW = boxW * 2.7f
        val newH = boxH * 2.7f
        val left = (cx - newW / 2).toInt().coerceIn(0, width - 1)
        val top = (cy - newH / 2).toInt().coerceIn(0, height - 1)
        val right = (cx + newW / 2).toInt().coerceIn(left + 1, width)
        val bottom = (cy + newH / 2).toInt().coerceIn(top + 1, height)

        val liveBitmap = Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
        val scaledLive = Bitmap.createScaledBitmap(liveBitmap, 80, 80, true)
        val pixels = IntArray(80 * 80)
        scaledLive.getPixels(pixels, 0, 80, 0, 0, 80, 80)
        val rgbBytes = ByteArray(80 * 80 * 3)
        var idx = 0
        for (p in pixels) {
            rgbBytes[idx++] = ((p shr 16) and 0xFF).toByte()
            rgbBytes[idx++] = ((p shr 8) and 0xFF).toByte()
            rgbBytes[idx++] = (p and 0xFF).toByte()
        }
        val liveScore = nativeCheckLiveness(rgbBytes, 80, 80)
        val liveMs = System.currentTimeMillis() - liveStart

        // 识别特征提取（仅活体通过时）
        val recStart = System.currentTimeMillis()
        val extractedFeature: FloatArray = if (liveScore > LIVENESS_THRESHOLD) {
            val aligned = alignFaceInternal(bitmap, coords)
            val recW = aligned.width
            val recH = aligned.height
            val recPixels = IntArray(recW * recH)
            aligned.getPixels(recPixels, 0, recW, 0, 0, recW, recH)
            val recBytes = ByteArray(recW * recH * 3)
            var recIdx = 0
            for (p in recPixels) {
                recBytes[recIdx++] = ((p shr 16) and 0xFF).toByte()
                recBytes[recIdx++] = ((p shr 8) and 0xFF).toByte()
                recBytes[recIdx++] = (p and 0xFF).toByte()
            }
            nativeExtractFeature(recBytes) ?: FloatArray(0)
        } else {
            FloatArray(0)
        }
        val recMs = System.currentTimeMillis() - recStart

        return InferenceResultData(
            faceCoords = coords,
            faceCount = faceCount,
            liveProb = liveScore,
            printProb = 0f,
            replayProb = 1f - liveScore,
            extractedFeature = extractedFeature,
            detectMs = detectMs, liveMs = liveMs, recMs = recMs,
            totalMs = System.currentTimeMillis() - totalStart
        )
    }

    private fun readBitmapFromShm(
        shm: SharedMemory,
        width: Int,
        height: Int
    ): Bitmap {
        val buffer = shm.mapReadOnly()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(buffer)
        return bitmap
    }

    private fun alignFaceInternal(srcBitmap: Bitmap, coords: FloatArray): Bitmap {
        val detected = floatArrayOf(coords[5], coords[6], coords[7], coords[8], coords[9], coords[10])
        val standard = floatArrayOf(38.2946f, 51.6963f, 73.5318f, 51.5014f, 56.0252f, 71.7366f)
        val matrix = android.graphics.Matrix()
        try {
            matrix.setPolyToPoly(detected, 0, standard, 0, 3)
        } catch (e: Exception) {
            return srcBitmap
        }
        val out = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        canvas.drawColor(android.graphics.Color.DKGRAY)
        canvas.drawBitmap(srcBitmap, matrix, android.graphics.Paint())
        return out
    }

    data class InferenceResultData(
        val faceCoords: FloatArray,
        val faceCount: Int,
        val liveProb: Float,
        val printProb: Float,
        val replayProb: Float,
        val extractedFeature: FloatArray,
        val detectMs: Long,
        val liveMs: Long,
        val recMs: Long,
        val totalMs: Long
    )

    companion object {
        const val TAG = "InferenceService"
        const val LIVENESS_THRESHOLD = 0.6f

        init {
            System.loadLibrary("native-lib")
        }
    }
}