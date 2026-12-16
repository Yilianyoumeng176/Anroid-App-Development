package com.example.facedetectdemo.ipc

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.os.IBinder
import android.os.Process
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

    private val binder = InferenceBinder()
    private val executorLock = Any()

    @Volatile
    private var currentPoolSize = 1

    @Volatile
    private var inferenceExecutor: ExecutorService = createExecutor(1)

    @Volatile
    private var modelsReady = false

    @Volatile
    private var inferDelayMs = 0

    private fun createExecutor(size: Int): ExecutorService {
        val n = size.coerceIn(1, 8)
        return Executors.newFixedThreadPool(n) { r ->
            Thread(r, "InferenceWorker-$n")
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate pid=${Process.myPid()} thread=${Thread.currentThread().name}")

        val assets = applicationContext.assets
        val detOk = nativeInitModel(assets)
        val liveOk = nativeInitLiveness(assets)
        val recOk = nativeInitFaceRec(assets)

        modelsReady = detOk && liveOk && recOk
        Log.i(TAG, "模型加载 det=$detOk live=$liveOk rec=$recOk modelsReady=$modelsReady")
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.i(TAG, "onBind pid=${Process.myPid()}")
        return binder
    }

    override fun onDestroy() {
        super.onDestroy()
        synchronized(executorLock) {
            inferenceExecutor.shutdown()
        }
        Log.i(TAG, "onDestroy pid=${Process.myPid()}")
    }

    inner class InferenceBinder : IInferenceService.Stub() {

        override fun setThreadPoolSize(size: Int) {
            val n = size.coerceIn(1, 8)
            val old: ExecutorService?

            synchronized(executorLock) {
                if (n == currentPoolSize) return
                old = inferenceExecutor
                inferenceExecutor = createExecutor(n)
                currentPoolSize = n
            }

            old?.shutdown()
            Log.i(TAG, "切换线程池规模=$n pid=${Process.myPid()}")
        }

        override fun getPid(): Int {
            return Process.myPid()
        }

        override fun crashForTest() {
            Log.e(TAG, "crashForTest: 模拟推理进程崩溃 pid=${Process.myPid()}")
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                Process.killProcess(Process.myPid())
            }, 150)
        }

        override fun setInferDelayMs(delayMs: Int) {
            inferDelayMs = delayMs.coerceIn(0, 10000)
            Log.i(TAG, "setInferDelayMs=$inferDelayMs pid=${Process.myPid()}")
        }

        override fun infer(
            shm: SharedMemory?,
            width: Int,
            height: Int,
            requestId: Int,
            callback: IInferenceCallback?
        ) {
            if (shm == null || callback == null) {
                try {
                    callback?.onError(requestId, "shm or callback is null")
                } catch (e: Exception) {
                    Log.e(TAG, "callback error", e)
                } finally {
                    try {
                        shm?.close()
                    } catch (_: Exception) {
                    }
                }
                return
            }

            val receiveTime = System.currentTimeMillis()

            if (!modelsReady) {
                try {
                    callback.onError(requestId, "模型加载失败")
                } catch (e: Exception) {
                    Log.e(TAG, "callback error", e)
                } finally {
                    try {
                        shm.close()
                    } catch (_: Exception) {
                    }
                }
                return
            }

            Log.i(
                TAG,
                "收到 infer req=$requestId pid=${Process.myPid()} binderThread=${Thread.currentThread().name} recv=$receiveTime ${width}x$height"
            )

            val executor: ExecutorService
            synchronized(executorLock) {
                executor = inferenceExecutor
            }

            executor.execute {
                val execStart = System.currentTimeMillis()
                try {
                    Log.i(
                        TAG,
                        "开始执行 req=$requestId worker=${Thread.currentThread().name} queueMs=${execStart - receiveTime}"
                    )

                    if (inferDelayMs > 0) {
                        Log.w(TAG, "模拟超时延迟 ${inferDelayMs}ms req=$requestId")
                        Thread.sleep(inferDelayMs.toLong())
                    }

                    val result = runThreeModels(shm, width, height, requestId)
                    val finishTime = System.currentTimeMillis()

                    Log.i(
                        TAG,
                        "完成 req=$requestId worker=${Thread.currentThread().name} " +
                                "queueMs=${execStart - receiveTime} " +
                                "serviceMs=${finishTime - receiveTime} " +
                                "det=${result.detectMs} live=${result.liveMs} rec=${result.recMs}"
                    )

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
                        Process.myPid()
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "infer failed req=$requestId", e)
                    try {
                        callback.onError(requestId, e.message ?: "infer failed")
                    } catch (_: Exception) {
                    }
                } finally {
                    try {
                        shm.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        override fun release() {
            Log.i(TAG, "release called pid=${Process.myPid()}")
        }
    }

    private fun runThreeModels(
        shm: SharedMemory,
        width: Int,
        height: Int,
        requestId: Int
    ): InferenceResultData {
        val totalStart = System.currentTimeMillis()

        val bitmap = readBitmapFromShm(shm, width, height)

        val byteBuffer = ByteBuffer.allocate(bitmap.byteCount)
        bitmap.copyPixelsToBuffer(byteBuffer)
        val bytes = byteBuffer.array()

        // 1. 人脸检测
        val detStart = System.currentTimeMillis()
        val resultCoords = nativeDetectFace(bytes, width, height)
        val detectMs = System.currentTimeMillis() - detStart

        if (resultCoords == null || resultCoords.size < 15) {
            return InferenceResultData(
                faceCoords = FloatArray(0),
                faceCount = 0,
                liveProb = 0f,
                printProb = 0f,
                replayProb = 0f,
                extractedFeature = FloatArray(0),
                detectMs = detectMs,
                liveMs = 0,
                recMs = 0,
                totalMs = System.currentTimeMillis() - totalStart
            )
        }

        // 多张人脸：取置信度最高的一张
        val faceCount = resultCoords.size / 15
        var bestStart = 0
        var bestScore = -1f
        for (i in 0 until faceCount) {
            val s = resultCoords[i * 15 + 4]
            if (s > bestScore) {
                bestScore = s
                bestStart = i * 15
            }
        }
        val coords = resultCoords.copyOfRange(bestStart, bestStart + 15)

        // 2. 活体检测：2.7 倍裁剪 → 80×80
        val liveStart = System.currentTimeMillis()
        val cx = (coords[0] + coords[2]) / 2f
        val cy = (coords[1] + coords[3]) / 2f
        val boxW = coords[2] - coords[0]
        val boxH = coords[3] - coords[1]
        val newW = boxW * 2.7f
        val newH = boxH * 2.7f

        val left = (cx - newW / 2f).toInt().coerceIn(0, width - 1)
        val top = (cy - newH / 2f).toInt().coerceIn(0, height - 1)
        val right = (cx + newW / 2f).toInt().coerceIn(left + 1, width)
        val bottom = (cy + newH / 2f).toInt().coerceIn(top + 1, height)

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

        val liveScore = nativeCheckLiveness(rgbBytes, 80, 80).coerceIn(0f, 1f)
        val liveMs = System.currentTimeMillis() - liveStart

        // 3. 特征提取：仅活体通过时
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
            replayProb = (1f - liveScore).coerceIn(0f, 1f),
            extractedFeature = extractedFeature,
            detectMs = detectMs,
            liveMs = liveMs,
            recMs = recMs,
            totalMs = System.currentTimeMillis() - totalStart
        )
    }

    private fun readBitmapFromShm(
        shm: SharedMemory,
        width: Int,
        height: Int
    ): Bitmap {
        val expected = width.toLong() * height.toLong() * 4L
        val actual = shm.size
        if (actual < expected) {
            throw IllegalArgumentException("SharedMemory size=$actual < expected=$expected")
        }

        val buffer = shm.mapReadOnly()
        buffer.rewind()

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(buffer)
        return bitmap
    }

    private fun alignFaceInternal(srcBitmap: Bitmap, coords: FloatArray): Bitmap {
        if (!coords.all { it.isFinite() }) {
            return Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        }

        val detected = floatArrayOf(
            coords[5], coords[6],
            coords[7], coords[8],
            coords[9], coords[10],
            coords[11], coords[12],
            coords[13], coords[14]
        )

        val standard = floatArrayOf(
            38.2946f, 51.6963f,
            73.5318f, 51.5014f,
            56.0252f, 71.7366f,
            41.5493f, 92.3655f,
            70.7299f, 92.2041f
        )

        val matrix = Matrix()
        val ok = try {
            matrix.setPolyToPoly(detected, 0, standard, 0, 5)
        } catch (e: Exception) {
            false
        }

        if (!ok) {
            return cropScale112(srcBitmap, coords)
        }

        val out = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.DKGRAY)

        return try {
            canvas.drawBitmap(srcBitmap, matrix, Paint())
            out
        } catch (e: Exception) {
            cropScale112(srcBitmap, coords)
        }
    }

    private fun cropScale112(srcBitmap: Bitmap, coords: FloatArray): Bitmap {
        val w0 = srcBitmap.width
        val h0 = srcBitmap.height
        if (w0 <= 0 || h0 <= 0) {
            return Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        }

        val l = coords[0].takeIf { it.isFinite() }?.coerceIn(0f, (w0 - 1).toFloat())?.toInt() ?: 0
        val t = coords[1].takeIf { it.isFinite() }?.coerceIn(0f, (h0 - 1).toFloat())?.toInt() ?: 0
        val r = coords[2].takeIf { it.isFinite() }?.coerceIn((l + 1).toFloat(), w0.toFloat())?.toInt() ?: w0
        val b = coords[3].takeIf { it.isFinite() }?.coerceIn((t + 1).toFloat(), h0.toFloat())?.toInt() ?: h0

        val rw = (r - l).coerceAtLeast(1)
        val rh = (b - t).coerceAtLeast(1)

        return try {
            val cropped = Bitmap.createBitmap(srcBitmap, l, t, rw, rh)
            Bitmap.createScaledBitmap(cropped, 112, 112, true)
        } catch (e: Exception) {
            Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        }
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